package app.resound.push

import android.database.sqlite.SQLiteDatabase
import java.io.File
import org.json.JSONObject

/** 按条目与提醒版本去重。历史身份只在对应条目再次成为候选时读取。 */
internal class ReminderLedger(private val file: File) {
    private fun <T> use(block: (SQLiteDatabase) -> T): T {
        file.parentFile!!.mkdirs()
        return SQLiteDatabase.openOrCreateDatabase(file,null).use { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS sent_reminder(k TEXT PRIMARY KEY, at INTEGER)")
            block(db)
        }
    }
    fun remember(keys: Collection<String>, at: Long) {
        if (keys.isEmpty()) return
        use { db ->
            db.beginTransaction()
            try {
                for (key in keys) db.execSQL("INSERT OR IGNORE INTO sent_reminder VALUES(?,?)",arrayOf<Any>(key,at))
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }
    fun candidates(legacy: JSONObject?, compute: (JSONObject) -> List<SubscriptionReminder>): List<SubscriptionReminder> {
        if (legacy!=null) remember(legacy.keys().asSequence().toList(),0)
        val all=compute(JSONObject())
        val keys=all.flatMap { it.keys }.distinct()
        if (keys.isEmpty()) return all
        val sent=JSONObject()
        use { db ->
            for (batch in keys.chunked(256)) {
                val args=batch.joinToString { "?" }
                db.rawQuery("SELECT k FROM sent_reminder WHERE k IN ($args)",batch.toTypedArray()).use { c ->
                    while (c.moveToNext()) sent.put(c.getString(0),true)
                }
            }
        }
        return if (sent.length()==0) all else compute(sent)
    }
}
