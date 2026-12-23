package app.resound.importer

import app.resound.testing.cancelAndWait
import android.app.Application
import android.net.Uri
import androidx.room.Room
import app.resound.data.CaptureDatabase
import app.resound.data.IMPORT_STOPPED
import app.resound.data.SegmentEntity
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class ImportStop345Test {
    private lateinit var db: CaptureDatabase
    private lateinit var scope: CoroutineScope
    private val context get() = RuntimeEnvironment.getApplication()
    @Before fun setup() {
        context.getSharedPreferences("imports", 0).edit().clear().commit()
        db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java)
            .setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).allowMainThreadQueries().build()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
    @After fun finish() { scope.cancelAndWait(); db.close() }

    /** 只停导入文件没转完的段：转好的、平时录的、设备同步的都不动；重启恢复与下一轮都不会再捡起来 */
    @Test fun stopsOnlyUnfinishedImportedFiles() = runBlocking {
        suspend fun record(key: String, device: Boolean) = db.imports().insert(ImportRecordRow(pendingId = key, fileName = key, kind = "Normal",
            startAt = 0, endAt = 9000, byChannel = false, deviceRecording = device))
        val file = record("file", false); val device = record("device", true)
        suspend fun segment(id: Long, status: String, source: String, record: Long?) =
            db.capture().segment(SegmentEntity(id, id * 1000, id * 1000 + 500, source, "$id.ogg", 1, status, importRecordId = record))
        segment(1, "Pending", "import", file); segment(2, "Running", "import", file); segment(3, "Failed", "import", file)
        segment(4, "Done", "import", file); segment(5, "Pending", "mic", null); segment(6, "Pending", "import", device)
        val folder = db.folderRecordings().insert(FolderRecordingRow(folderId = "f", documentUri = "u", fileName = "a", size = 1, modified = 1,
            startAt = 1, durationMillis = 1, createdAt = 1, kind = "Normal", state = "Queued", pendingId = "p", backfill = true))

        db.stopImports(setOf("p"), setOf("file"), 100)
        db.transcribe().recoverInterrupted(200)

        assertEquals(listOf("Quiet", "Quiet", "Quiet", "Done", "Pending", "Pending"), (1L..6L).map { db.transcribe().segment(it).status })
        assertEquals(IMPORT_STOPPED, db.transcribe().segment(2).error)
        assertEquals("Listed" to null, db.folderRecordings().get(folder)!!.let { it.state to it.pendingId })
    }

    /** 停掉的那个历史录音不再占补转名额：继续补转时接着排下一个。[healed]：停止时没处理、已经卡住的 */
    private fun stoppedRecordingLeavesRound(healed: Boolean) = runBlocking {
        suspend fun row(key: String, pending: String?) = db.folderRecordings().insert(FolderRecordingRow(folderId = "f", documentUri = key,
            fileName = key, size = 1, modified = 1, startAt = 1, durationMillis = 1, createdAt = 1, kind = "Normal", state = "Queued",
            pendingId = pending, backfill = true))
        val record = db.imports().insert(ImportRecordRow(pendingId = "p", fileName = "a", kind = "Normal", startAt = 0, endAt = 9000,
            byChannel = false, ingestComplete = true))
        db.capture().segment(SegmentEntity(1, 1000, 1500, "import", "1.ogg", 1, "Pending", importRecordId = record))
        val stopped = row("a", "p")
        db.folderRecordings().attached("p", record)
        row("b", null)
        db.stopImports(emptySet(), emptySet(), 100)
        if (healed) db.folderRecordings().run { update(get(stopped)!!.copy(backfill = true, notified = false)) }

        val queued = mutableListOf<String>()
        FolderBackfillRunner(db.folderRecordings(), db.imports(), { 1_000_000 }, { false }, { false }, { setOf("f") }, { false }, { null },
            { false }, { "n" }, { FolderQueueProbe(1, 1, "key") }, { next, _, _ -> queued += next.fileName; true }, { _, _ -> }).pump()

        assertEquals(listOf("b"), queued)
        assertEquals("Imported" to record, db.folderRecordings().get(stopped)!!.let { it.state to it.importRecordId })
    }
    @Test fun stoppedRecordingDoesNotBlockBackfill() = stoppedRecordingLeavesRound(healed = false)
    @Test fun alreadyBlockedBackfillContinues() = stoppedRecordingLeavesRound(healed = true)

    /** 停止后队列清空、副本删掉，重建导入器也不会接着导入；还没确认的文件留着 */
    @Test fun queueStaysEmptyAfterRestart() = runBlocking {
        val stored = CompletableDeferred<Set<String>>()
        fun importer() = AndroidAudioImporter(context, scope, inspect = { AudioMetadata(60_000, null) },
            describe = { SharedAudio("录音.m4a", null) }, enqueue = {}, clock = { 1_000_000 },
            stopStored = { ids, _ -> stored.complete(ids) })
        val first = importer()
        repeat(3) { n ->
            val uri = Uri.parse("content://test/$n")
            Shadows.shadowOf(context.contentResolver).registerInputStream(uri, byteArrayOf(n.toByte(), 1, 2).inputStream())
            first.receive(listOf(uri))
            withTimeout(5_000) { while (first.pending.value.size <= n) delay(10) }
        }
        val ids = first.pending.value.map { it.id }
        ids.take(2).forEach { first.start(it, 1_000) }
        withTimeout(5_000) { while (first.progress.value.queued < 2) delay(10) }
        first.stopAll()
        assertEquals(ids.take(2).toSet(), withTimeout(5_000) { stored.await() })
        withTimeout(5_000) { while (first.progress.value.queued > 0) delay(10) }
        assertNull(first.next())
        val again = importer()
        assertNull(again.next())
        withTimeout(5_000) { while (again.pending.value.isEmpty()) delay(10) }
        assertEquals(listOf(ids[2]), again.pending.value.map { it.id })
    }

    @Test fun onlyLargeImportsWarn() {
        assertNull(app.resound.ui.importer.largeImportHint(3, 3_600_000))
        assertTrue(app.resound.ui.importer.largeImportHint(400, 100 * 3_600_000L)!!.contains("400 个录音，约 100 小时"))
    }
}
