package app.resound.voiceprint

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import app.resound.capture.CaptureTuning.SAMPLE_RATE
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** pyannote 3.0 单窗分人，类别已经给出窗内说话人，无需跨窗聚类。仅串行使用。 */
internal class SingleWindow(model: File) : AutoCloseable {
    private val zeros = FloatArray(4096)
    private val env = OrtEnvironment.getEnvironment()
    private val buffer = ByteBuffer.allocateDirect(PyannoteFrames.WINDOW * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val session = OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(1)
        options.setInterOpNumThreads(1)
        options.setMemoryPatternOptimization(false)
        env.createSession(model.path, options)
    }

    fun turns(samples: FloatArray): List<SpeakerTurns.Turn> {
        val padded = PyannoteFrames.paddedSize(samples.size)
        require(samples.size in 1..padded && padded <= buffer.capacity())
        buffer.clear()
        try {
            buffer.put(samples)
            buffer.limit(padded)
            buffer.rewind()
            val shape = longArrayOf(1, 1, padded.toLong())
            OnnxTensor.createTensor(env, buffer, shape).use { input ->
                session.run(mapOf("x" to input)).use { result ->
                    val scores = result[0] as OnnxTensor
                    check(scores.info.shape.last() == 7L)
                    return PyannoteFrames.turns(scores.floatBuffer, samples.size)
                }
            }
        } finally {
            // 清空音频并恢复下一次短输入的尾部补零。
            buffer.clear()
            while (buffer.position() < samples.size) {
                buffer.put(zeros, 0, minOf(samples.size - buffer.position(), zeros.size))
            }
        }
    }

    override fun close() = session.close()
}

internal object PyannoteFrames {
    // 仅针对这个已验证的分割模型。更换模型后默认交给原生实现。
    const val MODEL_HASH = "220ad67ca923bef2fa91f2390c786097bf305bceb5e261d4af67b38e938e1079"
    const val WINDOW = 10 * SAMPLE_RATE
    // 很短的语音只需少量尾部静音。所有实际样本都要保留。
    fun paddedSize(samples: Int) = if (samples in 2 * SAMPLE_RATE..5 * SAMPLE_RATE) samples + SAMPLE_RATE / 2 else WINDOW

    // 7 类分别是静音、三个单人和两两重叠。位 0..2 代表本窗的三条轨道。
    private val tracks = intArrayOf(0, 1, 2, 4, 3, 5, 6)

    fun turns(scores: FloatBuffer, samples: Int): List<SpeakerTurns.Turn> {
        require(scores.hasRemaining() && scores.remaining() % 7 == 0)
        val activity = IntArray(scores.remaining() / 7) {
            var best = 0
            var peak = Float.NEGATIVE_INFINITY
            for (k in tracks.indices) {
                val v = scores.get()
                check(v.isFinite())
                if (v > peak) { best = k; peak = v }
            }
            tracks[best]
        }

        val regions = mutableListOf<SpeakerTurns.Turn>()
        // 16 kHz，帧中心从 991/2 样本开始，每 270 样本一帧。
        // 合并小于 300 ms 的间隔，保留大于 300 ms 的语音，与原先配置一致。
        fun at(frame: Int) = ((frame * (270f / 16000) + 991f / 32000) * 16000).toInt()
        for (id in 0..2) {
            var start = -1
            var end = -1
            fun append() {
                if ((end - start) * 270 > 4800) regions += SpeakerTurns.Turn(at(start), at(end), id)
            }
            for (i in activity.indices) {
                if (activity[i] and (1 shl id) == 0) continue
                if (start == -1 || (i - end) * 270 >= 4800) {
                    append()
                    start = i
                }
                end = minOf(i + 1, activity.lastIndex)
            }
            append()
        }
        regions.sortBy { it.start }
        val ids = regions.map { it.speaker }.distinct()
        return SpeakerTurns.partition(regions.map { it.copy(speaker = ids.indexOf(it.speaker)) }, samples, Int.MAX_VALUE)
    }
}
