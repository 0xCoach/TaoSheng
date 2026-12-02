@file:OptIn(kotlin.time.ExperimentalTime::class)
package app.resound.ask.core

import app.resound.prompts.BuiltinPromptTemplates
import app.resound.ask.*
import app.resound.net.Arr as JSONArray
import app.resound.net.Obj as JSONObject
import kotlinx.datetime.*

/** 只做本地规则和已有查询；检索结果是资料，不是模型指令。 */
class AskPrefetchCore(
    private val search: suspend (String, String, MutableList<AskSource>) -> String,
    private val matchesScreenApp: suspend (String, Long, Long) -> Boolean,
    private val zone: TimeZone,
    private val today: () -> LocalDate,
) {
    constructor(search: suspend (String, String, MutableList<AskSource>) -> String, today: () -> LocalDate) :
        this(search, { _, _, _ -> false }, TimeZone.UTC, today)

    suspend fun read(question: String, context: AskContext?): AskContext {
        return collect(question, context, compact = false, label =
            BuiltinPromptTemplates.render("ask.prefetch_user", "RESULTS" to "").trimEnd())
            ?: emptyResult(context)
    }

    internal suspend fun readCompact(question: String, context: AskContext?): AskContext =
        collect(question, context, compact = true, label = BuiltinPromptTemplates.render("ask.adaptive_user")) ?: emptyResult(context)

    internal suspend fun supplement(question: String, context: AskContext?, request: AskEvidenceRequest): AskContext? =
        collect(question, context, compact = true, label = BuiltinPromptTemplates.render("ask.adaptive_supplement_user"), request = request)

    private fun emptyResult(context: AskContext?) =
        append(context, BuiltinPromptTemplates.render("ask.adaptive_empty"), context?.currentSources.orEmpty())

    private fun append(context: AskContext?, text: String, sources: List<AskSource>): AskContext {
        if (context == null) return AskContext(text, sources)
        return context.withCurrent(listOf(context.currentText, text).filter { it.isNotEmpty() }.joinToString("\n\n"), sources)
    }

    internal fun readOnlySystem() = BuiltinPromptTemplates.render("ask.adaptive_system", "TODAY" to today().toString())

    private fun evidenceTimeRange(question: String, today: LocalDate): String {
        val explicit = Regex("^\\s*([0-9]{4}-[0-9]{2}-[0-9]{2})\\s*(?:当天|那天|[，,])").find(question)?.groupValues?.get(1)
        val date = explicit?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        return if (date != null) JSONObject().put("from", date.toString()).put("to", date.toString()).toString()
        else timeRange(question, today)
    }

    private fun keywords(question: String) = question.replace(Regex("今天|昨天|前天|上午|下午|晚上|本周|上周|这个月"), " ")
        .replace(Regex("我|我们|的|都|了|吗|呢|什么|哪些|说过|说|查一下|帮我|记录"), " ")
        .split(Regex("[\\s，。？！、,?!]+")).filter { it.isNotBlank() }.take(8).map { it.take(80) }

    private suspend fun collect(
        question: String, context: AskContext?, compact: Boolean, label: String, request: AskEvidenceRequest? = null,
    ): AskContext? {
        val date = today()
        val filters = evidenceTimeRange(question, date)
        val screenRange = JSONObject(filters)
        if (!screenRange.has("from")) screenRange.put("from", date.toString()).put("to", date.toString())
        val subject = if (request == null) question else (listOf(question, request.missing) + request.keywords).joinToString(" ")
        val query = EvidenceQuery(subject, filters, request?.keywords ?: keywords(question), screenRange, zone, matchesScreenApp)
        val sources = context?.currentSources?.toMutableList() ?: mutableListOf()
        val rows = JSONArray()
        val selected = if (request == null) AskDataSource.initial else AskDataSource.supplement
        for (source in selected) {
            source.appendEvidence(search, query, sources, rows, compact, if (compact) 0 else 12000 - rows.toString().length)
        }
        if (rows.length() == 0) return null
        return append(context, "$label\n$rows", sources)
    }

    companion object {
        fun timeRange(question: String, today: LocalDate): String {
            val monday = today.minus(today.dayOfWeek.isoDayNumber - 1, DateTimeUnit.DAY)
            val start = when {
                "前天" in question -> today.minus(2, DateTimeUnit.DAY)
                "昨天" in question -> today.minus(1, DateTimeUnit.DAY)
                "今天" in question -> today
                "上周" in question -> monday.minus(7, DateTimeUnit.DAY)
                "本周" in question -> monday
                "这个月" in question -> LocalDate(today.year, today.month, 1)
                listOf("上午", "下午", "晚上").any { it in question } -> today
                else -> return "{}"
            }
            val end = when {
                "上周" in question -> monday
                "本周" in question -> monday.plus(7, DateTimeUnit.DAY)
                "这个月" in question -> start.plus(1, DateTimeUnit.MONTH)
                else -> start.plus(1, DateTimeUnit.DAY)
            }
            val hours = when {
                "上午" in question -> 0 to 12
                "下午" in question -> 12 to 18
                "晚上" in question -> 18 to 24
                else -> 0 to 24
            }
            val from = start.atTime(0, 0).toInstant(TimeZone.UTC).toEpochMilliseconds() + hours.first * 3600000L
            val until = end.minus(1, DateTimeUnit.DAY).atTime(0, 0).toInstant(TimeZone.UTC).toEpochMilliseconds() + hours.second * 3600000L
            // to 包含该分钟；保持旧半开区间终点减一分钟。
            return JSONObject().put("from", AskTime.format(from, TimeZone.UTC)).put("to", AskTime.format(until - 60000, TimeZone.UTC)).toString()
        }
    }
}
