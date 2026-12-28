package app.resound.importer

import app.resound.AppGraph
import app.resound.transcribe.TranscribeSource

import app.resound.audio.SegmentEncoder
import app.resound.capture.CaptureTuning
import app.resound.capture.SpeechSegmenter
import app.resound.data.CaptureDatabase
import app.resound.data.SegmentEntity
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal fun importStartAt(epoch: Long, sample: Long) = epoch + sample * 1000 / CaptureTuning.SAMPLE_RATE

/** VAD/切段只持有前滚；完整片段写 PCM 暂存，再复用录音编码器。 */
internal class ImportSegments(private val folder: File, private val id: String, private val epoch: Long, private val record: ImportRecordRow? = null,
    private val channel: Int? = null) : SpeechSegmenter.Sink, AutoCloseable {
    internal data class Piece(val pcm: File, val start: Long, val end: Long, val index: Int, val untilSample: Long)
    val ready = ArrayDeque<Piece>()
    var waitingForTail = false
        private set
    private var output: OutputStream? = null
    private val pcmBytes = ByteBuffer.allocate(CaptureTuning.PRE_ROLL_SAMPLES * 2).order(ByteOrder.LITTLE_ENDIAN)
    private val pcmShorts = pcmBytes.asShortBuffer()
    private var pcm: File? = null
    private var start = 0L
    private var index = 0
    init { folder.mkdirs() }
    override fun begin(startSample: Long) {
        start = importStartAt(epoch, startSample)
        pcm = File(folder, "$id-${index++}.pcm")
        output = pcm!!.outputStream().buffered()
    }
    override fun write(samples: ShortArray) = write(samples, 0, samples.size)
    override fun write(samples: ShortArray, offset: Int, count: Int) {
        pcmShorts.clear()
        pcmShorts.put(samples, offset, count)
        output!!.write(pcmBytes.array(), 0, count * 2)
    }
    override fun end(endSample: Long, keep: Boolean) {
        output?.close(); output = null
        val file = pcm ?: return
        if (keep) ready.addLast(Piece(file, start, importStartAt(epoch, endSample), index - 1, endSample)) else file.delete()
        pcm = null
    }

    /** 导入到五分钟边界时只等一个检测帧。文件在这里结束时，重叠的一秒不应单独转写。 */
    private fun full(piece: Piece) = piece.pcm.length() == CaptureTuning.MAX_SEGMENT_SAMPLES * 2L

    internal suspend fun joinFinalTail(db: CaptureDatabase, destination: File) {
        if (ready.size < 2) return
        val previous = ready[ready.lastIndex - 1]
        val tail = ready.last()
        val extra = tail.untilSample - previous.untilSample
        if (extra !in 1L..CaptureTuning.VAD_SAMPLES.toLong() || !full(previous) ||
            tail.index != previous.index + 1 || tail.end <= previous.end ||
            tail.pcm.length() != (CaptureTuning.PRE_ROLL_SAMPLES + extra) * 2L) return
        val path = File(destination, "$id-${previous.index}").path
        val stored = db.transcribe().importEndAt("$path.ogg", "$path.m4a")
        // 重启时旧版可能已经保存了前段但尚未保存尾段，不能跳过尚未入库的声音。
        if (stored != null && stored < tail.end) return
        if (stored == null) {
            val bytes = ByteArray(extra.toInt() * 2)
            RandomAccessFile(tail.pcm, "r").use { reader ->
                reader.seek(CaptureTuning.PRE_ROLL_SAMPLES * 2L)
                reader.readFully(bytes)
            }
            previous.pcm.appendBytes(bytes)
        }
        ready.removeLast()
        ready[ready.lastIndex] = previous.copy(end = tail.end, untilSample = tail.untilSample)
        tail.pcm.delete()
    }

    suspend fun save(db: CaptureDatabase, destination: File, asr: TranscribeSource? = null, decodedSamples: Long? = null): Int {
        waitingForTail = false
        if (ready.isEmpty()) return 0
        if (decodedSamples == null) joinFinalTail(db, destination)
        var saved = 0
        destination.mkdirs()
        while (ready.isNotEmpty()) {
            if (decodedSamples != null && ready.size == 1 &&
                decodedSamples - ready.first().untilSample <= CaptureTuning.VAD_SAMPLES && full(ready.first())) {
                waitingForTail = true
                break
            }
            val piece = ready.removeFirst()
            val base = File(destination, "$id-${piece.index}")
            try {
                // 重启重放时按导入 ID + 段号幂等，已转写且删除的音频也不会重新生成。
                if (!db.transcribe().hasImportPath(base.path + ".ogg", base.path + ".m4a")) {
                    val pending = ImportOrphans(destination).begin(base)
                    val audio = SegmentEncoder.encode(piece.pcm, base)
                    db.capture().segment(SegmentEntity(startAt = piece.start, endAt = piece.end, sourceId = "import", importRecordId = record?.id, importChannel = channel,
                        speakerCount = record?.let { ImportKindPolicy.speakers(ImportKind.valueOf(it.kind), it.byChannel) },
                        path = audio.path, sizeBytes = audio.length(), localAudio = 1, playbackMillis = 0, asrSource = asr?.name, separateSpeakers = if (record != null) ImportKindPolicy
                            .separate(ImportKind.valueOf(record.kind), record.byChannel) else if (AppGraph.isAsrSpeedReady) AppGraph.asrSpeed.effectiveSeparateSpeakers(piece.start) else null))
                    pending.forEach { it.delete() }
                }
                saved++
            } catch (e: Exception) {
                // 编码完成但入库失败不能留下没有清理策略的孤立录音。
                if (!db.transcribe().hasImportPath(base.path + ".ogg", base.path + ".m4a")) {
                    File(base.path + ".ogg").delete(); File(base.path + ".m4a").delete()
                }
                throw e
            } finally { piece.pcm.delete() }
        }
        return saved
    }
    override fun close() { output?.close(); pcm?.delete(); ready.forEach { it.pcm.delete() }; ready.clear() }
}
