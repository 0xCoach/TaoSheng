package app.resound.topic

import androidx.sqlite.execSQL
import androidx.room.*
import androidx.sqlite.SQLiteConnection
import app.resound.data.*
import app.resound.topic.core.TopicPolicy as CoreTopicPolicy
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "topics", indices = [Index("status"), Index("createdAt")])
data class TopicRow(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val kind: String, val name: String?, val status: String, val createdAt: Long,
    val plannedStartAt: Long? = null, val plannedEndAt: Long? = null, val repeatRule: Int? = null,
    val eventId: Long? = null, val cardId: Long? = null, val error: String? = null, val revision: Long = 0,
    // 下列少量恢复元数据也进备份，避免进程重启丢失用户修改或重复提醒。
    val quietOverride: Boolean = false, val retainedItemIds: String = "[]", val starred: Boolean = false,
    val quietNotifiedAfter: Long? = null, val endingNotifiedAt: Long? = null,
    @ColumnInfo(defaultValue = "',0,'") val sources: String = TopicSources.PHONE,
)
@Entity(tableName = "topic_spans", indices = [Index("topicId"), Index("startAt")], foreignKeys = [
    ForeignKey(entity = TopicRow::class, parentColumns = ["id"], childColumns = ["topicId"], onDelete = ForeignKey.CASCADE)])
data class TopicSpanRow(@PrimaryKey(autoGenerate = true) val id: Long = 0,
    val topicId: Long, val startAt: Long, val endAt: Long? = null)
@Entity(tableName = "topic_marks", indices = [Index("at"), Index("topicId")], foreignKeys = [
    ForeignKey(entity = TopicRow::class, parentColumns = ["id"], childColumns = ["topicId"], onDelete = ForeignKey.CASCADE)])
data class TopicMarkRow(@PrimaryKey(autoGenerate = true) val id: Long = 0, val topicId: Long, val at: Long)
data class TopicGroup(@Embedded val row: TopicRow,
    @Relation(parentColumn = "id", entityColumn = "topicId") val spans: List<TopicSpanRow>,
    @Relation(parentColumn = "id", entityColumn = "topicId") val marks: List<TopicMarkRow>) {
    fun topic() = Topic(row.id, TopicKind.valueOf(row.kind), row.name, TopicStatus.valueOf(row.status), row.createdAt,
        row.plannedStartAt, row.plannedEndAt, CoreTopicPolicy.days(row.repeatRule),
        spans.sortedBy { it.startAt }.map { TopicSpan(it.id, it.startAt, it.endAt) },
        marks.sortedBy { it.at }.map { TopicMark(it.id, it.at) }, row.eventId, row.cardId, row.error, row.revision, row.quietOverride)
    fun deadline(): Long = row.plannedEndAt ?: ((spans.minOfOrNull { it.startAt } ?: row.createdAt) + CoreTopicPolicy.MAX_DURATION)
}

/** 所有归属查询按原话的开始时刻；相邻专题共享边界时一句只归一个专题。 */
internal const val OUTSIDE_TOPICS = """NOT EXISTS (SELECT 1 FROM topic_spans ts CROSS JOIN topics t ON t.id = ts.topicId
    WHERE ts.id IN (SELECT id FROM topic_spans WHERE startAt>=l.startAt-COALESCE((SELECT duration FROM history_bounds WHERE source='topic_spans'),1e25) AND startAt<=l.startAt
            UNION ALL SELECT duration FROM history_bounds WHERE source GLOB 'topic_open:*') AND t.status != 'Cancelled' AND ${TopicSources.MATCH} AND l.startAt >= ts.startAt AND l.startAt < COALESCE(ts.endAt, t.plannedEndAt,
        (SELECT MIN(initial_span.startAt) + 14400000 FROM topic_spans initial_span WHERE initial_span.topicId = t.id)))"""

data class EventSource(val eventId: Long, val originId: Long?)

data class TopicSegmentProgress(val id: Long, val status: String, val voiceprintProcessedAt: Long?)

