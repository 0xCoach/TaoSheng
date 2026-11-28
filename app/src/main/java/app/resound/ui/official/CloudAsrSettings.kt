package app.resound.ui.official

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.resound.AppGraph
import app.resound.official.OfficialAsrFallbackReason
import app.resound.official.OfficialException
import app.resound.official.Processors
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.ActionButton
import app.resound.ui.verify.ActionKind
import app.resound.ui.verify.RsSheet
import app.resound.ui.verify.springClick
import kotlinx.coroutines.launch

/*
 * 卡 U5、U6：转写设置里的“官方转写服务”。
 * 选中前先说清楚扣点更多、再征求处理方同意；选中后显示预计每日扣点、每日上限和最近一次退回本地。
 * 云端转写默认关；退回本地不报错，只在这里提一句。
 */

/** 本机是否装配了官方服务（国内包、服务端可用时才显示“官方转写服务”选项）。 */
internal val officialCloudAvailable: Boolean get() = AppGraph.official != null && AppGraph.officialSettings != null

/** 开启确认：扣点说明 → 处理方同意（没同意过或版本变了）→ 打开。 */
@Composable
internal fun CloudAsrEnableSheet(onEnabled: () -> Unit, onDismiss: () -> Unit) {
    val service = AppGraph.official ?: return
    val settings = AppGraph.officialSettings ?: return
    val c = Rs.colors
    val scope = rememberCoroutineScope()
    val catalog by service.catalog.collectAsStateWithLifecycle()
    var estimate by remember { mutableStateOf<Int?>(null) }
    var processors by remember { mutableStateOf<Processors?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        runCatching { if (catalog == null) service.refreshCatalog() }
        estimate = runCatching { service.estimateDailyAsrCredits() }.getOrNull()
    }
    val p = processors
    if (p != null) {
        ConsentSheet(p, onAgree = { settings.consentProcessors(p.revision); settings.setCloudAsrEnabled(true); onEnabled() }, onDismiss = onDismiss)
        return
    }
    val minutes = catalog?.minutesPerCredit?.get(app.resound.official.OfficialFeature.Asr)
    RsSheet("用官方转写服务转写", "录音会上传到涛声服务器，由云端模型识别，识别完立即删除。" +
        "比本机识别更准，但每段都要扣点，比整理扣得多。只用充值或兑换的点数，体验点数不能用于转写。", onDismiss = onDismiss) {
        Text(buildString {
            if (minutes != null && minutes > 0) append("1 点约可转写 $minutes 分钟录音。")
            estimate?.let { append(if (it > 0) "按你最近 7 天的录音，预计每天约扣 $it 点。" else "最近 7 天录音很少，预计每天扣点不多。") }
            append("点数用完、到了每日上限或网络不通时，会自动改回本机转写，录音不会丢。")
        }, style = RsType.body, color = c.textSecondary)
        error?.let { Text(it, style = RsType.caption, color = c.critical) }
        ActionButton(if (busy) "请稍候…" else "开启", ActionKind.Primary) {
            if (busy) return@ActionButton
            busy = true; error = null
            scope.launch {
                try {
                    service.claimTrialIfEligible()
                    val list = service.processors()
                    if (settings.consentedProcessorsRevision.value == list.revision) {
                        settings.setCloudAsrEnabled(true); onEnabled()
                    } else processors = list
                } catch (e: OfficialException) {
                    error = describe(e)
                } finally { busy = false }
            }
        }
    }
}

