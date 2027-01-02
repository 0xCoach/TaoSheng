package app.resound.data

import androidx.room.*
import app.resound.digest.LineTiming
import kotlinx.coroutines.flow.Flow

const val WAITING_FOR_ASR_SERVICE = "暂时无法连接转写服务，恢复后自动补转"

@Entity(tableName = "transcript_lines", indices = [Index(value = ["digestedAt", "startAt"]), Index(value = ["speakerPersonId", "startAt"]), Index("voiceInputPendingUntil"), Index("segmentId"), Index("eventId"), Index("startAt")], foreignKeys = [ForeignKey(
    entity = SegmentEntity::class, parentColumns = ["id"], childColumns = ["segmentId"], onDelete = ForeignKey.CASCADE)])
data class TranscriptLineEntity(@PrimaryKey(autoGenerate = true) override val id: Long = 0, val segmentId: Long,
    override val startAt: Long, override val endAt: Long, val text: String, val speakerTag: String?, val speakerName: String? = null,
    /** 整理进了哪件事；没整理或没归进事件为 null */
    val eventId: Long? = null,
    /** 整理过的时间；null 表示还没整理 */
    val digestedAt: Long? = null, val speakerScore: Float? = null,
    val speakerPersonId: Long? = null,
    @ColumnInfo(defaultValue = "0") val speakerManual: Boolean = false,
    val voiceInputJson: String? = null, val voiceInputPendingUntil: Long? = null,
    /** 本地同音纠正前的整句；未纠正为 null。 */
    val originalText: String? = null,
    /** 卡 211：人工修改文字的时间；没改过为 null。重新转写会生成新行，自然回到机器结果 */
    val textEditedAt: Long? = null) : LineTiming
@Entity(tableName = "asr_usage")
data class AsrUsageEntity(@PrimaryKey val day: String, val sentMillis: Long,
    @ColumnInfo(defaultValue = "0") val inputTokens: Long = 0,
    @ColumnInfo(defaultValue = "0") val outputTokens: Long = 0)
/** 严格只存元数据；禁止异常原文、识别原文或请求头。 */
@Entity(tableName = "asr_attempts", indices = [Index("segmentId"), Index("at")])
data class AsrAttemptEntity(@PrimaryKey(autoGenerate = true) val id: Long = 0, val segmentId: Long?,
    val at: Long, val result: String, val errorType: String?, val elapsedMillis: Long, val sentMillis: Long, val logId: String?)
data class SegmentWithLines(@Embedded val segment: SegmentEntity,
    @Relation(parentColumn = "id", entityColumn = "segmentId") val lines: List<TranscriptLineEntity>)

data class DayLineTime(val startAt: Long, val endAt: Long, val done: Boolean)
data class DayTranscript(@Embedded val segment: SegmentEntity,
    @Relation(parentColumn = "id", entityColumn = "segmentId") val lines: List<TranscriptLineEntity>,
    val importName: String?, val originId: Long?)

data class RecordingEvent(val id: Long, val startAt: Long, val endAt: Long, val scene: String, val title: String)
data class RecordingEventLink(val segmentId: Long, val eventId: Long)

data class ImportCleanupRange(val status: String, val lastId: Long)
data class FailureSummary(val waiting: Int, val actionable: Int, val oldest: Long?, val needsRefresh: Int)
data class QueueCounts(val pending: Int, val failed: Int, val running: Boolean)
data class VoiceprintCounts(val processed: Int, val pending: Int)
data class AsrUsageTotals(val todayMillis: Long, val totalMillis: Long)
/** 手机麦克风片段的外放毫秒数快照，供整理提示标注外放。 */
data class SegmentPlayback(val id: Long, val playbackMillis: Long, val speakerIntervals: String? = null, val duration: Long = 0)

private const val OLD_AUDIO_FAILURE = "nextRetryAt IS NULL AND (error IN ('录音文件不可读取或解码失败', '录音文件已不存在', '录音损坏，无法转写', '导入音频已满 3 天并删除，请重新分享') OR EXISTS (SELECT 1 FROM asr_attempts a WHERE a.id = (SELECT MAX(id) FROM asr_attempts WHERE segmentId = segments.id) AND a.errorType = 'Audio'))"

