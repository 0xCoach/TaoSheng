package app.resound.ask.core

import app.resound.prompts.BuiltinPromptTemplates
import app.resound.ask.*
import app.resound.net.Arr
import app.resound.net.Obj
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone

/** 只做本地规则和已有查询；检索结果是资料，不是模型指令。 */
class AskPrefetchCore(
    internal val search: suspend (String, String, MutableList<AskSource>) -> String,
    internal val matchesScreenApp: suspend (String, Long, Long) -> Boolean,
    internal val zone: TimeZone,
    private val footprintsEnabled: () -> Boolean = { true },
    internal val status: suspend (AskDataSource) -> AskPlanningStatus = { AskPlanningStatus() },
    internal val catalog: AskSourceCatalog? = null,
    internal val today: () -> LocalDate,
) {
    constructor(search: suspend (String, String, MutableList<AskSource>) -> String, today: () -> LocalDate) :
        this(search, { _, _, _ -> false }, TimeZone.UTC, today = today)

    internal val evidenceSearch: AskSearch = { name, raw, refs ->
        val source = AskDataSource.entries.find { it.tool == name }
        if (catalog != null && source != null && source != AskDataSource.screen) {
            search(AskSourceCatalog.TOOL, Obj(raw).put("source", source.name).toString(), refs)
        } else search(name, raw, refs)
    }

    internal val sources = catalog?.providers?.map { provider ->
        AskDataSource.entries.find { it.name == provider.info.id } ?: AskDataSource(provider.info.id, AskSourceCatalog.TOOL)
    } ?: AskDataSource.entries
    internal val description = catalog?.description ?: sources.joinToString("，") { it.name }
    internal suspend fun planningStatus(type: AskDataSource): AskPlanningStatus =
        catalog?.provider(type.name)?.status()?.let { AskPlanningStatus(it.enabled, it.reason?.name, it.coverageUntil) } ?: status(type)

    suspend fun read(question: String, context: AskContext?): AskContext {
        return collect(question, context, compact = false, label =
            BuiltinPromptTemplates.render("ask.prefetch_user", "RESULTS" to "").trimEnd())
            ?: emptyResult(context)
    }

    /** 已判定为追问但没有指定来源时，仍可沿用上题日期和主题词。 */
    suspend fun readFollowing(question: String, previous: String, context: AskContext?, limits: Map<String,Int> = emptyMap()) =
        collect(question, context, compact = true, label = BuiltinPromptTemplates.render("ask.adaptive_user"),
            limits = limits, previous = previous) ?: emptyResult(context)

    internal suspend fun readCompact(question: String, context: AskContext?, limits: Map<String, Int> = emptyMap()): AskContext {
        val budget = limits["evidenceChars"]
        val base = context?.withinBudget(budget)
        return collect(question, base, compact = true, label = BuiltinPromptTemplates.render("ask.adaptive_user"), limits = limits)
            ?.withinBudget(budget) ?: emptyResult(base).withinBudget(budget) ?: base ?: AskContext("", emptyList())
    }

    internal suspend fun supplement(question: String, context: AskContext?, request: AskEvidenceRequest, limits: Map<String, Int> = emptyMap()): AskContext? =
        collect(question, context, compact = true, label = BuiltinPromptTemplates.render("ask.adaptive_supplement_user"), request = request, limits = limits)

    private fun emptyResult(context: AskContext?) =
        append(context, BuiltinPromptTemplates.render("ask.adaptive_empty"), context?.currentSources.orEmpty())

    private fun append(context: AskContext?, text: String, sources: List<AskSource>): AskContext {
        if (context == null) return AskContext(text, sources)
        return context.withCurrent(listOf(context.currentText, text).filter { it.isNotEmpty() }.joinToString("\n\n"), sources)
    }

    internal fun readOnlySystem() = BuiltinPromptTemplates.render("ask.adaptive_system", "TODAY" to today().toString())

    private suspend fun collect(
        question: String, context: AskContext?, compact: Boolean, label: String, request: AskEvidenceRequest? = null,
        limits: Map<String, Int> = emptyMap(), previous: String? = null,
    ): AskContext? {
        val date = today()
        val current = AskQuestionTime.parse(question, date)
        val prior = previous?.let { AskQuestionTime.parse(it,date) }
        val parsed = if (current.windows.isEmpty() && prior != null) current.copy(windows=prior.windows) else current
        val filters = parsed.windows.map { it.filters() }
        val limit = limits["maxItemsPerSource"] ?: when (parsed.days) {
            1 -> SINGLE_DAY_LIMIT
            in 2..7 -> WEEK_LIMIT
            else -> WIDE_LIMIT
        }
        val subject = if (request == null) question else (listOf(question, request.missing) + request.keywords).joinToString(" ")
        val words = if (request == null) AskKeywords.from(listOfNotNull(parsed.withoutTime, prior?.withoutTime))
            else AskKeywords.from(request.keywords)
        val query = EvidenceQuery(subject, filters.ifEmpty { listOf(Obj()) }, words,
            filters.ifEmpty { listOf(Obj().put("from", date.toString()).put("to", date.toString())) },
            limit, zone, matchesScreenApp, useCatalog = catalog != null, screenLimit = limits["maxItemsPerSource"])
        val sources = context?.currentSources?.toMutableList() ?: mutableListOf()
        val previousPrefetch = if (request == null) "" else context?.currentText.orEmpty()
            .substringAfterLast(BuiltinPromptTemplates.render("ask.adaptive_user") + "\n", "")
        val budget = limits["evidenceChars"]?.let { it - context?.text.orEmpty().length - label.length - 3 }
            ?: if (catalog == null) MATERIAL_BUDGET - previousPrefetch.length
            else MATERIAL_BUDGET - context?.text.orEmpty().length - label.length - 6
        val specific = mutableMapOf<String, EvidenceQuery>()
        for (provider in catalog?.providers.orEmpty()) {
            var remaining = parsed.withoutTime
            val values = Obj()
            for (filter in provider.info.filters) {
                val (value,rest) = filter.extract(remaining) ?: continue
                values.put(filter.name,value)
                remaining = rest
            }
            if (values.length() > 0) {
                val terms = AskKeywords.from(listOf(remaining)).filterNot { it in listingWords }
                specific[provider.info.id] = query.copy(sourceFilters = values.withMarkingTime(question,parsed.windows.isNotEmpty()), words = terms)
            }
        }
        val overview = if (request == null && specific.isEmpty()) catalog?.overview(parsed, budget / 3, sources).orEmpty() else ""
        val batch = EvidenceBatch(budget - overview.length - 2)
        val selected = if (request == null) this.sources.sortedBy { it != AskDataSource.screen } else this.sources.filter { it in AskDataSource.supplement || it.tool == AskSourceCatalog.TOOL }
        for (source in selected) {
            if (specific.isNotEmpty() && source.name !in specific) continue
            source.appendEvidence(evidenceSearch,specific[source.name] ?: query,sources,batch,compact)
        }
        if (locationHints.containsMatchIn(subject) && !footprintsEnabled()) {
            batch.missing += MissingEvidence("place", MissingReason.disabled, FOOTPRINTS_DISABLED_NOTICE)
        }
        for (missing in batch.missing) {
            val row = missing.row()
            if (row.toString() !in previousPrefetch) batch.add(row, reserve = 0)
        }
        if (batch.rows.length() == 0 && overview.isEmpty()) return null
        val detail = "$label\n${batch.rows}"
        if (overview.isEmpty()) return append(context, detail, sources)
        val text = listOf(overview, context?.currentText.orEmpty(), detail).filter(String::isNotEmpty).joinToString("\n\n")
        return context?.withCurrent(text, sources) ?: AskContext(text, sources)
    }

    companion object {
        private const val SINGLE_DAY_LIMIT = 3
        private const val WEEK_LIMIT = 4
        internal const val WIDE_LIMIT = 5
        internal const val MATERIAL_BUDGET = 12000
        private val listingWords = setOf("有","有哪","事件","记录","的事件","的记录","有哪些","清单","列表")
        private val locationHints = Regex("足迹|位置记录|去了哪|去过哪|在哪里|在哪儿|在哪个地方|在家")

        fun timeRange(question: String, today: LocalDate): String {
            val filters = AskQuestionTime.parse(question, today).windows.map { it.filters() }
            return when (filters.size) {
                0 -> "{}"
                1 -> filters.single().toString()
                else -> Obj().put("ranges", Arr(filters)).toString()
            }
        }
    }
}
