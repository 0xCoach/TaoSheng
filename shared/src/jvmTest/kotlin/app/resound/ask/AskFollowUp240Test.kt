package app.resound.ask

import app.resound.ask.core.*
import app.resound.net.Arr
import app.resound.net.Obj
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import org.junit.Assert.*
import org.junit.Test

class AskFollowUp240Test {
    private val old = AskSource("line", 8, 0, "会议", "试运行两周")
    private val fresh = AskSource("line", 23, 0, "出行", "坐高铁")
    private val history = listOf(AskMessage(1, AskRole.Assistant, "试运行两周[^1]", listOf(old), 0, false))
    private val reader = AskContextCore(object : AskContextStore {
        override suspend fun refresh(source: AskSource) = Obj().put("at", source.at)
            .put("title", source.title).put("quote", source.quote).toString()
        override suspend fun record(source: AskSource) = AskContextRecord(1, 0, "会议", "", null, null)
        override suspend fun lines(eventId: Long?) = emptyList<AskContextLine>()
    })

    @Test fun refreshedRowsUseLocalTimeAndKeepIdentityOnlyInTheCitation() = runTest {
        val context = requireNotNull(reader.followUp(history,true))
        val (citation, json) = context.previous.single()
        val row = Obj(json)
        assertEquals(old,citation)
        assertEquals(AskTime.format(old.at,kotlinx.datetime.TimeZone.currentSystemDefault()),row.getString("time"))
        assertEquals(1,row.getInt("ref"))
        assertFalse(row.has("at") || row.has("id"))
    }

    private fun prefetch(match: AskSource?) = AskPrefetchCore({ name, _, sources ->
        val rows = Arr()
        if (match != null && name == "search_lines") {
            sources += match
            rows.put(Obj().put("ref", sources.size).put("quote", match.quote))
        }
        Obj().put("results", rows).toString()
    }) { LocalDate(2026, 12, 2) }

    @Test fun unrelatedQuestionFallsBackAndUsesNewRefInBothPrefetchPaths() = runTest {
        for (official in listOf(false, true)) {
            val lookup = prefetch(fresh)
            var calls = 0
            val updates = mutableListOf<AskEngineCore.Update>()
            val engine = AskEngineCore(AskModel { json, _, delta, _ ->
                val messages = Arr(json)
                val prompt = messages.getJSONObject(messages.length() - 1).getString("content")
                val text = if (!official && calls == 0) "试运行两周[^1]" else {
                    assertTrue(prompt.indexOf(fresh.quote) in 0 until prompt.indexOf("上一轮回答引用过的记录"))
                    "坐高铁[^1]"
                }
                calls++
                delta(text)
                reply(text, emptyList())
            }, "[]", { _, _, _ -> error("未调用工具") }, { _, _ -> },
                mode = { if (official) AskMode.Prefetch else AskMode.Tools },
                prefetch = lookup::read, reader = lookup.takeIf { official })
            engine.answer("", history, "怎么出行？", reader.followUp(history), updates::add)
            assertEquals(if (official) 1 else 2, calls)
            assertEquals(AskMode.Prefetch, updates.last().mode)
            assertEquals(listOf(fresh), updates.last().sources)
            assertTrue(updates.none { old in it.sources })
        }
    }

    @Test fun emptySearchRejectsPreviousOnlyAnswerAndPartialUnlessFollowUpIsConfirmed() = runTest {
        for (confirmed in listOf(null, true)) {
            for (partial in listOf(false, true)) {
                val context = reader.followUp(history, confirmed)
                val lookup = prefetch(null)
                val text = if (partial) """[补查]{"missing":"后来进展","keywords":["进展"],"partial":"试运行两周[^1]"}"""
                    else "试运行两周[^1]"
                val engine = AskEngineCore(AskModel { _, _, _, _ -> reply(text, emptyList()) },
                    "[]", { _, _, _ -> error("不应调用工具") }, { _, _ -> }, mode = { AskMode.Prefetch },
                    prefetch = lookup::read, reader = lookup)
                var final: AskEngineCore.Update? = null
                engine.answer("", history, if (confirmed == true) "那他后来怎么说？" else "怎么出行？", context) { final = it }
                assertEquals(if (confirmed == true) listOf(old) else emptyList(), final!!.sources)
                assertEquals(confirmed == true, final!!.text.contains(old.quote))
            }
        }
        assertNull(reader.followUp(history, false))
    }

    @Test fun repairCannotAttachAnUnrelatedOldRefEvenWhenThereAreNewResults() = runTest {
        val lookup = prefetch(fresh)
        var calls = 0
        val updates = mutableListOf<AskEngineCore.Update>()
        val engine = AskEngineCore(AskModel { messages, _, delta, _ ->
            if (++calls == 2) assertTrue(messages.contains("与本题无关的上一轮记录不能引用"))
            val text = "试运行两周[^2]"
            delta(text)
            reply(text, emptyList())
        }, "[]", { _, _, _ -> error("不应调用工具") }, { _, _ -> }, mode = { AskMode.Prefetch },
            prefetch = lookup::read, reader = lookup)
        engine.answer("", history, "怎么出行？", reader.followUp(history), updates::add)
        assertEquals(2, calls)
        assertTrue(updates.last().text.contains("没找到"))
        assertTrue(updates.none { old in it.sources })
    }

    @Test fun toolResultComesBeforePreviousRecordsAndSelectedRecordNeedsNoSearch() = runTest {
        for (selected in listOf(false, true)) {
            var calls = 0
            val context = if (selected) reader.read(old.copy(kind = "event")) else reader.followUp(history)
            val engine = engine(TestStream { messages, _, _, _ ->
                if (!selected && calls++ == 0) reply("", listOf(tool("1", "search_lines", "{}")))
                else {
                    if (!selected) {
                        assertTrue(messages.toString().indexOf(fresh.quote) < messages.toString().lastIndexOf(old.quote))
                        val previous = messages.getJSONObject(messages.length() - 1).getString("content")
                        assertTrue(previous.contains("\"ref\":2"))
                    }
                    reply("回答[^1]", emptyList())
                }
            }, Arr(), { _, _, sources -> sources += fresh; Obj().put("quote", fresh.quote).put("ref", sources.size) }, { _, _ -> })
            var final: AskEngineCore.Update? = null
            engine.answer("", history, "具体记录是什么？", context) { final = it }
            assertNull(final!!.error)
            assertEquals(if (selected) context!!.sources else listOf(fresh), final!!.sources)
            assertEquals(AskMode.Tools, final!!.mode)
        }
    }
}
