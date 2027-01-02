package app.resound.ui.transcript

import app.resound.AppGraph
import androidx.compose.ui.text.withStyle
import kotlinx.datetime.toKotlinLocalDate
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.map
import app.resound.ui.theme.fade
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.text.TextAutoSize
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import app.resound.ui.ScrollTopButton
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.material3.CircularProgressIndicator
import app.resound.voiceprint.VoiceprintThresholds
import app.resound.ui.voiceprint.LocalVoiceprint
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.border
import androidx.compose.ui.focus.focusRequester
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import app.resound.ui.settings.settingsAnchor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.layout.BoxScope
import app.resound.ui.today.trackRow
import app.resound.ui.today.ReachHereChip
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.resound.transcribe.SegmentTranscript
import app.resound.transcribe.TranscribeQueueState
import app.resound.ui.settings.CustomModelForm
import app.resound.ui.settings.SettingsInput
import app.resound.transcribe.AndroidTranscribeSettings
import app.resound.transcribe.TranscribeSource
import app.resound.BuildConfig
import app.resound.transcribe.local.LocalAsrConnection
import app.resound.transcribe.local.LocalAsrLanguage
import app.resound.transcribe.local.LocalBackend
import app.resound.transcribe.local.candidateFactory
import app.resound.transcribe.local.LocalModels
import app.resound.transcribe.TranscribeSettings
import app.resound.transcribe.MIN_INTERVAL
import app.resound.transcribe.MAX_INTERVAL
import app.resound.transcribe.TranscriptLine
import app.resound.transcribe.PlaybackTranscriptAction
import app.resound.transcribe.TranscriptRepository
import app.resound.transcribe.TranscriptStatus
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.DaySwitcher
import app.resound.ui.verify.Dot
import app.resound.ui.verify.RsCard
import app.resound.ui.verify.Pill
import app.resound.ui.verify.Section
import app.resound.ui.verify.formatClock
import app.resound.ui.verify.formatDuration
import app.resound.ui.verify.springClick
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.util.Locale

/** 卡 324：同一次导入的各段排在一起（放在它第一次出现的位置），不和手机录的、别的文件交叉；其余顺序不变 */
internal fun importsTogether(day: List<SegmentTranscript>): List<SegmentTranscript> {
    val groups = day.filter { it.importRecordId != null }.groupBy { it.importRecordId }
    val placed = mutableSetOf<Long>()
    return day.flatMap { seg ->
        val id = seg.importRecordId ?: return@flatMap listOf(seg)
        if (placed.add(id)) groups.getValue(id) else emptyList()
    }
}

