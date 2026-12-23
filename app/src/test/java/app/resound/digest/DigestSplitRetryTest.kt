package app.resound.digest

import android.app.Application
import android.content.Context
import androidx.room.Room
import app.resound.data.*
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class DigestSplitRetryTest {
    private lateinit var context: Context
    private lateinit var db: CaptureDatabase
    private val lines = (1L..40L).map { i -> TranscriptLineEntity(i, 1, i * 1000, i * 1000 + 500, "合成原话$i", null) }

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        listOf("digest-state", "digest", "llm-batch-budget").forEach { context.getSharedPreferences(it, 0).edit().clear().commit() }
        db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java).setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).allowMainThreadQueries().build()
        runBlocking {
            db.capture().segment(SegmentEntity(1, 1000, 41_000, "mic", "/synthetic", 0, "Done"))
            db.transcribe().insertLines(lines)
        }
    }

    @After fun finish() { db.close() }

    private fun runner(request: suspend (LlmPreset, String, String, String) -> LlmReply): DigestRunner {
        val client = LlmClient()
        return DigestRunner(context, db.memory(), client, AndroidDigestSettings(context, client),
            { "合成模板" }, { true }, now = { 3_600_000 }, readKey = { "synthetic" }, request = request)
    }

    private fun reply(title: String) = LlmReply("""{"events":[{"from":1,"to":20,"title":"$title"}],"items":[]}""", 1, 1)

    @Test fun malformedReplyIsDroppedAndRequestedAgainWithoutBlockingAnotherBatch() = runBlocking {
        // 同一份坏回复用同一个解析器再解析也不会成功：丢掉它，拆小重新请求，不让这段原话一直卡住。
        var calls = 0
        val digest = runner { _, _, _, _ ->
            calls++
            if (calls == 1) LlmReply("""{"events":[""", 1, 1) else reply("后续")
        }
        digest.run()
        db.transcribe().insertLines(listOf(lines.last().copy(id = 41, startAt = 2_000_000, endAt = 2_001_000)))
        digest.run()
        assertTrue(calls >= 3)
        assertEquals(0, db.memory().undigestedCount())
        assertTrue(db.memory().pendingDigests().isEmpty())
    }

    // 卡 358：回复不是整理结果时直接说出原因；原文只留在本机状态里，问题反馈不带
    @Test fun plainTextReplyIsExplainedButLeftOutOfTheProblemReport() = runBlocking {
        val said = "您的账户余额不足"
        assertTrue(runner { _, _, _, _ -> LlmReply(said, 1, 1) }.run())
        val state = context.getSharedPreferences("digest-state", 0)
        assertEquals("模型没返回整理结果\n看起来是余额或额度不足。服务返回：“$said”", state.getString("lastError", null))
        assertFalse(app.resound.diagnostics.LlmProblemDiagnostics(context, db.memory()).dump().contains(said))
    }

    @Test fun failedParentIsNotResentAndLeafKeepsThreeAttempts() = runBlocking {
        val prefs = context.getSharedPreferences("digest-state", 0)
        val calls = mutableListOf<List<Long>>()
        val runner = runner { _, _, _, _ ->
            val ids = prefs.getString("inflight-lines", "")!!.split(',').map(String::toLong)
            calls += ids
            if (ids.first() == 1L) throw LlmException(LlmError.Format)
            reply("后一半成功")
        }
        repeat(2) { attempt ->
            assertTrue(runner.run())
            assertEquals(attempt + 1, prefs.getInt("fail-1", 0))
            assertEquals(40, db.memory().undigestedLines().size)
            assertTrue(db.redoData().events(0, 50_000).isEmpty())
        }
        assertFalse(runner.run())
        assertEquals(listOf(40, 20, 20, 20, 20), calls.map { it.size })
        assertEquals(lines.drop(20).map { it.id }, calls.last())
        assertFalse(prefs.contains("fail-1"))
        assertFalse(prefs.contains("inflight"))
        assertTrue(db.memory().pendingDigests().isEmpty())
        assertTrue(db.memory().undigestedLines().isEmpty())
        val event = db.redoData().events(0, 50_000).single()
        assertEquals("后一半成功", event.title)
        val saved = db.memory().refreshLines(lines.map { it.id })
        assertTrue(saved.take(20).all { it.eventId == null })
        assertTrue(saved.drop(20).all { it.eventId == event.id })
    }
    @Test fun deletionDuringRequestCompletesAtOnceAndOldReplyCannotRestoreIt() = runBlocking {
        val sent = kotlinx.coroutines.CompletableDeferred<Unit>(); val answer = kotlinx.coroutines.CompletableDeferred<Unit>()
        var calls = 0
        val digest = runner { _, _, _, _ -> calls++; sent.complete(Unit); answer.await(); reply("旧结果") }
        val work = async(kotlinx.coroutines.Dispatchers.IO) { digest.runOutcome() }
        kotlinx.coroutines.withTimeout(5000) {
            sent.await()
            app.resound.privacy.RoomPrivacyActions(db).forgetSegment(1) // 模型还没回复，删除已经完成。
        }
        answer.complete(Unit)
        assertEquals(app.resound.digest.core.DigestOutcome.Done, work.await())
        assertEquals(1, calls)
        assertTrue(db.redoData().events(0, 50_000).isEmpty()); assertTrue(db.memory().pendingDigests().isEmpty())
        assertFalse(context.getSharedPreferences("digest-state", 0).contains("inflight"))
    }

    @Test fun laterHalfDeletedWhileFirstHalfWaitsIsNotSent() = runBlocking {
        val calls = mutableListOf<List<Long>>()
        val digest = runner { _, _, _, _ ->
            val ids = context.getSharedPreferences("digest-state", 0).getString("inflight-lines", "")!!.split(',').map(String::toLong)
            calls += ids
            if (ids.size == 40) throw LlmException(LlmError.Truncated)
            db.privacy().deleteLine(30)
            reply("前一半")
        }
        digest.run()
        assertEquals(listOf(40, 20), calls.map { it.size })
        assertEquals("前一半", db.redoData().events(0, 50_000).single().title)
        assertEquals(19, db.memory().undigestedCount()) // 没删的句子留给下一轮。
    }
    @Test fun adaptiveFailuresSplitWithoutFormatPenaltyAndPublishReceivedCounts() = runBlocking {
        val prefs = context.getSharedPreferences("digest-state", 0)
        val calls = mutableListOf<Int>()
        var observed = DigestProgress()
        lateinit var digest: DigestRunner
        digest = runner { _, _, _, _ ->
            val ids = prefs.getString("inflight-lines", "")!!.split(',')
            calls += ids.size
            kotlin.coroutines.coroutineContext[app.resound.net.LlmReceiveProgress]?.update(3200, 1800)
            observed = digest.progress.value
            if (ids.size > 10) throw LlmException(LlmError.Truncated)
            reply("成功${ids.first()}")
        }
        assertFalse(digest.run())
        assertEquals(listOf(40, 20, 10, 10, 20, 10, 10), calls)
        assertEquals(3200, observed.reasoningChars); assertEquals(1800, observed.contentChars)
        assertEquals(0, prefs.getInt("fail-1", 0)); assertEquals(0, prefs.getInt("fail-21", 0))
        assertTrue(db.memory().undigestedLines().isEmpty())
    }

    @Test fun timeoutLeavesOriginalBatchForExplicitRetry() = runBlocking {
        var calls = 0
        val digest = runner { _, _, _, _ ->
            calls++
            throw LlmException(LlmError.TooSlow)
        }
        repeat(3) { assertTrue(digest.runOutcome() is app.resound.digest.core.DigestOutcome.NeedsUser) }
        assertEquals(1, calls)
        assertEquals(lines.size, db.memory().undigestedCount())
    }
}
