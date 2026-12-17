package app.resound.topic

import app.resound.data.CaptureDatabase
import app.resound.data.RecordingOrigin
import app.resound.data.readSql
import app.resound.data.writeSql
import app.resound.data.writeTransaction

/** 迟到原话只重查其所在时段的专题。取消、删除与检查点清理标记同事务。 */
class TopicMaintenance(private val db: CaptureDatabase) {
    companion object {
        private const val DAY_MILLIS=86_400_000L
        const val AFFECTED_TOPICS="""INSERT OR IGNORE INTO topic_dirty SELECT s.topicId FROM topic_dirty_day d
            CROSS JOIN topic_spans s ON s.startAt>=d.id*$DAY_MILLIS-(SELECT duration FROM topic_bound)
            AND s.startAt<(d.id+1)*$DAY_MILLIS AND s.endAt>d.id*$DAY_MILLIS
            CROSS JOIN topics t ON t.id=s.topicId WHERE instr(t.sources, ',' || d.origin || ',')>0"""
        const val LATE_TOPICS="""INSERT OR IGNORE INTO topic_late SELECT t.id FROM topic_dirty d CROSS JOIN topics t ON t.id=d.id
            WHERE t.status='Done' AND EXISTS (SELECT 1 FROM topic_spans ts
            CROSS JOIN transcript_lines l INDEXED BY index_transcript_lines_startAt ON l.startAt>=ts.startAt AND l.startAt<ts.endAt
            CROSS JOIN segments s ON s.id=l.segmentId WHERE ts.topicId=t.id AND ${TopicSources.MATCH} AND s.status='Done'
            AND l.voiceInputPendingUntil IS NULL AND (l.eventId IS NOT t.eventId OR l.digestedAt IS NULL))"""
    }
    private val day=DAY_MILLIS
    private suspend fun ids(sql:String,vararg args:Any?)=db.readSql(sql,args) { c ->
        buildList { while(c.step()) add(c.getLong(0)) }
    }
    private fun triggers(): Map<String,String> = buildMap {
        for (op in listOf("INSERT","UPDATE","DELETE")) for (table in listOf("topics","topic_spans","transcript_lines","segments")) {
            val columns=when(table) {
                "topics" -> "id,status,eventId,sources"
                "topic_spans" -> "id,topicId,startAt,endAt"
                "transcript_lines" -> "id,startAt,segmentId,eventId,digestedAt,voiceInputPendingUntil"
                else -> "id,status,importRecordId"
            }
            val operation=if(op=="UPDATE") "UPDATE OF $columns" else op
            val name="topic_track_source_${table}_$op"
            val statements=mutableListOf<String>()
            fun calendar(start:String)="($start/$day - (($start)<0 AND ($start)%$day!=0))"
            fun mark(tableName:String, select:String):String =
                "INSERT INTO $tableName SELECT DISTINCT candidate FROM ($select) WHERE candidate IS NOT NULL AND NOT EXISTS(SELECT 1 FROM $tableName WHERE id=candidate)"
            fun dirty(at: String, source: String, from: String = "") =
                """INSERT INTO topic_dirty_day SELECT DISTINCT candidate,originId FROM (
                    SELECT ${calendar(at)} AS candidate,COALESCE($source,0) AS originId $from)
                    WHERE NOT EXISTS(SELECT 1 FROM topic_dirty_day WHERE id=candidate AND origin=originId)"""
            fun side(p:String) {
                when (table) {
                    "topics" -> {
                        if (p=="OLD") statements+="DELETE FROM topic_owner WHERE event=OLD.eventId AND topic=OLD.id"
                        else statements+="INSERT INTO topic_owner SELECT NEW.eventId,NEW.id WHERE NEW.eventId IS NOT NULL AND NEW.status!='Cancelled' AND NOT EXISTS(SELECT 1 FROM topic_owner WHERE event=NEW.eventId AND topic=NEW.id)"
                        statements+=mark("topic_dirty","SELECT $p.id AS candidate")
                        if(p=="OLD" && op=="DELETE" || p=="NEW") {
                            val condition=if(op=="DELETE") "" else " WHERE $p.status='Cancelled'"
                            statements+=mark("topic_cleanup","SELECT $p.id AS candidate$condition")
                        }
                    }
                    "topic_spans" -> {
                        statements+=mark("topic_dirty","SELECT $p.topicId AS candidate")
                        if (p=="OLD") {
                            statements+="DELETE FROM topic_open WHERE id=OLD.id"
                            statements+="DELETE FROM history_bounds WHERE source='topic_open:'||OLD.id"
                        }
                        if (p=="NEW") {
                            statements+="DELETE FROM topic_open WHERE id=NEW.id"
                            statements+="DELETE FROM history_bounds WHERE source='topic_open:'||NEW.id"
                            statements+="INSERT INTO history_bounds SELECT 'topic_open:'||NEW.id,NEW.id WHERE NEW.endAt IS NULL"
                            statements+="INSERT OR IGNORE INTO topic_open SELECT NEW.id,NEW.topicId WHERE NEW.endAt IS NULL"
                        }
                        if(p=="NEW") {
                            statements+="UPDATE topic_bound SET duration=$p.endAt-$p.startAt WHERE duration<$p.endAt-$p.startAt"
                            statements+="UPDATE history_bounds SET duration=$p.endAt-$p.startAt WHERE source='topic_spans' AND duration<$p.endAt-$p.startAt"
                        }
                    }
                    "transcript_lines" -> statements+=dirty("$p.startAt", "(SELECT ${RecordingOrigin.ID} FROM segments s WHERE s.id=$p.segmentId)")
                    "segments" -> statements+=dirty("startAt", RecordingOrigin.forSegment(p), "FROM transcript_lines WHERE segmentId=$p.id")
                }
            }
            if(op!="INSERT") side("OLD")
            if(op!="DELETE") side("NEW")
            if(op=="INSERT" && table=="topics") {
                val before="topic_track_old_owner"
                put(before,"CREATE TRIGGER $before BEFORE INSERT ON topics BEGIN DELETE FROM topic_owner WHERE topic=NEW.id AND event=(SELECT eventId FROM topics WHERE id=NEW.id); END")
            }
            if(op=="INSERT" && table=="topic_spans") {
                val before="topic_track_spans_replaced"
                val old=mark("topic_dirty","SELECT topicId AS candidate FROM topic_spans WHERE id=NEW.id")
                put(before,"CREATE TRIGGER $before BEFORE INSERT ON topic_spans BEGIN $old; END")
            }
            if(op=="INSERT" && table=="transcript_lines")
                statements+=dirty("l.startAt",RecordingOrigin.ID,"FROM transcript_lines l JOIN segments s ON s.id=l.segmentId WHERE l.id=NEW.id")
            if(op=="INSERT" && table=="segments")
                statements+=dirty("l.startAt",RecordingOrigin.ID,"FROM segments s CROSS JOIN transcript_lines l ON l.segmentId=s.id WHERE s.path=NEW.path OR s.id=NEW.id")
            // 插入后的主键才是自增编号；时段的旧归属在替换前单独登记。
            val timing=if(table in setOf("topics","topic_spans")) "AFTER" else "BEFORE"
            put(name,"CREATE TRIGGER $name $timing $operation ON $table BEGIN ${statements.joinToString("; ")}; END")
        }
    }
    private val definitions by lazy { triggers() }
    private suspend fun install() {
        val existing=db.readSql("SELECT name FROM sqlite_master WHERE type='trigger' AND name GLOB 'topic_track_*'") { c ->
            buildSet { while(c.step()) add(c.getText(0)) }
        }
        if(existing==definitions.keys) return
        for(name in existing) db.writeSql("DROP TRIGGER `"+name.replace("`","``")+"`")
        // 旧版按天记录，升级时重建临时索引。下方会把全部已完成专题登记一次。
        db.writeSql("DROP TABLE IF EXISTS topic_dirty_day")
        db.writeSql("CREATE TABLE topic_dirty_day(id INTEGER, origin INTEGER, PRIMARY KEY(id,origin))")
        for(table in listOf("topic_dirty","topic_late","topic_cleanup")) db.writeSql("CREATE TABLE IF NOT EXISTS $table(id INTEGER PRIMARY KEY)")
        db.writeSql("CREATE TABLE IF NOT EXISTS topic_bound(duration INTEGER, filesChecked INTEGER)")
        db.writeSql("CREATE TABLE IF NOT EXISTS topic_owner(event INTEGER,topic INTEGER,PRIMARY KEY(event,topic))")
        db.writeSql("DELETE FROM topic_owner")
        db.writeSql("INSERT INTO topic_owner SELECT eventId,id FROM topics WHERE eventId IS NOT NULL AND status!='Cancelled'")
        db.writeSql("CREATE TABLE IF NOT EXISTS topic_open(id INTEGER PRIMARY KEY, topicId INTEGER)")
        db.writeSql("DELETE FROM topic_open")
        db.writeSql("INSERT INTO topic_open SELECT id,topicId FROM topic_spans WHERE endAt IS NULL")
        db.writeSql("DELETE FROM topic_bound")
        db.writeSql("INSERT INTO topic_bound SELECT COALESCE(MAX(endAt-startAt),0),0 FROM topic_spans")
        db.writeSql("INSERT OR REPLACE INTO history_bounds SELECT 'topic_spans',duration FROM topic_bound")
        db.writeSql("DELETE FROM history_bounds WHERE source GLOB 'topic_open:*'")
        db.writeSql("INSERT INTO history_bounds SELECT 'topic_open:'||id,id FROM topic_open")
        db.writeSql("DELETE FROM topic_late")
        db.writeSql("INSERT OR IGNORE INTO topic_dirty SELECT id FROM topics WHERE status='Done'")
        for(sql in definitions.values) db.writeSql(sql)
    }
    // 只认原话反向指向的唯一事件，并确认该事件没有属于其他来源或时段的原话。
    private suspend fun recoverEvent(topicId: Long) {
        val dao = db.topics()
        val row = dao.get(topicId)?.row ?: return
        if (row.status != "Done" || row.eventId != null) return
        val linked = dao.lines(topicId).mapNotNull { it.eventId }
        val event = linked.distinct().singleOrNull() ?: return
        if (linked.size == dao.eventLineCount(event) && db.memory().event(event) != null &&
            ids("SELECT 1 FROM topic_owner WHERE event=? LIMIT 1", event).isEmpty())
            dao.update(row.copy(eventId = event))
    }

