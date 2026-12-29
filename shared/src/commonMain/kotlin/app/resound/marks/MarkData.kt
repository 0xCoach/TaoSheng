package app.resound.marks

import androidx.room.*
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import app.resound.data.CaptureDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "marks", indices = [Index("at"), Index(value = ["topicMarkId"], unique = true)])
data class MarkRow(@PrimaryKey(autoGenerate = true) val id: Long = 0, val at: Long,
    val beforeMillis: Long, val afterMillis: Long, val label: String?, val source: String,
    val createdAt: Long, val topicMarkId: Long? = null) {
    @get:Ignore val startAt: Long get() = at - beforeMillis
    @get:Ignore val endAt: Long get() = at + afterMillis
}
/** 先对全量原话定位，再按订阅或页面筛选。没有匹配的原话时仍在手机上保留时间点。 */
data class LineMark(val id: Long, val at: Long, val lineId: Long?)

// 原话重转后编号可能改变。回放和长按带上录音段编号，避免导入录音与现场同一时刻串台。
// 现场在一句话刚说完才按键时，最多向前找 10 秒；不把整个整理窗口内的每句话都标成重点。
const val MARK_GRACE_MS = 10_000L
private const val MATCH_SOURCE = """
    FROM transcript_lines l CROSS JOIN segments s ON s.id=l.segmentId
    WHERE l.startAt<=m.at AND l.startAt>=m.at-$MARK_GRACE_MS-COALESCE(
        (SELECT duration FROM history_bounds WHERE source='transcript_lines'),1e25)
    AND (m.source='Playback' OR (m.source IN ('Recording','Topic') AND s.importRecordId IS NULL)
        OR m.source='Playback#'||l.segmentId OR m.source LIKE 'Line#'||l.segmentId||'#%')
"""
internal const val LINE_MARKS = """
    SELECT m.id, m.at, COALESCE(
        (SELECT l.id FROM transcript_lines l WHERE l.startAt=m.at
            AND m.source='Line#'||l.segmentId||'#'||l.id LIMIT 1),
        (SELECT l.id $MATCH_SOURCE AND l.endAt>m.at ORDER BY l.startAt DESC,l.id DESC LIMIT 1),
        (SELECT l.id $MATCH_SOURCE AND l.endAt BETWEEN m.at-$MARK_GRACE_MS AND m.at
            AND m.source NOT LIKE 'Line#%' ORDER BY l.endAt DESC,l.id DESC LIMIT 1)
    ) AS lineId FROM marks m WHERE m.at>=:from AND m.at<:until ORDER BY m.at,m.id
"""

/** 按标记时刻归日，原话尚未生成时也保留该行。 */
data class DayMark(val id: Long, val at: Long, val label: String?, @Embedded val line: MarkedLine?)
data class MarkedLine(val lineId: Long, val segmentId: Long, val startAt: Long, val endAt: Long, val text: String)

