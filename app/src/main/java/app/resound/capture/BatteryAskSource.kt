package app.resound.capture

import app.resound.ask.AskSource
import app.resound.ask.core.*
import app.resound.ask.sources.*
import app.resound.net.Arr
import app.resound.net.Obj
import kotlinx.coroutines.flow.first
import java.util.Locale

internal fun SourceDatabase.battery(): AskSourceProvider {
    val name = "电量与耗电"
    val sampleGap = CaptureTuning.BATTERY_MS * 2
    // 只在相邻采样都在充电且采样连续时累计，边界处可使用窗口外的一个采样点。
    val sql = """SELECT b.id,b.at,b.percent,b.charging,n.at,n.charging,0 FROM battery b
        LEFT JOIN battery n ON n.id=(SELECT id FROM battery WHERE at>b.at ORDER BY at,id LIMIT 1)
        WHERE b.at>=?1-$sampleGap AND b.at<?2 AND (b.at>=?1 OR
            (b.charging=1 AND n.charging=1 AND n.at>?1 AND n.at-b.at<=$sampleGap))
        UNION ALL SELECT id,at,NULL,charging,NULL,NULL,1 FROM app_power WHERE at>=?1 AND at<?2
        ORDER BY 2 DESC,1 DESC"""
    val info = AskSourceInfo("battery", name, "提供整机电量变化、充电采样时段和涛声自身的耗电估算",
        setOf("battery","app_power"), "at", "index_battery_at", setOf("battery_sample","power_sample"))
    fun state(value: Int?) = when (value) { 1 -> "充电中"; 0 -> "未充电"; else -> "充电状态未知" }
    val visit: Visit = { range, accept ->
        val from = range.start(zone)
        val until = range.end(zone)
        scan(sql, arrayOf(from,until)) { c ->
            val at = c.getLong(1)
            val power = c.getInt(6) == 1
            val level = if (at >= from && !c.isNull(2)) c.getInt(2) else null
            val charging = if (c.isNull(3)) null else c.getInt(3)
            val fields = Obj().put("percent",level)
            val chargeEnd = c.getLong(4)
            if (charging == 1 && c.getInt(5) == 1 && chargeEnd - at in 1..sampleGap) {
                fields.put("chargeFrom",maxOf(at,from)).put("chargeTo",minOf(chargeEnd,until))
            }
            val title = if (power) "涛声耗电采样" else "电量采样"
            val quote = if (power) "涛声自身的耗电估算采样，${state(charging)}"
                else listOfNotNull(level?.let { "电量 $it%" },state(charging)).joinToString("，")
            accept(Observation(AskSource(if (power) "power_sample" else "battery_sample", c.getLong(0), at, title, quote), fields = fields))
        }
    }
    val records = RecordSource(info, zone, { null }, {
        listOfNotNull(maximum("battery","at"), maximum("app_power","at")).maxOrNull()
    }, visit)
    return object : AskSourceProvider by records {
        override suspend fun stats(range: AskRange): AskPage {
            var count = 0
            var latest: AskSource? = null
            var firstLevel: Int? = null
            var lastLevel: Int? = null
            var chargingMs = 0L
            val periods = Arr()
            var periodStart: Long? = null
            var periodEnd = 0L
            var truncated = false
            fun flush() {
                val start = periodStart ?: return
                chargingMs += periodEnd - start
                if (periods.length() < 12) periods.put(Obj().put("from",time(start)).put("to",time(periodEnd)))
                else truncated = true
            }
            visit(range) { row ->
                count++
                if (latest == null) latest = row.record
                val f = row.fields
                if (!f.isNull("percent")) {
                    firstLevel = f.getInt("percent")
                    if (lastLevel == null) lastLevel = firstLevel
                }
                if (f.has("chargeFrom")) {
                    val start = f.getLong("chargeFrom")
                    val end = f.getLong("chargeTo")
                    if (periodStart == null || end < periodStart!!) {
                        flush()
                        periodEnd = end
                    }
                    periodStart = start
                }
                true
            }
            flush()
            val ref = latest ?: return AskPage(emptyList())
            val start = range.start(zone)
            val end = range.end(zone)
            val rate = AppPowerModel.perHour(db.capture().appPowerSamples(start,end).first(),start,end)
            val delta = firstLevel?.let { lastLevel!! - it }
            val fields = Obj().put("count",count).put("firstPercent",firstLevel).put("lastPercent",lastLevel)
                .put("changePercentagePoints",delta).put("chargingMs",chargingMs).put("chargingPeriods",periods)
                .put("ownPercentPerHour",rate?.toDouble()).put("appRankingAvailable",false)
            val quote = buildString {
                if (delta != null) append("电量 ${firstLevel}% 至 ${lastLevel}%，")
                append("连续充电采样合计 ${chargingMs / 60000} 分钟。")
                append(rate?.let { String.format(Locale.ROOT,"涛声自身估算 %.2f%%/小时。",it) } ?: "自身有效耗电样本不足。")
                append("未记录其他应用耗电，无法排名。")
            }
            return AskPage(listOf(AskRecord(ref.copy(quote = quote),fields)),truncated)
        }

        override suspend fun daySummary(day: kotlinx.datetime.LocalDate) =
            stats(AskRange(day.toString(),day.toString())).records.firstOrNull()
    }
}
