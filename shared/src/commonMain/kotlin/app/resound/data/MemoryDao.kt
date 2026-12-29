package app.resound.data

import androidx.room.*
import app.resound.digest.LineTiming
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import app.resound.topic.OUTSIDE_TOPICS
import app.resound.importer.BOUND_IMPORT
import app.resound.usage.UsagePurpose
import kotlinx.coroutines.flow.Flow

/** 大模型切出的一件事。points / people 存 JSON 数组文本。 */
@Entity(tableName = "memory_events", indices = [Index(value = ["createdAt"]), Index(value = ["starred", "starredAt"]), Index(value = ["important", "startAt"]), Index("startAt")])
data class MemoryEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val startAt: Long,
    val endAt: Long,
    val scene: String,
    val title: String,
    val summary: String,
    val pointsJson: String,
    val peopleJson: String,
    val place: String?,
    val emotion: String?,
    val intensity: Int?,
    val important: Boolean,
    @ColumnInfo(defaultValue = "0") val deleted: Boolean = false,
    val createdAt: Long,
    val model: String,
    @ColumnInfo(defaultValue = "0") val starred: Boolean = false,
    val starredAt: Long? = null,
    val editedAt: Long? = null,
    val originalTitle: String? = null,
    val originalSummary: String? = null,
    val originalPointsJson: String? = null,
    val peopleEditsJson: String? = null,
    val transcriptEditedAt: Long? = null,
    val strategy: String? = null,
)

/** 提取项：待办、约定、备忘、灵感、关键信息、决定、知识。 */
@Entity(
    tableName = "memory_items",
    indices = [Index(value = ["deleted"]), Index(value = ["editedAt"]), Index("createdAt"), Index("mergedInto"), Index("lineId"), Index("doneHintLineId"), Index("doneAt"), Index(value = ["category", "createdAt"]), Index(value = ["origin", "createdAt"]), Index("eventId"), Index("status"), Index("dueAt")],
    foreignKeys = [ForeignKey(entity = MemoryEventEntity::class, parentColumns = ["id"], childColumns = ["eventId"], onDelete = ForeignKey.CASCADE)],
)
data class MemoryItemEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val eventId: Long?,
    val category: String,
    val kind: String?,
    val content: String,
    val dueText: String?,
    val dueAt: Long?,
    val who: String?,
    val lineId: Long?,
    val status: String,
    val createdAt: Long,
    val doneAt: Long? = null,
    val statusChangedAt: Long? = null,
    val sortOrder: Long? = null,
    val mergedInto: Long? = null,
    @ColumnInfo(defaultValue = "0") val noMerge: Boolean = false,
    @ColumnInfo(defaultValue = "0") val deleted: Boolean = false,
    val editedAt: Long? = null,
    val doneHintLineId: Long? = null,
    val doneHintAt: Long? = null,
    @ColumnInfo(defaultValue = "'[]'") val dismissedDoneLinesJson: String = "[]",
    @ColumnInfo(defaultValue = "0") val reminderVersion: Long = 0,
    @ColumnInfo(defaultValue = "'digest'") val origin: String = "digest",
    val sourceText: String? = null,
    /** 到点强提醒：弹出、响铃、震动（用户在待办卡或编辑里打开） */
    @ColumnInfo(defaultValue = "0") val strongReminder: Boolean = false,
    @ColumnInfo(defaultValue = "0") val attributionUncertain: Boolean = false,
)

data class SegmentOrigin(val id: Long, val originId: Long?)

data class ItemRepeatCount(val id: Long, val repeats: Int)

/** 节奏基准只用时间和事件统计字段，不能读取七天原话正文。 */
data class RhythmSpan(val startAt: Long, val endAt: Long)
data class RhythmEvent(val startAt: Long, val scene: String, val peopleJson: String)
data class RhythmSnapshot(val lines: List<RhythmSpan>, val media: List<RhythmSpan>, val events: List<RhythmEvent>)

/** 兼容现有每日总量消费者，查询时跨用途求和。 */
data class LlmUsageEntity(val day: String, val promptTokens: Long, val completionTokens: Long, val calls: Int)

@Entity(tableName = "llm_usage_v2", primaryKeys = ["day", "purpose"])
data class LlmUsageV2Entity(val day: String, val purpose: String, val promptTokens: Long, val completionTokens: Long, val calls: Int,
    @ColumnInfo(defaultValue = "0") val cachedTokens: Long = 0)

/** 分组时只保留行号、时间、来源和准确的 UTF-16 字符数。 */
class DigestCandidate(
    override val id: Long, override val startAt: Long, override val endAt: Long,
    val originId: Long?, val dateReview: Boolean, val textLength: Int,
) : LineTiming

@Dao
abstract class MemoryDao(private val store: RoomDatabase) {
    @Transaction open suspend fun <T> transaction(block: suspend () -> T): T = block()
    @Query("SELECT * FROM memory_events WHERE startAt >= :start AND startAt < :end AND deleted = 0")
    abstract suspend fun dayEvents(start: Long, end: Long): List<MemoryEventEntity>

