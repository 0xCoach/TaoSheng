package app.resound.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.resound.AppGraph
import app.resound.topic.*
import app.resound.ui.preview.*
import app.resound.ui.theme.*
import app.resound.ui.today.*
import app.resound.ui.envsound.*
import app.resound.digest.MemoryEvent
import app.resound.envsound.EnvSoundRepository
import app.resound.envsound.EnvSoundSettings
import app.resound.envsound.EnvTag
import app.resound.envsound.EventSoundDetails
import app.resound.envsound.EventSounds
import app.resound.envsound.SoundSource
import app.resound.envsound.SpecialSound
import app.resound.ui.topic.*
import kotlinx.coroutines.flow.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import java.io.File

/** 319 首页：聆听胶囊、事件下的一行环境、专题扣点提醒 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35])
class Home319Shots {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val now = System.currentTimeMillis()
    private val capture = FakeCaptureController(); private val memory = FakeMemoryRepository(); private val lines = FakeTranscriptRepository()

    @Test @Config(qualifiers = "w393dp-h640dp-xxhdpi") fun light() = home("light", ThemeMode.Light)
    @Test @Config(qualifiers = "w393dp-h640dp-night-xxhdpi") fun dark() = home("dark", ThemeMode.Dark)
    @Test @Config(qualifiers = "w320dp-h640dp-xxhdpi") fun narrow() = home("narrow", ThemeMode.Light)
    @Test @Config(qualifiers = "w393dp-h640dp-xxhdpi", fontScale = 1.3f) fun large() = home("large", ThemeMode.Light)

    @Test @Config(qualifiers = "w393dp-h640dp-xxhdpi") fun pointsNoteOnlyForOfficialAndOnlyOnce() {
        topics(null)
        val active = MutableStateFlow("own-key")
        AppGraph.llmProviders = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(app.resound.digest.LlmProviders::class.java)) { _, m, _ ->
            if (m.name == "getActiveId") active else error(m.name) } as app.resound.digest.LlmProviders
        show(ThemeMode.Light) { TopicSection({}) }
        val note = compose.onNodeWithText("扣的点数比平时多", substring = true)
        note.assertDoesNotExist()
        active.value = app.resound.digest.OfficialLlmProvider.ID
        compose.mainClock.advanceTimeBy(500)
        note.assertIsDisplayed()
        shoot("topic")
        compose.onNodeWithText("知道了").performClick()
        compose.mainClock.advanceTimeBy(500)
        note.assertDoesNotExist()
        assertTrue(compose.activity.getSharedPreferences("topic-intro", 0).getBoolean("points", false))
        compose.onNodeWithText("专题记录 ›").performClick()
        assertTrue(TopicUi.historyRequested)
        assertNotNull(TopicUi.starting)
        TopicUi.historyRequested = false; TopicUi.starting = null
    }

    // 同一进程的其他测试会看 AppGraph 里有没有这些项，用完清掉
    @After fun clear() = listOf("topics", "llmProviders", "envSound").forEach { AppGraph::class.java.getDeclaredField(it).apply { isAccessible = true }.set(AppGraph, null) }

    private fun topics(current: Topic?) {
        AppGraph.topics = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(TopicRepository::class.java)) { _, m, _ ->
            when (m.name) { "getCurrent" -> MutableStateFlow(current); "observeHistory" -> flowOf(emptyList<Topic>()); else -> error(m.name) }
        } as TopicRepository
    }
    private fun sampleSounds() = EventSoundDetails(
        EventSounds(1, setOf(EnvTag.Pet, EnvTag.Music, EnvTag.Keyboard, EnvTag.Water, EnvTag.Traffic),
            setOf(SpecialSound.DogBark, SpecialSound.BabyCry), true),
        setOf(SoundSource.Dog, SoundSource.Cat, SoundSource.Train, SoundSource.Vehicle),
    ).badges()

    @Test @Config(qualifiers = "w393dp-h480dp-xxhdpi")
    fun soundIcons() = soundSample("sound-icons", ThemeMode.Light)

    @Test @Config(qualifiers = "w320dp-h480dp-night-xxhdpi", fontScale = 1.15f)
    fun soundIconsNarrow() = soundSample("sound-icons-narrow", ThemeMode.Dark)

    @Test @Config(qualifiers = "w320dp-h640dp-xxhdpi", fontScale = 1.3f)
    fun tapSoundIconsOpensAllSoundNames() {
        val event = MemoryEvent(1, 0, 60000, "对话", "讨论周末行程", "周六坐车出发。",
            emptyList(), emptyList(), null, null, null, false, emptyList(), false)
        val sounds = EventSounds(event.id, setOf(EnvTag.Music, EnvTag.Footsteps), emptySet(), true)
        val settings = MutableStateFlow(EnvSoundSettings(enabled = true))
        AppGraph.envSound = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(EnvSoundRepository::class.java)) { _, m, _ ->
            when (m.name) {
                "getSettings" -> settings
                "eventSounds" -> flowOf(mapOf(event.id to sounds))
                else -> error(m.name)
            }
        } as EnvSoundRepository
        val opened = androidx.compose.runtime.mutableStateOf(false)
        show(ThemeMode.Light) {
            if (opened.value) EventEnvDetail(event)
            else TimelineLine(event, onLongPress = {}) { opened.value = true }
        }
        val titles = listOf("疑似媒体", "音乐", "脚步")
        for (title in titles) compose.onNodeWithText(title, substring = true).assertDoesNotExist()
        compose.onNodeWithText("+1", substring = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("环境音，疑似媒体、音乐、脚步", useUnmergedTree = true)
            .assertIsDisplayed().performTouchInput { click() }
        compose.mainClock.advanceTimeBy(500)
        for (title in titles) compose.onNodeWithText(title).assertIsDisplayed()
    }

    private fun soundSample(name: String, mode: ThemeMode) {
        val badges = sampleSounds()
        val pets = badges.filter { it.title == "小猫" || it.title == "狗叫" }
        val generic = EventSoundDetails(EventSounds(2, setOf(EnvTag.Pet, EnvTag.Traffic), emptySet(), false)).badges()
        show(mode) {
            Column(Modifier.fillMaxWidth().background(Rs.colors.card, androidx.compose.foundation.shape.RoundedCornerShape(18.dp))
                .padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                androidx.compose.material3.Text("事件卡片", style = RsType.body, color = Rs.colors.text)
                EventContextLine("在家", pets, null)
                EventContextLine(null, badges.filter { it.title == "疑似媒体" || it.title == "音乐" }, null)
                EventContextLine("在公司", badges.filter { it.title == "键盘声" }, "文档" to 12)
                EventContextLine("一个名字特别长的科技园区办公楼三层", badges, "一个名字很长的应用" to 125)
            }
            Column(Modifier.fillMaxWidth().background(Rs.colors.card, androidx.compose.foundation.shape.RoundedCornerShape(18.dp))
                .padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                androidx.compose.material3.Text("环境", style = RsType.body, color = Rs.colors.text)
                EventSoundTags(badges + generic)
            }
        }
        compose.onNodeWithContentDescription("环境音，狗叫、小猫").assertIsDisplayed()
        compose.onNodeWithText("小猫").assertIsDisplayed()
        compose.onNodeWithText(" 125 分").assertIsDisplayed()
        shoot(name)
    }
    private fun home(name: String, mode: ThemeMode) {
        topics(Topic(1, TopicKind.Meeting, null, TopicStatus.Running, now, null, null, emptySet(),
            listOf(TopicSpan(1, now - 23 * 60_000 - 5000, null)), emptyList(), null, null, null, 0, false))
        val running = AppGraph.topics
        topics(null)
        show(mode) {
            Card()
            // 真实列表里左右留白加时间那一列共占约 94dp
            Column(Modifier.padding(start = 76.dp, end = 18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                EventContextLine("在家", listOf(SoundBadge("脚步", app.resound.R.drawable.env_mini_steps)), "Alma" to 5)
                EventContextLine(null, listOf(SoundBadge("键盘声", app.resound.R.drawable.env_mini_keyboard)), "微信" to 12)
                EventContextLine("在家", emptyList(), null)
                EventContextLine("在一个名字特别长的科技园区办公楼三层", sampleSounds(), "一个名字很长很长的应用" to 125)
            }
            PointsNoteCard {}
            AppGraph.topics = running
            Card()
        }
        compose.onNodeWithText("正在聆听", substring = true).assertIsDisplayed()
        compose.onNodeWithText("◉ 专题").assertDoesNotExist()
        compose.onAllNodesWithText(" 125 分").assertCountEquals(1)
        shoot(name)
        compose.onNodeWithText("正在聆听").performClick()
        compose.mainClock.advanceTimeBy(1500)
        compose.onNodeWithText("专题记录 ›").assertExists()
    }
    @Composable private fun Card() = OverviewCard(capture, memory, lines, true, 2 * 3600_000L + 24 * 60_000L, 12, 0, null, {}, {}, screenMinutes = 96)
    private fun show(mode: ThemeMode, content: @Composable ColumnScope.() -> Unit) {
        compose.activity.getSharedPreferences("topic-intro", 0).edit().putBoolean("seen", true).commit()
        compose.mainClock.autoAdvance = false
        compose.setContent { ResoundTheme(mode) { Column(Modifier.fillMaxSize().background(Rs.colors.background).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp), content = content) } }
        compose.mainClock.advanceTimeBy(1500)
    }
    private fun shoot(name: String) {
        val bitmap = compose.runOnUiThread { val root = android.view.inspector.WindowInspector.getGlobalWindowViews().last()
            Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888).also { root.draw(android.graphics.Canvas(it)) } }
        File("build/screenshots/319/$name.png").apply { parentFile!!.mkdirs() }.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
