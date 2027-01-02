package app.resound.ui.settings

import android.graphics.BitmapFactory
import android.util.Base64
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.resound.AppGraph
import app.resound.feedback.FeedbackEditor
import app.resound.feedback.FeedbackRepository
import app.resound.feedback.FeedbackSource
import app.resound.feedback.FeedbackTask
import app.resound.feedback.FeedbackTicket
import app.resound.feedback.SEND_FAILED
import app.resound.feedback.feedbackRecordInfo
import app.resound.ui.ShellNav
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.ActionButton
import app.resound.ui.verify.ActionKind
import app.resound.ui.verify.Dot
import app.resound.ui.verify.Pill
import app.resound.ui.verify.RsCard
import app.resound.ui.verify.RsSheet
import app.resound.ui.verify.RsToggle
import app.resound.ui.verify.springClick
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 从各处打开问题反馈：闪退、出错提示带上来源和错误编号；通知带单号直接进详情 */
object FeedbackNav {
    data class Request(val source: String, val errorRef: String? = null, val ticket: String? = null, val at: Long = System.nanoTime())
    val request = MutableStateFlow<Request?>(null)

    fun open(source: String = "settings", errorRef: String? = null) {
        request.value = Request(source, errorRef)
        ShellNav.openSettings(SettingsPage.Feedback)
    }

    fun openTicket(id: String) {
        request.value = Request("settings", ticket = id)
        ShellNav.openSettings(SettingsPage.Feedback)
    }
}

private fun placeholder(source: FeedbackSource) = when (source) {
    FeedbackSource.crash -> "涛声刚才意外退出了，可以说说当时在做什么"
    FeedbackSource.transcribe -> "刚才转写没成功，可以补充一下当时的情况"
    FeedbackSource.digest -> "刚才整理没成功，可以补充一下当时的情况"
    FeedbackSource.official -> "刚才官方服务出错了，可以补充一下当时的情况"
    FeedbackSource.recording -> "录音哪里不对？比如漏录、没声音、停了"
    else -> "遇到了什么问题？说说当时在做什么"
}

private fun clock(at: Long): String {
    val time = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault())
    val pattern = when (time.toLocalDate()) {
        LocalDate.now() -> "HH:mm"
        LocalDate.now().minusDays(1) -> "昨天 HH:mm"
        else -> if (time.year == LocalDate.now().year) "M月d日 HH:mm" else "yyyy年M月d日"
    }
    return time.format(DateTimeFormatter.ofPattern(pattern))
}

/** 设置 → 帮助与关于 → 问题反馈：上面写反馈，下面是我的反馈；点一单进入对话 */
@Composable
internal fun FeedbackPage(repository: FeedbackRepository, bottom: Dp) {
    val request by FeedbackNav.request.collectAsState()
    val state by repository.state.collectAsStateWithLifecycle()
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    var record by remember { mutableStateOf<String?>(null) }
    val source = request?.source?.let { s -> FeedbackSource.entries.find { it.name == s } } ?: FeedbackSource.settings
    val errorRef = request?.errorRef
    LaunchedEffect(request?.at) { request?.ticket?.let { openId = it } }
    LaunchedEffect(Unit) { runCatching { repository.refresh() } }
    DisposableEffect(Unit) { onDispose { FeedbackNav.request.value = null } }

    val ticket = state.tickets.find { it.id == openId }
    // 预览页会移除原来的 Composer。把编辑器留在动画外，返回时仍发送用户刚看过的那份记录。
    val homeEditor = rememberEditor(repository, null, source, errorRef)
    val ticketEditor = ticket?.let { rememberEditor(repository, it.id, FeedbackSource.settings, null) }
    val setInner = LocalSettingsInner.current
    BackHandler(record != null || openId != null) { if (record != null) record = null else openId = null }
    DisposableEffect(openId, record != null) {
        setInner(when {
            record != null -> InnerPage("问题记录", if (openId != null) "反馈详情" else "问题反馈") { record = null }
            openId != null -> InnerPage("反馈详情", "问题反馈") { openId = null }
            else -> null
        })
        onDispose { setInner(null) }
    }

    AnimatedContent(Triple(openId, record != null, ticket != null), label = "feedback",
        transitionSpec = { fadeIn() togetherWith fadeOut() }) { (id, showing, _) ->
        val shown = state.tickets.find { it.id == id }
        when {
            showing -> RecordView(record.orEmpty(), bottom)
            id != null && shown != null -> TicketView(repository, shown, ticketEditor.takeIf { id == openId }, bottom, onDeleted = { openId = null }) { record = it }
            else -> HomeView(homeEditor, state.tickets, bottom, onOpen = { openId = it }, onRecord = { record = it })
        }
    }
}