    @Query("SELECT COUNT(*) FROM memory_events WHERE startAt >= :start AND startAt < :end AND deleted = 0")
    abstract suspend fun eventCount(start: Long, end: Long): Int

    @Query("SELECT COUNT(*) FROM memory_items WHERE category = '待办' AND createdAt >= :start AND createdAt < :end AND deleted = 0 AND mergedInto IS NULL")
    abstract suspend fun todoCount(start: Long, end: Long): Int

    @Query("UPDATE memory_events SET peopleJson = :people, peopleEditsJson = :edits WHERE id = :id")
    abstract suspend fun updatePeople(id: Long, people: String, edits: String)

    @Query("UPDATE memory_items SET who = :name, editedAt = :at WHERE eventId = :id AND who = :old AND deleted = 0")
    abstract suspend fun renameWho(id: Long, old: String, name: String, at: Long)

    @Query("UPDATE memory_events SET transcriptEditedAt = NULL WHERE id = :id AND transcriptEditedAt = :revision")
    abstract suspend fun dismissTranscriptEdit(id: Long, revision: Long)

    @Query("SELECT * FROM memory_items WHERE eventId IN (:ids) AND deleted=0")
    abstract suspend fun itemsForEvents(ids: List<Long>): List<MemoryItemEntity>

    @Update abstract suspend fun writeItem(row: MemoryItemEntity)
    @Query("SELECT * FROM memory_items WHERE mergedInto IN (:ids) AND deleted = 0")
    abstract suspend fun mergeChildren(ids: List<Long>): List<MemoryItemEntity>

    @Query("SELECT * FROM memory_events WHERE id = :id AND deleted = 0")
    abstract suspend fun event(id: Long): MemoryEventEntity?

    @Query("""UPDATE memory_events SET
        originalTitle = CASE WHEN editedAt IS NULL THEN title ELSE originalTitle END,
        originalSummary = CASE WHEN editedAt IS NULL THEN summary ELSE originalSummary END,
        originalPointsJson = CASE WHEN editedAt IS NULL THEN pointsJson ELSE originalPointsJson END,
        title = :title, summary = :summary, pointsJson = :points, editedAt = :at
        WHERE id = :id AND deleted = 0""")
    abstract suspend fun editEventRaw(id: Long, title: String, summary: String, points: String, at: Long)

    @Query("UPDATE memory_events SET pointsJson = :points, originalPointsJson = :original WHERE id = :id")
    abstract suspend fun normalizeEventPoints(id: Long, points: String, original: String?)




    @Query("""UPDATE memory_events SET title = originalTitle, summary = originalSummary,
        pointsJson = originalPointsJson, editedAt = NULL, originalTitle = NULL,
        originalSummary = NULL, originalPointsJson = NULL
        WHERE id = :id AND deleted = 0 AND editedAt IS NOT NULL
        AND originalTitle IS NOT NULL AND originalSummary IS NOT NULL AND originalPointsJson IS NOT NULL""")
    abstract suspend fun restoreEventRaw(id: Long)



    // ---------- 整理 ----------
    // 认人就绪按实际入库任务检查，包括归入日常来源的设备切片。
    /** 已转写、还没整理过的句子（按时间）。稀疏筛选先扫原话，避免时间排序索引全量回表。 */
    @Query("SELECT l.* $UNDIGESTED ORDER BY l.startAt, l.id")
    abstract suspend fun undigestedLines(): List<TranscriptLineEntity>

    /** 小队列一次取完。大队列按时间、行号翻页，用同一个只读快照，避免并发改时间导致重复或漏行。
     * 只在读取时短暂取得正文。SQLite length 遇到表情或内嵌零与 Kotlin 的字符数不同。 */
    suspend fun digestCandidates(): List<DigestCandidate> = store.useReaderConnection { reader ->
        reader.deferredTransaction {
            val result = ArrayList<DigestCandidate>()
            do {
                currentCoroutineContext().ensureActive()
                val cursor = result.lastOrNull()
                val before = result.size
                val after = if (cursor == null) "" else " AND l.startAt >= ? AND (l.startAt > ? OR l.id > ?)"
                usePrepared("SELECT l.id,l.startAt,l.endAt,${RecordingOrigin.ID},l.eventId,l.text " +
                    "$UNDIGESTED$after ORDER BY l.startAt,l.id LIMIT $DIGEST_PAGE") { row ->
                    if (cursor != null) {
                        row.bindLong(1, cursor.startAt)
                        row.bindLong(2, cursor.startAt)
                        row.bindLong(3, cursor.id)
                    }
                    while (row.step()) {
                        val origin = if (row.isNull(3)) null else row.getLong(3)
                        result.add(DigestCandidate(row.getLong(0), row.getLong(1), row.getLong(2),
                            origin, origin != null && !row.isNull(4), row.getText(5).length))
                    }
                }
            } while (result.size - before == DIGEST_PAGE)
            result
        }
    }

    /** 手动补做和积压判断不用读取正文。 */
    @Query("SELECT l.id,l.startAt,l.endAt $UNDIGESTED ORDER BY l.startAt,l.id")
    abstract suspend fun waitingTimes(): List<WaitingTime>

