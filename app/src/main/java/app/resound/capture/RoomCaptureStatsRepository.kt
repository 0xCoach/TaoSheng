package app.resound.capture

import app.resound.diagnostics.FailureNotes

import app.resound.audio.OggGuard
import app.resound.audio.CaptureHealth
import app.resound.audio.MicYield
import app.resound.audio.micSignalHistory
import app.resound.backup.BackupDiagnostics
import app.resound.platform.ZoneProvider
import app.resound.transcribe.PipelineTimes
import app.resound.update.UpdateDiagnostics

import app.resound.appName
import android.content.Context
import app.resound.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate
import kotlinx.datetime.toKotlinLocalDate
import java.time.Instant

class RoomCaptureStatsRepository(private val context: Context, private val dao: CaptureDao, zoneProvider: ZoneProvider,
    private val transcribeDiagnostics: suspend () -> String = { "" }) : CaptureStatsRepository {
    private val queries = CaptureStatsQueries(dao, zoneProvider)
    private fun bounds(date: LocalDate) = queries.bounds(date.toKotlinLocalDate())
    override fun segments(date: LocalDate): Flow<List<SegmentInfo>> {
        val (a, b) = bounds(date)
        return queries.segments(a, b).map { rows -> rows.map { SegmentInfo(it.id, it.startAt, it.endAt, it.sourceId, File(it.path), it.sizeBytes) } }
    }
    override fun watchdogEvents(date: LocalDate): Flow<List<WatchdogEvent>> {
        val (a, b) = bounds(date)
        return queries.watchdogEvents(a, b, WatchdogEventType.entries.mapTo(mutableSetOf()) { it.name }).map { rows ->
            rows.map { row -> WatchdogEvent(row.at, WatchdogEventType.valueOf(row.type), row.detail, row.batteryPercent, row.charging) }
        }
    }
    override fun dayStats(date: LocalDate): Flow<DayStats> {
        val (a, b) = bounds(date)
        return queries.dayStats(a, b).map { DayStats(date, it.segmentCount, it.speechMillis, it.runningMillis,
            it.killedCount, it.recoveredCount, it.gapMillis, it.dischargePerHour, it.storageBytes, it.appPowerPerHour) }
    }
    override suspend fun exportDiagnostics(includeUpdate: Boolean): File = withContext(Dispatchers.IO) {
        val file = File.createTempFile("resound-diagnostics-", ".txt", context.cacheDir)
        file.bufferedWriter().use { out ->
            out.appendLine("${context.appName}运行记录；最近3个自然日（本地时区）；${Instant.now()}")
            (context.applicationContext as? app.resound.ResoundApp)?.let { app ->
                out.appendLine(app.officialStrategies.diagnosticVersions())
            }
            out.appendLine(app.resound.diagnostics.ServiceDiagnostics(context).identitySummary())
            out.appendLine(transcribeDiagnostics())
            out.appendLine("业务失败记录（当前进程最近 200 条，仅位置和类别）")
            out.appendLine(FailureNotes.dump())
            out.appendLine(OggGuard.describe())
            out.appendLine(PipelineTimes.dump(context))
            if (app.resound.AppGraph.isNightReady) {
                val night = app.resound.AppGraph.night as? app.resound.night.AndroidNight
                out.appendLine("夜里（门槛待真机校准）")
                out.appendLine(app.resound.night.NightCaptureState.describe())
                night?.store?.dao?.all()?.take(30)?.forEach { row ->
                    val session = night.store.session(row)
                    out.appendLine("${row.date} 进入=${session.provisionalAt} 确认=${session.confirmedAt} 最后记录=${session.lastAt} 状态=${row.state} 档位=${session.modes} 推理=${session.calls}次/${session.inferenceMillis}ms 丢窗=${session.dropped} 电量=${session.startBattery}→${session.endBattery} 候选=${session.candidateBytes}字节 事件=${night.store.dao.events(row.id).size} 是=${night.store.dao.feedback().count { it.nightId==row.id && it.yes }} 不是=${night.store.dao.feedback().count { it.nightId==row.id && !it.yes }}")
                }
                out.appendLine("夜里删除与取消（最近 30 行）")
                out.appendLine(app.resound.night.NightLog.dump(context))
            }
            // 卡 210：问题记录自己带更新诊断和备份诊断，嵌进去时不再重复一份
            if (includeUpdate) {
                out.appendLine(UpdateDiagnostics.dump(context))
                out.appendLine("备份诊断（最近 50 行）")
                out.appendLine(BackupDiagnostics.dump(context))
            }
            out.appendLine(VoiceInputTrace.dump())
            val diarySync = context.getSharedPreferences("diary-sync", Context.MODE_PRIVATE)
            if (diarySync.contains("lastFailureAt")) out.appendLine(
                "最近一次日记上传失败：${diarySync.getLong("lastFailureAt", 0)}")
            val prefs = context.getSharedPreferences("capture", Context.MODE_PRIVATE)
            out.append(BackgroundTrace.dump(context))
            val last = prefs.getLong("heartbeat", 0)
            val now = System.currentTimeMillis()
            out.appendLine("enabled=${prefs.getBoolean("enabled", false)} unclean=${prefs.getBoolean("unclean", false)} lastHeartbeat=$last pausedUntil=${prefs.getLong("pausedUntil", 0)}")
            if (prefs.getBoolean("enabled", false) && now - last > CaptureTuning.HEARTBEAT_MS * 2)
                out.appendLine("当前尚未恢复的心跳缺口 $last..$now，${now - last}ms（可能暂停/休眠）")
            out.appendLine("最近一次片段保存错误（重试成功后仍保留历史）：${if (prefs.contains("lastSegmentError")) "有记录（原始错误已隐藏）" else "无"}")
            val spool = File(context.filesDir, "segment-spool").listFiles().orEmpty()
            out.appendLine("待处理暂存文件=${spool.size}，字节=${spool.sumOf { it.length() }}")
            out.appendLine("运行时长来自心跳确认区间；心跳可能因休眠延迟；Killed 缺口是最后心跳至下次启动的上界估计。")
            out.appendLine("speechMillis 为保留片段时长，包含前滚/尾静音；dischargePerHour 为整机变化；appPowerPerHour 为自身模型估算（系数未校准），不充电有效区间不足30分钟不显示。")
            out.appendLine("新采样的 CPU 包含主进程和本机转写进程已回报的时间。线程记录中 local_asr 单列后者，进程异常退出可能漏计。")
            out.appendLine("自身模型 a=${AppPowerModel.CPU_MAH_PER_SECOND} mAh/CPU秒 b=${AppPowerModel.MIC_MAH_PER_HOUR} mA c=${AppPowerModel
                .NETWORK_MAH_PER_MB} mAh/MB；MB=1000000字节；容量由剩余电荷/电量比例估算，失败回退4880mAh")
            app.resound.audio.CallYieldLog.lines().forEach { out.appendLine("来电 $it") }
            micSignalHistory.lines().forEach { out.appendLine("收音状态 $it") }
            app.resound.audio.CaptureClockLog.lines().forEach { out.appendLine("重新对时 $it") }
            repeat(3) { offset ->
                val date = LocalDate.now().minusDays(offset.toLong())
                val (a, b) = bounds(date)
                out.appendLine("\n${dayStats(date).first()}")
                // 卡 210：问题记录原先 1 MB 多，近四成是每分钟一条的心跳原文。只留有用的：
                // 心跳只写条数和缺口；麦克风等待按原因计数，只列最近 6 次状态变化；
                // 自身耗电原始计数只留今天最近 6 条（汇总已在上面 DayStats）；电量每小时一条
                val events = dao.events(a, b).first()
                val (mic, other) = events.partition { it.type == "MicBusy" || it.type == "MicReleased" }
                other.forEach { out.appendLine("守护 ${it.copy(detail = null)}") }
                if (mic.isNotEmpty()) out.append(micEventSummary(mic))
                val beats = dao.heartbeats(a, b).first()
                out.appendLine("心跳 ${beats.size} 条（原文不再导出，只列缺口）")
                beats.zipWithNext().forEach { (prev, beat) ->
                    if (beat.at - prev.at > CaptureTuning.HEARTBEAT_MS * 2)
                        out.appendLine("心跳缺口 ${prev.at}..${beat.at}，${beat.at - prev.at}ms（含暂停/休眠，不能单凭此判定被杀）")
                }
                if (offset == 0) dao.appPowerSamples(a, b).first().takeLast(6).forEach { out.appendLine("自身耗电原始计数 $it") }
                dao.batteries(a, b).first().groupBy { it.at / 3_600_000 }.values.map { it.first() }.forEach { out.appendLine("电量 $it") }
            }
        }
        file
    }
}

