package app.resound.ui.official

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.resound.AppGraph
import app.resound.digest.MemoryRepository
import app.resound.digest.OUT_OF_CREDITS
import app.resound.digest.OfficialLlmProvider
import app.resound.official.*
import app.resound.ui.ShellNav
import app.resound.ui.settings.SettingsPage
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.ActionButton
import app.resound.ui.verify.ActionKind
import app.resound.ui.verify.Pill
import app.resound.ui.verify.RsCard
import app.resound.ui.verify.RsSheet
import app.resound.ui.verify.springClick
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.time.LocalDate

/** 从别处进官方服务页：[openRedeem] 进去后直接打开兑换面板 */
object CreditsNav {
    internal val redeem = MutableStateFlow(false)
    internal val ledger = MutableStateFlow(false)
    fun open() = ShellNav.openSettings(SettingsPage.Credits)
    fun openRedeem() { redeem.value = true; open() }
    internal fun openLedger() { ledger.value = true; open() }
}

/** 整理正选着官方服务；用自己的模型时，点数的事不在首页打扰 */
@Composable
internal fun usingOfficial(): Boolean {
    if (!AppGraph.isLlmProvidersReady) return false
    val active by AppGraph.llmProviders.activeId.collectAsStateWithLifecycle()
    return active == OfficialLlmProvider.ID
}

/** 用户亲手点整理都走这里：停着时也真的去试一次。[date] 在某一天里点的，那天不再跳过 */
internal suspend fun digestByHand(memory: MemoryRepository, date: LocalDate? = null) {
    val alerts = AppGraph.creditAlerts
    val official = AppGraph.isLlmProvidersReady && AppGraph.llmProviders.activeId.value == OfficialLlmProvider.ID
    if (alerts == null || alerts.startByHand(official, date)) memory.runNow()
}

/** 首页该不该出“用完了”的卡片；null 表示不出 */
@Composable
internal fun usedUpNotice(): CreditStop? {
    val alerts = AppGraph.creditAlerts ?: return null
    val official = usingOfficial()
    val gate by alerts.gate.state.collectAsStateWithLifecycle()
    val closed by alerts.closed.collectAsStateWithLifecycle()
    // 报告算好后才知道体验点是用完的还是到期的
    val report by alerts.report.collectAsStateWithLifecycle()
    val wallet = AppGraph.official?.let { shownWallet(it) }
    return remember(gate, closed, report, wallet, official) {
        gate.digestStop?.takeIf { official && it.since != closed && !alerts.expiredUnused(wallet, it) }
    }
}

/** 首页的点数提醒：快用完一行、用完一张卡、到账后问一次要不要补 */
@Composable
fun CreditsNotice(topGap: Dp) {
    val alerts = AppGraph.creditAlerts ?: return
    OfficialFallbackNotice(topGap)
    val official = usingOfficial()
    val owner = LocalLifecycleOwner.current
    // 兑换面板就在同一个页面里，回来时不一定有“回到前台”，所以余额变了也看一次
    val total = AppGraph.official?.let { shownWallet(it) }?.totalMillicredits
    LaunchedEffect(alerts, official, total) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { if (alerts.refresh(official)) AppGraph.memory.runNow() }
    }
    val scope = rememberCoroutineScope()
    val question by alerts.backlog.question.collectAsStateWithLifecycle()
    question?.takeIf { official }?.let { q ->
        BacklogSheet(q) { all -> scope.launch { alerts.backlog.answer(all); AppGraph.memory.runNow() } }
    }
    val low by alerts.low.collectAsStateWithLifecycle()
    val stop = usedUpNotice()
    if (stop != null) {
        val report by alerts.report.collectAsStateWithLifecycle()
        val wallet = AppGraph.official?.let { shownWallet(it) }
        val trial = alerts.trialOnly(wallet)
        val digest by AppGraph.memory.state.collectAsStateWithLifecycle()
        // 备用也没成功时，整理确实停了，照实说
        val backup = AppGraph.isLlmFailoverReady && AppGraph.llmFailover.backupReady() && digest.lastError != OUT_OF_CREDITS
        Spacer(Modifier.height(topGap))
        UsedUpCard(trial, report.takeIf { trial }, backup,
            onContinue = { alerts.close(stop); CreditsNav.open() },
            onOwnModel = { alerts.close(stop); ShellNav.openSettings(SettingsPage.Model) },
            onClose = { alerts.close(stop) })
    } else {
        val shown = low?.takeIf { official }
        if (shown != null) {
            Spacer(Modifier.height(topGap))
            LowCreditsBanner(shown) { alerts.closeLow(); CreditsNav.open() }
        } else TrialAsrNotice(alerts, topGap)
    }
}

internal fun app.resound.digest.OfficialFallback.label(): String {
    val stamp = time.format(java.time.format.DateTimeFormatter.ofPattern("M月d日 HH:mm"))
    return "$stamp · ${featureName(group)}用过官方备用服务"
}

