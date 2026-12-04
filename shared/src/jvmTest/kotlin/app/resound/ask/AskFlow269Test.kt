package app.resound.ask

import app.resound.ask.core.*
import app.resound.net.*
import app.resound.official.StrategyValues
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.currentCoroutineContext

class AskFlow269Test {
    private val started = CompletableDeferred<Unit>()
    private val records = mutableListOf<String>()
    private val readLimits = mutableListOf<Int>()
    private var alphaSize = 1
    private var requireParallel = false
    private fun provider(id: String) = object : AskSourceProvider {
        override val info = AskSourceInfo(id,id,id,setOf(id),"at","idx",CollectionMode.OnDemand,
            filters=listOf(AskFilter.Speaker, AskFilter.Place))
        override suspend fun status() = SourceStatus()
        override suspend fun query(range: AskRange, keywords: List<String>, limit: Int, filters: Obj): AskPage {
            if (requireParallel && id == "alpha") started.await()
            if (id == "beta") started.complete(Unit)
            records += id
            readLimits += limit
            val size = if (id == "alpha") alphaSize else 1
            return AskPage(List(minOf(limit,size)) { AskRecord(AskSource(id,7L+it,0,"合成条目",id)) },size > limit)
        }
        override suspend fun stats(range: AskRange, filters: Obj) = AskPage(emptyList())
    }
    private val catalog = AskSourceCatalog(listOf(provider("alpha"),provider("beta")),TimeZone.UTC)
    private val lookup: suspend (String,String,MutableList<AskSource>) -> String =
        { name, raw, refs -> catalog.executeTool(name,Obj(raw),refs).toString() }
    private val reader = AskPrefetchCore(lookup,{ _,_,_ -> false },TimeZone.UTC,catalog=catalog) { LocalDate(2026,1,5) }
    private val alpha = """{"source":"alpha","from":"2026-01-03","to":"2026-01-03","keywords":["甲"],"synonyms":["乙"],"filters":{"speaker":"甲"}}"""
    private val beta = """{"source":"beta","limit":2}"""
    private val plans = """{"needsLookup":true,"followUp":false,"queries":[$alpha,$beta]}"""
    private var trace = Obj()
    private suspend fun run(profile: AskModelProfile, model: AskModel, context: suspend (Boolean?) -> AskContext? = { null }): AskEngineCore.Update {
        val engine = AskEngineCore(model,catalog.definitions(),lookup,{ _,_ -> },prefetch=reader::read,
            reader=reader, modelProfile={ profile }, observeQuestion={ trace=it })
        lateinit var last: AskEngineCore.Update
        engine.answerWithContext("",emptyList(),"合成问题",context) {
            assertFalse(it.text.trimStart().startsWith("{"))
            last=it
        }
        return last
    }

    @Test fun repairedMissNeedsNoCitationRegardlessOfWording() = runTest {
        alphaSize = 0
        for (answer in listOf("没有记录。", "在这段时间的资料里，你没提到过这件事。")) {
            records.clear()
            var calls = 0
            val result = run(AskModelProfile(), AskModel { messages, tools, _, _ ->
                val text = when (++calls) {
                    1 -> """{"needsLookup":true,"followUp":false,"queries":[{"source":"alpha"}]}"""
                    2 -> { assertTrue("not_found" in messages); "$answer[^9]" }
                    3 -> {
                        assertTrue("没有可引用记录" in messages)
                        assertEquals("[]", tools)
                        answer
                    }
                    else -> error("只修复一次")
                }
                reply(text, emptyList())
            })
            assertEquals(listOf("alpha"), records)
            assertEquals(3, calls)
            assertNull(result.error)
            assertEquals(answer, result.text)
            assertTrue(result.sources.isEmpty())
        }
    }

    @Test fun deliveryPreservesOrderReferencesSignalsAndParallelReads() = runTest {
        requireParallel = true
        val snapshots = AskDelivery.entries.map { delivery ->
            var calls = 0
            val answer = run(AskModelProfile(delivery=delivery), AskModel { _, tools,_,_ ->
                if (calls++ == 0 && delivery == AskDelivery.tools) {
                    assertTrue("query_source" in tools)
                    reply("",listOf(tool("a","query_source",alpha),tool("b","query_source",beta)))
                } else if (calls == 1) reply(plans,emptyList())
                else reply("甲[^1]乙[^2]",emptyList())
            })
            assertNull(answer.error)
            assertEquals(listOf("alpha","beta"),answer.sources.map { it.kind })
            assertEquals(2,trace.getInt("modelCalls"))
            answer.sources to trace.getJSONArray("rounds").toString()
        }
        assertEquals(snapshots.first(),snapshots.last())
    }

