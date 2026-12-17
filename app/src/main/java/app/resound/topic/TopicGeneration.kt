package app.resound.topic

import app.resound.digest.nameChanges
import app.resound.digest.withPeopleEdits
import app.resound.diagnostics.FailureNotes

// 与安卓 DigestPrompt 适配器同名，core ParsedEvent 保留全限定名。
import app.resound.digest.core.MemoryEventData
import app.resound.topic.core.NotesMode
import app.resound.topic.core.TopicGenerationRules

import app.resound.data.writeTransaction
import app.resound.data.*
import app.resound.digest.*
import app.resound.importer.*
import app.resound.skills.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.ZoneId
import app.resound.digest.snapshot
import app.resound.skills.android
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

internal data class TopicOutput(val event: MemoryEventEntity, val items: List<DigestPrompt.ParsedItem>, val card: SkillCardRow?)

internal class TopicGenerator(
    template: () -> String,
    importTemplate: (ImportKind) -> Pair<Skill, String>,
    request: suspend (String, String) -> LlmReply,
    hotwords: () -> List<String> = { emptyList() },
    now: () -> Long = System::currentTimeMillis,
    appName: String = "涛声",
    private val marks: (suspend (Long, Long) -> List<app.resound.marks.MarkRow>)? = null,
    userRules: () -> String = { "" },
    mode: NotesMode = NotesMode.Topic,
) {
    val blocks = app.resound.topic.core.TopicBlockGenerator(template, { importTemplate(ImportKind.valueOf(it.name)).first },
        { system, user -> request(system, user).content }, hotwords, now,
        { kotlinx.datetime.TimeZone.of(ZoneId.systemDefault().id) }, appName, userRules, mode)
    fun processor(id: Long, checkpoints: TopicCheckpointStore, clock: () -> Long) =
        app.resound.topic.core.TopicBlockProcessor(id, checkpoints, blocks, ::topicHash, ::topicFailure, ::delay, clock,
            { java.time.Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")) })

    suspend fun marks(block: app.resound.topic.core.TopicBlock) = marks?.invoke(block.startAt, block.endAt).orEmpty()
    companion object {
        val SCRIPT_PROMPT get() = TopicGenerationRules.SCRIPT_PROMPT
        fun scriptSize(text: String) = TopicGenerationRules.scriptSize(text)
    }
}

internal class TopicEngine(
    private val db: CaptureDatabase,
    private val repository: RoomTopicRepository,
    private val generator: TopicGenerator,
    private val voiceprintReady: suspend () -> Boolean = { false },
    private val recordingPending: (Long, Long) -> Boolean = { _, _ -> false },
    private val now: () -> Long = System::currentTimeMillis,
    private val ready: (Long) -> Unit = {},
    private val checkpoints: TopicCheckpointStore = MemoryTopicCheckpoints(),
) {
    private val gate = Mutex()
    private val dao = db.topics()
    /** 普通 Worker 处理会中；前台 Worker 只处理会后，避免长任务挡住会中入口。 */
    suspend fun run(activeOnly: Boolean? = null, network: Boolean = true, foreground: suspend () -> Unit = {}): Boolean = gate.withLock {
        var pending = false
        // 已完成的专题只在有新原话（未整理或未归到本专题事件）时才补整理；改字、认人不自动重做、不覆盖已有纪要，
        // 需要时由用户点“重新整理”（会把状态改回 Ended）。与 observeLateTranscriptIds 同一条规则，一次查出。
        val states=when(activeOnly) {
            true -> listOf("Running","Paused")
            false -> listOf("Ended","Summarizing")
            null -> listOf("Running","Paused","Ended","Summarizing")
        }
        val late=if(activeOnly==true) emptyList() else TopicMaintenance(db).late()
        val pendingTopics=(dao.byStates(states)+late.chunked(400).flatMap { dao.byIds(it) })
            .distinctBy { it.row.id }.sortedWith(compareBy({ it.row.createdAt },{ it.row.id }))
        for (initial in pendingTopics) {
            val g = dao.get(initial.row.id) ?: continue
            val revision = g.row.revision
            val active = app.resound.topic.core.TopicBlocks.active(g.row.status)
            var processor: app.resound.topic.core.TopicBlockProcessor? = null
            try {
                val includesPhone = TopicSources.includes(g.row.sources, null)
                val lines = dao.lines(g.row.id)
                val checkpoint = checkpoints.read(g.row.id)
                // 已完成专题：没有新原话就不动（新旧版都一样），不因升级、改字或认人自动重做整段。
                if (g.row.status == "Done" && lines.none { it.eventId != g.row.eventId || it.digestedAt == null }) continue
                val source = topicSource(g, lines)
                val blocks = app.resound.topic.core.TopicBlocks.timeline(g.snapshot(), now())
                val marks = blocks.associate { it.index to generator.marks(it) }
                val inputKey = topicHash(source + generator.blocks.promptKey(g.snapshot()) + generator.blocks.words(g.snapshot()).toString() + marks.toString())
                if (g.row.status == "Done" && checkpoint?.progress?.finished == true && checkpoint.source == inputKey) continue
                // 已完成且输入没变的专题到此跳过；逐段认人状态、保留项等只在真要整理时才读（每段转写完都会触发一轮，旧做法每次把所有已完成专题逐段查一遍）。
                val segments = dao.segments(g.row.id, now())
                val recognize = voiceprintReady()
                // 认人待处理一次查出，不逐段查。
                val voicePending = if (!recognize) emptySet() else segments.filter { it.status == "Done" }.map { it.id }
                    .chunked(400).flatMap { db.memory().voiceprintPendingIds(it) }.toSet()
                val segmentStates = segments.map { segment -> app.resound.topic.core.TopicBlockSegment(
                    segment.id, segment.startAt, segment.endAt, segment.status, if (segment.id in voicePending) 1 else 0) }
                val retained = dao.items(g.row.retainedIds()).filterNot { it.deleted }
                val ignored = (db.memory().ignoredForDigest(now() - 60L * 86_400_000) + retained.filter { it.status in setOf("Done", "Ignored") }).distinctBy { it.id }
                processor = generator.processor(g.row.id, checkpoints, now)
                var announced = false
                val outcome = processor.run(g.snapshot(), lines.map { it.snapshot() }, segmentStates,
                    { block -> includesPhone && block.ranges.any { recordingPending(it.startAt, it.endAt) } }, network,
                    {
                        val latestRetained = dao.items((dao.get(g.row.id)?.row ?: g.row).retainedIds()).filterNot { it.deleted }
                        val latestUnfinished = (db.memory().unfinishedForDigest() + latestRetained.filter { it.status !in setOf("Done", "Ignored") }).distinctBy { it.id }
                        val latestIgnored = (db.memory().ignoredForDigest(now() - 60L * 86_400_000) + latestRetained.filter { it.status in setOf("Done", "Ignored") }).distinctBy { it.id }
                        DigestPrompt.withTodoContext("", latestUnfinished, latestIgnored)
                    },
                    { block -> marks.getValue(block.index) },
                    db.transcribe().unseparated(lines.map { it.segmentId }.distinct()).toSet(), onWork = {
                        if (!active && !announced) {
                            db.writeTransaction {
                                val latest = dao.get(g.row.id)?.row
                                if (latest?.revision != revision || latest.status !in setOf("Ended", "Summarizing", "Done"))
                                    throw TopicException("专题状态已变更")
                                dao.update(latest.copy(status = "Summarizing"))
                            }
                            foreground(); announced = true
                        }
                    })
                pending = pending || outcome.waiting
                if (active) continue
                if (outcome.summary == null) continue
                val currentCheckpoint = checkpoints.read(g.row.id)
                if (g.row.status == "Done" && currentCheckpoint?.progress?.finished == true) { processor.finish(inputKey); continue }
                val claimed = db.writeTransaction {
                    val latest = dao.get(g.row.id)?.row
                    if (latest?.revision != revision || latest.status !in setOf("Ended", "Summarizing", "Done")) false
                    else { dao.update(latest.copy(status = "Summarizing")); true }
                }
                if (!claimed) continue
                val acceptedIds = outcome.acceptedIds
                val result = outcome.output(g.snapshot(), now)
                val saved = db.writeTransaction {
                    val latest = dao.get(g.row.id) ?: return@writeTransaction false
                    if (latest.row.revision != revision || latest.row.status != "Summarizing") return@writeTransaction false
                    if (topicSource(latest, dao.lines(g.row.id)) != source || dao.segments(g.row.id, now()) != segments ||
                        (includesPhone && currentCheckpoint?.skipWaiting != true && latest.spans.any { recordingPending(it.startAt, it.endAt ?: now()) })) {
                        dao.update(latest.row.copy(status = "Ended")); pending = true; return@writeTransaction false
                    }
                    val previousEvent = latest.row.eventId?.let { db.memory().event(it) }
                    val replacement = repository.releaseGenerated(latest)
                    val existing = (dao.items(replacement.retainedIds()) + db.memory().protectedItems() + db.memory().unfinishedForDigest() + ignored).distinctBy { it.id }
                    val event = result.event.withPeopleEdits(listOfNotNull(previousEvent)).copy(starred = replacement.starred,
                        starredAt = if (replacement.starred) previousEvent?.starredAt ?: now() else null)
                    val (eventId, cardId) = db.saveSession(result.copy(event = event), acceptedIds, now) { id, rows ->
                        dao.attachItems(replacement.retainedIds(), id)
                        val items = rows.filterNot { item -> existing.any { old ->
                            (old.category == item.category || old.category in setOf("待办", "约定", "备忘") && item.category in setOf("待办", "约定", "备忘")) &&
                                (item.lineId != null && old.lineId == item.lineId || ImportTodoMerge.same(old.content, item.content))
                        } }
                        db.memory().insertDistinctDigestItems(items.filterNot { it.hasOtherTodoOwner() }, emptySet(), now())
                    }
                    dao.update(replacement.copy(eventId = eventId, cardId = cardId, status = "Done", error = null))
                    true
                }
                if (saved) { runCatching { processor.finish(inputKey) }.onFailure {
                    FailureNotes.record("topic/TopicGeneration.kt:221", it)
                }; runCatching { ready(g.row.id) }.onFailure {
                    FailureNotes.record("topic/TopicGeneration.kt:221", it)
                } }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                FailureNotes.record("topic/TopicGeneration:run", e)
                checkpoints.read(g.row.id)?.let { checkpoint ->
                    runCatching { checkpoints.write(g.row.id, checkpoint.copy(progress = checkpoint.progress.copy(error = topicFailure(e).message))) }
                }
                db.writeTransaction {
                    val row = dao.get(g.row.id)?.row
                    if (row?.revision == revision && row.status in setOf("Ended", "Summarizing", "Done"))
                        dao.update(row.copy(status = "Failed", error = topicFailure(e).message))
                }
            }
        }
        pending
    }
}

private fun MemoryEventData.android() = MemoryEventEntity(id = id, startAt = startAt, endAt = endAt, scene = scene, title = title, summary = summary,
    pointsJson = pointsJson, peopleJson = peopleJson, place = place, emotion = emotion, intensity = intensity, important = important, deleted = deleted,
    createdAt = createdAt, model = model, starred = starred, starredAt = starredAt, editedAt = editedAt, originalTitle = originalTitle, originalSummary = originalSummary,
    originalPointsJson = originalPointsJson)

internal fun app.resound.topic.core.TopicBlockRun.output(group: app.resound.topic.core.TopicGroup, now: () -> Long) =
    TopicOutput(event(group, now).android(), items.map { it.android() }, requireNotNull(summary).card?.android())

/** 必须和入口自己的版本检查、旧结果替换、状态写回共用事务。 */
internal suspend fun CaptureDatabase.saveSession(
    result: TopicOutput, lines: List<Long>, now: () -> Long,
    bindCard: (SkillCardRow, Long) -> SkillCardRow = { card, _ -> card },
    saveItems: suspend (Long, List<MemoryItemEntity>) -> Unit,
): Pair<Long, Long?> {
    val event = result.event
    val id = if (event.id == 0L) memory().insertEvent(event) else {
        memory().writeEvent(event)
        event.id
    }
    val corrections = event.nameChanges()
    saveItems(id, result.items.map { it.pendingEntity(id, now()).correctWho(corrections) })
    for (chunk in lines.chunked(500)) {
        memory().assignLines(chunk, id)
        memory().markDigested(chunk, now())
    }
    return id to result.card?.let { skills().save(bindCard(it, id)) }
}