/** 选中“官方转写服务”后的说明卡内容（放在“转写服务”卡里）。 */
@Composable
internal fun CloudAsrDetails(onOpenCredits: () -> Unit) {
    val service = AppGraph.official ?: return
    val settings = AppGraph.officialSettings ?: return
    val c = Rs.colors
    val wallet by service.wallet.collectAsStateWithLifecycle()
    val cap by settings.cloudAsrDailyCap.collectAsStateWithLifecycle()
    val fallback = AppGraph.officialCloudAsr?.lastFallback?.collectAsStateWithLifecycle()?.value
    val needsConsent = AppGraph.officialCloudAsr?.needsConsent?.collectAsStateWithLifecycle(false)?.value == true
    var estimate by remember { mutableStateOf<Int?>(null) }
    var consent by remember { mutableStateOf<Processors?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        runCatching { service.refreshWallet() }
        estimate = runCatching { service.estimateDailyAsrCredits() }.getOrNull()
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth().springClick(onOpenCredits), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("官方额度", style = RsType.body, color = c.text)
                Text(wallet?.let { "剩余 ${points(it.paidMillicredits)} 点（转写只用充值的点数）" } ?: "查看余额与充值",
                    style = RsType.caption, color = c.textTertiary)
            }
            Text("›", style = RsType.headline, color = c.textTertiary)
        }
        estimate?.let {
            Text(if (it > 0) "按最近 7 天的录音，预计每天约扣 $it 点" else "最近 7 天录音很少，预计每天扣点不多",
                style = RsType.caption, color = c.textSecondary)
        }
        Text("每天最多扣", style = RsType.body, color = c.text)
        val options = listOf<Int?>(null, 5, 10, 20, 50)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { v ->
                Pill(v?.let { "$it 点" } ?: "不限", v == cap) { settings.setCloudAsrDailyCap(v) }
            }
        }
        Text("到了上限，当天剩下的录音改用本机转写。", style = RsType.caption, color = c.textTertiary)
        if (needsConsent) {
            Notice("处理方名单有更新，确认后才会继续用官方转写，期间先用本机转写。", "查看并确认") {
                scope.launch { consent = runCatching { service.processors() }.getOrNull() }
            }
        } else fallback?.let { f ->
            fallbackText(f.reason)?.let { text -> Notice(text, if (f.reason == OfficialAsrFallbackReason.InsufficientCredits) "去充值" else null, onOpenCredits) }
        }
    }
    consent?.let { p ->
        ConsentSheet(p, onAgree = { settings.consentProcessors(p.revision); consent = null }, onDismiss = { consent = null })
    }
}

/** 退回本地的原因 → 一句人话。用户主动关闭不提示。 */
private fun fallbackText(reason: OfficialAsrFallbackReason): String? = when (reason) {
    OfficialAsrFallbackReason.Disabled -> null
    OfficialAsrFallbackReason.InsufficientCredits -> "点数不够了，最近的录音改用本机转写。充值后自动恢复官方转写。"
    OfficialAsrFallbackReason.DailyLimit -> "今天的官方转写已到上限，剩下的录音用本机转写，明天自动恢复。"
    OfficialAsrFallbackReason.ServiceDisabled, OfficialAsrFallbackReason.ServiceUnavailable -> "官方转写暂时不可用，最近的录音改用本机转写。"
    OfficialAsrFallbackReason.Paused -> "官方服务暂时无法处理这台手机的请求，一般会在 24 小时内恢复，期间用本机转写，点数不受影响。"
    OfficialAsrFallbackReason.Network -> "网络不通，最近的录音改用本机转写。"
    OfficialAsrFallbackReason.ConsentRequired -> "需要先确认处理方名单，期间用本机转写。"
    OfficialAsrFallbackReason.WalletMoved -> "额度已经转到另一台手机，这台手机改用本机转写。"
    OfficialAsrFallbackReason.UpdateRequired -> "需要更新涛声后才能继续用官方转写，期间用本机转写。"
    OfficialAsrFallbackReason.AudioUnavailable -> "有一段录音读不出来，已改用本机转写。"
}

@Composable
private fun Notice(text: String, action: String?, onAction: () -> Unit) {
    val c = Rs.colors
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.warning.copy(alpha = 0.14f)).padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(text, style = RsType.subhead, color = c.text)
        if (action != null) Text("$action ›", style = RsType.subhead, color = c.accent, modifier = Modifier.springClick(onAction))
    }
}
