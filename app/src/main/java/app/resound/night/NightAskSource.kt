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
    val info = AskSourceInfo("sleep","睡眠","每晚的入睡、起床时间和时长，夜里的鼾声、梦话等声音，记梦和睡眠周报；一晚用入睡那个晚上的日期，过了零点才睡也算前一晚；最近若干晚截至昨晚，固定日期按晚上查，钟点范围按时间相交",
        setOf("nights","night_events","night_dreams","night_weeks","night_tag_links","night_tags"),"start","index_nights_start",CollectionMode.Continuous, setOf("night","night_event","night_week","dream"))
    suspend fun visit(range: AskRange, weekLookup: Boolean, accept: (Observation) -> Boolean) {
        val byDate = range.nightDates()
        val args: Array<out Any?> = if (byDate) arrayOf(range.from ?: "", range.to ?: "9999-12-31")
            else arrayOf(range.start(zone), range.end(zone))
        // 库里存醒来日；移动查询边界以保留日期索引。小睡仍在发生当天。
        val dates = """((n.date BETWEEN coalesce(date(?1,'+1 day'),?1) AND coalesce(date(?2,'+1 day'),?2) AND n.kind<>'nap')
            OR (n.date BETWEEN ?1 AND ?2 AND n.kind='nap'))"""
        fun childWindow(table: String, start: String, end: String) = if (byDate)
            "nightId IN (SELECT n.id FROM nights n WHERE $dates)" else overlap(table,start,end)
        var more = true
        scan("""SELECT n.id,n.start,n.payload,n.date,n.kind,
            (SELECT group_concat(t.name) FROM night_tag_links l JOIN night_tags t ON t.id=l.tagId WHERE l.nightId=n.id AND l.state='on')
            FROM nights n WHERE ${if (byDate) dates else overlap("nights","n.start","n.end")} ORDER BY n.start DESC""", args) { c ->
            val p = JSONObject(c.text(2))
            val times = p.optJSONObject("times")
            val duration = p.optLong("sleepMillis").takeUnless { p.isNull("sleepMillis") }
            val nap = c.text(4) == "nap"
            val night = if (nap) null else LocalDate.parse(c.text(3)).minusDays(1).toString()
            val quote = listOfNotNull(night?.let { "${it} 晚" }, times?.let { "入睡 ${time(it.getLong("onset"))}，起床 ${time(it.getLong("wake"))}" },
                duration?.let { "睡眠 ${it / 60000} 分钟" }, p.opt("sentence") as? String, c.text(5)).filter(String::isNotBlank).joinToString("，")
            more = accept(Observation(AskSource("night", c.getLong(0), c.getLong(1), if (c.text(4) == "nap") "小睡" else "睡眠", quote.ifBlank { "记录中" }), duration = duration,
                counts = mapOf("talkCount" to p.optLong("talkCount")),
                fields = Obj().put("night",night).put("date",if (nap) c.text(3) else null).put("sleepKind",c.text(4)).put("onset",times?.let { time(it.getLong("onset")) }).put("wake",times?.let { time(it.getLong("wake")) })
                    .put("sleepMs",duration).put("talkCount",p.optInt("talkCount"))))
            more
        }
        val parentNight = "(SELECT date(n.date,'-1 day') FROM nights n WHERE n.id=nightId AND n.kind<>'nap')"
        if (more) scan("""SELECT id,start,end,kind,payload,$parentNight FROM night_events WHERE ${childWindow("night_events","start","end")}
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
                    "${time(c.getLong(1))} 至 ${time(c.getLong(2))} $kind ${(p.opt("text") as? String).orEmpty()}".take(900)), counts = mapOf(kind to 1L), fields = interval(c.getLong(1),c.getLong(2)).put("night",c.text(5).ifBlank { null })))
            }
            more
        }
        if (more) scan("""SELECT id,at,payload,$parentNight FROM night_dreams WHERE ${childWindow("night_dreams","at","until")} ORDER BY at DESC""",args) { c ->
            more = accept(Observation(AskSource("dream", c.getLong(0), c.getLong(1), "记梦", ((JSONObject(c.text(2)).opt("text") as? String) ?: "记梦记录").take(900)),fields = Obj().put("night",c.text(3).ifBlank { null })))
            more
        }
        if (more) visitWeekReports(range,weekLookup,accept)
    }
    fun records(weekLookup: Boolean = false, listNights: Boolean = false, present: MutableSet<String>? = null) = RecordSource(info, zone, access, {
        db.readSql("SELECT max(day) FROM (SELECT date(max(date),'-1 day') day FROM nights WHERE kind='night' UNION ALL SELECT max(date) FROM nights WHERE kind='nap')") { if (it.step()) it.text(0).ifBlank { null } else null }
    }, listRows = if (listNights) ({ RecordList { it.fields.takeIf { fields -> it.record.kind == "night" && fields.has("night") } } }) else null) { range, accept ->
        visit(range, weekLookup) { row ->
            if (present != null && row.record.kind == "night" && row.fields.has("night")) present.add(row.fields.getString("night"))
            accept(row)
        }
    }
    return object : AskSourceProvider by records() {
        override suspend fun query(range: AskRange, keywords: List<String>, limit: Int, filters: Obj): AskPage {
            val present = if (range.nightDates() && (range.from != null || range.to != null)) sortedSetOf<String>() else null
            val page = records(keywords.any { "周报" in it }, present != null, present).query(range,keywords,limit,filters)
            if (present == null) return page
            val calendar = missingCalendar(range,present)
            for (key in calendar.keys()) page.metadata.put(key,calendar.get(key))
            return page
        }
        override suspend fun stats(range: AskRange, filters: Obj): AskPage = sleepStats({ window, accept -> visit(window,false,accept) }, range)
        override suspend fun daySummary(day: kotlinx.datetime.LocalDate) =
            stats(AskRange(day.toString(),day.toString())).records.firstOrNull()?.let {
                it.copy(source = it.source.copy(quote = it.source.quote.take(160)))
            }
    }
}

private suspend fun SourceDatabase.visitWeekReports(range: AskRange, weekLookup: Boolean, accept: (Observation) -> Boolean) {
    // 周报的存储键是该周首个醒来日。只从当前的逐晚记录重建资料。
    val from = range.from?.take(10)?.let(LocalDate::parse)
    val to = range.to?.take(10)?.let(LocalDate::parse)
    val firstKey = from?.plusDays(if (weekLookup) -5 else 1)
    val lastKey = to?.plusDays(if (weekLookup) 1 else -5)
    val weeks = mutableListOf<String>()
    scan("SELECT weekStart FROM night_weeks WHERE weekStart BETWEEN ? AND ? ORDER BY weekStart DESC",
        arrayOf(firstKey?.toString() ?: "",lastKey?.toString() ?: "9999-12-31")) { c ->
        weeks += c.text(0)
        true
    }
    for (key in weeks) {
        val start = LocalDate.parse(key)
        val lines = mutableListOf<String>()
        scan("SELECT date,payload FROM nights WHERE date BETWEEN ? AND ? AND kind='night' ORDER BY date,start",
            arrayOf(key,start.plusDays(6).toString())) { c ->
            val night = LocalDate.parse(c.text(0)).minusDays(1)
            val data = JSONObject(c.text(1))
            val times = data.optJSONObject("times")
            lines += listOfNotNull("$night 晚", times?.let { "入睡 ${time(it.getLong("onset"))}，起床 ${time(it.getLong("wake"))}" },
                data.optLong("sleepMillis").takeUnless { data.isNull("sleepMillis") }?.let { "睡眠 ${it / 60000} 分钟" }).joinToString("，")
            true
        }
        val at = AskTime.timestamp(start.minusDays(1).toString(),false,zone)
        val period = "${start.minusDays(1)} 晚至 ${start.plusDays(5)} 晚"
        if (!accept(Observation(AskSource("night_week",AskTime.timestamp(key,false,zone),at,"睡眠周报",
                (listOf(period) + lines).joinToString("\n"))))) break
    }
}

private fun AskRange.nightDates() = (from == null || from!!.length == 10) && (to == null || to!!.length == 10)

/** 按晚上日期的本地零点展开时间，跨过午夜后数值继续增大。 */
private class NightMetric {
    var count = 0
    var sum = 0L
    private var min = Long.MAX_VALUE
    private var max = Long.MIN_VALUE
    private var minNight = ""
    private var maxNight = ""

    fun add(value: Long, night: String) {
        count++
        sum += value
        if (value < min) {
            min = value
            minNight = night
        }
        if (value > max) {
            max = value
            maxNight = night
        }
    }

    fun fields(low: String, high: String, format: (Long) -> Any): Obj? {
        if (count == 0) return null
        return Obj().put("average",format((sum.toDouble() / count).roundToLong()))
            .put(low,format(min)).put("${low}Night",minNight)
            .put(high,format(max)).put("${high}Night",maxNight)
    }
}

private suspend fun sleepStats(visit: Visit, range: AskRange): AskPage {
    val onset = NightMetric()
    val wake = NightMetric()
    val duration = NightMetric()
    val events = mutableMapOf<String, Long>()
    val nights = Arr()
    val present = sortedSetOf<String>()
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
                val night = fields.getString("night")
                present += night
                val midnight = LocalDate.parse(night).atStartOfDay()
                for ((key, metric) in listOf("onset" to onset, "wake" to wake)) {
                    (fields.opt(key) as? String)?.let {
                        metric.add(ChronoUnit.MINUTES.between(midnight, LocalDateTime.parse(it.replace(' ', 'T'))),night)
                    }
                }
                row.duration?.let { duration.add(it,night) }
                talkCount += fields.getLong("talkCount")
            }
            "night_event" -> events[row.group] = events.getOrDefault(row.group, 0L) + 1
        }
        true
    }
    val calendar = missingCalendar(range,present)
    val ref = first ?: return AskPage(emptyList(),metadata = calendar)
    val fields = calendar.put("count",count).put("nightCount",nightCount).put("napCount",naps).put("nights",nights)
        .put("talkCount",talkCount).put("eventCounts",Obj().apply { events.forEach { (kind,n) -> put(kind,n) } })
    fun clock(minute: Long) = LocalTime.ofSecondOfDay(Math.floorMod(minute,1440L) * 60).toString()
    fields.put("onsetStats",onset.fields("earliestOnset","latestOnset",::clock)).put("wakeStats",wake.fields("earliestWake","latestWake",::clock))
        .put("durationStatsMs",duration.fields("shortest","longest") { it })
    val summary = buildList {
        add("睡眠 ${nightCount} 晚")
        if (nightCount == 1) {
            val night = nights.getJSONObject(0)
            add("${night.getString("night")} 晚")
            for ((key,label) in listOf("onset" to "入睡","wake" to "起床"))
                (night.opt(key) as? String)?.let { add("$label $it") }
            if (duration.count > 0) add("睡眠 ${duration.sum / 60000} 分钟")
        } else if (nightCount > 1) {
            fields.optJSONObject("onsetStats")?.let { add("平均入睡 ${it.getString("average")}") }
            fields.optJSONObject("wakeStats")?.let { add("平均起床 ${it.getString("average")}") }
            if (duration.count > 0) add("平均时长 ${duration.sum / duration.count / 60000} 分钟")
        }
        if (naps > 0) add("小睡 $naps 次")
        events.forEach { (kind,n) -> add("$kind $n 次") }
    }.joinToString("，")
    return AskPage(listOf(AskRecord(ref.copy(quote = summary), fields)), nightCount > nights.length() || calendar.has("missingNightsComplete") && !calendar.getBoolean("missingNightsComplete"))
}

private fun missingCalendar(range: AskRange, present: java.util.SortedSet<String>): Obj {
    val missing = Arr()
    var missingCount = 0
    if (range.nightDates()) {
        val start = (range.from ?: present.firstOrNull())?.let(LocalDate::parse)
        val end = (range.to ?: present.lastOrNull())?.let(LocalDate::parse)
        if (start != null && end != null && start <= end) {
            missingCount = (ChronoUnit.DAYS.between(start,end) + 1 - present.size).toInt()
            var date: LocalDate = start
            while (date <= end && missing.length() < minOf(120,missingCount)) {
                if (date.toString() !in present) missing.put(date.toString())
                date = date.plusDays(1)
            }
        }
    }
    val calendar = Obj()
    if (range.nightDates()) calendar.put("missingNights",missing).put("missingNightCount",missingCount)
        .put("missingNightsComplete",missingCount == missing.length())
    return calendar
}
