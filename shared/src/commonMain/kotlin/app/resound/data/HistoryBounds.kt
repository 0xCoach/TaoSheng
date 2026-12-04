package app.resound.data

import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.RoomDatabase
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/** 区间长度的安全上界。即使录音跨午夜，查询仍能从开始时间索引定位。 */
@Entity(tableName = "history_bounds")
data class HistoryBound(@PrimaryKey val source: String, val duration: Long)

object HistoryBounds {
    private val askIntervals = mapOf("skill_cards" to ("at" to "endAt"), "night_events" to ("start" to "end"))
    val intervals = mapOf("segments" to ("startAt" to "endAt"), "transcript_lines" to ("startAt" to "endAt"),
        "memory_events" to ("startAt" to "endAt"), "env_sounds" to ("startAt" to "endAt"),
        "watchdog" to ("gapStart" to "gapEnd"), "import_records" to ("startAt" to "endAt"), "heartbeats" to ("intervalStart" to "at")) + askIntervals

    fun install(execute: (String) -> Unit) = install(intervals, execute)

    private fun install(fieldsByTable: Map<String, Pair<String,String>>, execute: (String) -> Unit) {
        for ((table, fields) in fieldsByTable) {
            val (start, end) = fields
            for ((suffix, operation) in listOf("insert" to "INSERT", "update" to "UPDATE OF $start,$end")) {
                execute("""CREATE TRIGGER IF NOT EXISTS bounds_${table}_$suffix AFTER $operation ON $table
                    WHEN NEW.$end - NEW.$start > (SELECT duration FROM history_bounds WHERE source='$table')
                    BEGIN UPDATE history_bounds SET duration=NEW.$end-NEW.$start WHERE source='$table'; END""")
            }
            execute("""INSERT INTO history_bounds(source,duration)
                SELECT '$table', (SELECT COALESCE(MAX($end-$start),0) FROM $table)
                WHERE NOT EXISTS(SELECT 1 FROM history_bounds WHERE source='$table')""")
        }
    }
    val callback = object : RoomDatabase.Callback() {
        override fun onOpen(connection: SQLiteConnection) {
            // 迁移库和从备份重建的库都需补齐派生上界，已有的条目保留。
            val sources = intervals.keys.joinToString(",") { "'$it'" }
            connection.prepare("SELECT count(*) FROM history_bounds WHERE source IN ($sources)").use {
                if (it.step() && it.getInt(0) == intervals.size) return
            }
            install(connection::execSQL)
        }
        override fun onCreate(connection: SQLiteConnection) = install(connection::execSQL)
    }
}
