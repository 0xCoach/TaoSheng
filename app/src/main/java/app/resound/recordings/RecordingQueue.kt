package app.resound.recordings

import app.resound.push.PublicationStateFile
import java.time.LocalDate

/** 队列与上传凭据同库。先登记待办再确认来源水位，先确认文件再移除待办，中断可重复核对。 */
internal class RecordingQueue(private val index: PublicationStateFile) {
    init {
        index.use { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS audio_pending(id INTEGER PRIMARY KEY, at INTEGER NOT NULL)")
            db.execSQL("CREATE INDEX IF NOT EXISTS pending_order ON audio_pending(at)")
            db.execSQL("CREATE TABLE IF NOT EXISTS audio_days(day TEXT PRIMARY KEY)")
        }
    }

    fun reset() = index.use { db ->
        db.execSQL("DELETE FROM audio_pending")
        db.execSQL("DELETE FROM audio_days")
    }

    suspend fun earlier(since: LocalDate, visit: suspend (Set<Long>) -> Unit) {
        var last = ""
        while (true) {
            val ids = index.use { db ->
                db.rawQuery("""SELECT k FROM receipt WHERE section='records' AND day<? AND k>?
                    ORDER BY k LIMIT ${RecordingSourceChanges.PAGE}""", arrayOf(since.toString(), last)).use { c ->
                    buildSet {
                        while (c.moveToNext()) {
                            last = c.getString(0)
                            add(last.toLong())
                        }
                    }
                }
            }
            if (ids.isEmpty()) return
            visit(ids)
        }
    }

    fun includeDays(today: LocalDate, full: Boolean) = index.use { db ->
        val sections = if (full) "('dirtyDays','dailyHash')" else "('dirtyDays')"
        db.execSQL("INSERT OR IGNORE INTO audio_days SELECT k FROM receipt WHERE section IN $sections AND k<?",
            arrayOf(today.toString()))
    }

    fun update(ids: Collection<Long>, pending: List<RecordingSource>, days: Set<LocalDate>) = index.use { db ->
        db.beginTransaction()
        try {
            if (ids.isNotEmpty()) db.execSQL("DELETE FROM audio_pending WHERE id IN (${ids.joinToString { "?" }})", ids.toTypedArray())
            db.compileStatement("INSERT OR REPLACE INTO audio_pending VALUES(?,?)").use { insert ->
                for (row in pending) {
                    insert.bindLong(1, row.id)
                    insert.bindLong(2, row.row.segment.startAt)
                    insert.executeInsert()
                }
            }
            for (day in days) db.execSQL("INSERT OR IGNORE INTO audio_days VALUES(?)", arrayOf(day.toString()))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun next() = index.use { db ->
        db.rawQuery("SELECT id FROM audio_pending ORDER BY at,id LIMIT 20", null).use { c ->
            buildSet { while (c.moveToNext()) add(c.getLong(0)) }
        }
    }

    fun count() = index.use { db -> db.compileStatement("SELECT count(*) FROM audio_pending").use { it.simpleQueryForLong().toInt() } }
    fun days(today: LocalDate) = index.use { db ->
        db.rawQuery("SELECT day FROM audio_days WHERE day<? ORDER BY day LIMIT 20", arrayOf(today.toString())).use { c ->
            buildList { while (c.moveToNext()) add(LocalDate.parse(c.getString(0))) }
        }
    }
    fun done(day: LocalDate) = index.use { it.execSQL("DELETE FROM audio_days WHERE day=?", arrayOf(day.toString())) }
}
