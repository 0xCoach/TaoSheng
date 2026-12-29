package app.resound.transcribe

import java.io.File
import java.security.MessageDigest
import app.resound.capture.CaptureTuning
import java.util.concurrent.ConcurrentHashMap

/** 同一次共享解码、同版本默认 Silero 参数。每帧一个标记，随临时 PCM 同时失效。 */
class SharedSpeech internal constructor(internal val fingerprint: String, internal val frames: ByteArray) {
    internal fun ranges(samples: Int, expected: String): List<IntRange>? {
        if (frames.isEmpty() || fingerprint != expected || frames.size != count(samples)) return null
        val result = mutableListOf<IntRange>()
        var start = -1
        for (index in frames.indices) {
            val offset = index * CaptureTuning.VAD_SAMPLES
            when (frames[index].toInt()) {
                1 -> if (start < 0) start = offset
                0 -> if (start >= 0) { result += start until offset; start = -1 }
                else -> return null
            }
        }
        if (start >= 0) result += start until samples
        return result
    }
    internal companion object {
        fun count(samples: Int): Int {
            if (samples !in 6 * CaptureTuning.SAMPLE_RATE..(CaptureTuning.MAX_SEGMENT_SAMPLES + CaptureTuning.VAD_SAMPLES)) return 0
            return (samples + CaptureTuning.VAD_SAMPLES - 1) / CaptureTuning.VAD_SAMPLES
        }
    }
}

/** 只缓存文件路径和可选的人声判定，不持有整段数组。由流水线在声纹完成/失败/取消后释放。 */
class SharedPcmFiles(private val cacheDir: File, private val decode: suspend (File, File) -> Unit) {
    private val files = ConcurrentHashMap<String, File>()
    private val speech = ConcurrentHashMap<File, SharedSpeech>()
    private val requested = ConcurrentHashMap.newKeySet<String>()
    internal fun requestSpeech(source: File) { requested.add(source.absolutePath) }
    internal fun speech(source: File): SharedSpeech? = find(source)?.let { speech[it] }

    fun find(source: File): File? = files[source.absolutePath]?.takeIf { it.isFile }

    suspend fun prepare(source: File): ShortArray = prepare(source, null)

    internal suspend fun prepare(source: File, onRead: ((File, String) -> Unit)?): ShortArray {
        val pcm = find(source) ?: File.createTempFile("asr-shared-", ".pcm", cacheDir).also { target ->
            try { decode(source, target); files[source.absolutePath] = target }
            catch (e: Throwable) { target.delete(); throw e }
        }
        if (onRead == null || !requested.contains(source.absolutePath) || SharedSpeech.count((pcm.length() / 2).toInt()) == 0) return readPcm16(pcm)
        val digest = MessageDigest.getInstance("SHA-256")
        return readPcm16(pcm, digest).also { onRead(pcm, digest.digest().joinToString("") { "%02x".format(it) }) }
    }

    internal fun remember(source: File, decoded: File, activity: SharedSpeech) {
        if (find(source) == decoded) speech[decoded] = activity
    }

    suspend fun read(source: File, fallback: suspend (File) -> ShortArray): ShortArray =
        find(source)?.let(::readPcm16) ?: fallback(source)

    fun release(source: File) {
        requested.remove(source.absolutePath)
        files.remove(source.absolutePath)?.let { speech.remove(it); it.delete() }
    }
    fun clear() { files.keys.toList().forEach { release(File(it)) }; speech.clear(); requested.clear() }
}

/** 16k 单声道小端 PCM；一次只保留最终 ShortArray 和 8KB 缓冲。 */
internal fun readPcm16(file: File, digest: MessageDigest? = null): ShortArray {
    require(file.length() > 0 && file.length() % 2 == 0L && file.length() / 2 <= Int.MAX_VALUE)
    val result = ShortArray((file.length() / 2).toInt())
    java.io.DataInputStream(file.inputStream().buffered()).use { input ->
        val bytes = ByteArray(8192)
        val buffer = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        var offset = 0
        while (offset < result.size) {
            val count = minOf(bytes.size / 2, result.size - offset)
            input.readFully(bytes, 0, count * 2)
            digest?.update(bytes, 0, count * 2)
            buffer.rewind()
            buffer.get(result, offset, count)
            offset += count
        }
    }
    return result
}
