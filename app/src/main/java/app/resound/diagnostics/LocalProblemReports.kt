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
                appendLine("\n其他运行日志"); appendLine(diagnostics.readText())
                appendLine("\n外放判定（最近 60 次状态变化，时间戳为毫秒）")
                (context.applicationContext as? app.resound.ResoundApp)?.let { appendLine(it.playbackDiagnostics.dump()) }
                appendLine("\n自动转写/整理记录（最近7天，最多2000行）")
                (context.applicationContext as? app.resound.ResoundApp)?.let { appendLine(it.pipelineDiagnostics.dump()) }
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
        file.writeText(scrubProblemReport(content))
        file
    }
}

/** 宁可遮掉看似凭证的长标识，也不把密钥交给分享目标。 */
internal fun scrubProblemReport(text: String): String = app.resound.official.RecoveryCodeFile.redact(text)
    .replace(Regex("sk-[A-Za-z0-9_-]+"), "[密钥已隐藏]")
    .replace(Regex("[A-Za-z0-9+/_-]{32,}={0,2}")) {
        if (it.value.trimEnd('=') == app.resound.onboarding.LocalOnboarding.ELAPSED) it.value else "[长串已隐藏]"
    }
