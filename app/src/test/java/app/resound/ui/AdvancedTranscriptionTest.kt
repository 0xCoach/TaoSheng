package app.resound.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.resound.transcribe.AndroidTranscribeSettings
import app.resound.transcribe.TranscribeSource
import app.resound.ui.theme.ResoundTheme
import app.resound.ui.transcript.AdvancedTranscription
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class AdvancedTranscriptionTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test fun collapsedByDefaultAndSwitchingServiceClosesIt() {
        val settings = AndroidTranscribeSettings(compose.activity)
        val source = mutableStateOf(TranscribeSource.Custom)
        compose.setContent { ResoundTheme { Column { AdvancedTranscription(settings, source.value) } } }
        compose.onNodeWithText("等待云端恢复").assertDoesNotExist()
        compose.onNodeWithText("高级设置").performClick()
        compose.onNodeWithText("说话人返回格式").assertExists()
        compose.onNodeWithText("等待云端恢复").performClick()
        compose.runOnIdle {
            assertFalse(settings.allowsLocal(TranscribeSource.Custom))
            source.value = TranscribeSource.Doubao
        }
        compose.onNodeWithText("等待云端恢复").assertDoesNotExist()
        compose.onNodeWithText("高级设置").performClick()
        compose.onNodeWithText("豆包没听出字时用自定义服务补").assertExists()
        compose.onNodeWithText("说话人返回格式").assertDoesNotExist()
    }
}
