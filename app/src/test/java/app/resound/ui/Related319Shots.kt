package app.resound.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.resound.envsound.*
import app.resound.recordings.*
import app.resound.transcribe.OriginalAudio
import app.resound.ui.envsound.EnvSoundPage
import app.resound.ui.settings.*
import app.resound.ui.theme.*
import app.resound.ui.transcript.*
import kotlinx.coroutines.flow.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import java.io.File
import java.lang.reflect.Proxy

/** 319：提到别的设置都能点过去；“录音另存一份”是可点的一行，不再像按钮 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w393dp-h900dp-xxhdpi")
class Related319Shots {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @After fun clear() { ShellNav.settingsPage.value = null; SettingsHighlight.anchor = null }

    private fun audio(keep: KeepStatus, held: HeldSummary = HeldSummary()) = fake<OriginalAudio>(mapOf(
        "getRetentionDays" to MutableStateFlow(30), "getKeepStarred" to MutableStateFlow(true),
        "getKeepStatus" to MutableStateFlow(keep), "getHeldSummary" to MutableStateFlow(held)))

    @Test fun keepRowOpensPushChannels() {
        var left = false
        show {
            OriginalAudioSettings(audio(KeepStatus(listOf("手机文件夹"), true), HeldSummary(12, 2, 8_000_000, "12-14"))) { left = true }
            OriginalAudioSettings(audio(KeepStatus())) {}
        }
        shoot("keep")
        compose.onNodeWithText("未开启").assertExists()
        compose.onNodeWithText("手机文件夹").performClick()
        assertTrue(left)
        assertEquals(SettingsPage.Push, ShellNav.settingsPage.value?.page)
    }

    @Test fun playbackAndEnvSoundLinkToEachOther() {
        val env = fake<EnvSoundRepository>(mapOf("getSettings" to MutableStateFlow(EnvSoundSettings(enabled = true)),
            "getModel" to MutableStateFlow<EnvModelState>(EnvModelState.Ready), "stats" to emptyFlow<Any>()))
        show { EnvSoundPage(env, 0.dp) }
        shoot("env")
        compose.onNodeWithText("纯音乐和环境音").assertDoesNotExist()
        compose.onNodeWithText("不录音").assertDoesNotExist()
        listOf("不转写", "不整理", "照常记录").forEach { compose.onNodeWithText(it).assertExists() }
        compose.onNodeWithText("外放声音").performClick()
        assertEquals(SettingsPage.Playback, ShellNav.settingsPage.value?.page)
    }

    @Test fun playbackPageLinksToEnvSound() {
        show { PlaybackSoundPage(0.dp) }
        shoot("playback")
        compose.onNodeWithText("环境声音").performClick()
        assertEquals(SettingsPage.EnvSound, ShellNav.settingsPage.value?.page)
    }

    @Test fun relatedSettingJumpsAndHighlights() {
        show {
            RelatedSetting("多久转写一次，另外设置", SettingsPage.Transcript, "asr-interval")
            RelatedSetting("换了麦克风，头几天“认出我”可能不准，听几句录音确认是不是你就好", SettingsPage.Voiceprint)
            RelatedSettings("地点、环境音、在用的 App 分别在这里开关", listOf(SettingsPage.Location, SettingsPage.EnvSound, SettingsPage.ScreenTime))
        }
        shoot("related")
        compose.onNodeWithText("语音转写 ›").performClick()
        assertEquals(SettingsPage.Transcript, ShellNav.settingsPage.value?.page)
        assertEquals("asr-interval", SettingsHighlight.anchor)
        compose.onNodeWithText("屏幕时间 ›").performClick()
        assertEquals(SettingsPage.ScreenTime, ShellNav.settingsPage.value?.page)
        assertNull(SettingsHighlight.anchor)
    }

    private inline fun <reified T> fake(values: Map<String, Any>) = Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, m, _ ->
        values[m.name] ?: error(m.name) } as T

    private fun show(content: @Composable ColumnScope.() -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent { ResoundTheme(ThemeMode.Light) { Column(Modifier.fillMaxSize().background(Rs.colors.background).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp), content = content) } }
        compose.mainClock.advanceTimeBy(1000)
    }
    private fun shoot(name: String) {
        val bitmap = compose.runOnUiThread { val root = compose.activity.window.decorView
            Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888).also { root.draw(android.graphics.Canvas(it)) } }
        File("build/screenshots/319/r-$name.png").apply { parentFile!!.mkdirs() }.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
