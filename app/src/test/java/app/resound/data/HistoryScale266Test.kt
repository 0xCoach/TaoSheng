package app.resound.data

import app.resound.ask.AskCatalog267Test
import app.resound.ask.core.AskRange
import app.resound.ask.sources.SourceDatabase
import app.resound.capture.recordingCoverage
import app.resound.importer.imports
import app.resound.voiceprint.people
import app.resound.ask.AskTools
import app.resound.search.ExpandedSearchRequest
import app.resound.search.ExpandedSearchRules
import app.resound.search.SearchSource
import app.resound.transcribe.OriginalAudioIndex
import android.database.DatabaseUtils
import android.app.Application
import android.database.sqlite.SQLiteDatabase
import app.resound.backup.DayVolumeRows
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class HistoryScale266Test {
    private val catalog by lazy {
        val process = ProcessBuilder("python3", "../tools/dao_queries.py").redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { output }
        val rows = JSONArray(output)
        (0 until rows.length()).map(rows::getJSONObject)
    }

    private var baseline = false
    private val version get() = if (baseline) 46 else CaptureDatabase.VERSION
    private val schema by lazy { JSONObject(File("../shared/schemas/app.resound.data.CaptureDatabase/$version.json").readText())
        .getJSONObject("database").getJSONArray("entities") }
    // 合成工作量；本机可用独立配置覆盖，不引用真实备份或用户数据。
    private val density = mapOf("segments" to 1000, "transcript_lines" to 2800, "screen_events" to 5800,
        "heartbeats" to 1300, "asr_attempts" to 900, "env_sounds" to 900, "battery" to 100,
        "app_power" to 100, "location_points" to 100, "memory_events" to 24, "memory_items" to 24,
        "playback_rows" to 48, "nights" to 1, "night_events" to 12, "night_clips" to 6,
        "night_feedback" to 2, "llm_usage_v2" to 1, "voiceprint_samples" to 1)
    private val day = 86_400_000L
    private fun create(db: SQLiteDatabase) {
        for (i in 0 until schema.length()) {
            val entity = schema.getJSONObject(i)
            val table = entity.getString("tableName")
            db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
            entity.optJSONArray("indices")?.let { indices ->
                for (j in 0 until indices.length()) db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
            }
        }
    }

    private fun seed(db: SQLiteDatabase, from: Int, until: Int) {
        db.beginTransaction()
        try {
            val workload = if (baseline) density else mapOf("import_records" to 100) + density
            workload.forEach { (table, perDay) ->
                val fields = mutableMapOf<String, String>()
                val at = "(n * $day / $perDay)"
                db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(1)
                        fields[name] = when (name) {
                            "id", "segmentId" -> if (table == "transcript_lines" && name == "segmentId")
                                "(n * ${density.getValue("segments")} / $perDay + 1)" else "n+1"
                            "day","date" -> "date(n / $perDay * 86400, 'unixepoch')"
                            "nightId" -> "n / $perDay + 1"
                            "pendingId" -> "'record-' || n"
                            "deviceRecording" -> "n % 2"
                            "ingestComplete", "speakersReady" -> "1"
                            "importRecordId" -> if (!baseline && table == "segments")
                                "CASE WHEN n % 10 = 0 THEN n / 10 + 1 END" else "NULL"
                            "eventId" -> if (table == "night_feedback") "n+1" else if (cursor.getInt(3) == 0) "NULL" else "0"
                            "start","fromAt","lastSeenAt" -> at
                            "end","untilAt" -> "$at+1000"
                            "path" -> "'synthetic/' || n"
                            "startAt", "at", "createdAt", "intervalStart", "completedAt", "digestedAt", "voiceprintProcessedAt" -> at
                            "endAt" -> "$at + 1000"
                            "sourceId" -> "'mic'"
                            "localAudio" -> "-1"
                            "text" -> "'合成'"
                            "status" -> "'Done'"
                            else -> when {
                                cursor.getInt(3) == 0 -> "NULL"
                                cursor.getString(2) == "TEXT" -> "''"
                                cursor.getString(2) == "BLOB" -> "X'0001'"
                                else -> "0"
                            }
                        }
                    }
                }
                db.execSQL("""WITH RECURSIVE seq(n) AS (SELECT ${from * perDay} UNION ALL
                    SELECT n+1 FROM seq WHERE n+1 < ${until * perDay})
                    INSERT INTO $table (${fields.keys.joinToString()}) SELECT ${fields.values.joinToString()} FROM seq""")
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    private val original by lazy { JSONObject(File("src/test/resources/scale266/queries-v46.json").readText()) }
    private fun query(key: String) = if (baseline) original.getString(key) else catalog.single { it.getString("key") == key }.getString("sql")
    private fun scalar(db: SQLiteDatabase, sql: String) = db.rawQuery(sql, null).use { check(it.moveToFirst()); it.getLong(0) }
    private data class Sample(val rows: Long, val millis: Double, val worst: Double)
    private fun measure(db: SQLiteDatabase, queries: List<String>): Sample {
        // OFFSET 0 阻止子查询扁平化，完整枚举候选行，避免简化为 SQLite 的快速 count。
        fun read() = queries.sumOf { sql ->
            scalar(db, "SELECT count(*) FROM (SELECT * FROM ($sql) LIMIT -1 OFFSET 0)")
        }
        val rows = read()
        val times = List(5) {
            val begin = System.nanoTime()
            assertEquals(rows, read())
            (System.nanoTime() - begin) / 1e6
        }
        return Sample(rows, times.sorted()[2], times.max())
    }

    private fun bound(sql: String, args: List<Any?>): String {
        val values = args.iterator()
        return Regex("""\?""").replace(sql) {
            when (val value = values.next()) {
                is Number -> value.toString()
                is String -> DatabaseUtils.sqlEscapeString(value)
                else -> error("不支持的测试参数")
            }
        }.also { check(!values.hasNext()) }
    }

    private fun askDay(days: Int): String {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val room = androidx.room.Room.inMemoryDatabaseBuilder(context,CaptureDatabase::class.java)
            .setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).build()
        return try {
            val spec = JSONObject(File("src/main/assets/prompts/ask-sql.json").readText())
            val q = AskTools(room, spec, java.time.ZoneOffset.UTC).query("get_day",
                JSONObject().put("date", java.time.LocalDate.ofEpochDay(days-1L).toString()))
            bound(q.sql, q.args)
        } finally { room.close() }
    }

    private fun indexNames(entities: JSONArray) = buildSet<String> {
        for (i in 0 until entities.length()) {
            val indices = entities.getJSONObject(i).optJSONArray("indices") ?: continue
            for (j in 0 until indices.length()) add(indices.getJSONObject(j).getString("name"))
        }
    }

    private fun installPublicationJournals(target: SQLiteDatabase) = kotlinx.coroutines.runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val room = CaptureDatabase.open(context, "scale266-journals")
        try {
            app.resound.backup.DayVolumeJournal.seal(room, emptyList())
            app.resound.push.PublicationChanges(room).seal(null,java.time.ZoneOffset.UTC)
            app.resound.topic.TopicMaintenance(room).late()
            val ddl = room.readSql("""SELECT sql FROM sqlite_master WHERE sql IS NOT NULL AND
                (name GLOB 'publication_*' OR name GLOB 'volume_*' OR name GLOB 'topic_track_*'
                    OR name IN ('topic_dirty','topic_dirty_day','topic_late','topic_cleanup','topic_open','topic_bound','topic_owner'))
                ORDER BY CASE type WHEN 'table' THEN 0 WHEN 'index' THEN 1 ELSE 2 END""") { c ->
                buildList { while(c.step()) add(c.getText(0)) }
            }
            ddl.forEach(target::execSQL)
            target.execSQL("INSERT INTO publication_clock VALUES('synthetic',1)")
            target.execSQL("INSERT INTO volume_clock VALUES(1)")
            target.execSQL("INSERT INTO topic_bound VALUES(0,1)")
            val lateQueries=listOf(app.resound.topic.TopicMaintenance.AFFECTED_TOPICS to listOf("index_topic_spans_startAt"),
                app.resound.topic.TopicMaintenance.LATE_TOPICS to listOf("index_topic_spans_topicId","index_transcript_lines_startAt"))
            for((sql,expected) in lateQueries) target.rawQuery("EXPLAIN QUERY PLAN $sql",null).use { cursor ->
                val plan=buildList { while(cursor.moveToNext()) add(cursor.getString(3)) }
                for(index in expected) assertTrue("$index: $plan",plan.any { it.startsWith("SEARCH") && index in it })
            }
        } finally { room.close();context.deleteDatabase("scale266-journals") }
    }

    private fun measureInserts(db: SQLiteDatabase, label: String = "INSERT266") {
        for (table in listOf("transcript_lines","screen_events","heartbeats","memory_items")) {
            val values = db.rawQuery("PRAGMA table_info($table)",null).use { c ->
                buildList {
                    while (c.moveToNext()) {
                        val column = c.getString(1)
                        add(when (column) {
                            "id" -> "NULL"
                            "at" -> "at + ?"
                            else -> "`$column`"
                        })
                    }
                }
            }
            val insert = "INSERT INTO $table SELECT ${values.joinToString()} FROM $table WHERE id=1"
            val samples = (1..101).map { i ->
                val args = if ("at + ?" in values) arrayOf(day * (if (label=="JOURNAL_INSERT266") 367 else 366) + i) else emptyArray()
                val start = System.nanoTime()
                db.execSQL(insert, args)
                (System.nanoTime() - start) / 1e3
            }
            println("$label $version $table ${samples.sorted()[50]} ${samples.sorted()[95]}")
        }
    }

    /** 第二批模块用游标读取区间。把实际执行的 SQL 加入已有查询计划审计。 */
    private fun askSourceReads() = kotlinx.coroutines.runBlocking {
        val trace = AskCatalog267Test.Trace()
        val room = androidx.room.Room.inMemoryDatabaseBuilder(org.robolectric.RuntimeEnvironment.getApplication(),
            CaptureDatabase::class.java).setDriver(trace).configureCapture().build()
        try {
            room.readSql("SELECT 1") { it.step() }
            val sources = SourceDatabase(room,kotlinx.datetime.TimeZone.UTC)
            listOf(sources.recordingCoverage(),sources.imports(),sources.people()).flatMap { source ->
                trace.queries.clear()
                trace.measuring = true
                source.query(AskRange("2024-01-15","2024-01-16"),emptyList(),1)
                trace.queries.mapIndexed { i,sql -> JSONObject().put("key","AskSource.${source.info.id}.$i").put("sql",sql) }
            }
        } finally { room.close() }
    }

    @Test fun daoQueryPlans() {
        if (baseline) return
        val allowed = JSONObject(File("src/test/resources/scale266/plan-exceptions.json").readText())
        val tables = (density.keys + listOf("playback_rows", "llm_usage_v2", "voiceprint_samples", "nights")).toSet()
        val scan = Regex("""^SCAN (?:TABLE )?[`"]?(\w+)""", RegexOption.IGNORE_CASE)
        val alias = Regex("""\b(?:FROM|JOIN)\s+[`"]?(\w+)[`"]?\s+(?:AS\s+)?(\w+)""", RegexOption.IGNORE_CASE)
        val failures = mutableListOf<String>()
        SQLiteDatabase.create(null).use { db ->
            create(db)
            HistoryBounds.install(db::execSQL)
            seed(db, 0, 365)
            val plans = mutableMapOf<String,String>()
            val originQueries = mutableSetOf<String>()
            val dateReads = DayVolumeRows.dated.map { (table, column) ->
                val pk = db.rawQuery("PRAGMA table_info($table)",null).use { c ->
                    buildList { while (c.moveToNext()) if (c.getInt(5)>0) add(c.getInt(5) to c.getString(1)) }
                }.sortedBy { it.first }.joinToString { it.second }
                val where = if (column=="day") "$column=1" else "$column>=1 AND $column<2"
                JSONObject().put("key","DayVolumeRows.$table").put("sql","SELECT * FROM $table WHERE $where ORDER BY $pk")
            }
            for (entry in catalog + dateReads + askSourceReads()) {
                val key = entry.getString("key")
                val sql = entry.getString("sql").replace(Regex(""":\w+"""), "1")
                val aliases = alias.findAll(sql).associate { it.groupValues[2] to it.groupValues[1] }
                val usesOrigin = RecordingOrigin.ID in sql
                var originLookup = false
                db.rawQuery("EXPLAIN QUERY PLAN $sql", null).use { cursor ->
                    while (cursor.moveToNext()) {
                        val detail = cursor.getString(3)
                        if (usesOrigin && "import_records" in detail) {
                            assertFalse("$key $detail", detail.startsWith("SCAN "))
                            if (detail.startsWith("SEARCH ") && "INTEGER PRIMARY KEY" in detail) originLookup = true
                        }
                        Regex("""\bindex_\w+""").find(detail)?.value?.let { index ->
                            if (index !in plans || detail.startsWith("SEARCH") && " SEARCH " !in plans.getValue(index))
                                plans[index] = "$key $detail" }
                        val scanned = scan.find(detail)?.groupValues?.get(1) ?: continue
                        fun large(table: String) = table in tables || table.startsWith("night_")
                        val table = if (large(scanned)) scanned else aliases[scanned] ?: continue
                        if (large(table)) {
                            val exception = allowed.optJSONObject("$key/$table")
                            val hash = java.security.MessageDigest.getInstance("SHA-256")
                                .digest(entry.getString("sql").toByteArray()).joinToString("") { "%02x".format(it) }
                            if (exception?.optString("sqlSha256") != hash) failures += "$key/$table  $detail"
                        }
                    }
                }
                if (usesOrigin) {
                    assertTrue("$key 来源应按导入主键定位", originLookup)
                    originQueries += key
                }
            }
            assertTrue(originQueries.containsAll(listOf("MemoryDao.undigestedLines", "MemoryDao.unfinishedSegments",
                "TopicData.lines", "RedoTables.segments", "ImportRecordDao.observeEventIds")))
            val original = JSONObject(File("../shared/schemas/app.resound.data.CaptureDatabase/46.json").readText())
                .getJSONObject("database").getJSONArray("entities")
            for (index in (indexNames(schema)-indexNames(original)).sorted()) {
                if (index !in plans) failures += "新增索引没有查询命中 $index"
                else println("INDEX266 $index ${plans.getValue(index)}")
            }
        }
        assertTrue("未审核的大表扫描\n" + failures.distinct().joinToString("\n"), failures.isEmpty())
    }

    @Test fun historicalBaseline() {
        baseline = true
        historyGrowth()
    }

    @Test fun historyGrowth() {
        SQLiteDatabase.create(null).use { db ->
            create(db)
            if (!baseline) {
                HistoryBounds.install(db::execSQL)
                db.execSQL("CREATE TABLE audio_local(id INTEGER PRIMARY KEY,pending INTEGER,starred INTEGER,anchor INTEGER)")
                db.execSQL("CREATE INDEX audio_local_unstarred ON audio_local(pending,starred,anchor)")
            }
            val reference = mutableMapOf<String, Sample>()
            var previous = 0
            val failures = mutableListOf<String>()
            for (days in listOf(30, 180, 365)) {
                seed(db, previous, days)
                previous = days
                val start = (days - 1) * day
                val end = days * day
                fun window(key: String) = query(key).replace(":start", "$start").replace(":end", "$end")
                // 各档保持相同的在途工作，避免只用空队列得到稳定耗时。
                val last = days * density.getValue("segments")
                val line = days * density.getValue("transcript_lines") - 3
                db.execSQL("UPDATE segments SET status='Pending', asrSource='Local' WHERE id=$last")
                db.execSQL("UPDATE segments SET voiceprintProcessedAt=NULL WHERE id=$last-1")
                db.execSQL("UPDATE transcript_lines SET digestedAt=NULL WHERE id=$line")
                if (!baseline) db.execSQL("UPDATE segments SET localAudio=1 WHERE id BETWEEN $last-3 AND $last")
                val all = "SELECT * FROM segments"
                val prepare = if (baseline) all else query("TranscribeDao.segmentsByIds").replace(":ids",last.toString())
                if (!baseline) {
                    db.execSQL("DELETE FROM audio_local WHERE starred=0")
                    db.execSQL("INSERT INTO audio_local VALUES($last,0,0,0)")
                    // 跨年的收藏一直保留，自动清理不应把它们读出来再过滤。
                    db.execSQL("INSERT OR IGNORE INTO audio_local SELECT id,0,1,0 FROM segments WHERE id%1000=1")
                }
                val trim = OriginalAudioIndex.candidateQuery(3,false,null,end)
                val search = ExpandedSearchRules.query(SearchSource.Line,listOf("合"),ExpandedSearchRequest("合",startAt=start,endAt=end),null)
                val operations = linkedMapOf(
                    "转写准备" to listOf(prepare), "启动恢复" to listOf(prepare),
                    "打包晚间选段" to listOf(if (baseline) all else query("TranscribeDao.recordingRange")
                        .replace(":start", "${start + day*3/4}").replace(":end", "$end")),
                    "原声可用" to listOf(query("TranscribeDao.segmentsByIds").replace(":ids", "1,2,3")),
                    "推送原话来源" to listOf(query("PushDao.lineOrigins").replace(":ids", "1,2,3")),
                    "整理取批" to listOf(query("MemoryDao.undigestedLines")),
                    "首页" to listOf(window("CaptureDatabase.segments"), window("CaptureDatabase.heartbeats")),
                    "当天转写" to listOf(window("TranscribeDao.day")),
                    "原声清理候选" to listOf(if (baseline) all else bound(trim.first,trim.second)),
                    "问问按日预查" to listOf(askDay(days)),
                    "搜索当天原话" to listOf(bound(search.sql,search.args)),
                    "声纹一轮" to listOf(query("VoiceprintDao.pending")),
                    "按日备份数据读取" to density.keys.filter { baseline || it in DayVolumeRows.dated }.map { table ->
                        val column = DayVolumeRows.dated[table]
                        "SELECT * FROM $table" + when {
                            baseline -> ""
                            column == "day" -> " WHERE day=date(${days-1}*86400, 'unixepoch')"
                            else -> " WHERE $column >= $start AND $column < $end"
                        }
                    }
                )
                if (!baseline) operations["推送日文档事件"] = listOf(window("PushDao.archivedEvents"))
                if (!baseline) {
                    val ids = (last - 20 until last).joinToString()
                    val origins = query("MemoryDao.segmentOrigins").replace(":ids", ids)
                    assertEquals(1L, scalar(db, "SELECT count(originId) FROM ($origins)"))
                    operations["按段取来源"] = listOf("SELECT DISTINCT originId FROM ($origins)")
                }
                operations.forEach { (name, queries) ->
                    val sample = measure(db, queries)
                    println("${if (baseline) "BEFORE266" else "SCALE266"} $days $name ${sample.rows} ${sample.millis}")
                    val base = reference.getOrPut(name) { sample }
                    if (!baseline && (sample.rows != base.rows || sample.millis > base.millis*1.5+2 ||
                            (name in setOf("首页", "当天转写", "搜索当天原话") && sample.worst >= 50))) failures += "$days $name $sample 基准 $base"
                }
                db.execSQL("UPDATE segments SET status='Done', voiceprintProcessedAt=startAt WHERE id IN ($last,$last-1)")
                db.execSQL("UPDATE transcript_lines SET digestedAt=startAt WHERE id=$line")
                if (!baseline) db.execSQL("UPDATE segments SET localAudio=-1 WHERE id BETWEEN $last-3 AND $last")
            }
            measureInserts(db)
            if(!baseline) {
                installPublicationJournals(db)
                measureInserts(db,"JOURNAL_INSERT266")
            }
            assertTrue(failures.joinToString("\n"), failures.isEmpty())
        }
    }
}
