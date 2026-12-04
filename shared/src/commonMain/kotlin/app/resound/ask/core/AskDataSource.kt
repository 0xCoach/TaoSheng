package app.resound.ask.core

import app.resound.ask.AskSource
import app.resound.net.Arr
import app.resound.net.Obj
import app.resound.screentime.GapCode
import kotlinx.datetime.TimeZone

internal typealias AskSearch = suspend (String, String, MutableList<AskSource>) -> String

/** 工具名也是安卓查询入口的路由键；地点保留为 events、lines 的参数。 */
data class AskDataSource(val name: String, val tool: String) {
    internal suspend fun execute(search: AskSearch, args: Obj, sources: MutableList<AskSource>) =
        Obj(search(tool, (if (tool == AskSourceCatalog.TOOL) Obj(args.toString()).put("source", name) else args).toString(), sources))

    internal suspend fun appendEvidence(
        search: AskSearch, query: EvidenceQuery, sources: MutableList<AskSource>, batch: EvidenceBatch, compact: Boolean,
    ) {
        if (this == screen) {
            val ranges = query.screenRanges
            if (!query.planned && screenHints.none { query.question.contains(it, ignoreCase = true) } &&
                ranges.none {
                    query.matchesApp(query.question, AskTime.timestamp(it.getString("from"), false, query.zone),
                        AskTime.timestamp(it.getString("to"), true, query.zone))
                }) return
            val ceiling = query.screenLimit?.let { sources.size + it } ?: Int.MAX_VALUE
            val failures = ranges.map { range -> screenEvidence(search, query, range, sources, batch, ceiling) }
            if (failures.all { it != null }) batch.missing += MissingEvidence(name, failures.filterNotNull().minBy { it.ordinal })
            return
        }

        suspend fun lookup(words: List<String>) = query.filters.map { filter ->
            val found = mutableListOf<AskSource>()
            SearchSlice(execute(search, arguments(filter, query, words), found), found, query.question)
        }
        fun List<SearchSlice>.empty() = all { it.rows.isEmpty() && !it.result.optBoolean("truncated") }
        var slices = lookup(query.words)
        if ((this == events || this == lines) && slices.empty()) {
            val shorter = AskKeywords.shorter(query.words)
            if (shorter.isNotEmpty()) slices = lookup(shorter)
        }
        if (this == lines && slices.empty() && query.words.isNotEmpty() &&
            listOf("左右","前后").any(query.question::contains)) {
            val adjacent = query.filters.filter { it.has("from") && it.has("to") }.mapNotNull { f ->
                val lo = AskTime.timestamp(f.getString("from"), false, query.zone)
                val hi = AskTime.timestamp(f.getString("to"), true, query.zone)
                if (hi - lo > 11 * 60_000) null else Obj().put("from", AskTime.format(lo - 10 * 60_000, query.zone))
                    .put("to", AskTime.format(hi + 9 * 60_000, query.zone))
            }
            if (adjacent.isNotEmpty()) {
                slices = adjacent.map { range ->
                    val found = mutableListOf<AskSource>()
                    SearchSlice(execute(search, arguments(range, query, query.words), found), found, query.question)
                }
                if (!slices.empty()) batch.add(Obj().put("notice", "约略时间内未命中，以下含相邻十分钟的记录。"))
            }
        }
        // 分钟/小时能定位、用词与原话不同时，保留原时间范围再取原始记录。
        if (name in setOf("lines", "events") && slices.empty() && query.words.isNotEmpty() &&
            query.filters.all { it.has("from") && it.has("to") &&
                AskTime.timestamp(it.getString("to"), true, query.zone) - AskTime.timestamp(it.getString("from"), false, query.zone) <= 3_600_000 }) {
            if (this == lines && query.useCatalog && query.sourceFilters.length() == 0) {
                slices = query.filters.map { f ->
                    val found = mutableListOf<AskSource>()
                    val args = arguments(f, query, query.words).put("source", name).put("relaxed", true)
                    SearchSlice(Obj(search(AskSourceCatalog.TOOL,args.toString(),found)),found,query.question)
                }
            }
            if (slices.empty()) slices = lookup(emptyList())
        }
        for ((i,slice) in slices.withIndex()) {
            if (slice.result.has("matchedCount")) {
                val range = query.filters[i]
                val overview = Obj(range.toString()).put("source",name).put("matchedCount",slice.result.getLong("matchedCount"))
                if (overview.getLong("matchedCount") > minOf(query.limit,slice.rows.size)) {
                    appendStarredTitles(overview,slice.result,batch.remaining / 2) { cursor ->
                        execute(search,arguments(range,query,emptyList()).put("cursor",cursor),mutableListOf())
                    }
                }
                batch.add(overview)
            }
        }
        if (slices.empty()) {
            batch.missing += MissingEvidence(name, slices.firstNotNullOfOrNull { slice -> MissingReason.entries.find { it.name == slice.result.optString("reason") } } ?: MissingReason.not_found)
            return
        }

        val merged = Arr()
        val full = Obj().put("results", merged).put("truncated", true)
        var fullLength = full.toString().length
        var truncated = slices.any { it.result.optBoolean("truncated") }
        var added = 0
        val longest = slices.maxOf { it.rows.size }
        // 交错取各时间段的命中，避免首个区间用完该类资料的名额。
        for (index in 0 until longest) for (slice in slices) {
            val row = slice.rows.getOrNull(index) ?: continue
            val source = slice.sources.getOrNull(row.optInt("ref") - 1) ?: continue
            val previous = if (compact) sources.indexOfFirst { it.kind == source.kind && it.id == source.id && it.quote == source.quote }
                else sources.indexOf(source)
            if (compact && ((source.quote.isBlank() && (this != events || source.title.isBlank())) || previous >= 0)) continue
            val ref = if (previous >= 0) previous + 1 else sources.size + 1
            if (added == query.limit) {
                truncated = true
                continue
            }
            val fits = if (compact) {
                val excerpt = evidenceRow(source, ref, row.optString("time"))
                for (field in listOf("summary", "status", "dueText", "starred","starred_at")) {
                    if (!row.isNull(field)) excerpt.put(field, row.optString(field).take(160))
                }
                batch.add(excerpt)
            } else {
                row.put("type", source.kind).put("ref", ref)
                val length = fullLength + row.toString().length + if (merged.length() == 0) 0 else 1
                batch.fits(length).also { fits ->
                    if (fits) {
                        merged.put(row)
                        fullLength = length
                    }
                }
            }
            if (fits) {
                if (previous < 0) sources += source
                added++
            } else truncated = true
        }
        if (compact && truncated && query.sourceFilters.length() > 0)
            batch.add(Obj().put("source",name).put("truncated",true))
        if (!compact && merged.length() > 0) batch.add(full.put("truncated", truncated))
    }

