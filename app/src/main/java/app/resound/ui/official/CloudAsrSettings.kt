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
import app.resound.official.OfficialError
import app.resound.official.OfficialException
import app.resound.official.OfficialService
import app.resound.official.Processors
import app.resound.ui.ShellNav
import app.resound.ui.settings.SettingsPage
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.ActionButton
import app.resound.ui.verify.ActionKind
import app.resound.ui.verify.RsSheet
import app.resound.ui.verify.springClick
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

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
    var trialBlocked by remember { mutableStateOf(false) }
    // 说明只在第一次开启时看；之后再切回官方直接打开。处理方名单若有更新，由转写服务卡里的“查看并确认”接手。
    val introSeen = remember { settings.cloudAsrIntroSeen }
    var slow by remember { mutableStateOf(false) }
    fun enable() { settings.markCloudAsrIntroSeen(); settings.setCloudAsrEnabled(true); onEnabled() }
    LaunchedEffect(Unit) {
        // 只有体验点时不打开，先说清楚；没网或查得太久就照常打开，由转写时再判断
        trialBlocked = withTimeoutOrNull(5_000) { trialBlocked(service) } == true
        if (introSeen && !trialBlocked) enable()
    }
    LaunchedEffect(Unit) {
        if (introSeen) { delay(300); slow = true; return@LaunchedEffect }
        runCatching { if (catalog == null) service.refreshCatalog() }
        estimate = runCatching { service.estimateDailyAsrCredits() }.getOrNull()
    }
    // 充过值的马上就能打开，不闪面板
    if (introSeen && !trialBlocked && !slow) return
    val p = processors
    if (p != null) {
        ConsentSheet(p, cloudAsr = true, onAgree = { settings.consentProcessors(p.revision); enable() }, onDismiss = onDismiss)
        return
    }
    RsSheet(if (trialBlocked) "体验点暂不支持官方在线转写" else "用官方转写服务转写", when {
        trialBlocked -> "请先充值正式点（会员或加量包），再打开官方转写。现在没有打开，录音仍按原来的方式转写。"
        introSeen -> "正在查询点数…"
        else -> "录音会上传到官方服务器，由云端模型识别，只用来完成这次转写：官方服务器不保存，也不会被用来训练模型。" +
            "比本机识别更准，但每段都要扣点，比整理扣得多。"
    }, onDismiss = onDismiss) {
        if (trialBlocked) {
            ActionButton("去充值", ActionKind.Primary) { onDismiss(); ShellNav.openSettings(SettingsPage.Credits) }
            ActionButton("先不用", ActionKind.Secondary, onClick = onDismiss)
            return@RsSheet
        }
        if (introSeen) return@RsSheet
        Text(buildString {
            estimate?.let { append(if (it > 0) "按你最近 7 天的录音，预计每天约扣 $it 点。" else "最近 7 天录音很少，预计每天扣点不多。") }
            append("点数用完、到了你设的每日上限或网络不通时，会自动改回本机转写，录音不会丢。")
        }, style = RsType.body, color = c.textSecondary)
        error?.let { Text(it, style = RsType.caption, color = c.critical) }
        ActionButton(if (busy) "请稍候…" else "开启", ActionKind.Primary) {
            if (busy) return@ActionButton
            busy = true; error = null
            scope.launch {
                try {
                    service.claimTrialIfEligible()
                    // 第一次用官方服务的人，到这里才领到体验点，再判断一次
                    if (service.trialCannotTranscribe()) { trialBlocked = true; return@launch }
                    val list = service.processors()
                    if (settings.consentedProcessorsRevision.value == list.revision) {
                        enable()
                    } else processors = list
                } catch (e: OfficialException) {
                    error = describe(e)
                } finally { busy = false }
            }
        }
    }
}

private suspend fun trialBlocked(service: OfficialService): Boolean =
    try { service.trialCannotTranscribe() } catch (_: OfficialException) { false }

