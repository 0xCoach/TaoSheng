package app.resound.push

import androidx.room.PooledConnection
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import app.resound.data.CaptureDatabase
import app.resound.data.executeSql
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import org.json.JSONArray

/** 本机发布水位按 UTC 天合并。每个目的地只在成功后保存自己的游标，网络期间的新写入归下一轮。 */
internal class PublicationChanges(private val database: CaptureDatabase) {
    data class Window(val token: String, val days: Set<LocalDate>?)
    private val day = 86_400_000L
    private val sources = mapOf(
        "marks" to ("at" to "at"),
        "segments" to ("startAt" to "endAt"), "transcript_lines" to ("startAt" to "endAt"),
        "memory_events" to ("startAt" to "endAt"), "memory_items" to ("createdAt" to "createdAt"),
        "env_sounds" to ("startAt" to "endAt"), "import_records" to ("startAt" to "endAt"),
        "skill_cards" to ("at" to "endAt"), "reviews" to ("generatedAt" to "generatedAt"),
        "nights" to ("start" to "end"), "night_events" to ("start" to "end"),
        "night_feedback" to ("at" to "at"), "night_dreams" to ("at" to "until"),
        "night_tags" to ("id" to "id"), "night_tag_links" to ("nightId" to "nightId"),
        "night_clips" to ("start" to "end"), "location_points" to ("at" to "at"),
        "screen_events" to ("at" to "at"), "playback_rows" to ("fromAt" to "untilAt"),
        "folder_recordings" to ("startAt" to "startAt"), "night_weeks" to ("weekStart" to "weekStart")
    )
    private val operations = listOf("INSERT","UPDATE","DELETE")
    private fun conflictKeys(table: String): List<List<String>> {
        val primary = when (table) {
            "env_sounds" -> listOf("segmentId")
            "night_weeks" -> listOf("weekStart")
            "night_tag_links" -> listOf("nightId","tagId")
            else -> listOf("id")
        }
        val alternate = when (table) {
            "segments" -> listOf("path")
            "reviews" -> listOf("type","startDate","endDate")
            "import_records" -> listOf("pendingId")
            "nights" -> listOf("date","kind")
            "night_feedback" -> listOf("eventId")
            "folder_recordings" -> listOf("folderId","documentUri")
            "screen_events" -> listOf("at","pkg","type","cls")
            else -> emptyList()
        }
        return listOf(primary,alternate).filter { it.isNotEmpty() }
    }

    private fun triggerName(table: String, op: String, key: List<String>) =
        "publication_${table}_$op" + if (key.isEmpty()) "" else "_replaces_" + key.joinToString("_")

