package app.resound.ui.official

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.resound.official.*
import app.resound.ui.verify.RsSheet
import app.resound.ui.verify.springClick
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** 一次运行的分段明细，点开才取 */
internal sealed interface PartsState {
    data object Loading : PartsState
    data object Failed : PartsState
    data class Ready(val parts: List<LedgerPart>) : PartsState
}

@Composable
internal fun LedgerSheet(service: OfficialService, onDismiss: () -> Unit) {
    val products = service.catalog.collectAsStateWithLifecycle().value?.products.orEmpty()
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf<List<LedgerRunRow>>(emptyList()) }
    var next by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    val opened = remember { mutableStateMapOf<String, PartsState>() }
    suspend fun load() {
        loading = true; failed = false
        try {
            val page = service.ledgerRuns(next, 30)
            // 翻页途中又扣了点的运行会移到最前，已经显示过的不重复列
            val shown = rows.mapTo(hashSetOf()) { it.id }
            rows = rows + page.rows.filter { it.id !in shown }
            next = page.next
        } catch (e: CancellationException) { throw e } catch (_: Exception) { failed = true }
        loading = false
    }
    suspend fun loadParts(id: String) {
        opened[id] = PartsState.Loading
        val state = try { PartsState.Ready(service.ledgerParts(id)) } catch (e: CancellationException) { throw e } catch (_: Exception) { PartsState.Failed }
        // 加载途中收起的不再弹开
        if (id in opened) opened[id] = state
    }
    LaunchedEffect(Unit) { load() }
    RsSheet("额度明细", "每次使用扣了多少，长录音可点开看各分段", onDismiss = onDismiss, fixedHeight = true) {
        LedgerRows(rows, products, opened) { row ->
            val id = row.runId ?: return@LedgerRows
            if (opened[id] == null || opened[id] == PartsState.Failed) scope.launch { loadParts(id) } else opened.remove(id)
        }
        val c = Rs.colors
        when {
            loading -> Text("加载中…", style = RsType.subhead, color = c.textTertiary, modifier = Modifier.align(Alignment.CenterHorizontally).padding(8.dp))
            failed -> Text("没加载出来，点这里重试", style = RsType.subhead, color = c.accent,
                modifier = Modifier.align(Alignment.CenterHorizontally).springClick { scope.launch { load() } }.padding(8.dp))
            rows.isEmpty() -> Text("还没有记录", style = RsType.subhead, color = c.textTertiary)
            next != null -> Text("加载更多", style = RsType.subhead, color = c.accent,
                modifier = Modifier.align(Alignment.CenterHorizontally).springClick { scope.launch { load() } }.padding(8.dp))
        }
    }
}

@Composable
internal fun LedgerRows(rows: List<LedgerRunRow>, products: List<Product>, opened: Map<String, PartsState>, onToggle: (LedgerRunRow) -> Unit) {
    val c = Rs.colors
    rows.forEach { row ->
        key(row.id) {
            val expandable = row.runId != null && row.parts > 1
            val state = row.runId?.let(opened::get)
            Column(Modifier.fillMaxWidth()) {
                Row((if (expandable) Modifier.springClick { onToggle(row) }.semantics { stateDescription = if (state == null) "已收起" else "已展开" } else Modifier)
                    .fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(listOfNotNull(row.title, row.trigger?.label).joinToString(" · "), style = RsType.body, color = c.text)
                        Text(listOfNotNull(clock(row.at), sourceText(row.charge),
                            if (expandable) if (state == null) "${row.parts} 项 ›" else "收起" else null).joinToString(" · "),
                            style = RsType.caption, color = c.textTertiary)
                        if (row.charge.unfinished > 0) Text(UNFINISHED, style = RsType.caption, color = c.textSecondary)
                    }
                    // 开通会员这一行本身不加点（每期到账另有一行），显示档位和期数
                    val tier = row.tier
                    if (row.charge.deltaMillicredits == 0L && tier != null) Text(products.firstOrNull { it.tier == tier && it.periods == row.periods }?.name ?: tier.wire,
                        style = RsType.body.copy(fontWeight = FontWeight.Medium), color = c.accent)
                    else Delta(row.charge.deltaMillicredits)
                }
                AnimatedVisibility(state != null) {
                    // 收起动画期间保留最后的内容
                    val last = remember { mutableStateOf(state) }
                    if (state != null) last.value = state
                    Column(Modifier.fillMaxWidth().padding(start = 16.dp, bottom = 6.dp)) {
                        when (val shown = last.value) {
                            is PartsState.Ready -> shown.parts.forEach { part ->
                                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                                        Text(part.title, style = RsType.subhead, color = c.textSecondary)
                                        // 只有混着扣的才需要在每段写明来源
                                        if (row.charge.sources.size > 1 || part.charge.unfinished > 0) Text(listOfNotNull(
                                            sourceText(part.charge).takeIf { row.charge.sources.size > 1 },
                                            UNFINISHED.takeIf { part.charge.unfinished > 0 }).joinToString(" · "), style = RsType.caption, color = c.textTertiary)
                                    }
                                    Text(signed(part.charge.deltaMillicredits), style = RsType.subhead, color = c.textSecondary)
                                }
                            }
                            PartsState.Failed -> Text("没加载出来，点上面一行重试", style = RsType.caption, color = c.textTertiary)
                            else -> Text("加载中…", style = RsType.caption, color = c.textTertiary)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Delta(milli: Long) {
    val c = Rs.colors
    Text(signed(milli), style = RsType.body.copy(fontWeight = FontWeight.Medium), color = if (milli > 0) c.good else c.text)
}

private const val UNFINISHED = "含未完成的请求，已产生用量"
private val RunTrigger.label get() = when (this) { RunTrigger.Auto -> "自动"; RunTrigger.Manual -> "手动"; RunTrigger.Redo -> "重做" }
private val CreditSource.label get() = when (this) { CreditSource.Trial -> "体验"; CreditSource.Subscription -> "会员"; CreditSource.Pack -> "加量包" }

/** 一种来源只写名字；混着扣时写清各扣多少 */
internal fun sourceText(charge: LedgerAmount): String? = when (charge.sources.size) {
    0 -> null
    1 -> charge.sources.keys.single().label
    else -> charge.sources.entries.joinToString(" ＋ ") { (source, amount) -> "${source.label} ${exactPoints(kotlin.math.abs(amount))}" }
}

/** 账本精度是千分之一点，原样显示，末尾的 0 不写。余额等概数用 [points]。 */
internal fun exactPoints(milli: Long): String = java.math.BigDecimal.valueOf(milli, 3).stripTrailingZeros().toPlainString()
internal fun signed(milli: Long) = (if (milli > 0) "+" else if (milli < 0) "−" else "") + exactPoints(kotlin.math.abs(milli))
