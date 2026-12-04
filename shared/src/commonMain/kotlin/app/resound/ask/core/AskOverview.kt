package app.resound.ask.core

import app.resound.ask.AskSource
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
    val status = providers.associateWith { it.status() }
    for ((provider, state) in status) if (!state.enabled) {
        batch.add(MissingEvidence(provider.info.id, requireNotNull(state.reason)).row(), 0)
    }
    val periods = mutableListOf<Pair<LocalDate, LocalDate>>()
    var day = floor
    while (day <= last) {
        val end = minOf(last, if (weekly) day.plus(6, DateTimeUnit.DAY) else day)
        if (parsed.windows.any { it.from.date <= end && it.to.date >= day }) periods += day to end
        day = end.plus(1, DateTimeUnit.DAY)
    }
    val enabled = providers.filter { it.includeInOverview && status.getValue(it).enabled }
    for ((index, period) in periods.withIndex()) {
        val (start, end) = period
        val summaries = enabled.mapNotNull { provider ->
            val row = if (weekly) provider.stats(AskRange(start.toString(), end.toString())).records.firstOrNull()
                else provider.daySummary(start)
            row?.let { provider.info.id to it.source }
        }
        if (summaries.isEmpty()) continue
        val group = Obj().put("time", if (weekly) "$start 至 $end" else start.toString())
        val available = (minOf(budget, 3600) - batch.rows.toString().length - 1) / (periods.size - index)
        val excerpt = ((available - group.toString().length) / summaries.size - 28).coerceIn(12, 160)
        val refs = mutableListOf<AskSource>()
        for ((id, full) in summaries) {
            val source = full.copy(quote = full.quote.take(excerpt))
            val prior = sources.indexOf(source)
            val ref = if (prior >= 0) prior + 1 else sources.size + refs.size + 1
            group.put(id, Obj().put("ref", ref).put("quote", source.quote))
            if (group.toString().length > available) {
                group.remove(id)
                group.put("truncated", true)
                break
            }
            if (prior < 0) refs += source
        }
        if (batch.add(group, 0)) sources += refs
    }
    return if (batch.rows.length() > 0) batch.rows.toString() else ""
}
