package app.resound.backup

import android.app.Application
import android.content.Context
import app.resound.data.CaptureDatabase
import app.resound.data.open
import app.resound.data.testSql
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.time.LocalDate
import java.util.UUID

/**
 * 恢复大备份（多个加密分卷）时，"正在校验备份完整性"不能是一整段黑盒：
 * DayVolumes.restore 必须逐步上报进度（读取状态、逐分卷、重建数据库、完整性检查），
 * 界面才能显示"第 N/M 个分卷"和百分比，用户不会误以为卡死。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RestoreGranularProgressTest {
    private lateinit var context: Context
    private lateinit var db: CaptureDatabase
    private lateinit var root: File
    private lateinit var store: DirectoryVolumeStore
    private val day0 = LocalDate.parse("2026-01-01").atStartOfDay(DayVolumeRows.zone).toInstant().toEpochMilli()
    private fun work() = File(root, UUID.randomUUID().toString()).apply { mkdirs() }

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        root = File(context.cacheDir, "granular-progress").apply { deleteRecursively(); mkdirs() }
        remote = File(root, "remote").apply { mkdirs() }; store = DirectoryVolumeStore(remote)
        context.deleteDatabase("capture.db"); db = CaptureDatabase.open(context); db.testSql
        (BackupSettings.prefs + BackupSettings.stores.keys + "backup-encryption-secrets").forEach { context.getSharedPreferences(it, 0).edit().clear().commit() }
        File(context.noBackupFilesDir, "backup-restore").deleteRecursively()
    }
    private lateinit var remote: File
    @After fun cleanup() { db.close(); root.deleteRecursively() }

    private fun add(id: Long, dayOffset: Long) = db.testSql.execSQL(
        "INSERT INTO ask_conversations(id,createdAt,title) VALUES(?,?,?)",
        arrayOf(id, day0 + dayOffset * 86400000L, "标题$id"))

    private fun restoreWith(progress: MutableList<String>): File {
        val verified = File(root, "verified-${UUID.randomUUID()}")
        DayVolumes.restore(context, store, work(), verified, null, null, onProgress = { progress += it })
        return verified
    }

    /** 多个日分卷备份时，进度要逐卷上报，且带上"第 N/M"和百分比信息。 */
    @Test fun restoreReportsPerVolumeProgress() {
        repeat(3) { add(it.toLong() + 1, it.toLong()) }
        DayVolumes.sync(context, db, store, work(), null, day0 + 10 * 86400000L)

        val progress = mutableListOf<String>()
        restoreWith(progress)

        assertTrue("应上报读取状态阶段: $progress", progress.any { it.contains("状态") })
        assertTrue("应上报重建数据库阶段: $progress", progress.any { it.contains("数据库") })
        assertTrue("应上报完整性检查阶段: $progress", progress.any { it.contains("完整性") })
        assertTrue("应逐卷上报进度（含 N/M）: $progress",
            progress.any { Regex("""\d+\s*/\s*\d+""").containsMatchIn(it) })
    }

    /** onProgress 是可选参数，不传时现有调用方不受影响。 */
    @Test fun restoreWithoutProgressCallbackStillWorks() {
        add(1, 0)
        DayVolumes.sync(context, db, store, work(), null, day0 + 10 * 86400000L)
        val verified = File(root, "verified-plain")
        DayVolumes.restore(context, store, work(), verified, null, null)
        assertTrue(verified.isDirectory)
    }
}
