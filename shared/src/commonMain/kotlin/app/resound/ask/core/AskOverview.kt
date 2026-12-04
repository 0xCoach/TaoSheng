package app.resound.ask.core

import app.resound.ask.AskSource
import app.resound.net.Arr
import app.resound.net.Obj
import kotlinx.datetime.*

/** 与明细共用 ref 空间；周统计查询不逐日加载，超长范围只展示最近八周。 */
internal suspend fun AskSourceCatalog.overview(
    parsed: AskQuestionTime.Parsed, budget: Int, sources: MutableList<AskSource>,
): String {
    if (parsed.windows.isEmpty() || budget < 100) return ""
    val first = parsed.windows.first().from.date
    val last = parsed.windows.last().to.date
    val floor = maxOf(first, last.minus(55, DateTimeUnit.DAY))
    val weekly = first.daysUntil(last) >= 7
    val batch = EvidenceBatch(minOf(budget, 3600))
    if (floor > first) batch.add(Obj().put("notice","概览只列最近八周"))
    val status = providers.filter { it.includeInOverview }.associateWith { it.status() }
    for ((provider, state) in status) if (!state.enabled) {
        batch.add(queryResult(provider.info.id, requireNotNull(state.reason).name), 0)
    }
    val periods = mutableListOf<Pair<LocalDate, LocalDate>>()
    var day = floor
    while (day <= last) {
        val end = minOf(last, if (weekly) day.plus(6, DateTimeUnit.DAY) else day)
        if (parsed.windows.any { it.from.date <= end && it.to.date >= day }) periods += day to end
        day = end.plus(1, DateTimeUnit.DAY)
    }
    val enabled = status.filterValues { it.enabled }.keys
    for ((index, period) in periods.withIndex()) {
        val (start, end) = period
        val summaries = enabled.mapNotNull { provider ->
            val windows = parsed.windows.filter { it.from.date <= end && it.to.date >= start }
            val nightWindow = windows.firstOrNull()?.takeIf { provider.info.id == "sleep" && windows.all { w -> w.rolling && w.wholeNight } }
            val from = nightWindow?.evening(start) ?: start
            val to = nightWindow?.evening(end) ?: end
            val row = if (weekly) provider.stats(AskRange(from.toString(), to.toString())).records.firstOrNull()
                else provider.daySummary(from)
            row?.let { Triple(provider.info.id, it, AskRange(from.toString(),to.toString())) }
        }
        if (summaries.isEmpty()) continue
        val available = (minOf(budget, 3600) - batch.rows.toString().length - 1) / (periods.size - index)
        val rows = summaries.map { (id, record, range) ->
            val detail = Obj().put("start","${range.from} 00:00").put("end","${range.to} 23:59")
                .put("quote", record.source.quote.take(160)).put("ref", sources.size + summaries.size)
            queryResult(id, "found", Arr(listOf(detail)), 1,
                record.fields.takeIf { it.has("count") }?.getLong("count"))
        }
        val details = rows.map { it.getJSONArray("results").getJSONObject(0) }
        val overhead = rows.indices.sumOf { rows[it].toString().length - details[it].toString().length + 1 }
        fitQuotes(details, available - overhead)
        var used = 0
        for ((i, row) in rows.withIndex()) {
            val source = summaries[i].second.source
            val prior = sources.indexOf(source)
            details[i].put("ref", if (prior >= 0) prior + 1 else sources.size + 1)
            used += row.toString().length + 1
            if (used > available || !batch.add(row, 0)) break
            if (prior < 0) sources += source
        }
    }
    return if (batch.rows.length() > 0) batch.rows.toString() else ""
}
