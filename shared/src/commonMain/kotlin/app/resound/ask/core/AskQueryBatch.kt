package app.resound.ask.core

import app.resound.ask.AskContext
import app.resound.ask.AskSource
import app.resound.net.Arr
import app.resound.net.Obj
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** 每条查询按请求顺序提交资料和 ref。
 * source 是来源；status 表示找到、截断、未找到、不可用或重复。
 * queryId 标记实际执行的查询；repeated 的 repeatedOf 指向该编号，notice 提示下一步。
 * total 是已知的匹配总数，shown 是实际展示的明细行数（统计摘要算一行，附注不计）。
 * list 是本次匹配清单。只有 ref 的条目指向 results 中同编号的明细。
 * listRef 引用本页清单，与明细共用编号。listComplete 表示清单是否齐全，与明细是否截断无关。
 * nextCursor 供继续读取明细，results 存放带 ref 的明细/统计及无 ref 的来源附注。
 */
internal fun queryResult(source: String, status: String, results: Arr = Arr(), shown: Int = 0, total: Long? = null) =
    Obj().put("source",source).put("status",status).put("total",total).put("shown",shown).put("results",results)

internal const val REPEATED_QUERY = "repeated"

/** 同批并行读取，按输入顺序分配出处编号。 */
internal class AskQueryBatch(
    val reader: AskPrefetchCore, val profile: AskModelProfile, val question: String,
    val dropped: (String,String) -> Unit,
    val observed: (String, List<Pair<AskQuery,Obj>>) -> Unit,
) {
    val catalog = requireNotNull(reader.catalog)
    val calendar = AskQuestionTime.parse(question,reader.today())
    private val ids = catalog.providers.map { it.info.id }.toSet()
    private val materialBudget get() = profile.evidenceChars
    private var overviewSent = false
    private val counts = mutableMapOf<String,Int>()
    private data class QueryKey(
        val source: String, val start: Long, val end: Long, val terms: Set<String>, val searchWords: Set<String>,
        val filters: Map<String, Any?>, val mode: String, val nightDates: Boolean,
    )
    private data class Execution(val id: Int, val limit: Int, val truncated: Boolean)
    private val executed = mutableMapOf<QueryKey,Execution>()
    private var nextId = 1
    var supplementRounds = 0
        private set
    val signals = Arr()
    var hasMissing = false
        private set

    private fun AskQuery.key() = QueryKey(source,range.start(reader.zone),range.end(reader.zone),
        (keywords + synonyms).toSet(),searchWords.toSet(),filters.keys().associateWith(filters::opt),mode,
        source == "sleep" && listOfNotNull(range.from,range.to).all { it.length == 10 })

    private fun AskQuery.effectiveLimit() = minOf(limit,profile.maxItemsPerSource)

    fun parse(input: Obj): AskQuery? {
        val raw = catalog.queryInput(input) ?: return null
        val id = raw.optString("source",raw.optString("type"))
        val query = AskQuery.parse(raw,ids,reader.zone,catalog.providers.find { it.info.id == id }?.info,dropped) ?: return null
        val window = calendar.windows.find { it.matches(query.range) }
        return if (id == "sleep" && window != null) query.copy(range = window.sourceRange(id)) else query
    }

    suspend fun program(previous: String? = null): List<AskQuery> {
        val prior = previous?.let { AskQuestionTime.parse(it,reader.today()) }
        val windows = calendar.windows.ifEmpty { prior?.windows.orEmpty() }
        val ranges = windows.map { it.filters() }.ifEmpty { listOf(Obj()) }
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
        return ranges.flatMapIndexed { index,range -> selected.mapNotNull { (id,filters,words) ->
            val raw = (windows.getOrNull(index)?.sourceRange(id)?.fields() ?: Obj(range.toString())).put("source",id).put("filters",filters)
            if (id == "screen") raw.put("mode","stats") else raw.put("keywords",Arr(words))
            AskQuery.parse(raw,ids,reader.zone,catalog.provider(id).info,dropped)
        } }
    }

    private data class Page(val data: Obj, val refs: List<AskSource>)

    private suspend fun read(query: AskQuery): Page {
        val args = query.arguments().put("limit",query.effectiveLimit())
        suspend fun fetch(input: Obj): Page {
            val refs = mutableListOf<AskSource>()
            return Page(Obj(reader.search(AskSourceCatalog.TOOL,input.toString(),refs)),refs)
        }
        var page = fetch(args)
        fun missed() = page.data.optString("status") == MissingReason.not_found.name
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
                    if (page.refs.isNotEmpty()) page.data.getJSONArray("results").put(Obj().put("notice","约略时间内未命中，以下含相邻十分钟的记录。"))
                }
                if (missed() && hi-lo <= 3_600_000) {
                    if (query.source == "lines" && query.filters.length() == 0)
                        page = fetch(Obj(args.toString()).put("relaxed",true))
                    if (missed()) page = fetch(Obj(args.toString()).put("keywords",Arr()))
                }
            }
        }
        return page
    }

    private data class MaterialBlock(
        val data: Obj, val titles: Arr?, val complete: Boolean, val state: String, val signal: Obj, val key: QueryKey,
    )

    suspend fun collect(stage: String, queries: List<AskQuery>, context: AskContext?, onRead: () -> Unit = {}): AskContext {
        var base = context?.withinBudget(materialBudget) ?: AskContext("",emptyList())
        if (!overviewSent && queries.none { it.filters.length() > 0 }) {
            val sources = base.currentSources.toMutableList()
            val overview = catalog.overview(calendar,(materialBudget-base.text.length)/3,sources)
            if (overview.isNotEmpty()) {
                val candidate = base.withCurrent(listOf(overview,base.currentText).filter(String::isNotEmpty).joinToString("\n\n"),sources)
                if (candidate.text.length <= materialBudget) base = candidate
            }
        }
        overviewSent = true
        val selected = queries.take(profile.maxQueriesPerRound).map { query ->
            if (query.source != "events") query else query.copy(filters = query.filters.withMarkingTime(
                question, query.range.from != null || query.range.to != null))
        }
        queries.drop(selected.size).forEach { dropped(it.source,"maxQueriesPerRound") }
        val supplement = stage == "supplement"
        val keys = selected.map { it.key() }
        fun repetition(query: AskQuery, key: QueryKey): Execution? = executed[key]?.takeIf {
            supplement && (!it.truncated || query.effectiveLimit() <= it.limit)
        }
        val hasReads = selected.indices.any { repetition(selected[it],keys[it]) == null }
        if (hasReads) onRead()
        val pages = coroutineScope {
            val started = mutableSetOf<QueryKey>()
            val reads = selected.mapIndexed { index, query ->
                val key = keys[index]
                // 同条件的后续补查等前一条的最终展示状态，再决定是否扩大上限。
                if (repetition(query,key) == null && (!supplement || started.add(key))) async { read(query) } else null
            }
            reads.map { it?.await() }
        }
        // 批量分配摘录时只计算清单外壳，等所有明细安置后再放清单。
        val prepared = pages.filterNotNull()
        val details = prepared.flatMap { page -> page.data.rows("results").filter { it.has("ref") } }
        val overhead = prepared.sumOf { page ->
            val list = page.data.remove("list")
            if (list != null) page.data.put("list",Arr())
            val size = page.data.toString().length
            page.data.put("list",list)
            size - page.data.rows("results").filter { it.has("ref") }.sumOf { it.toString().length } + 30
        }
        fitQuotes(details, materialBudget - base.text.length - overhead)
        val prefix = base.currentText
        val blocks = mutableListOf<MaterialBlock>()
        val states = mutableListOf<Pair<AskQuery,Obj>>()
        for ((index,query) in selected.withIndex()) {
            val key = keys[index]
            val repeated = repetition(query,key)
            if (repeated != null) {
                val signal = queryResult(query.source,REPEATED_QUERY).put("repeatedOf",repeated.id)
                    .put("notice","与本题查询 ${repeated.id} 相同。请改换查询条件或直接作答。")
                signals.put(signal)
                states += query to signal
                continue
            }
            val page = pages[index] ?: read(query)
            val id = nextId++
            val rows = page.data.rows("results")
            var state = page.data.getString("status")
            hasMissing = hasMissing || MissingReason.entries.any { it.name == state }
            val refs = base.currentSources.toMutableList()
            val original = base
            val remaining = profile.maxItemsPerSource - counts.getOrElse(query.source) { 0 }
            val output = Arr()
            val block = page.data.put("results",output).put("shown",0).put("queryId",id)
            fun candidate() = original.withCurrent(listOf(original.currentText,block.toString()).filter(String::isNotEmpty).joinToString("\n"),refs.toList())
            val notes = rows.filterNot { it.has("ref") }
            notes.forEach(output::put)
            val detail = rows.filter { it.has("ref") }
            val titles = block.optJSONArray("list")
            val complete = block.optBoolean("listComplete")
            val listSource = titles?.let {
                page.refs.getOrNull(block.optInt("listRef") - 1)
                    ?: listCitation(query.json(),catalog.provider(query.source).info.name,page.refs.firstOrNull()?.at ?: 0L)
            }
            if (listSource != null) block.put("list",Arr()).put("listComplete",false)
                .put("listRef",refs.size + detail.size + 1)
            if (state == "found") block.put("status","truncated")
            val shellLength = candidate().text.length
            fitQuotes(detail, materialBudget - shellLength - 10)
            val refNumbers = mutableMapOf<AskSource, Int>()
            val pageRefs = mutableMapOf<Int, Int>()
            val listedDetails = if (titles == null) emptyMap() else detail.associateBy { it.getInt("ref") }
            refs.forEachIndexed { index, source -> refNumbers.getOrPut(source) { index + 1 } }
            val previousSizeAfterAdding = original.previousSizeAfterAdding()
            var previousSize = listSource?.let(previousSizeAfterAdding) ?: original.previousText.length
            var used = shellLength.toLong() - original.previousText.length - if (original.previousText.isEmpty()) 0 else 2
            for (row in detail) {
                val pageRef = row.optInt("ref")
                val source = page.refs.getOrNull(pageRef - 1) ?: continue
                val existing = refNumbers[source]
                if (existing == null && refs.size - original.currentSources.size >= remaining) break
                if (existing == null) previousSize = previousSizeAfterAdding(source)
                row.put("ref", existing ?: (refs.size + 1))
                used += row.toString().length + if (output.length() == 0) 0 else 1
                val suffix = if (previousSize == 0) 0 else previousSize + 2
                if (used + suffix > materialBudget) break
                output.put(row)
                pageRefs[pageRef] = row.getInt("ref")
                if (existing == null) {
                    refs += source
                    refNumbers[source] = refs.size
                }
            }
            val shown = output.length() - notes.size
            if (shown < detail.size) state = "truncated"
            if (shown < detail.size && titles != null && query.source == "events" &&
                query.filters.optBoolean("starred_only") && query.searchWords.isEmpty() && query.mode == "details") {
                // 本轮预算可能在原页中途用尽。续页必须从最后展示的明细之后开始。
                val cursor = if (shown == 0) null else catalog.execute(query.arguments().put("limit",shown),
                    mutableListOf()).opt("nextCursor")
                block.put("nextCursor",cursor)
            }
            if (titles == null || state != "found") block.put("status",state)
            block.put("shown",shown)
            val addedDetails = refs.size - original.currentSources.size
            if (listSource != null) {
                refs += listSource
                block.put("listRef",refs.size)
            }
            val next = candidate()
            val signal = Obj().put("source",query.source).put("status",state).put("queryId",id)
            if (next.text.length <= materialBudget) {
                counts[query.source] = profile.maxItemsPerSource - remaining + addedDetails
                base = next
                val resolved = titles?.let { list ->
                    val entries = List(list.length(),list::getJSONObject).mapNotNull { entry ->
                        if (!entry.has("ref")) entry
                        else {
                            val pageRef = entry.getInt("ref")
                            pageRefs[pageRef]?.let { Obj().put("ref",it) }
                                ?: listedDetails[pageRef]?.let { row ->
                                    Obj().apply {
                                        for (field in row.keys() - setOf("ref","quote")) put(field,row.get(field))
                                    }
                                }
                        }
                    }
                    Arr(entries)
                }
                blocks += MaterialBlock(block,resolved,complete && resolved?.length() == titles?.length(),state,signal,key)
            } else state = "truncated"
            val limit = query.effectiveLimit()
            val previous = executed[key]
            if (previous == null || limit > previous.limit || limit == previous.limit && previous.truncated)
                executed[key] = Execution(id,limit,state == "truncated")
            signal.put("status",state)
            signals.put(signal)
            states += query to signal
        }
        var remainingChars = materialBudget - base.text.length
        val finalSources = base.currentSources.toMutableList()
        for ((block,titles,complete,state,signal,key) in blocks) {
            if (titles == null) continue
            val shellLength = block.toString().length
            val byRef = block.rows("results").filter { it.has("ref") }.associateBy { it.getInt("ref") }
            block.put("list",titles).put("listComplete",complete)
            fitSourceList(block, remainingChars + 2) { ref -> byRef[ref]?.optString("time") }
            val listIndex = block.getInt("listRef") - 1
            finalSources[listIndex] = finalSources[listIndex].withListBody(block)
            val finalState = if (state == "found" && !block.getBoolean("listComplete")) "truncated" else state
            block.put("status",finalState)
            signal.put("status",finalState)
            val execution = executed[key]
            if (execution?.id == block.getInt("queryId") && finalState == "truncated")
                executed[key] = execution.copy(truncated = true)
            remainingChars -= block.toString().length - shellLength
        }
        base = base.withCurrent((listOf(prefix) + blocks.map { it.data.toString() })
            .filter(String::isNotEmpty).joinToString("\n"),finalSources)
        if (supplement && hasReads) supplementRounds++
        observed(stage,states)
        return base
    }
}