private const val CANDIDATE_ORDER = " FROM segments s WHERE status = 'Pending' OR (status = 'Failed' AND attempts < 5 AND nextRetryAt <= :now) ORDER BY CASE WHEN EXISTS (SELECT 1 FROM topic_spans ts CROSS JOIN topics t ON t.id = ts.topicId WHERE ts.id IN (SELECT id FROM topic_spans WHERE startAt>=s.startAt-COALESCE((SELECT duration FROM history_bounds WHERE source='topic_spans'),1e25) AND startAt<=s.endAt             UNION ALL SELECT duration FROM history_bounds WHERE source GLOB 'topic_open:*') AND ${app.resound.topic.TopicSources.MATCH} AND t.status IN ('Running', 'Paused', 'Ended', 'Summarizing', 'Failed') AND s.startAt < COALESCE(ts.endAt, :now) AND s.endAt > ts.startAt) THEN 0 ELSE 1 END, CASE WHEN error = '转写超时，等待重试' THEN 1 ELSE 0 END, startAt, id"

@Dao
abstract class TranscribeDao(private val store: RoomDatabase) {
    @Query("""SELECT COALESCE(SUM(MAX(0, MIN(endAt, :until) - MAX(startAt, :since))), 0)
        FROM segments WHERE startAt >= :since - COALESCE((SELECT duration FROM history_bounds WHERE source='segments'), 1e25) AND endAt > :since AND startAt < :until AND sourceId NOT IN ('import', 'voice-input') AND importRecordId IS NULL AND importChannel IS NULL""")
    abstract suspend fun recordedSpeechMillis(since: Long, until: Long): Long

    @Transaction open suspend fun <T> transaction(block: suspend () -> T): T = block()

    /** 只读时间元数据；空白句子不算首次转写。 */
    @Query("SELECT MIN(startAt) FROM transcript_lines WHERE LENGTH(TRIM(text, CHAR(9) || CHAR(10) || CHAR(13) || ' ' || CHAR(12288))) > 0")
    abstract fun onboardingFirstTranscript(): Flow<Long?>

    /** 标签只在同一录音段内比较；uncertain:* 是分块占位符，不是可靠的说话人。 */
    @Query("""SELECT s.startAt FROM segments s WHERE s.startAt >= :since AND s.sourceId != 'voice-input'
        AND (SELECT COUNT(DISTINCT CASE WHEN l.speakerTag NOT LIKE 'uncertain:%'
                AND TRIM(l.speakerTag) != '' THEN l.speakerTag END) >= 2
            OR MAX(CASE WHEN l.speakerPersonId > 0 THEN 1 ELSE 0 END) = 1
            FROM transcript_lines l WHERE l.segmentId = s.id
                AND LENGTH(TRIM(l.text, CHAR(9) || CHAR(10) || CHAR(13) || ' ' || CHAR(12288))) > 0)
        ORDER BY s.startAt DESC LIMIT 1""")
    abstract fun onboardingMultipleSpeakers(since: Long): Flow<Long?>

    @Transaction
    @Query("SELECT * FROM segments WHERE id IN (:ids) ORDER BY startAt, id")
    abstract suspend fun exportSegments(ids: List<Long>): List<SegmentWithLines>
    @Query("""SELECT * FROM memory_events WHERE deleted = 0 AND
        ((startAt >= :from - COALESCE((SELECT duration FROM history_bounds WHERE source='memory_events'),1e25)
        AND startAt < :until AND endAt > :from) OR id IN
        (SELECT eventId FROM transcript_lines WHERE segmentId = :segmentId))""")
    abstract suspend fun exportEvents(segmentId: Long, from: Long, until: Long): List<MemoryEventEntity>

    @Query("""SELECT id,startAt,endAt,scene,title FROM memory_events WHERE deleted=0
        AND startAt >= :from - COALESCE((SELECT duration FROM history_bounds WHERE source='memory_events'),1e25)
        AND startAt < :until AND endAt > :from ORDER BY startAt,id""")
    abstract suspend fun recordingEvents(from: Long, until: Long): List<RecordingEvent>

    @Query("SELECT id,startAt,endAt,scene,title FROM memory_events WHERE deleted=0 AND id IN (:ids)")
    abstract suspend fun recordingEventsByIds(ids: List<Long>): List<RecordingEvent>

