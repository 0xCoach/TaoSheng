package app.resound.ask.sources

import androidx.sqlite.SQLiteStatement
import app.resound.ask.AskSource
import app.resound.ask.core.*
import app.resound.data.CaptureDatabase
import app.resound.data.readSql
import app.resound.net.Obj
import kotlinx.datetime.TimeZone

/** 一个访问过程消费时间窗口内的行；明细取够即停，统计不受明细截断影响。 */
internal data class Observation(
    val record: AskSource, val group: String = record.title, val duration: Long? = null,
    val groups: List<String> = listOf(group), val groupCount: Long = 1,
    val brief: String? = null, val counts: Map<String, Long> = emptyMap(), val fields: Obj = Obj(),
)

internal interface DetailList {
    fun add(row: Observation)
    fun rows(): List<AskListEntry>
}

internal class RecordList(private val fields: (Observation) -> Obj?) : DetailList {
    private val entries = mutableListOf<AskListEntry>()
    override fun add(row: Observation) {
        fields(row)?.let { entries += AskListEntry(it,row.record) }
    }
    override fun rows() = entries
}

internal fun PeriodList(include: (Observation) -> Boolean) =
    RecordList { row -> row.fields.takeIf { include(row) } }

internal typealias Visit = suspend (AskRange, (Observation) -> Boolean) -> Unit

internal class RecordSource(
    override val info: AskSourceInfo, private val zone: TimeZone,
    private val access: suspend () -> MissingReason?, private val coverage: suspend () -> String?,
    override val includeInOverview: Boolean = true,
    private val matches: (Observation, Obj) -> Boolean = { _, filters -> require(filters.length() == 0); true },
    private val groupCountField: String? = null,
    private val listRows: (() -> DetailList)? = null,
    private val orderedCount: (suspend (AskRange) -> Long)? = null,
    private val visit: Visit,
) : AskSourceProvider {
    override suspend fun status(): SourceStatus {
        access()?.let { return SourceStatus(it) }
        if (info.collectionMode == CollectionMode.OnDemand) return SourceStatus()
        val day = coverage()
        return SourceStatus(if (day == null) MissingReason.no_coverage else null, day)
    }

    override suspend fun query(range: AskRange, keywords: List<String>, limit: Int, filters: Obj): AskPage {
        require(limit in 1..40)
        // 普通行源可以只计数并读取一页。派生来源需先合并时段或解码，流式计数并保留最新的 limit 条。
        val listing = listRows?.invoke()
        val known = if (listing == null && keywords.isEmpty() && filters.length() == 0) orderedCount?.invoke(range) else null
        val allHistory = range.from == null && range.to == null
        val byTime = compareBy<AskRecord> { it.source.at }.thenBy { it.source.id }.thenBy { it.source.kind }
        val newest = java.util.PriorityQueue(limit, byTime)
        val rows = mutableListOf<AskRecord>()
        var count = 0L
        visit(range) { observation ->
            val source = observation.record
            if (matches(observation, filters) && (keywords.isEmpty() || keywords.any { source.title.contains(it, true) || source.quote.contains(it, true) })) {
                listing?.add(observation)
                count++
                val row = AskRecord(source, observation.fields)
                if (allHistory && known == null) {
                    newest.add(row)
                    if (newest.size > limit) newest.remove()
                } else if (rows.size < limit) rows += row
            }
            known == null || rows.size < limit
        }
        val total = known ?: count
        return AskPage(if (allHistory && known == null) newest.sortedWith(byTime.reversed()) else rows,
            total > limit, Obj().put("matchedCount", total), listing?.rows())
    }

    suspend fun firstBrief(day: kotlinx.datetime.LocalDate): AskRecord? {
        var result: AskRecord? = null
        visit(AskRange(day.toString(), day.toString())) { row ->
            val brief = row.brief?.takeIf { it.isNotBlank() }
            if (brief != null) result = AskRecord(row.record.copy(quote = brief.take(160)))
            result == null
        }
        return result
    }

    override suspend fun stats(range: AskRange, filters: Obj): AskPage {
        var count = 0L
        var earliest = Long.MAX_VALUE
        var latest: Observation? = null
        var millis = 0L
        var durations = 0L
        val groups = mutableMapOf<String, Long>()
        val times = mutableMapOf<String, Long>()
        val metrics = mutableMapOf<String, Long>()
        val entries = if (filters.length() > 0) mutableListOf<AskListEntry>() else null
        val latestByGroup = mutableMapOf<String, Observation>()
        visit(range) { observation ->
            if (!matches(observation, filters)) return@visit true
            val source = observation.record
            count++
            entries?.add(AskListEntry(Obj().put("time",AskTime.format(source.at,zone)).put("title",source.title)))
            earliest = minOf(earliest, source.at)
            if (latest == null || source.at > latest!!.record.at) latest = observation
            if (observation.fields.keys().isNotEmpty() && source.at > (latestByGroup[observation.group]?.record?.at ?: Long.MIN_VALUE))
                latestByGroup[observation.group] = observation
            for (key in observation.groups) groups[key] = groups.getOrElse(key) { 0L } + observation.groupCount
            observation.duration?.let {
                millis += it
                durations++
                for (key in observation.groups) times[key] = times.getOrElse(key) { 0L } + it
            }
            for ((key, value) in observation.counts) metrics[key] = metrics.getOrElse(key) { 0L } + value
            true
        }
        val last = latest ?: return AskPage(emptyList(), metadata = Obj().put("count", 0), listing = entries)
        val sample = last.record
        val ordered = groups.entries.sortedByDescending { it.value }
        val fields = Obj().put("count", count).put("earliest", AskTime.format(earliest, zone))
            .put("latest", AskTime.format(sample.at, zone)).put("latestRecord", last.fields)
        if (durations > 0) fields.put("durationMs", millis).put("averageMs", millis / durations)
        groupCountField?.let { fields.put(it,groups.size) }
        val byGroup = Obj()
        for ((key, n) in ordered.take(12)) byGroup.put(key.take(80), Obj().put("count", n).put("durationMs", times[key])
            .put("latestRecord", latestByGroup[key]?.fields))
        for ((key, value) in metrics) fields.put(key, value)
        fields.put("groups", byGroup)
        val summary = buildString {
            append("${info.name}共 ${count} 条")
            if (durations > 0) append("，合计 ${millis / 60000} 分钟")
            if (ordered.size > 1 || times.isNotEmpty()) append(ordered.take(8).joinToString("、", "，") { (key, n) ->
                key.take(32) + " " + n + " 次" + (times[key]?.let { "（${it / 60000} 分钟）" } ?: "")
            })
            append("。最近：${sample.quote}")
        }
        return AskPage(listOf(AskRecord(sample.copy(quote = summary.take(900)), fields)), ordered.size > 12,
            listing = entries?.sortedByDescending { it.fields.optString("time") })
    }
}

