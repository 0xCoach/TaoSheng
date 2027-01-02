package app.resound.transcribe.local

/**
 * 转写服务在独立进程内串行工作。沿用进度和结果消息里的进程累计值，
 * 同一进程只收增量，重启后从零计，丢弃旧进程晚到的消息。
 * 主进程重启时录音服务也会新建采样会话，无需跨会话保存。
 */
internal class LocalAsrCpu {
    private var startedAt = -1L
    private var lastMs = 0L
    @Volatile var totalMs = 0L
        private set

    @Synchronized fun observe(processStartMs: Long, cpuMs: Long) {
        if (processStartMs < 0 || processStartMs < startedAt || cpuMs < 0) return
        if (processStartMs > startedAt) {
            startedAt = processStartMs
            lastMs = 0L
        }
        if (cpuMs <= lastMs) return
        totalMs += cpuMs - lastMs
        lastMs = cpuMs
    }

    companion object {
        val meter = LocalAsrCpu()
    }
}