    @Query("SELECT COUNT(*) $UNDIGESTED")
    abstract suspend fun undigestedCount(): Int

    @Query("SELECT COUNT(*) FROM segments WHERE id IN (:ids) AND (separateSpeakers IS NULL OR separateSpeakers = 1 OR (importChannel IS NOT NULL AND (speakerCount IS NULL OR speakerCount != 0))) AND voiceprintProcessedAt IS NULL")
    abstract suspend fun voiceprintPending(ids: List<Long>): Int

    @Query("SELECT id FROM segments WHERE id IN (:ids) AND (separateSpeakers IS NULL OR separateSpeakers = 1 OR (importChannel IS NOT NULL AND (speakerCount IS NULL OR speakerCount != 0))) AND voiceprintProcessedAt IS NULL")
    abstract suspend fun voiceprintPendingIds(ids: List<Long>): List<Long>

    @Query("SELECT * FROM transcript_lines WHERE id IN (:ids) ORDER BY startAt, id")
    abstract suspend fun refreshLines(ids: List<Long>): List<TranscriptLineEntity>

    @Query("SELECT s.id,${RecordingOrigin.ID} AS originId FROM segments s WHERE s.id IN (:ids)")
    abstract suspend fun segmentOrigins(ids: List<Long>): List<SegmentOrigin>

    /** 某时间范围内还没转写完的录音段数（会补进来的，整理要等它们） */
    @Query(
        """SELECT COUNT(*) FROM segments s INDEXED BY index_segments_startAt WHERE startAt >= :start - COALESCE((SELECT duration FROM history_bounds WHERE source='segments'), 1e25) AND endAt > :start AND startAt < :end
           AND ${RecordingOrigin.ID} IS :source AND (status IN ('Pending', 'Running') OR (status = 'Failed' AND attempts < 5))""",
    )
    abstract suspend fun unfinishedSegments(start: Long, end: Long, source: Long? = null): Int

    @Query("SELECT COUNT(*) FROM transcript_lines l CROSS JOIN segments s ON s.id = l.segmentId WHERE l.digestedAt IS NULL AND s.status = 'Done' AND s.playbackDigest != 1 AND ${RecordingOrigin.ID} IS NULL AND $OUTSIDE_TOPICS")
    abstract fun observeUndigestedCount(): Flow<Int>

    /** 卡 297：某段时间里等着整理的句子编号（条件和上面的“N 句等着整理”一致），首页原话视图标状态用 */
    @Query("SELECT l.id FROM transcript_lines l CROSS JOIN segments s ON s.id = l.segmentId WHERE l.digestedAt IS NULL AND s.status = 'Done' AND s.playbackDigest != 1 AND ${RecordingOrigin.ID} IS NULL AND $OUTSIDE_TOPICS AND l.startAt >= :start AND l.startAt < :end")
    abstract fun observeUndigestedIds(start: Long, end: Long): Flow<List<Long>>

    @Update abstract suspend fun writeEvent(row: MemoryEventEntity)
    @Insert abstract suspend fun insertEvent(row: MemoryEventEntity): Long
    @Insert abstract suspend fun insertItems(rows: List<MemoryItemEntity>)
    @Insert protected abstract suspend fun insertManualItem(row: MemoryItemEntity): Long
    @Transaction
    open suspend fun addManualItems(rows: List<MemoryItemEntity>) {
        // 逆序插入再接受，使用户确认页的顺序保留在队首。
        rows.asReversed().forEach { row ->
            val id = insertManualItem(row)
            setItemStatus(id, "Accepted", row.createdAt)
        }
    }

    @Query("UPDATE transcript_lines SET eventId = :eventId WHERE id IN (:ids)")
    abstract suspend fun assignLines(ids: List<Long>, eventId: Long)

    @Query("UPDATE transcript_lines SET digestedAt = :at WHERE id IN (:ids)")
    abstract suspend fun markDigested(ids: List<Long>, at: Long)

    @Query("SELECT COUNT(*) FROM transcript_lines l CROSS JOIN segments s ON s.id=l.segmentId WHERE l.id IN (:ids) AND NOT ($OUTSIDE_TOPICS)")
    abstract suspend fun topicLineCount(ids: List<Long>): Int

    /** 一次整理的结果原子写入：事件、提取项、句子归属、整理标记 */


    // 内部保护/修改读取有意包含墓碑，不能作为展示或模型输入。
    @Query("SELECT * FROM memory_items WHERE id IN (SELECT id FROM memory_items WHERE deleted=1 UNION ALL SELECT id FROM memory_items WHERE editedAt IS NOT NULL AND editedAt >= -9223372036854775808 UNION ALL SELECT id FROM memory_items WHERE mergedInto IN (SELECT id FROM memory_items WHERE deleted=1))")
    abstract suspend fun protectedItems(): List<MemoryItemEntity>
    @Query("SELECT * FROM memory_items WHERE id = :id")
    abstract suspend fun itemIncludingDeleted(id: Long): MemoryItemEntity?

