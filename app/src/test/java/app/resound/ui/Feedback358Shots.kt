package app.resound.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.resound.digest.ModelCheckItem
import app.resound.ui.ask.SourceQuote
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import app.resound.ui.settings.*
import app.resound.ui.theme.*
import app.resound.ui.today.ModelCheckRow
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import java.io.File

/** 卡 358：密钥框能粘贴、出处只露三行、检测说清服务回了什么。SCREEN_SHOTS=目录 时另存图片 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w393dp-h700dp-xhdpi")
class Feedback358Shots {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val clipboard get() = compose.activity.getSystemService(ClipboardManager::class.java)
    private val long = (1..8).joinToString("\n") { "第${it}句合成原话，用来确认很长的一段只露个头，后面的到详情里看。" }

    /** 卡 366：明文时换普通键盘（安全键盘会挡住输入法剪贴板），隐藏后恢复圆点和密码键盘 */
    @Test fun showRevealsTheKeyAndHideCoversItAgain() {
        fun drawn(): String {
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNode(hasSetTextAction()).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
            return layouts.single().layoutInput.text.text
        }
        page { SettingsInput("synthetic-key", {}, "粘贴 API Key", Modifier.fillMaxWidth(), secret = true) }
        assertEquals("•".repeat(13), drawn().replace('\u2022', '•'))
        compose.onNodeWithText("显示").performClick()
        compose.waitForIdle(); assertEquals("synthetic-key", drawn())
        compose.onNodeWithText("隐藏").performClick()
        compose.waitForIdle(); assertNotEquals("synthetic-key", drawn())
        val plain = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done)
        val reveal = SecretReveal()
        assertEquals(KeyboardType.Password, secretKeyboard(true, reveal, plain).keyboardType)
        reveal.shown = true
        assertEquals(KeyboardType.Ascii, secretKeyboard(true, reveal, plain).keyboardType)
        assertEquals(false, secretKeyboard(true, reveal, plain).autoCorrectEnabled)
        assertEquals(ImeAction.Done, secretKeyboard(true, reveal, plain).imeAction)
        assertEquals(plain, secretKeyboard(false, reveal, plain))
    }

    @Test fun pasteFillsTheKeyAndThenStepsAside() {
        var key by mutableStateOf("")
        page { SettingsInput(key, { key = it.trim() }, "粘贴 API Key", Modifier.fillMaxWidth(), secret = true) }
        compose.onNodeWithText("粘贴").performClick()
        compose.runOnIdle { assertEquals("", key) } // 剪贴板是空的
        clipboard.setPrimaryClip(ClipData.newPlainText("", "  synthetic-\nkey \n"))
        compose.onNodeWithText("粘贴").performClick()
        compose.runOnIdle { assertEquals("synthetic-key", key) }
        compose.onNodeWithText("粘贴").assertDoesNotExist()
    }

    @Test fun ordinaryFieldHasNoPaste() {
        page { SettingsInput("", {}, "填写模型名", Modifier.fillMaxWidth()) }
        compose.onNodeWithText("粘贴").assertDoesNotExist()
    }

    @Test fun briefQuoteIsShorterThanTheWhole() {
        page { SourceQuote(long, brief = true); SourceQuote(long, brief = false) }
        val nodes = compose.onAllNodesWithText("第1句", substring = true)
        val brief = nodes[0].getUnclippedBoundsInRoot(); val whole = nodes[1].getUnclippedBoundsInRoot()
        assertTrue((brief.bottom - brief.top) * 2 < whole.bottom - whole.top)
    }

    @Test fun shots() {
        page {
            SettingsInput("", {}, "粘贴 API Key", Modifier.fillMaxWidth(), secret = true)
            SettingsInput("synthetic-key", {}, "粘贴 API Key", Modifier.fillMaxWidth(), secret = true)
            SourceQuote(long, brief = true)
            ModelCheckRow(ModelCheckItem("整理、回顾、技能、添加待办", false,
                "模型没按格式回答，整理、回顾、技能会失败\n" + app.resound.digest.ServiceReply.explain("您的账户余额不足，请充值后再试。")))
        }
        save("358")
    }

    /** 首页状态卡：结论在按钮旁边，具体原因另起一行 */
    @Test fun homeCardSaysWhy() {
        val state = kotlinx.coroutines.flow.MutableStateFlow(app.resound.digest.DigestState(42, false, null,
            app.resound.digest.ServiceReply.notDigest("您的账户余额不足，请充值后再试。"), 0))
        val memory = object : app.resound.digest.MemoryRepository by app.resound.ui.preview.FakeMemoryRepository() { override val state = state }
        val queue = kotlinx.coroutines.flow.MutableStateFlow(app.resound.ui.preview.FakeTranscriptRepository().queue.value.copy(pending = 0, failed = 0))
        val transcripts = object : app.resound.transcribe.TranscriptRepository by app.resound.ui.preview.FakeTranscriptRepository() { override val queue = queue }
        compose.mainClock.autoAdvance = false
        compose.setContent { ResoundTheme(ThemeMode.Light) { Column(Modifier.fillMaxSize().background(Rs.colors.background).padding(16.dp)) {
            app.resound.ui.today.OverviewCard(app.resound.ui.preview.FakeCaptureController(), memory,
                transcripts, true, 20000, 3, 0, null, {}, {}) } } }
        compose.mainClock.advanceTimeBy(800)
        compose.onNodeWithText("模型没返回整理结果").assertExists()
        compose.onNodeWithText("看起来是余额或额度不足", substring = true).assertExists()
        save("358-首页")
        queue.value = queue.value.copy(pending = 2)
        compose.mainClock.advanceTimeBy(800)
        compose.onNodeWithText("模型没返回整理结果。看起来是余额或额度不足", substring = true).assertExists()
    }

    private fun save(name: String) {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        val bitmap = compose.runOnUiThread { compose.activity.window.decorView.let { view ->
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(android.graphics.Canvas(it)) } } }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun page(content: @Composable ColumnScope.() -> Unit) = compose.setContent {
        ResoundTheme(ThemeMode.Light) {
            Column(Modifier.fillMaxSize().background(Rs.colors.background).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp), content = content)
        }
    }
}
