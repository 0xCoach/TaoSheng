package app.resound.ui.official

import android.graphics.Bitmap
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
internal fun ClawBotCard(enabled: Boolean) {
    val service = (LocalContext.current.applicationContext as? ResoundApp)?.claw ?: return
    ClawEntry(enabled, service)
}

@Composable
internal fun ClawEntry(enabled: Boolean, service: ClawService) {
    val state by service.state.collectAsStateWithLifecycle()
    if (!enabled && !state.bound && state.phase == Phase.Idle) return
    var show by rememberSaveable { mutableStateOf(false) }
    val c = Rs.colors
    val label = when (state.phase) {
        Phase.Idle -> "去连接"
        Phase.Checking -> "正在检查"
        Phase.Scan -> "等待扫码"
        Phase.Code -> "等待配对"
        Phase.Online -> "已连接"
        Phase.Working -> "正在处理"
        Phase.Retry -> "重连中"
        Phase.Paused, Phase.Blocked -> "已暂停"
        Phase.Error -> "需要检查"
    }
    RsCard(Modifier.springClick { show = true }, PaddingValues(horizontal = 18.dp, vertical = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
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
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("微信连接", Modifier.weight(1f), style = RsType.headline, color = c.text)
                    Text(label, style = RsType.caption, color = if (state.phase == Phase.Error) c.critical else c.accent)
                }
                Text("在微信里问问，随时查阅和领取记忆文件", style = RsType.subhead, color = c.textSecondary,
                    modifier = Modifier.padding(top = 4.dp))
            }
            Text("›", style = RsType.headline, color = c.textTertiary, modifier = Modifier.padding(start = 10.dp))
        }
    }
    if (show) ClawSheet(state, service, enabled) {
        if (!state.bound) service.cancel()
        show = false
    }
}

@Composable
private fun ClawSheet(state: ClawState, service: ClawService, enabled: Boolean, dismiss: () -> Unit) {
    val c = Rs.colors
    var remove by remember(state.bound) { mutableStateOf(false) }
    val pairing = state.phase == Phase.Scan || state.phase == Phase.Code
    val title = when {
        remove -> "解除微信连接？"
        state.phase == Phase.Scan -> "用微信扫码"
        state.phase == Phase.Code -> "向 ClawBot 发送配对码"
        state.phase == Phase.Paused -> "微信连接已暂停"
        state.phase == Phase.Working -> "正在处理微信请求"
        state.phase == Phase.Online -> "微信已连接"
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
                    if (state.phase in setOf(Phase.Online, Phase.Working, Phase.Retry))
                        ActionButton("暂停连接", ActionKind.Secondary, onClick = service::pause)
                    else ActionButton("重新连接", ActionKind.Primary, enabled = enabled, onClick = service::resume)
                    ActionButton("解除绑定", ActionKind.Danger) { remove = true }
                } else {
                    Text("请保持涛声运行。若微信提示替换已有助手，请谨慎确认。", style = RsType.caption, color = c.textTertiary)
                    ActionButton("同意并获取二维码", ActionKind.Primary, enabled = enabled, onClick = service::pair)
                }
            }
        }
    }
}
