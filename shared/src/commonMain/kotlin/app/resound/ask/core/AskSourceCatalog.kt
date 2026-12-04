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
data class AskPage(val records: List<AskRecord>, val truncated: Boolean = false, val metadata: Obj = Obj())

interface AskSourceProvider {
    val info: AskSourceInfo
    suspend fun status(): SourceStatus
    suspend fun query(range: AskRange, keywords: List<String>, limit: Int, filters: Obj = Obj()): AskPage
    suspend fun stats(range: AskRange): AskPage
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
            override suspend fun stats(range: AskRange) = denied() ?: source.stats(range)
            override suspend fun daySummary(day: LocalDate) =
                if (source.status().enabled) source.daySummary(day) else null
        }
    }
    private val byId = this.providers.associateBy { it.info.id }
    init {
        require(aliases.values.all(byId::containsKey))
        require(byId.size == providers.size && providers.all { it.info.id.isNotBlank() && it.info.tables.isNotEmpty() })
    }
    val description = providers.joinToString("，") { provider ->
        val old = aliases.filterValues { it == provider.info.id }.keys
        provider.info.id + (if (old.isEmpty()) "" else old.joinToString("、","（","）")) + " " + provider.info.planningDescription
    }
    fun provider(id: String) = requireNotNull(byId[id]) { "未知数据源" }

    /** 重新从库中核验，删除、权限变化或无法定位时舍弃旧引用。 */
    suspend fun refresh(source: AskSource): Obj? {
        val provider = providers.firstOrNull { source.kind in it.info.kinds } ?: return null
        if (!provider.status().enabled) return null
        val minute = AskTime.format(source.at, zone)
        val row = provider.query(AskRange(minute,minute), emptyList(),40).records.find {
            it.source.kind == source.kind && it.source.id == source.id
        }?.source ?: return null
        return Obj().put("kind",row.kind).put("id",row.id).put("at",row.at).put("title",row.title).put("quote",row.quote)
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
        val words = (query.keywords + query.synonyms).distinct().take(8)
        val mode = query.mode
        val filters = query.filters
        if (args.opt("relaxed") == true && id == "lines") filters.put("relaxed",true)
        if (id == "events" && filters.opt("starred_only") == true && words.isEmpty())
            filters.put("cursor", args.opt("cursor") as? String)
        val page = if (mode == "stats") provider.stats(range) else provider.query(range, words, limit, filters)
        val rows = Arr()
        val result = page.metadata.put("results", rows).put("truncated", false)
        val starredList = provider.info.id == "events" && filters.opt("starred_only") == true && words.isEmpty()
        var truncated = page.truncated
        for (record in page.records) {
            val source = record.source
            val previous = sources.indexOf(source)
            rows.put(Obj(record.fields.toString()).put("kind", source.kind).put("id", source.id)
                .put("at", source.at).put("title", source.title.take(120)).put("quote", source.quote.take(900))
                .put("time", AskTime.format(source.at, zone)).put("ref", if (previous >= 0) previous + 1 else sources.size + 1))
            if (starredList) result.put("nextCursor",starCursor(rows.getJSONObject(rows.length()-1)))
            if (rows.length() > limit || result.toString().length > 6000) {
                rows.remove(rows.length() - 1)
                truncated = true
                break
            }
            if (previous < 0) sources += source
        }
        if (rows.length() == 0 && !truncated && !result.has("reason")) {
            val coverage = provider.status().coverageUntil
            val outside = provider.info.collectionMode == CollectionMode.Continuous && range.from != null && coverage != null && range.from.take(10) > coverage
            result.put("reason", if (outside) MissingReason.no_coverage.name else MissingReason.not_found.name)
                .put("coverageUntil", coverage)
        }
        if (truncated && starredList && rows.length() > 0) {
            val last = rows.getJSONObject(rows.length() - 1)
            result.put("nextCursor",starCursor(last))
        } else result.remove("nextCursor")
        return result.put("truncated", truncated)
    }

    val querySchema by lazy { AskQuery.schema(providers.map { it.info }) }

    fun queryDefinitions(): String = Arr(listOf(queryTool())).toString()

    private fun queryTool(): Obj = Obj().put("type","function").put("function",Obj().put("name",TOOL)
        .put("description",description).put("parameters",querySchema))

    internal val proposalTool by lazy {
        AskDefinitions.json().let(::Arr).let { tools ->
            (0 until tools.length()).map(tools::getJSONObject).single {
                it.getJSONObject("function").getString("name") == "propose_change"
            }
        }
    }

    fun definitions(): String {
        return Arr(listOf(queryTool(),proposalTool)).toString()
    }

    private fun starCursor(row: Obj): String {
        val markedAt = if (row.isNull("starred_at")) "" else row.getLong("starred_at").toString()
        return "$markedAt/${row.getLong("id")}"
    }

    companion object { const val TOOL = "query_source" }
}
