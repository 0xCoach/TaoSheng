package app.resound.push

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** 全量通道按既有协议逐日发送。按水位更新本机的日文档，依日期分页取出要发送的内容。 */
internal class ReplayDocuments(private val database: File) {
    data class Entry(val date: String, val body: String, val payload: JSONObject, val removed: Boolean) {
        // 本地核对回执不属于远端协议。重新生成当天缓存时，旧回执随该行一起替换。
        private val checked = payload.remove("_dayEventCheck") as? JSONObject
        fun cachedCheck(timeline: Boolean, rows: Boolean): DayDocumentCheck? {
            if (checked == null || checked.optBoolean("timeline") != timeline || checked.optBoolean("rows") != rows) return null
            return if (checked.optBoolean("released")) DayDocumentCheck.Release else DayDocumentCheck.Ready
        }
    }
    private fun <T> use(block: (SQLiteDatabase) -> T): T = SQLiteDatabase.openOrCreateDatabase(database, null).use(block)

    fun replace(days: Set<LocalDate>?, entries: List<Entry>) = use { db ->
        db.beginTransaction()
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS replay_day(day TEXT PRIMARY KEY, body TEXT, payload TEXT, removed INTEGER)")
            if (days == null) db.execSQL("DELETE FROM replay_day")
            else for (day in days) db.execSQL("DELETE FROM replay_day WHERE day=?",arrayOf(day.toString()))
            for (entry in entries) db.execSQL("INSERT OR REPLACE INTO replay_day VALUES(?,?,?,?)",
                arrayOf<Any>(entry.date,entry.body,entry.payload.toString(),if (entry.removed) 1 else 0))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun rememberCheck(row: Entry, timeline: Boolean, rows: Boolean, check: DayDocumentCheck) = use { db ->
        val receipt = JSONObject().put("timeline", timeline).put("rows", rows).put("released", check == DayDocumentCheck.Release)
        val local = JSONObject(row.payload.toString()).put("_dayEventCheck", receipt)
        db.execSQL("UPDATE replay_day SET payload=? WHERE day=?", arrayOf(local.toString(), row.date))
    }

    suspend fun publish(only: List<Entry>?, send: suspend (Entry) -> Boolean): Int {
        suspend fun deliver(entry: Entry): Boolean {
            if (!send(entry)) return false
            if (entry.removed) use { it.execSQL("DELETE FROM replay_day WHERE day=?",arrayOf(entry.date)) }
            return true
        }
        if (only != null) return only.count { deliver(it) }
        var after = ""
        var count = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val page = use { db -> db.rawQuery("SELECT day,body,payload,removed FROM replay_day WHERE day>? ORDER BY day LIMIT 8",arrayOf(after)).use { c ->
                buildList { while (c.moveToNext()) add(Entry(c.getString(0),c.getString(1),JSONObject(c.getString(2)),c.getInt(3)!=0)) }
            } }
            if (page.isEmpty()) return count
            for (entry in page) {
                if (deliver(entry)) count++
                after=entry.date
            }
        }
    }
}