/** 各类明细轮流占一个名额，条数和字符预算均沿用目录上限。 */
internal fun <T> interleave(groups: List<List<T>>): Sequence<T> = sequence {
    val iterators = groups.map { it.iterator() }
    while (iterators.any { it.hasNext() }) {
        for (items in iterators) if (items.hasNext()) yield(items.next())
    }
}

internal class SourceDatabase(val db: CaptureDatabase, val zone: TimeZone) {
    fun interval(start: Long, end: Long) = Obj().put("start",time(start)).put("end",time(end))
    fun time(at: Long) = AskTime.format(at, zone)
    suspend fun maximum(table: String, field: String) = db.readSql("SELECT MAX($field) FROM $table") { c ->
        if (c.step() && !c.isNull(0)) time(c.getLong(0)).take(10) else null
    }

    /** SQL/列名由模块定义；用户的时间和关键词从不拼入语句。 */
    suspend fun scan(sql: String, args: Array<out Any?>, accept: (SQLiteStatement) -> Boolean) =
        db.readSql(sql, args) { c -> while (c.step() && accept(c)) { /* 游标流式读取 */ } }
}

internal fun SQLiteStatement.text(i: Int) = if (isNull(i)) "" else getText(i)
internal fun overlap(table: String, start: String, end: String) =
    "$start >= ?1 - COALESCE((SELECT duration FROM history_bounds WHERE source='$table'),1e25) AND $start < ?2 AND ($end > ?1 OR $start >= ?1)"

internal fun SourceDatabase.rows(
    id: String, name: String, description: String, table: String, field: String, sql: String,
    collectionMode: CollectionMode, extra: Set<String> = emptySet(), kinds: Set<String> = setOf(id), access: suspend () -> MissingReason? = { null },
    filters: List<AskFilter> = emptyList(), coverage: suspend () -> String? = { maximum(table, field) },
    matches: (Observation, Obj) -> Boolean = { _, supplied -> require(supplied.length() == 0); true },
    listRows: (() -> DetailList)? = null,
    // SQL 已按出处时间倒序排列，且每一行都产生一条明细时可用。
    orderByTime: String? = null,
    decode: (SQLiteStatement, LongRange) -> Observation?,
): RecordSource = RecordSource(
    AskSourceInfo(id, name, description, setOf(table) + extra, field, "index_${table}_$field", collectionMode, kinds, filters), zone,
    access, coverage, matches = matches, listRows = listRows,
    orderedCount = if (orderByTime == null) null else { range ->
        db.readSql("SELECT COUNT(*) FROM ($sql)", arrayOf(range.start(zone), range.end(zone))) { c ->
            check(c.step())
            c.getLong(0)
        }
    },
) { range, accept ->
    val ordered = if (orderByTime == null) sql else "$sql ORDER BY $orderByTime"
    val bounds = range.start(zone)..<range.end(zone)
    scan(ordered, arrayOf(bounds.first, bounds.endExclusive)) { row -> decode(row, bounds)?.let(accept) ?: true }
}
