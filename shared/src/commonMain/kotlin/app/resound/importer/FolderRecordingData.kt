package app.resound.importer

import androidx.room.*
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import kotlinx.coroutines.flow.Flow

@Entity(tableName="folder_recordings", indices=[Index("importRecordId"), Index("pendingId"), Index(value = ["backfill", "notified"]), Index("startAt"), Index("number"), Index(value=["folderId","documentUri"], unique=true)])
data class FolderRecordingRow(
    @PrimaryKey(autoGenerate=true) val id: Long = 0,
    val folderId: String, val documentUri: String, val fingerprint: String? = null,
    val fileName: String, val size: Long, val modified: Long, val startAt: Long, val durationMillis: Long,
    val number: String? = null, val partyName: String? = null, val direction: String? = null,
    val state: String = "Listed", val importRecordId: Long? = null, val createdAt: Long,
    // 恢复、删除文件夹后仍保留类型；以下字段是可恢复队列的凭据，不是展示身份。
    val kind: String, val pendingId: String? = null, val backfill: Boolean = false, val notified: Boolean = false,
)
data class FolderRoundCounts(val total: Int, val remaining: Int)

private const val IN_RANGE = "SELECT * FROM folder_recordings WHERE startAt >= :start AND startAt < :end ORDER BY startAt DESC, id DESC"
private const val FIRST_IMPORT = "SELECT * FROM folder_recordings WHERE importRecordId = :id ORDER BY startAt DESC, id DESC LIMIT 1"

data class FolderCount(val folderId: String, val total: Int)
data class FolderPending(val id: Long, val pendingId: String)
data class FolderPresence(val id: Long, val documentUri: String, val state: String)

@Dao
interface FolderRecordingDao {
    @Query("SELECT folderId, COUNT(*) AS total FROM folder_recordings WHERE state != 'Imported' GROUP BY folderId")
    suspend fun listedCounts(): List<FolderCount>

    @Query("""SELECT id, documentUri, state FROM folder_recordings WHERE folderId=:folder AND id>:after
        AND state IN ('Listed','Queued','Missing') AND pendingId IS NULL ORDER BY id LIMIT 128""")
    suspend fun presence(folder: String, after: Long): List<FolderPresence>
    @Query("UPDATE folder_recordings SET state=:next WHERE id=:id AND state=:previous AND pendingId IS NULL")
    suspend fun markPresence(id: Long, previous: String, next: String)
    @Query("""SELECT id,pendingId FROM folder_recordings WHERE pendingId IS NOT NULL AND importRecordId IS NULL
        AND id>:after ORDER BY id LIMIT 128""")
    suspend fun unattached(after: Long): List<FolderPending>
    @Query("UPDATE folder_recordings SET pendingId=NULL,state='Queued' WHERE id=:id AND pendingId=:pending AND importRecordId IS NULL")
    suspend fun retryLost(id: Long, pending: String)
    @Query("SELECT pendingId FROM folder_recordings WHERE folderId=:folder AND state!='Imported' AND pendingId IS NOT NULL")
    suspend fun pendingIn(folder: String): List<String>
    @Query("""UPDATE folder_recordings SET pendingId=NULL,state='Listed',backfill=0,notified=1
        WHERE pendingId IN (:ids) AND importRecordId IS NULL""")
    suspend fun stopPending(ids: List<String>)

    @Query("""UPDATE folder_recordings SET backfill=0, notified=1
        WHERE backfill=1 AND notified=0 AND EXISTS (
          SELECT 1 FROM import_records r WHERE r.id=folder_recordings.importRecordId AND r.status!='Done'
          AND (r.error=:reason OR EXISTS (SELECT 1 FROM segments s WHERE s.importRecordId=r.id AND s.error=:reason)))""")
    suspend fun leaveStopped(reason: String)
    @Query("""SELECT f.folderId, COUNT(*) AS total FROM folder_recordings f
        LEFT JOIN import_records r ON r.id=f.importRecordId
        WHERE f.backfill=1 AND f.notified=0 GROUP BY f.folderId
        HAVING COUNT(*)=COUNT(CASE WHEN r.status='Done' THEN 1 END)""")
    suspend fun completedFolders(): List<FolderCount>
    @Query("""SELECT EXISTS(SELECT 1 FROM folder_recordings f LEFT JOIN import_records r ON r.id=f.importRecordId
        WHERE f.backfill=1 AND f.notified=0 AND f.importRecordId IS NOT NULL AND (r.status IS NULL OR r.status!='Done'))""")
    suspend fun hasUnfinished(): Boolean
    @Query("SELECT EXISTS(SELECT 1 FROM folder_recordings WHERE state='Queued' AND backfill=0 AND pendingId IS NULL)")
    suspend fun hasManual(): Boolean
    @Query("""SELECT * FROM folder_recordings WHERE state='Queued' AND pendingId IS NULL
        AND folderId IN (:folders) AND (:paused=0 OR backfill=0)
        ORDER BY backfill, startAt DESC, id DESC LIMIT 1""")
    suspend fun nextQueued(folders: List<String>, paused: Boolean): FolderRecordingRow?
    @Query("""SELECT * FROM folder_recordings WHERE id!=:id AND fingerprint=:key AND
        (importRecordId IS NOT NULL OR pendingId IS NOT NULL) ORDER BY startAt DESC,id DESC LIMIT 1""")
    suspend fun duplicate(id: Long, key: String): FolderRecordingRow?

