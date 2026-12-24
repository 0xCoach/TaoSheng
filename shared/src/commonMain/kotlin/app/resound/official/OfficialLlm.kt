package app.resound.official

import app.resound.net.LlmReceiveProgress
import app.resound.net.NetLlmError
import app.resound.net.NetLlmException
import app.resound.net.tokenUsage
import app.resound.net.NetReply
import app.resound.net.NetSseParser
import app.resound.net.NetStreamReply
import app.resound.net.NetworkTrace
import app.resound.net.ServiceErrorKind
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.utils.io.ByteReadChannel
import app.resound.net.SSE_LINE_BYTES
import app.resound.net.fitsSseLine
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

/**
 * 一次官方请求的用途。请求编号每次发送都新取，不能由内容推算：服务端把处理过的编号当作重复请求拒绝，
 * 收到的结果用不上、需要重新请求时，固定编号会让这批内容再也发不出去。是否重发由整理的本机凭据决定。
 */
class OfficialLlmRequest(
    val feature: OfficialPurpose,
    val deterministic: Boolean = false,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<OfficialLlmRequest>
}

/** 计划组需要稳定复现查询和证据回答。预查及别的官方用途沿用服务默认值。 */
object OfficialAskPlan : AbstractCoroutineContextElement(Key) {
    object Key : CoroutineContext.Key<OfficialAskPlan>
    const val TEMPERATURE = 0.1
}

