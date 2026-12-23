package app.resound.transcribe

import android.app.Application
import android.content.Context
import androidx.room.Room
import app.resound.data.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 环境音只做标记时与云端同时进行；标记先于原话入库，本机识别不与它重叠。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class MarkDuringCloud351Test {
    private val context get() = RuntimeEnvironment.getApplication() as Context
    private lateinit var db: CaptureDatabase
    private lateinit var file: File
    private val log = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val cloudStarted = CompletableDeferred<Unit>()
    private var marksOnly = true

    @Before fun setup() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java)
            .setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).allowMainThreadQueries().build()
        file = File.createTempFile("mark351", ".ogg", context.cacheDir).apply { writeBytes(byteArrayOf(1)) }
        db.capture().segment(SegmentEntity(startAt = 1000, endAt = 1500, sourceId = "mic", path = file.path, sizeBytes = 1)); Unit
    }
    @After fun close() { db.close(); file.delete() }

    private fun result() = AsrResult(listOf(AsrSentence(0, 500, "原话", null)), 500, null)
    private fun runner(source: TranscribeSource, localReady: Boolean = false, cloud: suspend () -> AsrResult) =
        TranscribeRunner(db.transcribe(), object : SourceAsrProvider {
            override suspend fun recognize(audio: AsrAudio, key: String, beforeAudio: suspend () -> Unit): AsrResult = error("应指定来源")
            override suspend fun recognize(source: TranscribeSource, audio: AsrAudio, key: String, beforeAudio: suspend () -> Unit): AsrResult {
                if (source == TranscribeSource.Local) { log += "local"; return result() }
                log += "cloud"; cloudStarted.complete(Unit)
                return cloud()
            }
        }, { "key" }, { _, _ -> }, defaultSource = { source }, localFallbackReady = { localReady },
            beforeTranscribe = { log += "before"; false }, marksOnly = { marksOnly },
            mark = {
                // 等到云端请求已发出仍能做完，证明没有排在转写前面
                withTimeout(3000) { cloudStarted.await() }
                delay(100)
                assertTrue("标记前原话已入库", db.transcribe().day(0, 9999).first().single().lines.isEmpty())
                log += "marked"
            })
    private suspend fun status() = db.transcribe().observeSegments().first().single().status

    @Test fun cloudDoesNotWaitAndLinesWaitForTheMark() = runBlocking {
        for (source in listOf(TranscribeSource.Doubao, TranscribeSource.OfficialCloud)) {
            log.clear(); close(); setup()
            assertFalse(runner(source) { result() }.run())
            assertEquals(source.name, listOf("cloud", "marked"), log)
            assertEquals("Done", status())
        }
    }

    @Test fun officialFallbackStartsLocalOnlyAfterTheMark() = runBlocking {
        runner(TranscribeSource.OfficialCloud) {
            currentCoroutineContext()[OfficialAsrInvocation]!!.onFallback()
            log += "local"; result()
        }.run()
        assertEquals(listOf("cloud", "marked", "local"), log)
        assertEquals("Done", status())
    }

    @Test fun failedCloudStillKeepsTheMarkBeforeLocalFallback() = runBlocking {
        runner(TranscribeSource.Doubao, localReady = true) { throw AsrException(AsrError.Server) }.run()
        assertEquals("cloud", log.first()); assertEquals(1, log.count { it == "marked" })
        if ("local" in log) assertTrue(log.indexOf("marked") < log.indexOf("local"))
    }

    @Test fun decidingSettingAndLocalSourceKeepTheOriginalOrder() = runBlocking {
        marksOnly = false
        runner(TranscribeSource.Doubao) { result() }.run()
        assertEquals(listOf("before", "cloud"), log)
        log.clear(); marksOnly = true; close(); setup()
        runner(TranscribeSource.Local) { error("不该走云端") }.run()
        assertEquals(listOf("before", "local"), log)
    }

    @Test fun cancellingTheRoundStopsBoth() = runBlocking {
        val job = launch(Dispatchers.Default) { runner(TranscribeSource.Doubao) { awaitCancellation() }.run() }
        withTimeout(3000) { cloudStarted.await() }
        withTimeout(3000) { job.cancelAndJoin() }
        assertTrue(status() != "Done")
    }
}
