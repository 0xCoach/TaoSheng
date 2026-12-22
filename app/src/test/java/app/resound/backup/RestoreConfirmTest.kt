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

/** 解析成功后先暂存等你确认，确认才重启；取消则丢弃暂存数据。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class RestoreConfirmTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val staged get() = File(context.noBackupFilesDir, "backup-restore-staged")
    private val pending get() = File(context.noBackupFilesDir, "backup-restore")

    private val awaiting get() = File(context.noBackupFilesDir, "backup-restore-awaiting-confirm")

    @Before fun reset() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().build())
        staged.deleteRecursively(); pending.deleteRecursively(); awaiting.delete()
        context.getSharedPreferences("backup", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun verified(): File = File(context.noBackupFilesDir, "restore-verified-${System.nanoTime()}").apply {
        mkdirs(); File(this, "db").writeText("restored")
    }

    /** 能被 applyPending 真正写入的暂存内容：文件名要在备份白名单里 */
    private fun verifiedArchive(): File = File(context.noBackupFilesDir, "restore-archive-${System.nanoTime()}").apply {
        mkdirs()
        File(this, BackupArchive.DATABASE).apply { parentFile!!.mkdirs(); writeText("restored") }
    }

    private val successFlag get() = context.getSharedPreferences("backup", Context.MODE_PRIVATE)
        .getBoolean("restoreJustCompleted", false)

    @Test fun stagedRestoreIsNotAppliedUntilConfirmed() {
        val source = verified()
        BackupRestore.stage(context, source)
        assertTrue(BackupRestore.hasStaged(context))
        assertFalse(pending.exists())
        assertEquals("restored", File(staged, "db").readText())
        source.deleteRecursively()
    }

    @Test fun awaitingConfirmBlocksApplyUntilUserConfirms() {
        BackupRestore.stage(context, verified())
        BackupRestore.markAwaitingConfirm(context)
        BackupRestore.applyPending(context)
        assertTrue(BackupRestore.hasStaged(context))
        assertFalse(pending.exists())
        BackupRestore.confirmStaged(context)
        BackupRestore.applyPending(context)
        assertFalse(BackupRestore.hasStaged(context))
        assertFalse(pending.exists())
    }

    @Test fun cancelDiscardsStagedRestore() {
        BackupRestore.stage(context, verified())
        BackupRestore.cancelStaged(context)
        assertFalse(BackupRestore.hasStaged(context))
        assertFalse(pending.exists())
    }

    @Test fun confirmMovesStagedToPendingAndRestarts() {
        BackupRestore.stage(context, verified())
        BackupRestore.markAwaitingConfirm(context)
        var closed = 0
        var restarted = 0
        BackupRestore.confirmStaged(context, { closed++ }, { restarted++ })
        assertFalse(BackupRestore.hasStaged(context))
        assertTrue(pending.exists())
        assertEquals("restored", File(pending, "db").readText())
        assertEquals(1, closed)
        assertEquals(1, restarted)
        assertFalse("确认后待确认标记应清掉", awaiting.exists())
    }

    @Test fun confirmWithoutStagedDataFailsWithoutClosingOrRestarting() {
        var closed = 0
        var restarted = 0
        assertThrows(BackupFailure::class.java) { BackupRestore.confirmStaged(context, { closed++ }, { restarted++ }) }
        assertEquals(0, closed)
        assertEquals(0, restarted)
    }

    @Test fun confirmWithExistingPendingIsRejected() {
        pending.mkdirs()
        BackupRestore.stage(context, verified())
        BackupRestore.markAwaitingConfirm(context)
        var restarted = 0
        assertThrows(IllegalStateException::class.java) { BackupRestore.confirmStaged(context, restart = { restarted++ }) }
        assertTrue(BackupRestore.hasStaged(context))
        assertEquals(0, restarted)
    }

    @Test fun cancelIsSafeWhenNothingStaged() {
        BackupRestore.cancelStaged(context)
        assertFalse(BackupRestore.hasStaged(context))
        assertFalse(pending.exists())
    }

    @Test fun restagingReplacesStalePendingData() {
        val old = verified().apply { File(this, "db").writeText("old") }
        BackupRestore.stage(context, old)
        val fresh = verified().apply { File(this, "db").writeText("fresh") }
        BackupRestore.stage(context, fresh)
        assertEquals("fresh", File(staged, "db").readText())
    }

    @Test fun stagedWithoutAwaitMarkerIsAppliedAndMarksSuccessOnNextStart() {
        BackupRestore.stage(context, verifiedArchive())
        BackupRestore.applyPending(context)
        assertFalse(BackupRestore.hasStaged(context))
        assertTrue(successFlag)
    }

    @Test fun awaitingConfirmDoesNotWriteSuccessFlag() {
        BackupRestore.stage(context, verifiedArchive())
        BackupRestore.markAwaitingConfirm(context)
        BackupRestore.applyPending(context)
        assertFalse(successFlag)
        assertTrue(BackupRestore.hasStaged(context))
    }

    @Test fun failedApplyDoesNotWriteSuccessFlagAndKeepsError() {
        BackupRestore.stage(context, verified().apply { File(this, "bad.txt").writeText("not allowed") })
        BackupRestore.applyPending(context)
        assertFalse(successFlag)
        assertEquals("恢复未完成，已保留原来的数据；请检查存储空间后重新恢复",
            context.getSharedPreferences("backup", Context.MODE_PRIVATE).getString("error", null))
    }

    private fun repository(closed: () -> Unit, restarted: () -> Unit): AndroidBackupRepository {
        val db = CaptureDatabase.open(context)
        return AndroidBackupRepository(context, db, confirmClose = closed, confirmRestart = restarted)
    }

    @Test fun repositoryConfirmWithoutStagedReturnsFailureWithoutCallbacks() = runBlocking {
        var closed = 0
        var restarted = 0
        val repo = repository({ closed++ }, { restarted++ })
        assertTrue(repo.confirmRestore().isFailure)
        assertEquals(0, closed)
        assertEquals(0, restarted)
        assertFalse(repo.hasStagedRestore())
    }

    @Test fun repositoryConfirmWiresCloseAndRestart() = runBlocking {
        var closed = 0
        var restarted = 0
        val repo = repository({ closed++ }, { restarted++ })
        BackupRestore.stage(context, verified())
        assertTrue(repo.hasStagedRestore())
        assertTrue(repo.confirmRestore().isSuccess)
        assertEquals(1, closed)
        assertEquals(1, restarted)
        assertFalse(repo.hasStagedRestore())
        assertTrue(pending.exists())
    }

    @Test fun repositoryCancelClearsStaged() = runBlocking {
        var restarted = 0
        val repo = repository({}, { restarted++ })
        BackupRestore.stage(context, verified())
        BackupRestore.markAwaitingConfirm(context)
        repo.cancelRestore()
        assertFalse(repo.hasStagedRestore())
        assertFalse(awaiting.exists())
        assertEquals(0, restarted)
    }
}
