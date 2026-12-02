package app.resound.ask

import app.resound.ask.core.AskEngineCore
import app.resound.ask.core.AskModel
import app.resound.ask.core.AskPrefetchCore
import app.resound.ask.core.AskReply
import app.resound.net.Arr
import app.resound.net.NetStreamReply
import app.resound.net.Obj
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AskAdaptivePrefetchTest {
    private val first = AskSource("event", 10, 0, "蓝鲸项目", "由顾晴负责收尾。")
    private val second = AskSource("line", 11, 0, "顾晴", "最终提交时间是周三 17:30。")
    private val marker = """[补查]{"missing":"最终提交时间","keywords":["顾晴"],"partial":"顾晴负责收尾 [^1]。"}"""

    private class Run(val replies: List<String>) {
        val requests = mutableListOf<String>()
        val updates = mutableListOf<AskEngineCore.Update>()
        val usage = mutableListOf<Pair<Long, Long>>()
        val queries = mutableListOf<Pair<String, Obj>>()
    }

    private suspend fun run(replies: List<String>, hasNewEvidence: Boolean, initialLines: Boolean = false): Run {
        val run = Run(replies)
        val prefetch = AskPrefetchCore({ name, args, sources ->
            val query = Obj(args)
            run.queries += name to query
            val supplement = query.optJSONArray("keywords")?.optString(0) == "顾晴"
            val evidence = when {
                supplement && name == "search_lines" && hasNewEvidence -> second
                supplement && name == "search_events" -> first
                !supplement && name in setOf("search_events", "semantic_search") -> first
                !supplement && name == "search_lines" && initialLines -> second.copy(quote = "下周会另发提交时间。")
                else -> null
            }
            val rows = Arr()
            if (evidence != null) {
                sources += evidence
                rows.put(Obj().put("ref", sources.size).put("time", "2026-11-27 14:00"))
            }
            Obj().put("results", rows).toString()
        }) { LocalDate(2026, 11, 28) }
        val engine = AskEngineCore(
            stream = AskModel { messages, tools, onText, onUsage ->
                assertEquals("[]", tools)
                val text = run.replies[run.requests.size]
                run.requests += messages
                onUsage(200L, 15L)
                text.chunked(3).forEach(onText)
                AskReply(NetStreamReply(text, emptyList(), null))
            },
            definitions = "[]",
            search = { _, _, _ -> error("不应执行模型直调工具") },
            usage = { input, output -> run.usage += input to output },
            mode = { AskMode.Prefetch },
            prefetch = { _, _ -> error("应使用压缩预查") },
            adaptivePrefetch = { prefetch },
        )
        engine.answer("原始长提示", emptyList(), "昨天，蓝鲸项目，谁负责收尾？", run.updates::add)
        return run
    }

    @Test fun directAnswerUsesOneRequestAndDeduplicatesTheSameSource() = runTest {
        val run = run(listOf("顾晴负责收尾 [^1]。"), hasNewEvidence = false)
        assertEquals(1, run.requests.size)
        assertEquals(listOf(first), run.updates.last().sources)
        assertEquals(1, Regex(first.quote).findAll(run.requests.first()).count())
        assertFalse(run.requests.first().contains("原始长提示"))
    }

    @Test fun newEvidenceUsesOneShortFollowupUnderOriginalTimeWindow() = runTest {
        val firstAnswer = "顾晴负责收尾 [^1]。\n\n" + marker
        val run = run(listOf(firstAnswer, "顾晴负责收尾 [^1]，最终提交时间是 17:30 [^2]。"), hasNewEvidence = true)
        assertEquals(2, run.requests.size)
        assertEquals(listOf(200L to 15L, 200L to 15L), run.usage)
        assertEquals(listOf(first, second), run.updates.last().sources)
        assertTrue(run.requests.last().contains(second.quote))
        assertFalse(run.requests.last().contains("[补查]"))
        assertTrue(run.queries.takeLast(2).all { (_, args) ->
            args.optString("from") == "2026-11-27 00:00" && args.optString("to") == "2026-11-27 23:59"
        })
        assertTrue(run.updates.none { it.text.contains("补查]") || it.text.contains("keywords") })
    }

    @Test fun duplicateResultsUseTheCitedPartialAnswerWithoutAnotherRequest() = runTest {
        val run = run(listOf(marker), hasNewEvidence = false)
        assertEquals(1, run.requests.size)
        assertEquals(listOf(first), run.updates.last().sources)
        assertTrue(run.updates.last().text.contains("没找到能核实这部分的记录：最终提交时间"))
    }

    @Test fun supplementWithOnlyANewReasonKeepsTheVerifiedAnswer() = runTest {
        val answer = "顾晴负责收尾 [^1]。补查原话也没找到最终提交时间。"
        val run = run(listOf(marker, answer), hasNewEvidence = false, initialLines = true)
        assertEquals(2, run.requests.size)
        val evidence = Arr(run.requests.last()).getJSONObject(1).getString("content")
        assertTrue(evidence.contains("""{"source":"lines","reason":"not_found"}"""))
        assertEquals(answer, run.updates.last().text)
        assertEquals(listOf(first), run.updates.last().sources)
    }

    @Test fun secondRequestCannotTriggerAnotherLookupOrCitationRepair() = runTest {
        val run = run(listOf(marker.replace("[^1]", "[^2]"), "截止时间是 17:30 [^99]。"), hasNewEvidence = true)
        assertEquals(2, run.requests.size)
        assertTrue(run.updates.last().sources.isEmpty())
        assertFalse(run.updates.last().text.contains("17:30"))
    }

    @Test fun echoedFormatExampleIsTreatedAsAPlainAnswer() = runTest {
        // 真机实测：答案已完整，模型却把补查格式示例原样抄在末尾
        val echoed = "顾晴负责收尾 [^1]。\n[补查]{\"missing\":\"缺的具体信息\",\"keywords\":[\"新短词\"],\"partial\":\"\"}"
        val run = run(listOf(echoed), hasNewEvidence = false)
        assertEquals(1, run.requests.size)
        assertEquals(listOf(first), run.updates.last().sources)
        assertFalse(run.updates.last().text.contains("没找到"))
        assertTrue(run.updates.none { it.text.contains("补查") || it.text.contains("新短词") })
    }
}
