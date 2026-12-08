package app.resound.push

import app.resound.platform.SharedJson

import org.json.JSONArray
import org.json.JSONObject
import java.time.ZonedDateTime

internal object Subscriptions {
    fun migrate(topics: Set<PushTopic>, lines: Boolean) = SubscriptionRules.migrate(topics, lines)
    fun topics(s: PushSubscription) = SubscriptionRules.topics(s)
    fun tighten(s: PushSubscription, c: PushCapabilities) = SubscriptionRules.tighten(s, c)
    fun json(s: PushSubscription, includeLegacyContent: Boolean = false) = JSONObject(SubscriptionJson.encode(s, includeLegacyContent).toString())
    fun read(j: JSONObject, kind: PushKind? = null, legacySleep: Boolean = false) =
        SubscriptionJson.read(SharedJson.parseToJsonElement(j.toString()) as kotlinx.serialization.json.JsonObject, kind, legacySleep)
    fun nextSchedule(t: RecordTrigger.Schedule, after: ZonedDateTime): Long =
        SubscriptionRules.nextSchedule(t, after.toInstant().toEpochMilli(), after.zone.id)
    fun changeAt(t: RecordTrigger, last: Long?, now: Long) = SubscriptionRules.changeAt(t, last, now)
}

/** 旧界面仍用 trigger/summaries，新的编辑器直接修改逐项字段。 */
internal fun PushSubscription.fromEditor(previous: PushSubscription?): PushSubscription {
    val newTiming = if (previous == null) recordsTiming != linesTiming || recordsTiming is PushTiming.Yesterday ||
        linesTiming is PushTiming.Yesterday else recordsTiming != previous.recordsTiming || linesTiming != previous.linesTiming
    val newSummaries = if (previous == null) setOf(dailyReview, weeklyReview, skillCards).size > 1
        else dailyReview != previous.dailyReview || weeklyReview != previous.weeklyReview || skillCards != previous.skillCards
    val newUpdate = previous != null && messageUpdate != previous.messageUpdate
    if (legacyTiming && !newTiming && !newSummaries && !newUpdate) return copy(
        recordsTiming = SubscriptionRules.timing(trigger), linesTiming = SubscriptionRules.timing(trigger),
        dailyReview = summaries, weeklyReview = summaries, skillCards = summaries,
        messageUpdate = if (incremental) MessageUpdate.OnlyChanges else MessageUpdate.WholeDay,
    )
    val oldTimingEdited = previous != null && trigger != previous.trigger && !newTiming
    val oldSummariesEdited = previous != null && summaries != previous.summaries && !newSummaries
    val oldUpdateEdited = previous != null && incremental != previous.incremental && !newUpdate
    return copy(
        legacyTiming = false, migratedYesterday = migratedYesterday && !newTiming && !oldTimingEdited,
        recordsTiming = if (oldTimingEdited) SubscriptionRules.timing(trigger) else recordsTiming,
        linesTiming = if (oldTimingEdited) SubscriptionRules.timing(trigger) else linesTiming,
        dailyReview = if (oldSummariesEdited) summaries else dailyReview,
        weeklyReview = if (oldSummariesEdited) summaries else weeklyReview,
        skillCards = if (oldSummariesEdited) summaries else skillCards,
        messageUpdate = if (!oldUpdateEdited) messageUpdate else if (incremental) MessageUpdate.OnlyChanges else MessageUpdate.WholeDay,
    )
}

internal fun JSONArray.strings() = (0 until length()).map { get(it).toString() }
internal fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }
