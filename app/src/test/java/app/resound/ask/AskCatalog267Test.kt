package app.resound.ask

import android.app.Application
import androidx.room.Room
import androidx.sqlite.*
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.ask.core.*
import app.resound.ask.sources.Observation
import app.resound.ask.sources.rows
import app.resound.ask.sources.SourceDatabase
import app.resound.capture.battery
import app.resound.capture.recordingCoverage
import app.resound.night.sleep
import app.resound.importer.imports
import app.resound.voiceprint.people
import app.resound.ask.sources.androidSourceCatalog
import app.resound.context.PlaceAt
import app.resound.data.*
import app.resound.net.NetStreamReply
import app.resound.net.Arr
import app.resound.net.Obj
import app.resound.official.StrategyProvider
import app.resound.search.Embedder
import kotlinx.serialization.json.JsonPrimitive
import app.resound.smoke.SmokeSources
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
                    val read = sql.trimStart().let { it.startsWith("SELECT",true) || it.startsWith("WITH",true) }
                    if (!measuring || "room_table_modification_log" in sql || !read) return stmt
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

    @Test fun rowDecoderReusesOneHalfOpenWindowForTheEntireScan() = withSecondBatch {
        var first: LongRange? = null
        var decoded = 0
        val source = rows("marks", "合成", "", "marks", "at",
            "SELECT id,at FROM marks WHERE at >= ?1 AND at < ?2", CollectionMode.OnDemand) { row, bounds ->
            check(++decoded <= 2)
            if (first == null) first = bounds else assertSame(first, bounds)
            assertTrue(row.getLong(1) in bounds)
            Observation(AskSource("mark", row.getLong(0), row.getLong(1), "标题", ""))
        }
        val result = source.query(AskRange("2024-01-01", "2024-01-03"), emptyList(), 2)
        assertEquals(epoch..<epoch + 3 * day, first)
        assertEquals(2, decoded)
        assertEquals(2, result.records.size)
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

    @Test fun speakerPauseCoverageUsesHeartbeatsUntilRecordingResumes() = withSecondBatch {
        val start = epoch + 10_000
        val end = start + 90_000
        db.writeSql("INSERT INTO watchdog(at,type,detail) VALUES(?,'Paused',?)",
            arrayOf(start, app.resound.capture.SPEAKER_PAUSE_DETAIL))
        db.writeSql("INSERT INTO heartbeats(at,intervalStart,running,session) VALUES(?,?,0,'playback')",
            arrayOf(end,start))
        val fields = recordingCoverage().stats(AskRange("2024-01-01 00:00", "2024-01-01 00:03")).records.single().fields
        assertEquals(end - start, fields.getJSONObject("byReasonMs").getLong("按设置暂停（本机外放）"))
    }

    @Test fun everyBatteryRiseIsCoveredOnBothSidesOfMidnight() = withSecondBatch {
        db.writeSql("DELETE FROM battery")
        val samples = listOf(-17 to 31, -5 to 36, 9 to 61, 80 to 70, 90 to 65, 92 to 65, 110 to 60)
        val midnight = epoch + day
        for ((minute,percent) in samples) db.writeSql("INSERT INTO battery(at,percent,charging) VALUES(?,?,?)",
            arrayOf(midnight + minute * 60000,percent,if (minute == 92) 1 else 0))
        for (date in listOf("2024-01-01","2024-01-02")) {
            val range = AskRange(date,date)
            val periods = requireNotNull(battery().query(range,emptyList(),1).listing).map { it.fields }
            for ((left,right) in samples.zipWithNext().filter { (a,b) -> b.second > a.second }) {
                val start = maxOf(range.start(zone),midnight + left.first * 60000)
                val end = minOf(range.end(zone),midnight + right.first * 60000)
                if (start < end) assertTrue(periods.any { it.getLong("startMillis") <= start && it.getLong("endMillis") >= end })
            }
            if (date == "2024-01-02") assertTrue(periods.any {
                it.getLong("startMillis") == midnight + 92 * 60000 && it.getLong("endMillis") == it.getLong("startMillis")
            })
        }
    }

    @Test fun nightOwnsChildrenAcrossMidnightAndMinuteSearchKeepsOverlap() = withSecondBatch {
        db.writeSql("""UPDATE night_events SET kind='Loud',payload='{"text":null}'""")
        val source = sleep { null }
        for (range in listOf(AskRange("2024-01-01","2024-01-01"),AskRange("2024-01-01 23:55","2024-01-02 00:02"))) {
            val records = source.query(range,emptyList(),40).records
            assertEquals(listOf(1L,1L),records.map { it.source.id })
            assertTrue(records.none { "null" in it.source.quote })
            assertEquals(1,source.stats(range).records.single().fields.getInt("nightCount"))
        }
        assertTrue(source.query(AskRange("2024-01-01 23:58","2024-01-01 23:58"),emptyList(),40)
            .records.any { it.source.kind == "night_event" && it.source.id == 1L })
    }

    @Test fun nightStatisticsUseEveningDatesAndReportGaps() = withSecondBatch {
        val midnight = epoch + day
        db.writeSql("UPDATE nights SET payload=? WHERE id=1", arrayOf(
            """{"times":{"onset":${midnight-600000},"wake":${midnight+21600000}},"sleepMillis":22200000}"""))
        db.writeSql("UPDATE nights SET payload=? WHERE id=2", arrayOf(
            """{"times":{"onset":${midnight+day+600000},"wake":${midnight+day+25200000}},"sleepMillis":24600000}"""))
        val source = sleep { null }
        val range = AskRange("2024-01-01","2024-01-03")
        val stats = source.stats(range).records.single().fields
        val onset = stats.getJSONObject("onsetStats")
        assertEquals("00:00",onset.getString("average"))
        assertEquals("2024-01-01",onset.getString("earliestOnsetNight"))
        assertEquals("2024-01-02",onset.getString("latestOnsetNight"))
        assertEquals("06:30",stats.getJSONObject("wakeStats").getString("average"))
        assertEquals(23400000L,stats.getJSONObject("durationStatsMs").getLong("average"))
        assertEquals("2024-01-03",stats.getJSONArray("missingNights").getString(0))
        assertEquals(setOf(1L,2L),source.query(AskRange("2024-01-02 00:00","2024-01-02 23:59"),emptyList(),40)
            .records.filter { it.source.kind == "night" }.map { it.source.id }.toSet())
    }

    @Test fun dailySleepAndReportUseEveningDatesEvenWithoutDetails() = withSecondBatch {
        val catalog = filterFixture()
        val week = "2024-01-01"
        db.writeSql("INSERT INTO night_weeks(weekStart,payload,pushState) VALUES(?,'{}','')",arrayOf(week))
        fun args(from: String,to: String) = AskRange(from,to).fields().put("source","sleep").put("limit",1)
        val empty = catalog.execute(args("2024-01-03","2024-01-03"), mutableListOf())
        assertEquals(0,empty.getInt("shown"))
        assertEquals("2024-01-03",empty.getJSONArray("results").getJSONObject(0).getJSONArray("missingNights").getString(0))
        val details = catalog.execute(args("2024-01-01","2024-01-03"),mutableListOf())
        assertEquals(2,details.getJSONArray("list").length())
        assertEquals(1,details.getInt("shown"))
        val reportQuery = args("2023-12-31","2024-01-06").put("keywords",Arr(listOf("周报")))
        val reportPage = catalog.execute(reportQuery,mutableListOf())
        assertEquals(0,reportPage.getJSONArray("list").length())
        val report = reportPage.getJSONArray("results")
        val quote = report.getJSONObject(report.length()-1).getString("quote")
        assertTrue("2024-01-01 晚" in quote && "2024-01-02 晚" in quote)
    }

    @Test fun skillsListSurvivesDetailLimitAndExcludesDeletedCards() = withSecondBatch {
        seed(db,2,9)
        db.writeSql("UPDATE skill_cards SET deletedAt=at WHERE id=2")
        val catalog = filterFixture()
        for (mode in listOf("stats","details")) {
            val page = catalog.execute(Obj().put("source","skills").put("mode",mode).put("limit",1),mutableListOf())
            assertTrue(page.getBoolean("listComplete"))
            assertEquals(8,page.getJSONArray("list").length())
            val list = page.getJSONArray("list")
            val card = list.getJSONObject(1)
            assertEquals(setOf("time","skillName","title"),card.keys())
            if (mode == "stats") assertEquals(8,page.getJSONArray("results").getJSONObject(0).getJSONObject("bySkill").getInt("自建技能"))
            else assertEquals(setOf("ref"),list.getJSONObject(0).keys())
        }
    }

    @Test fun skillKeywordsAndTimeSelectTheSameCardsForDetailsAndList() = withSecondBatch {
        seed(db,2,10)
        val long = "合成正文".repeat(250)
        db.writeSql("UPDATE skill_cards SET summary=? WHERE id=2",arrayOf(long))
        db.writeSql("UPDATE skill_cards SET summary='合成正文' WHERE id=1 OR id=3")
        db.writeSql("UPDATE skill_cards SET deletedAt=at WHERE id=1")
        val catalog = filterFixture()
        val page = catalog.execute(AskRange("2024-01-01","2024-01-02").fields().put("source","skills")
            .put("keywords",Arr(listOf("合成正文"))),mutableListOf())
        assertEquals(1,page.getInt("total"))
        assertTrue(page.getBoolean("listComplete"))
        val detail = page.getJSONArray("results").getJSONObject(0)
        assertEquals(("合成卡片：" + long).take(900),detail.getString("quote"))
        val entry = page.getJSONArray("list").getJSONObject(0)
        assertEquals(setOf("ref"),entry.keys())
        assertEquals(detail.getInt("ref"),entry.getInt("ref"))
    }

    @Test fun rosterAndRecentSkillsReflectVisibleRecords() = withSecondBatch {
        val catalog = filterFixture()
        db.writeSql("UPDATE skill_cards SET skillName='合成甲' WHERE id=1")
        db.writeSql("UPDATE skill_cards SET skillName='合成乙' WHERE id=2")
        val names = "合成乙、合成甲"
        assertTrue(names in catalog.description())
        assertTrue(names in catalog.systemPrompt("{{SOURCES}}",kotlinx.datetime.LocalDate(2024,1,1),"测试"))
        assertTrue(names in catalog.queryDefinitions())
        db.writeSql("UPDATE skill_cards SET deletedAt=at WHERE id=2")
        assertFalse("合成乙" in catalog.definitions())
        val report = catalog.execute(Obj().put("source","people").put("limit",1),mutableListOf())
        assertEquals(1,report.getInt("shown"))
        assertEquals(2,report.getJSONArray("list").length())
        assertTrue(report.getBoolean("listComplete"))
        val people = catalog.provider("people")
        val matched = people.query(AskRange(null,null),listOf("发言"),1,Obj().put("name","合成人物1"))
        assertTrue(matched.records.isNotEmpty())
        assertTrue(requireNotNull(matched.listing).all { it.fields.getString("name") == "合成人物1" &&
            it.fields.has("sentenceCount") })
        for (source in listOf("events","lines")) {
            val named = catalog.execute(Obj().put("source",source).put("speaker","合成人物1"),mutableListOf())
            assertEquals(1,named.getInt("total"))
            val miss = catalog.execute(Obj().put("source",source).put("speaker","未登记者"),mutableListOf())
            val note = miss.getJSONArray("results").getJSONObject(0)
            assertEquals("not_found",miss.getString("status"))
            assertEquals(2,note.getJSONArray("registeredSpeakers").length())
            assertTrue("contact" in note.getString("notice"))
            val match = catalog.execute(Obj().put("source",source).put("place","资室"),mutableListOf())
            assertEquals("资料室",match.getJSONArray("results").getJSONObject(0).getString("matchedPlace"))
            assertEquals(1,match.getInt("shown"))
        }
    }

    @Test fun registeredListSamplesWhenItExceedsPageBudget() = withSecondBatch {
        val catalog = filterFixture()
        db.writeSql("""WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM seq WHERE n<200)
            INSERT INTO voiceprint_people(name,createdAt) SELECT '合成名册'||n,? FROM seq""",arrayOf(epoch))
        val report = catalog.execute(Obj().put("source","people").put("limit",1),mutableListOf())
        assertEquals(1,report.getInt("shown"))
        assertEquals(202,report.getInt("total"))
        assertTrue(report.getJSONArray("list").length() in 1 until 202)
        assertFalse(report.getBoolean("listComplete"))
        assertTrue(report.toString().length <= 6000)
    }

    @Test fun importsLinkByIdentityAndKeepBothClocks() = withSecondBatch {
        val pending = java.util.UUID.nameUUIDFromBytes("device-0".toByteArray()).toString()
        db.writeSql("DELETE FROM folder_recordings WHERE importRecordId=1")
        db.writeSql("UPDATE import_records SET importedAt=?,pendingId=? WHERE id=1", arrayOf<Any?>(epoch+10*day,pending))
        db.writeSql(RecordingOrigin.MARK_DEVICE, arrayOf(RecordingOrigin.pendingId("device-0")))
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
        val speech = people.query(all,emptyList(),40,Obj().put("name","合成人物0")).records.single { it.source.kind == "person_speech" }
        assertEquals(1L,speech.fields.getLong("eventId"))
        assertFalse(speech.source.quote.contains("合成原话"))
        assertEquals(2L,speech.fields.getLong("sentenceCount"))
        assertEquals(3L,people.stats(all).records.single().fields.getLong("sentenceCount"))
        db.writeSql("UPDATE memory_events SET deleted=1 WHERE id=1")
        assertEquals("known_person",people.query(all,emptyList(),40,Obj().put("name","合成人物0")).records.single().source.kind)
    }

    private suspend fun SourceDatabase.filterFixture(): AskSourceCatalog {
        db.writeSql("UPDATE memory_events SET starred=1,starredAt=? WHERE id=1", arrayOf(epoch+4*day))
        db.writeSql("UPDATE transcript_lines SET speakerName='甲' WHERE id=1")
        db.writeSql("UPDATE memory_items SET status='Done',category='决定' WHERE id=1")
        db.writeSql("""UPDATE things SET aliasesJson='["备用件"]' WHERE id=1""")
        db.writeSql("UPDATE thing_records SET place='储物柜' WHERE id=1")
        db.writeSql("UPDATE folder_recordings SET partyName='合成联系人' WHERE importRecordId=1")
        db.writeSql("DELETE FROM embeddings WHERE refId=2")
        db.writeSql("UPDATE embeddings SET dim=1,vector=X'0000803F'")
        val vectors = object : Embedder {
            override val model = "fixture"
            override fun ready() = true
            override fun embed(text: String, query: Boolean): FloatArray {
                check(text == "检索意图甲")
                return floatArrayOf(1f)
            }
        }
        val sql = JSONObject(File("src/main/assets/prompts/ask-sql.json").readText())
        val place = PlaceAt("资料室",false,epoch+day-300000,epoch+day)
        val tools = AskPlaceTools(AskTools(db,sql,ZoneOffset.UTC) { vectors }, { true },
            { name,_,_ -> listOf(place).filter { it.name == name } }, { _,_ -> listOf(place) }, ZoneOffset.UTC)
        val screen = AskScreenToolsCore({ error("未选择屏幕") },zone)
        return androidSourceCatalog(db,zone,{ name,args,refs ->
            Obj(tools.execute(name,JSONObject(args.toString()),refs,forCatalog = true).toString())
        }, { AskPlanningStatus(coverageUntil="2024-01-05") },screen,{ _,_ -> emptyList() },{ null },{ null },{ null })
    }

    @Test fun declaredFiltersRetrieveTheSameRecordsThroughPlansAndTools() = withSecondBatch {
        val catalog = filterFixture()
        val values = mapOf(
            "events" to mapOf("starred_only" to true, "place" to "资料室", "speaker" to "甲", "time_basis" to "marked"),
            "lines" to mapOf("place" to "资料室","speaker" to "甲"),
            "items" to mapOf("category" to "决定","status" to "Done"),
            "things" to mapOf("query" to "备用件","place" to "储物柜"),
            "people" to mapOf("name" to "合成人物0"),
            "imports" to mapOf("contact" to "合成联系人"),
            "semantic" to mapOf("query" to "检索意图甲"),
        )
        val declared = catalog.providers.filter { it.info.filters.isNotEmpty() }
            .associate { it.info.id to it.info.filters.map { filter -> filter.name }.toSet() }
        assertEquals(values.mapValues { it.value.keys },declared)
        val called = mutableListOf<Obj>()
        val reader = AskPrefetchCore({ name,raw,refs ->
            val args = Obj(raw)
            called += args
            catalog.executeTool(name,args,refs).toString()
        }, { _,_,_ -> false },zone,catalog=catalog) { kotlinx.datetime.LocalDate(2024,1,5) }
        val planStrategy = StrategyProvider(
            { AskStrategyDefaults.values.copy(switches=mapOf("strategy" to JsonPrimitive("plan"))) },
            { emptyMap() }, { _,_,_,_ -> },
        ).resolve("ask",true,false)
        for ((source,filters) in values) for ((key,value) in filters) {
            val date = if (key == "time_basis") "2024-01-05" else null
            val args = AskRange(date,date).fields().put("source",source).put(key,value)
            val refs = mutableListOf<AskSource>()
            val details = catalog.executeTool(AskSourceCatalog.TOOL,args,refs)
            val expected = detailSources(details, refs)
            assertEquals("$source/$key",setOf(1L),expected.map { it.id }.toSet())
            val stats = catalog.execute(Obj(args.toString()).put("mode","stats").put("limit",1), mutableListOf())
            assertTrue("$source/$key",stats.getBoolean("listComplete"))
            assertEquals("$source/$key",expected.size,stats.getJSONArray("list").length())
            assertEquals("$source/$key",expected.size,stats.getInt("total"))
            assertEquals("$source/$key",expected.size,stats.getJSONArray("results").getJSONObject(0).getInt("count"))
            val supplied = Obj().put(key,value).put("unknown",true)
            if (key == "speaker") supplied.put("place",false)
            val ranges = date?.let { """[{"from":"$it 00:00","to":"$it 23:59"}]""" } ?: "[]"
            val plan = """{"needsLookup":true,"followUp":false,"ranges":$ranges,"sources":[{"type":"$source","filters":$supplied}]}"""
            for (strategy in listOf(planStrategy,null)) {
                val dropped = mutableListOf<String>()
                var calls = 0
                called.clear()
                val engine = AskEngineCore(AskModel { _,_,_,_ ->
                    val response = if (calls++ == 0) plan else expected.indices.joinToString(" ") { "出处[^${it+1}]" }
                    AskReply(NetStreamReply(response,emptyList(),null))
                }, catalog.definitions(), { _,_,_ -> error("固定计划只走预查") }, { _,_ -> },
                    mode={ AskMode.Prefetch }, prefetch=reader::read, reader=reader,
                    resolveStrategy={ strategy },
                    observeDroppedFilter={ id,field -> assertEquals(source,id); dropped += field })
                val updates = mutableListOf<AskEngineCore.Update>()
                engine.answer("",emptyList(),"查这些记录",updates::add)
                assertEquals("$source/$key",expected.toSet(),updates.last().sources.toSet())
                assertEquals(value,called.single().opt(key))
                assertEquals(if (key == "speaker") setOf("unknown","place") else setOf("unknown"),dropped.toSet())
            }
        }
        for (question in listOf("我标的重点有哪些","今天标了哪些重点")) {
            called.clear()
            val context = reader.read(question,null)
            assertEquals(listOf(1L),detailSources(Obj(context.text),context.sources).map { it.id })
            assertEquals(true,called.single().opt("starred_only"))
            if (question.startsWith("今天")) assertEquals("marked",called.single().getString("time_basis"))
        }

    }

    @Test fun starredListsPagePastTheDetailBudgetAndKeepOldMarks() = withSecondBatch {
        val catalog = filterFixture()
        val reader = AskPrefetchCore({ name,raw,refs -> catalog.executeTool(name,Obj(raw),refs).toString() },
            { _,_,_ -> false },zone,catalog=catalog) { kotlinx.datetime.LocalDate(2024,1,5) }
        // 老数据可能只有重点标记，没有标记时间。第一页的计数应包含这些记录。
        db.writeSql("UPDATE memory_events SET starred=1,starredAt=NULL WHERE id=2")
        val args = Obj().put("source","events").put("starred_only",true).put("limit",1)
        for ((basis, dates) in mapOf("marked" to setOf("2024-01-05","unknown"), "event" to setOf("2024-01-01","2024-01-02"))) {
            val query = Obj(args.toString()).put("mode","stats").put("time_basis",basis)
            val stats = catalog.execute(query,mutableListOf())
            val days = stats.getJSONArray("results").getJSONObject(0).getJSONObject("byDay")
            assertEquals(2,stats.getInt("total"))
            assertEquals(dates,days.keys())
            assertTrue(dates.all { days.getInt(it) == 1 })
        }
        val first = catalog.execute(args,mutableListOf())
        assertEquals(2,first.getInt("total"))
        assertEquals(1L,first.getJSONArray("results").getJSONObject(0).getLong("id"))
        val second = catalog.execute(args.put("cursor",first.getString("nextCursor")),mutableListOf())
        val old = second.getJSONArray("results").getJSONObject(0)
        assertEquals(2L,old.getLong("id"))
        assertFalse(old.has("starred_time"))
        assertEquals("found",second.getString("status"))

        seed(db,2,9)
        db.writeSql("UPDATE memory_events SET starred=1,title='记录'||id,summary=printf('%0900d',id)")
        val material = reader.read("我标的重点有哪些",null)
        val report = JSONObject(material.currentText)
        val titles = report.getJSONArray("list")
        val rows = report.getJSONArray("results")
        val byRef = (0 until rows.length()).map(rows::getJSONObject).associateBy { it.getInt("ref") }
        assertEquals((1L..9L).map { "记录$it" }.toSet(),(0 until titles.length()).map {
            val title = titles.getJSONObject(it)
            if (title.has("ref")) byRef.getValue(title.getInt("ref")).getString("title") else title.getString("title")
        }.toSet())
        assertEquals(9,report.getInt("total"))
        assertTrue(report.getBoolean("listComplete"))
        assertTrue(report.getInt("shown") <= 5)
        assertEquals(report.getInt("shown") + 1,material.currentSources.size)
    }

    @Test fun filteredStatisticsSampleAcrossTheWholeTimeline() = withSecondBatch {
        val catalog = filterFixture()
        seed(db,2,80)
        db.writeSql("UPDATE memory_events SET starred=1,title=printf('%0180d',id)")
        val page = catalog.execute(Obj().put("source","events").put("starred_only",true)
            .put("mode","stats").put("limit",1),mutableListOf())
        val titles = page.getJSONArray("list")
        assertFalse(page.getBoolean("listComplete"))
        assertEquals(80,page.getInt("total"))
        val ids = (0 until titles.length()).map { titles.getJSONObject(it).getString("title").takeLast(3).toInt() }
        assertEquals(80,ids.first())
        assertEquals(1,ids.last())
        assertTrue(ids.zipWithNext().all { (new,old) -> new - old in 1..8 })
    }

    @Test fun nightLookupDependsOnlyOnTheNightSwitch() = withSecondBatch {
        for (enabled in listOf(false,true)) for (push in listOf(false,true)) {
            val settings = JSONObject().put("enabled",enabled).put("includeInPush",push)
            val flags = JSONObject().put("night",JSONObject().put("settings",JSONObject().put("value",settings.toString())))
                .put("screen-time",JSONObject()).put("playback-title",JSONObject()).put("location",JSONObject())
                .put("includeAppPlayback",false)
            val snapshot = JSONObject().put("zone","UTC").put("at",epoch+day).put("flags",flags)
            val sources = SmokeSources(RuntimeEnvironment.getApplication(),db,File("src/main/assets/prompts"),snapshot)
            val args = AskRange("2024-01-02","2024-01-02").fields().put("source","sleep")
            val page = sources.catalog.execute(args, mutableListOf())
            assertEquals(enabled,page.getInt("shown") > 0)
            if (!enabled) assertEquals("disabled",page.getString("status"))
        }
    }

    private fun detailSources(page: Obj, refs: List<AskSource>): List<AskSource> {
        val rows = page.getJSONArray("results")
        return (0 until rows.length()).map(rows::getJSONObject).filter { it.has("ref") }.map { refs[it.getInt("ref") - 1] }
    }

    private fun assertEnvelope(id: String, page: Obj) {
        assertEquals(id, page.getString("source"))
        val keys = setOf("source","status","total","shown","list","listComplete","listRef","nextCursor","results","queryId","repeatedOf","notice")
        assertTrue(id, keys.containsAll(page.keys()))
        val status = page.getString("status")
        assertTrue(id, status in setOf("found","truncated","not_found","disabled","privacy_off","no_permission","no_coverage","repeated"))
        val rows = page.getJSONArray("results")
        if (status == "repeated") {
            assertTrue(id,page.getInt("repeatedOf") > 0)
            assertTrue(id,page.getString("notice").isNotBlank())
            assertEquals(id,0,rows.length())
        }
        assertEquals(id,(0 until rows.length()).count { rows.getJSONObject(it).has("ref") },page.getInt("shown"))
        fun inspect(value: Any) {
            when (value) {
                is Obj -> for (key in value.keys()) {
                    assertFalse(id,key in setOf("at","starred_at","matchedCount","listTruncated"))
                    if (key in setOf("points","people")) assertTrue(id,value.optJSONArray(key) != null)
                    if (key in setOf("time","starred_time","start","end"))
                        assertTrue(id,Regex("""\d{4}-\d\d-\d\d \d\d:\d\d""").matches(value.getString(key)))
                    inspect(requireNotNull(value.opt(key)))
                }
                is Arr -> for (i in 0 until value.length()) inspect(value.get(i))
                is Number -> assertFalse(id,value.toLong() in 1_000_000_000_000L..9_999_999_999_999L)
            }
        }
        inspect(page)
    }

    private fun assertIndexed(path: File, trace: Trace, provider: AskSourceProvider, allHistory: Boolean = false) {
        val id = provider.info.id
        val plans = android.database.sqlite.SQLiteDatabase.openDatabase(path.path,null,android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { inspect ->
            trace.queries.joinToString("\n") { sql ->
                inspect.rawQuery("EXPLAIN QUERY PLAN $sql",null).use { c ->
                    buildList { while (c.moveToNext()) add(c.getString(3)) }.joinToString("\n")
                }
            }
        }
        val index = if (allHistory && id == "sleep") "index_nights_date_kind" else provider.info.index
        assertTrue("$id 缺少索引 $index：$plans",index in plans)
    }

    private fun scaleCatalog(db: CaptureDatabase, blocked: () -> MissingReason?) : AskSourceCatalog {
        val legacy = AskPlaceTools(AskTools(db,JSONObject(File("src/main/assets/prompts/ask-sql.json").readText()),ZoneOffset.UTC),
            { true }, { _,_,_ -> emptyList() }, { _,_ -> emptyList() }, ZoneOffset.UTC)
        val status: suspend (AskDataSource) -> AskPlanningStatus = { AskPlanningStatus(blocked() == null,blocked()?.name,"2024-12-31") }
        val screen = AskScreenToolsCore({ ScreenTimeReader { from, until ->
            val sessions = db.screenTime().events(from,until).map { NamedAppSession(it.pkg,it.pkg,it.at,it.at+60_000) }
            ScreenTimeResult(true,sessions,epoch + 365*day,emptyList())
        } }, zone)
        return androidSourceCatalog(db,zone,{ name,args,refs -> Obj(legacy.execute(name,JSONObject(args.toString()),refs,forCatalog = true).toString()) },
            status,screen,{ from,until -> db.location().betweenNow(from,until).map { PlaceAt("合成地点",true,it.at,it.at+60_000) } },
            blocked,blocked,blocked)
    }

    @Test(timeout = 180_000) fun sourceQueryMatrixOnYearOfSyntheticRecords() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), CaptureDatabase::class.java)
            .setDriver(AndroidSQLiteDriver()).configureCapture().allowMainThreadQueries().build()
        try {
            seed(db, 0, 365)
            db.writeSql("UPDATE memory_events SET starred=1, starredAt=startAt")
            val catalog = scaleCatalog(db) { null }
            val reader = AskPrefetchCore({ name, raw, refs -> catalog.executeTool(name, Obj(raw), refs).toString() },
                { _, _, _ -> false }, zone, catalog = catalog) { kotlinx.datetime.LocalDate(2024,12,30) }
            app.resound.smoke.queryMatrix(catalog, reader, java.time.LocalDate.of(2024,12,30), java.time.LocalDate.of(2024,1,1))
        } finally { db.close() }
    }

    @Test fun registeredTablesAndIndexedProviderContract() = runBlocking {
        val trace = Trace()
        val context = RuntimeEnvironment.getApplication()
        val path = File.createTempFile("ask-catalog-", ".db", context.cacheDir)
        val db = Room.databaseBuilder(context,CaptureDatabase::class.java,path.absolutePath)
            .setDriver(trace).configureCapture().allowMainThreadQueries().build()
        try {
            var blocked: MissingReason? = null
            val catalog = scaleCatalog(db) { blocked }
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

            assertEquals(18, catalog.providers.size)
            val baseline = mutableMapOf<String,Pair<Int,Long>>()
            for (days in listOf(30,365)) {
                seed(db, if (days == 30) 0 else 30, days)
                for (provider in catalog.providers) {
                    val id = provider.info.id
                    val range = AskRange("2024-01-15 23:54","2024-01-16 00:06")
                    val args = range.fields().put("source",id)
                    if (days == 30) {
                        // 每日各一种记录，部分来源每日产生多种派生记录。明细截到两行仍须计入全部日期。
                        val perDay = when (id) { "recording" -> 3; "sleep", "battery" -> 2; else -> 1 }
                        val all = Obj().put("source",id).put("limit",2)
                        val refs = mutableListOf<AskSource>()
                        trace.queries.clear()
                        trace.measuring = true
                        val details = catalog.execute(all,refs)
                        assertEquals(id,days * perDay,details.getInt("total"))
                        assertEquals(id,2,details.getInt("shown"))
                        val times = detailSources(details, refs).map { it.at }
                        assertEquals(id,times.sortedDescending(),times)
                        val newest = if (id == "reviews") epoch + (days-1)*day else epoch + days*day - 300000L
                        assertEquals(id,newest,times.first())
                        assertEquals(id,days * perDay,catalog.execute(all.put("mode","stats"),mutableListOf()).getInt("total"))
                        trace.measuring = false
                        assertIndexed(path,trace,provider,allHistory = true)
                    }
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
                    assertEnvelope(id,page)
                    assertEnvelope(id,catalog.execute(Obj(args.toString()).put("mode","stats"), mutableListOf()))
                    val rows = page.getJSONArray("results")
                    assertTrue("$id 缺少合成明细：$page",rows.length() > 0)
                    assertEquals(id,rows.length(),stats.records.single().fields.getInt("count"))
                    for (i in 0 until rows.length()) {
                        val row = rows.getJSONObject(i)
                        val source = sources[row.getInt("ref")-1]
                        if (source.kind in setOf("event","item")) assertEquals(id,source.id,row.getLong("id"))
                        else assertFalse(id,row.has("id"))
                        assertTrue(id,source.quote.startsWith(row.optString("quote")))
                        if (source.quote.isNotBlank()) assertTrue(id,row.optString("quote").isNotBlank())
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
                    assertEquals(id,expected.name,empty.getString("status"))
                    if (id in onDemand) assertEquals(id,0,empty.getInt("total"))
                    assertTrue(id,page.toString().length <= 6000)
                    assertIndexed(path, trace, provider)
                    if (days == 30) baseline[id] = trace.reads to elapsed else {
                        val (reads,ms) = baseline.getValue(id)
                        assertEquals("$id 读取行数随历史增长",reads,trace.reads)
                        assertTrue("$id 窗口查询耗时异常：$ms / $elapsed",elapsed <= ms*1.5+5)
                        println("ASK267 $id rows=$reads/${trace.reads} ms=$ms/$elapsed")
                    }
                    assertTrue(id,provider.query(AskRange("2020-01-01","2020-01-02"), emptyList(),1).records.isEmpty())
                    val limited = catalog.execute(Obj(args.toString()).put("limit",1), mutableListOf())
                    assertEquals(id,1,limited.getJSONArray("results").length())
                    if (rows.length()>1) assertTrue(id,limited.getString("status") == "truncated")
                    assertTrue(id,provider.daySummary(kotlinx.datetime.LocalDate(2024,1,15))!!.source.quote.length <= 160)
                    assertTrue(id,provider.daySummary(kotlinx.datetime.LocalDate(2020,1,1)) == null)
                }
            }
            // 超过旧工具的 40 行上限，关键词降级的明细和结构化筛选均给出全部匹配数。
            for ((id, term) in mapOf("items" to "事项", "lines" to "原话", "events" to "会议")) {
                val query = Obj().put("source",id).put("keywords",Arr(listOf(term))).put("mode","stats").put("limit",1)
                val refs = mutableListOf<AskSource>()
                val page = catalog.execute(query,refs)
                assertEquals(id,365,page.getInt("total"))
                assertEquals(id,365L,refs.single().id)
            }
            for (reason in listOf(MissingReason.disabled, MissingReason.no_permission, MissingReason.privacy_off)) {
                blocked = reason
                val guarded = AskSourceCatalog(catalog.providers.map { source ->
                    object : AskSourceProvider by source {
                        override suspend fun status() = SourceStatus(reason)
                        override suspend fun query(range: AskRange, keywords: List<String>, limit: Int, filters: Obj): AskPage =
                            error("关闭后仍读取 ${info.id}")
                        override suspend fun stats(range: AskRange, filters: Obj): AskPage = error("关闭后仍统计 ${info.id}")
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
                    assertEquals(id,reason.name,result.getString("status"))
                    assertEquals(id,0,result.getInt("shown"))
                    val provider = catalog.provider(id)
                    val range = AskRange("2024-01-15","2024-01-16")
                    assertEquals(id,reason.name,provider.stats(range).metadata.getString("reason"))
                    assertNull(id,provider.daySummary(kotlinx.datetime.LocalDate(2024,1,15)))
                }
            }
        } finally { db.close(); android.database.sqlite.SQLiteDatabase.deleteDatabase(path) }
    }
}