    @Test fun invalidQueriesAreDroppedIndependentlyAndOldSourcesRemainReadable() = runTest {
        val inputs = listOf("""{"needsLookup":true,"followUp":false,"queries":[{"source":"absent"},
            {"source":"beta","from":"2026-02-31"},{"source":"alpha","filters":{"unknown":true}}]}""" to true,
            """{"needsLookup":true,"followUp":false,"ranges":[],"sources":[{"type":"alpha","filters":{"unknown":true}}]}""" to false)
        for ((plan,newFormat) in inputs) {
            var count=0
            val answer=run(AskModelProfile(),AskModel { _,_,_,_ -> reply(if (count++==0) plan else "条目[^1]",emptyList()) })
            assertEquals(listOf("alpha"),answer.sources.map { it.kind })
            val dropped=trace.getJSONArray("dropped")
            assertEquals(if (newFormat) 3 else 1,dropped.length())
        }
    }

    @Test fun statsWithSearchTermsKeepFiltersAndReportTheExecutedMode() = runTest {
        var calls = 0
        val plan = """{"needsLookup":true,"followUp":false,"queries":[{"source":"alpha","mode":"stats","synonyms":["乙"],"filters":{"speaker":"甲"}}]}"""
        val result = run(AskModelProfile(), AskModel { messages,_,_,_ ->
            if (calls++ == 0) reply(plan,emptyList()) else {
                assertTrue("total" in messages)
                reply("条目[^1]",emptyList())
            }
        })
        assertNull(result.error)
        val query = trace.getJSONArray("rounds").getJSONObject(0).getJSONArray("queries").getJSONObject(0).getJSONObject("query")
        assertEquals("details",query.getString("mode"))
        assertEquals("甲",query.getJSONObject("filters").getString("speaker"))
        assertTrue("stats_to_details" in trace.getJSONArray("dropped").toString())
    }

    @Test fun boundedSupplementsAndConstrainedTransport() = runTest {
        for (limit in listOf(0,1,3)) {
            var calls=0
            val result=run(AskModelProfile(constrainedOutput=true,maxSupplementRounds=limit,maxQueriesPerRound=1),
                AskModel { _, _,delta,_ ->
                    val format=currentCoroutineContext()[AskResponseFormat]?.format
                    val response=when (calls++) {
                        0 -> { assertTrue(format.toString().contains("needsLookup")); plans }
                        in 1..limit -> {
                            assertTrue(format.toString().contains("queries"))
                            val newQuery = Obj(beta).put("keywords",Arr(listOf("词$calls")))
                            """{"queries":[$newQuery,$alpha]}"""
                        }
                        else -> { assertNull(format); "条目[^1]" }
                    }
                    delta(response)
                    reply(response,emptyList())
                })
            assertNull(result.error)
            assertEquals(limit,trace.getInt("supplementRounds"))
            assertEquals(limit+2,trace.getInt("modelCalls"))
            val rounds=trace.getJSONArray("rounds")
            assertTrue((0 until rounds.length()).all { rounds.getJSONObject(it).getJSONArray("queries").length()==1 })
        }
    }

