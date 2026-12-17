package app.resound.importer

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.data.*
import app.resound.digest.*
import app.resound.topic.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class ImportSource324Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: CaptureDatabase
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val now = 200_000_000L
    private val repo by lazy { RoomTopicRepository(db, scope, { now }, { "Asia/Shanghai" }) }
    private val memory get() = db.memory()

    @Before fun setup() {
        for (key in listOf("imports", "digest-state", "llm-providers")) context.getSharedPreferences(key, 0).edit().clear().commit()
        db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java).setDriver(AndroidSQLiteDriver()).build()
    }
    @After fun close() = runBlocking { scope.coroutineContext[Job]!!.cancelAndJoin(); db.close() }

    private suspend fun record(id: Long = 7) = db.imports().insert(ImportRecordRow(id, "file$id", "文件$id", "Normal",
        1000, 11000, false, status = "Done", ingestComplete = true, speakersReady = true, summaryRequested = false, startEstimated = true))
    private suspend fun event(id: Long) = memory.insertEvent(MemoryEventEntity(id, 1000, 11000, "工作", "合成$id", "", "[]", "[]",
        null, null, null, false, createdAt = now, model = "test"))
    private suspend fun line(id: Long, origin: Long?, at: Long = 1000 + id * 100, event: Long? = null, status: String = "Done") {
        db.capture().segment(SegmentEntity(id, at, at+90, if (origin == null) "mic" else "import", "/test$id", 1, status, importRecordId = origin))
        if (status == "Done") db.transcribe().insertLines(listOf(TranscriptLineEntity(id, id, at, at+90, "合成句$id", null,
            eventId = event, digestedAt = event?.let { now })))
    }
    private fun runner(requests: MutableList<String>, items: String = "[]"): DigestRunner {
        val client = LlmClient()
        return DigestRunner(context, memory, client, AndroidDigestSettings(context, client), { "{{CALENDAR}}" }, { true },
            now = { now }, readKey = { "fixture" }, request = { _, _, _, user ->
                requests += user
                val n = Regex("合成句[0-9]+").findAll(user).count()
                LlmReply("""{"events":[{"from":1,"to":$n,"title":"合成事件"}],"items":$items}""", 0, 0)
            })
    }

    @Test fun interleavedBatchesWaitOnlyForOwnSourceAndKeepAllLines() = runBlocking {
        record(); record(8)
        line(1, null); line(2, 7); line(3, null); line(4, 7); line(5, 8)
        // 强制整理只等本批结束前仍在转写的段，让它同时落入两组原话之间。
        line(6, 7, at = 1250, status = "Pending")
        val calls = mutableListOf<String>()
        val run = runner(calls)
        run.run(force = true)
        assertTrue(memory.undigestedLines().isEmpty())
        db.transcribe().update(db.transcribe().segment(6).copy(status = "Empty"))
        run.run(force = true)
        assertEquals(listOf(listOf(1, 3)), calls.map { input ->
            Regex("合成句([0-9]+)").findAll(input).map { it.groupValues[1].toInt() }.toList()
        })
        assertEquals(2, memory.refreshLines((1L..5L).toList()).count { it.digestedAt != null })
        assertEquals(listOf(2L, 4L), db.imports().availableLines(7).map { it.id })
        assertEquals(listOf(5L), db.imports().availableLines(8).map { it.id })
        val day = db.transcribe().dayTranscripts(0, 2000).first()
        assertEquals("文件7", day.single { it.segment.id == 4L }.importName)
        assertNull(day.single { it.segment.id == 1L }.importName)
    }

    @Test fun validOldMixedReplyIsDiscardedAndRequeuedOnce() = runBlocking {
        record(); line(1, null); line(2, 7)
        val json = org.json.JSONArray(memory.refreshLines(listOf(1, 2)).map { it.toString() }).toString()
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(json.toByteArray()).joinToString("") { "%02x".format(it) }
        memory.insertPendingDigest(PendingDigest("batch-v2:$hash", "1,2", """{"events":[],"items":[]}""", "2026-01-01", 0, 0, null))
        val calls = mutableListOf<String>()
        val run = runner(calls)
        run.run(force = true); run.run(force = true)
        assertEquals(1, calls.size)
        assertTrue(memory.pendingDigests().isEmpty())
        assertNotNull(memory.refreshLines(listOf(1)).single().eventId)
        assertNull(db.imports().availableLines(7).single().eventId)
    }

    private suspend fun deviceSlice(key: String, start: Long): Long {
        val importer = AndroidAudioImporter(context, scope, enqueue = {}, fingerprints = db.folderImports())
        val id = java.util.UUID.nameUUIDFromBytes(key.toByteArray()).toString()
        val wav = File.createTempFile("slice", ".wav", context.cacheDir)
        try {
            importer.receiveDevice(wav, id, "合成设备.wav", start, 500, "device:$key")
            val entry = importer.entry(id)!!
            importer.remember(entry)
            val record = db.imports().insert(entry.record(now).copy(ingestComplete = true))
            importer.finish(id, null)
            return record
        } finally { wav.delete() }
    }

    private fun deviceEngine(prepare: suspend (ImportRecordRow) -> String? = { null }) =
        ImportKindEngine(db, ImportSummary({ error("设备不生成文件纪要") }, { _, _ -> error("不应请求") }),
            prepareSpeakers = prepare)

    @Test fun deviceWaitsForAllSpeakerResultsBeforeDailyDigest() = runBlocking {
        val id = deviceSlice("speakers", 1000)
        line(1, id); line(2, id)
        db.transcribe().update(db.transcribe().segment(1).copy(voiceprintProcessedAt = now))
        val prepared = mutableListOf<Long>()
        val engine = deviceEngine { row ->
            assertEquals(0, memory.undigestedCount())
            prepared += row.id
            null
        }
        engine.run()
        assertTrue(prepared.isEmpty())
        assertTrue(db.imports().observeSummaryReady().first().isEmpty())
        assertTrue(memory.undigestedLines().isEmpty())
        db.transcribe().update(db.transcribe().segment(2).copy(voiceprintProcessedAt = now))
        assertEquals(id, db.imports().observeSummaryReady().first().single().id)
        assertTrue(memory.undigestedLines().isEmpty())
        engine.run()
        assertEquals(listOf(id), prepared)
        assertTrue(db.imports().get(id)!!.speakersReady)
        assertTrue(db.imports().pending().isEmpty())
        assertEquals(listOf(1L, 2L), memory.undigestedLines().map { it.id })
        assertNull(db.transcribe().originId(1))
    }

    @Test fun deviceSlicesWaitAndDigestWithPhoneWhileFileStaysSeparate() = runBlocking {
        record()
        val a = deviceSlice("slice-a", 1000)
        val b = deviceSlice("slice-b", 1500)
        line(1, null); line(2, a); line(3, 7); line(4, b, 1550)
        line(5, a, 1150, status = "Pending")
        for (id in listOf(2L, 4L)) db.transcribe().update(db.transcribe().segment(id).copy(voiceprintProcessedAt = now))
        val engine = deviceEngine()
        engine.run()
        val calls = mutableListOf<String>()
        val digest = runner(calls)
        digest.run(force = true)
        assertEquals(listOf(1L, 4L), memory.undigestedLines().map { it.id })
        db.transcribe().update(db.transcribe().segment(5).copy(status = "Empty"))
        engine.run()
        digest.run(force = true)
        assertEquals(listOf(listOf(1, 2, 4)), calls.map { input ->
            Regex("合成句([0-9]+)").findAll(input).map { it.groupValues[1].toInt() }.toList()
        })
        assertEquals(listOf(7L), db.imports().day(0, 2000).first().map { it.row.id })
        assertTrue(db.imports().pending().isEmpty())
        assertTrue(db.imports().observeEventIds(a).first().isEmpty())
        val daily = memory.refreshLines(listOf(1, 2, 4)).mapNotNull { it.eventId }.distinct().single()
        assertEquals(listOf(daily), repo.previewFromEvents(listOf(daily)).events.map { it.id })
        assertEquals(listOf(1L, 2L, 4L), db.redoData().segments(0, 2000, null).filter { it.status == "Done" }.map { it.id })
        assertEquals(a, db.transcribe().segment(2).importRecordId)
    }

    @Test fun liveAndScheduledTopicsTakeDeviceButNotFileAndTrackLateSlices() = runBlocking {
        record()
        val device = deviceSlice("live", now-900)
        line(1, 7, now-900); line(2, null, now-800); line(5, device, now-700)
        val id = repo.start(TopicKind.Training, null, 15).topicId!!
        assertEquals(listOf(2L, 5L), db.topics().lines(id).map { it.id })
        assertEquals(listOf(2L, 5L), db.topics().observeProgress(listOf(id)).first().map { it.id })
        assertTrue(db.topics().trainingForSource(now-700, db.transcribe().originId(5)))
        assertFalse(db.topics().trainingForSource(now-900, 7))
        repo.end()
        event(10); memory.assignLines(listOf(2, 5), 10); memory.markDigested(listOf(2, 5), now)
        db.topics().update(db.topics().get(id)!!.row.copy(status = "Done", eventId = 10))
        val maintenance = TopicMaintenance(db)
        assertTrue(maintenance.late().isEmpty())
        line(6, 7, now-600)
        assertTrue(maintenance.late().isEmpty())
        line(7, device, now-500)
        assertEquals(listOf(id), maintenance.late())
        assertEquals(listOf(id), db.topics().observeLateTranscriptIds().first())
        val scheduled = repo.schedule(TopicKind.Meeting, null, now+1000, now+3000).getOrThrow()
        line(3, 7, now+1500); line(4, null, now+1600); line(8, deviceSlice("next", now+1500), now+1700)
        assertEquals(listOf(4L, 8L), db.topics().lines(scheduled).map { it.id })
        assertTrue(memory.undigestedLines().isEmpty())
        assertEquals(listOf(1L, 6L, 3L), db.imports().availableLines(7).map { it.id })
    }

    @Test fun selectedImportCoexistsWithRangeAndLateSpeechReturnsOnlyToOwner() = runBlocking {
        record(); record(8)
        event(10); event(11); event(12)
        line(1, null, event = 10); line(2, 7, event = 11); line(3, 8, event = 12)
        val imported = repo.createFromEvents(listOf(11), TopicKind.Normal, null).getOrThrow()
        assertEquals(listOf(2L), db.topics().segments(imported, now).map { it.id })
        assertEquals(listOf(10L), repo.previewFromRange(1000, 11000).events.map { it.id })
        val phone = repo.createFromRange(1000, 11000, TopicKind.Normal, null).getOrThrow()
        for ((topic, line) in listOf(imported to 2L, phone to 1L)) {
            val e = event(20 + line)
            memory.assignLines(listOf(line), e); memory.markDigested(listOf(line), now)
            // 模拟专题事件已写入、专题指针缺失。
            db.topics().update(db.topics().get(topic)!!.row.copy(status = "Done"))
        }
        val maintenance = TopicMaintenance(db)
        assertTrue(maintenance.late().isEmpty())
        assertEquals(22L, db.topics().get(imported)!!.row.eventId)
        line(4, 8)
        assertTrue(maintenance.late().isEmpty())
        line(5, 7)
        assertEquals(listOf(imported), maintenance.late())
        assertEquals(listOf(imported), db.topics().observeLateTranscriptIds().first())
        db.transcribe().update(db.transcribe().segment(5).copy(importRecordId = null))
        assertEquals(listOf(phone), maintenance.late())
        repo.cancel(imported)
        assertEquals(listOf(1L), memory.eventLines(21).first().map { it.id })
        assertEquals(listOf(3L), memory.eventLines(12).first().map { it.id })
        assertTrue(db.imports().get(7)!!.summaryRequested)
        assertEquals(listOf(2L), db.imports().availableLines(7).map { it.id })
        assertEquals(listOf(3L, 4L), db.imports().availableLines(8).map { it.id })
        assertTrue(memory.undigestedLines().isEmpty())
    }

    @Test fun shiftingImportKeepsUserActionsAndOnlyRechecksAutomaticDates() = runBlocking {
        record(); event(10); event(11)
        line(1, null, event = 10); line(2, 7, event = 11)
        db.folderRecordings().insert(FolderRecordingRow(folderId = "f", documentUri = "test", fileName = "测试",
            size = 1, modified = 2000, startAt = 1000, durationMillis = 10000, importRecordId = 7, createdAt = now, kind = "Call"))
        val item = MemoryItemEntity(1, 11, "待办", null, "合成任务", "2026-01-01", 4000, null, 2, "Pending", now)
        val protected = listOf(item.copy(id = 2, editedAt = 1), item.copy(id = 3, status = "Done"), item.copy(id = 4, status = "Ignored"))
        memory.insertItems(protected + item)
        val delta = 86_400_000L
        db.moveImport(7, 1000 + delta)
        assertEquals(1000L, memory.event(10)!!.startAt)
        assertEquals(11000 + delta, memory.event(11)!!.endAt)
        assertEquals(1200 + delta, db.transcribe().segment(2).startAt)
        assertEquals(1290 + delta, memory.undigestedLines().single().endAt)
        assertEquals(1000 + delta, db.folderRecordings().byImport(7)!!.startAt)
        assertFalse(db.imports().get(7)!!.startEstimated)
        val calls = mutableListOf<String>()
        runner(calls, """[{"category":"待办","line":1,"content":"合成任务","due":"2026-01-02"}]""").run(force = true)
        assertEquals(1, calls.size)
        assertEquals("2026-01-02", memory.itemIncludingDeleted(1)!!.dueText)
        assertEquals(protected, protected.map { memory.itemIncludingDeleted(it.id) })
        assertEquals(listOf(11L), db.imports().observeEventIds(7).first())
        assertTrue(memory.undigestedLines().isEmpty())
    }

    @Test fun importTopicMovesWithAudioButSharedTopicCannotReleaseOtherSpeech() = runBlocking {
        record(); event(10); event(11)
        line(1, null, event = 10); line(2, 7, event = 11)
        val topic = repo.createFromEvents(listOf(11), TopicKind.Normal, null).getOrThrow()
        db.moveImport(7, 3000)
        assertEquals(3000L, db.topics().get(topic)!!.spans.single().startAt)
        assertEquals(listOf(2L), db.topics().lines(topic).map { it.id })
        repo.cancel(topic)
        event(12); memory.assignLines(listOf(2), 12)
        val mixed = repo.createFromEvents(listOf(10, 12), TopicKind.Normal, null).getOrThrow()
        assertTrue(runCatching { db.moveImport(7, 50000) }.isFailure)
        assertEquals(listOf(1L, 2L), db.topics().lines(mixed).map { it.id })
        assertEquals(3000L, db.imports().get(7)!!.startAt)
    }

    @Test fun failedLastWriteRollsBackEverything() = runBlocking {
        record(); event(10); line(1, 7, event = 10)
        db.writeSql("CREATE TRIGGER interrupt BEFORE UPDATE ON import_records BEGIN SELECT RAISE(ABORT,'test'); END")
        assertTrue(runCatching { db.moveImport(7, 5000) }.isFailure)
        assertEquals(1000L, memory.event(10)!!.startAt)
        assertEquals(1100L, db.transcribe().segment(1).startAt)
        assertEquals(1190L, db.imports().lines(7).single().endAt)
        assertTrue(db.imports().get(7)!!.startEstimated)
    }

    @Test fun metadataFullFilenameAndEstimatesRespectPriority() {
        val name = "录音_20261210_093012.m4a"
        val expected = LocalDateTime.of(2026, 12, 10, 9, 30, 12).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val recorded = Instant.parse("2020-03-15T10:00:00Z").toEpochMilli()
        assertEquals(recorded, importInfo(name, 100, recorded, 400, false).suggestedStartAt)
        assertEquals(expected, importInfo(name, 100, null, 400, false).suggestedStartAt)
        assertEquals(expected, fileStart("会议 2026-12-10 09:30:12.wav"))
        assertNull(suggestedStart("20260230T090000Z", null, 100))
        assertFalse(importInfo(name, 100, null, 400, true).startEstimated)
        for (invalid in listOf("09:30.wav", "20260230_123000.wav", "1796999999.wav")) {
            assertTrue(importInfo(invalid, 100, null, null, false).startEstimated)
            assertEquals(300L, importInfo(invalid, 100, null, 400, false).suggestedStartAt)
        }
        assertTrue(importInfo("通话 09:30.wav", 100, null, 400, true).startEstimated)
    }

    @Test fun placeholderAndFarFutureMetadataFallBackBeforeSelectingTime() {
        val clock = Instant.parse("2026-08-15T10:00:00Z").toEpochMilli()
        assertEquals(clock + 86_400_000, suggestedStart("2026-08-16T10:00:00Z", null, 0, clock))
        assertNull(suggestedStart("2026-08-16T10:00:00.001Z", null, 0, clock))
        assertEquals(946684800000L, suggestedStart("20000101T000000Z", null, 0, clock))
        val placeholder = Instant.parse("1904-01-01T00:00:00Z").toEpochMilli()
        assertEquals(clock - 100, suggestedStart("19040101T000000.000Z", clock, 100, clock))
        val named = "合成_20250301_170000.m4a"
        assertEquals(fileStart(named), importInfo(named, 100, placeholder, clock, false).suggestedStartAt)
        val call = importInfo("通话.m4a", 100, placeholder, clock, true)
        assertEquals(clock - 100, call.suggestedStartAt)
        assertTrue(call.startEstimated)
    }

    @Test fun duplicateCanStillBeQueuedAndEditedStartSurvivesRestart() = runBlocking {
        val uri = Uri.parse("content://recordings/sample")
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
        fun importer() = AndroidAudioImporter(context, scope, inspect = { AudioMetadata(1000, null) },
            describe = { SharedAudio("测试.wav", 5000) }, enqueue = {}, fingerprints = db.folderImports())
        val source = importer()
        val first = source.receive(listOf(uri)).single().getOrThrow()
        assertTrue(first.info.startEstimated); assertFalse(first.alreadyImported)
        source.start(first.id, 3000)
        withTimeout(3000) { source.progress.first { it.queued == 1 } }
        val queued = source.receive(listOf(uri)).single().getOrThrow()
        assertTrue(queued.alreadyImported); assertNull(queued.existingRecordId)
        val entry = source.next()!!
        source.remember(entry)
        val id = db.imports().insert(entry.record(now))
        db.folderImports().link(entry.fingerprint!!, id)
        source.finish(first.id, null)
        val existing = source.receive(listOf(uri)).single().getOrThrow()
        assertEquals(id, existing.existingRecordId)
        assertFalse(db.imports().get(id)!!.startEstimated)
        source.startBatch(listOf(listOf(ImportKindPolicy.BatchFile(existing.id, 4000, 1000, true))), null, ImportKind.Normal)
        withTimeout(3000) { source.progress.first { it.queued == 1 } }
        val restored = importer().next()!!
        assertTrue(restored.record(now).startEstimated); assertTrue(restored.pending.alreadyImported)
    }
}
