package app.resound

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.os.Bundle
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.Text
import androidx.compose.foundation.rememberScrollState
import app.resound.ui.settings.ReviewSettingsPage
import java.time.LocalDate
import android.content.Intent
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import app.resound.importer.receiveSharedAudio
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.setValue
import app.resound.capture.CaptureNotifications
import app.resound.ui.AppShell
import app.resound.ui.settings.BackupPage
import app.resound.ui.items.MemoryScreen
import app.resound.ui.items.TodoScreen
import app.resound.ui.ask.AskScreen
import app.resound.ui.preview.FakeAskRepository
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import app.resound.ui.settings.settingsAnchor
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Box
import app.resound.ui.voiceprint.VoiceprintCard
import app.resound.ui.today.ModelCard
import app.resound.ui.settings.SettingsPage
import app.resound.ui.settings.SettingsScreen
import app.resound.ui.common.ComingSoon
import app.resound.ui.location.LocationPage
import app.resound.ui.screentime.ScreenTimePage
import app.resound.ui.voiceprint.LocalVoiceprint
import app.resound.ui.ShellBottomPadding
import app.resound.ui.preview.FakeCaptureController
import app.resound.ui.preview.FakeDigestSettings
import app.resound.ui.preview.FakeMemoryRepository
import app.resound.ui.preview.FakeSetupGuide
import app.resound.ui.preview.FakeStatsRepository
import app.resound.ui.preview.FakeTranscribeSettings
import app.resound.ui.preview.FakeTranscriptRepository
import app.resound.ui.theme.ResoundTheme
import app.resound.ui.theme.ThemeMode
import app.resound.ui.today.TodayScreen
import app.resound.ui.transcript.TranscriptScreen
import app.resound.ui.verify.VerifyScreen

class MainActivity : ComponentActivity() {
    /** 点“今日回顾”通知进来：要打开的那天，和对底栏的切页请求 */
    private var openReview by mutableStateOf<LocalDate?>(null)
    /** 只跳到那一天，不弹回顾（技能生成通知用） */
    private var dayOnly by mutableStateOf(false)
    private var tabRequest by mutableStateOf<Pair<Int, Long>?>(null)
    /** 从技能卡通知点进来：打开这张卡 */
    private var openCardId by mutableStateOf<Long?>(null)

    private val _privacyRequest = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val privacyRequest: kotlinx.coroutines.flow.StateFlow<String?> = _privacyRequest
    fun consumePrivacyRequest() { _privacyRequest.value = null }

