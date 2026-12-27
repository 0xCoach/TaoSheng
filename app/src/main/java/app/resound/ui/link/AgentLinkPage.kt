package app.resound.ui.link

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.resound.AppGraph
import app.resound.link.AgentLink
import app.resound.link.AgentLinkService
import app.resound.link.AgentLinkState
import app.resound.link.LinkAccess
import app.resound.link.LinkRange
import app.resound.link.LinkSize
import app.resound.link.LinkSpan
import app.resound.link.LinkShare
import app.resound.link.LinkShareState
import app.resound.link.PendingLink
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.ActionButton
import app.resound.ui.verify.ActionKind
import app.resound.ui.verify.RsCard
import app.resound.ui.verify.RsSheet
import app.resound.ui.verify.RsToggle
import app.resound.ui.verify.springClick
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** 页面能做的事，与服务分开，截图测试可以直接给状态 */
internal class AgentLinkActions(
    val copy: () -> Unit = {}, val copyAgain: (PendingLink) -> Unit = {}, val cancel: () -> Unit = {},
    val open: (String?) -> Unit = {}, val close: () -> Unit = {}, val share: (LinkShare, Boolean) -> Unit = { _, _ -> },
    val range: () -> Unit = {}, val manage: (AgentLink) -> Unit = {}, val subscribe: () -> Unit = {}, val retry: () -> Unit = {},
)

/** 智能体连接（卡 349）。[onSubscribe] 回到官方服务页的充值处。 */
@Composable
fun AgentLinkPage(service: AgentLinkService, bottom: Dp, onSubscribe: () -> Unit) {
    val raw by service.state.collectAsStateWithLifecycle()
    val wallet = AppGraph.official?.wallet?.collectAsStateWithLifecycle()?.value
    val state = raw.withWallet(wallet)
    var checked by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var managing by remember { mutableStateOf<String?>(null) }
    var ranging by remember { mutableStateOf(false) }
    // 只为显示大小，算不出来就不显示
    var sizes by remember { mutableStateOf<Map<LinkRange, LinkSize>>(emptyMap()) }
    LaunchedEffect(state.loaded, state.range) {
        if (!state.loaded) return@LaunchedEffect
        val ranges = (PRESETS + state.range).distinct()
        try { sizes = ranges.zip(service.measure(ranges)).toMap() } catch (e: CancellationException) { throw e } catch (_: Exception) {}
    }

    fun run(block: suspend () -> Unit) {
        if (busy) return
        busy = true; error = null
        scope.launch {
            try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) { error = AgentLinkText.error(e) } finally { busy = false }
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { scope.launch {
        try { service.refresh() } catch (e: CancellationException) { throw e } catch (_: Exception) {}
        checked = true
    } }
    // 智能体连上的那一刻轻震一下：用户多半正拿着手机等
    var known by remember { mutableStateOf<Set<String>?>(null) }
    LaunchedEffect(state.loaded, state.links.map { it.id }) {
        if (!state.loaded) return@LaunchedEffect
        val ids = state.links.mapTo(mutableSetOf()) { it.id }
        if (known?.let { (ids - it).isNotEmpty() } == true) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        known = ids
    }

    // 第一次查询还没回来时不显示“无法确认”
    if (state.access == LinkAccess.Unknown && state.links.isEmpty() && !checked) return
    AgentLinkContent(state, busy, error, bottom, remember(service) { AgentLinkActions(
        copy = { run { copyPrompt(context, service.prepare().prompt); haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) } },
        copyAgain = { copyPrompt(context, it.prompt); haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) },
        cancel = service::cancelPending,
        open = { id -> run { service.open(id) } }, close = service::close, share = service::setShare,
        range = { ranging = true }, manage = { managing = it.id }, subscribe = onSubscribe,
        retry = { run { service.refresh() } },
    ) }, size = sizes[state.range])
    if (ranging) RangeSheet(state.range, sizes, state.transcript, AgentLinkText.rangeNote(state), {
        ranging = false
        service.setRange(it)
    }) { ranging = false }
    managing?.let { id ->
        val link = state.links.firstOrNull { it.id == id }
        if (link == null) managing = null
        else ManageSheet(link, canOpen = state.access == LinkAccess.Member, onOpen = { managing = null; run { service.open(id) } },
            onDisconnect = { managing = null; run { service.disconnect(id) } }) { managing = null }
    }
}

