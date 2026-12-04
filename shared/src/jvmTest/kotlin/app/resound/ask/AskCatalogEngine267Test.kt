package app.resound.ask

import app.resound.ask.core.*
import app.resound.net.*
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.Assert.*
import org.junit.Test

class AskCatalogEngine267Test {
    @Test fun invalidOutputRetriesOnceWithoutDisplayingInternalMarkers() = runTest {
        for ((replies, expected) in listOf(
            listOf("答复[无需记录]你好", "[无需记录]你好") to "你好",
            listOf("", "[无需记录]") to "这次没有收到可显示的回答，请重新提问。",
        )) {
            var calls = 0
            val engine = AskEngineCore(AskModel { _, _, delta, _ ->
                val text = replies[calls++]
                text.forEach { delta(it.toString()) }
                AskReply(NetStreamReply(text, emptyList(),null))
            }, "[]", { _,_,_ -> error("无需查询") }, { _,_ -> }, prefetch = { _,_ -> error("无需预查") })
            val visible = mutableListOf<String>()
            engine.answer("",emptyList(),"问候") { visible += it.text }
            assertEquals(2,calls)
            assertEquals(expected,visible.last())
            assertFalse(visible.any { "[无" in it })
        }
    }

    @Test fun replayUsesRegisteredSourceAndSkipsReadOnGeneralQuestion() = runTest {
        val record = AskSource("fixture",7,0,"合成记录","合成摘要")
        val info = AskSourceInfo("fixture","合成","提供测试记录",setOf("fixture"),"at","idx",CollectionMode.Continuous)
        var reads = 0
        val provider = object : AskSourceProvider {
            override val info = info
            override suspend fun status() = SourceStatus()
            override suspend fun query(range: AskRange, keywords: List<String>, limit: Int, filters: Obj): AskPage {
                reads++
                return AskPage(listOf(AskRecord(record)))
            }
            override suspend fun stats(range: AskRange, filters: Obj): AskPage {
                reads++
                return AskPage(listOf(AskRecord(record.copy(quote="合计一条"))))
            }
        }
        val catalog = AskSourceCatalog(listOf(provider),TimeZone.UTC)
        val reader = AskPrefetchCore({ name,args,refs -> catalog.executeTool(name,Obj(args),refs).toString() },
            { _,_,_ -> false },TimeZone.UTC,catalog=catalog) { LocalDate(2025,1,2) }
        for (lookup in listOf(false,true)) {
            var n = 0
            val engine = AskEngineCore(AskModel { messages,_,_,_ ->
                val reply = if (n++ == 0) {
                    assertTrue("fixture" in messages && "{{SOURCES}}" !in messages)
                    val source = if (lookup) """{"type":"fixture","keywords":[],"synonyms":[]}""" else ""
                    """{"needsLookup":$lookup,"followUp":false,"ranges":[],"sources":[$source]}"""
                } else if (lookup) {
                    assertTrue(messages.indexOf("合计一条") in 0 until messages.indexOf("合成摘要"))
                    "有一条记录[^1]。"
                } else "你好。"
                AskReply(NetStreamReply(reply, emptyList(),null))
            },catalog.definitions(),{ _,_,_ -> error("未请求工具") },{ _,_ -> },mode={ AskMode.Prefetch },
                prefetch=reader::read,reader=reader)
            var last: AskEngineCore.Update? = null
            engine.answerWithContext("", emptyList(),"昨天的问题",{ assertTrue(lookup); null }) { last=it }
            assertNull(last!!.error)
            assertEquals(if (lookup) 2 else 0,reads)
        }
    }
}
