package app.resound.digest

import android.app.Application
import android.content.Context
import app.resound.data.*
import app.resound.digest.core.DigestOutcome
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class DigestRecovery276Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var path: File
    private lateinit var db: CaptureDatabase
    private val state get() = context.getSharedPreferences("digest-state", 0)
    private var now = 3_600_000L
    private var calls = 0
    private val reply = LlmReply("""{"events":[{"from":1,"to":1,"title":"合成事件"}],"items":[]}""", 10, 1)

    @Before fun open() {
        path = File(context.cacheDir, "recovery276.db")
        state.edit().clear().commit()
        db = CaptureDatabase.open(context, path.path)
    }
    @After fun close() { db.close(); context.deleteDatabase(path.path) }
    private fun restart() { db.close(); db = CaptureDatabase.open(context, path.path) }
    private suspend fun line(id: Long) {
        db.capture().segment(SegmentEntity(id, id * 1000, id * 1000 + 100, "mic", "/synthetic-$id", 0, "Done"))
        db.transcribe().insertLines(listOf(TranscriptLineEntity(id, id, id * 1000, id * 1000 + 100, "合成", null)))
    }
    private fun runner(key: String = "fixture", response: suspend () -> LlmReply = { reply }): DigestRunner {
        val client = LlmClient()
        return DigestRunner(context, db.memory(), client, AndroidDigestSettings(context, client), { "合成" },
            { key.isNotEmpty() }, now = { now }, readKey = { key },
            request = { _, _, _, _ -> calls++; response() })
    }

    @Test fun interruptedRequestProtectsOnlyItsSourceAndEachManualWorkCanRetryOnce() = runBlocking {
        line(1)
        try { runner { throw CancellationException() }.run(force = true); fail() } catch (_: CancellationException) {}
        restart()
        now += 86_400_001L
        assertEquals(DigestOutcome.NothingToDo, runner().runOutcome(force = true))
        line(2)
        assertEquals(DigestOutcome.Done, runner().runOutcome(force = true))
        assertEquals(listOf(1L), db.memory().undigestedLines().map { it.id })
        withContext(DigestRetryConsent("same-work")) {
            try { runner { throw CancellationException() }.run(force = true, manual = true); fail() } catch (_: CancellationException) {}
            restart()
            assertTrue(runner().runOutcome(force = true, manual = true) is DigestOutcome.NeedsUser)
        }
        assertEquals(3, calls)
        assertEquals(DigestOutcome.Done, runner().runOutcome(force = true, manual = true))
        assertEquals(4, calls)
        assertEquals(0, db.memory().undigestedCount())
    }

    @Test fun cancellationAtReplyBoundaryStillLeavesReplayableReply() = runBlocking {
        line(1)
        launch {
            runner { currentCoroutineContext().cancel(); reply }.run(force = true)
        }.join()
        restart()
        assertEquals("digest:builtin", db.memory().pendingDigests().single().strategy)
        assertEquals(DigestOutcome.Done, runner(key = "").runOutcome(force = true))
        assertEquals(1, calls)
        assertEquals(0, db.memory().undigestedCount())
        assertEquals("digest:builtin", db.redoData().events(0, now).single().strategy)
    }

    @Test fun failureClearingReplyRollsBackEventAndSourceTogether() = runBlocking {
        line(1)
        db.testSql.execSQL("CREATE TRIGGER fail_clear BEFORE DELETE ON digest_pending BEGIN SELECT RAISE(ABORT, 'fixture'); END")
        assertTrue(runner().run(force = true))
        restart()
        assertEquals(1, db.memory().undigestedCount())
        assertTrue(db.redoData().events(0, 3600000).isEmpty())
        db.testSql.execSQL("DROP TRIGGER fail_clear")
        assertEquals(DigestOutcome.Done, runner(key = "").runOutcome(force = true))
        assertEquals(1, db.redoData().events(0, 3600000).size)
        assertEquals(1, calls)
        assertTrue(db.memory().pendingDigests().isEmpty())
    }
}
