package app.resound.backup

import android.app.Application
import android.content.Context
import androidx.work.Configuration
import androidx.work.testing.WorkManagerTestInitHelper
import app.resound.data.CaptureDatabase
import app.resound.data.open
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.LocalDate

/** 恢复过程要说清楚正在做什么；结束后清掉，恢复提交成功才在首页提示一次 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class RestoreProgressTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before fun setup() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().build())
        context.getSharedPreferences("backup", 0).edit().clear().commit()
        listOf("backup-restore", "backup-restore-done", "backup-restore-failed", "restore-journal")
            .forEach { File(context.noBackupFilesDir, it).deleteRecursively() }
    }

    private var duringDownload: () -> Unit = {}
    private fun failingClient() = object : RemoteStore {
        override fun ensureDirectory() {}
        override fun backups(): List<RemoteBackup> = emptyList()
        override fun upload(file: File, name: String) {}
        override fun download(name: String, destination: File) { duringDownload(); throw BackupFailure("synthetic download failure") }
        override fun delete(name: String) {}
        override fun retain(count: Int) = 0
        override fun uploadDiary(date: LocalDate, markdown: String) {}
        override fun testWrite() {}
        override fun volumes(): VolumeStore = throw UnsupportedOperationException()
        override fun metadata(name: String, bytes: Long) = RemoteBackup(name, 0, 0, false)
    }

    @Test fun restoreReportsDownloadStageEvenWhenDownloadFails() = runBlocking {
        val db = CaptureDatabase.open(context)
        val repo = AndroidBackupRepository(context, db, clientFactory = { failingClient() })
        var seen: String? = null
        duringDownload = { seen = repo.restoreProgress.value }
        assertTrue(repo.restore("resound-2026-12-19-0000.zip").isFailure)
        assertEquals("正在下载备份…", seen)
        assertNull("失败后不留旧进度", repo.restoreProgress.value)
        db.close()
    }

    @Test fun progressIsIdleBeforeRestore() = runBlocking {
        val db = CaptureDatabase.open(context)
        val repo = AndroidBackupRepository(context, db)
        assertNull(repo.restoreProgress.value)
        db.close()
    }

    private val announced get() = context.getSharedPreferences("backup", 0).getBoolean(BackupRestore.JUST_RESTORED, false)
    private fun staged(extra: String? = null) = File(context.noBackupFilesDir, "restore-staged-test").apply {
        deleteRecursively(); mkdirs()
        File(this, BackupArchive.DATABASE).apply { parentFile!!.mkdirs(); writeText("restored") }
        extra?.let { File(this, it).writeText("not allowed") }
    }

    @Test fun successIsAnnouncedOnlyAfterRestoreIsCommitted() {
        BackupRestore.stage(context, staged())
        assertFalse(announced)
        BackupRestore.applyPending(context)
        assertTrue(announced)
        assertFalse("提示是这台手机的事，不跟着备份走", BackupSettings.setting("backup", BackupRestore.JUST_RESTORED))
    }
    /** 提交后、写提示前进程被杀：下次启动补上 */
    @Test fun interruptedAfterCommitStillAnnounces() {
        staged().renameTo(File(context.noBackupFilesDir, "backup-restore-done"))
        BackupRestore.applyPending(context)
        assertTrue(announced)
    }
    @Test fun failedRestoreIsNotAnnounced() {
        BackupRestore.stage(context, staged("bad.txt"))
        BackupRestore.applyPending(context)
        assertFalse(announced)
    }
}
