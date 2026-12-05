package app.resound.capture

import app.resound.audio.MicYield
import app.resound.audio.CaptureHealth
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
            SELECT w.id,w.at AS start,w.type AS kind,w.detail,
                coalesce(${boundary(false)}, CASE WHEN w.type='Paused' AND w.detail='$SPEAKER_PAUSE_DETAIL'
                    THEN (SELECT max(at) FROM heartbeats WHERE running=0 AND at>=w.at) END) nextAt FROM watchdog w
            WHERE w.type IN ($interruptions) AND w.at>=coalesce(${boundary(true)},?1) AND w.at<?2
        ) WHERE start>=?1 OR nextAt>?1
        ORDER BY 3 DESC,2 DESC,1 DESC"""
    val info = AskSourceInfo("recording", "录音覆盖", "保留的录音时长、连续录音的时段、没录上的时段及原因",
        setOf("segments","watchdog","heartbeats"), "startAt", "index_segments_startAt",
        CollectionMode.Continuous, setOf("recorded_segment","capture_heartbeat","capture_gap"))
    val coverage: suspend () -> String? = {
        listOfNotNull(maximum("heartbeats","at"),maximum("watchdog","at"),
            db.readSql("SELECT max(startAt) FROM segments INDEXED BY index_segments_startAt WHERE $realSegment") { c ->
                if (c.step() && !c.isNull(0)) time(c.getLong(0)).take(10) else null
            }).maxOrNull()
    }
    suspend fun periods(range: AskRange): List<CapturePeriod> {
        val from = range.start(zone)
        val until = range.end(zone)
        val spans = mutableListOf<CapturePeriod>()
        scan(sql,arrayOf(from,until)) { c ->
            val start = maxOf(c.getLong(1),from)
            val stop = minOf(c.getLong(2),until)
            val kind = c.text(3)
            val detail = c.text(4)
            val title = when (kind) {
                "segment" -> "保留的录音"
                "running" -> "服务运行"
                "idle" -> "服务未运行"
                "Killed" -> "服务异常中断（缺口上界）"
                "Paused" -> when {
                    detail == SPEAKER_PAUSE_DETAIL -> "按设置暂停（本机外放）"
                    detail.startsWith("停录时段") -> "计划停录"
                    detail.contains("暂停") -> "手动暂停"
                    else -> "已暂停"
                }
                "MicBusy" -> when {
                    MicYield.IN_CALL in detail -> "通话占用麦克风"
                    MicYield.OTHER_APP in detail -> "其他应用占用麦克风"
                    detail.startsWith(MicYield.PLAYBACK) -> MicYield.PLAYBACK
                    detail.startsWith(CaptureHealth.ZERO_PCM) -> CaptureHealth.ZERO_PCM
                    detail.startsWith("NoPermission:") -> "缺少麦克风权限"
                    detail.startsWith("Busy:") -> "录音输入设备忙"
                    detail.startsWith("Disconnected:") -> "录音输入中断"
                    else -> "麦克风不可用"
                }
                else -> when {
                    "权限" in detail -> "权限异常停录"
                    "用户正常停止" in detail -> "手动停止服务"
                    "未正常停止" in detail -> "服务异常停止"
                    else -> "服务停止"
                }
            }
            val ref = when (kind) {
                "segment" -> "recorded_segment"
                "running","idle" -> "capture_heartbeat"
                else -> "capture_gap"
            }
            val metric = when (kind) {
                "segment" -> "recordedMs"
                "running" -> "serviceRunningMs"
                else -> "interruptedMs"
            }
            // 同一缺口优先采用明确的停录状态，其次是估计缺口，最后才用心跳。
            val priority = when (kind) { "idle" -> 0; "Killed" -> 1; else -> 2 }
            spans += CapturePeriod(AskSource(ref,c.getLong(0),c.getLong(1),title,""),start,stop,metric,priority)
            true
        }
        val groups = spans.groupBy { it.metric }
        return interleave(listOf("interruptedMs","serviceRunningMs","recordedMs").map { metric ->
            mergeCapturePeriods(groups[metric].orEmpty()).sortedByDescending { it.start }
        }).toList()
    }
    val visit: Visit = { range,accept ->
        for (period in periods(range)) {
            val fields = Obj().put("start",time(period.start))
            val title = period.ref.title
            val quote = if (period.end > period.start) {
                fields.put("end",time(period.end))
                "$title：${time(period.start)} 至 ${time(period.end)}"
            } else "$title：${time(period.start)}，未记录结束时间"
            if (period.metric == "interruptedMs") fields.put("reason",title)
            val row = Observation(period.ref.copy(quote = quote),counts = mapOf(period.metric to period.end-period.start),fields = fields)
            if (!accept(row)) break
        }
    }
    val records = RecordSource(info,zone,{ null },coverage, listRows = { PeriodList { it.fields.has("reason") } }, visit = visit)
    return object : AskSourceProvider by records {
        override suspend fun stats(range: AskRange, filters: Obj): AskPage {
            var count = 0
            var ref: AskSource? = null
            val totals = mutableMapOf<String,Long>()
            val reasons = mutableMapOf<String,Long>()
            val gaps = mutableListOf<Obj>()
            visit(range) { row ->
                count++
                if (ref == null) ref = row.record
                for ((key,ms) in row.counts) {
                    totals[key] = totals.getOrDefault(key,0L) + ms
                    if (key == "interruptedMs") {
                        reasons[row.group] = reasons.getOrDefault(row.group,0L) + ms
                        gaps += row.fields.put("kind",row.record.kind)
                    }
                }
                true
            }
            val sample = ref ?: return AskPage(emptyList())
            val recorded = totals.getOrDefault("recordedMs",0L)
            val running = totals.getOrDefault("serviceRunningMs",0L)
            val missing = totals.getOrDefault("interruptedMs",0L)
            val fields = Obj().put("count",count).put("recordedMs",recorded).put("serviceRunningMs",running)
                .put("gapCount",gaps.size).put("interruptedMs",missing).put("interruptions",Arr(gaps.evenlySpaced(12) { AskTime.timestamp(it.getString("start"),false,zone) }))
                .put("byReasonMs",Obj().apply { reasons.forEach { (reason,ms) -> put(reason,ms) } })
            val summary = "保留录音 ${recorded / 1000} 秒，服务运行 ${running / 60000} 分钟，" +
                "有记录的停录或估计缺口 ${missing / 60000} 分钟。" +
                reasons.entries.joinToString("、") { (reason,ms) -> "$reason ${ms / 60000} 分钟" }
            return AskPage(listOf(AskRecord(sample.copy(quote = summary),fields)),gaps.size > 12)
        }
        override suspend fun daySummary(day: kotlinx.datetime.LocalDate) = stats(AskRange(day.toString(),day.toString()))
            .records.firstOrNull()?.let { it.copy(source = it.source.copy(quote = it.source.quote.take(160))) }
    }
}

private data class CapturePeriod(val ref: AskSource, val start: Long, val end: Long, val metric: String, val priority: Int)

/** 扫过起止边界分配时长。高优先级区间结束后，仍生效的原因可以继续。 */
private fun mergeCapturePeriods(spans: List<CapturePeriod>): List<CapturePeriod> {
    val intervals = spans.filter { it.end > it.start }
    val starts = intervals.groupBy { it.start }
    val ends = intervals.groupBy { it.end }
    val active = sortedSetOf(compareBy<CapturePeriod> { it.priority }.thenBy { it.start }
        .thenBy { it.ref.kind }.thenBy { it.ref.id })
    val merged = mutableListOf<CapturePeriod>()
    var previous = 0L
    for (at in (starts.keys + ends.keys).sorted()) {
        if (active.isNotEmpty()) {
            val span = active.last()
            val last = merged.lastOrNull()
            if (last != null && last.end == previous && last.ref.title == span.ref.title)
                merged[merged.lastIndex] = last.copy(end = at)
            else merged += span.copy(start = previous, end = at)
        }
        ends[at]?.let(active::removeAll)
        starts[at]?.let(active::addAll)
        previous = at
    }
    return merged + spans.filter { it.start == it.end }
}
