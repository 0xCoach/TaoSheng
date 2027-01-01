package app.resound.ui.settings

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.resound.push.PushChannel
import app.resound.push.PushChannels
import app.resound.push.PushFormat
import app.resound.push.PushKind
import app.resound.push.FolderLayout
import app.resound.push.LinesMode
import app.resound.push.keeping
import app.resound.push.pushingAudio
import app.resound.push.keepsText
import app.resound.push.RecordTrigger
import app.resound.push.RecordKind
import app.resound.push.PushChannelStatus
import app.resound.push.PushCapabilities
import app.resound.push.PushSubscription
import app.resound.push.PushLog
import app.resound.push.PushTopic
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.ActionButton
import app.resound.ui.verify.ActionKind
import app.resound.ui.verify.Pill
import app.resound.ui.verify.RsCard
import app.resound.ui.verify.RsSheet
import app.resound.ui.verify.formatClock
import app.resound.ui.verify.springClick
import kotlinx.coroutines.launch

/** 设置 → 推送通道：通道列表（开关、点开编辑）+ 最近推送记录 */
@Composable
fun PushPage(repo: PushChannels, bottomPadding: Dp) {
    val c = Rs.colors
    val channels by repo.channels.collectAsStateWithLifecycle(initialValue = emptyList())
    val logs by remember { repo.logs(30) }.collectAsStateWithLifecycle(initialValue = emptyList())
    var editing by remember { mutableStateOf<PushChannel?>(null) }
    var adding by remember { mutableStateOf(false) }

    LazyColumn(
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottomPadding + 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("手机通知照常发。加一个通道，还能把每日回顾、每天的记忆文档推到微信、飞书、钉钉、邮件；想交给你自己的智能体读，用“同步文件夹”或自定义接口。",
                style = RsType.subhead, color = c.textSecondary, modifier = Modifier.padding(horizontal = 4.dp))
        }
        item {
            Row(Modifier.padding(start = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("通道 · ${channels.size}", style = RsType.section, color = c.textSecondary, modifier = Modifier.weight(1f))
                Pill("添加通道", filled = channels.isEmpty()) { adding = true }
            }
        }
        if (channels.isNotEmpty()) item {
            RsCard(padding = PaddingValues(vertical = 4.dp)) {
                channels.forEachIndexed { i, ch ->
                    ChannelRow(repo, ch, onToggle = { repo.setEnabled(ch.id, it) }) { editing = ch }
                    if (i != channels.lastIndex) Box(Modifier.padding(start = 68.dp).fillMaxWidth().height(0.5.dp).background(c.separator))
                }
            }
        }
        // 卡 214：隐私删除后还留在推送文件夹里的文件（涛声不删远端文件），请用户自己去删
        item { LeftoverFiles(repo) }
        if (logs.isNotEmpty()) {
            item { Text("最近推送", style = RsType.section, color = c.textSecondary, modifier = Modifier.padding(start = 4.dp, top = 12.dp)) }
            item {
                RsCard(padding = PaddingValues(vertical = 4.dp)) {
                    logs.forEachIndexed { i, log ->
                        LogRow(log)
                        if (i != logs.lastIndex) Box(Modifier.padding(start = 16.dp).fillMaxWidth().height(0.5.dp).background(c.separator))
                    }
                }
            }
        }
    }
    if (adding) ChannelSheet(repo, null) { adding = false }
    editing?.let { ch -> ChannelSheet(repo, ch) { editing = null } }
}

@Composable
private fun ChannelRow(repo: PushChannels, ch: PushChannel, onToggle: (Boolean) -> Unit, onOpen: () -> Unit) {
    val c = Rs.colors
    Row(Modifier.fillMaxWidth().springClick(onOpen).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(kindColor(ch.kind).copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
            Text(ch.kind.title.take(1), style = RsType.headline, color = kindColor(ch.kind))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(ch.name, style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                subscriptionLine(ch.subscription) + " → " + destinationName(ch),
                style = RsType.caption, color = c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            // 同步在后台跑：进行中和失败都在这里看得到
            val st by remember(ch.id) { repo.status(ch.id) }.collectAsStateWithLifecycle(initialValue = null)
            st?.let { s ->
                if (s.running) Text("正在同步…", style = RsType.caption, color = c.accent)
                else s.lastError?.let { Text("上次没成功：$it", style = RsType.caption, color = c.critical, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            }
        }
        Spacer(Modifier.width(10.dp))
        Switch(ch.enabled, onToggle)
    }
}

@Composable
private fun LogRow(log: PushLog) {
    val c = Rs.colors
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 11.dp), verticalAlignment = Alignment.Top) {
        Box(Modifier.padding(top = 6.dp).size(7.dp).clip(CircleShape).background(if (log.ok) c.good else c.critical))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(log.title, style = RsType.subhead, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                listOfNotNull(log.channelName, log.topic?.title, if (log.ok) "已送达" else (log.error ?: "没发出去")).joinToString(" · "),
                style = RsType.caption, color = if (log.ok) c.textTertiary else c.critical, maxLines = 3,
            )
        }
        Text(app.resound.ui.verify.formatStamp(log.at), style = RsType.caption, color = c.textTertiary)
    }
}