    @Query("""SELECT i.* FROM memory_items i LEFT JOIN memory_events e ON e.id = i.eventId
        WHERE (e.id IS NULL OR e.deleted = 0) AND i.deleted = 0 AND i.mergedInto IS NULL
        AND i.category IN ('待办', '约定') AND i.status IN ('Pending', 'Accepted')
        ORDER BY i.createdAt DESC, i.id DESC LIMIT 50""")
    abstract suspend fun unfinishedForDigest(): List<MemoryItemEntity>
    @Query("""SELECT i.* FROM memory_items i LEFT JOIN memory_events e ON e.id = i.eventId
        WHERE (e.id IS NULL OR e.deleted = 0) AND i.deleted = 0 AND i.status = 'Ignored' AND i.statusChangedAt >= :since
        ORDER BY i.statusChangedAt DESC, i.id DESC LIMIT 30""")
    abstract suspend fun ignoredForDigest(since: Long): List<MemoryItemEntity>

    @Query("""SELECT i.* FROM memory_items i LEFT JOIN memory_events e ON e.id = i.eventId
        WHERE (e.id IS NULL OR e.deleted = 0) AND i.deleted = 0 AND i.mergedInto IS NULL
        AND i.category = :category AND i.status IN ('Pending', 'Accepted')
        ORDER BY i.createdAt DESC, i.id DESC LIMIT 50""")
    abstract suspend fun unfinishedOfCategory(category: String): List<MemoryItemEntity>

    @Query("UPDATE memory_items SET attributionUncertain = 0 WHERE id = :id AND attributionUncertain = 1")
    abstract suspend fun confirmAttribution(id: Long)

    @Query("SELECT * FROM memory_items WHERE origin = :origin AND createdAt >= :since")
    abstract suspend fun itemsOfOriginSince(origin: String, since: Long): List<MemoryItemEntity>

    @Query("""UPDATE memory_items SET doneHintLineId = :line, doneHintAt = :at
        WHERE id = :id AND deleted = 0 AND mergedInto IS NULL AND status IN ('Pending', 'Accepted')
        AND category IN ('待办', '约定') AND doneHintLineId IS NULL
        AND (eventId IS NULL OR EXISTS(SELECT 1 FROM memory_events WHERE id=memory_items.eventId AND deleted=0))""")
    abstract suspend fun writeDoneHint(id: Long, line: Long, at: Long)
    @Transaction
    @Query("SELECT DISTINCT l.* FROM memory_items i CROSS JOIN transcript_lines l ON l.id=i.doneHintLineId LEFT JOIN memory_events e ON e.id=l.eventId WHERE i.doneHintLineId IS NOT NULL AND i.deleted=0 AND (e.id IS NULL OR e.deleted=0)")
    abstract fun doneHintLines(): Flow<List<TranscriptLineEntity>>
    @Query("UPDATE memory_items SET doneHintLineId = NULL, doneHintAt = NULL, dismissedDoneLinesJson = :lines WHERE id = :id")
    abstract suspend fun clearDoneHint(id: Long, lines: String)


    @Query("UPDATE memory_items SET strongReminder = :on WHERE id = :id")
    abstract suspend fun setStrongReminder(id: Long, on: Boolean)

    @Query("""UPDATE memory_items SET deleted = 1, doneHintLineId = NULL, doneHintAt = NULL
        WHERE id = :id""")
    abstract suspend fun deleteItem(id: Long)

    @Query("UPDATE memory_items SET content = :content, editedAt = :at WHERE id = :id AND deleted = 0")
    abstract suspend fun updateContent(id: Long, content: String, at: Long)

    @Query("""UPDATE memory_items SET content = :content, dueAt = :dueAt, dueText = :dueText, who = :who,
        editedAt = :at, reminderVersion = reminderVersion + CASE WHEN dueAt IS NOT :dueAt OR dueText IS NOT :dueText THEN 1 ELSE 0 END
        WHERE id = :id AND deleted = 0""")
    abstract suspend fun updateItemRow(id: Long, content: String, dueAt: Long?, dueText: String?, who: String?, at: Long)

    @Transaction
    open suspend fun setItemsStatus(ids: List<Long>, status: String, at: Long) {
        ids.distinct().forEach { setItemStatus(it, status, at) }
    }

    @Transaction
    @Query("""SELECT i.* FROM memory_items i LEFT JOIN memory_events e ON e.id = i.eventId
        WHERE (e.id IS NULL OR e.deleted = 0) AND i.deleted = 0 AND i.mergedInto IS NULL AND i.status = 'Accepted'
        AND i.category IN ('待办', '约定', '备忘') ORDER BY i.sortOrder IS NULL, i.sortOrder, i.createdAt DESC, i.id DESC""")
    abstract fun ongoing(): Flow<List<MemoryItemEntity>>
    @Transaction
    @Query("""SELECT i.* FROM memory_items i LEFT JOIN memory_events e ON e.id = i.eventId
        WHERE (e.id IS NULL OR e.deleted = 0) AND i.deleted = 0 AND i.mergedInto IS NULL AND i.status = 'Done'
        AND i.category IN ('待办', '约定', '备忘') AND i.doneAt >= :from ORDER BY i.doneAt DESC, i.id DESC""")
    abstract fun doneItems(from: Long): Flow<List<MemoryItemEntity>>

