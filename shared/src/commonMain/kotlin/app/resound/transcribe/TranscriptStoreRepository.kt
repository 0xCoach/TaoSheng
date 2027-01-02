package app.resound.transcribe

import kotlinx.coroutines.withContext
import app.resound.data.TranscribeDao
import app.resound.data.WAITING_FOR_ASR_SERVICE
import app.resound.platform.*
import app.resound.scheduling.BackgroundRefreshPolicy
import app.resound.scheduling.refreshAtDeadline
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.datetime.*

/** 平台任务的状态快照；时间为 Unix 毫秒，保留无效/未知时间供原规则过滤。 */
data class TranscriptWorkSchedule(val enqueued: Boolean, val nextScheduleTimeMillis: Long)

/** 原话查询、队列合成与命令规则。文件事务及偏好原子提交由平台回调执行。 */
@OptIn(ExperimentalCoroutinesApi::class, kotlin.time.ExperimentalTime::class)
class TranscriptStoreRepository(
    private val dao: TranscribeDao,
    private val settings: TranscribeSettings,
    private val scope: CoroutineScope,
    private val zoneProvider: ZoneProvider,
    private val now: NowMillis,
    private val io: CoroutineDispatcher,
    calendarEvents: Flow<Long>,
    workStates: Flow<List<TranscriptWorkSchedule>>,
    private val today: () -> String,
    initialLast: Pair<Long?, String?>,
    private val saveLast: (Long?, String?) -> Unit,
    private val isAudioFile: (FileRef) -> Boolean,
    private val readVoiceInput: (String?) -> VoiceInputMeta?,
    private val runNowAction: () -> Unit,
    private val deleteFailedAction: suspend (Long) -> Unit,
) : TranscriptRepository {
    private companion object {
        // 对应 segments.playbackDigest 的持久化值。
        const val TRANSCRIBE_ONLY = 1
        const val INCLUDE_IN_DIGEST = 2
    }

    override suspend fun editLine(lineId: Long, text: String): Boolean {
        val value = text.trim()
        if (value.isEmpty()) return false
        return withContext(io) { dao.editLineText(lineId, value, now.now()) > 0 }
    }
    override suspend fun editedLineCount(segmentIds: List<Long>): Int =
        if (segmentIds.isEmpty()) 0 else withContext(io) { segmentIds.chunked(500).sumOf { dao.editedLineCount(it) } }
    private val last = MutableStateFlow(initialLast)
    // 仅存本进程当前轮次，进程重启不能恢复旧进度。
    private val progress = MutableStateFlow(0 to 0)
    private val effectiveLast = combine(last, settings.ready) { state, hasKey ->
        state.first to if (hasKey) state.second else "转写未就绪，请检查密钥或下载本地模型"
    }
    // 只有原话页/引导提示的订阅者需要分钟文件校对，常驻队列不用这个时钟。
    val clock = flow { while (true) { emit(now.now()); delay(60_000) } }
        .shareIn(scope, SharingStarted.WhileSubscribed(0, replayExpirationMillis = 0), replay = 1)
    private val calendar = calendarEvents.shareIn(scope, SharingStarted.Eagerly, replay = 1)
    private val waitingForService = MutableStateFlow(0)
    init {
        scope.launch {
            combine(dao.observeFailureSummary().distinctUntilChanged(), calendar) { summary, _ -> summary }
                .collectLatest { summary ->
                    waitingForService.value = summary.waiting
                    if (summary.actionable == 0) return@collectLatest
                    val deadline = BackgroundRefreshPolicy.failureDeadline(listOf(summary.oldest))
                    flowOf(deadline).refreshAtDeadline(now::now) { dao.refreshFailures(now.now()) }
                }
        }
    }
    private val usage = calendar.map { today() }.distinctUntilChanged()
        .flatMapLatest { dao.observeUsageTotals(it).distinctUntilChanged() }
    private val initial = TranscribeQueueState(0, 0, false, last.value.first, null, if (settings.ready.value) last.value.second else "转写未就绪，请检查密钥或下载本地模型", 0, 0)
    override val queue: StateFlow<TranscribeQueueState> = combine(dao.observeQueueCounts().distinctUntilChanged(), usage, effectiveLast, workStates, calendar) { counts, usage, state, work, _ ->
        val next = work.filter { it.enqueued }.map { it.nextScheduleTimeMillis }
            .filter { it > 0 && it != Long.MAX_VALUE }.minOrNull()
            ?: state.first?.plus(settings.intervalMinutes.value * 60_000L)
        TranscribeQueueState(counts.pending, counts.failed, counts.running, state.first, next, state.second,
            usage.todayMillis / 1000, usage.totalMillis / 1000)
    }.combine(waitingForService) { state, count ->
        val waiting = minOf(count, state.failed)
        state.copy(pending = state.pending + waiting, failed = state.failed - waiting,
            lastError = when {
                waiting > 0 && state.failed == waiting -> WAITING_FOR_ASR_SERVICE
                state.lastError == WAITING_FOR_ASR_SERVICE && waiting == 0 -> null
                else -> state.lastError
            })
    }.combine(progress) { state, (total, done) ->
        state.copy(runTotal = total, runDone = done)
    }.stateIn(scope, SharingStarted.Eagerly, initial)
    fun updateProgress(total: Int, done: Int) { progress.value = total to done }
    fun updateState(at: Long?, error: String?) {
        saveLast(at, error)
        last.value = at to error
    }
    fun dayLineTimes(date: kotlinx.datetime.LocalDate): Flow<List<app.resound.data.DayLineTime>> {
        val zone = TimeZone.of(zoneProvider.zoneId())
        return dao.dayLineTimes(date.atStartOfDayIn(zone).toEpochMilliseconds(),
            date.plus(1, DateTimeUnit.DAY).atStartOfDayIn(zone).toEpochMilliseconds())
            .distinctUntilChanged().flowOn(io)
    }

    override fun day(date: kotlinx.datetime.LocalDate): Flow<List<SegmentTranscript>> {
        val zone = TimeZone.of(zoneProvider.zoneId())
        val start = date.atStartOfDayIn(zone).toEpochMilliseconds()
        val end = date.plus(1, DateTimeUnit.DAY).atStartOfDayIn(zone).toEpochMilliseconds()
        return combine(dao.dayTranscripts(start, end).distinctUntilChanged(), clock) { rows, _ ->
            buildList {
                for ((segment, lines, importName, originId) in rows) {
                    if (segment.status == "SkippedEnv") continue
                    val status = if (segment.status == "Failed" && segment.error == WAITING_FOR_ASR_SERVICE)
                        TranscriptStatus.Pending else TranscriptStatus.valueOf(segment.status)
                    val transcript = lines.sortedWith(compareBy({ it.startAt }, { it.id })).map { line ->
                        TranscriptLine(
                            id = line.id,
                            startAt = line.startAt,
                            endAt = line.endAt,
                            text = line.text,
                            speakerTag = line.speakerTag,
                            speakerName = line.speakerName,
                            speakerScore = line.speakerScore,
                            segmentId = line.segmentId,
                            voiceInput = readVoiceInput(line.voiceInputJson),
                            edited = line.textEditedAt != null,
                            eventId = line.eventId,
                        )
                    }
                    val audioAvailable = when (segment.sourceId) {
                        "voice-input" -> false
                        else -> isAudioFile(FileRef(segment.path))
                    }
                    add(SegmentTranscript(
                        segmentId = segment.id,
                        startAt = segment.startAt,
                        endAt = segment.endAt,
                        status = status,
                        lines = transcript,
                        error = segment.error,
                        audioAvailable = audioAvailable,
                        playbackDigestReview = when (segment.playbackDigest) {
                            TRANSCRIBE_ONLY -> PlaybackDigestReview.AwaitingApproval
                            else -> PlaybackDigestReview.NotRequired
                        },
                        importRecordId = originId, importName = importName,
                        phonePlayback = segment.playbackMillis >= (segment.endAt - segment.startAt + 1) / 2,
                    ))
                }
            }
        }.flowOn(io)
    }
    override fun applyPlaybackAction(segmentId: Long, action: PlaybackTranscriptAction) {
        scope.launch {
            val queueMode = when (action) {
                PlaybackTranscriptAction.QueueTranscription -> TRANSCRIBE_ONLY
                PlaybackTranscriptAction.QueueWithDigest -> INCLUDE_IN_DIGEST
                PlaybackTranscriptAction.IncludeInNextDigest -> {
                    dao.allowPlaybackDigest(segmentId)
                    return@launch
                }
            }
            val segment = dao.segment(segmentId)
            if (!isAudioFile(FileRef(segment.path))) return@launch

            val requeued = dao.transcribeAnyway(segmentId, queueMode)
            if (requeued > 0) runNowAction()
        }
    }
    override fun runNow() = runNowAction()
    override fun retryFailed() { scope.launch { dao.retryFailed(now.now()); runNowAction() } }
    override fun ignoreFailed() { scope.launch { dao.ignoreFailed(now.now()) } }
    override fun retrySegment(segmentId: Long) { scope.launch {
        if (dao.retrySegment(segmentId) > 0) runNowAction()
    } }
    override fun deleteFailed(segmentId: Long) { scope.launch { deleteFailedAction(segmentId) } }
    suspend fun diagnostics(): String {
        val state = queue.value
        return buildString {
            appendLine("外放期间 ${dao.skippedPlaybackCount()} 段未转写")
            appendLine("转写队列 pending=${state.pending} failed=${state.failed} running=${state.running} lastRunAt=${state.lastRunAt} nextRunAt=${state
                .nextRunAt} hasError=${state.lastError != null} usedSecondsToday=${state.usedSecondsToday} usedSecondsTotal=${state.usedSecondsTotal}")
            dao.recentAttempts().forEach { appendLine("转写元数据 $it") }
        }
    }
}
