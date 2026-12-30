package app.resound.voiceprint

import kotlin.math.*

/** CAM++ 的 Kaldi 80 维 fbank：16k、25ms/10ms、反射补边、零 dither、Povey。 */
class KaldiFbank {
    private class Filter(val first: Int, val weights: DoubleArray)

    // 只共享只读系数。每次调用独享工作区，跨帧复用时清空补零区和虚部。
    private companion object {
        val window = DoubleArray(400) { (0.5 - 0.5 * cos(2 * PI * it / 399)).pow(0.85) }
        val cosine = DoubleArray(256) { cos(-2 * PI / 512 * it) }
        val sine = DoubleArray(256) { sin(-2 * PI / 512 * it) }
        val filters = run {
            fun mel(hz: Double) = 1127 * ln(1 + hz / 700)
            val bins = DoubleArray(257) { mel(it * 16000.0 / 512) }
            val low = mel(20.0)
            val step = (mel(7600.0) - low) / 81
            Array(80) { m ->
                val left = low + step * m
                val center = left + step
                val right = center + step
                // 三角滤波器的支撑区间之外权重为零，区间内沿用原来的求和顺序。
                val first = bins.indexOfFirst { it > left }
                val end = bins.indexOfFirst { it >= right }
                Filter(first, DoubleArray(end - first) {
                    val hz = bins[first + it]
                    min((hz - left) / (center - left), (right - hz) / (right - center))
                })
            }
        }
    }

    fun compute(pcm: ShortArray, normalize: Boolean = true): Array<FloatArray> {
        val count = (pcm.size + 80) / 160
        if (count == 0) return emptyArray()
        val real = DoubleArray(512)
        val imag = DoubleArray(512)
        val power = DoubleArray(257)
        val features = Array(count) { frame ->
            real.fill(0.0, 400)
            imag.fill(0.0)
            var sum = 0.0
            for (i in 0 until 400) {
                var index = frame * 160 - 120 + i
                while (index < 0 || index >= pcm.size) {
                    index = if (index < 0) -index - 1 else 2 * pcm.size - 1 - index
                }
                real[i] = pcm[index] / 32768.0
                sum += real[i]
            }
            val mean = sum / 400
            for (i in 0 until 400) real[i] -= mean
            for (i in 399 downTo 1) real[i] -= 0.97 * real[i - 1]
            real[0] *= 0.03
            for (i in 0 until 400) real[i] *= window[i]
            fft(real, imag)
            for (k in power.indices) power[k] = real[k] * real[k] + imag[k] * imag[k]
            FloatArray(80) { m ->
                var energy = 0.0
                val filter = filters[m]
                for (k in filter.weights.indices) energy += power[filter.first + k] * filter.weights[k]
                ln(max(energy, 1.1920928955078125e-7)).toFloat()
            }
        }
        if (normalize) for (m in 0 until 80) {
            val mean = features.sumOf { it[m].toDouble() } / count
            for (frame in features) frame[m] = (frame[m] - mean).toFloat()
        }
        return features
    }
    private fun fft(r: DoubleArray, im: DoubleArray) {
        var j = 0
        for (i in 1 until r.size) {
            var bit = r.size shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) { val t = r[i]; r[i] = r[j]; r[j] = t }
        }
        var length = 2
        while (length <= r.size) {
            val stride = r.size / length
            for (base in r.indices step length) {
                for (k in 0 until length / 2) {
                    val a = base + k; val b = a + length / 2
                    val c = cosine[k * stride]; val s = sine[k * stride]
                    val tr = c * r[b] - s * im[b]; val ti = s * r[b] + c * im[b]
                    r[b] = r[a] - tr; im[b] = im[a] - ti
                    r[a] += tr; im[a] += ti
                }
            }
            length *= 2
        }
    }
}
