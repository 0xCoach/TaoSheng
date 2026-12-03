package app.resound.data

import android.app.Application
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.transcribe.LocalOriginalAudio
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** 查几段有没有原声，只读这几段；超过 SQLite 参数上限时分批，结果与逐段查一致。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SegmentsByIdsTest {
    @Test fun onlyRequestedSegmentsAndChunksLargeSets() = runBlocking(Dispatchers.IO) {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, CaptureDatabase::class.java).setDriver(AndroidSQLiteDriver()).build()
        try {
            val dir = app.cacheDir.resolve("segments-by-ids").apply { mkdirs() }
            (1L..1200L).forEach { id ->
                val file = dir.resolve("$id.ogg")
                if (id % 3 == 0L) file.writeBytes(byteArrayOf(1)) else file.delete()
                db.capture().segment(SegmentEntity(id, id * 1000, id * 1000 + 500, "mic", file.path, 1, "Done", completedAt = id * 1000))
            }
            assertEquals(listOf(5L, 9L), db.transcribe().segmentsByIds(listOf(9L, 5L, 5000L)).map { it.id }.sorted())
            val wanted = (1L..1100L).toSet()
            val expected = wanted.filter { it % 3 == 0L }.toSet()
            assertEquals(expected, LocalOriginalAudio.availableIn(db.transcribe(), wanted))
        } finally { db.close() }
    }
}
