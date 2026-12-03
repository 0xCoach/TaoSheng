package app.resound.backup

import androidx.room.PooledConnection
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import app.resound.data.CaptureDatabase
import app.resound.data.executeSql
import java.security.MessageDigest
import java.time.LocalDate

/** 只存本机分卷水位。旧清单、换库或上次未完成提交均可安全地重新核算。 */
internal object DayVolumeJournal {
    private const val DAY = 86_400_000L
    private const val OFFSET = 28_800_000L

    private fun bucket(column: String?, prefix: String): String = when (column) {
        null -> "'state'"
        "day" -> "$prefix.day"
        // 不用系统时区。以固定偏移分桶，读取时再映射到真实时区，兼容历史夏令时。
        else -> "strftime('%Y-%m-%d', ($prefix.`$column` + $OFFSET) / 1000.0, 'unixepoch')"
    }

    suspend fun seal(database: CaptureDatabase, features: List<String>): Long = database.useWriterConnection { db ->
        db.immediateTransaction {
            verifyTracking(this)
            for (name in features) executeSql("""INSERT OR REPLACE INTO volume_changes(bucket,rev)
                SELECT ?,epoch FROM volume_clock""", arrayOf("feature:$name"))
            val sealed = usePrepared("SELECT epoch FROM volume_clock") { it.step(); it.getLong(0) }
            executeSql("UPDATE volume_clock SET epoch=epoch+1")
            sealed
        }
    }

    private val tables = (DayVolumeRows.dated.keys + DayVolumeRows.global).sorted()
    private val operations = listOf("INSERT", "UPDATE", "DELETE")
    private val triggers = tables.flatMap { table -> operations.map { "volume_${table}_$it" } }.toSortedSet()
    private val tableNames = tables.joinToString { "'$it'" }

    private suspend fun verifyTracking(db: PooledConnection) = with(db) {
        val version = usePrepared("PRAGMA user_version") { it.step(); it.getLong(0) }
        // UNIQUE 索引也参与 REPLACE 的旧日期定位。按对象名排序，避免建表顺序影响指纹。
        val schema = usePrepared("""SELECT sql FROM sqlite_master WHERE tbl_name IN ($tableNames)
            AND type IN ('table','index') AND sql IS NOT NULL ORDER BY type,name""") { cursor ->
            buildString {
                appendLine(version)
                while (cursor.step()) appendLine(cursor.getText(0))
            }
        }
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(schema.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val installed = usePrepared("SELECT name FROM sqlite_master WHERE type='trigger' AND name GLOB 'volume_*'") { cursor ->
            buildSet { while (cursor.step()) add(cursor.getText(0)) }
        }
        executeSql("CREATE TABLE IF NOT EXISTS volume_structure(fingerprint TEXT, triggers TEXT, since INTEGER NOT NULL)")
        val expected = triggers.joinToString(",")
        val matches = usePrepared("SELECT 1 FROM volume_structure WHERE fingerprint=? AND triggers=?") {
            it.bindText(1, fingerprint); it.bindText(2, expected); it.step()
        }
        if (matches && installed == triggers) return@with
        executeSql("CREATE TABLE IF NOT EXISTS volume_clock(epoch INTEGER NOT NULL)")
        executeSql("INSERT INTO volume_clock SELECT 1 WHERE NOT EXISTS(SELECT 1 FROM volume_clock)")
        executeSql("CREATE TABLE IF NOT EXISTS volume_changes(bucket TEXT PRIMARY KEY NOT NULL, rev INTEGER NOT NULL)")
        executeSql("CREATE INDEX IF NOT EXISTS volume_changes_rev ON volume_changes(rev)")
        executeSql("CREATE TABLE IF NOT EXISTS volume_checkpoints(target TEXT PRIMARY KEY, token TEXT NOT NULL, revision INTEGER NOT NULL)")
        executeSql("DELETE FROM volume_checkpoints")
        for (name in installed) executeSql("DROP TRIGGER `" + name.replace("`", "``") + "`")
        for (table in tables) {
            val column = DayVolumeRows.dated[table]
            val fields = usePrepared("PRAGMA table_info(`$table`)") { c ->
                buildList { while (c.step()) add(c.getText(1) to c.getLong(5)) }
            }
            val primary = fields.filter { it.second > 0 }.sortedBy { it.second }.map { it.first }
            val unique = usePrepared("PRAGMA index_list(`$table`)") { c ->
                buildList { while (c.step()) if (c.getLong(2) == 1L) add(c.getText(1)) }
            }.map { index ->
                usePrepared("PRAGMA index_info(`$index`)") { c -> buildList { while (c.step()) add(c.getText(2)) } }
            }
            fun mark(value: String) = """UPDATE volume_changes SET rev=(SELECT epoch FROM volume_clock)
                WHERE bucket=$value AND rev < (SELECT epoch FROM volume_clock);
                INSERT INTO volume_changes(bucket,rev) SELECT $value,epoch FROM volume_clock
                WHERE $value IS NOT NULL AND NOT EXISTS(SELECT 1 FROM volume_changes WHERE bucket=$value);"""
            for (op in operations) {
                val update = if (op == "UPDATE") " OF " + fields.map { it.first }.filter { DayVolumeRows.exported(table, it) }
                    .joinToString { "`$it`" } else ""
                val statements = buildString {
                    if (op != "INSERT") appendLine(mark(bucket(column, "OLD")))
                    if (op != "DELETE") {
                        // REPLACE 可能隐式删除另一日的旧行，Android 默认不保证触发其 DELETE 触发器。
                        if (column != null) for (key in (unique + listOf(primary)).distinct()) {
                            if (column in key) continue
                            val lookup = key.joinToString(" AND ") { "r.`$it`=NEW.`$it`" }
                            val old = "(SELECT ${bucket(column, "r")} FROM `$table` r WHERE $lookup)"
                            // 值在 DELETE / INSERT 期间均来自业务表，不受日志变化影响。
                            appendLine(mark(old))
                        }
                        appendLine(mark(bucket(column, "NEW")))
                    }
                }
                executeSql("CREATE TRIGGER volume_${table}_$op BEFORE $op$update ON `$table` BEGIN $statements END")
            }
        }
        executeSql("DELETE FROM volume_structure")
        executeSql("INSERT INTO volume_structure SELECT ?,?,epoch FROM volume_clock", arrayOf(fingerprint, expected))
    }

    data class Window(val revision: Long, val dates: Set<String>?, val stateChanged: Boolean, val featureNames: Set<String>?)
    suspend fun window(db: PooledConnection, target: String, token: String, revision: Long): Window {
        val prior = db.usePrepared("SELECT revision FROM volume_checkpoints WHERE target=? AND token=?") {
            it.bindText(1, target); it.bindText(2, token)
            if (it.step()) it.getLong(0) else null
        } ?: return Window(revision, null, true, null)
        val dates = mutableSetOf<String>()
        val features = mutableSetOf<String>()
        var state = false
        db.usePrepared("SELECT bucket FROM volume_changes WHERE rev > ?") { c ->
            c.bindLong(1, prior)
            while (c.step()) {
                val key = c.getText(0)
                if (key.startsWith("feature:")) features += key.removePrefix("feature:")
                else if (key == "state") state = true else {
                    val start = LocalDate.parse(key).toEpochDay() * DAY - OFFSET
                    dates += key
                    dates += DayVolumeRows.day(start)
                    dates += DayVolumeRows.day(start + DAY - 1)
                }
            }
        }
        return Window(revision, dates, state, features.takeUnless { "clear" in it })
    }
}
