package app.resound.night

import app.resound.data.readSql
import app.resound.data.writeSql
import app.resound.data.writeTransaction

/** 单晚重算所需的两种历史输入：最近可比较的 14 晚，以及人工校时的中位数。 */
internal class NightBaseline(private val store: NightStore) {
    private val db = store.db
    data class Result(val history: List<NightSummary>, val latency: Long)

    private suspend fun install() {
        db.writeSql("CREATE TABLE night_base(id INTEGER PRIMARY KEY,kind TEXT,date TEXT,usable INTEGER,corr INTEGER,half INTEGER)")
        db.writeSql("CREATE INDEX night_base_recent ON night_base(kind,usable,date)")
        db.writeSql("CREATE INDEX night_base_order ON night_base(kind,half,corr,id)")
        db.writeSql("CREATE TABLE night_base_sizes(kind TEXT PRIMARY KEY,lo INTEGER NOT NULL,hi INTEGER NOT NULL)")
        db.writeSql("CREATE TABLE night_base_changes(id INTEGER PRIMARY KEY)")
        db.writeSql("INSERT INTO night_base_changes SELECT id FROM nights")
        fun dirty(id: String) = "INSERT INTO night_base_changes SELECT $id WHERE $id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM night_base_changes WHERE id=$id);"
        db.writeSql("CREATE TRIGGER night_base_replace BEFORE INSERT ON nights BEGIN ${dirty("(SELECT id FROM nights WHERE date=NEW.date AND kind=NEW.kind)")} END")
        for (op in listOf("INSERT","UPDATE","DELETE")) {
            val body = (if (op!="INSERT") dirty("OLD.id") else "") + (if (op!="DELETE") dirty("NEW.id") else "")
            db.writeSql("CREATE TRIGGER night_base_$op AFTER $op ON nights BEGIN $body END")
        }
        db.writeSql("""CREATE TRIGGER night_base_add AFTER INSERT ON night_base WHEN NEW.half IS NOT NULL BEGIN
            INSERT INTO night_base_sizes SELECT NEW.kind,0,0 WHERE NOT EXISTS(SELECT 1 FROM night_base_sizes WHERE kind=NEW.kind);
            UPDATE night_base_sizes SET lo=lo+(NEW.half=0),hi=hi+(NEW.half=1) WHERE kind=NEW.kind; END""")
        db.writeSql("""CREATE TRIGGER night_base_sub AFTER DELETE ON night_base WHEN OLD.half IS NOT NULL BEGIN
            UPDATE night_base_sizes SET lo=lo-(OLD.half=0),hi=hi-(OLD.half=1) WHERE kind=OLD.kind; END""")
    }
    private suspend fun edge(kind: String, half: Int, column: String): Long? {
        val order = if (half==0) "DESC" else "ASC"
        return db.readSql("SELECT $column FROM night_base WHERE kind=? AND half=? ORDER BY corr $order,id $order LIMIT 1",arrayOf(kind,half)) { c ->
            if(c.step()) c.getLong(0) else null
        }
    }
    private suspend fun sizes(kind: String) = db.readSql("SELECT lo,hi FROM night_base_sizes WHERE kind=?", arrayOf(kind)) { c ->
        if (c.step()) c.getLong(0) to c.getLong(1) else 0L to 0L
    }
    private suspend fun rebalance(kind: String) {
        var (lo, hi) = sizes(kind)
        while (lo<hi || lo>hi+1) {
            val from = if (lo>hi+1) 0 else 1
            val move = if (from==0) -1 else 1
            val id = requireNotNull(edge(kind,from,"id"))
            db.writeSql("UPDATE night_base SET half=? WHERE id=?",arrayOf(1-from,id))
            lo+=move; hi-=move
        }
        db.writeSql("UPDATE night_base_sizes SET lo=?,hi=? WHERE kind=?",arrayOf(lo,hi,kind))
    }
    suspend fun get(row: NightRow): Result = db.writeTransaction {
        if (!db.readSql("SELECT 1 FROM sqlite_master WHERE name='night_base'") { it.step() }) install()
        val changed = db.readSql("SELECT id FROM night_base_changes") { c -> buildList { while (c.step()) add(c.getLong(0)) } }
        for (id in changed) {
            val prior = db.readSql("SELECT kind FROM night_base WHERE id=? AND half IS NOT NULL",arrayOf(id)) { c -> if(c.step()) c.getText(0) else null }
            db.writeSql("DELETE FROM night_base WHERE id=?",arrayOf(id))
            if(prior!=null) rebalance(prior)
            val current = store.dao.get(id) ?: continue
            val summary = store.summary(current)
            val edited = summary.times?.takeIf { it.editedOnset }
            val correction = edited?.let { t -> store.session(current).originalTimes?.let { t.onset-it.onset } }
            val half = correction?.let {
                val lower = edge(current.kind,0,"corr") ?: edge(current.kind,1,"corr")
                if (lower==null || it<=lower) 0 else 1
            }
            db.writeSql("INSERT INTO night_base VALUES(?,?,?,?,?,?)",arrayOf(id,current.kind,current.date,summary.confidence!=NightConfidence.Rough,correction,half))
            if(half!=null) rebalance(current.kind)
        }
        db.writeSql("DELETE FROM night_base_changes")
        val (lo,hi)=sizes(row.kind)
        val latency = if(lo+hi<3) 0L else {
            val a=requireNotNull(edge(row.kind,0,"corr"))
            val b=if(lo==hi) requireNotNull(edge(row.kind,1,"corr")) else a
            (a+(b-a)/2).coerceIn(0,3_600_000L)
        }
        val ids=db.readSql("SELECT id FROM night_base WHERE kind=? AND usable=1 AND id!=? ORDER BY date DESC LIMIT 14",
            arrayOf(row.kind,row.id)) { c -> buildList { while(c.step()) add(c.getLong(0)) } }
        Result(ids.mapNotNull { store.dao.get(it)?.let(store::summary) },latency)
    }
}
