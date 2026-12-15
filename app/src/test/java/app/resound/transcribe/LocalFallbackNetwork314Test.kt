package app.resound.transcribe

import android.app.Application
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.data.CaptureDatabase
import app.resound.data.SegmentEntity
import app.resound.scheduling.PipelineGate
import app.resound.scheduling.PipelineOffer
import app.resound.scheduling.PipelineRequest
import app.resound.scheduling.PipelineResult
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class LocalFallbackNetwork314Test {
    @get:Rule val audioFiles = TemporaryFolder()
    private lateinit var db: CaptureDatabase

    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), CaptureDatabase::class.java)
            .setDriver(AndroidSQLiteDriver()).allowMainThreadQueries().build()
    }

    @After fun close() { db.close() }

    @Test fun waitingSegmentFirstCompletesWhileNetworkStillFails() =
        runBlocking { replay(networkFirst = false, recovers = false) }

    @Test fun waitingSegmentSecondCompletesWhenNetworkRecovers() =
        runBlocking { replay(networkFirst = true, recovers = true) }

    @Test fun waitingSegmentSecondCompletesOnFirstBatchDespiteNetworkFailure() =
        runBlocking { replay(networkFirst = true, recovers = false, extraPending = true) }

    private suspend fun replay(networkFirst: Boolean, recovers: Boolean, extraPending: Boolean = false) {
        val dao = db.transcribe()
        val gate = PipelineGate()
        val a = if (networkFirst) 1L else 2L
        val b = if (networkFirst) 2L else 1L
        val minute = 60_000L
        val started = minute
        var clock = started
        val calls = mutableListOf<Pair<Long, TranscribeSource>>()
        suspend fun insert(id: Long) {
            val file = audioFiles.newFile("$id.ogg")
            db.capture().segment(SegmentEntity(id = id, startAt = id * 3000, endAt = (id + 1) * 3000,
                sourceId = "mic", path = file.path, sizeBytes = 0, separateSpeakers = false))
        }
        val provider = object : SourceAsrProvider {
            override suspend fun recognize(audio: AsrAudio, key: String, beforeAudio: suspend () -> Unit): AsrResult =
                error("必须按来源调用转写")

            override suspend fun recognize(source: TranscribeSource, audio: AsrAudio, key: String,
                                           beforeAudio: suspend () -> Unit): AsrResult {
                val id = audio.file.nameWithoutExtension.toLong()
                calls += id to source
                if (source == TranscribeSource.Doubao && id == a && (!recovers || clock == started))
                    throw AsrException(AsrError.Network)
                beforeAudio()
                if (source == TranscribeSource.Doubao && id == b) throw AsrException(AsrError.Protocol)
                return AsrResult(listOf(AsrSentence(0, 3000, "已转写", null)), 3000, null)
            }
        }
        val runner = TranscribeRunner(dao, provider, { "test-key" }, { _, _ -> },
            now = { clock }, defaultSource = { TranscribeSource.Doubao }, localFallbackReady = { true })
        suspend fun round(batched: Boolean): Boolean {
            val offer = gate.offer(PipelineRequest(mode = TranscribeWork.MODE_REALTIME, batched = batched),
                { error("实时轮直接执行") }) { PipelineResult(transcribeRetry = runner.run()) }
            assertTrue(offer is PipelineOffer.Completed)
            return offer.retry
        }

        insert(a)
        insert(b)
        var batchRequests = 0
        assertTrue(withContext(DeferLocalAsr(enqueue = { batchRequests++ })) { round(batched = false) })
        assertEquals(1, batchRequests)
        assertEquals(2, calls.size)
        assertEquals(setOf(a to TranscribeSource.Doubao, b to TranscribeSource.Doubao), calls.toSet())
        assertEquals("Failed", dao.segment(a).status)
        assertEquals(0L, dao.segment(a).sentMillis)
        val waiting = dao.segment(b)
        assertEquals("Pending", waiting.status)
        assertEquals(3000L, waiting.sentMillis)
        if (extraPending) insert(3)

        calls.clear()
        clock = started + 10 * minute
        assertEquals(!recovers, round(batched = true))
        assertEquals("Done", dao.segment(b).status)
        assertEquals(waiting.sentMillis, dao.segment(b).sentMillis)
        val cloudCall = a to TranscribeSource.Doubao
        val localCall = b to TranscribeSource.Local
        assertEquals(if (networkFirst) listOf(cloudCall, localCall) else listOf(localCall, cloudCall), calls)
        if (extraPending) assertEquals("Pending", dao.segment(3).status)

        if (!recovers) {
            repeat(2) {
                clock += minute
                assertTrue(round(batched = true))
            }
            assertEquals(1, calls.count { it.second == TranscribeSource.Local })
            assertEquals(3, calls.count { it == cloudCall })
            assertEquals(waiting.sentMillis, dao.segment(b).sentMillis)
        }
    }
}
