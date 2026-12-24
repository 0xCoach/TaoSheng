package app.resound.ui.verify

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.resound.devices.android.BindStep
import app.resound.devices.driver.BindingGuide
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType

/** 卡 373：要在设备上按键确认的设备，一步一步带着连。提示写在手机上，不要求用户看设备屏幕。 */
@Composable
internal fun DeviceBindSheet(name: String, guide: BindingGuide, step: BindStep, onRetry: () -> Unit, onDismiss: () -> Unit) {
    RsSheet("连接 $name", null, onDismiss = onDismiss) { DeviceBindBody(guide, step, onRetry, onDismiss) }
}

@Composable
internal fun DeviceBindBody(guide: BindingGuide, step: BindStep, onRetry: () -> Unit, onDismiss: () -> Unit) {
    val c = Rs.colors
    Column(Modifier.fillMaxWidth().animateContentSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(Modifier.padding(top = 8.dp).size(96.dp), contentAlignment = Alignment.Center) { Mark(step) }
        Text(when (step) {
            BindStep.Connecting -> "正在连接"
            is BindStep.Press -> guide.press.zh
            BindStep.Release -> "它还绑着别的 App"
            BindStep.Done -> "连好了"
            is BindStep.Failed -> "没连成"
        }, style = RsType.title, color = c.text, textAlign = TextAlign.Center)
        val note = when (step) {
            BindStep.Connecting -> "让设备靠近手机"
            is BindStep.Press -> guide.pressNote?.zh
            BindStep.Release -> null
            BindStep.Done -> "正在同步第一次录音，关掉这里也会继续。以后打开涛声，它在附近就会自动同步。"
            is BindStep.Failed -> step.message
        }
        note?.let { Text(it, style = RsType.subhead, color = if (step is BindStep.Failed) c.warning else c.textSecondary, textAlign = TextAlign.Center) }
        if (step == BindStep.Release) {
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(c.fill).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                guide.release.forEachIndexed { i, line ->
                    Row {
                        Box(Modifier.size(22.dp).clip(CircleShape).background(c.accentSoft), contentAlignment = Alignment.Center) {
                            Text("${i + 1}", style = RsType.caption.copy(fontWeight = FontWeight.SemiBold), color = c.accent)
                        }
                        Spacer(Modifier.width(10.dp))
                        Text(line.zh, style = RsType.body, color = c.text, modifier = Modifier.weight(1f))
                    }
                }
            }
            Text("做完会自动继续，不用回来点", style = RsType.subhead, color = c.textSecondary)
        }
        if (step != BindStep.Done && guide.notes.isNotEmpty()) Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            guide.notes.forEach { Text("· ${it.zh}", style = RsType.caption, color = c.textTertiary) }
        }
        when (step) {
            BindStep.Done -> ActionButton("知道了", ActionKind.Primary) { onDismiss() }
            is BindStep.Failed -> ActionButton("再试一次", ActionKind.Primary) { onRetry() }
            else -> ActionButton("取消", ActionKind.Secondary) { onDismiss() }
        }
    }
}

@Composable
private fun Mark(step: BindStep) {
    val c = Rs.colors
    when (step) {
        is BindStep.Press -> {
            var now by remember { mutableStateOf(System.currentTimeMillis()) }
            val total = remember(step) { (step.until - System.currentTimeMillis()).coerceAtLeast(1_000) }
            LaunchedEffect(step) { while (now < step.until) { kotlinx.coroutines.delay(250); now = System.currentTimeMillis() } }
            val left = (step.until - now).coerceAtLeast(0)
            CircularProgressIndicator(progress = { (left.toFloat() / total).coerceIn(0f, 1f) }, color = c.accent, trackColor = c.accentSoft,
                strokeWidth = 5.dp, modifier = Modifier.fillMaxSize())
            Text("${(left + 999) / 1000}", style = RsType.title.copy(fontWeight = FontWeight.SemiBold), color = c.accent)
        }
        BindStep.Done, is BindStep.Failed -> {
            val tint = if (step == BindStep.Done) c.good else c.warning
            Box(Modifier.size(72.dp).clip(CircleShape).background(tint.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                Text(if (step == BindStep.Done) "✓" else "!", style = RsType.title.copy(fontWeight = FontWeight.SemiBold), color = tint)
            }
        }
        else -> CircularProgressIndicator(color = c.accent, trackColor = c.accentSoft, strokeWidth = 5.dp, modifier = Modifier.size(56.dp))
    }
}
