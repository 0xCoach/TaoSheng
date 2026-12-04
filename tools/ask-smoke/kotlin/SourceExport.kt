package app.resound.smoke

import app.resound.ask.core.AskRange
import kotlinx.datetime.LocalDate as SummaryDate
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate

internal suspend fun SmokeSources.exportSources(days: Int, output: File) {
    require(days > 0)
    val first = date.minusDays(days - 1L)
    val sources = JSONObject()
    for (provider in catalog.providers) {
        val id = provider.info.id
        val state = provider.status()
        suspend fun read(start: LocalDate, end: LocalDate, mode: String): JSONObject {
            val args = AskRange(start.toString(),end.toString()).fields().put("source",id).put("mode",mode)
            return JSONObject(catalog.execute(args, mutableListOf()).toString())
                .put("from",start.toString()).put("to",end.toString())
        }
        val daily = JSONArray()
        var day = first
        while (day <= date) {
            val row = read(day,day,"stats")
            if (provider.includeInOverview) {
                val brief = provider.daySummary(SummaryDate.parse(day.toString()))?.source?.quote
                row.put("daySummary",brief)
            }
            daily.put(row)
            day = day.plusDays(1)
        }
        val weekly = JSONArray()
        day = first
        while (day <= date) {
            val end = minOf(date, day.plusDays(7L - day.dayOfWeek.value))
            weekly.put(read(day,end,"stats"))
            day = end.plusDays(1)
        }
        sources.put(id,JSONObject().put("collectionMode",provider.info.collectionMode.name)
            .put("includeInOverview",provider.includeInOverview)
            .put("status",JSONObject().put("enabled",state.enabled).put("reason",state.reason?.name)
                .put("coverageUntil",state.coverageUntil))
            .put("daily",daily).put("weekly",weekly).put("details",read(date.minusDays(6),date,"details")))
    }
    output.writeText(JSONObject().put("zone",zone.id).put("through",date.toString()).put("days",days)
        .put("sources",sources).toString(2))
}
