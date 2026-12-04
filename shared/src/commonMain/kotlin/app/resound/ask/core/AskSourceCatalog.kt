@file:OptIn(kotlin.time.ExperimentalTime::class)
package app.resound.ask.core

import app.resound.ask.AskSource
import app.resound.net.Arr
import app.resound.net.Obj
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone

enum class CollectionMode { Continuous, OnDemand }

data class AskSourceInfo(
    val id: String, val name: String, val description: String,
    val tables: Set<String>, val timeField: String, val index: String,
    val collectionMode: CollectionMode,
    val kinds: Set<String> = setOf(id),
    val filters: List<AskFilter> = emptyList(),
) {
    val planningDescription: String get() = description + filters.takeIf { it.isNotEmpty() }
        ?.joinToString("，","（可选 filters：","）") { filter ->
            val values = filter.choices.takeIf { it.isNotEmpty() }?.joinToString("/") ?: filter.type.wire
            "${filter.name} ($values) ${filter.description}"
        }.orEmpty()
}

data class AskRange(val from: String?, val to: String?) {
    fun start(zone: TimeZone) = from?.let { AskTime.timestamp(it, false, zone) } ?: Long.MIN_VALUE
    fun end(zone: TimeZone) = to?.let { AskTime.timestamp(it, true, zone) } ?: Long.MAX_VALUE
    fun fields() = Obj().put("from", from).put("to", to)
}

data class AskRecord(val source: AskSource, val fields: Obj = Obj())
data class AskListEntry(val fields: Obj, val source: AskSource? = null, val key: Pair<String, Long>? = null)
data class AskPage(val records: List<AskRecord>, val truncated: Boolean = false, val metadata: Obj = Obj(), val listing: List<AskListEntry>? = null)

interface AskSourceProvider {
    val info: AskSourceInfo
    suspend fun planningDescription(): String = info.planningDescription
    suspend fun status(): SourceStatus
    suspend fun query(range: AskRange, keywords: List<String>, limit: Int, filters: Obj = Obj()): AskPage
    suspend fun stats(range: AskRange, filters: Obj = Obj()): AskPage
    val includeInOverview: Boolean get() = true
    suspend fun daySummary(day: LocalDate): AskRecord? = stats(AskRange(day.toString(), day.toString()))
        .records.firstOrNull()?.let { it.copy(source = it.source.copy(quote = it.source.quote.take(160))) }
}

