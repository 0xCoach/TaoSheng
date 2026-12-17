package app.resound.push

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.time.LocalDate

/** 分类文件只能整篇替换。平时按日期维护正文片段，只在该文件确有改动时读取整篇。 */
internal class CategoryDocuments(private val database: File) {
    private fun <T> use(block: (SQLiteDatabase) -> T): T = SQLiteDatabase.openOrCreateDatabase(database, null).use(block)

    fun initialized(): Boolean = use { db ->
        db.rawQuery("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name IN ('category_row','category_pending')", null).use {
            it.moveToFirst() && it.getInt(0) == 2
        }
    }

    fun update(rows: List<MemoryFolder.CategoryRow>, days: Set<LocalDate>?, alsoRefresh: Set<String>,
        expiredTodos: Map<Long, LocalDate>): Set<String> = use { db ->
        db.beginTransaction()
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS category_row(day TEXT, path TEXT, at INTEGER, id INTEGER, body TEXT, PRIMARY KEY(day,path,id))")
            db.execSQL("CREATE INDEX IF NOT EXISTS category_output ON category_row(path,at,id)")
            db.execSQL("CREATE TABLE IF NOT EXISTS category_pending(path TEXT PRIMARY KEY)")
            val pending = alsoRefresh.toMutableSet()
            if (days == null) {
                db.execSQL("DELETE FROM category_row")
                db.execSQL("DELETE FROM category_pending")
            }
            for ((id, day) in expiredTodos) {
                val path = "todos-and-appointments.md"
                if (db.delete("category_row", "day=? AND path=? AND id=?", arrayOf(day.toString(), path, id.toString())) > 0)
                    pending.add(path)
            }
            val groups = rows.groupBy { it.date }
            for (day in days ?: groups.keys) {
                val next = groups[day].orEmpty().associateBy { it.path to it.id }
                val previous = mutableMapOf<Pair<String, Long>,Pair<Long,String>>()
                if (days != null) db.rawQuery("SELECT path,id,at,body FROM category_row WHERE day=?", arrayOf(day.toString())).use { c ->
                    while (c.moveToNext()) previous[c.getString(0) to c.getLong(1)] = c.getLong(2) to c.getString(3)
                }
                for ((path,id) in previous.keys - next.keys) {
                    db.execSQL("DELETE FROM category_row WHERE day=? AND path=? AND id=?", arrayOf<Any>(day.toString(),path,id))
                    pending.add(path)
                }
                for ((key,row) in next) if (previous[key] != (row.at to row.body)) {
                    db.execSQL("INSERT OR REPLACE INTO category_row VALUES(?,?,?,?,?)", arrayOf<Any>(day.toString(),row.path,row.at,row.id,row.body))
                    pending.add(row.path)
                }
            }
            for (path in pending) db.execSQL("INSERT OR IGNORE INTO category_pending VALUES(?)", arrayOf(path))
            val result = db.rawQuery("SELECT path FROM category_pending",null).use { c ->
                buildSet { while (c.moveToNext()) add(c.getString(0)) }
            }
            db.setTransactionSuccessful()
            result
        } finally { db.endTransaction() }
    }

    fun body(path: String): List<String> = use { db ->
        db.rawQuery("SELECT body FROM category_row WHERE path=? ORDER BY at,id", arrayOf(path)).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
    }

    fun acknowledge() = use { it.execSQL("DELETE FROM category_pending") }
}
