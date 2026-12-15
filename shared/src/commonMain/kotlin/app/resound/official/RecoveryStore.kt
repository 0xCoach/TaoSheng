package app.resound.official

import kotlinx.coroutines.flow.StateFlow

/** 当前码只属于签名所用的设备。找到的码未经用户确认不得用于请求。 */
data class SavedRecovery(val current: String? = null, val found: String? = null) {
    override fun toString() = "SavedRecovery(current=${current != null}, found=${found != null})"
}

interface RecoveryStore {
    val saved: StateFlow<SavedRecovery>
    fun dismiss()
    fun moved(device: String)

    /** 签名后、发出前同步落盘。没有明确回包就保持准备后的状态。 */
    fun begin(device: String, input: String?): Attempt

    interface Attempt {
        fun rejected(error: OfficialError)
        fun succeeded(code: String)
    }
}
