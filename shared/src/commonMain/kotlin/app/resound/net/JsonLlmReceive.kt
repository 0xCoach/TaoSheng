package app.resound.net

import app.resound.digest.LlmPreset
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.*
import kotlinx.io.readByteArray
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** 只传累计字数，不传播或保存思考正文。每次请求从零开始。 */
class LlmReceiveProgress(val update: (reasoningChars: Int, contentChars: Int) -> Unit) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<LlmReceiveProgress>
}

/** 极小配置探针保持原传输与时限；通过上下文保留业务请求的可注入性。 */
class LlmProbeRequest : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<LlmProbeRequest>
}

/** 本机能力缓存，由装配层提供持久化；探针不经过这里。 */
interface JsonStreamSupport {
    fun nonStreaming(preset: LlmPreset): Boolean
    fun rememberNonStreaming(preset: LlmPreset)
    /** 卡 363：这个模型会自己思考、默认输出上限不够用，而且服务接受更大的上限 */
    fun roomyOutput(preset: LlmPreset): Boolean = false
    fun rememberRoomyOutput(preset: LlmPreset, roomy: Boolean) {}
}

internal class JsonLlmReceive(private val client: HttpClient, private val bases: List<String>,
    private val support: JsonStreamSupport?, private val networkError: (Throwable) -> String) {
    suspend fun chat(preset: LlmPreset, headers: List<Pair<String, String>>, body: Obj, trace: NetworkTrace?): NetReply {
        val progress = currentCoroutineContext()[LlmReceiveProgress]
        progress?.update(0, 0)
        // 卡 226：模型输出过正文或思考就记下；超时时据此区分"卡住没响应"和"在写但太慢"。
        var heard = false
        return try {
            withTimeout(TOTAL_MS) {
                var streaming = support?.nonStreaming(preset) != true
                for ((index, base) in bases.withIndex()) {
                    var retry = true
                    while (retry) {
                        retry = false
                        if (streaming) body.put("stream", true).put("stream_options", Obj().put("include_usage", true))
                        else { body.put("stream", false); body.remove("stream_options") }
                        val result = idle(if (streaming) IDLE_MS else PLAIN_IDLE_MS) { tick ->
                            client.preparePost("$base/chat/completions") {
                                // 与其余请求一致：显式 UTF-8，按字节发，个别服务不写字符集会把中文读乱。
                                wireHeaders(headers); contentType(ContentType.parse("application/json; charset=utf-8")); setBody(body.toString().encodeToByteArray())
                                // 总上限由外层统一覆盖路径探测和回退；socket 由字节级 watchdog 负责。
                                timeout { requestTimeoutMillis = Long.MAX_VALUE; socketTimeoutMillis = Long.MAX_VALUE; connectTimeoutMillis = 15_000 }
                            }.execute { response ->
                                tick()
                                val status = response.status.value
                                trace?.http(status)
                                if (status in setOf(404, 405) && index < bases.lastIndex) return@execute null
                                val source = response.bodyAsChannel()
                                val sse = response.headers[HttpHeaders.ContentType]?.substringBefore(';')?.trim()?.equals("text/event-stream", true) == true
                                val prefix = if (status in 200..299 && streaming && !sse) readPrefix(source, tick) else null
                                if (status in 200..299 && (sse || prefix?.sseStart != null)) {
                                    receiveSse(source, tick, trace, progress, prefix) { heard = true }
                                } else {
                                    val raw = receiveText(source, tick, prefix?.bytes)
                                    if (streaming && status in 400..499 && status != 429 && rejectsStream(raw)) {
                                        support?.rememberNonStreaming(preset)
                                        streaming = false; retry = true
                                        return@execute null
                                    }
                                    val json = runCatching { Obj(raw) }.getOrNull()
                                    val usage = usage(json)?.also { trace?.usage(it) }
                                    if (status !in 200..299 || json?.has("error") == true) throw NetLlmClient.httpError(status, usage, raw)
                                    val choice = json?.optJSONArray("choices")?.optJSONObject(0)
                                    val reason = choice?.optString("finish_reason")?.takeUnless { it.isBlank() || it == "null" }
                                    trace?.finishReason(reason)
                                    val message = choice?.optJSONObject("message")
                                    val content = message?.takeUnless { it.isNull("content") }?.optString("content").orEmpty()
                                    val thinking = listOf("reasoning_content", "reasoning").sumOf { field ->
                                        message?.takeUnless { it.isNull(field) }?.optString(field)?.length ?: 0
                                    }
                                    progress?.update(thinking, content.length); trace?.content(content)
                                    if (reason == "length") throw truncated(usage, ranOutThinking(thinking, content))
                                    NetLlmClient.checkRefused(reason, content, usage)
                                    if (message == null || message.isNull("content")) throw NetLlmException(NetLlmError.Format, usage = usage, received = raw.take(4_000))
                                    usage?.copy(content = content) ?: NetReply(content, 0, 0)
                                }
                            }
                        }
                        if (result != null) return@withTimeout result
                    }
                }
                throw NetLlmException(NetLlmError.Format)
            }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            throw NetLlmException(NetLlmError.TooSlow, detail = WAIT_TIMEOUT_TEXT, silent = !heard)
        } catch (e: CancellationException) { throw e }
          catch (e: NetLlmException) {
              throw if (e.type == NetLlmError.TooSlow && !heard && !e.silent)
                  NetLlmException(e.type, e.status, e.detail, e.usage, e.truncated, silent = true) else e
          }
          catch (e: Exception) {
              app.resound.diagnostics.FailureNotes.record("net/JsonLlmReceive.kt:transport", e)
              throw NetLlmException(NetLlmError.Network, detail = networkError(e))
          }
    }

    /** 字节到达即刷新（含不完整行、注释和心跳），不能把 readLine 的结束误当作活跃度。 */
    private suspend fun <T> idle(millis: Long, block: suspend (() -> Unit) -> T): T = coroutineScope {
        val ticks = Channel<Unit>(Channel.CONFLATED)
        val watchdog = launch {
            while (true) {
                if (withTimeoutOrNull(millis) { ticks.receive(); true } == null)
                    throw NetLlmException(NetLlmError.TooSlow, detail = WAIT_TIMEOUT_TEXT)
            }
        }
        try { block { ticks.trySend(Unit) } } finally {
            // receive 的快速路径可能在取消后继续读已就绪的 tick；先等监视器退出再关闭通道。
            withContext(NonCancellable) { watchdog.cancelAndJoin(); ticks.close() }
        }
    }

    private data class ResponsePrefix(val bytes: ByteArray, val sseStart: Int? = null)

    /** 流式请求允许按响应开头识别 SSE，保留预读字节供所选解析器消费。 */
    private suspend fun readPrefix(source: ByteReadChannel, tick: () -> Unit): ResponsePrefix {
        val buffer = kotlinx.io.Buffer()
        val bytes = ByteArray(8192)
        val marker = "data:"
        var start = 0
        var matched = 0
        while (true) {
            val n = source.readAvailable(bytes)
            if (n < 0) return ResponsePrefix(buffer.readByteArray())
            if (n == 0) continue
            tick()
            buffer.write(bytes, 0, n)
            if (buffer.size > MAX_RESPONSE_SIZE) throw NetLlmException(NetLlmError.Format)
            for (i in 0 until n) {
                val b = bytes[i]
                if (matched == 0 && b >= 0 && b.toInt().toChar().isWhitespace()) {
                    start++
                    continue
                }
                if (b != marker[matched].code.toByte()) return ResponsePrefix(buffer.readByteArray())
                matched++
                if (matched == marker.length) return ResponsePrefix(buffer.readByteArray(), start)
            }
        }
    }

    private suspend fun receiveText(source: ByteReadChannel, tick: () -> Unit, prefix: ByteArray?): String {
        val buffer = kotlinx.io.Buffer()
        prefix?.let { buffer.write(it, 0, it.size) }
        val bytes = ByteArray(8192)
        while (true) {
            val n = source.readAvailable(bytes)
            if (n < 0) break
            if (n == 0) continue
            tick(); buffer.write(bytes, 0, n)
            if (buffer.size > MAX_RESPONSE_SIZE) throw NetLlmException(NetLlmError.Format)
        }
        return buffer.readByteArray().decodeToString()
    }

    private suspend fun receiveSse(source: ByteReadChannel, tick: () -> Unit, trace: NetworkTrace?, progress: LlmReceiveProgress?,
        prefix: ResponsePrefix?, heard: () -> Unit): NetReply {
        val text = StringBuilder()
        var reasoningChars = 0
        var tokens: NetReply? = null
        var finish: String? = null
        var done = false
        val data = StringBuilder()
        fun dispatch() {
            val payload = data.toString().trim(); data.clear()
            if (payload.isEmpty()) return
            if (payload == "[DONE]") { done = true; return }
            val json = try { Obj(payload) } catch (_: Exception) { throw NetLlmException(NetLlmError.Format) }
            if (json.has("error")) throw NetLlmClient.httpError(200, raw = json.toString())
            usage(json)?.let { tokens = it; trace?.usage(it) }
            val choices = json.optJSONArray("choices") ?: return
            for (i in 0 until choices.length()) {
                val choice = choices.optJSONObject(i) ?: continue
                if (choice.optInt("index", 0) != 0) continue
                if (!choice.isNull("finish_reason")) choice.optString("finish_reason").takeIf { it.isNotBlank() }?.let {
                    finish = it; trace?.finishReason(it)
                }
                val delta = choice.optJSONObject("delta") ?: continue
                if (!delta.isNull("content")) text.append(delta.optString("content"))
                for (field in listOf("reasoning_content", "reasoning")) {
                    if (!delta.isNull(field)) reasoningChars += delta.optString(field).length
                }
                if (text.length + reasoningChars > MAX_RESPONSE_SIZE) throw NetLlmException(NetLlmError.Format)
                if (text.isNotEmpty() || reasoningChars > 0) heard()
                progress?.update(reasoningChars, text.length)
            }
        }
        val line = kotlinx.io.Buffer()
        val bytes = ByteArray(8192)
        var previousCr = false
        fun endLine() {
            val value = line.readByteArray().decodeToString()
            if (value.isEmpty()) dispatch()
            else if (value.startsWith("data:")) {
                data.append(value.substring(5).removePrefix(" ")).append('\n')
                if (data.length > 256_000) throw NetLlmException(NetLlmError.Format)
            }
        }
        var receivedBytes = prefix?.bytes?.size ?: 0
        fun consume(chunk: ByteArray, start: Int, end: Int) {
            for (i in start until end) {
                val b = chunk[i]
                if (b == 13.toByte()) { endLine(); previousCr = true }
                else {
                    if (b == 10.toByte()) { if (!previousCr) endLine() }
                    else { line.writeByte(b); if (line.size > 256_000) throw NetLlmException(NetLlmError.Format) }
                    previousCr = false
                }
                if (done) break
            }
        }
        suspend fun readChunk(): Boolean {
            val n = source.readAvailable(bytes)
            if (n < 0) {
                if (line.size > 0) endLine()
                dispatch()
                return false
            }
            if (n > 0) {
                tick()
                if (prefix != null) {
                    receivedBytes += n
                    if (receivedBytes > MAX_RESPONSE_SIZE) throw NetLlmException(NetLlmError.Format)
                }
                consume(bytes, 0, n)
            }
            return true
        }
        try {
            prefix?.let { consume(it.bytes, checkNotNull(it.sseStart), it.bytes.size) }
            while (!done && finish == null && readChunk()) { /* 读正文 */ }
            if (!done && finish != null) {
                // 回答已结束，给单独发送的用量和结束标记留一小段接收时间。
                withTimeoutOrNull(SSE_TAIL_MS) { while (!done && readChunk()) { /* 读尾部事件 */ } }
            }
            if (finish == "length") throw truncated(tokens, ranOutThinking(reasoningChars, text))
            NetLlmClient.checkRefused(finish, text.toString(), tokens)
            if (!done && finish == null) throw NetLlmException(NetLlmError.Network, detail = "模型响应中断，稍后重试", usage = tokens)
            // 各家结束标记不统一（stop/eos/end_turn…），除截断外交给后面的 JSON 校验判断内容是否完整。
            return tokens?.copy(content = text.toString()) ?: NetReply(text.toString(), 0, 0)
        } finally { trace?.content(text.toString()) }
    }
    private fun usage(json: Obj?) = json?.optJSONObject("usage")?.tokenUsage()
    private fun truncated(usage: NetReply?, thinking: Boolean) = NetLlmException(NetLlmError.Truncated,
        detail = "回答没写完就被截断了，正在尝试缩小每批内容", usage = usage, truncated = true, thinking = thinking)
    /** 思考过程占掉了输出上限。有的服务把思考写在正文的 <think> 里，有的不返回思考、正文是空的 */
    private fun ranOutThinking(reasoningChars: Int, content: CharSequence) =
        reasoningChars > 0 || content.isBlank() || content.trimStart().startsWith("<think>")
    companion object {
        const val IDLE_MS = 90_000L
        const val PLAIN_IDLE_MS = 300_000L
        const val TOTAL_MS = 600_000L
        private const val SSE_TAIL_MS = 1_000L
        private const val MAX_RESPONSE_SIZE = 2_000_000
    }
}

/**
 * 服务明确拒绝 stream 参数才记成“不支持流式”。中转常见的 “upstream error / upstream_error” 也含 stream，
 * 偶发一次就永久关掉流式会让这个模型再也看不到接收进度。
 */
internal fun rejectsStream(raw: String): Boolean {
    val text = raw.replace(Regex("(?i)up_?stream"), "")
    return Regex("(?i)(\\bstream\\b|\"stream\"|'stream'|stream_options)").containsMatchIn(text) &&
        Regex("(?i)unsupported|not support|invalid|unknown|unrecognized|not allowed|not permitted|extra|不支持|无效|未知").containsMatchIn(text)
}

