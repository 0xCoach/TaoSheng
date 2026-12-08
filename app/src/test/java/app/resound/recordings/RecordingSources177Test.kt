package app.resound.recordings

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.data.*
import app.resound.diagnostics.DatabaseQueryStats
import app.resound.diagnostics.QueryStatsDriver
import app.resound.envsound.EnvSoundRow
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RecordingSources177Test {
    @Test fun recordingMetadataMatchesPerRecordingSemanticsWithBoundedQueries() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val stats = DatabaseQueryStats { 0 }
        val db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java)
            .setDriver(QueryStatsDriver(AndroidSQLiteDriver(), stats)).build()
        val root = File(context.cacheDir, "recordings291")
        val at = 1_735_689_600_000L
        try {
            val segments = (1L..805L).map { id ->
                SegmentEntity(id, at + id * 3000, at + id * 3000 + 2000, "mic", File(root, "$id.ogg").path, 5,
                    if (id == 6L) "SkippedEnv" else "Done")
            }
            val dao = db.transcribe()
            db.writeTransaction {
                segments.forEach { db.capture().segment(it) }
                fun event(id: Long, start: Long, end: Long, scene: String) =
                    MemoryEventEntity(id, start, end, scene, "合成标题$id", "", "[]", "[]", null, null, null, false, false, at, "test")
                db.memory().insertEvent(event(1, at - 864_000_000, at - 864_000_000 + 5000, "媒体"))
                db.memory().insertEvent(event(2, at + 3000, at + 8000, "会议"))
                db.memory().insertEvent(event(3, at, at + 9000, "媒体").copy(deleted = true))
                dao.insertLines(listOf(
                    TranscriptLineEntity(segmentId = 1, startAt = at + 3000, endAt = at + 5000, text = "合成", speakerTag = null, eventId = 1),
                    TranscriptLineEntity(segmentId = 2, startAt = at + 6000, endAt = at + 8000, text = "合成", speakerTag = null, eventId = 3),
                ))
                fun sound(id: Long, verdict: String, restored: Boolean = false, wrong: Boolean = false) =
                    EnvSoundRow(id, at, at + 2000, File(root, "$id.ogg").path, verdict, null, "", "", "{}",
                        skipped = true, markMedia = false, restored = restored, reportedWrong = wrong)
                db.envSound().insert(sound(3, "Media", restored = true))
                db.envSound().insert(sound(4, "Media", wrong = true))
                db.envSound().insert(sound(5, "Skipped", restored = true))
            }
            val expected = segments.map { s ->
                val env = db.envSound().get(s.id)
                val events = dao.exportEvents(s.id, s.startAt, s.endAt)
                (events.minByOrNull { it.startAt }?.title) to (events.any { it.scene == "媒体" } ||
                    s.status == "SkippedEnv" || env?.let { !it.reportedWrong && (it.verdict == "Media" || it.skipped && !it.restored) } == true)
            }
            val before = stats.current().queries
            val sources = RecordingSources(db, root)
            val actual = sources.load()
            assertEquals(segments.map { it.id }, actual.map { it.id })
            assertEquals(expected, actual.map { it.eventTitle to it.excluded })
            assertEquals(1, actual.first().row.lines.size)
            val after = stats.current().queries
            fun queries(name: String) = (after[name]?.count ?: 0) - (before[name]?.count ?: 0)
            val oldCalls = listOf("TranscribeDao.exportEvents", "EnvSoundDao.get").sumOf { before.getValue(it).count }
            val newNames = listOf("TranscribeDao.recordingEvents", "TranscribeDao.recordingEventsByIds", "EnvSoundDao.excludedRecordingIds")
            assertEquals(1610L, oldCalls)
            assertEquals(0L, queries("TranscribeDao.exportEvents") + queries("EnvSoundDao.get"))
            assertEquals(5L, newNames.sumOf(::queries))
            println("291 recording metadata: legacy=$oldCalls calls, batched=${newNames.sumOf(::queries)} calls")
            val metadata = sources.metadata(true)
            assertEquals(expected, metadata.map { it.eventTitle to it.excluded })
            assertTrue(metadata.all { it.row.lines.isEmpty() })
        } finally { db.close() }
    }

    @Test fun card214IncludesCallAndOrdinaryImportsOnlyForPushSources() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java).setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).allowMainThreadQueries().build()
        val parent = File(context.cacheDir, "sources214").apply { mkdirs() }
        val root = File(parent, "segments").apply { mkdirs() }
        val imports = File(parent, "import-segments").apply { mkdirs() }
        try {
            val at = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            val call = db.imports().insert(app.resound.importer.ImportRecordRow(pendingId="call",fileName="call",kind="Call",startAt=at,endAt=at+1000,byChannel=false))
            for (id in 1L..2L) {
                val file = File(imports, "$id.${if(id==1L) "ogg" else "m4a"}").apply { writeText("audio") }
                db.capture().segment(SegmentEntity(id,at,at+1000,"import",file.path,5,"Done",importRecordId=if(id==1L)call else null))
            }
            assertTrue(RecordingSources(db,root).load().isEmpty())
            val rows = RecordingSources(db,root,includeImports=true).load()
            assertEquals(listOf(1L,2L), rows.map { it.id }); assertTrue(rows.first().call)
            val state = RecordingUploadState(File(parent,"state.json"))
            val s = app.resound.push.PushSubscription(audio=app.resound.push.AudioPush.All, audioCalls=true) // 11-20 起通话默认不推，这里显式打开
            assertEquals(listOf(1L), state.candidates(rows,s,LocalDate.now()).map { it.id })
            assertEquals(listOf(1L,2L), state.candidates(rows,s.copy(audioImports=true),LocalDate.now()).map { it.id })
            assertTrue(state.path(rows.last()).getString("path").endsWith(".m4a"))
        } finally { db.close(); parent.deleteRecursively() }
    }

    @Test fun loadMetadataNamesSelectionAndEstimateMatchOldRepository() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java).setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).allowMainThreadQueries().build()
        val root = File(context.cacheDir, "recordings177").apply { mkdirs() }
        val outside = File(context.cacheDir, "outside177.ogg").apply { writeText("outside") }
        val oldZone = TimeZone.getDefault(); TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
        val day = LocalDate.of(2026, 11, 1)
        val at = day.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        try {
            for (id in 1L..6L) {
                val file = if (id == 5L) outside else File(root, "$id.${if (id == 6L) "wav" else if (id == 2L) "OGG" else "ogg"}").apply { writeText("ogg-$id") }
                db.capture().segment(SegmentEntity(id, at + id * 3_600_000, at + id * 3_600_000 + 61_000, "mic", file.path, file.length(), if (id == 2L) "Pending" else if (id == 3L) "SkippedEnv" else "Done"))
            }
            db.memory().insertEvent(MemoryEventEntity(1, at, at + 10_000_000, "会议", "标题/带:非法?符号，", "", "[]", "[]", null, null, null, false, false, at, "fake"))
            db.memory().insertEvent(MemoryEventEntity(2, at + 10_000_000, at + 20_000_000, "媒体", "媒体", "", "[]", "[]", null, null, null, false, false, at, "fake"))
            db.transcribe().insertLines(listOf(
                TranscriptLineEntity(2, 1, at + 3_600_200, at + 3_600_900, "第二句\n换行", "tag", null, 1),
                TranscriptLineEntity(1, 1, at + 3_600_000, at + 3_600_100, "首句", "tag", "我", 1),
                TranscriptLineEntity(4, 4, at + 14_400_000, at + 14_400_500, "媒体原话", null, null, 2)))
            db.envSound().insert(EnvSoundRow(3, at + 10_800_000, at + 10_861_000, File(root, "3.ogg").path, "Media", null, "", "", "{}", true, true))
            val source = RecordingSources(db, root)
            fun render(rows: List<RecordingSource>) = rows.joinToString("\n") { "${it.id}|${it.day}|${it.stem}|${it.durationText}|${it.completed}|${it.speech}|${it.excluded}|${it.text}" }
            val all = source.load()
            val range = RecordingRange(day, day)
            val selected = RecordingZip.select(all, range, RecordingPackOptions(skipMedia = true))
            val out = listOf("all=${render(all)}", "metadata0=${render(source.metadata(false))}", "metadata1=${render(source.metadata(true))}",
                "selected=${selected.map { it.id }}/estimate=${RecordingZip.estimate(selected)}", "name=${RecordingZip.name(range)}",
                "timed=${RecordingZip.name(range.copy(fromTime = LocalTime.of(1, 0), toTime = LocalTime.of(2, 0)))}",
                "reverse=${runCatching { RecordingZip.select(all, RecordingRange(day.plusDays(1), day), RecordingPackOptions()) }.exceptionOrNull()?.message}")
            val text = out.joinToString("\n", postfix = "\n")
            val target = File("src/test/resources/repo177/RecordingSources/all.txt")
            assertEquals(target.readText(), text)
        } finally { db.close(); root.deleteRecursively(); outside.delete(); TimeZone.setDefault(oldZone) }
    }
}
