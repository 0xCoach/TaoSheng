package app.resound.ui.today

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.resound.AppGraph
import app.resound.capture.CaptureController
import app.resound.capture.CaptureState
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.ActionButton
import app.resound.ui.verify.ActionKind
import app.resound.ui.verify.RsSheet
import app.resound.ui.verify.resumeAt
import app.resound.ui.verify.formatClock
import app.resound.ui.verify.springClick
import kotlinx.coroutines.launch

private val FORGET_MINUTES = listOf(10, 30, 60)

/** 点主卡上的“正在聆听”：暂停（选时长）/ 恢复 / 开始；删除最近一段（点两次才删） */
@Composable
fun ListenSheet(capture: CaptureController, startOnForget: Boolean = false, onDismiss: () -> Unit) {
    val c = Rs.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by capture.status.collectAsStateWithLifecycle()
    var pauseFor by remember { mutableIntStateOf((if (AppGraph.isQuickPrefsReady) AppGraph.quickPrefs.lastPauseMinutes.value else 30).takeIf { it in PAUSE_CHOICES } ?: 30) }
    var pauseEnd by remember { mutableStateOf<java.time.LocalDateTime?>(null) }
    val listening = status.state == CaptureState.Listening || status.state == CaptureState.Recording

    RsSheet(
        when (status.state) {
            CaptureState.Paused -> status.quietName?.let { "${it}中" } ?: "已暂停"
            CaptureState.Stopped, CaptureState.NoPermission -> "没在聆听"
            else -> "正在聆听"
        },
        when {
            status.state == CaptureState.Paused -> resumeAt(status.pausedUntil)?.let { "到 ${app.resound.ui.verify.formatUpcoming(it)} 自动恢复" }
            listening -> "只在有人说话时录音"
            else -> null
        },
        onDismiss = onDismiss,
    ) {
        when {
            listening -> {
                Label("暂停多久")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PAUSE_CHOICES.forEach { m -> Choice(if (m < 60) "$m 分钟" else "${m / 60} 小时", pauseEnd == null && m == pauseFor, Modifier.weight(1f)) { pauseFor = m; pauseEnd = null } }
                    Choice("自定义", pauseEnd != null, Modifier.weight(1f)) { if (pauseEnd == null) pauseEnd = PauseEnd.initial(java.time.LocalDateTime.now()) }
                }
                pauseEnd?.let { at -> PauseEndPicker(at) { pauseEnd = it } }
                ActionButton("暂停", ActionKind.Primary) {
                    val at = pauseEnd?.let { PauseEnd.millis(it, java.time.ZoneId.systemDefault()) }
                    if (at == null) { capture.pause(pauseFor); rememberPauseMinutes(pauseFor); onDismiss() }
                    else if (at > System.currentTimeMillis()) { capture.pauseUntil(at); onDismiss() }
                }
                StopListeningRow(capture, onDismiss)
            }
            status.state == CaptureState.Paused -> {
                ActionButton("现在恢复", ActionKind.Primary) { capture.resume(); onDismiss() }
                StopListeningRow(capture, onDismiss)
            }
            else -> ActionButton("开始聆听", ActionKind.Primary) { capture.start(); onDismiss() }
        }

        // 专题录音（取代原来的课堂模式：选“培训”就不区分说话人）
        if (AppGraph.isTopicsReady) {
            Spacer(Modifier.height(10.dp))
            Box(Modifier.fillMaxWidth().padding(vertical = 2.dp).height(0.5.dp).background(c.separator))
            app.resound.ui.topic.TopicSection(onDismiss, if (AppGraph.isQuickPrefsReady) AppGraph.quickPrefs.lastTopicKind.value else app.resound.topic.TopicKind.Meeting)
        }

        if (AppGraph.isPrivacyReady) {
            Spacer(Modifier.height(10.dp))
            Box(Modifier.fillMaxWidth().padding(vertical = 2.dp).height(0.5.dp).background(c.separator))
            Label("不想留的话：删掉哪段时间")
            ForgetSection(startOnForget, onDone = onDismiss)
        }
    }
}

