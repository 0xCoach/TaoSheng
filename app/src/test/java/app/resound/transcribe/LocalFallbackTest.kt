package app.resound.transcribe

import app.resound.data.observeSegments
import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.data.CaptureDatabase
import app.resound.data.AsrAttemptEntity
import app.resound.data.SegmentEntity
import app.resound.diagnostics.FailureNotes
import app.resound.scheduling.PipelineOffer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** 豆包、自定义服务返回错误时，本机模型可用就当场改用本机转写。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class LocalFallbackTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: CaptureDatabase
    private val dao get() = db.transcribe()
    private lateinit var file: File
    private var cloud: () -> AsrResult = { error("未设置") }
    private var local: () -> AsrResult = { AsrResult(listOf(AsrSentence(0, 1500, "本机转出来的", null)), 3000, null) }
    private var clock = 10_000L
    private val calls = mutableListOf<TranscribeSource>()
    private val notices = mutableListOf<Pair<TranscribeSource, String>>()
    private val provider = object : SourceAsrProvider {
        override suspend fun recognize(audio: AsrAudio, key: String, beforeAudio: suspend () -> Unit) =
            recognize(TranscribeSource.Custom, audio, key, beforeAudio)
        override suspend fun recognize(source: TranscribeSource, audio: AsrAudio, key: String, beforeAudio: suspend () -> Unit): AsrResult {
            calls += source
            beforeAudio()
            return if (source == TranscribeSource.Local) local() else cloud()
        }
    }

    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java)
            .setDriver(AndroidSQLiteDriver()).allowMainThreadQueries().build()
        file = File.createTempFile("local-fallback", ".ogg", context.cacheDir)
    }
    @After fun close() { db.close(); file.delete() }

    private suspend fun insert(redo: Boolean = false, attempts: Int = 0): Long {
        db.capture().segment(SegmentEntity(startAt = 1000, endAt = 4000, sourceId = "mic", path = file.path,
            sizeBytes = 0, separateSpeakers = false, redoPending = redo, attempts = attempts))
        return dao.observeSegments().first().single().id
    }
    private fun runner(localReady: Boolean = true) = TranscribeRunner(dao, provider, { "custom-key" }, { _, _ -> },
        now = { clock }, defaultSource = { TranscribeSource.Custom }, localFallbackReady = { localReady },
        onLocalFallback = { source, reason -> notices += source to reason })

    @Test fun qwenErrorIsTranscribedLocally() = runBlocking {
        val id = insert()
        cloud = { throw AsrException(AsrError.Protocol, detail = "千问接口返回错误（CLIENT_ERROR）") }
        assertFalse(runner().run())
        assertEquals(listOf(TranscribeSource.Custom, TranscribeSource.Local), calls)
        assertEquals("Done", dao.segment(id).status)
        assertNull(dao.segment(id).error)
        assertEquals("本机转出来的", dao.linesForRedo(id).single().text)
        assertEquals(listOf("Failed", "Done"), dao.recentAttempts().reversed().map { it.result })
        assertEquals(listOf(3000L, 0L), dao.recentAttempts().reversed().map { it.sentMillis })
        assertEquals(listOf(TranscribeSource.Custom to "千问接口返回错误（CLIENT_ERROR）"), notices)
    }

    @Test fun authFailureAlsoFallsBack() = runBlocking {
        val id = insert()
        cloud = { throw AsrException(AsrError.Auth, detail = "鉴权失败，请检查密钥") }
        assertFalse(runner().run())
        assertEquals("Done", dao.segment(id).status)
    }

    @Test fun withoutLocalModelKeepsCloudFailure() = runBlocking {
        val id = insert()
        cloud = { throw AsrException(AsrError.Protocol, detail = "千问接口返回错误（CLIENT_ERROR）") }
        val runner = runner(localReady = false)
        assertFalse(runner.run())
        assertFalse(runner.run(retryLocalFailures = true))
        assertEquals(listOf(TranscribeSource.Custom), calls)
        assertEquals("Failed", dao.segment(id).status)
        assertEquals("千问接口返回错误（CLIENT_ERROR）", dao.segment(id).error)
        assertTrue(notices.isEmpty())
        assertTrue(dao.retrySegment(id) > 0)
        assertFalse(runner.run())
        assertEquals(listOf(TranscribeSource.Custom, TranscribeSource.Custom), calls)
    }

    @Test fun localFailureKeepsCloudErrorAndRetryRule() = runBlocking {
        val id = insert()
        cloud = { throw AsrException(AsrError.Protocol, detail = "千问接口返回错误（CLIENT_ERROR）") }
        local = { throw AsrException(AsrError.LocalEngine) }
        runner().run()
        assertEquals("Failed", dao.segment(id).status)
        assertEquals("千问接口返回错误（CLIENT_ERROR）", dao.segment(id).error)
        assertEquals(3000L, dao.recentAttempts().single().sentMillis)
        assertTrue(notices.isEmpty())
    }

    @Test fun removedModelRestoresCloudBackoffAndAllowsRetryWhenDue() = runBlocking {
        val id = insert(attempts = 1)
        cloud = { throw AsrException(AsrError.Timeout) }
        withContext(DeferLocalAsr(enqueue = {})) { runner().run() }
        assertEquals(1, dao.segment(id).attempts)

        val withoutModel = runner(localReady = false)
        assertTrue(withoutModel.run())
        val failed = dao.segment(id)
        assertEquals("Failed", failed.status)
        assertEquals(AsrError.Timeout.human, failed.error)
        assertEquals(2, failed.attempts)
        assertEquals(clock + 120_000L, failed.nextRetryAt)
        assertEquals(listOf(TranscribeSource.Custom), calls)
        assertEquals(3000L, failed.sentMillis)

        clock = failed.nextRetryAt!!
        cloud = { AsrResult(listOf(AsrSentence(0, 1000, "已恢复", null)), 3000, null) }
        assertFalse(withoutModel.run())
        assertEquals(listOf(TranscribeSource.Custom, TranscribeSource.Custom), calls)
        assertEquals("Done", dao.segment(id).status)
        assertEquals(3, dao.segment(id).attempts)
        assertEquals(6000L, dao.segment(id).sentMillis)
        assertTrue(notices.isEmpty())
    }

    @Test fun deferredLocalFailureKeepsOriginalCloudErrorAndCountsOnce() = runBlocking {
        val id = insert()
        cloud = { throw AsrException(AsrError.Protocol, logId = "trace1", detail = "响应缺少文字") }
        local = { throw AsrException(AsrError.LocalEngine) }
        withContext(DeferLocalAsr(enqueue = {})) { runner().run() }
        assertFalse(runner().run())
        val failed = dao.segment(id)
        assertEquals(listOf(TranscribeSource.Custom, TranscribeSource.Local), calls)
        assertEquals("Failed", failed.status)
        assertEquals("响应缺少文字", failed.error)
        assertEquals("trace1", failed.logId)
        assertEquals(1, failed.attempts)
        assertNull(failed.nextRetryAt)
        assertEquals(3000L, failed.sentMillis)
        assertEquals(AsrError.Protocol.name, dao.recentAttempts().single().errorType)
        assertTrue(notices.isEmpty())
    }

    @Test fun legacyWaitingMarkerRecoversTimeoutBeyondRecentHistory() = runBlocking {
        val id = insert(attempts = 1)
        dao.update(dao.segment(id).copy(error = "等待攒批后在本机转写", sentMillis = 3000))
        val attempt = AsrAttemptEntity(segmentId = id, at = clock, result = "Failed",
            errorType = AsrError.Timeout.name, elapsedMillis = 100, sentMillis = 3000, logId = null)
        dao.attempt(attempt)
        repeat(20) { dao.attempt(attempt.copy(segmentId = null, errorType = AsrError.Protocol.name)) }
        local = { throw AsrException(AsrError.LocalEngine) }
        assertTrue(runner().run())
        val failed = dao.segment(id)
        assertEquals(listOf(TranscribeSource.Local), calls)
        assertEquals(AsrError.Timeout.human, failed.error)
        assertEquals(2, failed.attempts)
        assertEquals(clock + 120_000L, failed.nextRetryAt)
        assertEquals(3000L, failed.sentMillis)
    }

    @Test fun deferredFallbackNeedsNeitherCloudReadinessNorNetworkAndPreservesNotice() = runBlocking {
        val id = insert()
        cloud = { throw AsrException(AsrError.Auth, detail = "鉴权失败，请检查密钥") }
        withContext(DeferLocalAsr(enqueue = {})) {
            runner().run()
            runner().run()
        }
        assertEquals(listOf(TranscribeSource.Custom), calls)
        assertTrue(notices.isEmpty())
        val offline = TranscribeRunner(dao, provider, { error("无需凭据") }, { _, _ -> },
            ready = { false }, networkAllowed = { false }, defaultSource = { TranscribeSource.Doubao },
            localFallbackReady = { true }, onLocalFallback = { source, reason -> notices += source to reason })
        assertFalse(offline.run())
        assertEquals(listOf(TranscribeSource.Custom, TranscribeSource.Local), calls)
        assertEquals(1, dao.segment(id).attempts)
        assertEquals(listOf(3000L, 0L), dao.recentAttempts().reversed().map { it.sentMillis })
        assertEquals(listOf(TranscribeSource.Custom to "鉴权失败，请检查密钥"), notices)
    }

    /** 卡 345：云端请求途中点了“全部停止”，随后云端失败，不能再排进本机兜底 */
    @Test fun stoppedSegmentIsNotRequeuedForDeferredLocalFallback() = runBlocking {
        val id = insert()
        cloud = {
            runBlocking { dao.update(dao.segment(id).copy(status = "Quiet", error = app.resound.data.IMPORT_STOPPED)) }
            throw AsrException(AsrError.Protocol)
        }
        withContext(DeferLocalAsr(enqueue = {})) { runner().run() }
        runner().run()
        assertEquals("Quiet", dao.segment(id).status)
        assertEquals(app.resound.data.IMPORT_STOPPED, dao.segment(id).error)
        assertEquals(listOf(TranscribeSource.Custom), calls)
    }

    @Test fun enqueueFailureRetriesRoundWithoutOverwritingWaitingMarker() = runBlocking {
        val id = insert()
        cloud = { throw AsrException(AsrError.Protocol) }
        val retry = withDeferredBatch(DeferLocalAsr(enqueue = {
            assertEquals("Pending", dao.segment(id).status)
            throw IllegalStateException()
        })) {
            assertFalse(runner().run())
            PipelineOffer.Skipped
        }
        assertTrue(retry)
        assertTrue(FailureNotes.dump().contains("transcribe/延后本机转写入队 IllegalStateException"))
        assertEquals(0, dao.segment(id).attempts)
        runner().run()
        assertEquals(listOf(TranscribeSource.Custom, TranscribeSource.Local), calls)
    }

    @Test fun networkLossWaitsInsteadOfFallingBack() = runBlocking {
        val id = insert()
        cloud = { throw AsrException(AsrError.Network) }
        assertTrue(runner().run())
        assertEquals(listOf(TranscribeSource.Custom), calls)
        assertEquals("Failed", dao.segment(id).status)
    }

    @Test fun scheduledRunsRespectBackoffAndCapAfterUpload() = runBlocking {
        val id = insert()
        cloud = { throw AsrException(AsrError.Network) }
        val runner = runner()
        repeat(5) { index ->
            runner.run(retryLocalFailures = true)
            val row = dao.segment(id)
            assertEquals(index + 1, row.attempts)
            if (index < 4) {
                val retryAt = row.nextRetryAt!!
                runner.run(retryLocalFailures = true)
                assertEquals(index + 1, calls.size)
                clock = retryAt
            } else assertNull(row.nextRetryAt)
        }
        dao.expediteRetries(clock)
        assertFalse(runner.run(retryLocalFailures = true))
        assertEquals(List(5) { TranscribeSource.Custom }, calls)
        assertEquals(15_000L, dao.segment(id).sentMillis)
    }

    @Test fun restartDoesNotReopenLastCloudAttempt() = runBlocking {
        val id = insert(attempts = 4)
        assertEquals(1, dao.claim(id))
        val runner = runner()
        runner.recoverOnStartup()
        assertFalse(runner.run(retryLocalFailures = true))
        assertEquals(5, dao.segment(id).attempts)
        assertNull(dao.segment(id).nextRetryAt)
        assertTrue(calls.isEmpty())
    }

    @Test fun serverOutageFallsBackFromSecondAttempt() = runBlocking {
        cloud = { throw AsrException(AsrError.Server) }
        val id = insert()
        assertTrue(runner().run())
        assertEquals(listOf(TranscribeSource.Custom), calls)
        dao.update(dao.segment(id).copy(nextRetryAt = 0))
        runner().run()
        assertEquals(listOf(TranscribeSource.Custom, TranscribeSource.Custom, TranscribeSource.Local), calls)
        assertEquals("Done", dao.segment(id).status)
        assertEquals("服务暂时不可用", notices.single().second)
    }

    @Test fun manualRedoNeverSwitchesSource() = runBlocking {
        val id = insert(redo = true)
        cloud = { throw AsrException(AsrError.Protocol, detail = "千问接口返回错误（CLIENT_ERROR）") }
        runner().run()
        assertEquals(listOf(TranscribeSource.Custom), calls)
        assertNotEquals("Done", dao.segment(id).status)
    }

    @Test fun noticeCountsRepeatsAndExpires() {
        LocalFallbackNotice.record(TranscribeSource.Custom, "千问接口返回错误（CLIENT_ERROR）", at = 1_000)
        LocalFallbackNotice.record(TranscribeSource.Custom, "千问接口返回错误（CLIENT_ERROR）", at = 2_000)
        val notice = LocalFallbackNotice.last.value
        assertEquals("自定义：千问接口返回错误（CLIENT_ERROR）。2 段已改用本机转写", LocalFallbackNotice.text(notice, 3_000))
        assertNull(LocalFallbackNotice.text(notice, 2_000 + 86_400_001L))
    }

    /** 议题 #130：出门后够不着家里的服务，积压的录音不能因为连不上就耗尽次数。 */
    @Test fun unreachableServiceKeepsAttemptsAndBacksOff() = runBlocking {
        val id = insert()
        cloud = { throw AsrException(AsrError.Network, unsent = true) }
        val runner = runner(localReady = false)
        val waits = (1..8).map {
            runner.run()
            val retryAt = dao.segment(id).nextRetryAt!!
            (retryAt - clock).also { clock = retryAt }
        }
        assertEquals(listOf(1L, 1L, 2L, 4L, 8L, 16L, 16L, 16L), waits.map { it / 60_000 })
        assertEquals(0, dao.segment(id).attempts)
        cloud = { AsrResult(listOf(AsrSentence(0, 1500, "回家补上了", null)), 3000, null) }
        runner.run()
        assertEquals("Done", dao.segment(id).status)
    }

    @Test fun connectTimeoutStopsTheRoundWithoutSpendingAttempts() = runBlocking {
        val other = File.createTempFile("local-fallback", ".ogg", context.cacheDir)
        val ids = listOf(1000L to file, 5000L to other).map { (start, audio) ->
            db.capture().segment(SegmentEntity(startAt = start, endAt = start + 3000, sourceId = "mic", path = audio.path,
                sizeBytes = 0, separateSpeakers = false))
            dao.observeSegments().first().single { it.startAt == start }.id
        }
        cloud = { throw AsrException(AsrError.Timeout, unsent = true) }
        assertTrue(runner(localReady = false).run())
        assertEquals(listOf(TranscribeSource.Custom), calls)
        assertEquals(listOf(0 to "Failed", 0 to "Pending"), ids.map { dao.segment(it).attempts to dao.segment(it).status })
        other.delete()
        Unit
    }

    @Test fun confirmedConnectTimeoutSharesLocalRecoveryAndThenReturnsToCloud() = runBlocking {
        val first = insert()
        val second = File.createTempFile("recovery", ".ogg", context.cacheDir)
        val third = File.createTempFile("recovery", ".ogg", context.cacheDir)
        try {
            suspend fun add(start: Long, audio: File) {
                db.capture().segment(SegmentEntity(startAt = start, endAt = start + 3000,
                    sourceId = "mic", path = audio.path, sizeBytes = 0, separateSpeakers = false))
            }
            add(5000, second)
            cloud = { throw AsrException(AsrError.Timeout, unsent = true) }
            val runner = runner()
            assertFalse(runner.run())
            assertEquals(listOf(TranscribeSource.Custom, TranscribeSource.Local, TranscribeSource.Local), calls)
            assertEquals("Done", dao.segment(first).status)
            add(9000, third)
            runner.resetServiceRecovery()
            cloud = local
            assertFalse(runner.run())
            assertEquals(4, calls.size)
            assertEquals(TranscribeSource.Custom, calls.last())
        } finally { second.delete(); third.delete() }
        Unit
    }

    @Test fun waitingDoesNotExpireOrUseLocalEvenAfterAWeek() = runBlocking {
        val id = insert()
        val runner = TranscribeRunner(dao, provider, { "key" }, { _, _ -> }, now = { clock },
            defaultSource = { TranscribeSource.Custom }, localFallbackReady = { true }, allowsLocal = { false })
        cloud = { throw AsrException(AsrError.Timeout, unsent = true) }
        runner.run()
        assertEquals(0, dao.segment(id).attempts)
        clock += 7 * 86_400_000L
        dao.refreshFailures(clock)
        assertEquals("Failed", dao.segment(id).status)
        runner.run()
        assertEquals(1, dao.wakeWaitingAsr(clock))
        runner.resetServiceRecovery()
        cloud = local
        runner.run()
        assertEquals(List(3) { TranscribeSource.Custom }, calls)
        assertEquals("Done", dao.segment(id).status)
    }

    @Test fun offlinePolicyControlsLocalWithoutCloudUpload() = runBlocking {
        val id = insert()
        var enabled = false
        val runner = TranscribeRunner(dao, provider, { "key" }, { _, _ -> }, now = { clock },
            defaultSource = { TranscribeSource.Doubao }, networkAllowed = { false },
            localFallbackReady = { true }, allowsLocal = { enabled })
        assertTrue(runner.run())
        assertTrue(calls.isEmpty())
        enabled = true
        runner.run()
        assertEquals(listOf(TranscribeSource.Local), calls)
        assertEquals(0L, dao.segment(id).sentMillis)
        assertEquals("Done", dao.segment(id).status)
    }
}
