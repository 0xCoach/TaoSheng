package app.resound.official

import android.content.Context
import android.provider.Settings
import app.resound.diagnostics.ServiceDiagnostics
import app.resound.AppGraph
import app.resound.link.installAgentLink
import app.resound.link.spareHttp
import app.resound.feedback.installFeedback
import app.resound.BuildConfig
import app.resound.ResoundApp
import app.resound.diagnostics.LlmDiagnostics
import app.resound.diagnostics.SupportFeature
import app.resound.net.*
import app.resound.notice.verifyRemoteFile
import app.resound.notice.observeAccount
import io.ktor.client.statement.*
import io.ktor.utils.io.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

private val sources = listOf(
    "https://www.taosheng.app/official-service.json",
    "https://modelscope.cn/models/OpenRecode/TaoSheng-releases/resolve/master/official-service.json",
)

private class AndroidOfficialSnapshots(private val prefs: android.content.SharedPreferences) : OfficialSnapshots {
    override fun load(key: String): String? = prefs.getString(key, null)
    override fun save(key: String, value: String?) = prefs.edit().putString(key, value).apply()
}

internal fun ResoundApp.installOfficialModule() {
    val prefs = getSharedPreferences("official-config", Context.MODE_PRIVATE)
    val settings = AndroidOfficialSettings(getSharedPreferences("official-settings", Context.MODE_PRIVATE))
    val diagnostics = LlmDiagnostics(this)
    // 发现文件允许托管站点重定向。带设备签名、恢复码的 API 请求固定发往已选地址。
    val identity = AndroidOfficialIdentity(
        getSharedPreferences("official-device", Context.MODE_PRIVATE), AndroidOfficialKeys(this),
        { Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) },
        ServiceDiagnostics(this)::recordIdentity, recovery,
    )
    val apiHttp = defaultAndroidHttp.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).addInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if ("/v1/strategy/" !in chain.request().url.encodedPath) {
                officialStrategies.officialResponse(response.header("X-TS-Strategy-Manifest")?.toLongOrNull())
            }
            response
        }.build()
    val chatHttp = apiHttp.newBuilder().readTimeout(180, TimeUnit.SECONDS).callTimeout(200, TimeUnit.SECONDS).build()
    val audioHttp = apiHttp.newBuilder().writeTimeout(Duration.ofMinutes(2))
        .readTimeout(Duration.ofMinutes(4)).callTimeout(Duration.ofMinutes(6)).build()
    suspend fun download(url: String, max: Int): ByteArray =
        androidNetwork(defaultAndroidHttp).consume(url, emptyList()) { response ->
            require(response.status.value == 200)
            val channel = response.bodyAsChannel()
            val buffer = ByteArray(max + 1)
            var size = 0
            while (size < buffer.size) {
                val n = channel.readAvailable(buffer, size, buffer.size - size)
                if (n < 0) break
                size += n
            }
            require(size in 1..max)
            buffer.copyOf(size)
        }
    val discovery = OfficialDiscovery(sources, { url ->
        SignedConfig(download(url, 64 * 1024), download("$url.sig", 128))
    }, { bytes, sig -> verifyRemoteFile(this, bytes, sig) }, {
        prefs.getString("signed", null)?.split('.')?.let { (json, sig) ->
            SignedConfig(Base64.getDecoder().decode(json), Base64.getDecoder().decode(sig))
        }
    }, { signed ->
        val encoder = Base64.getEncoder()
        val pair = encoder.encodeToString(signed.bytes) + "." + encoder.encodeToString(signed.signature)
        check(prefs.edit().putString("signed", pair).commit())
    }, BuildConfig.OFFICIAL_API.takeIf { BuildConfig.DEBUG && it.isNotBlank() }?.let(OfficialConfig::direct))
    val requests = OfficialRequests(OfficialHttpTransport(chatClient = { androidNetwork(chatHttp) }) { androidNetwork(apiHttp) },
        identity, System::currentTimeMillis, { settings.consentedProcessorsRevision.value },
        audioTransport = OfficialAudioHttpTransport { androidNetwork(audioHttp) },
        language = { java.util.Locale.getDefault().toLanguageTag() },
        onFailure = { operation, error, ref -> diagnostics.problem(SupportFeature.official(operation), error, ref) },
        bindingStore = settings)
    val service = OfficialClient(discovery, requests, Dispatchers.IO, BuildConfig.VERSION_CODE,
        runNames = AndroidRunNames(getSharedPreferences("official-run-names", Context.MODE_PRIVATE)),
        snapshots = AndroidOfficialSnapshots(getSharedPreferences("official-snapshots", Context.MODE_PRIVATE))) {
        val end = System.currentTimeMillis()
        database.transcribe().recordedSpeechMillis(end - 7 * 86_400_000L, end)
    }
    officialStrategies = app.resound.official.strategy.AndroidStrategies(this, identity, { requests.registered }) { path, tag, body ->
        requests.strategy(androidNetwork(apiHttp), discovery.resolve().api, path, tag, body)
    }
    AppGraph.strategyProvider = officialStrategies.provider
    AppGraph.recordStrategyVersion = officialStrategies::recordUsed
    officialStrategies.start(this)
    AppGraph.officialSettings = settings
    AppGraph.official = service
    app.resound.notice.RemoteNotices.get(this).observeAccount(this, scope, service)
    val linkSpareHttp by lazy { spareHttp(apiHttp).callTimeout(8, TimeUnit.SECONDS).build() }
    val linkSpare = OfficialHttpTransport { androidNetwork(linkSpareHttp) }
    claw = app.resound.claw.ClawService(this) {
        val api = discovery.resolve().api
        try { requests.clawAccess(api) }
        catch (e: OfficialException) {
            if (e.error != OfficialError.Network) throw e
            requests.clawAccess(api, linkSpare)
        }
    }
    installAgentLink {
        val api = discovery.resolve().api
        try { requests.linkTicket(api) }
        catch (e: OfficialException) {
            if (e.error != OfficialError.Network) throw e
            requests.linkTicket(api, linkSpare)
        }
    }
    installFeedback({ requests.registered }) { path, payload -> requests.feedback(discovery.resolve().api, path, payload) }
    scope.launch {
        service.wallet.mapNotNull { it?.supportId }.distinctUntilChanged().collect(settings::rememberSupportId)
    }
    val gatePrefs = getSharedPreferences("official-credit-gate", Context.MODE_PRIVATE)
    val gate = CreditGate(service.wallet, { service.refreshWallet() }, object : CreditGateStore {
        override fun load() = gatePrefs.getString("state", null)
        override fun save(value: String) = gatePrefs.edit().putString("state", value).apply()
    }, System::currentTimeMillis)
    AppGraph.creditAlerts = CreditAlerts(service, gate, CreditBacklog(gatePrefs, gate,
        balance = { service.wallet.value?.totalMillicredits },
        minutesPerCredit = {
            val catalog = service.catalog.value ?: service.lastCatalog
            service.usageEstimate()?.minutesPerCredit ?: catalog?.storefront?.digestMinutesPerCredit
                ?: catalog?.minutesPerCredit?.get(OfficialFeature.Digest)?.toDouble()
        }), gatePrefs, counts = { from, to ->
            val zone = ZoneId.systemDefault()
            val start = from.atStartOfDay(zone).toInstant().toEpochMilli()
            val end = to.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            Triple(database.transcribe().recordedSpeechMillis(start, end), database.memory().eventCount(start, end), database.memory().todoCount(start, end))
        }, waiting = { database.memory().undigestedLines() })
    AppGraph.officialLlm = OfficialLlm(service, requests, settings, Dispatchers.IO, System::currentTimeMillis,
        experienceChannel = true, socketTimedOut = {
            it is SocketTimeoutException || (it is InterruptedIOException && it.message == "timeout")
        }, credits = gate) { UUID.randomUUID().toString() }
    AppGraph.officialCloudAsr = OfficialCloudAsr(service, settings, System::currentTimeMillis) { millis ->
        val zone = ZoneId.systemDefault()
        val date = Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()
        date.atStartOfDay(zone).toInstant().toEpochMilli() until date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    }
    scope.launch {
        try { service.refreshDiscovery(); service.refreshCatalog() } catch (_: OfficialException) { /* 打开额度页时可再次获取；首页公告随目录一起到 */ }
    }
}
