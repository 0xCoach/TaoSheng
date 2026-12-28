package app.resound

import kotlinx.coroutines.sync.Mutex

/** 仅协调后台媒体处理，不占用麦克风采集、写盘、网络等待的资源。 */
internal object MediaWorkBudget {
    val heavy = Mutex()
    private var constrained = false
    private var checks = 0L
    private var delayed = 0L
    private var maxUsed = 0L
    private var maxDirectory = 0
    private var maxCandidates = 0
    private var interrupted = 0L

    @Synchronized fun directory(count: Int) { maxDirectory = maxOf(maxDirectory, count) }
    @Synchronized fun candidates(count: Int) { maxCandidates = maxOf(maxCandidates, count) }
    @Synchronized fun cooldown() { interrupted++ }
    @Synchronized fun dump(): String =
        "本次主进程 媒体任务堆采样次数=$checks 堆采样最大值=${maxUsed / 1048576}MB 堆上限=${Runtime.getRuntime().maxMemory()/1048576}MB " +
            "目录最大条数=$maxDirectory 转写轮次最大段数=$maxCandidates 压力延后=$delayed 中断冷却命中=$interrupted"

    @Synchronized fun deferScan(): Boolean {
        if (!constrained()) return false
        delayed++
        return true
    }

    // 仅用 Java 堆余量控制可推迟的扫描，不能据此判断原生模型占用。
    @Synchronized fun constrained(runtime: Runtime = Runtime.getRuntime()): Boolean {
        val used = runtime.totalMemory() - runtime.freeMemory()
        checks++
        maxUsed = maxOf(maxUsed, used)
        constrained = limit(used, runtime.maxMemory(), constrained)
        return constrained
    }

    fun limit(used: Long, maximum: Long, previous: Boolean): Boolean =
        used >= maximum * (if (previous) 70 else 85) / 100
}