/** 新建或编辑一个通道 */
@Composable
private fun ChannelSheet(repo: PushChannels, ch: PushChannel?, onDismiss: () -> Unit) {
    val c = Rs.colors
    val scope = rememberCoroutineScope()
    var kind by remember { mutableStateOf(ch?.kind ?: PushKind.PushPlus) }
    var name by remember { mutableStateOf(ch?.name ?: shortName(PushKind.PushPlus)) }
    // 编辑时把已保存的地址等非密钥项填回来；密钥仍显示“已保存，留空表示不改”
    val values = remember { mutableStateMapOf<String, String>().apply { ch?.plainValues?.let { putAll(it) } } }
    var topics by remember { mutableStateOf(ch?.topics ?: setOf(PushTopic.DailyReview)) }
    var format by remember { mutableStateOf(ch?.format ?: PushFormat.Markdown) }
    var sub by remember { mutableStateOf(ch?.subscription ?: PushSubscription.defaults(PushKind.PushPlus)) }
    var linked by remember { mutableStateOf(ch?.useLinkedNutstore ?: true) }
    val linkedAccount by repo.linkedNutstoreAccount.collectAsStateWithLifecycle(initialValue = null)
    // 卡 114：借用的是数据备份里选的那种云端存储（坚果云 / WebDAV / S3），显示它的名字和地址，不显示密钥 ID
    val backupState = if (app.resound.AppGraph.isBackupReady) app.resound.AppGraph.backup.state.collectAsStateWithLifecycle().value else null
    val caps = remember(kind) { repo.capabilities(kind) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Result<String>?>(null) }
    // 新建时已存下但测试没过：再点保存是改这一个，不重复新建
    var savedId by remember { mutableStateOf(ch?.id) }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmRebuild by remember { mutableStateOf(false) }
    val fields = remember(kind) { repo.fields(kind) }

    var detail by remember { mutableStateOf<PushDetail?>(null) }
    val sheetScroll = androidx.compose.foundation.rememberScrollState()
    var listScroll by remember { mutableStateOf(0) }
    androidx.compose.runtime.LaunchedEffect(detail) { if (detail != null) sheetScroll.scrollTo(0) else sheetScroll.scrollTo(listScroll) }
    RsSheet(detail?.title ?: if (ch == null) "添加推送通道" else ch.name, if (detail == null) ch?.summary else null, onDismiss = onDismiss, fixedHeight = true,
        scrollState = sheetScroll,
        trailing = detail?.let { { Pill("完成", filled = true) { detail = null } } }) {
        val d = detail
        if (d != null) {
            SubscriptionDetail(d, sub, kind) { sub = it }
        } else {
        if (ch == null) {
            KIND_GROUPS.forEach { (group, kinds) ->
                Label(group)
                // 三列等宽小方块：色块首字 + 短名字
                kinds.chunked(3).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { k ->
                            KindTile(k, k == kind, Modifier.weight(1f)) {
                                // 名字没改过就跟着类型走，免得保存按钮因为没填名字一直是灰的
                                if (ch == null && (name.isBlank() || name == shortName(kind))) name = shortName(k)
                                kind = k; values.clear(); result = null; topics = topics intersect repo.topics(k)
                                // 卡 289：没有模板，换通道时按通道类型给默认值
                                if (ch == null) sub = PushSubscription.defaults(k)
                                if (ch == null && k == PushKind.MarkdownFolder) {
                                    if (values["folder"].isNullOrBlank()) values["folder"] = "Resound-Memory"
                                    if (values["url"].isNullOrBlank()) values["url"] = NUTSTORE_DAV
                                }
                            }
                        }
                        repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
        if (ch != null) ChannelOverview(repo, ch, caps, busy) { busy = it.first; it.second?.let { r -> result = r } }
        Label("名字")
        Field(name, "例如：我的微信", secret = false) { name = it.take(20) }
        val folderKind = kind == PushKind.MarkdownFolder
        if (folderKind) {
            Label("存到哪里")
            app.resound.ui.skills.Segments(listOf("用备份恢复的云端", "单独配置"), if (linked) 0 else 1) {
                linked = it == 0
                // 单独配置时服务器地址直接填好坚果云的，只需填账号和应用密码
                if (!linked && values["url"].isNullOrBlank()) values["url"] = NUTSTORE_DAV
            }
            if (linked) Text(linkedAccount?.let { _ -> backupState?.let { "用备份恢复里的 ${it.cloud.title()}（${it.cloudLine()}），不用再填账号密码" } ?: "用数据备份里已连接的云端存储" }
                ?: "备份恢复里还没连接云端存储，先去连接，或改为单独配置（单独配置只支持 WebDAV）",
                style = RsType.caption, color = if (linkedAccount == null) c.critical else c.textSecondary)
        }
        if (kind == PushKind.LocalFolder) LocalFolderPicker(values)
        fields.filter { kind != PushKind.LocalFolder && !(folderKind && linked && it.key != "folder") }.forEach { f ->
            Label(f.label)
            Field(values[f.key] ?: "", if (ch != null && f.secret) "已保存，留空表示不改" else f.hint, f.secret) { values[f.key] = it.trim() }
        }
        // ima 的接口只能新建和追加：说清同一天怎么写、删掉的记录不会跟着删
        if (kind == PushKind.Ima) Text("每天一篇笔记，同一天后来整理出的内容追加在后面。涛声里删掉的记录不会从 ima 笔记里消失，需要自己在 ima 里删。",
            style = RsType.caption, color = c.warning)
        val allowed = remember(kind) { repo.topics(kind) }
        SubscriptionEditor(sub, caps, format, kind, isNew = ch == null, onOpen = { listScroll = sheetScroll.value; detail = it }) { sub = it }
        if (caps.formats.size > 1) {
            Label("格式")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PushFormat.entries.filter { it in caps.formats }.forEach { f -> Choice(f.title, f == format) { format = f } }
            }
            // 自定义接口：三种格式发出去的内容不同，说清楚各自适合什么
            if (kind == PushKind.Webhook) Text(when (format) {
                PushFormat.Json -> "发 JSON，适合程序对接"
                PushFormat.Markdown -> "直接发 Markdown 正文，适合存成笔记"
                PushFormat.Text -> "发纯文字，不带格式符号"
            }, style = RsType.caption, color = c.textTertiary)
        }
        result?.let { r ->
            Text(r.getOrNull() ?: r.exceptionOrNull()?.message ?: "没成功", style = RsType.subhead, color = if (r.isSuccess) c.good else c.critical)
        }
        Spacer(Modifier.height(4.dp))
        // 新建时：保存后自动发一条测试；编辑时可单独测试
        // 新建时至少要填第一项（token / 地址）；其余项可选
        val needFirst = !(kind == PushKind.MarkdownFolder && linked)
        val canSave = name.isNotBlank() && !busy && (kind != PushKind.LocalFolder || !values["treeUri"].isNullOrBlank()) &&
            (ch != null || !needFirst || fields.firstOrNull()?.let { (values[it.key] ?: "").isNotBlank() } != false)
        // 卡 214：关掉推录音（或删通道）前，算一下有多少段到期录音会失去保护
        var offWarn by remember { mutableStateOf<Int?>(null) }
        offWarn?.takeIf { it > 0 }?.let { n ->
            Text(if (n == UNKNOWN_LOSS) "关掉推录音后，还没推上去的到期录音会按原声保留规则删除，找不回来。再点一次确认。"
                else "关掉推录音后，有 $n 段还没推上去的到期录音会按原声保留规则删除，找不回来。再点一次确认。", style = RsType.subhead, color = c.critical)
        }
        ActionButton(if (busy) "正在保存…" else if (ch == null) "保存并测试" else if ((offWarn ?: 0) > 0) "仍然保存" else "保存", ActionKind.Primary, enabled = canSave) {
            val turningOff = ch != null && ch.subscription.audio != app.resound.push.AudioPush.Off && sub.audio == app.resound.push.AudioPush.Off
            if (turningOff && offWarn == null) {
                busy = true
                scope.launch { offWarn = runCatching { repo.audioOffPreview(ch!!.id) }.getOrNull() ?: UNKNOWN_LOSS; busy = false
                    if (offWarn == 0) offWarn = -1 }
                return@ActionButton
            }
            busy = true; result = null
            scope.launch {
                val saved = repo.saveWithSubscription(savedId, kind, name.trim(), values.toMap(), sub, format, kind == PushKind.MarkdownFolder && linked)
                val id = saved.getOrNull()
                if (id != null) savedId = id
                // 第一次同步可能要几分钟：最多等几秒，没跑完就转到后台，进度看通道列表
                val outcome = if (id == null) Result.failure(saved.exceptionOrNull()!!)
                    else if (ch == null) repo.detached { repo.test(id) } else Result.success("已保存")
                result = outcome
                busy = false
                if (outcome?.isSuccess != false) onDismiss()
            }
        }
        if (ch != null) {
            // 推送状态 + 现在推一次 / 全部重新生成
            val st by remember(ch.id) { repo.status(ch.id) }.collectAsStateWithLifecycle(initialValue = null)
            if (caps.audio && ch.subscription.audio != app.resound.push.AudioPush.Off) {
                val a by remember(ch.id) { repo.audioStatus(ch.id) }.collectAsStateWithLifecycle(initialValue = null)
                a?.let { s ->
                    val month = s.monthlyEstimateBytes?.let { " · 按最近 7 天估一个月约 ${app.resound.ui.verify.formatBytes(it)}" } ?: ""
                    Text("录音：已传 ${s.uploaded} 段" + (if (s.pending > 0) "，待传 ${s.pending} 段" else "") +
                        " · 本月 ${app.resound.ui.verify.formatBytes(s.bytesThisMonth)}" + month,
                        style = RsType.caption, color = if (s.monthlyEstimateBytes?.let { it > 900L * 1024 * 1024 } == true) c.warning else c.textSecondary)
                    if (s.held > 0) Text("有 ${s.held} 段到期录音在等这个通道推上去，推好前不会删", style = RsType.caption, color = c.warning)
                    s.quotaHint?.let { Text(it, style = RsType.caption, color = c.warning) }
                    s.lastError?.let { Text(it, style = RsType.caption, color = c.critical) }
                }
            }
            if (caps.records && (ch.subscription.records.isNotEmpty() || ch.subscription.lines != LinesMode.Off)) {
                if (caps.folder) ActionButton(if (confirmRebuild) "确定全部重新生成？再点一次" else "全部重新生成", ActionKind.Secondary, enabled = !busy && st?.running != true) {
                    if (!confirmRebuild) { confirmRebuild = true; return@ActionButton }
                    confirmRebuild = false; busy = true; result = null
                    scope.launch { result = repo.detached { repo.rebuild(ch.id) } ?: IN_BACKGROUND; busy = false }
                }
            }
            if (ch.kind == PushKind.MarkdownFolder) AgentCopy(repo, ch.id)
            ActionButton(if (busy) "正在发送…" else "测试一下", ActionKind.Secondary, enabled = !busy && st?.running != true) {
                busy = true; result = null
                scope.launch { result = repo.detached { repo.test(ch.id) } ?: IN_BACKGROUND; busy = false }
            }
            var deleteLoss by remember { mutableStateOf<Int?>(0) }
            if (confirmDelete && deleteLoss != 0) Text("删掉后，${deleteLoss?.let { "有 $it 段" }.orEmpty()}还没推上去的到期录音会按原声保留规则删除，找不回来。",
                style = RsType.subhead, color = c.critical)
            ActionButton(if (confirmDelete) "确定删除？再点一次" else "删除这个通道", ActionKind.Danger) {
                if (!confirmDelete) {
                    confirmDelete = true
                    if (ch.subscription.audio != app.resound.push.AudioPush.Off) scope.launch { deleteLoss = runCatching { repo.audioOffPreview(ch.id) }.getOrNull() }
                } else runCatching { repo.delete(ch.id) }.fold({ onDismiss() }) { result = Result.failure(it); confirmDelete = false }
            }
        }
        }
    }
}

/** 没算出会失去保护的录音有几段 */
private const val UNKNOWN_LOSS = Int.MAX_VALUE
private val IN_BACKGROUND = Result.success("还在后台进行，可以先关掉这里，结果在通道列表里看")

/** 同步文件夹：复制一段话给 Claude Code、Codex 等智能体，让它只读这个文件夹。S3 不是 WebDAV，不显示。 */
@Composable
private fun AgentCopy(repo: PushChannels, id: Long) {
    val c = Rs.colors
    val context = LocalContext.current
    val prompt by produceState<String?>(null, id) { value = repo.agentPrompt(id) }
    var copied by remember { mutableStateOf(false) }
    val text = prompt ?: return
    ActionButton(if (copied) "已复制" else "复制给智能体", ActionKind.Secondary) {
        val clip = ClipData.newPlainText("涛声记忆库", text).apply {
            // 含应用密码：系统剪贴板预览里不显示内容
            description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        }
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
        copied = true
    }
    Text("粘贴给 Claude Code、Codex 等能运行命令的智能体，它就能读你的记忆。这段话含应用密码；不想让它读了，到网盘设置里删掉这个应用密码就行。",
        style = RsType.caption, color = c.textSecondary)
}

@Composable
private fun Label(text: String) {
    Text(text, style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = Rs.colors.textTertiary, modifier = Modifier.padding(top = 4.dp))
}

@Composable
private fun Field(value: String, hint: String, secret: Boolean, onChange: (String) -> Unit) {
    val c = Rs.colors
    val reveal = rememberSecretReveal()
    BasicTextField(
        value, onChange, singleLine = true, textStyle = RsType.body.copy(color = c.text), cursorBrush = SolidColor(c.accent),
        visualTransformation = secretTransformation(secret, reveal),
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.fill).padding(horizontal = 14.dp, vertical = 12.dp),
        decorationBox = { inner -> PasteKeyBox(value, hint, secret, reveal, onChange, inner) },
    )
}

