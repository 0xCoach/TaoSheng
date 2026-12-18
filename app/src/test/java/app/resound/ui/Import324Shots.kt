package app.resound.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.resound.importer.*
import app.resound.transcribe.*
import app.resound.ui.importer.*
import app.resound.ui.theme.*
import app.resound.ui.transcript.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import java.io.File

/** 324：导入的录音标明来源、估算时间要提醒、导入过的要提醒、同一次导入的各段排在一起 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w393dp-h900dp-xxhdpi")
class Import324Shots {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val at = 1_797_000_000_000L
    private val warning = "文件里没有录制时间，这是估的，请确认"

    @After fun clear() { PlayerNav.openImport = null }

    private fun seg(id: Long, start: Long, origin: Long?, name: String? = null) = SegmentTranscript(id, at + start, at + start + 60_000,
        TranscriptStatus.Done, listOf(TranscriptLine(id, at + start, at + start + 5_000, "合成句$id", "1", segmentId = id)), audioAvailable = true,
        importRecordId = origin, importName = name)

    @Test fun oneImportStaysTogether() {
        val day = listOf(seg(5, 500, null), seg(4, 400, 9), seg(3, 300, null), seg(2, 200, 9), seg(1, 100, 8))
        assertEquals(listOf(5L, 4L, 2L, 3L, 1L), importsTogether(day).map { it.segmentId })
        assertEquals(listOf(5L, 3L), importsTogether(day.filter { it.importRecordId == null }).map { it.segmentId })
    }

    @Test fun warnsOnlyWhileTimeIsStillTheGuess() {
        val info = ImportInfo("微信语音通话.m4a", 720_000, at, startEstimated = true)
        var opened = 0L
        show {
            PendingImportCard(PendingImport("a", info, existingRecordId = 7, alreadyImported = true), at, false, {}, { _, _ -> }, {}) { opened = it }
            PendingImportCard(PendingImport("b", info.copy(displayName = "改过时间.m4a")), at - 3_600_000, true, {}, { _, _ -> }, {}) {}
        }
        shoot("pending")
        compose.onAllNodesWithText(warning).assertCountEquals(1)
        compose.onNodeWithText("看原来的").performClick()
        assertEquals(7L, opened)
        compose.onNodeWithText("用这个时间").assertExists()
    }

    /** 卡 336：读不到时间就写“时间未知”，点开能选，滚轮只是起点 */
    @Test fun unknownTimeAsksToPick() {
        val info = ImportInfo("20261217_150010.123+0800_in.oga", 320_000, null)
        var picked: Long? = null
        show {
            PendingImportCard(PendingImport("u", info), null, false, {}, { _, _ -> }, {}) {}
            PendingImportCard(PendingImport("v", info.copy(displayName = "展开选时间.oga")), null, true, {}, { t, _ -> picked = t }, {}) {}
        }
        shoot("unknown")
        compose.onAllNodesWithText("时间未知").assertCountEquals(2)
        compose.onAllNodesWithText(warning).assertCountEquals(0)
        assertNull(picked)
        compose.onNodeWithText("用这个时间").performClick()
        assertNotNull(picked)
    }

    @Test fun recordTimeAndSourceLabel() {
        val r = ImportRecord(7, "微信语音通话.m4a", ImportKind.Call, at, at + 720_000, ImportRecordStatus.Done, null, null, listOf(1), false, startEstimated = true)
        show {
            StartTimeRow(r)
            StartTimeRow(r.copy(id = 8, startEstimated = false, status = ImportRecordStatus.Transcribing))
            SegmentCard(seg(1, 0, 7, "微信语音通话.m4a"), Modifier, false, {})
            SegmentCard(seg(2, 90_000, null), Modifier, false, {})
        }
        shoot("record")
        compose.onNodeWithText("文件里没有录制时间，这是按保存时间估的").assertExists()
        compose.onNodeWithText("处理完再改时间").assertExists()
        compose.onNodeWithText("导入 · 微信语音通话").performClick()
        assertEquals(7L, PlayerNav.openImport)
    }

    @Test fun oneImportIsOneThing() {
        val r = ImportRecord(7, "周会录音.m4a", ImportKind.Normal, at, at + 3_600_000, ImportRecordStatus.Done, null, null, listOf(1), false)
        val event = app.resound.digest.MemoryEvent(1, at, at + 3_600_000, "会议", "讨论排期和预算", "确定下周提交方案，预算维持不变。",
            emptyList(), emptyList(), null, null, null, false, emptyList())
        show {
            ImportLine(r, listOf(event)) {}
            ImportLine(r.copy(id = 8), listOf(event, event.copy(id = 2))) {}
            ImportLine(r.copy(id = 9, status = ImportRecordStatus.Summarizing, error = "整理未完成，网络断开"), emptyList()) {}
        }
        shoot("one")
        compose.onNodeWithText("2 件事", substring = true).assertExists()
        compose.onNodeWithText("1 件事", substring = true).assertDoesNotExist()
        compose.onNodeWithText("导入的录音").assertExists()
        compose.onNodeWithText("稍后自动重试", substring = true).assertExists()
    }

    private fun show(content: @Composable ColumnScope.() -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent { ResoundTheme(ThemeMode.Light) { Column(Modifier.fillMaxSize().background(Rs.colors.background).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp), content = content) } }
        compose.mainClock.advanceTimeBy(1000)
    }
    private fun shoot(name: String) {
        val bitmap = compose.runOnUiThread { val root = compose.activity.window.decorView
            Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888).also { root.draw(android.graphics.Canvas(it)) } }
        File("build/screenshots/324/$name.png").apply { parentFile!!.mkdirs() }.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
