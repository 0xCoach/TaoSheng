package app.resound.ask.sources

import app.resound.ask.AskSource
import app.resound.ask.core.*
import app.resound.net.Arr
import app.resound.net.Obj

internal typealias LegacySearch = suspend (String, Obj, MutableList<AskSource>) -> Obj

/** 保留混合搜索、说话人和地点筛选及其结果字段。全范围统计单走时间索引。 */
internal class MemorySource(
    private val records: AskSourceProvider, private val type: AskDataSource,
    private val store: SourceDatabase, private val search: LegacySearch, private val availability: suspend () -> SourceStatus,
) : AskSourceProvider by records {
    override val includeInOverview = type != AskDataSource.lines && type != AskDataSource.semantic
    override suspend fun daySummary(day: kotlinx.datetime.LocalDate): AskRecord? {
        if (type != AskDataSource.events) return records.daySummary(day)
        val range = AskRange(day.toString(), day.toString())
        val main = mutableListOf<AskSource>()
        store.scan("""SELECT id,startAt,title FROM memory_events WHERE deleted=0 AND trim(title)<>''
            AND ${overlap("memory_events","startAt","endAt")}
            ORDER BY starred DESC,(endAt-startAt) DESC,startAt DESC,id DESC LIMIT 4""",
            arrayOf(range.start(store.zone),range.end(store.zone))) { c ->
            main += AskSource("event",c.getLong(0),c.getLong(1),"事件",c.text(2).take(38))
            true
        }
        return main.firstOrNull()?.let { AskRecord(it.copy(quote = main.joinToString("；") { event -> event.quote }.take(160))) }
    }
    override suspend fun status() = availability()
    override suspend fun query(range: AskRange, keywords: List<String>, limit: Int, filters: Obj): AskPage {
        if (type == AskDataSource.lines && filters.keys() == setOf("relaxed") && filters.getBoolean("relaxed")) {
            return store.relaxedLines(range,keywords,limit)
        }
        val args = range.fields()
        for (key in filters.keys()) args.put(key, filters.get(key))
        if (type == AskDataSource.semantic) {
            if (!args.has("query")) args.put("query", keywords.joinToString(" "))
            if (args.optString("query").isBlank()) return records.query(range, emptyList(), limit)
        } else args.put("keywords", Arr(keywords))
        val found = mutableListOf<AskSource>()
        val raw = search(type.tool, args, found)
        val list = raw.getJSONArray("results")
        val rows = List(minOf(list.length(), limit)) { i ->
            val row = list.getJSONObject(i)
            AskRecord(found[row.getInt("ref")-1], row)
        }
        raw.remove("results")
        return AskPage(rows, raw.optBoolean("truncated") || list.length() > limit, raw)
    }
}

/** 短时间窗内字面词组全空时，用窗口内的字频排序；不对全库做单字扫描。 */
private suspend fun SourceDatabase.relaxedLines(range: AskRange, words: List<String>, limit: Int): AskPage {
    require(range.from != null && range.to != null && range.end(zone) - range.start(zone) in 1..3_600_000L)
    val chars = words.joinToString("").filter { it in '㐀'..'鿿' }.toSet().take(40)
    if (chars.isEmpty()) return AskPage(emptyList())
    val counts = IntArray(chars.size)
    data class Candidate(val source: AskSource, val hits: List<Pair<Int, Int>>)
    val candidates = mutableListOf<Candidate>()
    scan("""SELECT l.id,l.startAt,COALESCE(l.speakerName,l.speakerTag,'某人'),l.text FROM transcript_lines l
        WHERE ${overlap("transcript_lines","l.startAt","l.endAt")} AND
        (l.eventId IS NULL OR EXISTS(SELECT 1 FROM memory_events e WHERE e.id=l.eventId AND e.deleted=0))
        ORDER BY l.startAt DESC,l.id DESC""", arrayOf(range.start(zone),range.end(zone))) { c ->
        val quote = c.text(3).take(900)
        // 区分偶然出现的单字和重复提及的主题，重复贡献封顶。
        val hits = chars.mapIndexedNotNull { i, ch ->
            val first = quote.indexOf(ch)
            if (first < 0) null else i to if (quote.indexOf(ch, first + 1) < 0) 1 else 2
        }
        for ((i, _) in hits) counts[i]++
        if (hits.isNotEmpty()) candidates += Candidate(AskSource("line",c.getLong(0),c.getLong(1),c.text(2),quote),hits)
        true
    }
    val top = candidates.sortedByDescending { c -> c.hits.sumOf { (i, frequency) -> frequency.toDouble() / counts[i] } }.take(limit)
    return AskPage(top.map { AskRecord(it.source) }, candidates.size > limit, Obj().put("ranked",true))
}

