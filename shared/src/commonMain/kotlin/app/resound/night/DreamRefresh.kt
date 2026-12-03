package app.resound.night

import app.resound.data.CaptureDatabase
import app.resound.data.readSql
import app.resound.data.writeSql
import app.resound.data.writeTransaction

/** 录音梦话由窗口内的段及其逐字稿生成。脏标记和业务写入同事务，窗口结束再核对一次。 */
internal class DreamRefresh(private val db: CaptureDatabase) {
    private suspend fun install() {
        if (db.readSql("SELECT 1 FROM sqlite_master WHERE name='dream_refresh_due'") { it.step() }) return
        db.writeSql("CREATE TABLE dream_refresh(id INTEGER PRIMARY KEY,due INTEGER NOT NULL)")
        db.writeSql("CREATE INDEX dream_refresh_due ON dream_refresh(due)")
        db.writeSql("CREATE TABLE dream_span(duration INTEGER NOT NULL)")
        db.writeSql("INSERT INTO dream_span SELECT COALESCE(MAX(until-at),0) FROM night_dreams")
        db.writeSql("INSERT INTO dream_refresh SELECT id,0 FROM night_dreams WHERE until>at")
        fun mark(at: String) = """UPDATE dream_refresh SET due=0 WHERE id IN
            (SELECT id FROM night_dreams WHERE at BETWEEN ($at)-(SELECT duration FROM dream_span) AND ($at) AND until>($at));
            INSERT INTO dream_refresh SELECT id,0 FROM night_dreams
            WHERE at BETWEEN ($at)-(SELECT duration FROM dream_span) AND ($at) AND until>($at)
              AND NOT EXISTS(SELECT 1 FROM dream_refresh WHERE id=night_dreams.id);"""
        for (op in listOf("INSERT", "UPDATE", "DELETE")) {
            val dreamOp = if (op == "UPDATE") "UPDATE OF id,at,until,nightId" else op
            val whenChanged = if (op == "UPDATE") "WHEN OLD.id!=NEW.id OR OLD.at!=NEW.at OR OLD.until!=NEW.until OR OLD.nightId!=NEW.nightId" else ""
            val dreamBody = buildString {
                if (op != "INSERT") appendLine("DELETE FROM dream_refresh WHERE id=OLD.id;")
                if (op != "DELETE") appendLine("""DELETE FROM dream_refresh WHERE id=NEW.id;
                    UPDATE dream_span SET duration=NEW.until-NEW.at WHERE duration<NEW.until-NEW.at;
                    INSERT INTO dream_refresh SELECT NEW.id,0 WHERE NEW.until>NEW.at;""")
            }
            db.writeSql("CREATE TRIGGER dream_window_$op AFTER $dreamOp ON night_dreams $whenChanged BEGIN $dreamBody END")
            for (table in listOf("segments", "transcript_lines")) {
                val update = if (table == "segments") "id,startAt,status,importRecordId,path" else "id,startAt,segmentId,text"
                val event = if (op == "UPDATE") "UPDATE OF $update" else op
                val body = buildString {
                    fun point(prefix: String) = if (table == "segments") "$prefix.startAt" else
                        "(SELECT startAt FROM segments WHERE id=$prefix.segmentId)"
                    if (op != "INSERT") appendLine(mark(point("OLD")))
                    if (op != "DELETE") {
                        // INSERT OR REPLACE 的隐式删除在部分 SQLite 配置下不触发 DELETE。
                        if (table == "segments") appendLine(mark("(SELECT startAt FROM segments WHERE path=NEW.path)"))
                        val oldAt = if (table == "segments") "(SELECT startAt FROM segments WHERE id=NEW.id)" else
                            "(SELECT s.startAt FROM transcript_lines l JOIN segments s ON s.id=l.segmentId WHERE l.id=NEW.id)"
                        appendLine(mark(oldAt))
                        appendLine(mark(point("NEW")))
                    }
                }
                db.writeSql("CREATE TRIGGER dream_${table}_$op BEFORE $event ON $table BEGIN $body END")
            }
        }
    }

    suspend fun refresh(now: Long, visit: suspend (NightDreamRow) -> Unit) = db.writeTransaction {
        install()
        val ids = db.readSql("SELECT id FROM dream_refresh WHERE due<=?", arrayOf(now)) { c ->
            buildList { while (c.step()) add(c.getLong(0)) }
        }
        for (id in ids) {
            val row = db.night().dream(id)
            db.writeSql("DELETE FROM dream_refresh WHERE id=?", arrayOf(id))
            if (row != null && row.until > row.at && db.night().get(row.nightId)?.kind == "night") {
                visit(row)
                if (row.until > now) db.writeSql("INSERT OR REPLACE INTO dream_refresh VALUES(?,?)", arrayOf(id,row.until))
            }
        }
    }
}