/** 提示词里有密钥：系统剪贴板预览里不显示内容 */
private fun copyPrompt(context: Context, prompt: String) {
    val clip = ClipData.newPlainText("涛声智能体连接", prompt).apply {
        description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
    }
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
}

@Composable
internal fun AgentLinkContent(state: AgentLinkState, busy: Boolean, error: String?, bottom: Dp, actions: AgentLinkActions,
                              now: Long = rememberNow(state.opening != null || state.pending != null || state.links.isNotEmpty(), state.opening?.until, state.pending?.expiresAt),
                              size: LinkSize? = null) {
    val c = Rs.colors
    if (!state.loaded) return
    val member = state.access == LinkAccess.Member
    val linked = state.links.isNotEmpty()
    val pending = state.pending?.takeIf { it.expiresAt > now }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottom + 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (linked) {
            if (pending != null) WaitingCard(pending, now, state, size, actions) else ChannelCard(state, now, busy, actions)
            LinksCard(state, now, busy, member, pending, actions)
        } else HeroCard(pending != null)
        error?.let { Text(it, style = RsType.subhead, color = c.critical, modifier = Modifier.padding(horizontal = 6.dp)) }
        when {
            !member && !linked && state.access != LinkAccess.Unknown -> MemberCard(actions.subscribe)
            state.access == LinkAccess.Unknown && !linked -> RetryCard(busy, actions.retry)
            linked -> ShareCard(state, size, actions)
            else -> {
                if (pending == null) ShareCard(state, size, actions)
                AnimatedContent(pending, contentKey = { it != null }, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "connect") { p ->
                    if (p != null) WaitingCard(p, now, state, size, actions)
                    else Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        RangeLine(state, size, actions.range)
                        ActionButton(if (busy) "正在生成…" else "一键复制提示词", ActionKind.Primary, enabled = !busy, onClick = actions.copy)
                    }
                }
            }
        }
        Footnote()
    }
}

// ---------- 还没连接 ----------

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun HeroCard(waiting: Boolean) {
    val c = Rs.colors
    RsCard(padding = PaddingValues(horizontal = 20.dp, vertical = 18.dp)) {
        LinkFlow(if (waiting) FlowMode.Waiting else FlowMode.Still)
        if (waiting) Text("等待智能体连接", style = RsType.title, color = c.text, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
        else RotatingQuestion(Modifier.padding(top = 6.dp))
        Text("把一段提示词发给你的智能体，\n它读过涛声的记录，就能回答你。",
            style = RsType.subhead, color = c.textSecondary, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
        // 每个名字单独成块，换行时不会被拆开
        FlowRow(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(4.dp), maxItemsInEachRow = 4) {
            AGENT_NAMES.forEach { Text(it, style = RsType.caption, color = c.textTertiary, maxLines = 1, modifier = Modifier.alignByBaseline()) }
        }
    }
}

/** 连上以后能问的话，轮流显示；页面不在眼前时停下 */
@Composable
private fun RotatingQuestion(modifier: Modifier = Modifier) {
    val owner = LocalLifecycleOwner.current
    var index by remember { mutableIntStateOf(0) }
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) { delay(QUESTION_MS); index = (index + 1) % QUESTIONS.size }
        }
    }
    val style = RsType.title.copy(textAlign = TextAlign.Center)
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        // 按最长的一句留好高度，字体调大、换行时下面的内容也不会跳
        QUESTIONS.forEach { Text(it, style = style, color = Color.Transparent, modifier = Modifier.fillMaxWidth().clearAndSetSemantics {}) }
        AnimatedContent(index, transitionSpec = {
            (fadeIn(tween(360, delayMillis = 90)) + slideInVertically(tween(420)) { it / 2 }) togetherWith (fadeOut(tween(180)) + slideOutVertically(tween(300)) { -it / 2 })
        }, contentAlignment = Alignment.Center, label = "question") {
            Text(QUESTIONS[it], style = style, color = Rs.colors.text, modifier = Modifier.fillMaxWidth())
        }
    }
}

private val AGENT_NAMES = listOf("Claude", "ChatGPT", "Codex", "WorkBuddy", "Grok Bot", "Muse", "小豆 等")
private const val QUESTION_MS = 3_200L
private val QUESTIONS = listOf("我的时间都去哪了？", "最近都在忙些啥？", "在 AI 眼里，我是什么样的人？", "最近手机上都看了点啥？", "我最近的睡眠怎么样？")

