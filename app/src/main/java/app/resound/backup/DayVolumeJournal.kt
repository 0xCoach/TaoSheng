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

    private data class Field(val name: String, val type: String, val keyOrder: Long)
    private data class Table(val name: String, val fields: List<Field>, val unique: List<List<String>>) {
        val primary = fields.filter { it.keyOrder > 0 }.sortedBy { it.keyOrder }.map { it.name }
        val exported = fields.filter { DayVolumeRows.exported(name, it.name) }.sortedBy { it.name }
    }

    private fun identifier(name: String) = "`" + name.replace("`", "``") + "`"
    private fun fingerprint(schema: String) = MessageDigest.getInstance("SHA-256").digest(schema.toByteArray())
        .joinToString("") { "%02x".format(it) }

    private suspend fun legacyFingerprint(db: PooledConnection): String = with(db) {
        val version = usePrepared("PRAGMA user_version") { it.step(); it.getLong(0) }
        val schema = usePrepared("""SELECT sql FROM sqlite_master WHERE tbl_name IN ($tableNames)
            AND type IN ('table','index') AND sql IS NOT NULL ORDER BY type,name""") { cursor ->
            buildString {
                appendLine(version)
                while (cursor.step()) appendLine(cursor.getText(0))
            }
        }
        fingerprint(schema)
    }

    private suspend fun verifyTracking(db: PooledConnection) = with(db) {
        val structure = tables.map { table ->
            val fields = usePrepared("PRAGMA table_info(${identifier(table)})") { c ->
                buildList { while (c.step()) add(Field(c.getText(1), c.getText(2), c.getLong(5))) }
            }
            val indexes = usePrepared("PRAGMA index_list(${identifier(table)})") { c ->
                buildList { while (c.step()) if (c.getLong(2) == 1L) add(c.getText(1)) }
            }
            val unique = indexes.sorted().map { index ->
                usePrepared("PRAGMA index_info(${identifier(index)})") { c ->
                    buildList { while (c.step()) if (!c.isNull(2)) add(c.getText(2)) }
                }
            }
            Table(table, fields, unique)
        }
        // 唯一索引也参与 REPLACE 的旧日期定位。记录索引定义以识别表达式、排序规则和部分索引。
        val uniqueDefinitions = usePrepared("""SELECT sql FROM sqlite_master WHERE tbl_name IN ($tableNames)
            AND type='index' AND upper(sql) LIKE 'CREATE UNIQUE INDEX%' ORDER BY name""") { c ->
            buildList { while (c.step()) add(c.getText(0)) }
        }
        val signature = "export-v1:" + fingerprint(buildString {
            for (table in structure) {
                appendLine(table.name)
                appendLine(table.exported)
                appendLine(table.primary)
                appendLine(table.unique)
            }
            uniqueDefinitions.forEach { appendLine(it) }
        })
        val installed = usePrepared("SELECT name FROM sqlite_master WHERE type='trigger' AND name GLOB 'volume_*'") { cursor ->
            buildSet { while (cursor.step()) add(cursor.getText(0)) }
        }
        executeSql("CREATE TABLE IF NOT EXISTS volume_structure(fingerprint TEXT, triggers TEXT, since INTEGER NOT NULL)")
        val legacy = triggers.joinToString(",")
        val expected = "2:$legacy"
        val tracking = usePrepared("SELECT fingerprint,triggers,since FROM volume_structure") {
            if (it.step() && !it.isNull(0) && !it.isNull(1)) Triple(it.getText(0), it.getText(1), it.getLong(2)) else null
        }
        var previousSince: Long? = null
        if (tracking != null && installed == triggers) {
            val (saved, triggerVersion, since) = tracking
            val sameStructure = saved == signature || !saved.startsWith("export-v1:") && saved == legacyFingerprint(db)
            if (sameStructure) {
                if (triggerVersion == expected) {
                    if (saved != signature) executeSql("UPDATE volume_structure SET fingerprint=?", arrayOf(signature))
                    return@with
                }
                // 旧触发器完整，替换触发器时保留原水位。
                if (triggerVersion == legacy) previousSince = since
            }
        }
        executeSql("CREATE TABLE IF NOT EXISTS volume_clock(epoch INTEGER NOT NULL)")
        executeSql("INSERT INTO volume_clock SELECT 1 WHERE NOT EXISTS(SELECT 1 FROM volume_clock)")
        executeSql("CREATE TABLE IF NOT EXISTS volume_changes(bucket TEXT PRIMARY KEY NOT NULL, rev INTEGER NOT NULL)")
        executeSql("CREATE INDEX IF NOT EXISTS volume_changes_rev ON volume_changes(rev)")
        executeSql("CREATE TABLE IF NOT EXISTS volume_checkpoints(target TEXT PRIMARY KEY, token TEXT NOT NULL, revision INTEGER NOT NULL)")
        if (previousSince == null) executeSql("DELETE FROM volume_checkpoints")
        for (name in installed) executeSql("DROP TRIGGER ${identifier(name)}")
        for (schema in structure) {
            val table = schema.name
            val column = DayVolumeRows.dated[table]
            fun mark(value: String, ifChanged: String = "1") = """UPDATE volume_changes SET rev=(SELECT epoch FROM volume_clock)
                WHERE ($ifChanged) AND bucket=$value AND rev < (SELECT epoch FROM volume_clock);
                INSERT INTO volume_changes(bucket,rev) SELECT $value,epoch FROM volume_clock
                WHERE ($ifChanged) AND $value IS NOT NULL AND NOT EXISTS(SELECT 1 FROM volume_changes WHERE bucket=$value);"""
            for (op in operations) {
                val isUpdate = op == "UPDATE"
                val update = if (isUpdate) " OF " + schema.exported.joinToString { identifier(it.name) } else ""
                val statements = buildString {
                    if (op != "INSERT") appendLine(mark(bucket(column, "OLD")))
                    if (op != "DELETE") {
                        // REPLACE 可能隐式删除另一日的旧行，Android 默认不保证触发其 DELETE 触发器。
                        if (column != null) for (key in (schema.unique + listOf(schema.primary)).distinct()) {
                            if (key.isEmpty() || column in key) continue
                            val lookup = key.joinToString(" AND ") { "r.${identifier(it)}=NEW.${identifier(it)}" }
                            val prior = "(SELECT ${bucket(column, "r")} FROM `$table` r WHERE $lookup)"
                            // UPDATE 的键没变时，命中的旧行已由 OLD 记过。
                            val changed = if (isUpdate) key.joinToString(" OR ") {
                                val keyColumn = identifier(it)
                                "OLD.$keyColumn IS NOT NEW.$keyColumn"
                            } else "1"
                            appendLine(mark(prior, changed))
                        }
                        val newBucket = bucket(column, "NEW")
                        // 日期来源没改时只标记一次，全局表的 UPDATE 总是同一桶。
                        if (!isUpdate) appendLine(mark(newBucket))
                        else if (column != null) appendLine(mark(newBucket, "NEW.`$column` IS NOT OLD.`$column`"))
                    }
                }
                executeSql("CREATE TRIGGER volume_${table}_$op BEFORE $op$update ON `$table` BEGIN $statements END")
            }
        }
        executeSql("DELETE FROM volume_structure")
        executeSql("INSERT INTO volume_structure SELECT ?,?,COALESCE(?,epoch) FROM volume_clock",
            arrayOf(signature, expected, previousSince))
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
