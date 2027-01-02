package app.resound.transcribe

import app.resound.data.*
import app.resound.official.LedgerRun
import app.resound.official.RunAction
import app.resound.voiceprint.SpeakerPrecheck
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.EmptyCoroutineContext

private const val WAITING_FOR_LOCAL_FALLBACK = "等待攒批后在本机转写"

private val SegmentEntity.waitingForLocalFallback: Boolean
    get() = status == "Pending" && error?.substringBefore('|') == WAITING_FOR_LOCAL_FALLBACK

private val SegmentEntity.stoppedByUser: Boolean
    get() = status == "Quiet" && error == app.resound.data.IMPORT_STOPPED

/** 与云端失败记录一起保存。默认来源可能在两轮之间改变，提示仍应指向出错的服务。 */
private data class LocalFallback(val source: TranscribeSource?, val failure: AsrException) {
    fun marker() = "$WAITING_FOR_LOCAL_FALLBACK|${source?.name}|${failure.type.name}|${failure.detail}" + if (failure.unsent) "|unsent" else ""

    val reason get() = failure.detail.takeIf { it != failure.type.human } ?: when (failure.type) {
        AsrError.Server -> "服务暂时不可用"
        AsrError.Timeout -> "转写超时"
        else -> failure.type.human
    }
}