    @Query("SELECT DISTINCT segmentId,eventId FROM transcript_lines WHERE segmentId IN (:ids) AND eventId IS NOT NULL")
    abstract suspend fun recordingEventLinks(ids: List<Long>): List<RecordingEventLink>

    /** 只导出仍有效的待办与约定，已合并或忽略的旧项不再展示。 */
    @Query("""SELECT * FROM memory_items WHERE eventId IN (:eventIds)
        AND deleted = 0 AND mergedInto IS NULL AND status != 'Ignored'
        AND category IN ('待办', '约定') ORDER BY createdAt, id""")
    abstract suspend fun exportItems(eventIds: List<Long>): List<MemoryItemEntity>

    @Query("""SELECT * FROM segments WHERE status IN ('Pending','Running','Failed')
        AND COALESCE(asrSource, :defaultSource) IN (:offline)""")
    abstract suspend fun resumeCandidates(defaultSource: String?, offline: List<String>): List<SegmentEntity>

    @Query("SELECT * FROM segments WHERE startAt BETWEEN :start AND :end ORDER BY startAt,id")
    abstract suspend fun recordingRange(start: Long, end: Long): List<SegmentEntity>
    @Query("SELECT path FROM segments WHERE localAudio = 0 LIMIT 250")
    abstract suspend fun uncheckedFiles(): List<String>
    // path 有唯一索引。只更新检查过的路径，仍为待核验才写入，避免覆盖并发清理结果。
    @Query("UPDATE segments INDEXED BY index_segments_path SET localAudio = :state WHERE path IN (:paths) AND localAudio = 0")
    abstract suspend fun resolveFileState(paths: List<String>, state: Int)
    @Query("UPDATE segments SET localAudio = :state WHERE id IN (:ids) AND localAudio != :state")
    abstract suspend fun setAudioState(ids: List<Long>, state: Int)
    @Query("SELECT EXISTS(SELECT 1 FROM segments) OR EXISTS(SELECT 1 FROM memory_events) OR EXISTS(SELECT 1 FROM marks)")
    abstract fun audioUsageChanges(): Flow<Boolean>
    /** 路径按落盘时的写法存（安卓上是 /data/user/0/…，经软链接指向 /data/data/…），两种写法的根目录都要认。 */
    @Query("""SELECT DISTINCT date(startAt/1000.0,'unixepoch','localtime') FROM segments
        WHERE localAudio=1 AND (substr(path,1,length(:root))=:root OR substr(path,1,length(:canonicalRoot))=:canonicalRoot)
        AND lower(substr(path,-4))='.ogg' ORDER BY 1 DESC""")
    abstract suspend fun recordingDays(root: String, canonicalRoot: String): List<String>
    // 先取少量收藏事件/标记，再逐个对录音段做区间比对（CROSS JOIN 固定外层顺序）。
    // 旧写法让每段录音去扫全部事件，几万段时一次要 8 秒，且推录音每次刷新都会调用。
    @Query("""SELECT DISTINCT s.id FROM (
        SELECT startAt AS a, endAt AS b FROM memory_events WHERE starred = 1 AND deleted = 0
        UNION ALL SELECT at - beforeMillis AS a, at + afterMillis AS b FROM marks
    ) k CROSS JOIN segments s WHERE s.localAudio >= 0 AND
        s.startAt >= k.a - COALESCE((SELECT duration FROM history_bounds WHERE source='segments'),1e25) AND s.startAt < k.b AND s.endAt > k.a""")
    abstract suspend fun starredAudio(): List<Long>

    @Query("SELECT EXISTS(SELECT 1 FROM segments WHERE path IN (:ogg, :m4a))")
    abstract suspend fun hasImportPath(ogg: String, m4a: String): Boolean
    @Query("SELECT MAX(endAt) FROM segments WHERE path IN (:ogg, :m4a)")
    abstract suspend fun importEndAt(ogg: String, m4a: String): Long?
    // 沿 (sourceId,status,rowid) 索引逐页读，清理后 localAudio 改变也不会让下一页跳行。
    @Query("""SELECT status, MAX(id) AS lastId FROM segments WHERE sourceId = 'import'
        AND status NOT IN ('Running','Done','Empty','SkippedPlayback','SkippedEnv') GROUP BY status""")
    abstract suspend fun importCleanupRanges(): List<ImportCleanupRange>
    @Query("""SELECT * FROM segments WHERE sourceId = 'import' AND status = :status
        AND id > :after AND id <= :through AND localAudio >= 0 ORDER BY id LIMIT :limit""")
    abstract suspend fun importedAudioPage(status: String, after: Long, through: Long, limit: Int): List<SegmentEntity>

