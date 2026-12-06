package app.resound.digest

import android.app.Application
import android.content.Context
import androidx.room.Room
import app.resound.data.CaptureDatabase
import app.resound.data.readSql
import app.resound.data.writeSql
import app.resound.digest.core.AnonSpeakers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class AnonSpeakersStoredTest {
    @Test fun storedEventsAreRewrittenOnce() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        context.deleteDatabase("anon.db")
        val db = Room.databaseBuilder(context, CaptureDatabase::class.java, "anon.db")
            .setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).build()
        try {
            val insert = "INSERT INTO memory_events(startAt,endAt,scene,title,summary,pointsJson,peopleJson,important,deleted,createdAt,model,starred,originalTitle,originalSummary,originalPointsJson) VALUES(0,1,'工作',?,?,?,'[]',0,0,0,'m',0,?,?,?)"
            db.writeSql(insert, arrayOf("说话人1问双盲", "说话人1和说话人2讨论。", """["说话人2认为贵"]""", "说话人1问双盲", "说话人1和说话人2讨论。", """["说话人2认为贵"]"""))
            db.writeSql(insert, arrayOf("老王来电", "讨论说话人分段", """["老王说3点到"]""", null, null, null))

            assertEquals(1, AnonSpeakers.cleanStored(db))
            assertEquals(0, AnonSpeakers.cleanStored(db))

            val rows = db.readSql("SELECT title,summary,pointsJson,originalTitle,originalSummary,originalPointsJson FROM memory_events ORDER BY id") { s ->
                buildList { while (s.step()) add((0..5).map { if (s.isNull(it)) null else s.getText(it) }) }
            }
            assertEquals(listOf("有人问双盲", "双方讨论。", """["有人认为贵"]""", "有人问双盲", "双方讨论。", """["有人认为贵"]"""), rows[0])
            assertEquals(listOf("老王来电", "讨论说话人分段", """["老王说3点到"]""", null, null, null), rows[1])
        } finally { db.close(); context.deleteDatabase("anon.db") }
    }
}