/** 原话页：转写队列状态、转写设置、按天查看每段录音转出来的文字。 */
@Composable
fun TranscriptScreen(
    repo: TranscriptRepository,
    settings: TranscribeSettings,
    bottomPadding: androidx.compose.ui.unit.Dp,
) {
    val c = Rs.colors
    var dayOffset by remember { mutableIntStateOf(0) }
    val date = remember(dayOffset) { LocalDate.now().minusDays(dayOffset.toLong()) }
    // 话都已记在语音输入那条里的录音段不显示
    val segments by remember(date) { repo.day(date.toKotlinLocalDate()).map { day -> importsTogether(day.filterNot { it.status == TranscriptStatus.Done && it.lines.isEmpty() }) } }
        .collectAsStateWithLifecycle(initialValue = null)
    val hasKey by settings.ready.collectAsStateWithLifecycle()
    val realtime = (settings as? AndroidTranscribeSettings)?.realtime?.collectAsStateWithLifecycle()?.value == true
    val local = (settings as? AndroidTranscribeSettings)?.source?.collectAsStateWithLifecycle()?.value == TranscribeSource.Local
    val officialOn = AppGraph.officialSettings?.cloudAsrEnabled?.collectAsStateWithLifecycle()?.value == true
    val activeSource = (settings as? AndroidTranscribeSettings)?.source?.collectAsStateWithLifecycle()?.value
    var showPolicy by remember(activeSource, officialOn) { mutableStateOf(false) }
    val navigation = rememberCoroutineScope()
    // 多选（和首页同一套：长按进入、点选、选到这儿）；换一天就重置
    val selection = remember(date) { app.resound.ui.today.TimelineSelection() }
    val order = remember(segments) { segments.orEmpty().map { it.segmentId } }
    LaunchedEffect(order) { selection.retain(order); if (order.isEmpty() && selection.active) selection.exit() }
    androidx.activity.compose.BackHandler(selection.active) { selection.exit() }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    // 录音段之前依次是：队列卡、转写设置、[热词]、“录音原话”标题、环境音行
    fun segmentItemIndex(i: Int) = i + 4 + (if (app.resound.AppGraph.isHotwordsReady) 1 else 0)
    // 右侧小时刻度（和记忆页同一套）：录音多时点小时跳到那个小时的第一段，按住拖动逐段预览第一句
    val hourSlots = remember(segments) {
        segments.orEmpty().groupBy { java.time.Instant.ofEpochMilli(it.startAt).atZone(java.time.ZoneId.systemDefault()).hour }
            .map { (h, segs) -> app.resound.ui.items.HourSlot(h, segs.map { s ->
                app.resound.ui.items.RailEntry(s.segmentId, "${formatClock(s.startAt)}  ${s.lines.firstOrNull()?.text ?: "没有原话"}") }) }
    }
    val showIndex = !selection.active && segments.orEmpty().size >= 6 && hourSlots.size >= 3
    // 播放卡片“回到原话”：切到那天并滚到正在播的那段
    val focus = PlayerNav.transcriptFocus
    LaunchedEffect(focus) {
        val (d, _) = focus ?: return@LaunchedEffect
        dayOffset = java.time.temporal.ChronoUnit.DAYS.between(d, LocalDate.now()).toInt().coerceAtLeast(0)
    }
    // 设置搜索命中转写设置 / 热词时先滚过去（区块自己再亮一下描边）
    val searchAnchor = app.resound.ui.settings.SettingsHighlight.anchor
    LaunchedEffect(searchAnchor) {
        when (searchAnchor) {
            "asr", "local-model", "asr-interval", "retry", "speakers" -> listState.animateScrollToItem(1)
            "hotwords" -> if (app.resound.AppGraph.isHotwordsReady) listState.animateScrollToItem(2)
        }
    }
    LaunchedEffect(focus, segments) {
        val (d, segId) = focus ?: return@LaunchedEffect
        if (d != date) return@LaunchedEffect
        val i = segments?.indexOfFirst { it.segmentId == segId } ?: return@LaunchedEffect
        if (i >= 0) {
            listState.animateScrollToItem(segmentItemIndex(i)); PlayerNav.transcriptFocus = null
            // 卡 297：首页段落卡点“多选”跳过来时，直接进入多选并勾上这段
            PlayerNav.transcriptSelect?.let { want ->
                val ids = order.filter { it in want }
                ids.forEachIndexed { k, id -> if (k == 0 && !selection.active) selection.start(id) else if (id !in selection.ids) selection.toggle(id, order) }
            }
            PlayerNav.transcriptSelect = null
        }
    }
    var viewport by remember { mutableStateOf(androidx.compose.ui.geometry.Rect.Zero) }
    var boxTop by remember { mutableStateOf(0f) }
    var bottomEdge by remember { mutableStateOf(Float.MAX_VALUE) }
    var scrolledAt by remember { mutableIntStateOf(-1) }
    LaunchedEffect(listState.isScrollInProgress) { if (listState.isScrollInProgress) scrolledAt = selection.version }
    val reach = if (selection.active && !listState.isScrollInProgress && scrolledAt == selection.version)
        selection.reachTarget(order, viewport.top, minOf(viewport.bottom, bottomEdge)) else null
    val context = LocalContext.current
    val memory = if (app.resound.AppGraph.isMemoryReady) app.resound.AppGraph.memory else null
    val dayEvents by remember(date, memory) { memory?.events(date.toKotlinLocalDate()) ?: kotlinx.coroutines.flow.flowOf(emptyList()) }.collectAsStateWithLifecycle(initialValue = emptyList())
    var exporting by remember { mutableStateOf<Pair<List<Long>, String>?>(null) }
    var deleting by remember { mutableStateOf<List<Long>?>(null) }
    var retranscribing by remember { mutableStateOf<List<Long>?>(null) }
    retranscribing?.let { ids -> app.resound.ui.redo.RedoSheet(segmentIds = ids) { retranscribing = null } }
    val dayMarks = if (AppGraph.isMarksReady) {
        val zone = java.time.ZoneId.systemDefault()
        val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val until = remember(end, segments) {
            maxOf(end, segments.orEmpty().maxOfOrNull { it.endAt } ?: end) + app.resound.marks.MARK_GRACE_MS + 1
        }
        key(start) { observeLineMarks(start, until) }
    } else emptyList()
    val marksByLine = remember(dayMarks) { dayMarks.filter { it.lineId != null }.groupBy { it.lineId } }
    val chosen = segments.orEmpty().filter { it.segmentId in selection.ids }.sortedBy { it.startAt }
    Box(Modifier.fillMaxSize().background(c.background).onGloballyPositioned { boxTop = it.boundsInRoot().top }) {
    LazyColumn(
        Modifier.fillMaxSize().onGloballyPositioned { viewport = it.boundsInRoot() },
        state = listState,
        // 有小时刻度时右边多留出刻度的宽度
        contentPadding = PaddingValues(start = 16.dp, end = if (showIndex) 40.dp else 16.dp, top = 8.dp, bottom = bottomPadding + 24.dp + if (selection.active) 120.dp else 0.dp),
        verticalArrangement = Arrangement.spacedBy(22.dp),
    ) {
        item {
            QueueCard(repo, hasKey, realtime, local, activeSource?.takeUnless { it.canRunOffline || officialOn }, footer = {
                if (app.resound.AppGraph.isUsageReady) app.resound.ui.settings.AsrUsageRow(app.resound.AppGraph.usage)
                // 卡 210：原声保留、录音包挪到“录音管理 → 录音存放”
            }) {
                showPolicy = true
                navigation.launch { listState.scrollToItem(1) }
            }
        }
        item(key = "settings") { Box(Modifier.settingsAnchor("asr", "local-model", "asr-interval", "retry", "speakers")) { SettingsCard(settings, showPolicy, { showPolicy = false }, onSaved = {}) } }
        // 热词并进本页（原来是设置首页单独一行）
        if (app.resound.AppGraph.isHotwordsReady) item(key = "hotwords") { Box(Modifier.settingsAnchor("hotwords")) { HotwordCard(app.resound.AppGraph.hotwords) } }
        item {
            val list = segments.orEmpty()
            Column {
            Section("录音原话", trailing = {
                if (list.isNotEmpty()) {
                    val done = list.count { it.status == TranscriptStatus.Done || it.status == TranscriptStatus.Empty }
                    Text("${list.size} 段 · 已转 $done", style = RsType.caption, color = c.textTertiary)
                }
            }) { DaySwitcher(dayOffset) { dayOffset = it } }
            if (!selection.active) DayMarkList(date, dayMarks, list) { index ->
                navigation.launch { listState.scrollToItem(segmentItemIndex(index)) }
            }
            // 卡 219：最近一次重新转写，关掉任务后也能撤销
            app.resound.ui.redo.RedoUndoCard(transcribe = true, topGap = 12.dp)
            }
        }
        // 环境音识别：这天被跳过 / 可跳过 / 疑似影视的录音，点开试听、找回
        item(key = "env-$date") { app.resound.ui.envsound.EnvFlaggedRow(date) }
        val list = segments
        if (list != null && list.isEmpty()) {
            item {
                RsCard(padding = PaddingValues(vertical = 36.dp, horizontal = 20.dp)) {
                    Text(
                        "这一天没有录到人声",
                        style = RsType.subhead,
                        color = c.textTertiary,
                        modifier = Modifier.fillMaxWidth(),
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
        items(list.orEmpty(), key = { it.segmentId }) { seg ->
          androidx.compose.runtime.CompositionLocalProvider(LocalPlaySource provides PlaySource.Transcript(date), LocalLineMarks provides marksByLine) {
            val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
            val id = seg.segmentId
            SegmentCard(seg, Modifier.animateItem().then(if (selection.active) Modifier.trackRow(selection, id) else Modifier),
                realtime, onPlaybackAction = { action -> repo.applyPlaybackAction(id, action) },
                onRetry = { repo.retrySegment(id) }, onDelete = { repo.deleteFailed(id) },
                selected = if (selection.active) id in selection.ids else null,
                onLongPress = {
                    haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                    if (selection.active) selection.rangeTo(id, order) else selection.start(id)
                },
                onTap = { selection.toggle(id, order) },
                actions = SegmentActions(
                    play = { LinePlayer.play(context, seg.lines.sortedBy { it.startAt }, 0, PlaySource.Transcript(date)) },
                    copy = { copySegment(context, seg) },
                    export = { exporting = listOf(id) to exportTitle(dayEvents, seg.startAt, seg.endAt) },
                    select = { selection.start(id) }))
          }
        }
    }
    // 原话很长时滑下去要上滑很久：右侧淡入“↑”，点一下回到顶部；多选时让给底部操作栏
    if (!selection.active) ScrollTopButton(listState, bottomPadding, end = if (showIndex) 52.dp else 20.dp)
    if (showIndex) {
        val scope = rememberCoroutineScope()
        val currentKey by remember { androidx.compose.runtime.derivedStateOf { listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key is Long }?.key } }
        app.resound.ui.items.HourIndex(hourSlots, currentKey, Modifier.align(Alignment.TopEnd).padding(top = 120.dp, bottom = bottomPadding + 20.dp, end = 4.dp)) { key ->
            val i = order.indexOf(key)
            if (i >= 0) scope.launch { listState.scrollToItem(segmentItemIndex(i)) }
        }
    }
    ReachHereChip(reach, selection, boxTop, reach != null && order.indexOf(reach) < order.indexOf(selection.anchor)) { selection.rangeTo(it, order) }
    // 底部两行：✕ · 已选 N 段 · 共几分钟 · 全选 / 播放 · 导出 · 复制原话 · 删除
    SegmentSelectBar(selection, order, chosen, bottomPadding, onTop = { bottomEdge = it },
        onRetranscribe = { retranscribing = chosen.map { it.segmentId }; selection.exit() },
        onPlay = {
            val lines = chosen.flatMap { it.lines }.sortedBy { it.startAt }
            if (lines.isEmpty()) LinePlayer.notice = "选中的录音没有可播放的原话" else LinePlayer.play(context, lines, 0, PlaySource.Transcript(date))
        },
        onExport = {
            val ids = chosen.map { it.segmentId }
            exporting = ids to exportTitle(dayEvents, chosen.minOf { it.startAt }, chosen.maxOf { it.endAt })
        },
        onCopy = {
            val text = chosen.flatMap { it.lines }.sortedBy { it.startAt }.joinToString("\n") { l -> "${lineTime(l.startAt)} ${speakerLabel(l)}：${l.text}" }
            (context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                .setPrimaryClip(android.content.ClipData.newPlainText("原话", text))
            Toast.makeText(context, "已复制 ${chosen.size} 段原话", Toast.LENGTH_SHORT).show()
            selection.exit()
        },
        onDelete = { deleting = chosen.map { it.segmentId } })
    }
    exporting?.let { (ids, title) -> ExportSheet(ids, title) { exporting = null; selection.exit() } }
    deleting?.let { ids -> DeleteSegmentsSheet(ids.size, onConfirm = {
        if (app.resound.AppGraph.isSegmentDeleterReady) {
            val n = app.resound.AppGraph.segmentDeleter.deleteSegments(ids)
            Toast.makeText(context, "已删除 $n 段", Toast.LENGTH_SHORT).show()
        }
        deleting = null; selection.exit()
    }) { deleting = null } }
}

// ---------- 队列状态 ----------

@Composable
private fun QueueCard(repo: TranscriptRepository, hasKey: Boolean, realtime: Boolean, local: Boolean, policySource: TranscribeSource?,
                      footer: @Composable () -> Unit = {}, onToggleSettings: () -> Unit) {
    val c = Rs.colors
    val q by repo.queue.collectAsStateWithLifecycle()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(30_000)
        }
    }

    val (title, color) = when {
        !hasKey -> "转写尚未就绪" to c.warning
        q.running -> "正在转写…" to c.accent
        q.failed > 0 -> "有 ${q.failed} 段没转成功" to c.critical
        q.pending > 0 -> "还有 ${q.pending} 段等着转" to c.accent
        else -> "都转完了" to c.good
    }
    val dot by animateColorAsState(color, label = "queueDot")

    RsCard(padding = PaddingValues(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Dot(dot, 9.dp)
            Spacer(Modifier.width(8.dp))
            AnimatedContent(title, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "queueTitle") {
                Text(it, style = RsType.headline, color = c.text)
            }
            Spacer(Modifier.weight(1f))

        }
        Spacer(Modifier.height(4.dp))
        Text(
            queueDetail(q, hasKey, realtime, now),
            style = RsType.subhead,
            color = if (hasKey && q.lastError != null && q.lastError != app.resound.data.WAITING_FOR_ASR_SERVICE && !q.running) c.critical else c.textSecondary,
            modifier = Modifier.padding(start = 17.dp),
        )
        val fallback by app.resound.transcribe.LocalFallbackNotice.last.collectAsStateWithLifecycle()
        app.resound.transcribe.LocalFallbackNotice.text(fallback, now)?.let {
            Text(it, style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(start = 17.dp, top = 4.dp))
        }
        if (policySource != null && (q.lastError == app.resound.data.WAITING_FOR_ASR_SERVICE ||
                (fallback?.source == policySource && app.resound.transcribe.LocalFallbackNotice.text(fallback, now) != null))) {
            Text("调整转写策略 ›", style = RsType.subhead, color = c.accent,
                modifier = Modifier.springClick(onToggleSettings).padding(start = 17.dp, top = 8.dp))
        }
        AnimatedVisibility(q.running) {
            ProgressSweep(Modifier.fillMaxWidth().padding(top = 14.dp).height(4.dp))
        }
        if (hasKey) {
            Spacer(Modifier.height(14.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val context = LocalContext.current
                // 转写中再点只提示，按钮里转圈，避免以为卡死
                Row(
                    Modifier.clip(CircleShape).background(if (q.running) c.accentSoft else c.accent).springClick {
                        if (q.running) Toast.makeText(context, "正在后台转写，请稍等", Toast.LENGTH_SHORT).show() else repo.runNow()
                    }.padding(horizontal = 16.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (q.running) {
                        ProgressRing(q.runDone, q.runTotal, c.accent, Modifier.size(14.dp))
                        Spacer(Modifier.width(7.dp))
                    }
                    Text(if (q.running) runLabel(q.runDone, q.runTotal) else "现在转写", style = RsType.subhead, color = if (q.running) c.accent else c.onAccent)
                }
                if (q.failed > 0 && !q.running) {
                    Pill("重试没转成功的", filled = false) { repo.retryFailed() }
                    // 暂时不想管：忽略后不再提醒，列表里灰色显示，以后仍可重试
                    Pill("忽略", filled = false) { repo.ignoreFailed() }
                }
                app.resound.ui.importer.ImportButton()
            }
        }
        // 下面接着两行设置：云端用量、原声（各自点开看详情）
        footer()
    }
}

private fun queueDetail(q: TranscribeQueueState, hasKey: Boolean, realtime: Boolean, now: Long): String {
    val lastError = q.lastError
    return when {
    !hasKey -> "请配置云端服务，或下载本地模型后开始转写"
    q.running -> "逐段识别中，可以离开这个页面"
    lastError != null -> lastError
    else -> buildString {
        // 实时转写没有“下一轮”：录完就转
        if (realtime) append("录完就转")
        q.lastRunAt?.let { if (isNotEmpty()) append(" · "); append("上次 ${app.resound.ui.verify.formatStamp(it)}") }
        if (!realtime) q.nextRunAt?.let {
            if (isNotEmpty()) append(" · ")
            val mins = ((it - now) / 60_000).coerceAtLeast(0)
            append(if (mins == 0L) "马上进行下一轮" else "约 $mins 分钟后下一轮")
        }
        if (isEmpty()) append("还没有转写过")
    }
}

}

private fun usage(seconds: Long) = if (seconds in 0..59) "${seconds}秒" else formatDuration(seconds * 1000)

/** 转写中：一道暖橙光从左到右扫过。 */
@Composable
private fun ProgressSweep(modifier: Modifier) {
    val c = Rs.colors
    val t = rememberInfiniteTransition(label = "sweep")
    val x by t.animateFloat(-0.4f, 1.4f, infiniteRepeatable(tween(1400, easing = FastOutSlowInEasing)), label = "x")
    Canvas(modifier.clip(CircleShape).background(c.accentSoft)) {
        val w = size.width * 0.4f
        drawRoundRect(
            brush = Brush.horizontalGradient(
                listOf(Color.Transparent, c.accent, Color.Transparent),
                startX = size.width * x - w / 2,
                endX = size.width * x + w / 2,
            ),
            size = size,
            cornerRadius = CornerRadius(size.height / 2),
        )
    }
}

// ---------- 设置 ----------

/** 转写服务 / 什么时候转 / 外放的声音 / 说话人。自定义转写可在保存前单独测试。 */
@Composable
private fun SettingsCard(settings: TranscribeSettings, showPolicy: Boolean, shown: () -> Unit, onSaved: () -> Unit) {
    val c = Rs.colors
    val scope = rememberCoroutineScope()
    val hasKey by settings.hasKey.collectAsStateWithLifecycle()
    val ready by settings.ready.collectAsStateWithLifecycle()
    val advanced = settings as? AndroidTranscribeSettings
    val official = AppGraph.officialSettings
    val cloudOn = official?.cloudAsrEnabled?.collectAsStateWithLifecycle()?.value == true
    // 卡 U5：开了官方转写服务，排队就走云端（AndroidTranscribeSettings.queueSource），这里也显示成云端
    val source = if (cloudOn) TranscribeSource.OfficialCloud else advanced?.source?.collectAsStateWithLifecycle()?.value ?: TranscribeSource.Doubao
    val cloud = source == TranscribeSource.OfficialCloud
    val local = source == TranscribeSource.Local
    var enabling by remember { mutableStateOf(false) }
    val interval by settings.intervalMinutes.collectAsStateWithLifecycle()
    val wifiOnly by settings.wifiOnly.collectAsStateWithLifecycle()
    val plan = advanced?.doubaoPlan?.collectAsStateWithLifecycle()?.value == true && source == TranscribeSource.Doubao
    var editing by remember(source, plan) { mutableStateOf(false) }
    var input by remember(source, plan) { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember(source, plan) { mutableStateOf<Result<String>?>(null) }
    val runTest: () -> Unit = {
        if (!testing) {
            testing = true; testResult = null
            scope.launch { testResult = runCatching { settings.test().getOrThrow() }; testing = false }
        }
    }
    // 卡 244：豆包、自定义近 24 小时失败过时，写出原因和处理办法；测试中或刚测过时以测试结果为准
    val customApi = advanced?.customApi?.collectAsStateWithLifecycle()?.value
    val hint = remember(advanced, source, plan, customApi) { advanced?.observeConclusion(source, plan, customApi ?: advanced.customApi.value) }
        ?.collectAsStateWithLifecycle(null)?.value
    val status: @Composable () -> Unit = {
        TestStatusLine(testing, testResult, local)
        if (!testing && testResult == null && hint != null) Text(hint.text, style = RsType.caption, color = c.textSecondary)
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
    // ① 转写服务
    RsCard(Modifier.animateContentSize(), padding = PaddingValues(horizontal = 20.dp, vertical = 18.dp)) {
        CardTitle("转写服务")
        if (advanced != null) {
            // 排列：官方、本地、豆包、自定义（没装官方服务时不显示官方）
            val sources = TranscribeSource.displayOrder
                .filter { it != TranscribeSource.OfficialCloud || app.resound.ui.official.officialCloudAvailable }
            Choice(sources, source, { if (it == TranscribeSource.OfficialCloud) "官方" else it.title }, fill = true) {
                if (it == TranscribeSource.OfficialCloud) { if (!cloudOn) enabling = true }
                else { official?.setCloudAsrEnabled(false); advanced.setSource(it) }
            }
            Divider()
            if (cloud) app.resound.ui.official.CloudAsrDetails { app.resound.ui.ShellNav.openSettings(app.resound.ui.settings.SettingsPage.Credits) }
            if (local) {
                LocalModelOptions(advanced)
                if (ready) {
                    Spacer(Modifier.height(14.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("测试本机模型", style = RsType.body, color = c.text, modifier = Modifier.weight(1f))
                        Pill(if (testing) "测试中…" else "测试", filled = false) { runTest() }
                    }
                    Spacer(Modifier.height(6.dp)); status()
                }
            }
            if (source == TranscribeSource.Custom) CustomTranscribeForm(advanced, hasKey, hint?.text)
        }
        // #52：豆包接入方式。Agent Plan 走火山方舟套餐专属地址与 Key，两种 Key 分开存，切换不用重填
        if (advanced != null && source == TranscribeSource.Doubao) {
            Text("接入方式", style = RsType.body, color = c.text)
            Spacer(Modifier.height(8.dp))
            Choice(listOf(false, true), plan, { if (it) "Agent Plan" else "普通 API" }) { advanced.setDoubaoPlan(it) }
            Spacer(Modifier.height(6.dp))
            Text(if (plan) "用火山方舟 Agent Plan 套餐里的豆包语音识别 2.0，填订阅页的专属 API Key。只连套餐地址，失败不会改走按量计费；" +
                    "套餐额度用完后，若开了超额后付费会自动按量计费，实际扣费以方舟控制台为准。"
                else "火山引擎豆包语音控制台的 API Key，按用量计费。", style = RsType.caption, color = c.textTertiary)
            Divider()
        }
        if (!local && !cloud && source != TranscribeSource.Custom) {
            Text(if (plan) "Agent Plan 专属 API Key" else "豆包语音密钥", style = RsType.body, color = c.text)
            Spacer(Modifier.height(8.dp))
            if (hasKey && !editing) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Dot(c.good, 7.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("已填写", style = RsType.subhead, color = c.textSecondary, modifier = Modifier.weight(1f))
                    Pill(if (testing) "测试中…" else "测试连接", filled = false) { runTest() }
                    Spacer(Modifier.width(8.dp))
                    Pill("更换", filled = false) { editing = true }
                    Spacer(Modifier.width(8.dp))
                    Pill("清除", filled = false) {
                        settings.clearKey()
                        testResult = null
                    }
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SettingsInput(input, { input=it.trim() }, "粘贴 API Key", Modifier.weight(1f), secret=true)
                    Spacer(Modifier.width(10.dp))
                    Pill("保存", filled = input.isNotEmpty()) {
                        if (input.isEmpty()) return@Pill
                        settings.saveKey(input)
                        input = ""
                        editing = false
                        if(source == TranscribeSource.Doubao) onSaved()
                        runTest() // 保存后顺带测一次
                    }
                }
                if (editing) {
                    Text(
                        "取消",
                        style = RsType.subhead,
                        color = c.textSecondary,
                        modifier = Modifier.padding(top = 8.dp).springClick { editing = false; input = "" },
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            if (testing || testResult != null || hint != null) status()
            Text("只存在这台手机的安全区里，填好后任何地方都不再显示。", style = RsType.caption, color = c.textTertiary)
        }
        if (advanced != null && !local && !cloud) AdvancedTranscription(advanced, source, showPolicy, shown)
    }

    if (enabling) app.resound.ui.official.CloudAsrEnableSheet(onEnabled = { enabling = false }, onDismiss = { enabling = false })

    // ② 什么时候转
    RsCard(padding = PaddingValues(horizontal = 20.dp, vertical = 18.dp)) {
        CardTitle("什么时候转")
        Text("多久转写一次", style = RsType.body, color = c.text)
        Spacer(Modifier.height(10.dp))
        val realtime = advanced?.realtime?.collectAsStateWithLifecycle()?.value
        IntervalChoice(interval, realtime, { advanced?.setRealtime(it) }) { settings.setIntervalMinutes(it) }
        Spacer(Modifier.height(6.dp))
        Text(when {
            realtime == true && local -> "亮屏或充电时录完就转。锁屏且未充电时，通常攒约 10 分钟一起转。低电量或发热时可能更晚。"
            realtime == true -> "录完一段就上传转写，更及时，也更耗电和流量。电量低或手机发热时改为每 30 分钟一次。"
            else -> "每 $interval 分钟把攒下的录音转写一次。"
        }, style = RsType.caption, color = c.textTertiary)
        app.resound.ui.settings.RelatedSetting("多久整理成事件，另外设置", app.resound.ui.settings.SettingsPage.Model, "digest-timing")
        if (!local) {
            Divider()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(if (cloud) "只在 WiFi 下转写" else "仅在 Wi-Fi 下使用云端转写", style = RsType.body, color = c.text)
                    Text("关掉后用流量也会上传，每小时录音约 10 MB", style = RsType.caption, color = c.textSecondary)
                }
                Toggle(wifiOnly) { settings.setWifiOnly(it) }
            }
        }
    }

    // ④ 说话人
    if (app.resound.AppGraph.isAsrSpeedReady) RsCard(Modifier.animateContentSize(), padding = PaddingValues(horizontal = 20.dp, vertical = 18.dp)) {
        SpeakerOptions(local = local)
    }
    }
}

@Composable
internal fun AdvancedTranscription(advanced: AndroidTranscribeSettings, source: TranscribeSource,
                                   showPolicy: Boolean = false, shown: () -> Unit = {}) {
    val c = Rs.colors
    var open by remember(source) { mutableStateOf(false) }
    val target = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
    LaunchedEffect(showPolicy) {
        if (showPolicy) {
            open = true
            androidx.compose.runtime.withFrameNanos { }
            target.bringIntoView()
            shown()
        }
    }
    val policy = remember(source, advanced) { advanced.localPolicy(source) }
    val useLocal by policy.collectAsStateWithLifecycle()
    val extra by advanced.doubaoFallback.collectAsStateWithLifecycle()
    val speaker by advanced.customSpeakerFormat.collectAsStateWithLifecycle()
    val api by advanced.customApi.collectAsStateWithLifecycle()
    val showFormat = source == TranscribeSource.Custom && api != app.resound.transcribe.CustomAsrApi.Qwen
    val adjusted = !useLocal || (source == TranscribeSource.Doubao && extra) ||
        (showFormat && speaker == app.resound.transcribe.CustomSpeakerFormat.Diarized) ||
        remember(source, open) { runCatching { advanced.headers(source.name).isNotEmpty() }.getOrDefault(true) }
    Divider()
    Row(Modifier.fillMaxWidth().springClick { open = !open }.padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text("高级设置", style = RsType.body, color = c.text, modifier = Modifier.weight(1f))
        if (adjusted) Text("已调整  ", style = RsType.caption, color = c.textSecondary)
        Text(if (open) "收起 ⌃" else "展开 ⌄", style = RsType.subhead, color = c.accent)
    }
    if (!open) return
    Text("云端转写不可用时", style = RsType.body, color = c.text, modifier = Modifier.bringIntoViewRequester(target))
    for (auto in listOf(true, false)) {
        Row(Modifier.fillMaxWidth().selectable(useLocal == auto, role = androidx.compose.ui.semantics.Role.RadioButton) {
            advanced.setLocalPolicy(source, auto)
        }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.material3.RadioButton(selected = useLocal == auto, onClick = null)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(if (auto) "自动使用本机转写（推荐）" else "等待云端恢复", style = RsType.body, color = c.text)
                Text(if (auto) "断网或不允许上传时也能转写，可能增加耗电。恢复后新录音切回云端。"
                    else "只用指定服务。连接恢复后自动补转仍保留的录音。", style = RsType.caption, color = c.textSecondary)
            }
        }
    }
    if (useLocal && !advanced.ready(TranscribeSource.Local))
        Text("本机模型尚未就绪，可在「本地」中准备。准备好前会等待云端恢复。", style = RsType.caption, color = c.textSecondary)
    if (showFormat) {
        Divider()
        val diarized = speaker == app.resound.transcribe.CustomSpeakerFormat.Diarized
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("说话人返回格式", style = RsType.body, color = c.text, modifier = Modifier.weight(1f))
            app.resound.ui.skills.Segments(listOf("自动", "分说话人"), if (diarized) 1 else 0) {
                advanced.setCustomSpeakerFormat(if (it == 1) app.resound.transcribe.CustomSpeakerFormat.Diarized else app.resound.transcribe.CustomSpeakerFormat.Auto)
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(if (diarized) "要 diarized_json 格式，需模型支持（如 OpenAI 的 gpt-4o-transcribe-diarize），不支持时会提示改回自动。热词另放在 definition 字段，服务不认会自动不带。"
            else "按服务默认格式返回；多数模型只出文字，带逐句时间。", style = RsType.caption, color = c.textTertiary)
    }
    app.resound.ui.settings.TranscribeHeaders(source)
    if (source == TranscribeSource.Doubao) {
        val enabled = extra
        val description = when {
            !enabled -> "远处、小声的话豆包常整段不出字。开着就把这段交给「自定义」里配好的服务（如千问）再转一次，补的那次另算费用"
            advanced.hasCustomFallbackTarget() -> "已开：豆包没出字的段会再交给自定义服务转一次，补的那次另算费用"
            else -> "已开，但「自定义」还没填好地址和模型，暂时不会补"
        }
        Divider()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("豆包没听出字时用自定义服务补", style = RsType.body, color = c.text)
                Text(description, style = RsType.caption, color = c.textSecondary)
            }
            Toggle(enabled, advanced::setDoubaoFallback)
        }
    }
}

@Composable
private fun CardTitle(text: String) {
    Text(text, style = RsType.body.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), color = Rs.colors.text)
    Spacer(Modifier.height(10.dp))
}

/** 测试结果一行：测试中 / 通过（绿）/ 没通过（红）；还没测过时不占地方 */
@Composable
private fun TestStatusLine(testing: Boolean, result: Result<String>?, local: Boolean) {
    val c = Rs.colors
    val text = when {
        testing -> if (local) "正在本地识别 3 秒测试音频…" else "正在测试连接…"
        result == null -> return
        result.isSuccess -> result.getOrNull().orEmpty().ifBlank { "测试通过" }
        else -> result.exceptionOrNull()?.message ?: "测试没通过"
    }
    Text(text, style = RsType.caption, color = when {
        testing -> c.textSecondary
        result?.isSuccess == true -> c.good
        else -> c.critical
    })
}

@Composable
private fun LocalModelOptions(settings: AndroidTranscribeSettings) {
    val c=Rs.colors
    val backend by settings.backend.collectAsStateWithLifecycle()
    val language by settings.language.collectAsStateWithLifecycle()
    val actual by settings.localStatus.collectAsStateWithLifecycle()
    val revision by settings.modelRevision.collectAsStateWithLifecycle()
    val supported=LocalModels.npuSupported()
    val context = LocalContext.current
    val connection = remember(context) { LocalAsrConnection.get(context) }
    val lastEngine by connection.lastEngine.collectAsStateWithLifecycle()
    Text("本机离线识别", style=RsType.body,color=c.text)
    lastEngine?.let {
        Text("最近一段 · $it", style = RsType.subhead, color = c.accent)
    }
    Text("录音不出手机。按下面“多久转写一次”识别；说话期间模型常驻，安静 6 分钟后释放内存。", style=RsType.caption,color=c.textSecondary)
    val languageHint = if (BuildConfig.VOX_CPU) {
        val eligible = candidateFactory?.select(LocalAsrLanguage.Chinese, null) != null
        voxModelHint(language, eligible)
    } else null
    LocalLanguageChoice(language, languageHint, settings::setLanguage)
    Spacer(Modifier.height(10.dp))
    // 不支持 NPU 的手机不给选项，免得看到了却用不了
    if(supported) Choice(LocalBackend.entries.toList(),backend,{if (it == LocalBackend.Npu) "自动（优先 NPU）" else it.title}){settings.setBackend(it)}
    if (app.resound.transcribe.local.KirinRecognizer.candidate) {
        Choice(LocalBackend.entries.toList(), if (settings.kirinAuto) LocalBackend.Npu else LocalBackend.Cpu,
            { if (it == LocalBackend.Npu) "自动（试用 HiAI）" else it.title }) {
            settings.setKirinAuto(it == LocalBackend.Npu)
        }
        Text("自动语言模式下，用内置语音检查麒麟加速。检查失败、指定语言或超出长度时使用 CPU。",
            style=RsType.caption,color=c.textSecondary)
    } else Text(if(supported) "已识别 ${LocalModels.soc()}。自动模式优先使用匹配的 NPU，准备中或不可用时改用 CPU。" else LocalModels.npuUnsupportedReason(),style=RsType.caption,color=c.textSecondary)
    Text(actual,style=RsType.caption,color=c.accent)
    if (BuildConfig.VOX_CPU) {
        Spacer(Modifier.height(10.dp))
        Text("VoxNexus 28M · CPU · 已内置", style = RsType.subhead, color = c.text)
    }
    LocalBackend.entries.filter { it==LocalBackend.Cpu || supported }.forEach { mode ->
        val downloaded=remember(revision,mode){settings.modelReady(mode)}
        val work by remember(mode){LocalModels.downloadActive(context,LocalModels.workName(mode))}.collectAsStateWithLifecycle(null)
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment=Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(if (LocalModels.bundled) "SenseVoice · ${mode.name.uppercase()} · 已内置" else "SenseVoice · ${mode.name.uppercase()} · 下载约 ${LocalModels.spec(mode).archiveBytes/1_000_000} MB",style=RsType.subhead,color=c.text)
                Text(if(downloaded) "已就绪" else downloadLine(settings.downloadStatus(mode),work),style=RsType.caption,color=c.textSecondary)
            }
            // 有任务在跑或排队时也给“重试”：换新任务从断点接着下，不会被卡住的旧任务挡住
            val active=work!=null
            if(!downloaded) Pill(if(active || settings.downloadStatus(mode)!="未下载") "重试" else if (LocalModels.bundled) "准备" else "下载",filled=false){
                settings.download(mode,retry=active)
            }
        }
    }
    Text(if (LocalModels.bundled) "涛声 SenseVoice 端侧加速包 · 离线可用" else if(supported) "从官方 GitHub 下载，建议连 WiFi。CPU 模型作备用，NPU 识别不可用时自动改用。" else "从官方 GitHub 下载，建议连 WiFi。",style=RsType.caption,color=c.textTertiary)
}

/** 进度文字只在任务真的在跑时才可信；排队时说明在等什么，没任务时把过时的“下载 45%”改成可重试 */
internal fun downloadLine(status: String, work: androidx.work.WorkInfo.State?): String = when (work) {
    androidx.work.WorkInfo.State.RUNNING -> status
    androidx.work.WorkInfo.State.ENQUEUED -> if (LocalModels.bundled) "等待准备" else if (status.startsWith("下载中断")) status else "排队中：等网络连上后开始，或点重试"
    androidx.work.WorkInfo.State.BLOCKED -> "排队中"
    else -> if (LocalModels.bundled) (if (status.contains("失败") || status.contains("不足")) status else "待准备") else if (status.startsWith("下载 ") || status.startsWith("连接") || status.startsWith("校验") || status.startsWith("解压"))
        "下载中断（${status.substringAfter("下载 ").substringBefore(" ·")}），点重试接着下" else status
}

@Composable
private fun Divider() {
    Box(Modifier.padding(vertical = 16.dp).fillMaxWidth().height(0.5.dp).background(Rs.colors.separator))
}

/** 胶囊分段选择。 */
@Composable
private fun <T> Choice(options: List<T>, selected: T, label: (T) -> String, fill: Boolean = false, onSelect: (T) -> Unit) {
    val c = Rs.colors
    // fill：选项多时平分整行、文字放不下自动缩小，不会挤出屏幕或折成竖排
    Row(Modifier.then(if (fill) Modifier.fillMaxWidth() else Modifier).clip(CircleShape)
        .background(c.track).padding(3.dp)) {
        options.forEach { option ->
            val on = option == selected
            val bg by animateColorAsState(if (on) c.trackThumb else c.trackThumb.copy(alpha = 0f), spring(stiffness = Spring.StiffnessMediumLow), label = "choice")
            Box(Modifier.then(if (fill) Modifier.weight(1f) else Modifier).clip(CircleShape).background(bg).springClick { onSelect(option) }
                .padding(horizontal = if (fill) 4.dp else 16.dp, vertical = 7.dp), contentAlignment = Alignment.Center) {
                if (fill) Text(label(option), style = RsType.subhead, color = if (on) c.text else c.textSecondary, maxLines = 1, softWrap = false,
                    autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = RsType.subhead.fontSize))
                else Text(label(option), style = RsType.subhead, color = if (on) c.text else c.textSecondary)
            }
        }
    }
}

