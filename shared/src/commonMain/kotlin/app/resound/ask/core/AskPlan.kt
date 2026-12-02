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
        params = mapOf("maxSupplementRounds" to 1, "historyTurns" to 12,
            "evidenceChars" to AskPrefetchCore.MATERIAL_BUDGET, "maxItemsPerSource" to AskPrefetchCore.WIDE_LIMIT),
        switches = mapOf("strategy" to JsonPrimitive("prefetch")),
    )
}

internal data class PlannedSource(val type: AskDataSource, val words: List<String>)
internal data class AskPlan(val needsLookup: Boolean, val followUp: Boolean, val ranges: List<Obj>, val sources: List<PlannedSource>) {
    companion object {
        private val fence = Regex("\\A```(?:json)?[ \\t]*\\r?\\n([\\s\\S]+)\\r?\\n```\\z", RegexOption.IGNORE_CASE)

        fun parse(reply: AskReply, zone: TimeZone): AskPlan? = try {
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
                require(source.keys == setOf("type", "keywords", "synonyms"))
                val words = listOf("keywords", "synonyms").flatMap { key ->
                    source.getValue(key).jsonArray.map {
                        it.jsonPrimitive.run { require(isString && content.isNotBlank()); content.trim() }
                    }
                }
                PlannedSource(AskDataSource.valueOf(source.getValue("type").jsonPrimitive.content), words.map { it.take(80) }.distinct().take(8))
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
    private val modelCall: suspend (String) -> AskReply,
) {
    private val personalHistory = Regex("(?:我|我们)(?:曾|当时|后来|之前|问|提|说|讲|做|去|见|聊|查|有|发)")
    private val counts = mutableMapOf<AskDataSource, Int>()
    private val statuses = mutableMapOf<AskDataSource, AskPlanningStatus>()
    private val today = reader.today()
    val answerPrompt = prompt("answer")
    private fun prompt(key: String) = settings.prompts.getValue(key).replace("{{TODAY}}", today.toString())
    private fun calendar(question: String) = AskQuestionTime.parse(question, today, planned = true).windows.map { it.filters() }

    private fun morningUntil(range: Obj): String? {
        val from = range.getString("from")
        val date = from.substringBefore(' ')
        return "$date 11:59".takeIf { from == "$date 06:00" && range.getString("to") == "$date 08:59" }
    }

    private fun extendMornings(ranges: List<Obj>, mornings: Set<String>) = ranges.map { range ->
        val until = morningUntil(range)
        if (until != null && until in mornings) Obj(range.toString()).put("to", until) else range
    }

    suspend fun plan(question: String, history: List<AskMessage>, gap: AskEvidenceRequest? = null): AskPlan? {
        val questions = history.filter { it.role == AskRole.User }.map { it.text.take(4000) }
        val currentRanges = calendar(question)
        val previousRanges = questions.lastOrNull()?.let(::calendar).orEmpty()
        val currentMornings = currentRanges.mapNotNull(::morningUntil).toSet()
        val previousMornings = previousRanges.mapNotNull(::morningUntil).toSet()
        val input = Obj().put("today", today.toString()).put("timezone", reader.zone.id)
            .put("questions", Arr(questions))
            .put("question", question)
            .put("calendarRanges", Arr(extendMornings(currentRanges, currentMornings)))
            .put("previousCalendarRanges", Arr(extendMornings(previousRanges, previousMornings)))
        val catalog = Obj()
        for (type in AskDataSource.entries) {
            val status = statuses.getOrPut(type) { reader.status(type) }
            catalog.put(type.name, Obj().put("enabled", status.enabled)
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
        val parsed = AskPlan.parse(reply, reader.zone) ?: return null
        if (gap == null && !parsed.needsLookup && currentRanges.isNotEmpty() && personalHistory.containsMatchIn(question)) {
            val words = AskKeywords.from(listOf(AskQuestionTime.parse(question, today, planned = true).withoutTime))
            return AskPlan(true, false, extendMornings(currentRanges, currentMornings),
                listOf(PlannedSource(AskDataSource.lines, words), PlannedSource(AskDataSource.events, words)))
        }
        val followUp = parsed.followUp && questions.isNotEmpty()
        val mornings = if (followUp) currentMornings + previousMornings else currentMornings
        return parsed.copy(followUp = followUp, ranges = extendMornings(parsed.ranges, mornings))
    }

    suspend fun collect(plan: AskPlan, question: String, input: AskContext?): AskContext {
        val budget = settings.params.getValue("evidenceChars")
        val base = input?.withinBudget(budget)
        val sources = base?.currentSources.orEmpty().toMutableList()
        // 增加本轮出处可能让上轮 ref 编号增长，最后按实际序列化长度再核实。
        val batch = EvidenceBatch(budget - (base?.text?.length ?: 0) - 2)
        val filters = plan.ranges.ifEmpty { calendar(question) }
        for (entry in plan.sources) {
            if (entry.type == AskDataSource.semantic && statuses[entry.type]?.enabled == false) {
                batch.missing += MissingEvidence(entry.type.name, MissingReason.disabled, "语义检索模型尚未就绪。")
                continue
            }
            val used = counts.getOrElse(entry.type) { 0 }
            val limit = settings.params.getValue("maxItemsPerSource") - used
            if (limit <= 0) continue
            val query = EvidenceQuery((listOf(question) + entry.words).joinToString(" "), filters.ifEmpty { listOf(Obj()) },
                entry.words, filters.ifEmpty { listOf(Obj().put("from", today.toString()).put("to", today.toString())) },
                limit, reader.zone, reader.matchesScreenApp, planned = true)
            val before = sources.size
            entry.type.appendEvidence(reader.search, query, sources, batch, compact = true)
            counts[entry.type] = used + sources.size - before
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
