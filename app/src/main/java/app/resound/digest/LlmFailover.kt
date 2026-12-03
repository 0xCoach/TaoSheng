package app.resound.digest

import app.resound.diagnostics.FailureNotes

import app.resound.ask.AskPrefetchRequired
import app.resound.diagnostics.LlmDiagnostics
import app.resound.platform.NowMillis
import app.resound.topic.core.TopicRequestContext

import android.content.Context
import app.resound.data.MemoryDao
import app.resound.official.OfficialError
import app.resound.official.OfficialFeature
import app.resound.official.OfficialPurpose
import app.resound.official.OfficialLlmRequest
import app.resound.usage.UsagePurpose
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.time.LocalDate

/** 仅保存安全的展示信息，不含密钥、原话、提示词或服务端错误正文。 */
data class LlmSwitch(val at: Long, val feature: String, val originalModel: String, val actualModel: String, val reason: String)

internal enum class LlmUse(val label: String, val usage: UsagePurpose, val official: OfficialPurpose) {
    Merge("合并事件", UsagePurpose.Digest, OfficialFeature.Digest),
    Review("回顾", UsagePurpose.Review, OfficialFeature.DigestPurpose.Review),
    NightWeek("夜里周报", UsagePurpose.Review, OfficialFeature.DigestPurpose.Review),
    Skill("技能", UsagePurpose.Skill, OfficialFeature.DigestPurpose.Skill),
    RedoSkill("重做技能", UsagePurpose.Skill, OfficialFeature.DigestPurpose.Skill),
    ImportMinutes("导入纪要", UsagePurpose.Skill, OfficialFeature.DigestPurpose.Skill),
    Draft("技能生成", UsagePurpose.Draft, OfficialFeature.DigestPurpose.Draft),
    Topic("专题整理", UsagePurpose.Digest, OfficialFeature.DigestPurpose.Topic),
    Todo("手动待办", UsagePurpose.Digest, OfficialFeature.DigestPurpose.Todo),
    Things("寻物", UsagePurpose.Things, OfficialFeature.DigestPurpose.Things),
    AskSuggestion("问答推荐", UsagePurpose.Ask, OfficialFeature.Ask),
}