/**
 * 常用间隔或“自定义”填分钟数（15～720，安卓后台定时最短 15 分钟）。
 * 给了 [realtime] 时是转写用：实时 / 15 / 30 / 自定义；否则是整理用：15 / 30 / 60 / 自定义。
 */
@Composable
internal fun IntervalChoice(interval: Int, realtime: Boolean? = null, onRealtime: (Boolean) -> Unit = {}, onSet: (Int) -> Unit) {
    val c = Rs.colors
    // 转写：实时 / 15 / 30 / 自定义；整理：15 / 30 / 60 / 自定义。都是四个，一行放得下
    val presets = if (realtime != null) listOf(15, 30) else listOf(15, 30, 60)
    var custom by remember { mutableStateOf(interval !in presets) }
    var input by remember(interval) { mutableStateOf(if (interval in presets) "" else interval.toString()) }
    val value = input.toIntOrNull()
    val valid = value != null && value in MIN_INTERVAL..MAX_INTERVAL
    val options = (if (realtime != null) listOf(REALTIME) else emptyList()) + presets + CUSTOM
    val selected = when { realtime == true -> REALTIME; custom -> CUSTOM; else -> interval }
    Choice(options, selected, { when (it) { REALTIME -> "实时"; CUSTOM -> "自定义"; else -> "$it 分钟" } }, fill = true) {
        when (it) {
            REALTIME -> { custom = false; onRealtime(true) }
            CUSTOM -> { custom = true; if (realtime == true) onRealtime(false) }
            else -> { custom = false; if (realtime == true) onRealtime(false); onSet(it) }
        }
    }
    AnimatedVisibility(custom && realtime != true) {
        Column {
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                // 最多三位数，用小胶囊框+数字键盘，不撑满整行
                BasicTextField(input, { t -> input = t.filter(Char::isDigit).take(3) }, singleLine = true,
                    textStyle = RsType.body.copy(color = c.text, textAlign = TextAlign.Center), cursorBrush = SolidColor(c.accent),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    modifier = Modifier.width(76.dp),
                    decorationBox = { inner ->
                        Box(Modifier.clip(CircleShape).background(c.fill).padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                            if (input.isEmpty()) Text("如 20", style = RsType.body, color = c.textTertiary)
                            inner()
                        }
                    })
                Spacer(Modifier.width(8.dp))
                Text("分钟", style = RsType.subhead, color = c.textSecondary, modifier = Modifier.weight(1f))
                Pill(if (value == interval && valid) "已生效" else "保存", filled = valid && value != interval) {
                    if (valid && value != interval) onSet(value!!)
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(if (input.isEmpty() || valid) "可填 $MIN_INTERVAL～$MAX_INTERVAL 分钟；间隔越短越及时，也越费电" else "请填 $MIN_INTERVAL～$MAX_INTERVAL 之间的数",
                style = RsType.caption, color = if (input.isEmpty() || valid) c.textTertiary else c.warning)
        }
    }
}

private const val CUSTOM = -1
private const val REALTIME = -2

/** 区分说话人总开关 + 课堂模式（临时不分人，到点自动恢复） */
@Composable
private fun SpeakerOptions(local: Boolean) {
    val c = Rs.colors
    val speed = app.resound.AppGraph.asrSpeed
    val separate by speed.separateSpeakers.collectAsStateWithLifecycle()
    val classMode by speed.classMode.collectAsStateWithLifecycle()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("区分说话人与认人", style = RsType.body, color = c.text)
            Text(when {
                !separate -> "原话不标说话人，转写更快、更省电。多人同时在场时，其他人的话可能漏转。"
                local -> "原话标出谁在说，认出“我”和已命名的人。长录音在本机区分说话人会增加耗电。"
                else -> "原话标出谁在说，认出“我”和已命名的人"
            }, style = RsType.caption, color = c.textSecondary)
        }
        Toggle(separate) { speed.setSeparateSpeakers(it) }
    }
    if (!separate) return
    Divider()
    // 课堂模式已并进专题录音：选“培训”专题就临时不分人。升级前开着的课堂模式仍可在这里结束
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("临时不区分说话人", style = RsType.body, color = c.text)
        if (classMode.enabled) {
            Text(classModeLine(classMode, System.currentTimeMillis()), style = RsType.caption, color = c.accent)
            ClassModePicker(classMode, speed)
        } else {
            Text("上课、听讲座时开始一个“培训”专题：这段时间不分人，结束后出培训笔记", style = RsType.caption, color = c.textSecondary)
            if (app.resound.AppGraph.isTopicsReady) Text("开始培训专题 ›", style = RsType.subhead.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium), color = c.accent,
                modifier = Modifier.springClick { app.resound.ui.topic.TopicUi.starting = app.resound.topic.TopicKind.Training })
        }
    }
}

