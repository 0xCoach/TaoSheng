@file:OptIn(kotlin.time.ExperimentalTime::class)
package app.resound.night

import androidx.room.deferredTransaction
import androidx.room.useReaderConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import app.resound.data.observeNightFeedbackCounts
import app.resound.data.readSql
import app.resound.data.writeSql
import app.resound.data.writeTransaction
import app.resound.platform.FileRef
import app.resound.platform.ZoneHistory
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.*
import kotlinx.serialization.encodeToString
import kotlin.time.Instant

class NightInsightsStore(val store: NightStore,private val now: ()->Long,private val zones: ()->ZoneHistory,
    private val loudest: suspend (Long)->Pair<FileRef,Boolean>?,
    private val exporter: suspend (Long,String)->FileRef? = { _,_->null }) : NightInsights {
    private val dao get()=store.dao
    private val json get()=store.json
    override val tags=dao.tags().map {it.map {NightTag(it.id,it.name,it.preset)}}
    suspend fun initialize() = store.db.writeTransaction { if(dao.tagList().isEmpty())NightTags.presets.forEach {dao.insertTag(NightTagRow(name=it,preset=true))} }
    override suspend fun createTag(name: String): Result<NightTag> = runCatching { store.db.writeTransaction {
        val text=name.trim();require(text.isNotBlank() && text.length<=120)
        require(dao.tagList().none {it.name==text}) {"标签已存在"};require(dao.tagList().count {!it.preset}<20) {"最多自建 20 个标签"}
        val id=dao.insertTag(NightTagRow(name=text,preset=false));NightTag(id,text,false)
    } }
    override suspend fun deleteTag(tagId: Long) {
        store.db.writeTransaction {
            val ids=dao.taggedNights(tagId)
            dao.deleteTag(tagId)
            for(id in ids) refreshTags(id)
            refreshWeekPrivacy()
        }
        store.notifyChanged()
    }
    override suspend fun setTag(nightId: Long,tagId: Long,on: Boolean) {require(dao.get(nightId)!=null && dao.tagList().any {it.id==tagId});dao.tagLink(NightTagLink(nightId,tagId,if(on)"on" else "off"));refreshTags(nightId);store.notifyChanged()}
    override suspend fun dismissSuggestion(nightId: Long,tagId: Long) {dao.tagLink(NightTagLink(nightId,tagId,"dismissed"));touch(nightId)}
    private suspend fun touch(id: Long) {dao.get(id)?.let {dao.update(it.copy(updatedAt=now()))}}
    private suspend fun refreshTags(id: Long) {
        val row=dao.get(id) ?: return;val chosen=dao.tagLinks(id).filter {it.state=="on"}.map {it.tagId}.toSet()
        val tags=dao.tagList().filter {it.id in chosen}.map {NightTag(it.id,it.name,it.preset)}
        dao.update(row.copy(payload=json.encodeToString(store.summary(row).copy(tags=tags)),updatedAt=now()))
    }
    suspend fun suggest(id: Long,text: String) {
        val existing=dao.tagLinks(id).map {it.tagId}.toSet()
        NightTags.suggest(text,dao.tagList().map {NightTag(it.id,it.name,it.preset)}).filter {it.id !in existing}.forEach {dao.tagLink(NightTagLink(id,it.id,"suggested"))};touch(id)
    }
    override fun findings(): Flow<List<TagFinding>> = combine(dao.observe(),tags) {n,t->NightTags.findings(n.map(store::summary),t)}
    override fun weeklyReports():Flow<List<WeeklyReport>> = store.db.invalidationTracker.createFlow("night_weeks").map {
        store.db.useReaderConnection { connection -> connection.deferredTransaction {
            buildList {
                // 主键为 ISO 日期，逐页按原来的倒序返回。
                var before=Char.MAX_VALUE.toString()
                while(true) {
                    currentCoroutineContext().ensureActive()
                    val page=dao.weekPage(before)
                    for(row in page) add(json.decodeFromString<WeeklyReport>(row.payload))
                    if(page.size<64) break
                    before=page.last().weekStart
                }
            }
        } }
    }.flowOn(Dispatchers.Default)
    /** Android 在订阅前选择当前模型。旧版反馈仍供对应旧片段使用。 */
    private var tinyScores = false
    fun useTinyScores() { tinyScores = true }
    override val personal = combine(dao.personal(), store.db.observeNightFeedbackCounts(), dao.excludedCounts(), store.settings) { rows, feedback, counts, settings ->
        PersonalKind.entries.map { kind ->
            val key = if (tinyScores) TinyNightScores.key(kind.name) else kind.name
            val row = rows.find { it.kind == key }
            val model = row?.let { json.decodeFromString<PersonalWeights>(it.payload) }
            val yes = feedback["$key:1"] ?: 0
            val no = feedback["$key:0"] ?: 0
            PersonalModelStatus(kind, yes, no, settings.personalModel && model?.active == true && yes >= 20 && no >= 10,
                model?.accuracy, model?.ruleAccuracy, row?.trainedAt, counts.find { it.kind == kind.name }?.count ?: 0)
        }
    }

    override suspend fun resetPersonal() = store.personalGate.withLock {
        store.db.writeTransaction {
            dao.clearPersonal()
            dao.clearFeedback()
            dao.clearPersonalJudgments()
            for (id in dao.vetoedNights()) {
                dao.clearVetoes(id)
                store.recompute(id)
            }
        }
        store.notifyChanged()
    }

    override suspend fun startDream(nightId: Long): Dream {
        require(dao.get(nightId)!=null);val at=now();val d=Dream(0,nightId,at,null,emptyList(),true)
        val id=dao.insertDream(NightDreamRow(nightId=nightId,at=at,until=at+180_000,payload=json.encodeToString(d)));touch(nightId);return d.copy(id=id)
    }
    override suspend fun writeDream(nightId: Long,text: String): Dream {
        require(dao.get(nightId)!=null && text.isNotBlank());val at=now();val d=Dream(0,nightId,at,text.trim(),emptyList(),false)
        val id=dao.insertDream(NightDreamRow(nightId=nightId,at=at,until=at,payload=json.encodeToString(d)));touch(nightId);store.notifyChanged();return d.copy(id=id)
    }
    override suspend fun deleteDream(dreamId: Long) {val d=dao.dream(dreamId) ?: return;dao.deleteDream(dreamId);touch(d.nightId);store.notifyPrivacyChanged()}
    suspend fun refreshChangedDreams() = DreamRefresh(store.db).refresh(now(), ::refreshDream)
    suspend fun refreshDreams(nightId: Long) {
        for (row in dao.dreams(nightId)) if (row.until > row.at) refreshDream(row)
    }
    private suspend fun refreshDream(row: NightDreamRow) {
            val nightId = row.nightId
            val segments=store.db.capture().segments(row.at,row.until).first().filter {it.importRecordId==null && it.startAt>=row.at && it.startAt<row.until}
            val lines=segments.flatMap {store.db.voiceprint().lines(it.id)}
            val pending=now()<row.until || segments.any {it.status !in setOf("Done","Empty","SkippedEnv","SkippedPlayback")}
            val d=Dream(row.id,nightId,row.at,lines.takeIf {it.isNotEmpty()}?.joinToString(" ") {it.text},segments.map {it.id},pending)
            val payload=json.encodeToString(d)
            if(payload!=row.payload) {dao.updateDream(row.copy(payload=payload));touch(nightId);store.notifyChanged()}
    }
    override suspend fun loudestClip(nightId: Long)=loudest(nightId)
    override suspend fun exportClip(clipId: Long,name: String)=exporter(clipId,name)
    override suspend fun muteBreakNotice() {dao.notice(NightNoticeRow("break",now(),true));store.notifyChanged()}
    override fun trend(from: LocalDate,to: LocalDate)=store.nights(from,to).map {n->n.sortedBy {it.date}.map {s->NightPoint(s.date,s.times?.bedtime,s.times?.onset,s.times?.wake,s.sleepMillis,s.snoreMillis,s.coughCount,s.awakeCount,s.snoreBreaks,s.confidence,s.tags.map {it.name},s.times?.onsetAtWindowStart==true)}}
    override suspend fun doctorReport(from: LocalDate,to: LocalDate): DoctorReport {
        require(from<=to);val all=dao.latestNights(60).map(store::summary);val nights=store.nights(from,to).first().sortedBy {it.date}
        data class Clip(val key: String,val db: Int,val ref: FileRef,val info: DoctorClip)
        val clips=mutableListOf<Clip>();val drawn=mutableListOf<DoctorNight>()
        for(n in nights) {
            // 只算入睡到起床之间的事件；起床以后的声音不进医生那页
            val t=n.times
            val events=store.detail(n.id)?.events.orEmpty().filter { e-> t==null || e.start>=t.bedtime && e.start<t.wake }
            for(e in events.filter {it.feedback==Feedback.Yes && it.clipId!=null})store.audio(e.clipId!!)?.let {clips+=Clip("${n.date}:${e.kind}",e.aboveBackgroundDb ?: 0,it,DoctorClip(e.start,e.kind))}
            drawn+=DoctorNight(n,events.filter {it.kind==NightEventKind.Snore && it.feedback!=Feedback.No}.map {NightSpan(it.start,it.end)},events.filter {it.kind==NightEventKind.Awake}.map {NightSpan(it.start,it.end)})
        }
        // 先按响度挑最典型的 5 段，再按时间排，医生看着顺
        val picked=(clips.sortedByDescending {it.db}.distinctBy {it.key}+clips.sortedByDescending {it.db}).distinctBy {it.ref}.take(5).sortedBy {it.info.at}
        return DoctorReport(from,to,NightExports.doctor(from,to,nights,zones()),picked.map {it.ref},drawn,
            NightTags.findings(all,dao.tagList().map {NightTag(it.id,it.name,it.preset)}).take(3),picked.map {it.info})
    }
    suspend fun finishWeek(report: WeeklyReport,state: NightWeekState) = store.db.writeTransaction {
        val nights=store.nights(report.weekStart.minus(28,DateTimeUnit.DAY),report.weekStart.plus(6,DateTimeUnit.DAY)).first()
        val findings=NightTags.findings(dao.latestNights(60).map(store::summary),dao.tagList().map { NightTag(it.id,it.name,it.preset) })
        val next=NightWeeks.build(report.weekStart,nights,findings,zones(),report.createdAt)
        if(next==null)dao.deleteWeek(report.weekStart.toString())
        else dao.week(NightWeekRow(report.weekStart.toString(),json.encodeToString(if(next.markdown==state.ruleMarkdown)report else next),json.encodeToString(state.copy(phase="ready",ruleMarkdown=next.markdown))))
    }
    suspend fun refreshWeekPrivacy() = store.db.writeTransaction { NightWeekPrivacy.refresh(store,zones()) }
    suspend fun weeks(at: Long): List<WeeklyReport> {
        val history=zones()
        val local=Instant.fromEpochMilliseconds(at).toLocalDateTime(history.zoneAt(at))
        val due=NightWeeks.due(local.date,local.hour).filter { dao.weekExists(it.toString()).not() }
        if (due.isEmpty()) return emptyList()
        val nights=store.nights(due.min().minus(28,DateTimeUnit.DAY), due.max().plus(6,DateTimeUnit.DAY)).first()
        val findings=NightTags.findings(dao.latestNights(60).map(store::summary),dao.tagList().map {NightTag(it.id,it.name,it.preset)})
        return due.mapNotNull {NightWeeks.build(it,nights,findings,history,at)}
    }
}

