package app.resound.capture

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LiveDraftStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val file get() = File(temp.root, "live-drafts.jsonl")
    private fun rows() = file.readLines().map(::JSONObject)

    @Test fun appendsJsonLinesAndExposesLastFifty() {
        val store = LiveDraftStore(temp.root, true) { 1000 }
        val ticket = requireNotNull(store.generation)
        for (index in 0L..50L) store.publish(ticket, index * 1000, index * 1000 + 400, "一行\n原话", null)
        val first = rows().first()
        assertEquals(setOf("type", "id", "startAt", "endAt", "text", "speaker", "at"), first.keys().asSequence().toSet())
        assertEquals("draft", first.getString("type"))
        assertEquals(0L, first.getLong("id"))
        assertEquals(400L, first.getLong("endAt"))
        assertEquals(1000L, first.getLong("at"))
        assertEquals("一行\n原话", first.getString("text"))
        assertTrue(first.isNull("speaker"))
        assertEquals(51, rows().size)
        assertEquals((1L..50L).map { it * 1000 }, store.drafts.value.map { it.id })
    }

    @Test fun compactsOnlyExpiredRowsAndReplacesTheInode() = runBlocking {
        var now = 0L
        val store = LiveDraftStore(temp.root, true) { now }
        val ticket = requireNotNull(store.generation)
        store.publish(ticket, 10, 11, "x".repeat(255 * 1024), null)
        now += 29 * 60_000L
        store.publish(ticket, 20, 21, "保留", null)
        now += 2 * 60_000L
        file.inputStream().use { previous ->
            val text = "y".repeat(4096)
            listOf(
                async(Dispatchers.IO) { store.publish(ticket, 30, 31, text, null) },
                async(Dispatchers.IO) { store.publish(ticket, 40, 41, "同时追加", null) },
            ).awaitAll()
            assertEquals(setOf("保留", text, "同时追加"), rows().map { it.getString("text") }.toSet())
            assertTrue(previous.bufferedReader().readLine().contains("\"id\":10"))
        }
        assertFalse(File(temp.root, "live-drafts.jsonl.tmp").exists())
    }

    @Test fun recordsOverlappingFinalAndErasesDroppedText() {
        val store = LiveDraftStore(temp.root, true) { 5000 }
        val ticket = requireNotNull(store.generation)
        store.publish(ticket, 1000, 2000, "删除", "我")
        store.publish(ticket, 2000, 3000, "保留", null)
        store.finalSaved(42, 1950, 2000)
        assertEquals(listOf(true, false), store.drafts.value.map { it.replaced })
        store.drop(listOf(1500L to 1800L))
        assertEquals(listOf(2000L), store.drafts.value.map { it.id })
        val records = rows()
        assertEquals(listOf("draft", "final", "drop"), records.map { it.getString("type") })
        val final = records[1]
        assertEquals(setOf("type", "segmentId", "startAt", "endAt", "at"), final.keys().asSequence().toSet())
        assertEquals(listOf(42L, 1950L, 2000L, 5000L), listOf("segmentId", "startAt", "endAt", "at").map(final::getLong))
        val drop = records[2]
        assertEquals(setOf("type", "startAt", "endAt", "at"), drop.keys().asSequence().toSet())
        assertEquals(listOf(1500L, 1800L, 5000L), listOf("startAt", "endAt", "at").map(drop::getLong))
        assertEquals("replaced", store.publish(ticket, 1975, 2500, "迟到正式稿", null))
    }

    @Test fun dropErasesLeftoversWhenDisabledAndStopsAtNow() {
        file.writeText("{\"type\":\"draft\",\"id\":1,\"startAt\":1,\"endAt\":2,\"text\":\"残留\",\"speaker\":null,\"at\":1}\n")
        LiveDraftStore(temp.root, false) { 5000 }.drop(listOf(1L to 2L))
        assertFalse(file.exists())
        val store = LiveDraftStore(temp.root, true) { 5000 }
        val ticket = requireNotNull(store.generation)
        // 采样时钟比墙钟略快时，已发布草稿的时间会落在「此刻」之后，也要擦掉。
        store.publish(ticket, 5100, 5600, "时钟略快的草稿", null)
        // 删「今天全天」这类延伸到未来的区间，不能挡住删除之后新说的话。
        store.drop(listOf(4000L to 86_400_000L))
        assertTrue(store.drafts.value.isEmpty())
        assertFalse(file.readText().contains("时钟略快"))
        assertEquals("privacy", store.publish(ticket, 4500, 4900, "删除前切出的", null))
        assertNull(store.publish(ticket, 5000, 6000, "删除后新说的", null))
    }

    @Test fun disablesFileAndMemoryAndFinalAndDropCannotRecreateIt() {
        val store = LiveDraftStore(temp.root, false)
        store.finalSaved(42, 1000, 2000)
        assertFalse(file.exists())
        store.setEnabled(true)
        store.publish(requireNotNull(store.generation), 1000, 2000, "草稿", null)
        assertTrue(file.exists())
        store.setEnabled(false)
        store.finalSaved(42, 1000, 2000)
        store.drop(listOf(1000L to 2000L))
        assertFalse(file.exists())
        assertTrue(store.drafts.value.isEmpty())
    }
}
