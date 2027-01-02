package app.resound.ui.official

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import app.resound.official.Catalog
import app.resound.official.DailyUsage
import app.resound.official.Notice
import app.resound.official.OfficialError
import app.resound.official.OfficialException
import app.resound.official.OfficialFeature
import app.resound.official.OfficialService
import app.resound.official.OfficialSettings
import app.resound.official.OrderState
import app.resound.official.PaymentKind
import app.resound.official.PaymentLauncher
import app.resound.official.PaymentOutcome
import app.resound.official.Processors
import app.resound.official.Product
import app.resound.official.RecoveryCodeFile
import app.resound.official.RecoveryCodeFormat
import app.resound.official.TrialReport
import app.resound.official.UsageEstimate
import app.resound.official.suitablePlan
import app.resound.official.worthShowing
import app.resound.official.Wallet
import app.resound.official.StorePurchase
import app.resound.official.Storefront
import app.resound.official.Membership
import app.resound.official.MemberReminder
import app.resound.official.MemberTier
import app.resound.official.ProductKind
import app.resound.official.noticeHistory
import app.resound.ui.link.AgentLinkCard
import app.resound.ui.link.withWallet
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.ActionButton
import app.resound.ui.verify.ActionKind
import app.resound.ui.verify.RsCard
import app.resound.ui.verify.RsSheet
import app.resound.ui.verify.RsToggle
import app.resound.ui.verify.SheetInput
import app.resound.ui.verify.springClick
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * 官方服务页（卡 U1–U4）。方案：docs/方案/官方额度方案.md。
 * 余额以服务端为准；所有价格、点数、换算说明都来自服务端目录，这里不写死。
 * 支付方式 = 渠道包允许的 ∩ 服务端开放的 ∩ 本机装配了拉起器的。
 */

/** 界面上显示的钱包：这次还没拿到时用上次存下的；身份有问题或已被移除时不显示旧余额 */
@Composable
internal fun shownWallet(service: OfficialService): Wallet? {
    val fresh by service.wallet.collectAsStateWithLifecycle()
    val issue by service.identityIssue.collectAsStateWithLifecycle()
    val removed by service.removed.collectAsStateWithLifecycle()
    val last = remember(service, fresh == null, issue, removed) { if (fresh == null && issue == null && !removed) service.lastWallet else null }
    return fresh ?: last
}

private class PageMemo(val owner: String?, val usage: List<DailyUsage>, val estimate: UsageEstimate?) {
    companion object {
        private var last: PageMemo? = null
        fun of(owner: String?) = last?.takeIf { owner != null && it.owner == owner } ?: PageMemo(owner, emptyList(), null)
        fun save(owner: String?, usage: List<DailyUsage>, estimate: UsageEstimate?) { if (owner != null) last = PageMemo(owner, usage, estimate) }
    }
}

