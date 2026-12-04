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
    override suspend fun stats(range: AskRange, filters: Obj): AskPage {
        if (filters.length() > 0) {
            val page = lookup(range, emptyList(), 1, filters, stats = true)
            val first = page.records.firstOrNull() ?: return page
            val count = page.metadata.getLong("matchedCount")
            val fields = Obj().put("count", count)
            val daily = page.metadata.remove("byDay") as? Obj
            if (daily != null) {
                // 长历史按月或年汇总，避免分布字段撑满整页后连同摘要一起被裁掉。
                val monthly = if (daily.length() > 180) regroupDates(daily, 7) else null
                when {
                    monthly == null -> fields.put("byDay", daily)
                    monthly.length() <= 180 -> fields.put("byMonth", monthly)
                    else -> fields.put("byYear", regroupDates(monthly, 4))
                }
            }
            val sample = first.source.copy(quote = "${info.name}共 ${count} 条。")
            return AskPage(listOf(AskRecord(sample, fields)), metadata = page.metadata, listing = page.listing)
        }
        val page = records.stats(range)
        if (type != AskDataSource.events) return page
        if (page.records.isEmpty()) return page.copy(metadata = page.metadata.put("starredCount",0))
        return page.copy(records = page.records.map { row ->
            val total = row.fields.getLong("count")
            val starred = row.fields.getLong("starredCount")
            row.copy(source = row.source.copy(quote = "共 $total 件事件，其中 $starred 件已标为重点。"))
        })
    }
    private fun regroupDates(counts: Obj, length: Int): Obj {
        val result = Obj()
        for (key in counts.keys()) {
            val period = if (key == "unknown") key else key.take(length)
            result.put(period, result.optLong(period) + counts.getLong(key))
        }
        return result
    }

    override suspend fun status() = availability()
    override suspend fun query(range: AskRange, keywords: List<String>, limit: Int, filters: Obj): AskPage =
        lookup(range, keywords, limit, filters, stats = false)

    private suspend fun lookup(range: AskRange, keywords: List<String>, limit: Int, filters: Obj, stats: Boolean): AskPage {
        if (type == AskDataSource.lines && filters.keys() == setOf("relaxed") && filters.getBoolean("relaxed")) {
            return store.relaxedLines(range,keywords,limit)
        }
        val args = range.fields()
        for (key in filters.keys()) args.put(key, filters.get(key))
        if (type == AskDataSource.semantic) {
            if (!args.has("query")) args.put("query", keywords.joinToString(" "))
            if (args.optString("query").isBlank()) return records.query(range, emptyList(), limit)
        } else args.put("keywords", Arr(keywords))
        if (stats) args.put("mode", "stats")
        val found = mutableListOf<AskSource>()
        val raw = search(type.tool, args, found)
        val list = raw.getJSONArray("results")
        val rows = List(minOf(list.length(), limit)) { i ->
            val row = list.getJSONObject(i)
            AskRecord(found[row.getInt("ref")-1], row)
        }
        if (rows.isEmpty() && filters.has("speaker") && !raw.has("reason") && !raw.has("unavailable")) {
            val names = mutableListOf<String>()
            store.scan("SELECT DISTINCT name FROM voiceprint_people ORDER BY name", emptyArray()) {
                names += it.text(0)
                true
            }
            raw.put("reason",MissingReason.not_found.name).put("registeredSpeakers",Arr(names))
                .put("notice","此条件下没有该说话人的记录。通话对象可在 imports 按 contact 查找。")
        }
        val titles = raw.remove("list") as? Arr
        val listing = titles?.let {
            List(it.length()) { index ->
                val fields = it.getJSONObject(index)
                AskListEntry(fields, key = if (type == AskDataSource.events) "event" to fields.getLong("id") else null)
            }
        } ?: if (stats && type == AskDataSource.semantic)
            List(list.length()) { i -> list.getJSONObject(i).let {
                AskListEntry(Obj().put("title",it.optString("summary",it.getString("title"))).put("time",it.getString("time")))
            } }.sortedByDescending { it.fields.getString("time") } else null
        raw.remove("results")
        if (!raw.has("matchedCount") && !raw.optBoolean("truncated") && !filters.has("cursor"))
            raw.put("matchedCount",list.length())
        return AskPage(rows, raw.optBoolean("truncated") || list.length() > limit, raw, listing)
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
    return AskPage(top.map { AskRecord(it.source) }, candidates.size > limit, Obj().put("ranked",true).put("matchedCount", candidates.size))
}

