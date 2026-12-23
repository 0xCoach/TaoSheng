package app.resound.ui.link

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.resound.link.AgentLinkState
import app.resound.link.LinkSync
import app.resound.link.WeekStage
import app.resound.link.WeekSync
import app.resound.ui.theme.CapFontScale
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.theme.fade
import app.resound.ui.verify.RsCard
import app.resound.ui.verify.springClick
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.sin

/** 倒计时用的当前时间：只在页面可见、且 [ticking] 时每隔几秒走一次 */
@Composable
internal fun rememberNow(ticking: Boolean, vararg deadlines: Long?, everyMs: Long = 5_000): Long {
    val owner = LocalLifecycleOwner.current
    // 截止时间一变就重新取当前时间：用几秒前的时间算，刚续到 30 分钟会显示成 31
    val clock = remember(*deadlines) { mutableLongStateOf(System.currentTimeMillis()) }
    var now by clock
    LaunchedEffect(owner, ticking, clock) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            now = System.currentTimeMillis()
            while (ticking) { delay(everyMs); now = System.currentTimeMillis() }
        }
    }
    return now
}

/** 官方服务页里的入口卡片：余额下面、充值上面 */
@Composable
internal fun AgentLinkCard(state: AgentLinkState, now: Long = rememberNow(state.opening != null || state.pending != null, state.opening?.until, state.pending?.expiresAt), onOpen: () -> Unit) {
    val c = Rs.colors
    RsCard(Modifier.springClick(onOpen), PaddingValues(horizontal = 18.dp, vertical = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            LinkGlyph(live = state.opening != null)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(AgentLinkText.TITLE, style = RsType.headline, color = c.text, maxLines = 1)
                    Spacer(Modifier.width(8.dp))
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                        AnimatedContent(AgentLinkText.status(state, now), transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "linkStatus") { it?.let { s -> StatusChip(s) } }
                    }
                }
                Text(AgentLinkText.PITCH, style = RsType.subhead, color = c.textSecondary, modifier = Modifier.padding(top = 4.dp))
            }
            Text("›", style = RsType.headline.copy(fontWeight = FontWeight.Normal), color = c.textTertiary, modifier = Modifier.padding(start = 10.dp))
        }
    }
}