@Composable
fun CreditsPage(
    service: OfficialService,
    settings: OfficialSettings,
    launchers: Map<PaymentKind, PaymentLauncher>,
    channelPayments: Set<PaymentKind>,
    bottom: Dp,
    onOpenTranscript: () -> Unit,
) {
    val c = Rs.colors
    val scope = rememberCoroutineScope()
    // fresh 是这次从服务端拿到的；wallet 还没拿到时先用上次的，只管显示
    val fresh by service.wallet.collectAsStateWithLifecycle()
    val wallet = shownWallet(service)
    val freshCatalog by service.catalog.collectAsStateWithLifecycle()
    val catalog = freshCatalog ?: remember(service) { service.lastCatalog }
    val available by service.available.collectAsStateWithLifecycle()
    val identityIssue by service.identityIssue.collectAsStateWithLifecycle()
    val saved by service.savedRecovery.collectAsStateWithLifecycle()
    val consented by settings.consentedProcessorsRevision.collectAsStateWithLifecycle()
    var error by remember { mutableStateOf<String?>(null) }
    // 离开再进来先显示刚才的用量，不让下面的卡片每次都重新冒出来
    val memo = remember { PageMemo.of(wallet?.supportId) }
    var usage by remember { mutableStateOf(memo.usage) }
    var estimate by remember { mutableStateOf(memo.estimate) }
    LaunchedEffect(usage, estimate, wallet?.supportId) { PageMemo.save(wallet?.supportId, usage, estimate) }
    var processors by remember { mutableStateOf<Processors?>(null) }
    var sheet by remember { mutableStateOf<Sheet?>(null) }
    // 钱包信息带 miniProgramStore 时才显示涛声工具箱（小程序）入口
    val toolbox = wallet?.miniProgramStore == true
    // 点数用完时：报告和套餐放最前面，标出适合的一档，并给出“用自己的模型”
    val alerts = app.resound.AppGraph.creditAlerts
    val gate = alerts?.gate?.state?.collectAsStateWithLifecycle()?.value
    val report = alerts?.report?.collectAsStateWithLifecycle()?.value
    val removed by service.removed.collectAsStateWithLifecycle()
    val binding by rememberToolboxBinding(service, if (toolbox) wallet?.supportId to (sheet is Sheet.Toolbox) else null)
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        if (toolbox) scope.launch { runCatching { service.resumeBinding() } }
    }

    // 查过一轮才知道服务可不可用；没查完就说“不可用”是误报
    var checked by remember { mutableStateOf(false) }
    suspend fun reload() = coroutineScope {
        // 几项互不依赖，一起取：线路慢时排队取要等好几个来回
        val catalogError = async { try { service.refreshCatalog(); null } catch (e: OfficialException) { describe(e) } }
        val registered = withContext(Dispatchers.IO) { service.registered }
        if (registered) {
            // 今日用量暂不可用时，保留已有数据和流水入口。
            launch { try { usage = service.dailyUsage(7) } catch (_: OfficialException) { } }
            launch { estimate = service.usageEstimate() ?: estimate }
        }
        error = try {
            if (registered) service.refreshWallet()
            catalogError.await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            catalogError.await()
            // 已被移除时上面的卡片已经说清楚了，不再重复报错
            if ((e as? OfficialException)?.error == OfficialError.DeviceRemoved) null else describe(e)
        }
        checked = true
    }
    LaunchedEffect(service) { reload() }
    // 体验点预查：还没领过时才查（查询会注册设备，打开这页说明用户对官方服务有兴趣）
    var trialOffer by remember { mutableStateOf<Int?>(null) }
    var claiming by remember { mutableStateOf(false) }
    LaunchedEffect(service, wallet?.trialClaimed, wallet?.paidMillicredits) {
        val w = wallet
        // 余额不能代表领取状态，以服务端记录为准
        trialOffer = if (w != null && (w.trialClaimed || w.paidMillicredits > 0)) null
            else service.trialStatus()?.takeIf { it.available }?.credits
    }
    // 有充值点数却还没恢复码（例如在新手引导里兑换的）：进页面时提醒一次存好，否则换机会丢额度
    var recoveryPrompted by remember { mutableStateOf(false) }
    LaunchedEffect(fresh?.paidMillicredits, fresh?.membership != null, fresh?.hasRecoveryCode) {
        val w = fresh ?: return@LaunchedEffect
        if (!recoveryPrompted && (w.paidMillicredits > 0 || w.membership != null) && !w.hasRecoveryCode && sheet == null) {
            recoveryPrompted = true
            sheet = Sheet.SaveRecovery(null)
        }
    }

    // 从问问的“已有兑换码”进来：直接打开兑换面板
    val wantsRedeem by CreditsNav.redeem.collectAsStateWithLifecycle()
    // 处理方名单变了（或从没同意过）：先征求同意，再允许充值和使用
    val needsConsent = fresh?.processorsRevision?.let { it != consented } ?: (consented == null)
    fun requireConsent(then: Sheet) {
        if (!needsConsent) { sheet = then; return }
        scope.launch {
            runCatching { service.processors() }.onSuccess { processors = it; sheet = Sheet.Consent(then) }.onFailure { error = describe(it) }
        }
    }

    LaunchedEffect(wantsRedeem) { if (wantsRedeem) { CreditsNav.redeem.value = false; if (PaymentKind.Redeem in channelPayments) requireConsent(Sheet.Redeem) } }
    val wantsLedger by CreditsNav.ledger.collectAsStateWithLifecycle()
    LaunchedEffect(wantsLedger, sheet) {
        if (wantsLedger && sheet == null) {
            CreditsNav.ledger.value = false
            sheet = Sheet.Ledger
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
        .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottom + 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        val issue = identityIssue
        if (issue != null) IdentityCard(issue, hasCode = saved.current != null || saved.found != null, onRetry = { scope.launch { runCatching { service.refreshWallet() }; reload() } },
            onRestore = { sheet = Sheet.Restore }, onStartNew = { sheet = Sheet.StartNew })
        else if (saved.found != null) FoundRecoveryCard(onRestore = { sheet = Sheet.Restore }) {
            scope.launch { runCatching { service.dismissFoundRecovery() }.onFailure { error = describe(it) } }
        }
        if (removed) RemovedCard(onRebind = { sheet = Sheet.Toolbox(buy = false) }, onStartNew = { sheet = Sheet.StartNew })
        if (issue == null && checked && !available) Banner("官方服务暂时不可用。转写会用本机完成，整理稍后自动补做，录音不受影响。")
        val unbound = binding?.takeIf { toolbox && !removed && issue == null && it.maskedOpenid == null }
        val usedUp = gate?.digestStop != null && issue == null && !removed && trialOffer == null
        val trialReport = report?.takeIf { usedUp && alerts?.trialOnly(wallet) == true }
        trialReport?.takeIf { it.worthShowing() }?.let { TrialReportCard(it) }
        // 用完时余额写在套餐那张卡里；还要绑定工具箱的，绑定入口仍在余额卡里
        if (!usedUp || unbound != null) BalanceHero(wallet, catalog, estimate, trialOffer, claiming,
            bindRow = unbound?.let { { BindRow(it.giftCredits?.takeIf { n -> n > 0 }) { requireConsent(Sheet.Toolbox(buy = false)) } } }) {
            claiming = true
            scope.launch {
                try { service.claimTrialIfEligible(); trialOffer = null; reload() }
                catch (e: OfficialException) { error = describe(e) }
                finally { claiming = false }
            }
        }
        // 身份有问题时上面的卡片已经说清楚了，不再重复报错
        if (issue == null) error?.let { Text(it, style = RsType.caption, color = c.critical, modifier = Modifier.padding(horizontal = 4.dp)) }

        ClawBotCard(wallet?.features?.contains("clawBot") == true, wallet.canUseWeChat())
        app.resound.AppGraph.agentLinkOrNull?.takeIf { wallet?.features?.contains("agentLink") == true }?.let { link ->
            val linkState by link.state.collectAsStateWithLifecycle()
            val state = linkState.withWallet(wallet)
            app.resound.ui.link.AgentQuickOpen(link, state) { busy, failure, start ->
                AgentLinkCard(state, busy = busy, error = failure, onStart = start, onClose = link::close) {
                    app.resound.ui.ShellNav.openSettings(app.resound.ui.settings.SettingsPage.AgentLink)
                }
            }
        }

        // 目录没拉到时，渠道允许兑换就照样给兑换入口（兑换不依赖目录）
        val payments = (catalog?.payments ?: setOf(PaymentKind.Redeem)) intersect channelPayments
        TopUpCard(catalog, payments - PaymentKind.Redeem, launchers.keys, wallet?.membership, service,
            member = wallet?.let { w -> w.membership != null || w.paidMillicredits > 0 } == true,
            onBuy = { product, kind -> requireConsent(Sheet.Pay(product, kind)) },
            onRedeem = if (PaymentKind.Redeem in payments) ({ requireConsent(Sheet.Redeem) }) else null,
            onToolbox = if (toolbox && (catalog?.storefront?.purchase ?: StorePurchase.MiniProgram) == StorePurchase.MiniProgram) ({ requireConsent(Sheet.Toolbox(buy = true)) }) else null,
            usedUp = if (usedUp) UsedUpStore(wallet?.totalMillicredits, trialReport, gate?.digestStop?.let { alerts?.expiredUnused(wallet, it) } == true) { app.resound.ui.ShellNav.openSettings(app.resound.ui.settings.SettingsPage.Model) } else null,
            transcribeHint = { TranscribeHint(settings.cloudAsrEnabled.collectAsStateWithLifecycle().value, rememberTrialBlocked(service), onOpenTranscript) })

        if (usage.any { d -> d.byFeature.values.any { it > 0 } }) UsageCard(usage) { sheet = Sheet.Ledger }
        else if (wallet != null) Link("额度明细") { sheet = Sheet.Ledger }

        UseCard(settings, onOpenTranscript.takeIf { catalog?.products.orEmpty().none { it.kind == ProductKind.Plan } })
        if (toolbox && binding?.maskedOpenid != null) ToolboxCard()
        RecoveryCard(wallet, saved = saved.current != null, onRestore = { sheet = Sheet.Restore }, onView = { sheet = Sheet.ViewRecovery },
            onRegenerate = { sheet = if (wallet?.hasRecoveryCode == true) Sheet.ConfirmRegenerate else Sheet.SaveRecovery(null) })
        RulesCard(catalog, wallet)
    }

    when (val s = sheet) {
        null -> {}
        is Sheet.Consent -> processors?.let { p ->
            ConsentSheet(p, onAgree = { settings.consentProcessors(p.revision); sheet = s.then }, onDismiss = { sheet = null })
        }
        is Sheet.Pay -> PaySheet(service, s.product, s.kind, launchers[s.kind],
            onDone = { w ->
                sheet = if (!w.hasRecoveryCode) Sheet.SaveRecovery(null) else null
                scope.launch { reload() }
            }, onDismiss = { sheet = null })
        Sheet.Redeem -> RedeemSheet(service,
            onDone = { w -> sheet = if (!w.hasRecoveryCode) Sheet.SaveRecovery(null) else null; scope.launch { reload() } },
            onDismiss = { sheet = null })
        is Sheet.SaveRecovery -> SaveRecoverySheet(service, s.code, first = wallet?.hasRecoveryCode != true) { sheet = null; scope.launch { reload() } }
        Sheet.ViewRecovery -> ViewRecoverySheet(service, onRegenerate = { sheet = Sheet.ConfirmRegenerate }) { sheet = null }
        Sheet.ConfirmRegenerate -> RsSheet("重新生成恢复码？", "旧的恢复码会马上作废，以前存的文件也不能用了。额度不变，这台手机照常使用。", onDismiss = { sheet = null }) {
            RegenerateConfirm(onConfirm = { sheet = Sheet.SaveRecovery(null) }, onCancel = { sheet = null })
        }
        Sheet.Restore -> RestoreSheet(service, onRestored = { newCode -> sheet = Sheet.SaveRecovery(newCode); scope.launch { reload() } }, onDismiss = { sheet = null })
        Sheet.Ledger -> LedgerSheet(service) { sheet = null }
        is Sheet.Toolbox -> ToolboxSheet(service, s.buy) { sheet = null; scope.launch { reload() } }
        Sheet.StartNew -> StartNewSheet(service, offerRestore = identityIssue == OfficialError.IdentityLost, onDone = { sheet = null; scope.launch { reload() } },
            onRestore = { sheet = Sheet.Restore }, onDismiss = { sheet = null })
    }
}

private sealed interface Sheet {
    data class Consent(val then: Sheet) : Sheet
    data class Pay(val product: Product, val kind: PaymentKind) : Sheet
    data object Redeem : Sheet
    /** [code] 为 null 时进面板后再向服务端要一个新码；不为 null 表示恢复成功后服务端已给出新码 */
    data class SaveRecovery(val code: String?) : Sheet
    data object Restore : Sheet
    data object Ledger : Sheet
    data object StartNew : Sheet
    data object ViewRecovery : Sheet
    data object ConfirmRegenerate : Sheet
    data class Toolbox(val buy: Boolean) : Sheet
}

// ---------- 余额 ----------

