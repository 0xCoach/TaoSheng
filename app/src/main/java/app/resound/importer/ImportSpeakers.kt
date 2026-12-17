package app.resound.importer

import app.resound.diagnostics.FailureNotes

import app.resound.data.writeTransaction
import app.resound.data.*
import app.resound.voiceprint.*
import kotlinx.coroutines.CancellationException
import java.io.File

internal object ImportSpeakerGroups {
    /** 先以最不相似的两组为中心，再按声纹相似度归并；不按编号取模或猜身份。 */
    fun two(vectors: List<FloatArray>): List<Int> {
        if (vectors.size <= 2) return vectors.indices.toList()
        var first = 0; var second = 1; var similarity = Float.MAX_VALUE
        for (i in vectors.indices) for (j in 0 until i) {
            val score = VoiceprintMath.cosine(vectors[i], vectors[j])
            if (score < similarity) { similarity = score; first = j; second = i }
        }
        var centers = listOf(vectors[first], vectors[second])
        var assignment = emptyList<Int>()
        repeat(8) {
            val next = vectors.map { if (VoiceprintMath.cosine(it, centers[0]) >= VoiceprintMath.cosine(it, centers[1])) 0 else 1 }
            if (next == assignment) return next
            assignment = next
            centers = (0..1).map { group -> vectors.filterIndexed { i, _ -> next[i] == group }
                .takeIf { it.isNotEmpty() }?.let(VoiceprintMath::representative) ?: centers[group] }
        }
        return assignment
    }
    fun channelNames(lines: List<TranscriptLineEntity>): List<TranscriptLineEntity> {
        val mine = lines.filter { it.speakerName == "我" }.mapNotNull { it.speakerTag }.distinct().singleOrNull()
        return lines.sortedWith(compareBy({ it.startAt }, { it.speakerTag }, { it.id })).map { line ->
            val name = if (mine == null) if (line.speakerTag == "channel:0") "左声道" else "右声道"
                else if (line.speakerTag == mine) "我" else "对方"
            line.copy(speakerName = name, speakerPersonId = if (name == "我") 0L else null,
                speakerScore = if (name == "我") line.speakerScore else null)
        }
    }
}

internal class ImportSpeakers(
    private val db: CaptureDatabase,
    private val readPcm: suspend (File) -> ShortArray,
    private val createEngine: () -> SpeakerEmbedding,
    private val reading: suspend (List<Long>, suspend () -> String?) -> String? = { _, block -> block() },
    private val commit: suspend (suspend () -> Unit) -> Unit = { it() },
) {
    /** 计算在锁外进行，期间整理、纠正或删除都可能改过原话；只改仍然存在且未变的句子的分人字段。 */
    private suspend fun save(record: ImportRecordRow, changed: Map<Long, (TranscriptLineEntity) -> TranscriptLineEntity>,
                             original: List<TranscriptLineEntity>) = commit {
        val dao = db.imports()
        db.writeTransaction {
            if (dao.get(record.id)?.revision != record.revision) return@writeTransaction
            val before = original.associateBy { it.id }
            for (line in dao.lines(record.id)) {
                val old = before[line.id] ?: continue
                if (line.speakerManual || line.speakerTag != old.speakerTag || line.speakerManual != old.speakerManual || line.startAt != old.startAt) continue
                changed[line.id]?.let { dao.line(it(line)) }
            }
        }
    }

    suspend fun prepare(record: ImportRecordRow): String? {
        val dao = db.imports()
        val lines = dao.lines(record.id)
        if (record.byChannel) {
            val named = ImportSpeakerGroups.channelNames(lines).associateBy { it.id }
            save(record, named.mapValues { (_, value) -> { line -> line.copy(speakerTag = value.speakerTag, speakerName = value.speakerName,
                speakerScore = value.speakerScore, speakerPersonId = value.speakerPersonId, speakerManual = value.speakerManual) } }, lines)
            return null
        }
        if (record.kind != ImportKind.Call.name || lines.isEmpty()) return null
        // 每段编号均从零重新开始，使用声纹对齐整份文件里的身份。
        val groups = lines.groupBy { it.segmentId to VoiceprintAudio.groupKey(it) }.values.toList()
        val segments = dao.segments(record.id)
        return reading(segments.map { it.id }) { align(record, lines, groups, segments) }
    }

    private suspend fun align(record: ImportRecordRow, lines: List<TranscriptLineEntity>, groups: List<List<TranscriptLineEntity>>,
                              segments: List<SegmentEntity>): String? {
        var model: SpeakerEmbedding? = null
        return try {
            val vectors = mutableMapOf<Pair<Long, String>, FloatArray>()
            for (segment in segments) {
                val selected = groups.filter { it.first().segmentId == segment.id }
                if (selected.isEmpty()) continue
                val pcm = readPcm(File(segment.path))
                for (group in selected) {
                    val windows = WindowedVoiceprint.windows(segment.startAt, segment.endAt, group).take(3)
                    val features = windows.mapNotNull { w ->
                        val from = ((w.start - segment.startAt) * 16).coerceIn(0, pcm.size.toLong()).toInt()
                        val to = ((w.end - segment.startAt) * 16).coerceIn(from.toLong(), pcm.size.toLong()).toInt()
                        val speech = VoiceprintAudio.trimSilence(pcm.copyOfRange(from, to))
                        if (speech.size < VoiceprintAudio.MIN_SAMPLES) null else {
                            val engine = model ?: createEngine().also { model = it }
                            engine.compute(speech)
                        }
                    }
                    if (features.isEmpty()) return "部分说话人有效人声不足，已保留原分人结果，未强行合并为两人"
                    vectors[segment.id to VoiceprintAudio.groupKey(group.first())] = VoiceprintMath.representative(features)
                }
            }
            val assignment = ImportSpeakerGroups.two(groups.map { vectors.getValue(it.first().segmentId to VoiceprintAudio.groupKey(it.first())) })
            save(record, groups.flatMapIndexed { index, group ->
                group.map { line -> line.id to { current: TranscriptLineEntity -> current.copy(speakerTag = "call:${assignment[index]}") } }
            }.toMap(), lines)
            null
        } catch (e: CancellationException) { throw e }
        catch (caught: Exception) {
            FailureNotes.record("importer/ImportSpeakers.kt:86", caught)
            "声纹合并暂不可用，已保留原分人结果，未强行合并为两人" }
        finally { (model as? AutoCloseable)?.close() }
    }
}
