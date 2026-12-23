package app.resound.net

import app.resound.diagnostics.FailureNotes

import app.resound.digest.LlmPreset
import app.resound.digest.HeaderEntry
import io.ktor.client.HttpClient
import io.ktor.client.statement.*
import io.ktor.utils.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException

/** 远程与本地服务通用的等待超时提示（议题 #46：慢速链路下不能只说“本地模型加载慢”） */
const val WAIT_TIMEOUT_TEXT = "等待超时：网络较慢或服务处理时间较长（本地模型首次加载也会较慢），稍后再试"

interface NetworkTrace {
    fun http(status: Int)
    fun content(text: String)
    fun finishReason(reason: String?)
    fun usage(reply: NetReply) {}
}
enum class NetLlmError { Auth, Quota, RateLimit, Network, Server, Format, TooSlow, Truncated, OfficialNeedsUser, OfficialTemporary }
data class NetReply(val content: String, val promptTokens: Long, val completionTokens: Long, val cachedTokens: Long = 0)
data class NetToolCall(val id: String, val name: String, val arguments: String, val extraContent: String?)
data class NetStreamReply(val content: String, val calls: List<NetToolCall>, val reasoningContent: String?)
/** [silent]：超时前模型一个字（含思考）都没输出，说明服务卡住了，切小重发没用。
 * [received]：失败时服务返回的原文，只给界面说明原因用（见 ServiceReply），不进 message 和日志。 */
