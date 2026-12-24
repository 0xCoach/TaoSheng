package app.resound.official

import app.resound.net.consume
import app.resound.net.limitedText
import app.resound.transcribe.AsrResult
import app.resound.transcribe.AsrSentence
import io.ktor.client.HttpClient
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.math.ceil

enum class OfficialAsrFallbackReason {
    Disabled, InsufficientCredits, TrialNotAccepted, DailyLimit, ServiceDisabled, Paused, Network,
    ConsentRequired, WalletMoved, UpdateRequired, AudioUnavailable, ServiceUnavailable
}

data class OfficialAsrFallback(val segmentId: Long?, val reason: OfficialAsrFallbackReason, val at: Long,
                               val identityError: OfficialError? = null)
internal class OfficialAsrDeclined(val reason: OfficialAsrFallbackReason) : Exception()

class OfficialAudioHttpTransport(private val client: suspend () -> HttpClient) : OfficialTransport {
    override suspend fun send(url: String, headers: List<Pair<String, String>>, body: ByteArray?) =
        client().consume(url, headers, requireNotNull(body), "application/octet-stream") {
            OfficialResponse(it.status.value, it.limitedText(1024 * 1024, "官方转写响应过大"), it.headers[REF_HEADER])
        }
}

internal data class OfficialAsrRequest(val id: String, val format: String, val durationMillis: Long) {
    // S7 联调时在这里对齐查询串与回包。时长和句子时间戳均为毫秒。
    fun path() = "/v1/asr?format=${format.encodeURLParameter()}&durationMs=$durationMillis&requestId=${id.encodeURLParameter()}"
}

internal fun parseOfficialAsr(
    json: JsonElement, request: OfficialAsrRequest, at: Long, previous: Wallet?, accept: (Wallet) -> Wallet,
): AsrResult {
    val charge = requireNotNull(parseOfficialCharge(json.toString(), OfficialFeature.Asr, at, previous))
    require(charge.requestId == request.id)
    accept(charge.wallet)
    val sentences = json.jsonObject.rows("sentences").map {
        val start = it.getValue("startMs").jsonPrimitive.long
        val end = it.getValue("endMs").jsonPrimitive.long
        require(start in 0..end && end <= request.durationMillis)
        AsrSentence(start, end, it.text("text"), it["speakerTag"]?.jsonPrimitive?.contentOrNull)
    }
    return AsrResult(sentences, request.durationMillis, charge.requestId)
}

