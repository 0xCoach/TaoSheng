package app.resound.envsound

import android.content.Context
import app.resound.transcribe.SharedSpeech
import app.resound.audio.SileroVad
import app.resound.audio.StreamingVad
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 复用随包 Silero 和批次内 session；每个文件重新清状态，PCM 直接来自073共享解码。 */
internal class EnvSoundGapExtractor(private val context: Context) {
    private var batch = false
    private var retained: SileroVad? = null
    @Synchronized fun beginBatch() { batch = true }
    @Synchronized fun endBatch() {
        batch = false
        val vad = retained
        retained = null
        vad?.close()
    }

    suspend fun extract(pcm: ShortArray, remember: ((ByteArray) -> Unit)? = null): EnvSoundGaps.Result {
        val coroutine = currentCoroutineContext()
        return extract(pcm, remember) { coroutine.ensureActive() }
    }

    // 开关批次在转写协程上，逐帧计算在环境音线程上。持有期间不能被另一线程关闭。
    @Synchronized private fun extract(pcm: ShortArray, remember: ((ByteArray) -> Unit)?, checkActive: () -> Unit): EnvSoundGaps.Result {
        val vad = retained ?: SileroVad(context).also { if (batch) retained = it }
        try {
            vad.reset()
            val collector = EnvSoundGaps.Collector()
            val count = SharedSpeech.count(pcm.size)
            val frames = if (remember != null && count > 0) ByteArray(count) else null
            var index = 0
            val consume = StreamingVad.FrameConsumer { frame, speech, _ ->
                checkActive()
                if (frames != null && index < count) frames[index++] = if (speech) 1 else 0
                collector.accept(frame.size, speech)
            }
            vad.accept(pcm, consume)
            vad.finish(consume)
            val result = collector.finish(pcm)
            if (frames != null && index == count) remember?.invoke(frames)
            return result
        } finally {
            if (!batch) vad.close()
        }
    }
}
