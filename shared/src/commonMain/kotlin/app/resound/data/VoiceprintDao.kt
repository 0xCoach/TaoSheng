package app.resound.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

data class MissingVoiceFile(val id: Long, val path: String)
data class VoiceprintPending(val id: Long, val imported: Boolean)
data class VoiceprintAudioPath(val id: Long, val path: String, val imported: Boolean)

internal const val RECOGNIZABLE_SEGMENT = "(separateSpeakers IS NULL OR separateSpeakers = 1 OR (importChannel IS NOT NULL AND (speakerCount IS NULL OR speakerCount != 0)))"
private const val PENDING_RECOGNITION = "sourceId != 'voice-input' AND status = 'Done' AND voiceprintProcessedAt IS NULL AND $RECOGNIZABLE_SEGMENT"

@Entity(tableName = "voiceprint_samples", indices = [Index(value = ["personId", "createdAt"]), Index("sourceLineId"), Index(value = ["source", "createdAt"]), Index(value = ["segmentId", "groupKey"], unique = true)])
data class VoiceprintSampleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val source: String, val sourceLineId: Long?, val segmentId: Long?, val groupKey: String?,
    val vector: ByteArray, val durationMillis: Long, val createdAt: Long,
    @ColumnInfo(defaultValue = "0") val personId: Long = 0,
)
@Entity(tableName = "voiceprint_exclusions", primaryKeys = ["segmentId", "groupKey"])
data class VoiceprintExclusionEntity(val segmentId: Long, val groupKey: String, val createdAt: Long)

@Entity(tableName = "voiceprint_people", indices = [Index(value = ["name"], unique = true), Index("createdAt")])
data class VoiceprintPersonEntity(@PrimaryKey(autoGenerate = true) val id: Long = 0, val name: String, val createdAt: Long)

/** 样本列表用：附带来源原话的文字和时间（原话已删则为 null） */
data class VoiceprintSampleRow(@Embedded val sample: VoiceprintSampleEntity, val text: String?, val lineStart: Long?, val segmentPath: String?)

data class VoiceprintSampleInput(val sampleId: Long, val sourceId: String?)

/** 仅作为归一化参照，不分配人物编号。 */
@Entity(tableName = "voiceprint_others", primaryKeys = ["segmentId", "groupKey"],
    indices = [Index(value = ["source", "recordedAt", "segmentId", "groupKey"])],
    foreignKeys = [ForeignKey(entity = SegmentEntity::class, parentColumns = ["id"],
        childColumns = ["segmentId"], onDelete = ForeignKey.CASCADE)])
data class VoiceprintOtherEntity(
    val segmentId: Long, val groupKey: String, val sourceLineId: Long, val source: String,
    val recordedAt: Long, val createdAt: Long, val vector: ByteArray,
)

data class QuestionLine(val id: Long, val segmentId: Long, val startAt: Long, val endAt: Long,
    val path: String, val speakerScore: Float?, val speakerPersonId: Long?)

private const val RECENT_OTHERS = """
    SELECT * FROM voiceprint_others WHERE source=:source AND (:skip IS NULL OR segmentId != :skip)
    ORDER BY recordedAt DESC, segmentId DESC, groupKey DESC LIMIT :limit
"""

@Dao
abstract class VoiceprintDao {
    @Query(RECENT_OTHERS)
    abstract suspend fun recentOthers(source: String, skip: Long?, limit: Int): List<VoiceprintOtherEntity>
    @Query(RECENT_OTHERS)
    abstract fun observeOthers(source: String, skip: Long?, limit: Int): Flow<List<VoiceprintOtherEntity>>
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun saveOther(row: VoiceprintOtherEntity)
    @Query("DELETE FROM voiceprint_others WHERE segmentId=:id AND groupKey=:key")
    abstract suspend fun removeOther(id: Long, key: String)
    @Query("DELETE FROM voiceprint_others WHERE segmentId=:id AND source='auto'")
    abstract suspend fun removeAutomaticOther(id: Long)
    @Query("""DELETE FROM voiceprint_others WHERE source='auto' AND rowid NOT IN
        (SELECT rowid FROM voiceprint_others WHERE source='auto'
        ORDER BY recordedAt DESC, segmentId DESC, groupKey DESC LIMIT :limit)""")
    abstract suspend fun trimOthers(limit: Int)
    @Query("DELETE FROM voiceprint_others")
    abstract suspend fun clearOthers()