/** 只有体验点、用不了官方转写。查到之前和查不到时为 false；充值到账后自动变回来 */
@Composable
internal fun rememberTrialBlocked(service: OfficialService): Boolean {
    val wallet by service.wallet.collectAsStateWithLifecycle()
    val paid = (wallet?.paidTotalMillicredits ?: 0) > 0
    val trial = (wallet?.trialMillicredits ?: 0) > 0
    return produceState(false, service, paid, trial) { value = trialBlocked(service) }.value
}

/** 导入、重做时选了“官方转写服务”，但手里只有体验点或没有点数：选的时候就说明实际会用本机转写 */
@Composable
internal fun TrialAsrChoiceNote() {
    val service = AppGraph.official ?: return
    if (rememberTrialBlocked(service)) Notice("体验点暂不支持官方在线转写，选它实际会用本机转写。充值正式点后可用。", null) {}
    else if (shownWallet(service)?.let { it.totalMillicredits <= 0 && it.trialClaimed } == true)
        Notice("点数用完了，选它实际会用本机转写。充值后可用。", null) {}
}

/** 导入、重做选了官方转写时，开始前的确认：处理方名单没同意过或有更新的，先征求同意。 */
internal class OfficialAsrGate(private val scope: CoroutineScope) {
    var consent by mutableStateOf<Processors?>(null)
    var error by mutableStateOf<String?>(null)
    var go: () -> Unit = {}
    private var busy = false

    fun run(official: Boolean, start: () -> Unit) {
        val service = AppGraph.official
        val settings = AppGraph.officialSettings
        if (!official || service == null || settings == null) { start(); return }
        if (busy) return
        busy = true; error = null
        scope.launch {
            try {
                // 第一次用官方服务：这时才知道手里只有体验点。先停下，让用户看到选项下面的说明再决定
                if (service.lastWallet == null) {
                    service.claimTrialIfEligible()
                    if (service.trialCannotTranscribe()) return@launch
                } else if (service.trialCannotTranscribe()) { start(); return@launch }
                val list = service.processors()
                if (settings.consentedProcessorsRevision.value == list.revision) start()
                else { go = start; consent = list }
            } catch (e: OfficialException) {
                // 以前同意过的照常开始，由转写时再判断；从没同意过的不能悄悄换成本机
                if (settings.consentedProcessorsRevision.value != null) start() else error = describe(e)
            } finally { busy = false }
        }
    }
}

@Composable
internal fun rememberOfficialAsrGate(): OfficialAsrGate {
    val scope = rememberCoroutineScope()
    val gate = remember { OfficialAsrGate(scope) }
    gate.error?.let { Text(it, style = RsType.caption, color = Rs.colors.critical) }
    gate.consent?.let { p ->
        ConsentSheet(p, cloudAsr = true, onAgree = {
            AppGraph.officialSettings?.consentProcessors(p.revision); gate.consent = null; gate.go()
        }, onDismiss = { gate.consent = null })
    }
    return gate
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
    val trialBlocked = rememberTrialBlocked(service)
    LaunchedEffect(Unit) {
        runCatching { service.refreshWallet() }
        estimate = runCatching { service.estimateDailyAsrCredits() }.getOrNull()
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth().springClick(onOpenCredits), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("官方服务", style = RsType.body, color = c.text)
                Text(wallet?.let { "剩余 ${points(it.totalMillicredits)} 点" } ?: "查看余额与充值",
                    style = RsType.caption, color = c.textTertiary)
            }
            Text("›", style = RsType.headline, color = c.textTertiary)
        }
        // 用不了时只说这件事，不再给预计扣点和每日上限
        if (trialBlocked) {
            Notice(TRIAL_NOT_ACCEPTED, "去充值", onOpenCredits)
            return@Column
        }
        estimate?.let {
            Text(if (it > 0) "按最近 7 天的录音，预计每天约扣 $it 点" else "最近 7 天录音很少，预计每天扣点不多",
                style = RsType.caption, color = c.textSecondary)
        }
        Text("每天最多扣", style = RsType.body, color = c.text)
        DailyCapPicker(cap) { settings.setCloudAsrDailyCap(it) }
        Text("到了上限，当天剩下的录音改用本机转写。", style = RsType.caption, color = c.textTertiary)
        if (needsConsent) {
            Notice("处理方名单有更新，确认后才会继续用官方转写，期间先用本机转写。", "查看并确认") {
                scope.launch { consent = runCatching { service.processors() }.getOrNull() }
            }
        } else fallback?.let { f ->
            if (f.identityError == OfficialError.IdentityLost)
                Notice("这台手机的额度凭证失效了，最近的录音改用本机转写。找回后自动恢复官方转写。", "去找回", onOpenCredits)
            else fallbackText(f.reason)?.let { text -> Notice(text, if (f.reason == OfficialAsrFallbackReason.InsufficientCredits || f.reason == OfficialAsrFallbackReason.TrialNotAccepted) "去充值" else null, onOpenCredits) }
        }
    }
    consent?.let { p ->
        ConsentSheet(p, cloudAsr = true, onAgree = { settings.consentProcessors(p.revision); consent = null }, onDismiss = { consent = null })
    }
}