    @Insert(onConflict = OnConflictStrategy.IGNORE) abstract suspend fun insertUsage(row: LlmUsageV2Entity)
    @Query("SELECT * FROM digest_pending") abstract suspend fun pendingDigests(): List<PendingDigest>
    @Query("SELECT * FROM digest_pending WHERE id = :id") abstract suspend fun pendingDigest(id: String): PendingDigest?
    @Insert(onConflict = OnConflictStrategy.IGNORE) abstract suspend fun insertPendingDigest(row: PendingDigest): Long
    @Query("DELETE FROM digest_pending WHERE id = :id") abstract suspend fun removePendingDigest(id: String)
    /** 响应和用量同事务；重放本地提交不会再次累计付费用量。 */
    @Transaction
    open suspend fun rememberDigest(row: PendingDigest, cachedTokens: Long = 0): Boolean {
        // 请求进行中来源可能已被删除；记实际用量，但不能重新保存已删除内容的响应。
        if (refreshLines(row.ids()).size != row.ids().size) {
            addUsage(row.day, row.promptTokens, row.completionTokens, UsagePurpose.Digest, cachedTokens)
            return false
        }
        if (insertPendingDigest(row) != -1L)
            addUsage(row.day, row.promptTokens, row.completionTokens, UsagePurpose.Digest, cachedTokens)
        return true
    }
    @Query("UPDATE llm_usage_v2 SET promptTokens = promptTokens + :p, completionTokens = completionTokens + :c, cachedTokens = cachedTokens + :cached, calls = calls + 1 WHERE day = :day AND purpose = :purpose")
    abstract suspend fun addUsageRow(day: String, purpose: String, p: Long, c: Long, cached: Long)
    @Transaction
    open suspend fun addUsage(day: String, prompt: Long, completion: Long, purpose: UsagePurpose = UsagePurpose.Other, cachedTokens: Long = 0) {
        // 没有 token 数（官方服务按点数计费、或服务商没回报用量）不记，用量卡只统计按 token 计费的调用
        if (prompt <= 0 && completion <= 0) return
        insertUsage(LlmUsageV2Entity(day, purpose.name, 0, 0, 0))
        addUsageRow(day, purpose.name, prompt, completion, cachedTokens.coerceIn(0, prompt.coerceAtLeast(0)))
    }
    @Query("SELECT day, SUM(promptTokens) AS promptTokens, SUM(completionTokens) AS completionTokens, SUM(calls) AS calls FROM llm_usage_v2 GROUP BY day ORDER BY day")
    abstract fun observeUsage(): Flow<List<LlmUsageEntity>>

    @Query("SELECT EXISTS(SELECT 1 FROM llm_usage_v2)")
    abstract fun observeUsageChanges(): Flow<Boolean>
    @Query("SELECT COALESCE(SUM(promptTokens + completionTokens), 0) FROM llm_usage_v2 WHERE day = :day")
    abstract fun observeTokens(day: String): Flow<Long>

    @Query("SELECT * FROM llm_usage_v2 WHERE day >= :from AND day <= :to ORDER BY day, purpose")
    abstract fun usageByPurpose(from: String, to: String): Flow<List<LlmUsageV2Entity>>

    @Query("""SELECT l.startAt, l.endAt FROM transcript_lines l
        LEFT JOIN memory_events e ON e.id = l.eventId
        WHERE l.startAt >= :start AND l.startAt < :end AND (e.id IS NULL OR e.deleted = 0)
        ORDER BY l.startAt, l.id""")
    protected abstract suspend fun rhythmSpans(start: Long, end: Long): List<RhythmSpan>

    @Query("SELECT startAt, endAt FROM memory_events WHERE deleted = 0 AND scene = '媒体' AND startAt >= :start - COALESCE((SELECT duration FROM history_bounds WHERE source='memory_events'), 1e25) AND endAt > :start AND startAt < :end ORDER BY startAt")
    protected abstract suspend fun rhythmMedia(start: Long, end: Long): List<RhythmSpan>

    @Query("SELECT startAt, scene, peopleJson FROM memory_events WHERE deleted = 0 AND scene != '媒体' AND startAt >= :start AND startAt < :end ORDER BY startAt, id")
    protected abstract suspend fun rhythmEvents(start: Long, end: Long): List<RhythmEvent>

    /** 同一短事务取得一致快照，媒体匹配和汇总在事务外完成。 */
    @Transaction
    open suspend fun rhythmSnapshot(start: Long, end: Long): RhythmSnapshot {
        val lines = rhythmSpans(start, end)
        // 按开始时间归日的长句可能越过窗口末尾，媒体查询必须覆盖整句。
        val media = lines.maxOfOrNull { it.endAt }?.let { rhythmMedia(start, it) }.orEmpty()
        return RhythmSnapshot(lines, media, rhythmEvents(start, end))
    }

