package app.resound.ask.core

import app.resound.ask.AskContext
import app.resound.ask.AskSource
import app.resound.net.Arr
import app.resound.net.Obj
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/** 每条查询使用独立的临时出处表。所有读取完成后按请求顺序提交可见资料和编号。 */
internal class AskQueryBatch(
    val reader: AskPrefetchCore, val profile: AskModelProfile, val question: String,
    val dropped: (String,String) -> Unit,
    val observed: (String, List<Pair<AskQuery,String>>) -> Unit,
) {
    val catalog = requireNotNull(reader.catalog)
    val calendar = AskQuestionTime.parse(question,reader.today())
    private val ids = catalog.providers.map { it.info.id }.toSet()
    private var overviewSent = false
    private val counts = mutableMapOf<String,Int>()
    val signals = Arr()
    var hasMissing = false
        private set

    fun parse(raw: Obj): AskQuery? {
        val id = raw.optString("source",raw.optString("type"))
        return AskQuery.parse(raw,ids,reader.zone,catalog.providers.find { it.info.id == id }?.info,dropped)
    }

    suspend fun program(previous: String? = null): List<AskQuery> {
        val prior = previous?.let { AskQuestionTime.parse(it,reader.today()) }
        val ranges = calendar.windows.ifEmpty { prior?.windows.orEmpty() }.map { it.filters() }.ifEmpty { listOf(Obj()) }
        val candidates = catalog.providers.map { provider ->
            var subject = listOfNotNull(calendar.withoutTime, prior?.withoutTime).joinToString(" ")
            val filters = Obj()
            for (filter in provider.info.filters) {
                val (value, remaining) = filter.extract(subject) ?: continue
                filters.put(filter.name,value)
                subject = remaining
            }
            val words = AskKeywords.from(listOf(subject)).filterNot { filters.length() > 0 && it in AskPrefetchCore.listingWords }
            Triple(provider.info.id,filters.withMarkingTime(question, calendar.windows.isNotEmpty()),words)
        }
        val specific = candidates.filter { it.second.length() > 0 }
        val screen = candidates.firstOrNull { it.first == "screen" }
        val screenRange = ranges.first().takeIf { it.has("from") } ?: AskRange(reader.today().toString(),reader.today().toString()).fields()
        val asksScreen = specific.isEmpty() && screen != null && (AskDataSource.screenHints.any { question.contains(it,true) } ||
            reader.matchesScreenApp(question,AskTime.timestamp(screenRange.getString("from"),false,reader.zone),
                AskTime.timestamp(screenRange.getString("to"),true,reader.zone)))
        val selected = specific.ifEmpty {
            listOfNotNull(screen.takeIf { asksScreen }) + candidates.filter { it.first in setOf("events","lines","items","semantic") }
        }
        return ranges.flatMap { range -> selected.mapNotNull { (id,filters,words) ->
            val bounds = if (id == "screen" && range.length() == 0) screenRange else range
            val raw = Obj(bounds.toString()).put("source",id).put("filters",filters)
            if (id == "screen") raw.put("mode","stats") else raw.put("keywords",Arr(words))
            parse(raw)
        } }
    }

    private data class Page(val data: Obj, val refs: List<AskSource>)

    private suspend fun read(query: AskQuery): Page {
        val args = query.arguments().put("limit",minOf(query.limit,profile.maxItemsPerSource))
        suspend fun fetch(input: Obj): Page {
            val refs = mutableListOf<AskSource>()
            return Page(Obj(reader.search(AskSourceCatalog.TOOL,input.toString(),refs)),refs)
        }
        var page = fetch(args)
        fun missed() = page.data.optString("reason") == MissingReason.not_found.name
        if (query.mode == "details" && query.source in setOf("lines","events") && missed()) {
            val words = (query.keywords + query.synonyms).distinct()
            val shorter = AskKeywords.shorter(words)
            if (shorter.isNotEmpty()) page = fetch(Obj(args.toString()).put("keywords",Arr(shorter)))
            if (missed() && words.isNotEmpty() && query.range.from != null && query.range.to != null) {
                val lo = query.range.start(reader.zone)
                val hi = query.range.end(reader.zone)
                if (query.source == "lines" && hi-lo <= 11*60_000 && listOf("左右","前后").any(question::contains)) {
                    page = fetch(Obj(args.toString()).put("from",AskTime.format(lo-600_000,reader.zone))
                        .put("to",AskTime.format(hi+540_000,reader.zone)))
                    if (page.refs.isNotEmpty()) page.data.put("notice","约略时间内未命中，以下含相邻十分钟的记录。")
                }
                if (missed() && hi-lo <= 3_600_000) {
                    if (query.source == "lines" && query.filters.length() == 0)
                        page = fetch(Obj(args.toString()).put("relaxed",true))
                    if (missed()) page = fetch(Obj(args.toString()).put("keywords",Arr()))
                }
            }
        }
        if (page.data.has("nextCursor") && page.data.has("matchedCount")) {
            val summary = Obj().put("matchedCount",page.data.getLong("matchedCount"))
            AskDataSource.events.appendStarredTitles(summary,page.data,profile.evidenceChars/2) { cursor ->
                fetch(Obj(args.toString()).put("cursor",cursor)).data
            }
            page.data.put("starredEvents",summary.getJSONArray("starredEvents"))
                .put("listTruncated",summary.getBoolean("listTruncated"))
        }
        return page
    }

    suspend fun collect(stage: String, queries: List<AskQuery>, context: AskContext?): AskContext {
        var base = context?.withinBudget(profile.evidenceChars) ?: AskContext("",emptyList())
        if (!overviewSent && queries.none { it.filters.length() > 0 }) {
            val sources = base.currentSources.toMutableList()
            val overview = catalog.overview(calendar,(profile.evidenceChars-base.text.length)/3,sources)
            if (overview.isNotEmpty()) {
                val candidate = base.withCurrent(listOf(overview,base.currentText).filter(String::isNotEmpty).joinToString("\n\n"),sources)
                if (candidate.text.length <= profile.evidenceChars) base = candidate
            }
        }
        overviewSent = true
        val selected = queries.take(profile.maxQueriesPerRound).map { query ->
            if (query.source != "events") query else query.copy(filters = query.filters.withMarkingTime(
                question, query.range.from != null || query.range.to != null))
        }
        queries.drop(selected.size).forEach { dropped(it.source,"maxQueriesPerRound") }
        val pages = coroutineScope { selected.map { async { read(it) } }.awaitAll() }
        val states = mutableListOf<Pair<AskQuery,String>>()
        for ((query,page) in selected.zip(pages)) {
            val rows = page.data.rows("results")
            var state = when {
                page.data.optBoolean("truncated") -> "truncated"
                page.data.has("reason") -> page.data.getString("reason")
                rows.isEmpty() -> "not_found"
                else -> "found"
            }
            val refs = base.currentSources.toMutableList()
            val original = base
            val remaining = profile.maxItemsPerSource - counts.getOrElse(query.source) { 0 }
            val output = Arr()
            val block = page.data.put("results",output).put("source",query.source).put("status",state)
            fun candidate() = original.withCurrent(listOf(original.currentText,block.toString()).filter(String::isNotEmpty).joinToString("\n"),refs.toList())
            // 宽列表先舍弃标题摘要，保留状态和可核验的明细。
            if (candidate().text.length > profile.evidenceChars && block.has("starredEvents")) {
                block.remove("starredEvents")
                block.put("listTruncated",true)
                state = "truncated"
            }
            for (row in rows) {
                val source = page.refs.getOrNull(row.optInt("ref")-1) ?: continue
                val old = refs.indexOf(source)
                if (old < 0 && refs.size - original.currentSources.size >= remaining) {
                    state = "truncated"
                    break
                }
                if (old < 0) refs += source
                output.put(row.put("ref",if (old < 0) refs.size else old+1))
                if (candidate().text.length > profile.evidenceChars) {
                    if (old < 0) refs.removeAt(refs.lastIndex)
                    output.remove(output.length()-1)
                    state = "truncated"
                    break
                }
            }
            block.put("status",state)
            val next = candidate()
            if (next.text.length <= profile.evidenceChars) {
                counts[query.source] = profile.maxItemsPerSource - remaining + refs.size - original.currentSources.size
                base = next
            } else state = "truncated"
            hasMissing = hasMissing || page.data.has("reason")
            signals.put(Obj().put("source",query.source).put("status",state))
            states += query to state
        }
        observed(stage,states)
        return base
    }
}