    suspend fun late():List<Long> = db.writeTransaction {
        install()
        db.writeSql(AFFECTED_TOPICS)
        ids("""SELECT t.id FROM topic_dirty d CROSS JOIN topics t ON t.id=d.id
            WHERE t.status='Done' AND t.eventId IS NULL""").forEach { recoverEvent(it) }
        db.writeSql("DELETE FROM topic_late WHERE id IN (SELECT id FROM topic_dirty)")
        db.writeSql(LATE_TOPICS)
        db.writeSql("DELETE FROM topic_dirty_day")
        db.writeSql("DELETE FROM topic_dirty")
        ids("SELECT id FROM topic_late ORDER BY id")
    }

    suspend fun hasOwnedEvents(events: List<Long>):Boolean = db.writeTransaction {
        install()
        events.chunked(400).any { group ->
            val slots=group.joinToString { "?" }
            ids("SELECT 1 FROM topic_owner WHERE event IN ($slots) LIMIT 1",*group.toTypedArray()).isNotEmpty()
        }
    }
    suspend fun conflictIds(start:Long,end:Long,repeats:Boolean):List<Long> = db.writeTransaction {
        install()
        // 周期专题和开放时段始终参与原规则；其他只查可能冲突的时段。
        val upper=if(repeats) "" else " AND startAt<?"
        val args=if(repeats) arrayOf<Any?>(start,start) else arrayOf<Any?>(start,start,end)
        ids("""SELECT id FROM topics WHERE status IN ('Scheduled','Running','Paused')
            UNION SELECT topicId FROM topic_open UNION SELECT topicId FROM topic_spans WHERE startAt>=?-(SELECT duration FROM topic_bound)
            AND endAt>?$upper""",*args)
    }
    suspend fun cleanup(first: suspend ()->Unit, check: suspend (Long)->Unit) = db.writeTransaction {
        install()
        if(ids("SELECT filesChecked FROM topic_bound").single()==0L) {
            first()
            db.writeSql("UPDATE topic_bound SET filesChecked=1")
        }
        for(id in ids("SELECT id FROM topic_cleanup")) check(id)
        db.writeSql("DELETE FROM topic_cleanup")
    }
}
