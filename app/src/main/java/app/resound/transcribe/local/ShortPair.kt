package app.resound.transcribe.local

import com.k2fsa.sherpa.onnx.OfflineRecognizerResult
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 两次都成功后才提交一个原始块。空结果交回长图，不把半句写入续转文件。 */
internal suspend fun decodeShortPair(
    pcm: FloatArray,
    at: Int,
    decode: (FloatArray) -> OfflineRecognizerResult,
): OfflineRecognizerResult? {
    require(at in 1 until pcm.size)
    require(senseVoiceFrames(maxOf(at, pcm.size - at)) in 1..ShortPause.MAX_FRAMES)
    fun checked(r: OfflineRecognizerResult, samples: Int): OfflineRecognizerResult? {
        if (r.text.none { it.isLetterOrDigit() } || r.tokens.size != r.timestamps.size ||
            r.tokens.isEmpty()) return null
        val times = r.timestamps
        for (i in times.indices) {
            val t = times[i]
            if (!t.isFinite() || t < 0 || (i > 0 && t < times[i - 1])) return null
            if (t >= samples / 16000f) {
                // 定长图会在补齐区末帧输出句末标点。标点跟随末字，正文越界则整块重识别。
                if (i == 0 || i != times.lastIndex || r.tokens[i] !in terminalMarks) return null
                return r.copy(timestamps = times.copyOf().apply { this[i] = this[i - 1] })
            }
        }
        return r
    }
    val first = checked(decode(pcm.copyOfRange(0, at)), at) ?: return null
    currentCoroutineContext().ensureActive()
    val second = checked(decode(pcm.copyOfRange(at, pcm.size)), pcm.size - at) ?: return null
    val offset = at / 16000f
    val tokens = first.tokens + second.tokens
    return first.copy(
        text = tokens.joinToString("").replace('▁',' ').trim(),
        tokens = tokens,
        timestamps = first.timestamps + FloatArray(second.timestamps.size) { second.timestamps[it] + offset },
    )
}

private val terminalMarks = setOf("。", "！", "？", ".", "!", "?")
