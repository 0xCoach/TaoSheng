package app.resound.capture

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.data.CaptureDatabase
import app.resound.data.allAudio
import app.resound.privacy.FileCleanupPending
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class SegmentRecoveryTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val spool get() = File(context.filesDir, "segment-spool").apply { mkdirs() }
    private val paths get() = SegmentPaths(File(context.filesDir, "segments"))
    private val start = 1_700_000_000_000L

    private fun encoded(name: String, ext: String = ".ogg"): File =
        File(paths.target(name).path + ext).apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1, 2, 3)) }

    private fun withDb(block: suspend (CaptureDatabase) -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java)
            .setDriver(AndroidSQLiteDriver()).allowMainThreadQueries().build()
        try { block(db) } finally { db.close() }
    }

    private suspend fun CaptureDatabase.worker(block: suspend (SegmentFiles) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val files = SegmentFiles(context, capture(), scope)
            withTimeout(5_000) { files.awaitReady() }
            block(files)
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun failedMoveRecoversInProcessWithoutBlockingNextRecording() = withDb { db ->
        db.worker { files ->
            val sink = files.sink(start)
            fun record(offset: Long): File {
                sink.begin(offset)
                sink.write(ShortArray(16000))
                sink.confirmed()
                val live = spool.listFiles()!!.single {
                    it.extension == "recording" && it.name.startsWith("${start + offset / 16}_")
                }
                encoded(live.nameWithoutExtension)
                return live
            }
            val first = record(0)
            val blocked = File(spool, first.nameWithoutExtension + ".pcm")
            assertTrue(blocked.mkdir())
            sink.end(16000, true)
            record(32000)
            sink.end(48000, true)
            withTimeout(5000) { while (db.transcribe().allAudio().isEmpty()) delay(20) }
            assertEquals(start + 2000, db.transcribe().allAudio().single().startAt)
            assertTrue(first.isFile && File(first.path + ".confirmed").isFile)
            assertTrue(blocked.delete())
            withTimeout(7000) { while (db.transcribe().allAudio().size < 2) delay(20) }
            val rows = db.transcribe().allAudio()
            assertEquals(listOf(start, start + 2000), rows.map { it.startAt }.sorted())
            assertTrue(rows.all { it.status == "Pending" })
            assertFalse(first.exists() || File(first.path + ".confirmed").exists())
        }
    }

    @Test fun brokenConfirmationIsIsolatedThenRetriedWithoutTouchingLiveAudio() = withDb { db ->
        val stale = File(spool, "${start}_old.recording").apply { writeBytes(ByteArray(32000)) }
        val marker = File(stale.path + ".confirmed").apply { mkdir() } // 可稳定模拟读取异常
        encoded(stale.nameWithoutExtension)
        val healthy = File(spool, "${start + 2000}_next.pcm").apply { writeBytes(ByteArray(32000)) }
        encoded(healthy.nameWithoutExtension)
        db.worker { files ->
            val sink = files.sink(start + 4000)
            sink.begin(0)
            sink.write(ShortArray(16000))
            sink.confirmed()
            val live = spool.listFiles()!!.single { it.name.startsWith("${start + 4000}_") && it.extension == "recording" }
            try {
                withTimeout(5_000) { while (healthy.exists()) delay(10) }
                assertTrue(stale.exists())
                assertTrue(marker.delete())
                marker.writeText("16000")
                withTimeout(7_000) { while (db.transcribe().allAudio().size != 2) delay(20) }
                assertEquals(listOf(start, start + 2000), db.transcribe().allAudio().map { it.startAt }.sorted())
                assertTrue(live.isFile && File(live.path + ".confirmed").isFile)
                assertFalse(stale.exists())
            } finally { sink.end(16000, false) }
        }
    }

    @Test fun retryAndDeletionUseTheOriginalDayAndExactSegmentIdentity() = withDb { db ->
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            val name = paths.newName(start)
            val legacy = "${start}_old"
            val other = encoded("${legacy}2")
            val keep = encoded(name)
            val oldOgg = encoded(legacy)
            val oldPart = encoded(legacy, ".m4a.part")
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            assertEquals(keep, paths.existing(name, paths.target(name)))
            assertEquals(oldOgg, paths.existing(legacy, paths.target(legacy)))
            for (id in listOf(name, legacy)) {
                File(spool, "$id.pcm").writeBytes(ByteArray(32000))
                File(spool, "$id.playback").writeText("{")
            }
            db.worker { files ->
                files.withRecentDeletion(start, start + 1000) { Unit }
                assertTrue(listOf(keep, oldOgg, oldPart).none { it.exists() })
                assertTrue(other.isFile)
                assertTrue(spool.listFiles()!!.isEmpty())
                assertTrue(db.transcribe().allAudio().isEmpty())
            }
        } finally { TimeZone.setDefault(original) }
    }

    @Test fun failedDeletionSurvivesRestartAndPreventsLaterImport() = withDb { db ->
        val name = paths.newName(start)
        val pcm = File(spool, "$name.pcm").apply { writeBytes(ByteArray(32000)) }
        File(spool, "$name.playback").writeText("{")
        val blocked = File(paths.target(name).path + ".m4a").apply { mkdirs() }
        val child = File(blocked, "occupied").apply { writeText("busy") }
        val prefs = context.getSharedPreferences("privacy-spool", 0)
        db.worker { files ->
            val error = runCatching { files.withRecentDeletion(start, start + 1000) { Unit } }.exceptionOrNull()
            assertTrue(error is FileCleanupPending)
            assertTrue(name in prefs.getStringSet("discarded", emptySet())!!)
        }
        assertTrue(child.delete() && blocked.delete())
        val audio = encoded(name, ".m4a")
        File(spool, "$name.playback").writeText("0:false:false")
        db.worker {
            assertFalse(audio.exists() || pcm.exists())
            assertFalse(name in prefs.getStringSet("discarded", emptySet())!!)
            assertTrue(db.transcribe().allAudio().isEmpty())
        }
    }
}
