package app.resound.push

import app.resound.recordings.RecordingKeepRules

import android.database.sqlite.SQLiteBlobTooBigException
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File

/** 分段读一行里的长字段时每段的字符数：一个字符最多 4 字节，最多约 1.6 MB，不碰到安卓一行约 2 MB 的上限。 */
private const val ROW_PIECE = 400_000L

/** 待推送包（定时推送、附加推送）。包里的正文按条拆开，一条一行存在 receipt 里，meta 只留包头。
 *  这样状态行不随一轮推几天、每天多少原话变大，每推完一条也只改那一条。 */
internal val PENDING_PACKETS = listOf("timedPending", "extraPending")
internal val PENDING_PARTS = listOf("files", "messages", "days")
private fun pendingSection(packet: String, part: String) = "$packet/$part"
private fun pendingPart(section: String): Pair<String, String>? = section.split('/').takeIf { it.size == 2 && it[0] in PENDING_PACKETS && it[1] in PENDING_PARTS }?.let { it[0] to it[1] }

/** 按通道存储远端凭据。旧 JSON 在首次事务中导入；重试只认已提交的 SQLite 元数据。 */
internal class PublicationStateFile(
    private val legacy: File,
    private val sections: List<String>,
    private val folder: Boolean = false,
    private val readLegacy: (File)->JSONObject = { if(it.exists()) JSONObject(it.readText()) else JSONObject() },
) {
    private val file = File(legacy.parentFile, legacy.nameWithoutExtension + ".receipts")
    internal fun <T> use(action: (SQLiteDatabase) -> T): T {
        file.parentFile!!.mkdirs()
        return SQLiteDatabase.openOrCreateDatabase(file,null).use(action)
    }
    private val original = mutableMapOf<Pair<String,String>,String>()
    val json = JSONObject()
    private var lastMeta = ""
    init {
        use { db ->
            if (db.version == 1) {
                lastMeta = checkNotNull(readMeta(db)) { "推送状态缺少 meta" }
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
                val saved = readMeta(db)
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
        // 旧版本把整个待推送包写在 meta 里：读出来后立即按条拆开存，meta 缩回包头
        val inline = PENDING_PACKETS.any { packet -> json.optJSONObject(packet)?.let { head -> PENDING_PARTS.any(head::has) } == true }
        // 文件夹的待发正文已逐条落库。恢复时只读包头，包含旧版本已经拆行的包。
        if (folder && !inline) {
            json.optJSONObject("timedPending")?.put("pagedFolder", true)
            load("section LIKE ?", arrayOf("extraPending/%"))
        } else load("section LIKE ? OR section LIKE ?", PENDING_PACKETS.map { "$it/%" }.toTypedArray())
        if (inline) save()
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
            db.execSQL("DELETE FROM receipt WHERE section IN ('records','dailyHash','bundles')")
            db.execSQL("UPDATE total SET n=0")
            json.put("destination",newDestination)
            for (key in listOf("since","statusCursor","audioCursor","statusSegmentCursor","audioSegmentCursor",
                "statusSegmentPending","audioSegmentPending")) json.remove(key)
            val meta=metadata()
            db.execSQL("UPDATE meta SET value=?",arrayOf(meta))
            db.setTransactionSuccessful()
            lastMeta=meta
            for(section in listOf("records","dailyHash","bundles")) {
                val group=json.optJSONObject(section) ?: continue
                group.keys().asSequence().toList().forEach(group::remove)
            }
            original.keys.removeAll { it.first=="records" || it.first=="dailyHash" || it.first=="bundles" }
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

    private fun metadata() = JSONObject().apply {
        json.keys().forEach { key ->
            if (key in sections) return@forEach
            val value = json.get(key)
            put(key, if (key in PENDING_PACKETS && value is JSONObject)
                JSONObject(value, value.keys().asSequence().filter { it !in PENDING_PARTS }.toList().toTypedArray()) else value)
        }
    }.toString()

    /** 待推送包里按条存的部分，键为 (包/部分, 条目) */
    private fun pendingRows(into: MutableMap<Pair<String,String>,Any>) {
        for (packet in PENDING_PACKETS) {
            val head = json.optJSONObject(packet) ?: continue
            for (part in PENDING_PARTS) head.optJSONObject(part)?.let { map -> map.keys().forEach { into[pendingSection(packet, part) to it] = map.get(it) } }
        }
    }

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

    /** 安卓读一行最多约 2 MB（CursorWindow），写进去不受这个限制。待发消息包存在 meta 这一行里，原话多的一天就有一两 MB，
     *  一轮里几天加起来就超了。超了就让 SQLite 用 substr 分段返回这个字段，读到的内容和整行读出来一样。 */
    private fun readMeta(db: SQLiteDatabase): String? = try {
        db.rawQuery("SELECT value FROM meta", null).use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (_: SQLiteBlobTooBigException) {
        db.rawQuery("SELECT rowid FROM meta", null).use { c -> if (c.moveToFirst()) segmented(db, "meta", "value", c.getLong(0)) else null }
    }

    private fun segmented(db: SQLiteDatabase, table: String, column: String, rowid: Long) = db.longText(table, column, rowid)

    private fun load(where: String, args: Array<String>) = use { db ->
        fun accept(section: String, key: String, value: String) {
            pendingPart(section)?.let { (packet, part) ->
                if (original.putIfAbsent(section to key, value) != null) return
                // 包头已经不在（推完了）：留在 original 里，下次保存时删掉这条
                val head = json.optJSONObject(packet) ?: return
                (head.optJSONObject(part) ?: JSONObject().also { head.put(part, it) }).put(key, JSONTokener(value).nextValue())
                return
            }
            if (section !in sections || original.putIfAbsent(section to key,value)!=null) return
            if(section=="history") {
                val history=json.optJSONArray(section) ?: org.json.JSONArray().also { json.put(section,it) }
                history.put(key.toInt(),JSONObject(value))
            } else json.getJSONObject(section).put(key,JSONTokener(value).nextValue())
        }
        try {
            db.rawQuery("SELECT section,k,data FROM receipt WHERE $where",args).use { c ->
                while (c.moveToNext()) accept(c.getString(0),c.getString(1),c.getString(2))
            }
        } catch (_: SQLiteBlobTooBigException) {
            // 读到超长的那一行时，前面的行已经收下；这里按 rowid 重取一遍，收过的会被 accept 跳过。
            val rows = db.rawQuery("SELECT rowid,section,k FROM receipt WHERE $where ORDER BY rowid",args).use { c ->
                buildList { while (c.moveToNext()) add(Triple(c.getLong(0),c.getString(1),c.getString(2))) }
            }
            for ((rowid,section,key) in rows) accept(section,key,checkNotNull(segmented(db,"receipt","data",rowid)))
        }
    }
    /** 释放已落盘的页。连同原值一起释放，save 不会将换页当作删除。 */
    fun release(vararg sections: String) {
        for (section in sections) {
            val group = json.getJSONObject(section)
            for (key in group.keys().asSequence().toList()) {
                original.remove(section to key)
                group.remove(key)
            }
        }
    }

    // 包头最后才提交。构建途中退出的散行不算待发包，下次构建前丢弃。
    fun beginFolder() {
        check(!json.has("timedPending"))
        use { it.execSQL("DELETE FROM receipt WHERE section IN ('timedPending/files','timedPending/days')") }
    }

    fun stageFolder(packet: TimedPacket) {
        if (packet.files.length() + packet.days.length() == 0) return
        use { db ->
            db.beginTransaction()
            try {
                for ((part, group) in listOf("files" to packet.files, "days" to packet.days)) {
                    for (key in group.keys().asSequence().toList()) put(db, "timedPending/$part", key, requireNotNull(group.remove(key)))
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }

    fun folderPart(section: String, key: String): Any? = use { db ->
        val args = arrayOf(section, key)
        val data = try {
            db.rawQuery("SELECT data FROM receipt WHERE section=? AND k=?", args).use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (_: SQLiteBlobTooBigException) {
            db.rawQuery("SELECT rowid FROM receipt WHERE section=? AND k=?", args).use {
                check(it.moveToFirst())
                db.longText("receipt", "data", it.getLong(0))
            }
        }
        data?.let { JSONTokener(it).nextValue() }
    }

    fun discard(section: String) = use { db -> db.execSQL("DELETE FROM receipt WHERE section=?", arrayOf(section)) }
    fun folderFileCount() = use { db ->
        db.rawQuery("SELECT COUNT(*) FROM receipt WHERE section='files' AND k!='README.md' AND k NOT LIKE '周报/%'", null).use {
            it.moveToFirst()
            it.getInt(0)
        }
    }
    /** [transcriptBodies] 为 false 时不读上次发布的原话正文。它只在删除该文件时用到，历史长了能占几十 MB。 */
    fun all(excluding: Set<String> = emptySet(), transcriptBodies: Boolean = true) {
        val rows = if (transcriptBodies) "1" else "NOT (section='templates' AND k LIKE 'transcripts/%')"
        if (excluding.isEmpty()) load(rows, emptyArray())
        else load("$rows AND section NOT IN (${excluding.joinToString { "?" }})", excluding.toTypedArray())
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
    fun pendingDeletes() = load("rowid IN (SELECT rowid FROM receipt WHERE section='records' AND manual=0 LIMIT 200)", emptyArray())
    fun keys(section:String,values:Collection<String>) {
        for (batch in values.chunked(200)) load("section=? AND k IN (${batch.joinToString { "?" }})",(listOf(section)+batch).toTypedArray())
    }
    fun ids(ids: List<Long>) {
        for(batch in ids.chunked(200)) load("section='records' AND k IN (${batch.joinToString { "?" }})",batch.map(Long::toString).toTypedArray())
    }
    /** 键以 [prefix] 开头的全部条目 */
    fun prefix(section: String, prefix: String) = load("section=? AND substr(k,1,?)=?", arrayOf(section, prefix.length.toString(), prefix))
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
        pendingRows(next)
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
                // 全部文件确认后，日基线、完成标志和水位在同一事务生效。
                val packet = json.optJSONObject("timedPending")
                if (packet?.optBoolean("pagedFolder") == true && packet.optBoolean("completed")) {
                    db.execSQL("UPDATE OR REPLACE receipt SET section='timedDays' WHERE section='timedPending/days'")
                    db.execSQL("DELETE FROM receipt WHERE section='timedPending/files'")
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

/** 按段取出一行里的长字段（安卓一行最多读约 2 MB）。substr 按字符取，不会把一个字切成两半。字段为 NULL 时返回 null。 */
internal fun SQLiteDatabase.longText(table: String, column: String, rowid: Long): String? {
    val length = rawQuery("SELECT length($column) FROM $table WHERE rowid=?", arrayOf(rowid.toString())).use {
        check(it.moveToFirst()); if (it.isNull(0)) null else it.getLong(0)
    } ?: return null
    return buildString {
        var start = 1L
        while (start <= length) {
            rawQuery("SELECT substr($column,?,?) FROM $table WHERE rowid=?", arrayOf(start.toString(), ROW_PIECE.toString(), rowid.toString()))
                .use { check(it.moveToFirst()); append(it.getString(0)) }
            start += ROW_PIECE
        }
    }
}
