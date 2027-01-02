package app.resound.transcribe

import androidx.room.PooledConnection
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import app.resound.data.CaptureDatabase
import app.resound.data.SegmentEntity
import app.resound.data.bindArguments
import app.resound.data.executeSql
import app.resound.data.readSql
import java.io.File
import java.time.Instant
import java.time.ZoneId

/** 本地文件的派生索引，不随日卷出机。业务行、收藏区间与脏编号在同一个 SQLite 事务中变化。 */
internal class OriginalAudioIndex(private val db: CaptureDatabase, private val pending: (SegmentEntity) -> Boolean) {
    private val dao = db.transcribe()
    private suspend fun PooledConnection.number(sql: String, vararg args: Any?) = usePrepared(sql) {
        it.bindArguments(args); check(it.step()); it.getLong(0)
    }
    private suspend fun PooledConnection.ids(sql: String, vararg args: Any?) = usePrepared(sql) { c ->
        c.bindArguments(args)
        buildList { while (c.step()) add(c.getLong(0)) }
    }

    private suspend fun install(c: PooledConnection, zone: ZoneId) = with(c) {
        executeSql("CREATE TABLE audio_totals(bytes INTEGER,stars INTEGER,days INTEGER,pending INTEGER,zone TEXT)")
        executeSql("INSERT INTO audio_totals VALUES(0,0,0,0,?)", arrayOf(zone.id))
        executeSql("CREATE TABLE audio_day_refs(day INTEGER PRIMARY KEY,n INTEGER NOT NULL)")
        executeSql("CREATE TABLE audio_dirty(id INTEGER PRIMARY KEY)")
        executeSql("""CREATE TABLE audio_local(id INTEGER PRIMARY KEY,bytes INTEGER,starred INTEGER,pending INTEGER,
            firstDay INTEGER,lastDay INTEGER,anchor INTEGER)""")
        executeSql("CREATE INDEX audio_local_expiry ON audio_local(pending,anchor)")
        executeSql("CREATE INDEX audio_local_unstarred ON audio_local(pending,starred,anchor)")
        executeSql("CREATE TABLE audio_mark_limits(beforeMs INTEGER,afterMs INTEGER)")
        executeSql("INSERT INTO audio_mark_limits SELECT coalesce(max(beforeMillis),0),coalesce(max(afterMillis),0) FROM marks")
        executeSql("INSERT INTO audio_dirty SELECT id FROM segments WHERE localAudio=1")
        fun dirty(id: String) = "INSERT INTO audio_dirty SELECT $id WHERE $id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM audio_dirty WHERE id=$id);"
        for (op in listOf("INSERT","UPDATE","DELETE")) {
            val columns = if (op=="UPDATE") " OF id,path,localAudio,sizeBytes,startAt,endAt,status,nextRetryAt,attempts,completedAt,firstFailedAt,voiceprintProcessedAt" else ""
            val changes = buildString {
                if (op!="INSERT") appendLine(dirty("OLD.id"))
                if (op=="UPDATE") appendLine(dirty("NEW.id"))
                if (op=="INSERT") appendLine(dirty("(SELECT id FROM segments WHERE id=NEW.id AND localAudio=1)"))
                if (op=="INSERT") appendLine(dirty("(SELECT id FROM segments WHERE path=NEW.path AND localAudio=1)"))
            }
            val whenChanged = when (op) {
                "UPDATE" -> "WHEN OLD.localAudio=1 OR NEW.localAudio=1"
                "DELETE" -> "WHEN OLD.localAudio=1"
                else -> ""
            }
            executeSql("CREATE TRIGGER audio_segment_$op BEFORE $op$columns ON segments $whenChanged BEGIN $changes END")
            // NEW.id 在 BEFORE INSERT 时对自增主键尚未分配。
            if (op=="INSERT") executeSql("CREATE TRIGGER audio_new_segment AFTER INSERT ON segments WHEN NEW.localAudio=1 BEGIN ${dirty("NEW.id")} END")
        }
        for (table in listOf("marks", "memory_events")) {
            val event = table=="memory_events"
            fun touched(prefix: String): String {
                val start = if (event) "$prefix.startAt" else "($prefix.at-$prefix.beforeMillis)"
                val end = if (event) "$prefix.endAt" else "($prefix.at+$prefix.afterMillis)"
                val active = if (event) "$prefix.starred=1 AND $prefix.deleted=0 AND " else ""
                return """INSERT INTO audio_dirty SELECT s.id FROM segments s WHERE ${active}s.localAudio=1
                    AND s.startAt >= $start - coalesce((SELECT duration FROM history_bounds WHERE source='segments'),1e25)
                    AND s.startAt < $end AND s.endAt > $start AND NOT EXISTS(SELECT 1 FROM audio_dirty WHERE id=s.id);"""
            }
            for (op in listOf("INSERT","UPDATE","DELETE")) {
                val cols = if (op!="UPDATE") "" else if(event) " OF starred,deleted,startAt,endAt" else " OF at,beforeMillis,afterMillis"
                val actions = buildString {
                    if (op!="INSERT") appendLine(touched("OLD"))
                    if (op!="DELETE") {
                        if (!event) appendLine("UPDATE audio_mark_limits SET beforeMs=max(beforeMs,NEW.beforeMillis),afterMs=max(afterMs,NEW.afterMillis);")
                        appendLine(touched("NEW"))
                    }
                }
                executeSql("CREATE TRIGGER audio_${table}_$op AFTER $op$cols ON $table BEGIN $actions END")
            }
            // REPLACE 默认不触发隐式 DELETE；提交前先标记被覆盖记录的原区间。
            val start = if(event) "a.startAt" else "a.at-a.beforeMillis"
            val end = if(event) "a.endAt" else "a.at+a.afterMillis"
            val active = if(event) "a.starred=1 AND a.deleted=0 AND" else ""
            val replaced = if (event) "a.id=NEW.id" else "(a.id=NEW.id OR a.topicMarkId=NEW.topicMarkId)"
            executeSql("""CREATE TRIGGER audio_${table}_replace BEFORE INSERT ON $table BEGIN
                INSERT INTO audio_dirty SELECT s.id FROM $table a CROSS JOIN segments s WHERE $replaced AND $active s.localAudio=1
                AND s.startAt >= ($start)-coalesce((SELECT duration FROM history_bounds WHERE source='segments'),1e25)
                AND s.startAt < ($end) AND s.endAt > ($start) AND NOT EXISTS(SELECT 1 FROM audio_dirty WHERE id=s.id);
                END""")
        }
    }

