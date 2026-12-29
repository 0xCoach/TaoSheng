package app.resound.importer

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.room.Room
import app.resound.data.CaptureDatabase
import app.resound.data.testSql
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.ByteArrayInputStream
import java.io.File
import org.json.JSONObject

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],manifest=Config.NONE,application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class CallRecording199AndroidTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: CaptureDatabase
    private lateinit var scope: CoroutineScope
    private lateinit var importer: AndroidAudioImporter
    private lateinit var docs: Documents
    private lateinit var folders: AndroidFolderImports
    @Volatile private var cachePressure = false
    private val tree=Uri.parse("content://calls/tree/root")
    private val now=1794902400000L
    private inner class Documents: FolderDocuments {
        val files=mutableListOf<FolderDocument>();var reads=0;var granted=true
        override fun acquire(tree: Uri) { check(granted) }
        override fun granted(tree: Uri)=granted
        override fun root(tree: Uri)=FolderDocument(tree,"通话录音",0,0,"vnd.android.document/directory")
        override fun visit(tree: Uri, emit: (FolderDocument) -> Unit) = files.forEach(emit)
        override fun stat(uri: Uri)=files.first { it.uri==uri }
        override fun fingerprint(document: FolderDocument)=audioFingerprint(ByteArrayInputStream(bytes(document)))
        var date: String? = null
        override fun metadata(document: FolderDocument): AudioMetadata { reads++;return AudioMetadata(60_000,date) }
        fun bytes(file: FolderDocument)=ByteArray(100) { (file.name.hashCode()+it).toByte() }
        fun add(name: String, days: Int): FolderDocument {
            val file=FolderDocument(Uri.parse("content://calls/document/$name"),name,100,now-days*86400_000L)
            files+=file;shadowOf(context.contentResolver).registerInputStreamSupplier(file.uri) { ByteArrayInputStream(bytes(file)) };return file
        }
    }
    @Before fun setup() {
        listOf("folder-imports","imports").forEach { context.getSharedPreferences(it,0).edit().clear().commit() }
        AndroidAudioImporter.directory(context).deleteRecursively()
        db=Room.inMemoryDatabaseBuilder(context,CaptureDatabase::class.java).setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).addCallback(ImportRecordSchema.callback).build()
        scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        docs=Documents()
        importer=AndroidAudioImporter(context,scope,inspect={ AudioMetadata(60_000,null) },enqueue={},fingerprints=db.folderImports())
        folders=AndroidFolderImports(context,db,scope,importer,docs,{now},{_,_,_->},{}, deferScan = { false }, cacheConstrained = { cachePressure })
    }
    @After fun close()=runBlocking { scope.coroutineContext[Job]!!.cancelAndJoin();db.close();AndroidAudioImporter.directory(context).deleteRecursively();Unit }
    @Test fun sameInstantForFilesCallsAndFolderPreview() = runBlocking {
        val cases = mapOf(
            "20261217_150010.123+0800_in_13800138000.oga" to "2026-12-17T07:00:10.123Z",
            "20261217_150010.12-0500_out_2_+8613800138000_李四.oga" to "2026-12-17T20:00:10.120Z",
            "20261217_150010.1Z.oga" to "2026-12-17T15:00:10.100Z",
            "20261217_150010+08:00_张三.oga" to "2026-12-17T07:00:10Z"
        )
        for ((name, iso) in cases) {
            docs.files.clear()
            val file = docs.add(name, 1)
            val expected = java.time.Instant.parse(iso).toEpochMilli()
            for (call in listOf(false, true)) {
                val info = importInfo(name, 60_000, null, file.modified, call)
                assertEquals(name, expected, info.suggestedStartAt)
                assertFalse(name, info.startEstimated)
            }
            assertEquals(name, expected, folders.preview(tree).oldestAt)
        }
        assertTrue(ImportMedia.accepts("录音.oga", "application/octet-stream"))
    }

    @Test fun missingOriginalTimeCountsInPreviewAndQueuesAsEstimatedBackfill() = runBlocking {
        docs.add("2026-12-17.oga", 1)
        docs.files[0] = docs.files.single().copy(modified = 0)
        val preview = folders.preview(tree)
        assertEquals(now - 60_000, preview.oldestAt)
        assertEquals(1, preview.last7)
        folders.addHistory(tree, ImportKind.Call, FolderHistory.Days7)
        assertNull(folders.state.value.folders.single().lastError)
        val queued = requireNotNull(importer.next())
        assertTrue(queued.backfill)
        assertTrue(queued.pending.info.importTime)
        assertTrue(queued.record(now).startEstimated)
        assertEquals(now - 60_000, queued.startAt)
        assertEquals(queued.startAt, db.folderRecordings().all().single().startAt)
    }

    @Test fun growingBackfillWithoutModificationTimeWaitsForNewStableSize() = runBlocking {
        val file = docs.add("旧录音.oga", 1).copy(modified = 0)
        docs.files[0] = file
        folders.addHistory(tree, ImportKind.Call, FolderHistory.OnlyNew)
        val snapshot = FolderMediaSnapshot(file.uri.toString(), file.name, file.size - 1, 0, 60_000, null,
            CallFileInfo(null, null, null, null, CallTimeSource.Unknown))
        FolderHistoryStore(db.folderRecordings()).history(tree.toString(), ImportKind.Call, listOf(snapshot), FolderHistory.Days7, now)
        folders.recordings.pump()
        assertNull(importer.next())
        assertEquals(file.size, db.folderRecordings().all().single().size)
        folders.recordings.pump()
        assertEquals(now - 60_000, requireNotNull(importer.next()).startAt)
    }

    @Test fun missingModificationDoesNotOverrideOriginalMetadataInHistory() = runBlocking {
        docs.date = "20261024T080000Z"
        docs.add("录音.oga", 1)
        docs.files[0] = docs.files.single().copy(modified = 0)
        folders.addHistory(tree, ImportKind.Normal, FolderHistory.Days30)
        val entry = requireNotNull(importer.next())
        assertEquals(java.time.Instant.parse("2026-10-24T08:00:00Z").toEpochMilli(), entry.startAt)
        assertFalse(entry.pending.info.importTime)
        assertFalse(entry.record(now).startEstimated)
    }

    @Test fun receiptEstimateSurvivesRestartAndConfirmation() = runBlocking {
        val file = docs.add("通话.oga", 1)
        var time = now
        fun open() = AndroidAudioImporter(context, scope, inspect = { AudioMetadata(60_000, null) },
            describe = { SharedAudio(file.name, null) }, enqueue = {}, clock = { time })
        val item = open().receive(listOf(file.uri)).single().getOrThrow()
        assertEquals(now - 60_000, item.info.suggestedStartAt)
        assertTrue(item.info.importTime && item.info.startEstimated)
        time += 86_400_000
        val restored = open()
        assertEquals(item, restored.pending.value.single())
        val entry = requireNotNull(restored.entry(item.id))
        assertEquals(item.info, entry.confirmed(ImportKind.Call, 0L))
        val edited = entry.confirmed(ImportKind.Normal, now - 120_000)
        assertFalse(edited.importTime)
        assertFalse(edited.startEstimated)
        assertEquals(now - 120_000, edited.suggestedStartAt)
        restored.startKind(item.id, requireNotNull(item.info.suggestedStartAt), null, ImportKind.Normal)
        withTimeout(3000) { restored.progress.first { it.queued == 1 } }
        val queued = requireNotNull(open().next())
        assertTrue(queued.pending.info.importTime)
        assertTrue(queued.record(time).startEstimated)
        assertEquals(now - 60_000, queued.record(time).startAt)
    }

    @Test fun legacyPendingWithNoSuggestionIsRepairedOnce() {
        val id = java.util.UUID.randomUUID().toString()
        val old = JSONObject().put("id", id).put("name", "录音.oga").put("duration", 60_000)
            .put("suggested", JSONObject.NULL).put("unknownTime", true).put("estimated", true)
        context.getSharedPreferences("imports", 0).edit().putString("entries", "[$old]").commit()
        fun reopen(time: Long) = AndroidAudioImporter(context, scope, enqueue = {}, clock = { time })
            .pending.value.single().info
        val first = reopen(now)
        assertEquals(now - 60_000, first.suggestedStartAt)
        assertTrue(first.importTime && first.startEstimated)
        assertEquals(first, reopen(now + 86_400_000))
    }

    @Test fun placeholderClockIgnoredByPreviewAndCallHistory()=runBlocking {
        docs.date = "19040101T000000Z"
        val file = docs.add("通话.m4a", 1)
        val preview = folders.preview(tree)
        assertEquals(1, preview.last7)
        assertEquals(file.modified - 60_000, preview.oldestAt)
        folders.addHistory(tree, ImportKind.Call, FolderHistory.ListAll)
        assertEquals(preview.oldestAt, db.folderRecordings().all().single().startAt)
    }
    @Test fun memoryPressureDiscardsMetadataAndCacheResumesAfterward() = runBlocking {
        docs.add("录音.wav", 1)
        assertEquals(1, folders.preview(tree).total)
        val initial = docs.reads
        cachePressure = true
        assertEquals(1, folders.preview(tree).total)
        assertEquals(initial + 1, docs.reads)
        cachePressure = false
        assertEquals(1, folders.preview(tree).total)
        assertEquals(initial + 2, docs.reads)
        folders.preview(tree)
        assertEquals(initial + 2, docs.reads)
    }
    @Test fun previewThreeHundredFilesCachedAndAddReusesMetadata()=runBlocking {
        repeat(300) { docs.add("录音$it.wav",1+it%40) }
        val begin=System.nanoTime();val preview=folders.preview(tree)
        assertEquals(300,preview.total);assertTrue((System.nanoTime()-begin)/1_000_000 < 10_000)
        val reads=docs.reads;folders.preview(tree);assertEquals(reads,docs.reads)
        folders.addHistory(tree,ImportKind.Normal,FolderHistory.ListAll)
        assertEquals(reads,docs.reads);assertEquals(300,db.folderRecordings().all().size)
        assertNull(importer.next())
    }
    @Test fun onlyNewAndListAllNeverQueueAndNonCallHasNoParty()=runBlocking {
        docs.add("张三13800138000.wav",1)
        folders.addHistory(tree,ImportKind.Normal,FolderHistory.OnlyNew)
        assertTrue(db.folderRecordings().all().isEmpty());assertNull(importer.next())
        folders.addHistory(tree,ImportKind.Normal,FolderHistory.ListAll)
        val row=db.folderRecordings().all().single();assertEquals("Listed",row.state);assertNull(row.number);assertNull(row.partyName)
    }
    @Test fun sevenDayAndThirtyDayWindowsQueueOnlyRecent()=runBlocking {
        val files=listOf(1,10,40).map { days -> FolderMediaSnapshot("$days","$days.wav",1,now-days*86400_000L,1000,null,CallFileInfo(null,null,now-days*86400_000L,null,CallTimeSource.FileClock)) }
        val store=FolderHistoryStore(db.folderRecordings())
        store.history("7",ImportKind.Call,files,FolderHistory.Days7,now)
        store.history("30",ImportKind.Call,files,FolderHistory.Days30,now)
        assertEquals(1,db.folderRecordings().all().count { it.folderId=="7" && it.state=="Queued" })
        assertEquals(2,db.folderRecordings().all().count { it.folderId=="30" && it.state=="Queued" })
        assertEquals(3,db.folderRecordings().all().count { it.state=="Listed" })
    }
    @Test fun legacyPublicAddTrueMapsToThirtyDays()=runBlocking {
        docs.add("录音.wav",10);folders.add(tree,ImportKind.Normal,true)
        withTimeout(5000) { folders.state.first { it.folders.firstOrNull()?.history==FolderHistory.Days30 } }
        withTimeout(5000) { while (db.folderRecordings().all().isEmpty()) delay(10) }
        assertEquals("Queued",db.folderRecordings().all().single().state)
    }
    @Test fun pauseSurvivesRestartAndManualRequestPassesIt()=runBlocking {
        docs.add("录音.wav",1);folders.recordings.pauseBackfill(true)
        folders.addHistory(tree,ImportKind.Normal,FolderHistory.Days7);assertNull(importer.next())
        val restart=AndroidFolderRecordings(context,db,scope,importer,docs,{now},folders.state,{},{_,_,_->})
        assertTrue(restart.backfill.value.paused)
        FolderHistoryStore(db.folderRecordings()).transcribe(db.folderRecordings().all().map { it.id })
        restart.pump();assertFalse(importer.next()!!.backfill)
    }
    @Test fun backfillOneAtATimeAndOneWholeRoundNotification()=runBlocking {
        val messages=mutableListOf<Int>()
        docs.add("a.wav",1);docs.add("b.wav",2)
        folders.recordings.pauseBackfill(true);folders.addHistory(tree,ImportKind.Normal,FolderHistory.Days7)
        val records=AndroidFolderRecordings(context,db,scope,importer,docs,{now},folders.state,{},{_,_,n->messages+=n})
        records.pauseBackfill(false)
        repeat(2) { index ->
            records.pump();val entry=requireNotNull(importer.next());assertTrue(entry.backfill)
            assertEquals(1,importer.progress.value.queued)
            val id=db.imports().insert(ImportRecordRow(pendingId=entry.pending.id,fileName="录音",kind="Normal",startAt=now-86400_000,endAt=now,byChannel=false,status="Done",ingestComplete=true))
            db.folderRecordings().attached(entry.pending.id,id);importer.finish(entry.pending.id,null)
            assertTrue(messages.isEmpty())
        }
        records.pump();records.pump();assertEquals(listOf(2),messages)
    }
    @Test fun deletedImportReturnsToListedAndDoesNotRequeue()=runBlocking {
        docs.add("录音.wav",1);folders.addHistory(tree,ImportKind.Normal,FolderHistory.Days7)
        val entry=importer.next()!!
        val id=db.imports().insert(ImportRecordRow(pendingId=entry.pending.id,fileName="录音",kind="Normal",startAt=1,endAt=2,byChannel=false,status="Done"))
        db.folderRecordings().attached(entry.pending.id,id);importer.finish(entry.pending.id,null);db.imports().delete(id)
        assertEquals("Listed",db.folderRecordings().all().single().state);assertNull(db.folderRecordings().all().single().importRecordId)
        folders.scan();assertNull(importer.next())
    }
    @Test fun boundedSearchPreservesUnicodeCaseAndLatestFirst() = runBlocking {
        repeat(240) { i ->
            db.folderRecordings().insert(FolderRecordingRow(folderId=tree.toString(), documentUri="test/$i", fileName="test",
                size=10, modified=0, startAt=i.toLong(), durationMillis=1, createdAt=0, kind="Call",partyName="Émilie"))
        }
        val results = folders.recordings.search("émilie").first()
        assertEquals(200,results.size)
        assertEquals(239L,results.first().startAt)
        assertEquals(40L,results.last().startAt)
    }
    @Test fun searchSuffixAndPermissionRestore()=runBlocking {
        docs.add("张三(13800138000).wav",1);folders.addHistory(tree,ImportKind.Call,FolderHistory.ListAll)
        val result=withTimeout(5000) { folders.recordings.search("8000").first { it.isNotEmpty() } }
        assertEquals("张三",result.single().call!!.display)
        assertTrue(folders.recordings.search("800").first().isEmpty())
        assertEquals(1,folders.recordings.search("张三").first().size)
        docs.granted=false;folders.scan()
        assertEquals(ListedState.Missing,folders.recordings.search("张三").first().single().state)
        docs.granted=true;folders.addHistory(tree,ImportKind.Call,FolderHistory.ListAll)
        assertEquals(ListedState.Listed,folders.recordings.search("张三").first().single().state)
    }
    @Test fun newFileHasPriorityOverQueuedBackfill()=runBlocking {
        docs.add("old.wav",1);folders.addHistory(tree,ImportKind.Normal,FolderHistory.Days7)
        assertTrue(importer.next()!!.backfill)
        docs.add("new.wav",2);folders.scan();folders.scan()
        assertEquals("new.wav",importer.next()!!.pending.info.displayName)
        assertFalse(importer.next()!!.backfill)
    }
    @Test fun summaryRequestUsesOnlyNameAndNeverRawFilenameNumber()=runBlocking {
        val file="src/main/assets/skills/import_call"
        val template=app.resound.skills.SkillJson.parse(File(file,"skill.json").readText(),app.resound.skills.SkillOrigin.Builtin).skill to File(file,"prompt.md").readText()
        for (label in listOf(null,"张总")) {
            var captured: String?=null
            val summary=ImportSummary(template={template},request={ _,user -> captured=user;throw IllegalStateException("captured") },callName={label})
            val row=ImportRecordRow(pendingId="test",fileName="13800138000_20261117153012.mp3",kind="Call",startAt=now-1000,endAt=now,byChannel=false)
            val line=app.resound.data.TranscriptLineEntity(id=1,segmentId=1,startAt=now-1000,endAt=now,text="明天再谈",speakerTag="1")
            val error=runCatching { summary.generate(row,listOf(line)) }.exceptionOrNull()
            assertEquals("captured",error?.message);assertFalse(captured!!.contains("13800138000"));assertTrue(captured!!.contains(label ?: "对方"))
        }
    }
    @Test fun backfillLinesAreQuietForPush()=runBlocking {
        val record=db.imports().insert(ImportRecordRow(pendingId="display",fileName="call",kind="Call",startAt=1,endAt=3000,byChannel=false))
        db.folderRecordings().insert(FolderRecordingRow(folderId="f",documentUri="u",fileName="call",size=1,modified=1,startAt=1,durationMillis=3000,
            number="13800138000",state="Imported",importRecordId=record,createdAt=1,kind="Call",backfill=true))
        db.capture().segment(app.resound.data.SegmentEntity(id=1,startAt=1,endAt=3000,sourceId="import",path="/unused",sizeBytes=1,status="Done",importRecordId=record))
        db.transcribe().insertLines(listOf(
            app.resound.data.TranscriptLineEntity(id=1,segmentId=1,startAt=1,endAt=1000,text="你好",speakerTag="call:0",speakerName="我",speakerPersonId=0),
            app.resound.data.TranscriptLineEntity(id=2,segmentId=1,startAt=1001,endAt=3000,text="你好",speakerTag="call:1")))
        assertEquals(setOf(1L,2L),db.folderRecordings().quietLines(now,listOf(1,2,3)).toSet())
    }
    @Test fun migration38ToCurrentPreservesOldDataAndAddsTables()=runBlocking {
        val name="call199-migration.db";context.deleteDatabase(name)
        val path=context.getDatabasePath(name);path.parentFile!!.mkdirs()
        val schema=JSONObject(File("../shared/schemas/app.resound.data.CaptureDatabase/38.json").readText()).getJSONObject("database")
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(path,null).use { old ->
            val entities=schema.getJSONArray("entities")
            repeat(entities.length()) { val e=entities.getJSONObject(it);old.execSQL(e.getString("createSql").replace("\u0024{TABLE_NAME}",e.getString("tableName")))
                val indices=e.optJSONArray("indices") ?: org.json.JSONArray();repeat(indices.length()) { n -> old.execSQL(indices.getJSONObject(n).getString("createSql").replace("\u0024{TABLE_NAME}",e.getString("tableName"))) } }
            val setup=schema.getJSONArray("setupQueries");repeat(setup.length()) { old.execSQL(setup.getString(it)) }
            old.execSQL("INSERT INTO import_fingerprints VALUES ('keep',123)");old.version=38
        }
        val migrated=Room.databaseBuilder(context,CaptureDatabase::class.java,name).setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).addMigrations(*CaptureDatabase.MIGRATIONS).build()
        try { assertTrue(migrated.folderImports().contains("keep"));assertTrue(migrated.folderRecordings().all().isEmpty());assertEquals(CaptureDatabase.VERSION,migrated.testSql.version)
        } finally { migrated.close();context.deleteDatabase(name) }
    }
}