    // 事件视图只需时段和已转写行数。和原话页一致，以片段开始时间归日。
    @Query("""SELECT l.startAt,l.endAt,s.status='Done' AS done
        FROM segments s INDEXED BY index_segments_startAt CROSS JOIN transcript_lines l ON l.segmentId=s.id
        WHERE s.startAt >= :start AND s.startAt < :end AND s.status!='SkippedEnv'
        ORDER BY l.startAt,l.id""")
    abstract fun dayLineTimes(start: Long, end: Long): Flow<List<DayLineTime>>

    @Transaction
    @Query("""SELECT s.*, r.fileName AS importName, r.id AS originId FROM segments s
        LEFT JOIN import_records r ON r.id=s.importRecordId AND ${RecordingOrigin.FILE_RECORD}
        WHERE s.startAt >= :start AND s.startAt < :end ORDER BY s.startAt DESC, s.id DESC""")
    abstract fun dayTranscripts(start: Long, end: Long): Flow<List<DayTranscript>>

    @Transaction
    @Query("SELECT * FROM segments WHERE startAt >= :start AND startAt < :end ORDER BY startAt DESC, id DESC")
    abstract fun day(start: Long, end: Long): Flow<List<SegmentWithLines>>
    // 只扫描队列状态的覆盖索引；无匹配行时三个聚合仍返回 0/false。
    @Query("""SELECT COUNT(CASE WHEN status = 'Pending' THEN 1 END) AS pending,
        COUNT(CASE WHEN status = 'Failed' THEN 1 END) AS failed,
        COUNT(CASE WHEN status = 'Running' THEN 1 END) > 0 AS running FROM segments WHERE status IN ('Pending', 'Failed', 'Running')""")
    abstract fun observeQueueCounts(): Flow<QueueCounts>
    // 常驻队列只需要等待数和下次过期时间。失败总数不变时，旧音频、首次失败时间缺失也要触发校对。
    @Query("""SELECT COUNT(CASE WHEN error = '$WAITING_FOR_ASR_SERVICE' THEN 1 END) AS waiting,
        COUNT(CASE WHEN error IS NOT '$WAITING_FOR_ASR_SERVICE' THEN 1 END) AS actionable,
        MIN(CASE WHEN error IS NOT '$WAITING_FOR_ASR_SERVICE' THEN firstFailedAt END) AS oldest,
        COUNT(CASE WHEN firstFailedAt IS NULL OR ($OLD_AUDIO_FAILURE) THEN 1 END) AS needsRefresh
        FROM segments WHERE status = 'Failed'""")
    abstract fun observeFailureSummary(): Flow<FailureSummary>
    @Query("SELECT * FROM segments WHERE status = 'Failed' ORDER BY id")
    abstract fun observeFailedSegments(): Flow<List<SegmentEntity>>
    // Done占绝大多数，近期查询仍按时间范围查，不能改走状态索引。
    @Query("""SELECT id, path, sourceId = 'import' AS imported FROM segments INDEXED BY index_segments_startAt
        WHERE status = 'Done' AND startAt >= :since AND $RECOGNIZABLE_SEGMENT""")
    abstract suspend fun recentRecognizable(since: Long): List<VoiceprintAudioPath>
    @Query("SELECT * FROM segments WHERE startAt >= :start - COALESCE((SELECT duration FROM history_bounds WHERE source='segments'), 1e25) AND startAt < :end AND endAt > :start ORDER BY startAt, id")
    abstract fun observeOverlapping(start: Long, end: Long): Flow<List<SegmentEntity>>
    @Query("""SELECT COALESCE(SUM(CASE WHEN day = :today THEN sentMillis ELSE 0 END), 0) AS todayMillis,
        COALESCE(SUM(sentMillis), 0) AS totalMillis FROM asr_usage""")
    abstract fun observeUsageTotals(today: String): Flow<AsrUsageTotals>
    @Query("SELECT * FROM asr_usage WHERE day >= :from AND day <= :to ORDER BY day")
    abstract fun usageBetween(from: String, to: String): Flow<List<AsrUsageEntity>>
    @Query("SELECT * FROM asr_usage") abstract fun observeUsage(): Flow<List<AsrUsageEntity>>
    // 只重新转写不另发整理请求。已经在等整理的，换版本后再取新原话。
    @Query("""UPDATE import_records SET revision=revision+1,
        speakersReady=CASE WHEN summaryRequested=1 THEN 0 ELSE speakersReady END,
        status=CASE WHEN summaryRequested=1 THEN 'Transcribing' ELSE status END
        WHERE id=:id AND ${RecordingOrigin.FILE_RECORD}""")
    abstract suspend fun invalidateImportSpeech(id: Long)