@Composable
private fun rememberEditor(repository: FeedbackRepository, ticketId: String?, source: FeedbackSource, errorRef: String?): FeedbackEditor? {
    var editor by remember(repository, ticketId, source, errorRef) { mutableStateOf<FeedbackEditor?>(null) }
    LaunchedEffect(repository, ticketId, source, errorRef) { editor = repository.editor(ticketId, source, errorRef) }
    return editor
}

@Composable
private fun HomeView(
    editor: FeedbackEditor?, tickets: List<FeedbackTicket>, bottom: Dp,
    onOpen: (String) -> Unit, onRecord: (String) -> Unit,
) {
    val c = Rs.colors
    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = bottom + 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        RsCard(Modifier.animateContentSize().settingsAnchor("feedback-new")) {
            if (editor != null) Composer(editor, null, onRecord)
            SupportLine()
        }
        if (tickets.isNotEmpty()) {
            Column(Modifier.settingsAnchor("feedback-list")) {
                Text(if (tickets.any { it.fromTeam }) "反馈与消息" else "我的反馈", style = RsType.section, color = c.textSecondary, modifier = Modifier.padding(start = 4.dp, bottom = 8.dp))
                RsCard(padding = androidx.compose.foundation.layout.PaddingValues(vertical = 2.dp)) {
                    tickets.forEachIndexed { i, t ->
                        if (i > 0) Box(Modifier.padding(start = 16.dp).fillMaxWidth().height(0.5.dp).background(c.separator))
                        TicketRow(t) { onOpen(t.id) }
                    }
                }
            }
        }
    }
}

@Composable
private fun TicketRow(t: FeedbackTicket, onClick: () -> Unit) {
    val c = Rs.colors
    val first = t.messages.firstOrNull { !it.team }
    val summary = (if (t.fromTeam) t.messages.first() else first)?.text?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotBlank() }
        ?: if ((first?.screenshots ?: 0) > 0) "[截图]" else "[问题记录]"
    val last = t.messages.lastOrNull()
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(14.dp), contentAlignment = Alignment.CenterStart) { if (t.unread) Dot(c.accent) }
        Column(Modifier.weight(1f)) {
            Text(summary, style = RsType.body, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(2.dp))
            val status = when {
                t.unread -> if (t.fromTeam) "涛声团队 · 新消息" else "有新回复"
                t.fromTeam -> "涛声团队"
                t.closed -> "已关闭"
                last?.team == true -> "已回复"
                else -> "处理中"
            }
            Text("${clock(t.updatedAt)} · $status", style = RsType.caption,
                color = if (t.unread) c.accent else c.textTertiary)
        }
        Text("›", style = RsType.headline, color = c.textTertiary)
    }
}

