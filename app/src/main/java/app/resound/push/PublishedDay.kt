package app.resound.push

import app.resound.platform.ZoneHistory
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId

/** 日内换区甚至越过日界线时，一个日历日可能对应不连续的时间段。
 * 取这些时段的外包区间做索引查询，随后用事件发生时的时区精确归日。 */
internal fun ZoneHistory.documentBounds(date: LocalDate): Pair<Long, Long> {
    val utc = date.atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
    val lo = utc - 18 * 3_600_000L
    val hi = utc + 42 * 3_600_000L
    val edges = listOf(lo) + changes.map { it.from }.filter { it > lo && it < hi } + hi
    val spans = edges.zipWithNext().mapNotNull { (a, b) ->
        val tz = ZoneId.of(zoneAt(a).id)
        val start = maxOf(a, date.atStartOfDay(tz).toInstant().toEpochMilli())
        val end = minOf(b, date.plusDays(1).atStartOfDay(tz).toInstant().toEpochMilli())
        if (start < end) start to end else null
    }
    return if (spans.isEmpty()) utc to utc else spans.first().first to spans.last().second
}

/** 日文档的唯一取数入口。触发器给日期及附加章节，不提供正文或事件数组。 */
internal class PublishedDays(
    private val subscription: PushSubscription,
    private val today: LocalDate,
    private val zones: ZoneHistory,
    private val zone: ZoneId,
    private val readDay: suspend (LocalDate) -> PushSnapshot,
) {
    private val folder = MemoryFolder(today, zone, zones)

    data class Input(val selected: PushSnapshot, val timeline: List<app.resound.data.MemoryEventEntity>)
    private val inputs = mutableMapOf<LocalDate, Input>()
    /** 这一天已经生成完，放掉它的原话和事件。再次用到时重新读。 */
    fun release(date: LocalDate) { inputs.remove(date) }

    suspend fun input(date: LocalDate): Input = inputs.getOrPut(date) {
        val selected = readDay(date).select(subscription.copy(rangeDays = null), null, today, zone)
        Input(selected, selected.documentEvents(subscription).filter { zones.documentDate(it.startAt) == date })
    }

    suspend fun load(date: LocalDate, thread: String? = null, reminders: List<String> = emptyList(), sleep: String? = null): PublishedDay? {
        val (selected, timeline) = input(date)
        val hasDaily = date in folder.dates(selected, subscription)
        val weekly = selected.reviews.filter { it.type != "daily" && it.startDate == date.toString() }
        if (!hasDaily && weekly.isEmpty() && thread == null && sleep == null && reminders.isEmpty()) return null
        val files = folder.render(date, selected, subscription, timeline)
        var markdown = files.getValue(MemoryFolder.dailyPath(date))
        if (thread != null) markdown = replaceDayThread(markdown, thread)
        if (sleep != null) markdown = withSleepSection(markdown, sleep)
        if (reminders.isNotEmpty()) markdown += "\n<!-- resound:reminders -->\n## 提醒\n" + reminders.joinToString("\n") { "- $it" } + "\n"
        val week = if (weekly.isEmpty()) null else folder.weekly(weekly).getValue(MemoryFolder.weekPath(date))
        val records = RecordDelta.selectedRecords(selected, subscription, timeline).filterValues { row ->
            when {
                row.has("startDate") -> row.getString("startDate") == date.toString()
                row.has("date") -> row.getString("date") == date.toString()
                else -> zones.documentDate(row.optLong("start", row.optLong("at"))) == date
            }
        }
        return PublishedDay(date, markdown, files[MemoryFolder.transcriptPath(date)], week, selected, records,
            subscription, zones.offset(zones.documentBounds(date).first))
    }
}

internal data class PublishedDay(
    val date: LocalDate, val markdown: String, val transcript: String?, val weekly: String?,
    val source: PushSnapshot, val records: Map<String, JSONObject>, val subscription: PushSubscription,
    val offset: String,
) {
    val document = listOfNotNull(markdown, weekly).joinToString("\n")
    val body = listOfNotNull(document, transcript).joinToString("\n")

    fun fingerprint() = sha256(body + canonical(JSONObject(records)))

    fun payload(at: Long, ima: Boolean = false): JSONObject {
        val data = JSONObject()
        for ((prefix, key) in listOf("event" to "events", "item" to "items", "card" to "cards", "review" to "reviews", "line" to "lines")) {
            if (prefix != "line" || subscription.lines != LinesMode.Off)
                data.put(key, JSONArray(records.filterKeys { it.startsWith("$prefix:") }.values.toList()))
        }
        data.put("review", data.getJSONArray("reviews").optJSONObject(0) ?: JSONObject.NULL)
        return JSONObject().put("type", "daily_memory").put("version", 1).put("app", "resound").put("date", date)
            .put("generatedAt", at).put("utcOffset", offset).put("data", data)
            .put("markdown", if (ima) "# 每日记忆文档 · $date\n\n" + imaBody(document, transcript)
                 else body.replace(MemoryFolder.UPDATED, MemoryFolder.updatedText(at)))
    }
}
