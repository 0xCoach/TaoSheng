package app.resound.diagnostics

/** 只把可识别的系统信号翻译为固定说明。清理标记无法说明是谁操作的。 */
internal enum class CaptureExit(val label: String, val advice: String? = null) {
    TaskCleanup("最近任务被清理", "请在最近任务里锁定应用，清理后台时保留它。"),
    SecurityCenter("小米安全中心停止了应用", "请检查自启动、省电策略和最近任务锁定，清理时保留应用。"),
    SmartCleanup("系统智能清理", "请在应用启动管理里允许自启动、关联启动和后台活动，并锁定最近任务。"),
    SleepCleanup("系统休眠清理", "请把应用启动管理改为手动，允许后台活动，并检查电池优化限制。"),
    VendorCleanup("系统后台清理", "请检查后台运行和自启动权限，并在最近任务里锁定应用。"),
    Memory("系统因内存紧张回收应用"),
    HeapExhausted("应用内存耗尽", "请在问题反馈中附上诊断记录，帮助定位耗尽内存的任务。"),
    NativeCrash("原生代码异常退出"),
    Crash("应用异常退出"),
    Unresponsive("应用无响应"),
    Permission("应用权限变更", "请检查麦克风和通知权限。"),
    Stopped("应用被停止或移除"),
    Update("应用更新");

    companion object {
        fun classify(reason: Int, description: String?): CaptureExit? {
            val detail = description.orEmpty()
            return when (reason) {
                3 -> Memory
                4 -> Crash
                5 -> NativeCrash
                6 -> Unresponsive
                8 -> Permission
                16 -> Update
                10, 13 -> when {
                    detail.contains("SwipeUpClean", ignoreCase = true) -> TaskCleanup
                    detail.contains("com.miui.securitycenter", ignoreCase = true) &&
                        detail.contains("force stop", ignoreCase = true) -> SecurityCenter
                    detail.contains("PowerGenie sleep clean", ignoreCase = true) -> SleepCleanup
                    detail.contains("iAwareF[SmartClean]", ignoreCase = true) -> SmartCleanup
                    detail.contains("o-kill(", ignoreCase = true) -> VendorCleanup
                    reason == 10 -> Stopped
                    else -> null
                }
                else -> null
            }
        }

        private val active = Regex("""(?:^| )cap=1 state=(?:Listening|Recording|MicBusy) hb=([0-9]+) paused=false(?: |$)""")

        /** 只关联本次收音的现场，避免把早先的更新或其他进程退出算成本次中断。 */
        fun activeHeartbeat(summary: String?, exitAt: Long, cause: CaptureExit? = null): Long? {
            val heartbeat = active.find(summary.orEmpty())?.groupValues?.get(1)?.toLongOrNull() ?: return null
            // 休眠冻结可能早于系统记录清理。仅明确的清理标记放宽时限，调用方仍须匹配同一心跳。
            val limit = if (cause == SmartCleanup || cause == SleepCleanup) 30 * 60_000L
                else 3 * app.resound.capture.CaptureTuning.HEARTBEAT_MS
            return heartbeat.takeIf { it > 0 && exitAt >= it && exitAt - it <= limit }
        }
    }
}
