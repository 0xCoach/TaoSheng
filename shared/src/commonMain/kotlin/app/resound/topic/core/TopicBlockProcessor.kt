package app.resound.topic.core

import app.resound.diagnostics.FailureNotes
import app.resound.digest.core.TranscriptLineData
import app.resound.official.LedgerRun
import app.resound.official.RunAction
import app.resound.topic.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json

class TopicStalledException : IllegalStateException("专题整理已 30 分钟没有进展，请重试失败块")
data class TopicBlockRun(val waiting: Boolean, val results: List<TopicBlockResult> = emptyList(), val summary: TopicBlockSummary? = null) {
    val acceptedIds get() = results.flatMap { it.lineIds }.distinct()
    val items get() = (summary?.takeIf { it.event != null }?.items ?: results.flatMap { it.items }).groupBy { listOf(it.category, it.content, it.dueText, it.who) }
        .values.map { group -> group.firstOrNull { !it.attributionUncertain } ?: group.first() }
    fun event(g: TopicGroup, now: () -> Long): app.resound.digest.core.MemoryEventData {
        val finalSummary = requireNotNull(summary)
        finalSummary.event?.let { return TopicGenerationRules.synthesize(g, listOf(it), acceptedIds.size, acceptedIds.size, "", now) }
        val merged = TopicGenerationRules.synthesize(g, results.flatMap { it.events }, acceptedIds.size, acceptedIds.size, "", now)
        val missing = finalSummary.text.substringAfter("\n\n未整理时段：", "")
        return merged.copy(summary = merged.summary + if (missing.isBlank()) "" else "\n\n未整理时段：$missing")
    }
}

/**
 * 一轮快照处理。请求成功即落盘；每块只保留当前指纹，源变化不会清空其他块。
 * 各块互不依赖彼此的整理结果（前情取上一块的原话），所以最多 [PARALLEL] 块同时请求；检查点的读改写都在锁内完成。
 */
private class BlockCancelled(val original: CancellationException) : Exception(original.message)
private class BlockWork(val block: TopicBlock, val speech: List<TranscriptLineData>, val previous: List<TranscriptLineData>,
    val marks: List<app.resound.marks.MarkRow>, val fp: String, val cache: TopicBlockCache)

