package app.resound.push

import app.resound.recordings.RecordingKeepRules

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File

/** 按通道存储远端凭据。旧 JSON 在首次事务中导入；重试只认已提交的 SQLite 元数据。 */
internal class PublicationStateFile(
    private val legacy: File,
    private val sections: List<String>,
    private val readLegacy: (File)->JSONObject = { if(it.exists()) JSONObject(it.readText()) else JSONObject() },
) {
    private val file = File(legacy.parentFile, legacy.nameWithoutExtension + ".receipts")
    private fun <T> use(action: (SQLiteDatabase) -> T): T {
        file.parentFile!!.mkdirs()
        return SQLiteDatabase.openOrCreateDatabase(file,null).use(action)
    }
    private val original = mutableMapOf<Pair<String,String>,String>()
    val json = JSONObject()
    private var lastMeta = ""
    init {
        use { db ->
            if (db.version == 1) {
                lastMeta = db.rawQuery("SELECT value FROM meta", null).use { check(it.moveToFirst()); it.getString(0) }
                return@use
            }
            db.beginTransaction()
            try {
                db.execSQL("CREATE TABLE IF NOT EXISTS meta(value TEXT NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS receipt(section TEXT,k TEXT,day TEXT,path TEXT,data TEXT NOT NULL,verified INTEGER NOT NULL,manual INTEGER NOT NULL,PRIMARY KEY(section,k))")
                db.execSQL("CREATE INDEX IF NOT EXISTS receipt_day ON receipt(section,day)")
                db.execSQL("CREATE INDEX IF NOT EXISTS receipt_manual ON receipt(section,manual)")
                db.execSQL("CREATE INDEX IF NOT EXISTS receipt_path ON receipt(path)")
                db.execSQL("CREATE TABLE IF NOT EXISTS total(n INTEGER NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS archive_batch(id INTEGER PRIMARY KEY,destination TEXT NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS archive_record(k TEXT,batch INTEGER,data TEXT NOT NULL,PRIMARY KEY(k,batch))")
                val saved = db.rawQuery("SELECT value FROM meta",null).use { if (it.moveToFirst()) it.getString(0) else null }
                if (saved == null) {
                    val prior = readLegacy(legacy)
                    var n = 0
                    for (section in sections) {
                        if (section=="history") {
                            prior.optJSONArray(section)?.let { a -> for(i in 0 until a.length()) put(db,section,i.toString(),a.getJSONObject(i)) }
                        } else prior.optJSONObject(section)?.let { map ->
                            map.keys().forEach { k -> n += put(db,section,k,map.get(k)) }
                        }
                        prior.remove(section)
                    }
                    db.execSQL("INSERT INTO total VALUES(?)",arrayOf(n))
                    db.execSQL("INSERT INTO meta VALUES(?)",arrayOf(prior.toString()))
                    lastMeta = prior.toString()
                } else lastMeta = saved
                db.rawQuery("SELECT data FROM receipt WHERE section='history' ORDER BY k",null).use { c ->
                    while(c.moveToNext()) {
                        val entry=JSONObject(c.getString(0))
                        val records=entry.getJSONObject("records")
                        val batch=newArchive(db,entry.optString("destination"))
                        records.keys().forEach { k -> db.execSQL("INSERT INTO archive_record VALUES(?,?,?)",
                            arrayOf(k,batch,records.getJSONObject(k).toString())) }
                    }
                }
                db.execSQL("DELETE FROM receipt WHERE section='history'")
                db.version=1
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        val meta = JSONObject(lastMeta)
        meta.keys().forEach { json.put(it,meta.get(it)) }
        for (section in sections.filterNot { it=="history" }) json.put(section,JSONObject())
        // 保留通道发现入口，历史隐私删除依赖它。只有 SQLite 已成功提交才替换旧文件。
        if (!legacy.exists() || legacy.length()>2) {
            val marker = File(legacy.path+".tmp")
            PushErrors.localState { marker.writeText("{}") }
            check(marker.renameTo(legacy))
        }
    }

    private fun newArchive(db: SQLiteDatabase,destination: String): Long =
        db.compileStatement("INSERT INTO archive_batch(destination) VALUES(?)").use { insert ->
            insert.bindString(1,destination)
            insert.executeInsert()
        }

    fun hasArchive() = use { db -> db.rawQuery("SELECT 1 FROM archive_batch LIMIT 1",null).use { it.moveToFirst() } }

    fun archive(destination: String,newDestination: String) = use { db ->
        db.beginTransaction()
        try {
            val batch=newArchive(db,destination)
            db.execSQL("INSERT INTO archive_record SELECT k,?,data FROM receipt WHERE section='records'",arrayOf(batch))
            db.execSQL("DELETE FROM receipt WHERE section IN ('records','dailyHash')")
            db.execSQL("UPDATE total SET n=0")
            json.put("destination",newDestination)
            for (key in listOf("since","statusCursor","audioCursor","statusSegmentCursor","audioSegmentCursor",
                "statusSegmentPending","audioSegmentPending")) json.remove(key)
            val meta=metadata()
            db.execSQL("UPDATE meta SET value=?",arrayOf(meta))
            db.setTransactionSuccessful()
            lastMeta=meta
            for(section in listOf("records","dailyHash")) {
                val group=json.getJSONObject(section)
                group.keys().asSequence().toList().forEach(group::remove)
            }
            original.keys.removeAll { it.first=="records" || it.first=="dailyHash" }
        } finally { db.endTransaction() }
    }

    fun archived(ids: List<Long>): Map<Long,Pair<String,JSONObject>> = use { db ->
        val result=mutableMapOf<Long,Pair<String,JSONObject>>()
        for(batch in ids.distinct().chunked(200)) {
            val sql="""SELECT r.batch,b.destination,r.k,r.data FROM archive_record r JOIN archive_batch b ON b.id=r.batch
                WHERE r.k IN (${batch.joinToString { "?" }})"""
            db.rawQuery(sql,batch.map(Long::toString).toTypedArray()).use { c ->
                while(c.moveToNext()) result.getOrPut(c.getLong(0)) { c.getString(1) to JSONObject() }
                    .second.put(c.getString(2),JSONObject(c.getString(3)))
            }
        }
        result
    }

    private fun metadata() = JSONObject().apply { json.keys().forEach { if(it !in sections)put(it,json.get(it)) } }.toString()

    private fun encoded(value: Any) = if(value is String) JSONObject.quote(value) else value.toString()

    private fun put(db: SQLiteDatabase, section: String, key: String, value: Any): Int {
        val r = value as? JSONObject
        val verified = if (section=="records" && r != null && RecordingKeepRules.verified(r.optBoolean("audio"),
                if (r.has("verified")) r.optInt("verified") else null)) 1 else 0
        val path = if(section=="records") r?.optString("path") else null
        val day = if(section=="recordDates") value.toString() else if(section=="records") r?.optString("day")?.takeIf { it.isNotEmpty() } ?: path?.split('/')?.getOrNull(1) else key
        db.execSQL("INSERT OR REPLACE INTO receipt VALUES (?,?,?,?,?,?,?)",arrayOf(section,key,day.orEmpty(),path.orEmpty(),encoded(value),verified,if(r?.optBoolean("manual")==true)1 else 0))
        return verified
    }

    private fun load(where: String, args: Array<String>) = use { db ->
        db.rawQuery("SELECT section,k,data FROM receipt WHERE $where",args).use { c ->
            while (c.moveToNext()) {
                val section=c.getString(0);val key=c.getString(1);val value=c.getString(2)
                if (section !in sections || original.putIfAbsent(section to key,value)!=null) continue
                if(section=="history") {
                    val history=json.optJSONArray(section) ?: org.json.JSONArray().also { json.put(section,it) }
                    history.put(key.toInt(),JSONObject(value))
                } else json.getJSONObject(section).put(key,JSONTokener(value).nextValue())
            }
        }
    }
    fun discard(section: String) = use { db -> db.execSQL("DELETE FROM receipt WHERE section=?", arrayOf(section)) }
    fun folderFileCount() = use { db ->
        db.rawQuery("SELECT COUNT(*) FROM receipt WHERE section='files' AND k!='README.md' AND k NOT LIKE '周报/%'", null).use {
            it.moveToFirst()
            it.getInt(0)
        }
    }
    fun all(excluding: Set<String> = emptySet()) {
        if (excluding.isEmpty()) load("1", emptyArray())
        else load("section NOT IN (${excluding.joinToString { "?" }})", excluding.toTypedArray())
    }
    fun sectionKeys(section: String): Set<String> = use { db ->
        db.rawQuery("SELECT k FROM receipt WHERE section=?", arrayOf(section)).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(0)) }
        }
    }
    fun loadSection(section: String) = load("section=?", arrayOf(section))
    fun timedDays() = loadSection("timedDays")
    fun dates(days: Set<String>) {
        for (batch in days.chunked(200)) {
            val params=batch.joinToString { "?" }
            load("section IN ('records','dailyHash','dirtyDays') AND day IN ($params)",batch.toTypedArray())
        }
    }
    fun recordDates(dates: Set<String>) {
        for (batch in dates.chunked(200)) {
            val args=batch.toTypedArray()
            val condition="section='recordDates' AND day IN (${batch.joinToString { "?" }})"
            load(condition,args)
            load("section='records' AND k IN (SELECT k FROM receipt WHERE $condition)",args)
        }
    }
    fun deletionList() = load("section='records'", emptyArray())
    fun deletionPath(path: String) = load("section='records' AND path=?",arrayOf(path))
    fun pendingDeletes() = load("section='records' AND manual=0",emptyArray())
    fun keys(section:String,values:Collection<String>) {
        for (batch in values.chunked(200)) load("section=? AND k IN (${batch.joinToString { "?" }})",(listOf(section)+batch).toTypedArray())
    }
    fun ids(ids: List<Long>) {
        for(batch in ids.chunked(200)) load("section='records' AND k IN (${batch.joinToString { "?" }})",batch.map(Long::toString).toTypedArray())
    }
    fun month(month: String) = load("section='daily' AND day>=? AND day<?",arrayOf(month,"$month:"))
    fun dirty(): Set<String> = use { db -> db.rawQuery("SELECT k FROM receipt WHERE section='dirtyDays'",null).use { c ->
        buildSet { while(c.moveToNext())add(c.getString(0)) }
    } }
    fun verified() = use { db -> db.rawQuery("SELECT n FROM total",null).use { it.moveToFirst();it.getInt(0) } }
    fun verifiedIds(ids: Set<Long>): Set<Long> = if (ids.isEmpty()) emptySet() else use { db ->
        buildSet {
            for (batch in ids.chunked(400)) {
                val placeholders = batch.joinToString { "?" }
                db.rawQuery("SELECT k FROM receipt WHERE section='records' AND verified=1 AND k IN ($placeholders)",
                    batch.map(Long::toString).toTypedArray()).use { cursor ->
                    while (cursor.moveToNext()) add(cursor.getLong(0))
                }
            }
        }
    }
    fun pathUsed(path: String) = use { db -> db.rawQuery("SELECT 1 FROM receipt WHERE path=? LIMIT 1",arrayOf(path)).use { it.moveToFirst() } }

    fun save() {
        val next = mutableMapOf<Pair<String,String>,Any>()
        for(section in sections) {
            if(section=="history") json.optJSONArray(section)?.let { a -> for(i in 0 until a.length())next[section to i.toString()]=a.get(i) }
            else json.optJSONObject(section)?.let { map -> map.keys().forEach { next[section to it]=map.get(it) } }
        }
        val meta = metadata()
        val changed=next.filter { (key,value) -> original[key]!=encoded(value) }
        val deleted=original.keys-next.keys
        if(changed.isEmpty() && deleted.isEmpty() && meta==lastMeta)return
        use { db ->
            db.beginTransaction()
            try {
                for((section,key) in deleted+changed.keys) {
                    val args=arrayOf(section,key)
                    db.execSQL("UPDATE total SET n=n-COALESCE((SELECT verified FROM receipt WHERE section=? AND k=?),0)",args)
                    val value=next[section to key]
                    if(value==null)db.execSQL("DELETE FROM receipt WHERE section=? AND k=?",args)
                    else if(put(db,section,key,value)==1)db.execSQL("UPDATE total SET n=n+1")
                }
                if(meta!=lastMeta)db.execSQL("UPDATE meta SET value=?",arrayOf(meta))
                db.setTransactionSuccessful()
            } finally {db.endTransaction()}
        }
        changed.forEach { (k,v)->original[k]=encoded(v) }
        deleted.forEach(original::remove)
        lastMeta=meta
    }
}
