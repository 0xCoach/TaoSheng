package app.resound.recordings

import android.app.Application
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.data.CaptureDatabase
import app.resound.data.SegmentEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId

/** 录音包“哪几天有录音”：落盘路径经过软链接（安卓 /data/user/0 → /data/data）时也要列出来。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RecordingPackDaysTest {
    @Test fun daysFoundWhetherPathsStoredThroughSymlinkOrResolved() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val base = Files.createTempDirectory("packdays-").toFile()
        val real = File(base, "data").apply { mkdirs() }
        val link = Files.createSymbolicLink(File(base, "user0").toPath(), real.toPath()).toFile()
        val root = File(link, "segments").apply { mkdirs() }
        assertNotEquals(root.absolutePath, root.canonicalPath)
        val db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java).setDriver(AndroidSQLiteDriver()).build()
        val zone = ZoneId.systemDefault()
        val day1 = 1_735_689_600_000L; val day2 = day1 + 86_400_000L * 2
        try {
            // 一段按软链接写法存（实际落盘就是这样），一段按解开后的写法存；另有一段原声已没了
            val viaLink = File(root, "1.ogg").apply { writeBytes(byteArrayOf(1)) }
            val resolved = File(root.canonicalFile, "2.ogg").apply { writeBytes(byteArrayOf(1)) }
            db.capture().segment(SegmentEntity(1, day1, day1 + 1000, "mic", viaLink.absolutePath, 1, "Done", localAudio = 1))
            db.capture().segment(SegmentEntity(2, day2, day2 + 1000, "mic", resolved.path, 1, "Done", localAudio = 1))
            db.capture().segment(SegmentEntity(3, day2 + 86_400_000L, day2 + 86_401_000L, "mic", File(root, "3.ogg").absolutePath, 1, "Done"))
            val days = RecordingSources(db, root).days()
            assertEquals(listOf(day2, day1).map { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }, days)
        } finally { db.close(); base.deleteRecursively() }
    }
}