@Composable
internal fun BalanceHero(wallet: Wallet?, catalog: Catalog?, estimate: UsageEstimate?, trialOffer: Int?, claiming: Boolean,
                         bindRow: (@Composable () -> Unit)? = null, onClaim: () -> Unit) {
    val c = Rs.colors
    val m = wallet?.membership
    RsCard(padding = PaddingValues(horizontal = 20.dp, vertical = 18.dp)) {
        m?.reminders?.let { r -> reminderText(m, r, catalog?.storefront)?.let { Banner(it); Spacer(Modifier.height(12.dp)) } }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("余额", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.textSecondary, modifier = Modifier.weight(1f))
            if (m != null) Text(m.tierName, style = RsType.caption.copy(fontWeight = FontWeight.SemiBold), color = c.accent,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(c.accentSoft).padding(horizontal = 8.dp, vertical = 3.dp))
        }
        Row(verticalAlignment = Alignment.Bottom, modifier = Modifier.padding(top = 6.dp)) {
            Text(wallet?.let { points(it.totalMillicredits) } ?: "—", style = RsType.largeTitle, color = c.text)
            Text(" 点", style = RsType.headline, color = c.textSecondary, modifier = Modifier.padding(bottom = 4.dp))
        }
        val w = wallet
        if (w != null) {
            if (m != null) {
                // 会员本期：剩余 / 总量，进度条按剩余比例
                val left = m.periodLeftMillicredits; val total = m.periodTotalMillicredits.coerceAtLeast(1)
                Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("${m.tierName} 本期", style = RsType.subhead, color = c.text, modifier = Modifier.weight(1f))
                    Text("${points(left)} / ${points(total)} 点", style = RsType.subhead, color = c.textSecondary)
                }
                Box(Modifier.fillMaxWidth().padding(top = 6.dp).height(6.dp).clip(RoundedCornerShape(3.dp)).background(c.fill)) {
                    Box(Modifier.fillMaxWidth((left.toFloat() / total).coerceIn(0f, 1f)).fillMaxHeight().clip(RoundedCornerShape(3.dp))
                        .background(if (MemberReminder.PeriodLow in m.reminders) c.warning else c.accent))
                }
                Text(buildString {
                    append("${day(m.periodResetsAt)}重置，没用完的清零")
                    append(" · 会员到 ${day(m.expiresAt)}")
                    m.queue.firstOrNull()?.let { q -> if (q.tier != m.tier) append("（之后换 ${q.tierName}）") }
                }, style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 6.dp))
            }
            val parts = buildList {
                if (w.paidMillicredits > 0) add("加量包 ${points(w.paidMillicredits)}（长期有效）")
                if (w.trialMillicredits > 0) add("体验 ${points(w.trialMillicredits)}")
            }
            if (parts.isNotEmpty()) Text(parts.joinToString(" · "), style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 4.dp))
            balanceLine(w.totalMillicredits, catalog, estimate)?.let {
                Text(it, style = RsType.subhead, color = c.textSecondary, modifier = Modifier.padding(top = 8.dp))
            }
            if (w.totalMillicredits <= 0 && trialOffer == null) Text("额度用完了。整理会改用你自己的模型服务（如有），转写自动回到本机。",
                style = RsType.subhead, color = c.warning, modifier = Modifier.padding(top = 8.dp))
        }
        // 只有服务端确认这台手机能领时才提体验点；领不了就不提，下面直接是充值
        if (trialOffer != null) {
            Text("这台手机可以免费领 $trialOffer 点体验额度。", style = RsType.subhead, color = c.accent, modifier = Modifier.padding(top = 8.dp))
            ActionButton(if (claiming) "正在领取…" else "领取 $trialOffer 点体验", ActionKind.Primary, Modifier.fillMaxWidth().padding(top = 12.dp),
                enabled = !claiming, onClick = onClaim)
        }
        bindRow?.let {
            Box(Modifier.fillMaxWidth().padding(vertical = 14.dp).height(0.5.dp).background(c.separator))
            it()
        }
    }
}

private fun reminderText(m: Membership, r: Set<MemberReminder>, store: Storefront?): String? {
    // 提醒文案由后台配置；没有配置就不提示
    val template = when {
        MemberReminder.ExpiringSoon in r -> store?.expiringSoonText
        MemberReminder.PeriodLow in r -> store?.periodLowText
        else -> null
    }?.takeIf { it.isNotBlank() } ?: return null
    val date = if (MemberReminder.ExpiringSoon in r) m.expiresAt else m.periodResetsAt
    return template.replace("{tier}", m.tierName).replace("{date}", day(date))
}

/** 12 月 20 日 */
private fun day(at: Long): String = java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.systemDefault()).let { "${it.monthValue} 月 ${it.dayOfMonth} 日" }

// ---------- 充值 ----------

/** 点数用完时套餐卡要多说的：余额、按用量推荐、用自己的模型 */
internal class UsedUpStore(val left: Long?, val report: TrialReport?, val expired: Boolean, val onOwnModel: () -> Unit)

@Composable
internal fun TopUpCard(cat: Catalog?, online: Set<PaymentKind>, wired: Set<PaymentKind>, membership: Membership?,
                      service: OfficialService, member: Boolean,
                      onBuy: (Product, PaymentKind) -> Unit, onRedeem: (() -> Unit)?, onToolbox: (() -> Unit)? = null,
                      usedUp: UsedUpStore? = null,
                      transcribeHint: (@Composable () -> Unit)? = null) {
    val c = Rs.colors
    val store = cat?.storefront
    // 显示什么由后台决定：内测期不显示价格、角标、月卡季卡和购买按钮
    // 开了涛声工具箱的设备：价格、角标、期数只在小程序里看，这里只列点数和大约能用多久
    val display = if (onToolbox != null) app.resound.official.StoreDisplay(false, false, false, false) else store?.display ?: app.resound.official.StoreDisplay()
    // 微信、支付宝：后台开了购买、服务端目录开放、渠道包允许、本机接好 SDK 都满足才显示
    val payable = if (onToolbox != null || cat?.products.isNullOrEmpty() || !display.showPurchase) emptyList() else online.filter { it in wired }
    val selectable = payable.isNotEmpty()
    // 在网页上买到的是兑换码，所以能兑换时才给；能直接支付时不需要
    val webPurchase = (store?.purchase as? StorePurchase.Web)?.takeIf { onToolbox == null && payable.isEmpty() && onRedeem != null }
    val plans = cat?.products.orEmpty().filter { it.kind == ProductKind.Plan && it.tier != null }
    val packs = cat?.products.orEmpty().filter { it.kind == ProductKind.Pack }
    // 期数选项与默认选中都按后台配置：默认停在 featured 会员所在的期数
    val periodOptions = plans.map { it.periods }.distinct().sorted()
    var period by remember(cat) { mutableStateOf(plans.firstOrNull { it.featured }?.periods ?: periodOptions.firstOrNull() ?: 1) }
    var picked by remember(cat) { mutableStateOf<Product?>(null) }
    var kind by remember(payable) { mutableStateOf(payable.firstOrNull()) }
    if (payable.isEmpty() && onRedeem == null && onToolbox == null) return
    // 不分月卡季卡时，每档只展示一张（每期内容都一样，取期数最少的那张）
    val shownPlans = if (display.showPeriods) plans.filter { it.periods == period }
        else plans.groupBy { it.tier }.values.map { group -> group.minBy { it.periods } }.sortedBy { it.tierRank }
    val currentRank = membership?.let { m -> plans.firstOrNull { it.tier == m.tier }?.tierRank } ?: 0
    val choice = picked?.takeIf { it in shownPlans || it in packs }
        ?: shownPlans.firstOrNull { it.tier == membership?.tier }
        // 默认选中后台标的主推档（主推的可能是季卡，不分期数时落到同档那张）
        ?: shownPlans.firstOrNull { p -> plans.any { it.featured && it.tier == p.tier } } ?: shownPlans.firstOrNull()
        ?: packs.firstOrNull { it.featured } ?: packs.firstOrNull()
    val showPacks = packs.isNotEmpty() && (payable.isNotEmpty() || plans.isNotEmpty())
    // 点数用完时先看会员和购买，加量包收成下面单独一行，点开再看；能在这里直接选着买时不收，免得选不到
    val foldPacks = usedUp != null && plans.isNotEmpty() && !selectable
    val packList: @Composable () -> Unit = {
        store?.packNote?.takeIf { it.isNotBlank() }?.let { Text(it, style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 4.dp)) }
        // 加量包与会员同一种行样式
        if (cat != null) StoreGroup(Modifier.padding(top = 10.dp), packs) { p ->
            ProductTile(p, cat, selectable && p == choice, selectable, display, onClick = if (selectable) ({ picked = p }) else null)
        }
    }
    val advice = usedUp?.report?.monthly?.let { suitablePlan(it, shownPlans) }
    RsCard(padding = PaddingValues(horizontal = 18.dp, vertical = 16.dp)) {
        if (cat != null && plans.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(store?.planTitle.orEmpty(), style = RsType.headline, color = c.text, modifier = Modifier.weight(1f))
                usedUp?.left?.let { Text(if (usedUp.expired) "体验点已到期" else "余额 ${points(it)} 点", style = RsType.caption, color = c.textTertiary) }
                if (display.showPeriods && periodOptions.size > 1) app.resound.ui.skills.Segments(
                    periodOptions.map { n -> store?.periodLabels?.get(n) ?: plans.first { it.periods == n }.periodLabel ?: "$n" },
                    periodOptions.indexOf(period).coerceAtLeast(0)) { period = periodOptions[it] }
            }
            advice?.let { (plan, days) ->
                Text("按你${usedUp?.report?.span}的用法，30 天大约用 %,d 点，".format(usedUp?.report?.monthly) + (plan.tierName ?: plan.name) +
                    if (days == null) " 够用。" else " 大约够用 $days 天。", style = RsType.subhead, color = c.textSecondary, modifier = Modifier.padding(top = 4.dp))
            }
            store?.planNote?.takeIf { it.isNotBlank() }?.let { Text(it, style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 4.dp)) }
            // 分组列表：一档一行，细线分隔（成熟订阅页的做法），点数是主角、分钟数是辅助
            StoreGroup(Modifier.padding(top = 10.dp), shownPlans.sortedBy { it.tierRank }) { p ->
                PlanTile(p, cat, if (selectable) p == choice else p.tier != null && p.tier == advice?.first?.tier, selectable, suits = p.tier != null && p.tier == advice?.first?.tier, current = membership?.tier == p.tier,
                    featured = plans.any { it.featured && it.tier == p.tier }, display,
                    onClick = if (selectable) ({ picked = p }) else null)
            }
            if (membership != null && shownPlans.any { it.tierRank > currentRank })
                store?.upgradeNote?.takeIf { it.isNotBlank() }?.let { Text(it, style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 8.dp)) }
            Spacer(Modifier.height(16.dp))
        }
        if (cat != null && showPacks && !foldPacks) {
            Text(store?.packTitle.orEmpty(), style = RsType.headline, color = c.text)
            packList()
        }
        if (plans.isNotEmpty() && usedUp == null) transcribeHint?.invoke()
        store?.usageNote?.let { Text(it, style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 10.dp)) }
        if (payable.isNotEmpty()) {
            if (payable.size > 1) Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                payable.forEach { k -> Pill(payName(k), k == kind) { kind = k } }
            }
            val p = choice; val k = kind
            Spacer(Modifier.height(14.dp))
            ActionButton(if (p != null && k != null) "${payName(k)} ${yuan(p.priceFen)}" else "选择档位", ActionKind.Primary,
                enabled = p != null && k != null) { if (p != null && k != null) onBuy(p, k) }
        }
        if (onToolbox != null) {
            StoreButtons(onRedeem, onToolbox, "在微信小程序「${TOOLBOX}」里购买，点数自动到账")
        } else if (webPurchase != null) {
            val uri = LocalUriHandler.current
            val context = LocalContext.current
            StoreButtons(onRedeem, {
                runCatching { uri.openUri(webPurchase.url) }.onFailure {
                    android.widget.Toast.makeText(context, "没能打开网页，请检查手机上有没有浏览器", android.widget.Toast.LENGTH_SHORT).show()
                }
            }, webPurchase.note)
            store.community?.takeIf { !(it.hideForMembers && member) }?.let { Spacer(Modifier.height(4.dp)); CommunityEntry(it, service) }
        } else if (!display.showPurchase) {
            // 内测期：商品下面两行普通入口，不提购买；加群信息默认折叠
            Spacer(Modifier.height(8.dp))
            onRedeem?.let { QuietRow(store?.redeemLabel ?: "有兑换码？去兑换", onClick = it) }
            store?.community?.takeIf { !(it.hideForMembers && member) }?.let { CommunityEntry(it, service) }
        } else onRedeem?.let {
            // 支付还没开放时，兑换码是唯一的购买方式（会员码、加量包码都在这里兑），用主按钮
            if (payable.isEmpty()) {
                Spacer(Modifier.height(12.dp))
                ActionButton("输入兑换码", ActionKind.Primary, Modifier.fillMaxWidth(), onClick = it)
            } else Text("使用兑换码", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.accent,
                modifier = Modifier.padding(top = 12.dp).align(Alignment.CenterHorizontally).springClick(it).padding(6.dp))
        }
        usedUp?.let { OwnModelRow(it.onOwnModel) }
        store?.refundNote?.takeIf { it.isNotBlank() && display.showPurchase }?.let {
            Text(it, style = RsType.caption, color = c.textTertiary, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
        }
    }
    if (showPacks && foldPacks) FoldedPacks(store?.packTitle?.ifBlank { null } ?: "加量包", packList)
}