    // ---------- 界面 ----------
    @Transaction
    @Query("SELECT * FROM memory_events WHERE deleted = 0 AND startAt >= :start AND startAt < :end ORDER BY startAt DESC")
    abstract fun events(start: Long, end: Long): Flow<List<MemoryEventEntity>>

    @Transaction
    @Query("SELECT * FROM memory_items WHERE deleted = 0 AND mergedInto IS NULL AND eventId IN (SELECT id FROM memory_events WHERE deleted = 0 AND startAt >= :start AND startAt < :end)")
    abstract fun itemsBetween(start: Long, end: Long): Flow<List<MemoryItemEntity>>

    @Query("SELECT id FROM transcript_lines WHERE eventId = :eventId ORDER BY startAt, id LIMIT 1")
    abstract suspend fun firstEventLineId(eventId: Long): Long?

    @Query("SELECT * FROM transcript_lines WHERE segmentId = (SELECT segmentId FROM transcript_lines WHERE id = :lineId) ORDER BY startAt, id")
    abstract suspend fun segmentLinesOf(lineId: Long): List<TranscriptLineEntity>

    @Transaction
    @Query("SELECT * FROM transcript_lines WHERE eventId = :eventId ORDER BY startAt, id")
    abstract fun eventLines(eventId: Long): Flow<List<TranscriptLineEntity>>

    @Transaction
    @Query(
        """SELECT i.* FROM memory_items i LEFT JOIN memory_events e ON e.id = i.eventId
           WHERE (e.id IS NULL OR e.deleted = 0) AND i.deleted = 0 AND i.mergedInto IS NULL AND i.status = 'Pending' AND i.category IN ('待办', '约定', '备忘')
           ORDER BY i.createdAt DESC""",
    )
    abstract fun pendingItems(): Flow<List<MemoryItemEntity>>

    @Transaction
    @Query(
        """SELECT i.* FROM memory_items i LEFT JOIN memory_events e ON e.id = i.eventId
           WHERE (e.id IS NULL OR e.deleted = 0) AND i.deleted = 0 AND i.mergedInto IS NULL AND i.category IN (:categories) ORDER BY i.createdAt DESC, i.id DESC LIMIT 500""",
    )
    abstract fun itemsByCategory(categories: List<String>): Flow<List<MemoryItemEntity>>

    @Transaction
    @Query("""SELECT i.* FROM memory_items i LEFT JOIN memory_events e ON e.id = i.eventId
        WHERE (e.id IS NULL OR e.deleted = 0) AND i.deleted = 0 AND i.mergedInto IS NULL AND i.status = 'Accepted' AND i.category IN ('待办', '备忘')
        ORDER BY i.sortOrder IS NULL, i.sortOrder, i.createdAt DESC, i.id DESC""")
    abstract fun inProgress(): Flow<List<MemoryItemEntity>>

    @Transaction
    @Query("""SELECT i.* FROM memory_items i LEFT JOIN memory_events e ON e.id = i.eventId
        WHERE (e.id IS NULL OR e.deleted = 0) AND i.deleted = 0 AND i.mergedInto IS NULL AND i.status = 'Accepted' AND i.category = '约定'
        ORDER BY i.dueAt IS NULL, i.dueAt, i.createdAt DESC, i.id DESC""")
    abstract fun appointments(): Flow<List<MemoryItemEntity>>

    // 单条 UPDATE 中取最小值并写状态，避免并发接受时拿到同一个队首值。
    @Query("""UPDATE memory_items SET status = :status, statusChangedAt = :at,
        doneHintLineId = CASE WHEN :status IN ('Done', 'Ignored') THEN NULL ELSE doneHintLineId END,
        doneHintAt = CASE WHEN :status IN ('Done', 'Ignored') THEN NULL ELSE doneHintAt END,
        doneAt = CASE WHEN :status = 'Done' THEN :at ELSE NULL END,
        sortOrder = CASE WHEN :status = 'Accepted' THEN
            (SELECT COALESCE(MIN(i.sortOrder) - 1, 0) FROM memory_items i
             LEFT JOIN memory_events e ON e.id = i.eventId
             WHERE (e.id IS NULL OR e.deleted = 0) AND i.deleted = 0 AND i.mergedInto IS NULL AND i.status = 'Accepted' AND i.category IN ('待办', '约定', '备忘'))
            ELSE sortOrder END WHERE id = :id AND deleted = 0""")
    abstract suspend fun setItemStatus(id: Long, status: String, at: Long)

    @Query("UPDATE memory_items SET sortOrder = :order WHERE id = :id")
    abstract suspend fun setSortOrder(id: Long, order: Long)

    @Transaction
    open suspend fun reorder(ids: List<Long>) {
        ids.distinct().forEachIndexed { index, id -> setSortOrder(id, index.toLong()) }
    }

    @Transaction
    @Query("""SELECT i.* FROM memory_items i LEFT JOIN memory_events e ON e.id = i.eventId
        WHERE (e.id IS NULL OR e.deleted = 0) AND i.deleted = 0 AND i.mergedInto IS NULL AND i.status != 'Ignored' AND
        ((i.createdAt >= :start AND i.createdAt < :end) OR
         (i.dueAt >= :start AND i.dueAt < :end) OR (i.doneAt >= :start AND i.doneAt < :end))
        ORDER BY i.createdAt, i.id""")
    abstract fun dayItems(start: Long, end: Long): Flow<List<MemoryItemEntity>>

