package app.resound.diagnostics

import app.resound.diagnostics.FailureNotes

import app.resound.digest.LlmInputLimitException

import android.content.Context
import android.content.SharedPreferences
import app.resound.digest.LlmError
import app.resound.digest.LlmException
import app.resound.digest.LlmPreset
import app.resound.digest.OfficialLlmProvider
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** 只存类型、计数和配置标识。独立偏好不在任何备份白名单内。所有写入失败均不影响业务。 */
class LlmDiagnostics(context: Context) {
    private val appContext = context.applicationContext
    private val services by lazy { ServiceDiagnostics(appContext) }
    private val prefs get() = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    internal fun recordConnection(presetId: String, failure: ServiceFailure?) {
        runCatching { services.record(DiagnosticService.llm(presetId), failure) }.onFailure {
            FailureNotes.record("diagnostics/LlmDiagnostics.kt:connection", it)
        }
    }

    internal fun start(feature: String, preset: LlmPreset) = LlmResponseTrace(this, feature, preset)

    internal fun save(row: JSONObject) { runCatching { synchronized(lock) {
        val rows = rows().filterNot { it.optString("id") == row.optString("id") } + row
        prefs.edit().putString("responses", JSONArray(rows.sortedBy { it.optLong("at") }.takeLast(20)).toString()).apply()
    } }.onFailure {
        FailureNotes.record("diagnostics/LlmDiagnostics.kt:24", it)
    } }

    internal fun rows(): List<JSONObject> = runCatching {
        val array = JSONArray(prefs.getString("responses", "[]"))
        (0 until array.length()).map { array.getJSONObject(it) }
    }.getOrDefault(emptyList())

    internal fun abandoned(count: Int, at: Long) { runCatching {
        prefs.edit().putInt("abandonedCount", count).putLong("abandonedAt", at).apply()
    }.onFailure {
        FailureNotes.record("diagnostics/LlmDiagnostics.kt:34", it)
    } }

    internal fun error(type: LlmError, at: Long) { runCatching {
        prefs.edit().putString("errorType", type.name).putLong("errorAt", at).apply()
    }.onFailure {
        FailureNotes.record("diagnostics/LlmDiagnostics.kt:38", it)
    } }

    internal fun switched(at: Long, from: String, to: String, reason: String) { runCatching {
        prefs.edit().putString("switch", scrubProblemReport("时间=${stamp(at)} 主=$from → 备=$to 原因=$reason")).apply()
    }.onFailure {
        FailureNotes.record("diagnostics/LlmDiagnostics.kt:42", it)
    } }

    internal fun state(): SharedPreferences = prefs

    internal fun problem(feature: SupportFeature, error: Throwable, ref: String?, at: Long = System.currentTimeMillis()) {
        if (error is CancellationException) return
        runCatching { synchronized(lock) {
            val safeRef = validProblemRef(ref)
            val rows = supportProblems().filterNot { safeRef != null && it.ref == safeRef } +
                SupportProblem(at, feature, supportFailureReason(error), safeRef)
            val data = rows.sortedBy { it.at }.takeLast(20).map {
                JSONObject().put("at", it.at).put("feature", it.feature.name)
                    .put("reason", it.reason).put("ref", it.ref)
            }
            prefs.edit().putString("supportProblems", JSONArray(data).toString()).apply()
        } }
    }

    internal fun supportProblems(): List<SupportProblem> = runCatching {
        val array = JSONArray(prefs.getString("supportProblems", "[]"))
        (0 until array.length()).map { i ->
            val row = array.getJSONObject(i)
            SupportProblem(row.getLong("at"), SupportFeature.valueOf(row.getString("feature")),
                row.getString("reason"), validProblemRef(row.optString("ref")))
        }.asReversed()
    }.getOrDefault(emptyList())

    internal fun dumpResponses(): String = rows().joinToString("\n") { row ->
        listOf("at", "purpose", "provider", "model", "endpoint", "elapsedMs", "http", "finish_reason", "truncated",
            "promptTokens", "cachedTokens", "cacheHitPercent", "chars", "json", "topic", "phase", "block", "blocks", "events", "items", "empty", "filtered", "error").joinToString(" ") { key ->
            "$key=${if (key == "at") stamp(row.optLong(key)) else if (row.isNull(key)) "暂无" else row.opt(key)}"
        }
    }.ifBlank { "暂无" }

    companion object {
        internal const val PREFS = "llm-diagnostics"
        private val lock = Any()
        internal fun stamp(at: Long): String = if (at > 0) java.time.Instant.ofEpochMilli(at).toString() else "暂无"
    }
}