@Composable
private fun FoldedPacks(title: String, list: @Composable () -> Unit) {
    val c = Rs.colors
    var open by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    RsCard(padding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)) {
        Row(Modifier.fillMaxWidth().springClick { open = !open }, verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = RsType.body, color = c.text, modifier = Modifier.weight(1f))
            Text(if (open) "收起" else "长期有效，不含智能体连接 ›", style = RsType.caption, color = c.textTertiary)
        }
        if (open) list()
    }
}

/** 两种转写方式的差别，紧跟在分钟数后面；点了去转写设置 */
@Composable
internal fun TranscribeHint(cloud: Boolean, trialBlocked: Boolean, onSwitch: () -> Unit) {
    val c = Rs.colors
    Row(Modifier.fillMaxWidth().springClick(onSwitch).padding(top = 14.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("本机转写免费，云端转写更准确但会扣点", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.text)
            Text(when {
                trialBlocked -> "体验点暂不支持云端转写" + if (cloud) "，现在实际用的是本机转写" else ""
                cloud -> "现在用的是云端转写"
                else -> "默认用本机转写"
            }, style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 2.dp))
        }
        Text("切换 ›", style = RsType.subhead, color = c.accent, modifier = Modifier.padding(start = 10.dp))
    }
}

/** 兑换与购买并排一行；有说明才在下面写一句 */
@Composable
private fun StoreButtons(onRedeem: (() -> Unit)?, onBuy: () -> Unit, note: String?) {
    Spacer(Modifier.height(14.dp))
    Row(Modifier.fillMaxWidth().height(androidx.compose.foundation.layout.IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        onRedeem?.let { StoreButton("使用兑换码", app.resound.R.drawable.ic_redeem, Modifier.weight(1f), primary = false, it) }
        StoreButton("购买", app.resound.R.drawable.ic_buy, Modifier.weight(1f), primary = true, onBuy)
    }
    if (note != null) Text(note, style = RsType.caption, color = Rs.colors.textTertiary, textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp))
}

/** 两个按钮同样式、等宽等高 */
@Composable
private fun StoreButton(text: String, icon: Int, modifier: Modifier, primary: Boolean, onClick: () -> Unit) {
    val c = Rs.colors
    Row(modifier.fillMaxHeight().springClick(onClick).clip(RoundedCornerShape(16.dp)).background(if (primary) c.accent else c.accentSoft).padding(horizontal = 8.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        androidx.compose.foundation.Image(androidx.compose.ui.res.painterResource(icon), null, Modifier.size(20.dp),
            colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(if (primary) c.onAccent else c.accent))
        Spacer(Modifier.width(7.dp))
        Text(text, style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = if (primary) c.onAccent else c.accent, maxLines = 1)
    }
}

/** 用量说明拆成两行：会员在“，或”处分开，加量包在“ · ”处分开；拆不开就整句一行 */
internal fun usageParts(line: String): Pair<String, String?> {
    for ((sep, lead) in listOf("，或" to "或", ", or " to "or "))
        line.indexOf(sep).takeIf { it > 0 }?.let { return line.substring(0, it) to lead + line.substring(it + sep.length) }
    line.indexOf(" · ").takeIf { it > 0 }?.let { return line.substring(0, it) to line.substring(it + 3) }
    return line to null
}

/** 一期从开通那天算起，不是自然月，所以写天数 */
private fun perPeriod(days: Int) = "每 ${if (days == 0) 30 else days} 天"

/** 从服务端的用量句子里取出分钟数：本机一个、云端一个（没有就 null）；取不到时界面退回整句显示 */
internal fun usageMinutes(line: String?): Pair<String, String?>? {
    val (local, cloud) = usageParts(line ?: return null)
    val number = Regex("""([\d,]+)\s*(?:分钟|min)""")
    val first = number.find(local)?.groupValues?.get(1) ?: return null
    return first to cloud?.let { number.find(it)?.groupValues?.get(1) }
}

/** 一组商品放在同一个圆角底板里，行间细线分隔 */
@Composable
private fun StoreGroup(modifier: Modifier, items: List<Product>, row: @Composable (Product) -> Unit) {
    val c = Rs.colors
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.fill)) {
        items.forEachIndexed { i, p ->
            if (i > 0) Box(Modifier.padding(start = 14.dp).fillMaxWidth().height(0.5.dp).background(c.separator))
            row(p)
        }
    }
}

/**
 * 商品行：左边名称、下面一行估算分钟数；右边点数（准的，主角），下面价格或期数。
 * 能买时最左边是单选圈，选中的行浅色底。
 */