internal fun classModeLine(state: app.resound.transcribe.ClassModeState, now: Long): String {
    val endsAtMillis = state.endsAtMillis
    return when {
        !state.enabled -> "适合只有一个人主讲的上课、讲座：这段时间不区分说话人，转写更快，到点自动恢复。其他人插话可能漏转，多人讨论请别开"
        endsAtMillis == null -> "课堂模式中 · 手动结束前不区分说话人"
        else -> "课堂模式中 · " + java.time.Instant.ofEpochMilli(endsAtMillis).atZone(java.time.ZoneId.systemDefault())
            .toLocalTime().let { "%d:%02d".format(it.hour, it.minute) } + " 自动结束"
    }
}

/** 苹果风格开关，暖橙底。 */
@Composable
private fun Toggle(on: Boolean, onChange: (Boolean) -> Unit) = app.resound.ui.verify.RsToggle(on, onChange)

// ---------- 每段录音 ----------

@Composable
internal fun SegmentCard(seg: SegmentTranscript, modifier: Modifier, realtime: Boolean,
                        onPlaybackAction: (PlaybackTranscriptAction) -> Unit,
                        onRetry: () -> Unit = {}, onDelete: () -> Unit = {},
                        /** 多选时是否选中；不在多选为 null */
                        selected: Boolean? = null, onLongPress: () -> Unit = {}, onTap: () -> Unit = {},
                        /** 卡 297：在哪儿显示（原话页 / 首页），菜单按 [SegmentMenu] 里同一份清单取舍 */
                        place: SegmentPlace = SegmentPlace.TranscriptPage,
                        actions: SegmentActions = SegmentActions(),
                        /** 卡 297：首页收起长原话，只露前几句，点“展开”看全部；为 null 不收起 */
                        collapsedLines: Int? = null,
                        /** 卡 297：卡片底部一行（首页标“等着整理 / 已整理成某事”） */
                        footer: (@Composable () -> Unit)? = null) {
    val c = Rs.colors
    val bg by animateColorAsState(if (selected == true) c.accentSoft else c.card, label = "segSel")
    // 长按整张卡进入多选；多选时点卡片勾选（原话里的点按播放等暂停）
    Box(modifier) {
    RsCard(Modifier.animateContentSize().combinedClickable(
        interactionSource = remember { MutableInteractionSource() }, indication = null,
        onClick = {}, onLongClick = onLongPress,
    ), padding = PaddingValues(horizontal = 18.dp, vertical = 16.dp), color = bg) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AnimatedVisibility(selected != null) {
                Box(Modifier.padding(end = 10.dp)) { app.resound.ui.today.SelectCircle(selected == true) }
            }
            Text(formatClock(seg.startAt), style = RsType.headline, color = c.text)
            val end = formatClock(seg.endAt)
            Text(
                (if (end == formatClock(seg.startAt)) "" else " – $end") + " · ${formatDuration(seg.endAt - seg.startAt, seconds = true)}",
                style = RsType.subhead,
                color = c.textSecondary,
                modifier = Modifier.weight(1f),
            )
            StatusChip(seg)
            // 长按才有的操作放一个看得见的入口：播放、复制、多选，并提示长按一句话还能做什么
            if (selected == null) SegmentMenu(seg, place, actions)
        }
        // 卡 324：导入的录音标明来自哪个文件，点了看这次导入
        seg.importRecordId?.let { id ->
            Text("导入 · ${seg.importName.orEmpty().substringBeforeLast('.')}", style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = c.accent,
                maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp).springClick { if (selected == null) PlayerNav.openImport = id })
        }
        Spacer(Modifier.height(10.dp))
        AnimatedContent(seg.status, transitionSpec = { fadeIn(tween(300)) togetherWith fadeOut(tween(150)) }, label = "segBody") { status ->
            when (status) {
                TranscriptStatus.Done -> if (collapsedLines == null || seg.lines.size <= collapsedLines + 1) PlaybackHeldDone(seg, onPlaybackAction)
                    else CollapsibleLines(seg, collapsedLines, onPlaybackAction)
                TranscriptStatus.Running -> Placeholder()
                TranscriptStatus.Pending -> Note(if (realtime) "马上转写" else "等下一轮转写")
                TranscriptStatus.Empty -> Note("只有声音，没识别出说话内容")
                TranscriptStatus.Failed -> Note(seg.error ?: "没转成功，可以在上面点重试", c.critical)
                TranscriptStatus.SkippedPlayback -> SkippedPlaybackActions(seg, onPlaybackAction)
                // 修不好的：灰色说明 + 删除；不再挂红字提醒
                TranscriptStatus.Abandoned -> FailedActions(seg.error ?: "录音损坏，无法转写", retry = null, onDelete = onDelete)
                // 忽略的、或失败超过 3 天的：灰色说明 + 重试 / 删除
                TranscriptStatus.Quiet -> FailedActions(seg.error ?: "多次转写失败", retry = if (seg.audioAvailable) onRetry else null, onDelete = onDelete)
            }
        }
        footer?.let { Spacer(Modifier.height(10.dp)); it() }
    }
    // 多选时整张卡盖一层：点 = 勾选，长按 = 选到这段（原话里的点按播放暂停）
    if (selected != null) Box(Modifier.matchParentSize().combinedClickable(
        interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onTap, onLongClick = onLongPress))
    }
}

