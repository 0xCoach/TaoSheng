package app.resound.ui.official

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.resound.AppGraph
import app.resound.official.*
import app.resound.ui.settings.GlyphIcon
import app.resound.ui.settings.SettingsGlyph
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.RsSheet
import app.resound.ui.verify.springClick
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private const val PAGE_DAYS = 14

/** 额度明细：每天每类一行，只回答“点数花在哪了”；点开看为什么扣。每次、每段的细节在管理后台。 */
@Composable
internal fun LedgerSheet(service: OfficialService, onDismiss: () -> Unit) {
    val c = Rs.colors
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val products = service.catalog.collectAsStateWithLifecycle().value?.products.orEmpty()
    val support = AppGraph.officialSupportId?.collectAsStateWithLifecycle()?.value
    val scope = rememberCoroutineScope()
    var days by remember { mutableStateOf<List<LedgerDay>>(emptyList()) }
    var next by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    suspend fun load() {
        loading = true; failed = false
        try {
            val page = service.ledger(next, PAGE_DAYS)
            days = days + page.days
            next = page.next
        } catch (e: CancellationException) { throw e } catch (_: Exception) { failed = true }
        loading = false
    }
    LaunchedEffect(Unit) { load() }
    RsSheet("额度明细", "点数每天用在了哪里，点一行看说明", onDismiss = onDismiss, fixedHeight = true) {
        LedgerDays(days, products) { day, usage ->
            clipboard.setText(AnnotatedString(ledgerFeedback(support, day.date, usage)))
            Toast.makeText(context, "已复制，可以直接发给客服", Toast.LENGTH_SHORT).show()
        }
        val link = Modifier.align(Alignment.CenterHorizontally)
        when {
            loading -> Text("加载中…", style = RsType.subhead, color = c.textTertiary, modifier = link.padding(8.dp))
            failed -> Text("没加载出来，点这里重试", style = RsType.subhead, color = c.accent,
                modifier = link.springClick { scope.launch { load() } }.padding(8.dp))
            days.isEmpty() -> Text("还没有记录", style = RsType.subhead, color = c.textTertiary, modifier = link.padding(top = 48.dp))
            next != null -> Text("更早的记录", style = RsType.subhead, color = c.accent,
                modifier = link.springClick { scope.launch { load() } }.padding(8.dp))
        }
    }
}

@Composable
internal fun LedgerDays(days: List<LedgerDay>, products: List<Product>, today: LocalDate = LocalDate.now(LEDGER_ZONE),
    onCopy: (LedgerDay, LedgerUsage) -> Unit) {
    val c = Rs.colors
    // 一次只展开一行，页面不会越点越长
    var opened by remember { mutableStateOf<String?>(null) }
    days.forEachIndexed { i, day ->
        key(day.date) {
            if (i > 0) Box(Modifier.fillMaxWidth().height(0.5.dp).background(c.textTertiary.copy(alpha = 0.2f)))
            Column(Modifier.fillMaxWidth().padding(top = if (i > 0) 14.dp else 0.dp, bottom = 12.dp)) {
                Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.Bottom) {
                    val (name, date) = dayLabel(LocalDate.parse(day.date), today)
                    Text(name, style = RsType.headline, color = c.text, modifier = Modifier.alignByBaseline())
                    date?.let { Text(it, style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(start = 8.dp).alignByBaseline()) }
                    Spacer(Modifier.weight(1f))
                    if (day.usage.isNotEmpty()) Text("共 ${shortPoints(day.usedMillicredits)} 点", style = RsType.caption, color = c.textTertiary,
                        modifier = Modifier.alignByBaseline())
                }
                day.usage.forEach { usage ->
                    val id = "${day.date}|${usage.category}|${usage.custom}|${usage.title}"
                    UsageRow(usage, day.usedMillicredits, opened == id, { opened = if (opened == id) null else id }) { onCopy(day, usage) }
                }
                day.credits.forEach { CreditRow(it, products) }
            }
        }
    }
}

private val ICON = 22.dp
private val GAP = 11.dp

@Composable
private fun UsageRow(usage: LedgerUsage, dayTotal: Long, open: Boolean, onToggle: () -> Unit, onCopy: () -> Unit) {
    val c = Rs.colors
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().springClick(onToggle).semantics { stateDescription = if (open) "已展开" else "已收起" }
            .padding(vertical = 9.dp), horizontalArrangement = Arrangement.spacedBy(GAP), verticalAlignment = Alignment.CenterVertically) {
            SmallIcon(usage.category.glyph, c.accent, c.accentSoft)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(usage.label(), style = RsType.body, color = c.text, modifier = Modifier.weight(1f).padding(end = 16.dp))
                    Text(shortPoints(-usage.charge.deltaMillicredits), style = RsType.body.copy(fontFeatureSettings = "tnum"), color = c.text)
                }
                ShareBar(-usage.charge.deltaMillicredits, dayTotal)
            }
        }
        AnimatedVisibility(open) {
            Column(Modifier.fillMaxWidth().padding(start = ICON + GAP, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Note(listOfNotNull(timesText(usage), "最近一次 ${time(usage.lastAt)}").joinToString(" · "))
                sourceText(usage.charge)?.let { Note("扣自$it") }
                unfinishedText(usage)?.let { Note("未完成 $it") }
                Text("复制反馈信息", style = RsType.caption, color = c.accent, modifier = Modifier.springClick(onCopy).padding(top = 3.dp, bottom = 4.dp, end = 12.dp))
            }
        }
    }
}

