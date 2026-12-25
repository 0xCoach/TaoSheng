package app.resound.ui.redo

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.resound.AppGraph
import app.resound.redo.AsrChooser
import app.resound.redo.AsrEstimate
import app.resound.redo.RedoEstimate
import app.resound.redo.RedoJob
import app.resound.redo.RedoJobState
import app.resound.redo.RedoRequest
import app.resound.redo.RedoScope
import app.resound.redo.RedoService
import app.resound.redo.MERGE_MAX_GAP_MS
import app.resound.redo.transcribes
import app.resound.transcribe.TranscribeSource
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.ActionButton
import app.resound.ui.verify.ActionKind
import app.resound.ui.verify.RsSheet
import app.resound.ui.verify.springClick
import kotlinx.coroutines.launch

/** 全局：要打开哪个重做任务的面板（点完成通知时设置） */
object RedoUi {
    var openJob by mutableStateOf<String?>(null)
}

internal fun etaText(ms: Long?): String? = ms?.let {
    val s = it / 1000
    when { s < 60 -> "约 ${s.coerceAtLeast(1)} 秒"; s < 3600 -> "约 ${(s + 30) / 60} 分钟"; else -> "约 ${s / 3600} 小时 ${s % 3600 / 60} 分" }
}

internal fun costText(yuan: Double?): String? = yuan?.let { if (it < 0.005) "免费" else "约 ¥%.2f".format(it) }

/** 选转写方式：只列能用的，每个下面一行“约 2 分钟 · 约 ¥0.80”；重做和导入共用 */
@Composable
fun AsrChoice(chooser: AsrChooser, durationMs: Long, selected: TranscribeSource, onSelect: (TranscribeSource) -> Unit) {
    val c = Rs.colors
    val options by chooser.options.collectAsStateWithLifecycle()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { o ->
            val on = o.source == selected && o.ready
            val est: AsrEstimate? = remember(o.source, durationMs) { if (o.ready) chooser.estimate(durationMs, o.source) else null }
            val bg by animateColorAsState(if (on) c.accentSoft else c.fill, spring(stiffness = Spring.StiffnessMediumLow), label = "asr")
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(bg)
                .then(if (o.ready) Modifier.springClick { onSelect(o.source) } else Modifier)
                .padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(18.dp).clip(CircleShape).background(if (on) c.selected else c.separator), contentAlignment = Alignment.Center) {
                    if (on) Box(Modifier.size(7.dp).clip(CircleShape).background(c.onSelected))
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(o.title, style = RsType.body.copy(fontWeight = FontWeight.Medium), color = if (o.ready) c.text else c.textTertiary)
                    val line = if (!o.ready) o.note ?: "还没配好" else listOfNotNull(etaText(est?.etaMillis), costText(est?.costYuan),
                        if (o.source == TranscribeSource.OfficialCloud) "按点数扣费" else null).joinToString(" · ")
                    if (line.isNotBlank()) Text(line, style = RsType.caption, color = c.textTertiary)
                }
            }
        }
        if (selected == TranscribeSource.OfficialCloud) app.resound.ui.official.TrialAsrChoiceNote()
    }
}

@Composable
private fun Segmented(options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    val c = Rs.colors
    Row(Modifier.fillMaxWidth().clip(CircleShape).background(c.track).padding(3.dp)) {
        options.forEachIndexed { i, label ->
            val on = i == selected
            val bg by animateColorAsState(if (on) c.trackThumb else c.trackThumb.copy(alpha = 0f), label = "seg")
            Box(Modifier.weight(1f).clip(CircleShape).background(bg).springClick { onSelect(i) }.padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                Text(label, style = RsType.subhead, color = if (on) c.text else c.textSecondary, maxLines = 1)
            }
        }
    }
}

@Composable
private fun Label(text: String) =
    Text(text, style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = Rs.colors.textSecondary, modifier = Modifier.padding(top = 4.dp))

/**
 * 重做面板。首页选事件：可选“只重新整理 / 重新转写并整理”；原话页选录音段：只重新转写。
 * 开始后面板变成进度，关掉不影响，做完有通知。
 */