    // 保留原有详细引用名额；其余重点的标题和两个时刻也可在同一份资料中核对。
    internal suspend fun appendStarredTitles(overview: Obj, first: Obj, budget: Int, next: suspend (String) -> Obj) {
        val entries = Arr()
        overview.put("starredEvents",entries).put("listTruncated",true)
        var length = overview.toString().length.toLong()
        val complete = collectTitlePages(first, "results", { row ->
            val item = Obj().put("id",row.getLong("id")).put("title",row.getString("title"))
                .put("at",row.getLong("at")).put("starred_at",row.get("starred_at"))
            length += item.toString().length + if (entries.length() == 0) 0 else 1
            (length <= budget).also { fits -> if (fits) entries.put(item) }
        }, next)
        overview.put("listTruncated", !complete || entries.length().toLong() < overview.getLong("matchedCount"))
    }

    private fun arguments(filters: Obj, query: EvidenceQuery, words: List<String>) = Obj(filters.toString()).apply {
        if (this@AskDataSource == semantic) put("query", query.question.take(1000))
        else put("keywords", Arr(words))
        for (key in query.sourceFilters.keys()) put(key,query.sourceFilters.get(key))
    }

    internal fun screenStatus(result: Obj): SourceStatus {
        val coverage = result.opt("coverageUntil") as? String
        val reason = MissingReason.entries.find { it.name == result.optString("reason") } ?: when {
            result.optString("notice") == AskScreenToolsCore.PRIVACY_NOTICE -> MissingReason.privacy_off
            result.has("notice") -> MissingReason.disabled
            result.rows("gaps").any { it.optString("code") == GapCode.USAGE_ACCESS_MISSING } ->
                MissingReason.no_permission
            else -> null
        }
        return SourceStatus(reason, coverage)
    }

