package app.resound.data

import app.resound.devices.DeviceSyncStore
import app.resound.devices.DeviceTransfer
import app.resound.envsound.EnvSoundDao
import app.resound.envsound.EnvSoundRow
import app.resound.importer.FolderImportDao
import app.resound.importer.FolderObservation
import app.resound.importer.ImportFingerprint
import app.resound.importer.ImportRecordDao
import app.resound.importer.ImportRecordRow
import app.resound.importer.ImportRecordSchema
import app.resound.location.LocationDao
import app.resound.location.LocationPoint
import app.resound.location.LocationSchema
import app.resound.location.PlaceDao
import app.resound.location.PlaceRow
import app.resound.location.PlaceSchema
import app.resound.push.PushDao
import app.resound.redo.RedoDao
import app.resound.redo.RedoSnapshotRow
import app.resound.search.EmbeddingEntity
import app.resound.search.EventFts
import app.resound.search.ItemFts
import app.resound.search.LineFts
import app.resound.search.SearchIndex
import app.resound.screentime.PlaybackRow
import app.resound.screentime.ScreenAppNameRow
import app.resound.screentime.ScreenCoverageGapRow
import app.resound.screentime.ScreenEventRow
import app.resound.screentime.ScreenPullStateRow
import app.resound.screentime.ScreenTimeDao
import app.resound.skills.SkillCardRow
import app.resound.skills.SkillDao
import app.resound.skills.SkillRunRow
import app.resound.things.ThingDao
import app.resound.things.ThingRecordRow
import app.resound.things.ThingRow
import app.resound.things.ThingSchema
import app.resound.things.ThingWatchState
import app.resound.topic.TopicDao
import app.resound.topic.TopicMarkRow
import app.resound.topic.TopicRow
import app.resound.topic.TopicSchema
import app.resound.topic.TopicSpanRow

import androidx.sqlite.execSQL
import androidx.room.*
import androidx.room.migration.Migration
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "segments", indices = [Index(value = ["localAudio", "startAt"]), Index(value = ["sourceId", "status"]), Index("startAt"), Index(value = ["path"], unique = true), Index("importRecordId"), Index(value = ["status",
    "voiceprintProcessedAt"])], foreignKeys = [ForeignKey(entity = ImportRecordRow::class, parentColumns = ["id"], childColumns = ["importRecordId"], onDelete = ForeignKey.SET_NULL)])
data class SegmentEntity(@PrimaryKey(autoGenerate = true) val id: Long = 0, val startAt: Long, val endAt: Long,
    val sourceId: String, val path: String, val sizeBytes: Long, val status: String = "Pending",
    @ColumnInfo(defaultValue = "0") val attempts: Int = 0,
    val nextRetryAt: Long? = null, val error: String? = null, val completedAt: Long? = null,
    val logId: String? = null, @ColumnInfo(defaultValue = "0") val sentMillis: Long = 0, val voiceprintProcessedAt: Long? = null,
    @ColumnInfo(defaultValue = "0") val playbackMillis: Long = 0, val firstFailedAt: Long? = null, val asrSource: String? = null, @ColumnInfo(defaultValue = "0") val redoPending: Boolean = false,
    /** null 为升级前尚未确定；首次转写按录音开始时刻固化。 */
    val separateSpeakers: Boolean? = null, val importRecordId: Long? = null, val importChannel: Int? = null, val speakerCount: Int? = null,
    /** 外放「仍要转写」片段的整理闸：0 正常；1 暂不参与整理；2 用户已放行。 */
    @ColumnInfo(defaultValue = "0") val playbackDigest: Int = 0, val speakerIntervals: String? = null,
    /** 本机原声核验状态。0 待核验，1 存在，-1 已清理。日卷恢复后重新核验。 */
    @ColumnInfo(defaultValue = "0") val localAudio: Int = 0)
@Entity(tableName = "watchdog", indices = [Index("at"), Index("gapStart"), Index(value = ["type", "at"])])
data class EventEntity(@PrimaryKey(autoGenerate = true) val id: Long = 0, val at: Long, val type: String,
    val detail: String?, val batteryPercent: Int?, val charging: Boolean?, val gapStart: Long? = null, val gapEnd: Long? = null)
@Entity(tableName = "heartbeats", indices = [Index("at")])
data class HeartbeatEntity(@PrimaryKey(autoGenerate = true) val id: Long = 0, val at: Long,
    val intervalStart: Long, val running: Boolean, val session: String)
@Entity(tableName = "battery", indices = [Index("at")])
data class BatteryEntity(@PrimaryKey(autoGenerate = true) val id: Long = 0, val at: Long,
    val percent: Int?, val charging: Boolean?)

@Entity(tableName = "app_power", indices = [Index("at")])
data class AppPowerEntity(@PrimaryKey(autoGenerate = true) val id: Long = 0,
    val at: Long, val elapsedMs: Long, val session: String, val cpuMs: Long,
    val txBytes: Long, val rxBytes: Long, val micMs: Long, val charging: Boolean?,
    val chargeEpoch: Long, val capacityMah: Double)

