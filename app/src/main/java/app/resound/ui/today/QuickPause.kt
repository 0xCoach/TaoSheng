package app.resound.ui.today

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.resound.AppGraph
import app.resound.capture.CaptureController
import app.resound.capture.CaptureState
import app.resound.home.HomeRules
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.ActionButton
import app.resound.ui.verify.ActionKind
import app.resound.ui.verify.RsSheet
import app.resound.ui.verify.formatUpcoming
import app.resound.ui.verify.springClick
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** 面板上直接点的暂停时长（分钟）；其他长短用“自定义”选到几点（卡 343）。以前记住的 15 分钟在通知栏、快捷开关仍有效 */
internal val PAUSE_CHOICES = listOf(30, 60, 120)

/** 记住这次选的暂停时长，下次一点就用它 */
internal fun rememberPauseMinutes(minutes: Int) {
    if (AppGraph.isQuickPrefsReady) AppGraph.quickPrefs.setLastPauseMinutes(minutes)
}

/** 自定义：到哪天几点恢复。[at] 由调用方保存；今天选了过去的时刻会顺延到明天 */
@Composable
internal fun PauseEndPicker(at: LocalDateTime, onChange: (LocalDateTime) -> Unit) {
    val c = Rs.colors
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(5_000); now = System.currentTimeMillis() } }
    val today = LocalDate.now()
    app.resound.ui.transcript.RangeEnd("到", at.toLocalDate(), at.toLocalTime(), today, today.plusDays(PauseEnd.DAYS - 1)) { d, t ->
        onChange(if (t != at.toLocalTime()) PauseEnd.pickTime(d, t, LocalDateTime.now()) else d.atTime(t))
        now = System.currentTimeMillis()
    }
    val summary = PauseEnd.summary(PauseEnd.millis(at, ZoneId.systemDefault()), now)
    Text(summary ?: "恢复时间要晚于现在", style = RsType.caption, color = if (summary != null) c.textSecondary else c.warning)
}

/** 不限时：就是停止。单独一行，不和时长混在一起；不会自己恢复，所以给一次撤销 */
@Composable
internal fun StopListeningRow(capture: CaptureController, onStopped: () -> Unit) {
    Box(Modifier.fillMaxWidth().springClick { stopListening(capture); onStopped() }.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
        Text("停止聆听，直到我手动开启", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = Rs.colors.textSecondary)
    }
}

internal fun stopListening(capture: CaptureController) {
    val before = capture.status.value
    capture.stop()
    HomeSnacks.current = HomeSnack("已停止聆听", "撤销") {
        // 停止前是手动暂停的，撤销回到原来的暂停；其余重新开始聆听（停录时段由录音服务自己判断）
        val until = before.pausedUntil?.takeIf { before.state == CaptureState.Paused && before.quietName == null && it > System.currentTimeMillis() }
        if (until != null) capture.pauseUntil(until) else capture.start()
    }
}

/**
 * 主卡上点了暂停后，底部浮一条提示：“已暂停 30 分钟 · 改时长 · 撤销”，5 秒后自己消失。
 * 一步做完常用的，要调整再说（和闹钟“稍后提醒”、邮件“撤销”同一种做法）。
 */
