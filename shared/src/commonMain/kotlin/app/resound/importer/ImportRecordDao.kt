package app.resound.importer

import app.resound.data.MemoryItemEntity
import app.resound.data.RecordingOrigin

import androidx.sqlite.execSQL
import androidx.room.*
import androidx.sqlite.SQLiteConnection
import app.resound.data.SegmentEntity
import app.resound.data.TranscriptLineEntity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf

@Entity(tableName = "import_records", indices = [Index(value = ["pendingId"], unique = true), Index("startAt"), Index("cardId"), Index("importedAt")])
data class ImportRecordRow(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val pendingId: String, val fileName: String, val kind: String,
    val startAt: Long, val endAt: Long, val byChannel: Boolean,
    val status: String = "Transcribing", val error: String? = null, val cardId: Long? = null,
    val ingestComplete: Boolean = false, val revision: Long = 0,
    /** 区分“转写失败后自动恢复”和“纪要失败，等待用户重试”。 */
    val summaryRequested: Boolean = true, val speakersReady: Boolean = false,
    val importedAt: Long? = null,
    @ColumnInfo(defaultValue = "0") val startEstimated: Boolean = false,
    @ColumnInfo(defaultValue = "0") val deviceRecording: Boolean = false,
)

data class ImportRecordWithSegments(@Embedded val row: ImportRecordRow,
    @Relation(parentColumn = "id", entityColumn = "importRecordId") val segments: List<SegmentEntity>)

data class ImportSummaryReady(val id: Long, val revision: Long, val statuses: String)

/** 新纪要只投影到其绑定的事件。旧卡不含事件编号，仍是独立记录。 */
const val BOUND_IMPORT = "import:[0-9]*:event:[0-9]*"

data class ImportNotes(val eventId: Long, val contents: String)

interface ImportNoteReader {
    @Query("""SELECT CAST(substr(c.entity, instr(c.entity, ':event:')+7) AS INTEGER) AS eventId,
        COALESCE(c.editedValuesJson,c.valuesJson) AS contents FROM import_records r CROSS JOIN skill_cards c ON c.id=r.cardId
        WHERE r.id IN (SELECT ${RecordingOrigin.ID} FROM transcript_lines l CROSS JOIN segments s ON s.id=l.segmentId
            WHERE l.eventId IN (:ids) AND s.importRecordId IS NOT NULL)
        AND c.entity GLOB '$BOUND_IMPORT' AND c.deletedAt IS NULL""")
    suspend fun importNotes(ids: List<Long>): List<ImportNotes>
}

@Dao
abstract class ImportRecordDao : ImportNoteReader {
    @Query("UPDATE memory_items SET eventId = (SELECT eventId FROM transcript_lines WHERE id = memory_items.lineId) WHERE eventId IS NULL AND lineId IN (SELECT l.id FROM transcript_lines l JOIN segments s ON s.id = l.segmentId WHERE s.importRecordId = :id)")
    abstract suspend fun attachTodoEvents(id: Long)
    @Query("SELECT id FROM import_records WHERE id IN (:ids) AND kind = 'Call'") abstract suspend fun callIds(ids: List<Long>): List<Long>
    @Query("SELECT id FROM import_records WHERE ${RecordingOrigin.FILE_RECORD}") abstract suspend fun ids(): List<Long>
    @Query("SELECT * FROM memory_items WHERE category = '待办' AND lineId IN (SELECT l.id FROM transcript_lines l JOIN segments s ON s.id = l.segmentId WHERE s.importRecordId = :id) ORDER BY id")
    abstract suspend fun todos(id: Long): List<MemoryItemEntity>
    @Insert(onConflict = OnConflictStrategy.IGNORE) abstract suspend fun insert(row: ImportRecordRow): Long
    @Update abstract suspend fun update(row: ImportRecordRow)
    @Query("SELECT * FROM import_records WHERE id = :id") abstract suspend fun get(id: Long): ImportRecordRow?
    @Query("SELECT * FROM import_records WHERE pendingId = :id") abstract suspend fun byPending(id: String): ImportRecordRow?
    @Query("SELECT EXISTS(SELECT 1 FROM import_records r WHERE " + SUMMARY_CANDIDATE + ")")
    protected abstract fun observeSummaryCandidates(): Flow<Boolean>

