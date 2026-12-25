package app.resound.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.resound.ui.theme.*
import app.resound.ui.voiceprint.*
import app.resound.voiceprint.*
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import java.io.File

/** 295 界面：认出我的进度、听几句确认（普通屏、小屏、暗色） */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35])
class MyVoice295Shots {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test fun progressWords() {
        fun s(samples: Int, seconds: Int, ready: Boolean, days: Int) = voiceProgress(VoiceprintState(samples, seconds, ready, 0, 0, null, days))
        Assert.assertEquals("确认几句你说的话，满 30 秒就能认出你", s(0, 0, false, 0))
        Assert.assertEquals("你的声音已有 12 秒，满 30 秒就能认出你", s(5, 12, false, 1))
        Assert.assertEquals("再确认 1 句你说的话，就能认出你", s(2, 33, false, 1))
        Assert.assertEquals("已能认出你。换个日子再确认几句，会更准", s(11, 31, true, 2))
        Assert.assertEquals("已经很稳，不用再确认了", s(11, 31, true, 3))
    }

    @Test @Config(qualifiers = "w393dp-h852dp-xhdpi") fun normal() = shoot("normal")
    @Test @Config(qualifiers = "w320dp-h568dp-xhdpi") fun small() = shoot("small")
    @Test @Config(qualifiers = "w393dp-h852dp-xhdpi") fun dark() = shoot("dark")

    private fun shoot(size: String) {
        val dir = File("build/screenshots/295").apply { mkdirs() }
        val repo = Fake()
        if (!androidx.work.WorkManager.isInitialized()) androidx.work.WorkManager.initialize(compose.activity, androidx.work.Configuration.Builder().build())
        var sheet by mutableStateOf(false)
        var who by mutableStateOf(false)
        compose.setContent {
            ResoundTheme(if (size == "dark") ThemeMode.Dark else ThemeMode.Light) {
                Box(Modifier.fillMaxSize().background(Rs.colors.background).verticalScroll(rememberScrollState()).padding(20.dp)) { VoiceprintCard(repo) }
                if (sheet) QuestionSheet(repo) { sheet = false }
                if (who) AssignPersonDialog(repo, 1) { who = false }
            }
        }
        compose.waitForIdle()
        capture(File(dir, "$size-page.png"))
        compose.runOnIdle { sheet = true }
        compose.onNodeWithText("是我").assertIsDisplayed()
        capture(File(dir, "$size-question.png"))

        tap("是我")
        compose.onNodeWithText("不是我").performClick() // 紧跟着的第二下不算
        compose.waitForIdle()
        Assert.assertEquals(listOf("我 1"), repo.answers)
        tap("不是我"); compose.onNodeWithText("上一句已记下：不是你").assertExists()
        capture(File(dir, "$size-second.png"))
        tap("改上一句"); tap("是我"); tap("听不清，或不止一个人 · 跳过")
        compose.onNodeWithText("完成").assertIsDisplayed()
        Assert.assertEquals(listOf("我 1", "别人 2", "我 2"), repo.answers)
        capture(File(dir, "$size-done.png"))
        compose.runOnIdle { sheet = false; who = true }
        compose.waitForIdle(); capture(File(dir, "$size-who.png"))
        compose.onAllNodesWithText("示例甲").onLast().performClick(); compose.waitForIdle()
        Assert.assertEquals("示例甲", repo.named) // 点名字就保存，不用再按一次
    }

    /** 卡 377：同组不止一句时，可以只改这一句 */
    @Test @Config(qualifiers = "w393dp-h852dp-xhdpi") fun onlyThisLine() {
        val repo = Fake().apply { size = 6 }
        var who by mutableStateOf(true)
        compose.setContent { ResoundTheme(ThemeMode.Light) { Box(Modifier.fillMaxSize().background(Rs.colors.background)) {
            if (who) AssignPersonDialog(repo, 1) { who = false } } } }
        compose.waitForIdle()
        compose.onNodeWithText("同一小段录音里，标成这个人的 6 句会一起改。").assertExists()
        compose.onNodeWithText("只改这句").performClick(); compose.waitForIdle()
        compose.onNodeWithText("只改这一句，其他话不动。").assertExists()
        capture(File("build/screenshots/295").apply { mkdirs() }.resolve("377-only.png"))
        compose.onNodeWithText("示例甲").performClick(); compose.waitForIdle()
        Assert.assertEquals("示例甲", repo.named); Assert.assertTrue(repo.only)
    }

    private fun tap(text: String) {
        android.os.SystemClock.sleep(500)
        compose.onNodeWithText(text).performClick(); compose.waitForIdle()
    }

    private class Fake : VoiceprintRepository {
        val answers = mutableListOf<String>()
        var named: String? = null
        var only = false
        var size = 1
        override val people = MutableStateFlow(listOf(VoiceprintPerson(0, "我", 5, 12, false), VoiceprintPerson(1, "示例甲", 4, 40, true)))
        override val state = MutableStateFlow(VoiceprintState(5, 12, false, 0, 0, null, 1, 2))
        override val sampleAudioBytes = MutableStateFlow(0L)
        override suspend fun questions(limit: Int) = listOf(
            VoiceprintQuestion(1, "这是一句示例原话，用来看一行放不下时怎么折行，读起来是不是还清楚。", 1_780_000_000_000, 4200),
            VoiceprintQuestion(2, "示例第二句", 1_780_090_000_000, 2600), VoiceprintQuestion(3, "示例第三句", 1_780_190_000_000, 3000))
        override suspend fun questionAudio(lineId: Long): File? = awaitCancellation()
        override fun markMe(lineId: Long) { answers += "我 $lineId" }
        override fun markNotMe(lineId: Long) { answers += "别人 $lineId" }
        override suspend fun addPerson(name: String) = Result.success(1L)
        override fun renamePerson(id: Long, name: String) = Unit
        override fun deletePerson(id: Long) = Unit
        override suspend fun nameAndAssign(lineId: Long, name: String, onlyThis: Boolean): Result<Unit> { named = name; only = onlyThis; return Result.success(Unit) }
        override fun assignPerson(lineId: Long, personId: Long) = Unit
        override fun clearIdentity(lineId: Long, onlyThis: Boolean) = Unit
        override suspend fun groupSize(lineId: Long) = size
        override suspend fun enrollPerson(personId: Long, pcm: ShortArray) = Result.success(Unit)
        override fun samples(personId: Long) = flowOf(emptyList<VoiceprintSample>())
        override fun lines(personId: Long) = flowOf(emptyList<PersonLine>())
        override fun deleteSample(key: String) = Unit
        override suspend fun sampleAudio(key: String): File? = null
        override suspend fun clearSampleAudio() = Result.success(Unit)
        override fun reset() = Unit
        override suspend fun enrollPcm(pcm: ShortArray) = Result.success(Unit)
    }

    private fun capture(file: File) {
        val bitmap = compose.runOnUiThread {
            val root = compose.activity.window.decorView
            val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val manager = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
            val windows = manager.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(manager) as List<*>
            for (view in windows.filterIsInstance<View>()) {
                val xy = IntArray(2)
                view.getLocationOnScreen(xy)
                canvas.save(); canvas.translate(xy[0].toFloat(), xy[1].toFloat()); view.draw(canvas); canvas.restore()
            }
            bitmap
        }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
