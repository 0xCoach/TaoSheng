package app.resound.voiceprint

import android.content.Context
import app.resound.capture.CaptureTuning.SAMPLE_RATE
import app.resound.diagnostics.FailureNotes
import app.resound.transcribe.local.WindowedPcm
import app.resound.transcribe.local.LocalModels
import app.resound.transcribe.local.ModelVerification
import app.resound.audio.SileroVad
import app.resound.audio.StreamingVad
import com.k2fsa.sherpa.onnx.*
import java.io.File

/** 步长比例以 10 秒分析窗为基准。明确指定人数时保留原分割精度。 */
internal object DiarizationPolicy {
    const val DENSE = 0.1f
    const val WIDE = 0.3f

    fun shift(samples: Int, speakerCount: Int, loaded: Float): Float = when {
        speakerCount > 0 -> DENSE
        // 一个窗内没有滑动，直接沿用已有实例，避免短句触发来回加载。
        samples <= 10 * SAMPLE_RATE -> loaded
        samples <= 30 * SAMPLE_RATE -> DENSE
        else -> WIDE
    }

    fun threads(cores: Int) = (cores / 2).coerceIn(1, 2)
}

/** 一次批处理会话内复用分段模型；调用者负责串行使用和关闭。 */
class LocalSpeakerDiarizer(private val context: Context) : AutoCloseable {
    private var model: OfflineSpeakerDiarization? = null
    private var stamp: Long = -1
    private var clusters = -1
    private var shift = DiarizationPolicy.DENSE
    private var single: SingleWindow? = null
    private var singleStamp = -1L
    private var singleFailed = false
    private var precheckEmbedding: CampPlusEmbedding? = null
    var lastDecision: String = "完整"; private set
    fun turns(pcm: ShortArray, speakerCount: Int = -1, progress: (Int,Int) -> Unit): List<SpeakerTurns.Turn> =
        analyze(pcm.size, speakerCount, progress, { FloatArray(pcm.size) { pcm[it] / 32768f } },
            { start, n -> pcm.copyOfRange(start, start + n) }, null) { consume -> consume(pcm) }

    internal fun turns(pcm: WindowedPcm, speakerCount: Int, speech: List<IntRange>? = null,
        progress: (Int,Int) -> Unit): List<SpeakerTurns.Turn> =
        analyze(pcm.size, speakerCount, progress, { pcm.waveform(0, pcm.size) }, pcm::samples, speech, pcm::forEachBlock)

