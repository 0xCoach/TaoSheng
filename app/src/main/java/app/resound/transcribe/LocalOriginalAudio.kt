package app.resound.transcribe

import android.content.SharedPreferences
import app.resound.recordings.isRestoredRecording
import app.resound.data.SegmentEntity
import app.resound.data.TranscribeDao
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.time.Instant
import java.time.ZoneId

// 启动、声纹和录音页可能同时要求核验，避免重复读取同一页文件。
private val fileChecks = Mutex()

/** 新段与旧库恢复的段只核验一次；逐批提交，进程中断后从未核验项继续。 */
internal suspend fun checkOriginalFiles(dao: TranscribeDao) = fileChecks.withLock {
    while (true) {
        val batch = dao.uncheckedFiles()
        if (batch.isEmpty()) return@withLock
        val (present, missing) = batch.partition { File(it).isFile }
        when {
            present.isEmpty() -> dao.resolveFileState(missing, -1)
            missing.isEmpty() -> dao.resolveFileState(present, 1)
            else -> dao.transaction {
                dao.resolveFileState(present, 1)
                dao.resolveFileState(missing, -1)
            }
        }
    }
}

/** 只有真正删文件时占声纹锁；核对是否已推送要等上传，放在锁外，免得用户删除跟着等。只删文件，不改段、原话和事件。 */
class LocalOriginalAudio(
    database: app.resound.data.CaptureDatabase,
    private val prefs: SharedPreferences,
    private val scope: CoroutineScope,
    private val guard: suspend (suspend (Set<Long>) -> Unit) -> Unit = { it(emptySet()) },
    private val playback: PlaybackCaptureHold,
    private val now: () -> Long = System::currentTimeMillis,
    private val protection: suspend (Set<Long>) -> Set<Long> = { emptySet() },
    private val keepChannels: () -> List<String> = { emptyList() },
) : OriginalAudio {
    private val dao = database.transcribe()
    private val index = OriginalAudioIndex(database, ::pending)
    private val rounds = Mutex()

    // 和清理保持同一锁序，防止核验过的旧路径在恢复提交后又被标为缺失。
    internal suspend fun withRestoreLock(block: suspend (Set<Long>) -> Unit) = rounds.withLock { guard(block) }
    private suspend fun reading(): Set<Long> {
        var ids = emptySet<Long>()
        guard { ids = it }
        return ids
    }
    override val heldSummary = MutableStateFlow(app.resound.recordings.HeldSummary())
    override val keepStatus = MutableStateFlow(app.resound.recordings.KeepStatus())
    /** 通知只要汇总。按时间顺序逐页统计，不让整个过期目录和段号集合常驻。 */
    internal suspend fun refreshHeld(check: suspend (Set<Long>) -> Set<Long> = protection) {
        val names = keepChannels()
        keepStatus.value = app.resound.recordings.KeepStatus(names, names.isNotEmpty())
        if (names.isEmpty()) {
            heldSummary.value = app.resound.recordings.HeldSummary()
            return
        }
        rounds.withLock {
            val reading = reading()
            val timestamp = now()
            val retention = retentionDays.value
            val zone = ZoneId.systemDefault()
            var count = 0
            var days = 0
            var lastDay: String? = null
            var first: String? = null
            var bytes = 0L
            var remind = false
            dao.refreshFailures(timestamp)
            index.expired(retention, !keepStarred.value, timestamp) { rows ->
                val candidates = rows.filter { s ->
                    !isRestoredRecording(s.path) && s.id !in reading && originalAudioRemainingDays(s.completedAt ?: s.firstFailedAt ?: timestamp,
                        s.status, retention, false, timestamp) == 0
                }
                val ids = candidates.mapTo(mutableSetOf()) { it.id }
                val held = if (ids.isEmpty()) emptySet() else check(ids)
                val missing = mutableListOf<Long>()
                for (s in candidates) {
                    val file = File(s.path)
                    if (s.id !in held) {
                        if (!file.isFile) missing += s.id
                        continue
                    }
                    val day = Instant.ofEpochMilli(s.startAt).atZone(zone).toLocalDate().toString()
                    if (day != lastDay) days++
                    lastDay = day
                    if (first == null) first = day
                    count++
                    bytes += file.length()
                    if (timestamp - (s.completedAt ?: s.firstFailedAt ?: timestamp) >= (retention + 7L) * 86_400_000L) remind = true
                }
                if (missing.isNotEmpty()) dao.setAudioState(missing, -1)
            }
            heldSummary.value = app.resound.recordings.HeldSummary(count, days, bytes, first, remind)
        }
    }
    private fun publishHeld(rows: List<SegmentEntity>, held: Set<Long>, timestamp: Long, retention: Int) {
        val zone = ZoneId.systemDefault()
        val data = rows.filter { it.id in held }.map { s -> app.resound.recordings.KeepRecording(s.id,
            Instant.ofEpochMilli(s.startAt).atZone(zone).toLocalDate().toString(), File(s.path).length(),
            (s.completedAt ?: s.firstFailedAt ?: timestamp) + retention * 86_400_000L) }
        heldSummary.value = app.resound.recordings.RecordingKeepRules.summary(data, held, timestamp)
        val names = keepChannels()
        keepStatus.value = app.resound.recordings.KeepStatus(names, names.isNotEmpty())
    }
    override val retentionDays = MutableStateFlow(prefs.getInt("originalRetentionDays", DEFAULT_RETENTION_DAYS).takeIf { it in RETENTION_DAY_RANGE } ?: DEFAULT_RETENTION_DAYS)
    override val keepStarred = MutableStateFlow(prefs.getBoolean("originalKeepStarred", true))
    override fun setRetentionDays(days: Int) {
        require(days in RETENTION_DAY_RANGE)
        val shorter = days < retentionDays.value
        check(prefs.edit().putInt("originalRetentionDays", days).commit())
        retentionDays.value = days
        if (shorter) scope.launch { cleanup() }
    }
    override fun setKeepStarred(keep: Boolean) {
        check(prefs.edit().putBoolean("originalKeepStarred", keep).commit())
        keepStarred.value = keep
        if (!keep) scope.launch { cleanup() }
    }
    private fun pending(s: SegmentEntity) = when (s.status) {
        "Failed" -> s.nextRetryAt != null && s.attempts < 5
        "Done" -> s.redoPending || (!isRestoredRecording(s.path) && (s.completedAt == null || s.voiceprintProcessedAt == null))
        "Empty", "SkippedPlayback", "SkippedEnv", "Abandoned", "Quiet" -> s.completedAt == null
        else -> true
    }
    private fun days(rows: List<SegmentEntity>): Int {
        val zone = ZoneId.systemDefault()
        return rows.flatMap { s ->
            val start = Instant.ofEpochMilli(s.startAt).atZone(zone).toLocalDate().toEpochDay()
            val end = Instant.ofEpochMilli(maxOf(s.startAt, s.endAt - 1)).atZone(zone).toLocalDate().toEpochDay()
            (start..end).toList()
        }.distinct().size
    }
    override fun usage(): Flow<AudioUsage> = dao.audioUsageChanges().map {
        index.usage()
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    private suspend fun trim(retention: Int?, includeStarred: Boolean, delete: Boolean, range: LongRange? = null, release: Boolean = false): AudioTrim {
        val timestamp = now()
        suspend fun select(reading: Set<Long>): Pair<List<SegmentEntity>, Int> {
            val (rows, pendingCount) = index.candidates(retention, includeStarred, range, reading, timestamp)
            return rows.filter { s ->
                s.id !in reading &&
                    (retention == null || !isRestoredRecording(s.path) && originalAudioRemainingDays(s.completedAt ?: s.firstFailedAt ?: timestamp, s.status, retention, false, timestamp) == 0)
            } to pendingCount
        }
        return rounds.withLock {
            dao.refreshFailures(timestamp)
            val (candidates, pendingCount) = select(reading())
            val protected = candidates.mapTo(mutableSetOf()) { it.id }.let { if(it.isEmpty()) emptySet() else protection(it) }
            if (retention == retentionDays.value && range == null) publishHeld(candidates, protected, timestamp, retention)
            val unpushed = candidates.count { it.id in protected }
            val selected = when {
                release -> candidates.filter { it.id in protected }
                retention != null -> candidates.filterNot { it.id in protected }
                else -> candidates
            }
            var bytes = 0L
            val missing = mutableListOf<Long>()
            var removed = emptyList<SegmentEntity>()
            suspend fun sweep(rows: List<SegmentEntity>) {
                removed = rows.filter { s ->
                    val file = File(s.path)
                    if (!file.isFile) {
                        missing += s.id
                        false
                    } else {
                        val size = file.length()
                        (!delete || file.delete()).also { if (it) bytes += size }
                    }
                }
                if (delete) missing += removed.map { it.id }
                missing.chunked(500).forEach { dao.setAudioState(it,-1) }
            }
            if (!delete) sweep(selected)
            else if (selected.isNotEmpty()) guard { reading ->
                // 等上传核对期间可能刚收藏、重转或正在读；删文件前在锁内重新核对一次。
                val still = select(reading).first.mapTo(hashSetOf()) { it.id }
                sweep(selected.filter { it.id in still })
            }
            if (delete && retention == retentionDays.value) publishHeld(candidates.filterNot { it in removed }, protected, timestamp, retention)
            AudioTrim(bytes, days(removed), removed.size, pendingCount, unpushed)
        }
    }
    override suspend fun releaseHeld(): AudioTrim = trim(retentionDays.value, !keepStarred.value, true, release = true)
    internal suspend fun cleanup(): AudioTrim = trim(retentionDays.value, !keepStarred.value, true)
    override suspend fun previewTrim(days: Int): AudioTrim {
        require(days in RETENTION_DAY_RANGE)
        return trim(days, !keepStarred.value, false)
    }
    override suspend fun previewClear(includeStarred: Boolean) = trim(null, includeStarred, false)
    override suspend fun clear(includeStarred: Boolean) = trim(null, includeStarred, true)
    override suspend fun previewClearRange(fromMillis: Long, untilMillis: Long, includeStarred: Boolean) = trim(null, includeStarred, false, fromMillis..untilMillis)
    override suspend fun clearRange(fromMillis: Long, untilMillis: Long, includeStarred: Boolean) = trim(null, includeStarred, true, fromMillis..untilMillis)
    override suspend fun locate(segmentId: Long): SegmentAudio? = dao.findSegment(segmentId)?.let {
        val file = File(it.path)
        if (file.isFile) SegmentAudio(it.id, file, it.startAt, it.endAt) else null
    }
    override suspend fun available(segmentIds: Set<Long>): Set<Long> = availableIn(dao, segmentIds)
    override fun beginPlayback() = playback.begin()
    override fun endPlayback() = playback.end()

    companion object {
        /** 只读要查的这几段（每批 500，低于 SQLite 参数上限），不为几段去读全部历史录音 */
        internal suspend fun availableIn(dao: TranscribeDao, segmentIds: Set<Long>): Set<Long> =
            segmentIds.chunked(500).flatMap { dao.segmentsByIds(it) }.filter { File(it.path).isFile }.mapTo(mutableSetOf()) { it.id }
    }
}

/** 只在进程内持有，进程重建不会遗留暂停。重复 begin 不延长最长让麦时间。 */
class PlaybackCaptureHold(private val scope: CoroutineScope, private val hold: (Boolean) -> Unit,
    private val timeoutMillis: Long = 30 * 60_000L) {
    private var active = false
    private var generation = 0L
    private var timeout: Job? = null
    @Synchronized fun begin() {
        if (active) return
        active = true
        val token = ++generation
        hold(true)
        timeout = scope.launch {
            try { delay(timeoutMillis) } finally { release(token) }
        }
    }
    @Synchronized private fun release(token: Long) { if (token == generation) end() }
    @Synchronized fun end() {
        if (!active) return
        active = false
        generation++
        timeout?.cancel(); timeout = null
        hold(false)
    }
}