@Composable
private fun Choice(text: String, on: Boolean, onClick: () -> Unit) {
    val c = Rs.colors
    // 未选中用白底：放在浅色分块里也看得清
    val bg by animateColorAsState(if (on) c.selected else c.card, spring(stiffness = Spring.StiffnessMediumLow), label = "pushChoice")
    val fg by animateColorAsState(if (on) c.onSelected else c.textSecondary, label = "pushChoiceFg")
    Text(text, style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = fg,
        modifier = Modifier.springClick(onClick).clip(CircleShape).background(bg).padding(horizontal = 14.dp, vertical = 8.dp))
}

@Composable
private fun Switch(on: Boolean, onChange: (Boolean) -> Unit) = app.resound.ui.verify.RsToggle(on, onChange)

private val KIND_GROUPS = listOf(
    "消息推送" to listOf(PushKind.PushPlus, PushKind.WeCom, PushKind.ServerChan, PushKind.Feishu, PushKind.DingTalk, PushKind.Telegram),
    "资料（可推整理结果、录音，给智能体读）" to listOf(PushKind.Email, PushKind.Notion, PushKind.Ima, PushKind.MarkdownFolder, PushKind.LocalFolder),
    "自定义" to listOf(PushKind.Webhook),
)

private fun shortName(k: PushKind) = when (k) {
    PushKind.WeCom -> "企业微信"; PushKind.Feishu -> "飞书"; PushKind.DingTalk -> "钉钉"
    PushKind.MarkdownFolder -> "网盘文件夹"; PushKind.LocalFolder -> "手机文件夹"; PushKind.Webhook -> "自定义接口"; else -> k.title
}

/** 类型小方块：选中时底色换成该通道的颜色 */
@Composable
private fun KindTile(k: PushKind, on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val c = Rs.colors
    val tint = kindColor(k)
    val bg by animateColorAsState(if (on) tint.copy(alpha = 0.14f) else c.fill, label = "kindBg")
    Column(modifier.springClick(onClick).clip(RoundedCornerShape(14.dp)).background(bg)
        .then(if (on) Modifier.border(1.5.dp, tint, RoundedCornerShape(14.dp)) else Modifier)
        .padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(30.dp).clip(CircleShape).background(tint.copy(alpha = if (on) 1f else 0.85f)), contentAlignment = Alignment.Center) {
            Text(shortName(k).take(1), style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold), color = Color.White)
        }
        Spacer(Modifier.height(6.dp))
        Text(shortName(k), style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = if (on) c.text else c.textSecondary, maxLines = 1)
    }
}

private fun kindColor(k: PushKind) = when (k) {
    PushKind.PushPlus -> Color(0xFF2E9C93)
    PushKind.WeCom -> Color(0xFF4F86C6)
    PushKind.ServerChan -> Color(0xFF7E68C2)
    PushKind.Webhook -> Color(0xFFB08A2E)
    PushKind.Feishu -> Color(0xFF3370FF)
    PushKind.DingTalk -> Color(0xFF1F7AE0)
    PushKind.Telegram -> Color(0xFF2AA3DF)
    PushKind.Email -> Color(0xFFD0743C)
    PushKind.Notion -> Color(0xFF5F5A54)
    PushKind.Ima -> Color(0xFF2C6BE0)
    PushKind.MarkdownFolder -> Color(0xFF7C5CC4)
    PushKind.LocalFolder -> Color(0xFF5E8C61)
}


private const val NUTSTORE_DAV = "https://dav.jianguoyun.com/dav/"

/** 卡 214：列表里写清“推到哪”：坚果云 / S3 / 手机文件夹名 / 通道类型 */
private fun destinationName(ch: PushChannel): String = when (ch.kind) {
    PushKind.LocalFolder -> ch.plainValues["displayName"]?.takeIf { it.isNotBlank() } ?: "手机文件夹"
    PushKind.Ima -> ch.plainValues["folder"]?.takeIf { it.isNotBlank() } ?: shortName(ch.kind)
    PushKind.MarkdownFolder -> when {
        ch.plainValues["cloudKind"] == "S3" -> "S3"
        ch.useLinkedNutstore -> "备份的云端"
        ch.plainValues["url"].orEmpty().contains("jianguoyun") -> "坚果云"
        else -> "WebDAV"
    }
    else -> shortName(ch.kind)
}

/** 列表里一行概括订阅：如“每日回顾 · 提醒 · 整理结果 每天 22:00 推前一天 · 足迹” */
private fun subscriptionLine(s: PushSubscription): String = buildList {
    val reviews = listOfNotNull("每日回顾".takeIf { s.dailyReview }, "每周回顾".takeIf { s.weeklyReview }, "技能卡片".takeIf { s.skillCards })
    if (reviews.size == 3) add("回顾与卡片") else addAll(reviews)
    if (s.reminders) add("提醒")
    if (s.records.isNotEmpty()) add("整理结果 " + timingText(s.recordsTiming))
    if (s.lines != LinesMode.Off) add("原话 " + timingText(s.linesTiming))
    if (s.topics) add("专题")
    if (s.things) add("物品")
    if (s.sleep) add("睡眠")
    if (s.footprint) add("足迹")
    if (s.screenTime) add("屏幕时间")
    if (s.audio != app.resound.push.AudioPush.Off) add("录音")
}.ifEmpty { listOf("还没选推什么") }.joinToString(" · ")

/**
 * 卡 289：通道详情最上面——下一次推什么、上一次成功没有，现在推一次、看看推出去长什么样。
 * 改了下面的设置要保存后才算数，这里显示的是已保存的设置。
 */
