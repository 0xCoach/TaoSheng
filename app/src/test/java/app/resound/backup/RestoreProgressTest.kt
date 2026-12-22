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

/** 恢复过程要逐阶段上报进度，界面才能显示“正在下载/校验/暂存”而不是静态“正在恢复…” */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class RestoreProgressTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before fun setup() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().build())
    }

    private fun failingClient() = object : RemoteStore {
        override fun ensureDirectory() {}
        override fun backups(): List<RemoteBackup> = emptyList()
        override fun upload(file: File, name: String) {}
        override fun download(name: String, destination: File) { throw BackupFailure("synthetic download failure") }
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
        assertTrue(repo.restore("resound-2026-12-19-0000.zip").isFailure)
        assertTrue("下载阶段应上报", repo.restoreProgress.value.stage.contains("下载"))
    }

    @Test fun progressIsIdleBeforeRestore() = runBlocking {
        val db = CaptureDatabase.open(context)
        val repo = AndroidBackupRepository(context, db)
        assertTrue(repo.restoreProgress.value.stage.isEmpty())
    }
}
