package app.resound.transcribe

import app.resound.data.*
import app.resound.official.LedgerRun
import app.resound.official.RunAction
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.time.LocalDate
import java.util.UUID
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

    internal var localResume: app.resound.transcribe.local.LocalResumeQueue? = null

    suspend fun withIdleAudio(block: suspend () -> Unit) = gate.withLock { block() }

    /** 启动恢复与上传共用 gate；若已有任务运行，由该任务自己的启动恢复负责。 */
    suspend fun recoverOnStartup() {
        if (!gate.tryLock()) return
        try {
            val timestamp = now()
            val queueSource = defaultSource()
            localResume?.prepare(dao,queueSource)
            dao.recoverInterrupted(timestamp, queueSource?.name)
            cleanupImportedAudio(dao, timestamp)
        } finally { gate.unlock() }
    }
    /** true 表示仍有暂时错误，交 WorkManager 退避重试。 */
    suspend fun run(retryLocalFailures: Boolean = false): Boolean {
        val deferLocal = currentCoroutineContext()[DeferLocalAsr]
        // 进程内通知已被消费，遇到启动恢复或连接测试时等锁，避免错过这段录音。
        if (deferLocal?.continueRound != null) gate.lock() else if (!gate.tryLock()) return false
        var producedLines = false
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
            val queued = dao.candidates(now())
            if (!ready() && queued.none { it.asrSource != null || it.waitingForLocalFallback }) { updateState(started, "转写未就绪，请配置服务或下载本地模型"); return false }
            updateState(started, null)
            fun configuredSource(segment: SegmentEntity) = segment.asrSource?.let(TranscribeSource::valueOf) ?: queueSource
            fun deferredLocal(segment: SegmentEntity) = segment.waitingForLocalFallback &&
                configuredSource(segment)?.let { it.canRunOffline || allowsLocal(it) } != false
            fun sourceOf(segment: SegmentEntity) =
                if (deferredLocal(segment)) TranscribeSource.Local else configuredSource(segment)
            suspend fun eligible(rows: List<SegmentEntity>): List<SegmentEntity> {
                if (deferLocal == null) return rows
                val cloud = rows.filterNot { sourceOf(it)?.canRunOffline == true }
                if (cloud.size < rows.size) deferLocal.requestBatch()
                return cloud
            }
            var candidates = eligible(queued)
            var total = candidates.size
            val hasOfficial = candidates.any { sourceOf(it) == TranscribeSource.OfficialCloud }
            var done = 0
            val progress = Mutex()
            // 环境音、本地转写和声纹互斥；两路豆包仅重叠网络等待。
            val heavy = Mutex()
            updateProgress(total, done)
            val reportedWait = java.util.concurrent.atomic.AtomicBoolean()
            suspend fun process(candidate: SegmentEntity): RoundDecision {
                currentCoroutineContext().ensureActive()
                val selected = sourceOf(candidate)
                val automatic = !candidate.redoPending && candidate.asrSource == null &&
                    (selected == TranscribeSource.Custom || selected == TranscribeSource.Doubao)
                fun canSwitch() = automatic && allowsLocal(selected) && localFallbackReady()
                var deferred = if (deferredLocal(candidate)) restoreFallback(candidate, configuredSource(candidate)) else null
                if (automatic) {
                    val offline = !sourceNetwork(selected)
                    val cooling = service.waiting(selected, now())
                    if (offline || cooling) {
                        if (!canSwitch()) {
                            if (reportedWait.compareAndSet(false, true)) updateState(started, if (offline) "等待允许上传的网络" else WAITING_FOR_ASR_SERVICE)
                            return RoundDecision.WaitNetwork
                        }
                        if (deferLocal != null) {
                            deferLocal.requestBatch()
                            return RoundDecision.Continue
                        }
                        if (configuration != runCatching { identity() }.getOrDefault("")) return RoundDecision.Stop
                        deferred = LocalFallback(selected, AsrException(AsrError.Network,
                            detail = if (offline) "当前网络不允许上传" else "暂时无法连接服务", unsent = true))
                    }
                }
                val credential = if (deferred != null) "" else {
                    if (selected?.canRunOffline == true && localResume?.deferred(candidate.id) == true) return RoundDecision.Continue
                    if (selected != null && !sourceReady(selected)) { updateState(started, "指定转写方式未就绪"); return RoundDecision.Continue }
                    if (selected == null && !ready()) return RoundDecision.Continue
                    val value = try { if (selected != null) sourceKey(selected) else key() }
                    catch (_: Exception) { updateState(started, "密钥安全读取失败，请重新填写"); return RoundDecision.Continue }
                    if (!(selected?.let(sourceNetwork) ?: networkAllowed())) {
                        updateState(started, "等待不计流量网络")
                        return if (hasOfficial) RoundDecision.WaitNetwork else RoundDecision.Retry
                    }
                    // 清除/更换密钥后不继续使用本轮旧密钥。
                    if (runCatching { identity() }.getOrDefault("") != configuration) return RoundDecision.Stop
                    value
                }
                // 清理任务或本轮前一段的声纹收尾可能已删除过期导入音频，不能上传旧快照。
                // 缺失文件也走统一失败落库，避免永久留在队列。
                val running = candidate.copy(status = "Running", attempts = candidate.attempts + 1, nextRetryAt = null, error = null)
                if (dao.claim(candidate.id) == 0) return RoundDecision.Continue
                val began = now()
                var reserved = 0L
                var uploadReserved = false
                var outcome = "Failed"
                var error: AsrError? = null
                var logId: String? = null
                var primaryAttemptRecorded = false
                var unreachable = false
                var usedLocal = selected == TranscribeSource.Local && deferred == null
                // 重做失败移交队列时沿用原请求编号，服务端可识别同一笔扣点。
                val redoRequestId = candidate.logId?.takeIf { selected == TranscribeSource.OfficialCloud && candidate.redoPending }
                try {
                    if (!File(candidate.path).isFile) throw AsrException(AsrError.Audio, detail = "录音文件已不存在")
                    val markDuringCloud = !candidate.redoPending && deferred == null &&
                        selected != null && selected != TranscribeSource.Local && marksOnly(candidate)
                    if (!candidate.redoPending && !markDuringCloud && heavy.withLock { beforeTranscribe(candidate) } && dao.finishEnvSkip(candidate.id, now()) > 0) {
                        outcome = "SkippedEnv"
                        return RoundDecision.Continue
                    }
                    val origin = candidate.importRecordId?.let { dao.originId(candidate.id) }
                    val training = origin?.let { importTraining(candidate.startAt, it) } ?: topicTraining(candidate.startAt)
                    val distinguish = if (training) false else candidate.separateSpeakers ?: separateSpeakers(candidate.startAt)
                    if (training) dao.topicTraining(candidate.id)
                    dao.rememberSpeakers(candidate.id, distinguish)
                    val file = File(candidate.path)
                    val audio = AsrAudio(file, file.extension, (candidate.endAt - candidate.startAt).coerceAtLeast(0),
                        separateSpeakers = distinguish, pcmFile = sharedPcm?.find(file), speakerCount = candidate.speakerCount)
                    if (usedLocal) localResume?.begin(candidate.id)
                    suspend fun reserve() {
                        check(dao.findSegment(candidate.id) != null)
                        // 官方转写按点数计费，不计入“云端转写用量”（分钟与 token），只记这段已发送
                        if (selected == TranscribeSource.OfficialCloud) dao.addSegmentUsage(candidate.id, audio.durationMillis)
                        else dao.reserveAudio(today(), audio.durationMillis, candidate.id)
                        reserved += audio.durationMillis
                        uploadReserved = true
                    }
                    suspend fun recognize() = if (selected != null && provider is SourceAsrProvider)
                        provider.recognize(selected, audio, credential, ::reserve) else provider.recognize(audio, credential, ::reserve)
                    /** 标记与云端请求同时做。本机识别开始前要先等它（避免两个模型同时占内存），返回前也一定做完（标记先于原话入库）。 */
                    suspend fun marking(cloud: suspend (awaitMark: suspend () -> Unit) -> AsrResult): AsrResult {
                        if (!markDuringCloud) return cloud {}
                        return coroutineScope {
                            // 官方转写全程持有 heavy，此时本段就是持有者；其余来源另外排队。
                            val marked = launch { if (selected == TranscribeSource.OfficialCloud) mark(candidate) else heavy.withLock { mark(candidate) } }
                            val result = runCatching { cloud { marked.join() } }
                            marked.join()
                            result
                        }.getOrThrow()
                    }
                    var fellBack = deferred
                    suspend fun recognizeFallback(fallback: LocalFallback): AsrResult {
                        primaryAttemptRecorded = true
                        reserved = 0
                        if (provider !is SourceAsrProvider || (deferred != null && !localFallbackReady())) throw fallback.failure
                        return try {
                            heavy.withLock { provider.recognize(TranscribeSource.Local, audio, "") {} }
                                .also { primaryAttemptRecorded = false }
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { throw fallback.failure }
                    }
                    val primary = if (deferred != null) recognizeFallback(deferred) else try { when (selected) {
                        TranscribeSource.Local -> heavy.withLock { recognize() }
                        TranscribeSource.OfficialCloud -> {
                            val scope = "segment:${candidate.id}:${candidate.startAt}:${candidate.endAt}"
                            // 导入的录音每个文件一行，重新转写另成一行；实时录音按天合并（见 OfficialCloudAsr）
                            val file = origin?.let { dao.importKey(it) }
                            val run = if (file == null && redoRequestId == null) null else LedgerRun(
                                UUID.nameUUIDFromBytes("asr:${file ?: today()}:${redoRequestId != null}".encodeToByteArray()).toString(),
                                if (file != null) "import_asr" else null, if (redoRequestId != null) RunAction.Redo else RunAction.Manual)
                            heavy.withLock {
                                marking { awaitMark ->
                                    withContext(OfficialAsrInvocation(scope, redoRequestId, chosen = candidate.asrSource == TranscribeSource.OfficialCloud.name) {
                                        awaitMark()
                                        usedLocal = true
                                        localResume?.begin(candidate.id)
                                    } + (run ?: EmptyCoroutineContext)) { recognize() }
                                }
                            }
                        }
                        else -> marking { recognize() }
                    } } catch (cloudError: AsrException) {
                        if (automatic && cloudError.unsent) service.failed(selected, now())
                        if (selected == null || provider !is SourceAsrProvider || !canSwitch() ||
                            (!cloudError.unsent && !TranscribePolicy.shouldFallBackToLocal(selected, false, cloudError.type, running.attempts)))
                            throw cloudError
                        if (cloudError.type == AsrError.Server && !cloudError.concurrencyLimited)
                            service.failed(selected, now())
                        val fallback = LocalFallback(selected, cloudError)
                        val attempt = AsrAttemptEntity(segmentId = candidate.id, at = began, result = "Failed", errorType = cloudError.type.name,
                            elapsedMillis = (now() - began).coerceAtLeast(0), sentMillis = reserved, logId = TranscribePolicy.safeLogId(cloudError.logId, credential))
                        if (deferLocal != null) {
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
                                primaryAttemptRecorded = true
                                outcome = "Pending"
                                deferLocal.requestBatch()
                            }
                            return RoundDecision.Continue
                        }
                        // 先记下云端这次失败，再交给本机；本机也失败时仍按云端的错误走重试。
                        dao.attempt(attempt)
                        fellBack = fallback
                        recognizeFallback(fallback)
                    }
                    if (automatic && fellBack == null) service.recovered(selected)
                    val primaryElapsed = (now() - began).coerceAtLeast(0)
                    if (selected != TranscribeSource.OfficialCloud && fellBack == null) withContext(NonCancellable) { dao.recordTokens(today(), primary.inputTokens, primary.outputTokens) }
                    if (selected != TranscribeSource.OfficialCloud && fellBack == null) recordSpeed(selected, audio.durationMillis, primaryElapsed.coerceAtLeast(1))
                    logId = TranscribePolicy.safeLogId(primary.logId, credential)
                    val replacement = if (fellBack != null) null else requestFallback(candidate, selected, primary, audio) {
                        dao.attempt(AsrAttemptEntity(segmentId = candidate.id, at = began, result = "Empty",
                            errorType = null, elapsedMillis = primaryElapsed, sentMillis = reserved, logId = logId))
                        primaryAttemptRecorded = true
                    }
                    val result = if (replacement != null) {
                        logId = replacement.logId
                        replacement.response
                    } else primary
                    outcome = if (result.sentences.isEmpty()) "Empty" else "Done"
                    val lines = result.sentences.map { line ->
                        TranscriptLineEntity(segmentId = candidate.id, startAt = candidate.startAt + line.startMillis,
                            endAt = candidate.startAt + line.endMillis, text = line.text, speakerTag = candidate.importChannel?.takeIf { !distinguish && candidate.speakerCount != 0 }?.let { "channel:$it" } ?: line.speakerTag.takeIf { distinguish }, originalText = line.originalText)
                    }
                    dao.findSegment(candidate.id)?.let { current -> val completed = current.copy(status = outcome, completedAt = now(), error = null, nextRetryAt = null, logId = logId, voiceprintProcessedAt = if (distinguish || (candidate.importChannel != null && candidate.speakerCount != 0)) null else now(), firstFailedAt = null)
                        if (current.redoPending) dao.completeRedo(completed, lines, now()) else dao.complete(completed, lines)
                        if (usedLocal || selected == TranscribeSource.OfficialCloud) localResume?.success(candidate.id)
                        if (lines.isNotEmpty()) producedLines = true }
                    fellBack?.let { fallback -> fallback.source?.let { onLocalFallback(it, fallback.reason) } }
                } catch (e: Exception) {
                    error = when (e) {
                        is CancellationException -> AsrError.Interrupted
                        is AsrException -> e.type
                        else -> AsrError.Storage
                    }
                    logId = redoRequestId ?: TranscribePolicy.safeLogId((e as? AsrException)?.logId, credential)
                    // 发音前的断网不耗费次数；已提交的请求即使断网也可能计费。
                    val canRefundAttempt = !uploadReserved || selected == null || selected == TranscribeSource.Local
                    val hasLocalProgress = usedLocal && localResume?.failed(candidate.id, e) == true
                    // 只豁免确定未建立连接的请求。上传后失败仍受原有限制。
                    unreachable = (e as? AsrException)?.unsent == true
                    val attempts = if (unreachable || canRefundAttempt && (hasLocalProgress || error == AsrError.Network)) candidate.attempts else running.attempts
                    val resume = hasLocalProgress && (canRefundAttempt || attempts < 5)
                    val failedAt = now()
                    val abandoned = error == AsrError.Audio || (e as? AsrException)?.detail == "录音文件已不存在"
                    val quiet = !abandoned && !unreachable && candidate.error != WAITING_FOR_ASR_SERVICE && candidate.firstFailedAt?.let { failedAt - it > 259_200_000L } == true
                    outcome = if (abandoned) "Abandoned" else if (quiet) "Quiet" else if (resume) "Pending" else "Failed"
                    val reason = when {
                        abandoned -> if (!File(candidate.path).isFile) "录音文件已不存在" else "录音损坏，无法转写"
                        quiet -> "多次转写失败"
                        unreachable -> WAITING_FOR_ASR_SERVICE
                        else -> (e as? AsrException)?.detail ?: error.human
                    }
                    withContext(NonCancellable) {
                        // 转写途中被用户停掉的（卡 345）保持停止，不再排回队列
                        dao.findSegment(candidate.id)?.takeUnless { it.stoppedByUser }?.let { current -> dao.update(current.copy(status = outcome, completedAt = if (abandoned || quiet) failedAt else null, error = reason,
                            firstFailedAt = when {
                                resume -> candidate.firstFailedAt
                                !unreachable && candidate.error == WAITING_FOR_ASR_SERVICE -> failedAt
                                else -> current.firstFailedAt ?: failedAt
                            },
                            attempts = attempts, nextRetryAt = if (resume || abandoned || quiet) null
                                else if (unreachable) TranscribePolicy.retryWhenUnreachableAt(current.firstFailedAt ?: failedAt, failedAt)
                                else TranscribePolicy.retryAt(error, attempts.coerceAtLeast(1), failedAt), logId = logId)) }
                        updateState(started, reason)
                    }
                    if (e is CancellationException) throw e
                } finally {
                    try { if (outcome in setOf("Done", "Empty")) heavy.withLock { afterSegment(candidate) } }
                    finally {
                    sharedPcm?.release(File(candidate.path))
                    withContext(NonCancellable) {
                        currentCoroutineContext()[SegmentTimings]?.outcome = outcome
                        if (!primaryAttemptRecorded) dao.attempt(AsrAttemptEntity(segmentId = candidate.id, at = began, result = outcome,
                            errorType = error?.name, elapsedMillis = (now() - began).coerceAtLeast(0), sentMillis = reserved, logId = logId))
                        progress.withLock { updateProgress(total, ++done) }
                    }
                    }
                }
                if (candidate.sourceId == "import" && outcome in setOf("Done", "Empty")) {
                    // 声纹失败不应把成功的转写改回失败；音频留待重试或三天上限清理。
                    try { heavy.withLock { afterImport() } } catch (e: CancellationException) { throw e } catch (_: Exception) { }
                }
                if (error == AsrError.Auth) return RoundDecision.Stop
                if (unreachable && automatic) return RoundDecision.WaitNetwork
                if (error == AsrError.Network || unreachable) return RoundDecision.NetworkFailure
                if (error in TranscribePolicy.ROUND_STOPPERS) return RoundDecision.Retry
                return RoundDecision.Continue
            }
            var index = 0
            var waitsForNetwork = false
            var retryAfterNetworkFailure = false
            while (true) {
                currentCoroutineContext().ensureActive()
                if (index == candidates.size) {
                    if (deferLocal?.continueRound?.invoke(false) != true) break
                    // 仍在本轮 gate 内，复用相同的来源筛选、双路并发和失败退避。
                    candidates = eligible(dao.candidates(now()))
                    total += candidates.size
                    index = 0
                    continue
                }
                val first = candidates[index]
                fun cloud(segment: SegmentEntity) = sourceOf(segment) == TranscribeSource.Doubao
                val count = if (cloud(first) && DoubaoConcurrency.global.limit == 2 && index + 1 < candidates.size && cloud(candidates[index + 1])) 2 else 1
                val batch = candidates.subList(index, index + count)
                val decisions = coroutineScope { batch.map { segment -> async {
                    val timing = SegmentTimings(segment.id, sourceOf(segment), segment.endAt - segment.startAt)
                    withContext(timing) { try { process(segment) } finally { recordTiming(timing.line()) } }
                } }.awaitAll() }
                index += count
                if (retryAfterNetworkFailure) continue
                val networkFailed = RoundDecision.NetworkFailure in decisions
                if (networkFailed && deferLocal == null) {
                    // 本轮仍需重试。只完成快照中尚未处理的等待兜底段，停止发起云端请求。
                    retryAfterNetworkFailure = true
                    candidates = candidates.subList(index, candidates.size).filter { it.waitingForLocalFallback }
                    index = 0
                    continue
                }
                if (RoundDecision.Stop in decisions) return false
                if (networkFailed || RoundDecision.Retry in decisions) return true
                waitsForNetwork = waitsForNetwork || RoundDecision.WaitNetwork in decisions
                if (index < candidates.size && deferLocal?.continueRound?.invoke(true) == false) break
            }
            return retryAfterNetworkFailure || waitsForNetwork || dao.earliestRetry() != null
        } finally {
            try {
                try { sharedPcm?.clear() } finally { endBatch() }
                updateProgress(0, 0)
            } finally { gate.unlock(); if (producedLines) afterRound() }
        }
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
            response = routed.recognize(custom, audio, credential) {
                check(dao.findSegment(segment.id) != null)
                uploaded = audio.durationMillis
                dao.reserveAudio(today(), uploaded, segment.id)
            }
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
            val response = provider.recognize(audio, credential) {
                reserved = audio.durationMillis
                dao.reserveAudio(today(), reserved, null)
            }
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
