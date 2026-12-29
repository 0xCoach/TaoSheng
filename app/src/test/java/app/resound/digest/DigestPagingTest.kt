package app.resound.digest

import android.app.Application
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.data.*
import app.resound.digest.core.DigestOutcome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class DigestPagingTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val state get() = context.getSharedPreferences("digest-state", 0)
    private lateinit var db: CaptureDatabase
    private val client = LlmClient()

    @Before fun open() {
        state.edit().clear().commit()
        db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java)
            .setDriver(AndroidSQLiteDriver()).allowMainThreadQueries().build()
    }
    @After fun close() = db.close()

    private suspend fun seed(n: Int) {
        db.capture().segment(SegmentEntity(1, 0, 3_000_000, "mic", "/synthetic", 0, "Done"))
        db.transcribe().insertLines((1L..n.toLong()).map { id ->
            // 跨两页仍为同一时间，行号与开始时间排序不同。
            val start = if (id == n.toLong()) 0L else 500L
            TranscriptLineEntity(id, 1, start, start + 300, "合成🎧", null)
        })
    }

    @Test fun sameTimeAndUtf16LengthSurvivePageBoundaries() = runBlocking {
        seed(2051)
        db.memory().markDigested(listOf(14L, 18L), 3_000_000)
        val expected = db.memory().undigestedLines()
        val planned = db.memory().digestCandidates()
        assertEquals(2049, planned.size)
        assertEquals(expected.map { it.id }, planned.map { it.id })
        assertEquals(expected.map { it.text.length }, planned.map { it.textLength })
        assertEquals(expected.map { it.id }, db.memory().waitingTimes().map { it.id })
    }

    private fun runner(sent: MutableList<List<Long>>, beforeReply: suspend () -> Unit = {}) =
        DigestRunner(context, db.memory(), client, AndroidDigestSettings(context, client),
            { "合成" }, { true }, now = { 9_000_000L }, readKey = { "fixture" },
            request = { _, _, _, _ ->
                val ids = checkNotNull(state.getString("inflight-lines", null)).split(',').map(String::toLong)
                sent += ids
                beforeReply()
                LlmReply("""{"events":[{"from":1,"to":${ids.size},"title":"合成事件"}],"items":[]}""", 1, 1)
            })

    @Test fun pageDoesNotSplitConversationAndNewInsertWaitsUntilNextRun() = runBlocking {
        seed(1250)
        val expected = DigestRunner.batches(db.memory().undigestedLines()).map { batch -> batch.map { it.id } }
        val sent = mutableListOf<List<Long>>()
        val runner = runner(sent) {
            if (sent.size == 1) db.transcribe().insertLines(listOf(TranscriptLineEntity(1251, 1, 500, 800, "新增", null)))
        }
        assertEquals(DigestOutcome.Done, runner.runOutcome(force = true))
        assertEquals(expected, sent)
        assertEquals(listOf(1251L), db.memory().digestCandidates().map { it.id })
    }

    @Test fun deletionWhileFirstBatchRunsNeverSendsRemovedLine() = runBlocking {
        seed(1100)
        val sent = mutableListOf<List<Long>>()
        val runner = runner(sent) {
            if (sent.size == 1) db.writeSql("DELETE FROM transcript_lines WHERE id=1050")
        }
        runner.runOutcome(force = true)
        assertEquals(1, sent.size)
        assertTrue(db.memory().undigestedCount() > 0)
        runner.runOutcome(force = true)
        assertFalse(sent.flatten().contains(1050L))
        assertEquals(1099, sent.flatten().toSet().size)
        assertEquals(1099, sent.flatten().size)
        assertEquals(0, db.memory().undigestedCount())
    }
}