    @Query("""SELECT r.id, r.revision,
        COALESCE((SELECT GROUP_CONCAT(status, ',') FROM
            (SELECT status FROM segments WHERE importRecordId = r.id ORDER BY id)), '') AS statuses FROM import_records r
        WHERE """ + SUMMARY_CANDIDATE + """
        AND NOT EXISTS (SELECT 1 FROM segments s WHERE s.importRecordId = r.id
            AND (s.status IN ('Pending', 'Running') OR (s.status = 'Done' AND s.voiceprintProcessedAt IS NULL)))
        ORDER BY r.startAt, r.id""")
    protected abstract fun observeReadyWithSegments(): Flow<List<ImportSummaryReady>>

    /** 没有待整理的导入时，手机录音写入 segments 无需重算导入进度。 */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeSummaryReady(): Flow<List<ImportSummaryReady>> = observeSummaryCandidates().distinctUntilChanged()
        .flatMapLatest { if (it) observeReadyWithSegments() else flowOf(emptyList()) }
        .distinctUntilChanged()
    @Transaction @Query("SELECT * FROM import_records WHERE ${RecordingOrigin.FILE_RECORD} ORDER BY startAt, id")
    abstract fun observe(): Flow<List<ImportRecordWithSegments>>
    @Transaction @Query("SELECT * FROM import_records WHERE id = :id AND ${RecordingOrigin.FILE_RECORD}")
    abstract fun observe(id: Long): Flow<ImportRecordWithSegments?>
    @Transaction @Query("SELECT * FROM import_records WHERE ${RecordingOrigin.FILE_RECORD} AND startAt >= :start - COALESCE((SELECT duration FROM history_bounds WHERE source='import_records'), 1e25) AND startAt < :end AND endAt > :start ORDER BY startAt, id")
    abstract fun day(start: Long, end: Long): Flow<List<ImportRecordWithSegments>>
    // 设备切片也要经过认人准备，准备完成后直接交回日常整理。
    @Query("SELECT * FROM import_records WHERE ingestComplete = 1 AND summaryRequested = 1 AND status IN ${RecordingOrigin.IMPORT_STATES} ORDER BY id")
    abstract suspend fun pending(): List<ImportRecordRow>
    // 从指定导入的索引出发。旧版混合事件保留在普通时间线，不把手机内容折进导入卡。
    @Query("SELECT e.id FROM memory_events e WHERE e.deleted=0 AND " + IMPORT_EVENTS + " AND e.id NOT IN (SELECT eventId FROM topics WHERE status!='Cancelled' AND eventId IS NOT NULL) ORDER BY e.startAt,e.id")
    abstract fun observeEventIds(id: Long): Flow<List<Long>>

    @Query("SELECT e.id FROM memory_events e WHERE " + IMPORT_EVENTS)
    abstract suspend fun eventsOfImport(id: Long): List<Long>
    @Query("UPDATE memory_events SET startAt=startAt+:delta,endAt=endAt+:delta WHERE id IN (:ids)")
    abstract suspend fun shiftEvents(ids: List<Long>, delta: Long)
    @Query("UPDATE transcript_lines SET digestedAt=NULL WHERE eventId IN (SELECT id FROM memory_events WHERE deleted=0 AND id IN (:ids))")
    abstract suspend fun recheckDates(ids: List<Long>)