@Composable
private fun MemberCard(onSubscribe: () -> Unit) {
    val c = Rs.colors
    RsCard {
        Text("会员有效，或体验点未到期且有余额时可用", style = RsType.headline, color = c.text)
        Text("只买加量包不包含。不另外扣点，默认同步最近 3 个月的记录，范围可以自己改，之后每天更新。", style = RsType.subhead, color = c.textSecondary, modifier = Modifier.padding(top = 4.dp, bottom = 14.dp))
        ActionButton("开通会员", ActionKind.Primary, onClick = onSubscribe)
    }
}

@Composable
private fun RetryCard(busy: Boolean, onRetry: () -> Unit) {
    val c = Rs.colors
    RsCard {
        Text("暂时无法确认能否使用", style = RsType.headline, color = c.text)
        Text("可能是网络不稳定。", style = RsType.subhead, color = c.textSecondary, modifier = Modifier.padding(top = 4.dp, bottom = 14.dp))
        ActionButton(if (busy) "正在查询…" else "重试", ActionKind.Secondary, enabled = !busy, onClick = onRetry)
    }
}

@Composable
private fun WaitingCard(p: PendingLink, now: Long, state: AgentLinkState, size: LinkSize?, actions: AgentLinkActions) {
    val c = Rs.colors
    RsCard {
        Text("提示词已复制", style = RsType.headline, color = c.text)
        Spacer(Modifier.height(12.dp))
        Step(1, "打开你的智能体，粘贴到对话框并发送")
        Step(2, "它连上后，这里会自动开始同步")
        RangeLine(state, size, actions.range)
        Text("${AgentLinkText.minutesLeft(p.expiresAt, now)} 分钟内有效，只能用一次。可以离开这个页面去发送。\n智能体要能联网、能运行程序，只能聊天的模式连不上。", style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 4.dp, bottom = 14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ActionButton("取消", ActionKind.Secondary, Modifier.weight(1f), onClick = actions.cancel)
            ActionButton("再复制一次", ActionKind.Primary, Modifier.weight(1.6f)) { actions.copyAgain(p) }
        }
    }
}

/** 要传多少，在开始之前就让人看到，也能当场改。紧挨着复制按钮，不混在开关里 */
@Composable
private fun RangeLine(state: AgentLinkState, size: LinkSize?, onRange: () -> Unit) {
    val c = Rs.colors
    Row(Modifier.springClick(onRange).heightIn(min = 40.dp).padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(AgentLinkText.willSync(state, size), style = RsType.subhead, color = c.textSecondary, modifier = Modifier.weight(1f, fill = false))
        Text("更改 ›", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.accent, maxLines = 1, softWrap = false, modifier = Modifier.padding(start = 10.dp))
    }
}

@Composable
private fun Step(n: Int, text: String) {
    val c = Rs.colors
    Row(Modifier.padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(22.dp).clip(CircleShape).background(c.accentSoft), contentAlignment = Alignment.Center) {
            Text("$n", style = RsType.caption.copy(fontWeight = FontWeight.SemiBold), color = c.accent)
        }
        Text(text, style = RsType.body, color = c.text, modifier = Modifier.padding(start = 10.dp))
    }
}

// ---------- 已连接 ----------

