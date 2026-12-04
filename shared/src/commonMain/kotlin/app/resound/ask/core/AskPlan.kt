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
        params = mapOf("maxToolCalls" to 3, "maxSupplementRounds" to 1, "historyTurns" to 12,
            "evidenceChars" to AskPrefetchCore.MATERIAL_BUDGET, "maxItemsPerSource" to AskPrefetchCore.WIDE_LIMIT),
        switches = mapOf("strategy" to JsonPrimitive("prefetch")),
    )
}

internal data class PlannedSource(val type: String, val words: List<String>, val filters: Obj)
internal data class AskPlan(val needsLookup: Boolean, val followUp: Boolean, val ranges: List<Obj>, val sources: List<PlannedSource>) {
    companion object {
        private val fence = Regex("\\A```(?:json)?[ \\t]*\\r?\\n([\\s\\S]+)\\r?\\n```\\z", RegexOption.IGNORE_CASE)

        fun parse(reply: AskReply, zone: TimeZone, ids: Set<String>, catalog: AskSourceCatalog?,
            dropped: (String, String) -> Unit): AskPlan? = try {
            require(reply.calls.isEmpty())
            val text = reply.content.trim()
            val obj = Json.parseToJsonElement(fence.matchEntire(text)?.groupValues?.get(1) ?: text).jsonObject
            require(obj.keys == setOf("needsLookup", "followUp", "ranges", "sources"))
            fun flag(key: String) = obj.getValue(key).jsonPrimitive.let { require(!it.isString); it.boolean }
            val ranges = obj.getValue("ranges").jsonArray.map { value ->
                val range = value.jsonObject
                require(range.keys == setOf("from", "to"))
                val from = range.getValue("from").jsonPrimitive.content
                val to = range.getValue("to").jsonPrimitive.content
                require(from.length == 16 && to.length == 16 &&
                    AskTime.timestamp(from, false, zone) < AskTime.timestamp(to, true, zone))
                Obj().put("from", from).put("to", to)
            }
            val needsLookup = flag("needsLookup")
            val sourceField = obj.getValue("sources")
            val sourceRows = if (!needsLookup && sourceField is JsonObject && sourceField.isEmpty()) emptyList()
                else sourceField.jsonArray
            val sources = sourceRows.map { value ->
                val source = value.jsonObject
                require(source.keys.all { it in setOf("type","keywords","synonyms","filters") })
                val id = source.getValue("type").jsonPrimitive.content.also { require(it in ids) }
                val declared = catalog?.provider(id)?.info?.filters.orEmpty()
                val filters = Obj()
                if ("filters" in source) {
                    val supplied = Obj(source.getValue("filters").jsonObject.toString())
                    for (key in supplied.keys()) {
                        if (declared.any { it.name == key && it.accepts(supplied.opt(key)) }) filters.put(key,supplied.get(key))
                        else dropped(id,key)
                    }
                }
                val words = listOf("keywords", "synonyms").flatMap { key ->
                    source[key]?.jsonArray.orEmpty().map {
                        it.jsonPrimitive.run { require(isString && content.isNotBlank()); content.trim() }
                    }
                }
                PlannedSource(id, words.map { it.take(80) }.distinct().take(8),filters)
            }
            require(sources.distinctBy { it.type }.size == sources.size)
            AskPlan(needsLookup, flag("followUp"), ranges, sources)
        } catch (_: IllegalArgumentException) { null }
          catch (_: NoSuchElementException) { null }
    }
}