@Composable
fun RedoSheet(eventIds: List<Long> = emptyList(), segmentIds: List<Long> = emptyList(), merge: Boolean = false, onDismiss: () -> Unit) {
    if (!AppGraph.isRedoReady) { onDismiss(); return }
    val repo = AppGraph.redo
    val c = Rs.colors
    val segmentsOnly = eventIds.isEmpty()
    var scope by remember { mutableStateOf(if (merge) RedoScope.Merge else if (segmentsOnly) RedoScope.TranscribeOnly else RedoScope.DigestOnly) }
    val last by repo.asr.lastChoice.collectAsStateWithLifecycle()
    val asrOptions by repo.asr.options.collectAsStateWithLifecycle()
    var asr by remember { mutableStateOf(last) }
    val llms by repo.llmOptions.collectAsStateWithLifecycle()
    // 列表打开面板后才刷新：没手动选过就一直跟着最新的默认值
    var picked by remember { mutableStateOf<String?>(null) }
    val llm = picked?.takeIf { id -> llms.any { it.presetId == id && it.ready } } ?: app.resound.redo.defaultLlm(llms)
    val needsAsr = scope.transcribes
    fun request() = RedoRequest(eventIds, segmentIds, scope, if (needsAsr) asr else null, if (scope != RedoScope.TranscribeOnly) llm else null)
    val estimate by produceState<RedoEstimate?>(null, scope, asr, llm) { value = runCatching { repo.estimate(request()) }.getOrNull() }
    var jobId by remember { mutableStateOf<String?>(null) }
    val jobs by repo.jobs.collectAsStateWithLifecycle()
    val job = jobId?.let { id -> jobs.firstOrNull { it.id == id } }
    val title = if (merge) "合并 ${eventIds.size} 件事" else if (segmentsOnly) "重新转写 ${segmentIds.size} 段录音" else "重做 ${eventIds.size} 件事"
    RsSheet(title, null, onDismiss = onDismiss, fixedHeight = job == null) {
        if (job != null) { JobBody(repo, job, onDismiss); return@RsSheet }
        if (merge) Text("原话不动，把这几件事合起来重新整理成一件；中间隔着的其他事不受影响",
            style = RsType.caption, color = c.textSecondary)
        else if (!segmentsOnly) {
            Segmented(listOf("只重新整理", "重新转写并整理"), if (scope == RedoScope.DigestOnly) 0 else 1) {
                scope = if (it == 0) RedoScope.DigestOnly else RedoScope.TranscribeAndDigest
            }
            Text(if (scope == RedoScope.DigestOnly) "原话不动，用选的模型把这段时间重新整理成事件" else "先用选的方式把录音重新转成文字，再重新整理",
                style = RsType.caption, color = c.textSecondary)
        } else Text("只换原话，事件不动；转好后可以再去首页重新整理", style = RsType.caption, color = c.textSecondary)
        if (needsAsr) {
            Label("用哪个转写")
            AsrChoice(repo.asr, estimate?.audioMs ?: 0L, asr) { asr = it }
        }
        if (scope != RedoScope.TranscribeOnly) {
            Label(if (merge) "用哪个模型合并" else "用哪个模型整理")
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                llms.forEach { o ->
                    val on = o.presetId == llm
                    val bg by animateColorAsState(if (on) c.accentSoft else c.fill, label = "llm")
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(bg)
                        .then(if (o.ready) Modifier.springClick { picked = o.presetId } else Modifier)
                        .padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(18.dp).clip(CircleShape).background(if (on) c.selected else c.separator), contentAlignment = Alignment.Center) {
                            if (on) Box(Modifier.size(7.dp).clip(CircleShape).background(c.onSelected))
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(o.title, style = RsType.body.copy(fontWeight = FontWeight.Medium), color = if (o.ready) c.text else c.textTertiary)
                            if (!o.ready) Text(o.note ?: "未填密钥", style = RsType.caption, color = c.textTertiary)
                            else if (o.current) Text("平时整理用的", style = RsType.caption, color = c.textTertiary)
                        }
                    }
                }
            }
        }
        // 预计和提醒
        estimate?.let { e ->
            val warn = buildList {
                if (needsAsr && e.expiredSegments > 0) add(if (segmentsOnly) "其中 ${e.expiredSegments} 段原声已过期，只能保留原来的文字"
                    else "其中 ${e.expiredEvents} 件事的原声已过期，只能重新整理")
                if (needsAsr && e.editedLines > 0) add("其中 ${e.editedLines} 句原话你手动改过，重新转写会换回机器识别的结果")
                if (scope != RedoScope.TranscribeOnly && e.editedEvents > 0) add("${e.editedEvents} 件事你手动改过，${if (merge) "合并" else "重做"}会覆盖你的修改")
                if (merge && (e.mergeGapMillis ?: 0) >= MERGE_MAX_GAP_MS) add("有两件事相隔 ${(e.mergeGapMillis ?: 0) / 60_000} 分钟，超过 ${MERGE_MAX_GAP_MS / 60_000} 分钟的不能合并")
                if (merge && e.mergeTooLong) add("这几件事的原话太多，一次合并不完，少选几件再试")
            }
            val line = if (merge) "共 ${e.mergeLines} 句原话" else listOfNotNull(
                if (needsAsr && e.audioMs > 0) "录音 ${etaText(e.audioMs)?.removePrefix("约 ")}" else null,
                etaText(e.etaMillis)?.let { "预计 ${it.removePrefix("约 ")}" },
                costText(e.costYuan)?.let { "转写 $it" },
            ).joinToString(" · ")
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(c.fill).padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (line.isNotBlank()) Text(line, style = RsType.subhead, color = c.textSecondary)
                warn.forEach { Text("· $it", style = RsType.caption, color = c.warning) }
                if (scope != RedoScope.TranscribeOnly) Text("重点和已确认、已完成的待办会保留；${if (merge) "合并" else "做"}完可以撤销", style = RsType.caption, color = c.textTertiary)
            }
        }
        val allExpired = needsAsr && estimate?.let { it.audioMs == 0L && (it.expiredSegments > 0) } == true
        val canStart = estimate != null && (!needsAsr || asr in asrOptions.filter { it.ready }.map { it.source }) &&
            (scope == RedoScope.TranscribeOnly || llm != null) && !allExpired &&
            (!merge || (eventIds.size >= 2 && estimate?.let { (it.mergeGapMillis ?: 0) < MERGE_MAX_GAP_MS && !it.mergeTooLong && it.mergeLines > 0 } == true))
        val official = app.resound.ui.official.rememberOfficialAsrGate()
        ActionButton(if (allExpired) "原声都已过期，无法重新转写" else if (merge) "合并成一件" else "开始", ActionKind.Primary, enabled = canStart) {
            official.run(needsAsr && asr == TranscribeSource.OfficialCloud) {
                if (needsAsr) repo.asr.remember(asr)
                jobId = repo.start(request())
            }
        }
    }
}