/** 写反馈区：新建（ticketId 为空）和补充共用。问题记录默认新建附带、补充不附带（由编辑器决定） */
@Composable
private fun Composer(e: FeedbackEditor, ticketId: String?, onRecord: (String) -> Unit) {
    val c = Rs.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val input by e.state.collectAsStateWithLifecycle()
    val source = input.draft.source
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(3)) { uris ->
        if (uris.isNotEmpty()) scope.launch { e.addImages(context.contentResolver, uris) }
    }

    BasicTextField(
        value = input.draft.text, onValueChange = { e.text(it.take(4000)) }, enabled = !input.busy,
        textStyle = RsType.body.copy(color = c.text), cursorBrush = SolidColor(c.accent),
        modifier = Modifier.fillMaxWidth(),
        decorationBox = { inner ->
            Box(Modifier.clip(RoundedCornerShape(14.dp)).background(c.fill).heightIn(min = if (ticketId == null) 112.dp else 64.dp)
                .padding(horizontal = 14.dp, vertical = 12.dp)) {
                if (input.draft.text.isEmpty()) Text(if (ticketId == null) placeholder(source) else "继续补充…",
                    style = RsType.body, color = c.textTertiary)
                inner()
            }
        },
    )
    Spacer(Modifier.height(12.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        input.draft.screenshots.forEachIndexed { i, shot -> Thumb(shot) { e.removeImage(i) } }
        if (input.draft.screenshots.size < 3) {
            Box(Modifier.size(64.dp).clip(RoundedCornerShape(12.dp)).border(1.dp, c.separator, RoundedCornerShape(12.dp))
                .clickable(enabled = !input.busy) { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("＋", style = RsType.headline, color = c.textSecondary)
                    Text(if (input.task == FeedbackTask.Images) "读取中" else "截图", style = RsType.caption, color = c.textTertiary)
                }
            }
        }
    }
    Spacer(Modifier.height(14.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("附带问题记录", style = RsType.body, color = c.text)
            val cached = input.draft.diagnostics
            if (cached != null) {
                val label = remember(cached) {
                    val info = feedbackRecordInfo(cached)
                    if (info == null) "已有记录，生成时间或版本未知" else {
                        val time = info.at.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                        "${info.version} · $time 生成"
                    }
                }
                Text(label, style = RsType.caption, color = c.textSecondary)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(if (input.task == FeedbackTask.Record) "正在生成…" else "查看内容", style = RsType.caption, color = c.accent, modifier = Modifier.clip(RoundedCornerShape(6.dp))
                    .clickable(enabled = !input.busy) { scope.launch { e.preview()?.let(onRecord) } }.padding(vertical = 4.dp))
                if (cached != null && input.attach) Text("重新生成", style = RsType.caption, color = c.accent, modifier = Modifier.clip(RoundedCornerShape(6.dp))
                    .clickable(enabled = !input.busy) { scope.launch { e.refreshRecord() } }.padding(vertical = 4.dp))
            }
        }
        RsToggle(input.attach) { e.attach(it) }
    }
    Spacer(Modifier.height(16.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        val hint = input.hint
        Text(hint ?: if (ticketId == null) "回复会显示在这里，也会通知你" else "",
            style = RsType.caption, color = if (hint != null && hint != SEND_FAILED && !hint.startsWith("已")) c.critical
                else if (hint != null) c.textSecondary else c.textTertiary,
            modifier = Modifier.weight(1f).padding(end = 12.dp))
        Pill(if (input.task == FeedbackTask.Send) "正在发送…" else if (ticketId == null) "提交" else "发送", filled = true,
            modifier = Modifier.alpha(if (input.canSubmit) 1f else 0.4f)) {
            if (input.canSubmit) scope.launch { e.submit() }
        }
    }
    if (input.hint == SEND_FAILED) {
        Spacer(Modifier.height(10.dp))
        Text("一直发不出去的话，可以导出问题记录发给开发者", style = RsType.caption, color = c.textTertiary)
        Spacer(Modifier.height(6.dp))
        ExportProblemPill()
    }
}

@Composable
private fun Thumb(base64: String, onRemove: () -> Unit) {
    val c = Rs.colors
    val bitmap = remember(base64) {
        runCatching { Base64.decode(base64, Base64.DEFAULT).let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() } }.getOrNull()
    }
    Box(Modifier.size(64.dp)) {
        Box(Modifier.size(64.dp).clip(RoundedCornerShape(12.dp)).background(c.fill)) {
            if (bitmap != null) Image(bitmap, null, Modifier.size(64.dp), contentScale = ContentScale.Crop)
        }
        Box(Modifier.align(Alignment.TopEnd).padding(3.dp).size(20.dp).clip(CircleShape).background(c.text.copy(alpha = 0.6f))
            .clickable(onClick = onRemove), contentAlignment = Alignment.Center) {
            Text("×", style = RsType.caption, color = c.card)
        }
    }
}

/** 支持编号，整行点按复制；没有编号（未用官方服务）不显示 */
@Composable
private fun SupportLine() {
    val c = Rs.colors
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val id = AppGraph.officialSupportId?.collectAsStateWithLifecycle()?.value ?: return
    Spacer(Modifier.height(14.dp))
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.fill).clickable {
        clipboard.setText(AnnotatedString(id))
        Toast.makeText(context, "已复制支持编号", Toast.LENGTH_SHORT).show()
    }.padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("支持编号", style = RsType.caption, color = c.textSecondary)
            Spacer(Modifier.height(2.dp))
            Text(id, style = RsType.headline.copy(fontFamily = FontFamily.Monospace), color = c.text)
        }
        Text("复制", style = RsType.subhead, color = c.accent)
    }
}

