package app.resound.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
abstract class VoiceInputDao {
    @Insert abstract suspend fun segment(row: SegmentEntity): Long
    @Insert abstract suspend fun line(row: TranscriptLineEntity): Long
    @Query("SELECT l.* FROM transcript_lines l JOIN segments s ON s.id = l.segmentId WHERE s.sourceId != 'voice-input' AND l.voiceInputJson IS NULL AND l.startAt BETWEEN :from AND :to")
    abstract suspend fun micLines(from: Long, to: Long): List<TranscriptLineEntity>
    @Query("DELETE FROM transcript_lines WHERE id IN (:ids) AND voiceInputJson IS NULL") abstract suspend fun deleteLines(ids: List<Long>)
    @Query("SELECT * FROM transcript_lines WHERE voiceInputJson IS NOT NULL AND startAt BETWEEN :at - 1800000 AND :at ORDER BY startAt DESC, id DESC")
    abstract suspend fun recent(at: Long): List<TranscriptLineEntity>
    @Query("SELECT COUNT(*) FROM transcript_lines WHERE startAt >= :from AND startAt < :until AND voiceInputJson IS NOT NULL")
    abstract fun todayCount(from: Long, until: Long): Flow<Int>
    @Query("SELECT EXISTS(SELECT 1 FROM transcript_lines)")
    abstract fun changes(): Flow<Boolean>
    @Query("SELECT l.* FROM transcript_lines l JOIN segments s ON s.id=l.segmentId WHERE s.path=:token")
    abstract suspend fun byToken(token: String): TranscriptLineEntity?
    @Query("UPDATE transcript_lines SET voiceInputJson=:json, voiceInputPendingUntil=NULL WHERE id=:id AND voiceInputPendingUntil IS NOT NULL")
    abstract suspend fun finish(id: Long, json: String): Int
    @Query("UPDATE transcript_lines SET voiceInputPendingUntil=:until WHERE segmentId IN (SELECT id FROM segments WHERE path=:token) AND voiceInputPendingUntil IS NOT NULL")
    abstract suspend fun sent(token: String, until: Long)
    /** 接着说的那一段：把上一条更新成完整的一句（只改还没整理过的） */
    @Query("UPDATE transcript_lines SET text=:text WHERE id=:id AND digestedAt IS NULL")
    abstract suspend fun extend(id: Long, text: String): Int
    @Query("UPDATE transcript_lines SET voiceInputPendingUntil=NULL WHERE voiceInputPendingUntil >= -9223372036854775808")
    abstract suspend fun recover()
}
