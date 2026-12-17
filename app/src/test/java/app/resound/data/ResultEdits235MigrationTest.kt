package app.resound.data

import android.app.Application
import app.resound.backup.BackupArchive
import app.resound.backup.DayVolumeRows
import app.resound.importer.ImportFingerprint
import app.resound.topic.TopicMaintenance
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

    @Test fun version51OnlyQueuesEligibleUnreadFilesOnUpgradeAndDayRestore() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val name = "import325.db"
        val work = File(context.cacheDir, "import325-" + System.nanoTime()).apply { mkdirs() }
        context.deleteDatabase(name)
        try {
            createOld(context, name, 51) { old ->
                for (i in 1..4) {
                    old.execSQL("""INSERT INTO import_records(id,pendingId,fileName,kind,startAt,endAt,byChannel,status,
                        ingestComplete,revision,summaryRequested,speakersReady) VALUES
                        ($i,'import$i','合成','Normal',1000,2000,0,'Done',1,1,0,1)""")
                    old.execSQL("""INSERT INTO segments(id,startAt,endAt,sourceId,path,sizeBytes,status,importRecordId,voiceprintProcessedAt)
                        VALUES ($i,1000,2000,'import','test$i',1,'Done',$i,2000)""")
                    old.execSQL("INSERT INTO transcript_lines(id,segmentId,startAt,endAt,text) VALUES ($i,$i,1000,1600,'合成句$i')")
                }
                old.execSQL("UPDATE transcript_lines SET digestedAt=2000 WHERE id=2")
                old.execSQL("UPDATE segments SET playbackDigest=1 WHERE id=3")
                old.execSQL("UPDATE transcript_lines SET voiceInputPendingUntil=9000 WHERE id=4")
            }
            val (version, files) = DayVolumeRows.write(context.getDatabasePath(name), File(work, "days"))
            val copy = File(work, "restored.db")
            DayVolumeRows.rebuild(context, copy, version, files.getValue("state"), files.filterKeys { it != "state" }.values.toList())
            for (path in listOf(name, copy.path)) CaptureDatabase.open(context, path).use { db ->
                assertEquals(listOf(1L), db.imports().pending().map { it.id })
                assertTrue(db.imports().availableLines(3).isEmpty())
                assertTrue(db.imports().availableLines(4).isEmpty())
                var calls = 0
                val worker = app.resound.importer.ImportKindEngine(db, app.resound.importer.ImportSummary({ error("普通类型") }, { _, user ->
                    assertTrue(user.contains("合成句1"))
                    calls++
                    app.resound.digest.LlmReply("""{"sections":[{"title":"行程","notes":[{"text":"到站","lines":[1]}]}],
                        "decisions":[],"actions":[]}""", 0, 0)
                }))
                worker.run()
                worker.run()
                assertEquals(1, calls)
                assertEquals(1, db.imports().eventsOfImport(1).size)
                assertEquals(2000L, db.imports().lines(2).single().digestedAt)
            }
        } finally { context.deleteDatabase(name); work.deleteRecursively() }
    }

    @Test fun version51KeepsTopicSourcesAndRoundTripsNewFields() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val name = "source324.db"
        context.deleteDatabase(name)
        val work = File(context.cacheDir, "source324-${System.nanoTime()}").apply { mkdirs() }
        try {
            val key = "a".repeat(64)
            val pending = java.util.UUID.nameUUIDFromBytes(key.toByteArray())
            createOld(context, name, 51) { old ->
                old.execSQL("INSERT INTO import_fingerprints(fingerprint,seenAt) VALUES ('device:$key',1)")
                old.execSQL("""INSERT INTO import_records(id,pendingId,fileName,kind,startAt,endAt,byChannel,status,
                    ingestComplete,revision,summaryRequested,speakersReady) VALUES
                    (7,'a','合成','Normal',10,40,0,'Done',1,1,0,1),
                    (8,'$pending','合成','Normal',10,40,0,'Done',1,1,0,1),
                    (9,'old','旧导入','Meeting',10,40,0,'Summarizing',1,1,1,1)""")
                old.execSQL("""INSERT INTO topics(id,kind,status,createdAt,revision,quietOverride,retainedItemIds,starred)
                    VALUES (1,'Normal','Ended',1,2,0,'[]',0)""")
                old.execSQL("INSERT INTO topic_spans(topicId,startAt,endAt) VALUES(1,10,40)")
                old.execSQL("""INSERT INTO segments(id,startAt,endAt,sourceId,path,sizeBytes,status,importRecordId)
                    VALUES (1,10,40,'mic','a',1,'Done',NULL),(2,10,40,'import','b',1,'Done',7),(3,10,40,'import','c',1,'Done',8)""")
                old.execSQL("""INSERT INTO transcript_lines(id,segmentId,startAt,endAt,text)
                    VALUES (1,1,11,20,'甲'),(2,2,12,21,'乙'),(3,3,13,22,'丙')""")
                old.execSQL("CREATE TRIGGER topic_track_segments_UPDATE BEFORE UPDATE ON segments BEGIN SELECT 1; END")
            }
            suspend fun verifySources(db: CaptureDatabase) {
                assertEquals(CaptureDatabase.VERSION, db.testSql.version)
                assertFalse(db.readSql("SELECT 1 FROM sqlite_master WHERE name='index_device_transfers_phoneStart'") { it.step() })
                assertTrue(db.imports().get(8)!!.deviceRecording)
                assertFalse(db.imports().get(9)!!.summaryRequested)
                assertTrue(db.imports().pending().isEmpty())
                assertNull(db.transcribe().originId(3))
                assertEquals(7L, db.transcribe().originId(2))
                assertEquals(",0,7,", db.topics().get(1)!!.row.sources)
                assertEquals(listOf(1L, 2L, 3L), db.topics().lines(1).map { it.id })
                assertTrue(db.memory().undigestedLines().isEmpty())
            }
            val (oldVersion, oldFiles) = DayVolumeRows.write(context.getDatabasePath(name), File(work, "old-days"))
            val legacy = File(work, "legacy.db")
            DayVolumeRows.rebuild(context, legacy, oldVersion, oldFiles.getValue("state"), oldFiles.filterKeys { it != "state" }.values.toList())
            CaptureDatabase.open(context, legacy.path).use { verifySources(it) }
            val snapshot = File(work, "copy.db")
            CaptureDatabase.open(context, name).use { db ->
                verifySources(db)
                TopicMaintenance(db).late()
                assertTrue(db.readSql("SELECT sql FROM sqlite_master WHERE name='topic_track_source_segments_UPDATE'") {
                    it.step() && "importRecordId" in it.getText(0)
                })
                val record = db.imports().get(7)!!
                assertFalse(record.startEstimated)
                db.imports().update(record.copy(startEstimated = true))
                db.folderImports().remember(ImportFingerprint("test", 1, 7))
                // 新备份不再依赖设备指纹来识别切片。
                db.writeSql("DELETE FROM import_fingerprints WHERE fingerprint GLOB 'device:*'")
                BackupArchive.snapshot(db, snapshot)
            }
            val (version, files) = DayVolumeRows.write(snapshot, File(work, "days"))
            val target = File(work, "restored.db")
            DayVolumeRows.rebuild(context, target, version, files.getValue("state"), files.filterKeys { it != "state" }.values.toList())
            for (copy in listOf(snapshot, target)) CaptureDatabase.open(context, copy.path).use { db ->
                assertTrue(db.imports().get(7)!!.startEstimated)
                assertEquals(7L, db.folderImports().existingRecord("test"))
                verifySources(db)
            }
        } finally { context.deleteDatabase(name); work.deleteRecursively() }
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