    // 仅取排序字段，入选后再读原话。无编号的句子各自成组。
    @Query("""SELECT l.id, l.segmentId, l.startAt, l.endAt, s.path, l.speakerScore, l.speakerPersonId
        FROM transcript_lines l CROSS JOIN segments s ON s.id=l.segmentId
        WHERE l.startAt BETWEEN :since AND :until AND l.endAt-l.startAt BETWEEN 2000 AND 12000
        AND s.status='Done' AND s.sourceId!='voice-input' AND s.playbackMillis=0 AND s.playbackDigest=0
        AND s.localAudio IN (0,1) AND s.redoPending=0 AND l.voiceInputJson IS NULL AND l.speakerManual=0
        AND (l.speakerTag IS NULL OR l.speakerTag NOT LIKE 'uncertain:%') AND trim(l.text)!=''
        AND NOT EXISTS (SELECT 1 FROM privacy_file_cleanup WHERE path=s.path)
        AND NOT EXISTS (SELECT 1 FROM transcript_lines g WHERE g.segmentId=l.segmentId
            AND g.speakerTag=l.speakerTag AND (g.speakerManual=1 OR g.voiceInputJson IS NOT NULL))
        AND NOT EXISTS (SELECT 1 FROM voiceprint_samples v WHERE v.segmentId=l.segmentId
            AND v.groupKey=COALESCE('tag:'||l.speakerTag,'line:'||l.id))
        AND NOT EXISTS (SELECT 1 FROM voiceprint_others o WHERE o.segmentId=l.segmentId
            AND o.groupKey=COALESCE('tag:'||l.speakerTag,'line:'||l.id))
        AND NOT EXISTS (SELECT 1 FROM voiceprint_exclusions e WHERE e.segmentId=l.segmentId
            AND e.groupKey=COALESCE('tag:'||l.speakerTag,'line:'||l.id))
        ORDER BY l.startAt DESC, l.id DESC""")
    abstract suspend fun questionLines(since: Long, until: Long): List<QuestionLine>

    @Query("SELECT * FROM voiceprint_people ORDER BY id") abstract fun observePeople(): Flow<List<VoiceprintPersonEntity>>
    @Query("SELECT * FROM voiceprint_people ORDER BY id") abstract suspend fun people(): List<VoiceprintPersonEntity>
    @Insert abstract suspend fun insertPerson(row: VoiceprintPersonEntity): Long
    @Query("UPDATE voiceprint_people SET name = :name WHERE id = :id") abstract suspend fun renamePerson(id: Long, name: String)
    @Query("DELETE FROM voiceprint_people WHERE id = :id") abstract suspend fun deletePerson(id: Long)
    @Query("SELECT v.id AS sampleId, CASE WHEN v.source = 'enroll' THEN 'mic' ELSE s.sourceId END AS sourceId FROM voiceprint_samples v LEFT JOIN segments s ON s.id = v.segmentId")
    abstract suspend fun sampleInputs(): List<VoiceprintSampleInput>
    @Query("SELECT * FROM voiceprint_samples WHERE segmentId=:segment AND groupKey=:key ORDER BY id LIMIT 1")
    abstract suspend fun segmentSample(segment: Long, key: String): VoiceprintSampleEntity?
    @Query("SELECT * FROM voiceprint_samples ORDER BY id") abstract suspend fun allSamples(): List<VoiceprintSampleEntity>
    @Query("SELECT * FROM voiceprint_samples ORDER BY id") abstract fun observeAllSamples(): Flow<List<VoiceprintSampleEntity>>
    @Query("DELETE FROM voiceprint_samples WHERE personId = :id") abstract suspend fun clearPersonSamples(id: Long)
    @Query("UPDATE transcript_lines SET speakerName = :name WHERE speakerPersonId = :id AND voiceInputJson IS NULL") abstract suspend fun renameResults(id: Long, name: String)
    @Query("UPDATE transcript_lines SET speakerName = NULL, speakerScore = NULL, speakerPersonId = NULL, speakerManual = 0 WHERE speakerPersonId = :id AND voiceInputJson IS NULL") abstract suspend fun clearPersonResults(id: Long)
    @Query("UPDATE transcript_lines SET speakerName = :name, speakerScore = :score, speakerPersonId = :personId, speakerManual = :manual WHERE voiceInputJson IS NULL AND id IN (:ids) AND (:manual = 1 OR (speakerManual = 0 AND (speakerPersonId IS NOT NULL OR speakerName IS NULL OR speakerName = '我')))")
    abstract suspend fun identity(ids: List<Long>, personId: Long?, name: String?, score: Float?, manual: Boolean = false)

