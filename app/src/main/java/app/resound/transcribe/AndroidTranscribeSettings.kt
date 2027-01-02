package app.resound.transcribe

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import app.resound.diagnostics.FailureNotes
import app.resound.diagnostics.DiagnosticService
import app.resound.diagnostics.ServiceDiagnostics
import app.resound.diagnostics.connectionResult
import app.resound.digest.HeaderEntry
import app.resound.digest.ServiceHeaders
import app.resound.transcribe.local.LocalAsrLanguage
import app.resound.transcribe.local.LocalBackend
import app.resound.transcribe.local.LocalEngine
import app.resound.transcribe.local.LocalFacts
import app.resound.transcribe.local.LocalModels
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val DOUBAO_FALLBACK_PREFERENCE = "doubaoFallback"

class AndroidTranscribeSettings internal constructor(private val context: Context, private val headerStore: ServiceHeaders,
    private val suppliedSecret: SecretKey? = null) : TranscribeSettings {
    constructor(context: Context) : this(context, ServiceHeaders(context, transcription = true))
    override fun headers(presetId: String) = headerStore.headers(presetId)
    @Synchronized override fun saveHeaders(presetId: String, headers: List<HeaderEntry>) {
        require(TranscribeSource.entries.any { it.name == presetId }) { "转写服务不存在" }
        require(presetId != TranscribeSource.OfficialCloud.name) { "官方转写服务使用设备签名" }
        headerStore.save(presetId, headers)
        if (presetId == TranscribeSource.Custom.name) customSettings.invalidateAll()
        refreshReady(); onChanged()
    }
    private val serviceDiagnostics = ServiceDiagnostics(context)
    internal fun customDiagnosticService() = DiagnosticService.customAsr(customApi.value)
    private fun diagnosticService(source: TranscribeSource, plan: Boolean, api: CustomAsrApi) = when (source) {
        TranscribeSource.Doubao -> DiagnosticService.doubao(plan)
        TranscribeSource.Custom -> DiagnosticService.customAsr(api)
        else -> null
    }
    fun latestConclusion(source: TranscribeSource, plan: Boolean = doubaoPlan.value, api: CustomAsrApi = customApi.value) =
        diagnosticService(source, plan, api)?.let(serviceDiagnostics::latestConclusion)
    fun observeConclusion(source: TranscribeSource, plan: Boolean = doubaoPlan.value, api: CustomAsrApi = customApi.value) =
        diagnosticService(source, plan, api)?.let(serviceDiagnostics::observeConclusion) ?: kotlinx.coroutines.flow.flowOf(null)

    private val formatPrefs = context.getSharedPreferences("custom-asr-formats", Context.MODE_PRIVATE)
    internal fun customFormats(endpoint: String, model: String, mode: CustomEndpointMode) = app.resound.net.CustomAsrFormats(
        ::keyFingerprint,
        { key -> if (formatPrefs.contains(key)) formatPrefs.getLong(key, 0) else null },
        { key, at ->
            // 设置已改变时，旧请求不能重新写入过期结论。
            if (customApi.value == CustomAsrApi.OpenAi && customSpeakerFormat.value == CustomSpeakerFormat.Auto &&
                customEndpoint == endpoint && customModel == model && customEndpointMode == mode)
                formatPrefs.edit().putLong(key, at).apply()
        }, System::currentTimeMillis,
    )
    private val localPrefs = context.getSharedPreferences("local-asr", Context.MODE_PRIVATE)
    private val prefs = context.getSharedPreferences("transcribe", Context.MODE_PRIVATE)
    /** #52：豆包接入方式。true = 火山方舟 Agent Plan（套餐专属地址与 Key），Key 与普通 API 分开存 */
    private val _plan = MutableStateFlow(prefs.getBoolean("doubaoPlan", false))
    val doubaoPlan = _plan.asStateFlow()
    fun setDoubaoPlan(on: Boolean) {
        check(prefs.edit().putBoolean("doubaoPlan", on).commit()) { "保存失败，请重试" }
        _plan.value = on
        refreshReady(); onChanged()
    }
    private val localPolicies = listOf(TranscribeSource.Doubao, TranscribeSource.Custom).associateWith {
        MutableStateFlow(prefs.getBoolean("useLocal.${it.name}", true))
    }
    fun localPolicy(source: TranscribeSource): StateFlow<Boolean> = localPolicies.getValue(source).asStateFlow()
    internal fun allowsLocal(source: TranscribeSource) = localPolicies[source]?.value == true
    fun setLocalPolicy(source: TranscribeSource, enabled: Boolean) {
        val policy = localPolicies.getValue(source)
        if (enabled == policy.value) return
        check(prefs.edit().putBoolean("useLocal.${source.name}", enabled).commit()) { "保存失败，请重试" }
        policy.value = enabled
        onChanged()
    }

    private val fallbackEnabled = MutableStateFlow(prefs.getBoolean(DOUBAO_FALLBACK_PREFERENCE, false))
    val doubaoFallback = fallbackEnabled.asStateFlow()

    fun setDoubaoFallback(on: Boolean) {
        val saved = prefs.edit().putBoolean(DOUBAO_FALLBACK_PREFERENCE, on).commit()
        check(saved) { "保存失败，请重试" }
        fallbackEnabled.value = on
        onChanged()
    }

    internal fun hasCustomFallbackTarget() = customEndpoint.isNotBlank() && customModel.isNotBlank()

    /** 无凭据的自建服务可以返回空字符串；缺配置或读取失败返回 null。 */
    internal fun customFallbackCredential(): String? {
        if (!hasCustomFallbackTarget()) return null
        return try {
            credential(TranscribeSource.Custom)
        } catch (error: Throwable) {
            FailureNotes.record("transcribe/customFallbackKey", error)
            null
        }
    }

    private fun keyFieldFor(source: TranscribeSource) = when {
        source == TranscribeSource.Custom -> CustomAsrSettings.keyField(customApi.value)
        _plan.value -> "planEncryptedKey"
        else -> "encryptedKey"
    }
    private fun writeCustomFields(api: CustomAsrApi, endpoint: String, model: String, mode: CustomEndpointMode,
                                  encrypted: String? = null) {
        val qwen = api == CustomAsrApi.Qwen
        val addressField = if (qwen) "qwenEndpoint" else "endpoint"
        val modelField = if (qwen) "qwenModel" else "model"
        val modeField = if (qwen) "qwenEndpointMode" else "endpointMode"
        val different = prefs.getString(addressField, "") != endpoint || prefs.getString(modelField, "") != model ||
            prefs.getString(modeField, CustomEndpointMode.Auto.storedValue) != mode.storedValue
        val edit = prefs.edit().putString(addressField, endpoint).putString(modelField, model).putString(modeField, mode.storedValue)
        if (encrypted != null) edit.putString(CustomAsrSettings.keyField(api), encrypted)
        check(edit.commit()) { "保存失败，请重试" }
        if (!qwen && different) formatPrefs.edit().clear().commit()
    }
    private val customSettings: CustomAsrSettings = CustomAsrSettings(prefs::getString, prefs::getBoolean,
        { key, value -> check(prefs.edit().putString(key, value).commit()) { "保存失败，请重试" } },
        { key, value -> check(prefs.edit().putBoolean(key, value).commit()) { "保存失败，请重试" } },
        { api, endpoint, model, mode -> writeCustomFields(api, endpoint, model, mode) }, ::validateEndpoint,
        { api -> !prefs.getString(CustomAsrSettings.keyField(api), null).isNullOrBlank() ||
            runCatching { headers(TranscribeSource.Custom.name).any { it.value.isNotBlank() } }.getOrDefault(false) },
        { refreshReady(); onChanged() },
        { api -> verifiedPrefs.getString(api.name, null)?.split('|', limit = 2)?.takeIf { it.size == 2 && it[1] == verifiedFingerprint(api) }
            ?.let { saved -> CustomCapability.entries.firstOrNull { it.name == saved[0] } } },
        { api, capability -> verifiedPrefs.edit().apply {
            if (capability == null) remove(api.name) else putString(api.name, "${capability.name}|${verifiedFingerprint(api)}") }.apply() })
    /** 卡 212：测试通过的结论按配置指纹存本机，不备份；换配置、换密钥、恢复到新手机都会读回“未验证”。 */
    private val verifiedPrefs get() = context.getSharedPreferences("custom-asr-verified", Context.MODE_PRIVATE)
    private fun verifiedFingerprint(api: CustomAsrApi): String = runCatching {
        val qwen = api == CustomAsrApi.Qwen
        val parts = listOf(prefs.getString(if (qwen) "qwenEndpoint" else "endpoint", CustomAsrSettings.QWEN_ENDPOINT.takeIf { qwen } ?: "").orEmpty(),
            prefs.getString(if (qwen) "qwenModel" else "model", CustomAsrSettings.QWEN_MODEL.takeIf { qwen } ?: "").orEmpty(),
            if (qwen) CustomEndpointMode.Full.storedValue else prefs.getString("endpointMode", CustomEndpointMode.Auto.storedValue).orEmpty(),
            if (qwen) "" else prefs.getString("customSpeakerFormat", CustomSpeakerFormat.Auto.name).orEmpty(),
            prefs.getString(CustomAsrSettings.keyField(api), "").orEmpty(),
            org.json.JSONArray(headers(TranscribeSource.Custom.name).map { listOf(it.name, it.value) }).toString())
        keyFingerprint(parts.joinToString("\u0000"))
    }.getOrDefault("")
    val customApi get() = customSettings.api
    val customSpeakerFormat get() = customSettings.speakerFormat
    val customKeyState get() = customSettings.keyState
    val customCapability get() = customSettings.capability
    @Synchronized fun setCustomApi(api: CustomAsrApi) = customSettings.setApi(api)
    fun setCustomSpeakerFormat(format: CustomSpeakerFormat) = customSettings.setSpeakerFormat(format)
    private val preferences = TranscribePreferenceStore(prefs::getString, prefs::getBoolean, prefs::getInt, prefs::contains,
        { key, value -> prefs.edit().putString(key, value).commit() },
        { key, value -> prefs.edit().putBoolean(key, value).commit() },
        { key, value -> prefs.edit().putInt(key, value).commit() }, localPrefs::getString,
        { key, value -> localPrefs.edit().putString(key, value).apply() },
        { localPrefs.edit().remove("npuCheck").apply() },
        ::sourceChanged, ::refreshReady, { prefs.contains("encryptedKey") || prefs.contains("planEncryptedKey") })
    val source get() = preferences.source
    internal var cloudAsrEnabled: () -> Boolean = { false }
    internal var hasQueuedOfficialAsr: () -> Boolean = { false }
    internal val queueSource get() = if (cloudAsrEnabled()) TranscribeSource.OfficialCloud else source.value
    internal val queueReady get() = queueSource == TranscribeSource.OfficialCloud || ready.value || hasQueuedOfficialAsr()
    internal val offlineSource get() = queueSource.canRunOffline || hasQueuedOfficialAsr()
    internal val queueCanRunOffline get() = offlineSource ||
        (allowsLocal(queueSource) && ready(TranscribeSource.Local))
    val backend get() = preferences.backend
    val language get() = preferences.language
    val modelRevision get() = preferences.modelRevision
    val customEndpoint get() = customSettings.endpoint
    val customModel get() = customSettings.model
    val endpointMode get() = customSettings.endpointMode
    val customEndpointMode get() = customSettings.endpointMode.value
    val customPrompt get() = customSettings.customPrompt
    fun setLanguage(value: LocalAsrLanguage) = preferences.setLanguage(value)
    fun npuCheck(key: String) = preferences.npuCheck(key)
    fun recordNpuCheck(key: String, ok: Boolean) {
        preferences.recordNpuCheck(key, ok)
        refreshLocal(localFacts())
    }
    fun setCustomPrompt(on: Boolean) = customSettings.setPrompt(on)
    private val _ready = MutableStateFlow(false)
    override val ready = _ready.asStateFlow()
    // 保留各请求自己的进度，结束时只清除本次的提示。
    private data class LocalStatus(val idle: String, val requests: Map<Any, String> = emptyMap()) {
        val text get() = requests.values.lastOrNull() ?: idle
    }
    private val status = MutableStateFlow(LocalStatus(""))
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    val localStatus: StateFlow<String> = object : StateFlow<String> {
        override val value get() = status.value.text
        override val replayCache get() = listOf(value)
        override suspend fun collect(collector: FlowCollector<String>): Nothing {
            status.map { it.text }.distinctUntilChanged().collect(collector)
            awaitCancellation()
        }
    }
    private val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        preferences.localPreferenceChanged(); refreshReady()
    }
    init {
        if (localPrefs.contains("actual")) localPrefs.edit().remove("actual").apply()
        localPrefs.registerOnSharedPreferenceChangeListener(listener)
    }
    fun downloadStatus(backend: LocalBackend) = localPrefs.getString("download-${backend.name}", "未下载")!!
    fun modelReady(backend: LocalBackend) = LocalModels.ready(context, LocalModels.spec(backend))
    fun download(backend: LocalBackend, retry: Boolean = false) = LocalModels.enqueue(context, backend, retry)
    internal fun localFacts(checkKey: String = LocalModels.npuCheckKey(context)): LocalFacts {
        val supported = LocalModels.npuSupported()
        return LocalFacts(
            wish = backend.value,
            npuSupported = supported,
            npuReady = supported && modelReady(LocalBackend.Npu),
            cpuReady = modelReady(LocalBackend.Cpu),
            npuCheck = npuCheck(checkKey),
        )
    }
    internal fun setLocalStatus(request: Any, value: String) {
        status.update { it.copy(requests = it.requests + (request to value)) }
    }
    internal fun clearLocalStatus(request: Any) {
        val idle = localIdle(localFacts())
        status.update { it.copy(idle = idle, requests = it.requests - request) }
    }
    fun setSource(value: TranscribeSource) {
        preferences.setSource(value)
        if (value == TranscribeSource.Local) prepareBundledBackend()
    }
    val kirinAuto get() = localPrefs.getBoolean("kirinAuto", true)
    fun setKirinAuto(enabled: Boolean) {
        localPrefs.edit().putBoolean("kirinAuto", enabled).apply()
        prepareBundledBackend()
    }
    internal fun localIdle(facts: LocalFacts): String =
        if (app.resound.transcribe.local.KirinRecognizer.candidate && kirinAuto && facts.cpuReady &&
            language.value == LocalAsrLanguage.Auto) "自动识别 · HiAI 自检通过后启用，否则使用 CPU"
        else LocalEngine.status(facts)
    fun setBackend(value: LocalBackend) {
        preferences.setBackend(value)
        prepareBundledBackend()
    }
    fun saveCustom(endpoint: String, model: String, mode: CustomEndpointMode = endpointMode.value) {
        saveCustomAll(endpoint, model, "", mode)
    }
    private fun sourceChanged() {
        _hasKey.value = runCatching { readKey().isNotBlank() || headers(source.value.name).any { it.value.isNotBlank() } }.onFailure {
            FailureNotes.record("transcribe/AndroidTranscribeSettings.kt:73", it)
        }.getOrDefault(false)
    }
    internal val hasCustomKey: Boolean
        get() = !prefs.getString(keyFieldFor(TranscribeSource.Custom), null).isNullOrBlank()

    /** 保存、拉模型、样音测试都先检查目标。只改路径可沿用凭证，换服务则需重新填写。 */
    private fun checkedInputHeaders(endpoint: String, key: String): List<HeaderEntry> {
        val qwen = customApi.value == CustomAsrApi.Qwen
        val saved = prefs.getString(if (qwen) "qwenEndpoint" else "endpoint", null)
        val target = endpoint.trim().toHttpUrlOrNull()
        fun sameOrigin(address: String?): Boolean {
            if (address.isNullOrBlank()) return true
            val old = address.toHttpUrlOrNull() ?: return false
            return target != null && old.scheme == target.scheme && old.host == target.host && old.port == target.port
        }
        require(key.trim().all { it.code in 33..126 }) { "密钥格式不正确" }
        require(sameOrigin(saved) || key.isNotBlank() || !hasCustomKey) {
            "服务地址已变更，请填写新密钥。新服务免密时，请先清除已保存的密钥。"
        }
        val extra = headers(TranscribeSource.Custom.name)
        // 两种接口各存密钥，但共用请求头。首次填写另一种接口时也要核对原服务。
        val headerAddress = saved ?: prefs.getString(if (qwen) "endpoint" else "qwenEndpoint", null)
        require(extra.isEmpty() || sameOrigin(headerAddress)) {
            "服务地址已变更，请在「高级设置」删除旧请求头并点「保存请求头」，保存新地址后再按需填写。"
        }
        return extra
    }

    private fun inputAuth(endpoint: String, key: String): Pair<String, List<HeaderEntry>> {
        val extra = checkedInputHeaders(endpoint, key)
        val secret = key.trim().ifBlank {
            try { readKey(TranscribeSource.Custom) }
            catch (_: Exception) { throw IllegalArgumentException("密钥安全读取失败，请重新填写") }
        }
        return secret to extra
    }

    suspend fun fetchModels(endpoint: String, key: String): RemoteModels = withContext(Dispatchers.IO) {
        val ticket = customSettings.testTicket()
        require(ticket.second == CustomAsrApi.OpenAi) { "千问接口请直接填写模型名" }
        OpenAiEndpoint.bases(endpoint)
        val (secret, extra) = inputAuth(endpoint, key)
        check(ticket == customSettings.testTicket()) { "配置已变化，请重新拉取" }
        fetchRemoteModels(endpoint, secret, headers = extra)
    }

    internal suspend fun testCustomInput(api: CustomAsrApi, endpoint: String, model: String, key: String,
        mode: CustomEndpointMode): Result<String> = withContext(Dispatchers.IO) {
        val ticket = customSettings.testTicket()
        require(api == ticket.second && source.value == TranscribeSource.Custom) { "接口已切换，请重新测试" }
        val actualMode = if (api == CustomAsrApi.Qwen) CustomEndpointMode.Full else mode
        customSettings.validateFields(endpoint, model, actualMode)
        val (secret, extra) = inputAuth(endpoint, key)
        check(ticket == customSettings.testTicket()) { "配置已变化，请重新测试" }
        if (key.isBlank() && customEndpoint == endpoint.trim() && customModel == model.trim() && customEndpointMode == actualMode)
            return@withContext test()
        val draft = CustomAsrProbe(api, endpoint.trim(), model.trim(), actualMode, customSpeakerFormat.value, extra)
        val sample = context.assets.open(TEST_SAMPLE).use { it.readBytes() }
        connectionResult { CustomAsrProvider(this@AndroidTranscribeSettings).testConnection(secret, sample, draft) }
    }
    @Synchronized fun saveCustomAll(endpoint: String, model: String, key: String, mode: CustomEndpointMode = endpointMode.value): CustomSaveResult {
        customSettings.validateFields(endpoint, model, mode)
        checkedInputHeaders(endpoint, key)
        val previous = customSettings.testTicket()
        val keySaved = key.isNotBlank()
        if (keySaved) {
            val encrypted = encryptKey(key.trim())
            customSettings.saveFields(endpoint, model, mode, credentialChanged = true) { api, address, name, format ->
                writeCustomFields(api, address, name, format, encrypted)
            }
        } else customSettings.save(endpoint, model, mode)
        if (previous != customSettings.testTicket()) serviceDiagnostics.clear(customDiagnosticService())
        return CustomSaveResult(keySaved, customKeyState.value)
    }
    private fun validateEndpoint(endpoint: String, mode: CustomEndpointMode) {
        transcriptionEndpoints(endpoint, mode)
    }
    internal fun queueIdentity() = if (queueSource == TranscribeSource.OfficialCloud) queueSource.name else identity()
    fun identity() = "${customApi.value}:${customSpeakerFormat.value}:${source.value}:${backend.value}:${endpointMode.value.storedValue}:$customEndpoint:$customModel:${keyFingerprint(if(source.value==TranscribeSource
        .Local) "" else readKey())}:${keyFingerprint(org.json.JSONArray(headers(source.value.name).map { listOf(it.name, it.value) }).toString())}" +
        (if (source.value == TranscribeSource.Local) ":${language.value.code}" else "") +
        if (source.value == TranscribeSource.Doubao && _plan.value) ":plan" else ""
    internal fun credential(source: TranscribeSource) = if (source == TranscribeSource.Local) "local-model" else readKey(source)
    internal fun ready(source: TranscribeSource): Boolean = when (source) {
        TranscribeSource.Local -> LocalEngine.choose(localFacts()) != null
        TranscribeSource.OfficialCloud -> true
        TranscribeSource.Doubao -> runCatching { readKey(source).isNotBlank() || headers(source.name).any { it.value.isNotBlank() } }.onFailure {
            FailureNotes.record("transcribe/AndroidTranscribeSettings.kt:88", it)
        }.getOrDefault(false)
        TranscribeSource.Custom -> customModel.isNotBlank() && runCatching { validateEndpoint(customEndpoint, endpointMode.value); true }.onFailure {
            FailureNotes.record("transcribe/AndroidTranscribeSettings.kt:89", it)
        }.getOrDefault(false)
    }
    fun credential() = if(source.value==TranscribeSource.Local) "local-model" else readKey()
    private fun keyField() = keyFieldFor(source.value)
    private fun refreshLocal(facts: LocalFacts) {
        if (source.value == TranscribeSource.Local) _ready.value = LocalEngine.choose(facts) != null
        val idle = localIdle(facts)
        status.update { it.copy(idle = idle) }
    }
    fun refreshReady() {
        refreshLocal(localFacts())
        if (source.value != TranscribeSource.Local) _ready.value = source.value == TranscribeSource.OfficialCloud || usable()
        _hasKey.value = usable()
        customSettings.refresh()
    }
    private fun usable(): Boolean {
        if (source.value == TranscribeSource.OfficialCloud) return false
        return (source.value == TranscribeSource.Custom && customEndpoint.isNotBlank() && customModel.isNotBlank()) || runCatching {
            readKey().isNotBlank() || headers(source.value.name).any { it.value.isNotBlank() }
        }.onFailure {
            FailureNotes.record("transcribe/AndroidTranscribeSettings.kt:99", it)
        }.getOrDefault(false)
    }
    private val _hasKey = MutableStateFlow(usable())
    override val hasKey = _hasKey.asStateFlow()
    override val intervalMinutes get() = preferences.intervalMinutes
    val realtime get() = preferences.realtime
    override val wifiOnly get() = preferences.wifiOnly
    fun setRealtime(on: Boolean) = preferences.setRealtime(on)
    var onChanged: () -> Unit
        get() = preferences.onChanged
        set(value) { preferences.onChanged = value }
    var testKey: suspend (String) -> Result<String> = { Result.failure(AsrException(AsrError.Storage)) }

    init {
        refreshReady()
        if (LocalModels.bundled && (source.value == TranscribeSource.Local ||
                LocalModels.ready(context, LocalModels.singleNpu) || modelReady(LocalBackend.Cpu))) {
            prepareBundledBackend()
        }
    }

    // NPU 任务先准备 CPU。用独立 CPU 任务确保长图准备期间转写也能继续。
    private fun prepareBundledBackend() {
        if (!LocalModels.bundled) return
        runCatching {
            val facts = localFacts()
            for (mode in LocalModels.missingBackends(facts)) download(mode)
            android.util.Log.i("TaoRoute", "soc=${LocalModels.soc()} selected=${LocalEngine.choose(facts)} auto=${facts.wish == LocalBackend.Npu}")
        }.onFailure { FailureNotes.record("transcribe/准备内置模型", it) }
    }

    private fun secret(): SecretKey {
        suppliedSecret?.let { return it }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    @Synchronized
    internal fun readKey(): String = readKey(source.value)
    @Synchronized internal fun readKey(source: TranscribeSource): String {
        if (source == TranscribeSource.OfficialCloud) return ""
        val encoded = prefs.getString(keyFieldFor(source), null) ?: return ""
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        require(bytes.size > 12)
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
            doFinal(bytes.copyOfRange(12, bytes.size)).toString(Charsets.UTF_8)
        }
    }
    private fun encryptKey(value: String): String {
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secret())
            Base64.encodeToString(cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        } catch (caught: Exception) {
            FailureNotes.record("transcribe/AndroidTranscribeSettings.kt:146", caught)
            throw IllegalStateException("密钥安全保存失败，请重试")
        }
    }
    @Synchronized
    override fun saveKey(key: String) {
        val source = source.value
        require(source != TranscribeSource.OfficialCloud) { "官方转写服务使用设备签名" }
        val value = key.trim()
        if (value.isEmpty()) { clearKey(); return }
        // 请求头不得带换行；任何校验错误均不回显输入。
        require(value.all { it.code in 33..126 }) { "密钥格式不正确" }
        check(prefs.edit().putString(keyFieldFor(source), encryptKey(value)).commit()) { "密钥安全保存失败，请重试" }
        _hasKey.value = true
        if (source == TranscribeSource.Custom) customSettings.invalidate(customApi.value)
        refreshReady(); onChanged()
    }
    @Synchronized
    override fun clearKey() {
        if (source.value == TranscribeSource.OfficialCloud) return
        check(prefs.edit().remove(keyField()).commit()) { "密钥清除失败，请重试" }
        _hasKey.value = false
        if (source.value == TranscribeSource.Custom) customSettings.invalidate(customApi.value)
        refreshReady(); onChanged()
    }
    override fun setIntervalMinutes(minutes: Int) = preferences.setIntervalMinutes(minutes)
    override fun setWifiOnly(value: Boolean) = preferences.setWifiOnly(value)
    internal var testWithCapability: suspend (String, (CustomCapability) -> Unit) -> Result<String> = { key, _ -> testKey(key) }
    internal var testCloudConnection: (suspend (TranscribeSource, String, Boolean) -> CustomCapability?)? = null
    override suspend fun test(): Result<String> = withContext(Dispatchers.IO) {
        val ticket = customSettings.testTicket()
        val testedSource = source.value
        val plan = doubaoPlan.value
        val api = customApi.value
        if (testedSource == TranscribeSource.OfficialCloud)
            return@withContext Result.failure(IllegalStateException("请在“官方服务”里管理官方转写服务"))
        val key = try { credential(testedSource) } catch (caught: Exception) {
            FailureNotes.record("transcribe/AndroidTranscribeSettings.kt:158", caught)
            return@withContext Result.failure(IllegalStateException("密钥安全读取失败，请重新填写")) }
        if (key.isBlank() && headers(testedSource.name).isEmpty() && testedSource != TranscribeSource.Custom) Result.failure(IllegalStateException("还没填写转写密钥"))
        else try {
            var capability: CustomCapability? = null
            val service = diagnosticService(testedSource, plan, api)
            val cloudProbe = testCloudConnection
            val configuration = identity()
            val result = if (service != null && cloudProbe != null) {
                connectionResult(onResult = { failure ->
                    if (configuration == runCatching { identity() }.getOrNull()) serviceDiagnostics.record(service, failure)
                }) { capability = cloudProbe(testedSource, key, plan) }
            } else testWithCapability(key) { capability = it }
            if (result.isSuccess && testedSource == TranscribeSource.Custom && source.value == testedSource)
                capability?.let { customSettings.tested(ticket, it) }
            result
        } catch (e: CancellationException) { throw e }
        catch (caught: Exception) {
            FailureNotes.record("transcribe/AndroidTranscribeSettings.kt:161", caught)
            Result.failure(IllegalStateException("转写测试失败，请重试")) }
    }
    companion object { private const val ALIAS = "resound-asr-aes-v1" }
}
