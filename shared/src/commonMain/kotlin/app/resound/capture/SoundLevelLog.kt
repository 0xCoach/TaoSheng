package app.resound.capture

import kotlin.math.log10
import kotlin.math.roundToInt

/** 一个采样区间的收音概况：只有音量和时长，不含任何声音或文字。音量单位 dBFS，越小越安静。 */
data class SoundLevel(val input: String, val averageDb: Int, val peakDb: Int, val abovePercent: Int, val speechSeconds: Int, val seconds: Int) {
    fun encode() = listOf(input, averageDb, peakDb, abovePercent, speechSeconds, seconds).joinToString(",")

    companion object {
        fun decode(text: String): SoundLevel? {
            val parts = text.split(',')
            val n = parts.drop(1).map { it.toIntOrNull() ?: return null }
            return if (n.size == 5) SoundLevel(parts[0], n[0], n[1], n[2], n[3], n[4]) else null
        }
    }
}

/** 累加人声检测已经算好的音量，不另外读声音。只在采集线程使用。 */
class SoundLevelMeter {
    private val inputs = linkedSetOf<String>()
    private var energy = 0.0
    private var peak = 0f
    private var above = 0L
    private var speech = 0L
    private var total = 0L

    fun accept(input: String, samples: Int, rms: Float, gate: Float, isSpeech: Boolean) {
        inputs.add(input)
        energy += rms.toDouble() * rms * samples
        if (rms > peak) peak = rms
        if (rms >= gate) above += samples
        if (isSpeech) speech += samples
        total += samples
    }

    /** 取出这一段并从零开始；这段时间没收到声音数据返回 null */
    fun take(): SoundLevel? {
        val result = if (total == 0L) null else SoundLevel(inputs.joinToString("+"), db(kotlin.math.sqrt(energy / total)), db(peak.toDouble()),
            (above * 100.0 / total).roundToInt(), seconds(speech), seconds(total))
        inputs.clear(); energy = 0.0; peak = 0f; above = 0; speech = 0; total = 0
        return result
    }

    private fun seconds(samples: Long) = (samples.toDouble() / CaptureTuning.SAMPLE_RATE).roundToInt()
    private fun db(rms: Double) = (20 * log10(rms.coerceAtLeast(0.00001))).roundToInt()
}

/** 问题记录里的收音情况：每小时一行，行首不写毫秒时间戳，免得长度超限时最先被省略。 */
object SoundLevelReport {
    const val HEADER = "每 10 分钟一组：时刻=平均音量/最高音量/超过安静门槛的时间占比/人声秒数；收音不满 9 分钟的另写秒数"

    data class Row(val hour: String, val minute: String, val level: SoundLevel?)

    fun lines(rows: List<Row>): List<String> = rows.groupBy { it.hour to it.level?.input }.map { (key, group) ->
        "${key.first}时 ${key.second ?: "没有收音"} " + group.joinToString(" ") { row ->
            row.level?.let { "${row.minute}=${it.averageDb}/${it.peakDb}/${it.abovePercent}%/${it.speechSeconds}s" +
                if (it.seconds < 540) "(${it.seconds}s)" else "" } ?: row.minute
        }
    }
}