    private data class Entry(val bytes: Long,val star: Boolean,val pending: Boolean,val first: Long,val last: Long)
    private suspend fun apply(c: PooledConnection, row: Entry, sign: Int) = with(c) {
        var days = 0
        for (day in row.first..row.last) {
            val count = number("SELECT coalesce((SELECT n FROM audio_day_refs WHERE day=?),0)", day)
            if (count == 0L) days++ else if (count+sign == 0L) days--
            if (count+sign == 0L) executeSql("DELETE FROM audio_day_refs WHERE day=?",arrayOf(day))
            else executeSql("INSERT OR REPLACE INTO audio_day_refs VALUES(?,?)",arrayOf(day,count+sign))
        }
        executeSql("UPDATE audio_totals SET bytes=bytes+?,stars=stars+?,days=days+?,pending=pending+?",
            arrayOf(sign*row.bytes,if(row.star) sign*row.bytes else 0L,days,if(row.pending) sign else 0))
    }

    private suspend fun refresh(c: PooledConnection, id: Long, zone: ZoneId) = with(c) {
        val old = usePrepared("SELECT bytes,starred,pending,firstDay,lastDay FROM audio_local WHERE id=?") { r ->
            r.bindLong(1,id)
            if (r.step()) Entry(r.getLong(0),r.getLong(1)!=0L,r.getLong(2)!=0L,r.getLong(3),r.getLong(4)) else null
        }
        if (old!=null) { apply(this,old,-1); executeSql("DELETE FROM audio_local WHERE id=?",arrayOf(id)) }
        val s = dao.findSegment(id)
        if (s!=null && s.localAudio==1) {
            val file = File(s.path)
            if (file.isFile) {
                val starred = number("""SELECT EXISTS(SELECT 1 FROM memory_events WHERE starred=1 AND deleted=0
                    AND startAt>=?-coalesce((SELECT duration FROM history_bounds WHERE source='memory_events'),1e25) AND startAt<? AND endAt>?)
                    OR EXISTS(SELECT 1 FROM marks WHERE at>=?-(SELECT afterMs FROM audio_mark_limits)
                    AND at<=?+(SELECT beforeMs FROM audio_mark_limits) AND at-beforeMillis<? AND at+afterMillis>?)""",
                    s.startAt,s.endAt,s.startAt,s.startAt,s.endAt,s.endAt,s.startAt)!=0L
                fun day(at: Long) = Instant.ofEpochMilli(at).atZone(zone).toLocalDate().toEpochDay()
                val next = Entry(file.length(),starred,pending(s),day(s.startAt),day(maxOf(s.startAt,s.endAt-1)))
                apply(this,next,1)
                // 用户特意恢复的原声计入占用和手动清理，不参与按天过期。
                val anchor = if (app.resound.recordings.isRestoredRecording(s.path)) null else s.completedAt ?: s.firstFailedAt
                executeSql("INSERT INTO audio_local VALUES(?,?,?,?,?,?,?)",arrayOf(id,next.bytes,starred,next.pending,next.first,next.last,anchor))
            } else dao.setAudioState(listOf(id),-1)
        }
        executeSql("DELETE FROM audio_dirty WHERE id=?",arrayOf(id))
    }