@Composable
private fun StoreRow(name: String, tag: String?, minutes: List<String>?, credits: String, sub: String?,
                     selected: Boolean, selectable: Boolean, onClick: (() -> Unit)?) {
    val c = Rs.colors
    Row(Modifier.fillMaxWidth().background(if (selected) c.accentSoft else androidx.compose.ui.graphics.Color.Transparent)
        .then(if (onClick != null) Modifier.springClick(onClick) else Modifier).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (selectable) {
            Box(Modifier.size(18.dp).clip(androidx.compose.foundation.shape.CircleShape)
                .then(if (selected) Modifier.background(c.accent) else Modifier.border(1.5.dp, c.textTertiary.copy(alpha = 0.5f), androidx.compose.foundation.shape.CircleShape)),
                contentAlignment = Alignment.Center) {
                if (selected) Box(Modifier.size(7.dp).clip(androidx.compose.foundation.shape.CircleShape).background(androidx.compose.ui.graphics.Color.White))
            }
            Spacer(Modifier.width(10.dp))
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(name, style = RsType.subhead.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold), color = c.text, maxLines = 1)
                tag?.let {
                    Spacer(Modifier.width(6.dp))
                    Text(it, style = RsType.caption.copy(fontWeight = FontWeight.SemiBold, fontSize = 10.sp), color = c.accent, maxLines = 1,
                        modifier = Modifier.clip(RoundedCornerShape(5.dp)).background(c.accent.copy(alpha = 0.12f)).padding(horizontal = 5.dp))
                }
            }
            // 每种用法固定占一行，各档对得齐，也不会在行尾留下分隔点
            minutes?.forEach {
                Text(it, style = RsType.caption.copy(fontSize = 11.sp, lineHeight = 15.sp, fontFeatureSettings = "tnum"), color = c.textTertiary,
                    modifier = Modifier.padding(top = 1.dp))
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(horizontalAlignment = Alignment.End) {
            Text(credits, style = RsType.subhead.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"), color = c.text, maxLines = 1)
            sub?.let { Text(it, style = RsType.caption.copy(fontSize = 11.sp, lineHeight = 15.sp, fontFeatureSettings = "tnum"), color = c.textTertiary, maxLines = 1,
                modifier = Modifier.padding(top = 1.dp)) }
        }
    }
}

/** “约 2,700 分钟”“云端约 900 分钟”两段；取不到分钟数就不写 */
private fun minutesLine(local: String?, cloud: String?) = local?.let { listOfNotNull("约 $it 分钟", cloud?.let { c -> "云端约 $c 分钟" }) }

/** 服务端下发的整句按“·”拆成几段，窄屏时整段换行 */
internal fun rowParts(row: String?) = row?.split("·")?.map { it.trim() }?.filter { it.isNotEmpty() }?.takeIf { it.isNotEmpty() }

@Composable
private fun PlanTile(p: Product, cat: Catalog, selected: Boolean, selectable: Boolean, suits: Boolean, current: Boolean, featured: Boolean,
                     display: app.resound.official.StoreDisplay, onClick: (() -> Unit)?) {
    val digest = cat.minutesPerCredit[OfficialFeature.Digest]
    val asr = cat.minutesPerCredit[OfficialFeature.Asr]
    val per = perPeriod(p.periodDays)
    val m = usageMinutes(p.usageLine)
        ?: digest?.let { minutesText(p.creditsPerPeriod * it.toDouble()).removeSuffix(" 分钟") to asr?.let { a -> minutesText(p.creditsPerPeriod * a.toDouble()).removeSuffix(" 分钟") } }
    val tag = if (current) "当前" else if (suits) "适合你" else p.badge?.takeIf { display.showBadges } ?: if (featured && display.showBadges) "推荐" else null
    val sub = if (display.showPrices) yuan(p.priceFen) + (if (p.periods > 1 && cat.storefront?.monthlyEquivalent == true) " · 折合${per} ${yuan(p.priceFen / p.periods)}" else " / ${per.removePrefix("每").trim()}")
        else per
    StoreRow(p.tierName ?: p.name, tag, rowParts(p.usageRow) ?: minutesLine(m?.first, m?.second), "%,d 点".format(p.creditsPerPeriod), sub, selected, selectable, onClick)
}

@Composable
private fun ProductTile(p: Product, cat: Catalog, selected: Boolean, selectable: Boolean, display: app.resound.official.StoreDisplay,
                        onClick: (() -> Unit)?) {
    val total = p.credits + p.bonusCredits
    val digest = cat.minutesPerCredit[OfficialFeature.Digest]
    val m = usageMinutes(p.usageLine) ?: digest?.let { minutesText(total * it.toDouble()).removeSuffix(" 分钟") to null }
    // “加量包 · 小”在加量包分组里只写“小包”
    val name = p.name.substringAfterLast("·", "").trim().takeIf { it.isNotEmpty() }?.let { if (it.endsWith("包")) it else it + "包" } ?: p.name
    StoreRow(name, p.badge?.takeIf { display.showBadges }, rowParts(p.usageRow) ?: minutesLine(m?.first, m?.second),
        "%,d 点".format(total) + if (p.bonusCredits > 0) "（含赠 ${p.bonusCredits}）" else "",
        if (display.showPrices) yuan(p.priceFen) else null, selected, selectable, onClick)
}

@Composable
private fun PaySheet(service: OfficialService, product: Product, kind: PaymentKind, launcher: PaymentLauncher?,
                     onDone: (Wallet) -> Unit, onDismiss: () -> Unit) {
    val c = Rs.colors
    var status by remember { mutableStateOf("正在下单…") }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(product, kind) {
        try {
            if (launcher == null) { status = "这个版本不支持${payName(kind)}"; failed = true; return@LaunchedEffect }
            val order = service.createOrder(product.id, kind)
            when (launcher.launch(order)) {
                PaymentOutcome.Cancelled -> { onDismiss(); return@LaunchedEffect }
                PaymentOutcome.NotInstalled -> { status = "没有找到${payName(kind)}，请先安装"; failed = true; return@LaunchedEffect }
                PaymentOutcome.Failed -> { status = "支付没有完成"; failed = true; return@LaunchedEffect }
                PaymentOutcome.Completed -> {}
            }
            // 到账以服务端查单为准：最多等约 30 秒
            status = "正在确认到账…"
            repeat(15) {
                val o = service.orderState(order.id)
                if (o.state == OrderState.Credited) { onDone(service.refreshWallet()); return@LaunchedEffect }
                if (o.state == OrderState.Failed || o.state == OrderState.Closed) { status = "支付没有完成"; failed = true; return@LaunchedEffect }
                delay(2000)
            }
            status = "暂时没确认到账。付款成功的话会自动补上，稍后刷新看看；如果一直没到账，可以联系我们。"
            failed = true
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) { status = describe(e); failed = true }
    }
    RsSheet("${payName(kind)} ${yuan(product.priceFen)}", product.name.ifBlank { "${product.credits + product.bonusCredits} 点" }, onDismiss = onDismiss) {
        Text(status, style = RsType.body, color = if (failed) c.textSecondary else c.text)
        if (failed) ActionButton("好的", ActionKind.Secondary, onClick = onDismiss)
    }
}

@Composable
internal fun RedeemSheet(service: OfficialService, onDone: (Wallet) -> Unit, onDismiss: () -> Unit) {
    val c = Rs.colors
    val scope = rememberCoroutineScope()
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var redeemed by remember { mutableStateOf<Pair<Wallet, String>?>(null) }
    val done = redeemed
    // 到账了先在同一个面板里明确说一声，再由调用方接着走（存恢复码等）；点按钮、下划、返回都算看到了
    RsSheet(if (done != null) "兑换成功" else "使用兑换码", if (done != null) null else "粘贴或输入收到的兑换码，会员或点数立即到账。",
        onDismiss = { if (done != null) onDone(done.first) else if (!busy) onDismiss() }) {
        if (done != null) { RedeemedContent(done.first, done.second) { onDone(done.first) }; return@RsSheet }
        fun submit() {
            if (busy || code.length < REDEEM_MIN) return
            busy = true
            scope.launch {
                val before = service.wallet.value
                runCatching { service.redeem(code) }.onSuccess { redeemed = it to redeemGain(before, it) }.onFailure { error = describe(it) }
                busy = false
            }
        }
        RedeemCodeInput(code, enabled = !busy, onDone = ::submit) { code = it; error = null }
        error?.let { Text(it, style = RsType.subhead, color = c.critical) }
        ActionButton(if (busy) "兑换中…" else "兑换", ActionKind.Primary, enabled = !busy && code.length >= REDEEM_MIN) { submit() }
    }
}

private const val REDEEM_MIN = 12
private const val REDEEM_MAX = 20
private val redeemPattern = Regex("(?<![A-Za-z0-9])[A-Za-z0-9]{4}(?:[-\\s]?[A-Za-z0-9]{4}){3,4}(?![A-Za-z0-9])")

/** 从输入或粘贴的文字里取兑换码：整段消息里有完整的码就只取码，否则按正在输入处理。 */
internal fun redeemCode(text: String): String =
    (redeemPattern.find(text)?.value ?: text).filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }.uppercase().take(REDEEM_MAX)

/** 每 4 位显示一个短横，只影响显示，不进内容 */
private val GroupByFour = androidx.compose.ui.text.input.VisualTransformation { text ->
    androidx.compose.ui.text.input.TransformedText(AnnotatedString(text.text.chunked(4).joinToString("-")),
        object : androidx.compose.ui.text.input.OffsetMapping {
            override fun originalToTransformed(offset: Int) = if (offset == 0) 0 else offset + (offset - 1) / 4
            override fun transformedToOriginal(offset: Int) = offset - offset / 5
        })
}