@Composable
private fun ChannelOverview(repo: PushChannels, ch: PushChannel, caps: PushCapabilities, busy: Boolean, onBusy: (Pair<Boolean, Result<String>?>) -> Unit) {
    val c = Rs.colors
    val scope = rememberCoroutineScope()
    val st by remember(ch.id) { repo.status(ch.id) }.collectAsStateWithLifecycle(initialValue = null)
    val next = remember(ch.id, st?.lastPushAt, st?.running) { repo.nextPush(ch.id) }
    var preview by remember { mutableStateOf<app.resound.push.PushPreview?>(null) }
    var loadingPreview by remember { mutableStateOf(false) }
    val last = st?.let { s -> when {
        s.running -> "正在推送…"
        s.lastError != null -> "没成功：${s.lastError}"
        s.lastPushAt != null -> app.resound.ui.verify.formatStamp(s.lastPushAt!!) + (s.lastResult?.let { " · $it" } ?: "")
        else -> "还没推过"
    } } ?: "还没推过"
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Group {
            ValueRow("下一次", next?.let { "${app.resound.ui.verify.formatUpcoming(it.at)} · ${contentNames(it.contents)}" } ?: "没有排着的推送")
            RowDivider(16.dp)
            Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("上一次", style = RsType.body, color = c.textSecondary)
                Spacer(Modifier.width(12.dp))
                Text(last, style = RsType.subhead, color = if (st?.lastError != null && st?.running != true) c.critical else c.textTertiary,
                    modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.End)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill(if (st?.running == true) "正在推…" else "现在推一次", filled = true) {
                if (busy || st?.running == true) return@Pill
                onBusy(true to null)
                scope.launch { onBusy(false to (repo.detached { repo.pushNow(ch.id) } ?: IN_BACKGROUND)) }
            }
            Pill(if (loadingPreview) "正在生成…" else if (preview != null) "收起样例" else "看看推出去长什么样", filled = false) {
                if (preview != null) { preview = null; return@Pill }
                if (loadingPreview) return@Pill
                loadingPreview = true
                scope.launch { preview = runCatching { repo.preview(ch.id) }.getOrElse { app.resound.push.PushPreview(error = "生成样例失败，请重试") }; loadingPreview = false }
            }
        }
        preview?.let { p -> PreviewBox(p) }
    }
}