@kotlinx.serialization.Serializable
data class NightWeekState(val requestId: String,val phase: String,val ruleMarkdown: String)

/** 删除来源时与删除操作同一事务，防止本机列表或随后推送继续读出旧周报。 */
object NightWeekPrivacy {
    suspend fun refresh(store: NightStore,zones: ZoneHistory) = store.db.writeTransaction {
        val db=store.db
        val dao=store.dao
        val json=store.json
        val zone=json.encodeToString(zones.changes) + zones.zoneAt(0).id
        if (!db.readSql("SELECT 1 FROM sqlite_master WHERE name='week_refresh_state'") { it.step() }) {
            db.writeSql("CREATE TABLE week_refresh_state(zone TEXT,findings TEXT)")
            db.writeSql("INSERT INTO week_refresh_state VALUES(NULL,NULL)")
            db.writeSql("CREATE TABLE week_refresh_days(day TEXT PRIMARY KEY)")
            for ((table, column) in listOf("nights" to "date","night_weeks" to "weekStart","night_tags" to null)) {
                for (op in listOf("INSERT","UPDATE","DELETE")) {
                    fun mark(prefix: String): String {
                        val value = column?.let { "$prefix.$it" } ?: "'tags'"
                        return "INSERT INTO week_refresh_days SELECT $value WHERE NOT EXISTS(SELECT 1 FROM week_refresh_days WHERE day=$value);"
                    }
                    val commands = buildString {
                        if(op!="INSERT") appendLine(mark("OLD"))
                        if(op!="DELETE") appendLine(mark("NEW"))
                    }
                    db.writeSql("CREATE TRIGGER week_refresh_${table}_$op AFTER $op ON $table BEGIN $commands END")
                }
            }
            // INSERT OR REPLACE 可按 id 覆盖另一日期，默认不会触发隐式 DELETE。
            db.writeSql("""CREATE TRIGGER week_refresh_nights_replace BEFORE INSERT ON nights BEGIN
                INSERT INTO week_refresh_days SELECT date FROM nights WHERE id=NEW.id
                AND NOT EXISTS(SELECT 1 FROM week_refresh_days WHERE day=nights.date); END""")
        }
        val prior=db.readSql("SELECT zone,findings FROM week_refresh_state") { c ->
            check(c.step()); (if(c.isNull(0)) null else c.getText(0)) to (if(c.isNull(1)) null else c.getText(1))
        }
        val changed=db.readSql("SELECT day FROM week_refresh_days") { c->buildList { while(c.step()) add(c.getText(0)) } }
        if (changed.isEmpty() && prior.first==zone) return@writeTransaction
        val tags=dao.tagList().map { NightTag(it.id,it.name,it.preset) }
        val findings=NightTags.findings(dao.latestNights(60).map(store::summary),tags)
        val signature=json.encodeToString(findings)
        val weeks=if(prior.first!=zone || prior.second!=signature) dao.weeks().first()
            else changed.filter { it!="tags" }.flatMap { value ->
                val day=LocalDate.parse(value)
                dao.weeksBetween(day.minus(6,DateTimeUnit.DAY).toString(),day.plus(28,DateTimeUnit.DAY).toString())
            }.distinctBy { it.weekStart }
        for(row in weeks) {
            val old=json.decodeFromString<WeeklyReport>(row.payload)
            val nights=store.nights(old.weekStart.minus(28,DateTimeUnit.DAY),old.weekStart.plus(6,DateTimeUnit.DAY)).first()
            val next=NightWeeks.build(old.weekStart,nights,findings,zones,old.createdAt)
            if(next==null)dao.deleteWeek(row.weekStart)
            else {
                val state=runCatching {json.decodeFromString<NightWeekState>(row.pushState)}.getOrNull()
                if(state!=null && state.ruleMarkdown!=next.markdown)dao.week(row.copy(payload=json.encodeToString(next),pushState=json.encodeToString(state.copy(phase="ready",ruleMarkdown=next.markdown))))
            }
        }
        db.writeSql("UPDATE week_refresh_state SET zone=?,findings=?",arrayOf(zone,signature))
        db.writeSql("DELETE FROM week_refresh_days")
    }
}
