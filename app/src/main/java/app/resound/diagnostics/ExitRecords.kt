package app.resound.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.app.usage.UsageStatsManager
import java.time.Instant
import java.time.ZoneId

/**
 * 卡 365：主进程每次是怎么没的，进问题记录，用来分清系统清理、用户强行停止、内存不足和闪退。
 * 系统每个应用只留最近十几次，还和本机转写进程混在一起，很快被挤掉，所以每次启动时把新的抄下来。
 */
internal class ExitRecords(private val context: Context) {
    private val prefs = context.getSharedPreferences("exit-records", Context.MODE_PRIVATE)

    /** 启动时和导出时都会来抄，串行避免同一次记两遍 */
    fun collect(): Unit = synchronized(ExitRecords) {
        if (Build.VERSION.SDK_INT < 30) return
        runCatching {
            val seen = prefs.getLong("lastAt", 0)
            val all = context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(context.packageName, 0, 0)
            val fresh = all.filter { it.processName == context.packageName && it.timestamp > seen }.sortedBy { it.timestamp }
            prefs.edit().putLong("queryAt", System.currentTimeMillis())
                .putInt("queryTotal", all.size).putInt("queryMain", all.count { it.processName == context.packageName }).commit()
            if (fresh.isEmpty()) return
            val editor = prefs.edit()
            val crashes by lazy { CrashRecords(context) }
            val lines = (saved() + fresh.map { exit ->
                val summary = runCatching { exit.processStateSummary }.getOrNull().summary()
                val cause = if (exit.reason == ApplicationExitInfo.REASON_CRASH &&
                    runCatching { crashes.heapExhausted(exit.pid, exit.timestamp) }.getOrDefault(false))
                    CaptureExit.HeapExhausted else CaptureExit.classify(exit.reason, exit.description)
                CaptureExit.activeHeartbeat(summary, exit.timestamp, cause)?.let { heartbeat ->
                    editor.putLong("captureExitHeartbeat", heartbeat).putLong("captureExitAt", exit.timestamp)
                        .putString("captureExitCause", cause?.name)
                }
                line(exit.timestamp, exit.reason, exit.status, exit.importance, exit.pss, exit.rss, exit.description, summary, cause)
            }).takeLast(LIMIT)
            editor.putString("lines", lines.joinToString("\n")).putLong("lastAt", fresh.last().timestamp)
            // 只在上次死亡刚抄下时记启动现场；后续导出不再覆盖成导出时刻的状态。
            val capture = context.getSharedPreferences("capture", Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val heartbeat = capture.getLong("heartbeat", 0)
            val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let { intent ->
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                if (level >= 0 && scale > 0) "${level * 100 / scale}%" else "未知"
            } ?: "未知"
            val bucket = runCatching { context.getSystemService(UsageStatsManager::class.java).appStandbyBucket }.getOrNull()
            editor.putString("scene", "现场 unclean=${capture.getBoolean("unclean", false)} enabled=${capture.getBoolean("enabled", false)} " +
                "最后心跳=$heartbeat 距今=${now - heartbeat}ms 计划暂停至=${capture.getLong("pausedUntil", 0)} " +
                "待机分组=$bucket 电量=$battery")
            check(editor.commit())
        }.onFailure { FailureNotes.record("diagnostics/ExitRecords.kt:collect", it) }
    }

    fun captureCause(lastHeartbeat: Long, now: Long): CaptureExit? {
        if (lastHeartbeat <= 0 || lastHeartbeat != prefs.getLong("captureExitHeartbeat", 0) ||
            prefs.getLong("captureExitAt", 0) !in lastHeartbeat..now) return null
        return CaptureExit.entries.find { it.name == prefs.getString("captureExitCause", null) }
    }

    fun dump(): String = when {
        Build.VERSION.SDK_INT < 30 -> "安卓 10 查不到"
        else -> { collect(); saved().joinToString("\n").ifEmpty { "暂无" } }
    }

    /** Android 15 起可直接查询本次是否为强停后的首次启动。只在导出时查询，不猜操作者。 */
    private fun afterForceStop(): Boolean? {
        if (Build.VERSION.SDK_INT < 35) return null
        return runCatching {
            context.getSystemService(ActivityManager::class.java).getHistoricalProcessStartReasons(5)
                .firstOrNull { it.pid == android.os.Process.myPid() && it.processName == context.packageName }
                ?.wasForceStopped()
        }.getOrNull()
    }

    /** 区分“系统没给退出原因”和“确实没有退出记录”，并附上上次死亡时的录音现场。 */
    fun diagnostics(): String = when {
        Build.VERSION.SDK_INT < 30 -> ""
        else -> listOfNotNull(
            "系统退出记录接口 上次查询=${prefs.getLong("queryAt", 0)} 返回=${prefs.getInt("queryTotal", -1)}条 主进程=${prefs.getInt("queryMain", -1)}条",
            prefs.getString("scene", null),
            afterForceStop()?.let { "本次为强停后首次启动=$it" },
        ).joinToString("\n")
    }

    private fun saved() = prefs.getString("lines", null)?.lines().orEmpty().filter { it.isNotBlank() }

    companion object {
        const val LIMIT = 20

        private fun ByteArray?.summary(): String? = this?.toString(Charsets.US_ASCII)
            ?.map { if (it.isLetterOrDigit() || it in "=_- .:/") it else ' ' }
            ?.joinToString("")?.replace(Regex("\\s+"), " ")?.trim()?.take(160)?.takeIf { it.isNotEmpty() }

        fun line(at: Long, reason: Int, status: Int, importance: Int, pssKb: Long, rssKb: Long, description: String?,
                 stateSummary: String? = null, cause: CaptureExit? = CaptureExit.classify(reason, description)): String =
            "$at ${Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).toLocalDateTime().withNano(0)} 原因=${cause?.label ?: name(reason)}($reason) " +
                "status=$status importance=$importance pss=${pssKb / 1024}MB rss=${rssKb / 1024}MB" +
                // 系统写的说明（如哪家的清理程序），只留一行
                description?.replace(Regex("\\s+"), " ")?.trim()?.take(160)?.takeIf { it.isNotEmpty() }?.let { " 说明=$it" }.orEmpty() +
                stateSummary?.let { " 现场=$it" }.orEmpty()

        /** 编号来自 [ApplicationExitInfo]；新系统可能多出没列的，照写编号 */
        fun name(reason: Int) = when (reason) {
            1 -> "自己退出"
            2 -> "被信号结束"
            3 -> "内存不足"
            4 -> "闪退"
            5 -> "原生崩溃"
            6 -> "无响应"
            7 -> "启动失败"
            8 -> "权限变更"
            9 -> "资源占用过多"
            10 -> "应用被停止或移除"
            11 -> "用户停用"
            12 -> "依赖的进程没了"
            13 -> "系统其他原因"
            14 -> "被冻结后结束"
            15 -> "应用状态变更"
            16 -> "应用更新"
            else -> "未知"
        }
    }
}
