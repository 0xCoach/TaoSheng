package app.resound.ui.official

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import app.resound.AppGraph
import app.resound.official.Wallet
import app.resound.link.LinkAccess
import app.resound.link.connectionAvailable
import app.resound.ui.link.AgentQuickOpen
import app.resound.ui.link.ConnectionButton
import app.resound.ui.link.LinkGlyph
import app.resound.ui.link.StatusChip
import app.resound.ui.link.quickHint
import app.resound.ui.link.withWallet
import app.resound.ui.link.AgentLinkText
import app.resound.ui.link.TimeRing
import app.resound.ui.link.rememberNow
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.resound.ResoundApp
import app.resound.claw.*
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.*
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
private fun WeChatGlyph() {
    val c = Rs.colors
    Box(Modifier.size(42.dp).background(c.accent.copy(alpha = .11f), RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(26.dp)) {
            val u = size.width / 26
            drawOval(c.accent, Offset(u, 2*u), Size(19*u, 16*u))
            drawCircle(c.onPrimary, 1.3f*u, Offset(7*u, 9*u))
            drawCircle(c.onPrimary, 1.3f*u, Offset(13*u, 9*u))
            drawOval(c.elevated, Offset(9*u, 10*u), Size(17*u, 15*u))
            drawOval(c.accent, Offset(10.5f*u, 11.5f*u), Size(14*u, 12*u))
        }
    }
}

@Composable
private fun sessionTime(state: ClawState) =
    rememberNow(state.opening != null, state.opening?.until, readTime = SystemClock::elapsedRealtime)

internal fun Wallet?.canUseWeChat() = this != null && "clawBot" in features && connectionAvailable(
    membership?.expiresAt ?: 0, trialMillicredits, trialExpiresAt, System.currentTimeMillis())

@Composable
internal fun HomeConnectionSwitches() {
    val service = (LocalContext.current.applicationContext as? ResoundApp)?.claw ?: return
    val weChat by service.state.collectAsStateWithLifecycle()
    // 不为从未连接过智能体的人初始化通道或发请求。
    val agent = AppGraph.activeAgentLink
    val raw = agent?.state?.collectAsStateWithLifecycle()?.value
    if (!weChat.bound && raw?.links.isNullOrEmpty()) return
    val wallet = AppGraph.official?.let { shownWallet(it) }
    val link = raw?.withWallet(wallet)
    val showWeChat = weChat.bound && (wallet.canUseWeChat() || weChat.opening != null)
    val showAgent = link != null && link.links.isNotEmpty() && link.pending == null &&
        (link.opening != null || (link.access == LinkAccess.Member && wallet?.features?.contains("agentLink") == true))
    if (!showWeChat && !showAgent) return
    RsCard(Modifier.padding(top = 12.dp), PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
        if (showWeChat) HomeWeChatCard(weChat, service::resume, service::pause)
        if (showAgent) {
            if (showWeChat) Spacer(Modifier.fillMaxWidth().padding(vertical = 12.dp).height(0.5.dp).background(Rs.colors.hairline))
            val gate = link.opening
            val now = rememberNow(gate != null, gate?.until)
            AgentQuickOpen(agent, link) { busy, error, start ->
                HomeConnectionRow("智能体连接", gate?.until, now, busy,
                    error ?: link.quickHint().orEmpty(), error != null, start, agent::close) { LinkGlyph(gate != null) }
            }
        }
    }
}

@Composable
internal fun HomeWeChatCard(state: ClawState, open: () -> Unit, close: () -> Unit) {
    val gate = state.opening
    val hint = when {
        state.hint.isNotBlank() -> state.hint
        state.phase == Phase.Checking -> "开放后就可以去微信提问"
        gate == null -> "先开放 30 分钟，再去微信发消息"
        gate.until == gate.latest -> "已达续期上限，到时自动关闭"
        else -> "每次回复后续至 30 分钟"
    }
    HomeConnectionRow("微信连接", gate?.until, sessionTime(state), state.phase == Phase.Checking,
        hint, state.hint.isNotBlank(), open, close) { WeChatGlyph() }
}

@Composable
private fun HomeConnectionRow(title: String, until: Long?, now: Long, busy: Boolean,
    hint: String, warning: Boolean, open: () -> Unit, close: () -> Unit, glyph: @Composable () -> Unit) {
    val c = Rs.colors
    val active = until != null
    val status = when {
        busy -> "正在开放…"
        until != null -> "${AgentLinkText.minutesLeft(until, now)} 分钟后关闭"
        else -> "已关闭"
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        glyph()
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, style = RsType.headline, color = c.text)
                Text(status, style = RsType.caption, color = if (active) c.accent else c.textSecondary)
            }
            Text(hint, style = RsType.caption, color = if (warning) c.critical else c.textSecondary,
                modifier = Modifier.padding(top = 3.dp))
        }
        if (!busy) {
            val toggle = if (active) close else open
            val action = if (active) "结束" else "一键打开"
            Box(Modifier.clearAndSetSemantics {
                role = Role.Switch
                toggleableState = ToggleableState(active)
                contentDescription = "$title，$status，$hint"
                onClick(action) { toggle(); true }
            }) { ConnectionButton(action, toggle) }
        }
    }
}

