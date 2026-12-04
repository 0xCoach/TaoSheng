package app.resound.location

import app.resound.ask.AskSource
import app.resound.ask.core.*
import app.resound.ask.sources.*
import app.resound.data.readSql
import app.resound.net.Arr
import app.resound.net.Obj
import java.time.LocalDate
import app.resound.context.PlaceAt

internal fun SourceDatabase.footprints(access: () -> MissingReason?, stays: suspend (Long, Long) -> List<PlaceAt>): AskSourceProvider {
    val info = AskSourceInfo("footprints", "足迹", "到过的地点、到达和离开时间、停留时长", setOf("location_points", "location_places"),
        "at", "index_location_points_at",CollectionMode.Continuous, setOf("stay"))
    return RecordSource(info, zone, access, { maximum("location_points", "at") }, groupCountField = "placeCount", listRows = { PlaceList() }) { range, accept ->
        val first = range.start(zone)
        val until = range.end(zone)
        // 两端独立走时间索引，空日期区间无需聚类。
        val bounds = db.readSql("""SELECT (SELECT MIN(at) FROM location_points WHERE at>=?1 AND at<?2),
            (SELECT MAX(at) FROM location_points WHERE at>=?1 AND at<?2)""",
            arrayOf(if (range.from == null) first else AskTime.timestamp(range.from!!.take(10),false,zone),
                if (range.to == null) until else AskTime.timestamp(range.to!!.take(10),true,zone))) { c ->
            if (c.step() && !c.isNull(0)) LocalDate.parse(time(c.getLong(0)).take(10)) to LocalDate.parse(time(c.getLong(1)).take(10)) else null
        }
        if (bounds != null) {
            var day = bounds.second
            var more = true
            while (more && day >= bounds.first) {
                val start = AskTime.timestamp(day.toString(), false, zone)
                val end = AskTime.timestamp(day.toString(), true, zone)
                for (stay in stays(start, end).asReversed()) {
                    val duration = minOf(stay.end, until) - maxOf(stay.start, first)
                    if (duration <= 0) continue
                    val label = stay.name + if (stay.home) "（家）" else ""
                    val quote = "${time(stay.start)} 到达，${time(stay.end)} 离开，区间内停留 ${duration / 60000} 分钟，$label"
                    more = accept(Observation(AskSource("stay", stay.start, stay.start, label, quote), stay.name, duration,
                        fields = Obj().put("arrival",time(stay.start)).put("departure",time(stay.end))
                            .put("durationMs",duration).put("home",stay.home).put("companyLabel",stay.name == "公司")))
                    if (!more) break
                }
                day = day.minusDays(1)
            }
        }
    }
}

private class PlaceList : DetailList {
    private data class Visits(val dates: MutableSet<String> = linkedSetOf(), var count: Int = 0)
    private val visits = linkedMapOf<String,Visits>()
    override fun add(row: Observation) {
        val place = visits.getOrPut(row.group) { Visits() }
        place.dates += row.fields.getString("arrival").take(10)
        place.count++
    }
    override fun rows() = visits.map { (name, visits) ->
        AskListEntry(Obj().put("place",name).put("dates",Arr(visits.dates.toList())).put("count",visits.count))
    }
}
