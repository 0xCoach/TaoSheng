package app.resound.diagnostics

import android.content.Context
import android.os.Build
import app.resound.capture.CaptureStatsRepository
import app.resound.official.validSupportId
import app.resound.update.AppUpdater
import app.resound.update.UpdateDiagnostics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal class LocalProblemReports(
    private val context: Context,
    private val crashes: CrashRecords,
    private val stats: CaptureStatsRepository,
    private val updater: AppUpdater,
    private val memoryDao: app.resound.data.MemoryDao? = null,
    private val failover: app.resound.digest.LlmFailover? = null,
    private val supportId: () -> String? = { null },
) : ProblemReports {
    private val prefs = context.getSharedPreferences("problem-reports", Context.MODE_PRIVATE)
    private val unseen = MutableStateFlow(crashes.latestAt()?.takeIf { it > prefs.getLong("seenCrashAt", 0) })
    override val lastCrashAt = unseen.asStateFlow()
    override fun dismissCrashNotice() {
        unseen.value?.let { check(prefs.edit().putLong("seenCrashAt", it).commit()) }
        unseen.value = null
    }
    override suspend fun export(): File = withContext(Dispatchers.IO) {
        @Suppress("DEPRECATION") val installed = context.packageManager.getPackageInfo(context.packageName, 0)
        val at = Instant.now()
        val storage = LocalStorageDiagnostics(context).dump()
        val diagnostics = stats.exportDiagnostics(includeUpdate = false)
        val envDiagnostics = if (app.resound.AppGraph.isEnvSoundReady)
            (app.resound.AppGraph.envSound as? app.resound.envsound.LocalEnvSoundRepository)?.diagnostics().orEmpty() else ""
        val content = try {
            buildString {
                appendLine("涛声问题记录")
                appendLine("版本名=${installed.versionName} versionCode=${installed.longVersionCode}")
                appendLine("是否预览版=${updater.isPreviewBuild} 预览通道=${updater.previewChannel.value}")
                appendLine("手机型号=${Build.MANUFACTURER} ${Build.MODEL} 安卓版本=${Build.VERSION.RELEASE} API=${Build.VERSION.SDK_INT}")
                appendLine("生成时间=$at")
                appendLine(validSupportId(supportId())?.let { "支持编号 $it" } ?: NO_OFFICIAL_SUPPORT)
                LlmDiagnostics(context).supportProblems().forEach { appendLine(it.line(ZoneId.systemDefault())) }
                appendLine("\n最近闪退（最多 10 条）"); appendLine(crashes.dump())
                appendLine("\n系统记录的退出原因（最近 ${ExitRecords.LIMIT} 次，更新和正常退出也算）")
                val exits = ExitRecords(context)
                appendLine(exits.dump())
                appendLine(exits.diagnostics())
                appendLine(app.resound.MediaWorkBudget.dump())
                context.getSharedPreferences("capture", Context.MODE_PRIVATE).getString("audioProgress", null)
                    ?.let { appendLine("最近一次录音心跳 $it") }
                appendLine("\n其他运行日志"); appendLine(diagnostics.readText())
                appendLine("\n外放判定（最近 60 次状态变化，时间戳为毫秒）")
                (context.applicationContext as? app.resound.ResoundApp)?.let { appendLine(it.playbackDiagnostics.dump()) }
                context.getSharedPreferences("review-schedule", Context.MODE_PRIVATE).getString("last", null)
                    ?.let { appendLine("每日回顾调度 $it") }
                appendLine("\n自动转写/整理记录（最近7天，最多2000行）")
                (context.applicationContext as? app.resound.ResoundApp)?.let { appendLine(it.pipelineDiagnostics.dump()) }
                appendLine("\n收音情况（最近 48 小时，只有音量数字）")
                appendLine(app.resound.capture.ThreadCpuDiagnostics.dumpSound(context))
                appendLine("\n各线程 CPU 时间（最近 1008 次；DefaultDispatcher/IO 合并）")
                appendLine(app.resound.capture.ThreadCpuDiagnostics.dump(context))
                appendLine("\n数据库查询来源（最近 6 个 10 分钟）")
                appendLine(app.resound.data.captureQueryStats.dump())
                appendLine("\n整理与大模型诊断")
                appendLine(runCatching { LlmProblemDiagnostics(context, memoryDao, failover).dump() }.getOrDefault("暂无"))
                appendLine("\n整理体检（最近 7 天，按模型，仅计数）")
                appendLine(runCatching { app.resound.digest.DigestHealthLog.dump(context) }.getOrDefault("暂无"))
                appendLine("\n专题进度（最近 3 天，最多 10 个；不含原话和纪要内容）")
                appendLine(runCatching { app.resound.topic.TopicCheckpointFiles.diagnostics(context) }.getOrDefault("暂无"))
                appendLine("\n环境音识别"); appendLine(envDiagnostics)
                appendLine("\n推送诊断")
                appendLine(app.resound.push.PushDiagnostics.dump(context.getSharedPreferences("push", Context.MODE_PRIVATE)))
                appendLine("\n文件夹导入失败（最近 30 条，不含文件名）"); appendLine(app.resound.importer.FolderImportProblems.dump(context))
                appendLine("\n更新诊断（下载安装最近 80 行 + 检查最近 6 次）")
                appendLine(UpdateDiagnostics.dump(context))
                appendLine("\n备份诊断（最近 50 行，含成功耗时）"); appendLine(app.resound.backup.BackupDiagnostics.dump(context))
                appendLine("\n本机占用"); appendLine(storage)
                appendLine("\n新手上手（仅本地计数与耗时）")
                appendLine(app.resound.onboarding.LocalOnboarding.diagnostics(context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)))
            }
        } finally { diagnostics.delete() }
        val directory = File(context.cacheDir, "problem-reports").apply { check(isDirectory || mkdirs()) }
        val stamp = DateTimeFormatter.ofPattern("MMdd-HHmmss-SSS").withZone(ZoneId.systemDefault()).format(at)
        val file = File(directory, "涛声问题记录-${updater.currentVersion}-$stamp.txt")
        val device = context.getSharedPreferences("official-device", Context.MODE_PRIVATE).getString("id", null)
        val safe = if (device.isNullOrBlank()) content else content.replace(device, "[设备号已隐藏]")
        file.writeText(limitProblemReport(scrubProblemReport(safe)))
        file
    }
}