@Composable
private fun PreviewBox(p: app.resound.push.PushPreview) {
    val c = Rs.colors
    Column(Modifier.fillMaxWidth().padding(top = 6.dp).clip(RoundedCornerShape(12.dp)).background(c.card).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("按现在的数据，推一次会推出：（只是预览，没有发送）", style = RsType.caption, color = c.textTertiary)
        p.error?.let { Text(it, style = RsType.subhead, color = c.critical) }
        if (p.files.isNotEmpty()) {
            Text("文件", style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = c.textSecondary)
            p.files.take(12).forEach { Text(it, style = RsType.caption, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            if (p.files.size > 12) Text("…共 ${p.files.size} 个", style = RsType.caption, color = c.textTertiary)
        }
        p.entries.forEach { e ->
            Text(e.title, style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold), color = c.text)
            e.lines.take(8).forEach { Text(it, style = RsType.caption, color = c.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis) }
        }
        if (p.error == null && p.files.isEmpty() && p.entries.isEmpty()) Text("现在没有要推的内容", style = RsType.subhead, color = c.textSecondary)
    }
}

private fun contentNames(set: Set<app.resound.push.PushContent>): String = set.sortedBy { it.ordinal }.joinToString("、") {
    when (it) {
        app.resound.push.PushContent.Records -> "整理结果"; app.resound.push.PushContent.Lines -> "原话"
        app.resound.push.PushContent.DailyReview -> "每日回顾"; app.resound.push.PushContent.WeeklyReview -> "每周回顾"
        app.resound.push.PushContent.SkillCards -> "技能卡片"; app.resound.push.PushContent.Reminders -> "提醒"
        app.resound.push.PushContent.Footprint -> "足迹"; app.resound.push.PushContent.ScreenTime -> "屏幕时间"
        app.resound.push.PushContent.Sleep -> "睡眠"; app.resound.push.PushContent.Topics -> "专题"; app.resound.push.PushContent.Things -> "物品"
    }
}.ifEmpty { "内容" }

@Composable
private fun StatusLine(s: PushChannelStatus) {
    val c = Rs.colors
    val lastPushAt = s.lastPushAt
    val text = when {
        s.running -> "正在推送…"
        s.lastError != null -> "上次没推成功：${s.lastError}"
        lastPushAt != null -> "上次 ${app.resound.ui.verify.formatStamp(lastPushAt)}" + (s.lastResult?.let { " · $it" } ?: "")
        else -> "还没推过"
    }
    Text(text, style = RsType.subhead, color = if (s.lastError != null && !s.running) c.critical else c.textSecondary)
}

private fun hm(m: Int) = "%d:%02d".format(m / 60, m % 60)

/**
 * 卡 289：推送设置分成几张卡片，每张回答一个问题——推什么、什么时候推、（改动怎么发 / 每次推多少）、推多久以前的、文件怎么放。
 * 推什么只管开关；什么时候推把开着的内容逐行列出各自的时间，点一行改。细项进二级页（[PushDetail]），不在列表里展开。
 * 没有模板：新建时按通道类型给默认值。
 */
@Composable
internal fun SubscriptionEditor(sub: PushSubscription, caps: PushCapabilities, format: PushFormat, kind: PushKind, isNew: Boolean,
                                onOpen: (PushDetail) -> Unit = {}, onChange: (PushSubscription) -> Unit) {
    val c = Rs.colors
    val screenTimeOn = if (app.resound.AppGraph.isScreenTimeReady)
        app.resound.AppGraph.screenTimeSettings.enabled.collectAsStateWithLifecycle().value
    else false
    // 用户自己改了时间，就不再沿用旧版的共用排程
    fun edit(next: PushSubscription) = onChange(next.copy(legacyTiming = false))
    var pickTime by remember { mutableStateOf<String?>(null) }
    val nightOn = if (app.resound.AppGraph.isNightReady) app.resound.AppGraph.night.settings.collectAsStateWithLifecycle().value.enabled else false

    // ① 推什么
    QuestionCard("推什么", "打开要推到这里的内容") {
        SubLabel2("回顾与提醒")
        Group {
            ContentRow(SettingsGlyph.Sun, PushTints.daily, "每日回顾", null, sub.dailyReview) { edit(sub.copy(dailyReview = it)) }
            RowDivider()
            ContentRow(SettingsGlyph.Grid, PushTints.weekly, "每周回顾", null, sub.weeklyReview) { edit(sub.copy(weeklyReview = it)) }
            RowDivider()
            ContentRow(SettingsGlyph.Sparkle, PushTints.skills, "技能卡片", null, sub.skillCards) { edit(sub.copy(skillCards = it)) }
            RowDivider()
            ContentRow(SettingsGlyph.Clock, PushTints.remind, "待办提醒", "到期、标了重点 3 天没进展", sub.reminders) { edit(sub.copy(reminders = it)) }
        }
        SubLabel2("记录")
        Group {
            val recordsOn = sub.records.isNotEmpty()
            ContentRow(SettingsGlyph.Lines, PushTints.records, "整理结果",
                if (recordsOn && caps.records && sub.records.size < RecordKind.entries.size) "只推 " + sub.records.sortedBy { it.ordinal }.joinToString("、") { it.title }
                else "时间线、待办、灵感、决定、重点",
                recordsOn, enabled = caps.records, onOpen = { onOpen(PushDetail.Records) }) {
                edit(sub.copy(records = if (it) RecordKind.entries.toSet() else emptySet()))
            }
            RowDivider()
            ContentRow(SettingsGlyph.Wave, PushTints.lines, "原话",
                if (sub.lines == LinesMode.MeOnly) "只推我说的" else "录音转成的文字",
                sub.lines != LinesMode.Off, enabled = caps.records, onOpen = { onOpen(PushDetail.Lines) }) {
                edit(sub.copy(lines = if (it) LinesMode.All else LinesMode.Off))
            }
        }
        if (caps.records && sub.lines != LinesMode.Off) Note("原话会以明文推出去，注意保管。", c.warning)
        SubLabel2("长期整理")
        Group {
            ContentRow(SettingsGlyph.Book, PushTints.topics, "专题", "长期跟进的事，更新后推新版本", sub.topics, enabled = caps.records) {
                edit(sub.copy(topics = it)) }
            RowDivider()
            ContentRow(SettingsGlyph.Search, PushTints.things, "物品", "东西放在哪，有变化就更新", sub.things, enabled = caps.records) {
                edit(sub.copy(things = it)) }
        }
        if (!caps.records) Note("这个通道只能发短消息，推不了整理结果、原话、专题和物品；要推这些，用邮件、文件夹、Notion 或自定义接口。")
        SubLabel2("每日数据")
        Group {
            ContentRow(SettingsGlyph.Pin, PushTints.place, "每日足迹", "去过哪、各待多久", sub.footprint) { edit(sub.copy(footprint = it)) }
            RowDivider()
            val stEnabled = screenTimeOn || sub.screenTime
            ContentRow(SettingsGlyph.Device, PushTints.screen, "每日屏幕时间",
                if (stEnabled) "用了哪些 App、各用多久" + if (format == PushFormat.Json) "，另附完整时间线" else "" else "先在“设置 → 屏幕时间”里打开",
                sub.screenTime, enabled = stEnabled) { edit(sub.copy(screenTime = it)) }
            RowDivider()
            val sleepEnabled = nightOn || sub.sleep
            ContentRow(SettingsGlyph.Moon, PushTints.sleep, "每晚睡眠",
                if (!sleepEnabled) "先在“设置 → 夜间睡眠”里打开" else if (caps.records) "几点睡、睡了多久、醒了几次、打鼾" else "睡了多久、醒了几次，一条短消息",
                sub.sleep, enabled = sleepEnabled) { edit(sub.copy(sleep = it)) }
        }
        if (sub.footprint || sub.screenTime) Note("位置和 App 使用记录会推到这个通道，注意保管。", c.warning)
        if (caps.audio) {
            SubLabel2("文件")
            Group {
                ContentRow(SettingsGlyph.Mic, PushTints.audio, "录音",
                    (if (sub.audio == app.resound.push.AudioPush.All) "全部录音" else "只推人声") +
                        if (sub.audio != app.resound.push.AudioPush.Off && sub.audioLayout == app.resound.push.AudioLayout.Bundled) "，每 2 小时一个" else "",
                    sub.audio != app.resound.push.AudioPush.Off, onOpen = { onOpen(PushDetail.Audio) }) {
                    edit(sub.pushingAudio(it))
                }
            }
        }
    }

    // ② 什么时候推：开着的内容逐行列出时间
    val docs = caps.records
    val timed = buildList {
        if (sub.dailyReview || sub.weeklyReview || sub.skillCards) add("回顾和卡片")
        if (sub.reminders) add("提醒")
    }
    val anyTimed = timed.isNotEmpty() || (docs && (sub.records.isNotEmpty() || sub.lines != LinesMode.Off || sub.topics || sub.things)) || sub.footprint || sub.screenTime || sub.sleep ||
        sub.audio != app.resound.push.AudioPush.Off
    if (anyTimed) QuestionCard("什么时候推", "点一行改时间") {
        Group {
            var first = true
            @Composable fun sep() { if (!first) RowDivider(); first = false }
            if (docs && sub.records.isNotEmpty()) { sep(); ValueRow("整理结果", timingText(sub.recordsTiming), strong = true) { onOpen(PushDetail.RecordsTime) } }
            if (docs && sub.lines != LinesMode.Off) { sep(); ValueRow("原话", timingText(sub.linesTiming), strong = true) { onOpen(PushDetail.LinesTime) } }
            if (docs && sub.topics) { sep(); ValueRow("专题", timingText(sub.topicsTiming), strong = true) { onOpen(PushDetail.TopicsTime) } }
            if (docs && sub.things) { sep(); ValueRow("物品", timingText(sub.thingsTiming), strong = true) { onOpen(PushDetail.ThingsTime) } }
            if (sub.sleep) { sep(); ValueRow("每晚睡眠", sub.sleepAt?.let { "每天 ${hm(it)} 推昨晚" } ?: "整理完就推", strong = true) { onOpen(PushDetail.SleepTime) } }
            if (sub.footprint) { sep(); ValueRow("每日足迹", "每天 ${hm(sub.footprintAt)}", strong = true) { pickTime = "footprint" } }
            if (sub.screenTime) { sep(); ValueRow("每日屏幕时间", "每天 ${hm(sub.screenTimeAt)}", strong = true) { pickTime = "screen" } }
            if (sub.audio != app.resound.push.AudioPush.Off) { sep(); ValueRow("录音", audioWhen(sub, kind), strong = true) { onOpen(PushDetail.Audio) } }
            if (sub.dailyReview || sub.weeklyReview || sub.skillCards) { sep(); ValueRow("回顾和卡片", "生成后自动推") }
            if (sub.reminders) { sep(); ValueRow("提醒", "到点推") }
        }
    }
    when (pickTime) {
        "footprint" -> app.resound.ui.verify.WheelTimeSheet("每天几点推足迹", sub.footprintAt, onDismiss = { pickTime = null }) { edit(sub.copy(footprintAt = it)); pickTime = null }
        "screen" -> app.resound.ui.verify.WheelTimeSheet("每天几点推屏幕时间", sub.screenTimeAt, onDismiss = { pickTime = null }) { edit(sub.copy(screenTimeAt = it)); pickTime = null }
    }

    val hasDocs = caps.records && (sub.records.isNotEmpty() || sub.lines != LinesMode.Off)
    val hasUpdatable = caps.records && (sub.records.isNotEmpty() || sub.lines != LinesMode.Off || sub.topics || sub.things)
    // ③ 邮件、Telegram：推当天的或有变化就推时，推过的日子还会变
    val messageKind = kind == PushKind.Email || kind == PushKind.Telegram
    val revisable = sub.topics || sub.things || listOfNotNull(sub.recordsTiming.takeIf { sub.records.isNotEmpty() }, sub.linesTiming.takeIf { sub.lines != LinesMode.Off })
        .any { it is app.resound.push.PushTiming.OnChange || it is app.resound.push.PushTiming.Today }
    if (hasUpdatable && messageKind && revisable) QuestionCard("推过的又改了，怎么发", "同一天后来又整理出新内容、或改了已推过的条目时") {
        Group {
            CheckRow("只发改了什么", "新增、修改、删除了哪几条，消息短", sub.messageUpdate == app.resound.push.MessageUpdate.OnlyChanges) {
                edit(sub.copy(messageUpdate = app.resound.push.MessageUpdate.OnlyChanges)) }
            RowDivider(16.dp)
            CheckRow("重发整天", "这一天最新的完整内容再发一遍，单看这一条就完整", sub.messageUpdate == app.resound.push.MessageUpdate.WholeDay) {
                edit(sub.copy(messageUpdate = app.resound.push.MessageUpdate.WholeDay)) }
        }
    }
    // 自定义接口给程序对接，保留全量 / 增量
    if (hasDocs && kind == PushKind.Webhook) QuestionCard("每次推多少") {
        Group {
            CheckRow("只推变化", "新增、修改、删除的条目", sub.incremental) { edit(sub.copy(incremental = true)) }
            RowDivider(16.dp)
            CheckRow("每次推全部", "范围内的完整内容", !sub.incremental) { edit(sub.copy(incremental = false)) }
        }
    }
    // ④ 范围
    if (hasDocs) QuestionCard("推多久以前的") {
        Group {
            PickRow("只推最近", listOf<Int?>(7, 30, 90, 365, null).map { it to (if (it == null) "不限" else "$it 天") }, sub.rangeDays) { edit(sub.copy(rangeDays = it)) }
            if (caps.folder) Note("超出所选天数的每日记录和逐字稿会留在文件夹里。")
            if (isNew) {
                RowDivider(16.dp)
                PickRow("第一次开启时补推", listOf<Pair<Int?, String>>(0 to "从今天开始", 30 to "最近 30 天", null to "全部"), sub.backfillDays) { edit(sub.copy(backfillDays = it)) }
            }
            RowDivider(16.dp)
            SwitchRow2("排除电视、视频等媒体", "外放的剧、视频不推", sub.excludeMedia) { edit(sub.copy(excludeMedia = it)) }
        }
    }
    // ⑤ 文件怎么放
    if (hasDocs && caps.folder) QuestionCard("文件怎么放") {
        Group {
            CheckRow("按类别分文件", "重点、待办、灵感、决定各一个汇总文件，再加每天一个文件；适合给智能体读", sub.layout == FolderLayout.ByCategory) {
                edit(sub.copy(layout = FolderLayout.ByCategory)) }
            RowDivider(16.dp)
            CheckRow("一天一个文件", "每天一个文件写全当天内容；适合归档", sub.layout == FolderLayout.ByDay) { edit(sub.copy(layout = FolderLayout.ByDay)) }
        }
    }
}

/** 推送设置的二级页 */
internal enum class PushDetail(val title: String) {
    Records("整理结果"), Lines("原话"), Audio("录音"), RecordsTime("整理结果什么时候推"), LinesTime("原话什么时候推"),
    TopicsTime("专题什么时候推"), ThingsTime("物品什么时候推"), SleepTime("睡眠什么时候推")
}

/** 二级页内容：在通道面板里替换整页，右上“完成”回到上一级 */
@Composable
internal fun SubscriptionDetail(d: PushDetail, sub: PushSubscription, kind: PushKind, onChange: (PushSubscription) -> Unit) {
    fun edit(next: PushSubscription) = onChange(next.copy(legacyTiming = false))
    when (d) {
        PushDetail.Records -> {
            QuestionCard("推哪几类", "至少选一类") {
                Group {
                    RecordKind.entries.forEachIndexed { i, k ->
                        if (i > 0) RowDivider(16.dp)
                        CheckRow(k.title, null, k in sub.records) {
                            val next = if (k in sub.records) sub.records - k else sub.records + k
                            if (next.isNotEmpty()) edit(sub.copy(records = next))
                        }
                    }
                }
                Note("每天凌晨会把前一天的地点、App、播放和事件按时间串成一段线索，写在当天开头。")
            }
            QuestionCard("什么时候推") { TimingChoices(sub.recordsTiming, kind) { edit(sub.copy(recordsTiming = it)) } }
        }
        PushDetail.Lines -> {
            QuestionCard("推哪些话") {
                Group {
                    CheckRow("全部", "录音转成的所有文字", sub.lines != LinesMode.MeOnly) { edit(sub.copy(lines = LinesMode.All)) }
                    RowDivider(16.dp)
                    CheckRow("只推我说的", "只含声纹认出是你的话", sub.lines == LinesMode.MeOnly) { edit(sub.copy(lines = LinesMode.MeOnly)) }
                    RowDivider(16.dp)
                    SwitchRow2("带上语音输入的上下文", "语音输入时屏幕上的对话（别人的消息、AI 回复等）", sub.lineContext) { edit(sub.copy(lineContext = it)) }
                }
                if (kind in app.resound.push.folderKinds) Note("对应的标记时间会写在原话旁边。同步后在逐字稿中搜索“📍标记”即可找到，无需开启每日回顾。")
                Note("原话会以明文推出去，注意保管。", Rs.colors.warning)
            }
            QuestionCard("什么时候推") { TimingChoices(sub.linesTiming, kind) { edit(sub.copy(linesTiming = it)) } }
        }
        PushDetail.RecordsTime -> QuestionCard("什么时候推") { TimingChoices(sub.recordsTiming, kind) { edit(sub.copy(recordsTiming = it)) } }
        PushDetail.LinesTime -> QuestionCard("什么时候推") { TimingChoices(sub.linesTiming, kind) { edit(sub.copy(linesTiming = it)) } }
        PushDetail.Audio -> AudioDetail(sub, kind) { edit(it) }
        PushDetail.TopicsTime -> QuestionCard("什么时候推", "专题更新后推这个专题的新版本") {
            TimingChoices(sub.topicsTiming, kind, allowYesterday = false) { edit(sub.copy(topicsTiming = it)) } }
        PushDetail.ThingsTime -> QuestionCard("什么时候推", "物品新增、换了位置或删掉时") {
            TimingChoices(sub.thingsTiming, kind, allowYesterday = false) { edit(sub.copy(thingsTiming = it)) } }
        PushDetail.SleepTime -> QuestionCard("什么时候推") { SleepTiming(sub.sleepAt) { edit(sub.copy(sleepAt = it)) } }
    }
}

private object PushTints {
    val daily = Color(0xFFE0A030); val weekly = Color(0xFF7C5CC4); val skills = Color(0xFF5B5BD6); val remind = Color(0xFFE06A50)
    val records = Color(0xFFF07B2E); val lines = Color(0xFF3B82C4); val place = Color(0xFFC9643A); val screen = Color(0xFFB07048)
    val audio = Color(0xFF34A853); val sleep = Color(0xFF6E6AD8); val topics = Color(0xFF2F9E8F); val things = Color(0xFF8A7A6A)
}

/** 一张问题卡：大标题是问题本身，下面一句小字，再是内容 */
@Composable
private fun QuestionCard(question: String, hint: String? = null, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    val c = Rs.colors
    Column(Modifier.fillMaxWidth().padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.padding(horizontal = 4.dp)) {
            Text(question, style = RsType.title, color = c.text)
            hint?.let { Text(it, style = RsType.subhead, color = c.textTertiary, modifier = Modifier.padding(top = 2.dp)) }
        }
        content()
    }
}

