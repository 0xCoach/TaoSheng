package app.resound.ui.today

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.resound.AppGraph
import app.resound.PipelineProgress.Stage
import app.resound.capture.CaptureController
import app.resound.capture.CaptureState
import app.resound.digest.MemoryRepository
import app.resound.home.HomeCapture
import app.resound.home.HomeControls
import app.resound.home.HomeRules
import app.resound.home.NumberPart
import app.resound.transcribe.TranscriptRepository
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.transcript.ProgressRing
import app.resound.ui.transcript.runLabel
import app.resound.ui.verify.BreathingWave
import app.resound.ui.verify.formatClock
import app.resound.ui.verify.springClick
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 夜间整个应用只用黑白灰，品牌橙只留在首页主卡：暖光、圆点、声波、“现在整理”、★ */
private val BrandOrange = Color(0xFFD47A44)

/** 主卡用色：日间是暖橙渐变上的白字；夜间是深灰卡片 + 左上角一束淡淡暖光，橙色只做点缀 */
private class CardInk(
    val text: Color, val soft: Color, val faint: Color,
    val pill: Color, val pillText: Color,
    val primary: Color, val primaryText: Color,
    val wave: Color, val dot: Color, val divider: Color,
    val capsule: Color, val capsuleEdge: Brush,
)

@Composable
private fun cardInk(): CardInk {
    val c = Rs.colors
    return if (c.isDark) CardInk(
        text = c.text, soft = c.textSecondary, faint = c.textTertiary,
        pill = c.elevated, pillText = c.text,
        primary = BrandOrange, primaryText = Color.White,
        wave = BrandOrange, dot = BrandOrange, divider = c.separator,
        capsule = Color.White.copy(alpha = 0.07f), capsuleEdge = Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.26f), Color.White.copy(alpha = 0.08f))),
    ) else CardInk(
        text = Color.White, soft = Color.White.copy(alpha = 0.85f), faint = Color.White.copy(alpha = 0.7f),
        pill = Color.White.copy(alpha = 0.2f), pillText = Color.White,
        primary = Color.White, primaryText = Color(0xFFD2511F),
        wave = Color.White, dot = Color.White, divider = Color.White.copy(alpha = 0.3f),
        capsule = Color.White.copy(alpha = 0.15f), capsuleEdge = Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.65f), Color.White.copy(alpha = 0.22f))),
    )
}

private fun homeCapture(state: CaptureState, inCall: Boolean): HomeCapture = when (state) {
    CaptureState.Listening, CaptureState.Recording -> HomeCapture.Active
    CaptureState.Paused -> HomeCapture.Paused
    CaptureState.MicBusy -> if (inCall) HomeCapture.InCall else HomeCapture.MicTaken
    CaptureState.Stopped -> HomeCapture.Stopped
    CaptureState.NoPermission -> HomeCapture.NoPermission
}

/**
 * 今日概览主卡（11-12 改版）：状态行即控制条：左边状态胶囊点开聆听面板（专题也在里面），右边直接暂停，不加高卡片；
 * 专题进行中整张卡变成专题样式；三个统计数字大、单位小、间距相等；看前几天时换成那天的回顾样式。
 */
@Composable
internal fun OverviewCard(
    capture: CaptureController,
    memory: MemoryRepository,
    transcripts: TranscriptRepository,
    hasKey: Boolean,
    speechMillis: Long?,
    eventCount: Int?,
    pendingCount: Int,
    /** 看的不是今天时传那一天：卡片换成回顾样式 */
    pastDate: LocalDate?,
    onPending: () -> Unit,
    onPaused: (Int) -> Unit,
    /** 今天（或那一天）屏幕用时，分钟；没开屏幕时间或首页不显示时为 null */
    screenMinutes: Int? = null,
    onScreen: () -> Unit = {},
    /** 看的这一天还没整理的原话句数 */
    waitingLines: Int = 0,
) {
    val c = Rs.colors
    val ink = cardInk()
    val shape = RoundedCornerShape(26.dp)
    val background = if (c.isDark) Modifier
        .clip(shape)
        .background(c.card)
        .background(Brush.radialGradient(listOf(BrandOrange.copy(alpha = 0.22f), BrandOrange.copy(alpha = 0.06f), Color.Transparent),
            center = Offset(0f, 0f), radius = 900f))
        .border(0.5.dp, c.hairline, shape)
    else Modifier
        .shadow(14.dp, shape, ambientColor = Color(0xFFE2632A), spotColor = Color(0xFFE2632A))
        .clip(shape)
        // 底色保持偏深，保证白字清楚；质感靠三层：左上角柔光、右下角微暗、顶边一圈细亮边（玻璃反光）
        .background(Brush.linearGradient(listOf(Color(0xFFF59048), Color(0xFFE5672C), Color(0xFFCF4A1E))))
        .background(Brush.radialGradient(listOf(Color.White.copy(alpha = 0.30f), Color.White.copy(alpha = 0.08f), Color.Transparent),
            center = Offset(0f, 0f), radius = 760f))
        .background(Brush.radialGradient(listOf(Color.Transparent, Color(0x1A7A1E00)), center = Offset(260f, 60f), radius = 1400f))
        .border(1.dp, Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.45f), Color.White.copy(alpha = 0.05f))), shape)

    Column(Modifier.fillMaxWidth().then(background).padding(start = 18.dp, end = 18.dp, top = 14.dp, bottom = 12.dp).animateContentSize()) {
        if (pastDate != null) {
            PastDayCard(pastDate, speechMillis, eventCount, ink, screenMinutes, onScreen)
            if (waitingLines > 0) PastDigestRow(memory, hasKey, waitingLines, ink, pastDate)
            return@Column
        }
        LiveCard(capture, memory, transcripts, hasKey, speechMillis, eventCount, pendingCount, ink, onPending, onPaused, screenMinutes, onScreen)
    }
}

