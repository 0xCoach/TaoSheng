package app.resound.ask

import app.resound.ask.core.*
import app.resound.net.*
import app.resound.official.*
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import kotlin.coroutines.coroutineContext

class AskPlan245Test {
    private fun plan(type: String = "events", lookup: Boolean = true, follow: Boolean = false, ranges: String = "[]") =
        """{"needsLookup":$lookup,"followUp":$follow,"ranges":$ranges,"sources":[{"type":"$type","keywords":["样机"],"synonyms":["校准"]}]}"""

    private val old = AskSource("line", 9, 0, "旧标题", "旧出处")
    private val fresh = AskSource("event", 1, 0, "样机", "明天校准样机")
    private val history = listOf(AskMessage(1, AskRole.User, "之前的问题", emptyList(), 0, false),
        AskMessage(2, AskRole.Assistant, "之前的回答", listOf(old), 0, false))
    private val requests = mutableListOf<String>()
    private val planRequests = mutableListOf<Boolean>()
    private val reads = mutableListOf<Pair<String, Obj>>()
    private val contexts = mutableListOf<Boolean?>()
    private val reports = mutableListOf<Pair<String, String>>()
    private var pins = 0

    private suspend fun ask(vararg replies: String, params: Map<String, Int> = emptyMap(),
        official: Boolean = true, custom: Boolean = false, question: String = "昨天的进展"): AskEngineCore.Update {
        var version = "v1"
        val provider = StrategyProvider({ AskStrategyDefaults.values }, {
            pins++
            mapOf("ask" to StrategyVersion(version, "rollout", StrategyValues(mapOf("answer" to "锁定的提示 {{TODAY}}"),
                params, mapOf("strategy" to JsonPrimitive("plan")))))
        }) { _, v, _, outcome -> reports += v to outcome }
        val reader = AskPrefetchCore({ tool, args, sources ->
            reads += tool to Obj(args)
            if (tool == "apps_during") """{"notice":"屏幕时间未开启，没有 App 使用数据。"}"""
            else {
                val rows = Arr()
                if (tool == "search_events" || tool == "search_lines") {
                    sources += if (tool == "search_events") fresh else fresh.copy(kind = "line", id = 2)
                    rows.put(Obj().put("ref", sources.size))
                }
                Obj().put("results", rows).toString()
            }
        }, { _, _, _ -> false }, TimeZone.UTC, status = {
            if (it == AskDataSource.screen) AskPlanningStatus(false, "disabled") else AskPlanningStatus(coverageUntil = "2026-12-01")
        }) { LocalDate(2026, 12, 2) }
        var index = 0
        val engine = AskEngineCore(AskModel { messages, tools, delta, _ ->
            if (official) assertEquals("[]", tools)
            val expectedVersion = if (custom) "custom" else if (official) "v1" else "builtin"
            assertEquals("ask:$expectedVersion", coroutineContext[OfficialStrategyTrace]?.value)
            requests += messages
            planRequests += coroutineContext[OfficialAskPlan.Key] != null
            version = "v2"
            val text = replies[index++]
            delta(text)
            AskReply(NetStreamReply(text, emptyList(), null))
        }, "[]", { _, _, _ -> error("工具不应执行") }, { _, _ -> },
            mode = { if (official) AskMode.Prefetch else AskMode.Tools },
            resolveStrategy = { AskStrategyDefaults.resolve(provider, official, custom) },
            prefetch = reader::read, reader = reader.takeUnless { custom }, strategyCustomized = custom)
        val updates = mutableListOf<AskEngineCore.Update>()
        engine.answerWithContext("自定义提示", history, question, { follow ->
            contexts += follow
            AskContext("", emptyList(), previous = if (follow == true) listOf(old to Obj().put("quote", old.quote).toString()) else emptyList(),
                followUp = follow)
        }, updates::add)
        assertEquals(replies.size, index)
        assertTrue(updates.none { "needsLookup" in it.text })
        return updates.last()
    }

    @Test fun planUsesOnlyQuestionsAndPinnedVersion() = runTest {
        val result = ask(plan(), "明天校准样机[^1]")
        assertEquals(listOf(fresh), result.sources)
        assertNull(result.error)
        assertEquals(AskMode.Prefetch, result.mode)
        assertTrue("之前的问题" in requests.first() && "之前的回答" !in requests.first())
        assertTrue("disabled" in requests.first() && "2026-12-01" in requests.first())
        assertEquals("2026-12-01 00:00", Obj(Arr(requests.first()).getJSONObject(1).getString("content"))
            .getJSONArray("calendarRanges").getJSONObject(0).getString("from"))
        assertTrue("旧出处" !in requests.last() && "锁定的提示 2026-12-02" in requests.last())
        assertFalse("之前的问题" in requests.last())
        assertEquals(listOf(true, true), planRequests)
        assertEquals("search_events", reads.single().first)
        assertEquals("2026-12-01 00:00", reads.single().second.getString("from"))
        assertTrue("校准" in reads.single().second.toString())
        assertEquals(listOf(false), contexts)
        assertEquals(1, pins)
        assertEquals(listOf("v1" to "ok"), reports)
    }