    @Query("SELECT * FROM voiceprint_samples WHERE personId = 0 ORDER BY id") abstract suspend fun samples(): List<VoiceprintSampleEntity>
    @Query("SELECT * FROM voiceprint_samples WHERE personId = 0 ORDER BY id") abstract fun observeSamples(): Flow<List<VoiceprintSampleEntity>>
    @Insert(onConflict = OnConflictStrategy.REPLACE) abstract suspend fun saveSample(sample: VoiceprintSampleEntity): Long
    @Query("DELETE FROM voiceprint_samples WHERE segmentId = :segmentId AND groupKey = :key")
    abstract suspend fun removeSample(segmentId: Long, key: String)
    /** 同时间按 id 保留较新的自动样本，永不触及 line/enroll。必须与插入同事务。 */
    @Query("DELETE FROM voiceprint_samples WHERE source = 'auto' AND id NOT IN (SELECT id FROM voiceprint_samples WHERE source = 'auto' ORDER BY createdAt DESC, id DESC LIMIT 40)")
    abstract suspend fun trimAutoSamples()
    @Query("DELETE FROM voiceprint_samples WHERE personId = 0") abstract suspend fun clearSamples()
    @Insert(onConflict = OnConflictStrategy.REPLACE) abstract suspend fun exclude(row: VoiceprintExclusionEntity)
    @Query("DELETE FROM voiceprint_exclusions WHERE segmentId = :segmentId AND groupKey = :key")
    abstract suspend fun unexclude(segmentId: Long, key: String)
    @Query("SELECT groupKey FROM voiceprint_exclusions WHERE segmentId = :segmentId")
    abstract suspend fun exclusions(segmentId: Long): List<String>
    @Query("DELETE FROM voiceprint_exclusions") abstract suspend fun clearExclusions()
    @Query("SELECT * FROM transcript_lines WHERE id = :id") abstract suspend fun line(id: Long): TranscriptLineEntity?
    @Query("""
        WITH personSamples AS (SELECT * FROM voiceprint_samples WHERE personId = :id)
        SELECT personSamples.*, origin.text AS text, origin.startAt AS lineStart, recording.path AS segmentPath
        FROM personSamples
        LEFT JOIN transcript_lines AS origin ON origin.id = personSamples.sourceLineId
        LEFT JOIN segments AS recording ON recording.id = origin.segmentId
        ORDER BY personSamples.createdAt DESC, personSamples.id DESC
    """)
    abstract fun observePersonSamples(id: Long): Flow<List<VoiceprintSampleRow>>
    @Query("SELECT * FROM voiceprint_samples WHERE id = :id") abstract suspend fun sample(id: Long): VoiceprintSampleEntity?
    @Query("DELETE FROM voiceprint_samples WHERE id = :id") abstract suspend fun deleteSample(id: Long)
    // 人物筛选可能没有匹配行，按时间索引扫描并逐行回表反而更慢。
    @Query("SELECT * FROM transcript_lines WHERE speakerPersonId = :id AND voiceInputJson IS NULL ORDER BY startAt DESC, id DESC LIMIT 100")
    abstract fun observePersonLines(id: Long): Flow<List<TranscriptLineEntity>>
    @Query("SELECT * FROM transcript_lines WHERE segmentId = :id ORDER BY startAt, id")
    abstract suspend fun lines(id: Long): List<TranscriptLineEntity>
    /** 卡 377：去掉说话人编号，这一句从此单独成组 */
    @Query("UPDATE transcript_lines SET speakerTag = NULL WHERE id = :id") abstract suspend fun detach(id: Long)
    @Query("SELECT EXISTS(SELECT 1 FROM segments WHERE $PENDING_RECOGNITION)")
    abstract suspend fun hasPending(): Boolean
    /** 重配时可能排着全部历史录音，只取编号；处理到哪段再读哪段。 */
    @Query("SELECT id, sourceId = 'import' AS imported FROM segments WHERE $PENDING_RECOGNITION ORDER BY startAt, id")
    abstract suspend fun pending(): List<VoiceprintPending>
    @Query("SELECT * FROM segments WHERE id = :id AND $PENDING_RECOGNITION")
    abstract suspend fun pendingSegment(id: Long): SegmentEntity?
    @Query("UPDATE transcript_lines SET speakerName = CASE WHEN speakerName IS NULL OR speakerName = '我' THEN :name ELSE speakerName END, speakerScore = :score WHERE voiceInputJson IS NULL AND id IN (:ids)")
    abstract suspend fun result(ids: List<Long>, name: String?, score: Float?)
    @Query("SELECT id,path FROM segments WHERE id IN (:ids) AND localAudio=-1 AND $PENDING_RECOGNITION")
    abstract suspend fun missingPending(ids: List<Long>): List<MissingVoiceFile>
    @Query("UPDATE segments SET voiceprintProcessedAt = :at WHERE id IN (:ids) AND localAudio=-1 AND $PENDING_RECOGNITION")
    abstract suspend fun finishMissing(ids: List<Long>, at: Long)
    @Query("UPDATE segments SET voiceprintProcessedAt = :at WHERE id = :id")
    abstract suspend fun processed(id: Long, at: Long)
    @Query("UPDATE segments NOT INDEXED SET voiceprintProcessedAt = NULL WHERE sourceId != 'voice-input' AND status = 'Done'")
    abstract suspend fun invalidate()
    /** 按编号分页，历史再长也只占一页内存。 */
    @Query("SELECT id, path, sourceId = 'import' AS imported FROM segments NOT INDEXED WHERE id > :after AND localAudio IN (0,1) AND sourceId != 'voice-input' AND status = 'Done' ORDER BY id LIMIT :limit")
    abstract suspend fun doneAudio(after: Long, limit: Int): List<VoiceprintAudioPath>
    /** 只让指定的段重新匹配（录音还在的那些；录音已删的段重跑也只是原样标记完成） */
    @Query("UPDATE segments SET voiceprintProcessedAt = NULL WHERE id IN (:ids)")
    abstract suspend fun invalidateSegments(ids: List<Long>)
    /** 阈值调整后按已有分数重新标“我”（只动声纹写的“我”，不碰其他名字） */
    @Query("UPDATE transcript_lines SET speakerName = CASE WHEN speakerScore >= :sure THEN '我' ELSE NULL END WHERE voiceInputJson IS NULL AND speakerManual = 0 AND speakerScore IS NOT NULL AND (speakerName IS NULL OR speakerName = '我')")
    abstract suspend fun relabel(sure: Float)
    @Query("UPDATE transcript_lines SET speakerName = CASE WHEN speakerName = '我' THEN NULL ELSE speakerName END, speakerScore = NULL, speakerPersonId = NULL, speakerManual = 0 WHERE voiceInputJson IS NULL AND (speakerPersonId = 0 OR speakerName = '我' OR (speakerPersonId IS NULL AND speakerManual = 0))")
    abstract suspend fun clearResults()
}
