package app.resound.ui.transcript

import android.app.Application
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.AppGraph
import app.resound.data.CaptureDatabase
import app.resound.recordings.PackRestoreState
import app.resound.recordings.RecordingPackRestore
import app.resound.ui.theme.ResoundTheme
import app.resound.ui.theme.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [35], qualifiers = "w393dp-h852dp-xhdpi")
class RecordingRestoreSheetTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun oldRecordingsHaveASelectableExportRangeEvenWithoutRecentAudio() {
        val today = java.time.LocalDate.of(2027, 1, 2)
        val past = today.minusYears(2)
        val choice = recordingPresets(listOf(past), today).single().second
        assertEquals(past, choice.from)
        assertEquals(today, choice.to)
    }

    @Test fun explainsRestoreOrderAndOpensDocumentPickerBeforeAnyWrite() {
        val context = compose.activity.applicationContext
        val db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java).setDriver(AndroidSQLiteDriver()).build()
        val previous = AppGraph.recordingRestore
        val job = SupervisorJob()
        try {
            val restore = RecordingPackRestore(context, db, CoroutineScope(job + Dispatchers.IO), { block -> block(emptySet()) })
            AppGraph.recordingRestore = restore
            compose.setContent {
                ResoundTheme(ThemeMode.Light) {
                    RecordingRestoreEntry { summary, open -> SettingLine("恢复原声", summary, first = true, onClick = open) }
                }
            }
            compose.onNodeWithText("恢复原声").performClick()
            compose.onNodeWithText("先恢复数据备份", substring = true).assertIsDisplayed()
            compose.onNodeWithText("选择录音包").performClick()
            val intent = shadowOf(compose.activity).nextStartedActivity
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
            assertTrue(intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES).orEmpty().contains("application/zip"))
            assertEquals(PackRestoreState.Idle, restore.state.value)
        } finally {
            AppGraph.recordingRestore = previous
            runBlocking { job.cancelAndJoin() }
            db.close()
        }
    }
}
