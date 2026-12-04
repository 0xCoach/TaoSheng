package app.resound.ask.core

import app.resound.ask.*
import app.resound.net.Arr
import app.resound.net.NetLlmError
import app.resound.net.NetLlmException
import app.resound.net.Obj
import app.resound.official.StrategyValues
import app.resound.prompts.BuiltinPromptTemplates
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.*

object AskStrategyDefaults {
    fun resolve(provider: app.resound.official.StrategyProvider?, official: Boolean, custom: Boolean) =
        if (official) provider?.pin()?.resolve("ask", true, custom) else null

    val values = StrategyValues(
        prompts = mapOf("plan" to BuiltinPromptTemplates.read("ask.plan").text,
            "answer" to listOf("ask.adaptive_system", "ask.plan_answer_rules")
                .joinToString("\n") { BuiltinPromptTemplates.read(it).text }),
        params = mapOf("maxToolCalls" to 3, "maxSupplementRounds" to 3, "historyTurns" to 12,
            "evidenceChars" to AskPrefetchCore.MATERIAL_BUDGET, "maxItemsPerSource" to AskPrefetchCore.WIDE_LIMIT),
        switches = mapOf("strategy" to JsonPrimitive("prefetch")),
    )
}

internal data class AskPlan(val needsLookup: Boolean, val followUp: Boolean, val queries: List<AskQuery>, val programWhenEmpty: Boolean = false)

/** 文本解析失败与单条查询校验失败分别处理，保留同批有效的查询。 */
internal fun responseObject(text: String): Obj? {
    val trimmed = text.trim()
    val json = if (trimmed.startsWith("```") && trimmed.endsWith("```"))
        trimmed.substringAfter('\n').removeSuffix("```").trim() else trimmed
    return try { Obj(Json.parseToJsonElement(json).jsonObject.toString()) }
    catch (_: IllegalArgumentException) { null }
}