    @Query("SELECT ${RecordingOrigin.ID} FROM segments s WHERE s.id=:id")
    abstract suspend fun originId(id: Long): Long?

    /** 导入文件的唯一编号；记录 id 换机后会重新从 1 开始，不能用来区分文件。 */
    @Query("SELECT pendingId FROM import_records WHERE id=:id")
    abstract suspend fun importKey(id: Long): String?

    // 超时只影响本段：到期后排在其他候选后面，避免长段反复占住队首。
    @Query("SELECT s.*" + CANDIDATE_ORDER)
    protected abstract suspend fun candidateRows(now: Long): List<SegmentEntity>
    @Transaction
    open suspend fun candidates(now: Long): List<SegmentEntity> {
        refreshFailures(now)
        return candidateRows(now)
    }
    /** 排序与原队列一致。同步交给调用方，读连接在任何转写工作开始前释放。 */
    suspend fun visitCandidates(now: Long, visit: (Long, String?, String?) -> Unit) {
        refreshFailures(now)
        val sql = "SELECT s.id,s.asrSource,CASE WHEN s.status='Pending' THEN s.error END" + CANDIDATE_ORDER.replace(":now","?")
        store.readSql(sql, arrayOf(now, now)) { stmt ->
            while (stmt.step()) visit(stmt.getLong(0), if (stmt.isNull(1)) null else stmt.getText(1),
                if (stmt.isNull(2)) null else stmt.getText(2))
        }
    }

