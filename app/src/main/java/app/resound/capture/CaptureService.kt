package app.resound.capture

import app.resound.transcribe.stablePlaybackPause
import kotlinx.coroutines.flow.catch
import app.resound.diagnostics.FailureNotes
import app.resound.diagnostics.ExitRecords
import app.resound.onboarding.LocalOnboarding
import app.resound.transcribe.PlaybackOverride
import app.resound.digest.DigestMode
import app.resound.AppGraph
import android.media.AudioManager

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationManagerCompat
import app.resound.ResoundApp
import app.resound.importer.AndroidFolderImports
import app.resound.audio.*
import app.resound.data.HeartbeatEntity
import app.resound.data.AppPowerEntity
import app.resound.transcribe.local.LocalAsrCpu
import app.resound.screentime.PlaybackListenerService
import app.resound.night.NightPresentation
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.Executors

/** 仅手机实时收音放宽到累计半秒，检测门槛和其他输入保持原值。 */
internal fun liveCaptureSensitivity(kind: InputKind): VadSensitivity {
    val profile = VadSensitivity.forInput(kind)
    return if (kind == InputKind.Phone) profile.copy(minSpeechSamples = CaptureTuning.SAMPLE_RATE / 2) else profile
}

/** 仅隔离附带统计和调度失败，不能吞掉停止、取消或录音保存异常。 */
internal inline fun captureMaintenance(site: String, block: () -> Unit) {
    try { block() }
    catch (e: CancellationException) { throw e }
    catch (e: Exception) { FailureNotes.record(site, e) }
}

