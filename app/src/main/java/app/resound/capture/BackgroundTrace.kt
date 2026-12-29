package app.resound.capture

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager

/** 在小米和 ColorOS 系列补记现有心跳、守护提醒与服务重启之间的关系。复用不备份的退出记录。 */
internal object BackgroundTrace {
    private const val LAST = "captureSnapshot"
    private const val ROWS = "captureRestarts"
    private const val ALERT = "captureLastAlert"
    private val routes = setOf("controller", "system-sticky", "notification", "topic-notification", "widget", "pause-timer",
        "foreground-recovery", "recovery-notice")

    private fun prefs(context: Context) = context.getSharedPreferences("exit-records", Context.MODE_PRIVATE)

    private inline fun trace(action: () -> Unit) {
        when (PhoneVendor.of()) { PhoneVendor.Oppo, PhoneVendor.Xiaomi -> Unit; else -> return }
        try { action() } catch (_: RuntimeException) { /* 诊断失败不能影响录音 */ }
    }

    fun heartbeat(context: Context, state: CaptureState, screenOn: Boolean) = trace {
        val p = prefs(context)
        val power = context.getSystemService(PowerManager::class.java)
        val value = "收音=$state 亮屏=$screenOn 省电=${power.isPowerSaveMode} 休眠=${power.isDeviceIdleMode}"
        if (p.getString(LAST, null) != value) p.edit().putString(LAST, value).apply()
    }

    fun alert(context: Context, at: Long) = trace {
        prefs(context).edit().putLong(ALERT, at).apply()
    }

    fun started(context: Context, now: Long, last: Long?, route: String?) = trace {
        val p = prefs(context)
        val edit = p.edit().remove(ALERT).remove(LAST)
        if (last != null) {
            val alert = p.getLong(ALERT, 0).takeIf { it > 0 && it in last..now }
            val source = route?.takeIf { it in routes } ?: "unknown"
            val restricted = context.getSystemService(ActivityManager::class.java).isBackgroundRestricted
            val setup = context.getSharedPreferences("setup", Context.MODE_PRIVATE)
            val controls = if (PhoneVendor.of() == PhoneVendor.Xiaomi)
                "用户确认无限制=${setup.getBoolean("powerkeeper", false)} 自启动=${setup.getBoolean("autostart", false)}"
            else "用户确认后台=${setup.getBoolean(VENDOR_BACKGROUND, false)} 自启动=${setup.getBoolean(VENDOR_AUTOSTART, false)}"
            val row = "服务重启=$now 途径=$source 上次心跳=$last ${p.getString(LAST, null) ?: "状态未知"} " +
                "最近守护提醒请求=${alert ?: "无记录"} 重启时后台受限=$restricted " +
                "$controls 最近任务锁定=${setup.getBoolean("lock", false)}"
            val rows = p.getString(ROWS, null)?.lines().orEmpty() + row
            edit.putString(ROWS, rows.takeLast(8).joinToString("\n"))
        }
        edit.apply()
    }

    fun dump(context: Context): String = buildString {
        trace {
            val p = prefs(context)
            appendLine("后台恢复（最后心跳为采样，手动确认不代表系统实际授权）")
            p.getString(ROWS, null)?.let { appendLine(it) }
            p.getString(LAST, null)?.let { appendLine("最近心跳 $it") }
            if (p.contains(ALERT)) appendLine("最近守护提醒请求=${p.getLong(ALERT, 0)}")
        }
    }
}