@Composable
private fun OfficialFallbackNotice(topGap: Dp) {
    if (!AppGraph.isLlmFailoverReady) return
    val failover = AppGraph.llmFailover
    val fallback by failover.lastOfficialFallback.collectAsStateWithLifecycle()
    val event = fallback?.takeUnless { it.dismissed } ?: return
    val c = Rs.colors
    Spacer(Modifier.height(topGap))
    RsCard(padding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)) {
        Text(event.label(), style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.text)
        Text("自选模型暂不可用时，官方备用服务会使用额度。本机转写不扣点。",
            style = RsType.caption, color = c.textSecondary, modifier = Modifier.padding(top = 4.dp))
        PairButtons("查看额度明细", "知道了", {
            failover.dismissFallback()
            CreditsNav.openLedger()
        }, failover::dismissFallback)
    }
}

/** 官方转写开着、手里却只有体验点：首页说一次实际用的是本机转写，关掉后不再出 */
@Composable
private fun TrialAsrNotice(alerts: CreditAlerts, topGap: Dp) {
    val service = AppGraph.official ?: return
    val on = AppGraph.officialSettings?.cloudAsrEnabled?.collectAsStateWithLifecycle()?.value == true
    val closed by alerts.asrNoticeClosed.collectAsStateWithLifecycle()
    if (!on || closed || !rememberTrialBlocked(service)) return
    val c = Rs.colors
    Spacer(Modifier.height(topGap))
    RsCard(padding = PaddingValues(horizontal = 18.dp, vertical = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("录音现在用的是本机转写", style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.text, modifier = Modifier.weight(1f))
            Text("✕", style = RsType.body, color = c.textTertiary, modifier = Modifier.springClick { alerts.closeAsrNotice() }.padding(start = 14.dp))
        }
        Text("你选了官方转写，但体验点暂不支持。充值正式点后自动改用官方转写。",
            style = RsType.caption.copy(lineHeight = RsType.subhead.lineHeight), color = c.textSecondary, modifier = Modifier.padding(top = 4.dp))
        PairButtons("去充值", "知道了", { alerts.closeAsrNotice(); CreditsNav.open() }, { alerts.closeAsrNotice() })
    }
}

@Composable
internal fun LowCreditsBanner(low: LowCredits, onClick: () -> Unit) {
    val c = Rs.colors
    Row(Modifier.fillMaxWidth().springClick(onClick).clip(CircleShape).background(c.accentSoft).padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(c.accent))
        Spacer(Modifier.width(10.dp))
        Text("体验点还剩 ${low.left} 点", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.text, maxLines = 1)
        Spacer(Modifier.width(8.dp))
        Text(low.days?.let { "大约还能用 $it 天" }.orEmpty(), style = RsType.subhead, color = c.textSecondary, maxLines = 1,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Text("看看套餐 ›", style = RsType.subhead, color = c.accent, maxLines = 1)
    }
}

/** 两个并排按钮：等宽铺满，文字居中，主按钮（first）在右边，和别处一致；字大屏窄放不下时改成上下两行，主按钮在上 */
@Composable
internal fun PairButtons(first: String, second: String, onFirst: () -> Unit, onSecond: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 14.dp)) {
        val text = with(LocalDensity.current) { RsType.subhead.fontSize.toDp() } * maxOf(first.length, second.length)
        if ((maxWidth - 10.dp) / 2 >= text + 34.dp) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Pill(second, filled = false, Modifier.weight(1f), onSecond)
            Pill(first, filled = true, Modifier.weight(1f), onFirst)
        } else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill(first, filled = true, Modifier.fillMaxWidth(), onFirst)
            Pill(second, filled = false, Modifier.fillMaxWidth(), onSecond)
        }
    }
}

/** [backup]：已经在用自己的备用模型接着整理，没有真的停下 */
@Composable
internal fun UsedUpCard(trial: Boolean, report: TrialReport?, backup: Boolean, onContinue: () -> Unit, onOwnModel: () -> Unit, onClose: () -> Unit) {
    val c = Rs.colors
    RsCard(padding = PaddingValues(horizontal = 18.dp, vertical = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (trial) "体验点用完了" else "点数用完了", style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.text, modifier = Modifier.weight(1f))
            Text("✕", style = RsType.body, color = c.textTertiary, modifier = Modifier.springClick(onClose).padding(start = 14.dp))
        }
        Text(buildString {
            report?.takeIf { it.worthShowing() }?.let { append("${it.span}记下了 ${hoursText(it.speechMinutes)}的话、${it.events} 件事，都会一直留着。") }
            append(if (backup) "接下来用你自己的模型继续整理。" else "新的录音和原话照常保存，自动整理先停在这里。")
        }, style = RsType.caption.copy(lineHeight = RsType.subhead.lineHeight), color = c.textSecondary, modifier = Modifier.padding(top = 4.dp))
        if (backup) PairButtons("看看套餐", "知道了", onContinue, onClose)
        else PairButtons("继续使用", "用自己的模型", onContinue, onOwnModel)
    }
}