/** 兑换码输入区：大号居中、自动分组、一键粘贴；打开就弹键盘 */
@Composable
private fun RedeemCodeInput(code: String, enabled: Boolean, onDone: () -> Unit, onChange: (String) -> Unit) {
    val c = Rs.colors
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    val style = RsType.title.copy(fontSize = 20.sp, lineHeight = 30.sp, fontWeight = FontWeight.SemiBold,
        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, textAlign = TextAlign.Center, color = c.text)
    LaunchedEffect(Unit) { kotlinx.coroutines.delay(300); runCatching { focus.requestFocus() } }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(c.fill).padding(horizontal = 12.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        androidx.compose.foundation.text.BasicTextField(code, { onChange(redeemCode(it)) }, enabled = enabled, textStyle = style,
            cursorBrush = androidx.compose.ui.graphics.SolidColor(c.accent), visualTransformation = GroupByFour, maxLines = 2,
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.Characters,
                autoCorrectEnabled = false, keyboardType = androidx.compose.ui.text.input.KeyboardType.Ascii, imeAction = androidx.compose.ui.text.input.ImeAction.Done),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { onDone() }),
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
            decorationBox = { inner -> Box(contentAlignment = Alignment.Center) {
                if (code.isEmpty()) Text("XXXX-XXXX-XXXX-XXXX", style = style, color = c.textTertiary.copy(alpha = 0.5f))
                inner()
            } })
        Text(if (code.isEmpty()) "粘贴" else "清空", style = RsType.subhead.copy(fontWeight = FontWeight.Medium),
            color = if (code.isEmpty()) c.accent else c.textSecondary,
            modifier = Modifier.clip(RoundedCornerShape(50)).background(if (code.isEmpty()) c.accentSoft else c.card).springClick {
                if (enabled) onChange(if (code.isEmpty()) redeemCode(clipboard.getText()?.text.orEmpty()) else "")
            }.padding(horizontal = 22.dp, vertical = 9.dp))
    }
}

/** 这次兑换到了什么。兑换前没读到余额时不猜数字，只说已到账。 */
internal fun redeemGain(before: Wallet?, after: Wallet): String {
    val member = after.membership
    if (member != null && (before == null || member.expiresAt != before.membership?.expiresAt)) return member.tierName.ifBlank { "会员" } + "已到账"
    val added = if (before == null) 0 else after.paidMillicredits - before.paidMillicredits
    return if (added > 0) "+${points(added)} 点" else "已到账"
}

@Composable
private fun RedeemedContent(wallet: Wallet, gain: String, onOk: () -> Unit) {
    val c = Rs.colors
    Box(Modifier.fillMaxWidth().height(220.dp), contentAlignment = Alignment.Center) {
        ConfettiBurst(Modifier.matchParentSize())
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(gain, style = RsType.title.copy(fontSize = 34.sp, lineHeight = 42.sp), color = c.accent, textAlign = TextAlign.Center)
            Text("现在共有 ${points(wallet.totalMillicredits)} 点", style = RsType.subhead, color = c.textSecondary)
        }
    }
    ActionButton("好的", ActionKind.Primary, onClick = onOk)
}

// ---------- 明细 ----------

@Composable
private fun UsageCard(days: List<DailyUsage>, onAll: () -> Unit) {
    val c = Rs.colors
    RsCard(padding = PaddingValues(horizontal = 18.dp, vertical = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("最近 7 天", style = RsType.headline, color = c.text, modifier = Modifier.weight(1f))
            Text("全部明细 ›", style = RsType.subhead, color = c.accent, modifier = Modifier.springClick(onAll).padding(4.dp))
        }
        val max = days.maxOfOrNull { d -> d.byFeature.values.sum() }?.coerceAtLeast(1) ?: 1
        days.forEach { d ->
            val sum = d.byFeature.values.sum()
            Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(d.date.takeLast(5).replace('-', '/'), style = RsType.caption, color = c.textTertiary, modifier = Modifier.width(44.dp))
                Row(Modifier.weight(1f).height(8.dp).clip(CircleShape).background(c.track)) {
                    OfficialFeature.entries.forEach { f ->
                        val v = d.byFeature[f] ?: 0
                        if (v > 0) Box(Modifier.fillMaxHeight().weight(v.toFloat() / max).background(featureColor(f)))
                    }
                    val rest = max - sum
                    if (rest > 0) Spacer(Modifier.weight(rest.toFloat() / max))
                }
                Text(points(sum), style = RsType.caption, color = c.textSecondary, textAlign = TextAlign.End, modifier = Modifier.width(48.dp))
            }
        }
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            OfficialFeature.entries.forEach { f ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(featureColor(f)))
                    Text(" ${featureName(f)}", style = RsType.caption, color = c.textSecondary)
                }
            }
        }
    }
}

// ---------- 使用设置 ----------

@Composable
private fun UseCard(settings: OfficialSettings, onOpenTranscript: (() -> Unit)?) {
    val c = Rs.colors
    val fallback by settings.allowCreditFallback.collectAsStateWithLifecycle()
    val cloudAsr by settings.cloudAsrEnabled.collectAsStateWithLifecycle()
    RsCard(padding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)) {
        Text("怎么用", style = RsType.headline, color = c.text)
        Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text("自己的模型失败时用额度兜底", style = RsType.body, color = c.text)
                Text(if (fallback) "自动换用官方整理服务时会使用额度。本机转写不扣点。"
                    else "关闭后，自己的模型失败时不会自动换用官方整理服务。", style = RsType.caption, color = c.textTertiary)
            }
            RsToggle(fallback) { settings.setAllowCreditFallback(it) }
        }
        // 转写方式平时在会员列表下方切换，目录没拉到时才放在这里
        if (onOpenTranscript == null) return@RsCard
        Box(Modifier.padding(vertical = 10.dp).fillMaxWidth().height(0.5.dp).background(c.separator))
        Row(Modifier.fillMaxWidth().springClick(onOpenTranscript), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("官方转写服务", style = RsType.body, color = c.text)
                Text(if (cloudAsr) "已开启 · 识别更准，扣点更多" else "未开启 · 本机转写不扣点，整理服务单独设置", style = RsType.caption, color = c.textTertiary)
            }
            Text("›", style = RsType.headline.copy(fontWeight = FontWeight.Normal), color = c.textTertiary)
        }
    }
}

// ---------- 本机身份失效 ----------

/** 手机里证明“额度是你的”的密钥没了或读不出来。额度还在服务器上，给出找回的路。 */
@Composable
internal fun IdentityCard(issue: OfficialError, hasCode: Boolean, onRetry: () -> Unit, onRestore: () -> Unit, onStartNew: () -> Unit) {
    val c = Rs.colors
    val lost = issue == OfficialError.IdentityLost
    RsCard(padding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)) {
        Text(if (lost) "这台手机的额度凭证失效了" else "暂时读不到这台手机的额度凭证", style = RsType.headline, color = c.text)
        Text(if (lost && hasCode) "额度还在服务器上，这台手机记着恢复码，可以直接转回来。这期间录音和本机转写不受影响。"
            else if (lost) "额度还在服务器上，用恢复码就能转回来。没有恢复码但充过值，请到“问题反馈”留言核实。这期间录音和本机转写不受影响。"
            else "额度没有丢。请先重启手机再试。如果一直这样，先重新开通，再用恢复码把额度转回来。",
            style = RsType.subhead, color = c.textSecondary, modifier = Modifier.padding(top = 6.dp))
        Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (lost) Pill(if (hasCode) "转回额度" else "输入恢复码", true, onRestore) else Pill("再试一次", true, onRetry)
            Pill("重新开通", false, onStartNew)
        }
    }
}

@Composable
private fun StartNewSheet(service: OfficialService, offerRestore: Boolean, onDone: () -> Unit, onRestore: () -> Unit, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    RsSheet("重新开通官方服务", "会新建一个空的额度账户，原来的额度不会自动转过来。以后找到恢复码，还可以再转入。充过值又没有恢复码的，建议先到“问题反馈”留言。",
        onDismiss = { if (!busy) onDismiss() }) {
        error?.let { Text(it, style = RsType.subhead, color = Rs.colors.critical) }
        // 凭证只是暂时读不到时，要先重新开通才能转入，不给这个捷径
        if (offerRestore) ActionButton("我有恢复码", ActionKind.Primary, enabled = !busy, onClick = onRestore)
        ActionButton(if (busy) "正在开通…" else "重新开通", ActionKind.Secondary, enabled = !busy) {
            busy = true
            scope.launch {
                runCatching { service.startNewIdentity() }.onSuccess { onDone() }.onFailure { error = describe(it) }
                busy = false
            }
        }
    }
}

// ---------- 恢复码 ----------

@Composable
private fun RecoveryCodeWarning() {
    Text("恢复码相当于你的额度，不要发给任何人，包括客服。我们只需要支持编号。",
        style = RsType.subhead.copy(fontWeight = FontWeight.SemiBold), color = Rs.colors.critical)
}

