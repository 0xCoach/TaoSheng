package app.resound.diagnostics

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 仅限本进程的主库。SQLite 驱动的同步回调可能来自不同连接。 */
internal class DatabaseQueryStats(private val now: () -> Long = System::currentTimeMillis) {
    data class Bucket(val queries: Map<String, Long> = emptyMap(), val tables: Map<String, Long> = emptyMap())
    private class Counter(var count: Long = 0)
    private class Counts(val key: Long) {
        val queries = mutableMapOf<String, Counter>()
        val tables = mutableMapOf<String, Counter>()
        fun snapshot() = Bucket(queries.mapValues { it.value.count }, tables.mapValues { it.value.count })
    }
    private val buckets = mutableMapOf<Long, Counts>()
    private var active = Counts(Long.MIN_VALUE)

    private fun counts(): Counts {
        val key = now() / WINDOW_MS
        if (key != active.key) {
            buckets.keys.retainAll { it in key - 5..key }
            active = buckets.getOrPut(key) { Counts(key) }
        }
        return active
    }

    @Synchronized fun query(name: String) {
        counts().queries.getOrPut(name, ::Counter).count++
    }

    @Synchronized fun invalidated(tables: Set<String>) {
        val counters = counts().tables
        for (table in tables) counters.getOrPut(table, ::Counter).count++
    }

    @Synchronized fun current() = buckets[now() / WINDOW_MS]?.snapshot() ?: Bucket()

    fun dump(): String = buildString {
        val end = now() / WINDOW_MS
        val snapshot = synchronized(this@DatabaseQueryStats) { buckets.mapValues { it.value.snapshot() } }
        val format = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault())
        for (key in end-5..end) {
            appendLine(format.format(Instant.ofEpochMilli(key * WINDOW_MS)))
            val bucket = snapshot[key]
            if (bucket == null) { appendLine("  暂无记录"); continue }
            bucket.queries.entries.sortedByDescending { it.value }.take(10).forEach { (name, count) ->
                appendLine("  $name  $count 次")
            }
            appendLine("  失效通知 " + bucket.tables.entries.sortedByDescending { it.value }
                .joinToString { "${it.key}=${it.value}" }.ifEmpty { "无" })
        }
    }
    private companion object { const val WINDOW_MS = 600_000L }
}

/** 在 Room 真正 prepare 时归因。既不订阅业务 Flow，也不接触绑定值和结果列。 */
internal class QueryStatsDriver(
    private val delegate: SQLiteDriver, private val stats: DatabaseQueryStats,
) : SQLiteDriver by delegate {
    private val labels = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) = size > MAX_LABELS
    }

    override fun open(fileName: String): SQLiteConnection {
        val connection = delegate.open(fileName)
        return object : SQLiteConnection by connection {
            override fun prepare(sql: String): SQLiteStatement {
                val stmt = connection.prepare(sql)
                if (sql.startsWith("SELECT", ignoreCase = true) || sql.startsWith("WITH", ignoreCase = true)) {
                    val label = synchronized(labels) { labels.getOrPut(sql) { source(sql).orEmpty() } }
                    if (label.isNotEmpty()) stats.query(label)
                }
                return stmt
            }
        }
    }

    private fun source(sql: String): String? {
        // 取首见 DAO 作为标签。共用同一 SQL 的入口合并计数，仅在首次遇到该语句时取栈。
        if (sql == "SELECT * FROM import_records WHERE ${app.resound.data.RecordingOrigin.FILE_RECORD} ORDER BY startAt, id") return "ImportRecordDao.observe"
        if (sql.startsWith("SELECT * FROM room_table_modification_log", true) ||
            sql.contains("FROM room_table_modification_log", true)) return null
        val frame = Throwable().stackTrace.firstOrNull {
            it.className.startsWith("app.resound.") && "_Impl" in it.className &&
                !it.className.contains("CaptureDatabase_Impl")
        } ?: return null
        val dao = frame.className.substringAfterLast('.').substringBefore("_Impl")
        val method = frame.methodName.substringBefore('$')
        val label = if (method.startsWith("__fetchRelationship")) "关联行" else method
        return "$dao.$label"
    }

    private companion object { const val MAX_LABELS = 512 }
}
