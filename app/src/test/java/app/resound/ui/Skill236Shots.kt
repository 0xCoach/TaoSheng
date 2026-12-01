package app.resound.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.resound.skills.SkillPushWindow
import app.resound.ui.preview.FakeSkillRepository
import app.resound.ui.skills.EditCardSheet
import app.resound.ui.skills.PushWindowSheet
import app.resound.ui.skills.fieldText
import app.resound.ui.skills.fieldValue
import app.resound.ui.skills.windowLabel
import app.resound.ui.theme.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import java.io.File

/** 236 界面：推送时段面板、技能卡编辑面板（普通屏、小屏、暗色） */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35])
class Skill236Shots {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    @Test @Config(qualifiers = "w393dp-h852dp-xhdpi") fun normal() = shoot("normal")
    @Test @Config(qualifiers = "w320dp-h568dp-xhdpi") fun small() = shoot("small")
    @Test @Config(qualifiers = "w393dp-h852dp-xhdpi") fun dark() = shoot("dark")

    @Test fun labelsAndValues() {
        Assert.assertEquals("全天", windowLabel(null))
        Assert.assertEquals("全天", windowLabel(SkillPushWindow(480, 480)))
        Assert.assertEquals("8:00–22:00", windowLabel(SkillPushWindow(480, 1320)))
        Assert.assertEquals("22:00–次日 7:00", windowLabel(SkillPushWindow(1320, 420)))
        val list = app.resound.skills.FieldValue(items = listOf("甲", "乙"), checked = listOf(true, false))
        val t = app.resound.skills.FieldType.Checklist
        Assert.assertEquals("甲\n乙", fieldText(t, list))
        val v = fieldValue(t, "乙\n• 丙\n\n甲", list)
        Assert.assertEquals(listOf("乙", "丙", "甲"), v.items)
        Assert.assertEquals(listOf(false, false, true), v.checked)
        Assert.assertEquals(3.5, fieldValue(app.resound.skills.FieldType.Number, " 3.5 ", null).number!!, 0.0)
        Assert.assertEquals(null, fieldValue(app.resound.skills.FieldType.Paragraph, "  ", null).text)
    }

    private fun shoot(size: String) {
        val dir = File("build/screenshots/236").apply { mkdirs() }
        val card = runBlocking { FakeSkillRepository().card(1).first()!! }
        var saved: Map<String, app.resound.skills.FieldValue>? = null
        var page by mutableIntStateOf(0)
        compose.setContent {
            ResoundTheme(if (size == "dark") ThemeMode.Dark else ThemeMode.Light) {
                key(page) {
                    when (page) {
                        0 -> PushWindowSheet(null, {}) {}
                        1 -> PushWindowSheet(SkillPushWindow(22 * 60, 7 * 60), {}) {}
                        else -> EditCardSheet(card, { card }, { saved = it; Result.success(Unit) }) {}
                    }
                }
            }
        }
        listOf("window-allday", "window-night", "card-edit").forEachIndexed { index, label ->
            compose.runOnIdle { page = index }
            compose.waitForIdle()
            if (label == "card-edit" && size == "small") {
                compose.onNodeWithText("保存").performScrollTo().assertIsDisplayed()
            }
            capture(File(dir, "$size-$label.png"))
        }
        compose.onNodeWithText("保存").performScrollTo().performClick()
        compose.waitForIdle()
        Assert.assertEquals(card.values["points"]?.items, saved?.get("points")?.items)
        Assert.assertFalse("原话引用不进编辑", saved!!.containsKey("quotes"))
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