    @Test fun allRepeatedQueriesGoStraightToAnswerWithTheOriginalReferenceInBothDeliveries() = runTest {
        val initial = Obj(alpha).put("limit",2).put("keywords",Arr(listOf("甲","丙")))
            .put("filters",Obj().put("speaker","甲").put("place","甲地"))
        val repeated = Obj(alpha).put("from","2026-01-03 00:00").put("to","2026-01-03 23:59").put("limit",4)
            .put("keywords",Arr(listOf("丙","甲","丙"))).put("synonyms",Arr(listOf("乙","乙")))
            .put("filters",Obj().put("place","甲地").put("speaker","甲"))
        for (delivery in AskDelivery.entries) {
            records.clear()
            var calls = 0
            fun queries(rows: List<Obj>, planning: Boolean = false) = if (delivery == AskDelivery.tools) {
                reply("",rows.mapIndexed { index, row -> tool("q$index","query_source",row.toString()) })
            } else {
                val envelope = Obj().put("queries",Arr(rows))
                if (planning) envelope.put("needsLookup",true).put("followUp",false)
                reply(envelope.toString(),emptyList())
            }
            val answer = run(AskModelProfile(delivery=delivery,constrainedOutput=true,maxSupplementRounds=3),
                AskModel { messages, tools, _, _ ->
                    val format = currentCoroutineContext()[AskResponseFormat]
                    when (calls++) {
                        0 -> queries(listOf(initial),planning=true)
                        1 -> {
                            if (delivery == AskDelivery.tools) assertTrue("query_source" in tools) else assertNotNull(format)
                            queries(listOf(repeated,Obj(repeated.toString()).put("limit",1)))
                        }
                        2 -> {
                            assertEquals("[]",tools)
                            assertNull(format)
                            val wire = Arr(messages)
                            val sections = wire.getJSONObject(wire.length()-1).getString("content").split("\n\n")
                            val signals = Obj(sections.single { it.startsWith("{\"queryStatus\"") }).getJSONArray("queryStatus")
                            val original = Obj(sections.single { it.startsWith("{\"source\"") })
                            val queryId = signals.getJSONObject(0).getInt("queryId")
                            assertEquals(queryId,original.getInt("queryId"))
                            for (index in 1..2) {
                                val signal = signals.getJSONObject(index)
                                assertEquals(setOf("source","status","shown","results","repeatedOf","notice"),signal.keys())
                                assertEquals("repeated",signal.getString("status"))
                                assertEquals(queryId,signal.getInt("repeatedOf"))
                                assertEquals(0,signal.getInt("shown"))
                                assertEquals(0,signal.getJSONArray("results").length())
                                assertTrue("改换查询条件或直接作答" in signal.getString("notice"))
                            }
                            reply("条目[^1]",emptyList())
                        }
                        else -> error("全重复后直接作答")
                    }
                })
            assertNull(answer.error)
            assertEquals("alpha",answer.sources.single().kind)
            assertEquals(listOf("alpha"),records)
            assertEquals(0,trace.getInt("supplementRounds"))
            assertEquals(3,trace.getInt("modelCalls"))
            assertFalse(trace.optBoolean("formatError"))
            val skipped = trace.getJSONArray("rounds").getJSONObject(1).getJSONArray("queries")
            assertEquals(2,skipped.length())
            assertEquals("repeated",skipped.getJSONObject(0).getString("status"))
            assertEquals(1,skipped.getJSONObject(0).getInt("repeatedOf"))
        }
    }

    @Test fun largerLimitRereadsOnlyTruncatedQueriesAndMixedRoundCountsOnce() = runTest {
        alphaSize = 5
        fun query(limit: Int) = Obj(alpha).put("limit",limit).toString()
        var calls = 0
        val answer = run(AskModelProfile(maxSupplementRounds=2,maxItemsPerSource=3),AskModel { messages, _, _, _ ->
            reply(when (calls++) {
                0 -> """{"needsLookup":true,"followUp":false,"queries":[${query(2)}]}"""
                1 -> """{"queries":[${query(4)},${query(5)},$beta]}"""
                2 -> """{"queries":[${query(6)},$beta]}"""
                3 -> { assertTrue("repeated" in messages); "条目[^3]" }
                else -> error("全重复后直接作答")
            },emptyList())
        })
        assertNull(answer.error)
        assertEquals(9L,answer.sources.single().id)
        assertEquals(listOf("alpha","alpha","beta"),records)
        assertEquals(listOf(2,3,2),readLimits)
        assertEquals(1,trace.getInt("supplementRounds"))
        val rounds = trace.getJSONArray("rounds")
        val mixed = rounds.getJSONObject(1).getJSONArray("queries")
        assertEquals(listOf("truncated","repeated","found"),(0..2).map { mixed.getJSONObject(it).getString("status") })
        assertEquals(mixed.getJSONObject(0).getInt("queryId"),mixed.getJSONObject(1).getInt("repeatedOf"))
        val skipped = rounds.getJSONObject(2).getJSONArray("queries")
        assertEquals(mixed.getJSONObject(0).getInt("queryId"),skipped.getJSONObject(0).getInt("repeatedOf"))
        assertEquals(mixed.getJSONObject(2).getInt("queryId"),skipped.getJSONObject(1).getInt("repeatedOf"))
    }