@Composable
private fun ChannelCard(state: AgentLinkState, now: Long, busy: Boolean, actions: AgentLinkActions) {
    val c = Rs.colors
    val opening = state.opening?.takeIf { it.until > now }
    val syncing = opening != null && state.links.any { it.sync?.paused == false }
    RsCard(padding = PaddingValues(horizontal = 20.dp, vertical = 18.dp)) {
        LinkFlow(when { opening == null || opening.reconnecting -> FlowMode.Still; syncing -> FlowMode.Live; else -> FlowMode.Waiting })
        Spacer(Modifier.height(8.dp))
        when {
            state.access == LinkAccess.Expired || state.access == LinkAccess.NonMember -> {
                Text("暂无连接资格，更新已暂停", style = RsType.headline, color = c.text)
                Text("已经同步的记录仍在你的智能体里。只买加量包不包含，开通会员后自动恢复，不用重新连接。", style = RsType.subhead, color = c.textSecondary, modifier = Modifier.padding(top = 4.dp, bottom = 14.dp))
                ActionButton("开通会员", ActionKind.Primary, onClick = actions.subscribe)
            }
            opening != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                val left = AgentLinkText.minutesLeft(opening.until, now)
                TimeRing(left, (opening.until - now) / (30 * 60_000f))
                Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                    val who = opening.linkId?.let { id -> state.links.firstOrNull { it.id == id }?.name }
                    Text(when { opening.reconnecting -> "正在重新连接"; who != null -> "只对 $who 开放"; else -> "正在开放" },
                        style = RsType.headline, color = c.text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Text(AgentLinkText.opened(opening), style = RsType.caption, color = c.textSecondary, modifier = Modifier.padding(top = 2.dp))
                }
                // 第一次同步没传完时，停下只是暂停：进度留着，能接着传
                Text(if (state.links.any { it.syncedUntil == null && (opening.linkId == null || opening.linkId == it.id) }) "暂停" else "结束", style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold), color = c.text,
                    modifier = Modifier.springClick(actions.close).clip(CircleShape).background(c.fill).padding(horizontal = 16.dp, vertical = 9.dp))
            }
            state.syncingFirst -> {
                Text(if (state.links.any { it.sync != null }) "同步已暂停" else "第一次同步还没完成", style = RsType.headline, color = c.text)
                Text("已经传完的不会重传。可以先调整范围，再继续。", style = RsType.subhead, color = c.textSecondary, modifier = Modifier.padding(top = 4.dp, bottom = 14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ActionButton("调整范围", ActionKind.Secondary, Modifier.weight(1f), onClick = actions.range)
                    ActionButton(if (busy) "正在开放…" else "继续同步", ActionKind.Primary, Modifier.weight(1.4f), enabled = !busy) {
                        actions.open(state.links.filter { it.syncedUntil == null }.singleOrNull()?.id)
                    }
                }
            }
            else -> {
                Text("让智能体读取最新记录", style = RsType.headline, color = c.text)
                Text("平时通道是关着的。它想读取时，打开涛声就会问你，点一次“允许”就行。", style = RsType.subhead, color = c.textSecondary, modifier = Modifier.padding(top = 4.dp, bottom = 14.dp))
                ActionButton(if (busy) "正在开放…" else "开放 30 分钟", ActionKind.Primary, enabled = !busy) { actions.open(null) }
            }
        }
    }
}

@Composable
private fun LinksCard(state: AgentLinkState, now: Long, busy: Boolean, member: Boolean, pending: PendingLink?, actions: AgentLinkActions) {
    val c = Rs.colors
    RsCard(Modifier.animateContentSize(), PaddingValues(horizontal = 18.dp, vertical = 6.dp)) {
        state.links.forEachIndexed { i, link ->
            key(link.id) {
                if (i > 0) Line(start = 52.dp)
                Row(Modifier.fillMaxWidth().springClick { actions.manage(link) }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    AgentAvatar(link.name)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(link.name, style = RsType.headline, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(linkLine(link, now, state.opening?.let { it.linkId == null || it.linkId == link.id } == true), style = RsType.caption, color = c.textSecondary, modifier = Modifier.padding(top = 1.dp))
                    }
                    Text("›", style = RsType.headline.copy(fontWeight = FontWeight.Normal), color = c.textTertiary)
                }
                AnimatedVisibility(link.sync != null && link.syncedUntil == null, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                    link.sync?.let { Box(Modifier.padding(bottom = 14.dp)) { WeekGrid(it, link.name, state.opening?.let { o -> o.linkId == null || o.linkId == link.id } == true, state.range, actions.range) } }
                }
            }
        }
        if (member && pending == null) {
            Line(start = 0.dp)
            // 新的连接会接管通道，等这一个同步完再来
            if (state.opening != null && state.links.any { it.sync != null }) Text("同步完成后，可以再连接一个", style = RsType.caption, color = c.textTertiary,
                textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp))
            else if (state.links.size < state.maxLinks) Text(if (busy) "请稍等…" else "＋ 再连接一个", style = RsType.body.copy(fontWeight = FontWeight.Medium), color = c.accent,
                textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().springClick { if (!busy) actions.copy() }.padding(vertical = 14.dp))
            else Text("最多连接 ${state.maxLinks} 个，断开一个不用的就能再连", style = RsType.caption, color = c.textTertiary,
                textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp))
        }
    }
}