/** 一个进程只有一个实例；周期、手动与密钥测试共用同一把锁。 */
class TranscribeRunner(
    private val dao: TranscribeDao,
    private val provider: AsrProvider,
    private val key: () -> String,
    private val updateState: (Long?, String?) -> Unit,
    private val networkAllowed: () -> Boolean = { true },
    private val now: () -> Long = System::currentTimeMillis,
    private val today: () -> String = { LocalDate.now().toString() },
    private val gate: Mutex = Mutex(),
    private val updateProgress: (Int, Int) -> Unit = { _, _ -> },
    private val identity: () -> String = key,
    private val ready: () -> Boolean = { true },
    private val beforeTranscribe: suspend (SegmentEntity) -> Boolean = { false },
    /** 这段只需要 [mark]，不必等 [beforeTranscribe] 决定要不要转写。 */
    private val marksOnly: suspend (SegmentEntity) -> Boolean = { false },
    private val mark: suspend (SegmentEntity) -> Unit = {},
    private val afterImport: suspend () -> Unit = {},
    private val afterRound: () -> Unit = {},
    private val sourceReady: (TranscribeSource) -> Boolean = { true },
    private val sourceKey: (TranscribeSource) -> String = { key() },
    private val sourceNetwork: (TranscribeSource) -> Boolean = { networkAllowed() },
    private val recordTiming: (String) -> Unit = {},
    private val separateSpeakers: suspend (Long) -> Boolean = { true },
    private val defaultSource: () -> TranscribeSource? = { null },
    private val beginBatch: () -> Unit = {},
    private val endBatch: () -> Unit = {},
    private val sharedPcm: SharedPcmFiles? = null,
    private val afterSegment: suspend (SegmentEntity) -> Unit = {},
    private val recordSpeed: (TranscribeSource?, Long, Long) -> Unit = { _, _, _ -> },
    private val topicTraining: suspend (Long) -> Boolean = { false },
    private val importTraining: suspend (Long, Long) -> Boolean = { _, _ -> false },
    private val doubaoFallback: () -> Boolean = { false },
    private val customFallbackCredential: () -> String? = { null },
    /** 本机模型是否可用；可用时云端服务出错改用本机转写。 */
    private val localFallbackReady: () -> Boolean = { false },
    private val allowsLocal: (TranscribeSource) -> Boolean = { true },
    private val onLocalFallback: (TranscribeSource, String) -> Unit = { _, _ -> },
) {
    @Volatile private var recovery = ServiceRecovery()
    fun resetServiceRecovery() { recovery = ServiceRecovery() }

    internal var candidateDirectory: File? = null
    internal var localResume: app.resound.transcribe.local.LocalResumeQueue? = null

    suspend fun withIdleAudio(block: suspend () -> Unit) = gate.withLock { block() }

    /** 中断恢复与上传互斥。若已有任务运行，由该任务自己的启动恢复负责。 */
    suspend fun recoverOnStartup() {
        if (!gate.tryLock()) return
        val timestamp = try {
            val at = now()
            val queueSource = defaultSource()
            localResume?.prepare(dao, queueSource)
            dao.recoverInterrupted(at, queueSource?.name)
            at
        } finally { gate.unlock() }
        // 恢复备份后可能有数万条原声待核验。先在转写锁外分批消化，旧导入缺件也在此处一起标记。
        checkOriginalFiles(dao)
        cleanupImportedAudio(dao, timestamp) { _, commit -> gate.withLock { commit() } }
    }
    /** true 表示仍有暂时错误，交 WorkManager 退避重试。 */
    suspend fun run(retryLocalFailures: Boolean = false): Boolean {
        val deferLocal = currentCoroutineContext()[DeferLocalAsr]
        // 进程内通知已被消费，遇到启动恢复或连接测试时等锁，避免错过这段录音。
        if (deferLocal?.continueRound != null) gate.lock() else if (!gate.tryLock()) return false
        val producedLines = AtomicBoolean(false)
        try {
            beginBatch()
            val service = recovery
            val configuration = runCatching { identity() }.getOrDefault("")
            val queueSource = defaultSource()
            localResume?.prepare(dao,queueSource)
            dao.recoverInterrupted(now(), queueSource?.name)
            if (retryLocalFailures) dao.retryLocalFailures(now(), queueSource?.name)
            cleanupImportedAudio(dao, now())
            val started = now()
            val progress = Mutex()
            // 环境音、本地转写和声纹互斥；两路豆包仅重叠网络等待。
            val heavy = app.resound.MediaWorkBudget.heavy
            val round = Round(started, configuration, queueSource, deferLocal, progress, heavy, producedLines, service, AtomicBoolean())
            return runWindows(round)
        } finally {
            try {
                try { sharedPcm?.clear() } finally { endBatch() }
                updateProgress(0, 0)
            } finally { gate.unlock(); if (producedLines.get()) afterRound() }
        }
    }
    private suspend fun runWindows(round: Round): Boolean {
        val deferLocal = round.deferLocal
        var waitsForNetwork = false
        var retryAfterNetworkFailure = false
        var firstWindow = true
        do {
            CandidateWindow(candidateDirectory).use { window ->
                val explicit = round.snapshot(window)
                app.resound.MediaWorkBudget.candidates(window.size)
                if (firstWindow) {
                    if (!ready() && !explicit) {
                        updateState(round.started, "转写未就绪，请配置服务或下载本地模型")
                        return false
                    }
                    updateState(round.started, null)
                    firstWindow = false
                }
                round.total += window.size
                updateProgress(round.total, round.done)
                while (window.remaining > 0) {
                    currentCoroutineContext().ensureActive()
                    val ids = withContext(Dispatchers.IO) { window.next() }
                    val rows = dao.segmentsByIds(ids).associateBy { it.id }
                    // IN 查询不保证顺序。排队期间已删除或停止的片段无需再提交。
                    val page = ids.mapNotNull { rows[it] }.filter { it.status == "Pending" || it.status == "Failed" }
                    var index = 0
                    while (index < page.size) {
                        currentCoroutineContext().ensureActive()
                        val first = page[index]
                        if (retryAfterNetworkFailure && !first.waitingForLocalFallback) { index++; continue }
                        val batch = if (!retryAfterNetworkFailure && first.localAudio == -1)
                            finishMissing(page, index, round) else null
                        val decisions = if (batch != null) {
                            index += batch.consumed
                            listOf(batch.decision)
                        } else {
                            fun cloud(segment: SegmentEntity) = round.sourceOf(segment) == TranscribeSource.Doubao
                            val pair = !retryAfterNetworkFailure && cloud(first) && DoubaoConcurrency.global.limit == 2 &&
                                index + 1 < page.size && cloud(page[index + 1])
                            val end = index + if (pair) 2 else 1
                            val results = coroutineScope { page.subList(index, end).map { segment -> async {
                                val timing = SegmentTimings(segment.id, round.sourceOf(segment), segment.endAt - segment.startAt)
                                withContext(timing) { try { process(segment, round) } finally { recordTiming(timing.line()) } }
                            } }.awaitAll() }
                            index = end
                            results
                        }
                        if (retryAfterNetworkFailure) continue
                        val networkFailed = RoundDecision.NetworkFailure in decisions
                        if (networkFailed && deferLocal == null) {
                            // 后续页也只继续已有的本机兜底，不再发出云请求。
                            retryAfterNetworkFailure = true
                            continue
                        }
                        if (RoundDecision.Stop in decisions) return false
                        if (networkFailed || RoundDecision.Retry in decisions) return true
                        waitsForNetwork = waitsForNetwork || RoundDecision.WaitNetwork in decisions
                        if ((index < page.size || window.remaining > 0) && deferLocal?.continueRound?.invoke(true) == false)
                            return waitsForNetwork || dao.earliestRetry() != null
                    }
                }
            }
        } while (deferLocal?.continueRound?.invoke(false) == true)
        return retryAfterNetworkFailure || waitsForNetwork || dao.earliestRetry() != null
    }

    private data class MissingBatch(val consumed: Int, val decision: RoundDecision = RoundDecision.Continue)

    // 只合并同页连续缺件的普通任务。重做、指定来源、服务恢复和本地断点仍逐段处理。
    private suspend fun finishMissing(page: List<SegmentEntity>, start: Int, round: Round): MissingBatch? {
        if (page.size - start < 2) return null
        val source = round.queueSource
        fun missingFile(row: SegmentEntity) = row.localAudio == -1 && !row.redoPending && row.asrSource == null &&
            !row.waitingForLocalFallback && row.error != WAITING_FOR_ASR_SERVICE &&
            !(source?.canRunOffline == true && localResume?.hasInterruption(row.id) == true) && !File(row.path).exists()
        if (!missingFile(page[start]) || !missingFile(page[start + 1])) return null
        if ((source == TranscribeSource.Custom || source == TranscribeSource.Doubao) &&
            (!sourceNetwork(source) || round.service.waiting(source, now()))) return null
        val pre = preflight(page[start], round, source, null)
        if (pre is Preflight.Decision) return MissingBatch(1, pre.decision)
        var end = start + 2
        while (end < page.size && missingFile(page[end])) end++
        val missing = page.subList(start, end)
        val reason = "录音文件已不存在"
        val count = dao.transaction {
            val rows = dao.segmentsByIds(missing.map { it.id }).associateBy { it.id }
            val ids = missing.takeWhile { rows[it.id] == it && !File(it.path).exists() }.map { it.id }
            if (ids.isEmpty()) return@transaction 0
            val at = now()
            check(dao.abandonMissing(ids, at, reason) == ids.size)
            dao.attempts(ids.map { id -> AsrAttemptEntity(segmentId = id, at = at, result = "Abandoned",
                errorType = AsrError.Audio.name, elapsedMillis = 0, sentMillis = 0, logId = null) })
            ids.size
        }
        if (count > 0) {
            round.done += count
            updateState(round.started, reason)
            updateProgress(round.total, round.done)
        }
        // 文件重新出现时走正常转写。数据库中已被停止或替换的任务不能再用旧快照认领。
        return if (count > 0) MissingBatch(count) else null
    }

    private suspend fun process(candidate: SegmentEntity, round: Round): RoundDecision {
        currentCoroutineContext().ensureActive()
        val selected = round.sourceOf(candidate)
        val automatic = !candidate.redoPending && candidate.asrSource == null &&
            (selected == TranscribeSource.Custom || selected == TranscribeSource.Doubao)
        fun canSwitch() = automatic && allowsLocal(selected) && localFallbackReady()
        var deferred = if (round.deferredLocal(candidate)) restoreFallback(candidate, round.configuredSource(candidate)) else null
        if (automatic) {
            val offline = !sourceNetwork(selected)
            val cooling = round.service.waiting(selected, now())
            if (offline || cooling) {
                if (!canSwitch()) {
                    if (round.reportedWait.compareAndSet(false, true)) updateState(round.started, if (offline) "等待允许上传的网络" else WAITING_FOR_ASR_SERVICE)
                    return RoundDecision.WaitNetwork
                }
                if (round.deferLocal != null) {
                    round.deferLocal.requestBatch()
                    return RoundDecision.Continue
                }
                if (round.configuration != runCatching { identity() }.getOrDefault("")) return RoundDecision.Stop
                deferred = LocalFallback(selected, AsrException(AsrError.Network,
                    detail = if (offline) "当前网络不允许上传" else "暂时无法连接服务", unsent = true))
            }
        }
        val credential = when (val pre = preflight(candidate, round, selected, deferred)) {
            is Preflight.Ready -> pre.credential
            is Preflight.Decision -> return pre.decision
        }
        // 清理任务或本轮前一段的声纹收尾可能已删除过期导入音频，不能上传旧快照。
        // 缺失文件也走统一失败落库，避免永久留在队列。
        val running = candidate.copy(status = "Running", attempts = candidate.attempts + 1, nextRetryAt = null, error = null)
        if (candidate.localAudio == -1 && dao.findSegment(candidate.id) != candidate) return RoundDecision.Continue
        if (dao.claim(candidate.id) == 0) return RoundDecision.Continue
        val state = Attempt(candidate, selected, credential, deferred, running, now(), automatic)
        try {
            if (!File(candidate.path).isFile) throw AsrException(AsrError.Audio, detail = "录音文件已不存在")
            val markDuringCloud = !candidate.redoPending && deferred == null &&
                selected != null && selected != TranscribeSource.Local && marksOnly(candidate)
            state.markDuringCloud = markDuringCloud
            if (SpeakerPrecheck.ENABLED && !candidate.redoPending &&
                (state.usedLocal || deferred != null) && candidate.separateSpeakers != false)
                sharedPcm?.requestSpeech(File(candidate.path))
            if (!candidate.redoPending && !markDuringCloud && round.heavy.withLock { beforeTranscribe(candidate) } && dao.finishEnvSkip(candidate.id, now()) > 0) {
                state.outcome = "SkippedEnv"
                return RoundDecision.Continue
            }
            val origin = candidate.importRecordId?.let { dao.originId(candidate.id) }
            val training = origin?.let { importTraining(candidate.startAt, it) } ?: topicTraining(candidate.startAt)
            val distinguish = if (training) false else candidate.separateSpeakers ?: separateSpeakers(candidate.startAt)
            if (training) dao.topicTraining(candidate.id)
            dao.rememberSpeakers(candidate.id, distinguish)
            val file = File(candidate.path)
            state.audio = AsrAudio(file, file.extension, (candidate.endAt - candidate.startAt).coerceAtLeast(0),
                separateSpeakers = distinguish, pcmFile = sharedPcm?.find(file), speakerCount = candidate.speakerCount,
                sharedSpeech = if (SpeakerPrecheck.ENABLED && distinguish) sharedPcm?.speech(file) else null)
            state.origin = origin
            state.distinguish = distinguish
            if (state.usedLocal) localResume?.begin(candidate.id)
            val primary = recognizePrimary(state, round) ?: return RoundDecision.Continue
            completeSuccess(state, round, primary)
        } catch (e: Exception) {
            recordFailure(state, round, e)
            if (e is CancellationException) throw e
        } finally {
            finalize(state, round)
        }
        if (candidate.sourceId == "import" && (state.outcome == "Done" || state.outcome == "Empty")) {
            // 声纹失败不应把成功的转写改回失败；音频留待重试或三天上限清理。
            try { round.heavy.withLock { afterImport() } } catch (e: CancellationException) { throw e } catch (_: Exception) { }
        }
        return when (val error = state.error) {
            AsrError.Auth -> RoundDecision.Stop
            else -> when {
                state.unreachable && state.automatic -> RoundDecision.WaitNetwork
                error == AsrError.Network || state.unreachable -> RoundDecision.NetworkFailure
                error != null && error in TranscribePolicy.ROUND_STOPPERS -> RoundDecision.Retry
                else -> RoundDecision.Continue
            }
        }
    }

    private fun preflight(
        candidate: SegmentEntity,
        round: Round,
        selected: TranscribeSource?,
        deferred: LocalFallback?,
    ): Preflight {
        if (deferred != null) return Preflight.Ready("")
        if (selected?.canRunOffline == true && localResume?.deferred(candidate.id) == true) return Preflight.Decision(RoundDecision.Continue)
        if (selected != null && !sourceReady(selected)) { updateState(round.started, "指定转写方式未就绪"); return Preflight.Decision(RoundDecision.Continue) }
        if (selected == null && !ready()) return Preflight.Decision(RoundDecision.Continue)
        val value = try { if (selected != null) sourceKey(selected) else key() }
        catch (_: Exception) { updateState(round.started, "密钥安全读取失败，请重新填写"); return Preflight.Decision(RoundDecision.Continue) }
        if (!(selected?.let(sourceNetwork) ?: networkAllowed())) {
            updateState(round.started, "等待不计流量网络")
            return Preflight.Decision(if (round.hasOfficial) RoundDecision.WaitNetwork else RoundDecision.Retry)
        }
        // 清除/更换密钥后不继续使用本轮旧密钥。
        if (runCatching { identity() }.getOrDefault("") != round.configuration) return Preflight.Decision(RoundDecision.Stop)
        return Preflight.Ready(value)
    }

    private suspend fun reserve(state: Attempt) {
        val audio = state.audio
        // 官方转写按点数计费，不计入“云端转写用量”（分钟与 token），只记这段已发送
        if (state.selected == TranscribeSource.OfficialCloud) dao.addSegmentUsage(state.candidate.id, audio.durationMillis)
        else dao.reserveAudio(today(), audio.durationMillis, state.candidate.id)
        state.reserved = audio.durationMillis
        state.uploadReserved = true
    }

    private suspend fun recognize(state: Attempt): AsrResult {
        val audio = state.audio
        val beforeAudio = dao.audioSendGuard(state.candidate.id) { reserve(state) }
        return if (state.selected != null && provider is SourceAsrProvider)
            provider.recognize(state.selected, audio, state.credential, beforeAudio)
        else provider.recognize(audio, state.credential, beforeAudio)
    }

    /** 标记与云端请求同时做。本机识别开始前要先等它（避免两个模型同时占内存），返回前也一定做完（标记先于原话入库）。 */
    private suspend fun marking(
        state: Attempt,
        round: Round,
        cloud: suspend (awaitMark: suspend () -> Unit) -> AsrResult,
    ): AsrResult {
        if (!state.markDuringCloud) return cloud {}
        return coroutineScope {
            // 官方转写全程持有 heavy，此时本段就是持有者；其余来源另外排队。
            val marked = launch {
                if (state.selected == TranscribeSource.OfficialCloud) mark(state.candidate)
                else round.heavy.withLock { mark(state.candidate) }
            }
            val result = runCatching { cloud { marked.join() } }
            marked.join()
            result
        }.getOrThrow()
    }

    private suspend fun recognizeFallback(state: Attempt, round: Round, fallback: LocalFallback): AsrResult {
        state.primaryAttemptRecorded = true
        state.reserved = 0
        if (provider !is SourceAsrProvider || (state.deferred != null && !localFallbackReady())) throw fallback.failure
        return try {
            round.heavy.withLock { provider.recognize(TranscribeSource.Local, state.audio, "") {} }
                .also { state.primaryAttemptRecorded = false }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { throw fallback.failure }
    }

    /** 返回 null 表示云端失败已落账并转入本机攒批，本段本轮结束。 */
    private suspend fun handleCloudFailure(state: Attempt, round: Round, cloudError: AsrException): AsrResult? {
        val candidate = state.candidate
        val selected = state.selected
        if (state.automatic && cloudError.unsent) selected?.let { round.service.failed(it, now()) }
        val canSwitch = state.automatic && selected != null && allowsLocal(selected) && localFallbackReady()
        if (selected == null || provider !is SourceAsrProvider || !canSwitch ||
            (!cloudError.unsent && !TranscribePolicy.shouldFallBackToLocal(selected, false, cloudError.type, state.running.attempts)))
            throw cloudError
        if (cloudError.type == AsrError.Server && !cloudError.concurrencyLimited)
            round.service.failed(selected, now())
        val fallback = LocalFallback(selected, cloudError)
        val attempt = AsrAttemptEntity(segmentId = candidate.id, at = state.began, result = "Failed", errorType = cloudError.type.name,
            elapsedMillis = (now() - state.began).coerceAtLeast(0), sentMillis = state.reserved, logId = TranscribePolicy.safeLogId(cloudError.logId, state.credential))
        if (round.deferLocal != null) {
            // 这次云端失败先落账。兜底还没跑，保留原次数，让后续批次沿用原重试规则。
            withContext(NonCancellable) {
                dao.transaction {
                    dao.attempt(attempt)
                    // 请求途中被用户停掉的（卡 345）不再排进本机兜底
                    dao.findSegment(candidate.id)?.takeUnless { it.stoppedByUser }?.let { current ->
                        dao.update(current.copy(status = "Pending", attempts = candidate.attempts,
                            error = fallback.marker(), logId = attempt.logId))
                    }
                }
                state.primaryAttemptRecorded = true
                state.outcome = "Pending"
                round.deferLocal.requestBatch()
            }
            return null
        }
        // 先记下云端这次失败，再交给本机；本机也失败时仍按云端的错误走重试。
        dao.attempt(attempt)
        state.fellBack = fallback
        return recognizeFallback(state, round, fallback)
    }

    private suspend fun recognizePrimary(state: Attempt, round: Round): AsrResult? {
        val deferred = state.deferred
        if (deferred != null) return recognizeFallback(state, round, deferred)
        val candidate = state.candidate
        return try { when (state.selected) {
            TranscribeSource.Local -> round.heavy.withLock { recognize(state) }
            TranscribeSource.OfficialCloud -> {
                val scope = "segment:${candidate.id}:${candidate.startAt}:${candidate.endAt}"
                // 导入的录音每个文件一行，重新转写另成一行；实时录音按天合并（见 OfficialCloudAsr）
                val file = state.origin?.let { dao.importKey(it) }
                val run = if (file == null && state.redoRequestId == null) null else LedgerRun(
                    UUID.nameUUIDFromBytes("asr:${file ?: today()}:${state.redoRequestId != null}".encodeToByteArray()).toString(),
                    if (file != null) "import_asr" else null, if (state.redoRequestId != null) RunAction.Redo else RunAction.Manual)
                round.heavy.withLock {
                    marking(state, round) { awaitMark ->
                        withContext(OfficialAsrInvocation(scope, state.redoRequestId, chosen = candidate.asrSource == TranscribeSource.OfficialCloud.name) {
                            awaitMark()
                            state.usedLocal = true
                            localResume?.begin(candidate.id)
                        } + (run ?: EmptyCoroutineContext)) { recognize(state) }
                    }
                }
            }
            else -> marking(state, round) { recognize(state) }
        } } catch (cloudError: AsrException) {
            handleCloudFailure(state, round, cloudError)
        }
    }

    private suspend fun completeSuccess(state: Attempt, round: Round, primary: AsrResult) {
        val candidate = state.candidate
        val selected = state.selected
        val fellBack = state.fellBack
        if (state.automatic && fellBack == null) selected?.let { round.service.recovered(it) }
        val primaryElapsed = (now() - state.began).coerceAtLeast(0)
        if (selected != TranscribeSource.OfficialCloud && fellBack == null) withContext(NonCancellable) { dao.recordTokens(today(), primary.inputTokens, primary.outputTokens) }
        if (selected != TranscribeSource.OfficialCloud && fellBack == null) recordSpeed(selected, state.audio.durationMillis, primaryElapsed.coerceAtLeast(1))
        state.logId = TranscribePolicy.safeLogId(primary.logId, state.credential)
        val replacement = if (fellBack != null) null else requestFallback(candidate, selected, primary, state.audio) {
            dao.attempt(AsrAttemptEntity(segmentId = candidate.id, at = state.began, result = "Empty",
                errorType = null, elapsedMillis = primaryElapsed, sentMillis = state.reserved, logId = state.logId))
            state.primaryAttemptRecorded = true
        }
        val result = if (replacement != null) {
            state.logId = replacement.logId
            replacement.response
        } else primary
        state.outcome = if (result.sentences.isEmpty()) "Empty" else "Done"
        val lines = result.sentences.map { line ->
            TranscriptLineEntity(segmentId = candidate.id, startAt = candidate.startAt + line.startMillis,
                endAt = candidate.startAt + line.endMillis, text = line.text, speakerTag = candidate.importChannel?.takeIf { !state.distinguish && candidate.speakerCount != 0 }?.let { "channel:$it" } ?: line.speakerTag.takeIf { state.distinguish }, originalText = line.originalText)
        }
        dao.findSegment(candidate.id)?.let { current -> val completed = current.copy(status = state.outcome, completedAt = now(), error = null, nextRetryAt = null, logId = state.logId, voiceprintProcessedAt = if (state.distinguish || (candidate.importChannel != null && candidate.speakerCount != 0)) null else now(), firstFailedAt = null)
            if (current.redoPending) dao.completeRedo(completed, lines, now()) else dao.complete(completed, lines)
            if (state.usedLocal || selected == TranscribeSource.OfficialCloud) localResume?.success(candidate.id)
            if (lines.isNotEmpty()) round.producedLines.set(true) }
        fellBack?.let { fallback -> fallback.source?.let { onLocalFallback(it, fallback.reason) } }
    }

    private suspend fun recordFailure(state: Attempt, round: Round, e: Exception) {
        val candidate = state.candidate
        val selected = state.selected
        val error = when (e) {
            is CancellationException -> AsrError.Interrupted
            is AsrException -> e.type
            else -> AsrError.Storage
        }
        state.error = error
        state.logId = state.redoRequestId ?: TranscribePolicy.safeLogId((e as? AsrException)?.logId, state.credential)
        // 发音前的断网不耗费次数；已提交的请求即使断网也可能计费。
        val canRefundAttempt = !state.uploadReserved || selected == null || selected == TranscribeSource.Local
        val hasLocalProgress = state.usedLocal && localResume?.failed(candidate.id, e) == true
        // 只豁免确定未建立连接的请求。上传后失败仍受原有限制。
        state.unreachable = (e as? AsrException)?.unsent == true
        val attempts = if (state.unreachable || canRefundAttempt && (hasLocalProgress || error == AsrError.Network)) candidate.attempts else state.running.attempts
        val resume = hasLocalProgress && (canRefundAttempt || attempts < 5)
        val failedAt = now()
        val abandoned = error == AsrError.Audio || (e as? AsrException)?.detail == "录音文件已不存在"
        val quiet = !abandoned && !state.unreachable && candidate.error != WAITING_FOR_ASR_SERVICE && candidate.firstFailedAt?.let { failedAt - it > 259_200_000L } == true
        state.outcome = if (abandoned) "Abandoned" else if (quiet) "Quiet" else if (resume) "Pending" else "Failed"
        val reason = when {
            abandoned -> if (!File(candidate.path).isFile) "录音文件已不存在" else "录音损坏，无法转写"
            quiet -> "多次转写失败"
            state.unreachable -> WAITING_FOR_ASR_SERVICE
            else -> (e as? AsrException)?.detail ?: error.human
        }
        withContext(NonCancellable) {
            // 转写途中被用户停掉的（卡 345）保持停止，不再排回队列
            dao.findSegment(candidate.id)?.takeUnless { it.stoppedByUser }?.let { current -> dao.update(current.copy(status = state.outcome, completedAt = if (abandoned || quiet) failedAt else null, error = reason,
                firstFailedAt = when {
                    resume -> candidate.firstFailedAt
                    !state.unreachable && candidate.error == WAITING_FOR_ASR_SERVICE -> failedAt
                    else -> current.firstFailedAt ?: failedAt
                },
                attempts = attempts, nextRetryAt = if (resume || abandoned || quiet) null
                    else if (state.unreachable) TranscribePolicy.retryWhenUnreachableAt(current.firstFailedAt ?: failedAt, failedAt)
                    else TranscribePolicy.retryAt(error, attempts.coerceAtLeast(1), failedAt), logId = state.logId)) }
            updateState(round.started, reason)
        }
    }

    private suspend fun finalize(state: Attempt, round: Round) {
        try { if (state.outcome in setOf("Done", "Empty")) round.heavy.withLock { afterSegment(state.candidate) } }
        finally {
            sharedPcm?.release(File(state.candidate.path))
            withContext(NonCancellable) {
                currentCoroutineContext()[SegmentTimings]?.outcome = state.outcome
                if (!state.primaryAttemptRecorded) dao.attempt(AsrAttemptEntity(segmentId = state.candidate.id, at = state.began, result = state.outcome,
                    errorType = state.error?.name, elapsedMillis = (now() - state.began).coerceAtLeast(0), sentMillis = state.reserved, logId = state.logId))
                round.progress.withLock { updateProgress(round.total, ++round.done) }
            }
        }
    }

    private sealed interface Preflight {
        data class Ready(val credential: String) : Preflight
        data class Decision(val decision: RoundDecision) : Preflight
    }

    /** 单段转写的 mutable 现场；显式传给各阶段方法，避免巨型捕获闭包与状态机。 */
    private class Attempt(
        val candidate: SegmentEntity,
        val selected: TranscribeSource?,
        val credential: String,
        val deferred: LocalFallback?,
        val running: SegmentEntity,
        val began: Long,
        val automatic: Boolean,
    ) {
        lateinit var audio: AsrAudio
        var origin: Long? = null
        var distinguish: Boolean = false
        // 重做失败移交队列时沿用原请求编号，服务端可识别同一笔扣点；失败落库前也要保留。
        val redoRequestId: String? = candidate.logId?.takeIf { selected == TranscribeSource.OfficialCloud && candidate.redoPending }
        var markDuringCloud: Boolean = false
        var reserved: Long = 0
        var uploadReserved: Boolean = false
        var outcome: String = "Failed"
        var error: AsrError? = null
        var logId: String? = null
        var primaryAttemptRecorded: Boolean = false
        var usedLocal: Boolean = selected == TranscribeSource.Local && deferred == null
        var fellBack: LocalFallback? = deferred
        var unreachable: Boolean = false
    }

    private suspend fun restoreFallback(segment: SegmentEntity, configured: TranscribeSource?): LocalFallback {
        val marker = checkNotNull(segment.error)
        val fields = marker.removeSuffix("|unsent").split('|', limit = 4)
        val source = TranscribeSource.entries.find { it.name == fields.getOrNull(1) } ?: configured
        // 旧版只写等待标记，按片段找同一事务写入的失败记录，不受全局最近记录条数限制。
        val errorName = fields.getOrNull(2) ?: dao.lastAttemptError(segment.id)
        val type = AsrError.entries.find { it.name == errorName }
        val failure = if (type == null) AsrException(AsrError.Protocol, segment.logId, "云端转写失败")
            else AsrException(type, segment.logId, fields.getOrNull(3) ?: type.human, unsent = marker.endsWith("|unsent"))
        return LocalFallback(source, failure)
    }

    /** 一轮转写的共享现场；作为显式参数传给 [process]，避免巨型捕获闭包。 */
    private inner class Round(
        val started: Long,
        val configuration: String,
        val queueSource: TranscribeSource?,
        val deferLocal: DeferLocalAsr?,
        val progress: Mutex,
        val heavy: Mutex,
        val producedLines: AtomicBoolean,
        val service: ServiceRecovery,
        val reportedWait: AtomicBoolean,
    ) {
        var total: Int = 0
        var hasOfficial: Boolean = false
        var done: Int = 0

        fun configuredSource(segment: SegmentEntity) = segment.asrSource?.let(TranscribeSource::valueOf) ?: queueSource
        fun deferredLocal(segment: SegmentEntity) = segment.waitingForLocalFallback &&
            configuredSource(segment)?.let { it.canRunOffline || allowsLocal(it) } != false
        fun sourceOf(segment: SegmentEntity) =
            if (deferredLocal(segment)) TranscribeSource.Local else configuredSource(segment)
        suspend fun snapshot(window: CandidateWindow): Boolean {
            var explicit = false
            var deferred = false
            val coroutine = currentCoroutineContext()
            dao.visitCandidates(now()) { id, origin, error ->
                coroutine.ensureActive()
                val waiting = error?.substringBefore('|') == WAITING_FOR_LOCAL_FALLBACK
                if (origin != null || waiting) explicit = true
                val configured = origin?.let(TranscribeSource::valueOf) ?: queueSource
                val source = if (waiting && configured?.let { it.canRunOffline || allowsLocal(it) } != false)
                    TranscribeSource.Local else configured
                if (deferLocal != null && source?.canRunOffline == true) deferred = true
                else {
                    if (source == TranscribeSource.OfficialCloud) hasOfficial = true
                    window.add(id)
                }
            }
            if (deferred) deferLocal?.requestBatch()
            return explicit
        }
    }

    private enum class RoundDecision { Continue, Stop, Retry, NetworkFailure, WaitNetwork }

    private data class FallbackTranscript(val response: AsrResult, val logId: String?)

    private suspend fun requestFallback(
        segment: SegmentEntity,
        selected: TranscribeSource?,
        primary: AsrResult,
        audio: AsrAudio,
        recordPrimaryAttempt: suspend () -> Unit,
    ): FallbackTranscript? {
        val routed = provider as? SourceAsrProvider ?: return null
        val pinned = segment.asrSource != null || segment.redoPending
        if (!TranscribePolicy.shouldTryCustomFallback(selected, pinned, primary, doubaoFallback())) return null
        val custom = TranscribeSource.Custom
        if (!sourceNetwork(custom)) return null
        val credential = customFallbackCredential() ?: return null
        recordPrimaryAttempt()

        val started = now()
        var uploaded = 0L
        var response: AsrResult? = null
        var failure: Exception? = null
        fun sanitizedLog() = TranscribePolicy.safeLogId(response?.logId ?: (failure as? AsrException)?.logId, credential)
        try {
            val beforeAudio = dao.audioSendGuard(segment.id) {
                dao.reserveAudio(today(), audio.durationMillis, segment.id)
                uploaded = audio.durationMillis
            }
            response = routed.recognize(custom, audio, credential, beforeAudio)
        } catch (error: Exception) {
            failure = error
            if (error is CancellationException) throw error
        } finally {
            val elapsed = (now() - started).coerceAtLeast(0)
            val recognized = response
            val status = if (recognized == null) "CustomFallbackFailed"
                else if (recognized.sentences.isEmpty()) "CustomFallbackEmpty" else "CustomFallbackDone"
            val error = when (val cause = failure) {
                null -> null
                is CancellationException -> AsrError.Interrupted
                is AsrException -> cause.type
                else -> AsrError.Storage
            }
            withContext(NonCancellable) {
                dao.attempt(AsrAttemptEntity(segmentId = segment.id, at = started, result = status, errorType = error?.name,
                    elapsedMillis = elapsed, sentMillis = uploaded, logId = sanitizedLog()))
                if (recognized != null) {
                    dao.recordTokens(today(), recognized.inputTokens, recognized.outputTokens)
                    recordSpeed(custom, audio.durationMillis, elapsed.coerceAtLeast(1))
                }
            }
        }
        return response?.takeIf { it.sentences.isNotEmpty() }?.let { FallbackTranscript(it, sanitizedLog()) }
    }

    suspend fun test(audio: AsrAudio, credential: String, onResult: (AsrResult) -> Unit = {}): Result<String> = gate.withLock {
        val began = now()
        var reserved = 0L
        var result = "Failed"
        var error: AsrError? = null
        var logId: String? = null
        try {
            val beforeAudio = dao.audioSendGuard(null) {
                dao.reserveAudio(today(), audio.durationMillis, null)
                reserved = audio.durationMillis
            }
            val response = provider.recognize(audio, credential, beforeAudio)
            withContext(NonCancellable) { dao.recordTokens(today(), response.inputTokens, response.outputTokens) }
            onResult(response)
            result = if (response.sentences.isEmpty()) "Empty" else "Done"
            logId = TranscribePolicy.safeLogId(response.logId, credential)
            // 云端文字可能回显凭证：测试返回界面的内容额外去除密钥及其组成部分。
            var text = response.sentences.joinToString("") { it.text }
            (listOf(credential) + credential.split('-')).filter { it.isNotEmpty() }.forEach {
                text = text.replace(it, "[已隐藏]", ignoreCase = true)
            }
            Result.success("可用，识别出：${text.take(120).ifBlank { "（没有文字）" }}")
        } catch (e: Exception) {
            error = if (e is CancellationException) AsrError.Interrupted else (e as? AsrException)?.type ?: AsrError.Storage
            logId = TranscribePolicy.safeLogId((e as? AsrException)?.logId, credential)
            if (e is CancellationException) throw e
            Result.failure(AsrException(error, detail = (e as? AsrException)?.detail ?: error.human))
        } finally {
            withContext(NonCancellable) {
                dao.attempt(AsrAttemptEntity(segmentId = null, at = began, result = result, errorType = error?.name,
                    elapsedMillis = (now() - began).coerceAtLeast(0), sentMillis = reserved, logId = logId))
            }
        }
    }
}
