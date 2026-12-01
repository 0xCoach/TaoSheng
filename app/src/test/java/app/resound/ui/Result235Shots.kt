package app.resound.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import app.resound.ui.today.EventSheet
import kotlinx.coroutines.flow.flowOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.resound.digest.*
import app.resound.ui.items.*
import app.resound.ui.preview.FakeMemoryRepository
import app.resound.ui.theme.*
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35])
class Result235Shots {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    @Test @Config(qualifiers = "w393dp-h852dp-xhdpi") fun normal() = shoot("normal")
    @Test @Config(qualifiers = "w320dp-h568dp-xhdpi") fun small() = shoot("small")
    @Test @Config(qualifiers = "w393dp-h852dp-xhdpi") fun dark() = shoot("dark")

    private fun shoot(size: String) {
        val dir = File("build/screenshots/235").apply { mkdirs() }
        val memory = FakeMemoryRepository()
        val todo = MemoryItem(1, 1, "待办", null, "确认下周的会议时间", null, null, "林青", ItemStatus.Pending, null)
        val event = MemoryEvent(1, 0, 60000, "会议", "确认下周的会议时间", "周五前提交会议纪要。",
            emptyList(), listOf("林青"), null, null, null, false, listOf(todo), transcriptEditedAt = 100)
        val preview = object : MemoryRepository by memory {
            override fun events(date: kotlinx.datetime.LocalDate) = flowOf(listOf(event))
        }
        val selection = TodoSelection()
        var page by mutableIntStateOf(0)
        compose.setContent {
            ResoundTheme(if (size == "dark") ThemeMode.Dark else ThemeMode.Light) {
                key(page) {
                    when (page) {
                        0 -> EditItemSheet(todo, memory) {}
                        1 -> EditItemSheet(todo.copy(category = "关键信息", content = "周五前提交会议纪要"), memory) {}
                        2 -> RenamePersonSheet("林青", true, { _, _ -> }) {}
                        3 -> MergeTodoSheet(todo.content, 2, {}) {}
                        4 -> EventSheet(event, preview) {}
                        else -> CompositionLocalProvider(LocalTodoSelection provides selection) {
                            Column(Modifier.fillMaxSize().background(Rs.colors.background).padding(16.dp)) {
                                ItemRow(todo, false, {}) {}
                                ItemRow(todo.copy(id = 2, content = "和林青核对会议时间"), false, {}) {}
                            }
                        }
                    }
                }
            }
        }
        listOf("todo", "item", "person", "merge", "event", "select").forEachIndexed { index, label ->
            compose.runOnIdle { page = index }
            compose.waitForIdle()
            if (label == "select") {
                compose.onNodeWithText(todo.content).performTouchInput { longClick() }
                compose.onNodeWithText("和林青核对会议时间").performClick()
                compose.runOnIdle { Assert.assertEquals(setOf(1L, 2L), selection.rows.keys) }
            }
            if (size == "small" && label == "todo") compose.onNodeWithText("保存").performScrollTo().assertIsDisplayed()
            val bitmap = compose.runOnUiThread {
                val root = compose.activity.window.decorView
                val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                val manager = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
                val windows = manager.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(manager) as List<*>
                for (view in windows.filterIsInstance<View>()) {
                    val xy = IntArray(2)
                    view.getLocationOnScreen(xy)
                    canvas.save()
                    canvas.translate(xy[0].toFloat(), xy[1].toFloat())
                    view.draw(canvas)
                    canvas.restore()
                }
                bitmap
            }
            File(dir, "$size-$label.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}
