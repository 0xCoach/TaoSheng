package app.resound.push

import androidx.room.PooledConnection
import androidx.room.deferredTransaction
import androidx.room.immediateTransaction
import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import app.resound.data.CaptureDatabase
import app.resound.data.executeSql
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** 在写入事务中按主键合并变更，失效通知只唤醒调度器。 */
internal class AdditionalPushJournal(private val database: CaptureDatabase) {
    data class Changes(val cursor: String, val keys: Map<String, Long>)
    private data class Source(val table: String, val content: String, val keys: (String) -> String)

    private val sources = listOf(
        Source("topics", "Topics") { "SELECT $it.id AS key" },
        Source("topic_marks", "Topics") { "SELECT $it.topicId AS key" },
        Source("topic_spans", "Topics") { "SELECT $it.topicId AS key" },
        Source("memory_events", "Topics") { "SELECT id AS key FROM push_topic_links WHERE event=$it.id" },
        Source("skill_cards", "Topics") { "SELECT id AS key FROM push_topic_links WHERE card=$it.id" },
        Source("things", "Things") { "SELECT $it.id AS key" },
        Source("thing_records", "Things") { "SELECT $it.thingId AS key WHERE $it.status='Accepted'" },
        Source("nights", "Sleep") { "SELECT $it.date AS key WHERE $it.kind='night' AND $it.state='Ready'" },
        Source("night_weeks", "Weeks") { "SELECT $it.weekStart AS key" },
    )

    private val initialization = Mutex()
    private var ready = false

    suspend fun initialize() = initialization.withLock {
        if (ready) return@withLock
        install()
        ready = true
    }

    private suspend fun install() = database.useWriterConnection { connection ->
        connection.immediateTransaction {
            executeSql("CREATE TABLE IF NOT EXISTS push_content_clock(id TEXT NOT NULL, rev INTEGER NOT NULL)")
            val initialized = usePrepared("SELECT 1 FROM push_content_clock LIMIT 1") { it.step() }
            if (initialized) return@immediateTransaction
            executeSql("INSERT INTO push_content_clock VALUES(?,1)", arrayOf(UUID.randomUUID().toString()))
            executeSql("""CREATE TABLE push_content_changes(content TEXT NOT NULL, key TEXT NOT NULL,
                rev INTEGER NOT NULL, at INTEGER NOT NULL, PRIMARY KEY(content,key))""")
            executeSql("CREATE INDEX push_content_rev ON push_content_changes(content,rev)")
            executeSql("CREATE INDEX push_content_at ON push_content_changes(content,at)")
            executeSql("CREATE TABLE push_topic_links(id INTEGER PRIMARY KEY, event INTEGER, card INTEGER)")
            executeSql("CREATE INDEX push_topic_event ON push_topic_links(event)")
            executeSql("CREATE INDEX push_topic_card ON push_topic_links(card)")
            executeSql("INSERT INTO push_topic_links SELECT id,eventId,cardId FROM topics")
            executeSql("""INSERT INTO push_content_changes
                SELECT 'Topics',t.id,1,MAX(t.createdAt,COALESCE(e.editedAt,e.createdAt,0),COALESCE(c.generatedAt,0),
                    COALESCE((SELECT MAX(at) FROM topic_marks WHERE topicId=t.id),0),
                    COALESCE((SELECT MAX(endAt) FROM topic_spans WHERE topicId=t.id),0))
                FROM topics t LEFT JOIN memory_events e ON e.id=t.eventId LEFT JOIN skill_cards c ON c.id=t.cardId""")
            executeSql("INSERT INTO push_content_changes SELECT 'Things',id,1,updatedAt FROM things")
            executeSql("INSERT INTO push_content_changes SELECT 'Weeks',weekStart,1,0 FROM night_weeks")
            for (source in sources) for (operation in listOf("INSERT", "UPDATE", "DELETE")) {
                if (source.table != "nights" || operation != "DELETE") executeSql(trigger(source, operation))
            }
        }
    }

    private fun trigger(source: Source, operation: String): String {
        val rows = buildList {
            if (operation != "INSERT") add(source.keys("OLD"))
            if (operation != "DELETE") add(source.keys("NEW"))
        }.joinToString(" UNION ")
        val links = when {
            source.table != "topics" -> ""
            operation == "DELETE" -> "DELETE FROM push_topic_links WHERE id=OLD.id;"
            else -> """UPDATE push_topic_links SET event=NEW.eventId,card=NEW.cardId WHERE id=NEW.id;
                INSERT INTO push_topic_links SELECT NEW.id,NEW.eventId,NEW.cardId
                WHERE NOT EXISTS(SELECT 1 FROM push_topic_links WHERE id=NEW.id);"""
        }
        val condition = if (source.table == "nights") {
            "WHEN NEW.kind='night' AND NEW.state='Ready'" +
                if (operation == "UPDATE") " AND (OLD.state!='Ready' OR OLD.date!=NEW.date OR OLD.kind!=NEW.kind)" else ""
        } else ""
        return """CREATE TRIGGER push_content_${source.table}_$operation AFTER $operation ON ${source.table} $condition BEGIN
            UPDATE push_content_clock SET rev=rev+1 WHERE EXISTS(SELECT 1 FROM ($rows) WHERE key IS NOT NULL);
            UPDATE push_content_changes SET rev=(SELECT rev FROM push_content_clock),
                at=CAST((julianday('now')-2440587.5)*86400000 AS INTEGER)
                WHERE content='${source.content}' AND key IN (SELECT key FROM ($rows));
            INSERT INTO push_content_changes SELECT '${source.content}',keys.key,clock.rev,
                CAST((julianday('now')-2440587.5)*86400000 AS INTEGER)
                FROM ($rows) AS keys CROSS JOIN push_content_clock AS clock WHERE keys.key IS NOT NULL
                AND NOT EXISTS(SELECT 1 FROM push_content_changes WHERE content='${source.content}' AND key=keys.key);
            $links
            END"""
    }

    suspend fun revisions(contents: Set<String>): Map<String, Long> = database.useReaderConnection { connection ->
        contents.associateWith { content ->
            connection.usePrepared("SELECT COALESCE(MAX(rev),0) FROM push_content_changes WHERE content=?") {
                it.bindText(1, content)
                it.step()
                it.getLong(0)
            }
        }
    }

    suspend fun changes(content: String, cursor: String?, bounds: LongRange? = null): Changes {
        initialize()
        return database.useReaderConnection { connection ->
            connection.deferredTransaction {
                val (identity, revision) = usePrepared("SELECT id,rev FROM push_content_clock") {
                    check(it.step())
                    it.getText(0) to it.getLong(1)
                }
                val previous = cursor?.takeIf { it.startsWith("$identity/") }?.substringAfter('/')?.toLongOrNull()
                    ?.takeIf { it <= revision } ?: 0L
                val keys = readChanges(content, previous, bounds)
                Changes("$identity/$revision", keys)
            }
        }

    }

    private suspend fun PooledConnection.readChanges(content: String, previous: Long, bounds: LongRange?): Map<String, Long> {
        val sql = "SELECT key,at FROM push_content_changes WHERE content=? AND rev>?" +
            if (bounds == null) "" else " AND at BETWEEN ? AND ?"
        return usePrepared(sql) { cursor ->
            cursor.bindText(1, content)
            cursor.bindLong(2, previous)
            if (bounds != null) {
                cursor.bindLong(3, bounds.first)
                cursor.bindLong(4, bounds.last)
            }
            buildMap { while (cursor.step()) put(cursor.getText(0), cursor.getLong(1)) }
        }
    }
}