/** events 按时间升序。detail 可能含应用名或异常文本，导出时只保留固定类别。 */
internal fun micEventSummary(events: List<EventEntity>): String = buildString {
    val counts = linkedMapOf<String, Int>()
    var since: Long? = null
    var busyMs = 0L
    for (event in events) {
        if (event.type == "MicBusy") {
            val reason = micWaitReason(event.detail)
            counts[reason] = (counts[reason] ?: 0) + 1
            if (since == null) since = event.at
        } else {
            since?.let { busyMs += event.at - it }
            since = null
        }
    }
    appendLine("收音等待 事件数=$counts 当天配对时长=${busyMs}ms")
    events.takeLast(6).forEach {
        appendLine("收音事件 ${it.at} ${it.type} ${if (it.type == "MicBusy") micWaitReason(it.detail) else "等待结束"}")
    }
}

private fun micWaitReason(detail: String?) = when {
    detail == PhoneMicGate.DETAIL -> "系统麦克风关闭"
    detail == MicYield.IN_CALL -> "通话让麦"
    detail?.startsWith(MicYield.PLAYBACK) == true -> "播放让麦"
    detail?.startsWith(MicYield.OTHER_APP) == true -> "被静音或并发录音"
    detail?.startsWith(CaptureHealth.ZERO_PCM) == true -> "连续全零"
    detail?.startsWith("手机麦克风连续两次巡检无新采样") == true -> "无新采样"
    detail?.startsWith("Disconnected:") == true -> "输入断开"
    detail?.startsWith("Busy:") == true -> "设备忙"
    detail?.startsWith("Unknown:") == true -> "采集异常"
    else -> "未分类"
}