/** 卡 297：段落卡显示在哪儿。菜单项只有 [SegmentMenu] 里一份清单，每项写明在哪儿显示，以后改菜单两处一起变 */
internal enum class SegmentPlace { TranscriptPage, Home }

/** 段落卡菜单的动作；没传的项不显示 */
internal class SegmentActions(
    val play: (() -> Unit)? = null,
    val copy: (() -> Unit)? = null,
    val export: (() -> Unit)? = null,
    /** 原话页：进入多选；首页：跳到原话页并勾上这段 */
    val select: (() -> Unit)? = null,
    /** 首页：在原话页打开这段 */
    val openPage: (() -> Unit)? = null,
)

@Composable
private fun SegmentMenu(seg: SegmentTranscript, place: SegmentPlace, actions: SegmentActions) {
    val c = Rs.colors
    var open by remember { mutableStateOf(false) }
    val hasLines = seg.lines.isNotEmpty()
    // 同一份清单：标签、出现条件、在哪儿显示都写在这里
    val items = buildList<Pair<String, () -> Unit>> {
        if (hasLines && seg.audioAvailable) actions.play?.let { add("播放这段" to it) }
        if (hasLines) actions.copy?.let { add("复制这段原话" to it) }
        if (hasLines) actions.export?.let { add("导出这段" to it) }
        actions.select?.let { add("多选（导出、删除、重新转写）" to it) }
        if (place == SegmentPlace.Home) actions.openPage?.let { add("在原话页打开" to it) }
    }
    if (items.isEmpty()) return
    Box {
        Text("⋯", style = RsType.headline, color = c.textSecondary,
            modifier = Modifier.padding(start = 6.dp).clip(CircleShape).springClick { open = true }.padding(horizontal = 10.dp, vertical = 2.dp))
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, containerColor = c.card) {
            items.forEach { (label, run) -> DropdownMenuItem(text = { Text(label, style = RsType.body, color = c.text) }, onClick = { open = false; run() }) }
            if (hasLines) Text("长按一句话：修改文字、标说话人、加入热词", style = RsType.caption, color = c.textTertiary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).widthIn(max = 220.dp))
        }
    }
}

