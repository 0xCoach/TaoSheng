package app.resound.privacy

import app.resound.diagnostics.FailureNotes

import app.resound.data.PrivacyFileCleanup
import app.resound.transcribe.SegmentDeleter

import app.resound.data.writeTransaction
import app.resound.data.CaptureDatabase
import app.resound.data.SegmentEntity
import app.resound.data.TranscriptLineEntity
import app.resound.screentime.GapCode
import app.resound.screentime.SCREEN_SOURCE
import app.resound.screentime.ScreenCoverageGapRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** 数据库先原子删除，提交成功后才清文件；回顾和问问历史保持原样。 */
class RoomPrivacyActions(
    private val db: CaptureDatabase,
    private val discardRecording: suspend () -> Unit = {},
    private val recentFiles: suspend (Long, Long, suspend () -> ForgetResult) -> ForgetResult = { _, _, block -> block() },
    private val voiceprintGuard: suspend (suspend () -> ForgetResult) -> ForgetResult = { block -> block() },
    private val removeFeatures: (SegmentEntity, List<TranscriptLineEntity>) -> Unit = { _, _ -> },
    private val diagnostic: (String) -> Unit = { android.util.Log.w("Privacy", it); Unit },
    private val scheduleCleanup: () -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    private val archiveFiles: suspend (Long,Long,suspend (List<String>) -> ForgetResult) -> ForgetResult = { _,_,block -> block(emptyList()) },
    private val onErased: suspend () -> Unit = {},
    private val recordingPrivacy: suspend (List<Long>, suspend () -> ForgetResult) -> ForgetResult = { _, block -> block() },
    private val draftPrivacy: suspend (suspend () -> ForgetResult) -> ForgetResult = { it() },
    private val dropDrafts: (List<Pair<Long, Long>>) -> Unit = {},
) : PrivacyActions, SegmentDeleter {
    private val gate = Mutex()
    private val dao = db.privacy()
    private val requests = mutableMapOf<Long, CompletableDeferred<ForgetResult>>()
    private val progress = MutableStateFlow<Map<Long, EventDeletionPhase>>(emptyMap())
    val eventProgress = progress.asStateFlow()

    override suspend fun deleteRecent(minutes: Int): ForgetResult {
        require(minutes > 0)
        return deleting {
            val until = now()
            val from = PrivacyRules.recentStart(minutes, until)
            discardRecording()
            archiveFiles(from,until) { extra -> recentFiles(from, until) { erase(screenRange = from to until, extraFiles = extra) { dao.recent(from, until) } } }
        }
    }

    override suspend fun deleteRange(fromMillis: Long, untilMillis: Long): ForgetResult {
        PrivacyRules.validateRange(fromMillis, untilMillis)
        return deleting {
            if (PrivacyRules.discardRecording(untilMillis, now())) discardRecording()
            archiveFiles(fromMillis,untilMillis) { extra -> recentFiles(fromMillis, untilMillis) {
                erase(screenRange = fromMillis to untilMillis, extraFiles = extra) { dao.recent(fromMillis, untilMillis) }
            } }
        }
    }

    /** Full local erasure uses the same durable privacy path, including archive-only recordings. */
    suspend fun deleteAll(): ForgetResult = deleteRange(Long.MIN_VALUE,Long.MAX_VALUE)

    override suspend fun previewRange(fromMillis: Long, untilMillis: Long): ForgetPreview = withContext(Dispatchers.IO) {
        dao.recent(fromMillis, untilMillis).let { rows -> ForgetPreview(rows.size, rows.sumOf { (it.endAt - it.startAt).coerceAtLeast(0) }) }
    }

    override suspend fun forgetEvent(eventId: Long): ForgetResult = withContext(Dispatchers.IO + NonCancellable) {
        val completion = CompletableDeferred<ForgetResult>()
        val existing = synchronized(requests) {
            val pending = requests[eventId]
            if (pending == null) requests[eventId] = completion
            pending
        }
        if (existing != null) return@withContext existing.await()
        var phase = EventDeletionPhase.Waiting
        var at = android.os.SystemClock.elapsedRealtime()
        fun record(next: EventDeletionPhase? = null) {
            val current = android.os.SystemClock.elapsedRealtime()
            // 只记阶段与耗时，不记录事件 ID、路径或原话。
            android.util.Log.i("PrivacyDelete", "phase=${phase.name} elapsed_ms=${current - at}")
            if (next != null) { phase = next; at = current; progress.update { it + (eventId to next) } }
        }
        progress.update { it + (eventId to phase) }
        try {
            val result = deleting { erase(eventId, onStage = { record(it) }) { dao.eventSegments(eventId) } }
            completion.complete(result)
            result
        } catch (e: Throwable) {
            completion.completeExceptionally(e)
            throw e
        } finally {
            record()
            progress.update { it - eventId }
            synchronized(requests) { requests.remove(eventId) }
        }
    }

    override suspend fun forgetSegment(segmentId: Long): ForgetResult = deleting { erase { listOfNotNull(dao.segment(segmentId)) } }

    override suspend fun deleteSegments(segmentIds: List<Long>): Int = deleting {
        erase(keepEvents = true) { segmentIds.distinct().mapNotNull { dao.segment(it) } }
    }.segments

    private suspend fun deleting(block: suspend () -> ForgetResult): ForgetResult =
        withContext(Dispatchers.IO + NonCancellable) { draftPrivacy { gate.withLock { block() } } }

    private suspend fun erase(explicitEvent: Long? = null, keepEvents: Boolean = false,
                              screenRange: Pair<Long, Long>? = null,
                              onStage: (EventDeletionPhase) -> Unit = {}, extraFiles: List<String> = emptyList(),
                              select: suspend () -> List<SegmentEntity>): ForgetResult {
        onStage(EventDeletionPhase.WaitingForAudio)
        return voiceprintGuard {
            onStage(EventDeletionPhase.WaitingForDatabase)
            val files = mutableListOf<Pair<SegmentEntity, List<TranscriptLineEntity>>>()
            val nightSpeech = mutableListOf<Pair<Long, Long>>()
            val selected = select()
            // 先擦草稿再删库：中途进程被杀，最多留下还没删的原话，重试能补；反过来草稿就没人再擦了。
            val eventRange = explicitEvent?.let { db.memory().event(it) }?.let { it.startAt to it.endAt }
            dropDrafts(listOfNotNull(screenRange, eventRange) + selected.map { it.startAt to it.endAt })
            val result = recordingPrivacy(selected.map { it.id }) { db.writeTransaction {
                onStage(EventDeletionPhase.Records)
                val segments = selected
                val explicitRange = explicitEvent?.let { db.memory().event(it) }?.let { it.startAt to it.endAt }
                for (path in extraFiles.distinct()) dao.queueCleanup(PrivacyFileCleanup(path))
                val events = mutableSetOf<Long>()
                explicitEvent?.let(events::add)
                var lines = 0
                var items = 0
                var deletedEvents = 0
                var deletedSegments = 0
                for (segment in segments) {
                    val source = db.voiceprint().lines(segment.id)
                    files += segment to source
                    if (PrivacyRules.cleanupFile(segment.path, segment.sourceId))
                        dao.queueCleanup(PrivacyFileCleanup(segment.path))
                    val target = if (explicitEvent == null) source else source.filter { it.eventId == explicitEvent }
                    events += target.mapNotNull { it.eventId }
                    dao.deleteSamples(segment.id)
                    dao.deleteExclusions(segment.id)
                    if (PrivacyRules.deleteWholeSegment(source.size, target.size)) {
                        if (!keepEvents) items += dao.deleteLineItems(segment.id)
                        dao.deleteLineVectors(segment.id)
                        lines += dao.deleteLines(segment.id)
                        deletedSegments += dao.deleteSegment(segment.id)
                    } else {
                        // 一段录音可能分出多件事：音频整段清除，其他事件的文字保留。
                        for (line in target) {
                            items += dao.deleteLineItemsById(line.id)
                            lines += dao.deleteLine(line.id)
                        }
                    }
                }
                segments.mapNotNull { it.importRecordId }.distinct().forEach { db.imports().invalidate(it) }
                for (id in events) if (!keepEvents && dao.eventLineCount(id) == 0) {
                    items += dao.deleteEventItems(id)
                    deletedEvents += dao.deleteEvent(id)
                }
                if (!keepEvents) db.memory().repairMergedItems()
                // 按指定范围或逐段时间删除；不把不相邻录音之间的记录一起删除。
                val ranges = screenRange?.let { listOf(it) }
                    ?: segments.map { it.startAt to it.endAt }.distinct()
                for ((from, until) in (ranges + listOfNotNull(explicitRange)).distinct()) {
                    // 夜里记录（睡眠时间、鼾声、咳嗽）不随时间线删除；只有“全部清除”才清夜里。
                    // 梦话的原话来自被删的录音，提交后按录音是否还在刷新（见下方 nightSpeech）。
                    if (from == Long.MIN_VALUE && until == Long.MAX_VALUE && app.resound.AppGraph.isNightReady)
                        (app.resound.AppGraph.night as? app.resound.night.AndroidNight)?.store?.eraseRange(from, until)
                    else nightSpeech += from to until
                    db.marks().deleteRange(from, until)
                    db.marks().deleteLegacyRange(from, until)
                }
                // 无录音事件没有段区间，屏幕清理与打点一样走明确事件区间；有多段时仍只清各段，不把段与段之间一并删掉。
                val screenRanges = ranges.ifEmpty { listOfNotNull(explicitRange) }
                for ((from, until) in screenRanges) {
                    db.screenTime().deleteEvents(from, until)
                    db.screenTime().forgetPlayback(from, until)
                    db.screenTime().deleteGaps(from, until)
                    val floorAt = if (until == Long.MAX_VALUE) now() else until
                    val gapFrom = if (from == Long.MIN_VALUE) 0L else from
                    if (gapFrom < floorAt) {
                        db.screenTime().recordGap(
                            ScreenCoverageGapRow(
                                source = SCREEN_SOURCE,
                                fromAt = gapFrom,
                                untilAt = floorAt,
                                code = GapCode.PRIVACY_DELETED,
                            ),
                        )
                    }
                    db.screenTime().raiseFloor(SCREEN_SOURCE, floorAt)
                    if (from == Long.MIN_VALUE && until == Long.MAX_VALUE) db.screenTime().deleteAllNames()
                    else db.screenTime().deleteUnreferencedNames()
                }
                ForgetResult(deletedSegments, lines, deletedEvents, items)
            } }
            if (nightSpeech.isNotEmpty() && app.resound.AppGraph.isNightReady) runCatching {
                (app.resound.AppGraph.night as? app.resound.night.AndroidNight)?.store?.forgetSpeech(nightSpeech)
            }.onFailure { FailureNotes.record("privacy/night-speech", it) }
            try {
                onErased()
            } finally {
                onStage(EventDeletionPhase.Files)
                if (files.isNotEmpty() || extraFiles.isNotEmpty()) runCatching { scheduleCleanup() }.onFailure {
                    FailureNotes.record("privacy/RoomPrivacyActions.kt:147", it)
                }
                for ((segment, lines) in files) {
                    cleanup("声纹缓存删除失败") { removeFeatures(segment, lines) }
                }
                if (!retryFileCleanup()) throw FileCleanupPending()
            }
            result
        }
    }

    /** 队列与数据库删除同事务落盘；重复执行、进程重启后执行均安全。 */
    suspend fun retryFileCleanup(): Boolean = withContext(Dispatchers.IO) {
        var complete = true
        for (row in dao.pendingCleanup()) {
            try {
                val file = File(row.path)
                check(file.delete() || !file.exists())
                dao.cleaned(row.path)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
              catch (caught: Exception) {
                  FailureNotes.record("privacy/RoomPrivacyActions.kt:165", caught)
                  complete = false; diagnostic("录音文件删除失败") }
        }
        complete
    }

    private fun cleanup(message: String, block: () -> Unit) {
        try { block() } catch (caught: Exception) {
            FailureNotes.record("privacy/RoomPrivacyActions.kt:171", caught)
            diagnostic(message) } // 不记录路径、原话或异常原文。
    }
}

class FileCleanupPending : IllegalStateException("记录已删除，但部分录音文件尚未清理，将自动重试。")

enum class EventDeletionPhase(val label: String) {
    Waiting("等待前一项删除完成…"),
    WaitingForAudio("等待音频任务释放…"),
    WaitingForDatabase("等待数据处理…"),
    Records("正在删除记录…"),
    Files("记录已删除，正在清理录音…"),
}
