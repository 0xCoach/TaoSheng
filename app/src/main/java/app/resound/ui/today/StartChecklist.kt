package app.resound.ui.today

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.content.Context
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import app.resound.AppGraph
import app.resound.capture.CaptureController
import app.resound.capture.CaptureState
import app.resound.ui.ShellNav
import app.resound.ui.settings.SettingsPage
import app.resound.ui.theme.CapFontScale
import app.resound.ui.theme.Rs
import app.resound.ui.theme.fade
import app.resound.ui.theme.RsType
import app.resound.ui.verify.RsCard
import app.resound.ui.verify.springClick
import app.resound.transcribe.AndroidTranscribeSettings
import app.resound.transcribe.TranscribeSource
import app.resound.transcribe.local.LocalBackend
import app.resound.transcribe.local.LocalModels
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.LaunchedEffect

private class Step(
    val title: String, val hint: String, val done: Boolean, val page: SettingsPage,
    /** 正在下载等进度说明 */
    val progress: String? = null,
    /** 直接在清单里点的按钮（如一键准备），没有则只跳设置页 */
    val actions: (@Composable RowScope.() -> Unit)? = null,
)

/**
 * 首次使用的上手清单：开始聆听、转写方式、区分说话人、整理模型、后台不被关掉。
 * 本机转写可“一键准备”：下载 CPU 转写模型（适配的芯片另加 NPU 版），同时下载说话人模型并打开分人开关。
 * 全部完成或点“不再显示”后不再出现。
 */