@Dao
interface TopicDao {
    @Transaction @Query("SELECT * FROM topics WHERE status IN ('Running', 'Paused') ORDER BY createdAt, id LIMIT 1")
    fun observeCurrent(): Flow<TopicGroup?>
    @Query("SELECT id FROM topics WHERE status IN ('Running', 'Paused', 'Ended', 'Summarizing') ORDER BY id")
    fun observePendingIds(): Flow<List<Long>>
    // 先取相关时段，再走已有时间索引，避免 ORDER BY id 诱导扫描全部 segments。
    @Query("""SELECT DISTINCT s.id, s.status, s.voiceprintProcessedAt FROM topic_spans ts CROSS JOIN topics t ON t.id=ts.topicId
        CROSS JOIN segments s INDEXED BY index_segments_startAt
        WHERE ts.topicId IN (:ids) AND ${TopicSources.MATCH} AND s.startAt>=ts.startAt-COALESCE((SELECT duration FROM history_bounds WHERE source='segments'),1e25) AND s.startAt < COALESCE(ts.endAt, 9223372036854775807) AND s.endAt > ts.startAt ORDER BY s.id""")
    fun observeProgress(ids: List<Long>): Flow<List<TopicSegmentProgress>>
    /** 与 TopicEngine 的 Done 补整理判断一致；保留补落盘、恢复转写和新原话的唤醒。 */
    @Query("""SELECT t.id FROM topics t WHERE t.status = 'Done' AND EXISTS (
        SELECT 1 FROM topic_spans ts CROSS JOIN transcript_lines l ON l.startAt >= ts.startAt AND l.startAt < ts.endAt
        CROSS JOIN segments s ON s.id = l.segmentId WHERE ts.topicId = t.id AND ${TopicSources.MATCH} AND s.status = 'Done'
        AND l.voiceInputPendingUntil IS NULL AND (l.eventId IS NOT t.eventId OR l.digestedAt IS NULL)) ORDER BY t.id""")
    fun observeLateTranscriptIds(): Flow<List<Long>>
    @Transaction @Query("SELECT * FROM topics ORDER BY createdAt,id LIMIT 256")
    suspend fun firstHistoryPage():List<TopicGroup>
    @Transaction @Query("SELECT * FROM topics WHERE (createdAt,id)>(:at,:id) ORDER BY createdAt,id LIMIT 256")
    suspend fun nextHistoryPage(at:Long,id:Long):List<TopicGroup>
    @Transaction @Query("SELECT * FROM topics WHERE id=:id")
    fun observeById(id: Long): Flow<TopicGroup?>
    @Transaction @Query("SELECT * FROM topics WHERE status='Scheduled' ORDER BY plannedStartAt,createdAt,id")
    fun observePlanned(): Flow<List<TopicGroup>>
    // 开放片段的截止时间仍由 TopicGroup.deadline 决定。
    @Transaction @Query("""SELECT * FROM topics WHERE (createdAt>=:start AND createdAt<:end) OR id IN
        (SELECT topicId FROM topic_spans WHERE startAt<:end AND (endAt IS NULL OR endAt>:start))
        ORDER BY createdAt,id""")
    fun observeDayCandidates(start: Long, end: Long): Flow<List<TopicGroup>>
    @Transaction @Query("SELECT * FROM topics ORDER BY createdAt, id") fun observeAll(): Flow<List<TopicGroup>>
    @Transaction @Query("SELECT * FROM topics WHERE status IN (:states) ORDER BY createdAt,id")
    suspend fun byStates(states:List<String>):List<TopicGroup>
    @Transaction @Query("SELECT * FROM topics WHERE status!='Cancelled' AND instr(sources, ',' || :source || ',')>0")
    suspend fun usingSource(source: Long): List<TopicGroup>
    @Transaction @Query("SELECT * FROM topics WHERE id IN (:ids) ORDER BY createdAt,id")
    suspend fun byIds(ids:List<Long>):List<TopicGroup>
    @Query("SELECT EXISTS(SELECT 1 FROM topics WHERE status IN (:states))")
    suspend fun hasStates(states:List<String>):Boolean
    @Transaction @Query("SELECT * FROM topics ORDER BY createdAt, id") suspend fun all(): List<TopicGroup>
    @Transaction @Query("SELECT * FROM topics WHERE id = :id") suspend fun get(id: Long): TopicGroup?
    @Insert suspend fun insert(row: TopicRow): Long
    @Update suspend fun update(row: TopicRow)
    @Insert suspend fun span(row: TopicSpanRow): Long
    @Insert suspend fun mark(row: TopicMarkRow): Long
    @Query("DELETE FROM topic_marks WHERE id = :markId AND topicId = :topicId") suspend fun unmark(topicId: Long, markId: Long)
    @Query("UPDATE topic_spans SET endAt = MAX(startAt, :at) WHERE topicId = :id AND endAt IS NULL") suspend fun closeSpan(id: Long, at: Long)
    @Query("DELETE FROM topic_spans WHERE topicId = :id") suspend fun deleteSpans(id: Long)
    /** 时段和重点靠外键级联一起删 */
    @Query("DELETE FROM topics WHERE id = :id") suspend fun deleteTopic(id: Long)
    @Query("""SELECT EXISTS(SELECT 1 FROM topic_spans ts CROSS JOIN topics t ON t.id = ts.topicId
        WHERE ts.id IN (SELECT id FROM topic_spans WHERE startAt>=:at-COALESCE((SELECT duration FROM history_bounds WHERE source='topic_spans'),1e25) AND startAt<=:at
            UNION ALL SELECT duration FROM history_bounds WHERE source GLOB 'topic_open:*') AND instr(t.sources, ',' || COALESCE(:source,0) || ',') > 0 AND t.kind = 'Training' AND t.status NOT IN ('Cancelled', 'Scheduled') AND :at >= ts.startAt
        AND :at < COALESCE(ts.endAt, t.plannedEndAt, (SELECT MIN(s.startAt) + 14400000 FROM topic_spans s WHERE s.topicId = t.id)))""")
    suspend fun trainingForSource(at: Long, source: Long?): Boolean
    suspend fun trainingAt(at: Long) = trainingForSource(at, null)
    // 只有起点上界，不能补起点下界漏掉跨区间原话；表扫描比大范围索引回表更省。
    @Query("SELECT MAX(l.endAt) FROM transcript_lines l CROSS JOIN segments s ON s.id=l.segmentId WHERE ${RecordingOrigin.ID} IS NULL AND l.digestedAt IS NOT NULL AND l.startAt >= :start - COALESCE((SELECT duration FROM history_bounds WHERE source='transcript_lines'), 1e25) AND l.startAt < :end AND l.endAt > :start")
    suspend fun digestedUntil(start: Long, end: Long): Long?
    // 重叠时段仍只返回一份原话（原EXISTS语义），先按小区间定位时间索引。
    @Query("""SELECT DISTINCT l.* FROM topic_spans ts CROSS JOIN topics t ON t.id=ts.topicId
        CROSS JOIN transcript_lines l INDEXED BY index_transcript_lines_startAt
        CROSS JOIN segments s ON s.id = l.segmentId
        WHERE ts.topicId = :id AND ${TopicSources.MATCH} AND l.startAt >= ts.startAt AND l.startAt < COALESCE(ts.endAt, 9223372036854775807)
        AND s.status = 'Done' AND l.voiceInputPendingUntil IS NULL ORDER BY l.startAt, l.id""") suspend fun lines(id: Long): List<TranscriptLineEntity>
    @Query("""SELECT DISTINCT s.* FROM topic_spans ts CROSS JOIN topics t ON t.id=ts.topicId CROSS JOIN segments s
        WHERE ts.topicId = :id AND ${TopicSources.MATCH} AND s.startAt >= ts.startAt - COALESCE((SELECT duration FROM history_bounds WHERE source='segments'),1e25)
        AND s.startAt < COALESCE(ts.endAt, :now) AND s.endAt > ts.startAt ORDER BY s.startAt, s.id""")
    suspend fun segments(id: Long, now: Long): List<SegmentEntity>
    // 无原话的旧事件沿用手机来源，不能仅因同一时段有导入就归到导入上。
    @Query("""SELECT DISTINCT e.id AS eventId, ${RecordingOrigin.ID} AS originId FROM memory_events e
        LEFT JOIN transcript_lines l ON l.eventId=e.id LEFT JOIN segments s ON s.id=l.segmentId
        WHERE e.id IN (:ids)""")
    suspend fun eventSources(ids: List<Long>): List<EventSource>