/** 宁可遮掉看似凭证的长标识，也不把密钥交给分享目标。 */
internal fun scrubProblemReport(text: String): String = app.resound.official.RecoveryCodeFile.redact(text)
    .replace(Regex("""(?i)\bBearer\s+[^\s,;]+"""), "[令牌已隐藏]")
    .replace(Regex("""(?i)(?:\b(?:api[_-]?key|key|secret|password|(?:access[_-]?|refresh[_-]?)?token|authorization|cookie|device[_-]?id|android[_-]?id|x-ts-device|transcript|todo|memory|audioPath)\b|密钥|令牌|设备号|原话|转写文字|待办内容|记忆内容|录音文件)["']?\s*[:=：]\s*[^\r\n]*"""), "[敏感字段已隐藏]")
    .replace(Regex("sk-[A-Za-z0-9_-]+"), "[密钥已隐藏]")
    .replace(Regex("[A-Za-z0-9+/_-]{32,}={0,2}")) {
        if (it.value.trimEnd('=') == app.resound.onboarding.LocalOnboarding.ELAPSED) it.value else "[长串已隐藏]"
    }

/** 不同日志按模块拼接，不能直接截文件头。先移除时间最早的整行，再按写入顺序裁剪无时间的行。 */
internal fun limitProblemReport(text: String): String {
    val limit = 64 * 1024
    if (text.toByteArray().size <= limit) return text
    val marker = "（较早的记录已省略）\n"
    val lines = text.lines()
    val sizes = lines.map { it.toByteArray().size + 1 }
    var total = sizes.sum() + marker.toByteArray().size
    val stamp = Regex("""(?<![0-9])[12][0-9]{12}(?![0-9])""")
    // 心跳缺口行的首个时间戳是缺口起点，按它排序会把掉线证据优先删掉，因此排到最后裁。
    val times = lines.map { line ->
        if ("心跳缺口" in line) Long.MAX_VALUE else stamp.find(line)?.value?.toLongOrNull() ?: Long.MAX_VALUE
    }
    val omit = BooleanArray(lines.size)
    // 头部包括闪退时间、系统退出原因等体量小但关键的诊断。它们的 13 位时间戳总比后面的运行日志旧，
    // 若参与全局“删最早”，整节会先被裁光，因此只裁“其他运行日志”之后的动态内容。
    val headEnd = lines.indexOf("其他运行日志").takeIf { it >= 0 }
        ?: minOf(6, lines.size)
    val protectedEnd = headEnd.coerceAtMost(lines.lastIndex)
    // 优先保留各模块最近的证据。预留按字节计，没用完的空间仍可供其他日志使用。
    val reserved = BooleanArray(lines.size)
    val body = protectedEnd + 1 until lines.size
    fun reserve(candidates: Iterable<Int>, budget: Int) {
        var left = budget
        for (i in candidates) if (sizes[i] <= left) {
            reserved[i] = true
            left -= sizes[i]
        }
    }
    val push = lines.indexOf("推送诊断")
    if (push > protectedEnd) {
        val end = lines.indexOfFirst { it.startsWith("文件夹导入失败（") }.takeIf { it > push } ?: lines.size
        reserve(push until end, 8 * 1024)
    }
    reserve(body.filter { i -> lines[i].let {
        it.startsWith("服务重启=") || it.startsWith("后台恢复（") || it.startsWith("最近心跳 ") ||
            it.startsWith("最近守护提醒请求=") || it.startsWith("当前尚未恢复的心跳缺口")
    } }.reversed(), 4096)
    reserve(body.filter { lines[it].startsWith("心跳缺口 ") }
        .sortedByDescending { lines[it].substringAfter("，").substringBefore("ms").toLongOrNull() ?: 0L }, 4096)
    reserve(body.filter { lines[it].startsWith("收音状态 ") }.reversed(), 2048)
    reserve(body.filter { lines[it].startsWith("收音等待 ") || lines[it].startsWith("收音事件 ") }, 2048)
    reserve(body.filter { lines[it].startsWith("转写队列 ") || lines[it].startsWith("转写元数据 ") ||
        lines[it].startsWith("最近错误类型=") || lines[it].startsWith("最近一次片段保存错误") }, 3072)
    var remaining = limit - marker.toByteArray().size
    for (index in body.sortedWith(compareBy({ reserved[it] }, { times[it] }))) {
        if (total <= limit) break
        omit[index] = true
        total -= sizes[index]
    }
    // 即使某台设备上报异常长的型号或头部本身超限，字节上限也要成立。
    for (index in (0..protectedEnd).sortedBy { times[it] }) {
        if (total <= limit) break
        if (!omit[index]) { omit[index] = true; total -= sizes[index] }
    }
    return buildString {
        lines.forEachIndexed { i, line ->
            if (!omit[i] && sizes[i] <= remaining) {
                appendLine(line)
                remaining -= sizes[i]
            }
        }
        append(marker)
    }
}
