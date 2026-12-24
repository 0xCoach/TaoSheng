package app.resound.redo

import app.resound.importer.ImportSummary
import app.resound.importer.ImportRuns
import app.resound.importer.ImportRecordRow
import app.resound.importer.replaceImport
import app.resound.topic.TopicOutput
import app.resound.digest.correctWho
import app.resound.digest.nameChanges
import app.resound.digest.withPeopleEdits
import app.resound.data.writeTransaction
import app.resound.data.*
import app.resound.digest.*
import app.resound.transcribe.*
import app.resound.skills.SkillCardRow
import app.resound.official.BillingTask
import app.resound.official.LedgerRun
import app.resound.official.RunAction
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate

internal data class RedoSelection(val ranges: List<RedoRange>, val events: List<MemoryEventEntity>, val segments: List<SegmentWithLines>,
    val windows: Map<Long?, List<RedoRange>> = emptyMap())
internal data class RedoDigest(val events: List<Pair<MemoryEventEntity, List<Long>>>, val items: (List<Long>) -> List<MemoryItemEntity>)

/** 合并的取料结果：严格按事件 id 取原话，不按时间范围捞。 */
internal data class MergeSelection(val events: List<MemoryEventEntity>, val lines: List<TranscriptLineEntity>)

/** 网络阶段只生成候选结果；事件/条目/技能卡和 applied 标记在同一数据库事务内提交。 */
internal class RedoEngine(
    private val db: CaptureDatabase,
    private val chooser: AsrChooser,
    private val recognize: suspend (SegmentEntity, TranscribeSource) -> AsrResult,
    private val digest: suspend (List<TranscriptLineEntity>, String?) -> RedoDigest,
    /** 合并：按这几件事已整理好的结果写成一件（参数：旧事件、它们的原话、模型） */
    private val merge: suspend (List<MemoryEventEntity>, List<TranscriptLineEntity>, String?) -> RedoDigest = { _, _, _ -> RedoDigest(emptyList()) { emptyList() } },
    private val identify: suspend (List<Long>) -> Unit = {},
    private val regenerate: suspend (List<SkillCardRow>, List<Pair<MemoryEventEntity, List<Long>>>, List<TranscriptLineEntity>) -> List<SkillCardRow> = { _, _, _ -> emptyList() },
    private val now: () -> Long = System::currentTimeMillis,
    /** 停多久算说完（与自动整理同一设置）；选中的相邻事件间隔不超过它就并成一段一起重新整理 */
    private val pauseMillis: () -> Long = { DigestRunner.GAP_MS },
    private val importSummary: (String?) -> ImportSummary = { error("导入整理未就绪") },
) {
    private val dao = db.redoData()
    private val snapshots = RedoSnapshot(db)
    private suspend fun sources(events: List<MemoryEventEntity>) = events.map { it.id }.chunked(400)
        .flatMap { db.topics().eventSources(it) }.groupBy({ it.eventId }, { it.originId })

    suspend fun select(request: RedoRequest): RedoSelection {
        if (request.scope == RedoScope.TranscribeOnly) {
            val explicit = db.transcribe().exportSegments(request.segmentIds.distinct())
            return RedoSelection(mergedRanges(explicit.map { RedoRange(it.segment.startAt, it.segment.endAt) }), emptyList(), explicit)
        }
        val chosen = request.eventIds.distinct().mapNotNull { db.memory().event(it) }
        val origins = sources(chosen)
        val windows = chosen.flatMap { e -> origins[e.id].orEmpty().map { it to e } }
            .groupBy({ it.first }, { it.second }).mapValues { (origin, selected) ->
                joinNearby(mergedRanges(selected.map { RedoRange(it.startAt, it.endAt) }), selected.map { it.id }.toSet(), origin)
            }
        // 选中旧文件中的任意一件，就取该文件未归专题的整场原话，不能按相邻时段遗漏后半段。
        val files = windows.keys.filterNotNull()
        val fileLines = files.flatMap { db.imports().availableLines(it) }
        val fileSegments = fileLines.mapTo(hashSetOf()) { it.segmentId }
        val fileEvents = fileLines.mapNotNull { it.eventId }.distinct().mapNotNull { db.memory().event(it) }
        val ranges = windows.values.flatten()
        val nearby = ranges.flatMap { dao.events(it.start, it.end) }.distinctBy { it.id }
        val byEvent = sources(nearby)
        val events = nearby.filter { e ->
            byEvent[e.id] == listOf(null) && windows[null].orEmpty().any { it.overlaps(e.startAt, e.endAt) }
        } + fileEvents
        val segments = windows.flatMap { (origin, spans) ->
            if (origin == null) spans.flatMap { dao.segments(it.start, it.end, null) }
            else db.imports().segments(origin).filter { it.id in fileSegments }
        }
        return RedoSelection(ranges, events, db.transcribe().exportSegments(segments.map { it.id }.distinct()), windows)
    }
    /**
     * 选中的相邻事件挨得近（间隔不超过停顿时长）、中间也没有没选的事件，就连成一段，
     * 这样一起重新整理，碎事件才能合并；否则每个事件各整理各的，碎的还是碎的。
     */
    private suspend fun joinNearby(ranges: List<RedoRange>, selected: Set<Long>, origin: Long?): List<RedoRange> {
        val gap = pauseMillis()
        val out = mutableListOf<RedoRange>()
        for (r in ranges) {
            val last = out.lastOrNull()
            if (last != null && r.start - last.end <= gap && sources(dao.events(last.end, r.start)).none { (id, ids) -> origin in ids && id !in selected })
                out[out.lastIndex] = last.copy(end = maxOf(last.end, r.end))
            else out += r
        }
        return out
    }

    /** 合并以选中事件的 ID 为边界。时间范围只用于技能卡的重建。 */
    suspend fun selectMerge(request: RedoRequest): MergeSelection {
        val memory = db.memory()
        val selected = buildList {
            for (id in request.eventIds.toSet()) {
                memory.event(id)?.let { add(it) }
            }
        }.sortedBy { it.startAt }
        if (selected.isEmpty()) return MergeSelection(emptyList(), emptyList())

        val related = LinkedHashMap<Long, TranscriptLineEntity>()
        for (line in dao.eventLines(selected.map { it.id })) {
            if (!related.containsKey(line.id)) related[line.id] = line
        }
        return MergeSelection(selected, related.values.sortedBy { it.startAt })
    }

    /** 相邻两条事件之间的最大间隔；不足两条为 0。 */
    private fun maxGap(events: List<MemoryEventEntity>): Long {
        if (events.size < 2) return 0
        var largest = Long.MIN_VALUE
        var previousEnd = events.first().endAt
        for (index in 1..events.lastIndex) {
            val current = events[index]
            largest = maxOf(largest, current.startAt - previousEnd)
            previousEnd = current.endAt
        }
        return largest
    }


    suspend fun estimate(request: RedoRequest): RedoEstimate {
        if (request.scope == RedoScope.Merge) {
            val s = selectMerge(request)
            return RedoEstimate(
                events = s.events.size, segments = 0, audioMs = 0, expiredEvents = 0, expiredSegments = 0,
                editedEvents = s.events.count { it.editedAt != null },
                etaMillis = 15_000L, costYuan = null,
                mergeLines = s.lines.size, mergeGapMillis = maxGap(s.events), mergeTooLong = false,
            )
        }
        val s = select(request)
        val available = s.segments.filter { File(it.segment.path).isFile }
        val duration = available.sumOf { (it.segment.endAt - it.segment.startAt).coerceAtLeast(0) }
        val asr = if (!request.scope.transcribes) AsrEstimate(0, 0.0) else chooser.estimate(duration, request.asr ?: chooser.lastChoice.value)
        val expired = s.events.count { event -> s.segments.none { File(it.segment.path).isFile && overlap(event.startAt, event.endAt, it.segment.startAt, it.segment.endAt) > 0 } }
        val editedLines = if (!request.scope.transcribes) 0 else s.segments.map { it.segment.id }.chunked(500).sumOf { db.transcribe().editedLineCount(it) }
        return RedoEstimate(s.events.size, s.segments.size, duration, expired, s.segments.size - available.size,
            s.events.count { it.editedAt != null }, asr.etaMillis?.let { it + if (request.scope == RedoScope.TranscribeOnly) 0 else 15_000L * s.ranges.size },
            if (request.scope == RedoScope.TranscribeOnly) asr.costYuan else null, editedLines = editedLines)
    }
    // 技能卡按引用的原话跟随重做。混合引用保留原卡，无引用的旧卡沿用手机规则。
    private suspend fun cardsFor(windows: Map<Long?, List<RedoRange>>): Map<Long?, List<SkillCardRow>> {
        if (windows.isEmpty()) return emptyMap()
        val ranges = windows.values.flatten()
        val refs = dao.cards().filter { card -> ranges.any { it.overlaps(card.at, card.endAt ?: card.at + 1) } }
            .associateWith { card -> JSONArray(card.evidenceJson).let { a -> List(a.length()) { a.optLong(it) } } }
        val lines = refs.values.flatten().distinct().chunked(400).flatMap { db.memory().refreshLines(it) }
        val origins = db.memory().originsOf(lines)
        val byLine = lines.associate { it.id to origins[it.segmentId] }
        return refs.mapNotNull { (card, ids) ->
            val sources = ids.map { byLine[it] }.distinct()
            if (sources.size > 1) return@mapNotNull null
            val origin = sources.singleOrNull()
            if (windows[origin].orEmpty().any { it.overlaps(card.at, card.endAt ?: card.at + 1) }) origin to card else null
        }.groupBy({ it.first }, { it.second })
    }

    private fun selectors(s: RedoSelection, scope: RedoScope, cards: List<SkillCardRow>): Map<String, String> = linkedMapOf<String, String>().apply {
        if (scope != RedoScope.TranscribeOnly) {
            put("memory_events", "id IN (${s.events.map { it.id }.sqlIds()})")
            put("memory_items", "eventId IN (${s.events.map { it.id }.sqlIds()})")
            put("skill_cards", "id IN (${cards.map { it.id }.sqlIds()})")
        }
        val refs = "SELECT id FROM transcript_lines WHERE segmentId IN (${s.segments.map { it.segment.id }.sqlIds()})"
        put("memory_items", "eventId IN (${s.events.map { it.id }.sqlIds()}) OR lineId IN ($refs) OR doneHintLineId IN ($refs)")
        put("transcript_lines", "segmentId IN (${s.segments.map { it.segment.id }.sqlIds()}) OR eventId IN (${s.events.map { it.id }.sqlIds()})")
        if (scope.transcribes) put("segments", "id IN (${s.segments.map { it.segment.id }.sqlIds()})")
    }

    private fun mergeSelectors(selection: MergeSelection, cards: List<SkillCardRow>): Map<String, String> {
        val chosenIds = selection.events.map { it.id }.sqlIds()
        val linkedLines = selection.lines.map { it.id }.sqlIds()
        return linkedMapOf(
            "memory_events" to "id IN ($chosenIds)",
            "memory_items" to "eventId IN ($chosenIds)",
            "transcript_lines" to "id IN ($linkedLines)",
            "skill_cards" to "id IN (${cards.map { it.id }.sqlIds()})",
        )
    }

    /** 用户点一次“重新整理”在额度明细里是一行；中断后接着跑仍是同一个任务编号。 */
    suspend fun run(id: String, request: RedoRequest, checkpoint: () -> Unit, progress: suspend (String, Float) -> Unit) =
        withContext(LedgerRun(java.util.UUID.nameUUIDFromBytes("redo:$id".encodeToByteArray()).toString(), null, RunAction.Redo)) {
            redo(id, request, checkpoint, progress)
        }

    private suspend fun redo(id: String, request: RedoRequest, checkpoint: () -> Unit, progress: suspend (String, Float) -> Unit) {
        if (request.scope == RedoScope.Merge) { runMerge(id, request, checkpoint, progress); return }
        val existing = dao.fullSnapshot()?.takeIf { it.jobId == id }
        if (existing?.applied == true) return
        val s = select(request)
        require(s.ranges.isNotEmpty()) { "所选记录已不存在" }
        val files = s.windows.keys.filterNotNull()
        check(ImportRuns.acquire(db, files)) { "这份文件正在整理，请等整理结束再重做" }
        try {
            replace(id, request, s, files, existing, checkpoint, progress)
        } finally {
            ImportRuns.release(db, files)
        }
    }

    private suspend fun replace(id: String, request: RedoRequest, s: RedoSelection, files: List<Long>,
        existing: RedoSnapshotRow?, checkpoint: () -> Unit, progress: suspend (String, Float) -> Unit) {
        var snapshot = existing
        val groupedCards = cardsFor(s.windows.filterKeys { it == null })
        val cards = groupedCards.values.flatten()
        val selectors = selectors(s, request.scope, cards).toMutableMap()
        val affectedImports = if (request.scope == RedoScope.TranscribeOnly)
            s.segments.mapNotNull { db.transcribe().originId(it.segment.id) }.distinct() else files
        if (affectedImports.isNotEmpty()) selectors["import_records"] = "id IN (${affectedImports.sqlIds()})"
        if (files.isNotEmpty()) selectors["skill_cards"] = selectors.getValue("skill_cards") +
            " OR id IN (SELECT cardId FROM import_records WHERE id IN (${files.sqlIds()}))"
        if (snapshot == null) {
            db.writeTransaction {
                checkpoint()
                val data = snapshots.capture(selectors)
                snapshot = RedoSnapshotRow(jobId = id, at = now(), payload = JSONObject().put("before", data).put("after", data).toString())
                dao.snapshot(snapshot!!)
            }
        }
        val payload = JSONObject(snapshot!!.payload)
        // 重新启动时仍用第一次快照；已转写段可从头重跑，但撤销目标不变。
        val before = payload.getJSONObject("before")
        val originalItems = before.getJSONArray("memory_items").let { a -> (0 until a.length()).map { a.getJSONObject(it).getLong("id") } }
        val trackedSelectors = selectors.toMutableMap().apply { put("memory_items", "${selectors.getValue("memory_items")} OR id IN (${originalItems.sqlIds()})") }
        suspend fun saveAfter(applied: Boolean = false) {
            payload.put("after", snapshots.capture(trackedSelectors))
            dao.snapshot(snapshot!!.copy(payload = payload.toString(), applied = applied))
        }
        if (request.scope.transcribes) {
            val available = s.segments.filter { File(it.segment.path).isFile }
            require(available.isNotEmpty()) { "原声全部过期，请选择只重新整理" }
            for ((index, row) in available.withIndex()) {
                checkpoint(); currentCoroutineContext().ensureActive()
                progress("重新转写 ${index + 1}/${available.size} 段", index.toFloat() / available.size * .65f)
                val segment = db.transcribe().findSegment(row.segment.id) ?: error("录音已删除，请重新选择")
                val source = request.asr ?: chooser.lastChoice.value
                val official = if (source == TranscribeSource.OfficialCloud)
                    OfficialAsrInvocation("redo:$id:${segment.id}", chosen = true) else null
                try {
                    val run = currentCoroutineContext()[LedgerRun]
                        ?.named(if (db.transcribe().originId(segment.id) != null) "import_asr" else null) ?: EmptyCoroutineContext
                    val result = if (official != null)
                        withContext(official + run) { recognize(segment, source) }
                    else recognize(segment, source)
                    currentCoroutineContext().ensureActive(); checkpoint()
                    db.writeTransaction {
                        checkpoint()
                        check(snapshots.unchanged(payload.getJSONObject("after"))) { "记录已被修改，请重新重做" }
                        check(db.transcribe().findSegment(segment.id) != null) { "录音已删除" }
                        val lines = result.sentences.map { line ->
                            val start = segment.startAt + line.startMillis; val end = segment.startAt + line.endMillis
                            val old = row.lines.maxByOrNull { overlap(start, end, it.startAt, it.endAt) }
                            TranscriptLineEntity(segmentId = segment.id, startAt = start, endAt = end, text = line.text,
                                speakerTag = line.speakerTag, originalText = line.originalText, eventId = old?.eventId,
                                // 重转写不自动让常规整理再次产出事件；明确重新整理时才替换。
                                digestedAt = old?.digestedAt ?: now())
                        }
                        db.transcribe().completeRedo(db.transcribe().segment(segment.id).copy(status = if (lines.isEmpty()) "Empty" else "Done", completedAt = now(),
                            error = null, nextRetryAt = null, firstFailedAt = null, voiceprintProcessedAt = if (segment.separateSpeakers == false) now() else null), lines, now())
                        saveAfter()
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: AsrException) {
                    db.writeTransaction {
                        check(snapshots.unchanged(payload.getJSONObject("after"))) { "记录已被修改，请重新重做" }
                        val attempts = segment.attempts + 1
                        db.transcribe().findSegment(segment.id)?.let { db.transcribe().update(it.copy(status = if (e.type == AsrError.Audio) "Abandoned" else "Failed",
                            attempts = attempts, error = e.type.human, firstFailedAt = it.firstFailedAt ?: now(),
                            redoPending = true, asrSource = source.name, logId = official?.requestId ?: it.logId,
                            nextRetryAt = TranscribePolicy.retryAt(e.type, attempts, now()))) }
                        saveAfter()
                    }
                    throw e
                }
            }
            try { identify(available.map { it.segment.id }) }
            finally { withContext(NonCancellable) { db.writeTransaction {
                check(snapshots.unchanged(payload.getJSONObject("after"), voiceprint = true)) { "记录已被修改，请重新重做" }
                saveAfter()
            } } }
        }
        checkpoint(); currentCoroutineContext().ensureActive()
        if (request.scope == RedoScope.TranscribeOnly) {
            db.writeTransaction { checkpoint(); saveAfter(true) }; return
        }
        progress("重新整理", .7f)
        val selectedIds = s.events.map { it.id }.toSet()
        val candidates = (db.transcribe().exportSegments(s.segments.map { it.segment.id }).flatMap { it.lines } + dao.eventLines(selectedIds.toList()))
            .distinctBy { it.id }.filter { it.eventId == null || it.eventId in selectedIds }.sortedBy { it.startAt }
        val origins = db.memory().originsOf(candidates)
        val seenLines = mutableSetOf<Long>()
        val generator = if (files.isEmpty()) null else importSummary(request.llmPresetId)
        val sessions = files.map { file ->
            checkpoint()
            val row = requireNotNull(db.imports().get(file))
            val speech = db.imports().availableLines(file)
            check(speech.isNotEmpty()) { "请在专题中重新整理这份录音" }
            val hidden = speech.map { it.segmentId }.distinct().chunked(400).flatMap { db.transcribe().unseparated(it) }.toSet()
            FileRedo(row, speech, requireNotNull(generator).generate(row, speech, hidden))
        }
        val batches = s.windows.filterKeys { it == null }.flatMap { (origin, spans) ->
            val own = candidates.filter { it.segmentId in origins && origins[it.segmentId] == origin }
            spans.flatMap { range -> DigestRunner.batches(own.filter { range.overlaps(it.startAt, it.endAt) && seenLines.add(it.id) }) }
        }
        val lines = batches.flatten()
        require(lines.isNotEmpty() || sessions.isNotEmpty()) { "这些时间段没有可整理的原话" }
        // 用户每点一次重新整理是一个新任务；任务中断后自动接着跑、拆批重试都沿用这次的编号。
        suspend fun digestWithRetry(batch: List<TranscriptLineEntity>, task: String): List<RedoDigest> {
            checkpoint(); currentCoroutineContext().ensureActive()
            return try {
                listOf(withContext(LlmSplitsOnSlow + BillingTask(task)) { digest(batch, request.llmPresetId) })
            } catch (e: LlmException) {
                if (e.type != LlmError.Format) throw e
                val (first, second) = splitForRetry(batch) ?: throw e
                // 保持两半的时间顺序，供后面的事件与条目 ID 按原偏移量拼接。
                digestWithRetry(first, BillingTask.part(task, 0)) + digestWithRetry(second, BillingTask.part(task, 1))
            }
        }
        // 一天的内容会分成很多批，每批更新一次进度，免得停在 70% 像卡住
        val parts = batches.flatMapIndexed { index, batch ->
            checkpoint()
            if (batches.size > 1) progress("重新整理 ${index + 1}/${batches.size}", .7f + .25f * index / batches.size)
            digestWithRetry(batch, billingTask(id, batch.first().id))
        }
        var events = parts.flatMap { it.events }
        val oldOrigins = sources(s.events)
        val lineOrigins = lines.associate { it.id to origins[it.segmentId] }
        val eventOrigins = events.map { (_, ids) -> lineOrigins[ids.firstOrNull()] }
        val starred = s.events.filter { it.starred }.mapNotNull { old ->
            events.indices.filter { eventOrigins[it] in oldOrigins[old.id].orEmpty() }
                .maxByOrNull { i -> overlap(old.startAt, old.endAt, events[i].first.startAt, events[i].first.endAt) }
            ?.takeIf { i -> overlap(old.startAt, old.endAt, events[i].first.startAt, events[i].first.endAt) > 0 } }.toSet()
        events = events.mapIndexed { i, pair -> pair.first.copy(starred = i in starred, starredAt = if (i in starred) now() else null) to pair.second }
        val newCards = groupedCards.flatMap { (origin, group) ->
            regenerate(group.filterNot { it.manual }, events.filterIndexed { i, _ -> eventOrigins[i] == origin },
                lines.filter { lineOrigins[it.id] == origin })
        }
        checkpoint(); currentCoroutineContext().ensureActive()
        commitReplace(
            payload = payload, snapshotRow = snapshot!!, trackedSelectors = trackedSelectors, originalItems = originalItems,
            oldEvents = s.events.filter { oldOrigins[it.id] == listOf(null) }, sessions = sessions,
            newEvents = events, itemsFor = { ids ->
                var offset = 0
                parts.flatMap { part -> part.items(ids.subList(offset, offset + part.events.size)).also { offset += part.events.size } }
            },
            sameSource = { old, index -> eventOrigins[index] in oldOrigins[old].orEmpty() },
            participatingLines = lines, cards = cards, newCards = newCards, checkpoint = checkpoint,
        )
        for (file in files) generator?.checkpoints?.remove(file)
    }

    private fun billingTask(job: String, firstLine: Long) =
        java.util.UUID.nameUUIDFromBytes("redo:$job:$firstLine".encodeToByteArray()).toString()

    private data class FileRedo(val record: ImportRecordRow, val lines: List<TranscriptLineEntity>, val output: TopicOutput?)

    /** 先保存可撤销的旧数据。只有模型返回单条事件，才进入原子替换。 */
    private suspend fun runMerge(id: String, request: RedoRequest, checkpoint: () -> Unit, progress: suspend (String, Float) -> Unit) {
        val saved = dao.fullSnapshot()?.takeIf { it.jobId == id }
        if (saved?.applied == true) return

        val selection = selectMerge(request)
        val (events, lines) = selection
        require(events.size >= 2) { "至少选两件事才能合并" }
        require(maxGap(events) < MERGE_MAX_GAP_MS) { "选中的事相隔太久，只能合并前后挨着的事" }
        require(lines.isNotEmpty()) { "这些事没有可合并的原话" }
        require(db.memory().singleOrigin(lines)) { "只能合并同一来源的事件" }

        val first = minOf(events.first().startAt, lines.first().startAt)
        val last = maxOf(events.maxOf { it.endAt }, lines.maxOf { it.endAt })
        val span = RedoRange(first, last)
        val origin = db.transcribe().originId(lines.first().segmentId)
        val cards = cardsFor(mapOf(origin to listOf(span)))[origin].orEmpty()
        val affected = mergeSelectors(selection, cards)
        val snapshot = saved ?: db.writeTransaction {
            checkpoint()
            val contents = snapshots.capture(affected)
            val initial = JSONObject().apply {
                put("before", contents)
                put("after", contents)
            }
            RedoSnapshotRow(jobId = id, at = now(), payload = initial.toString()).also { dao.snapshot(it) }
        }
        val payload = JSONObject(snapshot.payload)
        val itemRows = payload.getJSONObject("before").getJSONArray("memory_items")
        val originalItems = List(itemRows.length()) { itemRows.getJSONObject(it).getLong("id") }
        val trackedSelectors = affected + ("memory_items" to
            "${affected.getValue("memory_items")} OR id IN (${originalItems.sqlIds()})")

        progress("合并中", .3f)
        val merged = withContext(BillingTask(billingTask(id, 0))) { merge(events, lines, request.llmPresetId) }.events.singleOrNull()
        requireNotNull(merged) { "模型没能合成一条，请再试一次" }
        checkpoint()
        currentCoroutineContext().ensureActive()

        val inheritedStar = events.any { it.starred }
        val replacements = listOf(merged.first.copy(
            starred = inheritedStar,
            starredAt = if (inheritedStar) now() else null,
        ) to merged.second)
        val contextSegments = dao.segments(span.start, span.end, origin).map { it.id }
        val context = db.transcribe().exportSegments(contextSegments).asSequence()
            .flatMap { it.lines.asSequence() }.distinctBy { it.id }.sortedBy { it.startAt }.toList()
        val candidateCards = regenerate(cards.filterNot { it.manual }, replacements, context)

        checkpoint()
        currentCoroutineContext().ensureActive()
        commitReplace(
            payload = payload, snapshotRow = snapshot, trackedSelectors = trackedSelectors, originalItems = originalItems,
            oldEvents = events, newEvents = replacements, itemsFor = { emptyList() }, keepAllItems = true,
            participatingLines = lines, cards = cards, newCards = candidateCards, checkpoint = checkpoint,
        )
    }

    /**
     * 提交一次"用新事件替换旧事件"：删旧事件、把原话行改指新事件、写提取项、
     * 保留用户已确认的状态、重建技能卡。重做与合并共用这一段。
     */
    private suspend fun commitReplace(
        payload: JSONObject,
        snapshotRow: RedoSnapshotRow,
        trackedSelectors: Map<String, String>,
        originalItems: List<Long>,
        oldEvents: List<MemoryEventEntity>,
        newEvents: List<Pair<MemoryEventEntity, List<Long>>>,
        itemsFor: (List<Long>) -> List<MemoryItemEntity>,
        participatingLines: List<TranscriptLineEntity>,
        cards: List<SkillCardRow>,
        newCards: List<SkillCardRow>,
        checkpoint: () -> Unit,
        sameSource: (Long, Int) -> Boolean = { _, _ -> true },
        /** 合并：旧事件的提取项全部原样保留、改挂到新事件，不重新生成 */
        keepAllItems: Boolean = false,
        sessions: List<FileRedo> = emptyList(),
    ) {
        val oldIds = oldEvents.map { it.id }
        db.writeTransaction {
            checkpoint()
            check(snapshots.unchanged(payload.getJSONObject("after"))) { "记录已被修改，请重新选择后重做" }
            val preserved = dao.items(oldIds).filter { old ->
                keepAllItems || old.deleted || old.editedAt != null ||
                    ((old.category == "待办" || old.category == "约定") &&
                        (old.status == "Accepted" || old.status == "Done" || old.status == "Ignored"))
            }
            // 保留条目先解除旧事件外键；避免删除事件时级联删除用户状态。
            preserved.forEach { dao.item(it.copy(eventId = null)) }
            db.writeSql("UPDATE transcript_lines SET eventId = NULL WHERE eventId IN (${oldIds.sqlIds()})")
            db.writeSql("DELETE FROM memory_events WHERE id IN (${oldIds.sqlIds()})")
            val previousByLine = participatingLines.associate { it.id to it.eventId }
            val corrections = mutableMapOf<Long, Map<String, String>>()
            val ids = newEvents.mapIndexed { index, (event, refs) ->
                val sources = refs.mapNotNull { previousByLine[it] }.toSet()
                val previous = oldEvents.filter { sameSource(it.id, index) && (it.id in sources || sources.isEmpty() &&
                    overlap(it.startAt, it.endAt, event.startAt, event.endAt) > 0) }
                val updated = event.withPeopleEdits(previous)
                db.memory().insertEvent(updated).also { id ->
                    if (updated.peopleEditsJson != null) corrections[id] = updated.nameChanges()
                    db.memory().assignLines(refs, id)
                }
            }
            val incoming = itemsFor(ids).map { it.correctWho(corrections[it.eventId]) }.filterNot { it.hasOtherTodoOwner() }
            // 沿用 saveDigest 的保护规则：同类别、同原话/同旧事件或相同文本不重复生成。
            val sourceEvents = participatingLines.associate { it.id to it.eventId }
            val byId = ids.withIndex().associate { it.value to it.index }
            val kept = incoming.filterNot { fresh -> preserved.any { old ->
                (byId[fresh.eventId]?.let { index -> old.eventId?.let { sameSource(it, index) } } != false) &&
                (old.category == fresh.category || old.category in setOf("待办", "约定", "备忘") && fresh.category in setOf("待办", "约定", "备忘")) &&
                    (old.content.trim() == fresh.content.trim() || fresh.lineId != null && fresh.lineId == old.lineId ||
                        old.eventId != null && (sourceEvents[fresh.lineId] == old.eventId || fresh.lineId == null))
            } }
            db.memory().insertItems(distinctDigestItems(kept))
            preserved.forEach { old ->
                val event = oldEvents.find { it.id == old.eventId }
                val target = event?.let { e -> newEvents.indices.filter { sameSource(e.id, it) }
                    .maxByOrNull { i -> overlap(e.startAt, e.endAt, newEvents[i].first.startAt, newEvents[i].first.endAt) } }
                dao.item(old.copy(eventId = target?.let { ids[it] }))
            }
            db.memory().markDigested(participatingLines.map { it.id }, now())
            val retainedCards = cards.filter { it.manual || it.editedValuesJson != null || it.phoneNotificationPending }
            val retainedIds = retainedCards.map { it.id }.toSet()
            db.writeSql("DELETE FROM skill_cards WHERE id IN (${cards.filterNot { it.id in retainedIds }.map { it.id }.sqlIds()})")
            val cardIds = newCards.filterNot { fresh -> retainedCards.any { (it.manual || it.phoneNotificationPending && it.editedValuesJson == null) &&
                it.skillId == fresh.skillId && (it.entity == fresh.entity || overlap(it.at, it
                .endAt ?: it.at + 1, fresh.at, fresh.endAt ?: fresh.at + 1) > 0) } }.map { db.skills().save(it.copy(id = 0)) }
            // 提交后按新旧 ID 并集记录，撤销只触碰这些行，不吞掉后来新增的录音/事件。
            val fileEvents = mutableListOf<Long>()
            val fileCards = mutableListOf<Long>()
            for ((record, speech, output) in sessions) {
                check(db.imports().get(record.id) == record && db.imports().availableLines(record.id) == speech) { "导入原话已变化，请重新选择" }
                db.replaceImport(record.copy(revision = record.revision + 1, speakersReady = true, error = null), speech, output, now)
                fileEvents += db.imports().availableLines(record.id).mapNotNull { it.eventId }.distinct()
                db.imports().get(record.id)?.cardId?.let(fileCards::add)
            }
            val afterSelectors = trackedSelectors.toMutableMap()
            afterSelectors["memory_events"] = trackedSelectors.getValue("memory_events") + " OR id IN (${(ids + fileEvents).sqlIds()})"
            afterSelectors["memory_items"] = "eventId IN (${(ids + fileEvents).sqlIds()}) OR id IN (${(preserved.map { it.id } + originalItems).sqlIds()})"
            afterSelectors["skill_cards"] = "id IN (${(cardIds + retainedIds + fileCards).sqlIds()})"
            payload.put("after", snapshots.capture(afterSelectors))
            dao.snapshot(snapshotRow.copy(payload = payload.toString(), applied = true))
        }
    }

    suspend fun undo(id: String): Result<Unit> = try {
        db.writeTransaction {
            val row = dao.fullSnapshot() ?: error("撤销快照已失效")
            check(row.jobId == id && now() - row.at < 86_400_000) { "只能撤销一天内最近一次重做" }
            val payload = JSONObject(row.payload); val after = payload.getJSONObject("after"); val before = payload.getJSONObject("before")
            check(snapshots.unchanged(after)) { "记录在重做后又有变化，无法安全撤销" }
            snapshots.keepCurrentPhoneQueue(before)
            snapshots.delete(after)
            snapshots.restore(before)
            dao.clear()
        }
        Result.success(Unit)
    } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }
}
