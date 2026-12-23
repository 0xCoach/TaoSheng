package app.resound.night

import app.resound.testing.cancelAndWait
import android.app.Application
import app.resound.data.*
import app.resound.platform.*
import app.resound.push.nightWeekPayload
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.datetime.LocalDate
import kotlinx.serialization.encodeToString
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],manifest=Config.NONE,application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class Night203AndroidTest {
    @Test fun dreamUsesExistingSegmentsAndDeletionRewritesThread()=runBlocking(Dispatchers.IO) {
        val context=RuntimeEnvironment.getApplication();val db=CaptureDatabase.open(context,"night203-dream.db")
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default);var now=1_000_000L;var refreshes=0
        val zones=ZoneHistory(emptyList(),"UTC")
        val store=NightStore(db,scope,NightSettings(),{}, {},{now},{zones},{true},{FileRef("/private/$it")},{error("unused")},{},{refreshes++},MutableStateFlow(emptyList()))
        val insights=NightInsightsStore(store,{now},{zones},{null})
        try {
            val id=store.create(NightSession(0,0,0,now),LocalDate(2026,11,17));store.recompute(id)
            insights.refreshChangedDreams()
            val dream=insights.startDream(id)
            db.capture().segment(SegmentEntity(101,now+1000,now+2000,"phone","dream.pcm",10,"Done"))
            db.capture().segment(SegmentEntity(102,now+181_000,now+182_000,"phone","later.pcm",10,"Done"))
            db.transcribe().insertLines(listOf(TranscriptLineEntity(segmentId=101,startAt=now+1000,endAt=now+2000,text="梦见海边",speakerTag=null)))
            now+=200_000;insights.refreshChangedDreams()
            val actual=store.detail(id)!!.dreams.single();assertEquals(listOf(101L),actual.segmentIds);assertEquals("梦见海边",actual.text);assertFalse(actual.transcribing)
            now+=60*86_400_000L
            db.transcribe().editLineText(db.voiceprint().lines(101).single().id,"修改旧日逐字稿",now)
            insights.refreshChangedDreams()
            assertEquals("修改旧日逐字稿",store.detail(id)!!.dreams.single().text)
            db.transcribe().deleteLines(101)
            insights.refreshChangedDreams()
            assertNull(store.detail(id)!!.dreams.single().text)
            assertEquals(0, db.readSql("SELECT COUNT(*) FROM dream_refresh WHERE due<=?",arrayOf(now)) { it.step();it.getInt(0) })
            insights.deleteDream(dream.id);assertTrue(store.detail(id)!!.dreams.isEmpty());assertTrue(refreshes>0)
            insights.initialize();repeat(20) {assertTrue(insights.createTag("自建$it").isSuccess)};assertTrue(insights.createTag("超额").isFailure)
        } finally {scope.cancelAndWait();db.close();context.deleteDatabase("night203-dream.db")}
    }
    /** #59：实时外放判定失灵时，“设备播放记录”里在放节目的那段人声不算梦话；旧的误判在重算时清掉 */
    @Test fun voiceDuringRecordedPlaybackIsNotSleepTalk()=runBlocking(Dispatchers.IO) {
        val context=RuntimeEnvironment.getApplication();val db=CaptureDatabase.open(context,"night220-talk.db")
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default);val t=1_000_000L
        val store=NightStore(db,scope,NightSettings(),{}, {},{t},{ZoneHistory(emptyList(),"UTC")},{true},{FileRef("/private/$it")},{error("unused")},{},{},MutableStateFlow(emptyList()))
        try {
            val id=store.create(NightSession(t,t,t,t+3_600_000),LocalDate(2026,11,22))
            db.capture().segment(SegmentEntity(201,t+60_000,t+70_000,"phone","show.pcm",10,"Done"))
            db.capture().segment(SegmentEntity(202,t+3_000_000,t+3_005_000,"phone","talk.pcm",10,"Done"))
            store.refreshSpeech(id)
            assertEquals(2,store.detail(id)!!.events.count { it.kind==NightEventKind.SleepTalk })
            db.screenTime().insertPlayback(app.resound.screentime.PlaybackRow(sessionKey="k",pkg="com.ss.android.ugc.aweme",name="抖音",title=null,subtitle=null,
                fromAt=t,untilAt=t+2_400_000,lastSeenAt=t+2_400_000))
            store.refreshSpeech(id)
            assertEquals(listOf(202L),store.detail(id)!!.events.filter { it.kind==NightEventKind.SleepTalk }.map { it.segmentId })
        } finally {scope.cancelAndWait();db.close();context.deleteDatabase("night220-talk.db")}
    }
    @Test fun deletingSourceRemovesDerivedWeekAndPersonalWeightsAtomically()=runBlocking(Dispatchers.IO) {
        val context=RuntimeEnvironment.getApplication();val db=CaptureDatabase.open(context,"night203-privacy.db")
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default);val zones=ZoneHistory(emptyList(),"UTC")
        val store=NightStore(db,scope,NightSettings(),{}, {},{100L},{zones},{true},{FileRef(it)},{error("unused")},{},{},MutableStateFlow(emptyList()))
        try {
            val ids=(2..4).map { day ->
                val id=store.create(NightSession(0,0,0,28_800_000),LocalDate(2026,11,day))
                val row=db.night().get(id)!!
                val summary=store.summary(row).copy(state=NightState.Ready,times=NightTimes(0,600_000,28_800_000,true),sleepMillis=28_200_000,confidence=NightConfidence.Good)
                db.night().update(row.copy(state="Ready",payload=store.json.encodeToString(summary)));id
            }
            val report=NightWeeks.build(LocalDate(2026,11,2),db.night().all().map(store::summary),emptyList(),zones,100)!!
            db.night().week(NightWeekRow(report.weekStart.toString(),store.json.encodeToString(report),store.json.encodeToString(NightWeekState("unique","ready",report.markdown))))
            db.night().personal(NightPersonalRow("Snore","{}",1,30))
            db.night().feedback(NightFeedbackRow(nightId=ids.first(),eventId=999,kind="Snore",yes=true,scores=byteArrayOf(),features="{}",at=1))
            store.deleteNight(ids.first())
            assertTrue(db.night().weeks().first().isEmpty());assertTrue(db.night().personal().first().isEmpty())
        } finally {scope.cancelAndWait();db.close();context.deleteDatabase("night203-privacy.db")}
    }
    @Test fun nightlyRecomputeRetainsMedianAfterEditAndDeletion()=runBlocking(Dispatchers.IO) {
        val context=RuntimeEnvironment.getApplication()
        val db=CaptureDatabase.open(context,"night266-baseline.db")
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val zones=ZoneHistory(emptyList(),"UTC")
        val store=NightStore(db,scope,NightSettings(),{}, {},{100L},{zones},{true},{FileRef(it)},{error("unused")},{},{},MutableStateFlow(emptyList()))
        try {
            val original=NightTimes(0,0,28_800_000,true)
            val ids=listOf(110L,870L,210L,330L,420L).mapIndexed { i,correction ->
                val session=NightSession(0,0,0,28_800_000).copy(originalTimes=original)
                val id=store.create(session,LocalDate(2026,11,i+1))
                val row=requireNotNull(db.night().get(id))
                val summary=store.summary(row).copy(times=original.copy(onset=correction,editedOnset=true))
                db.night().update(row.copy(payload=store.json.encodeToString(summary)))
                id
            }
            val current=store.create(NightSession(0,0,0,28_800_000),LocalDate(2026,11,6))
            suspend fun measured(): Long {
                store.recompute(current)
                return db.readSql("""SELECT (max(lo.corr)+coalesce(
                    CASE WHEN s.lo=s.hi THEN (SELECT min(corr) FROM night_base WHERE half=1 AND kind='night') END,max(lo.corr)))/2
                    FROM night_base lo JOIN night_base_sizes s ON s.kind=lo.kind WHERE lo.half=0 AND lo.kind='night'""") { c ->
                    check(c.step());c.getLong(0)
                }
            }
            assertEquals(330L,measured())
            db.night().delete(ids[3])
            assertEquals(315L,measured())
            val row=requireNotNull(db.night().get(ids[0]))
            val changed=store.summary(row).copy(times=original.copy(onset=900L,editedOnset=true))
            db.night().update(row.copy(payload=store.json.encodeToString(changed)))
            assertEquals(645L,measured())
        } finally {scope.cancelAndWait();db.close();context.deleteDatabase("night266-baseline.db")}
    }

    @Test fun weekFolderPathAndWebhookContainOnlyText() {
        val week=WeeklyReport(LocalDate(2026,12,28),3,"规则文字",null,"可以试试侧睡",false,0)
        assertEquals("周报/2026-W53.md",NightWeeks.path(week.weekStart))
        val payload=nightWeekPayload(week);assertEquals("night_week",payload.getString("type"));assertFalse(payload.has("audio"));assertEquals("规则文字",payload.getString("markdown"))
    }
}
