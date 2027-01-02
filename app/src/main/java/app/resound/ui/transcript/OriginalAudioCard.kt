package app.resound.ui.transcript

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.resound.transcribe.AudioTrim
import app.resound.transcribe.AudioUsage
import app.resound.transcribe.OriginalAudio
import app.resound.transcribe.RETENTION_DAY_OPTIONS
import app.resound.ui.items.Choice
import app.resound.ui.skills.Toggle
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.ActionButton
import app.resound.ui.verify.ActionKind
import app.resound.ui.verify.RsCard
import app.resound.ui.verify.RsSheet
import app.resound.ui.verify.Section
import app.resound.ui.verify.SheetInput
import app.resound.ui.verify.formatBytes
import app.resound.ui.verify.springClick
import kotlinx.coroutines.launch

/** 状态卡里的一行：保留几天 · 占用；重点保留、另存一份点开在面板里看 */
@Composable
internal fun OriginalAudioRow(audio: OriginalAudio, first: Boolean = false) {
    val days by audio.retentionDays.collectAsStateWithLifecycle()
    val usage by audio.usage().collectAsStateWithLifecycle(initialValue = null)
    var open by remember { mutableStateOf(false) }
    SettingLine("原声", first = first, value = "保留 $days 天" + (usage?.takeIf { it.bytes > 0 }?.let { " · 占用 ${formatBytes(it.bytes)}" } ?: "")) { open = true }
    if (open) RsSheet("原声", usage?.let(::usageLine), onDismiss = { open = false }) { OriginalAudioSettings(audio) { open = false } }
}

/** 一行设置：左边固定宽的灰色小标签，右边内容，最后 ›；上方一条细分隔线 */
@Composable
internal fun SettingLine(label: String, value: String, first: Boolean = false, onClick: () -> Unit) {
    val c = Rs.colors
    if (!first) {
        Spacer(Modifier.height(12.dp))
        androidx.compose.foundation.layout.Box(Modifier.fillMaxWidth().height(0.5.dp).background(c.separator))
    }
    Row(Modifier.fillMaxWidth().springClick(onClick).padding(top = if (first) 4.dp else 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = c.textTertiary, modifier = Modifier.width(64.dp))
        Text(value, style = RsType.subhead, color = c.textSecondary, maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Text("›", style = RsType.headline, color = c.textTertiary, modifier = Modifier.padding(start = 8.dp))
    }
}

/** 原声面板里的内容：保留几天、重点一直保留、清除 */
@Composable
internal fun OriginalAudioSettings(audio: OriginalAudio, onLeave: () -> Unit) {
    val c = Rs.colors
    val scope = rememberCoroutineScope()
    val days by audio.retentionDays.collectAsStateWithLifecycle()
    val keepStarred by audio.keepStarred.collectAsStateWithLifecycle()
    var shorten by remember { mutableStateOf<Pair<Int, AudioTrim>?>(null) }
    var clearing by remember { mutableStateOf(false) }
    Text("保留几天", style = RsType.body, color = c.text)
    Text("点原话可以听原声。到期自动清除原声，保留原话文字。从录音包恢复的原声不会按天数清除。", style = RsType.caption, color = c.textSecondary)
    // 改短先算一下会删多少，确认后再改；改长直接生效
    fun choose(d: Int) { if (d == days) return; if (d < days) scope.launch { shorten = d to audio.previewTrim(d) } else audio.setRetentionDays(d) }
    val custom = days !in RETENTION_DAY_OPTIONS
    var editing by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        app.resound.ui.skills.Segments(RETENTION_DAY_OPTIONS.map { "$it 天" } + (if (custom) "$days 天" else "自定义"),
            if (editing || custom) RETENTION_DAY_OPTIONS.size else RETENTION_DAY_OPTIONS.indexOf(days)) { i ->
            if (i == RETENTION_DAY_OPTIONS.size) editing = true else { editing = false; choose(RETENTION_DAY_OPTIONS[i]) }
        }
    }
    if (editing) {
        var input by remember { mutableStateOf(if (custom) days.toString() else "") }
        val n = input.toIntOrNull()
        val valid = n != null && n in app.resound.transcribe.RETENTION_DAY_RANGE
        Row(verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.foundation.text.BasicTextField(input, { v -> input = v.filter(Char::isDigit).take(3) }, singleLine = true,
                textStyle = RsType.body.copy(color = c.text),
                cursorBrush = androidx.compose.ui.graphics.SolidColor(c.accent),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number),
                modifier = Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(c.fill).padding(horizontal = 14.dp, vertical = 11.dp),
                decorationBox = { inner -> Box { if (input.isEmpty()) Text("填天数", style = RsType.body, color = c.textTertiary); inner() } })
            Text(" 天", style = RsType.body, color = c.textSecondary)
            Spacer(Modifier.width(10.dp))
            Text("确定", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = if (valid) c.onAccent else c.textTertiary,
                modifier = Modifier.clip(CircleShape).background(if (valid) c.accent else c.fill)
                    .springClick { if (valid) { editing = false; choose(n!!) } }.padding(horizontal = 16.dp, vertical = 9.dp))
        }
        Text(if (input.isEmpty() || valid) "可填 1～365 天；天数越多，占用的手机空间越大" else "请填 1～365 之间的数",
            style = RsType.caption, color = if (input.isEmpty() || valid) c.textTertiary else c.warning)
    }
    Text("延长保留时间不会找回已删除的原声", style = RsType.caption, color = c.textTertiary)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("重点一直保留", style = RsType.body, color = c.text)
            Text("标了重点的事，原声不随天数删除", style = RsType.caption, color = c.textSecondary)
        }
        Spacer(Modifier.width(12.dp))
        Toggle(keepStarred) { audio.setKeepStarred(it) }
    }
    KeepSection(audio, onLeave)
    ActionButton("清除原声", ActionKind.Danger) { clearing = true }
    shorten?.let { (d, trim) ->
        RsSheet("改成保留 $d 天？", if (trim.bytes > 0) "将清除约 ${formatBytes(trim.bytes)} 的到期原声" else "目前没有需要清除的原声", onDismiss = { shorten = null }) {
            if (trim.keptPending > 0) Text("还有 ${trim.keptPending} 段等待转写，暂不删除", style = RsType.caption, color = c.textSecondary)
            ActionButton("改成 $d 天", ActionKind.Danger) { audio.setRetentionDays(d); shorten = null }
            ActionButton("取消", ActionKind.Secondary) { shorten = null }
        }
    }
    if (clearing) ClearSheet(audio) { clearing = false }
}