/** 随请求传播，避免并发问问/技能把摘要关联到另一条响应；不持有正文。 */
class LlmResponseTrace internal constructor(
    private val store: LlmDiagnostics, feature: String, preset: LlmPreset,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<LlmResponseTrace>
    private val began = System.nanoTime()
    private val official = preset.id == OfficialLlmProvider.ID
    private val supportFeature = SupportFeature.llm(feature)
    private var supportRecorded = false
    private val row = JSONObject().put("id", UUID.randomUUID().toString()).put("at", System.currentTimeMillis())
        .put("purpose", feature.take(40)).put("provider", scrubProblemReport(preset.name).take(120))
        .put("model", scrubProblemReport(preset.model).take(120))
        // 只记地址类型和短指纹，不记地址本身：换了地址指纹就变，能看出用的是新地址还是旧地址。
        .put("endpoint", endpointFingerprint(preset.baseUrl))

    internal fun topic(id: Long, phase: String, block: Int, total: Int) = update {
        put("topic", id); put("phase", phase); put("block", block); put("blocks", total)
    }
    internal fun usage(prompt: Long, cached: Long) = update {
        put("promptTokens", prompt); put("cachedTokens", cached)
        put("cacheHitPercent", if (prompt > 0) (100.0 * cached / prompt).toInt() else JSONObject.NULL)
    }
    internal fun http(code: Int) = update { put("http", code) }
    internal fun finishReason(reason: String?) = update {
        // 服务端任意字符串不得原样落盘。
        val safe = reason?.let { if (it in setOf("stop", "length", "tool_calls", "function_call", "content_filter")) it else "other" }
        put("finish_reason", safe ?: JSONObject.NULL); put("truncated", safe?.let { it == "length" } ?: JSONObject.NULL)
    }
    internal fun content(content: String) = update {
        put("chars", content.length); put("json", validJson(content)); put("empty", content.isBlank())
    }
    internal fun parsed(events: Int? = null, items: Int? = null, empty: Boolean, filtered: Boolean? = null, error: LlmError? = null) {
        update {
            put("events", events ?: JSONObject.NULL); put("items", items ?: JSONObject.NULL)
            put("empty", empty); put("filtered", filtered ?: JSONObject.NULL); put("error", error?.name ?: JSONObject.NULL)
        }
        error?.let { recordLocalProblem(LlmException(it)) }
        persist()
    }
    internal fun complete(error: Throwable? = null) {
        update {
            put("elapsedMs", (System.nanoTime() - began) / 1_000_000)
            if (error != null) put("error", when (error) {
                is LlmException -> error.type.name
                is kotlinx.coroutines.CancellationException -> "Cancelled"
                is LlmInputLimitException -> "InputLimit"
                is java.io.IOException -> LlmError.Network.name
                else -> "Local"
            })
        }
        error?.let(::recordLocalProblem)
        persist()
    }
    private fun recordLocalProblem(error: Throwable) = synchronized(this) {
        if (!official && !supportRecorded && error !is CancellationException) {
            supportRecorded = true
            store.problem(supportFeature, error, localProblemRef())
        }
    }
    private fun update(block: JSONObject.() -> Unit) { runCatching { synchronized(this) { row.block() } }.onFailure {
        FailureNotes.record("diagnostics/LlmDiagnostics.kt:104", it)
    } }
    private fun persist() { runCatching { synchronized(this) { store.save(JSONObject(row.toString())) } }.onFailure {
        FailureNotes.record("diagnostics/LlmDiagnostics.kt:105", it)
    } }
}

internal fun responseObject(content: String): JSONObject? = runCatching {
    JSONObject(content.trim().removePrefix("```json").removePrefix("```").removeSuffix("```"))
}.getOrNull()

internal fun validJson(content: String): Boolean = runCatching {
    val tokener = JSONTokener(content)
    val value = tokener.nextValue()
    value != null && tokener.nextClean() == '\u0000' &&
        (value !is String || content.trim().startsWith('"'))
}.onFailure {
    FailureNotes.record("diagnostics/LlmDiagnostics.kt:112", it)
}.getOrDefault(false)

/** 地址类型 + SHA-256 前 8 位；问题记录里不出现真实地址。 */
internal fun endpointFingerprint(baseUrl: String): String {
    val kind = runCatching { app.resound.transcribe.OpenAiEndpoint.kind(baseUrl).name }.getOrDefault("Unknown")
    val hash = java.security.MessageDigest.getInstance("SHA-256").digest(baseUrl.trim().trimEnd('/').toByteArray())
        .take(4).joinToString("") { "%02x".format(it) }
    return "$kind-$hash"
}