@Composable
internal fun ClawBotCard(enabled: Boolean, allowed: Boolean) {
    val service = (LocalContext.current.applicationContext as? ResoundApp)?.claw ?: return
    ClawEntry(enabled, service, allowed)
}

@Composable
internal fun ClawEntry(enabled: Boolean, service: ClawService, allowed: Boolean = enabled) {
    val state by service.state.collectAsStateWithLifecycle()
    if (!enabled && !state.bound && state.phase == Phase.Idle) return
    var show by rememberSaveable { mutableStateOf(false) }
    val now = sessionTime(state)
    WeChatEntryCard(state, allowed, now, service::resume) { show = true }
    if (show) ClawSheet(state, service, allowed, now) {
        if (!state.bound) service.cancel()
        show = false
    }
}

@Composable
internal fun WeChatEntryCard(state: ClawState, allowed: Boolean, now: Long, start: () -> Unit, details: () -> Unit) {
    val c = Rs.colors
    RsCard(Modifier.springClick(details), PaddingValues(horizontal = 18.dp, vertical = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            WeChatGlyph()
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("微信连接", Modifier.weight(1f), style = RsType.headline, color = c.text)
                    val gate = state.opening
                    when {
                        gate != null -> StatusChip(AgentLinkText.Status(
                            "${AgentLinkText.minutesLeft(gate.until, now)} 分钟后关闭", AgentLinkText.Tone.Live))
                        state.phase == Phase.Checking -> Text("正在检查", style = RsType.caption, color = c.textSecondary)
                        state.phase == Phase.Scan || state.phase == Phase.Code ->
                            Text("等待配对", style = RsType.caption, color = c.accent)
                        !state.bound -> ConnectionButton("去连接", details)
                        !allowed -> Text("暂不可用", style = RsType.caption, color = c.textSecondary)
                        else -> ConnectionButton("一键打开", start)
                    }
                }
                val hint = when {
                    state.hint.isNotEmpty() -> state.hint
                    state.opening != null && state.opening.until == state.opening.latest -> "本次最多开放 2 小时，到时自动关闭"
                    state.opening != null -> "去微信提问或领文件，回复后续至 30 分钟"
                    state.bound && !allowed -> "暂时无法开放，点此查看连接详情"
                    state.bound -> "打开后再去微信发消息，开放 30 分钟"
                    else -> "在微信里问问，随时查阅和领取记忆文件"
                }
                Text(hint, style = RsType.subhead, color = if (state.hint.isEmpty()) c.textSecondary else c.critical,
                    modifier = Modifier.padding(top = 4.dp))
            }
            Text("›", style = RsType.headline, color = c.textTertiary, modifier = Modifier.padding(start = 10.dp))
        }
    }
}

