package app.resound.smoke

import app.resound.ask.core.AskRange
import app.resound.net.Obj
import app.resound.data.readSql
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
            return JSONObject().put("from",start.toString()).put("to",end.toString())
                .put("result",JSONObject(catalog.execute(args, mutableListOf()).toString()))
        }
        val daily = JSONArray()
        var day = first
        while (day <= date) {
            val row = read(day,day,"stats")
            if (provider.includeInOverview) {
                val brief = provider.daySummary(SummaryDate.parse(day.toString()))?.source?.quote
                row.put("daySummary",brief)
            }
            if (id in setOf("sleep","battery","recording","footprints")) {
                val args = AskRange(day.toString(),day.toString()).fields().put("source",id).put("limit",5)
                row.put("details",JSONObject(catalog.execute(args,mutableListOf()).toString()))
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
    // 使用查询工具给出的续页，覆盖整个快照，包括统计日期之前的重点。
    val starred = JSONArray()
    var cursor: String? = null
    val seen = mutableSetOf<Long>()
    do {
        val args = Obj().put("source","events").put("starred_only",true).put("cursor",cursor)
        val page = catalog.execute(args,mutableListOf())
        val rows = page.getJSONArray("results")
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            if (!row.has("ref")) continue
            check(row.getBoolean("starred") && seen.add(row.getLong("id"))) { "重点续页出现重复或非重点记录" }
            starred.put(JSONObject(row.toString()))
        }
        cursor = page.opt("nextCursor") as? String
        if (page.has("total") && cursor == null) check(seen.size.toLong() == page.getLong("total")) { "重点清单缺少续页" }
    } while (cursor != null)
    sources.getJSONObject("events").put("starredDetails",starred)
    val month = date.withDayOfMonth(1)
    val marked = AskRange(month.minusMonths(1).toString(), month.minusDays(1).toString()).fields()
        .put("source", "events").put("mode", "stats").put("starred_only", true).put("time_basis", "marked")
    sources.getJSONObject("events").put("previousMonthMarked", JSONObject(catalog.execute(marked, mutableListOf()).toString()))
    val pending = Obj().put("source", "items").put("status", "Pending").put("category", "待办")
    sources.getJSONObject("items").put("allPendingTodos", JSONObject(catalog.execute(pending, mutableListOf()).toString()))
    suspend fun query(id: String, filters: Obj = Obj()) =
        JSONObject(catalog.execute(Obj().put("source",id).put("filters",filters).put("limit",5),mutableListOf()).toString())
    sources.getJSONObject("people").put("registered",query("people"))
    val contact = db.readSql("""SELECT coalesce(nullif(trim(partyName),''),number) FROM folder_recordings
        WHERE importRecordId IS NOT NULL AND coalesce(nullif(trim(partyName),''),number) IS NOT NULL
        ORDER BY startAt DESC,id DESC LIMIT 1""") { if (it.step()) it.getText(0) else null }
    if (contact != null) sources.getJSONObject("imports").put("contactLookup",
        JSONObject().put("contact",contact).put("result",query("imports",Obj().put("contact",contact))))
    for (id in listOf("events","lines")) sources.getJSONObject(id).put("unknownSpeaker",
        query(id,Obj().put("speaker","__offline_missing_speaker__")))
    val footprint = sources.getJSONObject("footprints").getJSONObject("details").getJSONObject("result")
    val places = footprint.optJSONArray("list") ?: JSONArray()
    // 从本窗口返回的地名派生一个省字写法，用相同窗口验证候选及实际匹配。
    val sample = (0 until places.length()).map { places.getJSONObject(it).getString("place").removeSuffix("（家）") }
        .firstOrNull { it.length >= 3 }
    if (sample != null) {
        val term = sample.removeRange(1,2)
        val args = AskRange(date.minusDays(6).toString(),date.toString()).fields().put("source","events")
            .put("place",term).put("limit",5)
        sources.getJSONObject("events").put("placeLookup",JSONObject().put("term",term)
            .put("result",JSONObject(catalog.execute(args,mutableListOf()).toString())))
    }
    output.writeText(JSONObject().put("zone",zone.id).put("through",date.toString()).put("days",days)
        .put("sources",sources).toString(2))
}
