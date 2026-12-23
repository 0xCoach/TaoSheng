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

/** 恢复大备份时逐卷上报百分比，用户不会误以为卡死 */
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

    /** 逐卷上报百分比，从 0 往上走；重启前最后说准备好了 */
    @Test fun restoreReportsPercentThenEachStep() {
        repeat(4) { add(it.toLong() + 1, it.toLong()) }
        DayVolumes.sync(context, db, store, work(), null, day0 + 10 * 86400000L)
        val progress = mutableListOf<String>()
        restoreWith(progress)
        assertEquals(listOf("正在读取备份 0%…", "正在读取备份 25%…", "正在读取备份 50%…", "正在读取备份 75%…",
            "正在整理记录…", BackupRestore.CHECKING), progress)

        progress.clear()
        var atRestart: String? = null
        BackupRestore.restoreVolumes(context, store, db, null, null, {}, { atRestart = progress.last() }, onProgress = { progress += it })
        assertEquals("正在读取备份…", progress.first())
        assertEquals("准备好了，正在重启…", atRestart)
    }
}