    /** 还没转写的录音总时长（毫秒），决定是否提前转写 */
    @Query("SELECT COALESCE(SUM(endAt - startAt), 0) FROM segments WHERE status = 'Pending'")
    abstract suspend fun pendingMillis(): Long
    @Query("SELECT COALESCE(SUM(endAt - startAt), 0) FROM segments WHERE status = 'Pending' OR (status = 'Failed' AND attempts < 5)")
    abstract fun observePendingMillis(): Flow<Long>
    @Query("SELECT EXISTS(SELECT 1 FROM segments WHERE asrSource = :source AND (status = 'Pending' OR (status = 'Failed' AND attempts < 5 AND nextRetryAt IS NOT NULL)))")
    abstract fun observeQueuedSource(source: String): Flow<Boolean>
    @Query("SELECT MIN(nextRetryAt) FROM segments WHERE status = 'Failed' AND attempts < 5 AND nextRetryAt IS NOT NULL")
    abstract suspend fun earliestRetry(): Long?
    // 云端请求可能已经计费，进程退出后保留当次。纯本机仍可恢复未完成的第五次。
    @Query("""UPDATE segments SET status = 'Failed', error = '任务中断，等待重试',
        nextRetryAt = CASE WHEN COALESCE(asrSource, :defaultSource) IN ('Custom', 'Doubao', 'OfficialCloud')
            AND attempts >= 5 THEN NULL ELSE :now END,
        firstFailedAt = COALESCE(firstFailedAt, :now),
        attempts = CASE WHEN COALESCE(asrSource, :defaultSource) IN ('Custom', 'Doubao', 'OfficialCloud')
            THEN attempts ELSE MAX(attempts - 1, 0) END WHERE status = 'Running'""")
    abstract suspend fun recoverInterrupted(now: Long, defaultSource: String? = null)
    @Query("UPDATE segments SET nextRetryAt = :now WHERE status = 'Failed' AND attempts < 5 AND nextRetryAt > :now")
    abstract suspend fun expediteRetries(now: Long)
    @Query("UPDATE segments SET nextRetryAt = :now WHERE status = 'Failed' AND error = '$WAITING_FOR_ASR_SERVICE' AND attempts < 5 AND nextRetryAt IS NOT NULL")
    abstract suspend fun wakeWaitingAsr(now: Long): Int
    @Query("""UPDATE segments SET status = 'Pending', attempts = 0, nextRetryAt = NULL, error = NULL, completedAt = NULL
        WHERE status = 'Failed' AND COALESCE(asrSource, :defaultSource) = 'Local'""")
    protected abstract suspend fun resetLocalFailures(defaultSource: String?)
    @Transaction
    open suspend fun retryLocalFailures(now: Long, defaultSource: String?) {
        refreshFailures(now)
        resetLocalFailures(defaultSource)
    }
    @Query("UPDATE segments SET status = 'Pending', attempts = 0, nextRetryAt = NULL, error = NULL, completedAt = NULL WHERE status = 'Failed'")
    protected abstract suspend fun resetFailed()
    @Transaction
    open suspend fun retryFailed(now: Long) {
        refreshFailures(now)
        resetFailed()
    }
    @Query("UPDATE segments SET status = 'Abandoned', completedAt = :now, nextRetryAt = NULL, error = CASE WHEN error = '录音文件已不存在' THEN error ELSE '录音损坏，无法转写' END WHERE status = 'Failed' AND $OLD_AUDIO_FAILURE")
    protected abstract suspend fun abandonOldAudio(now: Long)
    @Query("UPDATE segments SET firstFailedAt = :now WHERE status = 'Failed' AND firstFailedAt IS NULL")
    protected abstract suspend fun initializeFailureTime(now: Long)
    @Query("UPDATE segments SET status = 'Quiet', completedAt = :now, nextRetryAt = NULL, error = '多次转写失败' WHERE status = 'Failed' AND error IS NOT '$WAITING_FOR_ASR_SERVICE' AND firstFailedAt < :now - 259200000")
    protected abstract suspend fun quietExpired(now: Long)
    @Transaction
    open suspend fun refreshFailures(now: Long) {
        abandonOldAudio(now)
        initializeFailureTime(now)
        quietExpired(now)
    }
    /** 卡 345：停掉导入文件还没转完的段，记成可手动重试的灰色状态。平时录的、设备同步的、重做中的不动。 */
    @Query("""UPDATE segments SET status = 'Quiet', completedAt = :now, nextRetryAt = NULL, error = '$IMPORT_STOPPED'
        WHERE sourceId = 'import' AND status IN ('Pending', 'Running', 'Failed') AND redoPending = 0
            AND importRecordId IN (SELECT id FROM import_records WHERE ${RecordingOrigin.FILE_RECORD})""")
    abstract suspend fun stopImported(now: Long): Int
    /** 卡 345：导入文件里还在排队或正在转写的段数 */
    @Query("""SELECT COUNT(*) FROM segments WHERE sourceId = 'import' AND status IN ('Pending', 'Running') AND redoPending = 0
        AND importRecordId IN (SELECT id FROM import_records WHERE ${RecordingOrigin.FILE_RECORD})""")
    abstract fun observeImportedPending(): Flow<Int>
    @Query("UPDATE segments SET status = 'Quiet', completedAt = :now, nextRetryAt = NULL WHERE status = 'Failed' AND error IS NOT '$WAITING_FOR_ASR_SERVICE'")
    protected abstract suspend fun quietFailed(now: Long)
    @Transaction
    open suspend fun ignoreFailed(now: Long) {
        refreshFailures(now)
        quietFailed(now)
    }
    @Query("UPDATE segments SET status = 'Pending', attempts = 0, nextRetryAt = NULL, error = NULL, completedAt = NULL, firstFailedAt = NULL WHERE id = :id AND status IN ('Failed', 'Quiet', 'Abandoned')")
    abstract suspend fun retrySegment(id: Long): Int

