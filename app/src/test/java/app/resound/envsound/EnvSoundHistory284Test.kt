package app.resound.envsound

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.data.CaptureDatabase
import app.resound.data.SegmentEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class EnvSoundHistory284Test {
    private val enabled = EnvSoundSettings(enabled = true)
    private val ready = """{"Speech":0.9501,"_gap075":{"status":"ready","availableSamples":48000,"usedSamples":32000,"scores":{"Walk, footsteps":0.19999,"Rain":0.24321,"Bark":0.34567,"Typing":0.0009}}}"""
    private val old = """{"Speech":0.1234567,"Rain":0.00009}"""
    private val insufficient = ready.replace("ready", "insufficient")

    @Test fun historyUsesStoredGapOnlyAndPreservesPriorDecisions() {
        val row = row(1, ready)
        val result = requireNotNull(compactEnvHistoryRow(row, enabled))
        assertEquals(row.copy(scores = result.scores, tags = "Rain,Pet", sounds = "DogBark"), result)
        assertFalse(JSONObject(result.scores).getJSONObject("_gap075").getJSONObject("scores").has("Typing"))
        assertNull(compactEnvHistoryRow(result, enabled))
        val media = requireNotNull(compactEnvHistoryRow(row.copy(verdict = "Media"), enabled.copy(tags = false)))
        assertEquals("", media.tags)
        assertEquals("", media.sounds)
        assertEquals("Media", media.verdict)
        for (evidence in listOf(old, insufficient)) {
            val legacy = row.copy(scores = evidence)
            val compact = requireNotNull(compactEnvHistoryRow(legacy, enabled))
            assertNotEquals(evidence, compact.scores)
            assertEquals(legacy.copy(scores = compact.scores), compact)
        }
    }

    @Test fun resumesFromCheckpointAndRetriesTheLastCommittedBatchSafely() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("env-sound-history-test", Context.MODE_PRIVATE)
        val db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java)
            .setDriver(AndroidSQLiteDriver()).build()
        try {
            val dao = db.envSound()
            val rows = listOf(row(1, ready), row(2, ready), row(3, old))
            for (row in rows) insert(db, row)
            // 第二批已写库，保存断点前退出。第一批已保存断点。
            val interruptSave = object : SharedPreferences by prefs {
                var writes = 0
                override fun edit(): SharedPreferences.Editor {
                    val editor = prefs.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun commit(): Boolean {
                            if (++writes == 3) throw CancellationException("断点尚未保存")
                            return editor.commit()
                        }
                    }
                }
            }
            try {
                EnvSoundHistory(db, interruptSave, { enabled }, batchSize = 1, betweenBatches = {}).run()
                fail("应在第二批结束时中断")
            } catch (_: CancellationException) { }
            assertNotEquals(rows[1], dao.get(2))
            assertEquals(rows[2], dao.get(3))
            assertFalse(prefs.getBoolean(EnvSoundHistory.DONE, false))
            val newRow = row(4, old)
            insert(db, newRow)
            var pauses = 0
            EnvSoundHistory(db, prefs, { enabled }, batchSize = 1, betweenBatches = { pauses++ }).run()
            assertEquals(1, pauses)
            for (row in rows) assertEquals(compactEnvHistoryRow(row, enabled), dao.get(row.segmentId))
            assertEquals(newRow, dao.get(4))
            assertTrue(prefs.getBoolean(EnvSoundHistory.DONE, false))
            EnvSoundHistory(db, prefs, { error("完成后无需读取设置") }).run()
            assertEquals(newRow, dao.get(4))
        } finally {
            db.close()
        }
    }

    private fun row(id: Long, scores: String) = EnvSoundRow(id, 0, 1, "$id", "Skipped", "音乐", "Footsteps", "Knock",
        scores, skipped = true, markMedia = true, restored = true, reportedWrong = true)

    private suspend fun insert(db: CaptureDatabase, row: EnvSoundRow) {
        db.capture().segment(SegmentEntity(row.segmentId, row.startAt, row.endAt, "mic", row.path, 1))
        db.envSound().insert(row)
    }
}
