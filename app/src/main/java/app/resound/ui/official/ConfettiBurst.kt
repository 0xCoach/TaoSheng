package app.resound.ui.official

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import app.resound.ui.theme.Rs
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

private class Piece(val fromLeft: Boolean, val angle: Float, val speed: Float, val spin: Float, val size: Float, val color: Int, val round: Boolean, val sway: Float)

/**
 * 撒一次花：两侧底角往中间喷出，再慢慢落下，约两秒，只播一次。
 * 只画在自己的区域里，不另开窗口，不挡点击；系统关了动画时直接不显示。
 */
@Composable
internal fun ConfettiBurst(modifier: Modifier = Modifier) {
    if (!android.animation.ValueAnimator.areAnimatorsEnabled()) return
    val c = Rs.colors
    val colors = listOf(c.primary, c.good, Color(0xFFF5B83D), Color(0xFF8F7BD8), Color(0xFF5AA9E6))
    val haptic = LocalHapticFeedback.current
    val progress = remember { Animatable(0f) }
    val pieces = remember {
        val r = Random(System.nanoTime())
        List(64) {
            Piece(it % 2 == 0, 50f + r.nextFloat() * 35f, 0.75f + r.nextFloat() * 0.75f, (r.nextFloat() - 0.5f) * 1080f,
                5f + r.nextFloat() * 4f, it % colors.size, r.nextInt(4) == 0, r.nextFloat() * 2f * PI.toFloat())
        }
    }
    LaunchedEffect(Unit) {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        progress.animateTo(1f, tween(2200, easing = LinearEasing))
    }
    Canvas(modifier) {
        val t = progress.value * 2.2f
        if (progress.value >= 1f) return@Canvas
        val fade = ((1f - progress.value) / 0.3f).coerceIn(0f, 1f)
        pieces.forEach { p ->
            val rad = p.angle * PI.toFloat() / 180f
            // 出手快、空气阻力让它很快慢下来，之后匀速飘落
            val drag = (1f - kotlin.math.exp(-3f * t)) / 3f * 3.4f
            val dx = cos(rad) * p.speed * drag * size.width * 0.75f + sin(t * 5f + p.sway) * 6.dp.toPx()
            val x = if (p.fromLeft) dx else size.width - dx
            val y = size.height - sin(rad) * p.speed * drag * size.height * 0.85f + 0.22f * t * t * size.height
            val w = p.size.dp.toPx()
            val color = colors[p.color].copy(alpha = fade)
            if (p.round) drawCircle(color, w * 0.45f, Offset(x, y))
            else rotate(p.spin * t, Offset(x, y)) {
                // 竖向忽宽忽窄，像纸片在翻
                val h = w * 1.5f * (0.35f + 0.65f * kotlin.math.abs(cos(t * 6f + p.sway)))
                drawRoundRect(color, Offset(x - w / 2, y - h / 2), Size(w, h), CornerRadius(w * 0.2f))
            }
        }
    }
}
