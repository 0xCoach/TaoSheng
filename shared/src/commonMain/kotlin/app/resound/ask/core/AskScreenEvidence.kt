package app.resound.ask.core

import app.resound.ask.AskSource
import app.resound.net.Arr
import app.resound.net.Obj
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus

private const val TOP_APPS = 5
private const val SCREEN_BUDGET = 6000

/** apps_during 限十天；月查询按互不重叠的七天区间切片，再汇总工具返回的分钟数。 */
private fun windows(from: String, to: String): List<Obj> = buildList {
    var start = from
    val last = LocalDate.parse(to.take(10))
    while (true) {
        val next = LocalDate.parse(start.take(10)).plus(7, DateTimeUnit.DAY)
        val end = if (next > last) to else next.plus(-1, DateTimeUnit.DAY).toString()
        add(Obj().put("from", start).put("to", end))
        if (next > last) break
        start = next.toString()
    }
}

private data class ScreenSlice(val result: Obj, val sources: List<AskSource>) {
    fun source(row: Obj) = sources[row.getInt("ref") - 1]
}
private data class AppMinutes(val name: String, val source: AskSource, var minutes: Int)

/** 使用工具原来的 ref 找到真实记录，再按本轮实际放入的资料分配引用。 */
internal suspend fun AskDataSource.screenEvidence(
    search: AskSearch, question: String, range: Obj, zone: TimeZone,
    matchesApp: suspend (String, Long, Long) -> Boolean,
    sources: MutableList<AskSource>,
): Arr {
    val from = range.getString("from")
    val to = range.getString("to")
    val startAt = AskTime.timestamp(from, false, zone)
    val until = AskTime.timestamp(to, true, zone)
    val rows = Arr()
    if (AskDataSource.screenHints.none { question.contains(it, ignoreCase = true) } &&
        !matchesApp(question, startAt, until)) return rows

    val period = if (from == to) from else "$from 至 $to"
    var length = 0
    fun add(source: AskSource, time: String, fields: Obj.() -> Unit = {}): Boolean {
        if (source in sources) return true
        val row = evidenceRow(source, sources.size + 1, time).apply(fields)
        val size = row.toString().length + 1
        if (length + size > SCREEN_BUDGET) return false
        length += size
        sources.add(source)
        rows.put(row)
        return true
    }
    fun metadata(title: String, quote: String, at: Long = startAt) = AskSource("screen", at, at, title, quote)

    val slices = mutableListOf<ScreenSlice>()
    for (args in windows(from, to)) {
        val found = mutableListOf<AskSource>()
        val result = execute(search, args, found)
        val notice = result.opt("notice") as? String
        if (notice != null) {
            add(metadata("屏幕时间状态", notice), period) {
                put("enabled", false).put("reason", status(result).reason?.name)
            }
            return rows
        }
        slices += ScreenSlice(result, found)
    }
    val totals = mutableMapOf<String, AppMinutes>()
    for (slice in slices) for (row in slice.result.rows("totals")) {
        val total = totals.getOrPut(row.getString("package")) { AppMinutes(row.getString("name"), slice.source(row), 0) }
        total.minutes += row.getInt("minutes")
    }
    val ranked = totals.values.sortedByDescending { it.minutes }
    // 留出被问到的 App，再按时长补齐名额；展示仍按总时长排序。
    val (mentioned, others) = ranked.partition { question.contains(it.name, ignoreCase = true) }
    for (app in (mentioned + others).take(TOP_APPS).sortedByDescending { it.minutes }) {
        val quote = "$period，${app.name}合计约 ${app.minutes} 分钟。"
        add(app.source.copy(title = "${app.name} 使用总时长", quote = quote), period) {
            put("name", app.name).put("minutes", app.minutes)
        }
    }
    if (ranked.isNotEmpty()) {
        val minutes = ranked.sumOf { it.minutes }
        add(metadata("手机使用总时长", "$period，已记录的 App 使用时长合计约 $minutes 分钟。"), period)
    }

    val current = status(slices.last().result)
    val coverage = current.coverageUntil
    val coverageText = coverage?.let { "数据记录到 $it。" } ?: "暂无采集截止时间。"
    add(metadata("屏幕时间覆盖范围", "$period，$coverageText"), period) {
        put("coverageUntil", coverage ?: Obj.NULL).put("enabled", current.enabled).put("reason", current.reason?.name)
    }

    var omitted = false
    for (slice in slices) for (gap in slice.result.rows("gaps")) {
        val start = gap.getString("from")
        val end = gap.getString("until")
        val quote = "$start 至 $end，${gap.getString("source")} 记录缺口：${gap.getString("fix")}。"
        if (!add(metadata("数据缺口", quote, AskTime.timestamp(start, false, zone)), start) { put("gap", gap) }) omitted = true
    }
    val details = AskDataSource.timeHints.any { it in question }
    val playback = listOf("播放", "听了什么").any { it in question }
    for (slice in slices) {
        if (details) for (row in slice.result.rows("sessions")) {
            if (!add(slice.source(row), row.getString("start")) { put("end", row.getString("end")) }) omitted = true
        }
        if (playback) for (row in slice.result.rows("devicePlayback")) {
            val source = slice.source(row)
            val quote = "设备播放：${row.getString("name")} " + listOfNotNull(row.opt("title") as? String, row.opt("subtitle") as? String).joinToString(" ")
            if (!add(source.copy(quote = quote), if (details) row.getString("start") else period)) omitted = true
        }
        if ((details || playback) && slice.result.optBoolean("truncated")) omitted = true
    }
    if (omitted && rows.length() > 0) rows.put(Obj().put("notice", "部分缺口或明细未列出。"))
    return rows
}
