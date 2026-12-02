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
    internal val today: () -> LocalDate,
) {
    constructor(search: suspend (String, String, MutableList<AskSource>) -> String, today: () -> LocalDate) :
        this(search, { _, _, _ -> false }, TimeZone.UTC, today = today)

    suspend fun read(question: String, context: AskContext?): AskContext {
        return collect(question, context, compact = false, label =
            BuiltinPromptTemplates.render("ask.prefetch_user", "RESULTS" to "").trimEnd())
            ?: emptyResult(context)
    }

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
        limits: Map<String, Int> = emptyMap(),
    ): AskContext? {
        val date = today()
        val parsed = AskQuestionTime.parse(question, date)
        val filters = parsed.windows.map { it.filters() }
        val limit = limits["maxItemsPerSource"] ?: when (parsed.days) {
            1 -> SINGLE_DAY_LIMIT
            in 2..7 -> WEEK_LIMIT
            else -> WIDE_LIMIT
        }
        val subject = if (request == null) question else (listOf(question, request.missing) + request.keywords).joinToString(" ")
        val words = if (request == null) AskKeywords.from(listOf(parsed.withoutTime))
            else AskKeywords.from(request.keywords)
        val query = EvidenceQuery(subject, filters.ifEmpty { listOf(Obj()) }, words,
            filters.ifEmpty { listOf(Obj().put("from", date.toString()).put("to", date.toString())) },
            limit, zone, matchesScreenApp, screenLimit = limits["maxItemsPerSource"])
        val sources = context?.currentSources?.toMutableList() ?: mutableListOf()
        val previousPrefetch = if (request == null) "" else context?.currentText.orEmpty()
            .substringAfterLast(BuiltinPromptTemplates.render("ask.adaptive_user") + "\n", "")
        val budget = limits["evidenceChars"]?.let { it - context?.text.orEmpty().length - label.length - 3 }
            ?: (MATERIAL_BUDGET - previousPrefetch.length)
        val batch = EvidenceBatch(budget)
        val selected = if (request == null) AskDataSource.initial else AskDataSource.supplement
        for (source in selected) source.appendEvidence(search, query, sources, batch, compact)
        if (locationHints.containsMatchIn(subject) && !footprintsEnabled()) {
            batch.missing += MissingEvidence("place", MissingReason.disabled, FOOTPRINTS_DISABLED_NOTICE)
        }
        for (missing in batch.missing) {
            val row = missing.row()
            if (row.toString() !in previousPrefetch) batch.add(row, reserve = 0)
        }
        if (batch.rows.length() == 0) return null
        return append(context, "$label\n${batch.rows}", sources)
    }

    companion object {
        private const val SINGLE_DAY_LIMIT = 3
        private const val WEEK_LIMIT = 4
        internal const val WIDE_LIMIT = 5
        internal const val MATERIAL_BUDGET = 12000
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
