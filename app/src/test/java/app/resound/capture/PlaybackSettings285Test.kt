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
        assertEquals(PlaybackMode.Digest, playbackSettings(prefs, 0L).preferences.value.mode)
        prefs.edit().putString("playbackMode", "Transcribe").commit()
        assertEquals(PlaybackMode.Transcribe, playbackSettings(prefs, 0L).preferences.value.mode)
        prefs.edit().remove("playbackMode").putBoolean("skipPlayback", true).commit()
        assertEquals(PlaybackMode.Skip, playbackSettings(prefs, 0L).preferences.value.mode)
    }

    /** 0.8.5：0.8.3 起新装、拿到默认“不录”的改成照常记录；更早装、自己选了“不录”的保留；只迁移一次 */
    @Test fun noRecordDefaultMovesToDigestOnlyForInstallsThatGotItAsDefault() {
        prefs.edit().putString("playbackMode", "NoRecord").commit()
        assertEquals(PlaybackMode.NoRecord, playbackSettings(prefs, NO_RECORD_DEFAULT_SINCE - 1).preferences.value.mode)
        prefs.edit().clear().putString("playbackMode", "NoRecord").putString("playbackApp.a", "NoRecord").commit()
        val moved = playbackSettings(prefs, NO_RECORD_DEFAULT_SINCE).preferences.value
        assertEquals(PlaybackMode.Digest, moved.mode)
        assertEquals(PlaybackOverride.NoRecord, moved.rule("a"))
        assertEquals("Digest", prefs.getString("playbackMode", null))
        // 迁移后用户再选“不录”，以后不再被改回
        playbackSettings(prefs, NO_RECORD_DEFAULT_SINCE).setDefault(PlaybackMode.NoRecord)
        assertEquals(PlaybackMode.NoRecord, playbackSettings(prefs, NO_RECORD_DEFAULT_SINCE).preferences.value.mode)
        prefs.edit().clear().putString("playbackMode", "Skip").commit()
        assertEquals(PlaybackMode.Skip, playbackSettings(prefs, NO_RECORD_DEFAULT_SINCE).preferences.value.mode)
    }

    @Test fun oldAndUnknownChoicesReadSafely() {
        prefs.edit().putString("playbackMode", "Skip").putString("playbackApp.a", "Future").commit()
        assertEquals(PlaybackOverride.Skip, playbackSettings(prefs, 0L).preferences.value.rule("a"))
        prefs.edit().putString("playbackMode", "Future").putString("playbackApp.b", "Transcribe").commit()
        val restored = playbackSettings(prefs, 0L).preferences.value
        assertEquals(PlaybackMode.Digest, restored.mode)
        assertEquals(PlaybackOverride.Digest, restored.rule("a"))
        assertEquals(PlaybackOverride.Transcribe, restored.rule("b"))
    }

    @Test fun preFourChoiceBackupRestoresItsChoiceOverAFreshInstall() {
        prefs.edit().putBoolean("includePlaybackDigest", true).commit()
        BackupSettings.capture(context, context.cacheDir)
        prefs.edit().clear().commit()
        assertEquals(PlaybackMode.Digest, playbackSettings(prefs, 0L).preferences.value.mode)
        prefs.edit().clear().commit()
        BackupSettings.apply(context, context.cacheDir)
        assertEquals(PlaybackMode.Digest, playbackSettings(prefs, 0L).preferences.value.mode)
    }

    @Test fun noRecordBackupRoundTripsAndOldReadersSeeKnownNames() {
        val settings = playbackSettings(prefs, 0L)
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
        assertEquals(settings.preferences.value, playbackSettings(prefs, 0L).preferences.value)

        old.getJSONObject("playbackMode").put("playbackChoice", "Future")
        old.getJSONObject("playbackApp.a").put("playbackChoice", "Future")
        archive.writeText(json.toString())
        BackupSettings.apply(context, dir)
        val future = playbackSettings(prefs, 0L).preferences.value
        assertEquals(PlaybackMode.Digest, future.mode)
        assertEquals(PlaybackOverride.Digest, future.rule("a"))
        assertEquals(PlaybackOverride.Skip, future.rule("b"))
    }
}
