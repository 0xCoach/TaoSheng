package app.resound.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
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
            val fresh = context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(context.packageName, 0, 0)
                .filter { it.processName == context.packageName && it.timestamp > seen }.sortedBy { it.timestamp }
            if (fresh.isEmpty()) return
            val lines = (saved() + fresh.map { line(it.timestamp, it.reason, it.status, it.importance, it.pss, it.rss, it.description) }).takeLast(LIMIT)
            prefs.edit().putString("lines", lines.joinToString("\n")).putLong("lastAt", fresh.last().timestamp).commit()
        }.onFailure { FailureNotes.record("diagnostics/ExitRecords.kt:collect", it) }
    }

    fun dump(): String = when {
        Build.VERSION.SDK_INT < 30 -> "安卓 10 查不到"
        else -> { collect(); saved().joinToString("\n").ifEmpty { "暂无" } }
    }

    private fun saved() = prefs.getString("lines", null)?.lines().orEmpty().filter { it.isNotBlank() }

    companion object {
        const val LIMIT = 20

        fun line(at: Long, reason: Int, status: Int, importance: Int, pssKb: Long, rssKb: Long, description: String?): String =
            "$at ${Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).toLocalDateTime().withNano(0)} 原因=${name(reason)}($reason) " +
                "status=$status importance=$importance pss=${pssKb / 1024}MB rss=${rssKb / 1024}MB" +
                // 系统写的说明（如哪家的清理程序），只留一行
                description?.replace(Regex("\\s+"), " ")?.trim()?.take(160)?.takeIf { it.isNotEmpty() }?.let { " 说明=$it" }.orEmpty()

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
            10 -> "用户强行停止或划掉"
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
