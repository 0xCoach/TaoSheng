package app.resound.push

import android.app.Application
import app.resound.data.*
import app.resound.marks.*
import app.resound.platform.HistoricalZones
import app.resound.platform.ZoneHistory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.time.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class TranscriptMarkTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val date = LocalDate.of(2026, 12, 21)
    private val utc = ZoneOffset.UTC
    private val at = date.atStartOfDay(utc).toInstant().toEpochMilli()
    private val sub = PushSubscription(summaries = false, lines = LinesMode.All, legacyTiming = false, fullCheckAt = null)
    private lateinit var db: CaptureDatabase
    private val repo get() = MarkRepository(db, { at }, { MarkRange() }) { _, _ -> error("unexpected topic") }

    @Before fun open() {
        context.deleteDatabase("transcript-mark.db")
        db = CaptureDatabase.open(context, "transcript-mark.db")
    }
    @After fun close() { db.close(); context.deleteDatabase("transcript-mark.db") }

    private suspend fun line(id: Long, start: Long, speaker: String) {
        db.capture().segment(SegmentEntity(id, start, start + 1000, "mic", "/synthetic/$id.ogg", 4, "Done"))
        db.transcribe().insertLines(listOf(TranscriptLineEntity(id, id, start, start + 1000, "原话$id", null, speaker)))
    }

    @Test fun markBeforeTranscriptionBindsOnceAndUndoInvalidatesPreviousDay() = runBlocking {
        val journal = PublicationChanges(db)
        val mark = repo.recording()
        assertNull(repo.lineMarks(at, at + 1).first().single().lineId)
        line(1, at - 12_000, "我")
        assertNull(repo.lineMarks(at, at + 1).first().single().lineId)
        line(2, at - 2_000, "同事")
        assertEquals(2L, repo.lineMarks(at, at + 1).first().single().lineId)
        val day = date.minusDays(1)
        val before = journal.seal(null, utc)
        val data = db.push().snapshot(at - 86400000, true, archived = day, end = at)
        assertEquals(listOf(mark.id), data.lineMarks.map { it.id })
        repo.undo(mark.id)
        assertTrue(day in journal.seal(before.token, utc).days.orEmpty())
        assertTrue(db.push().snapshot(Long.MIN_VALUE, true).lineMarks.isEmpty())
    }

    @Test fun sameTimeDifferentSourcesAndFiltersDoNotTransferMarks() = runBlocking {
        line(1, at, "同事")
        line(2, at, "我")
        val first = repo.atAudio(at, 1, 1)
        val second = repo.atAudio(at + 250, 2)
        val topic = db.marks().insert(MarkRules.create(at + 100, MarkRange(), "私密备注", "Topic", at))
        val raw = db.push().snapshot(Long.MIN_VALUE, true)
        assertEquals(1L, raw.lineMarks.single { it.id == first.id }.lineId)
        assertEquals(2L, raw.lineMarks.single { it.id == second.id }.lineId)
        assertTrue(raw.forChannel(PushKind.Email).lineMarks.isEmpty())
        assertTrue(raw.select(sub.copy(lines = LinesMode.Off), null, date, utc).lineMarks.isEmpty())
        val me = sub.copy(lines = LinesMode.MeOnly)
        val doc = MemoryFolder(date, utc, ZoneHistory(emptyList(), "UTC"))
            .sections(date, raw.select(me, null, date, utc), me, emptyList()).transcript!!
        assertTrue(doc.contains("📍标记 M${second.id} 2026-12-21T00:00:00.25Z"))
        assertTrue(doc.contains("📍标记 M$topic "))
        assertFalse(doc.contains("M${first.id} "))
        assertFalse(doc.contains("私密备注"))
        assertFalse(doc.contains("原话1"))
    }

    @Test fun transcriptOnlyWebDavWritesAndRemovesMarkWithoutReview() = runBlocking {
        val prior = HistoricalZones.history
        try {
            HistoricalZones.history = { ZoneHistory(emptyList(), "UTC") }
            line(1, at, "我")
            val channel = PushChannel(91, PushKind.MarkdownFolder, "测试", true, emptySet(), PushFormat.Markdown, "", subscription = sub)
            val values = mapOf("url" to "https://test.example/dav/", "folder" to "test", "account" to "sample", "password" to "sample")
            val temporary = mutableMapOf<String, String>()
            val uploads = mutableListOf<Pair<String, String>>()
            val client = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                if (request.method == "PUT") {
                    val buf = okio.Buffer()
                    request.body!!.writeTo(buf)
                    temporary[request.url.encodedPath] = buf.readUtf8()
                } else if (request.method == "MOVE") {
                    uploads.add(request.header("Destination")!! to temporary.remove(request.url.encodedPath)!!)
                }
                okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                    .body(okhttp3.ResponseBody.create(null, "")).build()
            }.build()
            val dir = java.io.File(context.cacheDir, "marks-push").apply { mkdirs() }
            val runtime = SubscriptionRuntime(context.getSharedPreferences("marks-run", 0), dir, { channel }, { channel to values },
                PushTransport(client), { _, _, _ -> }, { _, _, _ -> }, { at + 3600000 }, { utc })
            runtime.attachPublicationSources(db) { at }
            fun lastTranscript() = uploads.last { it.first.endsWith("_transcript.md") }.second
            runtime.run(91, manual = true).getOrThrow()
            assertFalse(lastTranscript().contains("📍标记"))
            val mark = repo.recording()
            runtime.run(91, manual = true).getOrThrow()
            assertTrue(lastTranscript().contains("📍标记 M${mark.id} "))
            repo.undo(mark.id)
            runtime.run(91, manual = true).getOrThrow()
            assertFalse(lastTranscript().contains("📍标记"))
            assertFalse(uploads.any { "/daily/" in it.first })
        } finally { HistoricalZones.history = prior }
    }
}
