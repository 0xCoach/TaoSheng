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

    @Test fun version50AddsEmptyAnonymousReferencesWithoutChangingExclusions() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val name = "references295.db"
        context.deleteDatabase(name)
        try {
            createOld(context, name, 50) { old ->
                old.execSQL("INSERT INTO segments(id,startAt,endAt,sourceId,path,sizeBytes,status) VALUES(1,0,3000,'mic','fixture',1,'Done')")
                old.execSQL("INSERT INTO voiceprint_exclusions VALUES(1,'tag:0',1)")
            }
            CaptureDatabase.open(context, name).use { db ->
                assertEquals(CaptureDatabase.VERSION, db.testSql.version)
                assertEquals(listOf("tag:0"), db.voiceprint().exclusions(1))
                assertTrue(db.voiceprint().recentOthers("manual", null, 12).isEmpty())
                val row = VoiceprintOtherEntity(1, "tag:0", 1, "manual", 0, 1, byteArrayOf(1))
                db.voiceprint().saveOther(row)
                db.voiceprint().saveOther(row.copy(createdAt = 2))
                assertEquals(2L, db.voiceprint().recentOthers("manual", null, 12).single().createdAt)
            }
        } finally { context.deleteDatabase(name) }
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

    @Test fun version49KeepsEventsAndPendingRepliesWithUnknownStrategy() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val name = "strategy282.db"
        context.deleteDatabase(name)
        try {
            createOld(context, name, 49) { old ->
                old.execSQL("""INSERT INTO memory_events(id,startAt,endAt,scene,title,summary,pointsJson,peopleJson,
                    important,createdAt,model,starred,starredAt,transcriptEditedAt)
                    VALUES(1,10,20,'工作','旧事件','摘要','[]','[]',1,21,'fixture',1,22,23)""")
                old.execSQL("""INSERT INTO digest_pending(id,lineIds,content,day,promptTokens,completionTokens)
                    VALUES('batch','3','{}','2026-01-01',1,2)""")
            }
            CaptureDatabase.open(context, name).use { db ->
                assertEquals(CaptureDatabase.VERSION, db.testSql.version)
                assertEquals(MemoryEventEntity(1, 10, 20, "工作", "旧事件", "摘要", "[]", "[]",
                    null, null, null, true, createdAt = 21, model = "fixture",
                    starred = true, starredAt = 22, transcriptEditedAt = 23), db.memory().event(1))
                assertEquals(PendingDigest("batch", "3", "{}", "2026-01-01", 1, 2, null), db.memory().pendingDigest("batch"))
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
