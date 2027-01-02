package app.resound.transcribe

import android.content.Context
import android.os.PowerManager
import android.os.BatteryManager
import androidx.work.*
import app.resound.PipelineProgress
import app.resound.ResoundApp
import app.resound.capture.CaptureTuning
import app.resound.capture.CaptureService
import app.resound.diagnostics.FailureNotes
import app.resound.digest.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class TranscribeScheduler(
    private val context: Context,
    private val settings: TranscribeSettings,
    private val captureAlive: () -> Boolean = { CaptureService.alive },
) {
    private val manager get() = WorkManager.getInstance(context)
    /** 整理要调大模型，只要求联网（与转写的 WiFi 设置无关） */
    private fun digestConstraints() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    /** 多久整理一次；由 ResoundApp 在整理设置就绪后装配 */
    var digestMinutes: () -> Int = { 30 }
    var digestTiming: AndroidDigestTiming? = null
    private val advanced get() = settings as? AndroidTranscribeSettings
    private val realtime get() = advanced?.realtime?.value == true
    private val queueReady get() = advanced?.queueReady ?: settings.ready.value
    private fun constraints(cloudRecovery: Boolean = false) = Constraints.Builder().setRequiredNetworkType(
        if (advanced?.offlineSource == true || (!cloudRecovery && advanced?.queueCanRunOffline == true)) NetworkType.NOT_REQUIRED
        else if (settings.wifiOnly.value) NetworkType.UNMETERED else NetworkType.CONNECTED).build()
    /** 唯一周期兜底仅提供执行机会，网络与各模式到期条件由流水线入口采样。 */
    fun schedule() = scheduleDigest()

    internal fun scheduleFallback(replace: Boolean = false) {
        for (legacy in listOf(PERIODIC, DIGEST_PERIODIC, TIMED_GUARD)) manager.cancelUniqueWork(legacy)
        manager.enqueueUniquePeriodicWork(PIPELINE_PERIODIC,
            if (replace) ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE else ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<TranscribeWork>(15, TimeUnit.MINUTES)
                .setInputData(workDataOf(TranscribeWork.MODE to TranscribeWork.MODE_AUTO))
                .setInitialDelay(15, TimeUnit.MINUTES).addTag(TAG).build())
    }
    /**
     * 用户主动触发：旧的立即任务如果只是在等退避重试，就替换掉马上跑（否则点了没反应）；
     * 如果正在执行（上传中），追加一次后续运行，覆盖当前快照之后新增的导入段。查询 WorkManager 状态放到后台线程。
     */
    fun runNow() = enqueueNow(manualDigest = false)
    fun runDigestNow() = enqueueNow(manualDigest = true)
    private fun enqueueNow(manualDigest: Boolean) {
        PipelineProgress.queued(if (manualDigest) "马上开始…" else waitingReason() ?: "马上开始…")
        Thread {
            try {
                synchronized(immediateLock) {
                    val work = manager.getWorkInfosForUniqueWork(IMMEDIATE).get()
                    // 补处理也走 full，但不能因此替换用户已经排队的重试意图。
                    if (!manualDigest && work.any { !it.state.isFinished && TranscribeWork.MANUAL_DIGEST in it.tags &&
                            it.state != WorkInfo.State.RUNNING }) return@synchronized
                    val running = work.any { it.state == WorkInfo.State.RUNNING }
                    manager.enqueueUniqueWork(IMMEDIATE, if (running) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE,
                        immediateRequest(manualDigest)).result.get()
                }
            } catch (e: Exception) {
                FailureNotes.record("pipeline/立即任务入队", e)
                PipelineProgress.queued("未能排队，请点重试整理")
            }
        }.start()
    }

    private fun immediateRequest(manual: Boolean, id: java.util.UUID? = null) =
        OneTimeWorkRequestBuilder<TranscribeWork>().addTag(TAG).apply {
            if (id != null) setId(id)
            // 手动重放缓存可离线执行。转写和新整理请求各自在发出前检查网络条件。
            if (manual) addTag(TranscribeWork.MANUAL_DIGEST) else setConstraints(constraints())
        }.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES).build()

    // 在线时仍沿用锁屏实时通道，只有确实要在本机跑时才攒批。
    private fun waitingForLocal(): Boolean {
        val config = advanced ?: return false
        if (!config.queueCanRunOffline) return false
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return true
        return !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
            (config.wifiOnly.value && !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    }

    /** 点了马上跑但条件不满足时，给人看的原因；满足返回 null */
    private fun waitingReason(): String? {
        if (advanced?.queueCanRunOffline == true) return null
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "等网络连上后开始"
        if (!caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) return "等网络连上后开始"
        if (settings.wifiOnly.value && !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            return "已设为只在 WiFi 下转写，连上 WiFi 后开始"
        return null
    }

    fun settingsChanged(scope: CoroutineScope) {
        schedule()
        scope.launch(Dispatchers.IO) {
            // 已排队的立即任务同步新网络约束，不取消正在上传的片段。
            manager.getWorkInfosForUniqueWork(IMMEDIATE).get().filter { it.state == WorkInfo.State.ENQUEUED }.forEach {
                manager.updateWork(immediateRequest(TranscribeWork.MANUAL_DIGEST in it.tags, it.id)).get()
            }
        }
    }
    fun scheduleDigest() {
        scheduleFallback()
        digestTiming?.let { timing ->
            DigestAlarm(context, timing).schedule()
            if (timing.mode.value == DigestMode.TimePoints && timing.timePoints.value.isNotEmpty()) recoverTimed()
            else manager.cancelUniqueWork(TIMED_NOW)
        }
    }
    fun recoverTimed(): Operation? {
        digestTiming?.pendingTimed() ?: return null
        return manager.enqueueUniqueWork(TIMED_NOW, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<TranscribeWork>()
                .setInputData(workDataOf(TranscribeWork.MODE to TranscribeWork.MODE_TIMED))
                .setConstraints(digestConstraints()).addTag(TAG).addTag(TIMED_TAG)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST).build())
    }
    /** 设置/系统时钟改变后重新调度；进程启动和闹钟接续不取消已触发的任务。 */
    fun timingChanged() { manager.cancelAllWorkByTag(TIMED_TAG); scheduleDigest() }
    /** 每存好一段录音调用。可能在本机推理的队列锁屏未充电时攒批，低电或偏热时交给周期兜底。 */
    suspend fun segmentSaved(pendingMillis: Long, topicPending: Boolean = false) = earlyMutex.withLock {
        if (!topicPending && (!queueReady || !EarlyTranscribe.deviceAllows(context, realtime, pendingMillis))) return@withLock
        val interactive = context.getSystemService(PowerManager::class.java).isInteractive
        val charging = context.getSystemService(BatteryManager::class.java).isCharging
        val local = advanced?.offlineSource == true || waitingForLocal()
        when {
            !interactive && !charging && !local && realtime && queueReady -> {
                if (captureAlive() && waitingReason() == null) cloudSaves.trySend(Unit)
                else enqueueEarly(Early.Recovery)
            }
            // 专题即使关闭实时转写也优先处理。
            topicPending -> runNow()
            EarlyTranscribe.shouldBatch(interactive, charging, local) -> enqueueEarly(Early.Batch)
            else -> enqueueEarly(Early.Immediate)
        }
    }

    // 片段已在 Room，只合并通知。最后一次检查之后到达的信号由外层循环接住。
    private val cloudSaves by lazy {
        val app = context as ResoundApp
        val saves = Channel<Unit>(Channel.CONFLATED)
        app.scope.launch {
            for (signal in saves) {
                try {
                    val retry = app.pipelineScheduler.screenOffRealtime(signalRemaining = { saves.trySend(Unit) }) {
                        realtime && advanced?.offlineSource == false && saves.tryReceive().isSuccess
                    }
                    if (retry) earlyMutex.withLock { enqueueEarly(Early.Retry) }
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    // 单轮异常不能结束后续消费。待转和中断片段仍由周期任务接手。
                    FailureNotes.record("transcribe/进程内实时转写", e)
                }
            }
        }
        saves
    }

    // 单独排队，云端任务退避时也能按时开始本机批次。
    internal suspend fun resumeService() = earlyMutex.withLock {
        enqueueEarly(Early.Immediate)
    }

    internal suspend fun enqueueDeferredBatch() = earlyMutex.withLock {
        enqueueEarly(Early.Batch, name = BATCH_TAG)
    }

    /** 校时后只恢复明显超出最大退避时间的自动转写，保留网络和攒批限制。 */
    internal suspend fun recoverClock(now: Long) = earlyMutex.withLock {
        for (name in listOf(EARLY_WORK, BATCH_TAG, TranscribeWork.RECOVERY)) {
            val infos = manager.getWorkInfosForUniqueWork(name).get()
            if (infos.any { it.state == WorkInfo.State.RUNNING }) continue
            val old = infos.firstOrNull { it.state == WorkInfo.State.ENQUEUED &&
                it.nextScheduleTimeMillis > now + 6 * 3_600_000L } ?: continue
            val kind = when {
                name == TranscribeWork.RECOVERY -> Early.Recovery
                BATCH_TAG in old.tags -> Early.Batch
                else -> Early.Immediate
            }
            manager.enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE,
                earlyRequest(constraints(cloudRecovery = kind == Early.Recovery), kind)).result.get()
        }
    }

    private fun enqueueEarly(kind: Early, name: String = kind.workName) {
        val infos = manager.getWorkInfosForUniqueWork(name).get()
        // 正在跑时补一轮覆盖快照后的新段。已有等待批次或补偿任务时直接并入。
        if (kind.mergeTag != null && infos.any { kind.mergeTag in it.tags &&
                it.state in setOf(WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED) }) return
        val running = infos.any { it.state == WorkInfo.State.RUNNING }
        // EARLY_WORK 链只有加急和攒批。加急后继还在等父任务时，尚未读取 Room 快照，
        // 可接住期间的所有新段。攒批有延迟，不能代替加急；没有正在执行的任务仍交给 KEEP。
        if (running && kind == Early.Immediate &&
            infos.any { it.state == WorkInfo.State.BLOCKED && BATCH_TAG !in it.tags }) return
        manager.enqueueUniqueWork(name, if (running) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP,
            earlyRequest(constraints(cloudRecovery = kind == Early.Recovery || kind == Early.Retry), kind)).result.get()
        if (name == BATCH_TAG) BackgroundTranscribeDiagnostics.record(context, "deferred-batch-enqueued")
    }

    /** 由录音服务的亮屏/接电广播调用；不创建空任务，也不取消当前正在推理的一轮。 */
    suspend fun resumeWaitingBatch(action: String?) = earlyMutex.withLock {
        if (action != android.content.Intent.ACTION_SCREEN_ON && action != android.content.Intent.ACTION_POWER_CONNECTED) return@withLock
        if (!realtime || !queueReady) return@withLock
        for (name in listOf(EARLY_WORK, BATCH_TAG)) {
            val waiting = manager.getWorkInfosForUniqueWork(name).get().filter { BATCH_TAG in it.tags &&
                it.state in setOf(WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED) }
            // 原位替换等待任务的请求参数，去掉延迟并加急。即使查询后它刚开始运行，
            // updateWork 也不会取消该轮推理；BLOCKED 任务保留父依赖，父轮结束即可接上。
            waiting.forEach { info ->
                val updated = runCatching { manager.updateWork(earlyRequest(constraints(), id = info.id)).get() }
                // 个别系统不允许原位改成加急：还在排队的就替换成立即执行（正在跑的不动，避免取消推理）
                if (updated.isFailure && info.state == WorkInfo.State.ENQUEUED)
                    manager.enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE, earlyRequest(constraints()))
            }
        }
    }
    fun observe() = manager.getWorkInfosByTagFlow(TAG)
    companion object {
        private val immediateLock = Any()
        private val earlyMutex = Mutex()
        internal const val BATCH_TAG = "transcribe-early-batch"
        internal enum class Early(val workName: String, val mergeTag: String? = null) {
            Immediate(EARLY_WORK), Batch(EARLY_WORK, BATCH_TAG),
            Recovery(TranscribeWork.RECOVERY, TranscribeWork.RECOVERY),
            Retry(TranscribeWork.RECOVERY, TranscribeWork.RECOVERY)
        }

        internal fun earlyRequest(constraints: Constraints, kind: Early = Early.Immediate,
                                  id: java.util.UUID? = null): OneTimeWorkRequest =
            OneTimeWorkRequestBuilder<TranscribeWork>().setConstraints(constraints).addTag(TAG)
                .setInputData(Data.Builder().putAll(BackgroundTranscribeDiagnostics.input())
                    .putBoolean(TranscribeWork.BATCHED, kind == Early.Batch).build())
                .apply {
                    if (id != null) setId(id)
                    kind.mergeTag?.let { addTag(it) }
                    when (kind) {
                        Early.Immediate -> setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                        Early.Batch -> setInitialDelay(CaptureTuning.BATCH_DELAY_MS, TimeUnit.MILLISECONDS)
                        Early.Recovery -> Unit
                        Early.Retry -> setInitialDelay(30, TimeUnit.SECONDS)
                    }
                }
                .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS).build()
        const val TAG = "transcribe"
        const val TIMED_TAG = "digest-timed"
        const val TIMED_GUARD = "digest-timed-guard"
        const val TIMED_NOW = "digest-timed-recovery"
        const val PIPELINE_PERIODIC = "pipeline-periodic"
        const val PERIODIC = "transcribe-periodic"
        const val IMMEDIATE = "transcribe-now"
        const val EARLY_WORK = "transcribe-early"
        const val DIGEST_PERIODIC = "digest-periodic"
        const val REALTIME_FALLBACK_MINUTES = 30L
    }
}
