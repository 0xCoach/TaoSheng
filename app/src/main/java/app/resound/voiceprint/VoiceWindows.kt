package app.resound.voiceprint

import app.resound.data.SegmentEntity
import app.resound.data.TranscriptLineEntity
import app.resound.voiceprint.VoiceprintFeatureCache.Feature
import app.resound.voiceprint.WindowedVoiceprint.Observation
import app.resound.voiceprint.WindowedVoiceprint.Window
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

/** 每次请求独占一个惰性模型。相同窗口只算一次，每段至多解码一次。 */
internal class VoiceWindows(
    private val cache: VoiceprintFeatureCache,
    private val readPcm: suspend (File) -> ShortArray,
    private val createEngine: () -> SpeakerEmbedding,
) : AutoCloseable {
    private val model = lazy(createEngine)
    override fun close() { if (model.isInitialized()) (model.value as? AutoCloseable)?.close() }

    data class Result(val observations: List<Observation>, val additions: Map<String, Feature>)

    suspend fun extract(segment: SegmentEntity, lines: List<TranscriptLineEntity>, windows: List<Window>,
                        canDecode: Boolean = true): Result {
        val file = File(segment.path)
        val keys = cache.key(segment, lines)
        var pcm: ShortArray? = null
        val additions = mutableMapOf<String, Feature>()
        val observations = windows.distinct().map { window ->
            currentCoroutineContext().ensureActive()
            val key = cache.windowKey(keys, window)
            val feature = cache.read(key) ?: if (!canDecode) null else {
                val audio = pcm ?: readPcm(file).also { pcm = it }
                currentCoroutineContext().ensureActive()
                val from = ((window.start - segment.startAt) * 16).coerceIn(0, audio.size.toLong()).toInt()
                val to = ((window.end - segment.startAt) * 16).coerceIn(from.toLong(), audio.size.toLong()).toInt()
                val speech = VoiceprintAudio.trimSilence(audio.copyOfRange(from, to))
                val vector = if (speech.size < VoiceprintAudio.MIN_SAMPLES) null
                    else VoiceprintMath.unit(model.value.compute(speech))
                Feature(vector, speech.size / 16L).also { additions[key] = it }
            }
            Observation(window, feature)
        }
        currentCoroutineContext().ensureActive()
        return Result(observations, additions)
    }
}

internal fun SegmentEntity.sameAudio(other: SegmentEntity?) = other != null && id == other.id &&
    path == other.path && startAt == other.startAt && endAt == other.endAt && sourceId == other.sourceId &&
    playbackMillis == other.playbackMillis && playbackDigest == other.playbackDigest &&
    redoPending == other.redoPending && status == other.status && separateSpeakers == other.separateSpeakers

/** 整理归属和自动认人可以并行变化，原话、分组与人工身份不能变。 */
internal fun List<TranscriptLineEntity>.sameSpeech(other: List<TranscriptLineEntity>) =
    size == other.size && indices.all { i ->
        val a = this[i]
        val b = other[i]
        a.id == b.id && a.segmentId == b.segmentId && a.startAt == b.startAt && a.endAt == b.endAt &&
            a.speakerTag == b.speakerTag && a.text == b.text && a.textEditedAt == b.textEditedAt &&
            a.voiceInputJson == b.voiceInputJson && a.speakerManual == b.speakerManual &&
            (!a.speakerManual || (a.speakerPersonId == b.speakerPersonId && a.speakerName == b.speakerName))
    }
