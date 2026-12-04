package app.resound.ask

import android.app.Application
import androidx.room.Room
import androidx.sqlite.*
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.ask.core.*
import app.resound.ask.sources.SourceDatabase
import app.resound.capture.battery
import app.resound.capture.recordingCoverage
import app.resound.night.sleep
import app.resound.importer.imports
import app.resound.voiceprint.people
import app.resound.ask.sources.androidSourceCatalog
import app.resound.context.PlaceAt
import app.resound.data.*
import app.resound.net.Obj
import app.resound.screentime.*
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.ZoneOffset

/** 与卡 266 相同的 30/365 天增长口径；实际运行每个登记源，检查驱动读行与查询计划。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class AskCatalog267Test {
    private val schema = JSONObject(File("../shared/schemas/app.resound.data.CaptureDatabase/${CaptureDatabase.VERSION}.json").readText())
        .getJSONObject("database").getJSONArray("entities").let { a ->
            (0 until a.length()).associate { i -> a.getJSONObject(i).let { it.getString("tableName") to it } }
        }
    private val zone = TimeZone.UTC
    private val day = 86_400_000L
    private val epoch = AskTime.timestamp("2024-01-01",false,zone)

    internal class Trace(private val actual: SQLiteDriver = AndroidSQLiteDriver()) : SQLiteDriver by actual {
        var measuring = false
        var reads = 0
        val queries = mutableSetOf<String>()
        override fun open(fileName: String): SQLiteConnection {
            val c = actual.open(fileName)
            return object : SQLiteConnection by c {
                override fun prepare(sql: String): SQLiteStatement {
                    val stmt = c.prepare(sql)
                    if (!measuring || "room_table_modification_log" in sql || !sql.trimStart().startsWith("SELECT",true)) return stmt
                    queries += sql
                    return object : SQLiteStatement by stmt {
                        override fun step() = stmt.step().also { if (it) reads++ }
                    }
                }
            }
        }
    }

    private suspend fun seed(db: CaptureDatabase, first: Int, last: Int) {
        val at = "($epoch+n*$day+$day-300000)"
        val date = "date($at/1000,'unixepoch')"
        val tables = linkedMapOf(
            "battery" to mapOf("percent" to "75","charging" to "1"),
            "app_power" to mapOf("charging" to "0"),
            "heartbeats" to mapOf("intervalStart" to at,"at" to "$at+600000","running" to "1"),
            "watchdog" to mapOf("type" to "'Killed'","gapStart" to at,"gapEnd" to "$at+600000"),
            "import_records" to mapOf("pendingId" to "'import-'||n","fileName" to "'合成录音'","kind" to "'Normal'"),
            "folder_recordings" to mapOf("documentUri" to "'fixture/'||n","importRecordId" to "n+1"),
            "device_transfers" to mapOf("key" to "'device-'||n","phoneStart" to at,"imported" to "1"),
            "ask_conversations" to mapOf("title" to "'合成问题'"),
            "ask_messages" to mapOf("conversationId" to "n+1","role" to "'User'","text" to "'合成问题'"),
            "voiceprint_people" to mapOf("name" to "'合成人物'||n"),
            "segments" to mapOf("path" to "'fixture/'||n","sourceId" to "'mic'"),
            "memory_events" to mapOf("title" to "'合成会议'","summary" to "'合成摘要'"),
            "transcript_lines" to mapOf("text" to "'合成原话'","segmentId" to "n+1","eventId" to "n+1","speakerPersonId" to "n+1"),
            "memory_items" to mapOf("category" to "'待办'","content" to "'合成事项'","sourceText" to "'合成原话'"),
            "embeddings" to mapOf("kind" to "'event'","refId" to "n+1","model" to "'fixture'","vector" to "X'00000000'"),
            "things" to mapOf("name" to "'合成物品'","aliasesJson" to "'[]'"),
            "thing_records" to mapOf("thingId" to "n+1","status" to "'Accepted'","name" to "'合成物品'","action" to "'Placed'","sourceLineId" to "n+1"),
            "skill_cards" to mapOf("skillName" to "'自建技能'","title" to "'合成卡片'","summary" to "'合成摘要'"),
            "nights" to mapOf("date" to "date(($at+600000)/1000,'unixepoch')","kind" to "'night'","payload" to """'{"sleepMillis":600000}'"""),
            "night_events" to mapOf("nightId" to "n+1","payload" to "'{}'","kind" to "'Awake'"),
            "reviews" to mapOf("startDate" to date,"endDate" to date,"type" to "'daily'","brief" to "'合成回顾'"),
            "topics" to mapOf("name" to "'合成专题'","status" to "'Done'"),
            "topic_spans" to mapOf("topicId" to "n+1"),
            "marks" to mapOf("label" to "'合成标记'"),
            "env_sounds" to mapOf("segmentId" to "n+1","tags" to "'Rain'"),
            "location_points" to emptyMap(),
            "screen_events" to mapOf("pkg" to "'合成应用'","type" to "1"),
        )
        for ((table, specific) in tables) {
            val fields = schema.getValue(table).getJSONArray("fields")
            val values = (0 until fields.length()).associate { i ->
                val f = fields.getJSONObject(i)
                val column = f.getString("columnName")
                column to (specific[column] ?: when (column) {
                    "id" -> "n+1"
                    "date" -> date
                    "at","startAt","start","createdAt","updatedAt" -> at
                    "endAt","end" -> "$at+600000"
                    else -> when {
                        !f.optBoolean("notNull") -> "NULL"
                        f.getString("affinity") == "TEXT" -> "''"
                        f.getString("affinity") == "BLOB" -> "X'00'"
                        else -> "0"
                    }
                })
            }
            db.writeSql("""WITH RECURSIVE seq(n) AS (SELECT $first UNION ALL SELECT n+1 FROM seq WHERE n+1<$last)
                INSERT INTO $table (${values.keys.joinToString()}) SELECT ${values.values.joinToString()} FROM seq""")
        }
    }

    private fun withSecondBatch(block: suspend SourceDatabase.() -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), CaptureDatabase::class.java)
            .setDriver(AndroidSQLiteDriver()).configureCapture().allowMainThreadQueries().build()
        try {
            seed(db,0,2)
            SourceDatabase(db,zone).block()
        } finally { db.close() }
    }

    @Test fun chargingAndRecordingIntervalsAreClippedAndCountedOnce() = withSecondBatch {
        val midnight = epoch + day
        db.writeSql("INSERT INTO battery(at,percent,charging) VALUES(?,80,1),(?,90,1)",
            arrayOf(midnight,midnight+300000))
        val range = AskRange("2024-01-01 23:59","2024-01-02 00:03")
        val power = battery().stats(range).records.single().fields
        assertEquals(300000L,power.getLong("chargingMs"))
        assertEquals(1,power.getJSONArray("chargingPeriods").length())
        assertEquals(80,power.getInt("firstPercent"))
        assertFalse(power.getBoolean("appRankingAvailable"))
        val charge = battery().query(range,listOf("充电段"),1).records.single()
        assertEquals(75,charge.fields.getInt("firstPercent"))
        assertEquals(90,charge.fields.getInt("lastPercent"))

        db.writeSql("INSERT INTO watchdog(at,type,detail) VALUES(?,'Paused','暂停至'),(?,'Resumed','')",
            arrayOf(midnight-600000,midnight+600000))
        val coverage = recordingCoverage()
        val totals = coverage.stats(range).records.single().fields
        assertEquals(300000L,totals.getLong("recordedMs"))
        assertEquals(300000L,totals.getLong("serviceRunningMs"))
        assertEquals(300000L,totals.getLong("interruptedMs"))
        assertEquals(300000L,totals.getJSONObject("byReasonMs").getLong("手动暂停"))
        assertEquals("手动暂停",coverage.query(range,listOf("手动暂停"),1).records.single().source.title)
    }

    @Test fun nightOwnsChildrenAcrossMidnightAndMinuteSearchKeepsOverlap() = withSecondBatch {
        db.writeSql("""UPDATE night_events SET kind='Loud',payload='{"text":null}'""")
        val source = sleep { null }
        for (range in listOf(AskRange("2024-01-02","2024-01-02"),AskRange("2024-01-02 00:00","2024-01-02 23:59"))) {
            val records = source.query(range,emptyList(),40).records
            assertEquals(listOf(1L,1L),records.map { it.source.id })
            assertTrue(records.none { "null" in it.source.quote })
            assertEquals(1,source.stats(range).records.single().fields.getInt("nightCount"))
        }
        assertTrue(source.query(AskRange("2024-01-01 23:58","2024-01-01 23:58"),emptyList(),40)
            .records.any { it.source.kind == "night_event" && it.source.id == 1L })
    }

    @Test fun importsLinkByIdentityAndKeepBothClocks() = withSecondBatch {
        val pending = java.util.UUID.nameUUIDFromBytes("device-0".toByteArray()).toString()
        db.writeSql("DELETE FROM folder_recordings WHERE importRecordId=1")
        db.writeSql("UPDATE import_records SET importedAt=?,pendingId=? WHERE id=1", arrayOf<Any?>(epoch+10*day,pending))
        db.writeSql("UPDATE segments SET importRecordId=1,sourceId='import' WHERE id=1")
        val imports = imports()
        val range = AskRange("2024-01-11","2024-01-11")
        val file = imports.query(range,emptyList(),1).records.single()
        assertEquals("外接设备",file.fields.getString("origin"))
        assertEquals(1L,file.fields.getLong("lineId"))
        assertEquals(600000L,file.fields.getLong("durationMs"))
        assertEquals(epoch+10*day,file.source.at)
        assertEquals(file.source.id,imports.query(AskRange("2024-01-01","2024-01-01"),emptyList(),1).records.single().source.id)
        val unrelated = imports.query(AskRange("2024-01-02 23:55","2024-01-02 23:55"),emptyList(),1).records.single()
        assertEquals("录音文件夹",unrelated.fields.getString("origin"))
        assertTrue(unrelated.fields.isNull("importedAt"))
        assertFalse("未记录" in unrelated.source.quote)
        assertEquals(1,imports.stats(AskRange(null,null)).records.single().fields.getInt("missingImportTime"))
        db.writeSql("UPDATE memory_events SET deleted=1 WHERE id=1")
        assertTrue(imports.query(range,emptyList(),1).records.single().fields.isNull("lineId"))
    }

    @Test fun historyExcludesActiveConversationAndPeopleExposeOnlyDerivedEvidence() = withSecondBatch {
        val all = AskRange(null,null)
        val history = askHistory { 2L }
        assertEquals(1L,history.query(all,emptyList(),40).records.single().fields.getLong("conversationId"))
        db.ask().delete(1)
        assertEquals(SourceStatus(),history.status())
        assertEquals(0,history.stats(all).metadata.getInt("count"))
        assertTrue(history.stats(all).records.isEmpty())

        db.writeSql("""INSERT INTO transcript_lines(segmentId,startAt,endAt,speakerPersonId,eventId,text)
            SELECT segmentId,startAt+1000,endAt,speakerPersonId,eventId,text FROM transcript_lines WHERE id=1""")
        val people = people()
        val speech = people.query(all,listOf("合成人物0"),40).records.single { it.source.kind == "person_speech" }
        assertEquals(1L,speech.fields.getLong("eventId"))
        assertFalse(speech.source.quote.contains("合成原话"))
        assertEquals(2L,speech.fields.getLong("sentenceCount"))
        assertEquals(3L,people.stats(all).records.single().fields.getLong("sentenceCount"))
        db.writeSql("UPDATE memory_events SET deleted=1 WHERE id=1")
        assertEquals("known_person",people.query(all,listOf("合成人物0"),40).records.single().source.kind)
    }

    @Test fun registeredTablesAndIndexedProviderContract() = runBlocking {
        val trace = Trace()
        val context = RuntimeEnvironment.getApplication()
        val path = File.createTempFile("ask-catalog-", ".db", context.cacheDir)
        val db = Room.databaseBuilder(context,CaptureDatabase::class.java,path.absolutePath)
            .setDriver(trace).configureCapture().allowMainThreadQueries().build()
        try {
            val legacy = AskTools(db,JSONObject(File("src/main/assets/prompts/ask-sql.json").readText()),ZoneOffset.UTC)
            var blocked: MissingReason? = null
            val status: suspend (AskDataSource) -> AskPlanningStatus = { AskPlanningStatus(blocked == null,blocked?.name,"2024-12-31") }
            val screen = AskScreenToolsCore({ ScreenTimeReader { from, until ->
                val sessions = db.screenTime().events(from,until).map { NamedAppSession(it.pkg,it.pkg,it.at,it.at+60_000) }
                ScreenTimeResult(true,sessions,epoch + 365*day,emptyList())
            } }, zone)
            val catalog = androidSourceCatalog(db,zone,{ name,args,refs -> Obj(legacy.execute(name,JSONObject(args.toString()),refs).toString()) },
                status,screen,{ from,until -> db.location().betweenNow(from,until).map { PlaceAt("合成地点",true,it.at,it.at+60_000) } },
                { blocked },{ blocked },{ blocked })
            val covered = catalog.providers.flatMap { it.info.tables }.toSet()
            val exempt = JSONObject(File("src/test/resources/ask-source-exempt.json").readText())
            val exclusions = exempt.keys().asSequence().toSet()
            assertTrue(exclusions.all { exempt.getString(it).isNotBlank() })
            assertEquals(emptySet<String>(),exclusions intersect covered)
            assertEquals(schema.keys, covered + exclusions)

            val onDemand = setOf("marks","topics","reviews","skills","imports","ask_history","people","things")
            assertEquals(onDemand,catalog.providers.filter { it.info.collectionMode == CollectionMode.OnDemand }.map { it.info.id }.toSet())
            assertEquals(setOf("lines","semantic","ask_history"),catalog.providers.filterNot { it.includeInOverview }.map { it.info.id }.toSet())
            for (source in catalog.providers.filter { it.info.id in onDemand }) assertEquals(SourceStatus(),source.status())

            val baseline = mutableMapOf<String,Pair<Int,Long>>()
            for (days in listOf(30,365)) {
                seed(db, if (days == 30) 0 else 30, days)
                for (provider in catalog.providers) {
                    val id = provider.info.id
                    val range = AskRange("2024-01-15 23:54","2024-01-16 00:06")
                    val args = range.fields().put("source",id)
                    trace.queries.clear()
                    trace.reads = 0
                    trace.measuring = true
                    val begin = System.nanoTime()
                    val sources = mutableListOf<AskSource>()
                    val page = catalog.execute(args,sources)
                    val stats = provider.stats(range)
                    val firstMs = (System.nanoTime()-begin)/1000000
                    trace.measuring = false
                    val elapsed = (listOf(firstMs) + List(4) {
                        val start = System.nanoTime()
                        catalog.execute(args, mutableListOf())
                        provider.stats(range)
                        (System.nanoTime() - start) / 1_000_000
                    }).sorted()[2]
                    val rows = page.getJSONArray("results")
                    assertTrue("$id 缺少合成明细：$page",rows.length() > 0)
                    assertEquals(id,rows.length(),stats.records.single().fields.getInt("count"))
                    for (i in 0 until rows.length()) {
                        val row = rows.getJSONObject(i)
                        val source = sources[row.getInt("ref")-1]
                        assertEquals(id,source.id,row.getLong("id"))
                        assertEquals(id,source.quote,row.getString("quote"))
                        if (source.kind in setOf("stay","screen")) {
                            assertEquals(id, epoch + 15*day - 300000, source.id)
                        } else if (source.kind == "review") {
                            assertTrue(id, source.id in 15L..16L)
                        } else {
                            assertEquals("$id 出处须对应窗口内的数据库主键", 15L, source.id)
                        }
                    }
                    val afterMidnight = provider.query(AskRange("2024-01-16 00:00","2024-01-16 00:02"), emptyList(), 40)
                    val intervals = setOf("events","lines","semantic","skills","sleep","topics","environment","recording","imports","people")
                    if (id in intervals) assertTrue("$id 跨午夜未命中",afterMidnight.records.any { it.source.id == 15L })
                    else if (id != "reviews") assertTrue("$id 区间外来源",afterMidnight.records.isEmpty())
                    val future = AskRange("2030-01-01","2030-01-01").fields().put("source",id).put("mode","stats")
                    val empty = catalog.execute(future,mutableListOf())
                    val expected = if (id in onDemand) MissingReason.not_found else MissingReason.no_coverage
                    assertEquals(id,expected.name,empty.getString("reason"))
                    if (id in onDemand) assertEquals(id,0,empty.getInt("count"))
                    assertTrue(id,page.toString().length <= 6000)
                    val plans = android.database.sqlite.SQLiteDatabase.openDatabase(path.path,null,android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { inspect ->
                        trace.queries.joinToString("\n") { sql ->
                            inspect.rawQuery("EXPLAIN QUERY PLAN $sql",null).use { c ->
                                buildList { while (c.moveToNext()) add(c.getString(3)) }.joinToString("\n")
                            }
                        }
                    }
                    assertTrue("$id 缺少声明的索引：$plans",provider.info.index in plans)
                    if (days == 30) baseline[id] = trace.reads to elapsed else {
                        val (reads,ms) = baseline.getValue(id)
                        assertEquals("$id 读取行数随历史增长",reads,trace.reads)
                        assertTrue("$id 窗口查询耗时异常：$ms / $elapsed",elapsed <= ms*1.5+5)
                        println("ASK267 $id rows=$reads/${trace.reads} ms=$ms/$elapsed")
                    }
                    assertTrue(id,provider.query(AskRange("2020-01-01","2020-01-02"), emptyList(),1).records.isEmpty())
                    val limited = catalog.execute(Obj(args.toString()).put("limit",1), mutableListOf())
                    assertEquals(id,1,limited.getJSONArray("results").length())
                    if (rows.length()>1) assertTrue(id,limited.getBoolean("truncated"))
                    assertTrue(id,provider.daySummary(kotlinx.datetime.LocalDate(2024,1,15))!!.source.quote.length <= 160)
                    assertTrue(id,provider.daySummary(kotlinx.datetime.LocalDate(2020,1,1)) == null)
                }
            }
            for (reason in listOf(MissingReason.disabled, MissingReason.no_permission, MissingReason.privacy_off)) {
                blocked = reason
                val guarded = AskSourceCatalog(catalog.providers.map { source ->
                    object : AskSourceProvider by source {
                        override suspend fun status() = SourceStatus(reason)
                        override suspend fun query(range: AskRange, keywords: List<String>, limit: Int, filters: Obj): AskPage =
                            error("关闭后仍读取 ${info.id}")
                        override suspend fun stats(range: AskRange): AskPage = error("关闭后仍统计 ${info.id}")
                    }
                }, zone)
                for (source in guarded.providers) {
                    val range = AskRange("2024-01-15","2024-01-16")
                    assertEquals(reason.name,source.query(range, emptyList(),1).metadata.getString("reason"))
                    assertEquals(reason.name,source.stats(range).metadata.getString("reason"))
                    assertNull(source.daySummary(kotlinx.datetime.LocalDate(2024,1,15)))
                }
                for (id in listOf("footprints","environment","sleep","screen","semantic")) {
                    val result = catalog.execute(Obj().put("source",id),mutableListOf())
                    assertEquals(id,reason.name,result.getString("reason"))
                    assertEquals(id,0,result.getJSONArray("results").length())
                    val provider = catalog.provider(id)
                    val range = AskRange("2024-01-15","2024-01-16")
                    assertEquals(id,reason.name,provider.stats(range).metadata.getString("reason"))
                    assertNull(id,provider.daySummary(kotlinx.datetime.LocalDate(2024,1,15)))
                }
            }
        } finally { db.close(); android.database.sqlite.SQLiteDatabase.deleteDatabase(path) }
    }
}
