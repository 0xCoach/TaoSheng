package app.resound.ask

import app.resound.ask.AskSource
import app.resound.ask.core.*
import app.resound.net.Arr
import app.resound.net.Obj
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.Assert.*
import org.junit.Test

class AskProgress273Test {
    private fun page(ids: List<Long>, cursor: String?, key: String) = Obj().put(key, Arr(ids.map {
        Obj().put("id", it).put("at", 0L).put("starred_at", Obj.NULL).put("title", "合成")
    })).put("nextCursor", cursor)

    @Test fun legacyTitlesStopOnEmptyRepeatedOrBackwardPages() = runTest {
        for (second in listOf(page(emptyList(), "/8", "results"), page(listOf(9), "/8", "results"),
            page(listOf(8), "/9", "results"), page(listOf(8), "/10", "results"))) {
            val overview = Obj().put("matchedCount", 20)
            var calls = 0
            AskDataSource.events.appendStarredTitles(overview, page(listOf(9), "/9", "results"), 2000) {
                check(++calls == 1)
                second
            }
            assertEquals(1, calls)
            assertTrue(overview.getBoolean("listTruncated"))
            val rows = overview.rows("starredEvents")
            assertEquals(rows.size, rows.distinctBy { it.getLong("id") }.size)
        }
    }

    @Test fun sameTimeCursorContinuesByIdIncludingUnmarkedHistory() = runTest {
        val ids = mutableListOf<Long>()
        val first = page(listOf(12), "v1.0.c", "list")
        val pages = mapOf("v1.0.c" to page(listOf(12,11), "v1.0.b", "list"),
            "v1.0.b" to page(listOf(30), "v1..u", "list"), "v1..u" to page(listOf(29), null, "list"))
        assertTrue(collectTitlePages(first, "list", { ids.add(it.getLong("id")) }, pages::getValue))
        assertEquals(listOf(12L,11L,30L,29L), ids)
    }

    private fun batchReader(search: AskSearch): AskPrefetchCore {
        val provider = object : AskSourceProvider {
            override val info = AskSourceInfo("events", "", "", setOf("events"), "", "", CollectionMode.OnDemand)
            override suspend fun status() = SourceStatus()
            override suspend fun query(range: AskRange, keywords: List<String>, limit: Int, filters: Obj) = error("测试页")
            override suspend fun stats(range: AskRange, filters: Obj) = error("测试页")
        }
        val catalog = AskSourceCatalog(listOf(provider), TimeZone.UTC)
        return AskPrefetchCore(search, { _, _, _ -> false }, TimeZone.UTC, catalog = catalog) { LocalDate(2024,1,1) }
    }

    @Test fun batchUsesTheProjectedListWithoutReadingDetailContinuations() = runTest {
        var reads = 0
        val reader = batchReader { _, _, _ ->
            check(++reads == 1)
            page(listOf(9L, 5L, 1L), "v1..9", "list").put("total", 3).put("status", "truncated")
                .put("listComplete",true).put("results", Arr()).toString()
        }
        val batch = AskQueryBatch(reader, AskModelProfile(), "", { _,_ -> }, { _,_ -> })
        val query = requireNotNull(batch.parse(Obj().put("source", "events")))
        val result = Obj(batch.collect("initial", listOf(query), null).text)
        assertEquals(1, reads)
        assertTrue(result.getBoolean("listComplete"))
        assertEquals(3, result.getJSONArray("list").length())
    }

    @Test fun batchSamplesEventsAcrossTheTimeline() = runTest {
        val ids = (50L downTo 1).toList()
        val reader = batchReader { _, _, _ ->
            page(ids, null, "list").put("total", 50).put("status", "found").put("listComplete", true)
                .put("results", Arr()).toString()
        }
        val batch = AskQueryBatch(reader, AskModelProfile(evidenceChars = 350), "", { _,_ -> }, { _,_ -> })
        val query = requireNotNull(batch.parse(Obj().put("source", "events")))
        val text = batch.collect("initial", listOf(query), null).text
        val result = Obj(text)
        val kept = result.rows("list").map { it.getLong("id") }
        assertTrue(text.length <= 350)
        assertTrue(kept.size in 1 until ids.size)
        assertEquals(ids.first(), kept.first())
        assertEquals(ids.last(), kept.last())
        assertFalse(result.getBoolean("listComplete"))
    }