@Composable
internal fun StatusChip(s: AgentLinkText.Status) {
    val c = Rs.colors
    if (s.tone == AgentLinkText.Tone.Quiet) {
        Text(s.text, style = RsType.caption, color = c.textTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        return
    }
    val tint = if (s.tone == AgentLinkText.Tone.Alert) c.warning else c.accent
    Text(s.text, style = RsType.caption.copy(fontWeight = FontWeight.SemiBold), color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.clip(CircleShape).background(tint.copy(alpha = 0.12f)).padding(horizontal = 9.dp, vertical = 3.dp))
}

/** 入口图标：两个相连的点，开放时连线点亮 */
@Composable
private fun LinkGlyph(live: Boolean) {
    val c = Rs.colors
    val line by animateColorAsState(if (live) c.accent else c.accent.copy(alpha = 0.35f), label = "glyphLine")
    Canvas(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(c.accentSoft)) {
        val a = Offset(size.width * 0.32f, size.height * 0.64f)
        val b = Offset(size.width * 0.68f, size.height * 0.36f)
        drawLine(line, a, b, 2.2.dp.toPx(), StrokeCap.Round)
        drawCircle(c.accent, 4.6.dp.toPx(), a)
        drawCircle(c.card, 4.6.dp.toPx(), b)
        drawCircle(c.accent, 4.6.dp.toPx(), b, style = Stroke(2.2.dp.toPx()))
    }
}

/** 顶部示意图的三种状态：静止、等待对方连接、正在传 */
internal enum class FlowMode { Still, Waiting, Live }

/**
 * 手机把记忆送到智能体：左边是涛声的声波，中间是一道加密的线，右边是智能体。
 * 只有在等待或传输时才动，静止时不刷新画面。
 */
@Composable
internal fun LinkFlow(mode: FlowMode, modifier: Modifier = Modifier) {
    val c = Rs.colors
    val glow by animateFloatAsState(if (mode == FlowMode.Live) 1f else 0f, tween(500), label = "flowGlow")
    val moving = mode != FlowMode.Still
    val phase = if (moving) rememberInfiniteTransition(label = "flow").animateFloat(0f, 1f,
        infiniteRepeatable(tween(if (mode == FlowMode.Live) 1_800 else 3_200, easing = LinearEasing)), label = "flowPhase") else remember { mutableFloatStateOf(0.35f) }
    val accent = c.accent; val soft = c.accentSoft; val card = c.card; val rest = c.textTertiary
    Canvas(modifier.fillMaxWidth().height(88.dp).clearAndSetSemantics {}) {
        val t = phase.value
        val node = 60.dp.toPx(); val r = 19.dp.toPx(); val mid = size.height / 2
        val gap = minOf(size.width * 0.12f, 52.dp.toPx())
        val left = Offset(gap, mid - node / 2); val right = Offset(size.width - gap - node, mid - node / 2)
        val from = left.x + node + 12.dp.toPx(); val to = right.x - 12.dp.toPx()
        // 连线：一串小点，经过中间的锁后变实，表示加密后才发出去
        val dots = 13
        for (i in 0 until dots) {
            val p = i / (dots - 1f)
            val x = from + (to - from) * p
            if (kotlin.math.abs(x - size.width / 2) < 21.dp.toPx()) continue
            val wave = if (moving) (1f - ((t - p + 1f) % 1f) * 2.6f).coerceIn(0f, 1f) else 0f
            drawCircle(accent.copy(alpha = 0.22f + 0.78f * wave), (1.9f + 1.5f * wave).dp.toPx(), Offset(x, mid))
        }
        // 涛声
        drawRoundRect(accent, left, Size(node, node), CornerRadius(r, r))
        val bars = 5; val bw = 3.6.dp.toPx(); val step = 7.6.dp.toPx()
        for (i in 0 until bars) {
            val base = floatArrayOf(0.30f, 0.62f, 1f, 0.70f, 0.38f)[i]
            val k = if (moving) base * (0.72f + 0.28f * sin(2 * PI * (t * 2 + i * 0.19)).toFloat()) else base
            val h = 27.dp.toPx() * k
            drawRoundRect(c.onAccent, Offset(left.x + node / 2 + (i - 2) * step - bw / 2, mid - h / 2), Size(bw, h), CornerRadius(bw / 2, bw / 2))
        }
        // 智能体：没连上是虚的，连上后点亮
        if (glow > 0f) drawRoundRect(accent.copy(alpha = 0.14f * glow), Offset(right.x - 6.dp.toPx(), right.y - 6.dp.toPx()),
            Size(node + 12.dp.toPx(), node + 12.dp.toPx()), CornerRadius(r + 6.dp.toPx(), r + 6.dp.toPx()))
        drawRoundRect(soft, right, Size(node, node), CornerRadius(r, r))
        spark(Offset(right.x + node * 0.46f, mid + node * 0.04f), node * 0.25f, accent)
        spark(Offset(right.x + node * 0.72f, mid - node * 0.22f), node * 0.10f, accent)
        lock(Offset(size.width / 2, mid), accent, card, rest)
    }
}

private fun DrawScope.spark(at: Offset, r: Float, color: Color) {
    val k = r * 0.16f
    drawPath(Path().apply {
        moveTo(at.x, at.y - r)
        quadraticTo(at.x + k, at.y - k, at.x + r, at.y)
        quadraticTo(at.x + k, at.y + k, at.x, at.y + r)
        quadraticTo(at.x - k, at.y + k, at.x - r, at.y)
        quadraticTo(at.x - k, at.y - k, at.x, at.y - r)
        close()
    }, color)
}

private fun DrawScope.lock(at: Offset, color: Color, bg: Color, edge: Color) {
    val r = 15.dp.toPx()
    drawCircle(bg, r, at)
    drawCircle(edge.fade(0.35f), r, at, style = Stroke(1.dp.toPx()))
    val w = 11.dp.toPx(); val h = 8.4.dp.toPx(); val top = at.y - 1.4.dp.toPx()
    drawRoundRect(color, Offset(at.x - w / 2, top), Size(w, h), CornerRadius(2.4.dp.toPx(), 2.4.dp.toPx()))
    val aw = 6.4.dp.toPx()
    drawArc(color, 180f, 180f, false, Offset(at.x - aw / 2, top - aw / 2 - 1.dp.toPx()), Size(aw, aw + 2.dp.toPx()), style = Stroke(1.7.dp.toPx(), cap = StrokeCap.Round))
}

/** 剩余时间环：走完一圈是一次开放的时长 */
@Composable
internal fun TimeRing(minutes: Int, fraction: Float, size: Dp = 62.dp) {
    val c = Rs.colors
    val sweep by animateFloatAsState(fraction.coerceIn(0f, 1f), spring(stiffness = Spring.StiffnessLow), label = "ring")
    Box(Modifier.size(size).semantics { contentDescription = "还剩 $minutes 分钟" }.drawBehind {
        val w = 5.dp.toPx(); val inset = w / 2
        val box = Size(this.size.width - w, this.size.height - w)
        drawArc(c.accent.copy(alpha = 0.16f), 0f, 360f, false, Offset(inset, inset), box, style = Stroke(w))
        drawArc(c.accent, -90f, 360f * sweep, false, Offset(inset, inset), box, style = Stroke(w, cap = StrokeCap.Round))
    }, contentAlignment = Alignment.Center) {
        CapFontScale(1.15f) {
            Column(Modifier.clearAndSetSemantics {}, horizontalAlignment = Alignment.CenterHorizontally) {
                Text("$minutes", style = RsType.headline.copy(fontSize = 18.sp, lineHeight = 20.sp), color = c.text)
                Text("分钟", style = RsType.caption.copy(fontSize = 9.sp, lineHeight = 11.sp), color = c.textTertiary)
            }
        }
    }
}

/** 同步进度：按年分段，一行一个月，一格一个自然周，传完一格亮一格 */
@Composable
internal fun WeekGrid(sync: LinkSync, name: String, opened: Boolean, range: String, onRange: () -> Unit) {
    val c = Rs.colors
    val done = sync.weeks.count { it.stage == WeekStage.Done }
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AnimatedContent(AgentLinkText.syncTitle(sync), transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(120)) },
                modifier = Modifier.weight(1f), label = "syncTitle") {
                Text(it, style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.text)
            }
            if (sync.weeks.isNotEmpty()) Text("$done / ${sync.weeks.size} 周", style = RsType.caption, color = c.textTertiary)
        }
        // 看着进度时最容易想到“怎么只有这些”，在这里就能改范围
        Row(Modifier.springClick(onRange).heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("同步$range", style = RsType.caption, color = c.textSecondary)
            Text("调整范围 ›", style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = c.accent, modifier = Modifier.padding(start = 8.dp))
        }
        if (sync.weeks.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.clearAndSetSemantics {}) {
                shownWeeks(sync.weeks).groupBy { it.year }.forEach { (year, weeks) ->
                    Text("${year}年", style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = c.textTertiary)
                    weeks.groupBy { it.month }.forEach { (month, row) -> MonthRow(month, row) }
                }
            }
        }
        val hidden = remember(sync.weeks) { sync.weeks.size - shownWeeks(sync.weeks).size }
        if (hidden > 0) Text("另有 $hidden 周没有列出", style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 8.dp))
        // 手机只能把门打开，要智能体来取才会接着传，这一步得告诉用户
        if (sync.paused) Text(if (opened) "现在对 $name 说“继续同步”，会从这里接着传。" else "已暂停，不会再往外传。", style = RsType.caption, color = if (opened) c.accent else c.textSecondary, modifier = Modifier.padding(top = 10.dp))
        else if (sync.usable) Text("最近两周已经同步，现在就可以去提问了。", style = RsType.caption, color = c.accent, modifier = Modifier.padding(top = 10.dp))
        else Text("先传最近的，两周传完就能提问。请让手机保持联网。", style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 10.dp))
    }
}