@Composable
private fun TicketView(repository: FeedbackRepository, ticket: FeedbackTicket, editor: FeedbackEditor?, bottom: Dp, onDeleted: () -> Unit, onRecord: (String) -> Unit) {
    val c = Rs.colors
    var deleting by remember { mutableStateOf(false) }
    LaunchedEffect(ticket.id, ticket.replies) { repository.read(ticket.id) }
    val scroll = rememberScrollState()
    LaunchedEffect(ticket.messages.size) { scroll.animateScrollTo(scroll.maxValue) }
    Column(
        Modifier.verticalScroll(scroll).padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = bottom + 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(if (ticket.fromTeam) "涛声团队发来的消息，可以直接在下面回复" else "单号 ${ticket.id} · ${if (ticket.closed) "已关闭" else "处理中"}", style = RsType.caption, color = c.textTertiary,
            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        ticket.messages.forEach { m ->
            val mine = !m.team
            Column(Modifier.fillMaxWidth(), horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
                if (!mine) Text("开发者", style = RsType.caption, color = c.textSecondary, modifier = Modifier.padding(start = 6.dp, bottom = 4.dp))
                Column(Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(18.dp))
                    .background(if (mine) c.accentSoft else c.card)
                    .then(if (!mine && c.isDark) Modifier.border(0.5.dp, c.hairline, RoundedCornerShape(18.dp)) else Modifier)
                    .padding(horizontal = 14.dp, vertical = 10.dp)) {
                    if (m.text.isNotBlank()) SelectionContainer { Text(m.text, style = RsType.body, color = c.text) }
                    val tags = listOfNotNull(m.screenshots.takeIf { it > 0 }?.let { "截图 $it 张" }, "附问题记录".takeIf { m.hasDiagnostics })
                    if (tags.isNotEmpty()) {
                        if (m.text.isNotBlank()) Spacer(Modifier.height(4.dp))
                        Text(tags.joinToString(" · "), style = RsType.caption, color = c.textSecondary)
                    }
                }
                Text(clock(m.at), style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp))
            }
        }
        Spacer(Modifier.height(4.dp))
        if (editor != null) RsCard(Modifier.animateContentSize()) { Composer(editor, ticket.id, onRecord) }
        Text(if (ticket.fromTeam) "删除这条消息" else "删除这条反馈", style = RsType.subhead, color = c.critical,
            modifier = Modifier.align(Alignment.CenterHorizontally).springClick { deleting = true }.padding(horizontal = 12.dp, vertical = 8.dp))
    }
    if (deleting) DeleteTicketSheet(ticket.fromTeam, { repository.delete(ticket.id); onDeleted() }) { deleting = false }
}

@Composable
private fun DeleteTicketSheet(fromTeam: Boolean, onConfirm: suspend () -> Unit, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    RsSheet(if (fromTeam) "删除这条消息？" else "删除这条反馈？", "对话、截图和问题记录会从手机和服务器上一起删除，也不会再收到回复；删除后无法恢复", onDismiss = { if (!busy) onDismiss() }) {
        ActionButton(if (busy) "正在删除…" else "删除", ActionKind.Danger, enabled = !busy) {
            busy = true; failure = null
            scope.launch {
                try { onConfirm() }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { failure = "没能删除，请检查网络后再试" }
                finally { busy = false }
            }
        }
        failure?.let { Text(it, color = Rs.colors.critical, style = RsType.subhead) }
        ActionButton("取消", ActionKind.Secondary, enabled = !busy) { onDismiss() }
    }
}

/** 问题记录全文：就是会发出去的全部内容 */
@Composable
private fun RecordView(text: String, bottom: Dp) {
    val c = Rs.colors
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = bottom + 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("以下就是会发出去的全部内容，不含原话、待办和密钥。", style = RsType.caption, color = c.textSecondary, modifier = Modifier.weight(1f))
            Text("复制", style = RsType.subhead, color = c.accent, modifier = Modifier.clip(RoundedCornerShape(8.dp)).springClick {
                clipboard.setText(AnnotatedString(text))
                Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
            }.padding(horizontal = 8.dp, vertical = 4.dp))
        }
        RsCard {
            SelectionContainer { Text(text, style = RsType.caption.copy(fontFamily = FontFamily.Monospace), color = c.text) }
        }
    }
}
