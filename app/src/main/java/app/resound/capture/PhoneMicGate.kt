package app.resound.capture

import android.media.AudioManager
import app.resound.diagnostics.FailureNotes
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest

/** 只管手机输入。系统静音时结束当前采集并等待状态变化，不修改系统开关。 */
internal class PhoneMicGate(private val read: () -> Boolean?) {
    private val muted = MutableStateFlow(false)

    fun refresh() {
        read()?.let { muted.value = it }
    }

    /** collectLatest 会等上一轮完成收尾再切换。撤销路由或暂停收音时一起取消。 */
    suspend fun run(waiting: suspend () -> Unit, record: suspend (resuming: Boolean) -> Unit) {
        refresh()
        var wasMuted = false
        muted.collectLatest { closed ->
            if (closed) {
                wasMuted = true
                waiting()
                awaitCancellation()
            } else {
                record(wasMuted)
            }
        }
    }

    companion object {
        const val DETAIL = "系统麦克风已关闭"

        /** 通话内的静音交给原有通话礼让处理，不能因为切换通话静音而重新抢麦。 */
        fun read(manager: AudioManager): Boolean? = try {
            when {
                !manager.isMicrophoneMute -> false
                manager.mode == AudioManager.MODE_NORMAL -> true
                else -> null
            }
        } catch (e: RuntimeException) {
            FailureNotes.record("capture/microphone-mute", e)
            null
        }
    }
}
