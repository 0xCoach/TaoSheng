package app.resound.things

import app.resound.prompts.BuiltinPromptTemplates
import app.resound.diagnostics.FailureNotes

import app.resound.platform.legacyText
import app.resound.platform.legacyLong
import app.resound.platform.SharedJson
import app.resound.platform.NowMillis
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

object DigestThingRules {
        fun system(template: String, today: String): String = BuiltinPromptTemplates.render("things.digest_system", "THINGS_SYSTEM" to ThingPromptRules.system(template, today))

    fun input(lines: List<ThingLine>, previous: List<ThingLine>, selected: List<Thing>, eligible: Set<Long>): String {
        val data = SharedJson.parseToJsonElement(ThingPromptRules.input(emptyList(), previous, selected)).jsonObject.toMutableMap()
        data.remove("lines")
        data["context"] = JsonArray(data.getValue("context").jsonArray.map { JsonObject(it.jsonObject - "id") })
        data["eligibleLines"] = JsonArray(lines.mapIndexedNotNull { i, l -> (i + 1).takeIf { l.id in eligible }?.let(::JsonPrimitive) })
        return BuiltinPromptTemplates.render("things.digest_user", "DATA" to JsonObject(data).legacyText())
    }
    data class Parsed(val proposals: List<ThingProposalData>, val rejected: Int)
    fun parse(content: String, lines: List<ThingLine>, eligible: Set<Long>, known: Set<Long>, mediaLines: Set<Long>, now: NowMillis): Parsed {
        val root = SharedJson.parseToJsonElement(content.trim().removePrefix("```json").removePrefix("```").removeSuffix("```")).jsonObject
        val array = root["things"] as? JsonArray
        val proposals = mutableListOf<ThingProposalData>()
        var rejected = if (array == null) 1 else 0
        array?.forEach { element ->
            try {
                val value = element.jsonObject.toMutableMap()
                val source = lines.getOrNull(value.getValue("lineId").legacyLong().toInt() - 1) ?: error("invalid source")
                require(source.id in eligible && source.id !in mediaLines)
                value["lineId"] = JsonPrimitive(source.id)
                proposals += ThingPromptRules.parse(buildJsonObject { put("items", JsonArray(listOf(JsonObject(value)))) }.toString(), lines, known, now.now())
            } catch (e: CancellationException) { throw e } catch (caught: Exception) {
                FailureNotes.record("things/DigestThingRules.kt:39", caught)
                rejected++ }
        }
        return Parsed(proposals, rejected)
    }
    fun valid(proposals: List<ThingProposalData>, current: ThingWatchData, revision: Long, live: List<ThingLine>): List<ThingProposalData> {
        val byId = live.associateBy { it.id }
        return if (current.enabled && current.revision == revision) proposals.filter { p ->
            byId[p.row.sourceLineId]?.let { it.text == p.row.sourceText && it.startAt == p.row.at && it.id > current.watermark } == true
        } else emptyList()
    }
    fun duplicate(row: ThingRecordData, existing: ThingRecordData) = existing.sourceLineId == row.sourceLineId &&
        existing.name == row.name && existing.action == row.action && existing.place == row.place && existing.who == row.who
}
