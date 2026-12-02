package app.resound.ask

import app.resound.ask.core.*
import app.resound.net.*
import app.resound.official.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class AskTools249Test {
    private val definitions = AskDefinitions.json()
    private val reports = mutableListOf<String>()
    private var lookups = 0
    private var marks = 0
    private val offered = mutableListOf<Boolean>()

    private suspend fun ask(official: Boolean = true, tools: Boolean = true, limit: Int? = null,
                            malformed: Boolean = false): AskEngineCore.Update {
        val values = StrategyValues(params = limit?.let { mapOf("maxToolCalls" to it) }.orEmpty(),
            switches = mapOf("strategy" to JsonPrimitive("tools")))
        val provider = StrategyProvider({ AskStrategyDefaults.values }, {
            if (tools) mapOf("ask" to StrategyVersion("v", "rollout", values)) else emptyMap()
        }) { _, _, _, outcome -> reports += outcome }
        val source = AskSource("line", 1, 0, "标题", "合成记录")
        val engine = AskEngineCore(AskModel { _, defs, _, _ ->
            offered += defs != "[]"
            val calls = if (defs == "[]") emptyList() else (1..7).map {
                NetToolCall("id$it", "search_lines", if (malformed) "[" else "{}", null)
            }
            AskReply(NetStreamReply(if (calls.isEmpty()) "合成记录[^1]" else "", calls, null))
        }, definitions, { _, _, sources -> lookups++; sources.add(source); "{}" }, { _, _ -> },
            mode = { if (official) AskMode.Prefetch else AskMode.Tools },
            markFallback = { _, _ -> marks++ }, prefetch = { _, _ -> AskContext("材料", listOf(source)) },
            resolveStrategy = { AskStrategyDefaults.resolve(provider, official, false) })
        var final: AskEngineCore.Update? = null
        engine.answer("系统", emptyList(), "进展", { final = it })
        return requireNotNull(final)
    }

    @Test fun officialUsesPinnedBudgetEvenForParallelCalls() = runTest {
        assertEquals(AskMode.Tools, ask(limit = 2).mode)
        assertEquals(2, lookups)
        assertEquals(listOf(true, false), offered)
        assertEquals(listOf("ok"), reports)
    }
    @Test fun officialUsesThreeWhenLimitMissing() = runTest {
        assertNull(ask().error)
        assertEquals(3, lookups)
    }
    @Test fun malformedOfficialToolFallsBackForThisAnswerOnly() = runTest {
        assertEquals(AskMode.Prefetch, ask(malformed = true).mode)
        assertEquals(listOf(true, false), offered)
        assertEquals(listOf("format_error"), reports)
        assertEquals(0, marks)
    }
    @Test fun ownKeyRetainsFullBudgetAndDoesNotReport() = runTest {
        assertNull(ask(official = false, limit = 1).error)
        assertEquals(6, lookups)
        assertTrue(reports.isEmpty())
    }
    @Test fun builtinOfficialStillPrefetches() = runTest {
        assertEquals(AskMode.Prefetch, ask(tools = false).mode)
        assertEquals(listOf(false), offered)
        assertEquals(listOf("ok"), reports)
    }
}
