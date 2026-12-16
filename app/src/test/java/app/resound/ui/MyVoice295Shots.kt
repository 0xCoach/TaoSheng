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
        Assert.assertEquals("标几句你说的话，累计 30 秒就能认出你", s(0, 0, false, 0))
        Assert.assertEquals("已收 12 / 30 秒，再标几句不同时候说的话", s(5, 12, false, 1))
        Assert.assertEquals("声音够长了，再标 1 句就能认出你", s(2, 33, false, 1))
        Assert.assertEquals("已能认出你；换个时间、地点再标几句会更稳", s(11, 31, true, 2))
        Assert.assertEquals("样本已够，不用再标", s(11, 31, true, 3))
    }

    @Test @Config(qualifiers = "w393dp-h852dp-xhdpi") fun normal() = shoot("normal")
    @Test @Config(qualifiers = "w320dp-h568dp-xhdpi") fun small() = shoot("small")
    @Test @Config(qualifiers = "w393dp-h852dp-xhdpi") fun dark() = shoot("dark")

    private fun shoot(size: String) {
        val dir = File("build/screenshots/295").apply { mkdirs() }
        val repo = Fake()
        if (!androidx.work.WorkManager.isInitialized()) androidx.work.WorkManager.initialize(compose.activity, androidx.work.Configuration.Builder().build())
        var sheet by mutableStateOf(false)
        compose.setContent {
            ResoundTheme(if (size == "dark") ThemeMode.Dark else ThemeMode.Light) {
                Box(Modifier.fillMaxSize().background(Rs.colors.background).verticalScroll(rememberScrollState()).padding(20.dp)) { VoiceprintCard(repo) }
                if (sheet) QuestionSheet(repo) { sheet = false }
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
        tap("不是我"); tap("点错了，回上一句"); tap("是我"); tap("听不清，跳过")
        compose.onNodeWithText("完成").assertIsDisplayed()
        Assert.assertEquals(listOf("我 1", "别人 2", "我 2"), repo.answers)
        capture(File(dir, "$size-done.png"))
    }

    private fun tap(text: String) {
        android.os.SystemClock.sleep(500)
        compose.onNodeWithText(text).performClick(); compose.waitForIdle()
    }

    private class Fake : VoiceprintRepository {
        val answers = mutableListOf<String>()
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
        override suspend fun nameAndAssign(lineId: Long, name: String) = Result.success(Unit)
        override fun assignPerson(lineId: Long, personId: Long) = Unit
        override fun clearIdentity(lineId: Long) = Unit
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
