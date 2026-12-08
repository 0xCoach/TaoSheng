package app.resound.capture

import android.app.Application
import app.resound.backup.BackupSettings
import app.resound.transcribe.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class PlaybackSettings285Test {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("transcribe", 0)

    @Test fun freshDefaultDoesNotOverrideSavedDigestOrLegacyChoices() {
        assertEquals(PlaybackMode.NoRecord, playbackSettings(prefs).preferences.value.mode)
        prefs.edit().putString("playbackMode", "Digest").commit()
        assertEquals(PlaybackMode.Digest, playbackSettings(prefs).preferences.value.mode)
        prefs.edit().remove("playbackMode").putBoolean("skipPlayback", true).commit()
        assertEquals(PlaybackMode.Skip, playbackSettings(prefs).preferences.value.mode)
    }

    @Test fun oldAndUnknownChoicesReadSafely() {
        prefs.edit().putString("playbackMode", "Skip").putString("playbackApp.a", "Future").commit()
        assertEquals(PlaybackOverride.Skip, playbackSettings(prefs).preferences.value.rule("a"))
        prefs.edit().putString("playbackMode", "Future").putString("playbackApp.b", "Transcribe").commit()
        val restored = playbackSettings(prefs).preferences.value
        assertEquals(PlaybackMode.Digest, restored.mode)
        assertEquals(PlaybackOverride.Digest, restored.rule("a"))
        assertEquals(PlaybackOverride.Transcribe, restored.rule("b"))
    }

    @Test fun preFourChoiceBackupRestoresItsChoiceOverAFreshInstall() {
        prefs.edit().putBoolean("includePlaybackDigest", true).commit()
        BackupSettings.capture(context, context.cacheDir)
        prefs.edit().clear().commit()
        assertEquals(PlaybackMode.NoRecord, playbackSettings(prefs).preferences.value.mode)
        BackupSettings.apply(context, context.cacheDir)
        assertEquals(PlaybackMode.Digest, playbackSettings(prefs).preferences.value.mode)
    }

    @Test fun noRecordBackupRoundTripsAndOldReadersSeeKnownNames() {
        val settings = playbackSettings(prefs)
        settings.setDefault(PlaybackMode.NoRecord)
        settings.setApp("a", PlaybackOverride.NoRecord)
        settings.setApp("b", PlaybackOverride.Skip)
        val dir = context.cacheDir
        BackupSettings.capture(context, dir)
        val archive = File(dir, "settings.json")
        val json = JSONObject(archive.readText())
        val old = json.getJSONObject("transcribe")
        assertEquals("Digest", old.getJSONObject("playbackMode").getString("value"))
        assertEquals("Default", old.getJSONObject("playbackApp.a").getString("value"))
        prefs.edit().clear().commit()
        BackupSettings.apply(context, dir)
        assertEquals(settings.preferences.value, playbackSettings(prefs).preferences.value)

        old.getJSONObject("playbackMode").put("playbackChoice", "Future")
        old.getJSONObject("playbackApp.a").put("playbackChoice", "Future")
        archive.writeText(json.toString())
        BackupSettings.apply(context, dir)
        val future = playbackSettings(prefs).preferences.value
        assertEquals(PlaybackMode.Digest, future.mode)
        assertEquals(PlaybackOverride.Digest, future.rule("a"))
        assertEquals(PlaybackOverride.Skip, future.rule("b"))
    }
}