/** 官方 ASR 的准入与降级。所有入口共享同一实例，直至收到账单回执才放行下一次上传。 */
class OfficialCloudAsr(
    private val client: OfficialClient,
    private val settings: OfficialSettings,
    private val now: () -> Long,
    private val localDay: (Long) -> LongRange,
) {
    private val gate = Mutex()
    private val fallback = MutableStateFlow<OfficialAsrFallback?>(null)
    val lastFallback = fallback.asStateFlow()
    private data class ConsentIssue(val rejected: String?, val expected: String? = null)
    private val consentIssue = MutableStateFlow<ConsentIssue?>(null)
    val needsConsent = combine(settings.cloudAsrEnabled, settings.consentedProcessorsRevision, consentIssue) { enabled, agreed, issue ->
        enabled && (agreed.isNullOrBlank() || (issue != null &&
            if (issue.expected != null) agreed != issue.expected else agreed == issue.rejected))
    }

    /** [chosen]：用户在导入或重做时亲自选了官方，平时的开关没开也照用；处理方同意、余额和每日上限照常检查 */
    suspend fun recognize(
        id: String, segmentId: Long?, format: String, durationMillis: Long,
        networkAllowed: () -> Boolean, readAudio: suspend () -> ByteArray?,
        beforeUpload: suspend () -> Unit, chosen: Boolean = false, local: suspend () -> AsrResult,
    ): AsrResult {
        var identityError: OfficialError? = null
        val reason = try {
            gate.withLock {
                fun checkAllowed() {
                    if (!chosen && !settings.cloudAsrEnabled.value) throw OfficialAsrDeclined(OfficialAsrFallbackReason.Disabled)
                    if (!networkAllowed()) throw OfficialException(OfficialError.Network)
                }
                checkAllowed()
                val revision = settings.consentedProcessorsRevision.value?.takeIf { it.isNotBlank() }
                    ?: throw OfficialException(OfficialError.ProcessorsChanged)
                try {
                    client.asrConfig()
                    val policy = client.asrPolicy()
                    if (revision != policy.revision) {
                        consentIssue.value = ConsentIssue(revision, policy.revision)
                        throw OfficialException(OfficialError.ProcessorsChanged)
                    }
                    consentIssue.value = null
                    val minutes = (client.catalog.value ?: client.refreshCatalog()).minutesPerCredit[OfficialFeature.Asr]
                        ?.takeIf { it > 0 } ?: throw OfficialException(OfficialError.FeatureDisabled)
                    if (durationMillis <= 0) throw OfficialAsrDeclined(OfficialAsrFallbackReason.AudioUnavailable)
                    val estimate = ceil(durationMillis / (60.0 * minutes)).toLong()
                    val wallet = if (client.wallet.value == null) client.claimTrialIfEligible() else client.refreshWallet()
                    val available = if (policy.acceptsTrialCredits) wallet.totalMillicredits
                        else wallet.paidTotalMillicredits
                    // 还有体验点却用不上：和“点数不够”分开说，免得用户看着有余额却不明白
                    if (available < estimate && !policy.acceptsTrialCredits && wallet.trialMillicredits > 0)
                        throw OfficialAsrDeclined(OfficialAsrFallbackReason.TrialNotAccepted)
                    if (available < estimate) throw OfficialException(OfficialError.InsufficientCredits)
                    val cap = settings.cloudAsrDailyCap.value
                    val remaining = cap?.toLong()?.times(1000)?.minus(estimate)
                    val day = localDay(now())
                    if (remaining != null && (remaining < 0 || client.asrChargedOn(day, remaining) > remaining))
                        throw OfficialException(OfficialError.DailyLimit)
                    val audio = readAudio()?.takeIf { it.isNotEmpty() } ?: throw OfficialAsrDeclined(OfficialAsrFallbackReason.AudioUnavailable)
                    fun checkUpload() {
                        checkAllowed()
                        if (settings.consentedProcessorsRevision.value != revision)
                            throw OfficialException(OfficialError.ProcessorsChanged)
                        val latestCap = settings.cloudAsrDailyCap.value
                        if (latestCap != null && (cap == null || latestCap < cap || localDay(now()) != day))
                            throw OfficialException(OfficialError.DailyLimit)
                    }
                    checkUpload()
                    beforeUpload()
                    return client.recognizeAsr(OfficialAsrRequest(id, format, durationMillis), audio, revision, now(),
                        currentCoroutineContext()[LedgerRun] ?: LedgerRun.liveTranscription(day.first), ::checkUpload)
                } catch (e: OfficialException) {
                    if (e.error == OfficialError.ProcessorsChanged && consentIssue.value == null)
                        consentIssue.value = ConsentIssue(revision)
                    throw e
                }
            }
        } catch (e: OfficialAsrDeclined) {
            e.reason
        } catch (e: OfficialException) {
            when (e.error) {
                OfficialError.InsufficientCredits -> OfficialAsrFallbackReason.InsufficientCredits
                OfficialError.DailyLimit -> OfficialAsrFallbackReason.DailyLimit
                OfficialError.FeatureDisabled -> OfficialAsrFallbackReason.ServiceDisabled
                OfficialError.WalletFrozen -> OfficialAsrFallbackReason.Paused
                OfficialError.Network -> OfficialAsrFallbackReason.Network
                OfficialError.ProcessorsChanged -> OfficialAsrFallbackReason.ConsentRequired
                OfficialError.IdentityLost -> {
                    identityError = e.error
                    OfficialAsrFallbackReason.ServiceUnavailable
                }
                OfficialError.WalletMoved -> OfficialAsrFallbackReason.WalletMoved
                OfficialError.UpdateRequired -> OfficialAsrFallbackReason.UpdateRequired
                else -> OfficialAsrFallbackReason.ServiceUnavailable
            }
        }
        fallback.value = OfficialAsrFallback(segmentId, reason, now(), identityError)
        return local()
    }
}
