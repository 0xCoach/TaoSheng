package app.resound.night

import app.resound.ask.AskSource
import app.resound.ask.core.*
import app.resound.ask.sources.*
import app.resound.data.readSql
import app.resound.net.Obj
import app.resound.net.Arr
import java.time.LocalDateTime
import java.time.LocalDate
import java.time.LocalTime
import java.time.temporal.ChronoUnit
import kotlin.math.roundToLong
import org.json.JSONObject

internal fun SourceDatabase.sleep(access: () -> MissingReason?): AskSourceProvider {
    val info = AskSourceInfo("sleep","睡眠","每晚的入睡、起床时间和时长，夜里的鼾声、梦话等声音，记梦和睡眠周报；一晚记在醒来那天",
        setOf("nights","night_events","night_dreams","night_weeks","night_tag_links","night_tags"),"start","index_nights_start",CollectionMode.Continuous, setOf("night","night_event","night_week","dream"))
    val visit: Visit = { range, accept ->
        // 计划与预查将完整自然日展开为首尾分钟。
        fun dayBound(value: String?, edge: String) = value == null || value.length == 10 || value.endsWith(edge)
        val byDate = dayBound(range.from," 00:00") && dayBound(range.to," 23:59")
        val args: Array<out Any?> = if (byDate) arrayOf(range.from?.take(10) ?: "", range.to?.take(10) ?: "9999-12-31")
            else arrayOf(range.start(zone), range.end(zone))
        val dates = "n.date BETWEEN ?1 AND ?2"
        fun childWindow(table: String, start: String, end: String) = if (byDate)
            "nightId IN (SELECT n.id FROM nights n WHERE $dates)" else overlap(table,start,end)
        var more = true
        scan("""SELECT n.id,n.start,n.payload,n.date,n.kind,
            (SELECT group_concat(t.name) FROM night_tag_links l JOIN night_tags t ON t.id=l.tagId WHERE l.nightId=n.id AND l.state='on')
            FROM nights n WHERE ${if (byDate) dates else overlap("nights","n.start","n.end")} ORDER BY n.start DESC""", args) { c ->
            val p = JSONObject(c.text(2))
            val times = p.optJSONObject("times")
            val duration = p.optLong("sleepMillis").takeUnless { p.isNull("sleepMillis") }
            val quote = listOfNotNull(times?.let { "入睡 ${time(it.getLong("onset"))}，起床 ${time(it.getLong("wake"))}" },
                duration?.let { "睡眠 ${it / 60000} 分钟" }, p.opt("sentence") as? String, c.text(5)).filter(String::isNotBlank).joinToString("，")
            more = accept(Observation(AskSource("night", c.getLong(0), c.getLong(1), if (c.text(4) == "nap") "小睡" else "睡眠", quote.ifBlank { "记录中" }), duration = duration,
                counts = mapOf("talkCount" to p.optLong("talkCount")),
                fields = Obj().put("date",c.text(3)).put("sleepKind",c.text(4)).put("onset",times?.let { time(it.getLong("onset")) }).put("wake",times?.let { time(it.getLong("wake")) })
                    .put("sleepMs",duration).put("talkCount",p.optInt("talkCount"))))
            more
        }
        if (more) scan("""SELECT id,start,end,kind,payload FROM night_events WHERE ${childWindow("night_events","start","end")}
            AND vetoed=0 ORDER BY start DESC""", args) { c ->
            val p = JSONObject(c.text(4))
            if (p.optString("feedback") != "No") {
                val kind = when (val raw = c.text(3)) {
                    "SleepTalk" -> if (p.optBoolean("mine")) "疑似梦话" else "夜间人声"
                    "Snore" -> "卧室里的疑似鼾声"
                    "Cough" -> "卧室里的疑似咳嗽或清嗓"
                    "Awake" -> "醒来"
                    "Turn" -> "疑似翻身"
                    "Loud" -> "很响的声音"
                    "Gap" -> "记录中断"
                    "Playback" -> "设备播放"
                    "SnoreBreak" -> "鼾声中断"
                    else -> raw
                }
                more = accept(Observation(AskSource("night_event",c.getLong(0),c.getLong(1),kind,
                    "${time(c.getLong(1))} 至 ${time(c.getLong(2))} $kind ${(p.opt("text") as? String).orEmpty()}".take(900)), counts = mapOf(kind to 1L), fields = interval(c.getLong(1),c.getLong(2))))
            }
            more
        }
        if (more) scan("""SELECT id,at,payload FROM night_dreams WHERE ${childWindow("night_dreams","at","until")} ORDER BY at DESC""",args) { c ->
            more = accept(Observation(AskSource("dream", c.getLong(0), c.getLong(1), "记梦", ((JSONObject(c.text(2)).opt("text") as? String) ?: "记梦记录").take(900))))
            more
        }
        if (more) scan("SELECT weekStart,payload FROM night_weeks WHERE weekStart BETWEEN ? AND ? ORDER BY weekStart DESC",
            arrayOf(range.from?.let { LocalDate.parse(it.take(10)).minusDays(6).toString() } ?: "", range.to?.take(10) ?: "9999-12-31")) { c ->
            val at = AskTime.timestamp(c.text(0), false, zone)
            accept(Observation(AskSource("night_week",at,at,"睡眠周报",(JSONObject(c.text(1)).opt("markdown") as? String).orEmpty().take(900))))
        }
    }
    val records = RecordSource(info, zone, access, {
        db.readSql("SELECT MAX(date) FROM nights") { if (it.step()) it.text(0).ifBlank { null } else null }
    }, visit = visit)
    return object : AskSourceProvider by records {
        override suspend fun stats(range: AskRange, filters: Obj): AskPage = sleepStats(visit, range)
        override suspend fun daySummary(day: kotlinx.datetime.LocalDate) =
            stats(AskRange(day.toString(),day.toString())).records.firstOrNull()?.let {
                it.copy(source = it.source.copy(quote = it.source.quote.take(160)))
            }
    }
}

