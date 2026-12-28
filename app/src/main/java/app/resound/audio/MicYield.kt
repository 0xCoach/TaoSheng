package app.resound.audio

/**
 * 麦克风礼让规则（纯逻辑，便于单元测试）。返回暂时收不到声音的原因，null 表示可以正常收音。
 * 只认系统的静音信号：别的 App 同时录音、微信等网络通话时，系统仍把声音给涛声就照常收（要录下所有交互）；
 * 系统把涛声静音（例如前台 App 独占）时才算让出，此时收到的只是静音。
 * 卡 346：普通电话例外。响铃起就整轮放开麦克风和通话线路，挂断后再接回来；通话中系统本来也只给静音，
 * 占着不放、约 2 秒没数据又重开录音，会和电话抢线路。
 * 卡 367：微信等网络通话里被静音时，也整轮放开。反正只收得到静音，占着却会让有的手机（荣耀）自带的通话录音录不了。
 */
object MicYield {
    /** 只有本次录音申请的通信模式可豁免，真实响铃/电话始终算通话。只在被静音时用来区分原因，不用来决定让不让。 */
    fun inCall(mode: Int, ownCommunication: Boolean): Boolean =
        mode == android.media.AudioManager.MODE_RINGTONE || mode == android.media.AudioManager.MODE_IN_CALL ||
            (mode == android.media.AudioManager.MODE_IN_COMMUNICATION && !ownCommunication)

    /** 普通电话正在响铃或接通。微信等网络通话用的是通信模式，不在此列。 */
    fun phoneCall(mode: Int): Boolean = mode == android.media.AudioManager.MODE_RINGTONE || mode == android.media.AudioManager.MODE_IN_CALL
    /** 模式一直不恢复时的上限，防止个别系统卡在通话状态后再也不录 */
    const val CALL_LIMIT_MS = 4 * 60 * 60_000L

    const val PLAYBACK = BluetoothPlaybackYield.REASON
    const val IN_CALL = "通话中"
    const val OTHER_APP = "别的应用在用麦克风"

    /** 被系统静音就丢弃声音，等系统恢复（网络通话另外放开设备，见 [NetworkCallHold]）；[inCall] 只在被静音时才去问。 */
    fun whileOpen(silenced: Boolean, inCall: () -> Boolean): String? = when {
        !silenced -> null
        inCall() -> IN_CALL
        else -> OTHER_APP
    }
}

/**
 * 卡 367：网络通话里被系统静音、已放开麦克风后，还要不要继续等。
 * 通话状态结束就接着录；有的应用挂断后不退出通话状态，所以别的应用都不录音了也接着录，不会一直停着。
 * 每次通话新建一个。
 */
internal class NetworkCallHold(private val startedAt: Long, private val allowEarlyProbe: Boolean) {
    private var othersSeen = false
    private var quietSince: Long? = null
    fun waiting(mode: Int, othersRecording: Boolean?, now: Long): Boolean {
        if (mode != android.media.AudioManager.MODE_IN_COMMUNICATION || now - startedAt >= MicYield.CALL_LIMIT_MS) return false
        if (othersRecording == true) { othersSeen = true; quietSince = null; return true }
        // 查询失败不能算空闲。接通瞬间短暂静音、随后一直查到空闲时，允许提前试一次。
        // 再次被静音就沿用长退避，避免不断打断手机自带的通话录音。
        if (othersRecording == null || (!othersSeen && !allowEarlyProbe)) {
            quietSince = null
            return now - startedAt < UNSEEN_RETRY_MS
        }
        return now - (quietSince ?: now.also { quietSince = it }) < QUIET_MS
    }
    companion object {
        const val QUIET_MS = 2_000L
        const val UNSEEN_RETRY_MS = 5 * 60_000L
    }
}
