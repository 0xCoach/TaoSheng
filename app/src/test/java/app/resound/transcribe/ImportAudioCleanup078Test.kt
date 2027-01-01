package app.resound.transcribe

import android.app.Application
import android.content.Context
import androidx.room.Room
import app.resound.data.CaptureDatabase
import app.resound.data.SegmentEntity
import app.resound.data.WAITING_FOR_ASR_SERVICE
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class ImportAudioCleanup078Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: CaptureDatabase
    private lateinit var root: File
    private val now = System.currentTimeMillis()
    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java).setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).allowMainThreadQueries().build()
        root = File(context.cacheDir, "cleanup078").apply { mkdirs() }
    }
    @After fun close() { db.close(); root.deleteRecursively() }
    private suspend fun row(id: Long, status: String, age: Long = IMPORT_RETENTION, first: Long = now): SegmentEntity {
        val file = File(root, "$id.ogg").apply { writeText("test-audio"); check(setLastModified(now - age)) }
        val row = SegmentEntity(id, 0, 1000, "import", file.path, file.length(), status,
            error = "原失败原因$id", attempts = if (id == 2L) 5 else 1,
            firstFailedAt = first, nextRetryAt = if (status == "Failed" && id != 2L) now + 60_000 else null)
        db.capture().segment(row)
        return row
    }
    @Test fun orphanCleanupRecoversOldAndInterruptedFilesAndKeepsRegisteredAudio() = runBlocking {
        val audio=File(root,"import-segments").apply { mkdirs() }
        val old=File(audio,"old.ogg").apply { writeText("old");check(setLastModified(now-IMPORT_RETENTION)) }
        val registered=File(audio,"registered.ogg").apply { writeText("keep");check(setLastModified(now-IMPORT_RETENTION)) }
        db.capture().segment(SegmentEntity(startAt=0,endAt=1,sourceId="import",path=registered.path,sizeBytes=4))
        val ledger=app.resound.importer.ImportOrphans(audio)
        ledger.clean(db.transcribe(),now)
        assertFalse(old.exists());assertTrue(registered.exists())
        ledger.begin(File(audio,"next"))
        val partial=File(audio,"next.ogg").apply { writeText("partial") }
        ledger.clean(db.transcribe(),now)
        assertTrue(partial.exists())
        check(partial.setLastModified(now-IMPORT_RETENTION))
        ledger.clean(db.transcribe(),now)
        assertFalse(partial.exists());assertTrue(registered.exists())
    }

    @Test fun startupAbandonsExpiredFailuresWithOrWithoutRetryAndKeepsTheirReasons() = runBlocking {
        val rows = listOf(row(1, "Failed"), row(2, "Failed"), row(3, "Failed", first = now - IMPORT_RETENTION - 1),
            row(4, "Quiet"), row(5, "Abandoned"), row(6, "Pending"))
        val runner = TranscribeRunner(db.transcribe(), object : AsrProvider {
            override suspend fun recognize(audio: AsrAudio, key: String, beforeAudio: suspend () -> Unit): AsrResult =
                error("启动清理不能上传音频")
        }, { "" }, { _, _ -> }, now = { now }, ready = { false }, networkAllowed = { false })
        runner.recoverOnStartup()
        for (before in rows) {
            val after = db.transcribe().segment(before.id)
            assertFalse(File(before.path).exists()); assertEquals("Abandoned", after.status)
            assertEquals(before.error, after.error); assertEquals(5, after.attempts)
            assertNull(after.nextRetryAt); assertEquals(now, after.completedAt)
        }
        assertTrue(db.transcribe().candidates(now + IMPORT_RETENTION).isEmpty())
    }
    @Test fun freshRetryAndActiveReadersAndCompletedImportsAreProtected() = runBlocking {
        val recent = row(1, "Failed", age = IMPORT_RETENTION - 1)
        val reading = row(2, "Failed")
        val rows = listOf(recent, reading, row(3, "Running"), row(4, "Done"), row(5, "Empty"),
            row(6, "SkippedPlayback"), row(7, "SkippedEnv"))
        cleanupImportedAudio(db.transcribe(), now, reading = setOf(reading.id))
        for (before in rows) {
            assertTrue(File(before.path).exists()); assertEquals(before, db.transcribe().segment(before.id))
        }
    }

    @Test fun startupChecksRestoredFilesAcrossPagesWithoutReopeningClearedOnes() = runBlocking {
        val dao = db.transcribe()
        val keep = row(1, "Done", age = 0)
        val cleared = row(2, "Done", age = 0).copy(localAudio = -1)
        dao.update(cleared)
        val changed = row(261, "Done", age = 0)
        val replacement = changed.copy(path = File(root, "replacement.ogg").path)
        dao.update(replacement)
        // 旧页延迟写回时，已换路径和已清理的记录均不能被误标成可播放。
        dao.resolveFileState(listOf(changed.path, cleared.path), 1)
        assertEquals(replacement, dao.segment(261))
        assertEquals(cleared, dao.segment(2))
        dao.transaction {
            for (id in 3L..260L) db.capture().segment(SegmentEntity(id, id, id + 1,
                if (id % 2L == 0L) "import" else "mic", File(root, "missing-$id.ogg").path, 8, "Done"))
        }
        checkOriginalFiles(dao)
        assertEquals(keep.copy(localAudio = 1), dao.segment(1))
        assertEquals(replacement.copy(localAudio = -1), dao.segment(261))
        assertEquals(cleared, dao.segment(2))
        val lost = dao.segmentsByIds((3L..260L).toList())
        assertEquals(258, lost.size)
        assertTrue(lost.all { it.localAudio == -1 && it.status == "Done" })
    }

    @Test fun restoredImportsPagePastReadersAndDoNotOverwriteConcurrentChanges() = runBlocking {
        val dao = db.transcribe()
        val rows = (1L..270L).map { id ->
            SegmentEntity(id, 0, 1000, "import", File(root, "lost-$id.ogg").path, 42, "Quiet", error = "已停止")
        }
        dao.transaction { rows.forEach { db.capture().segment(it) } }
        cleanupImportedAudio(dao, now, reading = setOf(1L)) { id, commit ->
            if (id != 2L) commit()
            // 初次核验之后，批次提交之前，文件恢复或用户重试。
            if (id == 4L) {
                File(rows[2].path).writeText("recovered")
                dao.update(rows[3].copy(status = "Running"))
            }
        }
        val after = dao.segmentsByIds(rows.map { it.id }).associateBy { it.id }
        for (row in rows) {
            val expected = when (row.id) {
                1L, 2L, 3L -> row
                4L -> row.copy(status = "Running")
                else -> row.copy(localAudio = -1)
            }
            assertEquals(expected, after[row.id])
        }
        assertTrue(File(rows[2].path).exists())
    }

    @Test fun expiredAudioRechecksStatusInsideReaderGuard() = runBlocking {
        val old = row(1, "Pending")
        val dao = db.transcribe()
        val running = old.copy(status = "Running")
        cleanupImportedAudio(dao, now) { _, commit ->
            dao.update(running)
            commit()
        }
        assertEquals(running, dao.segment(1))
        assertTrue(File(old.path).exists())
    }

    @Test fun failureSummaryExcludesWaitingFromDeadlineAndDetectsNewRepairs() = runBlocking {
        val dao = db.transcribe()
        row(1, "Failed", first = now - IMPORT_RETENTION - 1).also { dao.update(it.copy(error = WAITING_FOR_ASR_SERVICE)) }
        val recent = row(2, "Failed", first = now - 10).copy(error = null)
        dao.update(recent)
        row(3, "Failed")
        val summary = dao.observeFailureSummary().first()
        assertEquals(1, summary.waiting)
        assertEquals(2, summary.actionable)
        assertEquals(now - 10, summary.oldest)
        assertEquals(0, summary.needsRefresh)
        dao.update(recent.copy(error = "录音文件已不存在"))
        assertEquals(summary.copy(needsRefresh = 1), dao.observeFailureSummary().first())
        dao.refreshFailures(now)
        assertEquals("Abandoned", dao.segment(2).status)
        assertEquals("Failed", dao.segment(1).status)
        assertEquals(summary.copy(actionable = 1, oldest = now), dao.observeFailureSummary().first())
    }
}
