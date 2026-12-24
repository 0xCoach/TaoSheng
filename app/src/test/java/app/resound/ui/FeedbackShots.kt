package app.resound.ui

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.foundation.background
import app.resound.AppGraph
import app.resound.feedback.FeedbackRepository
import app.resound.official.OfficialResponse
import app.resound.ui.preview.FakeCaptureController
import app.resound.ui.preview.FakeDigestSettings
import app.resound.ui.preview.FakeTranscribeSettings
import app.resound.ui.settings.AboutPage
import app.resound.ui.settings.FeedbackNav
import app.resound.ui.settings.FeedbackPage
import app.resound.ui.settings.SettingsScreen
import app.resound.ui.theme.ResoundTheme
import app.resound.ui.theme.Rs
import app.resound.ui.theme.ThemeMode
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * 卡 337：问题反馈相关界面出图，人工核对。不做像素比对。
 * 手动跑：SCREEN_SHOTS=目录 ./gradlew testDebugUnitTest --tests '*FeedbackShots*'
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35])
class FeedbackShots {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @org.junit.Before fun supportId() {
        app.resound.AppGraph.officialSettings = app.resound.official.AndroidOfficialSettings(
            androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>().getSharedPreferences("shots", 0)).also { it.rememberSupportId("TS-ABCD-2345") }
    }

    private val now = System.currentTimeMillis()
    private fun state() = """{"serverTime":$now,"checkedAt":0,"pending":{},"tickets":[
      {"id":"FB-9TEAM234","status":"open","createdAt":${now - 300_000},"updatedAt":${now - 300_000},"readCount":0,"messages":[
        {"id":"21","at":${now - 300_000},"from":"team","text":"谢谢你帮忙测试，送你 3 张兑换码，长按可以复制：\nTEST-AAAA-0001\nTEST-AAAA-0002\nTEST-AAAA-0003","hasDiagnostics":false,"screenshots":0}]},
      {"id":"FB-7KQ2MZ4P","status":"open","createdAt":${now - 7_200_000},"updatedAt":${now - 600_000},"readCount":0,"messages":[
        {"id":"11","at":${now - 7_200_000},"from":"me","text":"昨晚睡前开着聆听，早上起来发现 1 点以后都没录上，手机电量还有 60%。","hasDiagnostics":true,"screenshots":2},
        {"id":"12","at":${now - 600_000},"from":"team","text":"收到，看了问题记录，是系统在 1:12 把录音服务停了。设置里把涛声的电池改成“无限制”就好，下个版本也会自动提醒。","hasDiagnostics":false,"screenshots":0}]},
      {"id":"FB-3MZP8QKD","status":"closed","createdAt":${now - 5 * 86_400_000L},"updatedAt":${now - 4 * 86_400_000L},"readCount":1,"messages":[
        {"id":"5","at":${now - 5 * 86_400_000L},"from":"me","text":"整理出来的待办把别人的事也算成我的了","hasDiagnostics":true,"screenshots":0},
        {"id":"6","at":${now - 4 * 86_400_000L},"from":"team","text":"已在 0.8.12 修复，升级后再试试。","hasDiagnostics":false,"screenshots":0}]}]}"""

    private fun repository(): FeedbackRepository {
        val file = File.createTempFile("feedback", ".json").apply { writeText(state()) }
        return FeedbackRepository(file, {}, {}, { true }) { _, _ -> OfficialResponse(200, """{"serverTime":$now,"tickets":[]}""") }
            .also { kotlinx.coroutines.runBlocking { it.start() } }
    }

    @Test @Config(qualifiers = "w393dp-h1700dp-xhdpi") fun settings() = shoot("1-设置底部") {
        SettingsScreen(FakeCaptureController(), FakeTranscribeSettings(), FakeDigestSettings(), ThemeMode.Light, {}, ShellBottomPadding) { _, _ -> }
    }
    @Test @Config(qualifiers = "w393dp-h1100dp-xhdpi") fun home() = shoot("2-问题反馈") { FeedbackPage(AppGraph.feedback!!, ShellBottomPadding) }
    @Test @Config(qualifiers = "w393dp-h1100dp-xhdpi") fun homeDark() = shoot("3-问题反馈-暗色", ThemeMode.Dark) { FeedbackPage(AppGraph.feedback!!, ShellBottomPadding) }
    @Test @Config(qualifiers = "w393dp-h1100dp-xhdpi") fun crash() = shoot("4-闪退进入") {
        FeedbackNav.request.value = FeedbackNav.Request("crash")
        FeedbackPage(AppGraph.feedback!!, ShellBottomPadding)
    }
    @Test @Config(qualifiers = "w393dp-h1100dp-xhdpi") fun detail() = shoot("5-反馈详情") {
        FeedbackNav.request.value = FeedbackNav.Request("settings", ticket = "FB-7KQ2MZ4P")
        FeedbackPage(AppGraph.feedback!!, ShellBottomPadding)
    }
    @Test @Config(qualifiers = "w393dp-h1100dp-xhdpi") fun detailDark() = shoot("6-反馈详情-暗色", ThemeMode.Dark) {
        FeedbackNav.request.value = FeedbackNav.Request("settings", ticket = "FB-7KQ2MZ4P")
        FeedbackPage(AppGraph.feedback!!, ShellBottomPadding)
    }
    @Test @Config(qualifiers = "w393dp-h1100dp-xhdpi") fun teamMessage() = shoot("8-团队留言") {
        FeedbackNav.request.value = FeedbackNav.Request("settings", ticket = "FB-9TEAM234")
        FeedbackPage(AppGraph.feedback!!, ShellBottomPadding)
    }
    @Test @Config(qualifiers = "w393dp-h2400dp-xhdpi") fun about() = shoot("7-关于涛声") { AboutPage("0.8.13", ShellBottomPadding) }

    private fun shoot(name: String, theme: ThemeMode = ThemeMode.Light, content: @androidx.compose.runtime.Composable () -> Unit) {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        AppGraph.feedback = repository()
        compose.mainClock.autoAdvance = false
        compose.setContent { ResoundTheme(theme) { Box(Modifier.fillMaxSize().background(Rs.colors.background)) { content() } } }
        repeat(8) {
            compose.mainClock.advanceTimeBy(400)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(50)
        }
        val bitmap = compose.runOnUiThread {
            val view = compose.activity.window.decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(android.graphics.Canvas(it)) }
        }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