private fun usageLine(u: AudioUsage) = if (u.bytes <= 0) "没有原声" else "占用 ${formatBytes(u.bytes)} · ${u.days} 天"

@Composable
private fun ClearSheet(audio: OriginalAudio, onDismiss: () -> Unit) {
    val c = Rs.colors
    val scope = rememberCoroutineScope()
    var includeStarred by remember { mutableStateOf(false) }
    val today = java.time.LocalDate.now()
    var rangeOn by remember { mutableStateOf(false) }
    var range by remember { mutableStateOf(app.resound.recordings.RecordingRange(today, today, java.time.LocalTime.of(0, 0), java.time.LocalTime.now().withSecond(0).withNano(0))) }
    val rangeValid = range.startMillis() <= range.endMillis()
    val preview by androidx.compose.runtime.produceState<AudioTrim?>(null, includeStarred, rangeOn, range) {
        value = null
        value = if (!rangeOn) audio.previewClear(includeStarred) else if (rangeValid) audio.previewClearRange(range.startMillis(), range.endMillis(), includeStarred) else null
    }
    var busy by remember { mutableStateOf(false) }
    val p = preview
    RsSheet("清除原声？", p?.let { if (it.bytes > 0) "将删除${if (rangeOn) "这段时间里 ${it.segments} 段" else " ${it.days} 天"}的原声，约 ${formatBytes(it.bytes)}；原话文字都会保留" else "没有可清除的原声" } ?: if (rangeOn && !rangeValid) "请调整时间范围" else "正在计算…", onDismiss = { if (!busy) onDismiss() }) {
        Text("手动清除也包括从录音包恢复的原声。", style = RsType.caption, color = c.textSecondary)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Choice("全部", !rangeOn) { rangeOn = false }
            Choice("选时间范围", rangeOn) { rangeOn = true }
        }
        if (rangeOn) {
            RangeEnd("从", range.from, range.fromTime, null, today) { d, t -> range = range.copy(from = d, fromTime = t) }
            RangeEnd("到", range.to, range.toTime, null, today) { d, t -> range = range.copy(to = d, toTime = t) }
            if (!rangeValid) Text("开始时间不能晚于结束时间", style = RsType.caption, color = c.warning)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("连重点的也删", style = RsType.body, color = c.text, modifier = Modifier.weight(1f))
            Toggle(includeStarred) { includeStarred = it }
        }
        if ((p?.keptPending ?: 0) > 0) Text("还有 ${p!!.keptPending} 段等待转写，暂不删除", style = RsType.caption, color = c.textSecondary)
        // 卡 214：其中有还没推上去的，要再确认一次
        val unpushed = p?.unpushed ?: 0
        var armed by remember(p) { mutableStateOf(false) }
        if (unpushed > 0) Text("其中 $unpushed 段还没推上去，删了就找不回来", style = RsType.subhead, color = c.critical)
        ActionButton(if (busy) "正在清除…" else if (unpushed > 0 && !armed) "清除" else if (unpushed > 0) "仍然清除" else "清除", ActionKind.Danger, enabled = !busy && (p?.bytes ?: 0) > 0) {
            if (unpushed > 0 && !armed) { armed = true; return@ActionButton }
            busy = true
            scope.launch {
                LinePlayer.stop()
                val done = runCatching { if (rangeOn) audio.clearRange(range.startMillis(), range.endMillis(), includeStarred) else audio.clear(includeStarred) }.getOrNull()
                busy = false
                LinePlayer.notice = done?.let { "已清除 ${formatBytes(it.bytes)}" } ?: "清除失败，请稍后再试"
                onDismiss()
            }
        }
        ActionButton("取消", ActionKind.Secondary, enabled = !busy) { onDismiss() }
    }
}