    @Query("""SELECT * FROM memory_events WHERE deleted = 0 AND startAt >= :start - COALESCE((SELECT duration FROM history_bounds WHERE source='memory_events'), 1e25) AND startAt < :end AND endAt > :start
        AND id NOT IN (SELECT eventId FROM topics WHERE eventId IS NOT NULL AND status != 'Cancelled')
        AND NOT EXISTS (SELECT 1 FROM transcript_lines l CROSS JOIN segments s ON s.id=l.segmentId
            WHERE l.eventId=memory_events.id AND instr(:sources, ',' || COALESCE(${RecordingOrigin.ID},0) || ',')=0)
        AND (instr(:sources, ',0,')>0 OR EXISTS (SELECT 1 FROM transcript_lines WHERE eventId=memory_events.id))
        ORDER BY startAt, id""")
    suspend fun ordinaryEvents(start: Long, end: Long, sources: String = TopicSources.PHONE): List<MemoryEventEntity>
    @Query("SELECT COUNT(*) FROM transcript_lines WHERE eventId=:event")
    suspend fun eventLineCount(event: Long): Int
    @Query("SELECT * FROM memory_items WHERE eventId IN (:ids)") suspend fun eventItems(ids: List<Long>): List<MemoryItemEntity>
    @Query("SELECT * FROM memory_items WHERE id IN (:ids)") suspend fun items(ids: List<Long>): List<MemoryItemEntity>
    @Query("UPDATE memory_items SET eventId = :eventId WHERE id IN (:ids)") suspend fun attachItems(ids: List<Long>, eventId: Long?)
    @Query("DELETE FROM memory_items WHERE id IN (:ids)") suspend fun deleteItems(ids: List<Long>)
    @Query("UPDATE transcript_lines SET eventId = NULL, digestedAt = NULL WHERE eventId IN (:ids)") suspend fun releaseEvents(ids: List<Long>)
    @Query("""UPDATE transcript_lines SET eventId = NULL, digestedAt = NULL WHERE startAt >= :start AND startAt < :end
        AND EXISTS (SELECT 1 FROM segments s WHERE s.id=transcript_lines.segmentId
            AND instr(:sources, ',' || COALESCE(${RecordingOrigin.ID},0) || ',')>0)""")
    suspend fun releaseRange(start: Long, end: Long, sources: String = TopicSources.PHONE)
    @Query("DELETE FROM memory_events WHERE id IN (:ids)") suspend fun deleteEvents(ids: List<Long>)
    @Query("DELETE FROM skill_cards WHERE id = :id") suspend fun deleteCard(id: Long)
    @Query("""SELECT MAX(endAt) FROM segments s WHERE ${RecordingOrigin.ID} IS NULL AND sourceId != 'voice-input' AND status NOT IN ('SkippedPlayback', 'SkippedEnv', 'Empty')
        AND startAt >= :start AND startAt < :end""") suspend fun lastRecording(start: Long, end: Long): Long?
    @Query("UPDATE segments SET nextRetryAt = 0 WHERE id IN (:ids) AND status = 'Failed' AND attempts < 5")
    suspend fun prioritize(ids: List<Long>)
    @Query("""SELECT COUNT(*) FROM segments s WHERE s.status = 'Pending' AND EXISTS
        (SELECT 1 FROM topic_spans ts CROSS JOIN topics t ON t.id = ts.topicId
        WHERE ts.id IN (SELECT id FROM topic_spans WHERE startAt>=s.startAt-COALESCE((SELECT duration FROM history_bounds WHERE source='topic_spans'),1e25) AND startAt<=s.endAt
            UNION ALL SELECT duration FROM history_bounds WHERE source GLOB 'topic_open:*') AND ${TopicSources.MATCH} AND t.status IN ('Running', 'Paused', 'Ended', 'Summarizing', 'Done') AND s.startAt < COALESCE(ts.endAt, 9223372036854775807) AND s.endAt > ts.startAt)""")
    suspend fun pendingAudio(): Int
}

