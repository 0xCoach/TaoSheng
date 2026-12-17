package app.resound.ui.verify

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import app.resound.AppGraph
import app.resound.capture.AndroidQuietSchedule
import app.resound.capture.QuietRule
import app.resound.capture.QuietSchedule
import app.resound.night.*
import app.resound.platform.FileRef
import app.resound.ui.night.NightSettingsPage
import app.resound.ui.theme.ResoundTheme
import app.resound.ui.theme.Rs
import app.resound.ui.theme.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.datetime.LocalDate
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 卡 331：停录和夜间睡眠撞上时，两个设置页都当场问一次 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w393dp-h852dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class QuietNight331Test {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val prefs get() = RuntimeEnvironment.getApplication().getSharedPreferences("capture331", Context.MODE_PRIVATE)
    private lateinit var schedule: AndroidQuietSchedule

    private class FakeNight(settings: NightSettings, rules: StateFlow<List<QuietRule>>) : NightRepository {
        private val state = MutableStateFlow(settings)
        override val settings: StateFlow<NightSettings> = state
        override fun update(settings: NightSettings) { state.value = settings }
        override val quietOverlaps = combine(state, rules) { s, r -> QuietOverlaps.find(s, r) }
            .stateIn(CoroutineScope(Dispatchers.Unconfined), SharingStarted.Eagerly, emptyList())
        override val live: StateFlow<NightLive> = MutableStateFlow(NightLive(NightState.Waiting, null, null))
        override fun nights(from: LocalDate, to: LocalDate): Flow<List<NightSummary>> = flowOf(emptyList())
        override fun night(date: LocalDate): Flow<NightDetail?> = flowOf(null)
        override suspend fun feedback(eventId: Long, value: Feedback) {}
        override suspend fun editTimes(nightId: Long, bedtime: Long?, onset: Long?, wake: Long?) {}
        override suspend fun deleteNight(nightId: Long) {}
        override suspend fun audio(clipId: Long): FileRef? = null
    }

    private fun install(nightOn: Boolean = true) {
        AppGraph.night = FakeNight(NightSettings(enabled = nightOn, personalModel = false, windowStartMinute = 22 * 60 + 30, windowEndMinute = 7 * 60), schedule.rules)
    }
    @Before fun setUp() {
        prefs.edit().clear().commit()
        schedule = AndroidQuietSchedule(prefs)
        AppGraph.quietSchedule = schedule
    }
    private fun show(dark: Boolean = false, page: @androidx.compose.runtime.Composable () -> Unit) = compose.setContent {
        ResoundTheme(if (dark) ThemeMode.Dark else ThemeMode.Light) {
            Column(Modifier.fillMaxSize().background(Rs.colors.background).padding(16.dp)) { page() }
        }
    }
    /** 停录页：第 0 个可点的是整行，第 1 个是开关；夜里记录关着时总开关排第 0 */
    private fun toggle(index: Int = 1) { compose.onAllNodes(androidx.compose.ui.test.hasClickAction())[index].performClick() }
    private val sleep get() = schedule.rules.value.single { it.id == QuietSchedule.SLEEP_ID }

    @Test fun turningQuietOnAsksBeforeItTakesEffect() {
        install()
        show { QuietSection(schedule) }
        toggle()
        compose.onNodeWithText("和夜间睡眠冲突").assertIsDisplayed()
        assertFalse(sleep.enabled)
        shot("quiet-ask")
        compose.onNodeWithText("保留夜间睡眠").performClick()
        assertFalse(sleep.enabled)
        toggle()
        compose.onNodeWithText("仍然停录").performClick()
        assertTrue(sleep.enabled)
        compose.onNodeWithText(app.resound.ui.night.QUIET_ROW_NOTE).assertIsDisplayed()
        shot("quiet-note")
    }

    @Test fun nothingToAskWhenNightIsOff() {
        install(nightOn = false)
        show { QuietSection(schedule) }
        toggle()
        compose.onNodeWithText("和夜间睡眠冲突").assertDoesNotExist()
        assertTrue(sleep.enabled)
    }

    @Test fun turningNightOnCanSwitchQuietOff() {
        schedule.save(sleep.copy(enabled = true))
        install(nightOn = false)
        show { NightSettingsPage(0.dp) }
        toggle(0)
        compose.onNodeWithText("和夜间睡眠冲突").assertIsDisplayed()
        shot("night-ask")
        compose.onNodeWithText("保留夜间睡眠").performClick()
        assertFalse(sleep.enabled)
        assertTrue(AppGraph.night.settings.value.enabled)
    }

    @Test fun existingOverlapShowsNoteInsteadOfAsking() {
        schedule.save(sleep.copy(enabled = true))
        install()
        show(dark = true) { NightSettingsPage(0.dp) }
        compose.onNodeWithText("和夜间睡眠冲突").assertDoesNotExist()
        shot("night-note-dark")
        compose.onNodeWithText("停录 ›", substring = true).performClick()
        compose.onNodeWithText("和夜间睡眠冲突").assertIsDisplayed()
    }

    @Test fun oldPresetNameIsReplacedButUserNamesStay() {
        fun stored(name: String) { prefs.edit().putString("quietRules",
            """[{"id":"sleep","name":"$name","startMinute":1380,"endMinute":420,"enabled":false,"days":[1,2,3,4,5,6,7]}]""").commit() }
        stored("睡眠"); assertEquals("夜间停录", AndroidQuietSchedule(prefs).rules.value.single().name)
        stored("卧室"); assertEquals("卧室", AndroidQuietSchedule(prefs).rules.value.single().name)
    }

    /** 设了 SCREEN_SHOTS 才出图；对话框是单独的窗口，按顺序叠上去 */
    private fun shot(name: String) {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        compose.waitForIdle()
        val bitmap = compose.runOnUiThread {
            val base = compose.activity.window.decorView
            Bitmap.createBitmap(base.width, base.height, Bitmap.Config.ARGB_8888).also { out ->
                val canvas = Canvas(out)
                base.draw(canvas)
                org.robolectric.shadows.ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView?.let { d ->
                    canvas.drawColor(0x52000000)
                    canvas.translate((base.width - d.width) / 2f, (base.height - d.height) / 2f)
                    d.draw(canvas)
                }
            }
        }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