internal fun linkLine(link: AgentLink, now: Long, opened: Boolean = false): String {
    if (link.sync != null) return if (link.syncedUntil == null) "第一次同步" else if (link.sync.paused) "更新暂停了" else "正在更新"
    if (link.syncedUntil == null) return if (opened) "正在准备第一次同步，可能要一两分钟" else "第一次同步还没完成，允许后会接着传"
    val read = link.lastReadAt?.let { "上次读取 " + AgentLinkText.ago(it, now) } ?: "还没读取过"
    return listOfNotNull(link.syncedUntil?.let { "记录到" + AgentLinkText.moment(it, now) }, read).joinToString(" · ")
}

@Composable
private fun ManageSheet(link: AgentLink, canOpen: Boolean, onOpen: () -> Unit, onDisconnect: () -> Unit, onDismiss: () -> Unit) {
    val c = Rs.colors
    var confirm by remember { mutableStateOf(false) }
    val now = remember { System.currentTimeMillis() }
    RsSheet(link.name, "${AgentLinkText.moment(link.connectedAt, now)} 连接 · ${linkLine(link, now)}", onDismiss) {
        if (canOpen && !confirm) ActionButton("只对它开放 30 分钟", ActionKind.Primary, onClick = onOpen)
        if (confirm) Text("断开后它不能再读取新的记录。已经存到它那里的内容，要在它那边删除。", style = RsType.subhead, color = c.textSecondary)
        ActionButton(if (confirm) "确定断开" else "断开连接", ActionKind.Danger) { if (confirm) onDisconnect() else confirm = true }
        if (confirm) ActionButton("先不断开", ActionKind.Secondary, onClick = onDismiss)
    }
}

// ---------- 内容 ----------

@Composable
private fun ShareCard(state: AgentLinkState, size: LinkSize?, actions: AgentLinkActions) {
    val c = Rs.colors
    RsCard(padding = PaddingValues(horizontal = 18.dp, vertical = 6.dp)) {
        Column(Modifier.padding(vertical = 11.dp)) {
            Text("它能读到什么", style = RsType.headline, color = c.text)
            Text("事件、待办、专题和每周回顾，另外几项可以单独开关。", style = RsType.caption, color = c.textSecondary, modifier = Modifier.padding(top = 2.dp))
        }
        // 还没连接时，范围写在复制按钮旁边，这里不重复
        if (state.links.isNotEmpty()) Line(start = 0.dp)
        if (state.links.isNotEmpty()) Row(Modifier.fillMaxWidth().springClick(actions.range).heightIn(min = 48.dp).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("同步时间范围", style = RsType.body, color = c.text, maxLines = 1, softWrap = false)
            Text(AgentLinkText.range(state.range) + " ›", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.accent, textAlign = TextAlign.End, modifier = Modifier.weight(1f).padding(start = 10.dp))
        }
        LinkShare.entries.forEach { share ->
            val s = state.shares[share] ?: LinkShareState()
            Line(start = 0.dp)
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                val (title, note) = share.words()
                Text(title, style = RsType.body, color = if (s.available) c.text else c.textTertiary, maxLines = 1, softWrap = false)
                Text(if (share == LinkShare.Transcript && size != null) "$note，${AgentLinkText.size(size.transcript)}" else note, style = RsType.caption, color = c.textTertiary, modifier = Modifier.weight(1f).padding(horizontal = 10.dp))
                if (s.available) RsToggle(s.on) { actions.share(share, it) }
                else Text("未启用", style = RsType.caption, color = c.textTertiary)
            }
        }
    }
}

private val PRESETS = listOf(LinkSpan.Month, LinkSpan.Quarter, LinkSpan.HalfYear, LinkSpan.All).map { LinkRange(it) }

@Composable
private fun RangeSheet(range: LinkRange, sizes: Map<LinkRange, LinkSize>, transcript: Boolean, note: String, onPick: (LinkRange) -> Unit, onDismiss: () -> Unit) =
    RsSheet("同步时间范围", "从什么时候的记录开始给，之后每天的都会更新。", onDismiss) { RangeOptions(range, sizes, transcript, note, onPick) }