/** 白卡分组（面板底色上用浅灰卡） */
@Composable
private fun Group(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Rs.colors.fill).padding(vertical = 2.dp), content = content)
}

@Composable
private fun RowDivider(inset: Dp = 54.dp) {
    Box(Modifier.padding(start = inset).fillMaxWidth().height(0.5.dp).background(Rs.colors.separator))
}

@Composable
private fun SubLabel2(text: String) {
    Text(text, style = RsType.section, color = Rs.colors.textTertiary, modifier = Modifier.padding(start = 4.dp, top = 6.dp))
}

@Composable
private fun Note(text: String, color: Color = Rs.colors.textTertiary) {
    Text(text, style = RsType.caption, color = color, modifier = Modifier.padding(horizontal = 4.dp))
}

/** 推什么里的一行：彩色图标 + 名字 + 小字 + 开关；有细项的行点开进二级页 */
@Composable
private fun ContentRow(glyph: SettingsGlyph, tint: Color, title: String, desc: String?, on: Boolean, enabled: Boolean = true,
                       onOpen: (() -> Unit)? = null, onToggle: (Boolean) -> Unit) {
    val c = Rs.colors
    val canOpen = enabled && on && onOpen != null
    Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).then(if (canOpen) Modifier.springClick(onOpen!!) else Modifier)
        .padding(start = 14.dp, end = 14.dp, top = 9.dp, bottom = 9.dp).alpha(if (enabled) 1f else 0.4f),
        verticalAlignment = Alignment.CenterVertically) {
        SettingsIcon(glyph, tint)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = RsType.body, color = c.text)
            desc?.let { Text(it, style = RsType.caption, color = c.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis) }
        }
        if (canOpen) Text("›", style = RsType.headline.copy(fontWeight = FontWeight.Normal), color = c.textTertiary, modifier = Modifier.padding(horizontal = 10.dp))
        else Spacer(Modifier.width(10.dp))
        Switch(on && enabled) { if (enabled) onToggle(it) }
    }
}

/** 左名字右值；[strong] 的值用正文色加粗（是可改的设置），否则灰色说明 */
@Composable
private fun ValueRow(title: String, value: String, strong: Boolean = false, onClick: (() -> Unit)? = null) {
    val c = Rs.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).then(if (onClick != null) Modifier.springClick(onClick) else Modifier)
        .padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = RsType.body, color = if (strong) c.text else c.textSecondary)
        Spacer(Modifier.width(12.dp))
        Text(value, style = if (strong) RsType.body.copy(fontWeight = FontWeight.Medium) else RsType.subhead,
            color = if (strong) c.accent else c.textTertiary, modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.End)
        if (onClick != null) Text("›", style = RsType.headline.copy(fontWeight = FontWeight.Normal), color = c.textTertiary, modifier = Modifier.padding(start = 8.dp))
    }
}

/** 单选的一行：选中的右边打勾 */
@Composable
private fun CheckRow(title: String, desc: String?, on: Boolean, onClick: () -> Unit) {
    val c = Rs.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).springClick(onClick).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = RsType.body.copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal), color = c.text)
            desc?.let { Text(it, style = RsType.caption, color = c.textSecondary) }
        }
        Box(Modifier.padding(start = 12.dp).size(20.dp), contentAlignment = Alignment.Center) {
            if (on) GlyphIcon(SettingsGlyph.Check, c.accent, 20.dp, strokeWidth = 2.6f)
        }
    }
}

