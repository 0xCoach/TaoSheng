package app.resound.digest

import android.app.Application
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.data.CaptureDatabase
import app.resound.data.SegmentEntity
import app.resound.data.TranscriptLineEntity
import app.resound.digest.core.DigestOutcome
import app.resound.official.BillingTask
import app.resound.official.OfficialError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class DigestBillingTask329Test {
    private val context get() = RuntimeEnvironment.getApplication()
    private val state get() = context.getSharedPreferences("digest-state", 0)
    private lateinit var db: CaptureDatabase
    private lateinit var settings: AndroidDigestSettings
    private val client = LlmClient()
    private val sent = mutableListOf<Pair<String, Int>>()
    private val runs = mutableListOf<app.resound.official.LedgerRun?>()
    private val good = """{"events":[{"from":1,"to":2,"title":"合成事件"}],"items":[]}"""
    private var respond: suspend (Int) -> String = { good }

    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java)
            .setDriver(AndroidSQLiteDriver()).allowMainThreadQueries().build()
        context.getSharedPreferences("llm-providers", 0).edit()
            .putString("saved", """[{"id":"${OfficialLlmProvider.ID}"}]""").putString("activeId", OfficialLlmProvider.ID).commit()
        settings = AndroidDigestSettings(context, client)
        settings.setFailoverEnabled(false)
    }
    @After fun close() = db.close()

    private suspend fun seed(count: Int, from: Int = 1) {
        val id = from.toLong()
        db.capture().segment(SegmentEntity(id, id * 1000, (id + count) * 1000, "mic", "/fixture-$id", 0, "Done"))
        db.transcribe().insertLines((id until id + count).map { TranscriptLineEntity(it, id, it * 1000, it * 1000 + 500, "合成", null) })
    }
    /** 每次新建，等同于进程重启。 */
    private fun run() = runBlocking { runner().runOutcome(force = true) }
    private fun runner() = DigestRunner(context, db.memory(), client, settings, { "合成" }, { true }, now = { 3_600_000 },
        readKey = { "" }, request = { _, _, _, _ ->
            val size = checkNotNull(state.getString("inflight-lines", null)).split(',').size
            sent += checkNotNull(currentCoroutineContext()[BillingTask]?.id) to size
            runs += currentCoroutineContext()[app.resound.official.LedgerRun]
            LlmReply(respond(size), 0, 0)
        })

    @Test fun networkFailureRetriesByItselfWithSameTaskAndSameLines() = runBlocking {
        seed(3)
        respond = { throw OfficialError.Network.toLlmException() }
        assertTrue(run() is DigestOutcome.Retryable)
        seed(2, from = 10) // 失败之后又有新原话，不能混进原来那批
        respond = { good }
        assertEquals(DigestOutcome.Done, run())
        assertEquals(listOf(3, 3, 2), sent.map { it.second })
        assertEquals(sent[0].first, sent[1].first)
        assertNotEquals(sent[0].first, sent[2].first)
        assertEquals(0, db.memory().undigestedCount())
        assertFalse(state.all.keys.any { it.startsWith("task/") || it.startsWith("inflight") })
    }

    @Test fun cancelledRequestResumesWithSameTask() = runBlocking {
        seed(3)
        val started = CompletableDeferred<Unit>()
        respond = { started.complete(Unit); CompletableDeferred<String>().await() }
        val work = async(Dispatchers.IO) { runner().runOutcome(force = true) }
        started.await(); work.cancelAndJoin()
        respond = { good }
        assertEquals(DigestOutcome.Done, run())
        assertEquals(1, sent.map { it.first }.distinct().size)
    }

    @Test fun splitPartsInheritTaskAndResumeFromUnfinishedPart() = runBlocking {
        seed(40)
        respond = { size -> if (size == 40) "不是 JSON" else if (sent.size == 2) good else throw OfficialError.Network.toLlmException() }
        assertTrue(run() is DigestOutcome.Retryable)
        respond = { good }
        assertEquals(DigestOutcome.Done, run())
        val root = sent.first().first
        assertEquals(listOf(root to 40, "$root.0" to 20, "$root.1" to 20, "$root.1" to 20), sent)
        // 明细按轮合并：同一轮拆开的几份是一行，下一轮另起一行
        assertEquals(1, runs.take(3).map { it!!.id }.distinct().size)
        assertNotEquals(runs[0]!!.id, runs[3]!!.id)
    }

    @Test fun unusableReplyIsDroppedAfterLimitWithinOneTask() = runBlocking {
        seed(1)
        respond = { "不是 JSON" }
        repeat(2) { assertTrue(run() is DigestOutcome.Retryable) }
        assertEquals(DigestOutcome.Done, run())
        assertEquals(1, sent.map { it.first }.distinct().size)
        assertEquals(0, db.memory().undigestedCount())
        seed(1, from = 10)
        respond = { good }
        assertEquals(DigestOutcome.Done, run())
        assertNotEquals(sent.first().first, sent.last().first)
    }

    @Test fun busyTaskWaitsWithoutBlockingLaterBatchesOrAskingUser() = runBlocking {
        seed(2)
        respond = { size -> if (size == 2) throw OfficialError.Concurrency.toLlmException() else good }
        assertTrue(run() is DigestOutcome.Retryable)
        seed(3, from = 10)
        assertTrue(run() is DigestOutcome.Retryable)
        assertEquals("后来的一批已整理，只剩在等的那批", 2, db.memory().undigestedCount())
        respond = { good }
        assertEquals(DigestOutcome.Done, run())
        assertEquals(listOf(2, 2, 3, 2), sent.map { it.second })
        assertEquals(1, sent.filter { it.second == 2 }.map { it.first }.distinct().size)
    }

    /** 发给用户自己服务、结果不明的批次，换到官方服务后仍要用户同意才重发。 */
    @Test fun ownServiceRequestStaysProtectedAfterSwitchingToOfficial() = runBlocking {
        seed(2)
        val journal = DigestJournal(state, db.memory()) { 3_600_000 }
        journal.start("batch", "1,2", null, "t", official = false)
        journal.start("batch", "1,2", null, "t", official = true)
        assertTrue(run() is DigestOutcome.NeedsUser)
        assertTrue(sent.isEmpty())
        assertEquals(DigestOutcome.Done, runner().runOutcome(force = true, manual = true))
        assertEquals(listOf("t" to 2), sent)
    }
}
