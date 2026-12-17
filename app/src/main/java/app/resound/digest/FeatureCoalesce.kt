package app.resound.digest

import app.resound.data.MemoryDao
import app.resound.diagnostics.FailureNotes
import app.resound.digest.core.DigestCoalesce
import app.resound.digest.core.DigestPrompt as CorePrompt
import app.resound.official.BillingTask
import app.resound.official.strategy.FeatureAttempt
import app.resound.official.strategy.FeatureStrategy
import app.resound.usage.UsagePurpose
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import java.time.LocalDate

private fun FeatureAttempt.mergeLimits(pauseMinutes: Int) = DigestCoalesce.Limits(
    gap = param("maxGapMinutes", pauseMinutes) * 60_000L,
    span = param("maxSpanMinutes", (DigestCoalesce.MAX_SPAN_MS / 60_000L).toInt()) * 60_000L,
    calls = param("maxMergesPerBatch", DigestCoalesce.MAX_MERGE_CALLS),
)

private class MechanicalMerge : Exception()

internal suspend fun coalesceWithStrategy(
    parsed: Pair<List<DigestPrompt.ParsedEvent>, List<DigestPrompt.ParsedItem>>,
    settings: AndroidDigestSettings, preset: LlmPreset, key: String, memory: MemoryDao,
    template: () -> String, appName: String, networkAllowed: () -> Boolean = { true },
    requireEvidence: Boolean = false, digestStrategy: String?,
    request: suspend (Int, LlmPreset, String, String, String) -> LlmReply,
): Pair<List<DigestPrompt.ParsedEvent>, List<DigestPrompt.ParsedItem>> {
    val task = FeatureStrategy()
    val rewriteStrategies = mutableMapOf<Int, String>()
    var limits = task.resolve("merge", settings.failover.expected(preset)).mergeLimits(settings.pauseMinutes.value)
    val (events, items) = DigestCoalesce.coalesceResolved(parsed.first.map { it.core() }, parsed.second.map { it.core() }, { limits }) { index, calls, group ->
        if (requireEvidence || !networkAllowed()) return@coalesceResolved null
        lateinit var attempt: FeatureAttempt
        var parts: List<CorePrompt.ParsedEvent> = group(limits)
        val reply = try {
            settings.failover.featureChat(LlmUse.Merge, preset, key, memory, prepare = { actual ->
                attempt = task.resolve("merge", actual)
                limits = attempt.mergeLimits(settings.pauseMinutes.value)
                parts = group(limits)
                val prompt = attempt.prompt(template)
                if (parts.size == 1 || calls >= limits.calls || prompt.isBlank()) throw MechanicalMerge()
                MergePrompt.system(prompt, LocalDate.now(), appName) to DigestCoalesce.mergeInput(parts, TimeZone.currentSystemDefault())
            }) { actual, secret, system, input ->
                attempt.request { withContext(BillingTask(null)) { request(index, actual, secret, system, input) } }
            }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        val rewritten = reply?.let {
            val event = DigestCoalesce.parseMerged(it.content, parts)
            attempt.report(when {
                it.content.isBlank() -> "empty"
                event == null -> "format_error"
                else -> "ok"
            })
            try {
                withContext(NonCancellable) {
                    memory.addUsage(LocalDate.now().toString(), it.promptTokens, it.completionTokens, UsagePurpose.Digest, it.cachedTokens)
                }
                event
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                FailureNotes.record("digest/merge/usage", e)
                null
            }
        }
        if (rewritten != null) rewriteStrategies[index] = attempt.strategyLabel
        DigestCoalesce.MergeResult(parts.size, rewritten)
    }
    return events.mapIndexed { index, event ->
        event.android().copy(strategy = rewriteStrategies[index] ?: digestStrategy)
    } to items.map { it.android() }
}
