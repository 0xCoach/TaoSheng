package app.resound.capture

import app.resound.ask.AskSource
import app.resound.ask.core.*
import app.resound.ask.sources.*
import app.resound.data.readSql
import app.resound.net.Arr
import app.resound.net.Obj

internal fun SourceDatabase.recordingCoverage(): AskSourceProvider {
    // 对每种状态只取一个相邻时刻，避免诊断日志很多时向前或向后扫完整历史。
    val states = listOf("Paused","Resumed","MicBusy","MicReleased","ServiceStopped","ServiceStarted","Recovered")
    fun boundary(before: Boolean): String {
        val aggregate = if (before) "max" else "min"
        val condition = if (before) "at<?1" else "at>w.at"
        return "(SELECT $aggregate(t) FROM (" + states.joinToString(" UNION ALL ") {
            "SELECT $aggregate(at) t FROM watchdog WHERE type='$it' AND $condition"
        } + "))"
    }
    val interruptions = "'Paused','MicBusy','ServiceStopped'"
    val realSegment = "sourceId NOT IN ('import','voice-input') AND importRecordId IS NULL"
    val sql = """SELECT id,startAt AS start,endAt AS stop,'segment' AS kind,'' AS detail FROM segments INDEXED BY index_segments_startAt
        WHERE $realSegment AND ${overlap("segments","startAt","endAt")}
        UNION ALL SELECT id,intervalStart,at,CASE WHEN running=1 THEN 'running' ELSE 'idle' END,''
        FROM heartbeats WHERE at>=?1 AND at<?2+coalesce((SELECT duration FROM history_bounds WHERE source='heartbeats'),1e25)
        AND intervalStart<?2 AND (at>?1 OR intervalStart>=?1)
        UNION ALL SELECT id,gapStart,gapEnd,'Killed','' FROM watchdog INDEXED BY index_watchdog_gapStart
        WHERE type='Killed' AND gapEnd>gapStart AND ${overlap("watchdog","gapStart","gapEnd")}
        UNION ALL SELECT id,at,at,'Killed','' FROM watchdog
        WHERE type='Killed' AND (gapStart IS NULL OR gapEnd IS NULL OR gapEnd<=gapStart) AND at>=?1 AND at<?2
        UNION ALL SELECT id,start,coalesce(nextAt,start),kind,detail FROM (
            SELECT w.id,w.at AS start,w.type AS kind,w.detail,${boundary(false)} nextAt FROM watchdog w
            WHERE w.type IN ($interruptions) AND w.at>=coalesce(${boundary(true)},?1) AND w.at<?2
        ) WHERE start>=?1 OR nextAt>?1
        ORDER BY 3 DESC,2 DESC,1 DESC"""
    val info = AskSourceInfo("recording", "录音覆盖", "提供保留的录音时长、服务运行时段及有记录的停录原因",
        setOf("segments","watchdog","heartbeats"), "startAt", "index_segments_startAt",
        setOf("recorded_segment","capture_heartbeat","capture_gap"))
    val coverage: suspend () -> String? = {
        listOfNotNull(maximum("heartbeats","at"),maximum("watchdog","at"),
            db.readSql("SELECT max(startAt) FROM segments INDEXED BY index_segments_startAt WHERE $realSegment") { c ->
                if (c.step() && !c.isNull(0)) time(c.getLong(0)).take(10) else null
            }).maxOrNull()
    }
    val visit: Visit = { range, accept ->
        val from = range.start(zone)
        val until = range.end(zone)
        // 按结束时间倒序，同类重叠区间只累计尚未覆盖的部分。
        val earliest = mutableMapOf<String,Long>()
        scan(sql,arrayOf(from,until)) { c ->
            val start = c.getLong(1)
            val stop = c.getLong(2)
            val kind = c.text(3)
            val title = when (kind) {
                "segment" -> "保留的录音"
                "running" -> "服务运行"
                "idle" -> "服务未运行"
                "Killed" -> "服务异常中断（缺口上界）"
                "Paused" -> if (c.text(4).startsWith("停录时段")) "计划停录" else "手动暂停"
                "MicBusy" -> "麦克风不可用"
                else -> if ("权限" in c.text(4)) "权限异常停录" else "服务停止"
            }
            val metric = when (kind) {
                "segment" -> "recordedMs"
                "running" -> "serviceRunningMs"
                else -> "interruptedMs"
            }
            val clippedStart = maxOf(start,from)
            val clippedEnd = minOf(stop,until)
            val addition = (minOf(clippedEnd,earliest[metric] ?: Long.MAX_VALUE)-clippedStart).coerceAtLeast(0)
            earliest[metric] = minOf(earliest[metric] ?: Long.MAX_VALUE,clippedStart)
            val ref = when (kind) {
                "segment" -> "recorded_segment"
                "running","idle" -> "capture_heartbeat"
                else -> "capture_gap"
            }
            val quote = if (stop > start) "$title：${time(start)} 至 ${time(stop)}" else "$title：${time(start)}，未记录结束时间"
            val fields = Obj().put("start",time(start)).put("end",stop.takeIf { it > start }?.let(::time))
            accept(Observation(AskSource(ref,c.getLong(0),start,title,quote),title,counts = mapOf(metric to addition),fields = fields))
        }
    }
    val records = RecordSource(info,zone,{ null },coverage,visit)
    return object : AskSourceProvider by records {
        override suspend fun stats(range: AskRange): AskPage {
            var count = 0L
            var ref: AskSource? = null
            val totals = mutableMapOf<String,Long>()
            val gaps = Arr()
            var truncated = false
            visit(range) { row ->
                count++
                if (ref == null) ref = row.record
                for ((key,ms) in row.counts) totals[key] = totals.getOrDefault(key,0L) + ms
                if (row.record.kind == "capture_gap" || row.group == "服务未运行") {
                    if (gaps.length() < 12) gaps.put(row.fields.put("reason",row.group).put("id",row.record.id).put("kind",row.record.kind))
                    else truncated = true
                }
                true
            }
            val sample = ref ?: return AskPage(emptyList())
            val recorded = totals.getOrDefault("recordedMs",0L)
            val running = totals.getOrDefault("serviceRunningMs",0L)
            val missing = totals.getOrDefault("interruptedMs",0L)
            val fields = Obj().put("count",count).put("recordedMs",recorded).put("serviceRunningMs",running)
                .put("interruptedMs",missing).put("interruptions",gaps)
            val summary = "保留录音 ${recorded / 1000} 秒，服务运行 ${running / 60000} 分钟，" +
                "有记录的停录或估计缺口 ${missing / 60000} 分钟。" + (gaps.optJSONObject(0)?.getString("reason") ?: "")
            return AskPage(listOf(AskRecord(sample.copy(quote = summary),fields)),truncated)
        }
        override suspend fun daySummary(day: kotlinx.datetime.LocalDate) = stats(AskRange(day.toString(),day.toString()))
            .records.firstOrNull()?.let { it.copy(source = it.source.copy(quote = it.source.quote.take(160))) }
    }
}