internal fun SourceDatabase.memorySources(search: LegacySearch, status: suspend (AskDataSource) -> AskPlanningStatus): List<AskSourceProvider> {
    val sources = mutableListOf<AskSourceProvider>()
    val line = """SELECT l.id,l.startAt,l.text FROM transcript_lines l WHERE ${overlap("transcript_lines","l.startAt","l.endAt")}
        AND (l.eventId IS NULL OR EXISTS(SELECT 1 FROM memory_events e WHERE e.id=l.eventId AND e.deleted=0)) ORDER BY l.startAt DESC"""
    val eventWindow = """FROM memory_events e WHERE ${overlap("memory_events","e.startAt","e.endAt")} AND e.deleted=0"""
    val event = "SELECT e.id,e.startAt,e.title,e.starred $eventWindow"
    val items = """SELECT i.id,e.startAt,i.content FROM memory_events e CROSS JOIN memory_items i ON i.eventId=e.id
        WHERE ${overlap("memory_events","e.startAt","e.endAt")} AND e.deleted=0 AND i.deleted=0 AND i.mergedInto IS NULL
        UNION ALL SELECT i.id,i.createdAt,i.content FROM memory_items i INDEXED BY index_memory_items_createdAt WHERE i.eventId IS NULL AND i.createdAt>=?1 AND i.createdAt<?2
        AND i.deleted=0 AND i.mergedInto IS NULL"""
    fun register(type: AskDataSource, name: String, description: String, table: String, field: String, extra: Set<String>,
        sql: String, kind: String) {
        val filters = when (type) {
            AskDataSource.events -> listOf(AskFilter.Starred,AskFilter.Place,AskFilter.Speaker,
                AskFilter("time_basis",AskFilterType.Text,"日期按事件发生时间 event 或标重点的时间 marked 查询","日期口径",listOf("event","marked")))
            AskDataSource.lines -> listOf(AskFilter.Place,AskFilter.Speaker)
            AskDataSource.items -> listOf(
                AskFilter("status",AskFilterType.Text,"提取项的处理状态","状态",app.resound.digest.ItemStatus.entries.map { it.name }),
                AskFilter("category",AskFilterType.Text,"提取项类别","类别",app.resound.digest.core.DigestPrompt.CATEGORIES.toList()))
            AskDataSource.semantic -> listOf(AskFilter("query",AskFilterType.Text,"完整检索意图","检索意图",maxLength = 1000))
            else -> emptyList()
        }
        val records = rows(type.name, name, description, table, field, sql, CollectionMode.Continuous, extra, kinds = setOf(kind), filters = filters,
            orderByTime = if (type == AskDataSource.semantic) "2 DESC,1 DESC" else null) { c, _ ->
            Observation(AskSource(if (kind == "semantic") c.text(3) else kind, c.getLong(0), c.getLong(1), name, c.text(2).take(900)),
                counts = if (type == AskDataSource.events) mapOf("starredCount" to c.getLong(3)) else emptyMap())
        }
        sources += MemorySource(records, type, this, search) {
            val s = status(type)
            SourceStatus(MissingReason.entries.find { it.name == s.reason } ?: if (!s.enabled) MissingReason.disabled
                else if (s.coverageUntil == null) MissingReason.no_coverage else null, s.coverageUntil)
        }
    }
    register(AskDataSource.events,"事件","按时间整理的每段经历，含标题、摘要、要点、参与者和原话摘录；统计给条数、重点条数，带筛选时附标题和时间清单","memory_events","startAt",setOf("events_fts"),event,"event")
    register(AskDataSource.lines,"原话","录音转写的逐句原文，按关键词检索，用于核对说法和细节","transcript_lines","startAt",setOf("lines_fts"),line,"line")
    register(AskDataSource.items,"提取项","从原话整理出的待办、约定、备忘、灵感、关键信息、决定和知识，含状态和期限","memory_items","createdAt",setOf("items_fts"),items,"item")
    val semantic = """SELECT d.id,d.startAt,d.title, 'event' FROM ($event) d WHERE EXISTS (SELECT 1 FROM embeddings v WHERE v.kind='event' AND v.refId=d.id)
        UNION ALL SELECT d.*, 'item' FROM ($items) d WHERE EXISTS (SELECT 1 FROM embeddings v WHERE v.kind='item' AND v.refId=d.id)"""
    register(AskDataSource.semantic,"语义检索","按意思找相近的事件，关键词对不上时用；意思相近不代表是同一件事","memory_events","startAt",setOf("embeddings"),semantic,"semantic")
    return sources
}
