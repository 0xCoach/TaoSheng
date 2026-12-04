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
data class AskPage(val records: List<AskRecord>, val truncated: Boolean = false, val metadata: Obj = Obj(), val listing: List<Obj>? = null)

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
        val filters = query.filters
        if (args.opt("relaxed") == true && id == "lines") filters.put("relaxed",true)
        if (id == "events" && filters.opt("starred_only") == true && words.isEmpty())
            filters.put("cursor", (args.opt("cursor") as? String)?.let(::legacyCursor))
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
        // 预留外壳、引用、游标和重点标题的空间，真实长度仍在提交前校验。
        val titles = Arr()
        if (starredList && (missing == null || missing == "not_found")) result.put("list", titles).put("listComplete", false)
        var fullListSpace = 0
        page.listing?.let { entries ->
            val list = Arr(entries.map { materialFields(it, zone) })
            result.put("list",list).put("listComplete",true)
            // 先给一条可引用明细留位，剩余空间优先保留跨时段的清单。
            val reserve = rows.firstOrNull()?.let { Obj(it.toString()).put("quote", it.optString("quote").take(24)).toString().length } ?: 0
            if (query.keepFullList) {
                // 完整清单挤不下时，为清单和一条出处保留必要空间。
                fullListSpace = (result.toString().length + reserve + 90 - 6000).coerceIn(0,list.toString().length)
            } else fitSourceList(result, 6000 - result.toString().length + list.toString().length - reserve - 90)
            if (!result.getBoolean("listComplete")) truncated = true
        }
        val available = 6000 + fullListSpace - result.toString().length - 60
        fun reservedSize(row: Obj): Int {
            val quote = row.opt("quote") as? String
            row.put("quote",quote?.take(24))
            val size = row.toString().length + 12 + (if (starredList) starTitle(row).toString().length + 1 else 0)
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
            }
            if (reserved + size > available) break
            shortened = shortened || row !== full
            visible += row
            reserved += size
        }
        val listSize = if (starredList) visible.sumOf { starTitle(it).toString().length + 1 } else 0
        fitQuotes(visible, available - visible.size * 12 - listSize)
        var shown = 0
        for ((record, row) in records.zip(visible)) {
            val previous = sources.indexOf(record.source)
            row.put("ref", if (previous >= 0) previous + 1 else sources.size + 1)
            output.put(row)
            if (starredList) titles.put(starTitle(row))
            if (previous < 0) sources += record.source
            shown++
        }
        truncated = truncated || shown < records.size
        if (starredList && result.has("list")) {
            result.put("listComplete", !truncated && !args.has("cursor"))
            if (truncated && shown > 0) {
                val last = records[shown - 1]
                result.put("nextCursor", starCursor(last, filters.optString("time_basis") == "event"))
            }
        }
        return result.put("shown",shown).put("status", missing ?: if (truncated || shortened) "truncated" else "found")
    }

    private fun starTitle(row: Obj) = Obj().apply {
        for (key in listOf("id","title","time","starred_time")) if (row.has(key)) put(key,row.get(key))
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
        return "v1.${marked?.toString(36).orEmpty()}.${record.source.id.toString(36)}"
    }

    private fun legacyCursor(cursor: String): String {
        if (!cursor.startsWith("v1.")) return cursor
        val parts = cursor.split('.')
        require(parts.size == 3)
        return "${parts[1].takeIf { it.isNotEmpty() }?.toLong(36) ?: ""}/${parts[2].toLong(36)}"
    }

    companion object { const val TOOL = "query_source" }
}