/** 小号图标：浅底加线条，只做点缀 */
@Composable
private fun SmallIcon(glyph: SettingsGlyph, tint: Color, background: Color) =
    Box(Modifier.size(ICON).clip(RoundedCornerShape(7.dp)).background(background), contentAlignment = Alignment.Center) { GlyphIcon(glyph, tint, 13.dp, 2.2f) }

/** 占当天的比例。只用一种颜色：长短说明多少，图标和名字说明是什么。 */
@Composable
private fun ShareBar(used: Long, total: Long) {
    val c = Rs.colors
    val share = if (total > 0) (used.toFloat() / total).coerceIn(0f, 1f) else 0f
    Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(c.track)) {
        Box(Modifier.fillMaxHeight().widthIn(min = 4.dp).fillMaxWidth(share).clip(CircleShape).background(c.accent))
    }
}

@Composable
private fun Note(text: String) = Text(text, style = RsType.caption, color = Rs.colors.textTertiary)

@Composable
private fun CreditRow(credit: LedgerCredit, products: List<Product>) {
    val c = Rs.colors
    val delta = credit.charge.deltaMillicredits
    val tier = credit.tier?.takeIf { delta == 0L }
    val tint = if (delta < 0) c.textTertiary else c.good
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(GAP), verticalAlignment = Alignment.CenterVertically) {
        SmallIcon(when { tier != null -> SettingsGlyph.Check; delta < 0 -> SettingsGlyph.Minus; else -> SettingsGlyph.Plus }, tint, tint.copy(alpha = 0.14f))
        Text(credit.title, style = RsType.body, color = c.text, modifier = Modifier.weight(1f).padding(end = 5.dp))
        // 开通会员这一行本身不加点（每期到账另有一行），显示档位和期数
        if (tier != null) Text(products.firstOrNull { it.tier == tier && it.periods == credit.periods }?.name ?: tier.wire, style = RsType.body, color = c.textSecondary)
        else Text((if (delta > 0) "+" else if (delta < 0) "−" else "") + shortPoints(kotlin.math.abs(delta)),
            style = RsType.body.copy(fontFeatureSettings = "tnum"), color = if (delta > 0) c.good else c.text)
    }
}

private val LedgerCategory.glyph get() = when (this) {
    LedgerCategory.Digest -> SettingsGlyph.Lines
    LedgerCategory.Transcribe -> SettingsGlyph.Wave
    LedgerCategory.Skill -> SettingsGlyph.Sparkle
    LedgerCategory.Topic -> SettingsGlyph.Book
    LedgerCategory.Import -> SettingsGlyph.Import
    LedgerCategory.Ask -> SettingsGlyph.Chat
    LedgerCategory.Review -> SettingsGlyph.Moon
    LedgerCategory.Other -> SettingsGlyph.Grid
}
private val RunTrigger.label get() = when (this) { RunTrigger.Auto -> "自动"; RunTrigger.Manual -> "手动"; RunTrigger.Redo -> "重做" }
private val CreditSource.label get() = when (this) { CreditSource.Trial -> "体验点"; CreditSource.Subscription -> "会员"; CreditSource.Pack -> "加量包" }

private fun LedgerUsage.label(name: String = title) = if (category == LedgerCategory.Skill && name != "技能") "技能 · $name" else name

/** 实时转写随录音一直在跑，数次数没有意义 */
internal fun timesText(usage: LedgerUsage): String? = usage.times.entries.joinToString("，") { (trigger, n) ->
    if (usage.category == LedgerCategory.Transcribe && trigger == RunTrigger.Auto) "录音时自动转写" else "${trigger.label} $n 次"
}.ifEmpty { null }

/** 一种来源只写名字；混着扣时写清各扣多少 */
internal fun sourceText(charge: LedgerAmount): String? = when (charge.sources.size) {
    0 -> null
    1 -> charge.sources.keys.single().label
    else -> charge.sources.entries.joinToString("，") { (source, amount) -> "${source.label} ${shortPoints(kotlin.math.abs(amount))}" }
}

private fun unfinishedText(usage: LedgerUsage) = usage.unfinishedAt?.takeIf { usage.charge.unfinished > 0 }
    ?.let { "${usage.charge.unfinished} 次，最近 ${time(it)}" }

/** 给客服定位用：只有编号、日期、类别和时间。自定义技能名不写进去。 */
internal fun ledgerFeedback(support: String?, date: String, usage: LedgerUsage) = listOfNotNull(
    support?.let { "涛声支持编号 $it" }, "日期 $date", "功能 ${usage.label(if (usage.custom) "自定义技能" else usage.title)}",
    "点数 ${shortPoints(-usage.charge.deltaMillicredits)}", "最近一次 ${time(usage.lastAt)}",
    unfinishedText(usage)?.let { "未完成 $it" }).joinToString("\n")

/** 服务端按北京时间分天，“今天”也按它算 */
private val LEDGER_ZONE = ZoneId.of("Asia/Shanghai")
private fun time(at: Long) = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm"))
internal fun dayLabel(day: LocalDate, today: LocalDate): Pair<String, String?> {
    val date = (if (day.year == today.year) "" else "${day.year} 年 ") + "${day.monthValue} 月 ${day.dayOfMonth} 日"
    return when (day) { today -> "今天" to date; today.minusDays(1) -> "昨天" to date
        else -> date to "周" + "一二三四五六日"[day.dayOfWeek.value - 1] }
}

/** 给用户看的点数一律一位小数，上下对齐；扣了但不到 0.1 的如实说，不写成 0 */
internal fun shortPoints(milli: Long) = if (milli in 1..99) "不到 0.1" else java.math.BigDecimal.valueOf(milli, 3).setScale(1, java.math.RoundingMode.HALF_UP).toPlainString()