@Composable
internal fun RecoveryCard(wallet: Wallet?, saved: Boolean, onRestore: () -> Unit, onView: () -> Unit, onRegenerate: () -> Unit) {
    val c = Rs.colors
    val paid = wallet != null && (wallet.paidMillicredits > 0 || wallet.membership != null)
    // 只有体验点的也可以生成，但不主动催
    val canCreate = paid || (wallet?.trialMillicredits ?: 0) > 0
    RsCard(padding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)) {
        Text("换手机或重装", style = RsType.headline, color = c.text)
        Text(when {
            saved -> "恢复码已记在这台手机里，每次数据备份都会带上。换手机或重装后恢复备份，就能把额度转回来。"
            wallet?.hasRecoveryCode == true -> "恢复码没有记在这台手机里，备份里也没有。以前存好的可以继续用；找不到了，或想让备份自动带上，就重新生成一个，旧的会作废。"
            paid -> "你已经充值了，生成一个恢复码存好：换手机、重装时用它把额度转过来。"
            canCreate -> "涛声没有账号，体验点跟着这台手机走。卸载重装或换手机后会变成 0，也不能再领。要重装或换手机，请先生成恢复码存好。"
            else -> "以前用过官方服务的，用恢复码把额度转过来。没有恢复码但充过值，请到“问题反馈”留言核实。"
        },
            style = RsType.subhead, color = c.textSecondary, modifier = Modifier.padding(top = 6.dp))
        Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (canCreate && wallet?.hasRecoveryCode != true) Pill("生成恢复码", paid, onRegenerate)
            Pill("输入恢复码", false, onRestore)
            if (saved) Pill("查看恢复码", false, onView)
            else if (wallet?.hasRecoveryCode == true) Pill("重新生成", false, onRegenerate)
        }
    }
}

/** 恢复备份后找到了恢复码：只问，不自动转。“不用了”要点两次，免得误删。 */
@Composable
internal fun FoundRecoveryCard(onRestore: () -> Unit, onDismiss: () -> Unit) {
    val c = Rs.colors
    var sure by remember { mutableStateOf(false) }
    RsCard(padding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)) {
        Text("从备份里找到了恢复码", style = RsType.headline, color = c.text)
        Text(if (sure) "忘掉后，这台手机不再保留这个恢复码，以后的备份也不再带它。" else "可以把原来的额度转回这台手机。原来那台手机还在用的话，先别转，转过来后那边就不能用了。",
            style = RsType.subhead, color = c.textSecondary, modifier = Modifier.padding(top = 6.dp))
        Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Pill("转回额度", true, onRestore)
            Pill(if (sure) "确定忘掉" else "不用了", false) { if (sure) onDismiss() else sure = true }
        }
    }
}

/** 码的展示、复制和存成文件。保存成功后回调，让“已经存好”自动打勾。 */
@Composable
private fun RecoveryCodeBox(code: String, onSaved: () -> Unit) {
    val c = Rs.colors
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    var file by remember { mutableStateOf<Boolean?>(null) }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) scope.launch {
            file = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(RecoveryCodeFile.text(code).encodeToByteArray()) } }.isSuccess
            }
            if (file == true) onSaved()
        }
    }
    Text(groupCode(code), style = RsType.title.copy(fontFamily = FontFamily.Monospace),
        color = c.text, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.fill).padding(vertical = 18.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        ActionButton(if (copied) "已复制" else "复制", ActionKind.Secondary, Modifier.weight(1f)) {
            clipboard.setText(AnnotatedString(groupCode(code))); copied = true
        }
        ActionButton(if (file == true) "已存成文件" else "存成文件", ActionKind.Secondary, Modifier.weight(1f)) {
            runCatching { create.launch("涛声恢复码.txt") }.onFailure { file = false }
        }
    }
    if (file == false) Text("文件没存成，请换个位置，或先复制保存。", style = RsType.subhead, color = c.critical)
}

@Composable
internal fun RegenerateConfirm(onConfirm: () -> Unit, onCancel: () -> Unit) {
    Text("如果是网盘或备份文件泄露，请先改网盘密码，或开启备份加密，再重新生成。否则新的恢复码会随下次备份又被看到。",
        style = RsType.subhead, color = Rs.colors.warning)
    ActionButton("重新生成", ActionKind.Primary, onClick = onConfirm)
    ActionButton("先不换", ActionKind.Secondary, onClick = onCancel)
}

@Composable
private fun ViewRecoverySheet(service: OfficialService, onRegenerate: () -> Unit, onDismiss: () -> Unit) {
    val code = service.savedRecovery.collectAsStateWithLifecycle().value.current
    RsSheet("你的恢复码", "换手机、重装时，用它把额度转过来。每次数据备份都会带上它。", onDismiss = onDismiss) {
        RecoveryCodeWarning()
        if (code != null) RecoveryCodeBox(code) {}
        Text("怀疑被别人看到了？重新生成，旧的马上作废。", style = RsType.subhead, color = Rs.colors.accent,
            textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().springClick(onRegenerate).padding(vertical = 6.dp))
    }
}

@Composable
internal fun SaveRecoverySheet(service: OfficialService, given: String?, first: Boolean, onDone: () -> Unit) {
    // 生成后钱包会刷新成“已有恢复码”，标题按打开时的状态定，不跟着变
    val first = remember { first }
    val c = Rs.colors
    val saved by service.savedRecovery.collectAsStateWithLifecycle()
    var code by remember { mutableStateOf(given) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { if (code == null) runCatching { service.createRecoveryCode() }.onSuccess { code = it }.onFailure { error = describe(it) } }
    // 强制保存：没确认前不能点外面关掉
    RsSheet(if (first) "保存你的恢复码" else "新的恢复码", "换手机、重装时，用它把额度转过来。" +
        (if (code != null && saved.current == code) "已记在这台手机里，数据备份会带上；没开备份的话，请另存一份。" else "请存好，丢了就找不回。") +
        if (!first && code != null) "旧的恢复码已失效，以前存的文件请换成新的。" else "", onDismiss = { if (confirmed) onDone() }) {
        RecoveryCodeWarning()
        val shown = code
        if (shown == null) Text(error ?: "正在生成…", style = RsType.body, color = if (error != null) c.critical else c.textSecondary)
        else {
            RecoveryCodeBox(shown) { confirmed = true }
            Row(Modifier.fillMaxWidth().springClick { confirmed = !confirmed }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                RsToggle(confirmed) { confirmed = it }
                Text("  我已经存好了（比如存进密码管理器或截图）", style = RsType.subhead, color = c.text)
            }
            ActionButton("完成", ActionKind.Primary, enabled = confirmed, onClick = onDone)
        }
        // 还没拿到码（正在生成或失败）时没有东西可存，不把人留在这里；钱包里没有恢复码的话，下次进官方服务页会再提醒
        if (shown == null) ActionButton("稍后再说", ActionKind.Secondary, onClick = onDone)
    }
}

@Composable
internal fun RestoreSheet(service: OfficialService, onRestored: (String) -> Unit, onDismiss: () -> Unit) {
    val c = Rs.colors
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // 从备份找到的码直接填好；凭证失效时，本机记着的码也能用。点“转入”才算用户确认。
    val known = remember {
        val saved = service.savedRecovery.value
        saved.found ?: saved.current.takeIf { service.identityIssue.value == OfficialError.IdentityLost }
    }
    var code by remember { mutableStateOf(known?.let(::groupCode).orEmpty()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val clean = code.filter { it.isLetterOrDigit() }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val found = withContext(Dispatchers.IO) {
                runCatching {
                    // 恢复码文件只有几百字节，选错成大文件时只读开头
                    val head = ByteArray(16_384)
                    val size = context.contentResolver.openInputStream(uri)!!.use { input ->
                        var n = 0
                        while (n < head.size) { val r = input.read(head, n, head.size - n); if (r < 0) break; n += r }
                        n
                    }
                    RecoveryCodeFile.parse(head.decodeToString(0, size))
                }.getOrNull()
            }
            if (found != null) { code = groupCode(found); error = null } else error = "这个文件里没找到恢复码"
        }
    }
    RsSheet("用恢复码转入额度", (if (known != null) "已经帮你填好恢复码。" else "") + "转过来后会和这台手机现有的额度合在一起，原来那台手机上的额度会失效，恢复码也会换成新的。", onDismiss = onDismiss) {
        RecoveryCodeWarning()
        SheetInput(code, "XXXXX-XXXXX-XXXXX-XXXXX") { code = it.uppercase().filter { ch -> ch.isLetterOrDigit() || ch == '-' || ch == ' ' }.take(30); error = null }
        error?.let { Text(it, style = RsType.subhead, color = c.critical) }
        ActionButton("从文件选择", ActionKind.Secondary, enabled = !busy) {
            runCatching { pick.launch(arrayOf("text/*", "application/octet-stream")) }.onFailure { error = "打不开文件选择，请手动输入" }
        }
        ActionButton(if (busy) "转入中…" else "转入", ActionKind.Primary, enabled = !busy && clean.length == RecoveryCodeFormat.LENGTH) {
            busy = true
            scope.launch {
                runCatching {
                    try { service.restore(clean) }
                    catch (e: OfficialException) {
                        // 本机凭证已经没了，用户又拿着恢复码：先重新开通，再把原额度转进来
                        if (e.error != OfficialError.IdentityLost) throw e
                        service.startNewIdentity()
                        service.restore(clean)
                    }
                }.onSuccess { (_, newCode) -> onRestored(newCode) }.onFailure { error = describe(it) }
                busy = false
            }
        }
    }
}

// ---------- 规则与处理方 ----------

@Composable
internal fun RulesCard(catalog: Catalog?, wallet: Wallet?) {
    val c = Rs.colors
    val notices = remember(catalog, wallet) { noticeHistory(catalog?.notices.orEmpty(), System.currentTimeMillis(), wallet) }
    var showOlder by remember { mutableStateOf(false) }
    val uri = LocalUriHandler.current
    RsCard(padding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)) {
        Text("规则", style = RsType.headline, color = c.text)
        // 后台没下发或断网时用这几条
        val lines = catalog?.storefront?.rules?.takeIf { it.isNotEmpty() } ?: listOf(
            "整理、问问、语音转写都按实际消耗扣点，每一笔都能在明细里看到。",
            "扣点标准公开；调整前会在这里提前公告，只影响之后的使用。",
            "服务出故障、或整理没写完被截断时不扣点。",
            "体验点可用于整理和问问，适用范围以额度页显示为准。数据处理方式见隐私政策。用你自己的密钥时不经过官方服务器。",
        )
        lines.forEach { Text("· $it", style = RsType.subhead, color = c.textSecondary, modifier = Modifier.padding(top = 6.dp)) }
        notices.firstOrNull()?.let { NoticeLine(it, c.warning) }
        if (notices.size > 1) {
            Text(if (showOlder) "收起历史公告" else "历史公告（${notices.size - 1}）", style = RsType.subhead, color = c.accent,
                modifier = Modifier.padding(top = 4.dp).springClick { showOlder = !showOlder }.padding(vertical = 4.dp))
            if (showOlder) notices.drop(1).forEach { NoticeLine(it, c.textSecondary) }
        }
        catalog?.pricingUrl?.let { url ->
            Row(Modifier.padding(top = 10.dp)) { Pill("扣点标准", false) { runCatching { uri.openUri(url) } } }
        }
    }
}

