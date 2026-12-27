package app.resound.official

import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.ceil

class OfficialClient(
    private val discovery: OfficialDiscovery, private val requests: OfficialRequests,
    private val dispatcher: CoroutineDispatcher, private val version: Int, internal val runNames: RunNameStore? = null,
    private val snapshots: OfficialSnapshots? = null,
    private val recentSpeechMillis: suspend () -> Long,
) : OfficialService {
    // 存的内容读不出来（如版本变化）就当没有
    private fun <T> snapshot(key: String, read: (JsonObject) -> T): T? =
        runCatching { snapshots?.load(key)?.let { read(Json.parseToJsonElement(it).jsonObject) } }.getOrNull()
    private fun keep(key: String, value: JsonElement?) { runCatching { snapshots?.save(key, value?.toString()) } }
    override val lastWallet: Wallet? get() = wallet.value ?: if (removed.value) null else snapshot("wallet") { parseWallet(it) }
    override val lastCatalog: Catalog? get() = catalog.value ?: snapshot("catalog") { o ->
        val purchase = o["purchase"]?.jsonPrimitive?.boolean == true
        payable(parseCatalog(o.getValue("catalog").jsonObject), purchase)
    }
    private fun payable(c: Catalog, purchase: Boolean) =
        c.copy(payments = c.payments.filterTo(mutableSetOf()) { it == PaymentKind.Redeem || purchase })

    private val balance = MutableStateFlow<Wallet?>(null)
    override val wallet = balance.asStateFlow()
    private val products = MutableStateFlow<Catalog?>(null)
    override val catalog = products.asStateFlow()
    private val discoveryUsable = MutableStateFlow(false)
    private val online = MutableStateFlow(false)
    override val available = online.asStateFlow()
    override val registered: Boolean get() = requests.registered
    override val identityIssue = requests.identityIssue
    private val recoveryLock = Mutex()
    private val pollLock = Mutex()
    private var pendingBinding = requests.bindingStore?.pendingBinding()
    private val bindingState = MutableStateFlow<BindingState>(pendingBinding?.let {
        BindingState.Waiting(it.bindId, null, it.expiresAt, null)
    } ?: BindingState.Idle)
    override val binding = bindingState.asStateFlow()
    override val removed = requests.removed
    override val savedRecovery = requests.recovery?.saved ?: MutableStateFlow(SavedRecovery()).asStateFlow()
    override suspend fun dismissFoundRecovery() = operation {
        recoveryLock.withLock { requests.recovery?.dismiss() }
        Unit
    }

    /** null 表示服务发现尚未完成。成功发现后，缺省的用途可用。 */
    private val blockers = MutableStateFlow<Map<OfficialPurpose, OfficialError>?>(null)
    val featureBlockers = blockers.asStateFlow()

    private suspend fun <T> operation(block: suspend () -> T): T = try { withContext(dispatcher) { block() } }
    catch (e: CancellationException) { throw e }
    catch (e: OfficialAsrDeclined) { throw e }
    catch (e: OfficialException) {
        online.value = discoveryUsable.value && e.error !in setOf(OfficialError.Network, OfficialError.FeatureDisabled, OfficialError.UpdateRequired)
        throw e
    } catch (_: Exception) { throw OfficialException(OfficialError.Unknown) }

    private fun usable(config: OfficialConfig) = version >= config.minVersionCode && config.switches.values.any { it }

    internal fun featureBlocker(config: OfficialConfig, feature: OfficialPurpose): OfficialError? = when {
        version < config.minVersionCode -> OfficialError.UpdateRequired
        config.switches[feature.wire] != true -> OfficialError.FeatureDisabled
        else -> null
    }

    internal suspend fun resolveConfig(refresh: Boolean = false): OfficialConfig {
        val config = try { discovery.resolve(refresh) } catch (e: OfficialException) {
            blockers.value = OfficialPurpose.all.associateWith { e.error }
            throw e
        }
        blockers.value = buildMap {
            for (feature in OfficialPurpose.all) {
                featureBlocker(config, feature)?.let { put(feature, it) }
            }
        }
        discoveryUsable.value = usable(config)
        return config
    }

    suspend fun refreshDiscovery() = operation {
        resolveConfig(refresh = true)
        online.value = discoveryUsable.value
    }

    private suspend fun <T> call(path: String, body: JsonObject? = null, signed: Boolean = true,
                                 purchase: Boolean = false, read: (JsonElement, OfficialConfig) -> T): T = operation {
        val config = resolveConfig()
        if (config.minVersionCode > version) throw OfficialException(OfficialError.UpdateRequired)
        if (purchase && config.switches["purchase"] != true) throw OfficialException(OfficialError.FeatureDisabled)
        val result = requests.observe(OfficialOperation.forPath(path)) { trace ->
            read(requests.request(config.api, "/v1/$path", body, signed, trace), config)
        }
        online.value = usable(config)
        result
    }

    internal fun accept(next: Wallet): Wallet = accept(next, inheritSupportId = true)

    private fun accept(next: Wallet, inheritSupportId: Boolean): Wallet = balance.updateAndGet { old ->
        when {
            old == null -> next
            next.revision > old.revision -> next.copy(supportId = next.supportId ?: old.supportId.takeIf { inheritSupportId })
            next.revision == old.revision -> old.copy(
                supportId = next.supportId ?: old.supportId.takeIf { inheritSupportId }, features = next.features,
            )
            old.supportId == null && next.supportId != null -> old.copy(supportId = next.supportId)
            else -> old
        }
    }!!
    private fun walletResponse(json: JsonElement) =
        accept(parseWallet(json.jsonObject, previousFeatures = wallet.value?.features.orEmpty()))
    private fun fields(vararg values: Pair<String, String>) = buildJsonObject { values.forEach { put(it.first, it.second) } }

    override suspend fun startNewIdentity() = operation {
        recoveryLock.withLock {
            keep("wallet", null)
            val config = resolveConfig()
            if (config.minVersionCode > version) throw OfficialException(OfficialError.UpdateRequired)
            val removedId = requests.removedDevice
            requests.observe(OfficialOperation.Recovery) { trace ->
                requests.device(config.api, trace, onArchived = { balance.value = null }, replacedDeviceId = removedId)
            }
            if (removedId != null) {
                balance.value = null
                finishBinding(BindingState.Idle)
                requests.clearRemoved()
            }
        }
        Unit
    }

    override suspend fun bindStart(deviceName: String, forPurchase: Boolean): BindStart = operation {
        recoveryLock.withLock {
            try {
                val body = if (forPurchase) fields("deviceName" to deviceName, "intent" to "buy") else fields("deviceName" to deviceName)
                val start = call("bind/start", body) { json, _ -> json.jsonObject.bindStart() }
                saveBinding(PendingBinding(start.bindId, start.expiresAt))
                bindingState.value = BindingState.Waiting(start.bindId, start.checkCode, start.expiresAt, start.image)
                start
            } catch (e: OfficialException) {
                if (pendingBinding == null) bindingState.value = BindingState.Failed(e.error.bindingMessage())
                throw e
            }
        }
    }

    override suspend fun bindStatus(bindId: String?): BindStatus {
        val query = bindId?.let { "?bindId=${it.encodeURLParameter()}" }.orEmpty()
        return call("bind/status$query") { json, _ -> json.jsonObject.bindStatus() }
    }

    override suspend fun storeCode() = call("store/code", fields()) { json, _ -> json.jsonObject.miniProgramCode() }

    override suspend fun resumeBinding() { checkPendingBinding() }

    override suspend fun pollBinding() {
        if (!pollLock.tryLock()) return
        try {
            while (checkPendingBinding()) delay(3_000)
        } finally {
            pollLock.unlock()
        }
    }

    private suspend fun checkPendingBinding(): Boolean = operation {
        recoveryLock.withLock {
            val pending = pendingBinding ?: return@withLock false
            try {
                val reply = bindStatus(pending.bindId)
                when (reply.status) {
                    BindingStatus.Pending -> {
                        if (bindingState.value !is BindingState.Waiting) {
                            bindingState.value = BindingState.Waiting(pending.bindId, null, pending.expiresAt, null)
                        }
                        true
                    }
                    BindingStatus.Bound -> {
                        readWallet(inheritSupportId = false)
                        requests.clearRemoved()
                        finishBinding(BindingState.Bound(reply.maskedOpenid, reply.grantedCredits))
                        false
                    }
                    BindingStatus.Expired -> finishBinding(BindingState.Expired)
                    BindingStatus.Cancelled -> finishBinding(BindingState.Failed(OfficialError.BindCancelled.bindingMessage()))
                }
            } catch (e: OfficialException) {
                when (e.error) {
                    OfficialError.BindExpired -> finishBinding(BindingState.Expired)
                    OfficialError.BindCancelled -> finishBinding(BindingState.Failed(e.error.bindingMessage()))
                    else -> {
                        // 网络失败保留二维码和编号，下一次查询继续同一笔绑定。
                        if (!e.error.retryable) bindingState.value = BindingState.Failed(e.error.bindingMessage())
                        e.error.retryable
                    }
                }
            }
        }
    }

    private fun saveBinding(pending: PendingBinding?) {
        requests.bindingStore?.savePendingBinding(pending)
        pendingBinding = pending
    }

    private fun finishBinding(state: BindingState): Boolean {
        saveBinding(null)
        bindingState.value = state
        return false
    }

    override suspend fun refreshCatalog() = call("catalog", signed = false) { json, config ->
        val purchase = config.switches["purchase"] == true
        val result = payable(parseCatalog(json.jsonObject), purchase)
        keep("catalog", buildJsonObject { put("purchase", purchase); put("catalog", json) })
        result.copy(notices = (result.notices + config.notices).distinctBy { it.id }).also { products.value = it }
    }
    private suspend fun <T> readProcessors(read: (JsonObject) -> T) =
        call("processors", signed = false) { json, _ -> read(json.jsonObject) }

    override suspend fun processors() = readProcessors(::parseProcessors)

    internal data class AsrPolicy(val revision: String, val acceptsTrialCredits: Boolean)

    internal suspend fun asrPolicy() = readProcessors { json ->
        val purposes = json["trialAllowedPurposes"]?.jsonArray
        AsrPolicy(parseProcessors(json).revision, purposes == null || purposes.any { it.jsonPrimitive.content == OfficialFeature.Asr.wire })
    }
    override suspend fun trialCannotTranscribe(): Boolean {
        val known = lastWallet ?: return false
        if (known.paidTotalMillicredits > 0) return false
        // 可能刚充值，按最新余额判断
        val latest = refreshWallet()
        return latest.trialMillicredits > 0 && latest.paidTotalMillicredits <= 0 && !asrPolicy().acceptsTrialCredits
    }
    /** 只用已注册的身份读取，不从离线余额推断展示资格。 */
    suspend fun homeCards(): List<app.resound.notice.Notice> {
        if (!registered || removed.value) return emptyList()
        return call("wallet?homeCards=1") { json, _ ->
            if (json.jsonObject["kind"]?.jsonPrimitive?.content != "notices") emptyList()
            else app.resound.notice.NoticeRules.parseAccountCards(json.toString().encodeToByteArray())
        }
    }

    override suspend fun refreshWallet() = readWallet()
    private suspend fun readWallet(inheritSupportId: Boolean = true) = call("wallet") { json, _ ->
        accept(parseWallet(json.jsonObject), inheritSupportId).also { keep("wallet", json) }
    }
    override suspend fun claimTrialIfEligible(): Wallet = try {
        call("trial/claim", fields()) { json, _ -> walletResponse(json) }
    } catch (e: OfficialException) {
        if (e.error != OfficialError.TrialUnavailable) throw e
        refreshWallet()
    }

    override suspend fun trialStatus(): TrialStatus? = try {
        call("trial/status") { json, _ ->
            val o = json.jsonObject
            val credits = o.getValue("credits").jsonPrimitive.int
            TrialStatus(o.getValue("available").jsonPrimitive.boolean && credits > 0, credits)
        }
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    override suspend fun ledger(before: String?, limit: Int): LedgerPage {
        val cursor = before?.let { "&before=${it.encodeURLParameter()}" }.orEmpty()
        return call("ledger?limit=$limit$cursor") { json, _ -> parseLedgerDays(json.jsonObject, runNames) }
    }

    override suspend fun dailyUsage(days: Int) = call("usage/daily?days=$days") { json, _ ->
        parseUsage(if (json is JsonArray) json.map { it.jsonObject } else json.jsonObject.rows("days"))
    }
    override suspend fun usageEstimate(): UsageEstimate? = try {
        call("usage/estimate") { json, _ -> parseEstimate(json.jsonObject) }
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    override suspend fun asset(path: String): ByteArray {
        if (!ASSET_PATH.matches(path)) throw OfficialException(OfficialError.FeatureDisabled)
        val config = resolveConfig()
        return requests.observe(OfficialOperation.Asset) { trace -> requests.bytes(config.api, path, trace) }
    }
    override suspend fun redeem(code: String) = call("redeem", fields("code" to code)) { json, _ -> walletResponse(json) }
    override suspend fun createOrder(productId: String, kind: PaymentKind) =
        call("orders", fields("productId" to productId, "channel" to kind.wire, "kind" to kind.wire), purchase = true) { json, _ -> parseOrder(json.jsonObject) }
    override suspend fun orderState(orderId: String) =
        call("orders/${orderId.encodeURLParameter()}") { json, _ -> parseOrder(json.jsonObject) }
    private suspend fun <T> recover(input: String?, read: (JsonObject, String) -> T): T = operation {
        recoveryLock.withLock {
            val config = resolveConfig()
            if (config.minVersionCode > version) throw OfficialException(OfficialError.UpdateRequired)
            requests.observe(OfficialOperation.Recovery) { trace ->
                requests.recover(config.api, input, trace, read)
            }.also { online.value = usable(config) }
        }
    }

    override suspend fun createRecoveryCode() = recover(null) { _, code -> code }
    override suspend fun restore(code: String) = recover(code) { json, next -> keep("wallet", null); walletResponse(json) to next }
    override suspend fun estimateDailyAsrCredits(): Int = operation {
        val minutes = (catalog.value ?: refreshCatalog()).minutesPerCredit[OfficialFeature.Asr]
        if (minutes == null || minutes <= 0) throw OfficialException(OfficialError.FeatureDisabled)
        ceil(recentSpeechMillis() / (7.0 * 60_000 * minutes)).toInt()
    }

    internal suspend fun asrConfig(): OfficialConfig = operation {
        val config = discovery.resolve()
        if (config.minVersionCode > version) throw OfficialException(OfficialError.UpdateRequired)
        if (config.switches[OfficialFeature.Asr.wire] != true) throw OfficialException(OfficialError.FeatureDisabled)
        config
    }

    internal suspend fun recognizeAsr(request: OfficialAsrRequest, audio: ByteArray, revision: String, at: Long, run: LedgerRun,
                                      checkAllowed: () -> Unit) = operation {
        val config = asrConfig()
        val reply = requests.observe(OfficialOperation.Asr) { trace ->
            val json = requests.postAudio(config.api, request.path(), audio, revision, run, trace, checkAllowed)
            parseOfficialAsr(json, request, at, wallet.value, ::accept)
        }
        online.value = usable(config)
        reply
    }

    /** 流水按服务端顺序从新到旧，按设备当天的 Unix 毫秒范围核算。 */
    internal suspend fun asrChargedOn(day: LongRange, stopAbove: Long): Long {
        val pageSize = 100
        var before: String? = null
        var charged = 0L
        while (true) {
            val query = before?.let { "&before=${it.encodeURLParameter()}" }.orEmpty()
            val page = call("wallet?limit=$pageSize$query") { json, _ -> parseLedger(json.jsonObject) }
            for (row in page) {
                if (row.at < day.first) return charged
                if (row.at in day && row.feature == OfficialFeature.Asr && row.kind == LedgerKind.Charge && row.deltaMillicredits < 0) {
                    val debit = -row.deltaMillicredits.coerceAtLeast(-Long.MAX_VALUE)
                    if (debit > stopAbove - charged) return stopAbove + 1
                    charged += debit
                }
            }
            if (page.size < pageSize) return charged
            val next = page.last().id
            if (next == before) throw OfficialException(OfficialError.Unknown)
            before = next
        }
    }
}