    @Test fun changingAnySearchConditionRunsANewQuery() = runTest {
        val base = Obj(alpha).put("keywords",null).put("synonyms",null).toString()
        val changed = listOf(Obj(base).put("source","beta"), Obj(base).put("to","2026-01-04"),
            Obj(base).put("keywords",Arr(listOf("甲"))), Obj(base).put("synonyms",Arr(listOf("乙"))),
            Obj(base).put("filters",Obj().put("speaker","乙")), Obj(base).put("mode","stats"))
        var calls = 0
        val answer = run(AskModelProfile(maxQueriesPerRound=6), AskModel { _, _, _, _ ->
            reply(when (calls++) {
                0 -> """{"needsLookup":true,"followUp":false,"queries":[$base]}"""
                1 -> Obj().put("queries",Arr(changed)).toString()
                else -> "条目[^1]"
            },emptyList())
        })
        assertNull(answer.error)
        assertEquals(1,trace.getInt("supplementRounds"))
        val queries = trace.getJSONArray("rounds").getJSONObject(1).getJSONArray("queries")
        assertEquals(6,queries.length())
        assertTrue((0..5).all { queries.getJSONObject(it).has("queryId") })
    }

    @Test fun malformedSupplementAnswersFromExistingEvidenceAndNoLookupReadsNothing() = runTest {
        var n=0
        val result=run(AskModelProfile(),AskModel { messages,_,_,_ ->
            reply(when(n++) { 0 -> plans; 1 -> "{broken"; else -> {
                assertTrue("alpha" in messages); "条目[^1]"
            } },emptyList())
        })
        assertNull(result.error)
        assertEquals("alpha",result.sources.single().kind)
        assertTrue(trace.optBoolean("formatError"))
        records.clear()
        n=0
        val casual=run(AskModelProfile(),AskModel { messages,tools,_,_ ->
            val text=if(n++==0) """{"needsLookup":false,"followUp":false,"queries":[]}""" else {
                assertFalse("alpha" in messages); assertEquals("[]",tools); "你好"
            }
            reply(text,emptyList())
        }) { error("通用问题不加载资料") }
        assertEquals("你好",casual.text)
        assertTrue(records.isEmpty())
    }

    @Test fun understandingCanBeDisabledAndPreparedEvidenceStillCarriesReferences() = runTest {
        val profile = AskModelProfile(understand=false,maxSupplementRounds=0)
        val engine = AskEngineCore(AskModel { messages,tools,_,_ ->
            assertEquals("[]",tools)
            assertTrue("queryStatus" in messages && "alpha" in messages)
            reply("合成条目[^1]",emptyList())
        },catalog.definitions(),lookup,{ _,_ -> },prefetch=reader::read,reader=reader,
            modelProfile={ profile },observeQuestion={ trace=it })
        var answer: AskEngineCore.Update? = null
        engine.answer("",emptyList(),"说话人：甲") { answer=it }
        assertNull(answer!!.error)
        assertEquals("alpha",answer!!.sources.single().kind)
        assertEquals(1,trace.getInt("modelCalls"))
        assertEquals("program",trace.getJSONArray("rounds").getJSONObject(0).getString("stage"))
    }

    @Test fun compactPromptsKeepSchemasInTransportAndAvailabilityInUserMessage() = runTest {
        for (delivery in AskDelivery.entries) {
            var requests = 0
            val engine = AskEngineCore(AskModel { messages,tools,_,_ ->
                val wire = Arr(messages)
                val system = wire.getJSONObject(0).getString("content")
                assertTrue(catalog.queryFormat in system)
                assertFalse("anyOf" in system || "additionalProperties" in system)
                if (requests++ == 0) {
                    val state = Obj(wire.getJSONObject(1).getString("content")).getJSONObject("sources").getJSONObject("alpha")
                    assertEquals(setOf("enabled","reason","coverageUntil"),state.keys())
                    assertTrue(state.getBoolean("enabled"))
                    if (delivery == AskDelivery.tools) assertTrue("anyOf" in tools)
                    reply(plans,emptyList())
                } else {
                    for (field in listOf("propose_change","create_item","event_star","starred","due")) assertTrue(field in system)
                    reply("记录[^1]",emptyList())
                }
            }, catalog.definitions(),lookup,{ _,_ -> },propose = { _,_ -> error("本题只读") },
                prefetch = reader::read, reader = reader, modelProfile = { AskModelProfile(delivery = delivery) })
            engine.answer("",emptyList(),"查记录") { assertNull(it.error) }
            assertEquals(2,requests)
        }
    }

