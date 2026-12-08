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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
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

    RsSheet(if (ch == null) "添加推送通道" else ch.name, ch?.summary, onDismiss = onDismiss, fixedHeight = true) {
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
        SubscriptionEditor(sub, caps, format, kind, isNew = ch == null) { sub = it }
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
    BasicTextField(
        value, onChange, singleLine = true, textStyle = RsType.body.copy(color = c.text), cursorBrush = SolidColor(c.accent),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.fill).padding(horizontal = 14.dp, vertical = 12.dp),
        decorationBox = { inner -> Box { if (value.isEmpty()) Text(hint, style = RsType.body, color = c.textTertiary); inner() } },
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
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(c.fill).padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(next?.let { "下一次：${app.resound.ui.verify.formatUpcoming(it.at)}，推 ${contentNames(it.contents)}" } ?: "下一次：没有排着的推送",
            style = RsType.body, color = c.text)
        st?.let { StatusLine(it) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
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
 * 卡 289：推送订阅改成一张清单——每行一样内容，左边勾选，右边写它什么时候推；点开一行改细项。
 * 所有通道同一套结构，这个通道推不了的内容灰掉并说明原因。没有模板：新建时按通道类型给默认值。
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun SubscriptionEditor(sub: PushSubscription, caps: PushCapabilities, format: PushFormat, kind: PushKind, isNew: Boolean, onChange: (PushSubscription) -> Unit) {
    val c = Rs.colors
    val screenTimeOn = if (app.resound.AppGraph.isScreenTimeReady)
        app.resound.AppGraph.screenTimeSettings.enabled.collectAsStateWithLifecycle().value
    else false
    var open by remember { mutableStateOf<String?>(null) }
    fun toggleOpen(key: String) { open = if (open == key) null else key }
    // 用户自己改了时间，就不再沿用旧版的共用排程
    fun edit(next: PushSubscription) = onChange(next.copy(legacyTiming = false))
    val noRecords = "这个通道只能发短消息，推不了"

    Block("推什么", "勾选要推的内容，右边是它什么时候推；点一行可以细调") {
        ContentRow("每日回顾", "生成后", sub.dailyReview, onCheck = { edit(sub.copy(dailyReview = it)) })
        ContentRow("每周回顾", "生成后", sub.weeklyReview, onCheck = { edit(sub.copy(weeklyReview = it)) })
        ContentRow("技能卡片", "生成后", sub.skillCards, onCheck = { edit(sub.copy(skillCards = it)) })
        ContentRow("待办提醒", "到点", sub.reminders, onCheck = { edit(sub.copy(reminders = it)) },
            note = "待办到期、标了重点 3 天没进展时推")

        // 整理结果
        val recordsOn = sub.records.isNotEmpty()
        ContentRow("整理结果", if (caps.records) timingText(sub.recordsTiming) else "", recordsOn,
            note = if (caps.records) "${sub.records.size.takeIf { recordsOn }?.let { "$it 类 · " } ?: ""}时间线、待办、灵感、决定、重点" else null,
            disabledReason = noRecords.takeUnless { caps.records },
            expanded = open == "records", onOpen = { toggleOpen("records") },
            onCheck = { edit(sub.copy(records = if (it) RecordKind.entries.toSet() else emptySet())) }) {
            SubLabel("推哪几类")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                RecordKind.entries.forEach { k ->
                    Choice(k.title, k in sub.records) {
                        val next = if (k in sub.records) sub.records - k else sub.records + k
                        if (next.isNotEmpty()) edit(sub.copy(records = next))
                    }
                }
            }
            TimingPicker(sub.recordsTiming, kind) { edit(sub.copy(recordsTiming = it)) }
        }

        // 原话
        val linesOn = sub.lines != LinesMode.Off
        ContentRow("原话", if (caps.records) timingText(sub.linesTiming) else "", linesOn,
            note = if (caps.records) "录音转成的文字" + if (sub.lines == LinesMode.MeOnly) " · 只推我说的" else "" else null,
            disabledReason = noRecords.takeUnless { caps.records },
            expanded = open == "lines", onOpen = { toggleOpen("lines") },
            onCheck = { edit(sub.copy(lines = if (it) LinesMode.All else LinesMode.Off)) }) {
            app.resound.ui.skills.Segments(listOf("全部", "只推我说的"), if (sub.lines == LinesMode.MeOnly) 1 else 0) {
                edit(sub.copy(lines = if (it == 1) LinesMode.MeOnly else LinesMode.All))
            }
            Text("“只推我说的”只含声纹认出是你的话。原话会以明文推出去，注意保管。", style = RsType.caption, color = c.warning)
            ToggleRow("带上语音输入的上下文", "语音输入时屏幕上的对话（别人的消息、AI 回复等）", sub.lineContext) { edit(sub.copy(lineContext = it)) }
            TimingPicker(sub.linesTiming, kind) { edit(sub.copy(linesTiming = it)) }
        }

        // 足迹
        ContentRow("每日足迹", "每天 ${hm(sub.footprintAt)}", sub.footprint,
            note = "去过哪、各待多久；要先在“设置 → 位置足迹”里开始记录",
            expanded = open == "footprint", onOpen = { toggleOpen("footprint") },
            onCheck = { edit(sub.copy(footprint = it)) }) {
            SubLabel("每天几点推")
            DailyTimes(sub.footprintAt) { edit(sub.copy(footprintAt = it)) }
            Text("位置会推到这个通道，注意保管。", style = RsType.caption, color = c.warning)
        }

        // 屏幕时间
        ContentRow("每日屏幕时间", "每天 ${hm(sub.screenTimeAt)}", sub.screenTime,
            note = "用了哪些 App、各用多久" + if (format == PushFormat.Json) "；另附完整时间线" else "",
            disabledReason = "屏幕时间还没开，先在“设置 → 屏幕时间”里打开".takeUnless { screenTimeOn || sub.screenTime },
            expanded = open == "screen", onOpen = { toggleOpen("screen") },
            onCheck = { edit(sub.copy(screenTime = it)) }) {
            SubLabel("每天几点推")
            DailyTimes(sub.screenTimeAt) { edit(sub.copy(screenTimeAt = it)) }
            Text("App 使用记录会推到这个通道，注意保管。", style = RsType.caption, color = c.warning)
        }

        if (!caps.records) Text("想推整理结果和原话，用邮件、文件夹、Notion 或自定义接口。", style = RsType.caption, color = c.textTertiary,
            modifier = Modifier.padding(start = 40.dp))
        // 录音
        val audioOn = sub.audio != app.resound.push.AudioPush.Off
        ContentRow("录音", if (audioOn) (if (sub.audioWifiOnly && kind != PushKind.LocalFolder) "连 WiFi 时" else "录好后") else "",
            audioOn, note = if (caps.audio) "原始录音文件" + if (sub.audio == app.resound.push.AudioPush.Speech) " · 只推人声" else "" else null,
            disabledReason = "这个通道收不了文件，推录音用网盘或手机文件夹".takeUnless { caps.audio },
            expanded = open == "audio", onOpen = { toggleOpen("audio") },
            onCheck = { edit(sub.copy(audio = if (it) app.resound.push.AudioPush.Speech else app.resound.push.AudioPush.Off)) }) {
            AudioOptions(sub, kind) { edit(it) }
        }
    }

    val hasDocs = caps.records && (sub.records.isNotEmpty() || sub.lines != LinesMode.Off)
    // 邮件、Telegram：推当天的或有变化就推时，推过的日子还会变，问一句怎么发更新
    val messageKind = kind == PushKind.Email || kind == PushKind.Telegram
    val revisable = listOfNotNull(sub.recordsTiming.takeIf { sub.records.isNotEmpty() }, sub.linesTiming.takeIf { sub.lines != LinesMode.Off })
        .any { it is app.resound.push.PushTiming.OnChange || it is app.resound.push.PushTiming.Today }
    if (hasDocs && messageKind && revisable) Block("推过的内容又有改动时") {
        val m = sub.messageUpdate
        RadioRow("只发改了什么", "新增、修改、删除了哪几条，消息短", m == app.resound.push.MessageUpdate.OnlyChanges) {
            edit(sub.copy(messageUpdate = app.resound.push.MessageUpdate.OnlyChanges)) }
        RadioRow("重发整天", "这一天最新的完整内容再发一遍，单看这一条就完整", m == app.resound.push.MessageUpdate.WholeDay) {
            edit(sub.copy(messageUpdate = app.resound.push.MessageUpdate.WholeDay)) }
    }
    // 自定义接口给程序对接，保留全量 / 增量
    if (hasDocs && kind == PushKind.Webhook) Block("每次推多少") {
        RadioRow("只推变化", "新增、修改、删除的条目", sub.incremental) { edit(sub.copy(incremental = true)) }
        RadioRow("每次推全部", "范围内的完整内容", !sub.incremental) { edit(sub.copy(incremental = false)) }
    }

    if (hasDocs) Block("范围") {
        SubLabel("只推最近")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf<Int?>(7, 30, 90, 365, null).forEach { d -> Choice(if (d == null) "不限" else "$d 天", sub.rangeDays == d) { edit(sub.copy(rangeDays = d)) } }
        }
        ToggleRow("排除电视、视频等媒体", "外放的剧、视频不推", sub.excludeMedia) { edit(sub.copy(excludeMedia = it)) }
        if (isNew) {
            SubLabel("第一次开启时，补推以前的")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf<Pair<String, Int?>>("从今天开始" to 0, "最近 30 天" to 30, "全部" to null).forEach { (n, d) ->
                    Choice(n, sub.backfillDays == d) { edit(sub.copy(backfillDays = d)) }
                }
            }
        }
    }
    if (hasDocs && caps.folder) Block("文件怎么放") {
        app.resound.ui.skills.Segments(FolderLayout.entries.map { it.title }, sub.layout.ordinal) { edit(sub.copy(layout = FolderLayout.entries[it])) }
        Text(if (sub.layout == FolderLayout.ByCategory) "重点、待办、灵感、决定各一个汇总文件，再加每天一个文件；适合给智能体读。"
            else "只按天放，每天一个文件写全当天内容；适合归档。", style = RsType.caption, color = c.textTertiary)
    }
}