@Composable
internal fun BoxScope.PauseBar(note: Pair<Int, Long>?, bottomPadding: Dp, capture: CaptureController, onDismiss: () -> Unit) {
    val c = Rs.colors
    var minutes by remember(note) { mutableIntStateOf(note?.first ?: 30) }
    var until by remember(note) { mutableStateOf<Long?>(null) }
    var choosing by remember { mutableStateOf(false) }
    LaunchedEffect(note, choosing) { if (note != null && !choosing) { delay(5_000); onDismiss() } }
    AnimatedVisibility(note != null, Modifier.align(Alignment.BottomCenter).padding(start = 16.dp, end = 16.dp, bottom = bottomPadding + 16.dp),
        enter = slideInVertically { it } + fadeIn(), exit = slideOutVertically { it } + fadeOut()) {
        val shape = RoundedCornerShape(16.dp)
        Row(Modifier.fillMaxWidth()
            .shadow(if (c.isDark) 0.dp else 14.dp, shape, ambientColor = c.shadow, spotColor = Color(0x33000000))
            .clip(shape).background(if (c.isDark) c.elevated else Color(0xFF2B2724))
            .then(if (c.isDark) Modifier.border(0.5.dp, c.hairline, shape) else Modifier)
            .padding(start = 16.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(until?.let { "已暂停 · ${formatUpcoming(it)} 恢复" } ?: "已暂停 ${HomeRules.pauseLabel(minutes)}", style = RsType.subhead.copy(fontWeight = FontWeight.Medium),
                color = Color.White.copy(alpha = 0.92f), modifier = Modifier.weight(1f))
            val action = if (c.isDark) c.accent else Color(0xFFFFA86B)
            Text("改时长", style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold), color = action,
                modifier = Modifier.clip(CircleShape).springClick { choosing = true }.padding(horizontal = 10.dp, vertical = 10.dp))
            Text("撤销", style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold), color = action,
                modifier = Modifier.clip(CircleShape).springClick { capture.resume(); onDismiss() }.padding(horizontal = 10.dp, vertical = 10.dp))
        }
    }
    if (choosing) PauseLengthSheet(capture, minutes.takeIf { until == null }, onPick = { m ->
        capture.pause(m); rememberPauseMinutes(m); minutes = m; until = null; choosing = false
    }, onUntil = { at -> capture.pauseUntil(at); until = at; choosing = false },
        onStopped = { choosing = false; onDismiss() }) { choosing = false }
}

/** 选暂停时长：点一下就按新时长重新计时，并记住它；自定义要选好再确认，不记成默认 */
@Composable
internal fun PauseLengthSheet(capture: CaptureController, current: Int?, onPick: (Int) -> Unit, onUntil: (Long) -> Unit,
                              onStopped: () -> Unit, onDismiss: () -> Unit) {
    var custom by remember { mutableStateOf<LocalDateTime?>(null) }
    RsSheet("暂停多久", "从现在算起，到点自动恢复", onDismiss = onDismiss) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PAUSE_CHOICES.forEach { m -> Choice(HomeRules.pauseLabel(m), custom == null && m == current, Modifier.weight(1f)) { onPick(m) } }
            Choice("自定义", custom != null, Modifier.weight(1f)) { if (custom == null) custom = PauseEnd.initial(LocalDateTime.now()) }
        }
        custom?.let { at ->
            PauseEndPicker(at) { custom = it }
            val until = PauseEnd.millis(at, ZoneId.systemDefault())
            ActionButton("暂停到这个时间", ActionKind.Primary) { if (until > System.currentTimeMillis()) onUntil(until) }
        }
        StopListeningRow(capture, onStopped)
    }
}

/** 首页底部的通用“撤销”提示（如“已记下 10:05 · 撤销”），5 秒后自动消失 */
data class HomeSnack(val text: String, val action: String, val id: Long = System.nanoTime(), val onAction: suspend () -> Unit)

object HomeSnacks {
    var current by mutableStateOf<HomeSnack?>(null)
}

@Composable
internal fun BoxScope.HomeSnackBar(bottomPadding: Dp) {
    val c = Rs.colors
    val snack = HomeSnacks.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    LaunchedEffect(snack?.id) { if (snack != null) { delay(5_000); if (HomeSnacks.current?.id == snack.id) HomeSnacks.current = null } }
    AnimatedVisibility(snack != null, Modifier.align(Alignment.BottomCenter).padding(start = 16.dp, end = 16.dp, bottom = bottomPadding + 16.dp),
        enter = slideInVertically { it } + fadeIn(), exit = slideOutVertically { it } + fadeOut()) {
        val shown = snack ?: return@AnimatedVisibility
        val shape = RoundedCornerShape(16.dp)
        Row(Modifier.fillMaxWidth()
            .shadow(if (c.isDark) 0.dp else 14.dp, shape, ambientColor = c.shadow, spotColor = Color(0x33000000))
            .clip(shape).background(if (c.isDark) c.elevated else Color(0xFF2B2724))
            .then(if (c.isDark) Modifier.border(0.5.dp, c.hairline, shape) else Modifier)
            .padding(start = 16.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(shown.text, style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = Color.White.copy(alpha = 0.92f), modifier = Modifier.weight(1f))
            Text(shown.action, style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold), color = if (c.isDark) c.text else Color(0xFFFFA86B),
                modifier = Modifier.clip(CircleShape).springClick { HomeSnacks.current = null; scope.launch { shown.onAction() } }
                    .padding(horizontal = 10.dp, vertical = 10.dp))
        }
    }
}
