@file:OptIn(kotlin.time.ExperimentalTime::class)
package app.resound.topic.core

import app.resound.diagnostics.FailureNotes
import app.resound.topic.*

import app.resound.digest.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import app.resound.net.Arr as JSONArray
import kotlinx.datetime.*
import app.resound.platform.NowMillis
import app.resound.platform.ZoneProvider

class TopicRulesRepository(
    private val dao: TopicStore,
    scope: CoroutineScope,
    private val clock: NowMillis,
    private val zones: ZoneProvider,
    private val quiet: (Long, Long) -> Boolean = { _, _ -> false },
    private val recordingEnabled: () -> Boolean = { true },
    private val checkpoints: TopicCheckpointStore = MemoryTopicCheckpoints(),
) : TopicRepository, TopicBlockActions {
    private fun now() = clock.now()
    private fun zone() = TimeZone.of(zones.zoneId())
    private val gate = Mutex()
    private val active = MutableStateFlow<Topic?>(null)
    override val current = active.asStateFlow()
    var onChanged: suspend () -> Unit = {}
    var onEnded: suspend (Long) -> Unit = {}
    var onReminder: (Long, TopicReminder) -> Unit = { _, _ -> }
    init { scope.launch { dao.observeCurrent().distinctUntilChanged().collect { row -> gate.withLock { active.value = row?.topic() } } } }
    private fun publish(rows: List<TopicGroup>) {
        active.value = rows.firstOrNull { it.row.status in setOf("Running", "Paused") }?.topic()
    }
    private suspend fun changed() {
        publish(dao.byStates(listOf("Running","Paused")))
        // 调度/通知失败不把已提交的数据操作误报为失败；启动和分钟巡检会重新排钟。
        try { onChanged() } catch (e: CancellationException) { throw e } catch (caught: Exception) {
            FailureNotes.record("topic/core/TopicRulesRepository.kt:39", caught)
            }
    }
    private suspend fun <T> edit(block: suspend () -> T): T = gate.withLock {
        val result = dao.transaction { block() }
        changed()
        result
    }
    private suspend fun <T> result(block: suspend () -> T): Result<T> = try { Result.success(block()) }
        catch (e: CancellationException) { throw e }
        catch (e: TopicException) { Result.failure(e) }
        catch (caught: Exception) {
            FailureNotes.record("topic/core/TopicRulesRepository.kt:49", caught)
            Result.failure(TopicException("专题保存失败，请重试")) }
    private fun requireTopic(ok: Boolean, error: String) { if (!ok) throw TopicException(error) }
    private suspend fun get(id: Long) = dao.get(id) ?: throw TopicException("专题不存在")
    private suspend fun currentGroup() = dao.byStates(listOf("Running","Paused")).firstOrNull()
        ?: throw TopicException("没有进行中的专题")
    private suspend fun checkConflict(start: Long, end: Long, except: Long? = null, repeat: Set<DayOfWeek> = emptySet()) {
        requireTopic(!TopicPolicy.conflicts(start, end, repeat, dao.conflictWindow(start,end,repeat.isNotEmpty()).filter { it.row.id != except && TopicSources.includes(it.row.sources, null) }, zone()), TopicPolicy.CONFLICT)
    }
    /** 卡 227：没起名字的已完成专题，带上合成那件事的标题，列表和搜索都能认出是哪一场。 */
    private suspend fun titled(g: TopicGroup): Topic {
        val t = g.topic()
        if (!t.name.isNullOrBlank()) return t
        val title = g.row.eventId?.let { id -> runCatching { dao.event(id)?.title }.getOrNull() }?.trim()?.takeIf { it.isNotEmpty() }
        return if (title == null) t else t.copy(title = title)
    }
    override fun observeHistory(): Flow<List<Topic>> = dao.observeAll().map { rows ->
        TopicProcessingRules.history(rows.map { titled(it) })
    }.distinctUntilChanged()
    override fun observeProgress(topicId: Long) = checkpoints.observe(topicId)

    override fun observeDay(date: LocalDate): Flow<List<Topic>> {
        val start = date.atStartOfDayIn(zone()).toEpochMilliseconds()
        val end = date.plus(1, DateTimeUnit.DAY).atStartOfDayIn(zone()).toEpochMilliseconds()
        return dao.observeAll().map { rows -> rows.filter { g -> g.spans.any {
            TopicPolicy.overlaps(it.startAt, it.endAt ?: g.deadline(), start, end)
        } || g.row.createdAt in start until end }.map { titled(it) } }
    }
    override fun observe(topicId: Long) = dao.observeAll().map { rows -> rows.firstOrNull { it.row.id == topicId }?.let { titled(it) } }.distinctUntilChanged()
    override fun observeScheduled() = dao.observeAll().map { rows -> rows.filter { it.row.status == "Scheduled" }
        .sortedBy { it.row.plannedStartAt }.map { it.topic() } }.distinctUntilChanged()

    override suspend fun start(kind: TopicKind, name: String?, durationMinutes: Int?): StartResult {
        val outcome = result { edit {
            requireTopic(durationMinutes == null || durationMinutes in 15..240, "专题时长应为 15～240 分钟")
            requireTopic(dao.byStates(listOf("Running","Paused")).isEmpty(), "请先结束当前专题")
            val at = now()
            val previous = dao.conflictWindow(at-TopicPolicy.LOOK_BACK,at,false).filter { it.row.status != "Cancelled" && TopicSources.includes(it.row.sources, null) }.flatMap { it.spans }
                .mapNotNull { it.endAt }.filter { it <= at }.maxOrNull() ?: Long.MIN_VALUE
            val from = maxOf(at - TopicPolicy.LOOK_BACK, previous, dao.digestedUntil(at - TopicPolicy.LOOK_BACK, at) ?: Long.MIN_VALUE)
                .coerceAtMost(at)
            val end = durationMinutes?.let { at + it * 60_000L }
            checkConflict(from, end ?: from + TopicPolicy.MAX_DURATION)
            val override = quiet(at, end ?: from + TopicPolicy.MAX_DURATION)
            val id = dao.insert(TopicRow(kind = kind.name, name = name.clean(), status = "Running", createdAt = at,
                plannedEndAt = end, quietOverride = override))
            dao.span(TopicSpanRow(topicId = id, startAt = from))
            StartResult(id, override, !recordingEnabled())
        } }
        return outcome.getOrElse { StartResult(error = it.message) }
    }
    override suspend fun pause() { edit {
        val g = currentGroup()
        if (g.row.status == "Running") {
            dao.closeSpan(g.row.id, minOf(now(), g.deadline()))
            dao.update(g.row.copy(status = "Paused", revision = g.row.revision + 1))
        }
    }; tick() }
    override suspend fun resume() { edit {
        val g = currentGroup()
        if (g.row.status == "Paused" && now() < g.deadline()) {
            val start = maxOf(now(), g.spans.maxOf { it.endAt ?: it.startAt })
            checkConflict(start, g.deadline(), g.row.id)
            dao.span(TopicSpanRow(topicId = g.row.id, startAt = start))
            dao.update(g.row.copy(status = "Running", revision = g.row.revision + 1, quietNotifiedAfter = null))
        }
    }; tick() }
    private suspend fun finish(g: TopicGroup, at: Long) {
        dao.closeSpan(g.row.id, at)
        dao.update(g.row.copy(status = "Ended", revision = g.row.revision + 1, error = null))
        dao.prioritize(dao.segmentIds(g.row.id, at))
    }
    override suspend fun end() {
        val id = edit { val g = currentGroup(); finish(g, minOf(now(), g.deadline())); g.row.id }
        onEnded(id)
    }
    override suspend fun extend(minutes: Int) { edit {
        requireTopic(minutes > 0 && minutes <= 240, "延长时长应为 1～240 分钟")
        val g = currentGroup()
        requireTopic(now() < g.deadline(), "专题已到结束时间")
        val end = g.deadline() + minutes * 60_000L
        checkConflict(now(), end, g.row.id)
        dao.update(g.row.copy(plannedEndAt = end, revision = g.row.revision + 1, endingNotifiedAt = null,
            quietOverride = g.row.quietOverride || quiet(now(), end)))
    } }
    override suspend fun mark() { edit {
        val g = currentGroup()
        dao.mark(TopicMarkRow(topicId = g.row.id, at = now()))
        dao.update(g.row.copy(revision = g.row.revision + 1))
    } }
    override suspend fun unmark(topicId: Long, markId: Long) { edit {
        val g = get(topicId)
        requireTopic(g.row.status != "Cancelled", "专题已取消")
        dao.unmark(topicId, markId)
        dao.update(g.row.copy(revision = g.row.revision + 1))
    } }
    override suspend fun update(topicId: Long, kind: TopicKind, name: String?) {
        val ended = edit {
            val g = get(topicId)
            requireTopic(g.row.status != "Cancelled", "专题已取消")
            val regenerate = g.row.status in setOf("Ended", "Summarizing", "Done", "Failed")
            val row = if (regenerate) releaseGenerated(g) else g.row
            dao.update(row.copy(kind = kind.name, name = name.clean(), revision = row.revision + 1,
                status = if (regenerate) "Ended" else row.status, error = null))
            regenerate
        }
        if (ended) onEnded(topicId)
    }
    override suspend fun schedule(kind: TopicKind, name: String?, startAt: Long, endAt: Long, repeatDays: Set<DayOfWeek>) = result { edit {
        requireTopic(startAt > now() && endAt > startAt, "预约开始时间须在将来，结束时间须晚于开始")
        if (repeatDays.isNotEmpty()) {
            var occurrence = startAt
            // 检查一整周的所有相邻预约，不能只检查用户指定的第一次。
            repeat(8) {
                val next = TopicPolicy.next(startAt, repeatDays, occurrence, zone())!!
                requireTopic(endAt - startAt <= next - occurrence, TopicPolicy.CONFLICT)
                occurrence = next
            }
        }
        checkConflict(startAt, endAt, repeat = repeatDays)
        insertSchedule(kind.name, name.clean(), startAt, endAt, TopicPolicy.mask(repeatDays))
    } }
    private suspend fun insertSchedule(kind: String, name: String?, start: Long, end: Long, repeat: Int?): Long {
        val id = dao.insert(TopicRow(kind = kind, name = name, status = "Scheduled", createdAt = now(),
            plannedStartAt = start, plannedEndAt = end, repeatRule = repeat, quietOverride = quiet(start, end)))
        dao.span(TopicSpanRow(topicId = id, startAt = start, endAt = end))
        return id
    }
    override suspend fun cancelSchedule(topicId: Long) { edit {
        val g = get(topicId)
        requireTopic(g.row.status == "Scheduled", "预约已开始，请在专题中结束或取消")
        dao.update(g.row.copy(status = "Cancelled", revision = g.row.revision + 1))
    } }

    override suspend fun previewFromEvents(ids: List<Long>): TopicReplacePreview = dao.transaction { previewEvents(ids).first }
    private suspend fun previewEvents(ids: List<Long>): Pair<TopicReplacePreview, String> {
        requireTopic(ids.isNotEmpty(), "请先选择事件")
        val events = ids.distinct().map { dao.event(it) ?: throw TopicException("所选事件已不存在") }
        requireTopic(!dao.hasOwnedEvents(ids.toList()), "所选事件已经属于专题")
        val sources = dao.eventSources(ids)
        return preview(events.minOf { it.startAt }, events.maxOf { it.endAt }, sources) to sources
    }
    override suspend fun previewFromRange(start: Long, end: Long) = dao.transaction { preview(start, end) }
    private suspend fun preview(start: Long, end: Long, sources: String = TopicSources.PHONE): TopicReplacePreview {
        requireTopic(end > start && end <= now(), "请选择已经过去的有效时段")
        var from = start; var until = end
        var events: List<MemoryEventData>
        do {
            events = dao.ordinaryEvents(from, until, sources)
            val a = minOf(from, events.minOfOrNull { it.startAt } ?: from)
            val b = maxOf(until, events.maxOfOrNull { it.endAt } ?: until)
            val expanded = a != from || b != until
            from = a; until = b
        } while (expanded)
        val conflict = TopicPolicy.conflicts(from, until, emptySet(), dao.conflictWindow(from,until,false)
            .filter { TopicSources.intersect(sources, it.row.sources) }, zone())
        return TopicReplacePreview(from, until, events.map { TopicReplacedEvent(it.id, it.title, it.startAt, it.endAt, it.starred) },
            dao.eventItems(events.map { it.id }).count { !it.deleted && it.category in setOf("待办", "约定", "备忘") && TopicPolicy.changed(it) },
            events.count { it.starred }, conflict, if (conflict) TopicPolicy.CONFLICT else null)
    }
    override suspend fun createFromEvents(ids: List<Long>, kind: TopicKind, name: String?) = create(kind, name) { previewEvents(ids) }
    override suspend fun createFromRange(start: Long, end: Long, kind: TopicKind, name: String?) = create(kind, name) { preview(start, end) to TopicSources.PHONE }
    private suspend fun create(kind: TopicKind, name: String?, preview: suspend () -> Pair<TopicReplacePreview, String>): Result<Long> = result {
        val id = edit {
            // 确认后重新计算，不能用界面早先的预览作为写入依据。
            val (p, sources) = preview()
            requireTopic(!p.conflict, TopicPolicy.CONFLICT)
            val events = p.events.map { it.id }
            val retained = dao.eventItems(events).filter(TopicPolicy::changed).map { it.id }
            val id = dao.insert(TopicRow(kind = kind.name, name = name.clean(), status = "Ended", createdAt = now(),
                sources = sources, retainedItemIds = JSONArray(retained).toString(), starred = p.starredEventCount > 0))
            dao.span(TopicSpanRow(topicId = id, startAt = p.startAt, endAt = p.endAt))
            dao.attachItems(retained, null)
            dao.importOwnership(sources, released = false)
            dao.releaseEvents(events)
            dao.deleteEvents(events)
            dao.repairMergedItems()
            id
        }
        onEnded(id)
        id
    }
    /** 删除旧生成物前先移开用户动过的条目；保留 id、状态、编辑时间和提醒设置。 */
    suspend fun releaseGenerated(g: TopicGroup): TopicRow {
        val event = g.row.eventId?.let { dao.event(it) }
        val retained = (g.row.retainedIds() + dao.eventItems(listOfNotNull(g.row.eventId)).filter(TopicPolicy::changed).map { it.id }).distinct()
        dao.attachItems(retained, null)
        dao.releaseEvents(listOfNotNull(g.row.eventId))
        dao.deleteEvents(listOfNotNull(g.row.eventId))
        g.row.cardId?.let { dao.deleteCard(it) }
        dao.repairMergedItems()
        return g.row.copy(eventId = null, cardId = null, retainedItemIds = JSONArray(retained).toString(), starred = event?.starred ?: g.row.starred)
    }
    override suspend fun cut(topicId: Long, start: Long, end: Long) {
        val shouldGenerate = edit {
            requireTopic(end > start && end <= now(), "请选择已经过去的有效时段")
            val g = get(topicId)
            requireTopic(g.row.status !in setOf("Scheduled", "Cancelled"), "该专题不能剪时段")
            val row = releaseGenerated(g)
            val spans = g.spans.flatMap { span ->
                val until = span.endAt ?: g.deadline()
                if (!TopicPolicy.overlaps(start, end, span.startAt, until)) listOf(span)
                else buildList {
                    if (span.startAt < start) add(span.copy(id = 0, endAt = start))
                    if (end < until) add(span.copy(id = 0, startAt = end))
                }
            }
            dao.deleteSpans(topicId)
            spans.forEach { dao.span(it.copy(id = 0)) }
            val state = if (spans.isEmpty()) "Cancelled" else if (g.row.status in setOf("Running", "Paused")) g.row.status else "Ended"
            dao.update(row.copy(status = state, revision = row.revision + 1, error = null,
                plannedEndAt = if (state in setOf("Running", "Paused")) g.deadline() else row.plannedEndAt))
            // releaseGenerated 已释放原事件全部句子，未合成时也要解除被剪句子的整理标记。
            g.spans.forEach { span ->
                val a = maxOf(start, span.startAt); val b = minOf(end, span.endAt ?: now())
                if (a < b) dao.releaseRange(a, b, g.row.sources)
            }
            state == "Ended"
        }
        if (shouldGenerate) onEnded(topicId)
    }
    override suspend fun cancel(topicId: Long) { edit {
        val g = get(topicId)
        if (g.row.status != "Cancelled") {
            val row = releaseGenerated(g)
            dao.closeSpan(topicId, minOf(now(), g.deadline()))
            // 只释放实际时段；预约没有已归属原话。
            if (g.row.status != "Scheduled") g.spans.forEach { dao.releaseRange(it.startAt, it.endAt ?: minOf(now(), g.deadline()), g.row.sources) }
            dao.update(row.copy(status = "Cancelled", revision = row.revision + 1, error = null))
        }
    } }
    override suspend fun delete(topicId: Long) {
        edit {
            val g = get(topicId)
            requireTopic(g.row.status !in setOf("Running", "Paused"), "专题还在进行，请先结束或取消")
            if (g.row.status != "Cancelled") {
                releaseGenerated(g)
                if (g.row.status != "Scheduled") g.spans.forEach { dao.releaseRange(it.startAt, it.endAt ?: minOf(now(), g.deadline()), g.row.sources) }
            }
            dao.deleteTopic(topicId)
        }
        checkpoints.remove(topicId)
    }
    override suspend fun regenerate(topicId: Long) {
        edit {
            val g = get(topicId)
            requireTopic(g.row.status in setOf("Ended", "Summarizing", "Done", "Failed"), "请先结束专题再重新生成")
            val revision = g.row.revision + 1
            dao.update(g.row.copy(status = "Ended", revision = revision, error = null))
            // 留着各块结果，整理时再看有没有改动：改过的重做、没改的沿用，全没改则整场重来。补缺走独立入口。
            val old = checkpoints.read(topicId)?.takeIf { it.format == 3 }
            if (old == null) checkpoints.remove(topicId) else checkpoints.write(topicId, old.copy(source = "", revision = revision, redo = true, skipWaiting = false,
                generationStartedAt = null, endedAt = now(), progress = TopicProgress(lastProgressAt = now())))
        }
        onEnded(topicId)
    }

    override suspend fun summarizeNow(topicId: Long) = resumeBlocks(topicId, true)
    override suspend fun retryFailedBlocks(topicId: Long) = resumeBlocks(topicId, false)
    private suspend fun resumeBlocks(topicId: Long, skipWaiting: Boolean) {
        edit {
            val g = get(topicId)
            requireTopic(g.row.status in setOf("Ended", "Summarizing", "Done", "Failed"), "请先结束专题")
            val revision = g.row.revision + 1
            dao.update(g.row.copy(status = "Ended", revision = revision, error = null))
            val old = checkpoints.read(topicId)?.takeIf { it.format == 3 } ?: TopicCheckpoint(format = 3)
            checkpoints.write(topicId, old.copy(revision = revision, skipWaiting = skipWaiting,
                generationStartedAt = null, endedAt = now(),
                blocks = old.blocks.mapValues { (_, block) ->
                    if (!skipWaiting && block.state in setOf(TopicBlockState.Failed, TopicBlockState.Skipped))
                        block.copy(state = TopicBlockState.Waiting, error = null) else block
                }, progress = old.progress.copy(error = null, stalledReason = null, lastProgressAt = now(), finished = false)))
        }
        onEnded(topicId)
    }

    /** 闹钟、启动恢复与分钟巡检共用；所有提醒标记与状态转换持久化、原子写入。 */
    suspend fun tick() {
        val ended = mutableListOf<Long>()
        val reminders = mutableListOf<Pair<Long, TopicReminder>>()
        edit {
            val at = now()
            for (original in dao.byStates(listOf("Scheduled","Running","Paused"))) {
                var g = original
                if (g.row.status == "Scheduled" && g.row.plannedStartAt!! <= at) {
                    val start = g.row.plannedStartAt!!; val end = g.row.plannedEndAt!!
                    dao.deleteSpans(g.row.id)
                    dao.span(TopicSpanRow(topicId = g.row.id, startAt = start, endAt = if (end <= at) end else null))
                    dao.update(g.row.copy(status = if (end <= at) "Ended" else "Running", revision = g.row.revision + 1))
                    if (!recordingEnabled()) reminders += g.row.id to TopicReminder.RecordingOff
                    if (end <= at) ended += g.row.id
                    val next = TopicPolicy.next(start, TopicPolicy.days(g.row.repeatRule), maxOf(at, start), zone())
                    if (next != null) {
                        checkConflict(next, next + end - start, g.row.id, TopicPolicy.days(g.row.repeatRule))
                        insertSchedule(g.row.kind, g.row.name, next, next + end - start, g.row.repeatRule)
                    }
                    g = get(g.row.id)
                }
                if (g.row.status !in setOf("Running", "Paused")) continue
                val deadline = g.deadline()
                if (at >= deadline) { finish(g, deadline); ended += g.row.id; continue }
                var row = g.row
                if (row.plannedEndAt != null && at >= deadline - 5 * 60_000L && row.endingNotifiedAt != deadline) {
                    reminders += row.id to TopicReminder.Ending
                    row = row.copy(endingNotifiedAt = deadline)
                }
                if (row.status == "Running") {
                    val span = g.spans.lastOrNull { it.endAt == null }
                    if (span != null) {
                        val last = maxOf(span.startAt, row.createdAt, dao.lastRecording(span.startAt, at) ?: span.startAt)
                        if (at - last >= TopicPolicy.QUIET && (row.quietNotifiedAfter == null || row.quietNotifiedAfter < last)) {
                            reminders += row.id to TopicReminder.Quiet
                            row = row.copy(quietNotifiedAfter = last)
                        }
                    }
                }
                if (row != g.row) dao.update(row)
            }
        }
        reminders.forEach { (id, type) -> onReminder(id, type) }
        ended.distinct().forEach { onEnded(it) }
    }
}

fun TopicRow.retainedIds(): List<Long> = JSONArray(retainedItemIds).let { a -> (0 until a.length()).map { a.getLong(it) } }
private fun String?.clean() = this?.trim()?.takeIf { it.isNotEmpty() }