/** 组装时固定目录；所有对模型开放的调用先检查同一份权限，再分配本轮出处。 */
class AskSourceCatalog(providers: List<AskSourceProvider>, val zone: TimeZone,
    private val aliases: Map<String, String> = emptyMap(),
    private val legacy: (suspend (String, Obj, MutableList<AskSource>) -> Obj)? = null,
) {
    val providers = providers.map { source ->
        object : AskSourceProvider by source {
            private suspend fun denied(): AskPage? {
                val state = source.status()
                return state.reason?.let { AskPage(emptyList(), metadata = Obj().put("reason", it.name)
                    .put("coverageUntil", state.coverageUntil)) }
            }
            override suspend fun query(range: AskRange, keywords: List<String>, limit: Int, filters: Obj) =
                denied() ?: source.query(range, keywords, limit, filters)
            override suspend fun stats(range: AskRange, filters: Obj) = denied() ?: source.stats(range, filters)
            override suspend fun daySummary(day: LocalDate) =
                if (source.status().enabled) source.daySummary(day) else null
        }
    }
    private val byId = this.providers.associateBy { it.info.id }
    init {
        require(aliases.values.all(byId::containsKey))
        require(byId.size == providers.size && providers.all { it.info.id.isNotBlank() && it.info.tables.isNotEmpty() })
    }
    suspend fun description() = providers.map { "${it.info.id} ${it.planningDescription()}" }.joinToString("，")

    val queryFormat = "source 来源，from、to 本地时间 YYYY-MM-DD 或 YYYY-MM-DD HH:mm，keywords、synonyms 字符串数组，filters 对象，mode 为 details 或 stats，limit 为 1–40 的整数"

    internal fun answerFormat(proposal: Obj?, native: Boolean = false): String = buildString {
        append(if (native) "直接答复正文；查询调用 query_source，字段：" else "答复 {answer: 字符串}；查询 {queries: [查询]}，查询字段：")
        append(queryFormat)
        if (proposal != null) {
            val properties = proposal.getJSONObject("properties")
            val fields = properties.keys().joinToString("，") { key ->
                val property = properties.getJSONObject(key)
                val choices = property.optJSONArray("enum") ?: property.optJSONArray("type")
                val type = choices?.let { (0 until it.length()).joinToString("/") { i -> it.getString(i) } }
                    ?: property.getString("type")
                "$key: $type"
            }
            if (native) append("；待确认改动调用 propose_change，字段：").append(fields)
            else append("；待确认改动 {propose_change: {").append(fields).append("}}")
        }
    }

    /** 自定义模板和旧版 ask.md 中的来源引用在渲染时统一使用目录名称。 */
    internal fun sourceNames(template: String) = aliases.entries.fold(template) { text, (old, id) ->
        text.replace(old, id)
    }

    suspend fun systemPrompt(template: String, today: LocalDate, appName: String) =
        sourceNames(template).replace("truncated=true","status=truncated").replace("{{CALENDAR}}", app.resound.digest.core.DigestPrompt.calendar(today))
            .replace("{{APP_NAME}}", appName).replace("{{TODAY}}", today.toString()).replace("{{SOURCES}}", description())

    internal fun queryInput(args: Obj, name: String = TOOL): Obj? {
        val old = if (name == TOOL) args.optString("source",args.optString("type")) else name
        val source = aliases[old] ?: return if (name == TOOL) args else null
        return Obj(args.toString()).put("source",source).apply {
            if (old == "get_day" && has("date")) {
                val date = remove("date")
                put("from",date).put("to",date)
            }
        }
    }

    fun provider(id: String) = requireNotNull(byId[id]) { "未知数据源" }

    /** 重新从库中核验，删除、权限变化或无法定位时舍弃旧引用。 */
    suspend fun refresh(source: AskSource): Obj? {
        if (source.kind.startsWith(LIST_QUERY_PREFIX)) {
            val args = runCatching { Obj(source.kind.removePrefix(LIST_QUERY_PREFIX)) }.getOrNull() ?: return null
            if (args.optString("source") !in byId) return null
            val refs = mutableListOf<AskSource>()
            val page = execute(args, refs)
            if (page.optString("status") !in setOf("found","truncated")) return null
            val list = refs.getOrNull(page.optInt("listRef") - 1) ?: return null
            return Obj().put("kind","list").put("id",list.id).put("at",list.at)
                .put("title",list.title).put("quote",list.quote)
        }
        val provider = providers.firstOrNull { source.kind in it.info.kinds } ?: return null
        if (!provider.status().enabled) return null
        val minute = AskTime.format(source.at, zone)
        val filters = if (source.kind == "person_speech") Obj().put("name",source.title) else Obj()
        val keywords = if (source.kind == "night_week") listOf("周报") else emptyList()
        val row = provider.query(AskRange(minute,minute), keywords,40,filters).records.find {
            it.source.kind == source.kind && it.source.id == source.id
        } ?: return null
        val current = row.source
        return Obj(row.fields.toString()).put("kind",current.kind).put("id",current.id).put("at",current.at)
            .put("title",current.title).put("quote",current.quote)
    }

    suspend fun executeTool(name: String, args: Obj, refs: MutableList<AskSource>): Obj {
        if (name == TOOL) return execute(args,refs)
        val id = requireNotNull(aliases[name]) { "未登记的工具" }
        val state = provider(id).status()
        if (!state.enabled) return Obj().put("results",Arr()).put("truncated",false)
            .put("reason",state.reason?.name).put("coverageUntil",state.coverageUntil)
            .put("notice", if (state.reason == MissingReason.privacy_off && id == "screen") AskScreenToolsCore.PRIVACY_NOTICE
                else provider(id).info.name + "：" + state.reason?.name)
        return requireNotNull(legacy)(name,args,refs)
    }

    suspend fun execute(args: Obj, sources: MutableList<AskSource>): Obj {
        // 游标和短窗重试是本地读取器的续读参数，不属于模型可生成的筛选。
        val id = args.getString("source")
        val provider = provider(id)
        val query = requireNotNull(AskQuery.parse(args, byId.keys, zone, provider.info) { _, _ -> })
        val range = query.range
        val limit = query.limit
        val words = query.searchWords
        val mode = query.mode
        val filters = Obj(query.filters.toString())
        if (args.opt("relaxed") == true && id == "lines") filters.put("relaxed",true)
        if (id == "events" && filters.opt("starred_only") == true && words.isEmpty())
            filters.put("cursor", (args.opt("cursor") as? String)?.let { requireNotNull(StarCursor.parse(it)).legacy() })
        val page = if (mode == "stats") provider.stats(range, filters) else provider.query(range, words, limit, filters)
        val starredList = id == "events" && filters.optBoolean("starred_only") && words.isEmpty() && mode == "details"
        val records = page.records.take(limit)
        var truncated = page.truncated || page.records.size > limit
        val missing = page.metadata.opt("reason") as? String ?: if (records.isEmpty() && !truncated) {
            val coverage = provider.status().coverageUntil
            if (provider.info.collectionMode == CollectionMode.Continuous && range.from != null &&
                coverage != null && range.from.take(10) > coverage) MissingReason.no_coverage.name
            else MissingReason.not_found.name
        } else null
        val total = when {
            missing == "not_found" -> 0L
            missing != null -> null
            page.metadata.has("matchedCount") -> page.metadata.getLong("matchedCount")
            mode == "stats" -> records.firstOrNull()?.fields?.takeIf { it.has("count") }?.getLong("count")
            !truncated && !args.has("cursor") -> records.size.toLong()
            else -> null
        }
        val output = Arr()
        val result = queryResult(id, missing ?: if (truncated) "truncated" else "found", output, total = total)
        val metadata = Obj()
        for (key in page.metadata.keys() - setOf("reason","matchedCount","count","truncated","nextCursor","listTruncated")) {
            metadata.put(key, page.metadata.get(key))
        }
        val notes = materialFields(metadata, zone)
        if (notes.length() > 0) output.put(notes)
        val rows = records.map { record ->
            val source = record.source
            val fields = Obj(record.fields.toString()).put("kind", source.kind).put("id", source.id)
                .put("at", source.at).put("title", source.title.take(120)).put("quote", source.quote)
            materialFields(fields, zone, mode == "details" && source.kind in setOf("event","item"))
        }
        // 只给清单外壳、最终状态和可能的游标留位，清单内容在明细之后分配。
        page.listing?.let { result.put("list", Arr()).put("listComplete", false).put("listRef",sources.size + records.size + 1) }
        val available = 6000 - result.toString().length - 60
        val quoteReserve = if (rows.size == 1) 900 else 24
        fun reservedSize(row: Obj, quoteLength: Int = quoteReserve): Int {
            val quote = row.opt("quote") as? String
            row.put("quote",quote?.take(quoteLength))
            val size = row.toString().length + 12
            row.put("quote",quote)
            return size
        }
        val visible = mutableListOf<Obj>()
        var reserved = 0
        var shortened = false
        for (full in rows) {
            var row = full
            var size = reservedSize(row)
            if (size > available) {
                // 旧记录的附加字段可能单独就超出整页。保留定位、计数和原文，使该条仍可引用和续读。
                row = Obj().apply {
                    for (key in listOf("kind","id","time","start","end","title","starred","starred_time","count","quote"))
                        put(key,full.opt(key))
                    put("notice","附加字段超出本页篇幅，仅展示摘要。")
                }
                size = reservedSize(row)
                if (size > available) size = reservedSize(row,24)
            }
            if (reserved + size > available) break
            shortened = shortened || row !== full
            visible += row
            reserved += size
        }
        fitQuotes(visible, available - visible.size * 12)
        val visibleRefs = mutableMapOf<AskSource, Int>()
        var shown = 0
        for ((record, row) in records.zip(visible)) {
            val previous = sources.indexOf(record.source)
            val ref = if (previous >= 0) previous + 1 else sources.size + 1
            row.put("ref", ref)
            output.put(row)
            visibleRefs[record.source] = ref
            if (previous < 0) sources += record.source
            shown++
        }
        truncated = truncated || shown < records.size
        if (starredList && truncated && shown > 0) {
            result.put("nextCursor", starCursor(records[shown - 1], filters.optString("time_basis") == "event"))
        }
        result.put("shown",shown).put("status", missing ?: "truncated")
        page.listing?.let { entries ->
            result.put("listRef",sources.size + 1)
            val budget = 6000 - result.toString().length + 2
            val keyedRefs = visibleRefs.entries.associate { (source,ref) -> (source.kind to source.id) to ref }
            val list = Arr(entries.map { entry ->
                val ref = if (mode == "details") entry.source?.let(visibleRefs::get) ?: entry.key?.let(keyedRefs::get) else null
                if (ref != null) Obj().put("ref",ref) else materialFields(entry.fields,zone)
            })
            val byRef = visible.associateBy { it.getInt("ref") }
            result.put("list",list).put("listComplete", !args.has("cursor"))
            fitSourceList(result, budget) { ref -> byRef[ref]?.optString("time") }
            val lookup = query.json().put("cursor",args.opt("cursor")).put("relaxed",args.opt("relaxed"))
            val at = records.firstOrNull()?.source?.at ?: (range.to ?: range.from)?.let { AskTime.timestamp(it,false,zone) }
                ?: kotlin.time.Clock.System.now().toEpochMilliseconds()
            sources += listCitation(lookup,provider.info.name,at).withListBody(result)
            truncated = truncated || !args.has("cursor") && !result.getBoolean("listComplete")
        }
        return result.put("status", missing ?: if (truncated || shortened) "truncated" else "found")
    }

    val querySchema by lazy { AskQuery.schema(providers.map { it.info }) }

    suspend fun queryDefinitions(): String = Arr(listOf(queryTool())).toString()

    private suspend fun queryTool(): Obj = Obj().put("type","function").put("function",Obj().put("name",TOOL)
        .put("description",description()).put("parameters",querySchema))

    internal val proposalTool by lazy {
        AskDefinitions.json().let(::Arr).let { tools ->
            (0 until tools.length()).map(tools::getJSONObject).single {
                it.getJSONObject("function").getString("name") == "propose_change"
            }
        }
    }

    suspend fun definitions(): String {
        return Arr(listOf(queryTool(),proposalTool)).toString()
    }

    private fun starCursor(record: AskRecord, eventTime: Boolean): String {
        val marked = if (eventTime) record.source.at else record.fields.opt("starred_at")?.takeUnless { it == Obj.NULL }?.toString()?.toLong()
        return StarCursor(marked, record.source.id).wire()
    }

    companion object { const val TOOL = "query_source" }
}