    @Query("""SELECT f.* FROM folder_recordings f WHERE f.importRecordId IN (:ids)
        AND f.id=(SELECT r.id FROM folder_recordings r WHERE r.importRecordId=f.importRecordId
                  ORDER BY r.startAt DESC,r.id DESC LIMIT 1)""")
    fun linked(ids: List<Long>): Flow<List<FolderRecordingRow>>
    @Query("""SELECT * FROM folder_recordings WHERE (instr(lower(partyName), lower(:name))>0
        OR (:digits!='' AND substr(number,-length(:digits))=:digits)) ORDER BY startAt DESC,id DESC LIMIT 200""")
    suspend fun search(name: String, digits: String): List<FolderRecordingRow>
    @Query("SELECT * FROM folder_recordings WHERE id IN (:ids) ORDER BY startAt DESC,id DESC")
    suspend fun matching(ids: List<Long>): List<FolderRecordingRow>
    @Query("SELECT * FROM folder_recordings WHERE id>:after AND state!='Imported' ORDER BY id LIMIT 128")
    suspend fun unimported(after: Long): List<FolderRecordingRow>

    @Query("SELECT * FROM folder_recordings ORDER BY startAt DESC, id DESC") fun observe(): Flow<List<FolderRecordingRow>>
    @Query("SELECT * FROM folder_recordings ORDER BY startAt DESC, id DESC") suspend fun all(): List<FolderRecordingRow>
    @Query("SELECT * FROM folder_recordings WHERE id = :id") suspend fun get(id: Long): FolderRecordingRow?
    @Query("""SELECT COUNT(*) AS total, COUNT(CASE WHEN r.status IS NULL OR r.status != 'Done' THEN 1 END) AS remaining
        FROM folder_recordings f LEFT JOIN import_records r ON r.id = f.importRecordId
        WHERE f.backfill = 1 AND f.notified = 0""")
    fun roundCounts(): Flow<FolderRoundCounts>
    @Query(IN_RANGE) fun observeBetween(start: Long, end: Long): Flow<List<FolderRecordingRow>>
    @Query(IN_RANGE) suspend fun between(start: Long, end: Long): List<FolderRecordingRow>
    @Query(FIRST_IMPORT) fun observeImport(id: Long): Flow<FolderRecordingRow?>
    @Query(FIRST_IMPORT) suspend fun byImport(id: Long): FolderRecordingRow?
    @Query("SELECT * FROM folder_recordings WHERE folderId = :folder AND documentUri = :uri LIMIT 1") suspend fun find(folder: String, uri: String): FolderRecordingRow?
    @Insert(onConflict=OnConflictStrategy.IGNORE) suspend fun insert(row: FolderRecordingRow): Long
    @Update suspend fun update(row: FolderRecordingRow)
    @Query("DELETE FROM folder_recordings WHERE folderId = :id AND state != 'Imported'") suspend fun removeFolder(id: String)
    // 预览可能读不到时长。关联正式记录时同步复制后核实的时间，补转和中断恢复也走这里。
    @Query("""UPDATE folder_recordings SET importRecordId = :record, state = 'Imported',
        startAt = (SELECT startAt FROM import_records WHERE id = :record),
        durationMillis = (SELECT endAt - startAt FROM import_records WHERE id = :record)
        WHERE pendingId = :pending""")
    suspend fun attached(pending: String, record: Long)
    @Query("UPDATE folder_recordings SET notified = 1 WHERE folderId = :folder AND backfill = 1") suspend fun notified(folder: String)
    @Query("SELECT l.id FROM transcript_lines l JOIN segments s ON s.id = l.segmentId JOIN folder_recordings f ON f.importRecordId = s.importRecordId WHERE l.id IN (:ids) AND f.backfill = 1 AND f.startAt < :today")
    suspend fun quietLines(today: Long, ids:List<Long>): List<Long>
    @Query("""SELECT DISTINCT l.eventId FROM transcript_lines l CROSS JOIN segments s ON s.id=l.segmentId
        CROSS JOIN folder_recordings f ON f.importRecordId=s.importRecordId
        WHERE l.eventId IN (:ids) AND f.backfill=1 AND f.startAt<:today""")
    suspend fun quietEvents(today:Long,ids:List<Long>):List<Long>
    @Query("SELECT r.cardId FROM import_records r CROSS JOIN folder_recordings f ON f.importRecordId = r.id WHERE f.backfill = 1 AND f.startAt < :today AND r.cardId IN (:ids)")
    suspend fun quietCards(today: Long,ids:List<Long>): List<Long>
}

object FolderRecordingSchema {
    fun create(db: SQLiteConnection) {
        db.execSQL("CREATE TABLE IF NOT EXISTS `folder_recordings` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `folderId` TEXT NOT NULL, `documentUri` TEXT NOT NULL, `fingerprint` TEXT, `fileName` TEXT NOT NULL, `size` INTEGER NOT NULL, `modified` INTEGER NOT NULL, `startAt` INTEGER NOT NULL, `durationMillis` INTEGER NOT NULL, `number` TEXT, `partyName` TEXT, `direction` TEXT, `state` TEXT NOT NULL, `importRecordId` INTEGER, `createdAt` INTEGER NOT NULL, `kind` TEXT NOT NULL, `pendingId` TEXT, `backfill` INTEGER NOT NULL, `notified` INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_folder_recordings_startAt` ON `folder_recordings` (`startAt`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_folder_recordings_number` ON `folder_recordings` (`number`)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_folder_recordings_folderId_documentUri` ON `folder_recordings` (`folderId`, `documentUri`)")
        install(db)
    }
    fun install(db: SQLiteConnection) {
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS folder_import_deleted AFTER DELETE ON import_records BEGIN
            UPDATE folder_recordings SET importRecordId = NULL, state = 'Listed', pendingId = NULL,
                backfill = 0, notified = 1 WHERE importRecordId = OLD.id; END""")
    }
}
