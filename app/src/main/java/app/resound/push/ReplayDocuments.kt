package app.resound.push

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** 全量通道按既有协议逐日发送。按水位更新本机的日文档，依日期分页取出要发送的内容。 */
internal class ReplayDocuments(private val database: File) {
    data class Entry(val date: String, val body: String, val payload: JSONObject, val removed: Boolean)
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

    suspend fun publish(send: suspend (Entry) -> Unit): Int {
        var after = ""
        var count = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val page = use { db -> db.rawQuery("SELECT day,body,payload,removed FROM replay_day WHERE day>? ORDER BY day LIMIT 8",arrayOf(after)).use { c ->
                buildList { while (c.moveToNext()) add(Entry(c.getString(0),c.getString(1),JSONObject(c.getString(2)),c.getInt(3)!=0)) }
            } }
            if (page.isEmpty()) return count
            for (entry in page) {
                send(entry)
                if (entry.removed) use { it.execSQL("DELETE FROM replay_day WHERE day=?",arrayOf(entry.date)) }
                after=entry.date
                count++
            }
        }
    }
}
