package app.resound.official

import app.resound.net.LlmReceiveProgress
import app.resound.net.NetLlmError
import app.resound.net.NetLlmException
import app.resound.net.tokenUsage
import app.resound.net.NetReply
import app.resound.net.NetSseParser
import app.resound.net.NetStreamReply
import app.resound.net.NetworkTrace
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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

object DeferExperienceConfirmation : AbstractCoroutineContextElement(Key) {
    object Key : CoroutineContext.Key<DeferExperienceConfirmation>
}

interface ExperienceConsentSettings {
    fun acceptedExperienceRevision(): String?
    fun acceptExperienceRevision(revision: String)
    /** 用户选了“暂不使用”体验点：之后照常整理，改扣已购点数或会员额度 */
    fun declinedExperienceRevision(): String? = null
    fun declineExperienceRevision(revision: String) {}
}

class OfficialLlm(
    private val client: OfficialClient,
    private val requests: OfficialRequests,
    private val settings: OfficialSettings,
    private val dispatcher: CoroutineDispatcher,
    private val now: () -> Long,
    private val experienceSettings: ExperienceConsentSettings? = null,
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
    private val consentLock = Mutex()

    class ExperienceConfirmation internal constructor(val processors: Processors) {
        internal val decision = CompletableDeferred<Boolean>()
        fun resolve(accepted: Boolean) { decision.complete(accepted) }
    }

    private val confirmation = MutableStateFlow<ExperienceConfirmation?>(null)
    val experienceConfirmation = confirmation.asStateFlow()

    /** 后台（定时整理、技能等）遇到体验点还没确认：不等人，记下来，下次打开 App 弹确认；确认后由界面触发补整理 */
    private val pendingExperience = MutableStateFlow<Processors?>(null)
    val experiencePending = pendingExperience.asStateFlow()

    /** 用户在打开 App 时确认了后台记下的体验点处理方 */
    fun acceptPendingExperience(): Boolean {
        val policy = pendingExperience.value ?: return false
        val experience = experienceSettings ?: return false
        experience.acceptExperienceRevision(policy.revision)
        if (settings.consentedProcessorsRevision.value != policy.revision) settings.consentProcessors(policy.revision)
        rejectedRevisions.update { it - policy.revision }
        pendingExperience.value = null
        return true
    }

    /** 暂不使用：记下来，之后照常整理、不用体验点，也不再问 */
    fun dismissPendingExperience() {
        val policy = pendingExperience.value ?: return
        experienceSettings?.declineExperienceRevision(policy.revision)
        pendingExperience.value = null
    }

    // 处理方名单基本不变：缓存一天；服务端说名单变了（PROCESSORS_CHANGED）时立刻丢掉重拉
    private var policyCache: Pair<Long, Processors>? = null
    private suspend fun currentPolicy(): Processors {
        policyCache?.let { (at, p) -> if (now() - at in 0 until POLICY_TTL_MS) return p }
        return client.processors().also { policyCache = now() to it }
    }

    /** 这次是否用体验点：true 用体验点；false 不用（改扣已购点数、会员额度） */
    private suspend fun confirmExperience(policy: Processors, experience: ExperienceConsentSettings): Boolean =
        consentLock.withLock {
            val accepted = experience.acceptedExperienceRevision() == policy.revision
            if (!accepted) {
                if (experience.declinedExperienceRevision() == policy.revision) return@withLock false
                // 后台调用，或者界面不在前台（没人看着确认框）：不干等；这次先不用体验点，打开 App 再问
                if (coroutineContext[DeferExperienceConfirmation.Key] != null || confirmation.subscriptionCount.value == 0) {
                    pendingExperience.value = policy
                    return@withLock false
                }
                val request = ExperienceConfirmation(policy)
                confirmation.value = request
                val decision = try {
                    withTimeoutOrNull(120_000L) { request.decision.await() }
                } finally {
                    confirmation.value = null
                }
                if (decision != true) {
                    if (decision == false) experience.declineExperienceRevision(policy.revision)
                    return@withLock false
                }
                experience.acceptExperienceRevision(policy.revision)
                pendingExperience.value = null
            }
            if (settings.consentedProcessorsRevision.value != policy.revision) settings.consentProcessors(policy.revision)
            rejectedRevisions.update { it - policy.revision }
            true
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
        val reply = usage?.let { app.resound.net.Obj(it.toString()).tokenUsage().copy(content = content.orEmpty()) } ?: NetReply(content.orEmpty(), 0, 0)
        trace?.usage(reply)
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
        val experience = experienceSettings
        val policy = experience?.let { currentPolicy() }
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
            val hasTrial = isExperiencePolicy &&
                ((client.wallet.value?.trialMillicredits ?: 0) > 0 || client.refreshWallet().trialMillicredits > 0)
            val usesExperience = hasTrial && policy != null && experience != null && confirmExperience(policy, experience)
            // 有体验点但不用（没同意或还没问到）：照常整理，改扣已购点数、会员额度
            val paidOnly = hasTrial && !usesExperience
            if (paidOnly) {
                val wallet = client.wallet.value
                if (wallet == null || wallet.paidMillicredits + (wallet.subscriptionMillicredits ?: 0L) <= 0) {
                    // 只有体验点：还没问到的等打开 App 再问；已经拒绝的就是额度不足
                    throw OfficialException(if (pendingExperience.value != null) OfficialError.ProcessorsChanged else OfficialError.InsufficientCredits)
                }
            }
            val revision = if (paidOnly) policy!!.revision else settings.consentedProcessorsRevision.value
            if (revision.isNullOrBlank() || revision in rejectedRevisions.value || (policy != null && policy.revision != revision)) {
                throw OfficialException(OfficialError.ProcessorsChanged)
            }
            val body = buildJsonObject {
                put("purpose", feature.wire)
                if (usesExperience) put("experienceConsent", "v1")
                if (paidOnly) put("creditSource", "paid")
                put("requestId", requestId ?: newRequestId())
                put("messages", messages)
                put("stream", stream)
                if (stream) putJsonObject("stream_options") { put("include_usage", true) }
                else putJsonObject("response_format") { put("type", "json_object") }
            }
            submittedRevision = revision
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
            if (e.error == OfficialError.ProcessorsChanged) {
                if (submittedRevision != null) policyCache = null
                (submittedRevision ?: initialRevision?.takeIf { policy != null && policy.revision != it })?.let { revision ->
                    rejectedRevisions.update { it + revision }
                }
            }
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
