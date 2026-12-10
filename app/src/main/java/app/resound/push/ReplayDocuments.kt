package app.resound.push

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import java.io.File
import java.time.LocalDate

/** 已生成的完整投递包。只有发布日志证明该日未变时才可原包重投，包内字段不能用来拼新文档。 */
internal class ReplayDocuments(private val database: File) {
    private fun <T> use(block: (SQLiteDatabase) -> T): T = SQLiteDatabase.openOrCreateDatabase(database, null).use(block)

    fun replace(scope: Set<LocalDate>?, dates: Set<LocalDate>) = use { db ->
        db.beginTransaction()
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS day_delivery(day TEXT PRIMARY KEY, packet TEXT, digest TEXT)")
            // 旧缓存将正文和 JSON 分开保存，没有同源保证。首次按新配置建账时作废。
            db.execSQL("DROP TABLE IF EXISTS replay_day")
            if (scope == null) db.execSQL("DELETE FROM day_delivery")
            else for (date in scope) db.execSQL("DELETE FROM day_delivery WHERE day=?", arrayOf(date.toString()))
            for (date in dates) db.execSQL("INSERT OR REPLACE INTO day_delivery(day) VALUES(?)", arrayOf(date.toString()))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    data class Delivery(val date: LocalDate, val packet: JSONObject?)

    fun deliveries(): Sequence<Delivery> = sequence {
        var after = ""
        while (true) {
            val page = use { db ->
                // 一天的投递包可能超过安卓一行能读的 2 MB：先只取键，包按段取
                db.rawQuery("SELECT rowid,day,digest FROM day_delivery WHERE day>? ORDER BY day LIMIT 8", arrayOf(after)).use { c ->
                    buildList { while (c.moveToNext()) add(Triple(c.getLong(0), c.getString(1), c.getString(2))) }
                }.map { (rowid, date, digest) ->
                    val packet = db.longText("day_delivery", "packet", rowid)?.takeIf { sha256(it) == digest }
                        ?.let(::JSONObject)?.takeIf { it.optString("date") == date }
                    Delivery(LocalDate.parse(date), packet)
                }
            }
            if (page.isEmpty()) break
            yieldAll(page)
            after = page.last().date.toString()
        }
    }

    fun acknowledge(date: LocalDate, payload: JSONObject?) = use { db ->
        if (payload == null) db.execSQL("DELETE FROM day_delivery WHERE day=?", arrayOf(date.toString()))
        else {
            val packet = payload.toString()
            db.execSQL("UPDATE day_delivery SET packet=?,digest=? WHERE day=?", arrayOf(packet, sha256(packet), date.toString()))
        }
    }
}