    @Query("SELECT startAt FROM memory_events WHERE deleted = 0 AND startAt >= :start AND startAt < :end")
    abstract fun activeEventTimes(start: Long, end: Long): Flow<List<Long>>

    @Query("""SELECT i.createdAt FROM memory_items i LEFT JOIN memory_events e ON e.id = i.eventId
        WHERE (e.id IS NULL OR e.deleted = 0) AND i.deleted = 0 AND i.mergedInto IS NULL AND i.createdAt >= :start AND i.createdAt < :end""")
    abstract fun activeItemTimes(start: Long, end: Long): Flow<List<Long>>

    @Query("""SELECT l.* FROM transcript_lines l INDEXED BY index_transcript_lines_startAt CROSS JOIN segments s ON s.id = l.segmentId
        LEFT JOIN memory_events e ON e.id = l.eventId
        WHERE s.status = 'Done' AND l.startAt >= :start AND l.startAt < :end
        AND (e.id IS NULL OR e.deleted = 0) ORDER BY l.startAt, l.id""")
    abstract suspend fun diaryLines(start: Long, end: Long): List<TranscriptLineEntity>
    @Query("""SELECT MAX(at) FROM (
        SELECT (SELECT startAt FROM memory_events WHERE deleted = 0 AND (scene != '媒体' OR starred = 1) ORDER BY startAt DESC LIMIT 1) AS at
        UNION ALL SELECT (SELECT l.startAt FROM transcript_lines l INDEXED BY index_transcript_lines_startAt CROSS JOIN segments s ON s.id = l.segmentId
        LEFT JOIN memory_events e ON e.id = l.eventId WHERE :includeLines AND s.status = 'Done' AND l.text != '' AND (e.id IS NULL OR e.deleted = 0) ORDER BY l.startAt DESC LIMIT 1)
    )""")
    abstract suspend fun latestDiaryAt(includeLines: Boolean): Long?
    @Query("UPDATE memory_events SET important = :important WHERE id = :id") abstract suspend fun setImportant(id: Long, important: Boolean)
    @Query("UPDATE memory_events SET starred = :starred, starredAt = :at WHERE id = :id AND deleted = 0")
    protected abstract suspend fun updateStarred(id: Long, starred: Boolean, at: Long?)

    @Query("""SELECT i.id FROM memory_items i LEFT JOIN memory_events e ON e.id = i.eventId
        WHERE e.id = :id AND (e.id IS NULL OR e.deleted = 0) AND i.deleted = 0 AND i.mergedInto IS NULL
        AND i.category IN ('待办', '备忘') AND i.status = 'Pending' ORDER BY i.createdAt, i.id""")
    protected abstract suspend fun pendingStarredItems(id: Long): List<Long>

    @Transaction
    open suspend fun setStarred(id: Long, starred: Boolean, at: Long) {
        updateStarred(id, starred, if (starred) at else null)
        if (starred) pendingStarredItems(id).forEach { setItemStatus(it, "Accepted", at) }
    }

    @Transaction
    @Query("SELECT * FROM memory_events WHERE deleted = 0 AND starred = 1 ORDER BY starredAt DESC, id DESC LIMIT 500")
    abstract fun starredEvents(): Flow<List<MemoryEventEntity>>

    @Transaction
    @Query("""SELECT * FROM memory_items WHERE deleted = 0 AND mergedInto IS NULL AND eventId IN
        (SELECT id FROM memory_events WHERE deleted = 0 AND starred = 1 ORDER BY starredAt DESC, id DESC LIMIT 500)""")
    abstract fun starredItems(): Flow<List<MemoryItemEntity>>

    @Transaction
    @Query("SELECT * FROM memory_events WHERE deleted = 0 AND important = 1 ORDER BY startAt DESC, id DESC LIMIT 500")
    abstract fun importantEvents(): Flow<List<MemoryEventEntity>>

    @Transaction
    @Query("""SELECT i.* FROM memory_items i LEFT JOIN memory_events e ON e.id = i.eventId
        WHERE (e.id IS NULL OR e.deleted = 0) AND i.deleted = 0 AND e.important = 1 AND i.mergedInto IS NULL
        AND e.id IN (SELECT id FROM memory_events WHERE deleted = 0 AND important = 1 ORDER BY startAt DESC, id DESC LIMIT 500)""")
    abstract fun importantItems(): Flow<List<MemoryItemEntity>>

    @Query("""SELECT i.mergedInto AS id, COUNT(*) + 1 AS repeats FROM memory_items i
        LEFT JOIN memory_events e ON e.id = i.eventId WHERE (e.id IS NULL OR e.deleted = 0) AND i.deleted = 0 AND i.mergedInto IS NOT NULL AND EXISTS (SELECT 1 FROM memory_items p LEFT JOIN memory_events pe ON pe.id = p.eventId WHERE p.id = i.mergedInto AND p.deleted = 0 AND (pe.id IS NULL OR pe.deleted = 0)) GROUP BY i.mergedInto""")
    abstract fun repeatCounts(): Flow<List<ItemRepeatCount>>