@Composable
internal fun RangeOptions(range: LinkRange, sizes: Map<LinkRange, LinkSize>, transcript: Boolean, note: String, onPick: (LinkRange) -> Unit) {
    val c = Rs.colors
    val context = LocalContext.current
    fun sizeOf(r: LinkRange) = sizes[r]?.let { AgentLinkText.size(it.digest + if (transcript) it.transcript else 0) }
    Column {
        PRESETS.forEachIndexed { i, preset ->
            if (i > 0) Line(start = 0.dp)
            RangeRow(AgentLinkText.range(preset), sizeOf(preset), range == preset) { onPick(preset) }
        }
        Line(start = 0.dp)
        val custom = range.span == LinkSpan.Since
        RangeRow(if (custom) AgentLinkText.range(range) else "从某天开始…", if (custom) sizeOf(range) else null, custom) {
            val day = range.since ?: java.time.LocalDate.now().minusMonths(1)
            android.app.DatePickerDialog(context, { _, y, m, d -> onPick(LinkRange(LinkSpan.Since, java.time.LocalDate.of(y, m + 1, d))) },
                day.year, day.monthValue - 1, day.dayOfMonth).apply { datePicker.maxDate = System.currentTimeMillis() }.show()
        }
    }
    Text(note, style = RsType.caption, color = c.textTertiary)
}

@Composable
private fun RangeRow(title: String, size: String?, on: Boolean, onClick: () -> Unit) {
    val c = Rs.colors
    Row(Modifier.fillMaxWidth().springClick(onClick).heightIn(min = 50.dp).padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = RsType.body.copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal), color = if (on) c.accent else c.text, modifier = Modifier.weight(1f))
        size?.let { Text(it, style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(start = 10.dp)) }
        Text(if (on) "✓" else "", style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.accent, textAlign = TextAlign.End, modifier = Modifier.width(26.dp))
    }
}

private fun LinkShare.words() = when (this) {
    LinkShare.Transcript -> "原话" to "含身边的人说的话"
    LinkShare.Places -> "位置足迹" to "去过哪里、待了多久"
    LinkShare.Sleep -> "睡眠" to "几点睡、几点醒"
    LinkShare.ScreenTime -> "屏幕时间" to "用了哪些应用、多久"
}

@Composable
private fun Footnote() {
    Text("记录在手机上加密后发出，官方只负责转送，看不到内容，也不保存。录音、声纹和问问聊天不会发出。提示词里有解密密钥，只发给你信任的智能体。",
        style = RsType.caption, color = Rs.colors.textTertiary, modifier = Modifier.padding(horizontal = 6.dp))
}

@Composable
private fun Line(start: Dp) = Box(Modifier.padding(start = start).fillMaxWidth().height(0.5.dp).background(Rs.colors.separator))

// ---------- 智能体想更新 ----------

/** 挂在外壳上：打开涛声时，如果有智能体想更新就问一次。没用过这个功能的人什么都不做 */
@Composable
fun AgentLinkHost() {
    var service by remember { mutableStateOf(AppGraph.activeAgentLink) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { service = AppGraph.activeAgentLink }
    service?.let { RequestHost(it) }
}

@Composable
private fun RequestHost(service: AgentLinkService) {
    val state by service.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val request = state.request?.takeIf { state.access == LinkAccess.Member } ?: return
    val unfinished = state.links.firstOrNull { it.id == request.linkId }?.syncedUntil == null
    RequestSheet(request.name, unfinished, busy, error, onLater = { service.dismissRequest(request.linkId) }) {
        busy = true; error = null
        scope.launch {
            try { service.open(request.linkId) } catch (e: CancellationException) { throw e } catch (e: Exception) { error = AgentLinkText.error(e) } finally { busy = false }
        }
    }
}

/** 误碰外面不能当成“这次不用”：那会半小时不再问，智能体一直连不上。只有两个按钮能关 */
@Composable
internal fun RequestSheet(name: String, unfinished: Boolean, busy: Boolean, error: String?, onLater: () -> Unit, onAllow: () -> Unit) =
    RsSheet(if (unfinished) "$name 想继续同步你的记忆" else "$name 想读取你的新记录",
        (if (unfinished) "会从上次停下的地方接着传。" else "它会读取上次之后的新记录。") + "允许后 30 分钟内不用再确认。", onDismiss = null) {
        RequestButtons(busy, error, onLater, onAllow)
    }

@Composable
internal fun RequestButtons(busy: Boolean, error: String?, onLater: () -> Unit, onAllow: () -> Unit) {
    error?.let { Text(it, style = RsType.subhead, color = Rs.colors.critical) }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        ActionButton("这次不用", ActionKind.Secondary, Modifier.weight(1f), onClick = onLater)
        ActionButton(if (busy) "正在开放…" else "允许 30 分钟", ActionKind.Primary, Modifier.weight(1.6f), enabled = !busy, onClick = onAllow)
    }
}
