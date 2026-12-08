package app.resound.recordings

import androidx.room.PooledConnection
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import app.resound.data.CaptureDatabase
import app.resound.data.executeSql
import java.util.UUID

/** 与文档的按日水位独立。只登记受影响段的编号，各消费者分开确认水位。 */
internal class RecordingSourceChanges(private val database: CaptureDatabase) {
    data class Window(val token: String, val ids: Set<Long>?)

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
            val ids = prior?.takeIf { it in 0..sealed }?.let {
                usePrepared("SELECT id FROM recording_source_changes WHERE revision>?") { cursor ->
                    cursor.bindLong(1, it)
                    buildSet { while (cursor.step()) add(cursor.getLong(0)) }
                }
            }
            Window(prefix + sealed, ids)
        }.also { verified = true }
    }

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
        if (installed == definitions.keys && usePrepared("SELECT 1 FROM recording_source_clock") { it.step() })
            return@with
        for (trigger in installed) executeSql("DROP TRIGGER \"" + trigger.replace("\"", "\"\"") + "\"")
        executeSql("DELETE FROM recording_source_clock")
        executeSql("DELETE FROM recording_source_changes")
        executeSql("CREATE INDEX IF NOT EXISTS recording_source_revision ON recording_source_changes(revision)")
        executeSql("INSERT INTO recording_source_clock VALUES(?,1)", arrayOf(UUID.randomUUID().toString()))
        for ((name, body) in definitions) executeSql("CREATE TRIGGER $name $body")
    }
}
