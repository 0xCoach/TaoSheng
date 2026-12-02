package app.resound.official.strategy

import app.resound.digest.LlmError
import app.resound.digest.LlmException
import app.resound.digest.LlmPreset
import app.resound.digest.OfficialLlmProvider
import app.resound.digest.preset
import app.resound.official.StrategyProvider
import app.resound.official.StrategyValues
import app.resound.official.StrategyVersion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class FeatureStrategyTest {
    private val official = OfficialLlmProvider.entry.preset()
    private val byok = LlmPreset("test", "测试", "https://fixture.invalid", "local")
    private val reports = mutableListOf<List<String>>()
    private val used = mutableListOf<Pair<String, String>>()
    private val params = mapOf("digest" to mapOf("maxBatchLines" to 2), "merge" to mapOf("maxGapMinutes" to 0),
        "review" to mapOf("maxEvents" to 1))
    private var active = featureModules.associateWith { module ->
        StrategyVersion("$module-v1", "rollout", StrategyValues(mapOf(module to "下发 {{TODAY}}"),
            params[module].orEmpty(), if (module == "digest") mapOf("includeContext" to JsonPrimitive(true)) else emptyMap()))
    }
    private val provider = StrategyProvider({ StrategyValues() }, { active }) { module, version, group, result ->
        reports += listOf(module, version, group, result)
    }
    private fun pin(custom: Boolean = false) = FeatureStrategy(provider.pin(), { custom }) { module, version -> used += module to version }

    @Test fun fiveModulesResolvePromptAndControlsByActualServiceAndCustomization() {
        val default = pin()
        val custom = pin(custom = true)
        for (module in featureModules) {
            val remote = default.resolve(module, official)
            val local = default.resolve(module, byok)
            val edited = custom.resolve(module, official)
            assertEquals("下发 2026-01-01", remote.prompt({ "内置" }, "2026-01-01"))
            assertEquals("内置", local.prompt({ "内置" }))
            assertEquals("用户提示词", edited.prompt({ "用户提示词" }))
            params[module].orEmpty().forEach { (name, value) ->
                assertEquals(value, remote.param(name))
                assertNull(local.param(name))
                assertEquals(value, edited.param(name))
            }
        }
    }

    @Test fun pinSurvivesRefreshAndSwitchesToBuiltinAtActualFallback() = runBlocking {
        val task = pin()
        active = emptyMap()
        task.resolve("digest", official).request { Unit }
        val fallback = task.resolve("digest", byok)
        fallback.request { Unit }
        fallback.report("ok")
        pin().resolve("digest", official).request { Unit }
        assertEquals(listOf("digest" to "digest-v1", "digest" to "builtin", "digest" to "builtin"), used)
        assertTrue(reports.isEmpty())
    }

    @Test fun includesContextOnlyWithUserPermission() {
        assertFalse(pin().resolve("digest", official).includeContext(false))
        assertTrue(pin().resolve("digest", official).includeContext(true))
        active += "digest" to active.getValue("digest").let {
            it.copy(overrides = it.overrides.copy(switches = mapOf("includeContext" to JsonPrimitive(false))))
        }
        assertFalse(pin(custom = true).resolve("digest", official).includeContext(true))
        assertTrue(pin().resolve("digest", byok).includeContext(true))
    }

    @Test fun reportsFiveOutcomesOnlyForOfficialAndDoesNotCountCancellation() = runBlocking {
        val task = pin()
        task.resolve("things", official).parse("{}", String::isBlank) { "有结果" }
        task.resolve("things", official).parse("{}", String::isBlank) { "" }
        runCatching { task.resolve("things", official).parse<String>("坏格式", String::isBlank) { error("格式") } }
        runCatching { task.resolve("things", official).request { throw LlmException(LlmError.TooSlow) } }
        runCatching { task.resolve("things", official).request { throw LlmException(LlmError.Server) } }
        runCatching { task.resolve("things", official).request { throw CancellationException() } }
        task.resolve("things", byok).parse("{}", String::isBlank) { "有结果" }
        assertEquals(listOf("ok", "empty", "format_error", "timeout", "upstream_error"), reports.map { it.last() })
        assertTrue(reports.all { it.take(3) == listOf("things", "things-v1", "rollout") })
    }

    @Test fun reportsBuiltinAndKeepsVersionWhenCustomPromptUsesOfficialControls() {
        val task = pin(custom = true)
        task.resolve("review", official).report("ok")
        task.resolve("things", official).report("empty")
        assertEquals(listOf(listOf("review", "review-v1", "rollout", "ok"), listOf("things", "builtin", "fallback", "empty")), reports)
    }
}
