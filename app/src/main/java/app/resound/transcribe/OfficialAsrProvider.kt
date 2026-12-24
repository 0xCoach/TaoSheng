package app.resound.transcribe

import app.resound.official.OfficialCloudAsr
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

internal class OfficialAsrInvocation(
    scope: String,
    persistedId: String? = null,
    /** 这段录音在导入或重做时指定了官方转写 */
    val chosen: Boolean = false,
    val onFallback: suspend () -> Unit = {},
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<OfficialAsrInvocation>
    val requestId = persistedId ?: UUID.nameUUIDFromBytes(scope.encodeToByteArray()).toString()
}

internal class OfficialAsrProvider(
    private val cloud: OfficialCloudAsr,
    private val local: AsrProvider,
    private val networkAllowed: () -> Boolean,
) : AsrProvider {
    override suspend fun recognize(audio: AsrAudio, key: String, beforeAudio: suspend () -> Unit): AsrResult =
        withContext(Dispatchers.IO) {
            val invocation = currentCoroutineContext()[OfficialAsrInvocation]
            val segmentId = currentCoroutineContext()[SegmentTimings]?.segmentId
            val id = invocation?.requestId ?: UUID.randomUUID().toString()
            val result = cloud.recognize(id, segmentId, audio.format.lowercase(), audio.durationMillis, networkAllowed,
                readAudio = {
                    // 直接签名、上传原片段字节，避免生成额外的临时录音。
                    try { audio.file.takeIf { it.isFile && it.length() in 1..MAX_AUDIO_BYTES }?.readBytes() }
                    catch (_: IOException) { null }
                },
                beforeUpload = beforeAudio,
                chosen = invocation?.chosen == true,
                local = {
                    invocation?.onFallback?.invoke()
                    local.recognize(audio, "", beforeAudio)
                })
            if (audio.separateSpeakers) result
            else result.copy(sentences = result.sentences.map { it.copy(speakerTag = null) })
        }

    private companion object {
        const val MAX_AUDIO_BYTES = 10L * 1024 * 1024 // 与服务端 S7 默认上限一致，超过直接走本机
    }
}
