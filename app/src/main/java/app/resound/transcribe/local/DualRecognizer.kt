package app.resound.transcribe.local

import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult
import java.io.File

internal object DualNative {
    init { System.loadLibrary("taosheng_dual") }
    external fun open(file: String): Long
    external fun decode(handle: Long, pcm: FloatArray, language: Int, short: Boolean): IntArray
    external fun close(handle: Long)
}

internal fun dualPrompt(language: LocalAsrLanguage) = when (language) {
    LocalAsrLanguage.Auto -> 0
    LocalAsrLanguage.Chinese -> 3
    LocalAsrLanguage.English -> 4
    LocalAsrLanguage.Cantonese -> 7
    LocalAsrLanguage.Japanese -> 11
    LocalAsrLanguage.Korean -> 12
}

internal fun dualResult(ids: IntArray, vocab: List<String>): OfflineRecognizerResult {
    // CTC 输出按 token、帧号交错排列。前四个符号是模型提示。
    require(ids.size % 2 == 0)
    val count = (ids.size / 2 - 4).coerceAtLeast(0)
    val tokens = Array(count) { vocab[ids[8 + 2 * it]] }
    val timestamps = FloatArray(count) { (ids[9 + 2 * it] - 4).coerceAtLeast(0) * 0.06f }
    fun header(i: Int) = if (ids.size >= 6) vocab[ids[i * 2]] else ""
    return OfflineRecognizerResult(tokens.joinToString("").replace('▁',' ').trim(),
        tokens, timestamps, header(0), header(1), header(2), floatArrayOf())
}

/** 一个服务串行使用同一个 HTP 上下文。语言通过图输入传递。 */
internal class DualRecognizer(dir: File, spec: ModelSpec, libs: String) {
    private val vocab: List<String>
    private var handle: Long
    init {
        check(spec.modelHash == QnnPool.DUAL_HASH && ModelVerification.ensure(dir, spec))
        val tokens = File(dir, "tokens.txt")
        check(LocalModels.hash(tokens) == BundledAsr.TOKENS)
        vocab = tokens.readLines().mapIndexed { index, row ->
            require(row.substringAfterLast(' ').toInt() == index)
            row.substringBeforeLast(' ')
        }
        check(vocab.size == 25055)
        OfflineRecognizer.prependAdspLibraryPath(libs)
        handle = DualNative.open(File(dir, spec.modelName).absolutePath)
        check(handle != 0L)
    }
    fun decode(pcm: FloatArray, language: LocalAsrLanguage, short: Boolean): OfflineRecognizerResult {
        check(handle != 0L)
        return dualResult(DualNative.decode(handle, pcm, dualPrompt(language), short), vocab)
    }
    fun close() {
        if (handle != 0L) DualNative.close(handle)
        handle = 0L
    }
}
