package app.resound.ask

import app.resound.ask.core.*
import app.resound.net.Arr
import app.resound.net.Obj
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AskProgress275Test {
    private val source = AskSource("line", 1, 0, "合成出处", "原文")

    @Test fun longStreamBoundsPreviewWorkAndPreservesTheFinalAnswer() = runTest {
        val body = "长".repeat(100_000) + "[^1]"
        val wire = "$body\n[^1]: 不显示的定义"
        var calls = 0
        val engine = engine(TestStream { _, _, delta, _ ->
            check(++calls == 1)
            for (char in wire) delta(char.toString())
            reply(wire, emptyList())
        }, Arr(), { _, _, _ -> error("无需另查") }, { _, _ -> })
        var updates = 0
        var chars = 0L
        lateinit var last: AskEngineCore.Update
        engine.answer("", emptyList(), "查询", AskContext("资料", listOf(source), selected = true)) {
            check(++updates <= 320)
            chars += it.text.length
            assertFalse("定义" in it.text)
            last = it
        }
        assertTrue(chars <= 35L * wire.length)
        assertNull(last.error)
        assertEquals(body, last.text)
        assertEquals(listOf(source), last.sources)
    }

    @Test fun repeatedReferencesUseOneLookupPerDistinctNumber() {
        var reads = 0
        val available = object : AbstractList<AskSource>() {
            override val size = 2
            override fun get(index: Int): AskSource {
                check(++reads <= size)
                return source.copy()
            }
        }
        val answer = "[^2][^1]".repeat(5_000)
        val parsed = AskCitations.parse(answer, available)
        assertEquals(2, reads)
        assertEquals(listOf(source), parsed.sources)
        assertEquals("[^1][^1]".repeat(5_000), parsed.text)
    }

    @Test fun refOnlyListLooksUpEachDistinctTimeOnce() {
        val count = 4_000
        val page = Obj().put("listComplete", true).put("list",
            Arr(List(count) { Obj().put("ref", 1) }))
        var reads = 0
        fitSourceList(page, 256) {
            check(++reads == 1)
            "2024-01-01"
        }
        assertEquals(1, reads)
        assertFalse(page.getBoolean("listComplete"))
        assertTrue(page.rows("list").all { it.getInt("ref") == 1 })
        assertTrue(page.getJSONArray("list").length() in 1 until count)
        assertTrue(page.getJSONArray("list").toString().length <= 256)
    }
}