/** 清单里的一行：左边勾选，中间名字和小字，右边什么时候推；能展开的点行展开 */
@Composable
private fun ContentRow(
    title: String, timing: String, on: Boolean, onCheck: (Boolean) -> Unit,
    note: String? = null, disabledReason: String? = null,
    expanded: Boolean = false, onOpen: (() -> Unit)? = null,
    details: (@Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit)? = null,
) {
    val c = Rs.colors
    val enabled = disabledReason == null
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(if (expanded) c.card else Color.Transparent)) {
        Row(Modifier.fillMaxWidth().then(if (enabled && on && onOpen != null) Modifier.springClick(onOpen) else if (enabled) Modifier.springClick { onCheck(!on) } else Modifier)
            .padding(horizontal = 6.dp, vertical = 8.dp).then(if (enabled) Modifier else Modifier.alpha(0.45f)),
            verticalAlignment = Alignment.CenterVertically) {
            CheckDot(on && enabled) { if (enabled) onCheck(!on) }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = RsType.body, color = c.text)
                (disabledReason ?: note)?.let { Text(it, style = RsType.caption, color = c.textTertiary) }
            }
            if (enabled && on && timing.isNotEmpty()) {
                Text(timing, style = RsType.subhead, color = c.accent, maxLines = 1)
                if (onOpen != null && !expanded) Text(" ›", style = RsType.subhead, color = c.textTertiary)
            }
        }
        if (details != null) androidx.compose.animation.AnimatedVisibility(expanded && on && enabled) {
            Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = details)
        }
    }
}