@Dao
interface CaptureDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun segment(row: SegmentEntity)
    @Insert suspend fun event(row: EventEntity)
    @Insert suspend fun heartbeat(row: HeartbeatEntity)
    @Insert suspend fun battery(row: BatteryEntity)
    @Insert suspend fun appPower(row: AppPowerEntity)
    // 包含跨午夜的相邻样本；估算时裁剪至当天。
    @Transaction
    @Query("SELECT * FROM app_power WHERE at >= :start - 1200000 AND at <= :end + 1200000 ORDER BY at, id")
    fun appPowerSamples(start: Long, end: Long): Flow<List<AppPowerEntity>>
    @Transaction
    @Query("SELECT * FROM segments WHERE startAt >= :start - COALESCE((SELECT duration FROM history_bounds WHERE source='segments'), 1e25) AND startAt < :end AND endAt > :start ORDER BY startAt")
    fun segments(start: Long, end: Long): Flow<List<SegmentEntity>>
    @Query("SELECT * FROM watchdog WHERE (at >= :start AND at < :end) OR (gapStart < :end AND gapEnd > :start) ORDER BY at")
    fun events(start: Long, end: Long): Flow<List<EventEntity>>
    @Query("SELECT * FROM heartbeats WHERE at <= :end + COALESCE((SELECT duration FROM history_bounds WHERE source='heartbeats'), 1e25) AND intervalStart < :end AND at > :start ORDER BY at")
    fun heartbeats(start: Long, end: Long): Flow<List<HeartbeatEntity>>
    @Query("SELECT * FROM battery WHERE at >= :start AND at < :end ORDER BY at")
    fun batteries(start: Long, end: Long): Flow<List<BatteryEntity>>
}

@Database(entities = [app.resound.night.NightRow::class, app.resound.night.NightEventRow::class, app.resound.night.NightClipRow::class, app.resound.night.NightEnvelopeRow::class, app.resound.night.NightFeedbackRow::class, app.resound.night.NightTagRow::class, app.resound.night.NightTagLink::class, app.resound.night.NightDreamRow::class, app.resound.night.NightPersonalRow::class, app.resound.night.NightWeekRow::class, app.resound.night.NightNoticeRow::class, app.resound.importer.FolderRecordingRow::class, app.resound.marks.MarkRow::class, TopicRow::class, TopicSpanRow::class, TopicMarkRow::class, DeviceTransfer::class, ImportFingerprint::class, FolderObservation::class,
    PrivacyFileCleanup::class, ThingRow::class, ThingRecordRow::class, ThingWatchState::class, ImportRecordRow::class, RedoSnapshotRow::class, SegmentEntity::class,
    HistoryBound::class, EventEntity::class, HeartbeatEntity::class, BatteryEntity::class,
    TranscriptLineEntity::class, AsrUsageEntity::class, AsrAttemptEntity::class,
    MemoryEventEntity::class, MemoryItemEntity::class, LlmUsageV2Entity::class, AppPowerEntity::class,
    VoiceprintOtherEntity::class, VoiceprintSampleEntity::class, VoiceprintExclusionEntity::class, VoiceprintPersonEntity::class,
    AskConversationEntity::class, AskMessageEntity::class, ReviewEntity::class, LineFts::class, EventFts::class,
    ItemFts::class, EmbeddingEntity::class,
    PendingDigest::class, EnvSoundRow::class, SkillCardRow::class, SkillRunRow::class, LocationPoint::class, PlaceRow::class,
    ScreenEventRow::class, ScreenAppNameRow::class, ScreenPullStateRow::class, ScreenCoverageGapRow::class, PlaybackRow::class],
    version = CaptureDatabase.VERSION, exportSchema = true)
@ConstructedBy(CaptureDatabaseConstructor::class)
abstract class CaptureDatabase : RoomDatabase() {
    /** 由安卓装配入口传入；内存测试库为 null，不从底层连接反查路径。 */
    var filePath: String? = null