class OfficialLlm(
    private val client: OfficialClient,
    private val requests: OfficialRequests,
    private val settings: OfficialSettings,
    private val dispatcher: CoroutineDispatcher,
    private val now: () -> Long,
    /** 服务端开了体验通道时，体验点走单独的服务商：按处理方名单判断，用体验点的请求带上 experienceConsent */
    private val experienceChannel: Boolean = false,
    private val socketTimedOut: (IOException) -> Boolean = { false },
    /** 点数用完后自动任务先停、到账自动恢复；null 时不拦 */
    val credits: CreditGate? = null,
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
    // 处理方名单基本不变：缓存一天；服务端说名单变了（PROCESSORS_CHANGED）时立刻丢掉重拉
    private var policyCache: Pair<Long, Processors>? = null
    private suspend fun currentPolicy(): Processors {
        policyCache?.let { (at, p) -> if (now() - at in 0 until POLICY_TTL_MS) return p }
        return client.processors().also { policyCache = now() to it }
    }

    suspend fun json(system: String, user: String, trace: NetworkTrace?): NetReply {
        val progress = coroutineContext[LlmReceiveProgress]
        progress?.update(0, 0)
        val context = coroutineContext[OfficialLlmRequest]
        val feature = context?.feature ?: OfficialFeature.Digest
        val messages = buildJsonArray {
            add(buildJsonObject { put("role", "system"); put("content", system) })
            add(buildJsonObject { put("role", "user"); put("content", user) })
        }
        return complete(feature, messages, stream = false, trace = trace) { _, source, inspect ->
            jsonReply(inspect(source.readOfficialText()), trace, progress)
        }
    }

    suspend fun stream(messages: String, onText: (String) -> Unit, onUsage: (Long, Long) -> Unit,
                       trace: NetworkTrace?, tools: String = "[]"): NetStreamReply =
        complete(OfficialFeature.Ask, Json.parseToJsonElement(messages).jsonArray, stream = true, trace = trace,
            tools = Json.parseToJsonElement(tools).jsonArray) { type, source, inspect ->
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
                    val line = source.readUTF8Line(SSE_LINE_BYTES) ?: throw OfficialException(OfficialError.Network)
                    if (!line.fitsSseLine()) throw NetLlmException(NetLlmError.Format)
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
        val reply = usage?.let { app.resound.net.Obj(it.toString()).tokenUsage().copy(content = content.orEmpty()) } ?: NetReply(content.orEmpty(), 0, 0)
        trace?.usage(reply)
        trace?.finishReason(reason)
        trace?.content(reply.content)
        progress?.update(message?.string("reasoning_content")?.length ?: 0, reply.content.length)
        if (reason == "length") throw NetLlmException(NetLlmError.Truncated, usage = reply, truncated = true)
        app.resound.net.NetLlmClient.checkRefused(reason, reply.content, reply)
        if (content == null) throw NetLlmException(NetLlmError.Format, usage = reply)
        return reply
    }

    private suspend fun <T> complete(
        feature: OfficialPurpose, messages: JsonArray, stream: Boolean, trace: NetworkTrace?,
        tools: JsonArray? = null,
        read: suspend (String?, ByteReadChannel, (String) -> JsonObject) -> T,
    ): T = withContext(dispatcher) {
        credits?.admit(feature.wire, auto = coroutineContext[LedgerRun]?.auto == true)
        val config = client.resolveConfig()
        client.featureBlocker(config, feature)?.let { throw OfficialException(it) }
        val policy = if (experienceChannel) currentPolicy() else null
        val isExperiencePolicy = policy?.trainingUse == "unverified"
        val initialRevision = settings.consentedProcessorsRevision.value
        if (!isExperiencePolicy && (initialRevision.isNullOrBlank() || initialRevision in rejectedRevisions.value)) {
            throw OfficialException(OfficialError.ProcessorsChanged)
        }
        var submittedRevision: String? = null
        try {
            trialLock.withLock {
                if (!trialChecked) {
                    if (client.wallet.value?.trialClaimed != true) client.claimTrialIfEligible()
                    trialChecked = true
                }
            }
            // 有体验点就直接用，不弹确认（负责人 2026-12-02 定）
            val usesExperience = isExperiencePolicy &&
                ((client.wallet.value?.trialMillicredits ?: 0) > 0 || client.refreshWallet().trialMillicredits > 0)
            if (usesExperience && policy != null && settings.consentedProcessorsRevision.value != policy.revision) {
                settings.consentProcessors(policy.revision)
                rejectedRevisions.update { it - policy.revision }
            }
            val revision = settings.consentedProcessorsRevision.value
            if (revision.isNullOrBlank() || revision in rejectedRevisions.value || (policy != null && policy.revision != revision)) {
                // 一点都没有时，确认了名单也用不了：直接说点数，不让人白确认一次
                throw OfficialException(if (isExperiencePolicy && (client.wallet.value?.totalMillicredits ?: 1) <= 0) OfficialError.InsufficientCredits
                    else OfficialError.ProcessorsChanged)
            }
            val body = buildJsonObject {
                put("purpose", feature.wire)
                put("splitPurposes", true)
                if (feature == OfficialFeature.Digest && coroutineContext[OfficialLlmRequest]?.deterministic == true) {
                    put("temperature", 0)
                    put("top_k", 1)
                }
                if (usesExperience) put("experienceConsent", "v1")
                put("requestId", newRequestId())
                if (!stream) coroutineContext[BillingTask]?.id?.let { put("taskId", it) }
                // 只影响明细怎么显示；本机记名失败不耽误请求
                coroutineContext[LedgerRun]?.let { run ->
                    put("run", run.wire())
                    run.localName?.let { name -> runCatching { client.runNames?.remember(run.id, name) } }
                }
                put("messages", messages)
                if (!tools.isNullOrEmpty()) put("tools", tools)
                put("stream", stream)
                if (coroutineContext[OfficialAskPlan.Key] != null) put("temperature", OfficialAskPlan.TEMPERATURE)
                coroutineContext[app.resound.ask.core.AskResponseFormat]?.let { put("response_format",it.format.element()) }
                if (stream) putJsonObject("stream_options") { put("include_usage", true) }
                else putJsonObject("response_format") { put("type", "json_object") }
            }
            submittedRevision = revision
            val operation = OfficialOperation.valueOf(feature.wire.replaceFirstChar(Char::uppercaseChar))
            requests.observe(operation) { responseTrace ->
                requests.chat(config.api, body, revision, feature, responseTrace) { status, contentType, source ->
                    trace?.http(status)
                    fun inspect(data: String): JsonObject? = parseObject(data)?.also {
                        responseTrace.inspect(it)
                        acceptCharge(it, data, feature)
                    }
                    if (status !in 200..299) {
                        val payload = inspect(source.readOfficialText())
                        if (!tools.isNullOrEmpty() && status == 400 &&
                            (payload?.get("error") as? JsonObject)?.string("code") == "INVALID_REQUEST") {
                            throw NetLlmException(NetLlmError.Format, status)
                        }
                        val error = payload?.let(::parseError) ?: OfficialException(OfficialError.Unknown)
                        if (feature != OfficialFeature.Ask && (status == 408 || status == 504) &&
                            error.error in setOf(OfficialError.Upstream, OfficialError.Unknown)) {
                            throw NetLlmException(NetLlmError.OfficialTemporary, status, officialError = error.error,
                                diagnosis = ServiceErrorKind.Timeout)
                        }
                        throw error
                    }
                    read(contentType, source) { data ->
                        val frame = inspect(data) ?: throw NetLlmException(NetLlmError.Format)
                        if ("error" in frame) throw parseError(frame)
                        frame
                    }
                }
            }.also { credits?.passed(feature.wire) }
        } catch (e: OfficialException) {
            if (e.error == OfficialError.InsufficientCredits) credits?.refused(feature.wire)
            if (e.error == OfficialError.ProcessorsChanged) {
                if (submittedRevision != null) policyCache = null
                (submittedRevision ?: initialRevision?.takeIf { policy != null && policy.revision != it })?.let { revision ->
                    rejectedRevisions.update { it + revision }
                }
            }
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            if (feature != OfficialFeature.Ask &&
                (e is HttpRequestTimeoutException || e is ConnectTimeoutException || socketTimedOut(e))) {
                throw NetLlmException(NetLlmError.OfficialTemporary, detail = "暂时无法连接官方整理服务，请稍后再试",
                    officialError = OfficialError.Network, diagnosis = ServiceErrorKind.Timeout)
            }
            throw OfficialException(OfficialError.Network)
        }
    }

    private fun acceptCharge(json: JsonObject, raw: String, feature: OfficialPurpose) {
        if ("taoecho_credit_charge" in json) {
            try {
                parseOfficialCharge(raw, feature.group, now(), client.wallet.value)?.let { client.accept(it.wallet) }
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

private const val POLICY_TTL_MS = 24 * 3600_000L