    private var recoveryNotice = false
    private fun handleIntent(intent: Intent?) {
        if (intent?.action == CaptureNotifications.OPEN_RECOVERY) {
            recoveryNotice = true
            app.resound.ui.ShellNav.openSettings(SettingsPage.Capture)
            return
        }
        // 点“录音已导出”通知：打开那次导出的结果面板（试听、保存、分享）
        intent?.getStringExtra(app.resound.transcribe.EXTRA_EXPORT_JOB)?.let { app.resound.ui.transcript.ExportUi.openJob = it }
        // 点“重做完成”通知：打开结果面板（可撤销）
        intent?.getStringExtra(app.resound.redo.EXTRA_REDO_JOB)?.let { app.resound.ui.redo.RedoUi.openJob = it }
        lifecycleScope.launch { receiveSharedAudio(intent) }
        // 卡 147/148：长按快捷开关。专题开关 → 进行中打开那场专题，否则打开“开始专题”（上次的类型）；聆听开关 → 录音与后台页
        if (intent?.action == "android.service.quicksettings.action.QS_TILE_PREFERENCES") {
            @Suppress("DEPRECATION")
            val tile = intent.getParcelableExtra<android.content.ComponentName>(Intent.EXTRA_COMPONENT_NAME)?.className.orEmpty()
            if (tile.endsWith("WeChatTileService")) {
                app.resound.ui.ShellNav.openSettings(SettingsPage.Credits)
            } else if (tile.endsWith("ClassModeTileService")) {
                tabRequest = 0 to System.nanoTime()
                val current = if (AppGraph.isTopicsReady) AppGraph.topics.current.value else null
                if (current != null) app.resound.ui.topic.TopicUi.openTopic = current.id
                else app.resound.ui.topic.TopicUi.starting = if (AppGraph.isQuickPrefsReady) AppGraph.quickPrefs.lastTopicKind.value else app.resound.topic.TopicKind.Meeting
            } else app.resound.ui.ShellNav.openSettings(SettingsPage.Capture)
            return
        }
        // 卡 203：起床后“要记一下梦吗？”通知 → 回到今天并打开记梦
        if (intent?.action == "app.resound.action.RECORD_DREAM") {
            intent.getLongExtra("nightId", 0L).takeIf { it > 0 }?.let { app.resound.ui.night.NightUi.dreamNight = it }
            tabRequest = 0 to System.nanoTime()
            return
        }
        if (intent?.getStringExtra("open") == "deleteRecent") {
            _privacyRequest.value = "deleteRecent"
            return
        }
        // 点“会议纪要好了”等专题通知：打开那场专题
        if (intent?.getStringExtra("open") == "topic") {
            intent.getLongExtra("topicId", 0L).takeIf { it > 0 }?.let { app.resound.ui.topic.TopicUi.openTopic = it }
            tabRequest = 0 to System.nanoTime()
            return
        }
        if (intent?.getStringExtra("open") == "card") {
            openCardId = (intent.data?.getQueryParameter("id") ?: intent.getStringExtra("id"))?.toLongOrNull()
            return
        }
        // 卡 214：“录音还没推上去、手机空间不足”通知 → 推送通道
        if (intent?.getStringExtra("open") == "push") {
            app.resound.ui.ShellNav.openSettings(SettingsPage.Push)
            return
        }
        if (intent?.getBooleanExtra(app.resound.update.EXTRA_OPEN_UPDATE, false) == true && AppGraph.channel.selfUpdateEnabled) {
            app.resound.ui.ShellNav.openSettings(SettingsPage.Update)
            return
        }
        intent?.getStringExtra(app.resound.feedback.EXTRA_FEEDBACK)?.let {
            app.resound.ui.settings.FeedbackNav.openTicket(it)
            return
        }
        val open = intent?.getStringExtra("open")
        // 寻物“已记”通知：回到今天，确认卡就在待确认里
        if (open == "things_pending") { tabRequest = 0 to System.nanoTime(); return }
        if (open != "review" && open != "day") return
        dayOnly = open == "day"
        openReview = intent.getStringExtra("date")?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: LocalDate.now()
        tabRequest = 2 to System.nanoTime() // 第 3 页“记忆”
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
        if (recoveryNotice && hasWindowFocus()) recoverCapture()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntent(intent)
        enableEdgeToEdge()
        val prefs = getSharedPreferences("ui", MODE_PRIVATE)
        // 底层未装配时（开发界面阶段）用假数据
        val capture = if (AppGraph.isReady) AppGraph.capture else FakeCaptureController()
        val stats = if (AppGraph.isReady) AppGraph.stats else FakeStatsRepository()
        val setup = if (AppGraph.isReady) AppGraph.setup else FakeSetupGuide()
        val transcripts = if (AppGraph.isTranscribeReady) AppGraph.transcripts else FakeTranscriptRepository()
        val transcribeSettings = if (AppGraph.isTranscribeReady) AppGraph.transcribeSettings else FakeTranscribeSettings()
        val memory = if (AppGraph.isMemoryReady) AppGraph.memory else FakeMemoryRepository()
        val digestSettings = if (AppGraph.isMemoryReady) AppGraph.digestSettings else FakeDigestSettings()
        val ask = if (AppGraph.isAskReady) AppGraph.ask else FakeAskRepository()
        setContent {
            var mode by remember {
                mutableStateOf(runCatching { ThemeMode.valueOf(prefs.getString("theme", "System")!!) }.getOrDefault(ThemeMode.System))
            }
            ResoundTheme(mode) {
                CompositionLocalProvider(LocalVoiceprint provides if (AppGraph.isVoiceprintReady) AppGraph.voiceprint else null) {
                val setMode: (ThemeMode) -> Unit = {
                    mode = it
                    prefs.edit().putString("theme", it.name).apply()
                }
                val reviewAsk by app.resound.ui.ShellNav.reviewRequest.collectAsStateWithLifecycle()
                LaunchedEffect(reviewAsk) {
                    val day = reviewAsk ?: return@LaunchedEffect
                    dayOnly = false; openReview = day; tabRequest = 2 to System.nanoTime()
                    app.resound.ui.ShellNav.reviewRequest.value = null
                }
                val privacy by privacyRequest.collectAsStateWithLifecycle()
                LaunchedEffect(privacy) {
                    if (privacy == "deleteRecent") {
                        app.resound.ui.ShellNav.forgetRecent.value = true
                        app.resound.ui.ShellNav.go(0)
                        consumePrivacyRequest()
                    }
                }
                // 0.2.21：新用户先走开箱向导，走完再进主界面
                var onboarding by remember { mutableStateOf(app.resound.ui.onboarding.shouldShowOnboarding(this@MainActivity)) }
                if (onboarding) app.resound.ui.onboarding.OnboardingWizard(capture, transcripts, memory) { onboarding = false }
                else AppShell(
                    listOf(
                        "今天" to { TodayScreen(capture, stats, transcripts, memory, digestSettings, mode, setMode, ShellBottomPadding) },
                        "问问" to { AskScreen(ask, ShellBottomPadding) },
                        "记忆" to {
                            MemoryScreen(memory, if (AppGraph.isReviewReady) AppGraph.review else null, transcripts,
                                if (AppGraph.isDiaryReady) AppGraph.diary else null, openReview, { openReview = null }, ShellBottomPadding, showReview = !dayOnly)
                        },
                        "待办" to { TodoScreen(memory, ShellBottomPadding) },
                        "设置" to {
                            SettingsScreen(capture, transcribeSettings, digestSettings, mode, setMode, ShellBottomPadding) { page, bottom ->
                                when (page) {
                                    SettingsPage.Skills -> app.resound.ui.skills.SkillsPage(app.resound.ui.skills.skillRepo(), digestSettings.presets, bottom) { id, b ->
                                        // 基础三项：各自的设置 + 各自的提示词（原“整理指令”页拆进来）
                                        Column(Modifier.verticalScroll(rememberScrollState())) {
                                            if (id == "review" && AppGraph.isReviewReady) ReviewSettingsPage(AppGraph.review, 0.dp)
                                            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = b + 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                                Text(when (id) {
                                                    "timeline" -> "每轮转写后，大模型把说过的话整理成一件件事，并提取待办、约定、灵感、关键信息等。"
                                                    "ask" -> "在“问问”里提问时，大模型按这份要求查记录、回答并附出处。"
                                                    else -> "每晚把一天整理成一页回顾。"
                                                }, style = app.resound.ui.theme.RsType.subhead, color = app.resound.ui.theme.Rs.colors.textSecondary,
                                                    modifier = Modifier.padding(horizontal = 4.dp))
                                                if (AppGraph.isPromptsReady) app.resound.ui.settings.PromptCard(AppGraph.prompts, if (id == "timeline") "digest" else id)
                                            }
                                        }
                                    }
                                    SettingsPage.Capture -> VerifyScreen(capture, stats, setup, bottom)
                                    SettingsPage.Playback -> app.resound.ui.transcript.PlaybackSoundPage(bottom)
                                    SettingsPage.Devices -> app.resound.ui.verify.DevicesPage(bottom)
                                    SettingsPage.Advanced -> app.resound.ui.verify.AdvancedPage(stats, bottom)
                                    SettingsPage.Transcript -> TranscriptScreen(transcripts, transcribeSettings, bottom)
                                    SettingsPage.Model -> Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottom + 24.dp),
                                        verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                        Box(Modifier.settingsAnchor("providers", "balance", "failover")) {
                                            if (AppGraph.isLlmProvidersReady) app.resound.ui.settings.ProvidersCard(AppGraph.llmProviders) else ModelCard(digestSettings) {}
                                        }
                                        (digestSettings as? app.resound.digest.AndroidDigestSettings)?.let {
                                            Box(Modifier.settingsAnchor("digest-timing", "conversation-gap", "thinking", "context")) { app.resound.ui.settings.DigestTimingCard(it) }
                                        }
                                        // 余额已并入服务商卡片；没有服务商列表时仍用单独的余额卡
                                        if (!AppGraph.isLlmProvidersReady && AppGraph.isLlmBalanceReady) (digestSettings as? app.resound.digest.AndroidDigestSettings)?.let { app.resound.ui.settings.BalanceCard(AppGraph.llmBalance, it) }
                                        if (AppGraph.isUsageReady) app.resound.ui.settings.LlmUsageCard(AppGraph.usage,
                                            officialActive = digestSettings.presetId.collectAsStateWithLifecycle().value == app.resound.digest.OfficialLlmProvider.ID)
                                    }
                                    // 底部要给底栏留空，否则内容长了最后几行被挡住
                                    SettingsPage.Voiceprint -> LocalVoiceprint.current?.let { Box(Modifier.verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottom + 24.dp)) { VoiceprintCard(it) } }
                                    SettingsPage.Prompts -> if (AppGraph.isPromptsReady) app.resound.ui.settings.PromptsPage(AppGraph.prompts, bottom)
                                    SettingsPage.Hotwords -> if (AppGraph.isHotwordsReady)
                                        Box(Modifier.verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottom + 24.dp)) { app.resound.ui.transcript.HotwordCard(AppGraph.hotwords) }
                                    SettingsPage.EnvSound -> if (AppGraph.isEnvSoundReady) app.resound.ui.envsound.EnvSoundPage(AppGraph.envSound, bottom)
                                    SettingsPage.Location -> AppGraph.locationIfReady?.let { repository ->
                                        LocationPage(repository, bottom)
                                    }
                                    SettingsPage.ScreenTime -> AppGraph.screenTimeSettingsIfReady?.let { screenSettings ->
                                        ScreenTimePage(screenSettings, bottom)
                                    }
                                    SettingsPage.Night -> if (AppGraph.isNightReady) app.resound.ui.night.NightSettingsPage(bottom)
                                    SettingsPage.Push -> if (AppGraph.isPushReady) app.resound.ui.settings.PushPage(AppGraph.push, bottom)
                                    SettingsPage.Credits -> { val svc = AppGraph.official; val st = AppGraph.officialSettings
                                        if (svc != null && st != null) app.resound.ui.official.CreditsPage(svc, st, AppGraph.paymentLaunchers, AppGraph.channelPayments, bottom,
                                            onOpenTranscript = { app.resound.ui.ShellNav.openSettings(SettingsPage.Transcript) }) }
                                    SettingsPage.AgentLink -> AppGraph.agentLinkOrNull?.let {
                                        app.resound.ui.link.AgentLinkPage(it, bottom) { app.resound.ui.ShellNav.openSettings(SettingsPage.Credits) }
                                    }
                                    SettingsPage.Review -> if (AppGraph.isReviewReady) ReviewSettingsPage(AppGraph.review, bottom)
                                    SettingsPage.Backup -> if (AppGraph.isBackupReady) BackupPage(AppGraph.backup, bottom)
                                        else ComingSoon("坚果云备份", "每晚充电且连 WiFi 时，自动把数据备份到你的坚果云")
                                    SettingsPage.Storage -> app.resound.ui.settings.StoragePage(bottom)
                                    SettingsPage.Update -> if (AppGraph.isUpdaterReady && AppGraph.channel.selfUpdateEnabled) app.resound.ui.settings.UpdatePage(AppGraph.updater, bottom)
                                    SettingsPage.Feedback -> AppGraph.feedback?.let { app.resound.ui.settings.FeedbackPage(it, bottom) }
                                    SettingsPage.About -> app.resound.ui.settings.AboutPage(if (AppGraph.isUpdaterReady) AppGraph.updater.currentVersion else null, bottom)
                                }
                            }
                        },
                    ),
                    tabRequest,
                )
                app.resound.ui.importer.ImportHost()
                openCardId?.let { id ->
                    val repo = remember { app.resound.ui.skills.skillRepo() }
                    val card by remember(id) { repo.card(id) }.collectAsStateWithLifecycle(initialValue = null)
                    card?.let { app.resound.ui.skills.SkillCardSheet(it, repo) { openCardId = null } }
                }
                }
            }
        }
    }

    /**
     * 升级或重启手机后，安卓不许 App 在后台自己打开麦克风，只能等用户回到前台。
     * 所以打开 App 时，如果上次是开着聆听（且不在暂停期内），就自动接着听。
     * 要等窗口真正拿到焦点再启动：onResume 时进程可能还没算“前台”，系统会悄悄拒绝麦克风前台服务。
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) recoverCapture()
    }

    private fun recoverCapture() {
        if (!AppGraph.isReady) return
        val app = application as? ResoundApp ?: return
        app.controller.recoverInForeground(app.quietSchedule, recoveryNotice)
        recoveryNotice = false
    }
}