/**
 * 卡 297：首页里长原话先收起，只露前 [shown] 句；每点一次多展开 20 句。
 * 分块画：每块单独记住，展开时只画新加的 20 句，已经画好的不重画，几百句的长会议也不顿。
 * 播放仍按整段顺序往下播；滑出屏幕后回到收起，回来时不用一次重画几百句。
 */
@Composable
private fun CollapsibleLines(seg: SegmentTranscript, shown: Int, onAction: (PlaybackTranscriptAction) -> Unit) {
    val c = Rs.colors
    var count by remember(seg.segmentId) { androidx.compose.runtime.mutableIntStateOf(shown) }
    val chunks = remember(seg.lines, shown) { listOf(seg.lines.take(shown)) + seg.lines.drop(shown).chunked(20) }
    val all = count >= seg.lines.size
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        var drawn = 0
        chunks.forEachIndexed { k, chunk ->
            if (drawn >= count) return@forEachIndexed
            androidx.compose.runtime.key(k) { SpeakerLines(chunk, playlist = seg.lines) }
            drawn += chunk.size
        }
        val left = seg.lines.size - count
        Text(when { all -> "收起"; count == shown && left <= 20 -> "展开全部 ${seg.lines.size} 句"; else -> "再展开 ${minOf(20, left)} 句（还有 $left 句）" },
            style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.accent,
            modifier = Modifier.clip(CircleShape).springClick { count = if (all) shown else count + 20 }.padding(horizontal = 4.dp, vertical = 4.dp))
        if (seg.playbackDigestReview == app.resound.transcribe.PlaybackDigestReview.AwaitingApproval) Row(verticalAlignment = Alignment.CenterVertically) {
            Note(heldNote(seg), modifier = Modifier.weight(1f))
            Pill("参与整理", filled = false, onClick = { onAction(PlaybackTranscriptAction.IncludeInNextDigest) })
        }
    }
}

/** 卡 192：外放片段的原声按用户设的保留天数删除，删了就不能“仍然转写”，所以标出还剩几天 */
@Composable
internal fun skippedAudioHint(seg: SegmentTranscript): String {
    if (!seg.audioAvailable) return "，原声已删除"
    if (!app.resound.AppGraph.isOriginalAudioReady) return ""
    val days by app.resound.AppGraph.originalAudio.retentionDays.collectAsStateWithLifecycle()
    // 外放片段生成时就算“完成”，完成时间即录音结束时间
    val left = app.resound.transcribe.originalAudioRemainingDays(seg.endAt, "SkippedPlayback", days, false, System.currentTimeMillis())
    return when (left) {
        null -> ""
        0, 1 -> "，原声 1 天内删除"
        else -> "，原声还留 $left 天"
    }
}

/** 没转成功、不再提醒的段：灰色原因，右边“重试”“删除”；删除点两次才删 */
@Composable
private fun FailedActions(reason: String, retry: (() -> Unit)?, onDelete: () -> Unit) {
    val c = Rs.colors
    var armed by remember { mutableStateOf(false) }
    LaunchedEffect(armed) { if (armed) { delay(3000); armed = false } }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Note(reason, modifier = Modifier.weight(1f))
        // 转写失败可以直接反馈，错误编号（若有）一并带上
        if (app.resound.AppGraph.feedback != null) {
            Text("反馈", style = RsType.subhead, color = c.accent, maxLines = 1, modifier = Modifier.springClick {
                app.resound.ui.settings.FeedbackNav.open("transcribe", Regex("E-[0-9A-Z]{8}|L-[0-9A-HJKMNP-TV-Z]{6}").find(reason)?.value)
            }.padding(horizontal = 8.dp, vertical = 8.dp))
        }
        if (retry != null) { Pill("重试", filled = false, onClick = retry); Spacer(Modifier.width(8.dp)) }
        Text(if (armed) "确认删除" else "删除", style = RsType.subhead.copy(fontWeight = FontWeight.Medium),
            color = if (armed) Color.White else c.critical,
            maxLines = 1,
            // 同待办多选的删除：缩放在外、背景按形状画，避免真机上红底丢失只剩白字
            modifier = Modifier.springClick { if (armed) onDelete() else armed = true }
                .background(if (armed) c.critical else c.critical.copy(alpha = 0.08f), CircleShape).padding(horizontal = 14.dp, vertical = 8.dp))
    }
}

@Composable
internal fun Note(text: String, color: Color = Rs.colors.textTertiary, modifier: Modifier = Modifier) {
    Text(text, style = RsType.subhead, color = color, modifier = modifier)
}

/** 真实进度环：知道总数时按完成比例画，不知道时转圈 */
@Composable
fun ProgressRing(done: Int, total: Int, color: Color, modifier: Modifier) {
    if (total > 0) {
        val p by androidx.compose.animation.core.animateFloatAsState((done.toFloat() / total).coerceIn(0f, 1f), label = "ring")
        CircularProgressIndicator(progress = { p }, modifier = modifier, color = color, strokeWidth = 1.8.dp, trackColor = color.copy(alpha = 0.2f))
    } else {
        CircularProgressIndicator(modifier, color = color, strokeWidth = 1.8.dp)
    }
}

/** “转写中 3/37” */
fun runLabel(done: Int, total: Int, verb: String = "转写中") = if (total > 0) "$verb ${minOf(done + 1, total)}/$total" else verb