    abstract fun night(): app.resound.night.NightDao
    abstract fun marks(): app.resound.marks.MarkDao
    abstract fun topics(): TopicDao
    abstract fun deviceSync(): DeviceSyncStore
    abstract fun folderRecordings(): app.resound.importer.FolderRecordingDao
    abstract fun folderImports(): FolderImportDao
    abstract fun imports(): ImportRecordDao
    abstract fun things(): ThingDao
    abstract fun redoData(): RedoDao
    abstract fun envSound(): EnvSoundDao
    abstract fun push(): PushDao
    abstract fun privacy(): PrivacyDao
    abstract fun capture(): CaptureDao
    abstract fun voiceInput(): VoiceInputDao
    abstract fun transcribe(): TranscribeDao
    abstract fun memory(): MemoryDao
    abstract fun voiceprint(): VoiceprintDao
    abstract fun ask(): AskDao
    abstract fun review(): ReviewDao
    abstract fun skills(): SkillDao
    abstract fun location(): LocationDao
    abstract fun places(): PlaceDao
    abstract fun screenTime(): ScreenTimeDao
    companion object {
        /** 当前数据库版本；加迁移时同步改这里 */
        const val VERSION = 53

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("ALTER TABLE segments ADD COLUMN attempts INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE segments ADD COLUMN nextRetryAt INTEGER")
                db.execSQL("ALTER TABLE segments ADD COLUMN error TEXT")
                db.execSQL("ALTER TABLE segments ADD COLUMN completedAt INTEGER")
                db.execSQL("ALTER TABLE segments ADD COLUMN logId TEXT")
                db.execSQL("ALTER TABLE segments ADD COLUMN sentMillis INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE segments SET status = 'Pending' WHERE status = '待转写'")
                db.execSQL("CREATE TABLE IF NOT EXISTS transcript_lines (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, segmentId INTEGER NOT NULL, startAt INTEGER NOT NULL, endAt INTEGER NOT NULL, text TEXT NOT NULL, speakerTag TEXT, speakerName TEXT, FOREIGN KEY(segmentId) REFERENCES segments(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_transcript_lines_segmentId ON transcript_lines(segmentId)")
                db.execSQL("CREATE TABLE IF NOT EXISTS asr_usage (day TEXT NOT NULL PRIMARY KEY, sentMillis INTEGER NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS asr_attempts (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, segmentId INTEGER, at INTEGER NOT NULL, result TEXT NOT NULL, errorType TEXT, elapsedMillis INTEGER NOT NULL, sentMillis INTEGER NOT NULL, logId TEXT)")
            }
        }
        /** 加入大模型整理：事件、提取项、用量；句子加“归入哪件事”和“整理时间”。旧句子都算没整理过。 */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("ALTER TABLE transcript_lines ADD COLUMN eventId INTEGER")
                db.execSQL("ALTER TABLE transcript_lines ADD COLUMN digestedAt INTEGER")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_transcript_lines_eventId ON transcript_lines(eventId)")
                db.execSQL("CREATE TABLE IF NOT EXISTS memory_events (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, startAt INTEGER NOT NULL, endAt INTEGER NOT NULL, scene TEXT NOT NULL, title TEXT NOT NULL, summary TEXT NOT NULL, pointsJson TEXT NOT NULL, peopleJson TEXT NOT NULL, place TEXT, emotion TEXT, intensity INTEGER, important INTEGER NOT NULL, deleted INTEGER NOT NULL DEFAULT 0, createdAt INTEGER NOT NULL, model TEXT NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_memory_events_startAt ON memory_events(startAt)")
                db.execSQL("CREATE TABLE IF NOT EXISTS memory_items (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, eventId INTEGER NOT NULL, category TEXT NOT NULL, kind TEXT, content TEXT NOT NULL, dueText TEXT, dueAt INTEGER, who TEXT, lineId INTEGER, status TEXT NOT NULL, createdAt INTEGER NOT NULL, FOREIGN KEY(eventId) REFERENCES memory_events(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_memory_items_eventId ON memory_items(eventId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_memory_items_status ON memory_items(status)")
                db.execSQL("CREATE TABLE IF NOT EXISTS llm_usage (day TEXT NOT NULL, promptTokens INTEGER NOT NULL, completionTokens INTEGER NOT NULL, calls INTEGER NOT NULL, PRIMARY KEY(day))")
            }
        }
        /** 自身耗电采样表 */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("CREATE TABLE IF NOT EXISTS app_power (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, at INTEGER NOT NULL, elapsedMs INTEGER NOT NULL, session TEXT NOT NULL, cpuMs INTEGER NOT NULL, txBytes INTEGER NOT NULL, rxBytes INTEGER NOT NULL, micMs INTEGER NOT NULL, charging INTEGER, chargeEpoch INTEGER NOT NULL, capacityMah REAL NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_app_power_at ON app_power(at)")
            }
        }
        /** 声纹：句子相似度、录音段声纹处理时间、样本与排除表 */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("ALTER TABLE transcript_lines ADD COLUMN speakerScore REAL")
                db.execSQL("ALTER TABLE segments ADD COLUMN voiceprintProcessedAt INTEGER")
                db.execSQL("CREATE TABLE IF NOT EXISTS voiceprint_samples (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, source TEXT NOT NULL, sourceLineId INTEGER, segmentId INTEGER, groupKey TEXT, vector BLOB NOT NULL, durationMillis INTEGER NOT NULL, createdAt INTEGER NOT NULL)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_voiceprint_samples_segmentId_groupKey ON voiceprint_samples(segmentId, groupKey)")
                db.execSQL("CREATE TABLE IF NOT EXISTS voiceprint_exclusions (segmentId INTEGER NOT NULL, groupKey TEXT NOT NULL, createdAt INTEGER NOT NULL, PRIMARY KEY(segmentId, groupKey))")
            }
        }
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("CREATE TABLE IF NOT EXISTS ask_conversations (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, createdAt INTEGER NOT NULL, title TEXT NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS ask_messages (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, conversationId INTEGER NOT NULL, role TEXT NOT NULL, text TEXT NOT NULL, sourcesJson TEXT NOT NULL, at INTEGER NOT NULL, error TEXT, FOREIGN KEY(conversationId) REFERENCES ask_conversations(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_ask_messages_conversationId ON ask_messages(conversationId)")
            }
        }
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("CREATE TABLE IF NOT EXISTS reviews (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, type TEXT NOT NULL, startDate TEXT NOT NULL, endDate TEXT NOT NULL, brief TEXT NOT NULL, sectionsJson TEXT NOT NULL, generatedAt INTEGER NOT NULL, model TEXT NOT NULL)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_reviews_type_startDate_endDate ON reviews(type, startDate, endDate)")
            }
        }
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("ALTER TABLE segments ADD COLUMN playbackMillis INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("CREATE TABLE IF NOT EXISTS voiceprint_people (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, name TEXT NOT NULL, createdAt INTEGER NOT NULL)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_voiceprint_people_name ON voiceprint_people(name)")
                db.execSQL("ALTER TABLE voiceprint_samples ADD COLUMN personId INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE transcript_lines ADD COLUMN speakerPersonId INTEGER")
                db.execSQL("ALTER TABLE transcript_lines ADD COLUMN speakerManual INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE transcript_lines SET speakerPersonId = 0 WHERE speakerName = '我'")
                db.execSQL("UPDATE transcript_lines SET speakerManual = 1 WHERE speakerName IS NOT NULL AND speakerName != '我'")
                db.execSQL("UPDATE transcript_lines SET speakerManual = 1 WHERE EXISTS (SELECT 1 FROM voiceprint_samples s WHERE s.source = 'line' AND s.segmentId = transcript_lines.segmentId AND s.groupKey = CASE WHEN transcript_lines.speakerTag IS NULL THEN 'line:' || transcript_lines.id ELSE 'tag:' || transcript_lines.speakerTag END)")
                db.execSQL("UPDATE transcript_lines SET speakerManual = 1 WHERE EXISTS (SELECT 1 FROM voiceprint_exclusions e WHERE e.segmentId = transcript_lines.segmentId AND e.groupKey = CASE WHEN transcript_lines.speakerTag IS NULL THEN 'line:' || transcript_lines.id ELSE 'tag:' || transcript_lines.speakerTag END)")
            }
        }
        /** 历史完成项没有准确完成时间，暂用提取时间回填。 */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("ALTER TABLE memory_items ADD COLUMN doneAt INTEGER")
                db.execSQL("ALTER TABLE memory_items ADD COLUMN statusChangedAt INTEGER")
                db.execSQL("ALTER TABLE memory_items ADD COLUMN sortOrder INTEGER")
                db.execSQL("UPDATE memory_items SET doneAt = createdAt WHERE status = 'Done'")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_memory_items_dueAt ON memory_items(dueAt)")
            }
        }
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("ALTER TABLE ask_messages ADD COLUMN actionJson TEXT")
                db.execSQL("CREATE TABLE IF NOT EXISTS embeddings (kind TEXT NOT NULL, refId INTEGER NOT NULL, model TEXT NOT NULL, dim INTEGER NOT NULL, vector BLOB NOT NULL, updatedAt INTEGER NOT NULL, PRIMARY KEY(kind, refId))")
                SearchIndex.install(db::execSQL, backfill = true)
            }
        }
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("CREATE TABLE IF NOT EXISTS skill_cards (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, skillId TEXT NOT NULL, skillVersion INTEGER NOT NULL, skillName TEXT NOT NULL, icon TEXT NOT NULL, date INTEGER NOT NULL, entity TEXT NOT NULL, at INTEGER NOT NULL, endAt INTEGER, title TEXT NOT NULL, summary TEXT NOT NULL, fieldsJson TEXT NOT NULL, valuesJson TEXT NOT NULL, evidenceJson TEXT NOT NULL, generatedAt INTEGER NOT NULL, manual INTEGER NOT NULL, deletedAt INTEGER, aliasesJson TEXT NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_skill_cards_date ON skill_cards(date)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_skill_cards_skillId_date ON skill_cards(skillId, date)")
                db.execSQL("CREATE TABLE IF NOT EXISTS skill_runs (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, skillId TEXT NOT NULL, date INTEGER NOT NULL, at INTEGER NOT NULL, ok INTEGER NOT NULL, result TEXT NOT NULL, tokens INTEGER NOT NULL, kind TEXT NOT NULL, retryable INTEGER NOT NULL, purpose TEXT NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_skill_runs_skillId_date ON skill_runs(skillId, date)")
            }
        }
        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("ALTER TABLE memory_items ADD COLUMN mergedInto INTEGER")
                db.execSQL("ALTER TABLE memory_items ADD COLUMN noMerge INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("ALTER TABLE memory_events ADD COLUMN starred INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE memory_events ADD COLUMN starredAt INTEGER")
            }
        }
        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("CREATE TABLE IF NOT EXISTS llm_usage_v2 (day TEXT NOT NULL, purpose TEXT NOT NULL, promptTokens INTEGER NOT NULL, completionTokens INTEGER NOT NULL, calls INTEGER NOT NULL, PRIMARY KEY(day, purpose))")
                db.execSQL("INSERT INTO llm_usage_v2 (day, purpose, promptTokens, completionTokens, calls) SELECT day, 'Other', promptTokens, completionTokens, calls FROM llm_usage")
                db.execSQL("DROP TABLE llm_usage")
            }
        }
        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("ALTER TABLE memory_items ADD COLUMN deleted INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE memory_items ADD COLUMN editedAt INTEGER")
                db.execSQL("ALTER TABLE memory_items ADD COLUMN doneHintLineId INTEGER")
                db.execSQL("ALTER TABLE memory_items ADD COLUMN doneHintAt INTEGER")
                db.execSQL("ALTER TABLE memory_items ADD COLUMN dismissedDoneLinesJson TEXT NOT NULL DEFAULT '[]'")
                db.execSQL("ALTER TABLE memory_items ADD COLUMN reminderVersion INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("ALTER TABLE transcript_lines ADD COLUMN voiceInputJson TEXT")
                db.execSQL("ALTER TABLE transcript_lines ADD COLUMN voiceInputPendingUntil INTEGER")
            }
        }
        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                // 重建表会移除条目的搜索触发器；跨表触发器也先撤下，改名后统一恢复。
                db.execSQL("DROP TRIGGER IF EXISTS search_event_hidden")
                db.execSQL("CREATE TABLE memory_items_new (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, eventId INTEGER, category TEXT NOT NULL, kind TEXT, content TEXT NOT NULL, dueText TEXT, dueAt INTEGER, who TEXT, lineId INTEGER, status TEXT NOT NULL, createdAt INTEGER NOT NULL, doneAt INTEGER, statusChangedAt INTEGER, sortOrder INTEGER, mergedInto INTEGER, noMerge INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0, editedAt INTEGER, doneHintLineId INTEGER, doneHintAt INTEGER, dismissedDoneLinesJson TEXT NOT NULL DEFAULT '[]', reminderVersion INTEGER NOT NULL DEFAULT 0, origin TEXT NOT NULL DEFAULT 'digest', sourceText TEXT, FOREIGN KEY(eventId) REFERENCES memory_events(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                db.execSQL("INSERT INTO memory_items_new (id,eventId,category,kind,content,dueText,dueAt,who,lineId,status,createdAt,doneAt,statusChangedAt,sortOrder,mergedInto,noMerge,deleted,editedAt,doneHintLineId,doneHintAt,dismissedDoneLinesJson,reminderVersion) SELECT id,eventId,category,kind,content,dueText,dueAt,who,lineId,status,createdAt,doneAt,statusChangedAt,sortOrder,mergedInto,noMerge,deleted,editedAt,doneHintLineId,doneHintAt,dismissedDoneLinesJson,reminderVersion FROM memory_items")
                db.execSQL("DROP TABLE memory_items")
                db.execSQL("ALTER TABLE memory_items_new RENAME TO memory_items")
                listOf("eventId", "status", "dueAt").forEach { column ->
                    db.execSQL("CREATE INDEX index_memory_items_$column ON memory_items($column)")
                }
                SearchIndex.install(db::execSQL, backfill = false)
            }
        }
        val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("ALTER TABLE memory_items ADD COLUMN strongReminder INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("ALTER TABLE memory_events ADD COLUMN editedAt INTEGER")
                db.execSQL("ALTER TABLE memory_events ADD COLUMN originalTitle TEXT")
                db.execSQL("ALTER TABLE memory_events ADD COLUMN originalSummary TEXT")
                db.execSQL("ALTER TABLE memory_events ADD COLUMN originalPointsJson TEXT")
            }
        }
        val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("ALTER TABLE segments ADD COLUMN firstFailedAt INTEGER")
                // 老数据优先使用首次失败日志；没有日志的段在启动维护时开始计时。
                db.execSQL("UPDATE segments SET firstFailedAt = (SELECT MIN(at) FROM asr_attempts WHERE segmentId = segments.id AND result = 'Failed') WHERE status = 'Failed'")
            }
        }
        val MIGRATION_21_22 = object : Migration(21, 22) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("ALTER TABLE transcript_lines ADD COLUMN originalText TEXT")
            }
        }
        val MIGRATION_22_23 = object : Migration(22, 23) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("CREATE TABLE IF NOT EXISTS env_sounds (segmentId INTEGER NOT NULL PRIMARY KEY, startAt INTEGER NOT NULL, endAt INTEGER NOT NULL, path TEXT NOT NULL, verdict TEXT NOT NULL, reason TEXT, tags TEXT NOT NULL, sounds TEXT NOT NULL, scores TEXT NOT NULL, skipped INTEGER NOT NULL, markMedia INTEGER NOT NULL, restored INTEGER NOT NULL, reportedWrong INTEGER NOT NULL, elapsedMs INTEGER NOT NULL, FOREIGN KEY(segmentId) REFERENCES segments(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_env_sounds_startAt ON env_sounds(startAt)")
            }
        }
        /** 全部迁移，按版本顺序。新增版本只在这里加一条；App 和迁移测试都用它，不再各写一份清单 */
        val MIGRATION_23_24 = object : Migration(23, 24) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("ALTER TABLE segments ADD COLUMN asrSource TEXT")
                db.execSQL("ALTER TABLE segments ADD COLUMN redoPending INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE TABLE IF NOT EXISTS redo_snapshot (slot INTEGER NOT NULL PRIMARY KEY, jobId TEXT NOT NULL, at INTEGER NOT NULL, payload TEXT NOT NULL, applied INTEGER NOT NULL)")
            }
        }
        val MIGRATION_24_25 = object : Migration(24, 25) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("ALTER TABLE segments ADD COLUMN separateSpeakers INTEGER")
                db.execSQL("UPDATE segments SET separateSpeakers = 1 WHERE status IN ('Done', 'Empty')")
            }
        }
        val MIGRATION_25_26 = object : Migration(25, 26) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("CREATE TABLE IF NOT EXISTS import_records (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, pendingId TEXT NOT NULL, fileName TEXT NOT NULL, kind TEXT NOT NULL, startAt INTEGER NOT NULL, endAt INTEGER NOT NULL, byChannel INTEGER NOT NULL, status TEXT NOT NULL, error TEXT, cardId INTEGER, ingestComplete INTEGER NOT NULL, revision INTEGER NOT NULL, summaryRequested INTEGER NOT NULL, speakersReady INTEGER NOT NULL)")
                db.execSQL("CREATE UNIQUE INDEX index_import_records_pendingId ON import_records(pendingId)")
                db.execSQL("CREATE INDEX index_import_records_startAt ON import_records(startAt)")
                db.execSQL("ALTER TABLE segments ADD COLUMN importRecordId INTEGER REFERENCES import_records(id) ON DELETE SET NULL")
                db.execSQL("ALTER TABLE segments ADD COLUMN importChannel INTEGER")
                db.execSQL("ALTER TABLE segments ADD COLUMN speakerCount INTEGER")
                db.execSQL("CREATE INDEX index_segments_importRecordId ON segments(importRecordId)")
                ImportRecordSchema.install(db)
            }
        }
        /** 卡 079 寻物 */
        val MIGRATION_26_27 = object : Migration(26, 27) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) = ThingSchema.create(db)
        }
        val MIGRATION_27_28 = object : Migration(27, 28) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("CREATE TABLE IF NOT EXISTS privacy_file_cleanup (path TEXT NOT NULL PRIMARY KEY)")
            }
        }
        val MIGRATION_28_29 = object : Migration(28, 29) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) = PendingDigestSchema.create(db)
        }
        val MIGRATION_29_30 = object : Migration(29, 30) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("CREATE TABLE IF NOT EXISTS import_fingerprints (fingerprint TEXT NOT NULL PRIMARY KEY, seenAt INTEGER NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS folder_observations (folderId TEXT NOT NULL, documentId TEXT NOT NULL, size INTEGER NOT NULL, modified INTEGER NOT NULL, ignored INTEGER NOT NULL, fingerprint TEXT, PRIMARY KEY(folderId, documentId))")
            }
        }
        val MIGRATION_30_31 = object : Migration(30, 31) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("CREATE TABLE IF NOT EXISTS device_transfers (`key` TEXT NOT NULL PRIMARY KEY, device TEXT NOT NULL, fileId TEXT NOT NULL, name TEXT NOT NULL, size INTEGER, startedAt INTEGER, duration INTEGER, format TEXT NOT NULL, fromMillis INTEGER NOT NULL, toMillis INTEGER NOT NULL, phoneStart INTEGER NOT NULL, received INTEGER NOT NULL, imported INTEGER NOT NULL, deleted INTEGER NOT NULL)")
            }
        }
        /** 足迹（PR #19）：全天定位点、地名缓存（含手动改名与“家”）；原为 29→30，与 0.2.20/0.2.21 的版本顺延为 31→32 */
        val MIGRATION_31_32 = object : Migration(31, 32) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                LocationSchema.create(db)
                PlaceSchema.create(db)
                PlaceSchema.addManual(db)
            }
        }
        val MIGRATION_32_33 = object : Migration(32, 33) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) = TopicSchema.create(db)
        }
        /** 卡 183：只建测量通过的两个索引；Room 的升级事务负责中断回滚。 */
        val MIGRATION_33_34 = object : Migration(33, 34) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_segments_status_voiceprintProcessedAt` ON `segments` (`status`, `voiceprintProcessedAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transcript_lines_startAt` ON `transcript_lines` (`startAt`)")
            }
        }
        /** 屏幕时间四张表；事件唯一索引（at,pkg,type,cls）让重复拉取靠冲突忽略去重。 */
        val MIGRATION_34_35 = object : Migration(34, 35) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `screen_events` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `at` INTEGER NOT NULL, `pkg` TEXT NOT NULL, `cls` TEXT NOT NULL DEFAULT '', `type` INTEGER NOT NULL)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_screen_events_at_pkg_type_cls` ON `screen_events` (`at`, `pkg`, `type`, `cls`)")
                db.execSQL("CREATE TABLE IF NOT EXISTS `screen_app_names` (`pkg` TEXT NOT NULL PRIMARY KEY, `name` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS `screen_pull_state` (`source` TEXT NOT NULL PRIMARY KEY, `coveredUntil` INTEGER, `floor` INTEGER NOT NULL DEFAULT 0)")
                db.execSQL("CREATE TABLE IF NOT EXISTS `screen_coverage_gaps` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `source` TEXT NOT NULL, `fromAt` INTEGER NOT NULL, `untilAt` INTEGER NOT NULL, `code` TEXT NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_screen_coverage_gaps_source_fromAt` ON `screen_coverage_gaps` (`source`, `fromAt`)")
            }
        }
        /** 设备播放历史表；untilAt 播放中为 null。SQL 与实体 createSql 对齐，避免两路径 sqlite_master 文本分叉。 */
        val MIGRATION_35_36 = object : Migration(35, 36) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `playback_rows` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `sessionKey` TEXT NOT NULL, `pkg` TEXT NOT NULL, `name` TEXT NOT NULL, `title` TEXT, `subtitle` TEXT, `fromAt` INTEGER NOT NULL, `untilAt` INTEGER, `lastSeenAt` INTEGER NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_playback_rows_fromAt` ON `playback_rows` (`fromAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_playback_rows_sessionKey` ON `playback_rows` (`sessionKey`)")
            }
        }
        /** 外放「仍要转写」片段的整理闸列。 */
        val MIGRATION_36_37 = object : Migration(36, 37) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("ALTER TABLE segments ADD COLUMN playbackDigest INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_37_38 = object : Migration(37, 38) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) = app.resound.marks.MarkSchema.create(db)
        }
        val MIGRATION_38_39 = object : Migration(38, 39) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) = app.resound.importer.FolderRecordingSchema.create(db)
        }
        val MIGRATION_39_40 = object : Migration(39, 40) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) = app.resound.night.NightSchema.create(db)
        }
        val MIGRATION_40_41 = object : Migration(40, 41) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.prepare("PRAGMA table_info(segments)").use { columns ->
                    while (columns.step()) if (columns.getText(1) == "speakerIntervals") return
                }
                db.execSQL("ALTER TABLE segments ADD COLUMN speakerIntervals TEXT")
            }
        }
        /** 卡 211：原话可人工修改，记下修改时间 */
        val MIGRATION_42_43 = object : Migration(42, 43) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                val existing = db.prepare("PRAGMA table_info(transcript_lines)").use { cursor ->
                    buildSet { while (cursor.step()) add(cursor.getText(1)) }
                }
                if ("textEditedAt" !in existing) db.execSQL("ALTER TABLE transcript_lines ADD COLUMN `textEditedAt` INTEGER")
            }
        }
        val MIGRATION_41_42 = object : Migration(41, 42) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                val existing = db.prepare("PRAGMA table_info(nights)").use { cursor ->
                    buildSet { while (cursor.step()) add(cursor.getText(1)) }
                }
                for (name in listOf("kind", "windowId")) if (name !in existing) {
                    db.execSQL("ALTER TABLE nights ADD COLUMN `$name` TEXT NOT NULL DEFAULT 'night'")
                }
                db.execSQL("DROP INDEX IF EXISTS index_nights_date")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_nights_date_kind` ON `nights` (`date`, `kind`)")
            }
        }
        val MIGRATION_43_44 = object : Migration(43, 44) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                val existing = db.prepare("PRAGMA table_info(asr_usage)").use { cursor ->
                    buildSet { while (cursor.step()) add(cursor.getText(1)) }
                }
                for (name in listOf("inputTokens", "outputTokens")) if (name !in existing) {
                    db.execSQL("ALTER TABLE asr_usage ADD COLUMN $name INTEGER NOT NULL DEFAULT 0")
                }
            }
        }
        val MIGRATION_44_45 = object : Migration(44, 45) {
            override fun migrate(connection: androidx.sqlite.SQLiteConnection) {
                val exists = connection.prepare("PRAGMA table_info(llm_usage_v2)").use { cursor ->
                    while (cursor.step()) if (cursor.getText(1) == "cachedTokens") return@use true
                    false
                }
                if (!exists) connection.execSQL("ALTER TABLE llm_usage_v2 ADD COLUMN cachedTokens INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_45_46 = object : Migration(45, 46) {
            override fun migrate(connection: androidx.sqlite.SQLiteConnection) {
                val columns = connection.prepare("PRAGMA table_info(skill_cards)").use { cursor ->
                    buildSet { while (cursor.step()) add(cursor.getText(1)) }
                }
                if ("editedValuesJson" !in columns) connection.execSQL("ALTER TABLE skill_cards ADD COLUMN editedValuesJson TEXT")
                if ("phoneNotificationPending" !in columns) connection.execSQL("ALTER TABLE skill_cards ADD COLUMN phoneNotificationPending INTEGER NOT NULL DEFAULT 0")
                val eventColumns = connection.prepare("PRAGMA table_info(memory_events)").use { cursor ->
                    buildSet { while (cursor.step()) add(cursor.getText(1)) }
                }
                if ("peopleEditsJson" !in eventColumns) connection.execSQL("ALTER TABLE memory_events ADD COLUMN peopleEditsJson TEXT")
                if ("transcriptEditedAt" !in eventColumns) {
                    connection.execSQL("ALTER TABLE memory_events ADD COLUMN transcriptEditedAt INTEGER")
                    connection.execSQL("""UPDATE memory_events SET transcriptEditedAt = (
                        SELECT MAX(textEditedAt) FROM transcript_lines WHERE eventId = memory_events.id
                        AND textEditedAt > COALESCE(digestedAt, 0))
                        WHERE id IN (SELECT eventId FROM transcript_lines WHERE textEditedAt > COALESCE(digestedAt, 0))""")
                }
            }
        }
        val MIGRATION_46_47 = object : Migration(46, 47) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `history_bounds` (`source` TEXT NOT NULL, `duration` INTEGER NOT NULL, PRIMARY KEY(`source`))")
                HistoryBounds.install(db::execSQL)
                val hasLocalAudio = db.prepare("PRAGMA table_info(segments)").use { c ->
                    var found = false
                    while (c.step()) if (c.getText(1) == "localAudio") found = true
                    found
                }
                if (!hasLocalAudio) db.execSQL("ALTER TABLE segments ADD COLUMN localAudio INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_memory_items_deleted` ON `memory_items` (`deleted`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_memory_items_editedAt` ON `memory_items` (`editedAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_memory_events_createdAt` ON `memory_events` (`createdAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_screen_events_pkg` ON `screen_events` (`pkg`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_nights_kind_date` ON `nights` (`kind`, `date`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_nights_state_end` ON `nights` (`state`, `end`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_night_events_vetoed_nightId` ON `night_events` (`vetoed`, `nightId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_night_events_kind_nightId_end` ON `night_events` (`kind`, `nightId`, `end`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_night_clips_confirmed_expiresAt` ON `night_clips` (`confirmed`, `expiresAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_reviews_endDate` ON `reviews` (`endDate`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_segments_localAudio_startAt` ON `segments` (`localAudio`, `startAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_segments_sourceId_status` ON `segments` (`sourceId`, `status`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transcript_lines_digestedAt_startAt` ON `transcript_lines` (`digestedAt`, `startAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transcript_lines_speakerPersonId_startAt` ON `transcript_lines` (`speakerPersonId`, `startAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transcript_lines_voiceInputPendingUntil` ON `transcript_lines` (`voiceInputPendingUntil`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_memory_items_createdAt` ON `memory_items` (`createdAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_memory_items_mergedInto` ON `memory_items` (`mergedInto`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_memory_items_doneAt` ON `memory_items` (`doneAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_memory_items_lineId` ON `memory_items` (`lineId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_import_records_cardId` ON `import_records` (`cardId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_memory_items_doneHintLineId` ON `memory_items` (`doneHintLineId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_memory_items_category_createdAt` ON `memory_items` (`category`, `createdAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_memory_items_origin_createdAt` ON `memory_items` (`origin`, `createdAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_memory_events_starred_starredAt` ON `memory_events` (`starred`, `starredAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_memory_events_important_startAt` ON `memory_events` (`important`, `startAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_asr_attempts_segmentId` ON `asr_attempts` (`segmentId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_asr_attempts_at` ON `asr_attempts` (`at`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_voiceprint_samples_personId_createdAt` ON `voiceprint_samples` (`personId`, `createdAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_voiceprint_samples_sourceLineId` ON `voiceprint_samples` (`sourceLineId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_voiceprint_samples_source_createdAt` ON `voiceprint_samples` (`source`, `createdAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_folder_recordings_importRecordId` ON `folder_recordings` (`importRecordId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_folder_recordings_pendingId` ON `folder_recordings` (`pendingId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_folder_recordings_backfill_notified` ON `folder_recordings` (`backfill`, `notified`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_skill_cards_at` ON `skill_cards` (`at`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_skill_runs_at` ON `skill_runs` (`at`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_ask_conversations_createdAt` ON `ask_conversations` (`createdAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_ask_messages_at` ON `ask_messages` (`at`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_reviews_generatedAt` ON `reviews` (`generatedAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_topic_marks_at` ON `topic_marks` (`at`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_nights_start` ON `nights` (`start`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_night_events_start` ON `night_events` (`start`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_night_clips_start` ON `night_clips` (`start`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_night_envelope_start` ON `night_envelope` (`start`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_night_feedback_at` ON `night_feedback` (`at`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_night_dreams_at` ON `night_dreams` (`at`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_playback_rows_untilAt` ON `playback_rows` (`untilAt`)")
            }
        }

        val MIGRATION_47_48 = object : Migration(47, 48) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                val hasImportedAt = db.prepare("PRAGMA table_info(import_records)").use { columns ->
                    generateSequence { if (columns.step()) columns.getText(1) else null }.any { it == "importedAt" }
                }
                if (!hasImportedAt) db.execSQL("ALTER TABLE import_records ADD COLUMN importedAt INTEGER")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_import_records_importedAt` ON `import_records` (`importedAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_device_transfers_phoneStart` ON `device_transfers` (`phoneStart`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_voiceprint_people_createdAt` ON `voiceprint_people` (`createdAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_watchdog_gapStart` ON `watchdog` (`gapStart`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_watchdog_type_at` ON `watchdog` (`type`, `at`)")
                HistoryBounds.install(db::execSQL)
            }
        }

        val MIGRATION_48_49 = object : Migration(48, 49) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                val hasAttribution = db.prepare("PRAGMA table_info(memory_items)").use { columns ->
                    generateSequence { if (columns.step()) columns.getText(1) else null }.any { it == "attributionUncertain" }
                }
                if (!hasAttribution) db.execSQL("ALTER TABLE memory_items ADD COLUMN attributionUncertain INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_49_50 = object : Migration(49, 50) {
            override fun migrate(connection: androidx.sqlite.SQLiteConnection) {
                for (table in listOf("memory_events", "digest_pending")) {
                    val hasStrategy = connection.prepare("PRAGMA table_info($table)").use { columns ->
                        generateSequence { if (columns.step()) columns.getText(1) else null }.any { it == "strategy" }
                    }
                    if (!hasStrategy) connection.execSQL("ALTER TABLE $table ADD COLUMN strategy TEXT")
                }
            }
        }

        val MIGRATION_50_51 = object : Migration(50, 51) {
            override fun migrate(connection: androidx.sqlite.SQLiteConnection) {
                connection.execSQL("CREATE TABLE IF NOT EXISTS `voiceprint_others` (`segmentId` INTEGER NOT NULL, `groupKey` TEXT NOT NULL, `sourceLineId` INTEGER NOT NULL, `source` TEXT NOT NULL, `recordedAt` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `vector` BLOB NOT NULL, PRIMARY KEY(`segmentId`, `groupKey`), FOREIGN KEY(`segmentId`) REFERENCES `segments`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )")
                connection.execSQL("CREATE INDEX IF NOT EXISTS `index_voiceprint_others_source_recordedAt_segmentId_groupKey` ON `voiceprint_others` (`source`, `recordedAt`, `segmentId`, `groupKey`)")
            }
        }

        val MIGRATION_51_52 = object : Migration(51, 52) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                fun addColumn(table: String, name: String, definition: String): Boolean {
                    db.prepare("PRAGMA table_info($table)").use { columns ->
                        while (columns.step()) if (columns.getText(1) == name) return false
                    }
                    db.execSQL("ALTER TABLE $table ADD COLUMN $name $definition")
                    return true
                }
                addColumn("import_records", "startEstimated", "INTEGER NOT NULL DEFAULT 0")
                val legacy = addColumn("import_records", "deviceRecording", "INTEGER NOT NULL DEFAULT 0")
                if (legacy) RecordingOrigin.backfill(db)
                addColumn("import_fingerprints", "importRecordId", "INTEGER")
                // 重放迁移不能覆盖用户后来选择的专题来源。
                if (addColumn("topics", "sources", "TEXT NOT NULL DEFAULT ',0,'")) {
                    db.execSQL("UPDATE topics SET sources=''")
                    db.execSQL(app.resound.topic.TopicSources.KEEP_EXISTING)
                }
                if (legacy) {
                    db.execSQL(RecordingOrigin.PAUSE_LEGACY)
                    db.execSQL(RecordingOrigin.RESUME_UNREAD)
                }
                // 来源已随导入记录持久化，不再按录音时间反查设备传输表。
                db.execSQL("DROP INDEX IF EXISTS index_device_transfers_phoneStart")
            }
        }

        /** 手机使用记录只按时间查：两个带包名的大索引换成一个时间索引，去重改在写入前做。 */
        val MIGRATION_52_53 = object : Migration(52, 53) {
            override fun migrate(db: androidx.sqlite.SQLiteConnection) {
                db.execSQL("DROP INDEX IF EXISTS `index_screen_events_pkg`")
                db.execSQL("DROP INDEX IF EXISTS `index_screen_events_at_pkg_type_cls`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_screen_events_at` ON `screen_events` (`at`)")
            }
        }

        val MIGRATIONS get() = arrayOf(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9,
            MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17, MIGRATION_17_18,
            MIGRATION_18_19, MIGRATION_19_20, MIGRATION_20_21, MIGRATION_21_22, MIGRATION_22_23, MIGRATION_23_24, MIGRATION_24_25, MIGRATION_25_26, MIGRATION_26_27,
            MIGRATION_27_28, MIGRATION_28_29, MIGRATION_29_30, MIGRATION_30_31, MIGRATION_31_32, MIGRATION_32_33, MIGRATION_33_34, MIGRATION_34_35, MIGRATION_35_36,
            MIGRATION_36_37, MIGRATION_37_38, MIGRATION_38_39, MIGRATION_39_40, MIGRATION_40_41, MIGRATION_41_42, MIGRATION_42_43, MIGRATION_43_44,
            MIGRATION_44_45, MIGRATION_45_46, MIGRATION_46_47, MIGRATION_47_48, MIGRATION_48_49, MIGRATION_49_50, MIGRATION_50_51, MIGRATION_51_52, MIGRATION_52_53)
    }
}

@Suppress("KotlinNoActualForExpect")
expect object CaptureDatabaseConstructor : RoomDatabaseConstructor<CaptureDatabase> {
    override fun initialize(): CaptureDatabase
}