/** 一个串行调度器管理命令/状态/心跳，麦克风读取和文件编码各自使用 IO。 */
class CaptureService : Service() {
    private val dispatcher = Executors.newSingleThreadExecutor { r -> Thread(r, "capture-state") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private data class Command(val intent: Intent, val completion: CompletableDeferred<Unit>? = null)
    private val commands = Channel<Command>(Channel.UNLIMITED)
    private val inputProgress = PhoneInputProgress()
    private var receivedSamples = 0L
    private var processedSamples = 0L
    @Volatile private var discardOnFinish = false
    private val app get() = application as ResoundApp
    private val store get() = app.store
    private val holders by lazy { MicHolderGuess(this) }
    private val controller get() = app.controller
    private var capture: Job? = null
    @Volatile private var speakerPause: Boolean? = null
    private var speakerSource: PlaybackSource? = null
    private var lastPlaybackObservation: PlaybackObservation? = null
    private var playbackRule = PlaybackOverride.Default
    private var resumeTimer: Job? = null
    private var heartbeat: Job? = null
    private var initialized = false
    private var normalStop = false
    private val beatMutex = Mutex()
    private var intervalStart = 0L
    private var state = CaptureState.Stopped
    private val session = UUID.randomUUID().toString()
    private val micClock = MicOpenClock(SystemClock::elapsedRealtime)
    private val phoneMic = PhoneMicGate { PhoneMicGate.read(getSystemService(AudioManager::class.java)) }
    private val muteReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_MICROPHONE_MUTE_CHANGED) phoneMic.refresh()
        }
    }
    private var watchingMute = false
    private val chargeEpoch = java.util.concurrent.atomic.AtomicLong(0)
    @Volatile private var screenInteractive = true
    private val powerReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> {
                    screenInteractive = true
                    phoneMic.refresh()
                    if (CaptureWatchdog.overdue(store.prefs.getLong("heartbeat", 0), System.currentTimeMillis(), false))
                        probeHeartbeat()
                }
                Intent.ACTION_SCREEN_OFF -> screenInteractive = false
                Intent.ACTION_POWER_CONNECTED, Intent.ACTION_POWER_DISCONNECTED -> chargeEpoch.incrementAndGet()
            }
            if (intent?.action == Intent.ACTION_SCREEN_ON || intent?.action == Intent.ACTION_POWER_CONNECTED) {
                // 补跑失败不能影响录音服务；下一段录音或周期转写会兜底
                scope.launch(Dispatchers.IO) { runCatching { app.resumeWaitingTranscriptionBatch(intent.action) } }
            }
        }
    }
    private val threadCpuDiagnostics = ThreadCpuDiagnostics()
    /** 卡 371：这 10 分钟收到的声音有多大，只记数字 */
    private val soundLevel = SoundLevelMeter()
    private suspend fun samplePower() {
        val epoch = chargeEpoch.get()
        val (percent, charging) = store.battery()
        val charge = getSystemService(android.os.BatteryManager::class.java)
            .getLongProperty(android.os.BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
        val asrCpu = LocalAsrCpu.meter.totalMs
        store.dao.appPower(AppPowerEntity(
            at = System.currentTimeMillis(), elapsedMs = SystemClock.elapsedRealtime(), session = session,
            cpuMs = android.os.Process.getElapsedCpuTime() + asrCpu,
            txBytes = android.net.TrafficStats.getUidTxBytes(android.os.Process.myUid()),
            rxBytes = android.net.TrafficStats.getUidRxBytes(android.os.Process.myUid()),
            micMs = micClock.totalMillis(), charging = charging.takeIf { epoch == chargeEpoch.get() }, chargeEpoch = epoch,
            capacityMah = AppPowerModel.capacityMah(charge, percent)))
        threadCpuDiagnostics.record(this, charging.takeIf { epoch == chargeEpoch.get() }, state.name, soundLevel.take(), asrCpu)
    }
    private var nightCapture: app.resound.night.NightCapture? = null
    private var wakeLock: PowerManager.WakeLock? = null

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun observePlayback() {
        // 持续外放时每秒复查来源，复用最近的观测，系统播放状态由监视器按回调和兜底检查更新。
        val observations = AppGraph.playback.observations.transformLatest { observation ->
            emit(observation)
            while (observation.state.speakerPlaying) {
                delay(1_000)
                emit(observation)
            }
        }
        combine(observations, PlaybackListenerService.activeSources, AppGraph.playbackSettings.preferences) {
            raw, sessions, prefs ->
            val at = System.currentTimeMillis()
            val elapsed = SystemClock.elapsedRealtime()
            val media = resolvePlaybackSource(sessions, null, elapsed)
            val observation = raw.forNoRecord(media.sessionKey != null &&
                prefs.rule(media.source.pkg) == PlaybackOverride.NoRecord)
            val audible = observation.state.speakerPlaying
            val attribution = if (audible) {
                if (media.sessionKey != null) media
                else resolvePlaybackSource(emptyList(), app.foregroundPlayback.current(at), elapsed)
            } else null
            val source = attribution?.source
            val previous = speakerSource
            speakerSource = source
            lastPlaybackObservation = observation
            playbackRule = prefs.rule(source?.pkg)
            val before = app.playbackSession.canRemember
            val identity = attribution?.sessionKey ?: source?.let { "${it.kind}:${it.pkg.orEmpty()}" }
            app.playbackSession.update(observation.state.playing, audible, identity, playbackRule, at)
            if (initialized && before != app.playbackSession.canRemember) refreshOngoing()
            source?.pkg?.let { pkg ->
                runCatching { AppGraph.playbackApps.record(pkg, at, source != previous) }.onFailure {
                    FailureNotes.record("capture/playback-app-history", it)
                }
            }
            if (AppGraph.isPlaybackHintsReady) runCatching {
                AppGraph.playbackHints.observe(at, audible, source?.pkg, playbackRule, source?.pkg in prefs.apps)
            }.onFailure { FailureNotes.record("capture/playback-hints", it) }
            reportPlayback(at)
            audible && playbackRule == PlaybackOverride.NoRecord
        }.stablePlaybackPause().catch { e ->
            FailureNotes.record("capture/speaker-pause", e)
            emit(false)
        }.collect { pause ->
            speakerPause = pause
            if (pause) capture?.cancel()
            if (initialized) commands.trySend(Command(Intent().setAction(RECHECK)))
        }
    }

    private fun reportPlayback(at: Long) {
        val observation = lastPlaybackObservation ?: return
        runCatching {
            app.playbackDiagnostics.record(at, observation, speakerSource, playbackRule, controller.status.value.isSpeakerPause)
        }.onFailure { FailureNotes.record("capture/playback-diagnostics", it) }
    }

    override fun onCreate() {
        super.onCreate()
        nightCapture = (AppGraph.night as? app.resound.night.AndroidNight)?.capture(scope)
        alive = true
        instance = this
        folderImports()?.recordingChanged()
        // 服务存活期间保持外放监视订阅，随 scope 取消而注销系统回调。
        scope.launch { observePlayback() }
        // 3 秒内还没拿到外放状态（系统回调异常等），按“不在外放”开始录音，之后状态到了再按规则暂停。
        scope.launch {
            kotlinx.coroutines.delay(3_000)
            if (speakerPause == null) {
                speakerPause = false
                if (initialized) commands.trySend(Command(Intent().setAction(RECHECK)))
            }
        }
        registerReceiver(powerReceiver, android.content.IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF)
        })
        captureMaintenance("capture/mute-register") {
            androidx.core.content.ContextCompat.registerReceiver(this, muteReceiver,
                android.content.IntentFilter(AudioManager.ACTION_MICROPHONE_MUTE_CHANGED),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
            watchingMute = true
        }
        screenInteractive = getSystemService(PowerManager::class.java).isInteractive
        scope.launch {
            try { for (command in commands) {
                try { handle(command.intent); command.completion?.complete(Unit) }
                catch (e: Exception) { command.completion?.completeExceptionally(e); throw e }
            } }
            catch (e: Exception) {
                if (e is CancellationException) throw e
                fail("服务异常：${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (store.prefs.getBoolean("enabled", false)) {
            captureMaintenance("capture/task-removed") { CaptureWatchdog.afterTaskRemoved(this) }
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun automatic(intent: Intent) = when (intent.getStringExtra("route")) {
        "system-sticky", "foreground-recovery", "recovery-notice" -> true
        else -> false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if ((intent == null || automatic(intent)) && !store.prefs.getBoolean("enabled", false)) {
            normalStop = true
            stopSelf(); return START_NOT_STICKY
        }
        val command = intent ?: Intent().setAction(START).putExtra("route", "system-sticky")
        // 停止也不创建新的录音会话。
        if (command.action == STOP) { commands.trySend(Command(command)); return START_NOT_STICKY }
        if (!CaptureNotifications.permitted(this)) {
            controller.update(CaptureState.NoPermission)
            stopSelf(); return START_NOT_STICKY
        }
        try {
            startForegroundWithLocation()
        } catch (_: RuntimeException) {
            controller.update(CaptureState.NoPermission)
            CaptureNotifications.interrupted(this)
            stopSelf(); return START_NOT_STICKY
        }
        commands.trySend(Command(command))
        return START_STICKY
    }
    private suspend fun handle(intent: Intent) {
        if (automatic(intent) && !store.prefs.getBoolean("enabled", false)) {
            if (!initialized) { normalStop = true; stopSelf() }
            return
        }
        if (intent.action == RECHECK && (!initialized || !store.prefs.getBoolean("enabled", false))) return
        if (intent.action == REMEMBER_PLAYBACK) {
            if (initialized && speakerSource != null) app.playbackSession.remember(System.currentTimeMillis())
            refreshOngoing()
            return
        }
        if (intent.action == DISCARD_CURRENT) {
            val wasCapturing = capture?.isActive == true
            discardOnFinish = true
            try { capture?.cancelAndJoin(); capture = null }
            finally { discardOnFinish = false }
            // 只换录音协程，服务、心跳、暂停计时均不重启。
            if (wasCapturing) { releaseWakeLock(); reconcilePause() }
            return
        }
        if (intent.action == STOP) {
            heartbeat?.cancelAndJoin()
            capture?.cancelAndJoin(); capture = null
            resumeTimer?.cancel(); cancelAlarm()
            if (initialized) {
                beat()
                captureMaintenance("capture/final-power") { samplePower() }
                captureMaintenance("capture/stop-event") { store.event(WatchdogEventType.ServiceStopped, "用户正常停止") }
            }
            captureMaintenance("capture/watchdog-cancel") { CaptureWatchdog.cancel(this) }
            normalStop = true
            store.prefs.edit().putBoolean("enabled", false).putBoolean("unclean", false).putLong("pausedUntil", 0).putLong("manualPausedUntil", 0).remove("quietName").commit()
            transition(CaptureState.Stopped)
            releaseWakeLock()
            stopLocation()
            AppGraph.handoffLink()
            stopForeground(STOP_FOREGROUND_REMOVE)
            CaptureNotifications.clearInterruption(this)
            NotificationManagerCompat.from(this).cancel(CaptureNotifications.SILENT_MIC)
            stopSelf(); return
        }
        if (!initialized) {
            val now = System.currentTimeMillis()
            if (store.prefs.getBoolean("unclean", false)) {
                val lastHeartbeat = store.prefs.getLong("heartbeat", now).takeIf { it in 1..now } ?: now
                val gaps = QuietRules.recordingGaps(app.quietSchedule.rules.value, lastHeartbeat, now,
                    java.time.ZoneId.systemDefault(), store.prefs.getLong("manualPausedUntil", 0), store.prefs.getLong("quietSkipUntil", 0))
                if (gaps.isNotEmpty()) {
                    var reason = ""
                    captureMaintenance("capture/exit-cause") {
                        LocalOnboarding.captureInterrupted(this)
                        withTimeoutOrNull(150L) { app.exitScan.join() }
                        ExitRecords(this).captureCause(lastHeartbeat, now)?.let { reason = " 退出原因=${it.name}" }
                    }
                    for ((from, to) in gaps) store.event(WatchdogEventType.Killed,
                        "上次未正常停止，排除暂停后缺口约 ${to - from}ms（上界估计）$reason", from, to)
                }
                store.event(WatchdogEventType.Recovered, "恢复途径=${intent.getStringExtra("route") ?: "unknown"}")
            }
            BackgroundTrace.started(this, now, store.prefs.getLong("heartbeat", 0).takeIf {
                it > 0 && store.prefs.getBoolean("unclean", false)
            }, intent.getStringExtra("route"))
            // 诊断查询可以挂起，用户可能在等待期间关闭了收音。
            if (automatic(intent) && !store.prefs.getBoolean("enabled", false)) {
                normalStop = true
                stopSelf()
                return
            }
            store.prefs.edit().putBoolean("enabled", true).putBoolean("unclean", true).putLong("heartbeat", now).commit()
            initialized = true; intervalStart = now
            store.event(WatchdogEventType.ServiceStarted, "启动途径=${intent.getStringExtra("route")}")
            CaptureNotifications.clearInterruption(this)
            captureMaintenance("capture/power") { store.sampleBattery(); samplePower() }
            captureMaintenance("capture/watchdog") { CaptureWatchdog.schedule(this) }
            ensureHeartbeat()
        }
        when (intent.action) {
            PAUSE -> {
                val until = manualPauseEnd(System.currentTimeMillis(), intent.getIntExtra("minutes", 60), intent.getLongExtra("until", 0))
                store.prefs.edit().putLong("manualPausedUntil", until).commit()
                reconcilePause()
            }
            RESUME -> {
                store.prefs.edit().putLong("manualPausedUntil", 0).commit()
                app.quietSchedule.resume()
                reconcilePause()
            }
            else -> reconcilePause()
        }
        if (intent.action == RECHECK && intent.getBooleanExtra("periodic", false)) {
            val phoneActive = capture?.isActive == true && !playbackHeld && speakerPause == false &&
                app.inputs.status.value.using.kind == InputKind.Phone && !plannedPause()
            if (inputProgress.stalled(phoneActive, state, receivedSamples, processedSamples, SystemClock.elapsedRealtime())) {
                // 只在原录音服务内重开。等待旧输入正常收尾，决不并行持有两个麦克风。
                val old = capture ?: return
                if (!inputProgress.closeStalled(old)) {
                    CaptureNotifications.interrupted(this, stalled = true)
                    old.invokeOnCompletion { commands.trySend(Command(Intent().setAction(RECHECK))) }
                    return
                }
                capture = null
                captureMaintenance("capture/stalled-input") {
                    store.event(WatchdogEventType.MicBusy, "手机麦克风连续两次巡检无新采样，重新检查收音")
                }
                if (store.prefs.getBoolean("enabled", false)) reconcilePause()
            }
        }
        if (intent.action == RECHECK && intent.getBooleanExtra("probeHeartbeat", false)) {
            beat()
            ensureHeartbeat()
        }
    }
    private fun ensureHeartbeat() {
        if (heartbeat?.isActive == true) return
        heartbeat = scope.launch {
            var batteryAt = SystemClock.elapsedRealtime()
            while (isActive) {
                delay(CaptureTuning.HEARTBEAT_MS); beat()
                if (commands.trySend(Command(Intent().setAction(RECHECK).putExtra("periodic", true))).isFailure) break
                if (SystemClock.elapsedRealtime() - batteryAt >= CaptureTuning.BATTERY_MS) {
                    captureMaintenance("capture/power") { store.sampleBattery(); samplePower() }
                    batteryAt = SystemClock.elapsedRealtime()
                }
            }
        }
    }
    private suspend fun reconcilePause() {
        val plan = app.quietSchedule.capturePlan()
        if (plan != null) pauseUntil(plan.until, plan.quietName)
        else if (speakerPause == null) return // 等本次服务的第一条播放状态和来源，再打开麦克风。
        else if (speakerPause == true) pauseForSpeaker()
        else if (playbackHeld) {
            capture?.cancelAndJoin(); capture = null
            releaseWakeLock()
            // 临时让麦仍属于服务正常运行：不记手动暂停、MicBusy 或漏录。
            if (controller.status.value.isSpeakerPause) store.event(WatchdogEventType.Resumed, "外放暂停结束")
            transition(CaptureState.Listening)
            refreshNotification(false)
        } else resumeCapture()
    }
    private suspend fun pauseForSpeaker() {
        if (controller.status.value.isSpeakerPause) return
        capture?.cancelAndJoin()
        capture = null
        releaseWakeLock()
        resumeTimer?.cancel()
        cancelAlarm()
        store.prefs.edit().putLong("pausedUntil", 0).remove("quietName").commit()
        transition(CaptureState.Paused, detail = SPEAKER_PAUSE_DETAIL)
        store.event(WatchdogEventType.Paused, SPEAKER_PAUSE_DETAIL)
        syncLocation()
        refreshNotification(true)
    }
    private suspend fun pauseUntil(until: Long, quietName: String? = null) {
        val old = controller.status.value
        if (state == CaptureState.Paused && old.pausedUntil == until && old.quietName == quietName) { refreshNotification(true); return }
        capture?.cancelAndJoin(); capture = null
        resumeTimer?.cancel()
        transition(CaptureState.Paused, until, quietName = quietName)
        releaseWakeLock()
        store.prefs.edit().putLong("pausedUntil", until).putString("quietName", quietName).commit()
        syncLocation()
        val clock = java.time.Instant.ofEpochMilli(until).atZone(java.time.ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
        store.event(WatchdogEventType.Paused, if (quietName == null) "暂停至 $until" else "停录时段：$quietName，至 $clock")
        CaptureResumeReceiver.schedule(this, until)
        resumeTimer = scope.launch { delay((until - System.currentTimeMillis()).coerceAtLeast(0)); commands.send(Command(Intent().setAction(RECHECK).putExtra("route", "pause-timer"))) }
        refreshNotification(true)
    }
    private suspend fun resumeCapture() {
        if (playbackHeld || speakerPause != false) return
        // 稳态心跳不重复撤闹钟、写暂停偏好。等待已取消的旧输入收尾后再切换。
        if (capture?.isActive == true) {
            // 定位来源或权限可能恢复，保留原有的重试机会。
            syncLocation()
            return
        }
        // 旧输入取消超时后由下次巡检再试，不能堵住整个命令队列。
        if (inputProgress.waitingForClose) return
        capture?.join()
        inputProgress.reset()
        val wasPaused = state == CaptureState.Paused || store.prefs.getLong("pausedUntil", 0) > 0
        resumeTimer?.cancel(); resumeTimer = null; cancelAlarm()
        store.prefs.edit().putLong("pausedUntil", 0).putLong("manualPausedUntil", 0).remove("quietName").commit()
        syncLocation()
        if (wasPaused) store.event(WatchdogEventType.Resumed, "暂停结束或用户恢复")
        ensureWakeLock()
        transition(CaptureState.Listening)
        if (playbackHeld || speakerPause != false) {
            releaseWakeLock()
            return
        }
        refreshNotification(false)
        capture = scope.launch {
            try { listen() }
            catch (e: Exception) {
                if (e is CancellationException) throw e
                fail("录音收尾异常：${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }
    private suspend fun listen() {
        app.segmentFiles.awaitReady()
        app.cardDevices.recording(true)
        try {
            InputSwitchLoop(playbackYieldSnapshots(app.inputs.snapshots, BluetoothYieldSettings(this).changes,
                AppGraph.playback.updates.map { it.playing }), SystemClock::elapsedRealtime).run(onUnchanged = { route, note ->
                if (app.inputs.status.value.using.key == route.device.key) {
                    app.inputs.report(route.device, note)
                    refreshNotification(false)
                }
            }) { route, note ->
                if (note?.startsWith(MicYield.PLAYBACK) == true) {
                    store.event(WatchdogEventType.MicBusy, note)
                    app.inputs.report(route.device, note)
                    refreshNotification(false)
                    if (route.pausedForPlayback) {
                        controller.level(0f)
                        transition(CaptureState.MicBusy, detail = note)
                        // 用户选择播放时暂停，当前已没有设备在录。新来源打开前会重新获取。
                        releaseWakeLock()
                        try { awaitCancellation() } finally {
                            finishPlaybackYield(route)
                        }
                    }
                }
                // 播放暂停期间设备可能休眠，唤醒后不能越过手动暂停或计划停录边界。
                if (wakeLock?.isHeld != true) awaitResumeAllowed()
                try {
                    if (route.device.kind == InputKind.Phone) listenOnPhone(route, note)
                    else {
                        ensureWakeLock()
                        listenTo(route, note)
                    }
                } finally {
                    if (note?.startsWith(MicYield.PLAYBACK) == true)
                        finishPlaybackYield(route)
                }
            }
        } finally { app.cardDevices.recording(false) }
    }
    private suspend fun finishPlaybackYield(route: InputRoute) = withContext(NonCancellable) {
        if (!route.pausedForPlayback) store.event(WatchdogEventType.MicReleased, "播放让麦等待结束，重新选择录音输入")
        app.inputs.report(route.device, null)
        refreshNotification(false)
    }
    private suspend fun awaitResumeAllowed() {
        while (plannedPause() || !store.prefs.getBoolean("enabled", false) || speakerPause != false || playbackHeld) {
            recheck()
            delay(1_000)
        }
    }
    private suspend fun listenOnPhone(route: InputRoute, note: String?) {
        phoneMic.run(waiting = {
            // 此时上轮 AudioRecord 和 VAD 已收尾。只等系统信号，心跳同时兜底检查。
            releaseWakeLock()
            transition(CaptureState.MicBusy, detail = PhoneMicGate.DETAIL)
            captureMaintenance("capture/muted") { store.event(WatchdogEventType.MicBusy, PhoneMicGate.DETAIL) }
            refreshNotification(false)
        }) { resuming ->
            if (resuming) {
                // 休眠期间可能跨过停录边界，先让串行命令处理暂停，再决定是否开启。
                awaitResumeAllowed()
                transition(CaptureState.MicBusy, detail = "正在确认麦克风收音")
                refreshNotification(false)
            }
            ensureWakeLock()
            listenTo(route, note)
        }
    }

    private suspend fun listenTo(route: InputRoute, note: String?) {
        var busy = state == CaptureState.MicBusy
        var busyDetail: String? = null
        var reported = false
        // 卡 112：因“全是静音”重开的次数；中间收到过真声音就清零
        var zeroFails = 0
        var zeroFailAt = 0L
        var zeroAlerted = false
        while (currentCoroutineContext().isActive) {
            var segmenter: SpeechSegmenter? = null
            var timeline: AudioTimeline? = null
            var retryMs = CaptureTuning.MIC_RETRY_MS
            try {
                val readMillis = { CaptureReadPolicy.durationMillis(screenInteractive, controller.levelObserved) }
                val source: AudioSource = if (route.device.kind == InputKind.Phone) MicAudioSource(this, micClock::setOpen, readMillis)
                else if (route.device.kind == InputKind.CardDevice) app.cardDevices.audioSource(route.device.key)
                else ExternalAudioSource(this, route.device,
                    app.inputs.port(requireNotNull(route.portId))
                        ?: throw AudioSourceException(AudioSourceException.Reason.Disconnected), micClock::setOpen, readMillis)
                // 卡 143：设备音源可带设备时间和存档来源，并在人声检测后回报“已处理”
                timeline = source as? AudioTimeline
                var clockRevision = timeline?.clockRevision ?: 0
                val sensitivity = liveCaptureSensitivity(route.device.kind)
                SileroVad(this, sensitivity).use { vad ->
                    var levelAt = 0L
                    var levelPeak = 0f
                    var diagnosticAt = SystemClock.elapsedRealtime()
                    var diagnosticPeak = 0f
                    var speechSamples = 0L
                    var sampleAt = 0L
                    val phone = route.device.kind == InputKind.Phone
                    val consume = StreamingVad.FrameConsumer { pcm, speech, level ->
                        if (phone) {
                            // 一批内连续多帧共享读完时刻，夜间窗口仍以每帧首样本定位。
                            nightCapture?.accept(pcm, speech, sampleAt)
                            sampleAt += pcm.size * 1000L / AudioSource.SAMPLE_RATE
                        }
                        soundLevel.accept(route.device.kind.name, pcm.size, level, sensitivity.rmsGate, speech)
                        val cutter = checkNotNull(segmenter)
                        cutter.accept(pcm, speech, speakerSource)
                        val next = if (cutter.active) CaptureState.Recording else CaptureState.Listening
                        // 状态和采样在此线程串行；人声状态切换不改变 running 区间。
                        if (state != next) { state = next; controller.update(next) }
                        val showLevel = screenInteractive && controller.levelObserved
                        val elapsed = if (showLevel || sensitivity.boostDetection) SystemClock.elapsedRealtime() else 0L
                        if (sensitivity.boostDetection) {
                            diagnosticPeak = maxOf(diagnosticPeak, level)
                            if (speech) speechSamples += pcm.size
                            if (elapsed - diagnosticAt >= 10_000) {
                                android.util.Log.i("MicSensitivity", "kind=${route.device.kind} peakRms=${String.format(java.util.Locale.US, "%.6f", diagnosticPeak)} speechMs=${speechSamples * 1000 / AudioSource.SAMPLE_RATE}")
                                diagnosticAt = elapsed; diagnosticPeak = 0f; speechSamples = 0
                            }
                        }
                        if (showLevel) {
                            levelPeak = maxOf(levelPeak, level)
                            if (elapsed - levelAt >= 50) { controller.level(levelPeak); levelPeak = 0f; levelAt = elapsed }
                        } else levelPeak = 0f
                    }
                    fun closeBoundary() {
                        // 不把上一段不足 512 个采样的尾音和模型状态带进下一段。
                        if (segmenter != null) {
                            vad.finish(consume)
                            segmenter?.finish()
                            segmenter = null
                        }
                        vad.reset()
                    }
                    val events = (source as? LiveMicSource)?.captureEvents() ?: source.events()
                    events.withCaptureTail({ discardOnFinish }) {
                        if (segmenter != null) vad.finish(consume)
                    }.collect { event ->
                        when (event) {
                            is AudioEvent.Busy -> {
                                // 让出麦克风期间：正在录的片段按正常结束收尾，恢复后从新片段开始计时
                                closeBoundary()
                                if (!busy || busyDetail == null) {
                                    // 被占的那一刻猜一次；之后前台换了也不重猜，免得猜成后来打开的应用
                                    busyDetail = if (event.reason == MicYield.OTHER_APP) holders.describe() ?: event.reason else event.reason
                                    store.event(WatchdogEventType.MicBusy, if (busyDetail == event.reason) event.reason else "${event.reason}；$busyDetail")
                                    busy = true
                                }
                                controller.level(0f)
                                transition(CaptureState.MicBusy, detail = busyDetail)
                                return@collect
                            }
                            AudioEvent.Available -> {
                                if (busy) transition(CaptureState.MicBusy, detail = "正在确认麦克风收音")
                                return@collect
                            }
                            is AudioEvent.Frame -> Unit
                        }
                        val frame = (event as AudioEvent.Frame).samples
                        receivedSamples += frame.size
                        if (busy) {
                            if (!CaptureHealth.recovered(event, source is LiveMicSource)) return@collect
                            busy = false
                            busyDetail = null
                            captureMaintenance("capture/recovered") { store.event(WatchdogEventType.MicReleased) }
                            transition(CaptureState.Listening)
                            refreshNotification(false)
                        }
                        if (!reported) {
                            val previous = app.inputs.status.value.using
                            app.inputs.report(route.device, note)
                            refreshNotification(false)
                            if (previous.key != route.device.key || note != null)
                                store.inputSwitched("${previous.name} → ${route.device.name}；${note ?: "录音输入切换"}")
                            reported = true
                        }
                        if (zeroAlerted && CaptureHealth.lastSoundAt > zeroFailAt) {
                            zeroAlerted = false; zeroFails = 0
                            CaptureNotifications.cancelSilentMic(this@CaptureService)
                        }
                        // 卡 372：中间少收了声音，重新对过时间：前一段先收尾，从这一帧起按新时间另记
                        val revision = timeline?.clockRevision ?: 0
                        if (revision != clockRevision) { closeBoundary(); clockRevision = revision }
                        if (segmenter == null) {
                            sampleAt = timeline?.frameEpochMillis ?: (System.currentTimeMillis() - frame.size * 1000L / AudioSource.SAMPLE_RATE)
                            segmenter = SpeechSegmenter(app.segmentFiles.sink(sampleAt,
                                timeline?.frameArchiveId ?: source.id, sensitivity.minSpeechSamples), sensitivity.minSpeechSamples)
                        }
                        vad.accept(frame, consume)
                        processedSamples += frame.size
                        timeline?.processed(frame.size)
                    }
                }
            } catch (e: AudioSourceException) {
                // 外接失败立即交调度器切手机；蓝牙缺权限也不应停止手机录音。
                if (route.device.kind != InputKind.Phone) throw e
                if (e.reason == AudioSourceException.Reason.NoPermission) {
                    transition(CaptureState.NoPermission)
                    fail("麦克风权限被撤销")
                    awaitCancellation()
                }
                if (e.message == CaptureHealth.ZERO_PCM) {
                    busy = true
                    phoneMic.refresh()
                    if (CaptureHealth.lastSoundAt > zeroFailAt) zeroFails = 0
                    zeroFails++; zeroFailAt = SystemClock.elapsedRealtime()
                    store.event(WatchdogEventType.MicBusy, "${CaptureHealth.ZERO_PCM}，第 $zeroFails 次重开")
                    if (zeroFails >= CaptureHealth.ZERO_ALERT_AFTER) {
                        // 重开几次都没用（比如系统麦克风开关关着）：提醒一次，之后放慢重试，不反复折腾
                        if (!zeroAlerted) { CaptureNotifications.silentMic(this@CaptureService); zeroAlerted = true }
                        retryMs = CaptureHealth.ZERO_BACKOFF_MS
                    }
                } else if (!busy) { store.event(WatchdogEventType.MicBusy, "${e.reason}: ${e.message}"); busy = true }
                transition(CaptureState.MicBusy)
            } catch (e: Exception) {
                // 外接设备的意外错误也只换回手机，不停整个录音
                if (e is CancellationException || route.device.kind == InputKind.Phone) throw e
                throw AudioSourceException(AudioSourceException.Reason.Unknown, "${e.javaClass.simpleName}: ${e.message}")
            } finally {
                if (discardOnFinish) segmenter?.discard() else segmenter?.finish()
                timeline?.finished(discardOnFinish)
                controller.level(0f)
            }
            delay(retryMs)
        }
    }
    private fun running(s: CaptureState) = s == CaptureState.Listening || s == CaptureState.Recording || s == CaptureState.MicBusy
    private suspend fun transition(next: CaptureState, until: Long? = null, detail: String? = null, quietName: String? = null) {
        if (next != CaptureState.Listening && next != CaptureState.Recording) inputProgress.reset()
        if (initialized && running(state) != running(next)) beat(next)
        nightCapture?.captureState(when(next) { CaptureState.Paused -> detail ?: if(quietName != null) NightPresentation.QUIET_GAP else "已暂停录音"; CaptureState.MicBusy -> "麦克风被占用"; else -> null })
        state = next; controller.update(next, until, busyDetail = detail, quietName = quietName)
        reportPlayback(System.currentTimeMillis())
    }
    private fun folderImports() = if (AppGraph.isFolderImportReady)
        AppGraph.folderImports as? AndroidFolderImports else null
    private suspend fun beat(next: CaptureState? = null) = beatMutex.withLock {
        val now = System.currentTimeMillis()
        // 刚结束的区间用原状态，系统退出现场用切换后的状态。
        val snapshot = next ?: state
        captureMaintenance("capture/interval") {
            store.dao.heartbeat(HeartbeatEntity(at = now, intervalStart = minOf(intervalStart, now), running = running(state), session = session))
        }
        intervalStart = now
        captureMaintenance("capture/heartbeat") {
            // 与服务心跳分开记录，只保留最近一次计数，不保存声音。
            store.prefs.edit().putLong("heartbeat", now)
                .putString("audioProgress", "状态=$snapshot 收到样本=$receivedSamples 已处理样本=$processedSamples " +
                    app.segmentFiles.diagnostics()).commit()
        }
        if (android.os.Build.VERSION.SDK_INT >= 30) captureMaintenance("capture/exit-summary") {
            val lastSound = CaptureHealth.lastSoundAt
            val age = if (lastSound > 0) (SystemClock.elapsedRealtime() - lastSound).coerceAtLeast(0) else -1L
            val summary = "fg=1 cap=1 state=$snapshot hb=$now paused=${snapshot == CaptureState.Paused} micNonzeroAgeMs=$age"
                .toByteArray(Charsets.US_ASCII)
            getSystemService(android.app.ActivityManager::class.java).setProcessStateSummary(summary)
        }
        BackgroundTrace.heartbeat(this, snapshot, screenInteractive)
        if (snapshot == CaptureState.MicBusy) phoneMic.refresh()
        if (!inputProgress.waitingForClose) {
            captureMaintenance("capture/recovered-heartbeat") { CaptureNotifications.heartbeatRestored(this) }
        }
        captureMaintenance("capture/folder-heartbeat") { folderImports()?.heartbeat(now) }
        captureMaintenance("capture/pipeline-diagnostics") {
            app.pipelineDiagnostics.heartbeat(AppGraph.digestTiming.mode.value == DigestMode.Interval)
        }
        captureMaintenance("capture/pipeline-trigger") { app.pipelineScheduler.trigger("心跳") }
    }
    private suspend fun fail(detail: String) {
        if (initialized) {
            beat()
            captureMaintenance("capture/failure-event") {
                store.event(WatchdogEventType.ServiceStopped, "$detail，等待恢复，保留未正常停止标记")
            }
        }
        if (state != CaptureState.NoPermission) { state = CaptureState.Stopped; controller.update(state) }
        releaseWakeLock(); heartbeat?.cancel()
        CaptureNotifications.interrupted(this)
        AppGraph.handoffLink()
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }
    private fun plannedPause() = app.quietSchedule.capturePlan() != null
    private fun cancelAlarm() = CaptureResumeReceiver.cancel(this)
    private fun refreshNotification(paused: Boolean) {
        if (!CaptureNotifications.permitted(this)) return
        try { NotificationManagerCompat.from(this).notify(CaptureNotifications.ONGOING, CaptureNotifications.ongoing(this, paused)) }
        catch (_: SecurityException) { /* 检查后权限被撤回；不能让通知刷新中断录音收尾。 */ }
    }
    /**
     * 足迹开着且有定位权限时带上定位类型；后台被系统拉起又没有“始终允许”时，
     * 带定位会被拒，这时退回只录音，不影响收音。
     */
    private fun startForegroundWithLocation() {
        val notification = CaptureNotifications.ongoing(this, store.prefs.getLong("pausedUntil", 0) > System.currentTimeMillis())
        val location = if (AppGraph.isLocationReady) AppGraph.location else null
        // 卡 143：有蓝牙连接权限时加“连接设备”类型，让外设连接在后台不被系统限制；被拒就退回原来的类型
        val connected = if (android.os.Build.VERSION.SDK_INT < 31 || androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.BLUETOOTH_CONNECT) == android.content.pm.PackageManager.PERMISSION_GRANTED)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        fun start(types: Int) {
            if (connected != 0) try { startForeground(CaptureNotifications.ONGOING, notification, types or connected); return }
                catch (_: RuntimeException) { }
            startForeground(CaptureNotifications.ONGOING, notification, types)
        }
        val microphone = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        val trackLocation = location?.settings?.wanted() == true
        if (trackLocation) {
            val locationForeground = try {
                start(microphone or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
                true
            } catch (_: RuntimeException) {
                false
            }
            if (locationForeground) {
                locationGranted = true
                syncLocation()
                return
            }
        }
        start(microphone)
        locationGranted = false
        location?.tracker?.stop()
    }
    private fun stopLocation() { if (AppGraph.isLocationReady) AppGraph.location.tracker.stop() }
    /** 前台服务是否带上了定位类型（足迹开着且系统允许） */
    private var locationGranted = false
    /** 停录时段（睡觉等）里不定位，让手机能整段休眠；手动暂停照旧记位置（人可能在路上）。#79 */
    private fun quietPaused() = store.prefs.getString("quietName", null) != null &&
        store.prefs.getLong("pausedUntil", 0) > System.currentTimeMillis()
    private fun syncLocation() {
        if (!AppGraph.isLocationReady) return
        val tracker = AppGraph.location.tracker
        if (locationGranted && !quietPaused()) tracker.start() else tracker.stop()
    }
    private fun ensureWakeLock() {
        if (wakeLock?.isHeld != true) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "resound:capture").apply { acquire() }
        }
    }
    private fun releaseWakeLock() { wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null }
    override fun onDestroy() {
        (applicationContext as app.resound.ResoundApp).pipelineDiagnostics.serviceStopped()
        alive = false
        instance = null
        folderImports()?.recordingChanged()
        commands.close()
        while (true) {
            val pending = commands.tryReceive().getOrNull() ?: break
            pending.completion?.completeExceptionally(CancellationException("录音服务已停止"))
        }
        stopLocation()
        nightCapture?.close(); nightCapture = null
        unregisterReceiver(powerReceiver)
        if (watchingMute) captureMaintenance("capture/mute-unregister") { unregisterReceiver(muteReceiver) }
        if (!normalStop && controller.status.value.state != CaptureState.NoPermission) controller.update(CaptureState.Stopped)
        app.playbackSession.update(false, false, null, PlaybackOverride.Default, System.currentTimeMillis())
        scope.cancel(); dispatcher.close(); releaseWakeLock()
        if (!normalStop && initialized && store.prefs.getBoolean("enabled", false) && speakerPause != true && !plannedPause()) CaptureNotifications.interrupted(this)
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null
    companion object {
        @Volatile private var playbackHeld = false
        internal fun playbackHold(held: Boolean) {
            playbackHeld = held
            recheck()
        }
        /** 播放器等待录音协程的 finally 完成，包含 SCO 路由和通信模式释放。 */
        internal suspend fun awaitPlaybackRelease() {
            val service = instance ?: return
            if (!playbackHeld) return
            val done = CompletableDeferred<Unit>()
            service.commands.send(Command(Intent().setAction(RECHECK), done))
            done.await()
        }
        private const val DISCARD_CURRENT = "app.resound.capture.DISCARD_CURRENT"
        @Volatile private var instance: CaptureService? = null
        /** 进程内动作，未运行时直接返回，不启动服务。 */
        internal suspend fun discardCurrent() {
            val service = instance ?: return
            val done = CompletableDeferred<Unit>()
            service.commands.send(Command(Intent().setAction(DISCARD_CURRENT), done))
            done.await()
        }
        const val REMEMBER_PLAYBACK = "app.resound.capture.REMEMBER_PLAYBACK"
        const val RECHECK = "app.resound.capture.RECHECK"
        /** 规则改动、心跳和系统广播只通知已有服务，绝不在后台新建麦克风前台服务。 */
        /** 课堂模式开关或到点后刷新常驻通知的文字与按钮 */
        internal fun refreshOngoing() { instance?.let { it.refreshNotification(it.store.prefs.getLong("pausedUntil", 0) > System.currentTimeMillis()) } }
        /** 足迹开关或定位权限变化后调用（主线程）：重设前台类型并开关定位。服务没在跑就什么也不做。 */
        fun refreshLocation() {
            val service = instance ?: return
            try { service.startForegroundWithLocation() } catch (_: RuntimeException) { service.stopLocation() }
        }
        internal fun probeHeartbeat() {
            instance?.commands?.trySend(Command(Intent().setAction(RECHECK).putExtra("probeHeartbeat", true)))
        }
        internal fun recheck() { instance?.commands?.trySend(Command(Intent().setAction(RECHECK))) }
        const val START = "app.resound.capture.START"
        const val STOP = "app.resound.capture.STOP"
        const val PAUSE = "app.resound.capture.PAUSE"
        const val RESUME = "app.resound.capture.RESUME"
        @Volatile var alive = false
            private set
    }
}