/** 点“重做完成”通知打开的面板 */
@Composable
fun RedoJobSheet(jobId: String, onDismiss: () -> Unit) {
    if (!AppGraph.isRedoReady) { onDismiss(); return }
    val repo = AppGraph.redo
    val job = repo.jobs.collectAsStateWithLifecycle().value.firstOrNull { it.id == jobId }
    if (job == null) { LaunchedEffect(Unit) { onDismiss() }; return }
    RsSheet(job.title, null, onDismiss = onDismiss) { JobBody(repo, job, onDismiss) }
}

@Composable
private fun JobBody(repo: RedoService, job: RedoJob, onClose: () -> Unit) {
    val c = Rs.colors
    val scope = rememberCoroutineScope()
    var undoMsg by remember { mutableStateOf<String?>(null) }
    when (val st = job.state) {
        is RedoJobState.Running -> {
            Text(st.stage, style = RsType.body, color = c.text)
            Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(c.accentSoft)) {
                Box(Modifier.fillMaxWidth(st.fraction.coerceIn(0.02f, 1f)).height(6.dp).clip(CircleShape).background(c.accent))
            }
            Text("可以关掉面板去做别的，做完会通知你", style = RsType.caption, color = c.textTertiary)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ActionButton("后台继续", ActionKind.Secondary, Modifier.weight(1f)) { onClose() }
                ActionButton("取消", ActionKind.Danger, Modifier.weight(1f)) { repo.cancel(job.id) }
            }
        }
        is RedoJobState.Done -> {
            Text("做好了", style = RsType.title, color = c.text)
            Text(st.summary, style = RsType.body, color = c.textSecondary)
            undoMsg?.let { Text(it, style = RsType.caption, color = c.warning) }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (st.undoable) ActionButton(if (job.request.scope == RedoScope.Merge) "撤销合并" else "撤销重做", ActionKind.Secondary, Modifier.weight(1f)) {
                    scope.launch { repo.undo(job.id).onFailure { undoMsg = it.message ?: "撤销失败" } }
                }
                ActionButton("好", ActionKind.Primary, Modifier.weight(1f)) { repo.dismiss(job.id); onClose() }
            }
        }
        is RedoJobState.Failed -> {
            Text("没做成", style = RsType.title, color = c.text)
            Text(st.message, style = RsType.body, color = c.textSecondary)
            Text("原来的事件和原话都没动", style = RsType.caption, color = c.textTertiary)
            ActionButton("知道了", ActionKind.Primary) { repo.dismiss(job.id); onClose() }
        }
        RedoJobState.Cancelled -> {
            Text("已取消", style = RsType.title, color = c.text)
            Text("已经重新转好的原话保留；事件没有替换", style = RsType.body, color = c.textSecondary)
            ActionButton("知道了", ActionKind.Primary) { repo.dismiss(job.id); onClose() }
        }
        RedoJobState.Undone -> {
            Text("已撤销", style = RsType.title, color = c.text)
            Text("已恢复到重做前", style = RsType.body, color = c.textSecondary)
            ActionButton("好", ActionKind.Primary) { repo.dismiss(job.id); onClose() }
        }
    }
}

