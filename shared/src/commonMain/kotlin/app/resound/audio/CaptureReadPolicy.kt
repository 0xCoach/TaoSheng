package app.resound.audio

/** 声波可见时维持交互节奏；无人订阅时合并为每秒约 5 次阻塞读。
 * 240 ms 恰好容纳 8 个 30 ms 输出帧，也远小于 2 秒的录音健康超时。
 */
object CaptureReadPolicy {
    const val INTERACTIVE_MS = 20
    const val BATCH_MS = 240
    fun durationMillis(levelObserved: Boolean) = if (levelObserved) INTERACTIVE_MS else BATCH_MS
    fun durationMillis(screenInteractive: Boolean, levelObserved: Boolean) =
        durationMillis(screenInteractive && levelObserved)
    fun samples(rate: Int, channels: Int, durationMillis: Int): Int =
        // 下限 960 是改前的读取长度（16 kHz 单声道约 60 毫秒）：有人看声波时与改前完全一样，不比原来更勤
        maxOf(960, rate * channels * durationMillis.coerceIn(INTERACTIVE_MS, BATCH_MS) / 1000)
}

/** 手机 PCM 的样本时钟：首次成功读取的末尾为时钟锚点，减去本批原生样本时长。
 * rawSamples 包含交错声道；输出是 16 kHz 单声道。转换器保留的不足 480 样本的尾巴
 * 仍属于同一条时间轴，不能只减本批已输出帧的长度。后续用累计样本推进，避免墙钟抖动。
 * 路由不匹配/让麦时与转换器一起 reset。时钟由平台注入，不猜回调次数。
 * 卡 372：系统暂停后台时会少收声音，只数样本会让后面的时间一直偏早。每批读完与墙钟核对，
 * 差出 [DRIFT_LIMIT_MS] 就重新对时；几秒内的差别是缓冲和调度抖动，不理会。
 */
class PcmBatchClock(private val rate: Int, private val channels: Int, private val nowMillis: () -> Long) {
    private var epoch: Long? = null
    private var emitted = 0L
    private var received = 0L
    /** 最近一次重新对时差了多少；正数表示按样本算的时间偏早 */
    var lastDriftMillis = 0L
        private set
    init { require(rate > 0 && channels in 1..2) }
    fun reset() { epoch = null; emitted = 0; received = 0 }
    /** 返回 true：时间已重新对过，和上一批接不上，调用方要另起一段 */
    fun readCompleted(rawSamples: Int): Boolean {
        require(rawSamples > 0)
        val start = nowMillis() - millis(rawSamples.toLong())
        val drift = epoch?.let { start - (it + millis(received)) }
        if (drift != null && drift in -DRIFT_LIMIT_MS..DRIFT_LIMIT_MS) { received += rawSamples; return false }
        epoch = start; emitted = 0; received = rawSamples.toLong()
        if (drift != null) lastDriftMillis = drift
        return drift != null
    }
    private fun millis(raw: Long) = raw * 1000 / (rate.toLong() * channels)
    fun nextFrame(samples: Int): Long {
        require(samples > 0)
        val start = checkNotNull(epoch) + emitted * 1000 / 16_000
        emitted += samples
        return start
    }
    companion object {
        /** 系统录音缓冲约 1 秒，正常抖动到不了这么大 */
        const val DRIFT_LIMIT_MS = 5_000L
    }
}
