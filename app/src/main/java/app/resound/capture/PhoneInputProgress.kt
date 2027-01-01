package app.resound.capture

import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeoutOrNull

/** 复用已有心跳。只看两次巡检之间的增量，曾经让麦丢弃的帧不会永久阻止自检。 */
internal class PhoneInputProgress {
    private var lastReceived = -1L
    private var lastProcessed = -1L
    private var since = 0L
    private var misses = 0

    private var closing: Job? = null
    val waitingForClose get() = closing?.isCompleted == false

    suspend fun closeStalled(input: Job): Boolean {
        closing = input
        return withTimeoutOrNull(8_000L) { input.cancelAndJoin(); true } == true
    }

    fun reset() {
        if (!waitingForClose) closing = null
        lastReceived = -1L
        misses = 0
    }

    fun stalled(phoneActive: Boolean, state: CaptureState, received: Long, processed: Long, now: Long): Boolean {
        if (!phoneActive || state != CaptureState.Recording && state != CaptureState.Listening) {
            reset()
            return false
        }
        if (received != lastReceived || processed != lastProcessed) {
            lastReceived = received
            lastProcessed = processed
            since = now
            misses = 0
            return false
        }
        // 调度阻塞后可能连续消费多个积压的巡检命令。
        if (++misses < 2 || now - since < 2 * CaptureTuning.HEARTBEAT_MS) return false
        reset()
        return true
    }
}