    @Query("""SELECT i.* FROM memory_items i LEFT JOIN memory_events e ON e.id = i.eventId
        WHERE (e.id IS NULL OR e.deleted = 0) AND i.deleted = 0 AND i.mergedInto = :id AND EXISTS (SELECT 1 FROM memory_items p WHERE p.id = :id AND p.deleted = 0) ORDER BY i.createdAt, i.id""")
    abstract fun mergedItems(id: Long): Flow<List<MemoryItemEntity>>

    @Query("UPDATE memory_items SET mergedInto = NULL, noMerge = 1 WHERE id = :id AND deleted = 0 AND mergedInto IS NOT NULL AND EXISTS (SELECT 1 FROM memory_items p WHERE p.id = memory_items.mergedInto AND p.deleted = 0)")
    abstract suspend fun unmerge(id: Long)

    @Query("UPDATE memory_items SET mergedInto = :target WHERE deleted = 0 AND editedAt IS NULL AND (id = :id OR mergedInto = :id) AND :id != :target AND EXISTS (SELECT 1 FROM memory_items src WHERE src.id = :id AND src.deleted = 0 AND src.editedAt IS NULL) AND EXISTS (SELECT 1 FROM memory_items p WHERE p.id = :target AND p.deleted = 0 AND p.mergedInto IS NULL)")
    protected abstract suspend fun moveMergeChildren(id: Long, target: Long)

    @Query("""UPDATE memory_items SET attributionUncertain = 0 WHERE id = :target AND attributionUncertain = 1
        AND EXISTS (SELECT 1 FROM memory_items WHERE mergedInto = :target AND deleted = 0 AND attributionUncertain = 0)""")
    protected abstract suspend fun inheritMergedAttribution(target: Long)

    @Transaction
    open suspend fun mergeInto(id: Long, target: Long) {
        moveMergeChildren(id, target)
        inheritMergedAttribution(target)
    }

    @Query("""SELECT i.* FROM memory_items i LEFT JOIN memory_events e ON e.id = i.eventId
        WHERE (e.id IS NULL OR e.deleted = 0) AND i.deleted = 0 AND i.mergedInto IS NOT NULL AND NOT EXISTS (SELECT 1 FROM memory_items d WHERE d.id = i.mergedInto AND d.deleted = 1)
        AND NOT EXISTS
        (SELECT 1 FROM memory_items p LEFT JOIN memory_events pe ON pe.id = p.eventId WHERE p.id = i.mergedInto AND (pe.id IS NULL OR pe.deleted = 0) AND p.deleted = 0)
        ORDER BY i.createdAt, i.id""")
    abstract suspend fun orphanedMergedItems(): List<MemoryItemEntity>

    @Query("UPDATE memory_items SET mergedInto = :target WHERE id = :id")
    abstract suspend fun setMergeParent(id: Long, target: Long?)

    /** 删除整批完成后再选幸存主条，避免选到同批待删条目。调用方与删除共用事务。 */
    @Transaction
    open suspend fun repairMergedItems() {
        orphanedMergedItems().groupBy { it.mergedInto }.values.forEach { survivors ->
            val first = survivors.first().id
            survivors.forEach { setMergeParent(it.id, if (it.id == first) null else first) }
            inheritMergedAttribution(first)
        }
    }

    @Query("UPDATE memory_events SET deleted = 1 WHERE id = :id")
    abstract suspend fun hideEvent(id: Long)

    @Transaction
    open suspend fun deleteEvent(id: Long) {
        hideEvent(id)
        repairMergedItems()
    }
}

// 旧版改时间的日期复核保留原事件指针，仅回填日期，不能生成事件。新文件在移动事务内直接换算。
private const val DAILY_OR_DATE_CHECK = """(${RecordingOrigin.ID} IS NULL OR (l.eventId IS NOT NULL AND EXISTS
    (SELECT 1 FROM import_records r WHERE r.id=s.importRecordId AND r.summaryRequested=0 AND r.status='Done'
        AND NOT EXISTS (SELECT 1 FROM skill_cards c WHERE c.id=r.cardId AND c.entity GLOB '$BOUND_IMPORT'))))"""


data class WaitingTime(override val id: Long, override val startAt: Long, override val endAt: Long) : LineTiming

private const val DIGEST_PAGE = 1024
private const val UNDIGESTED = """FROM transcript_lines l CROSS JOIN segments s ON s.id = l.segmentId
           WHERE l.digestedAt IS NULL AND s.status = 'Done' AND s.playbackDigest != 1 AND $DAILY_OR_DATE_CHECK AND $OUTSIDE_TOPICS AND l.voiceInputPendingUntil IS NULL AND (s.importRecordId IS NULL OR EXISTS (SELECT 1 FROM import_records r WHERE r.id = s.importRecordId AND r.ingestComplete = 1 AND r.speakersReady = 1))"""
