package app.resound

import app.resound.importer.stopImports
import app.resound.official.installOfficialModule
import app.resound.data.open


import app.resound.push.attachSubscriptions
import app.resound.push.attachFootprint
import app.resound.push.attachDayThread
import app.resound.push.attachScreenTime
import app.resound.runtime.createCoreRuntime

import android.app.Application
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import app.resound.capture.*
import app.resound.context.LocalSituationLookup
import app.resound.context.SituationLookup
import app.resound.data.CaptureDatabase
import app.resound.devices.android.DeviceInputs
import app.resound.digest.*
import app.resound.digest.core.playbackLabels
import app.resound.location.LocationRepository
import app.resound.privacy.ForgetResult
import app.resound.privacy.PrivacyCleanupWorker
import app.resound.recordings.attachRecordingArchive
import app.resound.screentime.AndroidScreenEventSource
import app.resound.screentime.ForegroundPlaybackSource
import app.resound.screentime.PlaybackQueries
import app.resound.screentime.PlaybackRecorder
import app.resound.screentime.PlaybackTitleSettings
import app.resound.screentime.ScreenTimePullWorker
import app.resound.screentime.ScreenTimePuller
import app.resound.screentime.ScreenTimeQueries
import app.resound.screentime.ScreenTimeSettings
import app.resound.screentime.appLabels
import app.resound.transcribe.*
import app.resound.voiceprint.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class ResoundApp : Application(), app.resound.official.RecoveryOwner {
    override val recovery by lazy { app.resound.official.AndroidRecoveryStore(this) }
    internal lateinit var exitScan: Job
        private set
    private lateinit var watchdogPreferences: android.content.SharedPreferences.OnSharedPreferenceChangeListener
    internal lateinit var claw: app.resound.claw.ClawService
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal lateinit var officialStrategies: app.resound.official.strategy.AndroidStrategies
    internal val pipelineDiagnostics by lazy { app.resound.transcribe.PipelineDiagnostics(this) }
    internal val pipelineScheduler by lazy { app.resound.transcribe.PipelineScheduler(this) }
    val inputs by lazy { app.resound.audio.AndroidInputDevices(this) }
    @Volatile
    private var deviceInputs: DeviceInputs? = null
    internal var cardDevices: DeviceInputs
        get() = deviceInputs
            ?: throw UninitializedPropertyAccessException("lateinit property cardDevices has not been initialized")
        set(value) { deviceInputs = value }
    private val captureDatabase = lazy { CaptureDatabase.open(this) }
    val database by captureDatabase
    val store by lazy { CaptureStore(this, database.capture()) }
    val quietSchedule by lazy { AndroidQuietSchedule(store.prefs, arm = { AndroidQuietSchedule.arm(this, it) }, changed = CaptureService::recheck) }
    val playbackSession = PlaybackSession()
    internal val playbackDiagnostics by lazy { PlaybackDiagnostics(this) }
    internal lateinit var foregroundPlayback: ForegroundPlaybackSource
        private set
    val segmentFiles by lazy { SegmentFiles(this, database.capture(), scope, AppGraph.playbackSettings,
        { from, until -> app.resound.screentime.PlaybackQueries(database.screenTime()).duringCapture(from, until, System.currentTimeMillis()) }, { at -> playbackSession.remembers(at) }) }
    internal lateinit var topics: app.resound.topic.TopicFeature
    internal lateinit var transcribeScheduler: TranscribeScheduler
        private set
    fun rescheduleDigest(changed: Boolean = false) {
        if (changed) transcribeScheduler.timingChanged() else transcribeScheduler.scheduleDigest()
    }
    fun recoverTimedDigest() = transcribeScheduler.recoverTimed()
    suspend fun resumeWaitingTranscriptionBatch(action: String?) {
        when (action) {
            android.content.Intent.ACTION_SCREEN_ON -> pipelineScheduler.trigger("亮屏")
            android.content.Intent.ACTION_POWER_CONNECTED -> pipelineScheduler.trigger("接电")
        }
        transcribeScheduler.resumeWaitingBatch(action)
    }
    fun runTranscriptionNow() = transcribeScheduler.runNow()
    lateinit var controller: AndroidCaptureController
        private set
    lateinit var transcribeRunner: TranscribeRunner
        private set
    lateinit var digestRunner: DigestRunner
        private set
    lateinit var voiceprintRepository: LocalVoiceprintRepository
        private set
    override fun onCreate() {
        super.onCreate()
        val platform = app.resound.platform.PlatformServices(
            now = app.resound.platform.SystemNow,
            zone = app.resound.platform.SystemZone,
            logger = app.resound.platform.AndroidLogger,
            keyValueStore = app.resound.platform.PrefsKeyValueStore(getSharedPreferences("platform", MODE_PRIVATE)),
            files = app.resound.platform.LocalFileStore(app.resound.platform.AndroidDispatchers),
            dispatchers = app.resound.platform.AndroidDispatchers,
            entitlements = app.resound.platform.AndroidEntitlements,
        )
        val core = createCoreRuntime(platform, captureDatabase)
        AppGraph.platform = core.platform
        val crashes = app.resound.diagnostics.CrashRecords(this)
        crashes.installHandler()
        appDisplayName = appName
        if (getProcessName().endsWith(":local_asr")) return
        // 先切换已校验的数据和偏好，避免旧配置被缓存或并发写入回滚副本。
        app.resound.backup.BackupRestore.applyPending(this)
        AppGraph.markSettings = app.resound.marks.AndroidMarkSettings(getSharedPreferences("marks", MODE_PRIVATE))
        AppGraph.marks = app.resound.marks.MarkRepository(core.database, AppGraph.platform.now::now,
            { AppGraph.markSettings.range.value }, { topicId, markId -> AppGraph.topics.unmark(topicId, markId) })
        installOfficialModule()
        registerActivityLifecycleCallbacks(BackgroundTranscribeDiagnostics)
        scope.launch {
            try { app.resound.update.PreUpdateBackup.cleanUpOnStartup(this@ResoundApp) }
            catch (e: Exception) {
                app.resound.update.UpdateDiagnostics.record(this@ResoundApp, "backup_private cleanup=${e.javaClass.simpleName}")
            }
        }
        scope.launch {
            // 旧事件和从备份恢复的事件里的“说话人1”改写为“有人/双方”等中性说法；新整理的事件入库前已改写，扫描通常为空
            runCatching { app.resound.digest.core.AnonSpeakers.cleanStored(core.database) }
                .onFailure { app.resound.diagnostics.FailureNotes.record("ResoundApp.kt:anonSpeakers", it) }
        }
        val searchHistoryPrefs = getSharedPreferences("search-history", MODE_PRIVATE)
        AppGraph.searchHistory = app.resound.search.SearchHistory(
            { searchHistoryPrefs.getString("items", null) },
            { check(searchHistoryPrefs.edit().putString("items", it).commit()) { "搜索历史保存失败" } })
        scope.launch {
            val tables = getString(R.string.capture_diagnostic_tables).split(',').toTypedArray()
            database.invalidationTracker.addObserver(object : androidx.room.InvalidationTracker.Observer(tables) {
                override fun onInvalidated(tables: Set<String>) = app.resound.data.captureQueryStats.invalidated(tables)
            })
        }
        app.resound.platform.AndroidZoneHistory(getSharedPreferences("zone-history", MODE_PRIVATE)).attach(this)
        AppGraph.quickPrefs = app.resound.quick.AndroidQuickPrefs(this)
        val asrSpeed = AndroidAsrSpeedSettings(getSharedPreferences("asr-speed", MODE_PRIVATE), scope).apply { topicTraining = database.topics()::trainingAt }
        AppGraph.asrSpeed = asrSpeed
        // 课堂模式开关、到点结束、总开关变化：刷新常驻通知和下拉磁贴
        scope.launch {
            kotlinx.coroutines.flow.combine(asrSpeed.classMode, asrSpeed.separateSpeakers) { a, b -> a to b }.collect {
                app.resound.capture.CaptureService.refreshOngoing()
                app.resound.capture.ClassModeTileService.refresh(this@ResoundApp)
            }
        }
        registerReceiver(object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context, intent: android.content.Intent) { asrSpeed.refresh() }
        }, android.content.IntentFilter(android.content.Intent.ACTION_TIME_CHANGED))
        app.resound.audio.OggGuard.init(this)
        exitScan = scope.launch(Dispatchers.IO) { app.resound.diagnostics.ExitRecords(this@ResoundApp).collect() }
        // 仅回收上个进程遗留的临时文件；原录音在 files/segments。
        val processStartedAt = System.currentTimeMillis() - (android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime())
        scope.launch(Dispatchers.IO) { app.resound.platform.LeftoverFiles.clean(cacheDir, noBackupFilesDir, processStartedAt) }
        AppGraph.usage = app.resound.usage.RoomUsageRepository(database.memory(), database.transcribe(),
            getSharedPreferences("usage", MODE_PRIVATE))
        val prompts = app.resound.prompts.LocalPromptTemplates(this)
        AppGraph.prompts = prompts
        AppGraph.inputs = inputs
        val speechDao = database.transcribe()
        val playbackOptions = playbackSettings(this)
        with(AppGraph) {
            playbackSettings = playbackOptions
            playbackSkip = LegacyPlaybackControls(playbackOptions, scope)
            playbackHints = app.resound.capture.PlaybackHints(getSharedPreferences("playback-hints", MODE_PRIVATE))
            playback = PlaybackMonitor(this@ResoundApp, scope)
        }
        CaptureNotifications.channels(this)
        controller = AndroidCaptureController(this, store)
        AppGraph.capture = controller
        AppGraph.quietSchedule = quietSchedule
        AppGraph.voiceInput = AndroidVoiceInputCapture(this, database, scope)
        val settings = AndroidTranscribeSettings(this)
        val cloudAsrEnabled = checkNotNull(AppGraph.officialSettings).cloudAsrEnabled
        settings.cloudAsrEnabled = { cloudAsrEnabled.value }
        val queuedOfficialAsr = speechDao.observeQueuedSource(TranscribeSource.OfficialCloud.name)
            .stateIn(scope, SharingStarted.Eagerly, false)
        settings.hasQueuedOfficialAsr = { queuedOfficialAsr.value }
        val scheduler = TranscribeScheduler(this, settings)
        transcribeScheduler = scheduler
        segmentFiles.onSaved = {
            scheduler.segmentSaved(database.transcribe().pendingMillis(), topicPending = database.topics().pendingAudio() > 0)
        }
        val hotwords = AndroidHotwordSettings(this, database.voiceprint(), scope)
        AppGraph.hotwords = hotwords
        hotwords.topicWords = { if (AppGraph.isTopicsReady) app.resound.topic.TopicPolicy.words(AppGraph.topics.current.value?.takeIf { app.resound.topic.TopicPolicy.activeAt(it, System.currentTimeMillis()) }?.name) else emptyList() }
        AppGraph.importer = app.resound.importer.AndroidAudioImporter(this, scope, fingerprints = database.folderImports(),
            imported = speechDao.observeImportedPending(),
            stopStored = { ids, records ->
                // 先暂停历史录音补转，免得腾出位置后又补进来
                if (AppGraph.isCallRecordingReady && AppGraph.folderRecordings.backfill.value.remaining > 0) AppGraph.folderRecordings.pauseBackfill(true)
                database.stopImports(ids, records, System.currentTimeMillis())
            })
        // 声纹标注后只重跑声纹；lateinit 的仓库在 run() 被调用时早已赋值
        val voiceprintRerun = app.resound.voiceprint.VoiceprintRerun(scope, { voiceprintRepository.run() }, scheduler::runNow, AppGraph.platform.dispatchers)
        val pcmReader = AsrAudioReader(cacheDir)
        val sharedPcm = SharedPcmFiles(cacheDir, pcmReader::decodeForExport)
        val savedSamples = SampleAudioStore(SampleAudioStore.directory(this))
        voiceprintRepository = LocalVoiceprintRepository(
            db = database,
            scope = scope,
            readPcm = { file -> sharedPcm.read(file, pcmReader::readPcm) },
            createEngine = { CampPlusEmbedding(this) },
            schedule = voiceprintRerun::request,
            sampleAudioStore = savedSamples,
        )
        AppGraph.voiceprint = voiceprintRepository
        val envSound = app.resound.envsound.LocalEnvSoundRepository.create(this, database, scope,
            voiceprintRepository::recognizesMeBeforeTranscribe, scheduler::runNow, sharedPcm, AppGraph.platform.zone, AppGraph.platform.now::now, AppGraph.platform.dispatchers.io)
        AppGraph.envSound = envSound
        AppGraph.night = app.resound.night.AndroidNight.create(this, database, scope, envSound)
        // 午休、夜里记录开始或结束时刷新常驻通知，不等别的操作碰巧刷新
        scope.launch {
            AppGraph.night.live.map(app.resound.capture.CaptureNotificationPolicy::sleepKind).distinctUntilChanged().drop(1)
                .collect { app.resound.capture.CaptureService.refreshOngoing() }
        }
        val footprint = LocationRepository.create(this, database, scope)
        AppGraph.location = footprint
        val situation = LocalSituationLookup.create(database, footprint, scope, core.platform.zone, core.platform.dispatchers.io)
        AppGraph.situation = situation
        installActivityHistory(situation)
        val originalAudio = LocalOriginalAudio(database, getSharedPreferences("transcribe", MODE_PRIVATE), scope,
            guard = { block -> voiceprintRepository.withAudioCleanup(block) },
            playback = PlaybackCaptureHold(scope, CaptureService::playbackHold),
            protection = { candidates ->
                check(AppGraph.isPushReady) { "录音保留尚未就绪" }
                checkNotNull((AppGraph.push as? app.resound.push.AndroidPushChannels)?.audioPush).protectedIds(candidates)
            },
            keepChannels = { if (AppGraph.isPushReady) (AppGraph.push as? app.resound.push.AndroidPushChannels)?.audioPush?.channelNames().orEmpty() else emptyList() })
        AppGraph.originalAudio = originalAudio
        AppGraph.recordingRestore = app.resound.recordings.RecordingPackRestore(this, database, scope, originalAudio::withRestoreLock)
        voiceprintRepository.cleanupOriginalAudio = originalAudio::cleanup
        val importCheckpoints = app.resound.importer.ImportCheckpoints(this, database)
        val privacyActions = app.resound.privacy.RoomPrivacyActions(database,
            clearImportProgress = importCheckpoints.files::remove,
            discardRecording = CaptureService::discardCurrent,
            recentFiles = { from, until, block -> segmentFiles.withRecentDeletion(from, until, block) },
            voiceprintGuard = { block -> voiceprintRepository.withPrivacyDeletion(block) },
            recordingPrivacy = { ids, block ->
                checkNotNull((AppGraph.push as? app.resound.push.AndroidPushChannels)?.audioPush).withPrivacy(ids, block)
            },
            onErased = {
                if (AppGraph.isPushReady) (AppGraph.push as? app.resound.push.AndroidPushChannels)?.privacyChanges?.trySend(Unit)
                app.resound.push.DayThreadPushScheduler.afterDeletion(this)
            },
            scheduleCleanup = { PrivacyCleanupWorker.enqueue(this) },
            featureFiles = voiceprintRepository::featureFiles,
            cleanupLater = { block -> scope.launch(Dispatchers.IO) { block() } },
            archiveFiles = ::deleteFromDeviceArchives,
            forgetPlaybackSources = { from, until ->
                AppGraph.playbackApps.forget(from, until)
                playbackDiagnostics.forget(from, until)
            },
        )
        PrivacyCleanupWorker.start(this)
        AppGraph.privacy = privacyActions
        AppGraph.segmentDeleter = privacyActions
        AppGraph.audioExporter = LocalAudioExporter(cacheDir, database.transcribe(),
            ExportSpeeds(getSharedPreferences("export-speeds", MODE_PRIVATE)), marks = database.push()::lineMarks) { PipelineTimes.record(this, it) }
        AppGraph.audioExporter.cleanup()
        AppGraph.exportJobs = AndroidExportJobs(this, AppGraph.audioExporter, scope)
        val transcripts = RoomTranscriptRepository(this, database.transcribe(), settings, scheduler, scope, AppGraph.platform.zone, AppGraph.platform.now, AppGraph.platform.dispatchers.io)
        val asrChooser = app.resound.redo.AndroidAsrChooser(this, settings, scope) { AppGraph.usage.price.value.asrPerHour }
        val uploadNetwork: () -> Boolean = {
            activeNetwork()?.let { capabilities ->
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    (!settings.wifiOnly.value || capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            } == true
        }
        val sourceNetwork: (TranscribeSource) -> Boolean = { it.canRunOffline || uploadNetwork() }
        val asrProvider = ConfiguredAsrProvider(this, settings, checkNotNull(AppGraph.officialCloudAsr), uploadNetwork, hotwords::merged)
        val fallbackEnabled = settings.doubaoFallback
        transcribeRunner = TranscribeRunner(speechDao, asrProvider,
            settings::credential, transcripts::updateState,
            sourceReady = settings::ready, sourceKey = settings::credential, sourceNetwork = sourceNetwork, recordSpeed = asrChooser::record,
            doubaoFallback = { fallbackEnabled.value },
            customFallbackCredential = settings::customFallbackCredential,
            localFallbackReady = { settings.ready(TranscribeSource.Local) },
            allowsLocal = settings::allowsLocal,
            onLocalFallback = { source, reason -> app.resound.transcribe.LocalFallbackNotice.record(source, reason) },
            recordTiming = { PipelineTimes.recordSegment(this, it) },
            defaultSource = { settings.queueSource }, separateSpeakers = asrSpeed::effectiveSeparateSpeakers, topicTraining = database.topics()::trainingAt,
            importTraining = database.topics()::trainingForSource,
            beforeTranscribe = envSound::beforeTranscribe, marksOnly = envSound::marksOnly, mark = envSound::mark,
            beginBatch = { envSound.beginBatch() }, endBatch = { envSound.endBatch() }, sharedPcm = sharedPcm,
            afterSegment = { app.resound.topic.TopicWork.enqueue(this) },
            updateProgress = { total, done -> transcripts.updateProgress(total, done); if (total > 0) PipelineProgress.progress(done, total) },
            identity = settings::queueIdentity, ready = { settings.queueReady }, networkAllowed = { sourceNetwork(settings.queueSource) })
        transcribeRunner.candidateDirectory = cacheDir
        transcribeRunner.localResume = app.resound.transcribe.local.LocalResumeQueue(this)
        settings.testCloudConnection = asrProvider::testCloudConnection
        settings.testWithCapability = { key, capability ->
            val file = File.createTempFile("asr-test-", ".ogg", cacheDir)
            try {
                assets.open("asr-test.ogg").use { input -> file.outputStream().use { input.copyTo(it) } }
                transcribeRunner.test(AsrAudio(file, "ogg", 3007), key) { result -> result.customCapability?.let(capability) }
            } finally { file.delete() }
        }
        fun resumeWaitingAsr() {
            transcribeRunner.resetServiceRecovery()
            scope.launch(Dispatchers.IO) {
                if (speechDao.wakeWaitingAsr(System.currentTimeMillis()) > 0) scheduler.resumeService()
            }
        }
        settings.onChanged = {
            scheduler.settingsChanged(scope)
            resumeWaitingAsr()
        }
        // 只唤醒建连失败的任务，不提前重发已上传或用户已停止的录音。
        runCatching {
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    private var allowed: android.net.Network? = null
                    override fun onLost(network: android.net.Network) {
                        if (network == allowed) allowed = null
                    }
                    override fun onCapabilitiesChanged(network: android.net.Network, caps: NetworkCapabilities) {
                        val usable = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                            (!settings.wifiOnly.value || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
                        if (usable && allowed != network) resumeWaitingAsr()
                        allowed = network.takeIf { usable }
                    }
                })
        }.onFailure { app.resound.diagnostics.FailureNotes.record("transcribe/监听网络恢复", it) }
        scope.launch {
            combine(cloudAsrEnabled, queuedOfficialAsr) { enabled, queued -> enabled || queued }
                .distinctUntilChanged().drop(1).collect { scheduler.settingsChanged(scope) }
        }
        val serviceHeaders = app.resound.digest.ServiceHeaders(this)
        val jsonStreamSupport = app.resound.digest.AndroidJsonStreamSupport(this)
        val llm = LlmClient(streamSupport = jsonStreamSupport, requestHeaders = serviceHeaders::forPreset,
            diagnostics = app.resound.diagnostics.LlmDiagnostics(this), officialLlm = AppGraph.officialLlm)
        val digestSettings = AndroidDigestSettings(this, llm) { reply ->
            database.memory().addUsage(java.time.LocalDate.now().toString(), reply.promptTokens,
                reply.completionTokens, app.resound.usage.UsagePurpose.Other, reply.cachedTokens)
        }
        AppGraph.llmFailover = digestSettings.failover
        val (things, thingExtraction) = app.resound.things.createThings(this, database, scope, digestSettings) { AppGraph.prompts.text("things") }
        AppGraph.things = things
        val skillScheduler = app.resound.skills.SkillScheduler(this)
        val digestTemplate = { app.resound.digest.core.DigestPrompt.withUserRules(prompts.text("digest"), digestSettings.userRules.value) }
        digestRunner = DigestRunner(
            context = this,
            dao = database.memory(),
            client = llm,
            settings = digestSettings,
            template = digestTemplate,
            mergeTemplate = { prompts.text("merge") },
            networkAllowed = { activeNetwork()?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true },
            situation = situation,
            marks = database.marks()::overlapping,
            thingExtraction = thingExtraction,
            unseparated = speechDao::unseparated,
            playbackMillis = speechDao::playbackMillis,
            isMedia = database.envSound()::media,
            hotwords = hotwords::merged,
            afterDigest = { manual -> skillScheduler.afterDigest(manual) },
            parked = { lines, official ->
                AppGraph.creditAlerts?.let { it.gate.recheck(); it.backlog.parked(lines, official) }.orEmpty()
            },
        )
        AppGraph.importKinds = app.resound.importer.AndroidImportKinds.create(this, database,
            AppGraph.importer as app.resound.importer.AndroidAudioImporter, scope, digestSettings, llm,
            app.resound.importer.ImportSpeakers(database, pcmReader::readPcm, { CampPlusEmbedding(this) },
                reading = { ids, block -> voiceprintRepository.withAudioReading(ids, block) },
                commit = { block -> voiceprintRepository.withStableResults(block) }),
            idle = { block -> transcribeRunner.withIdleAudio { digestRunner.withIdle(block) } },
            transcribe = scheduler::runNow, ready = { scheduler.runNow(); voiceprintRepository.cleanupAudio()
                app.resound.search.EmbeddingScheduler.enqueue(this) }, hotwords = hotwords::merged,
            stable = { block -> voiceprintRepository.withStableResults(block) }, checkpoints = importCheckpoints)
        topics = app.resound.topic.TopicFeature.create(this, database, digestSettings, llm, hotwords::merged)
        AppGraph.topics = topics.repository
        val redoEngine = app.resound.redo.createRedoEngine(
            this, database, asrChooser, settings, digestSettings, llm, importCheckpoints = importCheckpoints,
            hotwords = hotwords::merged,
            template = digestTemplate,
            mergeTemplate = { prompts.text("merge") },
            identify = { ids -> voiceprintRepository.recognizeRedo(ids) },
            network = sourceNetwork,
            provider = asrProvider,
            situation = situation,
        )
        AppGraph.redo = app.resound.redo.AndroidRedoService(this, database, asrChooser, redoEngine, scope,
            { app.resound.redo.llmOptions(digestSettings) }, { digestSettings.presetId.value },
            idle = { block -> transcribeRunner.withIdleAudio { digestRunner.withIdle { block() } } })
        AppGraph.digestProgress = digestRunner.progress
        val appointmentSettings = AndroidAppointmentSettings(this)
        AppGraph.memory = RoomMemoryRepository(database.memory(), digestRunner, {
            // 手动：等着重试的转写段一并马上重试，再整理
            scope.launch { database.transcribe().expediteRetries(System.currentTimeMillis()); scheduler.runDigestNow() }
        }, scope, appointmentSettings, { app.resound.search.EmbeddingScheduler.enqueue(this, continuation = true) }, AppGraph.platform.zone, AppGraph.platform.now, AppGraph.platform.dispatchers.io,
            onEventDeleted = { app.resound.push.DayThreadPushScheduler.afterDeletion(this) })
        AppGraph.rhythm = RoomRhythmStats(database, java.time.ZoneId.of(AppGraph.platform.zone.zoneId()))
        AppGraph.digestSettings = digestSettings
        AppGraph.llmProviders = digestSettings.providers
        AppGraph.llmBalance = app.resound.usage.LlmBalanceChecker(getSharedPreferences("llm-balance", MODE_PRIVATE), digestSettings.providers, { b, line ->
            app.resound.push.LocalNotifier(this, app.resound.push.LocalNotifier.BALANCE_CHANNEL).send(
                if (b.available) "整理模型余额不足 ¥%.2f".format(b.total) else "整理模型余额已用完",
                "低于提醒线 ¥%.0f，余额用完后整理会失败，请及时充值。".format(line), null)
        })
        AppGraph.digestTiming = digestSettings.timing
        scheduler.digestTiming = digestSettings.timing
        digestSettings.timing.onChanged = scheduler::timingChanged
        // 手动待办仍由业务层的 20 秒 deadline 取消；JSON 传输统一使用自适应接收。
        val todoLlm = LlmClient(requestHeaders = serviceHeaders::forPreset, streamSupport = jsonStreamSupport, officialLlm = AppGraph.officialLlm)
        AppGraph.manualTodos = RoomManualTodos(database.memory(), scope,
            { digestSettings.skillCredentials(null) }, digestSettings.failover.request(LlmUse.Todo, database.memory(), todoLlm::chatJson), { reply ->
                database.memory().addUsage(java.time.LocalDate.now().toString(), reply.promptTokens,
                    reply.completionTokens, app.resound.usage.UsagePurpose.Digest, reply.cachedTokens)
            }, hasBackup = { digestSettings.canUseWithoutKey(it) || digestSettings.failover.hasBackup(it, LlmUse.Todo.official) })
        AppGraph.todoVoice = AndroidTodoVoiceInput(controller, scope, cacheDir,
            asrProvider, settings::credential,
            recordTokens = { result -> if (settings.source.value != app.resound.transcribe.TranscribeSource.OfficialCloud)
                database.transcribe().recordTokens(java.time.LocalDate.now().toString(), result.inputTokens, result.outputTokens) })
        scheduler.digestMinutes = { digestSettings.intervalMinutes.value }
        digestSettings.onIntervalChanged = { scheduler.scheduleDigest() }
        val reviewScheduler = app.resound.review.ReviewScheduler(this)
        lateinit var reviews: app.resound.review.RoomReviewRepository
        val pushChannels = app.resound.push.AndroidPushChannels(this) { reviews.recent().first().firstOrNull() }
        AppGraph.push = pushChannels
        reviews = app.resound.review.RoomReviewRepository(database.review(), database.memory(),
            getSharedPreferences("review", MODE_PRIVATE), scope,
            { digestSettings.skillCredentials(null) }, digestSettings.failover.request(LlmUse.Review, database.memory(), llm::chatJson), { AppGraph.prompts.text("review") }, appName,
            app.resound.push.ChannelNotifier(app.resound.push.LocalNotifier(this), pushChannels), { reviewScheduler.schedule(it, changed = true) },
            dailyMemory = pushChannels::dispatchDailyMemory,
            beforeReview = { app.resound.review.ReviewPreparation.run(this) },
            work = androidx.work.WorkManager.getInstance(this), hasBackup = { digestSettings.canUseWithoutKey(it) || digestSettings.failover.hasBackup(it, LlmUse.Review.official) }, now = AppGraph.platform.now::now, zone = { java.time.ZoneId.of(AppGraph.platform.zone.zoneId()) }, io = AppGraph.platform.dispatchers.io,
            settings = digestSettings, modelRequest = llm::chatJson,
            digestProblem = { if (!digestSettings.hasKey.value) "还没设置整理模型" else AppGraph.memory.state.value.lastError })
        val skillFiles = app.resound.skills.SkillFiles(this)
        val skillPhoneScheduler = app.resound.skills.SkillPhoneNotificationScheduler(this)
        val skillLocalNotifier = app.resound.push.LocalNotifier(this)
        digestSettings.providers.beforeDelete = { id -> skillFiles.resetProviders(setOf(id)) }
        skillFiles.resetProviders(skillFiles.skills.value.mapNotNull { it.presetId }.toSet() - digestSettings.presets.map { it.id }.toSet())
        val skillRepository = app.resound.skills.LocalSkillRepository(
            skillFiles, database.skills(), database.memory(), scope,
            digestSettings::skillCredentials, digestSettings.failover.request(LlmUse.Skill, database.memory(), llm::chatJson), hotwords::merged,
            app.resound.push.ChannelNotifier(skillLocalNotifier, pushChannels), skillScheduler::schedule,
            generation = app.resound.skills.SkillGeneration(androidx.work.WorkManager.getInstance(this), database.skills(), scope),
            beforeWeeklyReview = { app.resound.review.ReviewPreparation.run(this) },
            hasBackup = { digestSettings.canUseWithoutKey(it) || digestSettings.failover.hasBackup(it, LlmUse.Skill.official) },
            draftHasBackup = { digestSettings.canUseWithoutKey(it) || digestSettings.failover.hasBackup(it, LlmUse.Draft.official) },
            draftRequest = digestSettings.failover.request(LlmUse.Draft, database.memory(), llm::chatJson), now = app.resound.AppGraph.platform.now::now, io = app.resound.AppGraph.platform.dispatchers.io,
            localNotifier = skillLocalNotifier, wakePhoneQueue = { skillPhoneScheduler.wake() })
        AppGraph.skills = skillRepository
        skillPhoneScheduler.start()
        scope.launch { app.resound.transcribe.calendarChanges(this@ResoundApp).drop(1).collect { skillPhoneScheduler.wake() } }
        scope.launch { skillRepository.reschedule(); skillScheduler.backfill207() }
        AppGraph.review = reviews
        AppGraph.diary = app.resound.diary.LocalDiaryRepository(this, AppGraph.memory, reviews, database.memory(), AppGraph.platform.zone, AppGraph.platform.dispatchers.io,
            cards = { date -> skillRepository.cards(date).first() })
        reviewScheduler.schedule(reviews.state.value.dailyAtMinutes)
        AppGraph.ask = app.resound.ask.createAskRepository(this, database, llm, digestSettings, scope, AppGraph.platform.now)
        AppGraph.transcripts = transcripts
        AppGraph.transcribeSettings = settings
        AppGraph.stats = RoomCaptureStatsRepository(this, database.capture(), AppGraph.platform.zone, transcripts::diagnostics)
        AppGraph.setup = AndroidSetupGuide(this)
        segmentFiles // 启动串行编码队列，重试完整暂存片段。
        scheduler.schedule()
        recoverSchedules()
        registerActivityLifecycleCallbacks(app.resound.digest.DigestForegroundRecovery(this))
        app.resound.search.EmbeddingScheduler.start(this)
        val backupRepository = app.resound.backup.AndroidBackupRepository(this, database, diary = AppGraph.diary)
        AppGraph.backup = backupRepository
        AppGraph.health = app.resound.health.AndroidHealthCheck(this, controller, quietSchedule, settings, transcripts,
            digestSettings, digestSettings.providers, AppGraph.llmBalance, backupRepository, database.capture(), scope)
        app.resound.quick.attachQuickActionsAndroid(this, scope, controller, AppGraph.topics, AppGraph.quickPrefs,
            app.resound.quick.DefaultQuickActionsPolicy())
        // 桌面小组件只在状态变化时更新（没有小组件时不做事）
        app.resound.widget.CaptureWidget.attach(this, scope, controller, AppGraph.topics)
        AppGraph.onboarding = app.resound.onboarding.LocalOnboarding(
            getSharedPreferences("onboarding", MODE_PRIVATE), getSharedPreferences("backup", MODE_PRIVATE),
            database.transcribe().onboardingFirstTranscript(),
            database.transcribe().onboardingMultipleSpeakers(System.currentTimeMillis() - 2 * app.resound.onboarding.LocalOnboarding.DAY),
            kotlinx.coroutines.flow.combine(settings.source, settings.modelRevision) { source, _ ->
                source == TranscribeSource.Local && !app.resound.transcribe.local.LocalModels.speakersEnabled(this)
            }, transcripts.clock, scope)
        val updater = if (AppGraph.channel.selfUpdateEnabled) {
            app.resound.update.createUpdater(this, backupRepository)
        } else {
            app.resound.update.DisabledAppUpdater(BuildConfig.VERSION_NAME)
        }
        AppGraph.updater = updater
        AppGraph.problemReports = app.resound.diagnostics.LocalProblemReports(this, crashes, AppGraph.stats, updater,
            database.memory(), digestSettings.failover, supportId = { AppGraph.officialSupportId?.value })
        AppGraph.deviceCards = app.resound.devices.createDeviceCards(this)
        val cards = app.resound.devices.createDevices(this, AppGraph.deviceCards)
        cardDevices = cards
        AppGraph.devices = cards
        AppGraph.deviceScanError = cards.lastError
        registerActivityLifecycleCallbacks(app.resound.devices.DeviceForegroundSync(cards))
        inputs.attachCards(cards, AppGraph.deviceCards, scope)
        app.resound.devices.DeviceCardsWork.schedule(this)
        app.resound.notice.NoticeWork.schedule(this)
        pipelineScheduler
        if (updater is app.resound.update.UpdateEngine) {
            app.resound.update.UpdateWork.schedule(this, updater.autoCheck.value, updater.previewChannel.value)
            registerActivityLifecycleCallbacks(app.resound.update.UpdateForegroundChecks(updater, scope))
        } else {
            // 同包名覆盖安装时，直装版的任务和通知可能还在。
            app.resound.update.UpdateWork.cancelPending(this)
            app.resound.update.UpdateNotifications.dismissAll(this)
        }
        with(pushChannels) {
            val app = this@ResoundApp
            attachSubscriptions(app, database, backupRepository, scope)
            attachFootprint(app, scope)
            attachScreenTime(app, scope)
            attachDayThread(app, database, scope)
            attachRecordingArchive(app, database, this, scope)
        }
        scope.launch { transcribeRunner.recoverOnStartup(); transcribeRunner.withIdleAudio { voiceprintRepository.cleanupAudio() } }
        val folderImports = app.resound.importer.AndroidFolderImports(this, database, scope,
            AppGraph.importer as app.resound.importer.AndroidAudioImporter)
        AppGraph.folderImports = folderImports
        AppGraph.folderRecordings = folderImports.recordings
        folderImports.recordings.start()
        registerActivityLifecycleCallbacks(app.resound.importer.FolderImportForeground(folderImports))
        ImportAudioCleanupWork.schedule(this)
        app.resound.envsound.EnvSoundHistoryWork.schedule(this)
        watchdogPreferences = CaptureWatchdog.observe(this, store.prefs)
        CaptureWatchdog.processStarted(this)
    }

    private fun installActivityHistory(situation: SituationLookup) {
        val history = database.screenTime()
        val clock = AppGraph.platform.now::now
        val titlePrefs = getSharedPreferences("playback-title", MODE_PRIVATE)
        val titles = PlaybackTitleSettings(
            readBoolean = titlePrefs::getBoolean,
            saveBoolean = { key, value -> titlePrefs.commitChange { putBoolean(key, value) } },
            readLong = titlePrefs::getLong,
            saveLong = { key, value -> titlePrefs.commitChange { putLong(key, value) } },
            now = clock,
        )
        AppGraph.playbackTitleSettings = titles
        AppGraph.playbackSink = PlaybackRecorder(history, titles) { appLabels(this, it) }
        val playback = PlaybackQueries(history)
        AppGraph.playbackQueries = playback
        AppGraph.playbackSentences = PlaybackSentences { id ->
            val dao = database.transcribe()
            val lines = dao.linesForRedo(id)
            if (lines.isEmpty()) return@PlaybackSentences emptyList()
            val tracks = situation.devicePlayback(lines.minOf { it.startAt }, lines.maxOf { it.endAt })
            val labels = playbackLabels(dao.playbackMillis(listOf(id)), lines.map { it.snapshot() }, tracks).values
            val installedNames = appLabels(this, labels.mapNotNull { it.appName }.toSet())
            labels.map { label -> installedNames[label.appName]?.let { label.copy(appName = it) } ?: label }
        }

        val prefs = getSharedPreferences("screen-time", MODE_PRIVATE)
        val settings = ScreenTimeSettings(
            readBoolean = prefs::getBoolean,
            readLong = prefs::getLong,
            readString = { key, fallback -> prefs.getString(key, fallback) ?: fallback },
            now = clock,
            persist = { flags, times, strings ->
                prefs.commitChange {
                    for ((key, value) in flags) putBoolean(key, value)
                    for ((key, value) in times) putLong(key, value)
                    for ((key, value) in strings) putString(key, value)
                }
            },
        )
        AppGraph.screenTimeSettings = settings
        val events = AndroidScreenEventSource(this)
        val puller = ScreenTimePuller(
            settings, events, history,
            now = clock,
            denied = { it is SecurityException },
            diagnostic = { Log.i("screentime", it) },
        )
        AppGraph.screenTimePuller = puller
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val excludedPackages = buildSet {
            for (result in packageManager.queryIntentActivities(home, PackageManager.MATCH_DEFAULT_ONLY)) {
                if (result.priority >= 0) result.activityInfo?.packageName?.let(::add)
            }
            add("com.android.systemui")
        }
        val screenTime = ScreenTimeQueries(
            history, puller, settings,
            permitted = events::permitted,
            playbackPermitted = { packageName in NotificationManagerCompat.getEnabledListenerPackages(this) },
            excluded = excludedPackages,
            now = clock,
            playbackQueries = playback,
            titlesAllowed = { titles.enabled.value },
        )
        AppGraph.screenTimeReader = screenTime
        foregroundPlayback = ForegroundPlaybackSource(this, events, excludedPackages + packageName)
        AppGraph.playbackApps = PlaybackAppRepository(this, events, screenTime, clock)
        scope.launch {
            settings.enabled.collect { enabled ->
                ScreenTimePullWorker.schedule(this@ResoundApp, enabled)
                if (enabled) launch { puller.pull() }
            }
        }
    }

    private suspend fun deleteFromDeviceArchives(
        from: Long,
        until: Long,
        delete: suspend (List<String>) -> ForgetResult,
    ): ForgetResult {
        val readyInputs = deviceInputs ?: throw IllegalStateException("设备归档尚未就绪，请稍后重试")
        return readyInputs.withArchivePrivacyDeletion(from, until, delete)
    }

    private fun activeNetwork(): NetworkCapabilities? {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        return connectivity.getNetworkCapabilities(connectivity.activeNetwork)
    }
}

private inline fun SharedPreferences.commitChange(write: SharedPreferences.Editor.() -> Unit): Boolean =
    edit().apply(write).commit()
