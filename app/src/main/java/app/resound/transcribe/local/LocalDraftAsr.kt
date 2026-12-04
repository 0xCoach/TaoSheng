package app.resound.transcribe.local

import android.content.Context
import app.resound.capture.DraftCutter.Utterance
import app.resound.transcribe.AndroidTranscribeSettings
import app.resound.transcribe.AsrAudio
import app.resound.transcribe.AsrError
import app.resound.transcribe.AsrException
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 走同一条本机服务队列，在主进程做热词纠正。 */
internal class LocalDraftAsr(
    private val context: Context,
    private val settings: AndroidTranscribeSettings,
    hotwords: () -> List<String>,
) {
    private val correction by lazy { LocalHotwordCorrection(context, hotwords) }

    suspend fun recognize(sentence: Utterance, timing: DraftAsrTiming): String {
        val backend = settings.liveDraftBackend() ?: throw AsrException(AsrError.ModelMissing)
        val file = File.createTempFile("asr-shared-draft-", ".pcm", context.cacheDir)
        val result = try {
            val bytes = ByteBuffer.allocate(sentence.pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            bytes.asShortBuffer().put(sentence.pcm)
            file.writeBytes(bytes.array())
            val audio = AsrAudio(file, "pcm", sentence.pcm.size / 16L, separateSpeakers = false, pcmFile = file)
            LocalAsrConnection.get(context).recognizeDraft(audio, backend, settings.language.value, timing)
        } finally { check(file.delete() || !file.exists()) { "实时草稿临时音频删除失败" } }
        return correction.apply(result).sentences.joinToString(" ") { it.text }
    }
}
