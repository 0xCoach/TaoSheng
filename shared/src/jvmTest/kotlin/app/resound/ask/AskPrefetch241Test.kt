package app.resound.ask

import app.resound.ask.core.AskPrefetchCore
import app.resound.net.Arr
import app.resound.net.Obj
import app.resound.search.SearchTokens
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.Assert.*
import org.junit.Test

class AskPrefetch241Test {
    private val today = LocalDate(2026, 12, 2)
    private fun rows(context: AskContext) = Arr(context.text.substringAfterLast('\n')).let { rows ->
        (0 until rows.length()).map(rows::getJSONObject)
    }

    @Test fun prefetchUsesTheRequestedDayAndSearchesForReimbursement() = runTest {
        val calls = mutableListOf<Obj>()
        val core = AskPrefetchCore({ name, args, sources ->
            val result = Arr()
            if (name == "search_lines") {
                val query = Obj(args)
                calls += query
                val keywords = query.getJSONArray("keywords").let { words -> (0 until words.length()).map(words::getString) }
                if ("\"报销\"" in SearchTokens.terms(keywords)) {
                    sources += AskSource("line", 1, 0, "同事", "发票下周统一报销")
                    result.put(Obj().put("ref", 1).put("time", "2026-12-01 11:00"))
                }
            }
            Obj().put("results", result).toString()
        }) { today }
        core.readCompact("上周三开会说了什么", null)
        assertEquals("2026-11-25 00:00", calls.single().getString("from"))
        assertEquals("2026-11-25 23:59", calls.single().getString("to"))

        for (question in listOf("最近三天提到报销没有", "最近三天会议讨论财务报销流程")) {
            val context = core.readCompact(question, null)
            assertEquals("发票下周统一报销", context.sources.single().quote)
            assertEquals("2026-11-30 00:00", calls.last().getString("from"))
            assertEquals("2026-12-02 23:59", calls.last().getString("to"))
        }
    }

    @Test fun sourceLimitsScaleWithWindowAndReasonsComeAfterEvidence() = runTest {
        val ranges = mutableListOf<String>()
        val core = AskPrefetchCore({ name, args, sources ->
            val results = Arr()
            if (name == "search_lines") {
                val from = Obj(args).optString("from")
                ranges += from
                repeat(10) { index ->
                    sources += AskSource("line", ranges.size * 100L + index, 0, "同事", "开会讨论事项")
                    results.put(Obj().put("ref", index + 1).put("time", from))
                }
            }
            Obj().put("results", results).toString()
        }) { today }
        for ((question, limit) in listOf("上周三开会" to 3, "这周开会" to 4, "上个月开会" to 5, "开会" to 5)) {
            val context = core.readCompact(question, null)
            assertEquals(question, limit, context.sources.size)
            val entries = rows(context)
            assertTrue(entries.take(limit).all { it.has("ref") })
            assertEquals(listOf("events", "items", "semantic"), entries.drop(limit).map { it.getString("source") })
            assertTrue(entries.drop(limit).all { it.getString("reason") == "not_found" })
        }
        assertEquals("", ranges.last())
        val disjoint = core.readCompact("周一和上周三开会", null)
        assertEquals(listOf("2026-11-25 00:00", "2026-11-30 00:00"), ranges.takeLast(2))
        assertEquals(ranges.takeLast(2), rows(disjoint).take(2).map { it.getString("time") })
    }

    @Test fun emptyExactPhraseRetriesOnceWithShorterWordsAndSameFilters() = runTest {
        val calls = mutableListOf<Obj>()
        val core = AskPrefetchCore({ tool, args, _ ->
            if (tool == "search_lines") calls += Obj(args)
            """{"results":[]}"""
        }) { today }
        core.readCompact("昨天光栅样机", null)
        assertEquals(2, calls.size)
        assertEquals("""["光栅样机"]""", calls.first().getJSONArray("keywords").toString())
        assertTrue("光栅" in calls.last().getJSONArray("keywords").toString())
        assertEquals(calls.first().getString("from"), calls.last().getString("from"))
        assertEquals(calls.first().getString("to"), calls.last().getString("to"))
    }

    @Test fun disabledFootprintsRetainTheExistingNoticeInBothPrefetchModes() = runTest {
        val core = AskPrefetchCore({ _, _, _ -> """{"results":[]}""" }, { _, _, _ -> false },
            TimeZone.UTC, footprintsEnabled = { false }) { today }
        for (context in listOf(core.readCompact("昨天的足迹", null), core.read("昨天的足迹", null))) {
            val place = rows(context).last()
            assertEquals("place", place.getString("source"))
            assertEquals("disabled", place.getString("reason"))
            assertTrue(place.getString("notice").contains("没有开启足迹"))
            assertTrue(context.sources.isEmpty())
        }
    }
}