    private fun trigger(table: String, op: String, key: List<String> = emptyList()): String {
        val (start,end)=sources.getValue(table)
        val mark = mutableListOf<String>()
        fun range(lo: String, hi: String) {
            val a="CAST(floor_day AS INTEGER)"
            // SQLite 的整数除法向零截断；负时间统一向下取整。
            fun bucket(value: String)="(CAST(($value)/$day AS INTEGER) - (($value)<0 AND ($value)%$day!=0))"
            val rows="SELECT ${bucket(lo)} AS floor_day, ${bucket("COALESCE($hi,$lo)")} AS end_day"
            mark += """UPDATE publication_days SET rev=(SELECT rev FROM publication_clock)
                WHERE (lo,hi) IN (SELECT $a,end_day FROM ($rows)) AND rev<(SELECT rev FROM publication_clock);
                INSERT INTO publication_days SELECT $a,end_day,rev FROM ($rows),publication_clock
                WHERE floor_day IS NOT NULL AND end_day IS NOT NULL AND NOT EXISTS
                (SELECT 1 FROM publication_days WHERE lo=$a AND hi=end_day);"""
        }
        fun related(query: String) {
            mark += """UPDATE publication_days SET rev=(SELECT rev FROM publication_clock)
                WHERE lo=hi AND lo IN ($query) AND rev<(SELECT rev FROM publication_clock);
                INSERT INTO publication_days SELECT bucket,bucket,rev FROM ($query),publication_clock
                WHERE bucket IS NOT NULL AND NOT EXISTS(SELECT 1 FROM publication_days WHERE lo=bucket AND hi=bucket);"""
        }
        fun changed(p: String) {
            if(table=="night_tags" || table=="night_tag_links") {
                val nights=if(table=="night_tags") "SELECT nightId FROM night_tag_links WHERE tagId=$p.id" else "SELECT $p.nightId"
                related("SELECT DISTINCT CAST(strftime('%s',date)/86400 AS INTEGER) AS bucket FROM nights WHERE id IN ($nights)")
                return
            }
            if(table=="night_weeks") {
                val at="strftime('%s',$p.weekStart)*1000"
                range(at,at)
                return
            }
            if (table == "marks") {
                // 标记落在跨日原话末尾或说完之后，原话文件属于开始日。
                range("$p.at-${app.resound.marks.MARK_GRACE_MS}-COALESCE((SELECT duration FROM history_bounds WHERE source='transcript_lines'),0)", "$p.at")
                return
            }
            range("$p.`$start`","$p.`$end`")
            if(table in setOf("transcript_lines","env_sounds")) {
                val at="(SELECT startAt FROM segments WHERE id=$p.segmentId)"
                range(at,at)
            }
            fun evidence(lines: String) = related("SELECT DISTINCT day AS bucket FROM publication_evidence WHERE line IN ($lines)")
            fun segmentLines(id: String) = "SELECT id FROM transcript_lines WHERE segmentId=$id"
            if(table=="segments") related("SELECT DISTINCT startAt/$day AS bucket FROM transcript_lines WHERE segmentId=$p.id")
            if(table=="transcript_lines") evidence("SELECT $p.id")
            if(table=="segments" || table=="env_sounds") evidence(segmentLines(if(table=="segments") "$p.id" else "$p.segmentId"))
            if(table=="folder_recordings" || table=="import_records") {
                val id = if(table=="import_records") "$p.id" else "$p.importRecordId"
                val segments = "SELECT id FROM segments WHERE importRecordId=$id"
                val lines = "SELECT id FROM transcript_lines WHERE segmentId IN ($segments)"
                evidence(lines)
                related("SELECT DISTINCT startAt/$day AS bucket FROM transcript_lines WHERE segmentId IN ($segments)")
                related("SELECT DISTINCT startAt/$day AS bucket FROM segments WHERE importRecordId=$id")
                related("SELECT DISTINCT startAt/$day AS bucket FROM memory_events WHERE id IN (SELECT eventId FROM transcript_lines WHERE segmentId IN ($segments))")
                related("SELECT date AS bucket FROM skill_cards WHERE id=(SELECT cardId FROM import_records WHERE id=$id)")
                if(table=="import_records") related("SELECT date AS bucket FROM skill_cards WHERE id=$p.cardId")
            }
            if(table.startsWith("night_") && table!="night_weeks") {
                val at="(SELECT strftime('%s',date)*1000 FROM nights WHERE id=$p.nightId)"
                range(at,at)
            }
            if(table=="nights") range("strftime('%s',$p.date)*1000","strftime('%s',$p.date)*1000")
            if(table=="memory_events") {
                evidence("SELECT id FROM transcript_lines WHERE eventId=$p.id")
                related("SELECT DISTINCT startAt/$day AS bucket FROM transcript_lines WHERE eventId=$p.id")
                // 旧导入可能让引用此事件的原话与事件日期不同。
                related("""SELECT DISTINCT s.startAt/$day AS bucket FROM transcript_lines l
                    JOIN segments s ON s.id=l.segmentId WHERE l.eventId=$p.id""")
                for(field in listOf("createdAt","dueAt","doneAt")) related(
                    "SELECT DISTINCT $field/$day AS bucket FROM memory_items WHERE eventId=$p.id")
            }
            if(table=="memory_items") {
                range("$p.dueAt","$p.dueAt"); range("$p.doneAt","$p.doneAt")
                val event="(SELECT startAt FROM memory_events WHERE id=$p.eventId)"
                range(event,event)
                for(field in listOf("createdAt","doneAt","dueAt")) related("SELECT $field/$day AS bucket FROM memory_items WHERE id=$p.mergedInto")
            }
            if(table=="skill_cards") {
                range("$p.date*$day","$p.date*$day")
                mark += "INSERT INTO publication_cards SELECT $p.id WHERE NOT EXISTS(SELECT 1 FROM publication_cards WHERE id=$p.id);"
            }
            if(table=="reviews") range("strftime('%s',$p.startDate)*1000","strftime('%s',$p.endDate)*1000")
        }
        val name = triggerName(table,op,key)
        if (key.isNotEmpty()) {
            // REPLACE 隐式删除的旧行也会有独立的完成日、到期日和跨日引用。
            // 常规插入只探测唯一键，命中后才执行旧行的关联查询。
            val where = key.joinToString(" AND ") { "r.`$it`=NEW.`$it`" }
            changed("prior")
            val body = Regex("""prior\.`?(\w+)`?""").replace(mark.joinToString("\n")) { field ->
                "(SELECT r.`${field.groupValues[1]}` FROM $table r WHERE $where)"
            }
            return "CREATE TRIGGER $name BEFORE INSERT ON $table WHEN EXISTS(SELECT 1 FROM $table r WHERE $where) BEGIN $body END"
        }
        if (op != "INSERT") changed("OLD")
        if (op != "DELETE") changed("NEW")
        return "CREATE TRIGGER $name BEFORE $op ON $table BEGIN ${mark.joinToString("\n")} END"
    }
    /** 卡片的证据是旧版 JSON 数组。首次建反向索引，之后只解析被写过的卡。 */
    private suspend fun refreshEvidence(db: PooledConnection) {
        while (true) {
            val batch = db.usePrepared("""SELECT p.id,c.date,c.evidenceJson FROM publication_cards p
                LEFT JOIN skill_cards c ON c.id=p.id ORDER BY p.id LIMIT 256""") { c ->
                buildList {
                    while (c.step()) add(Triple(c.getLong(0), if(c.isNull(1)) 0 else c.getLong(1),
                        if(c.isNull(2)) null else c.getText(2)))
                }
            }
            if(batch.isEmpty()) return
            for((id,date,json) in batch) {
                db.executeSql("DELETE FROM publication_evidence WHERE card=?",arrayOf(id))
                val refs = json?.let { try { JSONArray(it) } catch (_:org.json.JSONException) { null } }
                if(refs!=null) for(i in 0 until refs.length()) {
                    val line=refs.optString(i).toLongOrNull() ?: continue
                    db.executeSql("INSERT OR IGNORE INTO publication_evidence VALUES(?,?,?)",arrayOf(id,line,date))
                }
                db.executeSql("DELETE FROM publication_cards WHERE id=?",arrayOf(id))
            }
        }
    }
    suspend fun seal(previous: String?, zone: ZoneId): Window = database.useWriterConnection { conn ->
        conn.immediateTransaction {
            val expected = sources.keys.flatMap { t ->
                operations.map { triggerName(t,it, emptyList()) } + conflictKeys(t).map { triggerName(t,"INSERT",it) }
            }.toSet()
            val installed=usePrepared("SELECT name FROM sqlite_master WHERE type='trigger' AND name GLOB 'publication_*'") { c ->
                buildSet { while(c.step())add(c.getText(0)) }
            }
            if(installed!=expected) {
                executeSql("CREATE TABLE IF NOT EXISTS publication_clock(id TEXT,rev INTEGER)")
                executeSql("CREATE TABLE IF NOT EXISTS publication_days(lo INTEGER,hi INTEGER,rev INTEGER,PRIMARY KEY(lo,hi))")
                executeSql("CREATE INDEX IF NOT EXISTS publication_rev ON publication_days(rev)")
                executeSql("CREATE TABLE IF NOT EXISTS publication_cards(id INTEGER PRIMARY KEY)")
                executeSql("CREATE TABLE IF NOT EXISTS publication_evidence(card INTEGER,line INTEGER,day INTEGER,PRIMARY KEY(card,line))")
                executeSql("CREATE INDEX IF NOT EXISTS publication_evidence_line ON publication_evidence(line,day)")
                executeSql("DELETE FROM publication_evidence")
                executeSql("INSERT OR IGNORE INTO publication_cards SELECT id FROM skill_cards")
                for(name in installed)executeSql("DROP TRIGGER `"+name.replace("`","``")+"`")
                executeSql("DELETE FROM publication_clock")
                executeSql("INSERT INTO publication_clock VALUES(?,1)",arrayOf(UUID.randomUUID().toString()))
                executeSql("DELETE FROM publication_days")
                for (table in sources.keys) {
                    for (op in operations) executeSql(trigger(table,op))
                    for (key in conflictKeys(table)) executeSql(trigger(table,"INSERT",key))
                }
            }
            refreshEvidence(this)
            val (identity,rev)=usePrepared("SELECT id,rev FROM publication_clock") { it.step(); it.getText(0) to it.getLong(1) }
            val prefix="$identity/$zone/"
            val prior = previous?.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)?.toLongOrNull()?.takeIf { it in 1L until rev }
            val days=prior?.let { usePrepared("SELECT lo,hi FROM publication_days WHERE rev>?") { c ->
                c.bindLong(1,it)
                buildSet {
                    while(c.step()) {
                        var date=Instant.ofEpochMilli(c.getLong(0)*day).atZone(zone).toLocalDate()
                        val end=Instant.ofEpochMilli((c.getLong(1)+1)*day-1).atZone(zone).toLocalDate()
                        while(date<=end) { add(date);date=date.plusDays(1) }
                    }
                }
            } }
            executeSql("UPDATE publication_clock SET rev=rev+1")
            Window(prefix+rev,days)
        }
    }
}
