package app.resound.push

import androidx.room.*
import app.resound.data.*
import app.resound.skills.SkillCardRow

data class PushLineOrigin(val id: Long, val eventId: Long?)

@Dao
abstract class PushDao {
    @Transaction open suspend fun <T> transaction(block: suspend () -> T): T = block()
    @Query("SELECT id, eventId FROM transcript_lines WHERE id IN (:ids)") abstract suspend fun lineOrigins(ids: List<Long>): List<PushLineOrigin>
    @Query("SELECT * FROM memory_events WHERE startAt >= :start ORDER BY startAt,id")
    abstract suspend fun events(start: Long): List<MemoryEventEntity>
    @Query("SELECT * FROM memory_events WHERE id IN (:ids)")
    abstract suspend fun references(ids: List<Long>): List<MemoryEventEntity>
    @Query("""SELECT i.* FROM memory_items i LEFT JOIN memory_events e ON e.id=i.eventId
        WHERE i.createdAt >= :start AND (e.id IS NULL OR e.deleted=0) AND i.deleted=0 ORDER BY i.createdAt,i.id""")
    abstract suspend fun items(start: Long): List<MemoryItemEntity>
    @Query("""SELECT i.* FROM memory_items i LEFT JOIN memory_events e ON e.id=i.eventId
        WHERE i.id IN (
            SELECT id FROM memory_items WHERE status='Accepted' AND (strongReminder=1 OR category IN ('待办','约定'))
            UNION SELECT i2.id FROM memory_events e2 JOIN memory_items i2 ON i2.eventId=e2.id WHERE e2.starred=1 AND e2.deleted=0)
        AND (e.id IS NULL OR e.deleted=0) AND i.deleted=0 ORDER BY i.createdAt,i.id""")
    abstract suspend fun reminderItems(): List<MemoryItemEntity>
    @Query("""SELECT i.* FROM memory_items i LEFT JOIN memory_events e ON e.id=i.eventId
        WHERE i.mergedInto IN (:ids) AND i.deleted=0 AND (e.id IS NULL OR e.deleted=0)""")
    abstract suspend fun repeatChildren(ids: List<Long>): List<MemoryItemEntity>
    @Query("SELECT * FROM skill_cards WHERE deletedAt IS NULL AND at >= :start ORDER BY at,id")
    abstract suspend fun cards(start: Long): List<SkillCardRow>
    @Query("SELECT * FROM reviews WHERE endDate >= :date ORDER BY startDate,id")
    abstract suspend fun reviews(date: String): List<ReviewEntity>
    @Query("SELECT l.* FROM transcript_lines l INDEXED BY index_transcript_lines_startAt CROSS JOIN segments s ON s.id = l.segmentId WHERE s.status = 'Done' AND l.startAt >= :start ORDER BY l.startAt, l.id") abstract suspend fun lines(start: Long): List<TranscriptLineEntity>

}