    @Query("SELECT * FROM segments WHERE importRecordId = :id ORDER BY startAt, importChannel, id")
    abstract suspend fun segments(id: Long): List<SegmentEntity>
    @Query("SELECT l.* FROM transcript_lines l JOIN segments s ON s.id = l.segmentId WHERE s.importRecordId = :id ORDER BY l.startAt, s.importChannel, l.id")
    abstract suspend fun lines(id: Long): List<TranscriptLineEntity>
    // 导入与专题共用半开区间判定。不能用录音起止时间裁掉越界转写，也不能沿用专题已接管的原话。
    @Query("""SELECT l.* FROM segments s INDEXED BY index_segments_importRecordId
        CROSS JOIN transcript_lines l ON l.segmentId=s.id
        WHERE s.importRecordId=:id AND ${RecordingOrigin.ID}=:id AND ${RecordingOrigin.FILE_SPEECH}
        ORDER BY l.startAt,s.importChannel,l.id""")
    abstract suspend fun availableLines(id: Long): List<TranscriptLineEntity>

    @Query("""SELECT i.* FROM memory_items i WHERE i.eventId IS NULL AND i.lineId IN
        (SELECT l.id FROM segments s CROSS JOIN transcript_lines l ON l.segmentId=s.id
         WHERE s.importRecordId=:id AND ${RecordingOrigin.ID}=:id AND ${RecordingOrigin.FILE_SPEECH})""")
    abstract suspend fun detachedItems(id: Long): List<MemoryItemEntity>

    @Query("DELETE FROM skill_cards WHERE id = :id") abstract suspend fun deleteCard(id: Long)
    @Query("DELETE FROM import_records WHERE id = :id") abstract suspend fun delete(id: Long)
    @Update abstract suspend fun line(row: TranscriptLineEntity)

    @Transaction open suspend fun invalidate(id: Long) {
        val old = get(id) ?: return
        old.cardId?.let { deleteCard(it) }
        if (segments(id).isEmpty() && old.ingestComplete) delete(id)
        else update(old.copy(cardId = null, status = "Transcribing", error = null,
            revision = old.revision + 1, summaryRequested = true))
    }
}

private const val IMPORT_EVENTS = """e.id IN (
    SELECT DISTINCT l.eventId FROM segments s INDEXED BY index_segments_importRecordId
    CROSS JOIN transcript_lines l INDEXED BY index_transcript_lines_segmentId ON l.segmentId=s.id
    WHERE s.importRecordId=:id AND ${RecordingOrigin.ID}=:id AND l.eventId IS NOT NULL)
    AND NOT EXISTS (SELECT 1 FROM transcript_lines x CROSS JOIN segments s ON s.id=x.segmentId
        WHERE x.eventId=e.id AND ${RecordingOrigin.ID} IS NOT :id)"""

private const val SUMMARY_CANDIDATE = "r.ingestComplete = 1 AND r.summaryRequested = 1 AND r.status IN ${RecordingOrigin.IMPORT_STATES} AND r.status != 'Summarizing'"

/** 覆盖失败段删除、隐私删除等所有 SQL 删段入口；同事务撤销包含已删原话的纪要。 */
object ImportRecordSchema {
    fun install(db: SQLiteConnection) {
        FolderRecordingSchema.install(db)
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS import_segment_deleted AFTER DELETE ON segments
            WHEN OLD.importRecordId IS NOT NULL BEGIN
            DELETE FROM skill_cards WHERE id = (SELECT cardId FROM import_records WHERE id = OLD.importRecordId);
            UPDATE import_records SET cardId = NULL, revision = revision + 1, status = 'Transcribing', error = NULL,
                summaryRequested = 1 WHERE id = OLD.importRecordId;
            DELETE FROM import_records WHERE id = OLD.importRecordId AND ingestComplete = 1
                AND NOT EXISTS (SELECT 1 FROM segments WHERE importRecordId = OLD.importRecordId);
            END""")
    }
    val callback = object : RoomDatabase.Callback() {
        override fun onOpen(db: SQLiteConnection) = install(db)
    }
}
