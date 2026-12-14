package app.resound.scheduling

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex

data class PipelineRequest(val mode: String = PipelineModes.AUTO, val periodic: Boolean = false,
                           val manual: Boolean = false, val merging: Boolean = false, val batched: Boolean = false) {
    val automatic: Boolean get() = periodic || mode in listOf(PipelineModes.AUTO, PipelineModes.TRANSCRIBE,
        PipelineModes.DIGEST, PipelineModes.TIMED)
    val periodicFallback: Boolean get() = PipelineModes.periodic(mode, periodic)
}

sealed interface PipelineOffer {
    val retry: Boolean
    data object Skipped : PipelineOffer { override val retry = false }
    data class Busy(override val retry: Boolean) : PipelineOffer
    data class Completed(val result: PipelineResult, override val retry: Boolean) : PipelineOffer
}

/** 只有可连续并入录音的实时轮需要给攒批和周期入口让路。等锁后再判断是否到期。 */
class PipelineGate {
    val mutex = Mutex()
    private val mergingOwner = Any()
    private val waiting = MutableStateFlow(0)
    val shouldYield: Boolean get() = waiting.value > 0

    suspend fun offer(request: PipelineRequest, decide: () -> PipelineDue.Decision,
                      execute: suspend (PipelineDue.Decision.Run?) -> PipelineResult): PipelineOffer {
        if (request.mode == PipelineModes.REVIEW) mutex.lock()
        else if (!mutex.tryLock(if (request.merging) mergingOwner else null)) {
            if (!(request.periodic || request.batched) || !mutex.holdsLock(mergingOwner))
                return PipelineOffer.Busy(!request.periodicFallback)
            // 直接在同一把锁上排队，避免解锁后与下一轮实时消费反复抢锁。
            waiting.update { it + 1 }
            try { mutex.lock() } finally { waiting.update { it - 1 } }
        }
        try {
            val due = if (request.automatic) decide() as? PipelineDue.Decision.Run ?: return PipelineOffer.Skipped else null
            val result = execute(due)
            val retry = when {
                request.periodicFallback -> false
                request.automatic -> result.retry && !result.blocked
                else -> result.retry
            }
            return PipelineOffer.Completed(result, retry)
        } finally { mutex.unlock() }
    }

    suspend fun runIfDue(decide: () -> PipelineDue.Decision, execute: suspend (PipelineDue.Decision.Run) -> Unit): Boolean =
        offer(PipelineRequest(), decide) { due -> execute(requireNotNull(due)); PipelineResult() } is PipelineOffer.Completed
}
