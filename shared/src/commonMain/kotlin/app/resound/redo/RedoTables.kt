package app.resound.redo

import app.resound.skills.SkillCardRow

import androidx.room.*
import app.resound.data.*

@Entity(tableName = "redo_snapshot")
data class RedoSnapshotRow(@PrimaryKey val slot: Int = 1, val jobId: String, val at: Long, val payload: String, val applied: Boolean = false)

@Dao
interface RedoDao {
    /** 不读快照正文：整天重做的快照可能超过 2MB，一次读出会让数据库游标装不下而闪退 */
    @Query("SELECT slot, jobId, at, '' AS payload, applied FROM redo_snapshot WHERE slot = 1") suspend fun snapshotMeta(): RedoSnapshotRow?
    @Query("SELECT length(payload) FROM redo_snapshot WHERE slot = 1") suspend fun payloadLength(): Int?
    @Query("SELECT substr(payload, :from, :count) FROM redo_snapshot WHERE slot = 1") suspend fun payloadPart(from: Int, count: Int): String?
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun snapshot(row: RedoSnapshotRow)
    @Query("DELETE FROM redo_snapshot") suspend fun clear()
    @Query("SELECT * FROM memory_events WHERE deleted = 0 AND startAt >= :start - COALESCE((SELECT duration FROM history_bounds WHERE source='memory_events'), 1e25) AND startAt < :end AND endAt > :start ORDER BY startAt, id")
    suspend fun events(start: Long, end: Long): List<MemoryEventEntity>
    @Query("SELECT s.* FROM segments s WHERE ${RecordingOrigin.ID} IS :origin AND startAt >= :start - COALESCE((SELECT duration FROM history_bounds WHERE source='segments'), 1e25) AND startAt < :end AND endAt > :start ORDER BY startAt, id")
    suspend fun segments(start: Long, end: Long, origin: Long?): List<SegmentEntity>
    @Query("SELECT * FROM memory_items WHERE eventId IN (:ids)") suspend fun items(ids: List<Long>): List<MemoryItemEntity>
    @Query("SELECT * FROM transcript_lines WHERE eventId IN (:ids) ORDER BY startAt, id") suspend fun eventLines(ids: List<Long>): List<TranscriptLineEntity>
    // 专属纪要由导入或专题自行维护，不因同一时段的普通事件被重做而删除。
    @Query("""SELECT * FROM skill_cards WHERE deletedAt IS NULL
        AND id NOT IN (SELECT cardId FROM import_records WHERE cardId IS NOT NULL)
        AND id NOT IN (SELECT cardId FROM topics WHERE cardId IS NOT NULL AND sources != ',0,')""")
    suspend fun cards(): List<SkillCardRow>
    @Update suspend fun item(row: MemoryItemEntity)
}
