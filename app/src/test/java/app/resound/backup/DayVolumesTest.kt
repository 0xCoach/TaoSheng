package app.resound.backup

import app.resound.data.open
import app.resound.data.readSql
import app.resound.data.writeSql
import app.resound.search.EmbeddingStore
import app.resound.search.IdeaMerger
import app.resound.transcribe.checkOriginalFiles
import app.resound.transcribe.cleanupImportedAudio
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import app.resound.data.testSql
import android.app.Application
import android.content.Context
import app.resound.data.CaptureDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import okhttp3.mockwebserver.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DayVolumesTest {
    private lateinit var context: Context
    private lateinit var db: CaptureDatabase
    private lateinit var root: File
    private lateinit var remote: File
    private lateinit var disk: DirectoryVolumeStore
    private lateinit var store: VolumeStore
    private val writes = mutableListOf<String>()
    private val operations = mutableListOf<String>()
    private var fail: String? = null
    private val now = at("2026-10-24")
    private fun at(day: String) = LocalDate.parse(day).atStartOfDay(DayVolumeRows.zone).toInstant().toEpochMilli()
    private fun work() = File(root, UUID.randomUUID().toString()).apply { mkdirs() }
    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        root = File(context.cacheDir, "day-tests").apply { deleteRecursively(); mkdirs() }
        remote = File(root, "remote").apply { mkdirs() }; disk = DirectoryVolumeStore(remote)
        context.deleteDatabase("capture.db"); db = CaptureDatabase.open(context); db.testSql
        (BackupSettings.prefs + BackupSettings.stores.keys + "backup-encryption-secrets").forEach { context.getSharedPreferences(it, 0).edit().clear().commit() }
        File(context.applicationInfo.dataDir, BackupArchive.FEATURES).deleteRecursively()
        File(context.noBackupFilesDir, "backup-restore").deleteRecursively()
        store = object : VolumeStore by disk {
            override fun put(path: String, source: File) {
                if (path == fail) throw BackupFailure("模拟断网", true)
                writes += path; operations += "put $path"; disk.put(path, source)
            }
            override fun read(path: String, target: File) = disk.read(path, target).also { operations += "read $path $it" }
            override fun exists(path: String) = disk.exists(path).also { operations += "exists $path $it" }
            override fun delete(path: String) { operations += "delete $path"; disk.delete(path) }
            override fun copy(from: String, to: String) { operations += "copy $from $to"; disk.copy(from, to) }
            override fun legacy() = disk.legacy().also { operations += "legacy" }
        }
    }
    @After fun cleanup() { db.close(); root.deleteRecursively() }
    private fun add(id: Long, day: String, title: String = "hello") {
        db.testSql.execSQL("INSERT INTO ask_conversations(id,createdAt,title) VALUES(?,?,?)", arrayOf(id, at(day), title))
    }
    private fun sync(time: Long = now, pass: String? = null) = DayVolumes.sync(context, db, store, work(), pass, time)
    private fun state(pass: String? = null) = DayVolumes.readState(store, work(), pass)!!
    private fun restore(pass: String? = null): File = File(root, "verified-${UUID.randomUUID()}").also {
        DayVolumes.restore(context, store, work(), it, pass, null)
    }
    private fun update(id: Long) = db.testSql.execSQL("UPDATE ask_conversations SET title=title||' changed' WHERE id=?", arrayOf(id))

    @Test fun incrementalBackupAcrossRetainedDays() {
        var previous = 0
        var stamp = now
        val first = LocalDate.parse("2020-01-01")
        // 卡 266：增量备份只该处理改动的那天。用确定的工作量判定，而不是毫秒：从库里导出的行、对目的端的
        // 每一次读写删，都必须与已保留天数无关。状态清单本身逐日列出全部日卷（格式 39，见卡 266 交付说明），
        // 读、写、压缩它的耗时按设计随天数线性增长，机器越慢这部分越多，固定毫秒余量会在慢机器上时好时坏。
        var reference: List<List<String>>? = null
        for (days in listOf(30,180,365)) {
            for (index in previous until days) add(index + 1L, first.plusDays(index.toLong()).toString())
            previous = days
            sync(++stamp)
            val elapsed = mutableListOf<Double>()
            val scopes = mutableListOf<List<String>>()
            repeat(5) {
                writes.clear(); operations.clear()
                update(1)
                val work = work()
                val begin = System.nanoTime()
                DayVolumes.sync(context, db, store, work, null, ++stamp)
                elapsed += (System.nanoTime()-begin)/1e6
                assertEquals(listOf("days/resound-day-2020-01-01.zip"), writes.filter { it.startsWith("days/") })
                val exported = File(work, "rows").listFiles().orEmpty().sortedBy { it.name }.map { "rows ${it.name} ${it.readLines().size}" }
                scopes += exported + operations.map { it.replace(Regex("[.]previous-[0-9a-f]+"), ".previous-*") }
            }
            println("VOLUME266 $days ${elapsed.sorted()[2]} 1")
            if (reference == null) reference = scopes else assertEquals("已保留 $days 天", reference, scopes)
        }
    }

    @Test fun rowsHaveTheVersion46CanonicalBytes() {
        val title = "合成\n引号\"和反斜线\\"
        add(2, "2024-11-05", title)
        add(1, "2024-11-05", "")
        val day = "2024-11-05"
        val expected = listOf(1L to "", 2L to title).joinToString("", postfix = "") { (id, text) ->
            val values = JSONObject().put("id", id).put("createdAt", at(day)).put("title", text)
            DayVolumeRows.canonical(JSONObject().put("table", "ask_conversations").put("values", values)) + "\n"
        }
        sync()
        val dir = File(work(), "payload")
        DayVolumes.unzip(File(remote, "days/resound-day-$day.zip"), dir) { it == "rows.jsonl" }
        assertArrayEquals(expected.toByteArray(), File(dir, "rows.jsonl").readBytes())
    }

    @Test fun movedReplacedAndDeletedRowsMatchIndependentFullBackup() {
        add(1, "2020-05-01", "旧")
        add(2, "2021-06-02", "移除")
        add(3, "2022-07-03", "保留")
        sync()
        db.testSql.execSQL("INSERT OR REPLACE INTO ask_conversations(id,createdAt,title) VALUES(1,?,?)",
            arrayOf(at("2024-11-05"), "换行\n引号\""))
        db.testSql.execSQL("DELETE FROM ask_conversations WHERE id=2")
        update(3)
        sync(now + 1000)
        val incremental = restore()
        val independent = DirectoryVolumeStore(work())
        DayVolumes.sync(context, db, independent, work(), null, now + 1000)
        val full = File(work(), "verified")
        DayVolumes.restore(context, independent, work(), full, null, null)
        fun rows(dir: File) = DayVolumeRows.write(File(dir, BackupArchive.DATABASE),
            File(work(), "rows")).second.mapValues { it.value.readText() }
        val expected = rows(full)
        assertEquals(setOf("state", "2022-07-03", "2024-11-05"), expected.keys)
        assertEquals(expected, rows(incremental))
    }

    private fun compareWithFull() {
        val incremental = restore()
        val independent = DirectoryVolumeStore(work())
        DayVolumes.sync(context, db, independent, work(), null)
        val full = File(work(), "verified")
        DayVolumes.restore(context, independent, work(), full, null, null)
        fun rows(dir: File) = DayVolumeRows.write(File(dir, BackupArchive.DATABASE), File(work(), "rows"))
            .second.mapValues { it.value.readLines() }
        assertEquals(rows(full), rows(incremental))
    }

    @Test fun addedExportColumnInvalidatesEveryTarget() {
        val sql = db.testSql
        sql.execSQL("DROP TABLE ask_conversations")
        sql.execSQL("CREATE TABLE ask_conversations(id INTEGER PRIMARY KEY, createdAt INTEGER NOT NULL)")
        sql.execSQL("INSERT INTO ask_conversations VALUES(1,?)", arrayOf(at("2020-05-01")))
        sync()
        val another = DirectoryVolumeStore(work())
        DayVolumes.sync(context, db, another, work(), null)
        sql.execSQL("ALTER TABLE ask_conversations ADD COLUMN title TEXT NOT NULL DEFAULT ''")
        update(1)
        sync()
        sql.query("SELECT COUNT(*) FROM volume_checkpoints").use { it.moveToFirst(); assertEquals(1,it.getInt(0)) }
        compareWithFull()
        update(1)
        sync()
        compareWithFull()
    }

    @Test fun rebuiltTableAndMissingTriggerRecoverPreviouslyMissedEdits() {
        add(1, "2020-05-01")
        sync()
        val sql = db.testSql
        sql.execSQL("CREATE TABLE rebuilt(id INTEGER PRIMARY KEY,createdAt INTEGER NOT NULL,title TEXT NOT NULL)")
        sql.execSQL("INSERT INTO rebuilt SELECT id,createdAt,title FROM ask_conversations")
        sql.execSQL("DROP TABLE ask_conversations")
        sql.execSQL("ALTER TABLE rebuilt RENAME TO ask_conversations")
        update(1)
        sync()
        compareWithFull()
        sql.execSQL("DROP TRIGGER volume_ask_conversations_UPDATE")
        update(1)
        sync()
        compareWithFull()
    }

    @Test fun triggerUpgradeKeepsCheckpointsAndTracksUpdateReplaceAcrossDays() {
        add(1, "2020-05-01")
        add(2, "2021-06-02")
        add(3, "2022-07-03")
        sync()
        DayVolumes.sync(context, db, DirectoryVolumeStore(work()), work(), null)
        val sql = db.testSql
        sql.execSQL("UPDATE volume_structure SET triggers=substr(triggers,3)")
        sql.execSQL("UPDATE OR REPLACE ask_conversations SET id=2,createdAt=? WHERE id=1", arrayOf(at("2024-11-05")))
        writes.clear()
        sync(now + 1000)
        assertEquals(listOf("days/resound-day-2024-11-05.zip"), writes.filter { it.startsWith("days/") })
        sql.query("SELECT COUNT(*) FROM volume_checkpoints").use { it.moveToFirst(); assertEquals(2, it.getInt(0)) }
        compareWithFull()
    }

    @Test fun trackedTablesCoverEveryExportedColumnAndOperation() {
        sync()
        assertEquals(CaptureDatabase.VERSION, db.testSql.version)
        for (table in DayVolumeRows.dated.keys + DayVolumeRows.global) {
            val exported = db.testSql.query("PRAGMA table_info(`$table`)").use { c ->
                buildSet { while (c.moveToNext()) add(c.getString(1)) }
            } - if (table == "segments") setOf("localAudio") else emptySet()
            for (op in listOf("INSERT","DELETE","UPDATE")) {
                db.testSql.query("SELECT sql FROM sqlite_master WHERE tbl_name='$table' AND type='trigger' AND name='volume_${table}_$op'").use {
                    assertTrue("$table $op", it.moveToFirst())
                    if (op == "UPDATE") {
                        val columns = it.getString(0).substringAfter("BEFORE UPDATE OF ").substringBefore(" ON ")
                            .split(",").map { name -> name.trim().trim('`') }.toSet()
                        assertEquals(table, exported, columns)
                    }
                }
            }
        }
    }

    @Test fun schema46ReaderCanInsertAllExportedFields() {
        db.testSql.execSQL("""INSERT INTO import_records(id,pendingId,fileName,kind,startAt,endAt,byChannel,status,
            ingestComplete,revision,summaryRequested,speakersReady,importedAt,startEstimated,deviceRecording)
            VALUES (1,'file','合成','Normal',$now,$now+1000,0,'Done',1,1,0,1,$now,1,0),
                   (2,'slice','切片','Normal',$now,$now+1000,0,'Done',1,1,0,1,$now,0,1)""")
        db.testSql.execSQL("INSERT INTO import_fingerprints(fingerprint,seenAt,importRecordId) VALUES ('test',$now,1)")
        db.testSql.execSQL("""INSERT INTO topics(id,kind,status,createdAt,revision,quietOverride,retainedItemIds,starred,sources)
            VALUES (1,'Normal','Ended',$now,1,0,'[]',0,',1,')""")
        sync()
        val state = state()
        assertEquals(46, state.manifest.getInt("schema"))
        assertEquals(46, state.days.getJSONObject(0).getInt("schema"))
        val old = JSONObject(File("../shared/schemas/app.resound.data.CaptureDatabase/46.json").readText())
            .getJSONObject("database").getJSONArray("entities")
        val entities = (0 until old.length()).map(old::getJSONObject).associateBy { it.getString("tableName") }
        for (table in DayVolumeRows.dated.keys + DayVolumeRows.global) {
            // 只有 51 版状态卷允许写匿名参照。空库仍支持旧读取器。
            if (table == "voiceprint_others") {
                assertFalse(File(state.directory, "rows.jsonl").readText().contains(table))
                continue
            }
            val fields = entities.getValue(table).getJSONArray("fields")
            val expected = (0 until fields.length()).associate { i ->
                val f = fields.getJSONObject(i)
                f.getString("columnName") to f.getString("affinity")
            }
            val current = db.testSql.query("PRAGMA table_info(`$table`)").use { c ->
                buildMap { while (c.moveToNext()) if (DayVolumeRows.inRowValues(table,c.getString(1))) put(c.getString(1),c.getString(2)) }
            }
            assertEquals(table,expected,current)
        }
        val dir = File(work(), "payload")
        DayVolumes.unzip(File(remote, state.days.getJSONObject(0).getString("path")), dir) { it == "rows.jsonl" }
        val rows = listOf(state.directory, dir).flatMap { File(it, "rows.jsonl").readLines() }
        // 用旧表实际插入导出的 values。51 版另识别 importedAt，两版都不认识本卡的行外字段。
        for (version in listOf(46, 51)) android.database.sqlite.SQLiteDatabase.create(null).use { legacy ->
            val schema = JSONObject(File("../shared/schemas/app.resound.data.CaptureDatabase/$version.json").readText())
                .getJSONObject("database").getJSONArray("entities")
            val tables = (0 until schema.length()).map(schema::getJSONObject).associateBy { it.getString("tableName") }
            for (table in listOf("import_records", "import_fingerprints", "topics")) {
                legacy.execSQL(tables.getValue(table).getString("createSql").replace("\${TABLE_NAME}", table))
            }
            for (line in rows) {
                val row = JSONObject(line)
                val table = row.getString("table")
                val values = row.getJSONObject("values")
                if (version == 51 && table == "import_records") values.put("importedAt", row.getLong("importedAt"))
                val keys = values.keys().asSequence().toList()
                val args = keys.map { values.get(it).takeUnless { value -> value == JSONObject.NULL } }.toTypedArray()
                legacy.execSQL("INSERT INTO `$table` (${keys.joinToString { "`$it`" }}) VALUES (${keys.joinToString { "?" }})", args)
            }
            for ((table, count) in mapOf("import_records" to 2L, "import_fingerprints" to 1L, "topics" to 1L))
                assertEquals(count, android.database.DatabaseUtils.queryNumEntries(legacy, table))
        }
        val restored = CaptureDatabase.open(context, File(restore(), BackupArchive.DATABASE).path)
        try {
            runBlocking {
                assertTrue(restored.imports().get(1)!!.startEstimated)
                assertTrue(restored.imports().get(2)!!.deviceRecording)
                assertEquals(1L, restored.folderImports().existingRecord("test"))
                assertEquals(",1,", restored.topics().get(1)!!.row.sources)
            }
        } finally { restored.close() }
    }

    @Test fun anonymousReferencesSurviveSnapshotAndIncrementalStateChanges() = runBlocking {
        db.capture().segment(app.resound.data.SegmentEntity(1, now, now + 3000, "mic", "fixture", 1, "Done"))
        sync()
        val vector = app.resound.voiceprint.VoiceprintMath.encode(FloatArray(192) { 1f })
        db.voiceprint().saveOther(app.resound.data.VoiceprintOtherEntity(1, "tag:0", 1, "manual", now, now, vector))
        val snapshot = File(work(), "copy.db")
        BackupArchive.snapshot(db, snapshot)
        sync()
        assertEquals(51, state().manifest.getInt("schema"))
        assertEquals(46, state().days.getJSONObject(0).getInt("schema"))
        for (file in listOf(snapshot, File(restore(), BackupArchive.DATABASE))) {
            val room = CaptureDatabase.open(context, file.path)
            try { assertArrayEquals(vector, room.voiceprint().recentOthers("manual", null, 12).single().vector) }
            finally { room.close() }
        }
        db.voiceprint().clearOthers()
        sync()
        assertEquals(46, state().manifest.getInt("schema"))
        val room = CaptureDatabase.open(context, File(restore(), BackupArchive.DATABASE).path)
        try { assertTrue(room.voiceprint().recentOthers("manual", null, 12).isEmpty()) }
        finally { room.close() }
    }

    @Test fun stableRowsAndBeijingBoundary() {
        add(2, "2026-10-24"); add(1, "2026-10-21")
        fun hashes(): Map<String, String> {
            val dir = work(); val file = File(dir, "copy.db"); BackupArchive.snapshot(db, file)
            return DayVolumeRows.write(file, File(dir, "rows")).second.mapValues { BackupArchive.sha(it.value) }
        }
        val original = hashes(); assertEquals(original, hashes()); update(1)
        val changed = hashes(); assertNotEquals(original["2026-10-21"], changed["2026-10-21"])
        assertEquals(original["2026-10-24"], changed["2026-10-24"])
        assertEquals("2026-10-23", DayVolumeRows.day(now - 1)); assertEquals("2026-10-24", DayVolumeRows.day(now))
    }
    @Test fun firstAllThenTodayThenOldEditAndTodayWithoutLocalBaseline() {
        add(1, "2026-10-21"); add(2, "2026-10-24"); assertEquals(2, sync().days)
        assertEquals(2, writes.count { it.startsWith("days/") })
        writes.clear(); update(2); val summary = sync()
        assertEquals(listOf("days/resound-day-2026-10-24.zip", "resound-state.zip"), writes)
        assertEquals(writes.sumOf { File(remote, it).length() }, summary.lastUploadBytes)
        writes.clear(); update(1); update(2); sync()
        assertEquals(2, writes.count { it.startsWith("days/") }); assertEquals("resound-state.zip", writes.last())
        writes.clear(); sync(); assertEquals(listOf("resound-state.zip"), writes)
    }
    @Test fun missingManifestRetransmitsAllDays() {
        val feature = File(context.applicationInfo.dataDir, BackupArchive.FEATURES + "b".repeat(64)).apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(4, 5, 6)) }
        add(1, "2026-10-21"); add(2, "2026-10-24"); sync()
        assertTrue(feature.exists())
        File(remote, "resound-state.zip").delete(); writes.clear(); sync()
        assertEquals(2, writes.count { it.startsWith("days/") }); assertEquals(2, state().summary().days)
        // 声纹特征按天打包（坚果云限流），清单丢失时和日分卷一样重传，只有一个包
        assertEquals(1, writes.count { it.startsWith("features/resound-features-") })
    }
    @Test fun interruptionAfterOverwriteKeepsOldManifestRestorableAndRetryCommits() {
        add(1, "2026-10-21", "before"); add(2, "2026-10-24"); sync(); sync() // 已有上一轮清理记录
        val previous = File(remote, "resound-state.zip").readBytes()
        update(1); update(2); fail = "days/resound-day-2026-10-24.zip"
        assertTrue(runCatching { sync() }.isFailure)
        assertArrayEquals(previous, File(remote, "resound-state.zip").readBytes())
        assertTrue(runCatching { sync() }.isFailure) // 连续两次中断不能覆盖第一次留下的旧内容
        val restored = CaptureDatabase.open(context, File(restore(), BackupArchive.DATABASE).path)
        try { restored.testSql.query("SELECT title FROM ask_conversations WHERE id=1").use { assertTrue(it.moveToFirst()); assertEquals("before", it.getString(0)) } }
        finally { restored.close() }
        fail = null; sync(); assertFalse(File(remote, "days").listFiles()!!.any { it.name.startsWith(".previous-") })
    }
    @Test fun restoresRowsFtsFeaturesAndOmitsEmbeddings() = runBlocking {
        db.capture().segment(app.resound.data.SegmentEntity(1, now, now + 1000, "mic", "/old/audio.ogg", 100, "Done"))
        db.transcribe().insertLines(listOf(app.resound.data.TranscriptLineEntity(segmentId = 1, startAt = now, endAt = now + 1000, text = "hello world", speakerTag = null)))
        db.imports().insert(app.resound.importer.ImportRecordRow(pendingId="volume-import",fileName="合成录音",kind="Normal",
            startAt=now,endAt=now+1000,byChannel=false,importedAt=now+86400000))
        db.testSql.execSQL("""INSERT INTO memory_items(id,category,content,status,createdAt,attributionUncertain)
            VALUES(1,'决定','周末复盘','Pending',?,1)""", arrayOf(now))
        db.testSql.execSQL("""INSERT INTO memory_events(id,startAt,endAt,scene,title,summary,pointsJson,peopleJson,
            important,createdAt,model,strategy) VALUES(1,?,?,'工作','事件','','[]','[]',0,?,'fixture','merge:custom')""",
            arrayOf(now, now + 1000, now))
        val snapshot = File(work(), "copy.db")
        BackupArchive.snapshot(db, snapshot)
        val (_, volumes) = DayVolumeRows.write(snapshot, File(snapshot.parentFile, "rows"))
        val event = volumes.getValue(DayVolumeRows.day(now)).readLines().map(::JSONObject)
            .single { it.getString("table") == "memory_events" }
        assertEquals("merge:custom", event.getString("strategy"))
        assertFalse(event.getJSONObject("values").has("strategy"))
        val feature = File(context.applicationInfo.dataDir, BackupArchive.FEATURES + "a".repeat(64)).apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1, 2, 3)) }
        // 自定义技能和改过的要求也在备份里（原卡 031 的整包往返测试移到这里）
        val skill = File(context.filesDir, "skills/mine/my_meeting/prompt.md").apply { parentFile!!.mkdirs(); writeText("自定义要求") }
        sync(); val saved = restore()
        assertArrayEquals(feature.readBytes(), File(saved, BackupArchive.FEATURES + feature.name).readBytes())
        assertEquals("自定义要求", File(saved, "files/skills/mine/my_meeting/prompt.md").readText()); skill.delete()
        val room = CaptureDatabase.open(context, File(saved, BackupArchive.DATABASE).path)
        try {
            val sql = room.testSql
            assertTrue(room.memory().itemIncludingDeleted(1)!!.attributionUncertain)
            assertEquals("merge:custom", room.memory().event(1)?.strategy)
            assertEquals(now+86400000,room.imports().byPending("volume-import")?.importedAt)
            sql.query("SELECT text FROM transcript_lines").use { assertTrue(it.moveToFirst()); assertEquals("hello world", it.getString(0)) }
            sql.query("SELECT rowid FROM lines_fts WHERE lines_fts MATCH 'hello'").use { assertTrue(it.moveToFirst()) }
            for ((table, word) in listOf("events_fts" to "事件", "items_fts" to "复盘")) {
                sql.query("SELECT rowid FROM $table WHERE $table MATCH '$word'").use {
                    assertTrue(it.moveToFirst()); assertEquals(1L, it.getLong(0)); assertFalse(it.moveToNext())
                }
            }
            sql.query("SELECT COUNT(*) FROM embeddings").use { it.moveToFirst(); assertEquals(0, it.getInt(0)) }
            sql.query("PRAGMA integrity_check").use { it.moveToFirst(); assertEquals("ok", it.getString(0)) }
        } finally { room.close() }
        writes.clear(); sync(); assertFalse(writes.any { it.startsWith("features/") })
    }
    @Test fun oldMissingColumnDefaultsAndFutureVersionRefused() {
        val state = File(root, "state.jsonl").apply { writeText("") }
        val rows = File(root, "old.jsonl").apply { writeText("""{"table":"segments","values":{"id":1,"startAt":0,"endAt":1,"sourceId":"mic","path":"old","sizeBytes":0,"status":"Done"}}
{"table":"memory_events","values":{"id":1,"startAt":0,"endAt":1,"scene":"独白","title":"旧事件","summary":"摘要","pointsJson":"[]","peopleJson":"[]","important":1,"createdAt":0,"model":"test"}}
{"table":"memory_items","values":{"id":1,"eventId":1,"category":"灵感","content":"旧灵感","status":"Pending","createdAt":0}}
""") }
        val target = File(root, "old.db")
        DayVolumeRows.rebuild(context, target, 1, state, listOf(rows))
        val room = CaptureDatabase.open(context, target.path)
        try {
            room.testSql.query("SELECT starred,starredAt,important,strategy FROM memory_events").use {
                assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0)); assertTrue(it.isNull(1)); assertEquals(1, it.getInt(2))
                assertTrue(it.isNull(3))
            }
            room.testSql.query("SELECT attempts,playbackMillis FROM segments").use { it.moveToFirst(); assertEquals(0, it.getInt(0)); assertEquals(0, it.getInt(1)) }
            room.testSql.query("SELECT content,mergedInto,noMerge,attributionUncertain FROM memory_items").use {
                assertTrue(it.moveToFirst()); assertEquals("旧灵感", it.getString(0)); assertEquals(0, it.getInt(3)); assertTrue(it.isNull(1)); assertEquals(0, it.getInt(2))
            }
        }
        finally { room.close() }
        val error = runCatching { DayVolumeRows.rebuild(context, File(root, "future.db"), 999, state, listOf(rows)) }.exceptionOrNull()
        assertEquals("备份数据库版本比 App 新，请先升级 App", error!!.message)
    }
    @Test fun secretsAndTypedSettingsMergePreserveMissingKeysAndExcludePassphrase() {
        context.getSharedPreferences("digest-secrets", 0).edit().putString("model", "fake-cipher").commit()
        context.getSharedPreferences("transcribe", 0).edit().putString("encryptedKey", "fake-cipher").putString("endpoint", "https://example.invalid").commit()
        context.getSharedPreferences("backup-encryption-secrets", 0).edit().putString("passphrase", "never-export").commit()
        context.getSharedPreferences("backup", 0).edit().putBoolean("enabled", true).putString("account", "test@example.invalid").commit()
        val config = work(); BackupSettings.capture(context, config) { store, key -> "$store/$key/test-only" }
        assertFalse(File(config, "settings.json").readText().contains("encryptedKey"))
        assertFalse(File(config, "secrets.json").readText().contains("never-export"))
        val keys = mutableMapOf("digest-secrets/model" to "local", "push-secrets/existing" to "keep")
        context.getSharedPreferences("ui", 0).edit().putString("only-on-phone", "keep").commit()
        BackupSettings.apply(context, config) { store, key, value -> keys["$store/$key"] = value }
        assertEquals("digest-secrets/model/test-only", keys["digest-secrets/model"])
        assertEquals("keep", keys["push-secrets/existing"])
        assertEquals("keep", context.getSharedPreferences("ui", 0).getString("only-on-phone", null))
        assertTrue(context.getSharedPreferences("backup", 0).getBoolean("enabled", false))
    }
    @Test fun unencryptedSummaryIncludesSecretsAndDeletingDayRemovesRemote() {
        add(1, "2026-10-21"); add(2, "2026-10-24"); val summary = sync()
        assertTrue(summary.includesSecrets); assertFalse(summary.encrypted)
        db.testSql.execSQL("DELETE FROM ask_conversations WHERE id=1")
        store = object : VolumeStore by disk {
            override fun delete(path: String) { if (path == "days/resound-day-2026-10-21.zip") throw BackupFailure("模拟删除失败"); disk.delete(path) }
        }
        assertTrue(runCatching { sync() }.isFailure)
        assertTrue(File(remote, "days/resound-day-2026-10-21.zip").exists())
        store = disk; sync()
        assertFalse(File(remote, "days/resound-day-2026-10-21.zip").exists()); assertEquals(1, state().summary().days)
    }
    @Test fun exportBundleRestoresWithoutFilenameOrLocalBaseline() {
        add(1, "2026-10-24")
        val bundle = File(root, "arbitrary-name"); DayVolumes.export(context, db, work(), bundle, "test-only")
        assertTrue(DayVolumes.isBundle(bundle))
        var restarted = false
        BackupRestore.restoreFile(context, bundle, db, suppliedPassphrase = "test-only", closeDatabase = db::close, restartProcess = { restarted = true })
        assertTrue(restarted); assertTrue(File(context.noBackupFilesDir, "before-restore").listFiles()!!.isNotEmpty())
        BackupRestore.applyPending(context)
        val restored = CaptureDatabase.open(context)
        try { restored.testSql.query("SELECT COUNT(*) FROM ask_conversations").use { it.moveToFirst(); assertEquals(1, it.getInt(0)) } }
        finally { restored.close() }
    }

    @Test fun restoredAudioChecksAndSearchCatchUpCanRunTogether() = runBlocking {
        db.writeSql("""WITH RECURSIVE seq(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM seq WHERE i<550)
            INSERT INTO segments(id,startAt,endAt,sourceId,path,sizeBytes,status,attempts,firstFailedAt,localAudio)
            SELECT i,$now+i*3000,$now+i*3000+2500,'import','/missing/synthetic/'||i||'.ogg',100,'Failed',1,$now,1 FROM seq""")
        db.writeSql("""INSERT INTO memory_events(id,startAt,endAt,scene,title,summary,pointsJson,peopleJson,important,createdAt,model)
            SELECT id,startAt,endAt,'独白','事件'||id,'摘要','[]','[]',0,startAt,'test' FROM segments WHERE id<=70""")
        db.writeSql("""INSERT INTO memory_items(id,eventId,category,content,status,createdAt)
            SELECT id,id,'灵感','想法'||id,'Pending',createdAt FROM memory_events""")
        val bundle = File(root, "imported.zip")
        DayVolumes.export(context, db, work(), bundle, null)
        db.writeSql("DELETE FROM segments")
        BackupRestore.restoreFile(context, bundle, db, closeDatabase = db::close, restartProcess = {})
        BackupRestore.applyPending(context)
        db = CaptureDatabase.open(context)
        suspend fun count(rows: String) = db.readSql("SELECT COUNT(*) FROM $rows") { check(it.step()); it.getInt(0) }
        assertEquals(550, count("segments WHERE localAudio=0"))
        val audio = async(Dispatchers.IO) {
            checkOriginalFiles(db.transcribe())
            cleanupImportedAudio(db.transcribe(), now)
        }
        val store = EmbeddingStore(db)
        for (size in listOf(64, 64, 12)) {
            val page = store.page("test")
            assertEquals(size, page.documents.size)
            // 用相同向量验证跨批合并，不依赖网络或模型文件。
            IdeaMerger(db).commit("test", page.documents.map { it to floatArrayOf(1f, 0f) })
            store.advance("test", page.next)
        }
        audio.await()
        assertFalse(store.hasPending("test"))
        assertEquals(550, count("segments WHERE localAudio=-1 AND status='Failed'"))
        assertEquals(140, count("embeddings"))
        assertEquals(1, count("memory_items WHERE mergedInto IS NULL"))
        assertEquals(70, count("events_fts"))
        assertEquals("ok", db.readSql("PRAGMA integrity_check") { check(it.step()); it.getText(0) })
    }

    @Test fun cleanupWaitsSevenDaysOfSuccessfulFormatAndKeepsUnrelatedFiles() {
        add(1, "2020-01-01") // 数据很老不代表新格式已经稳定运行 7 天。
        val old = File(remote, "resound-2026-01-01-0310.zip").apply { writeText("legacy") }
        val unrelated = File(remote, "notes.zip").apply { writeText("keep") }
        val chinese = File(remote, "回响-2026-01-01-0310.zip").apply { writeText("keep") }
        sync(); assertTrue(old.exists()); sync(now + 6 * 86400000L); assertTrue(old.exists())
        sync(now + 7 * 86400000L); assertFalse(old.exists()); assertTrue(unrelated.exists()); assertTrue(chinese.exists())
        assertTrue(File(remote, "days/resound-day-2020-01-01.zip").exists())
    }
    @Test fun wrongPassphraseAndTamperedVolumeNeverStageReplacement() {
        add(1, "2026-10-24"); sync(pass = "test-only")
        assertTrue(runCatching { restore("wrong") }.isFailure)
        File(remote, "days/resound-day-2026-10-24.zip.enc").appendText("bad")
        assertTrue(runCatching { restore("test-only") }.isFailure)
        assertEquals(CaptureDatabase.VERSION, db.testSql.version); assertFalse(File(context.noBackupFilesDir, "backup-restore").exists())
    }
    @Test fun newPhoneCanSelectEncryptedFolderBeforeSupplyingPassphrase() = runBlocking {
        add(1, "2026-10-24"); sync(pass = "test-only")
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context, androidx.work.Configuration.Builder().build())
        val files = LocalBackupFiles(context, { androidx.documentfile.provider.DocumentFile.fromFile(remote) }, {}, persisted = { true })
        val passphrases = object : BackupPassphrases {
            override fun has() = false
            override fun read() = ""
            override fun write(value: String?) = Unit
        }
        var restarted = false
        val repository = AndroidBackupRepository(context, db, passphrases = passphrases, localFiles = files, restartProcess = { restarted = true })
        repository.setLocalFolder(android.net.Uri.parse("content://test/new-phone"))
        assertNotNull(repository.local.value.folder); assertNull(repository.local.value.lastError)
        assertTrue(repository.restoreAllFromLocal("test-only").isSuccess); assertTrue(restarted)
        BackupScheduler(context).cancel()
    }
    @Test fun mockWebDavUsesAtomicMoveAndServerSideRecoveryCopy() {
        val objects = mutableMapOf<String, ByteArray>(); val methods = mutableListOf<String>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(r: RecordedRequest): MockResponse = synchronized(objects) {
                methods += r.method!!
                val path = r.requestUrl!!.encodedPath
                when (r.method) {
                    "PROPFIND" -> MockResponse().setResponseCode(207).setBody("<d:multistatus xmlns:d='DAV:'/>")
                    "PUT" -> { objects[path] = r.body.readByteArray(); MockResponse().setResponseCode(201) }
                    "MOVE", "COPY" -> { objects[java.net.URI(r.getHeader("Destination")!!).rawPath] = objects.getValue(path)
                        if (r.method == "MOVE") objects.remove(path); MockResponse().setResponseCode(201) }
                    "GET" -> objects[path]?.let { MockResponse().setBody(okio.Buffer().write(it)) } ?: MockResponse().setResponseCode(404)
                    "HEAD" -> MockResponse().setResponseCode(if (path in objects) 200 else 404)
                    "DELETE" -> { objects.remove(path); MockResponse().setResponseCode(204) }
                    else -> MockResponse().setResponseCode(405)
                }
            }
        }
        server.start()
        try {
            store = WebDavClient(BackupConfig(server.url("/dav/").toString()), "回响", "test", "test").volumes()
            add(1, "2026-10-24"); sync(); update(1); sync()
            assertTrue("COPY" in methods); assertTrue("MOVE" in methods); assertEquals(1, state().summary().days)
            assertTrue(File(restore(), BackupArchive.DATABASE).isFile)
        } finally { server.shutdown() }
    }
    @Test fun usageV2BelongsToDayAndRestoresBothPurposes() = runBlocking {
        db.memory().addUsage("2026-10-24", 10, 2, app.resound.usage.UsagePurpose.Digest)
        db.memory().addUsage("2026-10-24", 20, 3, app.resound.usage.UsagePurpose.Ask)
        db.memory().addUsage("2026-10-23", 7, 1)
        assertEquals(2, sync().days)
        val current = state()
        assertFalse(File(current.directory, "rows.jsonl").readText().contains("llm_usage"))
        val dayDir = File(root, "usage-day")
        DayVolumes.unzip(File(remote, "days/resound-day-2026-10-24.zip"), dayDir) { it == "rows.jsonl" }
        val text = File(dayDir, "rows.jsonl").readText()
        assertTrue(text.contains("llm_usage_v2")); assertFalse(text.contains("2026-10-23"))
        val room = CaptureDatabase.open(context, File(restore(), BackupArchive.DATABASE).path)
        try {
            val repo = app.resound.usage.RoomUsageRepository(room.memory(), room.transcribe(), context.getSharedPreferences("usage", 0))
            val rows = repo.llm(LocalDate.parse("2026-10-23").toKotlinLocalDate(), LocalDate.parse("2026-10-24").toKotlinLocalDate()).first()
            assertEquals(3, rows.size); assertEquals(37L, rows.sumOf { it.promptTokens })
            assertEquals(setOf(app.resound.usage.UsagePurpose.Digest, app.resound.usage.UsagePurpose.Ask, app.resound.usage.UsagePurpose.Other), rows.map { it.purpose }.toSet())
        } finally { room.close() }
    }

    @Test fun oldUsageVolumeRestoresAsOtherAlongsideNewPurpose() = runBlocking {
        val state = File(root, "usage-state.jsonl").apply { writeText("") }
        val rows = File(root, "usage-old.jsonl").apply { writeText("""{"table":"llm_usage","values":{"day":"2026-10-24","promptTokens":12,"completionTokens":3,"calls":2}}
{"table":"llm_usage_v2","values":{"day":"2026-10-24","purpose":"Ask","promptTokens":20,"completionTokens":4,"calls":1}}
""") }
        val target = File(root, "usage-old.db")
        DayVolumeRows.rebuild(context, target, 14, state, listOf(rows))
        val room = CaptureDatabase.open(context, target.path)
        try {
            val usage = room.memory().usageByPurpose("2026-10-24", "2026-10-24").first()
            val other = usage.single { it.purpose == "Other" }
            assertEquals(12L, other.promptTokens); assertEquals(3L, other.completionTokens); assertEquals(2, other.calls)
            assertEquals(32L, room.memory().observeUsage().first().single().promptTokens)
        } finally { room.close() }
    }

}