@Composable
private fun CheckDot(on: Boolean, onClick: () -> Unit) {
    val c = Rs.colors
    val bg by animateColorAsState(if (on) c.accent else Color.Transparent, label = "checkDot")
    Box(Modifier.size(24.dp).clip(CircleShape).background(bg).border(1.5.dp, if (on) c.accent else c.textTertiary, CircleShape).springClick(onClick),
        contentAlignment = Alignment.Center) {
        if (on) Text("✓", style = RsType.subhead.copy(fontWeight = FontWeight.Bold), color = Color.White)
    }
}

@Composable
private fun RadioRow(title: String, desc: String, on: Boolean, onClick: () -> Unit) {
    val c = Rs.colors
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(if (on) c.accentSoft else Color.Transparent)
        .springClick(onClick).padding(horizontal = 10.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(20.dp).clip(CircleShape).border(1.5.dp, if (on) c.accent else c.textTertiary, CircleShape), contentAlignment = Alignment.Center) {
            if (on) Box(Modifier.size(10.dp).clip(CircleShape).background(c.accent))
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = RsType.body.copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal), color = c.text)
            Text(desc, style = RsType.caption, color = c.textSecondary)
        }
    }
}

/** 一行右边的时间文字 */
private fun timingText(t: app.resound.push.PushTiming): String = when (t) {
    is app.resound.push.PushTiming.OnChange -> "有变化就推"
    is app.resound.push.PushTiming.Today -> "每天 " + t.times.sorted().joinToString("、") { hm(it) } + weekdayText(t.weekdays)
    is app.resound.push.PushTiming.Yesterday -> "每天 ${hm(t.at)} 推前一天"
    app.resound.push.PushTiming.Manual -> "只手动"
}

