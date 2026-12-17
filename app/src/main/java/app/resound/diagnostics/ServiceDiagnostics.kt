package app.resound.diagnostics

import android.content.Context
import android.content.SharedPreferences
import app.resound.digest.LlmError
import app.resound.digest.LlmException
import app.resound.net.ServiceErrorKind
import app.resound.net.WAIT_TIMEOUT_TEXT
import app.resound.transcribe.AsrError
import app.resound.transcribe.AsrException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

class DiagnosticService private constructor(internal val key: String) {
    companion object {
        fun llm(providerId: String) = DiagnosticService("llm-$providerId")
        fun doubao(plan: Boolean) = DiagnosticService(if (plan) "asr-doubao-plan" else "asr-doubao")
        fun customAsr(api: app.resound.transcribe.CustomAsrApi) = DiagnosticService("asr-custom-${api.name}")
    }
}

data class ServiceConclusion internal constructor(val reason: String, val action: String) {
    val text get() = "$reason。$action。"
}

internal data class ServiceFailure(val kind: ServiceErrorKind, val status: Int? = null) {
    /** 议题 #113：每类结论都带上状态码，归类不准时用户也能分辨；不带服务返回的原文。 */
    val conclusion: ServiceConclusion get() = base.let { it.copy(reason = it.reason + statusSuffix) }
    private val statusSuffix get() = status?.takeIf { it in 300..599 && kind != ServiceErrorKind.Other }?.let { "（HTTP $it）" } ?: ""
    private val base: ServiceConclusion get() = when (kind) {
        ServiceErrorKind.Auth -> ServiceConclusion("密钥无效或已过期", "到服务商控制台确认权限或重新生成密钥后填进来")
        ServiceErrorKind.Quota -> ServiceConclusion("服务商账户余额不足或额度已用完", "到服务商控制台补充额度或换个密钥")
        ServiceErrorKind.RateLimit -> ServiceConclusion("请求太频繁，服务商限流了", "稍后再试，持续遇到时减少同时发出的请求")
        ServiceErrorKind.Model -> ServiceConclusion("模型名不对或这个密钥没开通该模型", "检查服务地址、模型名和服务商控制台的模型权限")
        ServiceErrorKind.Network -> ServiceConclusion("连不上服务商", "检查网络，自定义地址也请核对拼写和证书")
        ServiceErrorKind.Timeout -> ServiceConclusion("服务商响应太慢", "检查网络后稍等片刻再试")
        ServiceErrorKind.Other -> ServiceConclusion(
            "服务商返回了错误" + (status?.takeIf { it in 300..599 }?.let { "（HTTP $it）" } ?: ""),
            "稍后再试，持续遇到时检查服务商设置",
        )
    }

    companion object {
        fun from(error: Throwable): ServiceFailure = when (error) {
            is LlmException -> ServiceFailure(error.diagnosis ?: when (error.type) {
                LlmError.Auth -> ServiceErrorKind.Auth
                LlmError.Quota -> ServiceErrorKind.Quota
                LlmError.RateLimit -> ServiceErrorKind.RateLimit
                LlmError.Network -> if (error.detail == WAIT_TIMEOUT_TEXT) ServiceErrorKind.Timeout else ServiceErrorKind.Network
                LlmError.TooSlow -> ServiceErrorKind.Timeout
                else -> ServiceErrorKind.Other
            }, error.status)
            is AsrException -> ServiceFailure(error.diagnosis ?: when {
                error.concurrencyLimited -> ServiceErrorKind.RateLimit
                error.type == AsrError.Auth -> ServiceErrorKind.Auth
                error.type == AsrError.Timeout || error.detail == WAIT_TIMEOUT_TEXT -> ServiceErrorKind.Timeout
                error.type == AsrError.Network -> ServiceErrorKind.Network
                else -> ServiceErrorKind.Other
            }, error.status)
            is IOException -> ServiceFailure(ServiceErrorKind.Network)
            else -> ServiceFailure(ServiceErrorKind.Other)
        }
    }
}

internal enum class IdentityStatus(val label: String) {
    Normal("正常"), Pending("待确认"), Missing("密钥不存在"), ReadFailed("密钥库读取失败"), Recovered("已找回")
}

/** 本机独立偏好。每个服务仅保留一条分类、时间和 HTTP 状态码。 */
class ServiceDiagnostics internal constructor(private val prefs: SharedPreferences, private val now: () -> Long) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences("service-diagnostics", Context.MODE_PRIVATE),
        System::currentTimeMillis,
    )

    internal fun recordIdentity(status: IdentityStatus) {
        runCatching {
            val key = "identity-${status.name}"
            prefs.edit().putLong(key, prefs.getLong(key, 0) + 1).putLong("$key-at", now()).apply()
        }
    }

    internal fun identitySummary(): String = IdentityStatus.entries.mapNotNull { status ->
        val key = "identity-${status.name}"
        val count = prefs.getLong(key, 0)
        if (count == 0L) null else "${status.label} ${count}次 最近${java.time.Instant.ofEpochMilli(prefs.getLong("$key-at", 0))}"
    }.joinToString("；", prefix = "官方设备身份 ")

    fun latestConclusion(service: DiagnosticService): ServiceConclusion? = recent(service)?.first

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeConclusion(service: DiagnosticService): Flow<ServiceConclusion?> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == service.key) trySend(Unit)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(Unit)
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.transformLatest {
        val current = recent(service)
        emit(current?.first)
        if (current != null) {
            delay(current.second)
            emit(null)
        }
    }.distinctUntilChanged()

    fun clear(service: DiagnosticService) = record(service, null)

    internal fun record(service: DiagnosticService, failure: ServiceFailure?) {
        runCatching {
            val editor = prefs.edit()
            if (failure == null) editor.remove(service.key)
            else editor.putString(service.key, "${now()},${failure.kind.name},${failure.status ?: 0}")
            editor.apply()
        }
    }

    private fun recent(service: DiagnosticService): Pair<ServiceConclusion, Long>? {
        val fields = prefs.getString(service.key, null)?.split(',') ?: return null
        val at = fields.getOrNull(0)?.toLongOrNull() ?: return null
        val age = now() - at
        if (age !in 0 until MAX_AGE) return null
        val kind = ServiceErrorKind.entries.firstOrNull { it.name == fields.getOrNull(1) } ?: return null
        return ServiceFailure(kind, fields.getOrNull(2)?.toIntOrNull()).conclusion to (MAX_AGE - age)
    }

    companion object {
        private val MAX_AGE = TimeUnit.HOURS.toMillis(24)
    }
}

internal suspend fun connectionResult(
    onResult: (ServiceFailure?) -> Unit = {},
    request: suspend () -> Unit,
): Result<String> {
    val began = System.nanoTime()
    val failure = try {
        if (withTimeoutOrNull(20_000) { request(); true } == null) ServiceFailure(ServiceErrorKind.Timeout) else null
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        ServiceFailure.from(e)
    }
    onResult(failure)
    if (failure != null) return Result.failure(IllegalStateException(failure.conclusion.text))
    val seconds = (System.nanoTime() - began) / 1_000_000_000.0
    return Result.success("连接正常（用时 ${String.format(Locale.ROOT, "%.1f", seconds)} 秒）")
}
