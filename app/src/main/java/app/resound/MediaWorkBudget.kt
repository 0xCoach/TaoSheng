package app.resound

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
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

    private var maxNative = 0L
    private var maxAsrHeap = 0L
    private var maxAsrNative = 0L
    private var nextCheck = 0L
    private var systemLow = false
    private val remote = RemotePressure()
    private fun now() = System.nanoTime() / 1_000_000

    // 仅沿用现有进度消息，断开或采样过期自动解除，不会一直阻塞导入。
    @Synchronized fun asrSample(heap: Long, limit: Long, native: Long) {
        maxAsrHeap = maxOf(maxAsrHeap, heap)
        maxAsrNative = maxOf(maxAsrNative, native)
        remote.observe(heap, limit, now())
    }
    @Synchronized fun disconnected() = remote.clear()

    private fun sample(context: Context) {
        val at = now()
        if (at < nextCheck) return
        nextCheck = at + 30_000L
        maxNative = maxOf(maxNative, runCatching { Debug.getNativeHeapAllocatedSize() }.getOrDefault(0L))
        // 系统低内存信号涵盖原生模型等非 Java 堆开销。采样失败则保留原有堆保护。
        systemLow = runCatching {
            val info = ActivityManager.MemoryInfo()
            context.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
            info.lowMemory
        }.getOrDefault(false)
    }

    @Synchronized fun releaseIdleModel(context: Context): Boolean {
        sample(context)
        return constrained()
    }

    @Synchronized fun directory(count: Int) { maxDirectory = maxOf(maxDirectory, count) }
    @Synchronized fun candidates(count: Int) { maxCandidates = maxOf(maxCandidates, count) }
    @Synchronized fun cooldown() { interrupted++ }
    @Synchronized fun dump(): String =
        "本次主进程 媒体任务堆采样次数=$checks 堆采样最大值=${maxUsed / 1048576}MB 堆上限=${Runtime.getRuntime().maxMemory()/1048576}MB " +
            "目录最大条数=$maxDirectory 转写轮次最大段数=$maxCandidates 压力延后=$delayed 中断冷却命中=$interrupted " +
            "主进程原生堆采样最大=${maxNative / 1048576}MiB 本地转写Java堆采样最大=${maxAsrHeap / 1048576}MiB " +
            "本地转写原生堆采样最大=${maxAsrNative / 1048576}MiB 系统低内存=$systemLow"

    @Synchronized fun deferScan(context: Context): Boolean {
        sample(context)
        if (!constrained()) return false
        delayed++
        return true
    }

    // Java 堆比例各自计算，不能把两个进程的上限或原生堆简单相加。
    @Synchronized fun constrained(runtime: Runtime = Runtime.getRuntime()): Boolean {
        val used = runtime.totalMemory() - runtime.freeMemory()
        checks++
        maxUsed = maxOf(maxUsed, used)
        constrained = limit(used, runtime.maxMemory(), constrained)
        return constrained || systemLow || remote.active(now())
    }

    fun limit(used: Long, maximum: Long, previous: Boolean): Boolean =
        used >= maximum * (if (previous) 70 else 85) / 100
}

internal class RemotePressure {
    private var until: Long? = null
    fun observe(heap: Long, maximum: Long, now: Long) {
        until = if (maximum > 0 && MediaWorkBudget.limit(heap, maximum, active(now))) now + 90_000L else null
    }
    fun active(now: Long) = until?.let { now < it } == true
    fun clear() { until = null }
}