    private fun analyze(size: Int, speakerCount: Int, progress: (Int,Int) -> Unit,
        waveform: () -> FloatArray, read: (Int, Int) -> ShortArray, speech: List<IntRange>?,
        blocks: ((ShortArray) -> Unit) -> Unit): List<SpeakerTurns.Turn> {
        lastDecision = "完整"
        val spec=LocalModels.speakers
        if(speakerCount != 2 && !LocalModels.speakersEnabled(context)) {
            lastDecision = "关闭"
            return SpeakerTurns.partition(emptyList(),size,Int.MAX_VALUE)
        }
        val dir=LocalModels.directory(context,spec)
        check(ModelVerification.ensure(dir,spec))
        if (speakerCount < 1 && SpeakerPrecheck.ENABLED && confidentSingle(size, read, speech, blocks)) {
            lastDecision = "跳过"
            return listOf(SpeakerTurns.Turn(0, size, 0))
        }
        val segmentation=File(dir,spec.modelName)
        if (!singleFailed && speakerCount < 1 && size in 1..PyannoteFrames.WINDOW &&
            spec.modelHash == PyannoteFrames.MODEL_HASH) {
            val samples = waveform()
            val turns = singleWindow(segmentation, samples)
            if (turns != null) {
                progress(1, 1)
                return turns
            }
        }
        val nextShift = DiarizationPolicy.shift(size, speakerCount, shift)
        if (model == null || stamp != segmentation.lastModified() || clusters != speakerCount || shift != nextShift) {
            model?.release(); model = null
            val threads = DiarizationPolicy.threads(Runtime.getRuntime().availableProcessors())
            val embedding = CampPlusModel.file(context.cacheDir) { context.assets.open(CampPlusModel.ASSET) }
            model = OfflineSpeakerDiarization(config = OfflineSpeakerDiarizationConfig(
                segmentation = OfflineSpeakerSegmentationModelConfig(
                    pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(
                        model = segmentation.path, windowShiftRatio = nextShift,
                    ),
                    numThreads = threads,
                ),
                embedding = SpeakerEmbeddingExtractorConfig(model = embedding.path, numThreads = threads),
                clustering = FastClusteringConfig(numClusters = speakerCount, threshold = 0.7f),
                minDurationOn = 0.3f,
                minDurationOff = 0.3f,
            ))
            stamp = segmentation.lastModified()
            clusters = speakerCount
            shift = nextShift
        }
        val result=model!!.processWithCallback(waveform(),object:(Int,Int,Long)->Int {
            // JNI 要求 invoke(IIJ)Integer，显式对象保留该桥接方法。
            override fun invoke(done:Int,total:Int,arg:Long):Int {progress(done,total);return 0}
        })
        val ordered=result.sortedBy{it.start}.map{it.speaker}.distinct()
        return SpeakerTurns.partition(result.map {
            SpeakerTurns.Turn((it.start*16000).toInt(),(it.end*16000).toInt(),ordered.indexOf(it.speaker))
        },size,Int.MAX_VALUE)
    }
    /** 仅对当前模型启用。设备不支持单窗推理时，本轮余下任务全部走原生引擎。 */
    private fun singleWindow(file: File, samples: FloatArray): List<SpeakerTurns.Turn>? {
        try {
            val modified = file.lastModified()
            if (modified != singleStamp) {
                single?.close()
                single = null
                singleStamp = modified
            }
            val session = single ?: SingleWindow(file).also { single = it }
            return session.turns(samples)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            disableSingleWindow(e)
        } catch (e: LinkageError) {
            disableSingleWindow(e)
        }
        return null
    }

    private fun disableSingleWindow(error: Throwable) {
        singleFailed = true
        // 仅释放失败会话，原生引擎仍可继续处理完整录音。
        runCatching { single?.close() }
        single = null
        FailureNotes.record("voiceprint/单窗回退", error)
    }

    private fun confidentSingle(size: Int, read: (Int, Int) -> ShortArray, known: List<IntRange>?,
        blocks: ((ShortArray) -> Unit) -> Unit): Boolean {
        if (SpeakerPrecheck.windows(size).isEmpty()) return false
        return try {
            var offset = 0
            val speech = known ?: SileroVad(context).use { vad ->
                val ranges = mutableListOf<IntRange>()
                val consume = StreamingVad.FrameConsumer { frame, voiced, _ ->
                    if (voiced) ranges += offset until offset + frame.size
                    offset += frame.size
                }
                blocks { vad.accept(it, consume) }
                vad.finish(consume)
                ranges
            }
            SpeakerPrecheck.single(size, speech, SpeakerEmbedding { window ->
                val engine = precheckEmbedding ?: CampPlusEmbedding(context).also { precheckEmbedding = it }
                engine.compute(window)
            }) { read(it.first, it.last - it.first + 1) }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            // 预判不可用不阻断完整分人，也不能以“预判失败”作为单人的证据。
            runCatching {
                // 仅释放/清除临时资源；失败不改变已确定的业务结果，可忽略。
                 precheckEmbedding?.close() }; precheckEmbedding = null
            false
        }
    }
    override fun close() {
        model?.release()
        model = null
        stamp = -1
        single?.close()
        single = null
        precheckEmbedding?.close()
        precheckEmbedding = null
    }
    companion object {
        fun turns(context:Context,pcm:ShortArray,progress:(Int,Int)->Unit)=LocalSpeakerDiarizer(context).use{it.turns(pcm, progress = progress)}
    }
}