/** 每次作答单独计数，补查沿用首轮已经分配的出处和预算。 */
internal class AskPlanExecution(
    private val reader: AskPrefetchCore, private val settings: StrategyValues,
    private val dropped: (String,String) -> Unit = { _,_ -> },
    private val modelCall: suspend (String) -> AskReply,
) {
    private val counts = mutableMapOf<String, Int>()
    private val statuses = mutableMapOf<String, AskPlanningStatus>()
    private var sentOverview = false
    private val today = reader.today()
    val answerPrompt = prompt("answer")
    private fun prompt(key: String) = settings.prompts.getValue(key).replace("{{TODAY}}", today.toString()).replace("{{SOURCES}}", reader.description)
    private fun calendar(question: String) = AskQuestionTime.parse(question, today).windows.map { it.filters() }

    suspend fun plan(question: String, history: List<AskMessage>, gap: AskEvidenceRequest? = null, includeStatus: Boolean = true): AskPlan? {
        val questions = history.filter { it.role == AskRole.User }.map { it.text.take(4000) }
        val currentRanges = calendar(question)
        val previousRanges = questions.lastOrNull()?.let(::calendar).orEmpty()
        val input = Obj().put("today", today.toString()).put("timezone", reader.zone.id)
            .put("questions", Arr(questions))
            .put("question", question)
            .put("calendarRanges", Arr(currentRanges))
            .put("previousCalendarRanges", Arr(previousRanges))
        val catalog = Obj()
        for (type in reader.sources) {
            if (!includeStatus) {
                catalog.put(type.name, Obj().put("description", reader.catalog?.provider(type.name)?.info?.planningDescription))
                continue
            }
            val status = statuses.getOrPut(type.name) { reader.planningStatus(type) }
            catalog.put(type.name, Obj().put("enabled", status.enabled)
                .put("description", reader.catalog?.provider(type.name)?.info?.planningDescription)
                .put("reason", status.reason ?: Obj.NULL).put("coverageUntil", status.coverageUntil ?: Obj.NULL))
        }
        input.put("sources", catalog)
        gap?.let { input.put("missing", it.missing).put("keywords", Arr(it.keywords)) }
        val messages = Arr().put(Obj().put("role", "system").put("content", prompt("plan")))
            .put(Obj().put("role", "user").put("content", input.toString()))
        val reply = try { modelCall(messages.toString()) } catch (e: NetLlmException) {
            if (e.type == NetLlmError.Format && !e.truncated) return null
            throw e
        }
        var filtered = false
        val parsed = AskPlan.parse(reply, reader.zone, reader.sources.map { it.name }.toSet(),reader.catalog) { source,key ->
            filtered = true
            dropped(source,key)
        } ?: return null
        if (filtered) reply.diagnostics?.parsed(parsed.sources.size,parsed.sources.isEmpty(),true,null)
        val followUp = parsed.followUp && questions.isNotEmpty()
        val ranges = currentRanges.ifEmpty { parsed.ranges.ifEmpty { if (followUp) previousRanges else emptyList() } }
        return parsed.copy(followUp = followUp, ranges = ranges)
    }

    suspend fun collect(plan: AskPlan, question: String, input: AskContext?): AskContext {
        val budget = settings.params.getValue("evidenceChars")
        val base = input?.withinBudget(budget)
        val sources = base?.currentSources.orEmpty().toMutableList()
        // 增加本轮出处可能让上轮 ref 编号增长，最后按实际序列化长度再核实。
        val available = budget - (base?.text?.length ?: 0) - 2
        val overview = if (sentOverview || plan.sources.any { it.filters.length() > 0 }) "" else reader.catalog?.overview(AskQuestionTime.parse(question,today), available / 3, sources).orEmpty()
        sentOverview = true
        val batch = EvidenceBatch(available - overview.length - 2)
        val filters = plan.ranges
        for (entry in plan.sources) {
            if (entry.type != AskDataSource.screen.name && statuses.getOrPut(entry.type) {
                    reader.planningStatus(reader.sources.first { it.name == entry.type })
                }.enabled == false) {
                batch.missing += MissingEvidence(entry.type, MissingReason.entries.find { it.name == statuses[entry.type]?.reason } ?: MissingReason.disabled)
                continue
            }
            val used = counts.getOrElse(entry.type) { 0 }
            val limit = settings.params.getValue("maxItemsPerSource") - used
            if (limit <= 0) continue
            val query = EvidenceQuery((listOf(question) + entry.words).joinToString(" "), filters.ifEmpty { listOf(Obj()) },
                entry.words, filters.ifEmpty { listOf(Obj().put("from", today.toString()).put("to", today.toString())) },
                limit, reader.zone, reader.matchesScreenApp, sourceFilters = entry.filters.withMarkingTime(question, filters.isNotEmpty()), planned = true, useCatalog = reader.catalog != null)
            val before = sources.size
            // 选中来源的区间统计独立于明细页数；宽范围时也能给出可核对的数字。
            val provider = reader.catalog?.provider(entry.type)
            if (provider != null && entry.filters.length() == 0 && filters.isNotEmpty() && provider.status().enabled && entry.type != "screen") {
                for (filter in filters.take(8)) {
                    val range = AskRange(filter.opt("from") as? String, filter.opt("to") as? String)
                    val statistic = provider.stats(range).records.firstOrNull() ?: continue
                    val ref = sources.indexOf(statistic.source)
                    if (ref < 0 && sources.size - before >= limit) break
                    val row = evidenceRow(statistic.source, if (ref < 0) sources.size+1 else ref+1,
                        listOfNotNull(range.from,range.to).joinToString(" 至 ")).put("stats",statistic.fields)
                    if (batch.add(row) && ref < 0) sources += statistic.source
                }
            }
            reader.sources.first { it.name == entry.type }.appendEvidence(reader.evidenceSearch, query.copy(limit = limit - (sources.size-before)), sources, batch, compact = true)
            counts[entry.type] = used + sources.size - before
        }
        batch.missing.forEach { batch.add(it.row(), reserve = 0) }
        val prior = base ?: AskContext("", emptyList())
        if (batch.rows.length() == 0 && overview.isEmpty()) return prior
        val text = listOf(overview, prior.currentText, batch.rows.toString()).filter { it.isNotEmpty() }.joinToString("\n\n")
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