internal object TopicSchema {
    fun create(db: SQLiteConnection) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS topics (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            kind TEXT NOT NULL, name TEXT, status TEXT NOT NULL, createdAt INTEGER NOT NULL,
            plannedStartAt INTEGER, plannedEndAt INTEGER, repeatRule INTEGER, eventId INTEGER, cardId INTEGER,
            error TEXT, revision INTEGER NOT NULL, quietOverride INTEGER NOT NULL, retainedItemIds TEXT NOT NULL,
            starred INTEGER NOT NULL, quietNotifiedAfter INTEGER, endingNotifiedAt INTEGER)""")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_topics_status ON topics(status)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_topics_createdAt ON topics(createdAt)")
        db.execSQL("""CREATE TABLE IF NOT EXISTS topic_spans (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            topicId INTEGER NOT NULL, startAt INTEGER NOT NULL, endAt INTEGER,
            FOREIGN KEY(topicId) REFERENCES topics(id) ON UPDATE NO ACTION ON DELETE CASCADE)""")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_topic_spans_topicId ON topic_spans(topicId)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_topic_spans_startAt ON topic_spans(startAt)")
        db.execSQL("""CREATE TABLE IF NOT EXISTS topic_marks (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            topicId INTEGER NOT NULL, at INTEGER NOT NULL,
            FOREIGN KEY(topicId) REFERENCES topics(id) ON UPDATE NO ACTION ON DELETE CASCADE)""")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_topic_marks_topicId ON topic_marks(topicId)")
    }
}
