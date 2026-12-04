package app.resound.push

import android.app.Application
import app.resound.data.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.time.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],manifest=Config.NONE,application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PublicationChangesTest {
    @Test fun reminderReceiptSurvivesLegacyImportAndOnlySuppressesTheSentVersion() {
        val file=java.io.File(RuntimeEnvironment.getApplication().cacheDir,"reminders-266.db")
        fun candidates(sent:org.json.JSONObject):List<SubscriptionReminder> {
            val remaining=listOf("evening:v1","evening:v2").filterNot(sent::has)
            return if (remaining.isEmpty()) emptyList() else listOf(SubscriptionReminder("evening",1,"合成",remaining))
        }
        val ledger=ReminderLedger(file)
        val pending=ledger.candidates(org.json.JSONObject().put("evening:v1",1),::candidates).single()
        assertEquals(listOf("evening:v2"),pending.keys)
        ledger.remember(pending.keys,2)
        assertTrue(ReminderLedger(file).candidates(null,::candidates).isEmpty())
    }

    @Test fun legacyReceiptsCanBePatchedAndArchivedById() {
        val context:android.content.Context=RuntimeEnvironment.getApplication()
        val file=java.io.File(context.cacheDir,"receipts-test/channel.json")
        file.parentFile!!.mkdirs()
        file.writeText("""{"records":{"7":{"path":"a","day":"2020-01-01","audio":true},"8":{"path":"b","day":"2020-01-02","audio":true}}}""")
        val groups=listOf("records","dailyHash","history")
        val first=PublicationStateFile(file,groups)
        first.ids(listOf(7))
        assertEquals(1,first.json.getJSONObject("records").length())
        first.json.getJSONObject("records").getJSONObject("7").put("textHash","changed")
        first.save()
        val again=PublicationStateFile(file,groups)
        assertEquals(2,again.verified())
        again.archive("old","new")
        assertEquals(0,again.verified())
        val archived=again.archived(listOf(7)).values.single()
        assertEquals("old",archived.first)
        assertEquals(setOf("7"),archived.second.keys().asSequence().toSet())
        assertEquals("changed",archived.second.getJSONObject("7").getString("textHash"))
        assertEquals("b",again.archived(listOf(8)).values.single().second.getJSONObject("8").getString("path"))
    }

    @Test fun categoryFolderReplaysOnlyTouchedDaysAndMatchesAFullRenderAfterDeletion() = runBlocking {
        val context=RuntimeEnvironment.getApplication()
        val directory=java.io.File(context.cacheDir, "category-channel").apply { mkdirs() }
        val database=CaptureDatabase.open(context,"category-folder.db")
        val zone=ZoneOffset.UTC
        val today=LocalDate.of(2026,11,22)
        val days=listOf(today.minusDays(90),today.minusDays(50),today.minusDays(3))
        val subscription=PushSubscription(records=setOf(RecordKind.Timeline,RecordKind.Starred),backfillDays=null,fullCheckAt=null)
        val channel=PushChannel(1,PushKind.MarkdownFolder,"测试",true,emptySet(),PushFormat.Markdown,"",subscription=subscription)
        val values=mapOf("url" to "https://test.example/dav/", "folder" to "synthetic", "account" to "sample", "password" to "sample")
        val client=okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                .body(okhttp3.ResponseBody.create(null,"")).build()
        }.build()
        val prior=app.resound.platform.HistoricalZones.history
        try {
            app.resound.platform.HistoricalZones.history = { app.resound.platform.ZoneHistory(emptyList(),"UTC") }
            val at=today.atStartOfDay(zone).toInstant().toEpochMilli()
            for ((i,date) in days.withIndex()) {
                val start=date.atTime(9,0).toInstant(zone).toEpochMilli()
                database.memory().insertEvent(MemoryEventEntity(i+1L,start,start+1000,"工作","合成$i","摘要","[]","[]",null,null,null,false,false,start,"test",starred=true))
            }
            val runtime=SubscriptionRuntime(context.getSharedPreferences("category-run",0),directory,{ channel },{ channel to values },
                PushTransport(client),{ _,_,_-> },{ _,_,_-> },{ at },{ zone })
            var fullReads=0
            runtime.publicationDates = { from, through, sub -> fullReads++; database.publicationDates(from, through, sub) }
            runtime.archiveSource={ date,lines,_,_ ->
                val start=date.atStartOfDay(zone).toInstant().toEpochMilli()
                database.push().snapshot(start,lines,archived=date,end=start+86_400_000L)
            }
            runtime.publicationChanges=PublicationChanges(database)
            runtime.run(1,manual=false).getOrThrow()
            database.writeSql("DELETE FROM memory_events WHERE id=1")
            database.writeSql("UPDATE memory_events SET title='已更新' WHERE id=3")
            runtime.run(1,manual=false).getOrThrow()
            assertEquals(1,fullReads)
            val data=database.push().snapshot(Long.MIN_VALUE,false).select(subscription,null,today,zone)
            val expected=MemoryFolder(today,zone).generate(data,subscription)
            val actual=PushSyncState(java.io.File(directory,"1.json"),indexed=true).templates
            assertEquals(expected.keys,actual.keys().asSequence().toSet())
            for ((path,body) in expected) assertEquals(path,body,actual.getString(path))
        } finally {
            app.resound.platform.HistoricalZones.history=prior
            database.close()
        }
    }

    @Test fun fullWebhookReplaysAllDatesInOrderFromChangedDayCache() = runBlocking {
        val context=RuntimeEnvironment.getApplication()
        val directory=java.io.File(context.cacheDir,"replay-channel").apply { mkdirs() }
        val database=CaptureDatabase.open(context,"replay-channel.db")
        val zone=ZoneOffset.UTC
        val today=LocalDate.of(2026,11,22)
        val days=(0..9).map { today.minusDays(120L-it*10L) }
        val subscription=PushSubscription(records=setOf(RecordKind.Timeline),incremental=false,backfillDays=null,fullCheckAt=null)
        val channel=PushChannel(1,PushKind.Webhook,"测试",true,emptySet(),PushFormat.Json,"",subscription=subscription)
        val messages=mutableListOf<org.json.JSONObject>()
        val client=okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val buffer=okio.Buffer()
            chain.request().body!!.writeTo(buffer)
            messages.add(org.json.JSONObject(buffer.readUtf8()))
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                .body(okhttp3.ResponseBody.create(null,"")).build()
        }.build()
        val prior=app.resound.platform.HistoricalZones.history
        try {
            app.resound.platform.HistoricalZones.history={ app.resound.platform.ZoneHistory(emptyList(),"UTC") }
            for((i,date) in days.withIndex()) {
                val start=date.atTime(9,0).toInstant(zone).toEpochMilli()
                database.memory().insertEvent(MemoryEventEntity(i+1L,start,start+1000,"工作","原文$i","摘要","[]","[]",null,null,null,false,false,start,"test"))
            }
            val runtime=SubscriptionRuntime(context.getSharedPreferences("replay-run",0),directory,{ channel },
                { channel to mapOf("url" to "https://example.test/hook") },PushTransport(client),{ _,_,_-> },{ _,_,_-> },
                { today.atStartOfDay(zone).toInstant().toEpochMilli() },{ zone })
            var fullReads=0
            runtime.publicationDates = { from, through, sub -> fullReads++; database.publicationDates(from, through, sub) }
            runtime.archiveSource={ date,lines,_,_ ->
                val start=date.atStartOfDay(zone).toInstant().toEpochMilli()
                database.push().snapshot(start,lines,archived=date,end=start+86_400_000L)
            }
            runtime.publicationChanges=PublicationChanges(database)
            runtime.run(1,manual=false).getOrThrow()
            assertEquals(days.map(LocalDate::toString),messages.map { it.getString("date") })
            val old=messages.last().toString()
            messages.clear()
            database.writeSql("DELETE FROM memory_events WHERE id=1")
            database.writeSql("UPDATE memory_events SET title='改过的内容' WHERE id=2")
            runtime.run(1,manual=false).getOrThrow()
            assertEquals(days.map(LocalDate::toString),messages.map { it.getString("date") })
            assertTrue(messages.first().getString("markdown").contains("当天已无记录"))
            assertTrue(messages[1].getString("markdown").contains("改过的内容"))
            assertEquals(old,messages.last().toString())
            messages.clear()
            runtime.run(1,manual=false).getOrThrow()
            assertEquals(days.drop(1).map(LocalDate::toString),messages.map { it.getString("date") })
            assertEquals(1,fullReads)
        } finally { app.resound.platform.HistoricalZones.history=prior;database.close() }
    }

    @Test fun oldTranscriptAndReplacementNotifyIndependentTargets() = runBlocking {
        val context=RuntimeEnvironment.getApplication()
        val name="publication-change.db"
        val db=CaptureDatabase.open(context,name)
        try {
            val journal=PublicationChanges(db)
            val zone=ZoneOffset.UTC
            val first=journal.seal(null,zone)
            assertNull(first.days)
            val day=86_400_000L
            val s=SegmentEntity(10,day,day+1000,"mic","/synthetic/change.ogg",4,"Done")
            db.capture().segment(s)
            db.transcribe().insertLines(listOf(TranscriptLineEntity(id=5,segmentId=10,startAt=day,endAt=day+500,text="合成",speakerTag=null)))
            val second=journal.seal(first.token,zone)
            assertEquals(setOf(LocalDate.ofEpochDay(1)),second.days)
            assertEquals(emptySet<LocalDate>(),journal.seal(second.token,zone).days)
            db.skills().save(app.resound.skills.SkillCardRow(9,"skill",1,"卡片","",15,"test",15*day,null,"标题","摘要","[]","{}","[5]",15*day,false))
            val afterCard=journal.seal(second.token,zone)
            db.transcribe().editLineText(5,"已修改",10*day)
            db.capture().segment(s.copy(startAt=4*day,endAt=4*day+1000))
            val changed=setOf(LocalDate.ofEpochDay(1),LocalDate.ofEpochDay(4),LocalDate.ofEpochDay(15))
            assertEquals(changed,journal.seal(afterCard.token,zone).days)
            assertEquals(changed,journal.seal(first.token,zone).days)
            assertNull(journal.seal(first.token,ZoneId.of("Asia/Shanghai")).days)
        } finally { db.close();context.deleteDatabase(name) }
    }
}
