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
    val intervals = mapOf("segments" to ("startAt" to "endAt"), "transcript_lines" to ("startAt" to "endAt"),
        "memory_events" to ("startAt" to "endAt"), "env_sounds" to ("startAt" to "endAt"),
        "import_records" to ("startAt" to "endAt"), "heartbeats" to ("intervalStart" to "at"))

    fun install(execute: (String) -> Unit) {
        for ((table, fields) in intervals) {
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
        override fun onCreate(connection: SQLiteConnection) = install(connection::execSQL)
    }
}