internal fun SourceDatabase.memorySources(search: LegacySearch, status: suspend (AskDataSource) -> AskPlanningStatus): List<AskSourceProvider> {
    val sources = mutableListOf<AskSourceProvider>()
    val line = """SELECT l.id,l.startAt,l.text FROM transcript_lines l WHERE ${overlap("transcript_lines","l.startAt","l.endAt")}
        AND (l.eventId IS NULL OR EXISTS(SELECT 1 FROM memory_events e WHERE e.id=l.eventId AND e.deleted=0)) ORDER BY l.startAt DESC"""
    val event = """SELECT e.id,e.startAt,e.title FROM memory_events e WHERE ${overlap("memory_events","e.startAt","e.endAt")} AND e.deleted=0"""
    val items = """SELECT i.id,e.startAt,i.content FROM memory_events e CROSS JOIN memory_items i ON i.eventId=e.id
        WHERE ${overlap("memory_events","e.startAt","e.endAt")} AND e.deleted=0 AND i.deleted=0 AND i.mergedInto IS NULL
        UNION ALL SELECT i.id,i.createdAt,i.content FROM memory_items i INDEXED BY index_memory_items_createdAt WHERE i.eventId IS NULL AND i.createdAt>=?1 AND i.createdAt<?2
        AND i.deleted=0 AND i.mergedInto IS NULL"""
    fun register(type: AskDataSource, name: String, description: String, table: String, field: String, extra: Set<String>,
        sql: String, kind: String) {
        val records = rows(type.name, name, description, table, field, sql, CollectionMode.Continuous, extra, kinds = setOf(kind)) { c, _ ->
            Observation(AskSource(if (kind == "semantic") c.text(3) else kind, c.getLong(0), c.getLong(1), name, c.text(2).take(900)))
        }
        sources += MemorySource(records, type, this, search) {
            val s = status(type)
            SourceStatus(MissingReason.entries.find { it.name == s.reason } ?: if (!s.enabled) MissingReason.disabled
                else if (s.coverageUntil == null) MissingReason.no_coverage else null, s.coverageUntil)
        }
    }
    register(AskDataSource.events,"事件","提供事件概况","memory_events","startAt",setOf("events_fts"),event,"event")
    register(AskDataSource.lines,"原话","提供原话","transcript_lines","startAt",setOf("lines_fts"),line,"line")
    register(AskDataSource.items,"提取项","提供提取的事项","memory_items","createdAt",setOf("items_fts"),items,"item")
    val semantic = """SELECT d.*, 'event' FROM ($event) d WHERE EXISTS (SELECT 1 FROM embeddings v WHERE v.kind='event' AND v.refId=d.id)
        UNION ALL SELECT d.*, 'item' FROM ($items) d WHERE EXISTS (SELECT 1 FROM embeddings v WHERE v.kind='item' AND v.refId=d.id)"""
    register(AskDataSource.semantic,"语义检索","用于相近概念","memory_events","startAt",setOf("embeddings"),semantic,"semantic")
    return sources
}
