package app.resound.capture

import app.resound.ask.AskSource
import app.resound.ask.core.*
import app.resound.ask.sources.*
import app.resound.net.Arr
import app.resound.net.Obj
import kotlinx.coroutines.flow.first
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale

private data class BatteryPeriod(
    val id: Long, val start: Long, var end: Long, val first: Int, var last: Int,
    val charging: Boolean = false, val firstSample: Long = start, var lastSample: Long = end,
)
private data class BatteryWindow(
    val charges: MutableList<BatteryPeriod> = mutableListOf(),
    val hours: MutableMap<Long,BatteryPeriod> = linkedMapOf(),
)

internal fun SourceDatabase.battery(): AskSourceProvider {
    val sampleGap = CaptureTuning.BATTERY_MS * 2
    val localZone = ZoneId.of(zone.id)
    // 窗口两侧各取一个相邻采样，以便在跨日、长间隔和相同时间戳处保持同一分段。
    val sql = """SELECT id,at,percent,charging FROM (
        SELECT * FROM (SELECT id,at,percent,charging FROM battery WHERE at<?1 ORDER BY at DESC,id DESC LIMIT 1)
        UNION ALL SELECT id,at,percent,charging FROM battery WHERE at>=?1 AND at<?2
        UNION ALL SELECT * FROM (SELECT id,at,percent,charging FROM battery WHERE at>=?2 ORDER BY at,id LIMIT 1)
        ) ORDER BY at,id"""
    val info = AskSourceInfo("battery", "电量与耗电", "整机电量变化、由插电状态或电量上升推断的充电时段和涛声自身的耗电估算；没有其他 App 的耗电数据",
        setOf("battery","app_power"), "at", "index_battery_at", CollectionMode.Continuous, setOf("battery_sample","battery_charge","power_sample"))
    suspend fun window(range: AskRange): BatteryWindow {
        val from = range.start(zone)
        val until = range.end(zone)
        val result = BatteryWindow()
        var previous: BatteryPeriod? = null
        fun charge(left: BatteryPeriod, right: BatteryPeriod) {
            if (left.start >= until || right.start < from || right.start == from && left.start < from) return
            val start = maxOf(left.start, from)
            val stop = minOf(right.start, until)
            val last = result.charges.lastOrNull()
            if (last != null && last.lastSample == left.start) {
                last.end = stop
                last.lastSample = right.start
                last.last = right.first
            } else result.charges += BatteryPeriod(left.id,start,stop,left.first,right.first,
                charging = true,firstSample = left.start,lastSample = right.start)
        }
        scan(sql, arrayOf(from,until)) { c ->
            val id = c.getLong(0)
            val at = c.getLong(1)
            val level = c.getInt(2)
            val sample = BatteryPeriod(id,at,at,level,level,charging = c.getInt(3) == 1)
            if (at >= from && at < until) {
                val hour = Instant.ofEpochMilli(at).atZone(localZone).truncatedTo(ChronoUnit.HOURS).toInstant().toEpochMilli()
                val trend = result.hours.getOrPut(hour) { BatteryPeriod(id,at,at,level,level) }
                trend.end = at
                trend.lastSample = at
                trend.last = level
            }
            previous?.let { left ->
                if (level > left.first || left.charging && sample.charging && at - left.start <= sampleGap)
                    charge(left, sample)
            }
            // 只有一次插电观测时保留这个时刻，无法推断拔线时间。
            if (sample.charging) charge(sample, sample)
            previous = sample
            true
        }
        return result
    }
    fun record(period: BatteryPeriod, title: String): Observation {
        val fields = Obj().put("startMillis",period.start).put("endMillis",period.end)
            .put("firstPercent",period.first).put("lastPercent",period.last)
        val clipped = period.firstSample != period.start || period.lastSample != period.end
        if (clipped) fields.put("sampleFrom",time(period.firstSample)).put("sampleTo",time(period.lastSample))
        val label = if (clipped) "相邻采样电量 " else ""
        val quote = "$title：${time(period.start)} 至 ${time(period.end)}，$label${period.first}% 至 ${period.last}%"
        return Observation(AskSource(if (period.charging) "battery_charge" else "battery_sample",period.id,period.firstSample,title,quote),fields = fields)
    }
    val records = RecordSource(info,zone,{ null },{
        listOfNotNull(maximum("battery","at"), maximum("app_power","at")).maxOrNull()
    }, listRows = { PeriodList { it.record.kind == "battery_charge" } }) { range, accept ->
        val data = window(range)
        val periods = interleave(listOf(data.charges.asReversed(),data.hours.values.reversed()))
        for (period in periods) {
            val title = if (period.charging) "充电段" else "小时电量走势"
            if (!accept(record(period,title))) break
        }
    }
    return object : AskSourceProvider by records {
        override suspend fun stats(range: AskRange, filters: Obj): AskPage {
            val data = window(range)
            val start = range.start(zone)
            val end = range.end(zone)
            val samples = db.capture().appPowerSamples(start,end).first()
            val latest = data.hours.values.lastOrNull() ?: data.charges.lastOrNull()
            val ref = latest?.let { record(it,"电量与耗电").record } ?: samples.lastOrNull { it.at >= start && it.at < end }?.let {
                AskSource("power_sample",it.id,it.at,"电量与耗电","")
            } ?: return AskPage(emptyList())
            val rate = AppPowerModel.perHour(samples,start,end)
            val chargingMs = data.charges.sumOf { it.end - it.start }
            val periods = Arr(data.charges.asReversed().evenlySpaced(12) { it.start }.map { record(it,"充电段").fields })
            val first = data.hours.values.firstOrNull()?.first
            val last = data.hours.values.lastOrNull()?.last
            val fields = Obj().put("count",data.hours.size + data.charges.size).put("firstPercent",first).put("lastPercent",last)
                .put("changePercentagePoints",first?.let { last!! - it }).put("chargeCount",data.charges.size).put("chargingMs",chargingMs).put("chargingPeriods",periods)
                .put("ownPercentPerHour",rate?.toDouble()).put("appRankingAvailable",false)
            val quote = buildString {
                if (first != null) append("电量 ${first}% 至 ${last}%，")
                append("充电采样覆盖约 ${chargingMs / 60000} 分钟。")
                append(rate?.let { String.format(Locale.ROOT,"涛声自身估算 %.2f%%/小时。",it) } ?: "自身有效耗电样本不足。")
                append("未记录其他应用耗电，无法排名。")
            }
            return AskPage(listOf(AskRecord(ref.copy(quote = quote),fields)),data.charges.size > periods.length())
        }
        override suspend fun daySummary(day: kotlinx.datetime.LocalDate) =
            stats(AskRange(day.toString(),day.toString())).records.firstOrNull()
    }
}