internal fun hoursText(minutes: Int) = if (minutes < 60) "$minutes 分钟" else "${minutes / 60} 小时"

@Composable
internal fun BacklogSheet(q: BacklogQuestion, onAnswer: (Boolean) -> Unit) {
    val c = Rs.colors
    RsSheet("点数到账了，之前的要补上吗？",
        "有 ${q.days} 天的记录还没整理，约 ${hoursText(q.minutes)}说话。全部补上大约用 %,d 点，现在有 %,d 点。".format(q.cost, q.balance), onDismiss = null) {
        ActionButton("全部补上（约 %,d 点）".format(q.cost), ActionKind.Primary) { onAnswer(true) }
        ActionButton("从今天开始", ActionKind.Secondary) { onAnswer(false) }
        Text("没补的记录不会丢，之后可以到那一天里手动整理", style = RsType.caption, color = c.textTertiary, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth())
    }
}

/** 官方服务页最上面：体验期间记下了什么 */
@Composable
internal fun TrialReportCard(r: TrialReport) {
    val c = Rs.colors
    RsCard(padding = PaddingValues(horizontal = 18.dp, vertical = 16.dp)) {
        Text("${r.span}，涛声帮你记下了", style = RsType.headline, color = c.text)
        Row(Modifier.fillMaxWidth().padding(top = 14.dp).height(IntrinsicSize.Min)) {
            val items = buildList {
                add(if (r.speechMinutes < 60) Triple("${r.speechMinutes}", "分钟", "说过的话") else Triple("${r.speechMinutes / 60}", "小时", "说过的话"))
                add(Triple("%,d".format(r.events), "件", "发生的事"))
                if (r.todos > 0) add(Triple("%,d".format(r.todos), "个", "待办"))
            }
            items.forEachIndexed { i, (number, unit, label) ->
                if (i > 0) Box(Modifier.padding(end = 14.dp).width(0.5.dp).fillMaxHeight().background(c.separator))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(number, style = RsType.number, color = c.text, maxLines = 1)
                        Text(" $unit", style = RsType.caption, color = c.textSecondary, modifier = Modifier.padding(bottom = 4.dp))
                    }
                    Text(label, style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 2.dp))
                }
            }
        }
        Text("只在这台手机上统计。这些记录会一直留着。", style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 12.dp))
    }
}

/** 套餐下面的另一条路 */
@Composable
internal fun OwnModelRow(onClick: () -> Unit) {
    val c = Rs.colors
    Box(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 13.dp).height(0.5.dp).background(c.separator))
    Row(Modifier.fillMaxWidth().springClick(onClick), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("用自己的模型", style = RsType.body.copy(fontWeight = FontWeight.Medium), color = c.text)
            Text("不花涛声的点数，费用由模型服务商收取", style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 2.dp))
        }
        Text("去设置 ›", style = RsType.subhead, color = c.accent, modifier = Modifier.padding(start = 10.dp))
    }
}

/** 问问没答成是因为点数用完 */
internal fun outOfCredits(error: String?) = error?.startsWith(OUT_OF_CREDITS) == true

/** 现在再问一次能不能成：换成了自己的模型，或者点数补上了 */
@Composable
internal fun canAskAgain(): Boolean {
    val alerts = AppGraph.creditAlerts ?: return true
    val gate by alerts.gate.state.collectAsStateWithLifecycle()
    // 在别处买好、兑换好再回到问问，也马上认出来
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(alerts) { owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { alerts.gate.recheck(force = true) } }
    return !usingOfficial() || !gate.askStopped
}

/** 问问里点数用完时，在回答的位置说明。[onRetry] 只给最后一条；为空时不出按钮 */
@Composable
internal fun NoCreditsAnswer(ready: Boolean, onRetry: (() -> Unit)?, onContinue: () -> Unit, onRedeem: () -> Unit) {
    val c = Rs.colors
    if (ready && onRetry != null) Row(verticalAlignment = Alignment.CenterVertically) {
        Text("可以继续了", style = RsType.body, color = c.text, modifier = Modifier.weight(1f))
        Pill("重新提问", filled = true, onClick = onRetry)
    } else Column {
        Text("点数用完了，这个问题还没回答", style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.text)
        if (onRetry != null) {
            Text("问题已经留好，继续使用后点一下就能重新提问。", style = RsType.subhead, color = c.textSecondary, modifier = Modifier.padding(top = 4.dp))
            PairButtons("继续使用", "已有兑换码", onContinue, onRedeem)
            // 兜底：到账了却没认出来时，用户自己也能再问一次
            Text("已经到账？重新提问", style = RsType.caption, color = c.accent, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().springClick(onRetry).padding(top = 12.dp))
        }
    }
}
