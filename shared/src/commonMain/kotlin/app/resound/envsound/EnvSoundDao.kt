package app.resound.envsound

import androidx.room.*
import app.resound.data.SegmentEntity
import app.resound.data.MemoryEventEntity
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "env_sounds", foreignKeys = [ForeignKey(entity = SegmentEntity::class, parentColumns = ["id"], childColumns = ["segmentId"], onDelete = ForeignKey
    .CASCADE)], indices = [Index("startAt")])
data class EnvSoundRow(@PrimaryKey val segmentId: Long, val startAt: Long, val endAt: Long,
    val path: String, val verdict: String, val reason: String?, val tags: String, val sounds: String,
    val scores: String, val skipped: Boolean, val markMedia: Boolean, val restored: Boolean = false,
    val reportedWrong: Boolean = false, val elapsedMs: Long = 0)

@Dao
interface EnvSoundDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insert(row: EnvSoundRow)
    @Query("SELECT * FROM env_sounds WHERE segmentId = :id") suspend fun get(id: Long): EnvSoundRow?
    @Query("""SELECT segmentId FROM env_sounds WHERE segmentId IN (:ids) AND reportedWrong=0
        AND (verdict='Media' OR (skipped=1 AND restored=0))""")
    suspend fun excludedRecordingIds(ids: List<Long>): List<Long>
    @Query("SELECT MAX(segmentId) FROM env_sounds") suspend fun lastSegmentId(): Long?
    @Query("SELECT * FROM env_sounds WHERE segmentId > :after AND segmentId <= :through ORDER BY segmentId LIMIT :limit")
    suspend fun historyBatch(after: Long, through: Long, limit: Int): List<EnvSoundRow>
    @Query("SELECT * FROM env_sounds WHERE segmentId IN (:ids) ORDER BY segmentId")
    suspend fun historyRows(ids: List<Long>): List<EnvSoundRow>
    @Query("DELETE FROM env_sounds WHERE segmentId IN (:ids)") suspend fun deleteHistoryRows(ids: List<Long>)
    @Insert suspend fun insertHistoryRows(rows: List<EnvSoundRow>)
    @Query("SELECT * FROM env_sounds WHERE startAt >= :start - COALESCE((SELECT duration FROM history_bounds WHERE source='env_sounds'), 1e25) AND startAt < :end AND endAt > :start AND reportedWrong = 0 ORDER BY startAt")
    suspend fun between(start: Long, end: Long): List<EnvSoundRow>
    @Query("SELECT * FROM env_sounds WHERE startAt >= :start - COALESCE((SELECT duration FROM history_bounds WHERE source='env_sounds'), 1e25) AND startAt < :end AND endAt > :start ORDER BY startAt")
    fun observeBetween(start: Long, end: Long): Flow<List<EnvSoundRow>>
    @Query("SELECT * FROM env_sounds WHERE startAt >= :start - COALESCE((SELECT duration FROM history_bounds WHERE source='env_sounds'), 1e25) AND startAt < :end AND endAt > :start ORDER BY startAt")
    suspend fun presentationRows(start: Long, end: Long): List<EnvSoundRow>
    @Query("SELECT * FROM env_sounds WHERE startAt >= :start ORDER BY startAt")
    fun observeSince(start: Long): Flow<List<EnvSoundRow>>
    @Query("SELECT * FROM env_sounds WHERE startAt >= :start ORDER BY startAt")
    suspend fun since(start: Long): List<EnvSoundRow>
    @Query("SELECT * FROM memory_events WHERE deleted = 0 AND startAt >= :start - COALESCE((SELECT duration FROM history_bounds WHERE source='memory_events'), 1e25) AND startAt < :end AND endAt > :start ORDER BY startAt DESC")
    fun eventsBetween(start: Long, end: Long): Flow<List<MemoryEventEntity>>
    @Query("SELECT * FROM memory_events WHERE deleted = 0 AND startAt >= :start - COALESCE((SELECT duration FROM history_bounds WHERE source='memory_events'), 1e25) AND startAt < :end AND endAt > :start ORDER BY startAt DESC")
    suspend fun presentationEvents(start: Long, end: Long): List<MemoryEventEntity>
    @Query("SELECT * FROM memory_events WHERE deleted = 0 AND id = :id")
    suspend fun presentationEvent(id: Long): MemoryEventEntity?
    /** 暂不整理：沿用外放的标记；手机自己外放为主的片段（不为 0）按外放设置走，不改 */
    @Query("UPDATE segments SET playbackDigest = 1 WHERE id = :id AND playbackDigest = 0") suspend fun hold(id: Long): Int
    /** 判断错了：放行因背景声暂不整理的片段；外放设置留下的不动 */
    @Query("UPDATE segments SET playbackDigest = 2 WHERE id = :id AND playbackDigest = 1 AND playbackMillis < (endAt - startAt + 1) / 2") suspend fun release(id: Long): Int
    @Query("UPDATE env_sounds SET restored = 1 WHERE segmentId = :id") suspend fun restored(id: Long)
    @Query("UPDATE env_sounds SET reportedWrong = 1, reason = CASE WHEN verdict IN ('Skipped','Skippable') THEN NULL ELSE reason END, verdict = CASE WHEN verdict IN ('Skipped','Skippable') THEN 'Keep' ELSE verdict END WHERE segmentId = :id") suspend fun wrong(id: Long)
    @Query("UPDATE segments SET status = 'Pending', attempts = 0, completedAt = NULL, error = NULL, nextRetryAt = NULL, firstFailedAt = NULL WHERE id = :id AND status = 'SkippedEnv'") suspend fun requeue(id: Long): Int
    @Query("UPDATE segments SET status = 'Pending', attempts = 0, completedAt = NULL, error = NULL, nextRetryAt = NULL, firstFailedAt = NULL WHERE id = :id AND status IN ('SkippedEnv', 'Failed', 'Quiet', 'Abandoned')") suspend fun requeueCorrection(id: Long): Int
    @Query("SELECT EXISTS(SELECT 1 FROM env_sounds WHERE startAt >= :start - COALESCE((SELECT duration FROM history_bounds WHERE source='env_sounds'), 1e25) AND startAt < :end AND endAt > :start AND markMedia = 1 AND reportedWrong = 0)") suspend fun media(start: Long, end: Long): Boolean
}