@Composable
private fun PastDayCard(date: LocalDate, speechMillis: Long?, eventCount: Int?, ink: CardInk, screenMinutes: Int?, onScreen: () -> Unit) {
    Row(Modifier.heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(date.format(DateTimeFormatter.ofPattern("M月d日 EEEE", Locale.CHINA)) + " · 回顾", style = RsType.headline, color = ink.text)
    }
    Spacer(Modifier.height(6.dp))
    StatRow(speechMillis, screenMinutes, eventCount, ink, onScreen)
    Spacer(Modifier.height(4.dp))
}

private enum class CreditLine { Stopped, CardShown, Ready }

/** 上次整理报“点数不够”之后，现在是还停着、上面已有卡片说明，还是已经能继续了 */
@Composable
private fun creditLine(): CreditLine {
    val alerts = AppGraph.creditAlerts ?: return CreditLine.Stopped
    val gate by alerts.gate.state.collectAsStateWithLifecycle()
    return when {
        gate.digestStop == null || !app.resound.ui.official.usingOfficial() -> CreditLine.Ready
        app.resound.ui.official.usedUpNotice() != null -> CreditLine.CardShown
        else -> CreditLine.Stopped
    }
}

/** 点数停着时也留着：到账没认出来，或者想再试一次，用户自己能点 */
@Composable
private fun RetryDigest(ink: CardInk, onClick: () -> Unit) {
    Text("重试整理", style = RsType.caption.copy(fontWeight = FontWeight.SemiBold), color = ink.pillText, maxLines = 1,
        modifier = Modifier.clip(CircleShape).background(ink.pill).springClick(onClick).padding(horizontal = 12.dp, vertical = 5.dp))
}