@Dao
interface MarkDao {
    @Query("""SELECT k.id, k.at, m.label, l.id AS lineId, l.segmentId, l.startAt, l.endAt, l.text
        FROM ($LINE_MARKS) k JOIN marks m ON m.id=k.id
        LEFT JOIN transcript_lines l ON l.id=k.lineId ORDER BY k.at DESC, k.id DESC""")
    fun dayMarks(from: Long, until: Long): Flow<List<DayMark>>
    @Query("UPDATE marks SET label = :label WHERE id = :id")
    suspend fun updateLabel(id: Long, label: String?): Int
    @Query(LINE_MARKS) fun observeLines(from: Long, until: Long): Flow<List<LineMark>>
    @Insert suspend fun insert(row: MarkRow): Long
    @Query("SELECT * FROM marks WHERE id = :id") suspend fun get(id: Long): MarkRow?
    @Query("SELECT * FROM marks WHERE at - beforeMillis < :until AND at + afterMillis > :from ORDER BY at, id")
    suspend fun overlapping(from: Long, until: Long): List<MarkRow>
    @Query("SELECT * FROM marks WHERE at - beforeMillis < :until AND at + afterMillis > :from ORDER BY at, id")
    fun observe(from: Long, until: Long): Flow<List<MarkRow>>
    @Query("SELECT topicId FROM topic_marks WHERE id = :id") suspend fun topicId(id: Long): Long?
    @Query("DELETE FROM marks WHERE id = :id") suspend fun delete(id: Long)
    @Query("DELETE FROM marks WHERE topicMarkId = :id") suspend fun deleteTopicMark(id: Long)
    @Query("DELETE FROM topic_marks WHERE at >= :from AND at < :until") suspend fun deleteLegacyRange(from: Long, until: Long)
    @Query("DELETE FROM marks WHERE at >= :from AND at < :until") suspend fun deleteRange(from: Long, until: Long)
}
object MarkSchema {
    const val BACKFILL = "INSERT INTO marks (at,beforeMillis,afterMillis,label,source,createdAt,topicMarkId) SELECT t.at,120000,60000,NULL,'Topic',t.at,t.id FROM topic_marks t WHERE NOT EXISTS (SELECT 1 FROM marks m WHERE m.topicMarkId = t.id)"
    const val CLEAN_EMPTY_SEQUENCE = "DELETE FROM sqlite_sequence WHERE name = 'marks' AND seq = 0 AND NOT EXISTS (SELECT 1 FROM marks)"
    fun create(db: SQLiteConnection) {
        db.execSQL("CREATE TABLE IF NOT EXISTS `marks` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `at` INTEGER NOT NULL, `beforeMillis` INTEGER NOT NULL, `afterMillis` INTEGER NOT NULL, `label` TEXT, `source` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `topicMarkId` INTEGER)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_marks_at` ON `marks` (`at`)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_marks_topicMarkId` ON `marks` (`topicMarkId`)")
        db.execSQL(BACKFILL)
        db.execSQL(CLEAN_EMPTY_SEQUENCE)
    }
}
/** 界面传实际音源起点和相对于该起点的播放毫秒数，不使用墙上时钟替代回放位置。 */
class MarkRepository(private val db: CaptureDatabase, private val now: () -> Long, private val range: () -> MarkRange,
    private val undoTopic: suspend (Long, Long) -> Unit) {
    suspend fun recording(label: String? = null): MarkRow = add(now(), "Recording", label)
    suspend fun playback(sourceStartAt: Long, positionMillis: Long, durationMillis: Long, label: String? = null): MarkRow =
        add(MarkRules.playbackAt(sourceStartAt, positionMillis, durationMillis), "Playback", label)
    suspend fun atAudio(at: Long, segmentId: Long, lineId: Long? = null): MarkRow {
        require(segmentId > 0 && (lineId == null || lineId > 0))
        return add(at, "Playback", null, if (lineId == null) "Playback#$segmentId" else "Line#$segmentId#$lineId")
    }
    fun dayMarks(from: Long, until: Long) = db.marks().dayMarks(from, until)
    suspend fun setLabel(id: Long, text: String) {
        require(text.length <= 80)
        check(db.marks().updateLabel(id, text.trim().ifEmpty { null }) == 1)
    }
    fun lineMarks(from: Long, until: Long) = db.marks().observeLines(from, until)
    private suspend fun add(at: Long, source: String, label: String?, anchor: String = source): MarkRow {
        val row = MarkRules.create(at, range(), label, source, now()).copy(source = anchor)
        return row.copy(id = db.marks().insert(row))
    }
    suspend fun undo(id: Long) {
        val row = db.marks().get(id) ?: return
        val topicMark = row.topicMarkId
        val topicId = topicMark?.let { db.marks().topicId(it) }
        if (topicMark != null && topicId != null) undoTopic(topicId, topicMark)
        else db.marks().delete(id)
    }
    fun observeDay(from: Long, until: Long) = db.marks().observe(from, until)
    suspend fun forSegment(id: Long): List<MarkRow> = db.transcribe().findSegment(id)?.let { db.marks().overlapping(it.startAt, it.endAt) } ?: emptyList()
    suspend fun forEvent(id: Long): List<MarkRow> = db.memory().event(id)?.let { db.marks().overlapping(it.startAt, it.endAt) } ?: emptyList()
}