/** 范围很大时只列正在传的这几个月，不让进度占满整页 */
internal fun shownWeeks(weeks: List<WeekSync>): List<WeekSync> {
    val months = weeks.groupBy { it.year to it.month }.values.toList()
    if (months.size <= SHOWN_MONTHS) return weeks
    val at = months.indexOfFirst { month -> month.any { it.stage != WeekStage.Done } }.takeIf { it >= 0 } ?: months.lastIndex
    val first = (at - 1).coerceIn(0, months.size - SHOWN_MONTHS)
    return months.subList(first, first + SHOWN_MONTHS).flatten()
}
private const val SHOWN_MONTHS = 5

@Composable
private fun MonthRow(month: Int, weeks: List<WeekSync>) {
    val c = Rs.colors
    CapFontScale(1.15f) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${month}月", style = RsType.caption, color = c.textSecondary, maxLines = 1, modifier = Modifier.width(36.dp))
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                for (i in 1..5) {
                    val w = weeks.firstOrNull { it.index == i }
                    if (w == null) Spacer(Modifier.weight(1f).height(38.dp)) else WeekCell(w, Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun WeekCell(w: WeekSync, modifier: Modifier) {
    val c = Rs.colors
    val fill by animateFloatAsState(when (w.stage) { WeekStage.Done -> 1f; WeekStage.Sending -> w.progress.coerceIn(0.06f, 1f); WeekStage.Waiting -> 0f },
        spring(stiffness = Spring.StiffnessLow), label = "weekFill")
    val fg by animateColorAsState(when (w.stage) { WeekStage.Done -> c.onAccent; WeekStage.Sending -> c.text; WeekStage.Waiting -> c.textTertiary }, label = "weekText")
    Box(modifier.height(38.dp).clip(RoundedCornerShape(8.dp)).background(c.fill).drawBehind {
        if (fill > 0f) drawRect(c.accent.copy(alpha = if (w.stage == WeekStage.Done) 1f else 0.45f), size = Size(size.width * fill, size.height))
    }, contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("第${w.index}周", style = RsType.caption.copy(fontSize = 10.sp, lineHeight = 13.sp, fontWeight = FontWeight.Medium), color = fg, maxLines = 1, softWrap = false)
            Text(AgentLinkText.days(w), style = RsType.caption.copy(fontSize = 9.sp, lineHeight = 12.sp),
                color = fg.copy(alpha = 0.85f), maxLines = 1, softWrap = false)
        }
    }
}

/** 智能体的头像：名字首字，颜色由名字决定，同一个智能体一直是同一种颜色 */
@Composable
internal fun AgentAvatar(name: String, size: Dp = 40.dp) {
    val c = Rs.colors
    val hues = AVATARS
    val tint = hues[Math.floorMod(name.hashCode(), hues.size)]
    Box(Modifier.size(size).clip(CircleShape).background(tint.copy(alpha = if (c.isDark) 0.26f else 0.14f)), contentAlignment = Alignment.Center) {
        CapFontScale(1f) {
            Text(name.trim().take(1).uppercase().ifEmpty { "A" }, style = RsType.headline, color = if (c.isDark) c.text else tint)
        }
    }
}

private val AVATARS = listOf(Color(0xFFB4562A), Color(0xFF2F6FB0), Color(0xFF3C8157), Color(0xFF7A57B8), Color(0xFFA6487A), Color(0xFF8A6A1F))
