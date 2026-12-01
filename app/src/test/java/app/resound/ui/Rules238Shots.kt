package app.resound.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import app.resound.digest.*
import app.resound.ui.preview.FakeMemoryRepository
import app.resound.ui.skills.RulesEditor
import app.resound.ui.theme.*
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import java.io.File

/** 238：我的整理规则页；关键信息详情也有删除 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35])
class Rules238Shots {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    @Test @Config(qualifiers = "w393dp-h852dp-xhdpi") fun normal() = shoot("normal")
    @Test @Config(qualifiers = "w320dp-h568dp-xhdpi") fun small() = shoot("small")
    @Test @Config(qualifiers = "w393dp-h852dp-xhdpi") fun dark() = shoot("dark")

    private fun shoot(size: String) {
        val dir = File("build/screenshots/238").apply { mkdirs() }
        var saved = "客户约的回电、回消息都算待办"
        val memory = object : MemoryRepository by FakeMemoryRepository() {
            var deleted = emptyList<Long>()
            override fun deleteItem(id: Long) { deleted = deleted + id }
        }
        val fact = MemoryItem(9907, 1, "关键信息", null, "王总说他们公司年会定在 1 月 18 日", null, null, null, ItemStatus.Pending, null)
        val fact2 = fact.copy(id = 9908, content = "李老师说期末考试在 1 月 10 日")
        val selection = app.resound.ui.items.TodoSelection()
        var page by mutableIntStateOf(0)
        compose.setContent {
            ResoundTheme(if (size == "dark") ThemeMode.Dark else ThemeMode.Light) {
                key(page) {
                    if (page == 2) androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.background(Rs.colors.background).padding(16.dp)) {
                        CompositionLocalProvider(app.resound.ui.items.LocalTodoSelection provides selection) {
                            if (selection.rows.isNotEmpty()) app.resound.ui.items.SelectionHeader(selection, memory, androidx.compose.ui.Modifier.fillMaxWidth())
                            app.resound.ui.items.ItemRow(fact, false, {}) {}
                            app.resound.ui.items.ItemRow(fact2, false, {}) {}
                        }
                    } else if (page == 0) androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.background(Rs.colors.background)) {
                        RulesEditor(saved, 0.dp) { saved = it; true }
                    } else app.resound.ui.today.ItemSheet(fact, memory, null) {}
                }
            }
        }
        compose.onNodeWithText("+ 别人说的关键信息、知识不用记，只记和我有关的").performScrollTo().performClick()
        compose.onNodeWithText("保存").performScrollTo().performClick()
        compose.runOnIdle { Assert.assertEquals("客户约的回电、回消息都算待办\n别人说的关键信息、知识不用记，只记和我有关的", saved) }
        compose.onNodeWithText("保存").performScrollTo()
        capture(File(dir, "$size-rules.png"))
        compose.runOnIdle { page = 1 }
        compose.waitForIdle()
        compose.onNodeWithText("删除").performScrollTo().performClick()
        capture(File(dir, "$size-fact-delete.png"))
        // 真删会关面板；Robolectric 关底部面板会崩，这里只确认关键信息也出了删除并能进入确认
        compose.onNodeWithText("确认删除").assertExists()
        compose.runOnIdle { page = 2 }
        compose.waitForIdle()
        compose.onNodeWithText(fact.content).performTouchInput { longClick() }
        compose.onNodeWithText(fact2.content).performClick()
        compose.onNodeWithText("删除").performClick()
        capture(File(dir, "$size-multi-delete.png"))
        compose.onNodeWithText("确认删除 2 条").performClick()
        compose.runOnIdle { Assert.assertEquals(setOf(9907L, 9908L), memory.deleted.toSet()); Assert.assertTrue(selection.rows.isEmpty()) }
    }

    private fun capture(file: File) {
        val bitmap = compose.runOnUiThread {
            val root = compose.activity.window.decorView
            val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val manager = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
            val windows = manager.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(manager) as List<*>
            for (view in windows.filterIsInstance<View>()) {
                val xy = IntArray(2); view.getLocationOnScreen(xy)
                canvas.save(); canvas.translate(xy[0].toFloat(), xy[1].toFloat()); view.draw(canvas); canvas.restore()
            }
            bitmap
        }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
