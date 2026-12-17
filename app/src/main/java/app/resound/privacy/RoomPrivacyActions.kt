package app.resound.privacy

import app.resound.diagnostics.FailureNotes

import app.resound.data.PrivacyFileCleanup
import app.resound.voiceprint.VoiceprintFeatureCache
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
    private val featureFiles: (SegmentEntity, List<TranscriptLineEntity>) -> List<String> = { _, _ -> emptyList() },
    private val diagnostic: (String) -> Unit = { android.util.Log.w("Privacy", it); Unit },
    private val scheduleCleanup: () -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    private val archiveFiles: suspend (Long,Long,suspend (List<String>) -> ForgetResult) -> ForgetResult = { _,_,block -> block(emptyList()) },
    private val onErased: suspend () -> Unit = {},
    private val recordingPrivacy: suspend (List<Long>, suspend () -> ForgetResult) -> ForgetResult = { _, block -> block() },
    private val forgetPlaybackSources: (Long, Long) -> Unit = { _, _ -> },
    /** 删事件时，记录提交后就返回，录音和特征文件交给它在后台清；空则当场清完。待清路径已随事务落盘。 */
    private val cleanupLater: ((suspend () -> Unit) -> Unit)? = null,
    private val clearImportProgress: suspend (Long) -> Unit = {},
) : PrivacyActions, SegmentDeleter {
    private val gate = Mutex()
    private val dao = db.privacy()
    private val requests = mutableMapOf<Long, CompletableDeferred<ForgetResult>>()
    private val progress = MutableStateFlow<Map<Long, EventDeletionPhase>>(emptyMap())
    val eventProgress = progress.asStateFlow()

    override suspend fun deleteRecent(minutes: Int): ForgetResult {
        require(minutes > 0)
        return withContext(Dispatchers.IO + NonCancellable) { gate.withLock {
            val until = now()
            val from = PrivacyRules.recentStart(minutes, until)
            discardRecording()
            archiveFiles(from,until) { extra -> recentFiles(from, until) { erase(screenRange = from to until, extraFiles = extra) { dao.recent(from, until) } } }
        } }
    }

    override suspend fun deleteRange(fromMillis: Long, untilMillis: Long): ForgetResult {
        PrivacyRules.validateRange(fromMillis, untilMillis)
        return withContext(Dispatchers.IO + NonCancellable) { gate.withLock {
            if (PrivacyRules.discardRecording(untilMillis, now())) discardRecording()
            archiveFiles(fromMillis,untilMillis) { extra -> recentFiles(fromMillis, untilMillis) {
                erase(screenRange = fromMillis to untilMillis, extraFiles = extra) { dao.recent(fromMillis, untilMillis) }
            } }
        } }
    }

    /** Full local erasure uses the same durable privacy path, including archive-only recordings. */
    suspend fun deleteAll(): ForgetResult = deleteRange(Long.MIN_VALUE,Long.MAX_VALUE)

    override suspend fun previewRange(fromMillis: Long, untilMillis: Long): ForgetPreview = withContext(Dispatchers.IO) {
        dao.recent(fromMillis, untilMillis).let { rows -> ForgetPreview(rows.size, rows.sumOf { (it.endAt - it.startAt).coerceAtLeast(0) }) }
    }

    override suspend fun forgetEvent(eventId: Long): ForgetResult = forgetEvents(listOf(eventId))

    /** 几件事一次提交，只排一次队；要么都删掉，要么都保留。正在删的事件等那一次的结果，不重复删。 */
    suspend fun forgetEvents(eventIds: List<Long>): ForgetResult = withContext(Dispatchers.IO + NonCancellable) {
        val completion = CompletableDeferred<ForgetResult>()
        val (mine, existing) = synchronized(requests) {
            val (busy, free) = eventIds.distinct().partition { it in requests }
            free.forEach { requests[it] = completion }
            free to busy.map { requests.getValue(it) }.distinct()
        }
        if (mine.isEmpty()) return@withContext existing.map { it.await() }.fold(ForgetResult(0, 0, 0, 0), ::plus)
        var phase = EventDeletionPhase.Waiting
        var at = android.os.SystemClock.elapsedRealtime()
        fun record(next: EventDeletionPhase? = null) {
            val current = android.os.SystemClock.elapsedRealtime()
            // 只记阶段、件数与耗时，不记录事件 ID、路径或原话。
            android.util.Log.i("PrivacyDelete", "phase=${phase.name} events=${mine.size} elapsed_ms=${current - at}")
            if (next != null) { phase = next; at = current; progress.update { it + mine.associateWith { next } } }
        }
        progress.update { it + mine.associateWith { phase } }
        try {
            val result = gate.withLock { erase(mine, later = cleanupLater, onStage = { record(it) }) {
                mine.flatMap { dao.eventSegments(it) }.distinctBy { it.id }
            } }
            completion.complete(result)
            existing.map { it.await() }.fold(result, ::plus)
        } catch (e: Throwable) {
            completion.completeExceptionally(e)
            throw e
        } finally {
            record()
            progress.update { it - mine.toSet() }
            synchronized(requests) { mine.forEach { if (requests[it] === completion) requests.remove(it) } }
        }
    }
    private fun plus(a: ForgetResult, b: ForgetResult) =
        ForgetResult(a.segments + b.segments, a.lines + b.lines, a.events + b.events, a.items + b.items)

    override suspend fun forgetSegment(segmentId: Long): ForgetResult = withContext(Dispatchers.IO + NonCancellable) {
        gate.withLock { erase { listOfNotNull(dao.segment(segmentId)) } }
    }

    override suspend fun deleteSegments(segmentIds: List<Long>): Int = withContext(Dispatchers.IO + NonCancellable) {
        gate.withLock {
            erase(keepEvents = true) { segmentIds.distinct().mapNotNull { dao.segment(it) } }.segments
        }
    }

    private suspend fun erase(explicitEvents: List<Long> = emptyList(), keepEvents: Boolean = false,
                              screenRange: Pair<Long, Long>? = null, later: ((suspend () -> Unit) -> Unit)? = null,
                              onStage: (EventDeletionPhase) -> Unit = {}, extraFiles: List<String> = emptyList(),
                              select: suspend () -> List<SegmentEntity>): ForgetResult {
        onStage(EventDeletionPhase.WaitingForAudio)
        return voiceprintGuard {
            onStage(EventDeletionPhase.WaitingForDatabase)
            val nightSpeech = mutableListOf<Pair<Long, Long>>()
            val playbackRanges = mutableListOf<Pair<Long, Long>>()
            val selected = select()
            // 没有录音段的事件没有段区间，屏幕记录按事件自己的区间清。
            val withoutAudio = explicitEvents.filter { dao.eventSegments(it).isEmpty() }.toSet()
            val result = recordingPrivacy(selected.map { it.id }) { db.writeTransaction {
                onStage(EventDeletionPhase.Records)
                val segments = selected
                // 导入的文件和那段时间手机上发生的事无关（时间还可能是估的），删它不连带清手机的标记、屏幕和外放记录。
                // 来源要在删段之前取；按时间范围删除时 [screenRange] 仍全部清掉。
                val files = segments.map { it.id }.distinct().chunked(400).flatMap { db.memory().segmentOrigins(it) }
                    .filter { it.originId != null }.mapTo(hashSetOf()) { it.id }
                val fileEvents = if (files.isEmpty()) emptySet() else explicitEvents.filterTo(hashSetOf()) { id ->
                    dao.eventSegments(id).let { own -> own.isNotEmpty() && own.all { it.id in files } }
                }
                val explicitRanges = (explicitEvents - fileEvents).mapNotNull { id -> db.memory().event(id)?.let { id to (it.startAt to it.endAt) } }.toMap()
                for (path in extraFiles.distinct()) dao.queueCleanup(PrivacyFileCleanup(path))
                val events = mutableSetOf<Long>()
                events += explicitEvents
                var lines = 0
                var items = 0
                var deletedEvents = 0
                var deletedSegments = 0
                for (segment in segments) {
                    val source = db.voiceprint().lines(segment.id)
                    if (PrivacyRules.cleanupFile(segment.path, segment.sourceId))
                        dao.queueCleanup(PrivacyFileCleanup(segment.path))
                    for (path in featureFiles(segment, source)) dao.queueCleanup(PrivacyFileCleanup(path))
                    val target = if (explicitEvents.isEmpty()) source else source.filter { it.eventId in explicitEvents }
                    events += target.mapNotNull { it.eventId }
                    dao.deleteSamples(segment.id)
                    dao.deleteOthers(segment.id)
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
                    ?: segments.filter { it.id !in files }.map { it.startAt to it.endAt }.distinct()
                for ((from, until) in (ranges + explicitRanges.values).distinct()) {
                    // 夜里记录（睡眠时间、鼾声、咳嗽）不随时间线删除；只有“全部清除”才清夜里。
                    // 梦话的原话来自被删的录音，提交后按录音是否还在刷新（见下方 nightSpeech）。
                    if (from == Long.MIN_VALUE && until == Long.MAX_VALUE && app.resound.AppGraph.isNightReady)
                        (app.resound.AppGraph.night as? app.resound.night.AndroidNight)?.store?.eraseRange(from, until)
                    else nightSpeech += from to until
                    db.marks().deleteRange(from, until)
                    db.marks().deleteLegacyRange(from, until)
                }
                // 无录音事件没有段区间，屏幕清理与打点一样走明确事件区间；有多段时仍只清各段，不把段与段之间一并删掉。
                val screenRanges = (ranges + explicitRanges.filterKeys { it in withoutAudio }.values).distinct()
                playbackRanges += screenRanges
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
            withContext(kotlinx.coroutines.NonCancellable) {
                selected.mapNotNull { it.importRecordId }.distinct().forEach { clearImportProgress(it) }
            }
            if (nightSpeech.isNotEmpty() && app.resound.AppGraph.isNightReady) runCatching {
                (app.resound.AppGraph.night as? app.resound.night.AndroidNight)?.store?.forgetSpeech(nightSpeech)
            }.onFailure { FailureNotes.record("privacy/night-speech", it) }
            try {
                for ((from, until) in playbackRanges) forgetPlaybackSources(from, until)
                onErased()
            } finally {
                onStage(EventDeletionPhase.Files)
                if (selected.isNotEmpty() || extraFiles.isNotEmpty()) runCatching { scheduleCleanup() }.onFailure {
                    FailureNotes.record("privacy/RoomPrivacyActions.kt:147", it)
                }
                if (later != null) later { retryFileCleanup() }
                else if (!retryFileCleanup()) throw FileCleanupPending()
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
                if (!VoiceprintFeatureCache.removeQueued(file)) check(file.delete() || !file.exists())
                dao.cleaned(row.path)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
              catch (caught: Exception) {
                  FailureNotes.record("privacy/RoomPrivacyActions.kt:165", caught)
                  complete = false; diagnostic("录音文件删除失败") }
        }
        complete
    }
}

class FileCleanupPending : IllegalStateException("记录已删除，但部分录音文件尚未清理，将自动重试。")

enum class EventDeletionPhase(val label: String) {
    Waiting("等待前一项删除完成…"),
    WaitingForAudio("正在准备删除…"),
    WaitingForDatabase("等待录音推送让开…"),
    Records("正在删除记录…"),
    Files("记录已删除，正在清理录音…"),
}
