package app.resound.digest

import app.resound.prompts.BuiltinPromptTemplates
import app.resound.diagnostics.FailureNotes

import app.resound.transcribe.fetchRemoteModels

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class AndroidDigestSettings internal constructor(
    context: Context, private val client: LlmClient, val providers: AndroidLlmProviders,
    private val recordUsage: suspend (LlmReply) -> Unit = {},
) : DigestSettings {
    constructor(context: Context, client: LlmClient, recordUsage: suspend (LlmReply) -> Unit = {}) :
        this(context, client, AndroidLlmProviders(context, client, recordUsage), recordUsage)
    private val adaptivePrefs = context.getSharedPreferences("llm-batch-budget", Context.MODE_PRIVATE)
    val batchBudget = LlmBatchBudget(AndroidLlmAdaptiveStore(adaptivePrefs, "budget:"))
    val slowStreak = LlmSlowStreak(AndroidLlmAdaptiveStore(adaptivePrefs, "slow:"))
    val jsonStreamSupport = AndroidJsonStreamSupport(context)
    val failover = LlmFailover(context, providers)
    val failoverEnabled get() = failover.enabled
    fun setFailoverEnabled(enabled: Boolean) = failover.setEnabled(enabled)
    val timing = AndroidDigestTiming(context)
    private val prefs = context.getSharedPreferences("digest", Context.MODE_PRIVATE)
    private val preferences = DigestPreferenceStore(prefs::getBoolean, prefs::getInt,
        { context.getSharedPreferences("transcribe", Context.MODE_PRIVATE).getInt("interval", 30) },
        { key, value -> prefs.edit().putBoolean(key, value).commit() },
        { key, value -> prefs.edit().putInt(key, value).commit() },
        { context.packageManager.getPackageInfo(context.packageName, 0).let { it.firstInstallTime == it.lastUpdateTime } })
    override val includeSituation get() = preferences.includeSituation
    override fun setIncludeSituation(on: Boolean) = preferences.setIncludeSituation(on)
    override val includeAppPlayback get() = preferences.includeAppPlayback
    override fun setIncludeAppPlayback(on: Boolean) = preferences.setIncludeAppPlayback(on)
    override val includePlaybackTitles get() = preferences.includePlaybackTitles
    override fun setIncludePlaybackTitles(on: Boolean) = preferences.setIncludePlaybackTitles(on)
    val pauseMinutes get() = preferences.pauseMinutes
    val maxWaitMinutes get() = preferences.maxWaitMinutes
    val intervalMinutes get() = preferences.intervalMinutes
    val deepThinking get() = preferences.deepThinking
    var onIntervalChanged: () -> Unit
        get() = preferences.onIntervalChanged
        set(value) { preferences.onIntervalChanged = value }
    fun setIntervalMinutes(value: Int) = preferences.setIntervalMinutes(value)
    fun setDeepThinking(on: Boolean) = preferences.setDeepThinking(on)
    val deepThinkingNotice get() = preferences.deepThinkingNotice
    fun dismissDeepThinkingNotice() = preferences.dismissDeepThinkingNotice()
    fun setPauseMinutes(value: Int) = preferences.setPauseMinutes(value)
    fun setMaxWaitMinutes(value: Int) = preferences.setMaxWaitMinutes(value)
    private val _userRules = MutableStateFlow(prefs.getString("userRules", "").orEmpty())
    /** “我的整理规则”：负责人补充的提取口径，整理、重新整理、专题都带上；随“digest”设置一起备份 */
    val userRules: kotlinx.coroutines.flow.StateFlow<String> = _userRules
    fun setUserRules(text: String): Boolean {
        val value = text.trim().take(app.resound.digest.core.DigestPrompt.USER_RULES_MAX)
        val ok = prefs.edit().putString("userRules", value).commit()
        if (ok) _userRules.value = value
        return ok
    }
    /** 整理和重新整理用的请求：按开关决定模型要不要先思考 */
    fun digestRequest(client: LlmClient): suspend (LlmPreset, String, String, String) -> LlmReply =
        { p, key, system, user -> client.chatJson(p, key, system, user, thinking = preferences.deepThinking.value) }
    val customEndpoint get() = providers.saved.value.firstOrNull { it.id == "custom" }?.baseUrl.orEmpty()
    val customModel get() = providers.saved.value.firstOrNull { it.id == "custom" }?.model.orEmpty()
    override val presets get() = providers.saved.value.map { it.preset() }
    suspend fun fetchModels(endpoint:String,key:String)=fetchRemoteModels(ServiceHeaders.modelsEndpoint(endpoint),key.trim().ifBlank{readKey()}, headers = providers
        .headerStore.forService(presetId.value, endpoint))
    fun saveCustomAll(endpoint:String,model:String,key:String) {
        providers.ensureLegacy("custom")
        val p = providers.saved.value.first { it.id == "custom" }
        providers.saveNow(p.id, p.templateId, p.name, endpoint, model, key.takeIf { it.isNotBlank() }, p.balanceUrl, p.balancePath)
    }

    override val presetId: StateFlow<String> = providers.activeId
    private fun usable() = providers.selected().let {
        it.id == OfficialLlmProvider.ID || it.hasKey || (canUseWithoutKey(it.preset()) && it.baseUrl.isNotBlank() && it.model.isNotBlank())
    }
    private val _hasKey = MutableStateFlow(usable())
    override val hasKey: StateFlow<Boolean> = _hasKey.asStateFlow()

    init { providers.listen { _hasKey.value = usable() } }
    val preset: LlmPreset get() = providers.selected().preset()

    /** 读当前服务的密钥；没填返回空串 */
    fun readKey(): String = providers.credentials().second

    /** 技能可指定服务，读取时不切换全局整理预设。 */
    fun skillCredentials(id: String?): Pair<LlmPreset, String> = providers.credentials(id)

    override fun headers(presetId: String) = providers.headers(presetId)
    override fun saveHeaders(presetId: String, headers: List<HeaderEntry>) = providers.saveHeaders(presetId, headers)
    fun canUseWithoutKey(preset: LlmPreset) = preset.allowsEmptyKey() || providers.hasHeaderAuth(preset.id)

    override fun setPreset(id: String) {
        providers.ensureLegacy(id)
        providers.activate(id)
    }

    override fun saveKey(key: String) = providers.setKey(key)
    override fun clearKey() = providers.setKey("")

    override suspend fun test(): Result<String> {
        val (selected, key) = skillCredentials(null)
        if (selected.id != OfficialLlmProvider.ID) return providers.test(selected.id, selected.baseUrl, selected.model, null)
        return try {
            val reply = client.probeJson(selected, key, BuiltinPromptTemplates.render("probe.json_system"), BuiltinPromptTemplates.render("probe.json_user"))
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { recordUsage(reply) }
            failover.clear(selected.id)
            val text = runCatching { org.json.JSONObject(reply.content).optString("reply") }.onFailure {
                FailureNotes.record("digest/AndroidDigestSettings.kt:87", it)
            }.getOrNull().orEmpty()
            Result.success("可用（${selected.name}）${if (text.isNotBlank()) "：$text" else ""}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: LlmException) {
            Result.failure(IllegalStateException(e.detail))
        } catch (caught: Exception) {
            FailureNotes.record("digest/AndroidDigestSettings.kt:93", caught)

            Result.failure(IllegalStateException("测试失败，请重试"))
        }
    }

    override suspend fun check(): Result<List<ModelCheckItem>> {
        val compatibility = providers.askCompatibility
        val (selected, key, generation) = synchronized(providers.guard) {
            val (preset, secret) = skillCredentials(null)
            Triple(preset, secret, compatibility.generation(preset.id))
        }
        if (selected.id != OfficialLlmProvider.ID && (selected.baseUrl.isBlank() || selected.model.isBlank()))
            return Result.failure(IllegalStateException("请先保存服务地址和模型"))
        if (key.isBlank() && !canUseWithoutKey(selected)) return Result.failure(IllegalStateException("还没填写大模型密钥"))
        val checks = ModelCheck(
            json = { system, user ->
                client.probeJson(selected, key, system, user).also { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { recordUsage(it) } }
            },
            toolResult = { reason ->
                if (reason == null) compatibility.passed(selected, generation)
                else compatibility.mark(selected, reason, generation, actualFailure = false)
            },
            stream = { messages, tools ->
                var prompt = 0L; var completion = 0L
                try { client.streamChat(selected, key, messages, tools, {}, { p, c -> prompt = p; completion = c }) }
                finally { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { recordUsage(LlmReply("", prompt, completion)) } }
            },
        ).run().map { it.copy(lastAskFailure = compatibility.state(selected).lastFailure) }
        // 独立于兼容性探针，不修改批次预算；失败只影响这一项。
        val speed = LlmSpeedCheck.run(android.os.SystemClock::elapsedRealtime, { system, user ->
            try {
                val reply = client.chatJson(selected, key, system, user, thinking = preferences.deepThinking.value)
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { recordUsage(reply) }
                LlmSpeedCheck.Reply(reply.content, reply.reasoningChars)
            } catch (e: LlmException) {
                e.usage?.let { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { recordUsage(it) } }
                throw e
            }
        }, { (it as? LlmException)?.detail ?: "请稍后重试" })
        return Result.success(checks + ModelCheckItem(LlmSpeedCheck.FEATURE, speed.ok, speed.detail))
    }

    companion object {
        const val DEFAULT_PAUSE = DigestPreferenceStore.DEFAULT_PAUSE
        const val DEFAULT_MAX_WAIT = DigestPreferenceStore.DEFAULT_MAX_WAIT
        val PAUSE_RANGE = DigestPreferenceStore.PAUSE_RANGE
        val MAX_WAIT_RANGE = DigestPreferenceStore.MAX_WAIT_RANGE
    }
}
