package app.resound.voiceprint

import android.app.Application
import androidx.room.Room
import app.resound.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** 标注后只重配录音还在的段，且只重跑声纹、连续标注合并。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class VoiceprintRematchTest {
    private val context = RuntimeEnvironment.getApplication()
    private val db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java).setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).allowMainThreadQueries().build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val scheduled = Channel<Unit>(Channel.UNLIMITED)
    private val audio = mutableMapOf<String, ShortArray>()
    private val files = mutableListOf<File>()
    private val repository = LocalVoiceprintRepository(db, scope, { audio.getValue(it.path) },
        { SpeakerEmbedding { FloatArray(192).apply { this[0] = 1f } } }, { scheduled.trySend(Unit); Unit }, { 100_000_000L })

    @After fun close() = runBlocking {
        scope.coroutineContext[Job]!!.cancelAndJoin(); db.close(); files.forEach { it.delete() }
    }

    private suspend fun segment(start: Long): Pair<SegmentEntity, List<TranscriptLineEntity>> {
        val file = File.createTempFile("rematch-", ".ogg", context.cacheDir).also { files += it }
        audio[file.path] = ShortArray(5 * 16000) { 1000 }
        db.capture().segment(SegmentEntity(startAt = start, endAt = start + 5000, sourceId = "mic", path = file.path,
            sizeBytes = 1, status = "Done", completedAt = 1))
        val segment = db.transcribe().observeSegments().first().first { it.path == file.path }
        db.transcribe().insertLines(listOf(
            TranscriptLineEntity(segmentId = segment.id, startAt = start, endAt = start + 2500, text = "第一句", speakerTag = "0"),
            TranscriptLineEntity(segmentId = segment.id, startAt = start + 2500, endAt = start + 5000, text = "第二句", speakerTag = "0")))
        return segment to db.voiceprint().lines(segment.id)
    }

    @Test fun markMeOnlyRequeuesSegmentsWhoseAudioIsStillKept() = runBlocking {
        repeat(3) { repository.enrollPcm(ShortArray(160_000) { 1000 }).getOrThrow(); scheduled.receive() }
        val (kept, lines) = segment(1000)
        val (expired, _) = segment(20_000)
        assertFalse(repository.run())
        assertTrue(db.voiceprint().pending().isEmpty())
        File(expired.path).delete()

        repository.markMe(lines[0].id); withTimeout(5000) { scheduled.receive() }

        assertEquals(listOf(kept.id), db.voiceprint().pending().map { it.id })
    }

    /** 历史超过一页时，重新排队的仍是全部录音还在的段，不多不少。 */
    @Test fun requeueCoversEveryPageOfKeptAudio() = runBlocking {
        repeat(3) { repository.enrollPcm(ShortArray(160_000) { 1000 }).getOrThrow(); scheduled.receive() }
        val (_, lines) = segment(1000)
        assertFalse(repository.run())
        val folder = java.nio.file.Files.createTempDirectory("rematch-pages").toFile()
        try {
            db.writeTransaction { repeat(1_203) { i ->
                val file = File(folder, "$i.ogg").also { if (i % 3 != 0) it.writeText("x") }
                db.capture().segment(SegmentEntity(startAt = 50_000L + i, endAt = 50_001L + i, sourceId = "mic", path = file.path,
                    sizeBytes = 1, status = "Done", completedAt = 1, voiceprintProcessedAt = 1))
            } }
            val expected = db.transcribe().observeSegments().first().filter { File(it.path).isFile }.map { it.id }.sorted()
            assertEquals(803, expected.size)

            repository.markMe(lines[0].id); withTimeout(20_000) { scheduled.receive() }

            assertEquals(expected, db.voiceprint().pending().map { it.id }.sorted())
        } finally { folder.deleteRecursively() }
    }

    /** 排队期间有段被重新转写：这段不写入声纹结果，其余照常完成，并要求再跑一轮。 */
    @Test fun segmentLeavingTheQueueMidRoundIsSkippedWithoutBlockingOthers() = runBlocking {
        repeat(3) { repository.enrollPcm(ShortArray(160_000) { 1000 }).getOrThrow(); scheduled.receive() }
        val (first, _) = segment(1000)
        val (second, _) = segment(20_000)
        val (third, _) = segment(40_000)
        val retry = repository.run { done, _ ->
            if (done == 1) runBlocking { db.transcribe().update(db.transcribe().segment(second.id).copy(status = "Pending")) }
        }
        assertTrue(retry)
        assertNotNull(db.transcribe().segment(first.id).voiceprintProcessedAt)
        assertNull(db.transcribe().segment(second.id).voiceprintProcessedAt)
        assertNotNull(db.transcribe().segment(third.id).voiceprintProcessedAt)
    }

    @Test fun burstOfRequestsRunsVoiceprintOnceAndFallsBackOnlyWhenItKeepsFailing() = runBlocking {
        val runs = AtomicInteger()
        val fallbacks = AtomicInteger()
        val ok = VoiceprintRerun(scope, { runs.incrementAndGet(); false }, { fallbacks.incrementAndGet() }, dispatchers = app.resound.platform.AndroidDispatchers, settleMillis = 100)
        repeat(5) { ok.request() }
        delay(600)
        assertEquals(1, runs.get())
        assertEquals(0, fallbacks.get())

        val failing = AtomicInteger()
        val bad = VoiceprintRerun(scope, { failing.incrementAndGet(); true }, { fallbacks.incrementAndGet() }, dispatchers = app.resound.platform.AndroidDispatchers, settleMillis = 50)
        bad.request()
        delay(500)
        assertEquals(3, failing.get())
        assertEquals(1, fallbacks.get())
    }
}