/**
 * 卡 219（#61）：一天内最近一次重做的撤销入口。点了“好”关掉任务后也一直在，直到快照过期或被下一次重做顶掉。
 * 原话页只显示重新转写的（transcribe = true），首页显示整理/合并的；不知道是哪种（0.5.4 关掉的）两边都显示。
 * 撤销前在卡片里原地确认，不另弹面板。
 */
@Composable
fun RedoUndoCard(transcribe: Boolean, topGap: androidx.compose.ui.unit.Dp = 0.dp) {
    if (!AppGraph.isRedoReady) return
    val repo = AppGraph.redo
    val c = Rs.colors
    val u by repo.undoable.collectAsStateWithLifecycle()
    val jobs by repo.jobs.collectAsStateWithLifecycle()
    val shown = u?.takeIf { x -> x.scope == null || (x.scope == RedoScope.TranscribeOnly) == transcribe }
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { context.getSharedPreferences("redo-ui", android.content.Context.MODE_PRIVATE) }
    var hidden by remember { mutableStateOf(runCatching { prefs.getString("hidden-undo", null) }.getOrNull()) }
    var confirming by remember(shown?.jobId) { mutableStateOf(false) }
    var busy by remember(shown?.jobId) { mutableStateOf(false) }
    var error by remember(shown?.jobId) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val busyElsewhere = jobs.any { it.state is RedoJobState.Running }
    androidx.compose.animation.AnimatedVisibility(shown != null && shown.jobId != hidden, Modifier.padding(top = topGap),
        enter = androidx.compose.animation.fadeIn() + androidx.compose.animation.expandVertically(),
        exit = androidx.compose.animation.fadeOut() + androidx.compose.animation.shrinkVertically()) {
        val x = shown ?: return@AnimatedVisibility
        val what = x.title ?: if (x.scope == null) "上次重做" else when (x.scope) {
            RedoScope.TranscribeOnly -> "重新转写"; RedoScope.Merge -> "合并事件"; else -> "重做事件"
        }
        val left = ((x.expiresAt - System.currentTimeMillis()) / 3_600_000).coerceAtLeast(0)
        val at = java.time.Instant.ofEpochMilli(x.at).atZone(java.time.ZoneId.systemDefault())
        app.resound.ui.verify.RsCard(padding = androidx.compose.foundation.layout.PaddingValues(horizontal = 18.dp, vertical = 14.dp)) {
            Text("$what 还能撤销", style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.text)
            Text("${at.monthValue}月${at.dayOfMonth}日 ${"%02d:%02d".format(at.hour, at.minute)} 做的 · " +
                if (left >= 1) "还剩约 $left 小时" else "快到期了",
                style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 2.dp))
            Text(if (confirming) "撤销后，这次${if (x.scope == RedoScope.Merge) "合并" else "重做"}换上的内容会换回原来的，撤销后不能再恢复"
                else "撤销会换回这次${if (x.scope == RedoScope.Merge) "合并" else "重做"}之前的内容；以后再重做一次，这次就撤销不了了",
                style = RsType.caption, color = if (confirming) c.warning else c.textSecondary, modifier = Modifier.padding(top = 8.dp))
            if (busyElsewhere) Text("正在做别的重做，做完才能撤销", style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 4.dp))
            error?.let { Text(it, style = RsType.caption, color = c.critical, modifier = Modifier.padding(top = 4.dp)) }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (confirming) {
                    ActionButton(if (busy) "正在撤销…" else "确定撤销", ActionKind.Danger, Modifier.weight(1f), enabled = !busy && !busyElsewhere) {
                        busy = true; error = null
                        scope.launch {
                            repo.undo(x.jobId).onFailure { error = it.message ?: "撤销失败" }
                            busy = false; confirming = false
                        }
                    }
                    ActionButton("算了", ActionKind.Secondary, Modifier.weight(1f), enabled = !busy) { confirming = false }
                } else {
                    ActionButton("撤销", ActionKind.Secondary, Modifier.weight(1f), enabled = !busyElsewhere) { confirming = true; error = null }
                    ActionButton("收起", ActionKind.Secondary, Modifier.weight(1f)) {
                        hidden = x.jobId; runCatching { prefs.edit().putString("hidden-undo", x.jobId).apply() }
                    }
                }
            }
        }
    }
}
