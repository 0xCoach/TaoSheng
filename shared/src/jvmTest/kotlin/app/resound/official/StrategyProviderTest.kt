package app.resound.official

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class StrategyProviderTest {
    private val builtin = StrategyValues(mapOf("answer" to "默认"), mapOf("historyTurns" to 2))
    private var versions = mapOf("ask" to StrategyVersion("ask-v1", "rollout",
        StrategyValues(mapOf("answer" to "下发"), switches = mapOf("strategy" to JsonPrimitive("plan")))))
    private var reports = 0
    private val provider = StrategyProvider({ builtin }, { versions }) { _, _, _, _ -> reports++ }

    @Test fun onlyOfficialWithoutCustomPromptAppliesOverlay() {
        for (official in listOf(true, false)) for (custom in listOf(true, false)) {
            val strategy = provider.resolve("ask", official, custom)
            val enabled = official && !custom
            assertEquals(if (enabled) "ask-v1" else "builtin", strategy.version)
            assertEquals(if (enabled) "下发" else "默认", strategy.prompts["answer"])
            assertEquals(2, strategy.params["historyTurns"])
            assertEquals(enabled, "strategy" in strategy.switches)
        }
    }

    @Test fun pinRetainsVersionAndReportsOnlyForActualOfficialService() {
        val pinned = provider.pin()
        versions = emptyMap()
        val before = pinned.resolve("ask", true, false)
        assertEquals("ask-v1", before.version)
        assertEquals("builtin", provider.resolve("ask", true, false).version)
        before.report("ask", "ask-v1", "rollout", "ok")
        pinned.resolve("ask", false, false).report(outcome = "timeout")
        assertEquals(1, reports)
    }
}