    @Test fun invalidPlanRunsExistingPrefetch() = runTest {
        assertNull(ask("{broken", "明天校准样机[^1]").error)
        assertEquals(listOf("v1" to "format_error"), reports)
        assertEquals(listOf(true, false), planRequests)
        assertTrue(reads.size > 1)
    }

    @Test fun generalQuestionSkipsAllEvidence() = runTest {
        val noLookup = """{"needsLookup":false,"followUp":false,"ranges":[],"sources":{}}"""
        assertEquals("你好，很高兴见到你。", ask(noLookup, "你好，很高兴见到你。").text)
        assertTrue(contexts.isEmpty() && reads.isEmpty())
        assertFalse("之前的问题" in requests.last())
        assertEquals("no_lookup", reports.single().second)
    }

    @Test fun planAcceptsSingleMarkdownFence() = runTest {
        val result = ask("```json\n${plan()}\n```", "明天校准样机[^1]")
        assertEquals(listOf(fresh), result.sources)
        assertEquals("ok", reports.single().second)
    }

    @Test fun plannedLookupWithoutEvidenceDropsFabricatedCitations() = runTest {
        val result = ask(plan("items"), "没找到相关记录。[^1]", "没找到相关记录。[^1]")
        assertNull(result.error)
        assertTrue(result.sources.isEmpty())
        assertEquals("empty", reports.single().second)
    }

    @Test fun datedQuestionRespectsNoLookupDecision() = runTest {
        val result = ask(plan(lookup = false), "没找到可以核实的信息。", question = "我之前提过昨晚的样机吗？")
        assertNull(result.error)
        assertTrue(reads.isEmpty() && contexts.isEmpty())
        assertEquals("no_lookup", reports.single().second)
    }

    @Test fun parsedClockGoesUnchangedToPlannerAndBothSearchModes() = runTest {
        val question = "昨天深夜十一点零七分前后校准样机"
        val broad = """[{"from":"2026-12-01 00:00","to":"2026-12-01 23:59"}]"""
        ask(plan(ranges = broad), "明天校准样机[^1]", question = question)
        val expected = Obj(AskPrefetchCore.timeRange(question, LocalDate(2026, 12, 2)))
        val input = Obj(Arr(requests.first()).getJSONObject(1).getString("content"))
        for (key in listOf("from", "to")) {
            assertEquals(expected.getString(key), input.getJSONArray("calendarRanges").getJSONObject(0).getString(key))
            assertEquals(expected.getString(key), reads.single().second.getString(key))
        }
    }

    @Test fun explicitScreenLookupIncludesDisabledReason() = runTest {
        val result = ask(plan("screen"), "没找到，屏幕时间未开启。[^1]")
        assertEquals("apps_during", reads.single().first)
        assertTrue("disabled" in requests.last() && "未开启" in result.text)
        assertNull(result.error)
    }

    @Test fun followUpCanCiteRefreshedSource() = runTest {
        assertEquals(listOf(old), ask(plan("items", follow = true), "旧出处[^1]").sources)
        assertEquals(listOf(true), contexts)
    }

    private val gap = """[补查]{"missing":"截止日期","keywords":["交付"],"partial":"明天校准样机[^1]"}"""
    @Test fun supplementReplansSourceAndRange() = runTest {
        val range = """[{"from":"2026-11-02 08:00","to":"2026-11-02 09:00"}]"""
        val result = ask(plan(), gap, plan("lines", ranges = range), "补查原话[^2]", question = "样机的进展")
        assertNull(result.error)
        assertEquals(listOf("search_events", "search_lines"), reads.map { it.first })
        assertEquals("2026-11-02 08:00", reads.last().second.getString("from"))
    }

    @Test fun zeroRoundsKeepsVerifiedPartial() = runTest {
        val result = ask(plan(), gap, params = mapOf("maxSupplementRounds" to 0))
        assertEquals(listOf(fresh), result.sources)
        assertEquals(1, reads.size)
    }

    @Test fun ownKeySkipsConfigurationAndReporting() = runTest {
        assertEquals(AskMode.Tools, ask("[无需记录]你好", official = false).mode)
        assertEquals(0, pins)
        assertTrue(reports.isEmpty())
    }

    @Test fun tinyBudgetDoesNotExposeUnsentRefs() = runTest {
        val result = ask(plan(), "没找到可引用的记录", params = mapOf("evidenceChars" to 1, "historyTurns" to 0))
        assertTrue("之前的问题" !in requests.first())
        assertTrue(fresh.quote !in requests.last() && result.sources.isEmpty())
        assertEquals("empty", reports.single().second)
    }

    @Test fun rejectedRepairReportsCitationFailureOnce() = runTest {
        assertNotNull(ask(plan(), "明天校准样机[^99]", "明天校准样机[^99]").error)
        assertEquals(listOf("v1" to "citation_failed"), reports)
    }

    @Test fun customPromptUsesBuiltinPrefetch() = runTest {
        assertNull(ask("明天校准样机[^1]", custom = true).error)
        assertTrue("自定义提示" in requests.single())
        assertEquals(listOf("builtin" to "ok"), reports)
    }
}
