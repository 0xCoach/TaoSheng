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
    private var requireParallel = false
    private fun provider(id: String) = object : AskSourceProvider {
        override val info = AskSourceInfo(id,id,id,setOf(id),"at","idx",CollectionMode.OnDemand,filters=listOf(AskFilter.Speaker))
        override suspend fun status() = SourceStatus()
        override suspend fun query(range: AskRange, keywords: List<String>, limit: Int, filters: Obj): AskPage {
            if (requireParallel && id == "alpha") started.await()
            if (id == "beta") started.complete(Unit)
            records += id
            val record = AskSource(id,7,0,"合成条目",id)
            return AskPage(listOf(AskRecord(record)))
        }
        override suspend fun stats(range: AskRange) = AskPage(emptyList())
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

    @Test fun boundedSupplementsAndConstrainedTransport() = runTest {
        for (limit in listOf(0,1,3)) {
            var calls=0
            val result=run(AskModelProfile(constrainedOutput=true,maxSupplementRounds=limit,maxQueriesPerRound=1),
                AskModel { _, _,delta,_ ->
                    val format=currentCoroutineContext()[AskResponseFormat]?.format
                    val response=when (calls++) {
                        0 -> { assertTrue(format.toString().contains("needsLookup")); plans }
                        in 1..limit -> { assertTrue(format.toString().contains("queries")); """{"queries":[$beta,$alpha]}""" }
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

    @Test fun tableMatchingAndOldStrategyOverrideOnlyNamedFields() {
        val table=Obj("""{"default":{"maxSupplementRounds":1},"models":[{"provider":"sample","model":"fixture","profile":{"understand":false}}]}""")
        val profile=AskModelProfile.match(table,"sample","fixture")
        assertFalse(profile.understand)
        assertEquals(AskModelProfile(),AskModelProfile.match(table,"other","fixture"))
        val mapped=profile.withStrategy(StrategyValues(params=mapOf("maxToolCalls" to 4,"maxSupplementRounds" to 3,
            "historyTurns" to 2,"evidenceChars" to 1000,"maxItemsPerSource" to 8),switches=mapOf("strategy" to JsonPrimitive("tools"))))
        assertEquals(AskModelProfile(AskDelivery.tools,true,3,4,1000,2,8,false),mapped)
    }
}