/** 原话：同一说话人连续的句子并成一组，左侧是说话人标记。 */
@Composable
fun SpeakerLines(lines: List<TranscriptLine>, playlist: List<TranscriptLine> = lines) {
    val c = Rs.colors
    val voiceprint = LocalVoiceprint.current
    val context = LocalContext.current
    val groups = remember(lines) {
        lines.fold(mutableListOf<MutableList<TranscriptLine>>()) { acc, line ->
            val last = acc.lastOrNull()
            if (last != null && last.first().segmentId == line.segmentId && last.first().speakerKey() == line.speakerKey() && (line.speakerTag != null || line.speakerName != null)) last += line else acc += mutableListOf(line)
            acc
        }
    }
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val multi = lines.mapNotNull { it.speakerKey() }.distinct().size > 1
    val marks = LocalLineMarks.current ?: if (AppGraph.isMarksReady && lines.isNotEmpty()) {
        val observed = observeLineMarks(lines.minOf { it.startAt }, lines.maxOf { it.endAt } + app.resound.marks.MARK_GRACE_MS + 1)
        remember(observed) { observed.groupBy { it.lineId } }
    } else emptyMap()
    var menuFor by remember { mutableStateOf<Long?>(null) }
    var assignFor by remember { mutableStateOf<Long?>(null) }
    var hotwordFrom by remember { mutableStateOf<String?>(null) }
    // 卡 211：原地修改一句原话；改完已整理过的句子提示“重新整理这件事”
    var editing by remember { mutableStateOf<Long?>(null) }
    var draft by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    val editScope = rememberCoroutineScope()
    val playSource = LocalPlaySource.current
    // 哪些录音段还有原声：有的在时间旁显示 ▶，点句子就从这句播起
    // null 表示还没查到（加载中或查询失败），不能当成"没有原声"
    val audioState by AudioAvailability.rememberPlayable(lines)
    val playable = audioState.orEmpty()
    // 卡 205：外放期间的句子标“外放”（只标记、不过滤），有 App/节目名就带上
    val playbackLines by androidx.compose.runtime.produceState(emptyMap<Long, app.resound.transcribe.SentencePlayback>(), lines) {
        val source = runCatching { app.resound.AppGraph.playbackSentences }.getOrNull()
        value = if (source == null) emptyMap() else lines.map { it.segmentId }.filter { it > 0 }.distinct().flatMap { id ->
            runCatching { source.forSegment(id) }.getOrDefault(emptyList())
        }.filter { it.playing }.associateBy { it.lineId }
    }
    fun tap(line: TranscriptLine) {
        when {
            LinePlayer.currentLineId == line.id -> LinePlayer.toggle()
            // 还不知道有没有原声：直接交给播放器去找，找不到它会说明原因
            line.segmentId in playable || (audioState == null && line.segmentId > 0) ->
                LinePlayer.play(context, playlist, playlist.indexOf(line), playSource)
            line.segmentId > 0 -> Toast.makeText(context, AudioAvailability.missingHint(line), Toast.LENGTH_SHORT).show()
        }
    }
    hotwordFrom?.let { text -> AddHotwordSheet(text) { hotwordFrom = null } }
    fun saveEdit(line: TranscriptLine) {
        val text = draft.trim()
        if (text.isEmpty() || saving) return
        if (text == line.text) { editing = null; return }
        saving = true
        editScope.launch {
            val ok = runCatching { app.resound.AppGraph.transcripts.editLine(line.id, text) }.getOrDefault(false)
            saving = false
            if (!ok) { Toast.makeText(context, "没改成，请再试一次", Toast.LENGTH_SHORT).show(); return@launch }
            editing = null
            LinePlayer.replaceText(line.id, text)
            Toast.makeText(context, if (line.eventId != null) "已保存，可在事件详情重新整理" else "原话已修改，之后整理会用新的文字", Toast.LENGTH_SHORT).show()
        }
    }
    androidx.compose.foundation.text.selection.DisableSelection {
        assignFor?.let { id -> voiceprint?.let { app.resound.ui.voiceprint.AssignPersonDialog(it, id) { assignFor = null } } }
    }
    // 声纹弹出菜单在独立窗口，不能继承详情页的文本选择注册器。
    androidx.compose.foundation.text.selection.DisableSelection {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        groups.forEach { group ->
            val first = group.first()
            val labeled = multi || first.speakerTag != null || first.speakerName != null || first.maybeMe()
            Box {
                // 长按一段话：纠正“是我说的 / 不是我说的 / 是谁说的”，声纹会记住
                Row(
                    Modifier.fillMaxWidth().combinedClickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                        onLongClick = { menuFor = first.id },
                    ),
                ) {
                    if (labeled) {
                        SpeakerBadge(first)
                        Spacer(Modifier.width(10.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        // 说话人和时间同一行；时间用灰色，一组只标开头那句的时间
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 3.dp, bottom = 1.dp)) {
                            if (labeled) {
                                Text(speakerLabel(first), style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = speakerColor(first))
                                Spacer(Modifier.width(6.dp))
                            }
                            Text(lineTime(first.startAt), style = RsType.caption, color = c.textTertiary)
                            if (first.segmentId in playable) {
                                Spacer(Modifier.width(6.dp))
                                Text("▶", style = RsType.caption, color = c.accent)
                            }
                            first.voiceInput?.let { v ->
                                Spacer(Modifier.width(6.dp))
                                Text("⌨ 语音输入 · ${v.app}" + (v.title?.let { " · $it" } ?: ""), style = RsType.caption.copy(fontWeight = FontWeight.Medium),
                                    color = c.accent, maxLines = 1, modifier = Modifier.clip(CircleShape).background(c.accentSoft).padding(horizontal = 8.dp, vertical = 1.dp))
                            }
                        }
                        group.forEach { line ->
                            // 正在播的那句高亮，并滚到能看见的位置
                            val now = LinePlayer.currentLineId == line.id
                            val bg by androidx.compose.animation.animateColorAsState(if (now) c.accentSoft else Color.Transparent, label = "playing")
                            val seen = remember(line.id) { androidx.compose.foundation.relocation.BringIntoViewRequester() }
                            androidx.compose.runtime.LaunchedEffect(now) { if (now) runCatching { seen.bringIntoView() } }
                            val heard = playbackLines[line.id]
                            if (editing == line.id) {
                                LineEditor(draft, { draft = it }, saving, onCancel = { editing = null }, onSave = { saveEdit(line) })
                            } else {
                                val shown = androidx.compose.ui.text.buildAnnotatedString {
                                    if (heard != null) {
                                        withStyle(androidx.compose.ui.text.SpanStyle(color = c.textTertiary, fontSize = RsType.caption.fontSize, background = c.fill)) {
                                            append(" 外放" + (listOfNotNull(heard.appName, heard.title).firstOrNull()?.let { " · ${it.take(12)}" } ?: "") + " ")
                                        }
                                        append("  ")
                                    }
                                    if (!marks[line.id].isNullOrEmpty()) {
                                        withStyle(androidx.compose.ui.text.SpanStyle(color = c.accent, fontWeight = FontWeight.Medium)) {
                                            append("📍标记  ")
                                        }
                                    }
                                    append(line.text)
                                    // 卡 211：人工改过的句子末尾标一下
                                    if (line.edited) withStyle(androidx.compose.ui.text.SpanStyle(color = c.textTertiary, fontSize = RsType.caption.fontSize)) { append("  已修正") }
                                }
                                Text(shown, style = RsType.body, color = if (now) c.accent else c.text, modifier = Modifier.fillMaxWidth()
                                    .bringIntoViewRequester(seen).clip(RoundedCornerShape(8.dp)).background(bg).combinedClickable(
                                    interactionSource = remember(line.id) { MutableInteractionSource() }, indication = null,
                                    onClick = { tap(line) }, onLongClick = { menuFor = line.id },
                                ).padding(vertical = 2.dp, horizontal = if (now) 6.dp else 0.dp))
                                line.voiceInput?.let { VoiceInputContext(it) }
                            }
                        }
                    }
                }
                run {
                    val selected = group.find { it.id == menuFor } ?: first
                    DropdownMenu(expanded = group.any { it.id == menuFor }, onDismissRequest = { menuFor = null }, containerColor = c.card) {
                        if (AppGraph.isMarksReady && selected.segmentId > 0 && selected.id > 0) {
                            val marked = marks[selected.id].orEmpty()
                            if (marked.isEmpty()) DropdownMenuItem(text = { Text("标记", style = RsType.body, color = c.text) }, onClick = {
                                menuFor = null
                                editScope.launch {
                                    val message = runCatching {
                                        val mark = AppGraph.marks.atAudio(selected.startAt, selected.segmentId, selected.id)
                                        app.resound.marks.MarkFeedback.text(mark.at)
                                    }.getOrDefault("标记失败，请重试")
                                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                                }
                            })
                            marked.forEach { mark ->
                                DropdownMenuItem(text = { Text("取消标记 · ${markClock(mark.at)}", style = RsType.body, color = c.text) }, onClick = {
                                    menuFor = null
                                    editScope.launch { removeMark(context, mark.id) }
                                })
                            }
                        }
                        DropdownMenuItem(text = { Text("复制这段", style = RsType.body, color = c.text) }, onClick = {
                            clipboard.setText(androidx.compose.ui.text.AnnotatedString(selected.text))
                            menuFor = null
                            Toast.makeText(context, "已复制这段原话", Toast.LENGTH_SHORT).show()
                        })
                        // 卡 211：认错的字直接改；视同一次只换原话的重新转写，事件不自动变
                        DropdownMenuItem(text = { Text("修改文字", style = RsType.body, color = c.text) }, onClick = {
                            draft = selected.text; editing = selected.id; menuFor = null
                        })
                        if (selected.segmentId in playable) DropdownMenuItem(text = { Text("从这里播放", style = RsType.body, color = c.text) }, onClick = {
                            LinePlayer.play(context, playlist, playlist.indexOf(selected), playSource); menuFor = null
                        })
                        // 认错的词加进热词：以后转写认得准，整理时也会按热词纠正同音字
                        if (app.resound.AppGraph.isHotwordsReady) DropdownMenuItem(text = { Text("加入热词", style = RsType.body, color = c.text) }, onClick = {
                            hotwordFrom = selected.text; menuFor = null
                        })
                        // 语音输入的句子本来就是你说的，不用纠正说话人
                        if (voiceprint != null && selected.voiceInput == null) {
                        DropdownMenuItem(text = { Text("是我说的", style = RsType.body, color = c.text) }, onClick = {
                            menuFor = null
                            editScope.launch { Toast.makeText(context, app.resound.ui.voiceprint.progressAfterMark(voiceprint, selected.id), Toast.LENGTH_SHORT).show() }
                        })
                        // 已经写着别人的名字时，“不是我”没有意义
                        if (selected.speakerName == null || selected.speakerName == "我") DropdownMenuItem(text = { Text("不是我说的", style = RsType.body, color = c.text) }, onClick = {
                            voiceprint.markNotMe(selected.id); menuFor = null
                            Toast.makeText(context, "已记下，这段不再标成你", Toast.LENGTH_SHORT).show()
                        })
                        DropdownMenuItem(text = { Text("是谁说的…", style = RsType.body, color = c.text) }, onClick = {
                            assignFor = selected.id; menuFor = null
                        })
                        }
                    }
                }
            }
        }
    }
    }
}

/** 语音输入时屏幕上的上下文：默认收起，点开看之前的内容和之后的回复 */
@Composable
private fun VoiceInputContext(v: app.resound.transcribe.VoiceInputMeta) {
    val c = Rs.colors
    if (v.before == null && v.after == null) return
    var open by remember { mutableStateOf(false) }
    Column(Modifier.padding(top = 4.dp).fillMaxWidth().clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
        .background(c.fill).springClick { open = !open }.padding(horizontal = 12.dp, vertical = 8.dp)) {
        Text(if (open) "当时的上下文 · 收起" else "当时的上下文 · 点开看", style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = c.textSecondary)
        androidx.compose.animation.AnimatedVisibility(open) {
            Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                v.before?.let {
                    Text("之前", style = RsType.caption, color = c.textTertiary)
                    Text(it, style = RsType.subhead, color = c.textSecondary)
                }
                v.after?.let {
                    Text("之后的回复", style = RsType.caption, color = c.textTertiary)
                    Text(it, style = RsType.subhead, color = c.textSecondary)
                }
            }
        }
    }
}

