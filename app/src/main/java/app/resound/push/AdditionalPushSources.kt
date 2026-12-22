package app.resound.push

import app.resound.AppGraph
import app.resound.data.CaptureDatabase
import app.resound.night.AndroidNight
import app.resound.night.NightRules
import app.resound.night.NightState
import app.resound.night.NightSummary
import app.resound.night.NightThreads
import app.resound.platform.ZoneHistory
import app.resound.skills.SkillCardPush
import app.resound.skills.card
import app.resound.things.ThingAction
import app.resound.topic.TopicStatus
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

internal class AdditionalPushSources(private val database: CaptureDatabase) {
    val journal = AdditionalPushJournal(database)

    suspend fun topic(key: String, zones: ZoneHistory, transform: (app.resound.skills.SkillCardRow) -> app.resound.skills.SkillCardRow = { it }): JSONObject? {
        val topic = database.topics().get(key.toLong())?.topic()?.takeUnless {
            it.status == TopicStatus.Cancelled || it.status == TopicStatus.Scheduled
        } ?: return null
        val event = topic.eventId?.let { database.memory().event(it) }?.takeUnless { it.deleted }
        val row = topic.cardId?.let { database.skills().activeCard(it) }
        val card = row?.let(transform)?.card()
        val title = topic.name?.takeIf(String::isNotBlank) ?: event?.title ?: card?.title ?: topic.kind.title
        val body = if (card != null) SkillCardPush.body(card) else listOfNotNull(event?.summary,
            event?.let { JSONArray(it.pointsJson).strings().joinToString("\n") { point -> "- $point" } })
            .filter(String::isNotBlank).joinToString("\n\n")
        return JSONObject().put("id", topic.id).put("title", title).put("body", body)
            .put("kind", topic.kind.name).put("status", topic.status.name)
            .put("marks", JSONArray(topic.marks.map { JSONObject().put("id", it.id).put("at", it.at).put("time", zones.iso(it.at)) }))
    }

    suspend fun thing(key: String, zones: ZoneHistory): JSONObject? {
        val id = key.toLong()
        val dao = database.things()
        val thing = dao.thing(id) ?: return null
        val latest = dao.latestAccepted(id) ?: return null
        val lastPlace = if (latest.action == ThingAction.TakenAway.name) dao.lastPlace(id) else null
        val location = when (ThingAction.valueOf(latest.action)) {
            ThingAction.Placed -> latest.place.orEmpty()
            ThingAction.Returned -> latest.place ?: "已还回"
            ThingAction.TakenAway -> lastPlace?.let { "带走了，最后在 $it" } ?: "带走了"
            ThingAction.Lent -> "借给 ${latest.who.orEmpty()}" + (latest.place?.let { "，放在 $it" } ?: "")
        }
        return JSONObject().put("id", id).put("name", thing.name).put("location", location)
            .put("lastMentionAt", zones.iso(latest.at))
            .put("sourceAt", if (latest.sourceLineId != null || !latest.sourceText.isNullOrBlank() && latest.origin != "Typed")
                zones.iso(latest.at) else JSONObject.NULL)
    }
}

internal data class SleepPublication(val summary: NightSummary, val markdown: String?)

internal suspend fun readSleepPublication(date: LocalDate, zones: ZoneHistory, full: Boolean): SleepPublication? {
    val owner = if (AppGraph.isNightReady) AppGraph.night as? AndroidNight else null
    val store = owner?.store ?: return null
    val row = store.dao.onDate(date.toString())?.takeIf { it.state == NightState.Ready.name } ?: return null
    val summary = store.summary(row)
    val markdown = if (full) store.detail(row.id)?.let {
        NightThreads.build(it, owner.settings.value.copy(includeInPush = true), zones)?.markdown
    } else null
    return SleepPublication(summary, markdown)
}

internal fun SleepPublication.payload(date: LocalDate, zones: ZoneHistory): JSONObject {
    val time = summary.times
    val body = buildString {
        appendLine("入睡 ${time?.let { zones.clock(it.onset) } ?: "暂无记录"} · 醒来 ${time?.let { zones.clock(it.wake) } ?: "暂无记录"}")
        appendLine("睡了 ${summary.sleepMillis?.let(NightRules::duration) ?: "暂无记录"} · 醒来 ${summary.awakeCount} 次（至少 2 分钟） · 打鼾 ${NightRules.duration(summary.snoreMillis)}")
        summary.sentence?.takeIf(String::isNotBlank)?.let { appendLine(it) }
        if (summary.reasons.isNotEmpty()) appendLine(summary.reasons.joinToString("；"))
    }.trimEnd()
    return JSONObject().put("type", "sleep").put("date", date.toString()).put("id", summary.id)
        .put("onset", time?.let { zones.iso(it.onset) } ?: JSONObject.NULL)
        .put("wake", time?.let { zones.iso(it.wake) } ?: JSONObject.NULL)
        .put("sleepMillis", summary.sleepMillis ?: JSONObject.NULL)
        .put("awakeCount", summary.awakeCount).put("snoreMillis", summary.snoreMillis)
        .put("sentence", summary.sentence ?: JSONObject.NULL).put("reasons", JSONArray(summary.reasons))
        .put("body", body).put("markdown", markdown ?: "## 昨晚\n\n$body")
}