@Composable
private fun SwitchRow2(title: String, desc: String, on: Boolean, onChange: (Boolean) -> Unit) {
    val c = Rs.colors
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = RsType.body, color = c.text)
            Text(desc, style = RsType.caption, color = c.textSecondary)
        }
        Spacer(Modifier.width(10.dp))
        Switch(on, onChange)
    }
}

/** 左名字右当前值，点开在下面列出选项 */
@Composable
private fun <T> PickRow(title: String, options: List<Pair<T, String>>, selected: T, onPick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    ValueRow(title, options.firstOrNull { it.first == selected }?.second ?: "", strong = true) { open = !open }
    androidx.compose.animation.AnimatedVisibility(open) {
        Column(Modifier.padding(start = 12.dp)) {
            options.forEach { (v, label) -> CheckRow(label, null, v == selected) { onPick(v); open = false } }
        }
    }
}

/** 一行右边的时间文字 */
private fun timingText(t: app.resound.push.PushTiming): String = when (t) {
    is app.resound.push.PushTiming.OnChange -> "有变化就推"
    is app.resound.push.PushTiming.Today -> "每天 " + t.times.sorted().joinToString("、") { hm(it) } + weekdayText(t.weekdays) + " 推当天的"
    is app.resound.push.PushTiming.Yesterday -> "每天 ${hm(t.at)} 推前一天的"
    app.resound.push.PushTiming.Manual -> "只手动推"
}

private fun audioWhen(s: PushSubscription, kind: PushKind) = buildList {
    add(if (s.audioLayout == app.resound.push.AudioLayout.Bundled) "每 2 小时传一次" else if (s.audio == app.resound.push.AudioPush.Speech) "转写好后传" else "录好就传")
    if (s.audioWifiOnly && kind != PushKind.LocalFolder) add("连 WiFi 时")
    if (s.audioChargingOnly) add("充电时")
}.joinToString(" · ")

private fun weekdayText(days: Set<Int>) = if (days.isEmpty() || days.size == 7) "" else
    "（周" + days.sorted().joinToString("") { "一二三四五六日"[it - 1].toString() } + "）"

/** 整理结果、原话的“什么时候推”：四档单选，选中的下面接着它自己的时间设置 */
@Composable
private fun TimingChoices(t: app.resound.push.PushTiming, kind: PushKind, allowYesterday: Boolean = true, onChange: (app.resound.push.PushTiming) -> Unit) {
    val c = Rs.colors
    var picking by remember { mutableStateOf<Int?>(null) }   // 正在改第几个时间；-1 表示新加一个
    Group {
        CheckRow("有变化就推", "整理出新内容就推，最快；推过的日子有改动也会更新", t is app.resound.push.PushTiming.OnChange) {
            if (t !is app.resound.push.PushTiming.OnChange) onChange(app.resound.push.PushTiming.OnChange(30)) }
        RowDivider(16.dp)
        CheckRow("每天定时，推当天的", "到你设的时间，推当天到那时为止的内容", t is app.resound.push.PushTiming.Today) {
            if (t !is app.resound.push.PushTiming.Today) onChange(app.resound.push.PushTiming.Today(listOf(22 * 60))) }
        if (allowYesterday) {
        RowDivider(16.dp)
        CheckRow("每天一次，推前一天的完整内容", "等前一天都整理完再推；推过就不再改", t is app.resound.push.PushTiming.Yesterday) {
            if (t !is app.resound.push.PushTiming.Yesterday) onChange(app.resound.push.PushTiming.Yesterday(8 * 60)) }
        }
        RowDivider(16.dp)
        CheckRow("只手动推", "只在点“现在推一次”时推", t == app.resound.push.PushTiming.Manual) { onChange(app.resound.push.PushTiming.Manual) }
    }
    when (t) {
        is app.resound.push.PushTiming.OnChange -> Group {
            PickRow("两次之间至少隔", app.resound.push.SubscriptionRules.gapChoices(kind).map { it to (if (it < 60) "$it 分钟" else "${it / 60} 小时") }, t.minGapMinutes) {
                onChange(app.resound.push.PushTiming.OnChange(it)) }
        }
        is app.resound.push.PushTiming.Today -> Group {
            t.times.sorted().forEachIndexed { i, m ->
                if (i > 0) RowDivider(16.dp)
                Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).springClick { picking = m }.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(if (t.times.size > 1) "第 ${i + 1} 次" else "推送时间", style = RsType.body, color = c.text, modifier = Modifier.weight(1f))
                    Text(hm(m), style = RsType.headline, color = c.accent)
                    if (t.times.size > 1) Text("移除", style = RsType.subhead, color = c.textTertiary,
                        modifier = Modifier.padding(start = 14.dp).clip(CircleShape).springClick { onChange(t.copy(times = t.times - m)) }.padding(4.dp))
                }
            }
            RowDivider(16.dp)
            Text("＋ 再加一个时间", style = RsType.body, color = c.accent,
                modifier = Modifier.fillMaxWidth().springClick { picking = -1 }.padding(horizontal = 16.dp, vertical = 14.dp))
            RowDivider(16.dp)
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("哪几天", style = RsType.body, color = c.text, modifier = Modifier.weight(1f))
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    listOf("一", "二", "三", "四", "五", "六", "日").forEachIndexed { i, w ->
                        val d = i + 1
                        val on = t.weekdays.isEmpty() || d in t.weekdays
                        Box(Modifier.size(28.dp).clip(CircleShape).background(if (on) c.accent else Color.Transparent)
                            .border(1.dp, if (on) c.accent else c.separator, CircleShape).springClick {
                            val cur = t.weekdays.ifEmpty { (1..7).toSet() }
                            val next = if (d in cur) cur - d else cur + d
                            if (next.isNotEmpty()) onChange(t.copy(weekdays = if (next.size == 7) emptySet() else next))
                        }, contentAlignment = Alignment.Center) { Text(w, style = RsType.caption, color = if (on) c.onAccent else c.textSecondary) }
                    }
                }
            }
        }
        is app.resound.push.PushTiming.Yesterday -> Group {
            Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).springClick { picking = t.at }.padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("每天几点推", style = RsType.body, color = c.text, modifier = Modifier.weight(1f))
                Text(hm(t.at), style = RsType.headline, color = c.accent)
                Text("›", style = RsType.headline.copy(fontWeight = FontWeight.Normal), color = c.textTertiary, modifier = Modifier.padding(start = 8.dp))
            }
        }
        app.resound.push.PushTiming.Manual -> Unit
    }
    picking?.let { old ->
        app.resound.ui.verify.WheelTimeSheet(if (old == -1) "再加一个时间" else "推送时间", if (old == -1) 12 * 60 else old, onDismiss = { picking = null }) { m ->
            when (t) {
                is app.resound.push.PushTiming.Today -> onChange(t.copy(times = ((if (old == -1) t.times else t.times - old) + m).distinct().sorted()))
                is app.resound.push.PushTiming.Yesterday -> onChange(app.resound.push.PushTiming.Yesterday(m))
                else -> Unit
            }
            picking = null
        }
    }
}

/** 睡眠：整理完就推，或每天定时推昨晚 */
@Composable
private fun SleepTiming(at: Int?, onChange: (Int?) -> Unit) {
    val c = Rs.colors
    var picking by remember { mutableStateOf(false) }
    Group {
        CheckRow("整理完就推", "醒来后这一晚整理好就推，最快", at == null) { onChange(null) }
        RowDivider(16.dp)
        CheckRow("每天定时推昨晚的", "到点还没整理完的，整理完再补推", at != null) { if (at == null) onChange(9 * 60) }
    }
    if (at != null) Group {
        Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).springClick { picking = true }.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("每天几点推", style = RsType.body, color = c.text, modifier = Modifier.weight(1f))
            Text(hm(at), style = RsType.headline, color = c.accent)
            Text("›", style = RsType.headline.copy(fontWeight = FontWeight.Normal), color = c.textTertiary, modifier = Modifier.padding(start = 8.dp))
        }
    }
    Note("只推整理好的夜晚；数据不全时会写明原因。")
    if (picking && at != null) app.resound.ui.verify.WheelTimeSheet("每天几点推睡眠", at, onDismiss = { picking = false }) { onChange(it); picking = false }
}