    private class SearchSlice(val result: Obj, val sources: List<AskSource>, question: String) {
        private val terms = app.resound.search.SearchTokens.split(question).distinct()
        val rows = if (result.optBoolean("ranked")) result.rows("results") else result.rows("results").sortedByDescending { row ->
            val source = sources.getOrNull(row.optInt("ref") - 1)
            if (source == null) 0 else terms.count { source.quote.contains(it, true) || source.title.contains(it, true) }
        }
    }

    companion object {
        val events = AskDataSource("events", "search_events")
        val lines = AskDataSource("lines", "search_lines")
        val items = AskDataSource("items", "list_items")
        val semantic = AskDataSource("semantic", "semantic_search")
        val screen = AskDataSource("screen", "apps_during")
        val entries = listOf(events, lines, items, semantic, screen)
        internal val initial = listOf(screen) + entries.filter { it != screen }
        internal val supplement = listOf(screen, lines, events)
        internal val screenHints = listOf("屏幕", "手机", "App", "应用", "用了多久", "玩了多久", "刷", "播放", "听了什么")
        internal val timeHints = listOf("几点", "什么时候", "先后", "哪个时段", "什么时间")
    }
}

internal data class EvidenceQuery(
    val question: String, val filters: List<Obj>, val words: List<String>, val screenRanges: List<Obj>,
    val limit: Int, val zone: TimeZone, val matchesApp: suspend (String, Long, Long) -> Boolean, val planned: Boolean = false,
    val useCatalog: Boolean = false,
    val sourceFilters: Obj = Obj(),
    val screenLimit: Int? = if (planned) limit else null,
)

enum class MissingReason { disabled, privacy_off, no_permission, no_coverage, not_found }

internal data class MissingEvidence(val source: String, val reason: MissingReason, val notice: String? = null) {
    fun row() = Obj().put("source", source).put("reason", reason.name).apply {
        notice?.let { put("notice", it) }
    }
}

internal const val FOOTPRINTS_DISABLED_NOTICE = "没有开启足迹；以下是按原条件检索的结果，不能据此判断内容发生在该地点。"

data class SourceStatus(val reason: MissingReason? = null, val coverageUntil: String? = null) {
    val enabled get() = reason == null
}

/** 为原因说明留出空间，截断时只发送已分配出处的资料行。 */
internal class EvidenceBatch(private val limit: Int) {
    val rows = Arr()
    val missing = mutableListOf<MissingEvidence>()
    var length = 2
        private set
    private var screenLength = 0
    private val reasonReserve = minOf(REASON_RESERVE, limit.coerceAtLeast(0) / 8)
    val remaining get() = limit - reasonReserve - length
    fun fits(chars: Int) = chars <= remaining - if (rows.length() == 0) 0 else 1

    fun add(row: Obj, reserve: Int = reasonReserve): Boolean {
        val size = size(row)
        if (length + size > limit - reserve) return false
        rows.put(row)
        length += size
        return true
    }

    fun addScreen(row: Obj): Boolean {
        val size = size(row)
        if (screenLength + size > SCREEN_BUDGET || !add(row)) return false
        screenLength += size
        return true
    }

    private fun size(row: Obj) = row.toString().length + if (rows.length() == 0) 0 else 1

    private companion object {
        const val REASON_RESERVE = 768
        const val SCREEN_BUDGET = 6000
    }
}

internal fun Obj.rows(key: String): List<Obj> {
    val array = optJSONArray(key) ?: return emptyList()
    return List(array.length(), array::getJSONObject)
}

internal fun evidenceRow(source: AskSource, ref: Int, time: String) = Obj().put("ref", ref)
    .put("type", source.kind).put("time", time).put("title", source.title.take(120)).put("quote", source.quote.take(450))
