package app.resound.recordings

import androidx.room.PooledConnection
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import app.resound.data.CaptureDatabase
import app.resound.data.executeSql
import app.resound.data.readSql
import java.util.UUID

/** 与文档的按日水位独立。只登记受影响段的编号，各消费者分开确认水位。 */
internal class RecordingSourceChanges(private val database: CaptureDatabase) {
    data class Window(val token: String, val after: Long?, val through: Long)

    @Volatile private var verified = false

    suspend fun seal(previous: String?): Window = database.useWriterConnection { connection ->
        connection.immediateTransaction {
            if (!verified) install(this)
            val (identity, epoch) = usePrepared("SELECT identity,epoch FROM recording_source_clock") {
                check(it.step()); it.getText(0) to it.getLong(1)
            }
            val prefix = "$identity/"
            val prior = previous?.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)?.toLongOrNull()
            val written = usePrepared("SELECT 1 FROM recording_source_changes WHERE revision=? LIMIT 1") {
                it.bindLong(1, epoch); it.step()
            }
            val sealed = if (written) epoch else epoch - 1
            if (written) executeSql("UPDATE recording_source_clock SET epoch=epoch+1")
            Window(prefix + sealed, prior?.takeIf { it in 0..sealed }, sealed)
        }.also { verified = true }
    }

    /** 变更日志一段一行。封口之后的新写入会在下一次再读，不能在遍历中推进水位。 */
    suspend fun changed(after: Long, through: Long, visit: suspend (Set<Long>) -> Unit) {
        if (after == through) return
        var revision = after
        var last = Long.MAX_VALUE
        while (true) {
            val ids = database.readSql("""SELECT revision,id FROM recording_source_changes
                WHERE (revision,id)>(?,?) AND revision<=? ORDER BY revision,id LIMIT $PAGE""",
                arrayOf(revision,last,through)) { c ->
                buildSet {
                    while (c.step()) {
                        revision = c.getLong(0)
                        last = c.getLong(1)
                        add(last)
                    }
                }
            }
            if (ids.isEmpty()) break
            visit(ids)
            if (ids.size < PAGE) break
        }
    }

    suspend fun range(start: Long, end: Long, visit: suspend (Set<Long>) -> Unit) {
        var at = start
        var last = Long.MIN_VALUE
        while (true) {
            val ids = database.readSql("""SELECT startAt,id FROM segments
                WHERE startAt BETWEEN ? AND ? AND (startAt>? OR id>?) ORDER BY startAt,id LIMIT $PAGE""",
                arrayOf(at,end,at,last)) { c ->
                buildSet {
                    while (c.step()) {
                        at = c.getLong(0)
                        last = c.getLong(1)
                        add(last)
                    }
                }
            }
            if (ids.isEmpty()) break
            visit(ids)
            if (ids.size < PAGE) break
        }
    }

    /** 保留判定是本机派生数据。用来源版本核对有效性，变更或重建日志后旧结果自然失效。 */
    suspend fun keep(ids: Set<Long>, zone: String, read: suspend (Set<Long>) -> List<KeepRecording>): List<KeepRecording> {
        if (ids.isEmpty()) return emptyList()
        val sealed = seal(null).through
        val known = mutableSetOf<Long>()
        val result = mutableListOf<KeepRecording>()
        database.readSql("""SELECT k.id,k.day,k.media,k.speech,k.callAudio,k.imported FROM recording_keep_cache k
            LEFT JOIN recording_source_changes c ON c.id=k.id
            WHERE k.zone=? AND k.version>=COALESCE(c.revision,0) AND k.id IN (${ids.joinToString { "?" }})""",
            (listOf<Any>(zone) + ids).toTypedArray()) { c ->
            while (c.step()) {
                val id = c.getLong(0)
                known.add(id)
                if (!c.isNull(1)) result += KeepRecording(id, c.getText(1), 0, Long.MAX_VALUE,
                    c.getLong(2)!=0L, c.getLong(3)!=0L, c.getLong(4)!=0L, c.getLong(5)!=0L)
            }
        }
        val missing = ids - known
        if (missing.isNotEmpty()) {
            val rows = read(missing).associateBy { it.id }
            database.useWriterConnection { db -> db.immediateTransaction {
                for (id in missing) {
                    val row = rows[id]
                    executeSql("INSERT OR REPLACE INTO recording_keep_cache VALUES(?,?,?,?,?,?,?,?)",
                        arrayOf<Any?>(id, zone, sealed, row?.day, row?.media, row?.speech, row?.call, row?.imported))
                }
            } }
            result.addAll(rows.values)
        }
        return result
    }

    companion object { const val PAGE = 256 }

    private data class Source(val table: String, val columns: List<String>, val keys: List<String> = listOf("id")) {
        fun segments(row: String): String = when (table) {
            "segments" -> "SELECT $row.id AS id"
            "env_sounds", "transcript_lines" -> "SELECT $row.segmentId AS id"
            "import_records" -> "SELECT id FROM segments WHERE importRecordId=$row.id"
            else -> """SELECT id FROM segments WHERE $row.deleted=0
                AND startAt >= $row.startAt - COALESCE((SELECT duration FROM history_bounds WHERE source='segments'),1e25)
                AND startAt < $row.endAt AND endAt > $row.startAt
                UNION SELECT segmentId AS id FROM transcript_lines WHERE $row.deleted=0 AND eventId=$row.id"""
        }

        fun replaced(key: String): String {
            val old = segments("prior")
            if (table == "segments") return "SELECT id FROM segments WHERE $key=NEW.$key"
            // 每个唯一键只会命中一行。先确认命中，再用相同的反查规则处理被替换的行。
            return Regex("""prior[.](\w+)""").replace(old) {
                "(SELECT ${it.groupValues[1]} FROM $table WHERE $key=NEW.$key)"
            }
        }
    }

    private suspend fun install(db: PooledConnection) = with(db) {
        val sources = listOf(
            Source("segments", listOf("id","path","startAt","endAt","status","importRecordId","sourceId","sizeBytes","localAudio"), listOf("id","path")),
            Source("transcript_lines", listOf("id","segmentId","startAt","text","eventId","speakerName","speakerTag")),
            Source("env_sounds", listOf("segmentId","verdict","skipped","restored","reportedWrong"), listOf("segmentId")),
            Source("import_records", listOf("id","kind"), listOf("id","pendingId")),
            Source("memory_events", listOf("id","startAt","endAt","deleted","title","scene")),
        )
        val definitions = buildMap {
            fun mark(query: String) = """UPDATE recording_source_changes SET revision=(SELECT epoch FROM recording_source_clock)
                WHERE id IN ($query) AND revision < (SELECT epoch FROM recording_source_clock);
                INSERT INTO recording_source_changes SELECT affected.id,epoch FROM ($query) affected,recording_source_clock
                WHERE affected.id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM recording_source_changes saved WHERE saved.id=affected.id);"""
            for (source in sources) {
                val table = source.table
                val old = source.segments("OLD")
                val new = source.segments("NEW")
                val changed = source.columns.joinToString(" OR ") { "OLD.$it IS NOT NEW.$it" }
                put("${table}_insert", "AFTER INSERT ON $table BEGIN ${mark(new)} END")
                put("${table}_delete", "BEFORE DELETE ON $table BEGIN ${mark(old)} END")
                put("${table}_update", """AFTER UPDATE OF ${source.columns.joinToString()} ON $table
                    WHEN $changed BEGIN ${mark("$old UNION $new")} END""")
                for (key in source.keys) {
                    val conflict = "EXISTS(SELECT 1 FROM $table WHERE $key=NEW.$key)"
                    val replace = mark(source.replaced(key))
                    put("${table}_insert_replace_$key", "BEFORE INSERT ON $table WHEN $conflict BEGIN $replace END")
                    put("${table}_update_replace_$key",
                        "BEFORE UPDATE OF $key ON $table WHEN OLD.$key IS NOT NEW.$key AND $conflict BEGIN $replace END")
                }
            }
        }.mapKeys { "recording_source_v1_${it.key}" }
        val installed = usePrepared("SELECT name FROM sqlite_master WHERE type='trigger' AND name GLOB 'recording_source_*'") {
            buildSet { while (it.step()) add(it.getText(0)) }
        }
        executeSql("CREATE TABLE IF NOT EXISTS recording_source_clock(identity TEXT NOT NULL,epoch INTEGER NOT NULL)")
        executeSql("CREATE TABLE IF NOT EXISTS recording_source_changes(id INTEGER PRIMARY KEY,revision INTEGER NOT NULL)")
        executeSql("""CREATE TABLE IF NOT EXISTS recording_keep_cache(id INTEGER PRIMARY KEY, zone TEXT, version INTEGER,
            day TEXT, media INTEGER, speech INTEGER, callAudio INTEGER, imported INTEGER)""")
        executeSql("""CREATE TRIGGER IF NOT EXISTS audio_keep_delete AFTER DELETE ON segments
            BEGIN DELETE FROM recording_keep_cache WHERE id=OLD.id; END""")
        if (installed == definitions.keys && usePrepared("SELECT 1 FROM recording_source_clock") { it.step() })
            return@with
        for (trigger in installed) executeSql("DROP TRIGGER \"" + trigger.replace("\"", "\"\"") + "\"")
        executeSql("DELETE FROM recording_keep_cache")
        executeSql("DELETE FROM recording_source_clock")
        executeSql("DELETE FROM recording_source_changes")
        executeSql("CREATE INDEX IF NOT EXISTS recording_source_revision ON recording_source_changes(revision)")
        executeSql("INSERT INTO recording_source_clock VALUES(?,1)", arrayOf(UUID.randomUUID().toString()))
        for ((name, body) in definitions) executeSql("CREATE TRIGGER $name $body")
    }
}