@Composable
private fun ClawSheet(state: ClawState, service: ClawService, enabled: Boolean, now: Long, dismiss: () -> Unit) {
    val c = Rs.colors
    var remove by remember(state.bound) { mutableStateOf(false) }
    val pairing = state.phase == Phase.Scan || state.phase == Phase.Code
    val title = when {
        remove -> "解除微信连接？"
        state.phase == Phase.Scan -> "用微信扫码"
        state.phase == Phase.Code -> "向 ClawBot 发送配对码"
        state.phase == Phase.Working -> "正在处理微信请求"
        else -> "微信连接"
    }
    RsSheet(title, onDismiss = dismiss) {
        if (remove) {
            Text("将清除本机授权并停止收发。已发到微信的文件会保留。如需撤销微信端授权，请同时在 ClawBot 设置里断开。", style = RsType.body, color = c.text)
            ActionButton("解除连接", ActionKind.Danger) { service.remove(); dismiss() }
            ActionButton("取消", ActionKind.Secondary) { remove = false }
            return@RsSheet
        }
        if (state.hint.isNotBlank()) Text(state.hint, style = RsType.subhead, color = c.critical)
        when {
            pairing -> {
                var remaining by remember(state.until) { mutableIntStateOf(0) }
                LaunchedEffect(state.until) {
                    while (true) {
                        remaining = ((state.until - System.currentTimeMillis() + 999) / 1000).toInt().coerceAtLeast(0)
                        delay(1000)
                    }
                }
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (state.phase == Phase.Scan) {
                        Text("第 1 步 · 扫码授权后，回到这里查看配对码。", style = RsType.subhead, color = c.textSecondary)
                        val image by produceState<Bitmap?>(null, state.qr) {
                            value = withContext(Dispatchers.Default) {
                                val bits = QRCodeWriter().encode(state.qr, BarcodeFormat.QR_CODE, 640, 640)
                                Bitmap.createBitmap(IntArray(640*640) { if (bits[it%640, it/640]) -16777216 else -1 },
                                    640, 640, Bitmap.Config.ARGB_8888)
                            }
                        }
                        image?.let { Image(it.asImageBitmap(), "微信授权二维码", Modifier.size(220.dp), filterQuality = FilterQuality.None) }
                        Text("同一部手机可以尝试截图后在微信扫一扫中从相册识别。请勿转发，使用后删除截图。", style = RsType.caption, color = c.textSecondary)
                    } else {
                        Text("第 2 步 · 在刚授权的「微信 ClawBot」对话里发送下面六位数字。", style = RsType.subhead, color = c.textSecondary)
                        Text(state.code, style = RsType.title.copy(fontFamily = FontFamily.Monospace,
                            fontSize = 34.sp, lineHeight = 46.sp, letterSpacing = 3.sp, fontWeight = FontWeight.Bold),
                            color = c.accent, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()
                                .background(c.fill, RoundedCornerShape(16.dp)).padding(vertical = 16.dp))
                        Text("不要把配对码发给任何其他人。", style = RsType.caption, color = c.textSecondary)
                    }
                    Text("剩余 ${remaining / 60} 分 ${remaining % 60} 秒", style = RsType.caption, color = c.textTertiary)
                }
                ActionButton("取消配对", ActionKind.Secondary, onClick = dismiss)
            }
            state.phase == Phase.Checking -> Text("正在检查连接资格…", style = RsType.body, color = c.textSecondary)
            else -> {
                val gate = state.opening
                if (!enabled && gate == null) Text("请先检查官方服务的连接资格。", style = RsType.subhead, color = c.critical)
                if (gate != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TimeRing(AgentLinkText.minutesLeft(gate.until, now), (gate.until - now) / (30 * 60_000f))
                        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                            Text("正在开放", style = RsType.headline, color = c.text)
                            Text(if (gate.until == gate.latest) "已到单次最长 2 小时，到点自动关闭"
                                else "每次回复后续至 30 分钟，单次最长 2 小时",
                                style = RsType.caption, color = c.textSecondary)
                        }
                        Text("结束", style = RsType.headline, color = c.accent,
                            modifier = Modifier.springClick { service.pause() }.padding(vertical = 12.dp))
                    }
                } else {
                    Text(if (state.bound) "先在这里或涛声首页开放，再去微信发消息。关闭期间的消息请重新发送。"
                        else "首次配对后自动开放 30 分钟。以后先在涛声首页打开「微信连接」，再去微信发消息。",
                        style = RsType.body, color = c.text)
                    Text("每次回复后续至 30 分钟，单次最长 2 小时。到时停止监听，保留绑定。",
                        style = RsType.subhead, color = c.textSecondary)
                    if (state.bound) ActionButton("开放 30 分钟", ActionKind.Primary, enabled = enabled, onClick = service::resume)
                }
                if (state.bound) Text("也可在手机下拉快捷设置中添加「微信连接」开关。", style = RsType.caption, color = c.textSecondary)
                Text("在「微信 ClawBot」里试试", style = RsType.headline, color = c.text)
                Column(Modifier.fillMaxWidth().background(c.fill, RoundedCornerShape(16.dp)).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    listOf("昨天和老王聊了什么？", "今日记忆", "把上周的记忆打包发给我").forEach {
                        Text(it, style = RsType.body, color = c.text)
                    }
                }
                Text("仅响应配对微信的请求。问问可检索转写原话，识别问题和生成回答会使用当前模型。", style = RsType.subhead, color = c.textSecondary)
                Text("「今日记忆」直接发送文件，不调用模型。多日导出需确认日期。回答和文件都会发到微信。", style = RsType.subhead, color = c.textSecondary)
                if (state.bound) {
                    ActionButton("解除绑定", ActionKind.Danger) { remove = true }
                } else {
                    Text("请保持涛声运行。若微信提示替换已有助手，请谨慎确认。", style = RsType.caption, color = c.textTertiary)
                    ActionButton("同意并获取二维码", ActionKind.Primary, enabled = enabled, onClick = service::pair)
                }
            }
        }
    }
}