@Composable
fun StartChecklist(capture: CaptureController, hasLlmKey: Boolean, topGap: androidx.compose.ui.unit.Dp = 0.dp) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("ui", Context.MODE_PRIVATE) }
    var dismissed by remember { mutableStateOf(prefs.getBoolean(DISMISSED, false)) }
    if (dismissed) return
    val status by capture.status.collectAsStateWithLifecycle()
    val settings = if (AppGraph.isTranscribeReady) AppGraph.transcribeSettings as? AndroidTranscribeSettings else null
    // 开了官方云端转写：转写这一步算完成，分人由云端做
    val official = app.resound.ui.official.officialCloudAvailable
    val cloudOn = (if (official) AppGraph.officialSettings?.cloudAsrEnabled?.collectAsStateWithLifecycle()?.value else null) ?: false
    var enablingCloud by remember { mutableStateOf(false) }
    val transcribeReady = (settings?.ready?.collectAsStateWithLifecycle()?.value ?: false) || cloudOn
    val local = settings?.source?.collectAsStateWithLifecycle()?.value == TranscribeSource.Local && !cloudOn
    val backend = settings?.backend?.collectAsStateWithLifecycle()?.value ?: LocalBackend.Cpu
    // 下载进度写在 local-asr 里，每次变化 modelRevision 都会加一；跟着它重算，不用定时轮询
    val revision = settings?.modelRevision?.collectAsStateWithLifecycle()?.value ?: 0
    val asrPrefs = remember { context.getSharedPreferences("local-asr", Context.MODE_PRIVATE) }
    val speakersDownloaded = remember(revision) { LocalModels.ready(context, LocalModels.speakers) }
    val speakersOn = remember(revision) { asrPrefs.getBoolean("speakers-enabled", true) }
    // 下载任务的真实状态；预览/截图里没有后台任务系统，当作没在下
    fun work(name: String) = if (settings == null) kotlinx.coroutines.flow.flowOf(null) else LocalModels.downloadActive(context, name)
    val asrWork by remember { work(LocalModels.workName(LocalBackend.Npu)) }.collectAsStateWithLifecycle(null)
    val asrCpuWork by remember { work(LocalModels.workName(LocalBackend.Cpu)) }.collectAsStateWithLifecycle(null)
    val speakerWork by remember { work(LocalModels.SPEAKERS_WORK) }.collectAsStateWithLifecycle(null)
    val asrDownloading = asrWork != null || asrCpuWork != null
    // 后台设置项每次回到页面都重查（用户可能刚从系统设置回来）
    // 一出现就先查一次，不等页面恢复事件：避免打开 App 的第一帧把这一项当成没做完
    var setupDone by remember { mutableStateOf(AppGraph.isReady && runCatching { AppGraph.setup.items().all { it.done == true } }.getOrDefault(false)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        setupDone = AppGraph.isReady && AppGraph.setup.items().all { it.done == true }
    }
    val c = Rs.colors
    val prepare = { prepareLocalAsr(context, settings) }
    val listening = status.state != CaptureState.Stopped && status.state != CaptureState.NoPermission
    // 卡 223：跳过开箱向导（如点了"从备份恢复"又没恢复）的人，开始聆听后自动准备本机转写，和向导第 2 步一样；只自动一次
    LaunchedEffect(listening, local, transcribeReady, asrDownloading) {
        // 用流量时不自动下（约 170～330 MB），清单里的“一键准备本机转写”照常可点
        if (listening && local && !transcribeReady && !asrDownloading && settings != null && !prefs.getBoolean(AUTO_PREPARED, false)
            && (LocalModels.bundled || !app.resound.ui.onboarding.metered(context))) {
            prefs.edit().putBoolean(AUTO_PREPARED, true).apply(); prepare()
        }
    }
    if (enablingCloud) app.resound.ui.official.CloudAsrEnableSheet(onEnabled = { enablingCloud = false }, onDismiss = { enablingCloud = false })
    val steps = listOf(
        Step("开始聆听", "允许麦克风和通知，有人说话才会录", listening, SettingsPage.Capture),
        Step("选择转写方式",
            when {
                asrDownloading -> "正在准备本机转写"
                LocalModels.bundled -> "已内置本机转写，准备时无需联网，录音留在手机上"
                official -> "本机转写免费、录音不出手机（约 ${if (LocalModels.npuSupported()) 330 else 170} MB，建议连 WiFi）；官方云端转写更准，按点数扣"
                else -> "本机转写免费、录音不出手机（约 ${if (LocalModels.npuSupported()) 330 else 170} MB，建议连 WiFi）；或用豆包云端"
            },
            transcribeReady, SettingsPage.Transcript,
            progress = if (local && (asrDownloading || !transcribeReady)) downloadLine(settings, backend, asrPrefs) else null,
            actions = if (transcribeReady || asrDownloading) null else ({
                SmallAction("一键准备本机转写", filled = true, onClick = prepare)
                // 带官方服务的版本：第二个按钮给官方云端转写，豆包等其他云端收进“其他云端服务”
                if (official) {
                    SmallAction("用官方云端转写", filled = false) { enablingCloud = true }
                    Text("其他云端服务", style = RsType.subhead, color = Rs.colors.textSecondary,
                        modifier = Modifier.align(Alignment.CenterVertically).springClick { ShellNav.openSettings(SettingsPage.Transcript) }.padding(horizontal = 4.dp, vertical = 6.dp))
                } else SmallAction("用豆包云端", filled = false) { ShellNav.openSettings(SettingsPage.Transcript) }
            })),
        // 云端转写自己分人，这一步只对本机转写有意义
        Step("区分说话人",
            when {
                !local -> "用云端转写时由云端区分，不用设置"
                !speakersDownloaded -> "本机转写时分出不同的人，模型约 7 MB"
                else -> "模型已就绪，开关还没打开"
            },
            !local || (speakersDownloaded && speakersOn), SettingsPage.Voiceprint,
            progress = if (local && !speakersDownloaded && speakerWork != null) "说话人模型：" + (asrPrefs.getString("download-Speakers", null) ?: "排队中") else null,
            actions = when {
                !local || speakerWork != null -> null
                !speakersDownloaded -> ({ SmallAction(if (LocalModels.bundled) "准备" else "下载", filled = true) { asrPrefs.edit().putBoolean("speakers-enabled", true).apply(); LocalModels.enqueueSpeakers(context) } })
                !speakersOn -> ({ SmallAction("打开", filled = true) { asrPrefs.edit().putBoolean("speakers-enabled", true).apply() } })
                else -> null
            }),
        Step("设置整理模型", if (app.resound.ui.official.officialCloudAvailable) "用官方服务或自己的大模型密钥，把原话整理成事和待办" else "填一个大模型密钥，把原话整理成事和待办", hasLlmKey, SettingsPage.Model),
        Step("后台不被关掉", "按清单关掉电池优化等，保证全天收音", setupDone, SettingsPage.Capture),
    )
    // 0.2.21：走过开箱向导的用户，前面几项已在向导里做完，这里改成“继续完善”的可选项
    val wizard = remember { prefs.getBoolean("onboarded", false) }
    val backupState = if (AppGraph.isBackupReady) AppGraph.backup.state.collectAsStateWithLifecycle().value else null
    val localBackup = if (AppGraph.isBackupReady) AppGraph.backup.local.collectAsStateWithLifecycle().value else null
    val pushChannels = if (AppGraph.isPushReady) AppGraph.push.channels.collectAsStateWithLifecycle(emptyList()).value else emptyList()
    val footprint = if (AppGraph.isLocationReady) AppGraph.location.settings.enabled.collectAsStateWithLifecycle().value else false
    val shown = if (!wizard) steps else buildList {
        if (!listening) add(steps[0])
        if (!transcribeReady && !asrDownloading) add(steps[1])
        if (!hasLlmKey) add(steps[3])
        if (local) add(steps[2])
        add(steps[4])
        add(Step("设置备份", "坚果云、WebDAV 或 S3，换手机也不丢", backupState?.lastBackupAt != null || localBackup?.lastAt != null, SettingsPage.Backup))
        add(Step("推送到微信等", "每日回顾、待办提醒推到你常用的地方", pushChannels.isNotEmpty(), SettingsPage.Push))
        add(Step("足迹", "记下每天去过哪，事件上显示当时在哪", footprint, SettingsPage.Location))
    }
    val doneCount = shown.count { it.done }
    // 全部完成过一次就永久记住：以后打开 App 不再闪出清单（启动瞬间各项状态还没读到会被当成没完成）
    if (doneCount == shown.size) {
        LaunchedEffect(Unit) { prefs.edit().putBoolean(DISMISSED, true).apply(); dismissed = true }
        return
    }
    // 和上面的标题放在同一格里：清单不显示时不留空，显示时自己留出间距
    Spacer(Modifier.height(topGap))
    RsCard(padding = PaddingValues(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (wizard) "继续完善" else "上手清单", style = RsType.headline, color = c.text)
            Spacer(Modifier.width(8.dp))
            Text("$doneCount / ${shown.size}", style = RsType.caption, color = c.accent)
            Spacer(Modifier.weight(1f))
            Text("不再显示", style = RsType.caption, color = c.textTertiary,
                modifier = Modifier.springClick { prefs.edit().putBoolean(DISMISSED, true).apply(); dismissed = true }.padding(4.dp))
        }
        Spacer(Modifier.height(4.dp))
        // 进度条：完成几步亮几格
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            shown.forEach { step ->
                // 进度条是辅助信息：夜间降到六成白，不和按钮抢
                val color by animateColorAsState(if (step.done) (if (c.isDark) c.accent.fade(0.6f) else c.accent) else c.track, label = "stepBar")
                Box(Modifier.weight(1f).height(4.dp).clip(CircleShape).background(color))
            }
        }
        // 第一个没做的步骤高亮，做完的变淡
        val next = shown.indexOfFirst { !it.done }
        shown.forEachIndexed { i, step ->
            Row(Modifier.fillMaxWidth().springClick { ShellNav.openSettings(step.page) }.padding(vertical = 10.dp),
                verticalAlignment = Alignment.Top) {
                // 圆点和里面的字一起随系统字体放大（最多 1.5 倍），字不会撑出圆点
                CapFontScale(1.5f) {
                    Box(Modifier.padding(top = 1.dp).size(app.resound.ui.theme.scaledDp(24.dp)).clip(CircleShape).background(when {
                        step.done -> c.good.copy(alpha = 0.14f)
                        i == next -> c.accent
                        else -> c.accentSoft
                    }), contentAlignment = Alignment.Center) {
                        Text(if (step.done) "✓" else "${i + 1}", style = RsType.caption.copy(fontWeight = FontWeight.SemiBold),
                            color = when { step.done -> c.good; i == next -> c.onAccent; else -> c.accent })
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(step.title, style = RsType.body.copy(fontWeight = if (i == next) FontWeight.SemiBold else FontWeight.Normal),
                        color = if (step.done) c.textTertiary else c.text)
                    if (!step.done) Text(step.hint, style = RsType.caption, color = c.textSecondary)
                    step.progress?.let { Text(it, style = RsType.caption, color = c.accent) }
                    step.actions?.let { actions ->
                        Spacer(Modifier.height(8.dp))
                        // 屏幕窄或字大时按钮自动换行
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { actions() }
                    }
                }
                if (!step.done) Text("›", style = RsType.headline.copy(fontWeight = FontWeight.Normal), color = c.textTertiary)
            }
        }
    }
}

