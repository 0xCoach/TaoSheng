package app.resound.claw

import android.app.Application
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.data.CaptureDatabase
import app.resound.data.testSql
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class ClawExportTest {
    @Test fun onlySelectedDayAndNoDeletedEventsOrTranscript() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), CaptureDatabase::class.java)
            .setDriver(AndroidSQLiteDriver()).allowMainThreadQueries().build()
        try {
            val sql = db.testSql
            val day = LocalDate.now().minusDays(2)
            val at = day.atTime(12,0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            for ((id,title) in listOf(1 to "预算确认",2 to "已删除的事件",3 to "另一天的事件")) {
                val t = if (id == 3) at + 86400000 else at
                sql.execSQL("""INSERT INTO memory_events(id,startAt,endAt,scene,title,summary,pointsJson,peopleJson,important,deleted,createdAt,model)
                    VALUES(?,?,?,'会议',?,'讨论展台','[]','[]',0,?,?,'fake')""",
                    arrayOf<Any>(id,t,t+1000,title,if (id == 2) 1 else 0,t))
            }
            sql.execSQL("INSERT INTO segments(id,startAt,endAt,sourceId,path,sizeBytes,status) VALUES(1,?,?,'mic','/test',1,'Done')",arrayOf<Any>(at,at+1000))
            sql.execSQL("INSERT INTO transcript_lines(id,segmentId,startAt,endAt,text,eventId) VALUES(1,1,?,?,'不应出现的逐字稿',1)",arrayOf<Any>(at,at+1000))
            val markdown = requireNotNull(db.clawDay(day))
            assertTrue("预算确认" in markdown)
            assertFalse("已删除的事件" in markdown || "另一天的事件" in markdown || "不应出现的逐字稿" in markdown)
        } finally { db.close() }
    }
}