/** 录音的细项 */
@Composable
private fun AudioDetail(sub: PushSubscription, kind: PushKind, onChange: (PushSubscription) -> Unit) {
    val bundled = sub.audioLayout == app.resound.push.AudioLayout.Bundled
    QuestionCard("录音怎么放", "放进文件夹的“录音/日期/”下") {
        Group {
            CheckRow("每 2 小时一个", "拼成一个能直接播放的录音，声音不重新压缩；文件少，好找", bundled) {
                onChange(sub.copy(audioLayout = app.resound.push.AudioLayout.Bundled)) }
            RowDivider(16.dp)
            CheckRow("每段一个", "保留每段原文件，说话多时一天有几百个", !bundled) {
                onChange(sub.copy(audioLayout = app.resound.push.AudioLayout.PerSegment)) }
        }
        if (bundled) {
            Note("例：2026-12-23 08.00-10.00 UTC+8 讨论招聘排期 等3件事.ogg", Rs.colors.textSecondary)
            Note("这 2 小时结束并转写好后生成，标题取说得最久的那件事。换放法只影响之后的录音，已经推出去的不变。")
        }
    }
    QuestionCard("推哪些录音") {
        Group {
            CheckRow("只推人声", "没人说话的、媒体、转写为空的不传", sub.audio != app.resound.push.AudioPush.All) {
                onChange(sub.copy(audio = app.resound.push.AudioPush.Speech)) }
            RowDivider(16.dp)
            CheckRow("全部录音", if (bundled) "包括没人说话的片段；一天几十 MB" else "录下就传，包括没人说话的片段；一天几十 MB", sub.audio == app.resound.push.AudioPush.All) {
                onChange(sub.copy(audio = app.resound.push.AudioPush.All)) }
            RowDivider(16.dp)
            SwitchRow2("也推通话录音", "系统通话录音手机里本来就有，一般不用推", sub.audioCalls) { onChange(sub.copy(audioCalls = it)) }
            RowDivider(16.dp)
            SwitchRow2("也推导入的录音", "导入的原文件你手里本来就有，一般不用推", sub.audioImports) { onChange(sub.copy(audioImports = it)) }
        }
        if (kind != PushKind.LocalFolder) Note("坚果云免费版每月只能上传约 1 GB，建议只推人声，或把录音推到 S3、手机文件夹。", Rs.colors.warning)
    }
    QuestionCard("配不配文字") {
        if (bundled) Group {
            SwitchRow2("附逐字稿", "每个录音配一个同名 txt，标出每句在第几分几秒；每天另有一份目录", sub.audioText != app.resound.push.AudioText.None) {
                onChange(sub.copy(audioText = if (it) app.resound.push.AudioText.Daily else app.resound.push.AudioText.None)) }
        } else Group {
            val texts = listOf(
                Triple(app.resound.push.AudioText.Daily, "每天一份逐字稿", "标出每句对应哪个录音文件；文件少，好翻"),
                Triple(app.resound.push.AudioText.PerSegment, "每段一份", "每段录音配一个同名 txt"),
                Triple(app.resound.push.AudioText.Both, "都要", "每天一份，外加每段一个同名 txt"),
                Triple(app.resound.push.AudioText.None, "不要", "只推录音"),
            )
            texts.forEachIndexed { i, (v, t, d) ->
                if (i > 0) RowDivider(16.dp)
                CheckRow(t, d, sub.audioText == v) { onChange(sub.copy(audioText = v)) }
            }
        }
    }
    QuestionCard("什么时候传") {
        Group {
            if (kind != PushKind.LocalFolder) {
                SwitchRow2("只在连 WiFi 时传", "用流量时先攒着，连上 WiFi 再传", sub.audioWifiOnly) { onChange(sub.copy(audioWifiOnly = it)) }
                RowDivider(16.dp)
            }
            SwitchRow2("只在充电时传", "录音多时更省电，一般晚上充电时传完", sub.audioChargingOnly) { onChange(sub.copy(audioChargingOnly = it)) }
        }
        Note("推出去的文件由你自己管理，涛声不会去删；开着推录音时，手机上没推上去的录音到期也不删。")
    }
}

/** 订阅设置里的一块：浅底圆角，标题统一样式 */
@Composable
private fun Block(title: String, desc: String? = null, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    val c = Rs.colors
    Column(Modifier.fillMaxWidth().clip(androidx.compose.foundation.shape.RoundedCornerShape(18.dp)).background(c.fill).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title, style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.text)
        desc?.let { Text(it, style = RsType.caption, color = c.textTertiary) }
        content()
    }
}

@Composable
private fun SubLabel(text: String) {
    Text(text, style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = Rs.colors.textSecondary, modifier = Modifier.padding(top = 2.dp))
}

@Composable
private fun ToggleRow(title: String, desc: String, on: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    val c = Rs.colors
    Row(Modifier.then(if (enabled) Modifier else Modifier.alpha(0.4f)), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = RsType.body, color = c.text)
            Text(desc, style = RsType.caption, color = c.textSecondary)
        }
        Switch(on) { if (enabled) onChange(it) }
    }
}

/** 卡 214：选手机里的文件夹（SAF），拿持久读写授权；只存树地址和给人看的名字 */
@Composable
private fun LocalFolderPicker(values: MutableMap<String, String>) {
    val c = Rs.colors
    val context = LocalContext.current
    var error by remember { mutableStateOf<String?>(null) }
    val pick = androidx.activity.compose.rememberLauncherForActivityResult(app.resound.backup.LocalBackupFolderContract()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        error = runCatching {
            context.contentResolver.takePersistableUriPermission(uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            values["treeUri"] = uri.toString(); values["displayName"] = folderLabel(uri)
        }.exceptionOrNull()?.let { "这个文件夹不能长期写入，换一个试试" }
    }
    Label("存到哪个文件夹")
    val chosen = values["displayName"]?.takeIf { it.isNotBlank() && !values["treeUri"].isNullOrBlank() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(chosen ?: "还没选", style = RsType.body, color = if (chosen != null) c.text else c.textTertiary, modifier = Modifier.weight(1f),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Pill(if (chosen != null) "换一个" else "选文件夹", filled = chosen == null) { pick.launch(null) }
    }
    error?.let { Text(it, style = RsType.caption, color = c.critical) }
    Text("不需要联网。也可以选 SD 卡、U 盘，或网盘 App 会自动同步的文件夹。", style = RsType.caption, color = c.textTertiary)
}

/** 树地址 → “内部存储/Music/涛声”“SD 卡/涛声” 这样的名字 */
private fun folderLabel(uri: android.net.Uri): String = runCatching {
    val id = android.provider.DocumentsContract.getTreeDocumentId(uri)
    val volume = id.substringBefore(':'); val path = id.substringAfter(':', "")
    val root = if (volume.equals("primary", true)) "内部存储" else if (volume.matches(Regex("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}"))) "SD 卡/U 盘" else volume
    if (path.isBlank()) root else "$root/$path"
}.getOrDefault("手机文件夹")

/** 卡 214：隐私删除后还留在推送文件夹里的文件；可复制路径，自己删完点“已处理” */
@Composable
private fun LeftoverFiles(repo: PushChannels) {
    val c = Rs.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val items by repo.pendingRemoteDeletes.collectAsStateWithLifecycle(initialValue = emptyList())
    if (items.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    RsCard(padding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)) {
        Row(Modifier.fillMaxWidth().springClick { open = !open }, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("${items.size} 个文件还留在推送的文件夹里", style = RsType.body, color = c.text)
                Text("你做了隐私删除，但这些文件之前已经推出去了。涛声不会删远端的文件，需要的话自己去删。", style = RsType.caption, color = c.textSecondary)
            }
            Text(if (open) "收起" else "查看", style = RsType.subhead, color = c.accent, modifier = Modifier.padding(start = 8.dp))
        }
        if (open) {
            Spacer(Modifier.height(8.dp))
            items.forEach { d ->
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(d.path, style = RsType.subhead, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(d.channelName + " · 需要你自己删", style = RsType.caption,
                            color = if (d.manual) c.warning else c.textTertiary)
                    }
                    Text("已处理", style = RsType.subhead, color = c.accent,
                        modifier = Modifier.clip(CircleShape).springClick { scope.launch { repo.dismissRemoteDelete(d.channelId, d.path) } }.padding(8.dp))
                }
            }
            ActionButton("复制全部路径", ActionKind.Secondary) {
                val text = items.joinToString("\n") { "${it.channelName}：${it.path}" }
                context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("待删文件", text))
                android.widget.Toast.makeText(context, "已复制 ${items.size} 个路径", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
}