    private suspend fun <T> snapshot(block: suspend PooledConnection.() -> T): T {
        checkOriginalFiles(dao)
        return db.useWriterConnection { writer -> writer.immediateTransaction {
            val zone = ZoneId.systemDefault()
            if (number("SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE name='audio_totals')")==0L) install(this,zone)
            val sameZone = number("SELECT zone=? FROM audio_totals",zone.id)==1L
            if (!sameZone) {
                executeSql("INSERT OR IGNORE INTO audio_dirty SELECT id FROM audio_local")
                executeSql("UPDATE audio_totals SET zone=?",arrayOf(zone.id))
            }
            while (true) {
                val batch = ids("SELECT id FROM audio_dirty LIMIT 250")
                if (batch.isEmpty()) break
                for (id in batch) refresh(this,id,zone)
            }
            block()
        } }
    }

    suspend fun usage(): AudioUsage = snapshot {
        usePrepared("SELECT bytes,stars,days,pending FROM audio_totals") { r ->
            check(r.step()); AudioUsage(r.getLong(0),r.getLong(1),r.getLong(2).toInt(),r.getLong(3).toInt())
        }
    }
    suspend fun expired(retention: Int, includeStarred: Boolean, now: Long, visit: suspend (List<SegmentEntity>) -> Unit) {
        // 不跨保护核算持有 Room 写连接。按本机日期和编号翻页，允许同一时刻有多段。
        snapshot { executeSql("CREATE INDEX IF NOT EXISTS audio_local_day ON audio_local(firstDay,id)") }
        val (sql, args) = candidateQuery(retention, includeStarred, null, now, byDay = true)
        var day = Long.MIN_VALUE
        var last = Long.MIN_VALUE
        while (true) {
            val page = db.readSql(sql +
                " AND a.firstDay>=? AND (a.firstDay>? OR a.id>?) ORDER BY a.firstDay,a.id LIMIT 256",
                (args + listOf(day, day, last)).toTypedArray()) { c ->
                buildList {
                    while (c.step()) {
                        day = c.getLong(1)
                        last = c.getLong(0)
                        add(last)
                    }
                }
            }
            if (page.isEmpty()) return
            visit(dao.segmentsByIds(page).sortedBy { it.startAt })
            if (page.size < 256) return
        }
    }

    suspend fun candidates(retention: Int?, includeStarred: Boolean, range: LongRange?, reading: Set<Long>, now: Long):
        Pair<List<SegmentEntity>,Int> = snapshot {
        val (sql,args) = candidateQuery(retention,includeStarred,range,now)
        val selected = ids(sql,*args.toTypedArray())
        val inUse = reading.chunked(500).sumOf { group ->
            number("SELECT count(*) FROM audio_local WHERE pending=0 AND id IN (${group.joinToString { "?" }})",*group.toTypedArray())
        }
        selected.chunked(500).flatMap { dao.segmentsByIds(it) } to (number("SELECT pending FROM audio_totals")+inUse).toInt()
    }
    companion object {
        internal fun candidateQuery(retention: Int?, includeStarred: Boolean, range: LongRange?, now: Long, byDay: Boolean = false): Pair<String,List<Any?>> {
            val where = mutableListOf("a.pending=0")
            val args = mutableListOf<Any?>()
            if (!includeStarred) where += "a.starred=0"
            if (retention!=null && retention>0) {
                where += "a.anchor<=?"
                args.add(now-retention*86_400_000L)
            }
            if (range!=null) { where += "s.startAt BETWEEN ? AND ?"; args.add(range.first);args.add(range.last) }
            val select = if (byDay) "SELECT a.id,a.firstDay FROM audio_local a INDEXED BY audio_local_day"
                else "SELECT a.id FROM audio_local a JOIN segments s ON s.id=a.id"
            return "$select WHERE ${where.joinToString(" AND ")}" to args
        }
    }
}