    @Test fun materialSharesSpaceWithoutChangingTheCitationRecord() = runTest {
        val full = "\"".repeat(900)
        val entries = (1L..5L).map {
            AskRecord(AskSource("event",it,1_700_000_000_000L,"标题",full),
                Obj().put("points","[\"要点\"]").put("people","[]").put("starred_at",1_700_000_000_000L))
        }
        val provider = object : AskSourceProvider by provider("events") {
            override suspend fun query(range: AskRange, keywords: List<String>, limit: Int, filters: Obj) =
                AskPage(entries.take(limit))
        }
        val store = AskSourceCatalog(listOf(provider),TimeZone.of("Asia/Shanghai"),mapOf("search_events" to "events"))
        val system = store.systemPrompt("{{TODAY}} {{CALENDAR}} {{APP_NAME}} {{SOURCES}} search_events",LocalDate(2026,1,5),"合成应用")
        assertFalse("{{" in system || "search_events" in system || app.resound.digest.core.DigestPrompt.VOICE_INPUT_RULES in system)
        assertTrue("合成应用" in system && "2026-01-05" in system && store.description() in system)
        for (limit in listOf(1,5)) {
            val refs = mutableListOf<AskSource>()
            val page = store.execute(Obj().put("source","events").put("limit",limit),refs)
            assertEquals(limit,page.getInt("shown"))
            for (i in 0 until limit) {
                val row = page.getJSONArray("results").getJSONObject(i)
                assertEquals(900 / limit,row.getString("quote").length)
                assertEquals(full,refs[row.getInt("ref")-1].quote)
                assertEquals("2023-11-15 06:13",row.getString("starred_time"))
                assertEquals(row.getString("time"),row.getString("starred_time"))
                assertEquals("要点",row.getJSONArray("points").getString(0))
                assertFalse(row.has("at") || row.has("starred_at") || row.has("people"))
            }
        }
        entries.first().fields.put("summary","\u0001".repeat(1500))
        val partial = store.execute(Obj().put("source","events").put("limit",5),mutableListOf())
        assertEquals("truncated",partial.getString("status"))
        assertEquals(5,partial.getInt("shown"))
        assertTrue(partial.getJSONArray("results").getJSONObject(0).has("notice"))

    }

    @Test fun listBudgetKeepsBothEndsAndReportsPartialCoverage() {
        val list = Arr((0 until 90).map { Obj().put("period",it).put("reason","范围内有记录的中断") })
        val page = Obj().put("list",list).put("listComplete",true)
        fitSourceList(page,500)
        val kept = page.getJSONArray("list")
        assertFalse(page.getBoolean("listComplete"))
        assertTrue(kept.toString().length <= 500)
        val indices = (0 until kept.length()).map { kept.getJSONObject(it).getInt("period") }
        assertEquals(0,indices.first())
        assertEquals(89,indices.last())
        val steps = indices.zipWithNext { a,b -> b-a }
        assertTrue(steps.max() - steps.min() <= 1)
        val times = (0L..80L).toList() + listOf(1000L,2000L,3000L)
        assertEquals(listOf(0L,1000L,2000L,3000L),times.evenlySpaced(4) { it })
    }

    @Test fun tableMatchingAndOldStrategyOverrideOnlyNamedFields() {
        val table=Obj("""{"default":{"maxSupplementRounds":3},"models":[{"provider":"sample","model":"fixture","profile":{"understand":false}}]}""")
        val profile=AskModelProfile.match(table,"sample","fixture")
        assertFalse(profile.understand)
        assertEquals(AskModelProfile(),AskModelProfile.match(table,"other","fixture"))
        val mapped=profile.withStrategy(StrategyValues(params=mapOf("maxToolCalls" to 4,"maxSupplementRounds" to 3,
            "historyTurns" to 2,"evidenceChars" to 1000,"maxItemsPerSource" to 8),switches=mapOf("strategy" to JsonPrimitive("tools"))))
        assertEquals(AskModelProfile(AskDelivery.tools,true,3,4,1000,2,8,false),mapped)
    }
}
