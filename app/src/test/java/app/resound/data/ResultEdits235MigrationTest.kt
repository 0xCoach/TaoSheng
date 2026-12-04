package app.resound.data

import android.app.Application
import android.content.Context
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class ResultEdits235MigrationTest {
    private inline fun CaptureDatabase.use(block: (CaptureDatabase) -> Unit) {
        try { block(this) } finally { close() }
    }

    private fun createOld(context: Context, name: String, version: Int, seed: (android.database.sqlite.SQLiteDatabase) -> Unit) {
        val schema = JSONObject(File("../shared/schemas/app.resound.data.CaptureDatabase/$version.json").readText()).getJSONObject("database")
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { old ->
            val entities = schema.getJSONArray("entities")
            repeat(entities.length()) { i ->
                val table = entities.getJSONObject(i)
                fun execute(template: String) = old.execSQL(template.replace("\${TABLE_NAME}", table.getString("tableName")))
                execute(table.getString("createSql"))
                table.optJSONArray("indices")?.let { indices ->
                    repeat(indices.length()) { execute(indices.getJSONObject(it).getString("createSql")) }
                }
            }
            seed(old)
            old.version = version
        }
    }

    @Test fun version48ItemsDefaultToCertain() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val name = "attribution279.db"
        context.deleteDatabase(name)
        try {
            createOld(context, name, 48) { old ->
                old.execSQL("INSERT INTO memory_items(id,category,content,status,createdAt) VALUES(1,'知识','旧记录','Pending',1)")
            }
            CaptureDatabase.open(context, name).use { db ->
                assertEquals(CaptureDatabase.VERSION, db.testSql.version)
                assertFalse(db.memory().itemIncludingDeleted(1)!!.attributionUncertain)
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun upgradedEditsSurviveReopenUntilAcknowledged() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val name = "edits235.db"
        context.deleteDatabase(name)
        try {
            createOld(context, name, 45) { old ->
                old.execSQL("""INSERT INTO memory_events(id,startAt,endAt,scene,title,summary,pointsJson,peopleJson,important,createdAt,model)
                    VALUES(1,1,2,'工作','晨会','','[]','[]',0,1,'test')""")
                old.execSQL("""INSERT INTO segments(id,startAt,endAt,sourceId,path,sizeBytes,status) VALUES(1,1,2,'mic','test',0,'Done')""")
                old.execSQL("""INSERT INTO transcript_lines(id,segmentId,startAt,endAt,text,eventId,digestedAt,textEditedAt)
                    VALUES(1,1,1,2,'修正',1,10,20)""")
            }
            CaptureDatabase.open(context, name).use { db ->
                assertEquals(CaptureDatabase.VERSION, db.testSql.version)
                assertEquals(20L, db.memory().event(1)!!.transcriptEditedAt)
                db.transcribe().editLineText(1, "再次修正", 30)
                db.memory().dismissTranscriptEdit(1, 20)
            }
            CaptureDatabase.open(context, name).use { db ->
                assertEquals(30L, db.memory().event(1)!!.transcriptEditedAt)
                db.memory().dismissTranscriptEdit(1, 30)
                assertNull(db.memory().event(1)!!.transcriptEditedAt)
            }
        } finally { context.deleteDatabase(name) }
    }
}
