package app.resound.ui.settings

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.resound.digest.LlmProviders
import app.resound.digest.ProviderTemplate
import app.resound.digest.SavedProvider
import app.resound.ui.official.CreditsNav
import app.resound.ui.official.label
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.verify.ActionButton
import app.resound.ui.verify.ActionKind
import app.resound.ui.verify.RsCard
import app.resound.ui.verify.RsSheet
import app.resound.ui.verify.SheetInput
import app.resound.ui.verify.springClick
import kotlinx.coroutines.launch

private const val WORKSPACE = "{WorkspaceId}"

/**
 * 整理用的大模型：已保存的服务商一行一个，点一下切换为当前；“›”编辑或删除。
 * “添加服务商”列出常见几家，点一个自动填好地址、模型和余额查询，只需粘贴密钥。
 */
@Composable
fun ProvidersCard(providers: LlmProviders) {
    val c = Rs.colors
    val saved by providers.saved.collectAsStateWithLifecycle()
    val active by providers.activeId.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf<SavedProvider?>(null) }
    var adding by remember { mutableStateOf(false) }
    val checker = if (app.resound.AppGraph.isLlmBalanceReady) app.resound.AppGraph.llmBalance else null
    val balance = checker?.state?.collectAsStateWithLifecycle()?.value
    val threshold = checker?.threshold?.collectAsStateWithLifecycle()?.value ?: 0.0
    var editingLine by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var checkResult by remember(active) { mutableStateOf<Result<List<app.resound.digest.ModelCheckItem>>?>(null) }
    androidx.compose.runtime.LaunchedEffect(active, saved) { checker?.refresh() }
    val failover = if (app.resound.AppGraph.isLlmFailoverReady) app.resound.AppGraph.llmFailover else null
    val failoverOn = failover?.enabled?.collectAsStateWithLifecycle()?.value == true
    val lastSwitch = failover?.latestSwitch?.collectAsStateWithLifecycle()?.value
    val lastOfficial = failover?.lastOfficialFallback?.collectAsStateWithLifecycle()?.value
    // 与切换层一致：当前之外、可用的服务商按列表顺序当备用，每次最多再试两个。
    // 卡 U6：官方整理服务不需要密钥；当备用要用户开“允许用点数兜底”
    val officialId = app.resound.digest.OfficialLlmProvider.ID
    val official = app.resound.AppGraph.official
    val officialSettings = app.resound.AppGraph.officialSettings
    val creditFallback = officialSettings?.allowCreditFallback?.collectAsStateWithLifecycle()?.value == true
    val wallet = official?.wallet?.collectAsStateWithLifecycle()?.value
    val blockers = app.resound.AppGraph.officialLlm?.featureBlockers?.collectAsStateWithLifecycle()?.value
    val officialBlocked = blockers?.get(app.resound.official.OfficialFeature.Digest)
    val needsConsent = app.resound.AppGraph.officialLlm?.needsProcessorsConsent?.collectAsStateWithLifecycle(false)?.value == true
    var consent by remember { mutableStateOf<app.resound.official.Processors?>(null) }
    var officialError by remember { mutableStateOf<String?>(null) }
    fun usable(p: SavedProvider) = p.hasKey || p.id == officialId
    val backups = saved.filter { it.id != active && (it.hasKey || (it.id == officialId && creditFallback && officialBlocked == null)) }.map { it.id }
    fun pick(p: SavedProvider) {
        if (p.id != officialId || official == null) { providers.activate(p.id); return }
        officialError = null
        scope.launch {
            try {
                val wallet = official.claimTrialIfEligible()
                if (!needsConsent && officialSettings?.consentedProcessorsRevision?.value != null) {
                    providers.activate(p.id)
                } else {
                    val list = official.processors()
                    if (list.trainingUse == "unverified" && wallet.trialMillicredits > 0) providers.activate(p.id)
                    else consent = list
                }
            } catch (e: app.resound.official.OfficialException) { officialError = app.resound.ui.official.describe(e) }
        }
    }
    RsCard(Modifier.animateContentSize(), padding = PaddingValues(horizontal = 18.dp, vertical = 16.dp)) {
        Text("整理用的大模型", style = RsType.body.copy(fontWeight = FontWeight.SemiBold), color = c.text)
        Text("点一下切换；整理、问问、回顾都用当前这个，技能可以另选。", style = RsType.caption, color = c.textTertiary)
        Spacer(Modifier.height(10.dp))
        saved.forEachIndexed { i, p ->
            if (i > 0) Box(Modifier.fillMaxWidth().height(0.5.dp).background(c.separator))
            val on = p.id == active
            Row(Modifier.fillMaxWidth().springClick { if (!on) pick(p) }.padding(vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(20.dp).clip(CircleShape).then(if (on) Modifier.background(c.accent) else Modifier.border(1.5.dp, c.separator, CircleShape)),
                    contentAlignment = Alignment.Center) {
                    if (on) Box(Modifier.size(8.dp).clip(CircleShape).background(c.onAccent))
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(p.name, style = RsType.body, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val rank = backups.indexOf(p.id)
                    if (p.id == officialId) Text(when {
                        officialBlocked != null -> "暂时不可用"
                        else -> "官方服务" + (wallet?.let { " · 剩余 " + app.resound.ui.official.points(it.totalMillicredits) + " 点" } ?: "") +
                            if (failoverOn && backups.indexOf(p.id) in 0..1) " · 备用 ${backups.indexOf(p.id) + 1}" else ""
                    }, style = RsType.caption, color = if (officialBlocked != null) c.warning else c.textTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    else Text(p.model + when {
                        !p.hasKey -> " · 未填密钥"
                        failoverOn && rank in 0..1 -> " · 备用 ${rank + 1}"
                        else -> ""
                    }, style = RsType.caption,
                        color = if (!p.hasKey) c.warning else c.textTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    // 卡 244：近 24 小时失败过，写出原因和处理办法；成功或过期后自动消失
                    if (p.id != officialId) {
                        val llm = providers as? app.resound.digest.AndroidLlmProviders
                        val hint = remember(p.id, llm) { llm?.observeConclusion(p.id) }?.collectAsStateWithLifecycle(null)?.value
                        if (hint != null) Text(hint.text, style = RsType.caption, color = c.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    // 当前服务商：余额（能查的才显示）
                    val b = balance?.balance
                    if (on && balance?.supported == true) {
                        val low = b != null && threshold > 0 && (b.total < threshold || !b.available)
                        Text(when {
                            b != null && !b.available -> "余额已用完"
                            b != null -> "余额 " + money(b.total, b.currency) + (b.granted?.let { " · 含赠送 " + money(it, b.currency) } ?: "")
                            balance.loading -> "余额查询中…"
                            else -> balance.error ?: "余额查询中…"
                        }, style = RsType.caption.copy(fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"),
                            color = when { low -> c.warning; b == null && balance.error != null -> c.critical; else -> c.textSecondary }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                val rank = backups.indexOf(p.id)
                if (failoverOn && rank > 0) Text("上移", style = RsType.subhead, color = c.textSecondary,
                    modifier = Modifier.clip(CircleShape).springClick {
                        // 移到前一个备用之前；列表里夹着的当前模型不影响备用次序。
                        providers.move(p.id, saved.indexOfFirst { it.id == backups[rank - 1] })
                    }.padding(horizontal = 8.dp, vertical = 6.dp))
                Text(if (p.id == officialId) "额度" else "编辑", style = RsType.subhead, color = c.accent,
                    modifier = Modifier.clip(CircleShape).springClick {
                        if (p.id == officialId) app.resound.ui.ShellNav.openSettings(SettingsPage.Credits) else editing = p
                    }.padding(horizontal = 10.dp, vertical = 6.dp))
            }
        }
        officialError?.let { Text(it, style = RsType.caption, color = c.critical, modifier = Modifier.padding(start = 32.dp, bottom = 6.dp)) }
        if (active == officialId && needsConsent) Text("处理方名单有更新，确认后才能继续用官方整理服务 ›", style = RsType.caption, color = c.warning,
            modifier = Modifier.padding(start = 32.dp, bottom = 6.dp).springClick { scope.launch { consent = runCatching { official?.processors() }.getOrNull() } })
        if (saved.any { it.id == active && usable(it) }) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(start = 32.dp, bottom = 8.dp)) {
                SmallChip(if (checking) "检测中…" else "检测") {
                    if (checking || !app.resound.AppGraph.isMemoryReady) return@SmallChip
                    checking = true; checkResult = null
                    scope.launch { checkResult = app.resound.AppGraph.digestSettings.check(); checking = false }
                }
                if (balance?.supported == true) SmallChip(if (balance.loading) "查询中…" else "刷新余额") {
                    if (!balance.loading) scope.launch { checker?.refresh(force = true) }
                }
            }
            if (checking) Text("正在逐项检测各功能，约需半分钟…", style = RsType.caption, color = c.textSecondary, modifier = Modifier.padding(start = 32.dp, bottom = 6.dp))
            checkResult?.let { r ->
                Column(Modifier.padding(start = 32.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val items = r.getOrNull()
                    if (items == null) Text(r.exceptionOrNull()?.message ?: "检测没通过", style = RsType.caption, color = c.critical)
                    else app.resound.ui.today.ModelCheckList(items)
                }
            }
        }
        if (failover != null) {
            Box(Modifier.fillMaxWidth().padding(vertical = 6.dp).height(0.5.dp).background(c.separator))
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("出问题时自动换备用", style = RsType.body, color = c.text)
                    Text(when {
                        !failoverOn -> "已关闭：只用当前模型"
                        backups.isEmpty() -> "再添加一个服务商并填好密钥，就能当备用"
                        else -> "当前模型断网、出错、余额不足或密钥失效时，按顺序换用备用模型。这时内容会发给备用服务商。"
                    }, style = RsType.caption, color = c.textSecondary)
                }
                Spacer(Modifier.width(12.dp))
                FailoverToggle(failoverOn) { failover.setEnabled(it) }
            }
            if (failoverOn && officialId in backups)
                RelatedSetting("换用官方整理服务会使用额度，可在这里关闭兜底", SettingsPage.Credits)
            else if (failoverOn && active != officialId && official != null && !creditFallback)
                RelatedSetting("官方整理服务要打开兜底才会当备用", SettingsPage.Credits)
            lastOfficial?.let { event ->
                Text(event.label() + "，查看额度明细 ›", style = RsType.caption, color = c.warning,
                    modifier = Modifier.springClick { CreditsNav.openLedger() }.padding(vertical = 6.dp))
            }
            if (failoverOn) lastSwitch?.takeIf { it.at != lastOfficial?.at }?.let { s ->
                val time = java.time.Instant.ofEpochMilli(s.at).atZone(java.time.ZoneId.systemDefault())
                    .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
                Text("$time ${s.feature}由 ${s.actualModel} 生成（${s.reason}）", style = RsType.caption,
                    color = c.warning, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(bottom = 4.dp))
            }
        }
        Spacer(Modifier.height(6.dp))
        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.accentSoft).springClick { adding = true }.padding(vertical = 12.dp),
            contentAlignment = Alignment.Center) {
            Text("＋ 添加服务商", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.accent)
        }
        if (checker != null && balance?.supported == true) Row(Modifier.fillMaxWidth().springClick { editingLine = true }.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("余额提醒", style = RsType.subhead, color = c.textSecondary, modifier = Modifier.weight(1f))
            Text(if (threshold > 0) "低于 ¥%.0f 时提醒 ›".format(threshold) else "不提醒 ›", style = RsType.subhead, color = c.text)
        }
        Text("密钥分开保存在手机安全区里，不会显示。", style = RsType.caption, color = c.textTertiary, modifier = Modifier.padding(top = 8.dp))
    }
    if (editingLine && checker != null) ThresholdSheet(threshold, { checker.setThreshold(it); editingLine = false }) { editingLine = false }
    if (adding) AddProviderSheet(providers, onPicked = { t -> adding = false; editing = draft(t) }) { adding = false }
    consent?.let { list ->
        app.resound.ui.official.ConsentSheet(list, onAgree = {
            officialSettings?.consentProcessors(list.revision); consent = null; providers.activate(officialId)
        }, onDismiss = { consent = null })
    }
    editing?.let { p -> ProviderSheet(providers, p, isNew = saved.none { it.id == p.id }, isActive = p.id == active) { editing = null } }
}

/** 模板转成一条待保存的服务商（id 为空串表示新建） */
private fun draft(t: ProviderTemplate?): SavedProvider = if (t == null) SavedProvider("", null, "自定义", "", "", false)
    else SavedProvider("", t.id, t.name, t.baseUrl, t.models.firstOrNull().orEmpty(), false, t.balance?.url.orEmpty(), t.balance?.path.orEmpty())

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddProviderSheet(providers: LlmProviders, onPicked: (ProviderTemplate?) -> Unit, onDismiss: () -> Unit) {
    val c = Rs.colors
    RsSheet("添加服务商", "选一家，地址、模型、余额查询都已填好，粘贴密钥就能用。", onDismiss = onDismiss) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            providers.templates.forEach { t ->
                Text(t.name, style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.text,
                    modifier = Modifier.clip(CircleShape).background(c.fill).springClick { onPicked(t) }.padding(horizontal = 14.dp, vertical = 9.dp))
            }
            Text("自己填写", style = RsType.subhead.copy(fontWeight = FontWeight.Medium), color = c.accent,
                modifier = Modifier.clip(CircleShape).background(c.accentSoft).springClick { onPicked(null) }.padding(horizontal = 14.dp, vertical = 9.dp))
        }
        Text("“自己填写”适合其他兼容 OpenAI 接口的服务，或自己部署的模型。", style = RsType.caption, color = c.textTertiary)
    }
}

/** 新建或编辑一家：模型胶囊（可自填）、密钥、测试、保存；编辑时可删（当前在用的先切换再删） */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProviderSheet(providers: LlmProviders, p: SavedProvider, isNew: Boolean, isActive: Boolean, onDismiss: () -> Unit) {
    val c = Rs.colors
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val template = providers.templates.firstOrNull { it.id == p.templateId }
    val custom = template == null
    var name by remember { mutableStateOf(p.name) }
    var baseUrl by remember { mutableStateOf(p.baseUrl) }
    var workspace by remember { mutableStateOf("") }
    var model by remember { mutableStateOf(p.model) }
    var key by remember { mutableStateOf("") }
    var otherModel by remember { mutableStateOf(template != null && p.model.isNotBlank() && p.model !in template.models) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Result<String>?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var fetching by remember { mutableStateOf(false) }
    var balanceUrl by remember { mutableStateOf(p.balanceUrl) }
    var balancePath by remember { mutableStateOf(p.balancePath) }
    var balanceOpen by remember { mutableStateOf(false) }
    var balanceTest by remember { mutableStateOf<Result<app.resound.usage.LlmBalance>?>(null) }
    var fetched by remember { mutableStateOf<List<String>?>(null) }
    // 卡 116：自定义请求头按已保存服务的 id 存；新加的服务保存后才有 id
    val settings = if (app.resound.AppGraph.isMemoryReady) app.resound.AppGraph.digestSettings else null
    val headers = rememberHeaderRows { if (p.id.isNotBlank() && settings != null) settings.headers(p.id) else emptyList() }
    val headerAuth = headers.any { it.name.equals("authorization", true) && it.value.isNotBlank() }
    val needsWorkspace = baseUrl.contains(WORKSPACE)
    val url = if (needsWorkspace) baseUrl.replace(WORKSPACE, workspace.trim()) else baseUrl.trim()
    val ready = url.isNotBlank() && model.isNotBlank() && (!needsWorkspace || workspace.isNotBlank()) && (p.hasKey || key.isNotBlank() || custom || headerAuth)
    val keyArg = key.trim().ifBlank { null }
    RsSheet(if (isNew) "添加 ${p.name}" else p.name, template?.note, onDismiss = { if (!busy) onDismiss() }) {
        if (custom) {
            SheetInput(name, "名称，如 我的本地模型") { name = it }
            SheetInput(baseUrl, "接口地址，如 https://…/v1") { baseUrl = it.trim(); result = null }
        }
        if (needsWorkspace) SheetInput(workspace, "工作空间 ID（在控制台的工作空间页面）") { workspace = it.trim(); result = null }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("模型", style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = c.textTertiary, modifier = Modifier.weight(1f))
            // 拉取这家服务商的全部模型（要地址和密钥），从列表里点选
            val canFetch = url.isNotBlank() && (!needsWorkspace || workspace.isNotBlank()) && (p.hasKey || key.isNotBlank() || custom || headerAuth) && !fetching
            Text(if (fetching) "拉取中…" else "拉取模型", style = RsType.caption.copy(fontWeight = FontWeight.Medium),
                color = if (canFetch) c.accent else c.textTertiary,
                modifier = Modifier.clip(CircleShape).background(if (canFetch) c.accentSoft else c.fill).springClick {
                    if (!canFetch) return@springClick
                    fetching = true
                    scope.launch { fetched = providers.models(p.id.ifBlank { null }, url, keyArg); fetching = false }
                }.padding(horizontal = 10.dp, vertical = 4.dp))
        }
        if (template != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            template.models.forEachIndexed { i, m ->
                val on = !otherModel && m == model
                Text(m + if (i == 0) " · 推荐" else "", style = RsType.subhead, color = if (on) c.onSelected else c.textSecondary,
                    modifier = Modifier.clip(CircleShape).background(if (on) c.selected else c.fill).springClick { model = m; otherModel = false; result = null }
                        .padding(horizontal = 12.dp, vertical = 8.dp))
            }
            Text("其他", style = RsType.subhead, color = if (otherModel) c.onSelected else c.textSecondary,
                modifier = Modifier.clip(CircleShape).background(if (otherModel) c.selected else c.fill).springClick { otherModel = true; model = ""; result = null }
                    .padding(horizontal = 12.dp, vertical = 8.dp))
        }
        if (custom || otherModel) SheetInput(model, "模型名，如 deepseek-flash") { model = it.trim(); result = null }
        fetched?.let { list ->
            if (list.isEmpty()) Text("没拉到模型列表，可以手动填写", style = RsType.caption, color = c.textTertiary)
            else Column(Modifier.fillMaxWidth().heightIn(max = 220.dp).clip(RoundedCornerShape(14.dp)).background(c.fill)
                .verticalScroll(rememberScrollState())) {
                list.forEach { m ->
                    val on = m == model
                    Text(m, style = RsType.subhead, color = if (on) c.accent else c.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().springClick {
                            model = m; result = null
                            otherModel = template != null && m !in template.models
                        }.padding(horizontal = 14.dp, vertical = 10.dp))
                }
            }
        }
        SheetInput(key, if (p.hasKey) "已填写密钥（不改就留空）" else "粘贴 API Key") { key = it.trim(); result = null }
        template?.keyUrl?.let { link ->
            Text("去申请密钥 ›", style = RsType.subhead, color = c.accent, modifier = Modifier.springClick {
                runCatching { context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(link))) }
            })
        }
        // 余额查询（可选）：内置几家已填好；其他服务商可以自己填接口地址和字段
        Text(if (balanceUrl.isBlank()) "余额查询（可选）›" else if (balanceOpen) "余额查询 ⌄" else "余额查询：已配置 ›", style = RsType.subhead, color = c.accent,
            modifier = Modifier.springClick { balanceOpen = !balanceOpen })
        if (balanceOpen) {
            SheetInput(balanceUrl, "余额接口地址，如 https://…/user/balance") { balanceUrl = it.trim(); balanceTest = null }
            SheetInput(balancePath, "余额字段，如 data.totalBalance") { balancePath = it.trim(); balanceTest = null }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("用同一把密钥查；位置用点隔开，数组写序号。清空两项就不查。", style = RsType.caption, color = c.textTertiary, modifier = Modifier.weight(1f))
                val checker = if (app.resound.AppGraph.isLlmBalanceReady) app.resound.AppGraph.llmBalance else null
                if (checker != null && balanceUrl.isNotBlank() && balancePath.isNotBlank()) SmallChip("测试") {
                    scope.launch { balanceTest = checker.test(balanceUrl, balancePath) }
                }
            }
            balanceTest?.let { r -> Text(r.fold({ "查到了：" + money(it.total, it.currency) }, { it.message ?: "没查到" }), style = RsType.caption,
                color = if (r.isSuccess) c.good else c.critical) }
        }
        HeadersEditor(headers) { result = null }
        result?.let { r -> Text(r.fold({ it }, { it.message ?: "没连上" }), style = RsType.subhead, color = if (r.isSuccess) c.good else c.critical) }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ActionButton(if (busy && result == null) "测试中…" else "测试连接", ActionKind.Secondary, Modifier.weight(1f), enabled = !busy && ready) {
                busy = true; result = null
                scope.launch { result = providers.test(p.id.ifBlank { null }, url, model, keyArg); busy = false }
            }
            ActionButton(if (isNew) "保存" else "保存修改", ActionKind.Primary, Modifier.weight(1f), enabled = !busy && ready) {
                busy = true
                scope.launch {
                    runCatching {
                        // 先校验请求头再存服务，免得服务存了、头没存，改完再点保存又多出一个
                        app.resound.digest.validateHeaders(headers.entries())
                        val id = providers.save(p.id.ifBlank { null }, p.templateId, name.trim().ifBlank { p.name }, url, model, keyArg, balanceUrl, balancePath)
                        // 请求头不合法时底层抛出带原因的异常，留在面板里显示
                        settings?.saveHeaders(id, headers.entries())
                    }.onSuccess { onDismiss() }.onFailure { result = Result.failure(it) }
                    busy = false
                }
            }
        }
        if (!isNew) {
            if (isActive) Text("这是当前在用的，先切换到别的再删除。", style = RsType.caption, color = c.textTertiary)
            else ActionButton(if (confirmDelete) "确定删除？再点一次" else "删除这个服务商", ActionKind.Danger) {
                if (!confirmDelete) { confirmDelete = true; return@ActionButton }
                providers.delete(p.id); onDismiss()
            }
        }
    }
}

@Composable
private fun SmallChip(text: String, onClick: () -> Unit) {
    val c = Rs.colors
    Text(text, style = RsType.caption.copy(fontWeight = FontWeight.Medium), color = c.accent,
        modifier = Modifier.clip(CircleShape).background(c.accentSoft).springClick(onClick).padding(horizontal = 10.dp, vertical = 5.dp))
}

@Composable
private fun FailoverToggle(on: Boolean, onChange: (Boolean) -> Unit) = app.resound.ui.verify.RsToggle(on, onChange)
