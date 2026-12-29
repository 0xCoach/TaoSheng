package app.resound.importer

import androidx.room.*
import app.resound.data.RecordingOrigin

@Entity(tableName = "import_fingerprints")
data class ImportFingerprint(@PrimaryKey val fingerprint: String, val seenAt: Long, val importRecordId: Long? = null)

@Entity(tableName = "folder_observations", primaryKeys = ["folderId", "documentId"])
data class FolderObservation(val folderId: String, val documentId: String, val size: Long,
    val modified: Long, val ignored: Boolean, val fingerprint: String? = null)

private const val PENDING_FILES = """ FROM folder_observations WHERE folderId=:id AND documentId>:after
    AND ignored=0 AND size>0 AND fingerprint IS NULL"""

@Dao
interface FolderImportDao {
    @Query("SELECT EXISTS(SELECT 1 FROM import_fingerprints WHERE fingerprint = :key)")
    suspend fun contains(key: String): Boolean
    // 文件夹选“只收新的”时也会记下旧文件的指纹。手动分享不应将这些文件算作已导入。
    @Query("""SELECT EXISTS(SELECT 1 FROM import_fingerprints f WHERE f.fingerprint=:key
        AND (f.importRecordId IS NOT NULL OR NOT EXISTS (SELECT 1 FROM folder_observations o
            WHERE o.ignored=1 AND o.fingerprint=f.fingerprint)))""")
    suspend fun previouslyImported(key: String): Boolean
    @Query("""SELECT COALESCE(
        (SELECT r.id FROM import_fingerprints f JOIN import_records r ON r.id=f.importRecordId WHERE f.fingerprint=:key AND ${RecordingOrigin.FILE_RECORD}),
        (SELECT r.id FROM folder_recordings f JOIN import_records r ON r.id=f.importRecordId WHERE f.fingerprint=:key AND ${RecordingOrigin.FILE_RECORD} LIMIT 1))""")
    suspend fun existingRecord(key: String): Long?
    @Query("UPDATE import_fingerprints SET importRecordId=:id WHERE fingerprint=:key")
    suspend fun link(key: String, id: Long)
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun remember(row: ImportFingerprint)
    @Query("SELECT * FROM folder_observations WHERE folderId = :id")
    suspend fun observations(id: String): List<FolderObservation>
    @Query("SELECT * FROM folder_observations WHERE folderId=:id AND documentId IN (:uris)")
    suspend fun observed(id: String, uris: List<String>): List<FolderObservation>
    @Query("SELECT COUNT(*) FROM folder_observations WHERE folderId=:id AND documentId>''")
    suspend fun observedFileCount(id: String): Long
    @Query("SELECT COUNT(*)" + PENDING_FILES)
    suspend fun pendingFileCount(id: String, after: String): Int
    @Query("SELECT *" + PENDING_FILES + " ORDER BY documentId LIMIT 128")
    suspend fun pendingFiles(id: String, after: String): List<FolderObservation>
    @Query("SELECT documentId FROM folder_observations WHERE folderId=:id AND documentId>:after ORDER BY documentId LIMIT 128")
    suspend fun observedKeys(id: String, after: String): List<String>
    @Query("DELETE FROM folder_observations WHERE folderId=:id AND documentId IN (:uris)")
    suspend fun forget(id: String, uris: List<String>)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun observe(rows: List<FolderObservation>)
    @Query("DELETE FROM folder_observations WHERE folderId = :id") suspend fun clearObservations(id: String)
}
