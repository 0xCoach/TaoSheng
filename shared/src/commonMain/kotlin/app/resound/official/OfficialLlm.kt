package app.resound.official

import app.resound.net.LlmReceiveProgress
import app.resound.net.NetLlmError
import app.resound.net.NetLlmException
import app.resound.net.NetReply
import app.resound.net.NetSseParser
import app.resound.net.NetStreamReply
import app.resound.net.NetworkTrace
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import kotlinx.serialization.json.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/** 整理批次重试沿用已有在途凭据。问问的每次模型调用有独立编号。 */
class OfficialLlmRequest(
    val feature: OfficialFeature,
    val requestId: String? = null,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<OfficialLlmRequest>
}

class OfficialLlm(
    private val client: OfficialClient,
    private val requests: OfficialRequests,
    private val settings: OfficialSettings,
    private val dispatcher: CoroutineDispatcher,
    private val now: () -> Long,
    private val newRequestId: () -> String,
) {
    val featureBlockers = client.featureBlockers
    val allowCreditFallback = settings.allowCreditFallback
    private val rejectedRevisions = MutableStateFlow(emptySet<String>())
    val needsProcessorsConsent = combine(settings.consentedProcessorsRevision, rejectedRevisions) { accepted, rejected ->
        accepted.isNullOrBlank() || accepted in rejected
    }.distinctUntilChanged()
    private val trialLock = Mutex()
    private var trialChecked = false

    suspend fun json(system: String, user: String, trace: NetworkTrace?): NetReply {
        val progress = coroutineContext[LlmReceiveProgress]
        progress?.update(0, 0)
        val context = coroutineContext[OfficialLlmRequest]
        val feature = context?.feature ?: OfficialFeature.Digest
        val messages = buildJsonArray {
            add(buildJsonObject { put("role", "system"); put("content", system) })
            add(buildJsonObject { put("role", "user"); put("content", user) })
        }
        return complete(feature, context?.requestId, messages, stream = false, trace = trace) { _, source, inspect ->
            jsonReply(inspect(source.readOfficialText()), trace, progress)
        }
    }

    suspend fun stream(messages: String, onText: (String) -> Unit, onUsage: (Long, Long) -> Unit,
                       trace: NetworkTrace?): NetStreamReply =
        complete(OfficialFeature.Ask, null, Json.parseToJsonElement(messages).jsonArray, stream = true, trace = trace) { type, source, inspect ->
            if (type?.substringBefore(';')?.trim()?.equals("application/json", ignoreCase = true) == true) {
                val reply = jsonReply(inspect(source.readOfficialText()), trace)
                onUsage(reply.promptTokens, reply.completionTokens)
                onText(reply.content)
                return@complete NetStreamReply(reply.content, emptyList(), null)
            }
            val context = currentCoroutineContext()
            var parseFailure: NetLlmException? = null
            val parser = NetSseParser({ delta ->
                context.ensureActive()
                if (parseFailure == null) onText(delta)
            }, onUsage, trace, inspectFrame = { inspect(it) })
            try {
                while (!parser.done) {
                    val line = source.readUTF8Line(256_000) ?: throw OfficialException(OfficialError.Network)
                    if (line.encodeToByteArray().size > 256_000) throw NetLlmException(NetLlmError.Format)
                    try {
                        parser.line(line)
                    } catch (e: NetLlmException) {
                        // 输出被截断时仍读取 [DONE] 之前的扣点回执。
                        if (parseFailure == null) parseFailure = e
                    }
                }
                parseFailure?.let { throw it }
                parser.finish()
            } finally {
                parser.recordPartial()
            }
        }

    private fun jsonReply(response: JsonObject, trace: NetworkTrace?, progress: LlmReceiveProgress? = null): NetReply {
        val choice = (response["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
        val reason = choice?.string("finish_reason")
        val message = choice?.get("message") as? JsonObject
        val content = message?.string("content")
        val usage = response["usage"] as? JsonObject
        val reply = NetReply(content.orEmpty(), usage.tokenCount("prompt_tokens"), usage.tokenCount("completion_tokens"))
        trace?.finishReason(reason)
        trace?.content(reply.content)
        progress?.update(message?.string("reasoning_content")?.length ?: 0, reply.content.length)
        if (reason == "length") throw NetLlmException(NetLlmError.Truncated, usage = reply, truncated = true)
        if (content == null) throw NetLlmException(NetLlmError.Format, usage = reply)
        return reply
    }

    private suspend fun <T> complete(
        feature: OfficialFeature, requestId: String?, messages: JsonArray, stream: Boolean, trace: NetworkTrace?,
        read: suspend (String?, ByteReadChannel, (String) -> JsonObject) -> T,
    ): T = withContext(dispatcher) {
        val config = client.resolveConfig()
        client.featureBlocker(config, feature)?.let { throw OfficialException(it) }
        val revision = settings.consentedProcessorsRevision.value
        if (revision.isNullOrBlank() || revision in rejectedRevisions.value) throw OfficialException(OfficialError.ProcessorsChanged)
        try {
            trialLock.withLock {
                if (!trialChecked) {
                    if (client.wallet.value?.trialClaimed != true) client.claimTrialIfEligible()
                    trialChecked = true
                }
            }
            if (revision in rejectedRevisions.value) throw OfficialException(OfficialError.ProcessorsChanged)
            val body = buildJsonObject {
                put("purpose", feature.wire)
                put("requestId", requestId ?: newRequestId())
                put("messages", messages)
                put("stream", stream)
                if (stream) putJsonObject("stream_options") { put("include_usage", true) }
                else putJsonObject("response_format") { put("type", "json_object") }
            }
            requests.chat(config.api, body, revision) { status, contentType, source ->
                trace?.http(status)
                if (status !in 200..299) {
                    val response = source.readOfficialText()
                    val json = parseObject(response) ?: throw OfficialException(OfficialError.Unknown)
                    acceptCharge(json, response, feature)
                    throw parseError(json)
                }
                read(contentType, source) { data ->
                    val frame = parseObject(data) ?: throw NetLlmException(NetLlmError.Format)
                    acceptCharge(frame, data, feature)
                    if ("error" in frame) throw parseError(frame)
                    frame
                }
            }
        } catch (e: OfficialException) {
            if (e.error == OfficialError.ProcessorsChanged) rejectedRevisions.update { it + revision }
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            throw OfficialException(OfficialError.Network)
        }
    }

    private fun acceptCharge(json: JsonObject, raw: String, feature: OfficialFeature) {
        if ("taoecho_credit_charge" in json) {
            try {
                parseOfficialCharge(raw, feature, now(), client.wallet.value)?.let { client.accept(it.wallet) }
            } catch (e: IllegalArgumentException) {
                if ("error" !in json) throw NetLlmException(NetLlmError.Format)
            } catch (e: NoSuchElementException) {
                if ("error" !in json) throw NetLlmException(NetLlmError.Format)
            }
        }
    }

    private fun parseObject(data: String): JsonObject? =
        runCatching { Json.parseToJsonElement(data) as? JsonObject }.getOrNull()

    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject?.tokenCount(key: String) = (this?.get(key) as? JsonPrimitive)?.longOrNull?.coerceAtLeast(0) ?: 0

    private suspend fun ByteReadChannel.readOfficialText(): String {
        val buffer = StringBuilder()
        while (true) {
            val line = readUTF8Line(2_000_000) ?: break
            if (buffer.length + line.length > 2_000_000) throw NetLlmException(NetLlmError.Format)
            buffer.append(line).append('\n')
        }
        return buffer.toString()
    }
}