@Composable
private fun NoticeLine(n: Notice, color: androidx.compose.ui.graphics.Color) {
    Column(Modifier.padding(top = 8.dp)) {
        Text("公告：${n.text}", style = RsType.subhead, color = color)
        n.effectiveAt?.takeIf { it > 0 }?.let { Text(day(it), style = RsType.caption, color = Rs.colors.textTertiary, modifier = Modifier.padding(top = 2.dp)) }
    }
}

@Composable
internal fun ConsentSheet(
    p: Processors,
    onAgree: (() -> Unit)?,
    cloudAsr: Boolean = false,
    onDismiss: () -> Unit,
) {
    val c = Rs.colors
    val uri = LocalUriHandler.current
    val message = when {
        cloudAsr && p.trainingUse == "unverified" -> "使用官方云转写时，录音会发给转写服务商识别，涛声服务器不保存录音。"
        p.trainingUse == "unverified" -> "使用官方服务时，涛声会将完成所选功能所需的数据发送给对应的服务商。具体处理方式见隐私政策。"
        else -> "录音和文字会经官方服务器交给国内的大模型服务商处理。官方服务器不保存；服务商依法会在必要的最短时间内保存调用记录，用于内容安全审核" +
            if (p.trainingUse == "none") "，不会用于训练模型。" else "。"
    }
    RsSheet("使用前请确认", message, onDismiss = onDismiss) {
        Text("隐私政策 ›", style = RsType.subhead, color = c.accent,
            modifier = Modifier.springClick { runCatching { uri.openUri(PRIVACY_URL) } }.padding(vertical = 6.dp))
        if (onAgree != null) ActionButton("同意并继续", ActionKind.Primary, onClick = onAgree)
    }
}

private const val PRIVACY_URL = "https://taosheng.app/privacy"

// ---------- 小部件与格式 ----------

@Composable
private fun Banner(text: String) {
    val c = Rs.colors
    Text(text, style = RsType.subhead, color = c.text, modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
        .background(c.warning.copy(alpha = 0.14f)).padding(horizontal = 14.dp, vertical = 10.dp))
}

@Composable
private fun Link(text: String, onClick: () -> Unit) =
    Text("$text ›", style = RsType.subhead, color = Rs.colors.accent, modifier = Modifier.padding(horizontal = 4.dp).springClick(onClick).padding(4.dp))

@Composable
internal fun Pill(text: String, selected: Boolean, onClick: () -> Unit) {
    val c = Rs.colors
    Text(text, style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = if (selected) c.onAccent else c.accent,
        modifier = Modifier.clip(CircleShape).background(if (selected) c.accent else c.accentSoft).springClick(onClick).padding(horizontal = 14.dp, vertical = 7.dp))
}

@Composable
private fun featureColor(f: OfficialFeature) = when (f) {
    OfficialFeature.Asr -> Rs.colors.accent
    OfficialFeature.Digest -> androidx.compose.ui.graphics.Color(0xFF7C5CC4)
    OfficialFeature.Ask -> androidx.compose.ui.graphics.Color(0xFF3B82C4)
}

internal fun featureName(f: OfficialFeature) = when (f) { OfficialFeature.Asr -> "转写"; OfficialFeature.Digest -> "整理"; OfficialFeature.Ask -> "问问" }

internal fun payName(k: PaymentKind) = when (k) { PaymentKind.Wechat -> "微信支付"; PaymentKind.Alipay -> "支付宝"; PaymentKind.Redeem -> "兑换码" }

/** millicredit → “12.3”（最多一位小数，整数不带小数） */
internal fun points(milli: Long): String {
    val tenths = (milli + 50) / 100
    return if (tenths % 10 == 0L) (tenths / 10).toString() else "${tenths / 10}.${tenths % 10}"
}

internal fun yuan(fen: Long) = if (fen % 100 == 0L) "¥${fen / 100}" else "¥%d.%02d".format(fen / 100, fen % 100)

/** 余额大约够整理多少分钟：先按自己最近的用量，没有再用统一数字；都没有就不写 */
internal fun balanceLine(milli: Long, catalog: Catalog?, estimate: UsageEstimate?): String? {
    val store = catalog?.storefront
    val rate = estimate?.minutesPerCredit ?: store?.digestMinutesPerCredit ?: catalog?.minutesPerCredit?.get(OfficialFeature.Digest)?.toDouble()
    if (rate == null || milli <= 0) return null
    val minutes = milli / 1000.0 * rate
    if (minutes < 1) return "余额只够整理不到 1 分钟的说话"
    val line = if (estimate != null) estimate.line ?: "按你最近的用法，约够整理 {minutes} 分钟的说话" else store?.balanceLine ?: "约够整理 {minutes} 分钟的说话"
    return line.replace("{minutes}", minutesText(minutes).removeSuffix(" 分钟"))
}

/** 点数能用多久一律按分钟说（数字直观，和常见说法一致），不换算成小时 */
/** 对外说的分钟数往下取整留余量：上千取整百，上百取整十 */
internal fun minutesText(minutes: Double): String {
    val m = minutes.toLong()
    val shown = when { m >= 1000 -> m / 100 * 100; m >= 100 -> m / 10 * 10; else -> m }
    return if (minutes < 1) "不到 1 分钟" else "%,d 分钟".format(shown)
}

private fun groupCode(code: String) = code.filter { it.isLetterOrDigit() }.chunked(RecoveryCodeFormat.GROUP).joinToString("-")

internal fun describe(e: Throwable): String = when ((e as? OfficialException)?.error) {
    OfficialError.InsufficientCredits -> "额度不够了"
    OfficialError.DailyLimit -> "今天的用量到上限了，明天恢复"
    OfficialError.WalletMoved -> "额度已经转到另一台手机上了"
    OfficialError.IdentityLost -> "这台手机的额度凭证失效了，请到“官方服务”页用恢复码找回，或到“问题反馈”留言"
    OfficialError.IdentityUnavailable -> "暂时读不到这台手机的额度凭证，请重启手机后再试"
    OfficialError.TrialUnavailable -> "现在领不到体验点。以前领过或充过值的，可以用恢复码把额度转过来"
    OfficialError.WalletFrozen -> "官方服务暂时无法处理这台手机的请求，我们正在核对用量，一般会在 24 小时内恢复。这期间可以先用自己的密钥，点数不受影响。"
    OfficialError.ProcessorsChanged -> "数据处理方有变化，请重新确认"
    OfficialError.FeatureDisabled, OfficialError.ServiceBusy -> "官方服务暂时不可用，请稍后再试"
    OfficialError.RedeemInvalid -> "兑换码不对或已经用过"
    OfficialError.RedeemLocked -> "试错太多次，请稍后再试"
    OfficialError.RecoveryInvalid -> "恢复码不对，或者已经换过新的了"
    OfficialError.RecoveryLimit -> "最近转移太频繁，请过几天再试"
    OfficialError.OrderInvalid -> "订单有问题，请重新下单"
    OfficialError.UpdateRequired -> "请先更新涛声到最新版"
    OfficialError.ClockSkew -> "手机时间不准，请校准后再试"
    OfficialError.Network -> "连不上官方服务。别的应用能上网的话，可能是当前网络拦截了，换个 Wi‑Fi 或手机流量再试"
    null -> "网络连接失败，请稍后再试"
    else -> "出了点问题，请稍后再试"
}