private fun weekdayText(days: Set<Int>) = if (days.isEmpty() || days.size == 7) "" else
    " · 周" + days.sorted().joinToString("") { "一二三四五六日"[it - 1].toString() }

/** 整理结果、原话的“什么时候推”：四档，用结果来说 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun TimingPicker(t: app.resound.push.PushTiming, kind: PushKind, onChange: (app.resound.push.PushTiming) -> Unit) {
    val c = Rs.colors
    SubLabel("什么时候推")
    RadioRow("有变化就推", "最快；整理出新内容就推，推过的日子有改动也会更新", t is app.resound.push.PushTiming.OnChange) {
        if (t !is app.resound.push.PushTiming.OnChange) onChange(app.resound.push.PushTiming.OnChange(30)) }
    if (t is app.resound.push.PushTiming.OnChange) {
        SubLabel("两次之间至少隔")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            app.resound.push.SubscriptionRules.gapChoices(kind).forEach { m ->
                Choice(if (m < 60) "$m 分钟" else "${m / 60} 小时", t.minGapMinutes == m) { onChange(app.resound.push.PushTiming.OnChange(m)) } }
        }
    }
    RadioRow("每天定时推当天的", "在你选的时间推当天到那时的内容", t is app.resound.push.PushTiming.Today) {
        if (t !is app.resound.push.PushTiming.Today) onChange(app.resound.push.PushTiming.Today(listOf(22 * 60))) }
    if (t is app.resound.push.PushTiming.Today) {
        SubLabel("每天这些时间（可多选）")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(7, 9, 12, 15, 18, 21, 22, 23).map { it * 60 }.forEach { m ->
                Choice(hm(m), m in t.times) {
                    val next = if (m in t.times) t.times - m else t.times + m
                    if (next.isNotEmpty()) onChange(t.copy(times = next.sorted()))
                }
            }
        }
        SubLabel("哪几天")
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("一", "二", "三", "四", "五", "六", "日").forEachIndexed { i, w ->
                val d = i + 1
                val on = t.weekdays.isEmpty() || d in t.weekdays
                Box(Modifier.size(34.dp).clip(CircleShape).background(if (on) c.selected else c.fill).springClick {
                    val cur = t.weekdays.ifEmpty { (1..7).toSet() }
                    val next = if (d in cur) cur - d else cur + d
                    if (next.isNotEmpty()) onChange(t.copy(weekdays = if (next.size == 7) emptySet() else next))
                }, contentAlignment = Alignment.Center) { Text(w, style = RsType.subhead, color = if (on) c.onSelected else c.textSecondary) }
            }
        }
    }
    RadioRow("每天推前一天的完整内容", "等一天的内容都整理完再推，一天一次；推过就不再改", t is app.resound.push.PushTiming.Yesterday) {
        if (t !is app.resound.push.PushTiming.Yesterday) onChange(app.resound.push.PushTiming.Yesterday(22 * 60)) }
    if (t is app.resound.push.PushTiming.Yesterday) {
        SubLabel("每天几点推")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(7, 8, 9, 12, 18, 22).map { it * 60 }.forEach { m -> Choice(hm(m), t.at == m) { onChange(app.resound.push.PushTiming.Yesterday(m)) } }
        }
    }
    RadioRow("只手动推", "只在点“现在推一次”时推", t == app.resound.push.PushTiming.Manual) { onChange(app.resound.push.PushTiming.Manual) }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun DailyTimes(selected: Int, onPick: (Int) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(12, 18, 20, 21, 22, 23).map { it * 60 }.forEach { m -> Choice(hm(m), selected == m) { onPick(m) } }
    }
}

/** 录音的细项：原样沿用 */
@Composable
private fun AudioOptions(sub: PushSubscription, kind: PushKind, onChange: (PushSubscription) -> Unit) {
    val c = Rs.colors
    app.resound.ui.skills.Segments(listOf("只推人声", "全部录音"), if (sub.audio == app.resound.push.AudioPush.All) 1 else 0) {
        onChange(sub.copy(audio = if (it == 1) app.resound.push.AudioPush.All else app.resound.push.AudioPush.Speech)) }
    Text(if (sub.audio == app.resound.push.AudioPush.Speech) "转写好后再传，没人说话的、媒体、转写为空的不传" else "录下就传，包括没人说话的片段",
        style = RsType.caption, color = c.textTertiary)
    Text("原始录音放进文件夹的“录音/日期/”下。推出去的文件由你自己管理；开着推录音时，手机上没推上去的录音到期也不删。",
        style = RsType.caption, color = c.textTertiary)
    SubLabel("逐字稿")
    val texts = listOf(app.resound.push.AudioText.Daily to "每天一份", app.resound.push.AudioText.PerSegment to "每段一份",
        app.resound.push.AudioText.Both to "都要", app.resound.push.AudioText.None to "不要")
    app.resound.ui.skills.Segments(texts.map { it.second }, texts.indexOfFirst { it.first == sub.audioText }.coerceAtLeast(0)) {
        onChange(sub.copy(audioText = texts[it].first))
    }
    Text(when (sub.audioText) {
        app.resound.push.AudioText.Daily -> "每天一个“日期 逐字稿.txt”，标出每句对应哪个录音文件；文件少，好翻"
        app.resound.push.AudioText.PerSegment -> "每段录音配一个同名 txt"
        app.resound.push.AudioText.Both -> "每天一份，外加每段一个同名 txt"
        app.resound.push.AudioText.None -> "只推录音，不带文字"
    }, style = RsType.caption, color = c.textTertiary)
    if (kind != PushKind.LocalFolder) ToggleRow("只在连 WiFi 时传", "用流量时先攒着，连上 WiFi 再传", sub.audioWifiOnly) { onChange(sub.copy(audioWifiOnly = it)) }
    ToggleRow("只在充电时传", "录音多时更省电，一般晚上充电时传完", sub.audioChargingOnly) { onChange(sub.copy(audioChargingOnly = it)) }
    ToggleRow("推通话录音", "系统通话录音手机里本来就有，一般不用推", sub.audioCalls) { onChange(sub.copy(audioCalls = it)) }
    ToggleRow("推导入的录音", "导入的原文件你手里本来就有，一般不用推", sub.audioImports) { onChange(sub.copy(audioImports = it)) }
    if (kind != PushKind.LocalFolder) Text("“全部录音”一天几十 MB；坚果云免费版每月只能上传约 1 GB，建议选“只推人声”，或把录音推到 S3、手机文件夹。",
        style = RsType.caption, color = c.warning)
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
