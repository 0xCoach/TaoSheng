package app.resound.ui.redo

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.resound.AppGraph
import app.resound.redo.*
import app.resound.ui.theme.ResoundTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** 卡 370：列表只在面板打开后才刷新，默认选中要跟着刷新后的“平时整理用的” */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w393dp-h852dp-xhdpi")
class RedoDefaultModel370Test {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private fun options(current: String) = listOf("a" to "模型甲", "b" to "模型乙", "c" to "模型丙")
        .map { (id, title) -> LlmOption(id, title, true, current = id == current) }
    private val llms = MutableStateFlow(options("a"))
    private val started = mutableListOf<RedoRequest>()
    private val chooser = object : AsrChooser {
        override val options = MutableStateFlow(emptyList<AsrOption>())
        override val lastChoice = MutableStateFlow(app.resound.transcribe.TranscribeSource.Local)
        override fun remember(source: app.resound.transcribe.TranscribeSource) {}
        override fun estimate(durationMs: Long, source: app.resound.transcribe.TranscribeSource) = AsrEstimate(null, null)
    }

    @Before fun install() {
        AppGraph.redo = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(RedoService::class.java)) { _, m, args ->
            when (m.name) {
                "getAsr" -> chooser
                "getLlmOptions" -> llms
                "getJobs" -> MutableStateFlow(emptyList<RedoJob>())
                "estimate" -> RedoEstimate(1, 1, 0, 0, 0, 0, null, null)
                "start" -> { started += args[0] as RedoRequest; "job" }
                else -> null
            }
        } as RedoService
        compose.setContent { ResoundTheme { RedoSheet(eventIds = listOf(1L)) {} } }
        compose.waitForIdle()
    }

    private fun start(): String? {
        compose.onNodeWithText("开始").performClick()
        compose.waitForIdle()
        return started.single().llmPresetId
    }

    @Test fun defaultFollowsRefreshedCurrentModel() {
        llms.value = options("b")
        compose.waitForIdle()
        assertEquals("b", start())
    }

    @Test fun handPickedModelSurvivesRefresh() {
        compose.onNodeWithText("模型丙").performClick()
        llms.value = options("b")
        compose.waitForIdle()
        assertEquals("c", start())
    }
}
