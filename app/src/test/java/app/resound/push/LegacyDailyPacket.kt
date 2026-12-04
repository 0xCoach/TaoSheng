package app.resound.push

import app.resound.data.ReviewInput
import app.resound.data.TranscriptLineEntity
import app.resound.envsound.EnvSoundPresentation
import app.resound.platform.SharedJson
import app.resound.review.DailyReview
import app.resound.skills.SkillCard
import app.resound.skills.SkillJson
import app.resound.transcribe.VoiceInputMetadata
import kotlinx.datetime.toKotlinLocalDate
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/** 升级前发件箱中的数据包，用于核对传输层兼容性。 */
internal suspend fun legacyDailyPacket(date: LocalDate, generatedAt: Long, markdown: String, review: DailyReview?, input: ReviewInput,
    cards: List<SkillCard>, lines: List<TranscriptLineEntity>?, lineContext: Boolean = true): JSONObject {
    val data = JSONObject()
        .put("review", review?.let { JSONObject().put("brief", it.brief).put("sections", it.pushJson().getJSONArray("sections")) } ?: JSONObject.NULL)
        .put("events", JSONArray(input.events.mapNotNull { e -> localRecord("event", e.id) { JSONObject().put("id", e.id).put("start", e.startAt).put("end", e.endAt)
            .put("title", e.title).put("summary", EnvSoundPresentation.append(e.summary, e.id)).put("scene", e.scene).put("people", JSONArray(e.peopleJson)).put(
                "important", e.important).put("starred", e.starred) } }))
        .put("items", JSONArray(input.items.filter { it.status != "Ignored" }.map { i -> JSONObject().put("id", i.id).put("category", i.category)
            .put("kind", i.kind ?: JSONObject.NULL).put("content", i.content).put("due", i.dueAt ?: i.dueText ?: JSONObject.NULL)
            .put("who", i.who ?: JSONObject.NULL).put("status", i.status) }))
        .put("cards", JSONArray(cards.map { c -> JSONObject().put("skill", c.skillName).put("title", c.title).put("summary", c.summary)
            .put("at", c.at).put("values", SkillJson.values(c.values)) }))
        .apply { if (lines != null) put("lines", JSONArray(lines.map { l -> JSONObject().put("id", l.id).put("at", l.startAt)
            .put("speaker", l.speakerName ?: l.speakerTag ?: "某人").put("text", l.text).apply { VoiceInputMetadata.read(l.voiceInputJson)?.let { put("voice_input",
                VoiceInputMetadata.json(it, lineContext)) } } })) }
    fun element(key: String) = SharedJson.parseToJsonElement(data.get(key).toString())
    return JSONObject(PushBodyRules.dailyMemory(date.toString(), generatedAt, markdown, element("review"),
        element("events") as kotlinx.serialization.json.JsonArray, element("items") as kotlinx.serialization.json.JsonArray,
        element("cards") as kotlinx.serialization.json.JsonArray,
        if (lines == null) null else element("lines") as kotlinx.serialization.json.JsonArray).toString()).put("utcOffset", app.resound.platform.HistoricalZones.history().let { h -> h.offset(h.zonesOn(date.toKotlinLocalDate()).first().from) })
}
