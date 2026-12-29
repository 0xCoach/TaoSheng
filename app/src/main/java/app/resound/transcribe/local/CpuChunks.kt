package app.resound.transcribe.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive

/** 根据当前资源决定并行上限。小内存、低电、过热及省电模式均不额外派工。 */
internal fun cpuCeiling(
    cores: Int, spareModels: Int, constrained: Boolean, warm: Boolean,
    charging: Boolean, battery: Int
): Int {
    if (constrained || (!charging && battery in 0..20)) return 1
    return minOf(cores - 2, spareModels - 1, if (warm) 2 else if (charging) 4 else 3).coerceAtLeast(1)
}

/** 已预热的双线程模型复用内部工作池。仅充电、温度和资源都允许时再派一路。 */
internal fun cpuStreams(ceiling: Int, threads: Int): Int = when (threads) {
    1 -> ceiling
    2 -> if (ceiling == 4) 2 else 1
    else -> 1
}

/** 只观察本来就要识别的长录音，不做额外推理。每个服务进程重新评估，不持久化设备数据。 */
internal class CpuTuning {
    private data class Cost(val wall: Double, val cpu: Double)
    private val costs = arrayOfNulls<Cost>(5)
    private var cap = 4

    fun choose(frames: IntArray, ceiling: Int): Int {
        if (frames.size < 4) return 1
        var lanes = minOf(ceiling, cap, 4)
        // 先从中档测起。若新增一路不能明显缩短最长队列，保留较少的并发流。
        if (lanes == 4 && costs[3] == null) lanes = 3
        fun load(width: Int): Long {
            val plan = LongArray(width)
            for (size in frames) {
                var next = 0
                for (i in 1 until width) if (plan[i] < plan[next]) next = i
                plan[next] += size.toLong()
            }
            return plan.max()
        }
        while (lanes > 2 && load(lanes) * 100 >= load(lanes - 1) * 92) lanes--
        return lanes.coerceAtLeast(1)
    }

    fun observe(lanes: Int, frames: Int, wallMs: Long, cpuMs: Long) {
        if (lanes !in 2..4 || frames <= 0 || wallMs <= 0 || cpuMs <= 0) return
        val current = Cost(wallMs.toDouble() / frames, cpuMs.toDouble() / frames)
        val lower = costs[lanes - 1]
        // 降档后本进程不反复试升。累计 CPU 时间是开销信号，不能直接换算电量。
        if (cpuMs < wallMs * lanes * 0.60 ||
            lower != null && (current.wall >= lower.wall * 0.92 || current.cpu > lower.cpu * 1.03)) {
            cap = minOf(cap, lanes - 1)
        }
        costs[lanes] = current
    }
}

internal class CpuStreamFailure(cause: Throwable) : Exception(cause)

/** 独立流共用只读 CPU 模型。最多预取一块，按原序持久化，只从已提交的前缀恢复。 */
internal suspend fun <T : Any> decodeCpuChunks(
    first: Int, end: Int, lanes: Int, stopped: () -> Boolean,
    ceiling: () -> Int, decode: (Int) -> T, commit: (Int, T) -> Unit
) = coroutineScope {
    require(first in 0..end && lanes in 2..4)
    val workers = Dispatchers.Default.limitedParallelism(lanes)
    val pending = ArrayDeque<Deferred<T?>>()
    var next = first
    var width = lanes
    for (index in first until end) {
        ensureActive()
        if (stopped()) break
        if (index > first && next < end) width = minOf(width, ceiling()).coerceAtLeast(1)
        while (next < end && pending.size < (if (width == lanes) width + 1 else width)) {
            val at = next++
            pending.addLast(async(workers) {
                if (stopped()) return@async null
                try { decode(at) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { throw CpuStreamFailure(e) }
                catch (e: LinkageError) { throw CpuStreamFailure(e) }
            })
        }
        val value = pending.removeFirst().await() ?: break
        ensureActive()
        if (stopped()) break
        commit(index, value)
    }
}