    @Query("DELETE FROM asr_attempts WHERE segmentId = :id")
    abstract suspend fun deleteAttempts(id: Long)
    @Query("DELETE FROM voiceprint_samples WHERE segmentId = :id OR sourceLineId IN (SELECT id FROM transcript_lines WHERE segmentId = :id)")
    abstract suspend fun deleteSamples(id: Long)
    @Query("DELETE FROM voiceprint_exclusions WHERE segmentId = :id")
    abstract suspend fun deleteExclusions(id: Long)
    @Query("DELETE FROM memory_items WHERE lineId IN (SELECT id FROM transcript_lines WHERE segmentId = :id)")
    abstract suspend fun deleteLineItems(id: Long)
    @Query("DELETE FROM memory_events WHERE id IN (SELECT eventId FROM transcript_lines WHERE segmentId = :id) AND NOT EXISTS (SELECT 1 FROM transcript_lines l WHERE l.eventId = memory_events.id AND l.segmentId != :id)")
    abstract suspend fun deleteExclusiveEvents(id: Long)
    @Query("DELETE FROM segments WHERE id = :id")
    abstract suspend fun deleteSegmentRow(id: Long)

    @Query("UPDATE segments SET status = 'Pending', attempts = 0, nextRetryAt = NULL, error = NULL, completedAt = NULL, playbackDigest = :playbackDigest WHERE id = :id AND status = 'SkippedPlayback'")
    abstract suspend fun transcribeAnyway(id: Long, playbackDigest: Int): Int
    suspend fun transcribeAnyway(id: Long): Int = transcribeAnyway(id, 1)

    /** 放行暂不整理的外放片段；只从 1 变 2，不触发整理。 */
    @Query("UPDATE segments SET playbackDigest = 2 WHERE id = :id AND playbackDigest = 1")
    abstract suspend fun allowPlaybackDigest(id: Long): Int
    @Query("SELECT COUNT(*) FROM segments WHERE status = 'SkippedPlayback'")
    abstract suspend fun skippedPlaybackCount(): Int
    @Query("UPDATE segments SET status = 'SkippedEnv', completedAt = :at, nextRetryAt = NULL, error = NULL, voiceprintProcessedAt = :at WHERE id = :id AND status = 'Running' AND NOT EXISTS (SELECT 1 FROM env_sounds WHERE segmentId = :id AND (restored = 1 OR reportedWrong = 1))")
    abstract suspend fun finishEnvSkip(id: Long, at: Long): Int
    @Query("UPDATE segments SET separateSpeakers = :on WHERE id = :id AND separateSpeakers IS NULL")
    abstract suspend fun rememberSpeakers(id: Long, on: Boolean)
    @Query("UPDATE segments SET separateSpeakers = 0 WHERE id = :id")
    abstract suspend fun topicTraining(id: Long)
    @Query("SELECT id FROM segments WHERE id IN (:ids) AND separateSpeakers = 0 AND (importChannel IS NULL OR speakerCount = 0)")
    abstract suspend fun unseparated(ids: List<Long>): List<Long>
    /** 外放提示只认手机麦克风片段；阈值判定在 SituationPrompt，这里不按毫秒数过滤。 */
    @Query("SELECT id, playbackMillis, speakerIntervals, endAt-startAt AS duration FROM segments WHERE id IN (:ids) AND (sourceId = 'mic' OR speakerIntervals IS NOT NULL)")
    abstract suspend fun playbackMillis(ids: List<Long>): List<SegmentPlayback>
    @Update abstract suspend fun update(row: SegmentEntity)
    @Query("SELECT * FROM segments WHERE id = :id") abstract suspend fun findSegment(id: Long): SegmentEntity?
    /** 只取指定的几段；不要为查几段去读全部历史录音 */
    @Query("SELECT * FROM segments WHERE id IN (:ids)") abstract suspend fun segmentsByIds(ids: List<Long>): List<SegmentEntity>
    @Query("UPDATE segments SET status = 'Running', attempts = attempts + 1, nextRetryAt = NULL, error = NULL WHERE id = :id AND status IN ('Pending', 'Failed')")
    abstract suspend fun claim(id: Long): Int
    @Query("SELECT * FROM segments WHERE id = :id") abstract suspend fun segment(id: Long): SegmentEntity
    @Query("DELETE FROM transcript_lines WHERE segmentId = :id") abstract suspend fun deleteLines(id: Long)
    @Insert abstract suspend fun insertLines(lines: List<TranscriptLineEntity>)
    /** 卡 211：人工修改一句原话：直接替换文字，清掉同音纠正前的旧句，记下修改时间；全文索引由触发器跟上 */
    @Query("UPDATE transcript_lines SET text = :text, originalText = NULL, textEditedAt = :at WHERE id = :id")
    protected abstract suspend fun changeLineText(id: Long, text: String, at: Long): Int