private val DAILY_CAP_OPTIONS = listOf<Int?>(null, 100, 300)
private val DAILY_CAP_RANGE = 1..9999

/** 每日上限：不限、两档常用值和自定义（照“原声保留几天”的样式：分段胶囊 + 行内填数）。 */
@Composable
private fun DailyCapPicker(cap: Int?, onChange: (Int?) -> Unit) {
    val c = Rs.colors
    val custom = cap !in DAILY_CAP_OPTIONS
    var editing by remember { mutableStateOf(false) }
    app.resound.ui.skills.Segments(DAILY_CAP_OPTIONS.map { it?.let { v -> "$v 点" } ?: "不限" } + (if (custom) "$cap 点" else "自定义"),
        if (editing || custom) DAILY_CAP_OPTIONS.size else DAILY_CAP_OPTIONS.indexOf(cap)) { i ->
        if (i == DAILY_CAP_OPTIONS.size) editing = true else { editing = false; onChange(DAILY_CAP_OPTIONS[i]) }
    }
    if (!editing) return
    var input by remember { mutableStateOf(if (custom) cap.toString() else "") }
    val n = input.toIntOrNull()
    val valid = n != null && n in DAILY_CAP_RANGE
    Row(verticalAlignment = Alignment.CenterVertically) {
        androidx.compose.foundation.text.BasicTextField(input, { v -> input = v.filter(Char::isDigit).take(4) }, singleLine = true,
            textStyle = RsType.body.copy(color = c.text),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(c.accent),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number),
            modifier = Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(c.fill).padding(horizontal = 14.dp, vertical = 11.dp),
            decorationBox = { inner -> Box { if (input.isEmpty()) Text("填点数", style = RsType.body, color = c.textTertiary); inner() } })
        Text(" 点", style = RsType.body, color = c.textSecondary)
        Spacer(Modifier.width(10.dp))
        Text("确定", style = RsType.subhead.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium),
            color = if (valid) c.onAccent else c.textTertiary,
            modifier = Modifier.clip(androidx.compose.foundation.shape.CircleShape).background(if (valid) c.accent else c.fill)
                .springClick { if (valid) { editing = false; onChange(n) } }.padding(horizontal = 16.dp, vertical = 9.dp))
    }
    if (input.isNotEmpty() && !valid) Text("请填 1～9999 之间的数", style = RsType.caption, color = c.warning)
}

private const val TRIAL_NOT_ACCEPTED = "体验点暂不支持官方在线转写，现在实际用的是本机转写。充值正式点（会员或加量包）后自动改用官方转写。"

/** 退回本地的原因 → 一句人话。用户主动关闭不提示。 */
private fun fallbackText(reason: OfficialAsrFallbackReason): String? = when (reason) {
    OfficialAsrFallbackReason.Disabled -> null
    OfficialAsrFallbackReason.InsufficientCredits -> "点数不够了，最近的录音改用本机转写。充值后自动恢复官方转写。"
    OfficialAsrFallbackReason.TrialNotAccepted -> TRIAL_NOT_ACCEPTED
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