/** 前几天还有原话没整理时才出现：说明差多少、卡在哪，并能直接开始，不用先切回今天 */
@Composable
private fun PastDigestRow(memory: MemoryRepository, hasKey: Boolean, waiting: Int, ink: CardInk, date: LocalDate) {
    val scope = rememberCoroutineScope()
    val credits = creditLine()
    val digest by memory.state.collectAsStateWithLifecycle()
    val pipeline by app.resound.PipelineProgress.state.collectAsStateWithLifecycle()
    val busy = digest.running || pipeline.stage != null
    val outOfCredits = digest.lastError == app.resound.digest.OUT_OF_CREDITS
    val stopped = outOfCredits && credits != CreditLine.Ready && !digest.running
    val retry = digest.lastError != null && !digest.running && !outOfCredits
    Spacer(Modifier.height(6.dp))
    Box(Modifier.fillMaxWidth().height(0.5.dp).background(ink.divider))
    Spacer(Modifier.height(8.dp))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("还有 $waiting 句原话没整理" + (if (stopped) " · 点数用完了" else digest.lastError?.takeIf { retry && hasKey }?.let { " · " + it.replace("\n", "。") } ?: ""),
            style = RsType.caption, color = ink.soft, maxLines = 4, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        if (stopped && hasKey) {
            RetryDigest(ink) { scope.launch { app.resound.ui.official.digestByHand(memory, date) } }
            Spacer(Modifier.width(6.dp))
        }
        Text(when { !hasKey -> "设置模型"; stopped -> "继续使用"; retry -> "重试整理"; busy -> "整理中…"; else -> "现在整理" },
            style = RsType.caption.copy(fontWeight = FontWeight.SemiBold), color = ink.primaryText, maxLines = 1,
            modifier = Modifier.clip(CircleShape).background(ink.primary).springClick {
                if (!hasKey) app.resound.ui.ShellNav.openSettings(app.resound.ui.settings.SettingsPage.Model)
                else if (stopped) app.resound.ui.official.CreditsNav.open()
                // 点数到账时选过“从今天开始”的，到这一天里点了就照常整理
                else if (!busy || retry) scope.launch { app.resound.ui.official.digestByHand(memory, date) }
            }.padding(horizontal = 12.dp, vertical = 5.dp))
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.LiveCard(
    capture: CaptureController, memory: MemoryRepository, transcripts: TranscriptRepository, hasKey: Boolean,
    speechMillis: Long?, eventCount: Int?, pendingCount: Int, ink: CardInk, onPending: () -> Unit, onPaused: (Int) -> Unit,
    screenMinutes: Int?, onScreen: () -> Unit,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val status by capture.status.collectAsStateWithLifecycle()
    val micLevel by capture.level.collectAsStateWithLifecycle(0f)
    val digest by memory.state.collectAsStateWithLifecycle()
    val queue by transcripts.queue.collectAsStateWithLifecycle()
    val digestProgress by (if (AppGraph.isDigestProgressReady) AppGraph.digestProgress
        else remember { kotlinx.coroutines.flow.MutableStateFlow(app.resound.digest.DigestProgress()) }).collectAsStateWithLifecycle()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(digest.running) { while (true) { now = System.currentTimeMillis(); delay(if (digest.running) 1_000 else 20_000) } }
    // 进入时记住专题仓库，重组时不再重读全局，避免中途换仓库时同一张卡前后读到不同的专题
    val topics = remember { if (AppGraph.isTopicsReady) AppGraph.topics else null }
    val topic = topics?.current?.collectAsStateWithLifecycle()?.value
    val active = status.state == CaptureState.Listening || status.state == CaptureState.Recording
    val recording = status.state == CaptureState.Recording
    val inCall = status.busyDetail == app.resound.audio.MicYield.IN_CALL
    val controls = HomeRules.controls(homeCapture(status.state, inCall), topic != null)
    val lastPause = if (AppGraph.isQuickPrefsReady) AppGraph.quickPrefs.lastPauseMinutes.collectAsStateWithLifecycle().value else 30

    var listenOpen by remember { mutableStateOf(false) }
    val forgetRequested by app.resound.ui.ShellNav.forgetRecent.collectAsStateWithLifecycle()
    if (listenOpen || forgetRequested) ListenSheet(capture, startOnForget = forgetRequested) {
        listenOpen = false; app.resound.ui.ShellNav.forgetRecent.value = false
    }

    // ---------- 状态行：左边状态，右边按钮；声波淡淡铺在两者之间 ----------
    val stateText = when {
        topic != null -> app.resound.ui.topic.topicHomeTitle(topic, now)
        else -> when (status.state) {
            CaptureState.Recording -> "正在录音"
            CaptureState.Listening -> "正在聆听"
            CaptureState.Paused -> (status.quietName?.let { "${it}中" } ?: "已暂停") +
                (app.resound.ui.verify.resumeAt(status.pausedUntil)?.let { " · ${app.resound.ui.verify.formatUpcoming(it)} 恢复" } ?: "")
            CaptureState.MicBusy -> when {
                inCall -> "通话中，暂停收音"
                // 卡 193：用蓝牙麦时在放视频音乐，蓝牙麦先让出（设置为“让出期间暂停录音”时才会到这里）
                status.busyDetail == app.resound.audio.MicYield.PLAYBACK -> "放视频音乐中，蓝牙麦已让出"
                else -> "麦克风被别的应用占用"
            }
            CaptureState.Stopped -> "没在聆听"
            CaptureState.NoPermission -> "缺少权限"
        }
    }
    val waveAlpha = if (Rs.colors.isDark) 0.6f else 0.75f
    // 屏幕窄或系统字体调大时先舍弃声波（装饰），把空间全给状态文字，避免“正在聆听”被挤成“正在…”
    val roomy = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 360 &&
        androidx.compose.ui.platform.LocalDensity.current.fontScale <= 1.15f
    Row(Modifier.fillMaxWidth().heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically) {
          // 胶囊按文字取宽，声波填满余下的空档，右边按钮始终贴边；专题进行中按钮多，不放声波
          Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.heightIn(min = 44.dp).springClick {
                if (topic != null) app.resound.ui.topic.TopicUi.openTopic = topic.id else listenOpen = true
            }, verticalAlignment = Alignment.CenterVertically) {
              Row(Modifier.heightIn(min = 34.dp).clip(CircleShape).background(ink.capsule).border(0.8.dp, ink.capsuleEdge, CircleShape)
                  .padding(start = if (roomy) 12.dp else 10.dp, end = if (roomy) 11.dp else 9.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (topic == null || roomy) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(if (active || topic != null) ink.dot else ink.dot.copy(alpha = 0.45f)))
                    Spacer(Modifier.width(8.dp))
                }
                Text(if (topic != null && !roomy) stateText.replace("专题 · ", " · ") else stateText, style = RsType.headline, color = ink.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                    autoSize = TextAutoSize.StepBased(minFontSize = 12.sp, maxFontSize = RsType.headline.fontSize))
                Spacer(Modifier.width(if (roomy) 7.dp else 4.dp))
                // 平时向下：在这里展开选项；专题进行中向右：进入那场专题
                Chevron(down = topic == null, color = ink.soft)
              }
            }
            // 声波只在胶囊和按钮之间的空档里，两头淡出；空档不够时自动变窄
            if (roomy && topic == null && controls != HomeControls.None) BreathingWave(micLevel, active, recording,
                Modifier.weight(1f).padding(horizontal = 8.dp).height(22.dp)
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen; alpha = waveAlpha }
                    .drawWithContent {
                        drawContent()
                        drawRect(Brush.horizontalGradient(0f to Color.Transparent, 0.2f to Color.Black, 0.8f to Color.Black, 1f to Color.Transparent),
                            blendMode = BlendMode.DstIn)
                    }, tint = ink.wave)
          }
          Spacer(Modifier.width(4.dp))
            fun buzz() = haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            var lastMark by remember(topic?.id) { mutableStateOf<Long?>(null) }
            var savingMark by remember(topic?.id) { mutableStateOf(false) }
            fun saveMark(write: suspend () -> HomeSnack?) {
                if (savingMark) return
                savingMark = true
                lastMark = null
                scope.launch {
                    try {
                        val snack = write()
                        buzz()
                        if (snack != null) {
                            HomeSnacks.current = snack
                            lastMark = snack.id
                        } else {
                            Toast.makeText(context, "已标记这个时刻", Toast.LENGTH_SHORT).show()
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        Toast.makeText(context, "标记失败，请重试", Toast.LENGTH_SHORT).show()
                    } finally {
                        savingMark = false
                    }
                }
            }
            when (controls) {
                HomeControls.Pause, HomeControls.Resume -> {
                    if (controls == HomeControls.Pause && active && AppGraph.isMarksReady) {
                        MarkKey(ink, lastMark) {
                            saveMark {
                                val mark = AppGraph.marks.recording()
                                HomeSnack(app.resound.marks.MarkFeedback.text(mark.at), "撤销") {
                                    runCatching { AppGraph.marks.undo(mark.id) }
                                }
                            }
                        }
                    }
                    if (controls == HomeControls.Pause) RoundKey(ink, filled = false, glyph = Glyph.Pause, label = "暂停") {
                        buzz(); capture.pause(lastPause); onPaused(lastPause)
                    } else RoundKey(ink, filled = true, glyph = Glyph.Play, label = "现在恢复") { buzz(); capture.resume() }
                }
                HomeControls.StartListening -> CardPill("开始聆听", ink, filled = true) { buzz(); capture.start() }
                HomeControls.GrantPermission -> CardPill("去开启", ink, filled = true) {
                    app.resound.ui.ShellNav.openSettings(app.resound.ui.settings.SettingsPage.Capture)
                }
                HomeControls.TopicRunning -> {
                    val t = topic!!
                    val paused = t.status == app.resound.topic.TopicStatus.Paused
                    var confirmEnd by remember(t.id) { mutableStateOf(false) }
                    LaunchedEffect(confirmEnd) { if (confirmEnd) { delay(4000); confirmEnd = false } }
                    MarkKey(ink, lastMark, badge = t.marks.size) {
                        saveMark {
                            val got = app.resound.ui.topic.TopicMarks.markAndGet() ?: return@saveMark null
                            HomeSnack("已标记 ${formatClock(got.third)}", "撤销") {
                                runCatching { app.resound.ui.topic.TopicMarks.unmark(got.first, got.second) }
                            }
                        }
                    }
                    RoundKey(ink, filled = false, glyph = if (paused) Glyph.Play else Glyph.Pause, label = if (paused) "继续专题" else "暂停专题") {
                        buzz(); scope.launch { runCatching { if (paused) AppGraph.topics.resume() else AppGraph.topics.pause() } }
                    }
                    Spacer(Modifier.width(8.dp))
                    CardPill(if (confirmEnd) "确定结束？" else "结束", ink, danger = confirmEnd) {
                        if (!confirmEnd) { confirmEnd = true; return@CardPill }
                        buzz(); scope.launch {
                            runCatching { AppGraph.topics.end() }.onSuccess { Toast.makeText(context, "专题已结束，转写好后自动出纪要", Toast.LENGTH_SHORT).show() }
                        }
                    }
                }
                HomeControls.None -> {}
            }
    }
    // 专题副行 / 麦克风被谁占
    val subLine = when {
        status.state == CaptureState.MicBusy && !inCall && status.busyDetail != app.resound.audio.MicYield.PLAYBACK -> status.busyDetail
        else -> null
    }
    subLine?.let { Text(it, style = RsType.caption, color = ink.soft, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 16.dp, top = 1.dp)) }
    // 旧版开启的课堂模式（升级前开的）仍提醒一句，点开聆听面板
    if (AppGraph.isAsrSpeedReady) {
        val classMode by AppGraph.asrSpeed.classMode.collectAsStateWithLifecycle()
        if (classMode.enabled) Row(Modifier.padding(top = 6.dp).clip(CircleShape).background(ink.pill)
            .springClick { listenOpen = true }.padding(horizontal = 10.dp, vertical = 3.dp)) {
            Text(app.resound.ui.transcript.classModeLine(classMode, now) + " ›", style = RsType.caption, color = ink.pillText, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }

    // ---------- 统计：人声 · 屏幕 · 事件；待确认在下面单独一栏，卡片不加高 ----------
    Spacer(Modifier.height(10.dp))
    StatRow(speechMillis, screenMinutes, eventCount, ink, onScreen)

    // ---------- 整理行：状态文字 + 现在整理 + 模型 ----------
    Spacer(Modifier.height(10.dp))
    Box(Modifier.fillMaxWidth().height(0.5.dp).background(ink.divider))
    Spacer(Modifier.height(8.dp))
    val timing = if (AppGraph.isDigestTimingReady) AppGraph.digestTiming else null
    val timedMode = timing?.mode?.collectAsStateWithLifecycle()?.value == app.resound.digest.DigestMode.TimePoints
    val nextAt = timing?.nextDigestAt?.collectAsStateWithLifecycle()?.value
    val nextDigest = if (!timedMode) null else nextAt?.let { at ->
        val day = java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
        "下次整理 " + (if (day != LocalDate.now()) "明天 " else "") + formatClock(at)
    } ?: "未设整理时间点"
    val pipeline by app.resound.PipelineProgress.state.collectAsStateWithLifecycle()
    val stage = pipeline.stage
    val busy = digest.running || queue.running || stage != null
    val toTranscribe = queue.pending + queue.failed
    // 第一行是结论，放状态文字里；第二行是服务给的具体原因，另起一行显示全
    val credits = creditLine()
    val outOfCredits = digest.lastError == app.resound.digest.OUT_OF_CREDITS
    // 点数用完：换成说明和入口；已经到账的旧错误不再显示
    val creditStopped = outOfCredits && credits != CreditLine.Ready && !digest.running
    val err = digest.lastError?.substringBefore('\n')?.takeUnless { outOfCredits }
    val why = digest.lastError?.substringAfter('\n', "").orEmpty()
    val quotaOrAuth = !digest.running && (err == app.resound.digest.LlmError.Quota.human || err == app.resound.digest.LlmError.Auth.human)
    val provider = if (AppGraph.isLlmProvidersReady) AppGraph.llmProviders.let { p ->
        val saved by p.saved.collectAsStateWithLifecycle(); val id by p.activeId.collectAsStateWithLifecycle(); saved.firstOrNull { it.id == id }
    } else null
    val model = HomeRules.modelButton(provider?.name, hasKey, quotaOrAuth)
    // #56：待转写又转不了（未配置、鉴权失败等）时，这行字可点，直接去“语音转写”测试，不让人误找整理模型
    val transcribeStuck = stage == null && !queue.running && !digest.running && toTranscribe > 0 && queue.lastError != null
    // 系统字体调大（1.3 倍起）时，状态文字单独一行，按钮放到下一行并可换行，不再挤在一行里
    val stacked = androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.3f
    val statusText: @Composable (Modifier) -> Unit = { statusModifier ->
            Column(statusModifier.then(if (transcribeStuck) Modifier.springClick {
                app.resound.ui.ShellNav.openSettings(app.resound.ui.settings.SettingsPage.Transcript) } else Modifier)) {
            Text(
                when {
                    transcribeStuck -> "$toTranscribe 段待转写 · ${queue.lastError} · 去语音转写测试 ›"
                    stage != null -> stageLine(pipeline, queue.runDone, queue.runTotal)
                    digest.running -> "按已保存的原话计数"
                    queue.running -> "正在转写录音…"
                    creditStopped -> "点数用完，整理已停"
                    toTranscribe > 0 -> "$toTranscribe 段录音待转写" + (queue.lastError?.let { " · $it" } ?: "")
                    else -> digestLine(digest.running, digest.pendingLines, digest.lastRunAt, err, hasKey, now, nextDigest)
                },
                style = RsType.caption, color = ink.soft, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            }
    }
    val actions: @Composable () -> Unit = {
            if (creditStopped) {
                if (!stacked) Spacer(Modifier.width(8.dp))
                RetryDigest(ink) {
                    if (busy) Toast.makeText(context, "正在后台处理，请稍等", Toast.LENGTH_SHORT).show()
                    else scope.launch { app.resound.ui.official.digestByHand(memory) }
                }
                // 上面已经有“用完了”的卡片时，“继续使用”不重复放
                if (credits != CreditLine.CardShown) {
                    if (!stacked) Spacer(Modifier.width(6.dp))
                    Text("继续使用", style = RsType.caption.copy(fontWeight = FontWeight.SemiBold), color = ink.primaryText, maxLines = 1,
                        modifier = Modifier.clip(CircleShape).background(ink.primary).springClick { app.resound.ui.official.CreditsNav.open() }
                            .padding(horizontal = 12.dp, vertical = 5.dp))
                }
            } else {
            if (hasKey) {
                // 整理出错或暂停时，转写等后台处理中也能重试整理；正常处理中仍显示进度。
                val retry = err != null && !digest.running
                // 整理出错（不是额度或密钥这类自己能处理的）时，旁边给个“反馈”，错误编号若有一并带上
                if (retry && !quotaOrAuth && AppGraph.feedback != null) {
                    if (!stacked) Spacer(Modifier.width(6.dp))
                    Text("反馈", style = RsType.caption.copy(fontWeight = FontWeight.SemiBold), color = ink.soft, maxLines = 1,
                        modifier = Modifier.clip(CircleShape).springClick {
                            app.resound.ui.settings.FeedbackNav.open("digest", Regex("E-[0-9A-Z]{8}|L-[0-9A-HJKMNP-TV-Z]{6}").find(err.orEmpty())?.value)
                        }.padding(horizontal = 6.dp, vertical = 5.dp))
                }
                if (!stacked) Spacer(Modifier.width(8.dp))
                Row(
                    Modifier.clip(CircleShape).background(ink.primary).springClick {
                        if (busy && !retry) Toast.makeText(context, "正在后台处理，请稍等", Toast.LENGTH_SHORT).show()
                        else scope.launch { app.resound.ui.official.digestByHand(memory) }
                    }.padding(horizontal = 12.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (busy) {
                        val (done, total) = when {
                            stage == Stage.Digest || (stage == null && digest.running) -> digestProgress.done to digestProgress.total
                            stage == Stage.Transcribe && pipeline.total == 0 -> queue.runDone to queue.runTotal
                            stage == Stage.Queued || stage == Stage.Skills -> 0 to 0
                            stage != null -> pipeline.done to pipeline.total
                            else -> queue.runDone to queue.runTotal
                        }
                        ProgressRing(done, total, ink.primaryText, Modifier.size(app.resound.ui.theme.scaledDp(12.dp)))
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        when {
                            retry -> "重试整理"
                            stage == Stage.Queued -> "排队中"
                            stage == Stage.Transcribe -> runLabel(if (pipeline.total > 0) pipeline.done else queue.runDone,
                                if (pipeline.total > 0) pipeline.total else queue.runTotal, "转写")
                            stage == Stage.Voiceprint -> runLabel(pipeline.done, pipeline.total, "认人")
                            stage == Stage.Skills -> "生成卡片"
                            stage == Stage.Digest -> digestProgress.label
                            queue.running -> runLabel(queue.runDone, queue.runTotal)
                            busy -> digestProgress.label
                            else -> "现在整理"
                        },
                        style = RsType.caption.copy(fontWeight = FontWeight.SemiBold), color = ink.primaryText,
                    )
                }
            }
            if (!stacked) Spacer(Modifier.width(6.dp))
            // 模型按钮：直接写当前服务商名，点了去整理模型页；没设模型时强调
            Box {
                Text(model.label + " ›", style = RsType.caption.copy(fontWeight = FontWeight.Medium),
                    color = if (model.emphasize) ink.primaryText else ink.pillText, maxLines = 1,
                    modifier = Modifier.clip(CircleShape).background(if (model.emphasize) ink.primary else ink.pill)
                        .springClick { app.resound.ui.ShellNav.openSettings(app.resound.ui.settings.SettingsPage.Model) }
                        .padding(horizontal = 12.dp, vertical = 5.dp))
                if (model.alertDot) Box(Modifier.align(Alignment.TopEnd).offset(x = 1.dp, y = (-1).dp).size(8.dp).clip(CircleShape)
                    .background(Rs.colors.critical).border(1.5.dp, if (Rs.colors.isDark) Rs.colors.card else Color(0xFFE2632A), CircleShape))
            }
            }
    }
    if (stacked) {
        Column {
            statusText(Modifier.fillMaxWidth())
            Spacer(Modifier.height(6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = Alignment.CenterVertically) { actions() }
        }
    } else Row(verticalAlignment = Alignment.CenterVertically) {
        statusText(Modifier.weight(1f))
        actions()
    }
    if (hasKey && why.isNotEmpty() && !digest.running && stage == null) {
        Spacer(Modifier.height(6.dp))
        // 有待转写时，状态文字在说转写，结论也放到这里
        Text(if (queue.running || toTranscribe > 0) "$err。$why" else why, style = RsType.caption, color = ink.soft, maxLines = 4, overflow = TextOverflow.Ellipsis)
    }
    // 整理因余额不足 / 密钥无效失败时，直接给出处理入口（DeepSeek 直达充值页，其他去模型设置）
    if (quotaOrAuth) {
        val quota = err == app.resound.digest.LlmError.Quota.human
        val deepseek = provider?.templateId == "deepseek"
        Spacer(Modifier.height(8.dp))
        Text(if (quota) (if (deepseek) "去 DeepSeek 充值 ›" else "去模型设置看看 ›") else "检查整理模型的密钥 ›",
            style = RsType.caption.copy(fontWeight = FontWeight.SemiBold), color = ink.pillText,
            modifier = Modifier.clip(CircleShape).background(ink.pill).springClick {
                if (quota && deepseek) runCatching { context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse("https://platform.deepseek.com/top_up")).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
                else app.resound.ui.ShellNav.openSettings(app.resound.ui.settings.SettingsPage.Model)
            }.padding(horizontal = 12.dp, vertical = 5.dp))
    }
    if (digest.running) {
        Spacer(Modifier.height(6.dp))
        DigestElapsedText(digestProgress, ink.soft)
    } else if (stage != null) {
        Spacer(Modifier.height(6.dp))
        StageElapsedText(pipeline, ink.soft)
    } else if (digestProgress.completion != null) {
        Spacer(Modifier.height(6.dp))
        Text(digestProgress.completion!!, style = RsType.caption.copy(fontFeatureSettings = "tnum"), color = ink.soft)
    }
}

/** 一个统计：数字 26 号中粗、等宽数字，单位小一号淡一级；数字变化时向上滚动 */
/** 人声 · 屏幕 · 事件。三项时首项靠左、末项靠右、中间居中；没开屏幕时间时两项。 */
@Composable
private fun StatRow(speechMillis: Long?, screenMinutes: Int?, eventCount: Int?, ink: CardInk, onScreen: () -> Unit) {
    val speech = speechMillis?.let { HomeRules.speechParts(it) } ?: listOf(NumberPart("—", false))
    val events = eventCount?.let { listOf(NumberPart("$it", false), NumberPart("件", true)) } ?: listOf(NumberPart("—", false))
    if (screenMinutes == null) {
        Row(Modifier.fillMaxWidth()) {
            Stat(speech, "人声", ink)
            Spacer(Modifier.width(36.dp))
            Stat(events, "事件", ink)
        }
        return
    }
    val screen = if (screenMinutes < 60) listOf(NumberPart("$screenMinutes", false), NumberPart("分", true))
        else listOf(NumberPart("${screenMinutes / 60}", false), NumberPart("小时", true), NumberPart("${screenMinutes % 60}", false), NumberPart("分", true))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Stat(speech, "人声", ink)
        Stat(screen, "屏幕", ink, onClick = onScreen)
        Stat(events, "事件", ink)
    }
}

@Composable
private fun Stat(parts: List<NumberPart>, label: String, ink: CardInk, dim: Boolean = false, onClick: (() -> Unit)? = null) {
    val alpha = if (dim) 0.5f else 1f
    Column(Modifier.then(if (onClick != null) Modifier.springClick(onClick) else Modifier).graphicsLayer { this.alpha = alpha }) {
        AnimatedContent(parts, transitionSpec = {
            (slideInVertically(tween(260)) { it / 2 } + fadeIn(tween(260))) togetherWith
                (slideOutVertically(tween(200)) { -it / 2 } + fadeOut(tween(200))) using SizeTransform(clip = false)
        }, label = "stat") { p ->
            Text(buildAnnotatedString {
                // 单位前留一点空，单位后（若还有数字）再留一点空：“2 小时 13 分”
                p.forEachIndexed { i, part ->
                    if (part.isUnit) withStyle(SpanStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium, color = ink.soft)) {
                        append("\u2009" + part.text + if (i < p.lastIndex) "\u2009" else "")
                    } else append(part.text)
                }
            },
                style = RsType.number.copy(fontSize = 26.sp, lineHeight = 30.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
                color = ink.text, maxLines = 1)
        }
        Text(label + if (onClick != null) " ›" else "", style = RsType.caption, color = ink.soft, maxLines = 1)
    }
}

@Composable
private fun Chevron(down: Boolean, color: Color) {
    androidx.compose.foundation.Canvas(Modifier.size(10.dp)) {
        val w = size.width; val h = size.height
        val path = androidx.compose.ui.graphics.Path().apply {
            if (down) { moveTo(w * 0.08f, h * 0.32f); lineTo(w * 0.5f, h * 0.74f); lineTo(w * 0.92f, h * 0.32f) }
            else { moveTo(w * 0.32f, h * 0.08f); lineTo(w * 0.74f, h * 0.5f); lineTo(w * 0.32f, h * 0.92f) }
        }
        drawPath(path, color, style = androidx.compose.ui.graphics.drawscope.Stroke(1.8.dp.toPx(),
            cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
    }
}

/** 只有保存成功才短暂填充。撤销或再次标记会中断上一次反馈，星星始终是新增入口。 */
@Composable
private fun MarkKey(ink: CardInk, lastMark: Long?, badge: Int = 0, onClick: () -> Unit) {
    val star = remember {
        PathParser().parsePathString(
            "M11.07 3.35Q12 1.45 12.93 3.35L15.25 8.1L20.5 8.88Q22.47 9.17 21.04 10.56" +
                "L17.24 14.25L18.13 19.44Q18.48 21.49 16.67 20.54L12 18.08L7.33 20.54" +
                "Q5.52 21.49 5.87 19.44L6.76 14.25L2.96 10.56Q1.53 9.17 3.5 8.88L8.75 8.1Z"
        ).toPath()
    }
    val outline = remember { Stroke(1.95f, join = StrokeJoin.Round) }
    val fill = remember { Animatable(0f) }
    val confirmation = lastMark?.takeIf { it == HomeSnacks.current?.id }
    LaunchedEffect(confirmation) {
        fill.snapTo(0f)
        if (confirmation != null) {
            fill.animateTo(1f, tween(90))
            delay(800)
            fill.animateTo(0f, tween(160))
        }
    }
    Box(Modifier.size(48.dp, 44.dp).springClick(onClick).semanticsLabel("标记"), contentAlignment = Alignment.Center) {
        Box(Modifier.size(34.dp).clip(CircleShape).background(ink.pill), contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(17.5.dp)) {
                scale(size.width / 24f, size.height / 24f, pivot = Offset.Zero) {
                    if (fill.value > 0f) drawPath(star, ink.pillText, alpha = fill.value)
                    drawPath(star, ink.pillText, style = outline)
                }
            }
        }
        // 记下了几处：右上角小数字，不另占一行
        if (badge > 0) Text(if (badge > 9) "9+" else "$badge", style = RsType.caption.copy(fontSize = 10.sp, lineHeight = 12.sp, fontWeight = FontWeight.SemiBold),
            color = Color.White, modifier = Modifier.align(Alignment.TopEnd).padding(top = 3.dp, end = 3.dp)
                .clip(CircleShape).background(if (Rs.colors.isDark) BrandOrange else Rs.colors.accent).padding(horizontal = 4.dp, vertical = 1.dp))
    }
}

private enum class Glyph { Pause, Play }

@Composable
private fun RoundKey(ink: CardInk, filled: Boolean, glyph: Glyph, label: String, onClick: () -> Unit) {
    val bg = if (filled) ink.primary else ink.pill
    val fg = if (filled) ink.primaryText else ink.pillText
    Box(Modifier.size(44.dp).springClick(onClick).semanticsLabel(label), contentAlignment = Alignment.Center) {
        Box(Modifier.size(34.dp).clip(CircleShape).background(bg), contentAlignment = Alignment.Center) {
            androidx.compose.foundation.Canvas(Modifier.size(12.dp)) {
                val w = size.width; val h = size.height
                when (glyph) {
                    Glyph.Pause -> {
                        drawRoundRect(fg, Offset(w * 0.12f, 0f), androidx.compose.ui.geometry.Size(w * 0.26f, h), androidx.compose.ui.geometry.CornerRadius(w * 0.08f))
                        drawRoundRect(fg, Offset(w * 0.62f, 0f), androidx.compose.ui.geometry.Size(w * 0.26f, h), androidx.compose.ui.geometry.CornerRadius(w * 0.08f))
                    }
                    Glyph.Play -> drawPath(androidx.compose.ui.graphics.Path().apply {
                        moveTo(w * 0.2f, 0f); lineTo(w, h / 2); lineTo(w * 0.2f, h); close()
                    }, fg)
                }
            }
        }
    }
}

@Composable
private fun CardPill(text: String, ink: CardInk, filled: Boolean = false, danger: Boolean = false, onClick: () -> Unit) {
    val c = Rs.colors
    val bg by animateColorAsState(when { danger -> c.critical; filled -> ink.primary; else -> ink.pill }, label = "cardPill")
    Box(Modifier.heightIn(min = 44.dp).springClick(onClick), contentAlignment = Alignment.Center) {
        Text(text, style = RsType.subhead.copy(fontWeight = FontWeight.Medium),
            color = when { danger -> Color.White; filled -> ink.primaryText; else -> ink.pillText }, maxLines = 1,
            modifier = Modifier.clip(CircleShape).background(bg).padding(horizontal = 12.dp, vertical = 7.dp))
    }
}

private fun Modifier.semanticsLabel(label: String): Modifier = semantics { contentDescription = label }