    @Test fun bothBudgetsKeepTheSingleExcerptBeforeSamplingTheList() = runTest {
        for (quote in listOf("简短原文", "长摘录\"".repeat(250))) {
            val source = AskSource("skill", 1, 0, "来源", quote)
            val entries = (31 downTo 2).map { day ->
                AskListEntry(Obj().put("title","合成标题".repeat(35))
                    .put("time","2024-01-${day.toString().padStart(2,'0')}"))
            } + listOf(
                AskListEntry(Obj().put("title","来源"),source),
                AskListEntry(Obj().put("title","另一段"),source.copy(quote = "另一段")),
            )
            val provider = object : AskSourceProvider {
                override val info = AskSourceInfo("skills", "", "", setOf("skills"), "", "", CollectionMode.OnDemand)
                override suspend fun status() = SourceStatus()
                override suspend fun query(range: AskRange, keywords: List<String>, limit: Int, filters: Obj) =
                    AskPage(listOf(AskRecord(source)),truncated = true,listing = entries)
                override suspend fun stats(range: AskRange, filters: Obj) = error("仅查明细")
            }
            val catalog = AskSourceCatalog(listOf(provider),TimeZone.UTC)
            val input = Obj().put("source","skills")
            val direct = catalog.execute(input,mutableListOf())
            assertEquals(quote.take(900),direct.rows("results").single().getString("quote"))
            assertEquals("另一段",direct.rows("list").last().getString("title"))
            assertTrue(direct.toString().length <= 6000)
            val reader = AskPrefetchCore({ name,raw,refs -> catalog.executeTool(name,Obj(raw),refs).toString() },
                { _,_,_ -> false },TimeZone.UTC,catalog = catalog) { LocalDate(2024,1,1) }
            val batch = AskQueryBatch(reader,AskModelProfile(evidenceChars = 1600),"",{ _,_ -> },{ _,_ -> })
            val material = batch.collect("initial",listOf(requireNotNull(batch.parse(input))),null)
            val page = Obj(material.text)
            assertEquals(quote.take(900),page.rows("results").single().getString("quote"))
            assertTrue(material.text.length <= 1600)
            assertFalse(page.getBoolean("listComplete"))
            assertTrue(page.rows("list").size < entries.size)
        }
    }

    @Test fun listKeepsTheTitleWhenThisBatchCannotShowAnotherDetail() = runTest {
        val reader = batchReader { _, raw, refs ->
            val word = Obj(raw).getJSONArray("keywords").getString(0)
            refs += AskSource("event",if (word == "甲") 1L else 2L,0,word,"合成摘录")
            val detail = Obj().put("ref",1).put("title",word).put("quote","合成摘录")
            Obj().put("source","events").put("status","found").put("results",Arr(listOf(detail)))
                .put("list",Arr(listOf(Obj().put("ref",1)))).put("listComplete",true).toString()
        }
        val batch = AskQueryBatch(reader,AskModelProfile(maxItemsPerSource = 1),"",{ _,_ -> },{ _,_ -> })
        val queries = listOf("甲","乙").map { word ->
            requireNotNull(batch.parse(Obj().put("source","events").put("keywords",Arr(listOf(word)))))
        }
        val material = batch.collect("initial",queries,null)
        val listOnly = Obj(material.text.lineSequence().last())
        assertEquals(0,listOnly.getInt("shown"))
        assertTrue(listOnly.getBoolean("listComplete"))
        assertEquals(setOf("title"),listOnly.rows("list").single().keys())
        assertEquals("乙",listOnly.rows("list").single().getString("title"))
    }

    @Test fun samplingTiedTimesVisitsEachPositionOnlyABoundedNumberOfTimes() {
        val rows = (0 until 20_000).toList()
        var visits = 0
        val sampled = rows.evenlySpaced(500) {
            visits++
            if (it < 19_000) 0L else 1L
        }
        assertEquals(500, sampled.size)
        assertTrue(sampled.zipWithNext().all { (a,b) -> a < b })
        assertEquals(rows.first(), sampled.first())
        assertEquals(rows.last(), sampled.last())
        assertTrue(visits <= rows.size + 2 * sampled.size + 2)
        assertEquals(emptyList<Int>(), rows.evenlySpaced(0) { error("无取样") })
    }

    @Test fun escapedOversizeRowDoesNotCrowdOutSmallEntries() {
        val long = "\"\\".repeat(40_000)
        for (budget in listOf(Int.MIN_VALUE, -1, 0, 80)) {
            val page = Obj().put("list", Arr(listOf("甲", long, "乙").map { Obj().put("title", it) }))
                .put("listComplete", true)
            fitSourceList(page, budget)
            assertFalse(page.getBoolean("listComplete"))
            assertEquals(if (budget > 0) listOf("甲", "乙") else emptyList(), page.rows("list").map { it.getString("title") })
            val row = Obj().put("quote", long)
            fitQuotes(listOf(row), budget)
            assertTrue(row.getString("quote").length in 24..900)
            if (budget > 0) assertTrue(row.toString().length <= budget)
        }
    }

    @Test fun renumberedPreviousMaterialMatchesActualWireLength() {
        fun source(id: Int) = AskSource("event",id.toLong(),0,"标题","")
        val old = (1..12).map { source(it) to Obj().put("quote","带转义\"").toString() }
        val context = AskContext("", emptyList(), previous = old)
        val measure = context.previousSizeAfterAdding()
        val current = mutableListOf<AskSource>()
        for (id in (20..31) + (1..12)) {
            current += source(id)
            assertEquals(context.withCurrent("", current).previousText.length, measure(current.last()))
        }
    }
}
