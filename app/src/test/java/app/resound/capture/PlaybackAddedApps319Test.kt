package app.resound.capture

import android.app.Application
import app.resound.transcribe.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 加进“按 App 单独设置”的 App，哪怕还跟默认，返回再进、重启都要在；移除才消失 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class PlaybackAddedApps319Test {
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("added319", 0)
    private fun open() = playbackSettings(prefs, installedAt = 0)

    @Test fun addedAppsSurviveReopenUntilRemoved() {
        open().apply {
            setDefault(PlaybackMode.NoRecord)
            setApp("example.follow", PlaybackOverride.Default)
            setApp("example.own", PlaybackOverride.Transcribe)
        }
        val again = open()
        assertEquals(mapOf("example.follow" to PlaybackOverride.Default, "example.own" to PlaybackOverride.Transcribe), again.preferences.value.apps)
        // 跟默认的跟着默认档走
        assertEquals(PlaybackOverride.NoRecord, again.preferences.value.rule("example.follow"))
        again.setDefault(PlaybackMode.Digest)
        assertEquals(PlaybackOverride.Digest, open().preferences.value.rule("example.follow"))
        again.setApp("example.own", PlaybackOverride.Default)
        assertTrue("example.own" in open().preferences.value.apps)
        again.removeApp("example.follow")
        assertEquals(setOf("example.own"), open().preferences.value.apps.keys)
    }
}