/** 把认错的词加进热词：默认填好这句话，删到只剩想加的词 */
@Composable
internal fun AddHotwordSheet(text: String, onDismiss: () -> Unit) {
    val c = Rs.colors
    var word by remember { mutableStateOf(text.take(30)) }
    val hotwords = app.resound.AppGraph.hotwords
    val words by hotwords.words.collectAsStateWithLifecycle()
    RsSheet("加入热词", "删到只剩想加的词，如人名、地名、专有名词", onDismiss = onDismiss) {
        SheetInput(word, "要加的词") { word = it.take(30) }
        Text("以后转写会优先认这个词，整理时也会按它纠正同音字", style = RsType.caption, color = c.textTertiary)
        val w = word.trim()
        val exists = w in words
        ActionButton(if (exists) "已经在热词里" else "加入", ActionKind.Primary, enabled = w.length in 2..20 && !exists) {
            hotwords.setWords(hotwords.words.value + w)
            LinePlayer.notice = "已加入热词：$w"
            onDismiss()
        }
    }
}

/** 卡 214：录音另存一份（推录音）。整行点开推送通道；没存成功的到期录音被扣着时，可以“不等了，直接删” */
@Composable
private fun KeepSection(audio: OriginalAudio, onLeave: () -> Unit) {
    val c = Rs.colors
    val scope = rememberCoroutineScope()
    val keep by audio.keepStatus.collectAsStateWithLifecycle()
    val held by audio.heldSummary.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().springClick { onLeave(); app.resound.ui.ShellNav.openSettings(app.resound.ui.settings.SettingsPage.Push) }.padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("录音另存一份", style = RsType.body, color = c.text)
                Text(if (keep.protecting) "没存成功的，到期也先不删" else "存到网盘或手机文件夹，到期删了也还有",
                    style = RsType.caption, color = c.textSecondary)
            }
            Text(when {
                !keep.protecting -> "未开启"
                keep.channels.size > 1 -> "${keep.channels.size} 个通道"
                else -> keep.channels.firstOrNull() ?: "已开启"
            }, style = RsType.subhead, color = c.textSecondary, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 12.dp).widthIn(max = 130.dp))
            Text("›", style = RsType.headline.copy(fontWeight = FontWeight.Normal), color = c.textTertiary, modifier = Modifier.padding(start = 8.dp))
        }
        if (held.segments > 0) {
            Spacer(Modifier.height(8.dp))
            Text("有 ${held.segments} 段（${held.days} 天）还没存成功，先留在手机里，占 ${formatBytes(held.bytes)}" +
                (held.oldestDay?.let { "，最早 $it" } ?: ""), style = RsType.subhead, color = if (held.remind) c.warning else c.text)
            var armed by remember { mutableStateOf(false) }
            var busy by remember { mutableStateOf(false) }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                app.resound.ui.verify.Pill(if (busy) "正在删除…" else if (armed) "删了找不回来，再点一次" else "不等了，直接删", filled = armed) {
                    if (busy) return@Pill
                    if (!armed) { armed = true; scope.launch { kotlinx.coroutines.delay(3_000); armed = false }; return@Pill }
                    busy = true
                    scope.launch {
                        val r = runCatching { audio.releaseHeld() }.getOrNull()
                        LinePlayer.notice = r?.let { "已删除 ${it.segments} 段，${formatBytes(it.bytes)}" } ?: "删除失败，请稍后再试"
                        busy = false; armed = false
                    }
                }
            }
        }
    }
}