class NetLlmException(val type: NetLlmError, val status: Int = 0, val detail: String? = null,
    val usage: NetReply? = null, val truncated: Boolean = false, val silent: Boolean = false,
    val officialError: app.resound.official.OfficialError? = null, val diagnosis: ServiceErrorKind? = null,
    val received: String? = null,
    /** 截断时模型在思考：放宽输出上限可能就够，不必缩小内容 */
    val thinking: Boolean = false) : Exception(detail) {
    companion object { const val TRUNCATED = "回答没写完就被截断了：模型思考太久，可在设置里关掉深度思考或换个模型" }
}
/** client 和已校验的候选地址由平台装配；不会读取设置、时钟、密钥或创建平台实现。 */
class NetLlmClient(private val client: HttpClient, private val bases: List<String>,
    private val callTimeout: Long, private val streamSupport: JsonStreamSupport? = null, private val networkError: (Throwable) -> String) {
    suspend fun chat(preset: LlmPreset, key: String, headers: List<HeaderEntry>, system: String, user: String,
        thinking: Boolean, trace: NetworkTrace?): NetReply {
        val body = Obj().put("model", preset.model).put("messages", Arr()
            .put(Obj().put("role", "system").put("content", system))
            .put(Obj().put("role", "user").put("content", user)))
            .put("response_format", Obj().put("type", "json_object"))
            .put("temperature", 0.2).put("max_tokens", MAX_JSON_OUTPUT_TOKENS)
        // 先按 JSON 用途配置选项，再启用传输流式，避免套用问问的小输出上限。
        applyNetOptions(preset, body, thinking)
        val receive = JsonLlmReceive(client, bases, streamSupport, networkError)
        val selectedHeaders = networkHeaders(key, headers)
        return roomyWhenThinking(preset, body) { receive.chat(preset, selectedHeaders, body, trace) }
    }
    /**
     * 卡 363：有的服务不管开关都会思考，思考过程占掉输出上限，正文就写不完。
     * 只在真的因此截断时放宽上限重发一次，成功才记住，下次直接用。各家能接受的上限不同，
     * 放宽后没成功一律按原上限的结果处理：不能让用户原本能用的服务因为我们放宽而报错，
     * 更不能把“上限太大”的拒收当成内容被拒，那会跳过原话。
     */
    private suspend fun roomyWhenThinking(preset: LlmPreset, body: Obj, send: suspend () -> NetReply): NetReply {
        val field = if (body.has("max_completion_tokens")) "max_completion_tokens" else "max_tokens"
        val limit = body.optInt(field, 0)
        if (limit !in 1 until THINKING_JSON_OUTPUT_TOKENS) return send()
        suspend fun roomy(): NetReply { body.put(field, THINKING_JSON_OUTPUT_TOKENS); return send() }
        suspend fun usual(): NetReply { body.put(field, limit); return send() }
        if (streamSupport?.roomyOutput(preset) == true) try { return roomy() } catch (e: NetLlmException) {
            if (e.status !in REJECTED_STATUS) throw e
            return usual().also { streamSupport.rememberRoomyOutput(preset, false) }
        }
        try { return usual() } catch (cut: NetLlmException) {
            if (!cut.truncated || !cut.thinking) throw cut
            val reply = try { roomy() } catch (_: NetLlmException) { throw cut }
            streamSupport?.rememberRoomyOutput(preset, true)
            return cut.usage?.let { reply.copy(promptTokens = reply.promptTokens + it.promptTokens,
                completionTokens = reply.completionTokens + it.completionTokens, cachedTokens = reply.cachedTokens + it.cachedTokens) } ?: reply
        }
    }
    /** 既有轻量检测探针保留原来的非流式与 deadline。 */
    suspend fun probe(preset: LlmPreset, key: String, headers: List<HeaderEntry>, system: String, user: String,
        thinking: Boolean, trace: NetworkTrace?, connectionOnly: Boolean = false): NetReply = deadline {
        val messages = Arr()
        if (!connectionOnly) messages.put(Obj().put("role", "system").put("content", system))
        messages.put(Obj().put("role", "user").put("content", user))
        val body = Obj().put("model", preset.model).put("messages", messages)
            .put("temperature", 0.2).put("max_tokens", MAX_JSON_OUTPUT_TOKENS)
        if (!connectionOnly) body.put("response_format", Obj().put("type", "json_object"))
        applyNetOptions(preset, body, thinking, adaptiveJson = false)
        if (connectionOnly) {
            val limitField = if (body.has("max_completion_tokens")) "max_completion_tokens" else "max_tokens"
            body.put(limitField, 5)
        }
        val selectedHeaders = networkHeaders(key, headers)
        try {
            for ((index, base) in bases.withIndex()) {
                val result = client.consume("$base/chat/completions", selectedHeaders, body.toString().encodeToByteArray()) { response ->
                    trace?.http(response.status.value)
                    val raw = if (connectionOnly) response.limitedText(64_000, "服务商响应格式异常") else response.bodyAsText()
                    if (response.status.value in setOf(404, 405) && index < bases.lastIndex &&
                        (response.status.value == 405 || serviceErrorKind(0, raw) != ServiceErrorKind.Model)) return@consume null
                    trace?.content(raw)
                    val json = runCatching { Obj(raw) }.onFailure {
                        FailureNotes.record("net/NetLlmClient.kt:43", it)
                    }.getOrNull()
                    val usage = json?.optJSONObject("usage")?.tokenUsage()?.also { trace?.usage(it) }
                    if (response.status.value !in 200..299) throw httpError(response.status.value, usage, raw)
                    if (json?.has("error") == true) throw httpError(response.status.value, usage, raw)
                    trace?.finishReason(json?.optJSONArray("choices")?.optJSONObject(0)?.optString("finish_reason")?.takeUnless { it == "null" })
                    val content = json?.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content")
                        ?: throw NetLlmException(NetLlmError.Format, usage = usage, received = raw.take(4_000))
                    trace?.content(content)
                    usage?.copy(content = content) ?: NetReply(content, 0, 0)
                }
                if (result != null) return@deadline result
            }
            throw NetLlmException(NetLlmError.Format)
        } catch (e: CancellationException) { throw e }
        catch (e: NetLlmException) { throw e }
        catch (e: Exception) { throw NetLlmException(NetLlmError.Network, detail = networkError(e)) }
    }
    suspend fun stream(preset: LlmPreset, key: String, headers: List<HeaderEntry>, messages: String, tools: String,
        onText: (String) -> Unit, onUsage: (Long, Long) -> Unit, allowTools: Boolean, trace: NetworkTrace?): NetStreamReply = deadline {
        val toolArray = Arr(tools)
        val body = Obj().put("model", preset.model).put("messages", Arr(messages))
            .put("stream", true).put("stream_options", Obj().put("include_usage", true))
            .put("temperature", 0.2).put("max_tokens", 4096)
        if (toolArray.length() > 0) body.put("tools", toolArray).put("tool_choice", if (allowTools) "auto" else "none")
        applyNetOptions(preset, body, adaptiveJson = false)
        currentCoroutineContext()[app.resound.ask.core.AskResponseFormat]?.let { body.put("response_format",it.format) }
        val selectedHeaders = networkHeaders(key, headers)
        val requestBytes = body.toString().encodeToByteArray()
        try {
            for ((index, base) in bases.withIndex()) {
                val result = client.consume("$base/chat/completions", selectedHeaders, requestBytes) { response ->
                    val status = response.status.value
                    if (status in setOf(404, 405) && index < bases.lastIndex) return@consume null
                    trace?.http(status)
                    if (status !in 200..299) {
                        val raw = runCatching { response.bodyAsText() }.getOrDefault("")
                        runCatching { Obj(raw).optJSONObject("usage") }.onFailure {
                            FailureNotes.record("net/NetLlmClient.kt:75", it)
                        }.getOrNull()?.tokenUsage()?.let { trace?.usage(it); onUsage(it.promptTokens, it.completionTokens) }
                        throw httpError(status, raw = raw)
                    }
                    val context = currentCoroutineContext()
                    val parser = NetSseParser({ context.ensureActive(); onText(it) }, onUsage, trace)
                    val source = response.bodyAsChannel()
                    try {
                        while (!parser.done) {
                            context.ensureActive()
                            val line = source.readUTF8Line(SSE_LINE_BYTES) ?: throw NetLlmException(NetLlmError.Network, detail = networkError(UnexpectedEnd()))
                            if (!line.fitsSseLine()) throw NetLlmException(NetLlmError.Network,detail=networkError(UnexpectedEnd()))
                            parser.line(line)
                        }
                        parser.finish()
                    } finally { parser.recordPartial() }
                }
                if (result != null) return@deadline result
            }
            throw NetLlmException(NetLlmError.Format)
        } catch (e: CancellationException) { throw e }
        catch (e: NetLlmException) { throw e }
        catch (e: IOException) { throw NetLlmException(NetLlmError.Network, detail = networkError(e)) }
        catch (caught: Exception) {
            FailureNotes.record("net/NetLlmClient.kt:97", caught)
            throw NetLlmException(NetLlmError.Format) }
    }
    /** LLM 的路径探测共用一次 call deadline，不能每换一次路径就重新计时。 */
    private suspend fun <T> deadline(block: suspend () -> T): T = try {
        if(callTimeout > 0) withTimeout(callTimeout) { block() } else block()
    } catch(e: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        throw NetLlmException(NetLlmError.Network, detail = WAIT_TIMEOUT_TEXT, diagnosis = ServiceErrorKind.Timeout)
    }
    private class UnexpectedEnd : Exception()
    companion object {
        const val MAX_JSON_OUTPUT_TOKENS = 8192
        const val THINKING_JSON_OUTPUT_TOKENS = 32768
        private val REJECTED_STATUS = setOf(400, 413, 422)
        /** 有的服务商审核不通过时也回 200，只在结束原因里写明，正文是空的或一句婉拒：按拒收处理，重发同样内容没有用。 */
        fun checkRefused(reason: String?, content: String, usage: NetReply?) {
            if (reason == "content_filter" && !content.trimEnd().removeSuffix("```").trimEnd().endsWith("}")) throw httpError(400, usage, reason)
        }
        fun httpError(status: Int, usage: NetReply? = null, raw: String = ""): NetLlmException {
            val diagnosis = serviceErrorKind(status, raw)
            val received = raw.ifBlank { null }?.take(4_000)
            if (status in REJECTED_STATUS) {
                val text = raw.lowercase()
                val detail = when {
                    listOf("risk", "sensitive", "moderation", "content_filter", "inappropriate", "审核", "敏感", "违规", "不安全").any { it in text } -> "大模型服务认为内容不合规，拒收了这批原话"
                    listOf("context", "too long", "too large", "maximum", "length", "过长", "超出", "超过").any { it in text } -> "这批原话太长，大模型服务拒收"
                    else -> "大模型服务拒收了这次请求"
                }
                return NetLlmException(NetLlmError.Server, status, detail, usage, diagnosis = diagnosis, received = received)
            }
            if (status == 429) {
                // 卡 220：429 不一定是“太频繁”：智谱免费模型并发 1、模型过载、欠费都回 429，读出错误码说清楚
                val (type, detail) = rateLimitReason(raw)
                return NetLlmException(type, status, detail, usage, diagnosis = diagnosis, received = received)
            }
            return NetLlmException(when(status) { 401,403 -> NetLlmError.Auth; 402 -> NetLlmError.Quota; else -> NetLlmError.Server }, status, usage = usage, diagnosis = diagnosis, received = received)
        }
    }
}
