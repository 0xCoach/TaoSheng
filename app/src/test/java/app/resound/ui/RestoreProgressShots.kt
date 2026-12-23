package app.resound.ui

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.resound.backup.*
import app.resound.ui.settings.BackupPage
import app.resound.ui.theme.*
import app.resound.ui.today.RestoreSuccessNotice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowDialog
import java.io.File

/** 恢复备份时的进度与恢复成功提示。SCREEN_SHOTS=目录 时另存图片 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [35], qualifiers = "w393dp-h700dp-xhdpi")
class RestoreProgressShots {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val result = CompletableDeferred<Result<Unit>>()
    private val repo = object : BackupRepository {
        override val state = MutableStateFlow(BackupState(false, null, false, false, null, null, null, null))
        override val local = MutableStateFlow(LocalBackupState("Download/TaoSheng", true, 7, false, null, null, 3, null))
        override val restoreProgress = MutableStateFlow<String?>(null)
        override suspend fun restoreAllFromLocal(passphrase: String?) = result.await()
        override suspend fun localSummary() = Result.success<BackupSummary?>(BackupSummary(3, 900, 100L, 50L, true, false))
        override fun saveCredentials(account: String, appPassword: String) {}
        override fun clearCredentials() {}
        override fun setEnabled(enabled: Boolean) {}
        override fun backupNow() {}
        override suspend fun test() = Result.success("")
    }

    @Test fun progressShowsWhileRestoringAndErrorReplacesIt() {
        compose.setContent { ResoundTheme(ThemeMode.Light) { Box(Modifier.fillMaxSize().background(Rs.colors.background)) { BackupPage(repo, 0.dp) } } }
        compose.onNodeWithText("从本机文件夹恢复全部").performScrollTo().performClick()
        compose.onNodeWithText("用这份恢复").performClick(); compose.onNodeWithText("确定恢复？再点一次").performClick()
        repo.restoreProgress.value = "正在读取备份 37%…"
        compose.onNodeWithText("正在读取备份 37%…").assertExists()
        shoot("1-恢复中")
        result.complete(Result.failure(BackupFailure("分卷缺失或损坏")))
        compose.onNodeWithText("分卷缺失或损坏").assertExists()
        compose.onNodeWithText("正在读取备份 37%…").assertDoesNotExist()
    }

    @Test fun successCardShowsOnceUntilDismissed() {
        val prefs = compose.activity.getSharedPreferences("backup", Context.MODE_PRIVATE)
        prefs.edit().putBoolean(BackupRestore.JUST_RESTORED, true).commit()
        compose.setContent { ResoundTheme(ThemeMode.Light) { Column(Modifier.fillMaxSize().background(Rs.colors.background).padding(20.dp)) { RestoreSuccessNotice(24.dp) } } }
        shoot("2-恢复成功")
        compose.onNodeWithText("知道了").performClick()
        compose.onNodeWithText("恢复成功").assertDoesNotExist()
        assertFalse(prefs.getBoolean(BackupRestore.JUST_RESTORED, true))
    }

    private fun shoot(name: String) {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        compose.waitForIdle()
        val bitmap = compose.runOnUiThread {
            val view = (ShadowDialog.getLatestDialog()?.window ?: compose.activity.window).decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(android.graphics.Canvas(it)) }
        }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
