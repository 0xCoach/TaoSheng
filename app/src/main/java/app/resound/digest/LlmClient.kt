package app.resound.digest

import app.resound.diagnostics.FailureNotes

import app.resound.diagnostics.ServiceFailure
import app.resound.diagnostics.LlmDiagnostics
import app.resound.diagnostics.LlmResponseTrace
import app.resound.net.NetLlmClient
import app.resound.net.NetReply
import app.resound.net.NetLlmException
import app.resound.net.NetworkTrace
import app.resound.net.ServiceErrorKind
import app.resound.net.androidNetwork
import app.resound.net.defaultAndroidHttp
import app.resound.official.OfficialError
import app.resound.official.OfficialException
import app.resound.official.OfficialLlm
import app.resound.transcribe.EndpointKind
import app.resound.transcribe.OpenAiEndpoint
import app.resound.transcribe.modelServiceError

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

enum class LlmError(val human: String, val retryable: Boolean) {
    Auth("大模型密钥无效或没开通", false),
    Quota("大模型余额不足或额度已用完", false),
    RateLimit("请求太频繁，请稍后再试", true),
    Network("网络连接失败，等待重试", true),
    Server("大模型服务暂时不可用，等待重试", true),
    Format("大模型返回的格式不对", true),
    TooSlow("模型响应超时，稍后重试", true),
    Truncated("模型输出未完成，尝试缩小每批内容", true),
    OfficialNeedsUser("官方整理服务需要你处理后再试", false),
    OfficialTemporary("官方整理服务暂时不可用，稍后重试", true),
}

/** 只用固定文案，不带服务端原文或请求内容，避免密钥、原话进日志。status 是 HTTP 状态码（0 = 没拿到），供模型检测分辨原因。 */
/** [silent] 见 NetLlmException：超时前一个字都没输出。 */
class LlmException(val type: LlmError, val status: Int = 0, val detail: String = type.human, val usage: LlmReply? = null, val truncated: Boolean = false,
    val silent: Boolean = false, val officialError: OfficialError? = null, val diagnosis: ServiceErrorKind? = null,
    /** 见 NetLlmException：只给界面说明原因用 */ val received: String? = null) : Exception(detail) {
    companion object {
        const val TRUNCATED = "回答没写完就被截断了：模型思考太久，可在设置里关掉深度思考或换个模型"
    }
}

/** 界面靠它认出“点数用完”，换成带入口的说明；存在旧问答里的也认得 */
internal const val OUT_OF_CREDITS = "官方整理服务点数不足"

internal fun OfficialError.toLlmException(): LlmException {
    val type = if (needsUser || !retryable) LlmError.OfficialNeedsUser else LlmError.OfficialTemporary
    val detail = when (this) {
        OfficialError.InsufficientCredits -> OUT_OF_CREDITS
        OfficialError.DailyLimit -> "已达到官方整理服务每日用量上限"
        OfficialError.IdentityLost -> "找不到本机的官方服务密钥，请用恢复码找回或重新开通"
        OfficialError.IdentityUnavailable -> "暂时无法读取或保存本机官方服务身份，请稍后再试"
        OfficialError.WalletMoved -> "官方整理服务钱包已转移到其他设备"
        OfficialError.DeviceRemoved -> "这台手机已从微信钱包移除"
        OfficialError.ProcessorsChanged -> "请确认官方整理服务的处理方名单"
        OfficialError.UpdateRequired -> "请更新涛声后再使用官方服务"
        OfficialError.WalletFrozen -> "官方整理服务钱包暂时暂停使用，请稍后再试"
        OfficialError.FeatureDisabled -> "官方整理服务当前未开放这项服务"
        OfficialError.Concurrency, OfficialError.ServiceBusy -> "官方整理服务服务繁忙，请稍后再试"
        OfficialError.Network -> "暂时无法连接官方整理服务，请稍后再试"
        else -> type.human
    }
    return LlmException(type, detail = detail, officialError = this)
}

/** 整理、重做没成时给界面看的原因：官方服务用固定说明；自己的模型第一行结论，第二行是服务的原话。只留在本机 */
internal fun explain(e: LlmException, official: Boolean = false): String = when {
    official || e.officialError != null -> e.detail
    e.type == LlmError.Format && !e.truncated && e.received != null -> ServiceReply.notDigest(e.received)
    else -> ServiceReply.withReason(e.detail, e.received)
}