/** 删录音、原话和相关内容（点两次才删）；首页面板和存储空间页共用。[startOnRange]：一打开就选“自定义”时间段 */
@Composable
internal fun ForgetSection(startOnForget: Boolean = false, startOnRange: Boolean = false, onDone: () -> Unit) {
    val c = Rs.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var forgetFor by remember { mutableIntStateOf(10) }
    var confirm by remember { mutableStateOf(startOnForget) }
    var busy by remember { mutableStateOf(false) }
    val today = java.time.LocalDate.now()
    var rangeOn by remember { mutableStateOf(startOnRange) }
    var allOn by remember { mutableStateOf(false) }
    var range by remember { mutableStateOf(app.resound.recordings.RecordingRange(today, today, java.time.LocalTime.of(0, 0), java.time.LocalTime.now().withSecond(0).withNano(0))) }
    val rangeValid = range.startMillis() <= range.endMillis()
    val preview by androidx.compose.runtime.produceState<app.resound.privacy.ForgetPreview?>(null, rangeOn, range) {
        value = null
        if (rangeOn && rangeValid && AppGraph.isPrivacyReady) value = runCatching { AppGraph.privacy.previewRange(range.startMillis(), range.endMillis()) }.getOrNull()
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FORGET_MINUTES.forEach { m -> Choice(if (m < 60) "$m 分钟" else "${m / 60} 小时", !rangeOn && !allOn && m == forgetFor, Modifier.weight(1f)) { forgetFor = m; rangeOn = false; allOn = false; confirm = false } }
        Choice("自定义", rangeOn, Modifier.weight(1f)) { rangeOn = true; allOn = false; confirm = false }
        if (AppGraph.privacy is app.resound.privacy.RoomPrivacyActions)
            Choice("全部", allOn, Modifier.weight(1f)) { allOn = true; rangeOn = false; confirm = false }
    }
    if (rangeOn) {
        app.resound.ui.transcript.RangeEnd("从", range.from, range.fromTime, today.minusYears(1), today) { d, t -> range = range.copy(from = d, fromTime = t); confirm = false }
        app.resound.ui.transcript.RangeEnd("到", range.to, range.toTime, today.minusYears(1), today) { d, t -> range = range.copy(to = d, toTime = t); confirm = false }
        Text(when {
            !rangeValid -> "开始时间不能晚于结束时间"
            preview == null -> "正在计算…"
            preview!!.segments == 0 -> "没有时间线录音；仍会清理对应设备完整归档"
            else -> "这段时间有 ${preview!!.segments} 段录音，共 ${app.resound.ui.verify.formatDuration(preview!!.audioMillis, seconds = false)}"
        }, style = RsType.caption, color = if (rangeValid) c.textSecondary else c.warning)
    }
    val what = if (allOn) "全部本机录音" else if (rangeOn) "这段时间" else if (forgetFor < 60) "最近 $forgetFor 分钟" else "最近 ${forgetFor / 60} 小时"
    Text("删除本机录音、原话、相关内容和设备完整归档，无法恢复。跨日期或时间不明的完整归档会整段删除。", style = RsType.caption, color = c.textTertiary)
    Text("独立备份（云端或 USB 电脑）和录音豆里的原件不会随此操作删除。需要彻底清除时，请到原备份目的地及设备管理处另行处理。", style = RsType.caption, color = c.warning)
    ActionButton(
        when { busy -> "正在删除…"; confirm -> "确定删除$what？再点一次"; else -> "删除$what" },
        ActionKind.Danger, enabled = !busy && (!rangeOn || rangeValid),
    ) {
        if (!confirm) { confirm = true; return@ActionButton }
        busy = true
        scope.launch {
            val r = runCatching {
                when {
                    allOn -> (AppGraph.privacy as app.resound.privacy.RoomPrivacyActions).deleteAll()
                    rangeOn -> AppGraph.privacy.deleteRange(range.startMillis(), range.endMillis())
                    else -> AppGraph.privacy.deleteRecent(forgetFor)
                }
            }
            busy = false
            Toast.makeText(context, r.fold({ "本机相关录音、记录和设备完整归档已清理" }, {
                if (it is app.resound.privacy.FileCleanupPending) "记录已删除，部分本机文件将自动重试清理" else "删除未完成，请查看问题记录或稍后重试"
            }),
                Toast.LENGTH_SHORT).show()
            if (r.isSuccess) onDone()
        }
    }
}

@Composable
private fun Label(text: String) {
    Text(text, style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = Rs.colors.textTertiary)
}

@Composable
internal fun Choice(text: String, on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val c = Rs.colors
    val bg by animateColorAsState(if (on) c.selected else c.fill, spring(stiffness = Spring.StiffnessMediumLow), label = "listenChoice")
    val fg by animateColorAsState(if (on) c.onSelected else c.textSecondary, label = "listenChoiceFg")
    Box(modifier.springClick(onClick).clip(CircleShape).background(bg).padding(vertical = 9.dp), contentAlignment = Alignment.Center) {
        Text(text, style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = fg, maxLines = 1)
    }
}