/** 每次作答单独计数，补查沿用首轮已经分配的出处和预算。 */
internal class AskPlanExecution(
    private val reader: AskPrefetchCore, private val settings: StrategyValues,
    private val dropped: (String,String) -> Unit = { _,_ -> },
    private val modelCall: suspend (String) -> AskReply,
) {
    private val statuses = mutableMapOf<String, AskPlanningStatus>()
    private val today = reader.today()
    private suspend fun prompt(key: String) = settings.prompts.getValue(key).let { reader.catalog?.sourceNames(it) ?: it }.replace("{{TODAY}}", today.toString()).replace("{{SOURCES}}", reader.description())
    private fun calendar(question: String) = AskQuestionTime.parse(question, today).windows

    suspend fun plan(question: String, history: List<AskMessage>, gap: AskEvidenceRequest? = null, native: Boolean = false): AskPlan? {
        val questions = history.filter { it.role == AskRole.User }.map { it.text.take(4000) }
        val currentRanges = calendar(question)
        val previousRanges = questions.lastOrNull()?.let(::calendar).orEmpty()
        val input = Obj().put("today", today.toString()).put("timezone", reader.zone.id)
            .put("questions", Arr(questions))
            .put("question", question)
            .put("calendarRanges", Arr(currentRanges.map { it.filters() }))
            .put("previousCalendarRanges", Arr(previousRanges.map { it.filters() }))
        val catalog = Obj()
        for (type in reader.sources) {
            val status = statuses.getOrPut(type.name) { reader.planningStatus(type) }
            catalog.put(type.name, Obj().put("enabled", status.enabled)
                .put("reason", status.reason ?: Obj.NULL).put("coverageUntil", status.coverageUntil ?: Obj.NULL))
        }
        input.put("sources", catalog)
        gap?.let { input.put("missing", it.missing).put("keywords", Arr(it.keywords)) }
        val format = reader.catalog?.queryFormat
        val instruction = format?.let { BuiltinPromptTemplates.render(if (native) "ask.query_tools" else "ask.query_plan",
            "FORMAT" to it) }
        val messages = Arr().put(Obj().put("role", "system").put("content", listOfNotNull(prompt("plan"),instruction).joinToString("\n")))
            .put(Obj().put("role", "user").put("content", input.toString()))
        val reply = try { modelCall(messages.toString()) } catch (e: NetLlmException) {
            if (!e.truncated && (e.type == NetLlmError.Format || e.status in setOf(400,422))) return null
            throw e
        }
        val ids = reader.sources.map { it.name }.toSet()
        fun parse(input: Obj): AskQuery? {
            val raw = reader.catalog?.queryInput(input) ?: input
            val id = raw.optString("source",raw.optString("type"))
            return AskQuery.parse(raw,ids,reader.zone,reader.catalog?.providers?.find { it.info.id == id }?.info,dropped)
        }
        val obj = responseObject(reply.content)
        if (reply.calls.isNotEmpty() && !native) return null
        val called = reply.calls.isNotEmpty()
        val needs = obj?.opt("needsLookup") as? Boolean ?: if (called) true else return null
        val follow = (obj?.opt("followUp") as? Boolean ?: if (called) false else return null) && questions.isNotEmpty()
        if (!needs) return AskPlan(false,follow,emptyList())
        val fallback = currentRanges.ifEmpty { if (follow) previousRanges else emptyList() }
        fun rows(array: Arr): List<Obj>? = (0 until array.length()).map { array.optJSONObject(it) ?: return null }
        val queries = when {
            called -> reply.calls.flatMap { call ->
                val args = responseObject(call.arguments) ?: return null
                val input = reader.catalog?.queryInput(args,call.name) ?: args.takeIf { call.name == AskSourceCatalog.TOOL } ?: return null
                val query = parse(input) ?: return@flatMap emptyList()
                inheritRange(query,fallback)
            }
            obj?.optJSONArray("queries") != null -> (rows(obj.getJSONArray("queries")) ?: return null)
                .mapNotNull(::parse).flatMap { inheritRange(it,fallback) }
            obj?.optJSONArray("sources") != null -> {
                val ranges = rows(obj.optJSONArray("ranges") ?: return null) ?: return null
                (rows(obj.getJSONArray("sources")) ?: return null).flatMap { source ->
                    ranges.ifEmpty { listOf(Obj()) }.flatMap { range ->
                        val raw = Obj(source.toString())
                        for (key in range.keys()) raw.put(key,range.get(key))
                        val query = parse(raw) ?: return@flatMap emptyList()
                        if (currentRanges.isNotEmpty()) inheritRange(query.copy(range = AskRange(null,null)),currentRanges)
                        else inheritRange(query,fallback)
                    }
                }.distinctBy { it.json().toString() }
            }
            else -> return null
        }
        val emptyRequest = !called && (obj?.optJSONArray("queries") ?: obj?.optJSONArray("sources"))?.length() == 0
        return AskPlan(true,follow,queries,programWhenEmpty = emptyRequest)
    }

    private fun inheritRange(query: AskQuery, fallback: List<AskQuestionTime.Window>): List<AskQuery> {
        if (fallback.isEmpty()) return listOf(query)
        if (query.range.from != null || query.range.to != null) {
            val window = fallback.find { query.source == "sleep" && it.matches(query.range) }
            return listOf(if (window == null) query else query.copy(range = window.sourceRange(query.source)))
        }
        return fallback.map { query.copy(range = it.sourceRange(query.source)) }
    }

    /** 兼容只注入旧工具的调用方。安卓和回放都使用目录批量执行。 */
    suspend fun collectLegacy(plan: AskPlan, question: String, input: AskContext?): AskContext {
        val budget = settings.params.getValue("evidenceChars")
        val base = input?.withinBudget(budget)
        val sources = base?.currentSources.orEmpty().toMutableList()
        // 增加本轮出处可能让上轮 ref 编号增长，最后按实际序列化长度再核实。
        val available = budget - (base?.text?.length ?: 0) - 2
        val batch = EvidenceBatch(available)
        for (entry in plan.queries) {
            val filters = listOf(entry.range.fields()).filter { it.length() > 0 }
            if (entry.source != AskDataSource.screen.name && statuses.getOrPut(entry.source) {
                    reader.planningStatus(reader.sources.first { it.name == entry.source })
                }.enabled == false) {
                batch.missing += MissingEvidence(entry.source, MissingReason.entries.find { it.name == statuses[entry.source]?.reason } ?: MissingReason.disabled)
                continue
            }
            val limit = minOf(settings.params.getValue("maxItemsPerSource"),entry.limit)
            if (limit <= 0) continue
            val query = EvidenceQuery((listOf(question) + (entry.keywords + entry.synonyms)).joinToString(" "), filters.ifEmpty { listOf(Obj()) },
                (entry.keywords + entry.synonyms), filters.ifEmpty { listOf(Obj().put("from", today.toString()).put("to", today.toString())) },
                limit, reader.zone, reader.matchesScreenApp, sourceFilters = entry.filters.withMarkingTime(question, filters.isNotEmpty()), planned = true, useCatalog = reader.catalog != null)
            reader.sources.first { it.name == entry.source }.appendEvidence(reader.evidenceSearch, query, sources, batch, compact = true)
        }
        batch.missing.forEach { batch.add(it.row(), reserve = 0) }
        val prior = base ?: AskContext("", emptyList())
        if (batch.rows.length() == 0) return prior
        val text = listOf(prior.currentText, batch.rows.toString()).filter { it.isNotEmpty() }.joinToString("\n\n")
        return prior.withCurrent(text, sources).takeIf { it.text.length <= budget } ?: prior
    }
}

data class AskPlanningStatus(val enabled: Boolean = true, val reason: String? = null, val coverageUntil: String? = null)

// 不截断 JSON 或保留缺少正文的 ref。
internal fun AskContext.withinBudget(budget: Int?): AskContext? {
    if (budget == null || text.length <= budget) return this
    if (currentText.length > budget) return null
    return AskContext(currentText, currentSources, selected, followUp = followUp)
}
