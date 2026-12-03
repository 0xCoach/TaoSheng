package app.resound.official.strategy

import app.resound.AppGraph
import app.resound.diagnostics.FailureNotes
import app.resound.digest.LlmError
import app.resound.digest.LlmException
import app.resound.digest.LlmPreset
import app.resound.digest.OfficialLlmProvider
import app.resound.net.ServiceErrorKind
import app.resound.official.PinnedStrategy
import app.resound.official.ResolvedStrategy
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.booleanOrNull
import java.net.SocketTimeoutException

internal val featureModules = strategyModules - setOf("ask", "voiceprint")

/** 同一次任务的各次请求共用快照，按实际候选服务分别解析。 */
internal class FeatureStrategy(
    private val pinned: PinnedStrategy? = AppGraph.strategyProvider?.pin(),
    private val customized: (String) -> Boolean = { module ->
        AppGraph.isPromptsReady && AppGraph.prompts.list.value.any { it.id == module && it.customized }
    },
    private val recordUsed: (String, String) -> Unit = AppGraph.recordStrategyVersion,
) {
    private val custom = mutableMapOf<String, Boolean>()

    fun resolve(module: String, preset: LlmPreset): FeatureAttempt {
        val official = preset.id == OfficialLlmProvider.ID
        return FeatureAttempt(module, pinned?.resolveFeature(module, official, custom.getOrPut(module) { customized(module) }),
            recordUsed)
    }
}

internal class FeatureAttempt(
    private val module: String,
    private val strategy: ResolvedStrategy?,
    private val recordUsed: (String, String) -> Unit,
) {
    private var reported = false

    fun prompt(local: () -> String, today: String = "", decorate: (String) -> String = { it }): String =
        strategy?.overrides?.prompts?.get(module)?.replace("{{TODAY}}", today)?.let(decorate) ?: local()

    val deterministicDigest get() = module == "digest" && strategy?.overrides?.switches?.get("sampling")?.content == "deterministic"

    fun param(key: String): Int? = strategy?.overrides?.params?.get(key)
    fun param(key: String, default: Int): Int = strategy?.params?.get(key) ?: default
    fun includeContext(allowed: Boolean): Boolean =
        allowed && strategy?.switches?.get("includeContext")?.booleanOrNull != false

    suspend fun <T> request(call: suspend () -> T): T {
        runCatching { recordUsed(module, strategy?.version ?: "builtin") }.onFailure {
            FailureNotes.record("official/strategy/version", it)
        }
        return try { call() } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            report(when {
                e is SocketTimeoutException || (e is LlmException &&
                    (e.type == LlmError.TooSlow || e.diagnosis == ServiceErrorKind.Timeout || e.status in setOf(408, 504))) -> "timeout"
                e is LlmException && e.type == LlmError.Format -> "format_error"
                else -> "upstream_error"
            })
            throw e
        }
    }

    fun <T> parse(content: String, empty: (T) -> Boolean, parse: () -> T): T {
        val result = try { parse() } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            report(if (content.isBlank()) "empty" else "format_error")
            throw e
        }
        report(if (content.isBlank() || empty(result)) "empty" else "ok")
        return result
    }

    fun report(outcome: String) {
        if (reported) return
        reported = true
        runCatching { strategy?.report(outcome = outcome) }.onFailure {
            FailureNotes.record("official/strategy/outcome", it)
        }
    }
}