/** 复制一段原话（原话页、首页共用，格式一致） */
internal fun copySegment(context: android.content.Context, seg: SegmentTranscript) {
    val text = seg.lines.sortedBy { it.startAt }.joinToString("\n") { l -> "${lineTime(l.startAt)} ${speakerLabel(l)}：${l.text}" }
    (context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
        .setPrimaryClip(android.content.ClipData.newPlainText("原话", text))
    Toast.makeText(context, "已复制这段原话", Toast.LENGTH_SHORT).show()
}

private fun lineTime(at: Long) = java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.systemDefault())
    .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"))

/** 声纹分数在“可能是我”区间，但还没确定 */
private fun TranscriptLine.maybeMe() = speakerName == null && (speakerScore ?: 0f) >= VoiceprintThresholds.MAYBE

private fun TranscriptLine.speakerKey() = speakerName ?: if (maybeMe()) "可能是我" else speakerTag

private fun speakerLabel(line: TranscriptLine): String =
    line.speakerName ?: if (line.maybeMe()) "可能是我？" else line.speakerTag?.let { tag -> if (tag.startsWith("uncertain:")) "待确认" else "说话人 ${tag.toIntOrNull()?.plus(1) ?: tag}" } ?: "未知"

@Composable
private fun speakerColor(line: TranscriptLine): Color {
    val c = Rs.colors
    if (line.speakerName == "我") return c.accent
    if (line.maybeMe()) return c.accent.copy(alpha = 0.6f)
    val palette = if (c.isDark) {
        listOf(c.accent, Color(0xFF6CC3BB), Color(0xFFA897D8), Color(0xFFE48FA8), Color(0xFF8DB8E8))
    } else {
        listOf(c.accent, Color(0xFF2E9C93), Color(0xFF7E68C2), Color(0xFFCC5E82), Color(0xFF4F86C6))
    }
    val key = line.speakerKey() ?: return c.textTertiary
    val index = key.toIntOrNull() ?: (key.hashCode() and 0x7fffffff)
    return palette[index % palette.size]
}

@Composable
private fun SpeakerBadge(line: TranscriptLine) {
    val color = speakerColor(line)
    val initial = line.speakerName?.take(1) ?: if (line.maybeMe()) "?" else line.speakerTag?.toIntOrNull()?.plus(1)?.toString() ?: "?"
    Box(
        Modifier.padding(top = 1.dp).size(26.dp).clip(CircleShape).background(color.copy(alpha = 0.14f)),
        contentAlignment = Alignment.Center,
    ) { Text(initial, style = RsType.caption.copy(fontWeight = FontWeight.SemiBold), color = color) }
}

/** 转写中：两条呼吸的占位文字条。 */
@Composable
private fun Placeholder() {
    val c = Rs.colors
    val t = rememberInfiniteTransition(label = "placeholder")
    val a by t.animateFloat(0.35f, 0.8f, infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Reverse), label = "a")
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(1f, 0.62f).forEach { w ->
            Box(Modifier.fillMaxWidth(w).height(12.dp).clip(CircleShape).background(c.separator.fade(a)))
        }
    }
}

/** 原话页多选的底部两行：✕ · 已选 N 段 · 共几分几秒 · 全选；播放 · 导出 · 复制原话 · 删除 */
@Composable
private fun BoxScope.SegmentSelectBar(selection: app.resound.ui.today.TimelineSelection, order: List<Long>, chosen: List<SegmentTranscript>, bottomPadding: androidx.compose.ui.unit.Dp,
                                      onTop: (Float) -> Unit, onPlay: () -> Unit, onExport: () -> Unit, onCopy: () -> Unit, onDelete: () -> Unit, onRetranscribe: () -> Unit = {}) {
    val c = Rs.colors
    AnimatedVisibility(selection.active, Modifier.align(Alignment.BottomCenter)) {
        val n = chosen.size
        val total = chosen.sumOf { it.endAt - it.startAt }
        val all = order.isNotEmpty() && order.all { it in selection.ids }
        Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = bottomPadding + 12.dp).fillMaxWidth()
            .shadow(if (c.isDark) 0.dp else 16.dp, RoundedCornerShape(26.dp), ambientColor = c.shadow, spotColor = c.shadow)
            .clip(RoundedCornerShape(26.dp)).background(c.card).onGloballyPositioned { onTop(it.boundsInRoot().top) }.padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("✕", style = RsType.headline, color = c.textSecondary, modifier = Modifier.clip(CircleShape).springClick { selection.exit() }.padding(horizontal = 12.dp, vertical = 6.dp))
                Text(if (n == 0) "选择录音" else "已选 $n 段 · 共 ${formatDuration(total, seconds = true)}", style = RsType.body.copy(fontWeight = FontWeight.SemiBold),
                    color = c.text, maxLines = 1, modifier = Modifier.weight(1f))
                Text(if (all) "全不选" else "全选", style = RsType.body.copy(fontWeight = FontWeight.Medium), color = c.accent,
                    modifier = Modifier.clip(CircleShape).springClick { if (all) selection.removeAll(order) else selection.addAll(order) }.padding(horizontal = 12.dp, vertical = 6.dp))
            }
            Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BarAction("▶ 播放", c.accentSoft, c.accent, n > 0, Modifier.weight(1f), onPlay)
                BarAction("导出", c.accent, c.onAccent, n > 0, Modifier.weight(1f), onExport)
                BarAction("复制", c.fill, c.text, n > 0, Modifier.weight(1f), onCopy)
                if (app.resound.AppGraph.isRedoReady) BarAction("重新转写", c.fill, c.text, n > 0, Modifier.weight(1.4f), onRetranscribe)
                BarAction("删除", c.critical.copy(alpha = 0.1f), c.critical, n > 0, Modifier.weight(1f), onDelete)
            }
        }
    }
}

@Composable
private fun BarAction(text: String, bg: Color, fg: Color, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Box(modifier.clip(CircleShape).background(bg.copy(alpha = bg.alpha * if (enabled) 1f else 0.4f)).springClick { if (enabled) onClick() }
        .padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
        Text(text, style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold), color = fg.copy(alpha = if (enabled) 1f else 0.4f), maxLines = 1)
    }
}

/** 批量删除录音确认：写清楚删什么、不删什么 */
@Composable
private fun DeleteSegmentsSheet(count: Int, onConfirm: suspend () -> Unit, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    app.resound.ui.verify.RsSheet("删除 $count 段录音？", "录音和原话会一起删除，整理出的事件不受影响；删除后无法恢复", onDismiss = { if (!busy) onDismiss() }) {
        app.resound.ui.verify.ActionButton(if (busy) "正在删除…" else "删除 $count 段", app.resound.ui.verify.ActionKind.Danger, enabled = !busy) {
            busy = true; failure = null
            scope.launch {
                try { onConfirm() }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { failure = if (e is app.resound.privacy.FileCleanupPending) e.message else "删除失败，请重试。" }
                finally { busy = false }
            }
        }
        failure?.let { Text(it, color = Rs.colors.critical, style = RsType.subhead) }
        app.resound.ui.verify.ActionButton("取消", app.resound.ui.verify.ActionKind.Secondary, enabled = !busy) { onDismiss() }
    }
}

/** 卡 211：原地改一句原话。多行输入，下面“取消 / 保存”；空着不能保存 */
@Composable
internal fun LineEditor(value: String, onChange: (String) -> Unit, saving: Boolean, onCancel: () -> Unit, onSave: () -> Unit) {
    val c = Rs.colors
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    androidx.compose.runtime.LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        androidx.compose.foundation.text.BasicTextField(value, onChange, textStyle = RsType.body.copy(color = c.text),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(c.accent),
            modifier = Modifier.fillMaxWidth().focusRequester(focus).clip(RoundedCornerShape(10.dp)).background(c.fill)
                .border(1.dp, c.accent.copy(alpha = 0.5f), RoundedCornerShape(10.dp)).padding(horizontal = 10.dp, vertical = 8.dp))
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("改完之后，已整理的事件不会自动变", style = RsType.caption, color = c.textTertiary, modifier = Modifier.weight(1f))
            Pill("取消", filled = false, onClick = onCancel)
            Spacer(Modifier.width(8.dp))
            Pill(if (saving) "保存中" else "保存", filled = value.isNotBlank() && !saving) { if (value.isNotBlank()) onSave() }
        }
    }
}

/** 卡 212：自定义转写分两种接口格式，各存一套地址、模型、密钥；OpenAI 兼容可选说话人格式 */
@Composable
private fun CustomTranscribeForm(advanced: app.resound.transcribe.AndroidTranscribeSettings, hasKey: Boolean, hint: String?) {
    val c = Rs.colors
    val api by advanced.customApi.collectAsStateWithLifecycle()
    val keyState by advanced.customKeyState.collectAsStateWithLifecycle()
    val capability by advanced.customCapability.collectAsStateWithLifecycle()
    val qwen = api == app.resound.transcribe.CustomAsrApi.Qwen
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("接口格式", style = RsType.body, color = c.text, modifier = Modifier.weight(1f))
        app.resound.ui.skills.Segments(listOf("OpenAI 兼容", "阿里百炼"), if (qwen) 1 else 0) {
            advanced.setCustomApi(if (it == 1) app.resound.transcribe.CustomAsrApi.Qwen else app.resound.transcribe.CustomAsrApi.OpenAi)
        }
    }
    Spacer(Modifier.height(14.dp))
    // 换接口时整张表单按那一套的已存值重新载入，输入框里没保存的内容不带过去
    key(api) {
        CustomModelForm(advanced.customEndpoint, advanced.customModel, hasKey,
            if (qwen) "阿里云百炼千问录音识别（qwen-audio-3.1-asr-flash 等），每段最长 5 分钟，自带说话人区分。" else "自定义音频转写服务（OpenAI 兼容）",
            advanced::fetchModels, advanced::saveCustomAll,
            app.resound.ui.settings.EndpointModeUi(advanced.customEndpointMode, advanced.customPrompt, advanced::setCustomPrompt,
                advanced::saveCustomAll, keyState, capability, qwen,
                hasSavedKey = advanced::hasCustomKey,
                clearKey = {
                    check(advanced.source.value == TranscribeSource.Custom && advanced.customApi.value == api)
                    advanced.clearKey()
                },
                test = { address, name, secret, mode -> advanced.testCustomInput(api, address, name, secret, mode) },
                hint = hint))
    }
    Spacer(Modifier.height(4.dp))
}