class TopicBlockProcessor(
    private val id: Long, private val store: TopicCheckpointStore, private val generator: TopicBlockGenerator,
    private val hash: (String) -> String, private val classify: (Throwable) -> TopicFailure,
    private val pause: suspend (Long) -> Unit, private val now: () -> Long,
    private val clockText: (Long) -> String,
) {
    /** 官方服务每个账户同时最多 3 个请求，转写与日常整理也要用，专题只占 2 个。 */
    companion object { const val PARALLEL = 2; private val FILE_KINDS = setOf("call", "meeting", "training") }
    private var state = TopicCheckpoint(format = 3)
    private val lock = Mutex()
    private suspend fun save(value: TopicCheckpoint) { store.write(id, value); state = value }
    /** 并发阶段改检查点一律走这里：在锁内基于最新状态计算再写盘，不会互相覆盖。 */
    private suspend fun update(change: (TopicCheckpoint) -> TopicCheckpoint) = lock.withLock { save(change(state)) }
    private fun session(index: Int?, fingerprint: String) = TopicProcessingSession(id, fingerprint, object : TopicCheckpointStore {
        override fun observe(id: Long): Flow<TopicProgress> = store.observe(id)
        override suspend fun read(id: Long) = TopicCheckpoint(fingerprint,
            if (index == null) state.summaryEntries else state.blocks.getValue(index).entries)
        override suspend fun write(id: Long, value: TopicCheckpoint) = update { st ->
            val updated = if (index == null) st.copy(summaryEntries = value.entries) else st.copy(blocks = st.blocks +
                (index to st.blocks.getValue(index).copy(entries = value.entries)))
            updated.copy(progress = updated.progress.copy(phase = value.progress.phase))
        }
        override suspend fun remove(id: Long) = error("块内请求不能删除专题")
    }, hash, classify, pause)
    private suspend fun progress(blocks: List<TopicBlock>, waits: Map<Int, TopicBlockReadiness>, network: Boolean, ended: Boolean) {
        val notes = blocks.map { b -> val cache = state.blocks[b.index] ?: TopicBlockCache("", b.ranges)
            TopicBlockNote(b.index, b.ranges, cache.state, cache.result?.notes.orEmpty(), cache.error ?: waits[b.index]?.takeUnless { it.ready }?.reason)
        }
        val pending = waits.filter { state.blocks[it.key]?.state == TopicBlockState.Waiting }.values
        val transcribe = pending.flatMap { it.transcribeIds }.toSet().size
        val voices = pending.filter { !it.ready && it.transcribeIds.isEmpty() && !it.recording }.flatMap { it.voiceprintIds }.toSet().size
        val waiting = pending.isNotEmpty()
        val stalled = ended && waiting && TopicBlocks.stalled(state.progress, now())
        val reason = when {
            transcribe > 0 -> "还有 $transcribe 段未成功转写"
            pending.any { it.recording } -> "录音仍未落盘"
            voices > 0 -> "还有 $voices 段等待认人"
            network -> "等待网络连接"
            else -> "等待剩余时间块"
        }
        val done = notes.count { it.state == TopicBlockState.Done }
        // 只报告连续完成的会议位置，避免跳过一个缺块后误报已全部覆盖。
        val until = notes.takeWhile { it.state == TopicBlockState.Done }.lastOrNull()?.ranges?.lastOrNull()?.endAt
        save(state.copy(progress = state.progress.copy(blocksTotal = blocks.size, blocksDone = done,
            blocksFailed = notes.count { it.state == TopicBlockState.Failed }, waitingTranscribe = transcribe,
            waitingVoiceprint = voices, waitingNetwork = network, organizedUntil = until, blockNotes = notes,
            notes = notes.filter { it.text.isNotBlank() }.associate { "整理纪要:${it.index}" to it.text },
            completed = done, total = blocks.size, stalledReason = reason.takeIf { stalled },
            title = TopicGenerationRules.eventTitle(blocks.flatMap { b -> state.blocks[b.index]?.result?.events.orEmpty() })
                ?: blocks.firstNotNullOfOrNull { b -> state.blocks[b.index]?.result?.extract?.sections?.firstOrNull()?.title },
            phase = if (waiting) reason else state.progress.phase)))
    }
    private suspend fun <T : Any> bounded(block: suspend () -> T): T {
        val left = TopicBlocks.STALL - (now() - state.progress.lastProgressAt)
        if (left <= 0) throw TopicStalledException()
        return withTimeoutOrNull(left) { block() } ?: throw TopicStalledException()
    }
    suspend fun run(g: TopicGroup, lines: List<TranscriptLineData>, segments: List<TopicBlockSegment>,
        recording: (TopicBlock) -> Boolean, network: Boolean, todoContext: suspend () -> String,
        marks: (TopicBlock) -> List<app.resound.marks.MarkRow> = { emptyList() }, unseparated: Set<Long> = emptySet(),
        onWork: suspend () -> Unit = {}): TopicBlockRun {
        val ended = !TopicBlocks.active(g.row.status)
        val blocks = TopicBlocks.timeline(g, now())
        state = store.read(id)?.takeIf { it.format == 3 } ?: TopicCheckpoint(format = 3, progress = TopicProgress(lastProgressAt = now()))
        if (state.ledgerRun.isEmpty() || state.redo) save(state.copy(ledgerRun = LedgerRun.newId(), ledgerRedo = state.redo))
        // 在“重新整理”任务里处理文件时，归到那次任务；否则用检查点里的编号，重启后续做仍是同一行。
        val ledger = (currentCoroutineContext()[LedgerRun] ?: LedgerRun(state.ledgerRun, null, if (state.ledgerRedo) RunAction.Redo else RunAction.Manual))
            .named(if (generator.file) "import_" + g.row.kind.lowercase().takeIf { it in FILE_KINDS }.let { it ?: "normal" } else null)
        val complete = segments.filter { it.status in TopicBlocks.terminal }.map { it.id }.toSet()
        val newlyEnded = ended && state.endedAt == null
        val progressed = (complete - state.completedSegments).isNotEmpty() || newlyEnded
        save(state.copy(revision = g.row.revision, completedSegments = complete,
            endedAt = if (ended) state.endedAt ?: now() else null,
            blocks = state.blocks.filterKeys { index -> blocks.any { it.index == index } },
            progress = state.progress.copy(lastProgressAt = if (progressed) now() else state.progress.lastProgressAt, error = null)))
        val waits = linkedMapOf<Int, TopicBlockReadiness>()
        val work = mutableListOf<BlockWork>()
        var failure: Exception? = null
        var previous = emptyList<TranscriptLineData>()
        val speeches = blocks.associate { b -> b.index to lines.filter { b.contains(it.startAt) } }
        val fingerprints = blocks.mapIndexed { i, b -> val speech = speeches.getValue(b.index)
            val before = if (i == 0) emptyList() else speeches.getValue(blocks[i - 1].index).takeLast(3)
            b.index to TopicBlocks.fingerprint(g, b, speech, before, generator.promptKey(g), generator.words(g),
                TopicGenerationRules.context(g, speech) + app.resound.marks.MarkPrompt.context(marks(b), speech, true), hash) }.toMap()
        if (state.redo) {
            // 用户点了重新整理：改过内容的只重做受影响的段，其余沿用；什么都没改说明是对结果不满意，整场重来。
            val changed = blocks.any { b -> state.blocks[b.index].let { it == null || it.state != TopicBlockState.Done || it.fingerprint != fingerprints[b.index] } }
            save(if (changed) state.copy(redo = false) else state.copy(redo = false, blocks = emptyMap(), summaryKey = "", summary = null, summaryEntries = emptyMap()))
        }
        for (block in blocks) {
            val speech = speeches.getValue(block.index)
            val fp = fingerprints.getValue(block.index)
            val old = state.blocks[block.index]
            val cached = old?.takeIf { it.fingerprint == fp } ?: TopicBlockCache(fp, block.ranges,
                state = if (state.skipWaiting && old?.state == TopicBlockState.Skipped) TopicBlockState.Skipped else TopicBlockState.Waiting,
                error = old?.error?.takeIf { state.skipWaiting && old.state == TopicBlockState.Skipped },
                // 原话只动了一处时，同一块里没受影响的请求仍直接用上次的回答，不重复请求。
                voiceprintWaitAt = old?.voiceprintWaitAt, entries = old?.entries.orEmpty())
            save(state.copy(blocks = state.blocks + (block.index to cached)))
            var readiness = TopicBlocks.readiness(block, segments, recording(block), cached.voiceprintWaitAt, now())
            if (block.closed && !readiness.recording && readiness.transcribeIds.isEmpty() && readiness.voiceprint > 0 && cached.voiceprintWaitAt == null) {
                save(state.copy(blocks = state.blocks + (block.index to cached.copy(voiceprintWaitAt = now()))))
                readiness = TopicBlocks.readiness(block, segments, false, now(), now())
            }
            waits[block.index] = readiness
            val cache = state.blocks.getValue(block.index)
            if (cache.state == TopicBlockState.Done && readiness.transcribeIds.isEmpty() && !readiness.recording || cache.state in setOf(TopicBlockState.Failed, TopicBlockState.Skipped)) {
                previous = speech.takeLast(3); continue
            }
            if (!readiness.ready || !network) {
                val skipped = ended && state.skipWaiting
                save(state.copy(blocks = state.blocks + (block.index to cache.copy(
                    state = if (skipped) TopicBlockState.Skipped else TopicBlockState.Waiting,
                    result = null, error = if (skipped) (if (!network) "等待网络连接" else readiness.reason) else null))))
                previous = speech.takeLast(3); continue
            }
            work += BlockWork(block, speech, previous, marks(block), fp, cache)
            previous = speech.takeLast(3)
        }
        if (work.isNotEmpty()) {
            // 等待转写阶段不算整理超时；首次真正开始/恢复整理时建立整理计时。
            if (state.generationStartedAt == null) save(state.copy(generationStartedAt = now(), progress = state.progress.copy(lastProgressAt = now())))
            onWork()
            val gate = Semaphore(PARALLEL)
            // 某块的请求自己抛出取消时，要让整轮一起停（与串行时一致），不能只悄悄取消这一块。
            try { coroutineScope { for (w in work) launch { try { gate.withPermit {
                try {
                    val frozen = w.cache.todoContext ?: todoContext()
                    update { st -> st.copy(blocks = st.blocks + (w.block.index to st.blocks.getValue(w.block.index).copy(todoContext = frozen))) }
                    val requests = session(w.block.index, w.fp); requests.begin()
                    val result = withContext(ledger.part(w.block.index + 1, blocks.size)) {
                        bounded { generator.block(g, w.speech, w.previous, frozen, w.marks, unseparated, requests) }
                    }
                    requests.prune()
                    update { st -> st.copy(blocks = st.blocks + (w.block.index to st.blocks.getValue(w.block.index).copy(
                        state = TopicBlockState.Done, result = result, error = null)),
                        progress = st.progress.copy(lastProgressAt = now(), finished = false)) }
                } catch (e: TopicStalledException) { throw e }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    FailureNotes.record("topic/core/TopicBlockProcessor:block", e)
                    if (generator.file) lock.withLock {
                        if (failure == null || classify(e).kind == TopicFailureKind.Permanent) failure = e
                    }
                    update { st -> st.copy(blocks = st.blocks + (w.block.index to st.blocks.getValue(w.block.index).copy(
                        state = TopicBlockState.Failed, result = null, error = classify(e).message))) }
                }
                lock.withLock { progress(blocks, waits, !network, ended) }
            } } catch (e: CancellationException) { if (currentCoroutineContext().isActive) throw BlockCancelled(e) else throw e } } } }
            catch (e: BlockCancelled) { throw e.original }
        }
        progress(blocks, waits, !network, ended)
        val waiting = state.blocks.values.any { it.state == TopicBlockState.Waiting }
        val awaitingSpeech = waits.any { (index, ready) -> state.blocks[index]?.state == TopicBlockState.Waiting && !ready.ready }
        if (ended && !awaitingSpeech && !network && TopicBlocks.stalled(state.progress, now())) throw TopicStalledException()
        if (!ended || waiting) {
            // 会后等待窗口单独计时；新转写或完成块才推进 lastProgressAt。
            save(state.copy(generationStartedAt = null))
            return TopicBlockRun(waiting = waiting || !ended)
        }
        val results = blocks.mapNotNull { state.blocks[it.index]?.result }
        // 已标明时段的拒收也有完整块结果，缺块或漏句仍不得发布。
        if (generator.file) {
            failure?.let { throw it }
            check(results.size == blocks.size && results.all { it.extract != null })
            check(results.flatMap { it.lineIds } == lines.map { it.id })
        }
        if (results.isEmpty() && state.blocks.values.any { it.state == TopicBlockState.Failed } && !state.skipWaiting)
            throw TopicException("全部时间块整理失败，请重试失败块")
        val missing = state.progress.blockNotes.filter { it.state != TopicBlockState.Done }.flatMap { note ->
            note.ranges.map { "${clockText(it.startAt)}–${clockText(it.endAt)} 这段没整理（${note.reason ?: "未完成"}）" }
        }.joinToString("\n")
        val summaryKey = hash(blocks.joinToString("|") { b -> state.blocks.getValue(b.index).let {
            if (it.state == TopicBlockState.Skipped) "skipped:${it.ranges}:${it.error}" else
                "${it.fingerprint}:${it.state}:${hash(Json.encodeToString(TopicBlockResult.serializer(), it.result ?: TopicBlockResult()))}:${it.error}"
        } })
        if (state.summaryKey != summaryKey) save(state.copy(summaryKey = summaryKey, summary = null,
            progress = state.progress.copy(finished = false)))
        val summary = state.summary?.let { Json.decodeFromString<TopicBlockSummary>(it) } ?: run {
            if (!network) return TopicBlockRun(true)
            if (state.generationStartedAt == null) save(state.copy(generationStartedAt = now(), progress = state.progress.copy(lastProgressAt = now())))
            onWork()
            val requests = session(null, summaryKey); requests.begin()
            val generated = withContext(ledger.summary()) { bounded { generator.summarize(g, results, missing, requests) } }
            requests.prune()
            save(state.copy(summary = Json.encodeToString(TopicBlockSummary.serializer(), generated),
                progress = state.progress.copy(lastProgressAt = now(), phase = "汇总完成")))
            generated
        }
        return TopicBlockRun(false, results, summary)
    }
    suspend fun finish(source: String = "") = save(state.copy(source = source, progress = state.progress.copy(finished = true, phase = "已完成", error = null)))
}