class LlmFailover(
    context: Context, private val providers: AndroidLlmProviders,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val diagnostics = LlmDiagnostics(context)
    private val prefs = context.getSharedPreferences("digest", Context.MODE_PRIVATE)
    private val mutableEnabled = MutableStateFlow(prefs.getBoolean("failoverEnabled", true))
    val enabled = mutableEnabled.asStateFlow()
    private val recent = MutableStateFlow<LlmSwitch?>(null)
    val latestSwitch = recent.asStateFlow()
    private val cooling = mutableMapOf<String, FailoverCooling>()
    // 配置修改后，旧的在途请求不能再次把新配置放进冷却。
    private val generations = mutableMapOf<String, Long>()
    init {
        // 改了某个服务商（地址、模型、密钥、请求头）清它的冷却；切换当前服务商（id 为空）清新选中的那个，
        // 否则旧地址留下的失败记录会让新选择先被排到后面，报错里还可能出现旧地址（议题 #34）。
        providers.listen { id -> clear(id ?: providers.activeId.value) }
        providers.onTestSuccess = ::clear
    }
    /** 只投影模型名及固定原因，不导出配置 id、异常 detail 或凭证。 */
    internal fun coolingDiagnostics(): String {
        val names = providers.saved.value.associate { it.id to "${it.name} / ${it.model}" }
        return synchronized(this) {
            cooling.entries.joinToString("\n") { (id, state) ->
                "${names[id] ?: "已删除模型"} 冷却=${state.until > now()} 截止=${LlmDiagnostics.stamp(state.until)} 原因=${state.reason}"
            }.ifBlank { "暂无" }
        }
    }

    fun setEnabled(value: Boolean) {
        check(prefs.edit().putBoolean("failoverEnabled", value).commit())
        mutableEnabled.value = value
    }
    @Synchronized fun clear(id: String) { cooling.remove(id); generations[id] = (generations[id] ?: 0) + 1 }
    private fun officialBlocker(feature: OfficialPurpose) = providers.officialLlm?.featureBlockers?.value?.get(feature)
    private fun eligible(id: String, selected: LlmPreset, feature: OfficialPurpose) =
        OfficialLlmProvider.eligible(id, selected.id, providers.officialLlm?.allowCreditFallback?.value == true, officialBlocker(feature))

    private fun backups(primary: LlmPreset) = providers.saved.value.filter {
        it.id != primary.id && (it.hasKey || it.preset().allowsEmptyKey() || providers.hasHeaderAuth(it.id))
    }
    fun hasBackup(primary: LlmPreset, feature: OfficialPurpose = OfficialFeature.Digest): Boolean = enabled.value && synchronized(providers.guard) {
        backups(primary).any { eligible(it.id, primary, feature) }
    }
    private fun candidates(primary: LlmPreset, key: String, enabled: Boolean): List<FailoverCandidate> {
        val credentials = synchronized(providers.guard) {
            listOf(primary to key) + if (!enabled) emptyList() else backups(primary)
                .map { it.preset() to providers.readKey(it.id) }
        }
        return synchronized(this) {
            credentials.map { FailoverCandidate(it.first, it.second, generations[it.first.id] ?: 0) }
        }
    }
    private fun reason(error: Exception): String = when (error) {
        is LlmInputLimitException -> "模型容量不足"
        is LlmException -> when (error.type) {
            LlmError.Auth -> "密钥无效"
            LlmError.Quota -> "余额不足或额度用完"
            LlmError.RateLimit -> "请求太频繁"
            LlmError.Network -> "网络连接失败"
            LlmError.TooSlow -> if (error.silent) "模型长时间没有响应" else "模型响应太慢"
            LlmError.OfficialNeedsUser, LlmError.OfficialTemporary -> error.detail
            else -> "模型服务出错"
        }
        else -> "模型服务出错"
    }
    private val rules = FailoverRules(object : FailoverStore {
        override fun cooling(id: String) = synchronized(this@LlmFailover) { cooling[id] }
        override fun coolingSnapshot(ids: List<String>) = synchronized(this@LlmFailover) {
            ids.mapNotNull { id -> cooling[id]?.let { id to it } }.toMap()
        }
        override fun coolIfCurrent(id: String, generation: Long, value: FailoverCooling) = synchronized(this@LlmFailover) {
            if ((generations[id] ?: 0) == generation) cooling[id] = value
        }
    }, NowMillis(now), LlmInputBudget::inputChars,
        classify = { e -> classify(e, splits = true) },
        safeCoolingError = { e -> (e as LlmException).let { LlmException(it.type, it.status, it.detail, officialError = it.officialError) } },
        exhausted = { e, suffix -> when (e) {
            is LlmException -> LlmException(e.type, e.status, e.detail + suffix, silent = e.silent, officialError = e.officialError)
            is LlmInputLimitException -> LlmInputLimitException(e.message + suffix)
            else -> e
        } })

    private fun classify(e: Exception, splits: Boolean): FailoverFailure? = when (e) {
        is LlmInputLimitException -> FailoverFailure(reason(e), capacity = true)
        is LlmException if e.officialError != null -> FailoverFailure(reason(e),
            cool = e.officialError.retryable && e.officialError != OfficialError.FeatureDisabled, needsUser = e.type == LlmError.OfficialNeedsUser,
            continueAfterNeedsUser = e.officialError == OfficialError.InsufficientCredits)
        // 会自己切小的调用：先让业务切小同一批，不冷却或切换模型掩盖自适应错误；其余功能照常切备用模型。
        // 卡 226：超时前一个字都没输出（silent）是服务卡住，切小没用，任何调用都直接换备用模型。
        is LlmException -> if (splits && (e.truncated || e.type in setOf(LlmError.TooSlow, LlmError.Truncated)) && !e.silent) null else FailoverFailure(reason(e), format = e.type == LlmError.Format,
            rejected = e.rejected, longCooling = e.type in setOf(LlmError.Auth, LlmError.Quota))
        else -> null
    }
    /** 这一轮预计实际会用哪个模型：主模型冷却中时是第一个没冷却的备用模型，用于按它的批次预算分批。 */
    fun expected(primary: LlmPreset): LlmPreset {
        val available = eligible(primary.id, primary, OfficialFeature.Digest)
        if (!enabled.value || (available && synchronized(this) { cooling[primary.id]?.until?.let { it > now() } } != true)) return primary
        val backups = synchronized(providers.guard) {
            backups(primary).filter { eligible(it.id, primary, OfficialFeature.Digest) }.map { it.preset() }
        }
        return synchronized(this) { backups.take(if (available) 2 else 3).firstOrNull { (cooling[it.id]?.until ?: 0) <= now() } } ?: primary
    }
    private suspend fun <T> execute(feature: String, primary: LlmPreset, key: String,
        selected: LlmPreset = primary, officialFeature: OfficialPurpose = OfficialFeature.Digest,
        canSwitch: () -> Boolean = { true }, previousServices: Set<String> = emptySet(), preferred: LlmPreset? = null,
        call: suspend (LlmPreset, String) -> T): Pair<T, LlmPreset> {
        val on = enabled.value && canSwitch()
        val context = kotlin.coroutines.coroutineContext
        val splits = context[LlmSplitsOnSlow.Key] != null || context[app.resound.topic.core.TopicRequestContext] != null
        val available = candidates(primary, key, on).filter { it.preset.id !in previousServices }.let { list ->
            if (preferred == null) list else list.sortedBy { it.preset.id != preferred.id }
        }
        return rules.execute(primary, available, on, canSwitch, switched = { p, reason ->
            recent.value = LlmSwitch(now(), feature, primary.name + " / " + primary.model, p.name + " / " + p.model, reason)
            recent.value?.let { diagnostics.switched(it.at, it.originalModel, it.actualModel, it.reason) }
        }, classifyHere = { e -> classify(e, splits) },
            eligible = { eligible(it.preset.id, selected, officialFeature) },
            unavailable = {
                officialBlocker(officialFeature)?.toLlmException()
                    ?: LlmException(LlmError.OfficialNeedsUser, detail = "未开启官方整理服务点数兜底")
            }) { candidate ->
            val p = candidate.preset
            val trace = runCatching { diagnostics.start(feature, p) }.onFailure {
                FailureNotes.record("digest/LlmFailover.kt:108", it)
            }.getOrNull()
            kotlin.coroutines.coroutineContext[TopicRequestContext]?.let { t -> trace?.topic(t.id, t.phase, t.block, t.total) }
            if (trace == null) call(p, candidate.key) else {
                // 保持取消异常原对象，不让 withContext 复制异常。
                var thrown: Throwable? = null
                val value = withContext(trace) { try { call(p, candidate.key) } catch (e: Throwable) { thrown = e; null } }
                thrown?.let { trace.complete(it); throw it }
                @Suppress("UNCHECKED_CAST") (value as T)
            }
        }
    }

    /** 成功用量仍由调用方原事务记录；这里仅记录失败响应明确返回的用量。 */
    suspend fun chat(feature: String, primary: LlmPreset, key: String, system: String, user: String,
        request: suspend (LlmPreset, String, String, String) -> LlmReply,
        failedUsage: suspend (LlmReply) -> Unit = {},
    ): LlmReply = chatPrepared(feature, primary, key, failedUsage = failedUsage, prepare = { system to user }, request = request)

    internal suspend fun chatPrepared(feature: String, primary: LlmPreset, key: String,
        preferred: LlmPreset? = null,
        failedUsage: suspend (LlmReply) -> Unit = {},
        prepare: suspend (LlmPreset) -> Pair<String, String>,
        request: suspend (LlmPreset, String, String, String) -> LlmReply,
    ): LlmReply {
        val officialFeature = kotlin.coroutines.coroutineContext[OfficialLlmRequest]?.feature ?: OfficialFeature.Digest
        val (reply, actual) = execute(feature, primary, key, officialFeature = officialFeature, preferred = preferred) { p, secret ->
            try {
                if (secret.isBlank() && !p.allowsEmptyKey() && !providers.hasHeaderAuth(p.id)) throw LlmException(LlmError.Auth)
                val (system, user) = prepare(p)
                if (system.length.toLong() + user.length > LlmInputBudget.inputChars(p)) throw LlmInputLimitException()
                request(p, secret, system, user)
            } catch (e: LlmException) {
                e.usage?.let { withContext(NonCancellable) { failedUsage(it.copy(actualModel = p.model)) } }
                throw e
            }
        }
        return reply.copy(actualModel = actual.model)
    }

    private suspend fun <T> withFeature(feature: OfficialPurpose, call: suspend () -> T): T {
        if (kotlin.coroutines.coroutineContext[OfficialLlmRequest]?.feature == feature) return call()
        return withContext(OfficialLlmRequest(feature)) { call() }
    }

    internal fun request(use: LlmUse, dao: MemoryDao,
        call: suspend (LlmPreset, String, String, String) -> LlmReply,
    ): suspend (LlmPreset, String, String, String) -> LlmReply = { p, key, system, user ->
        suspend fun run() = chat(use.label, p, key, system, user, call) {
            dao.addUsage(LocalDate.now().toString(), it.promptTokens, it.completionTokens, use.usage, it.cachedTokens)
        }
        withFeature(use.official) { run() }
    }

    internal suspend fun featureChat(use: LlmUse, primary: LlmPreset, key: String,
        dao: MemoryDao,
        prepare: suspend (LlmPreset) -> Pair<String, String>,
        request: suspend (LlmPreset, String, String, String) -> LlmReply,
    ) = withFeature(use.official) {
        chatPrepared(use.label, primary, key, failedUsage = {
            dao.addUsage(LocalDate.now().toString(), it.promptTokens, it.completionTokens, use.usage, it.cachedTokens)
        }, prepare = prepare, request = request)
    }

    /** 一轮问答共用 Session；跨工具轮次或出处修复也不能在已输出后切换。 */
    class StreamSession(var primary: LlmPreset, var key: String) {
        internal val selected = primary
        var emitted = false
        internal var planning = false
        internal val previousAskServices = mutableSetOf<String>()
        var restartAskOnSwitch = false
        /** 工具兼容错误交给本轮 Prefetch。 */
        var askFallback = false
    }
    suspend fun stream(feature: String, session: StreamSession, messages: JSONArray, tools: JSONArray,
        client: LlmClient, onText: (String) -> Unit, usage: suspend (Long, Long, Long) -> Unit, allowTools: Boolean,
    ): LlmStreamReply {
        val (reply, actual) = execute(feature, session.primary, session.key, session.selected, OfficialFeature.Ask,
            { !session.emitted && session.previousAskServices.size < 2 }, session.previousAskServices) { p, secret ->
            if (session.restartAskOnSwitch && p.id != session.primary.id &&
                (p.id == OfficialLlmProvider.ID || session.primary.id == OfficialLlmProvider.ID)) {
                session.previousAskServices += session.primary.id
                session.primary = p
                session.key = secret
                throw app.resound.ask.core.AskServiceChanged()
            }
            if (session.askFallback && tools.length() > 0 && p.id != OfficialLlmProvider.ID) providers.askCompatibility.state(p).fallback?.let {
                session.primary = p; session.key = secret
                throw AskPrefetchRequired(it.reason, actualFailure = false)
            }
            var prompt = 0L; var completion = 0L; var cached = 0L
            try {
                if (secret.isBlank() && !p.allowsEmptyKey() && !providers.hasHeaderAuth(p.id)) throw LlmException(LlmError.Auth)
                val result = client.streamChat(p, secret, messages, tools, { delta ->
                    if (!session.planning && delta.isNotEmpty()) session.emitted = true
                    onText(delta)
                }, { a, b -> prompt = a; completion = b }, allowTools) { cached = it }
                session.key = secret
                result
            } catch (e: LlmException) {
                if (session.askFallback && (e.status == 400 || e.type == LlmError.Format)) {
                    session.primary = p; session.key = secret; session.emitted = true
                }
                throw e
            } finally { withContext(NonCancellable) { usage(prompt, completion, cached) } }
        }
        session.primary = actual
        return reply
    }
}