/** “转写模型：下载 34% · 56/162 MB”；还没开始时显示排队 */
internal fun downloadLine(settings: AndroidTranscribeSettings?, backend: LocalBackend, prefs: android.content.SharedPreferences): String? {
    settings ?: return null
    if (settings.modelReady(backend)) return null
    return "转写模型：" + (prefs.getString("download-${backend.name}", null) ?: "排队中")
}

@Composable
private fun SmallAction(text: String, filled: Boolean, onClick: () -> Unit) {
    val c = Rs.colors
    Text(text, style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = if (filled) c.onAccent else c.accent, maxLines = 1,
        modifier = Modifier.springClick(onClick).clip(CircleShape).background(if (filled) c.accent else c.accentSoft).padding(horizontal = 14.dp, vertical = 6.dp))
}

private const val DISMISSED = "startChecklistDismissed"
private const val AUTO_PREPARED = "localAsrAutoPrepared"

/**
 * 一键准备本机转写：适配过 NPU 的芯片两个都下（NPU 跑不起来时自动退回 CPU），同时下说话人模型并打开分人。
 * 上手清单和开箱向导共用。
 */
internal fun prepareLocalAsr(context: Context, settings: AndroidTranscribeSettings?) {
    settings?.let { s ->
        val chosen = if (LocalModels.npuSupported()) LocalBackend.Npu else LocalBackend.Cpu
        s.setBackend(chosen); s.setSource(TranscribeSource.Local); s.download(chosen)
        if (chosen == LocalBackend.Npu) s.download(LocalBackend.Cpu)
    }
    context.getSharedPreferences("local-asr", Context.MODE_PRIVATE).edit().putBoolean("speakers-enabled", true).apply()
    LocalModels.enqueueSpeakers(context)
}