    @Query("UPDATE memory_events SET transcriptEditedAt = :at WHERE id = (SELECT eventId FROM transcript_lines WHERE id = :id)")
    protected abstract suspend fun markEditedEvent(id: Long, at: Long)

    @Transaction
    open suspend fun editLineText(id: Long, text: String, at: Long): Int {
        val changed = changeLineText(id, text, at)
        if (changed > 0) markEditedEvent(id, at)
        return changed
    }

    /** 卡 211：这些录音段里人工改过几句（重新转写会覆盖它们） */
    @Query("SELECT COUNT(*) FROM transcript_lines WHERE segmentId IN (:segmentIds) AND textEditedAt IS NOT NULL")
    abstract suspend fun editedLineCount(segmentIds: List<Long>): Int
    @Query("SELECT * FROM transcript_lines WHERE segmentId = :id ORDER BY startAt, id")
    abstract suspend fun linesForRedo(id: Long): List<TranscriptLineEntity>
    @Query("UPDATE memory_items SET lineId = :replacement WHERE lineId = :old")
    abstract suspend fun remapItemLine(old: Long, replacement: Long?)
    @Query("UPDATE memory_items SET doneHintLineId = :replacement WHERE doneHintLineId = :old")
    abstract suspend fun remapHintLine(old: Long, replacement: Long?)
    /** 保持原话引用有效；只重转写/失败重试均不能偷偷触发事件重整理。 */

    @Query("SELECT * FROM transcript_lines WHERE voiceInputJson IS NOT NULL AND startAt BETWEEN :from AND :to")
    abstract suspend fun voiceInputs(from: Long, to: Long): List<TranscriptLineEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE) abstract suspend fun insertUsage(row: AsrUsageEntity)
    @Query("UPDATE asr_usage SET sentMillis = sentMillis + :millis WHERE day = :day")
    abstract suspend fun addUsage(day: String, millis: Long)
    @Query("UPDATE segments SET sentMillis = sentMillis + :millis WHERE id = :id")
    abstract suspend fun addSegmentUsage(id: Long, millis: Long)
    /** 首次音频入发送队列前先落账；中途失败仍保守计入整段，不扣回。 */
    @Transaction
    open suspend fun reserveAudio(day: String, millis: Long, segmentId: Long?) {
        insertUsage(AsrUsageEntity(day, 0))
        addUsage(day, millis)
        if (segmentId != null) addSegmentUsage(segmentId, millis)
    }
    @Query("UPDATE asr_usage SET inputTokens = inputTokens + :input, outputTokens = outputTokens + :output WHERE day = :day")
    abstract suspend fun addTokens(day: String, input: Long, output: Long)
    @Transaction
    open suspend fun recordTokens(day: String, input: Long?, output: Long?) {
        if (input == null && output == null) return
        insertUsage(AsrUsageEntity(day, 0))
        addTokens(day, (input ?: 0).coerceAtLeast(0), (output ?: 0).coerceAtLeast(0))
    }
    // 调用方在同一事务内核实原路径、任务快照和缺件状态。保留原话和已有的首次失败时间。
    @Query("""UPDATE segments SET status='Abandoned', attempts=attempts+1, firstFailedAt=COALESCE(firstFailedAt,:at),
        completedAt=:at, nextRetryAt=NULL, error=:reason, logId=NULL
        WHERE id IN (:ids) AND localAudio=-1 AND status IN ('Pending','Failed') AND redoPending=0""")
    abstract suspend fun abandonMissing(ids: List<Long>, at: Long, reason: String): Int
    @Insert abstract suspend fun attempts(rows: List<AsrAttemptEntity>)
    @Insert abstract suspend fun attempt(row: AsrAttemptEntity)
    @Query("SELECT errorType FROM asr_attempts WHERE segmentId = :segmentId ORDER BY id DESC LIMIT 1")
    abstract suspend fun lastAttemptError(segmentId: Long): String?
    @Query("SELECT * FROM asr_attempts ORDER BY id DESC LIMIT 20") abstract suspend fun recentAttempts(): List<AsrAttemptEntity>
}
