package app.resound.ask

import app.resound.ask.core.*
import app.resound.net.Arr
import app.resound.net.Obj
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.Assert.*
import org.junit.Test

class AskListCitation274Test {
    private val record = AskSource("event", 7, 1000, "首项", "原文")
    private var titles = listOf("首项","次项")
    private var access = SourceStatus()
    private val provider = object : AskSourceProvider {
        override val info = AskSourceInfo("events","事件","",setOf("events"),"","",CollectionMode.OnDemand)
        override suspend fun status() = access
        override suspend fun query(range: AskRange, keywords: List<String>, limit: Int, filters: Obj): AskPage {
            val entries = titles.map { title ->
                AskListEntry(Obj().put("title",title).put("time","2024-01-02 03:04"),
                    record.takeIf { title == it.title })
            }
            return AskPage(listOf(AskRecord(record)),listing = entries)
        }
        override suspend fun stats(range: AskRange, filters: Obj) = query(range,emptyList(),1,filters)
    }
    private val catalog = AskSourceCatalog(listOf(provider),TimeZone.UTC)

    @Test fun savedListOpensAndRechecksCurrentRowsAndPermission() = runTest {
        val refs = mutableListOf(record.copy(id = 42))
        val page = catalog.execute(Obj().put("source","events").put("mode","stats"),refs)
        val selected = AskCitations.parse("清单[^${page.getInt("listRef")}]",refs)
        assertFalse(selected.invalid)
        assertEquals("清单[^1]",selected.text)
        val json = AskCitations.encodeMessage(selected.sources,AskMode.Tools)
        val saved = AskCitations.decode(json).single()
        assertEquals(selected.sources.single(),saved)
        assertEquals("完整清单（2 条）\n1. 首项 · 2024-01-02 03:04\n2. 次项 · 2024-01-02 03:04",saved.quote)
        assertEquals("stats",Obj(json).getJSONArray("sources").getJSONObject(0).getJSONObject("query").getString("mode"))
        titles = listOf("变更后的标题")
        val current = requireNotNull(catalog.refresh(saved)).getString("quote")
        assertTrue("变更后的标题" in current && "次项" !in current)
        access = SourceStatus(MissingReason.privacy_off)
        assertNull(catalog.refresh(saved))
    }

    @Test fun followUpUsesFreshListAndKeepsWholeEntriesWithinBudget() = runTest {
        val store = object : AskContextStore {
            override suspend fun refresh(source: AskSource) = catalog.refresh(source)?.toString()
            override suspend fun record(source: AskSource): AskContextRecord = error("清单不按单条事件查找")
            override suspend fun lines(eventId: Long?): List<AskContextLine> = error("不查原话")
        }
        val refs = mutableListOf<AskSource>()
        val page = catalog.execute(Obj().put("source","events").put("mode","stats"),refs)
        val saved = refs[page.getInt("listRef") - 1]
        val history = listOf(AskMessage(1, AskRole.Assistant,"清单[^1]",listOf(saved),0,false))
        titles = (1..35).map { "更新后的清单条目 $it" }
        val follow = requireNotNull(AskContextCore(store,TimeZone.UTC).followUp(history,true))
        val source = follow.sources.single()
        assertTrue(source.quote.length > 900 && titles.last() in source.quote)
        assertEquals(source.quote,Obj(follow.previous.single().second).getString("quote"))
        assertFalse("次项" in follow.text)
        access = SourceStatus(MissingReason.privacy_off)
        assertTrue(AskContextCore(store,TimeZone.UTC).followUp(history,true)!!.sources.isEmpty())
    }

    @Test fun batchListResolvesOnlyDisplayedEntriesAfterSamplingAndRenumbering() = runTest {
        titles = listOf(record.title) + (1..100).map { "条目-${it.toString().padStart(3,'0')}" }
        val reader = AskPrefetchCore({ name,raw,refs -> catalog.executeTool(name,Obj(raw),refs).toString() },
            { _,_,_ -> false },TimeZone.UTC,catalog = catalog) { LocalDate(2024,1,2) }
        val batch = AskQueryBatch(reader,AskModelProfile(evidenceChars = 480),"",{ _,_ -> },{ _,_ -> })
        val input = Obj().put("source","events")
        val context = batch.collect("initial",listOf(requireNotNull(batch.parse(input))),
            AskContext("已有摘录",listOf(record.copy(id = 99))))
        assertTrue(context.text.length <= 480)
        val page = Obj(context.currentText.lineSequence().last())
        val list = context.sources[page.getInt("listRef") - 1]
        val displayed = page.rows("list").map { entry ->
            if (entry.has("ref")) context.sources[entry.getInt("ref") - 1].title else entry.getString("title")
        }
        assertFalse(page.getBoolean("listComplete"))
        assertTrue(list.quote.startsWith("部分清单（${displayed.size} 条）"))
        assertEquals(displayed,list.quote.lines().drop(1).map { it.substringAfter(". ").substringBefore(" ·") })
    }

    @Test fun finalMarkersAlwaysResolveAndMissingOnlyNeedsNoSource() = runTest {
        val listRef = listCitation(Obj().put("source","events"),"事件",0).copy(quote = "完整清单（0 条）")
        val context = AskContext("资料",listOf(record,listRef),selected = true)
        for ((answer, expected) in listOf(
            "清单[^2]，没有记录[^31]。同一清单[^2]。" to "清单[^1]，没有记录。同一清单[^1]。",
            "没有记录[^31]。" to "没有记录。",
            "清单[^2]，附注[[^99]^83]。" to "清单[^1]，附注 。",
            "已经出发[^31]。没找到其他记录。" to null,
        )) {
            var calls = 0
            val engine = engine(TestStream { messages,tools,_,_ ->
                if (++calls == 2) {
                    assertTrue("1 至 2" in messages.toString())
                    assertEquals(0,tools.length())
                }
                reply(answer,emptyList())
            },Arr(),{ _,_,_ -> error("不应再查询") },{ _,_ -> })
            lateinit var final: AskEngineCore.Update
            engine.answer("",emptyList(),"查询",context) { final = it }
            assertEquals(2,calls)
            val reopened = AskCitations.parse(final.text,final.sources)
            assertFalse(reopened.invalid)
            assertEquals(final.text,reopened.text)
            assertEquals(final.sources,reopened.sources)
            if (expected == null) assertNotNull(final.error) else {
                assertNull(final.error)
                assertEquals(expected,final.text)
                assertEquals(if ("[^1]" in expected) listOf(listRef) else emptyList(),final.sources)
            }
        }
    }
}