/** 从归属日零点算本地分钟；前一晚的时间是负值，午夜两侧可以直接平均。 */
private class NightMetric {
    var count = 0
    var sum = 0L
    var min = Long.MAX_VALUE
    var max = Long.MIN_VALUE

    fun add(value: Long) {
        count++
        sum += value
        min = minOf(min, value)
        max = maxOf(max, value)
    }

    fun summary(label: String, format: (Long) -> String): String? {
        if (count == 0) return null
        return "$label 平均 ${format((sum.toDouble() / count).roundToLong())}（${format(min)} 至 ${format(max)}）"
    }
}

private suspend fun sleepStats(visit: Visit, range: AskRange): AskPage {
    val onset = NightMetric()
    val wake = NightMetric()
    val duration = NightMetric()
    val events = mutableMapOf<String, Long>()
    val nights = Arr()
    var naps = 0
    var nightCount = 0
    var count = 0
    var talkCount = 0L
    var first: AskSource? = null
    visit(range) { row ->
        if (first == null) first = row.record
        count++
        when (row.record.kind) {
            "night" -> {
                val fields = row.fields
                if (fields.optString("sleepKind") == "nap") {
                    naps++
                    return@visit true
                }
                nightCount++
                if (nights.length() < 8) nights.put(fields)
                val midnight = LocalDate.parse(fields.getString("date")).atStartOfDay()
                for ((key, metric) in listOf("onset" to onset, "wake" to wake)) {
                    (fields.opt(key) as? String)?.let {
                        metric.add(ChronoUnit.MINUTES.between(midnight, LocalDateTime.parse(it.replace(' ', 'T'))))
                    }
                }
                row.duration?.let(duration::add)
                talkCount += fields.getLong("talkCount")
            }
            "night_event" -> events[row.group] = events.getOrDefault(row.group, 0L) + 1
        }
        true
    }
    val ref = first ?: return AskPage(emptyList())
    val fields = Obj().put("count",count).put("nightCount",nightCount).put("napCount",naps).put("nights",nights)
        .put("talkCount",talkCount).put("eventCounts",Obj().apply { events.forEach { (kind,n) -> put(kind,n) } })
    fun clock(minute: Long) = LocalTime.ofSecondOfDay(Math.floorMod(minute,1440L) * 60).toString()
    val summary = buildList {
        add("睡眠 ${nightCount} 晚")
        if (nightCount == 1) {
            val night = nights.getJSONObject(0)
            for ((key,label) in listOf("onset" to "入睡","wake" to "起床"))
                (night.opt(key) as? String)?.let { add("$label $it") }
            if (duration.count > 0) add("睡眠 ${duration.sum / 60000} 分钟")
        } else if (nightCount > 1) {
            addAll(listOfNotNull(onset.summary("入睡",::clock), wake.summary("起床",::clock),
                duration.summary("时长") { "${it / 60000} 分钟" }))
        }
        if (naps > 0) add("小睡 $naps 次")
        events.forEach { (kind,n) -> add("$kind $n 次") }
    }.joinToString("，")
    return AskPage(listOf(AskRecord(ref.copy(quote = summary), fields)), nightCount > nights.length())
}