data class LlmReply(val content: String, val promptTokens: Long, val completionTokens: Long, val actualModel: String? = null, val diagnostics: LlmResponseTrace? = null, val reasoningChars: Int = 0, val cachedTokens: Long = 0)
/** 400 类拒收：换个时间重发同样内容也不会成功。 */
val LlmException.rejected: Boolean get() = type == LlmError.Server && status in LlmClient.REJECTED_STATUS


/** 安卓兼容入口；业务 JSON、SSE 与 HTTP 规则在 shared。 */
class LlmClient(
    private val http: OkHttpClient = defaultAndroidHttp.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(180, TimeUnit.SECONDS).callTimeout(200, TimeUnit.SECONDS).build(),
    private val requestHeaders: (LlmPreset) -> List<HeaderEntry> = { emptyList() },
    private val diagnostics: LlmDiagnostics? = null,
    private val streamSupport: app.resound.net.JsonStreamSupport? = null,
    internal val officialLlm: OfficialLlm? = null,
) {
    private suspend fun network(preset: LlmPreset, json: Boolean = false): io.ktor.client.HttpClient {
        if (preset.baseUrl.isBlank() || preset.model.isBlank()) throw LlmException(LlmError.Format)
        return androidNetwork(http.newBuilder().followRedirects(false).followSslRedirects(false)
            .connectTimeout(if (json) 15 else 10, TimeUnit.SECONDS).apply {
                if (json) { readTimeout(0, TimeUnit.SECONDS); callTimeout(0, TimeUnit.SECONDS) }
                if (!json && OpenAiEndpoint.kind(preset.baseUrl) == EndpointKind.LocalHttp)
                    readTimeout(maxOf(http.readTimeoutMillis.toLong(), 180_000), TimeUnit.MILLISECONDS)
            }.build())
    }
    private fun core(client: io.ktor.client.HttpClient, preset: LlmPreset) = NetLlmClient(client,
        OpenAiEndpoint.bases(preset.baseUrl),http.callTimeoutMillis.toLong(), streamSupport) { error ->
        modelServiceError(preset.baseUrl, error, LlmError.Network.human)
    }
    private fun trace(t: LlmResponseTrace?, onCached: (Long) -> Unit = {}) = object : NetworkTrace {
        override fun usage(reply: NetReply) { onCached(reply.cachedTokens); t?.usage(reply.promptTokens, reply.cachedTokens) }
        override fun http(status: Int) = t?.http(status) ?: Unit
        override fun content(text: String) = t?.content(text) ?: Unit
        override fun finishReason(reason: String?) = t?.finishReason(reason) ?: Unit
    }
    private fun error(e: NetLlmException, official: Boolean = false): LlmException {
        val type = LlmError.valueOf(e.type.name)
        return LlmException(type, e.status, e.detail ?: type.human, e.usage?.let { if (official) LlmReply(it.content, 0, 0) else LlmReply(it.content, it.promptTokens, it.completionTokens, cachedTokens = it.cachedTokens) },
            e.truncated, e.silent, e.officialError, e.diagnosis, e.received)
    }
    private fun safeError(e: Throwable, official: Boolean = false) = when (e) {
        is OfficialException -> e.error.toLlmException()
        is NetLlmException -> error(e, official)
        else -> e
    }
    internal suspend fun testConnection(preset: LlmPreset, key: String, headers: List<HeaderEntry>) = withContext(Dispatchers.IO) {
        try {
            core(network(preset), preset).probe(preset, key, headers, "", "你好",
                thinking = false, trace = null, connectionOnly = true)
        } catch (e: NetLlmException) {
            throw error(e)
        }
    }

    private fun recordConnection(preset: LlmPreset, error: Throwable? = null) {
        if (preset.id == OfficialLlmProvider.ID || error is kotlinx.coroutines.CancellationException ||
            error is LlmInputLimitException) return
        diagnostics?.recordConnection(preset.id, error?.let(ServiceFailure::from))
    }

    private fun official() = officialLlm ?: throw OfficialException(OfficialError.FeatureDisabled)
    suspend fun chatJson(preset: LlmPreset, key: String, system: String, user: String, thinking: Boolean = false,
                         onReply: suspend (LlmReply) -> Unit = {}): LlmReply =
        jsonRequest(preset, key, system, user, thinking, probe = kotlin.coroutines.coroutineContext[app.resound.net.LlmProbeRequest] != null, onReply = onReply)
    suspend fun probeJson(preset: LlmPreset, key: String, system: String, user: String): LlmReply =
        jsonRequest(preset, key, system, user, thinking = false, probe = true)
    private suspend fun jsonRequest(preset: LlmPreset, key: String, system: String, user: String, thinking: Boolean, probe: Boolean,
                                    onReply: suspend (LlmReply) -> Unit = {}): LlmReply = withContext(Dispatchers.IO) {
        val t = kotlin.coroutines.coroutineContext[LlmResponseTrace]
            ?: runCatching { diagnostics?.start("其他/模型检测", preset) }.onFailure {
                FailureNotes.record("digest/LlmClient.kt:72", it)
            }.getOrNull()
        try {
            if (system.length.toLong() + user.length > LlmInputBudget.inputChars(preset)) throw LlmInputLimitException()
            var reasoningChars = 0
            val outer = kotlin.coroutines.coroutineContext[app.resound.net.LlmReceiveProgress]
            val reply = withContext(app.resound.net.LlmReceiveProgress { reasoning, content ->
                reasoningChars = reasoning; outer?.update(reasoning, content)
            }) {
                if (preset.id == OfficialLlmProvider.ID) official().json(system, user, trace(t))
                else {
                    val client = core(network(preset, json = !probe), preset)
                    if (probe) client.probe(preset, key, requestHeaders(preset), system, user, thinking, trace(t))
                    else client.chat(preset, key, requestHeaders(preset), system, user, thinking, trace(t))
                }
            }
            // 官方服务按点数计费，token 不计入用量（点数明细在官方服务页）
            val result = if (preset.id == OfficialLlmProvider.ID) LlmReply(reply.content, 0, 0, diagnostics = t, reasoningChars = reasoningChars)
            else LlmReply(reply.content, reply.promptTokens, reply.completionTokens, diagnostics = t, reasoningChars = reasoningChars, cachedTokens = reply.cachedTokens)
            onReply(result)
            t?.complete()
            if (!probe) recordConnection(preset)
            result
        } catch (e: Throwable) {
            val safe = safeError(e, preset.id == OfficialLlmProvider.ID)
            t?.complete(safe)
            if (!probe) recordConnection(preset, safe)
            throw safe
        }
    }
    suspend fun streamChat(preset: LlmPreset, key: String, messages: JSONArray, tools: JSONArray,
        onText: (String) -> Unit, onUsage: (Long, Long) -> Unit, allowTools: Boolean = true, onCached: (Long) -> Unit = {}): LlmStreamReply {
        val t = kotlin.coroutines.coroutineContext[LlmResponseTrace]
            ?: runCatching { diagnostics?.start("其他/模型检测", preset) }.onFailure {
                FailureNotes.record("digest/LlmClient.kt:87", it)
            }.getOrNull()
        try {
            val r = if (preset.id == OfficialLlmProvider.ID) {
                official().stream(messages.toString(), onText, { _, _ -> }, trace(t), tools.toString())
            } else {
                core(network(preset), preset).stream(preset, key, requestHeaders(preset), messages.toString(), tools.toString(), onText, onUsage, allowTools, trace(t, onCached))
            }
            t?.content(r.content); t?.complete()
            recordConnection(preset)
            return LlmStreamReply(r.content, r.calls.map { LlmToolCall(it.id, it.name, it.arguments, it.extraContent?.let(::JSONObject)) }, r.reasoningContent, t)
        } catch(e: Throwable) {
            val safe = safeError(e, preset.id == OfficialLlmProvider.ID)
            t?.complete(safe)
            recordConnection(preset, safe)
            throw safe
        }
    }
    companion object {
        const val MAX_JSON_OUTPUT_TOKENS = 8192
        /** 先思考时，思考过程也算在输出里；一批 300 句实测要 8000～12000，留足余量免得答一半被截断 */
        const val THINKING_JSON_OUTPUT_TOKENS = 32_768
        /** 服务方明确不接这次请求（内容审核、太长、参数不对）；原样重发不会好。 */
        val REJECTED_STATUS = setOf(400, 413, 422)
        private val MODERATION = listOf("risk", "sensitive", "moderation", "content_filter", "inappropriate", "审核", "敏感", "违规", "不安全")
        private val TOO_LONG = listOf("context", "too long", "too large", "maximum", "length", "过长", "超出", "超过")
        internal fun rejectionDetail(raw: String): String = raw.lowercase().let { text -> when {
            MODERATION.any { it in text } -> "大模型服务认为内容不合规，拒收了这批原话"
            TOO_LONG.any { it in text } -> "这批原话太长，大模型服务拒收"
            else -> "大模型服务拒收了这次请求"
        } }
    }
}
