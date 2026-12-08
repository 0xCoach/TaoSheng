package app.resound.capture

import android.app.AppOpsManager
import android.app.Application
import android.app.KeyguardManager
import android.app.usage.UsageEvents.Event.ACTIVITY_PAUSED
import android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED
import android.app.usage.UsageStatsManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.os.PowerManager
import android.os.Process
import app.resound.audio.PlaybackConfigSnapshot
import app.resound.audio.PlaybackSource
import app.resound.audio.PlaybackSourceKind
import app.resound.audio.PlaybackState
import app.resound.screentime.AndroidScreenEventSource
import app.resound.screentime.ForegroundPlaybackSource
import app.resound.screentime.NamedAppSession
import app.resound.screentime.ScreenTimeResult
import app.resound.transcribe.PlaybackOverride
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class PlaybackApps292Test {
    private val context get() = RuntimeEnvironment.getApplication()
    private val now = 1_800_000_000_000L

    @Test fun launchableAppsAreDeduplicatedAndUseScreenTimeOnlyWithPermission() = runBlocking {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val packages = shadowOf(context.packageManager)
        fun add(pkg: String, label: String, vararg activities: String) {
            val info = ApplicationInfo().apply { packageName = pkg; nonLocalizedLabel = label; enabled = true }
            packages.installPackage(PackageInfo().apply { packageName = pkg; applicationInfo = info })
            activities.forEach { activity ->
                packages.addResolveInfoForIntent(launcher, ResolveInfo().apply {
                    activityInfo = ActivityInfo().apply { packageName = pkg; name = activity; applicationInfo = info }
                })
            }
        }
        add("example.a", "Zed", "One")
        add("example.b", "Alpha", "Two", "Three")
        val repository = PlaybackAppRepository(context, AndroidScreenEventSource(context), { from, until ->
            assertEquals(now - 14 * 24 * 60 * 60_000L, from)
            assertEquals(now, until)
            ScreenTimeResult(true, listOf(NamedAppSession("example.a", "Zed", now - 1_000, now)), now, emptyList())
        }, { now })
        suspend fun exampleApps() = repository.launchableApps().filter { it.pkg.startsWith("example.") }
        allowUsage(false)
        assertEquals(listOf(PlaybackApp("example.b", "Alpha"), PlaybackApp("example.a", "Zed")), exampleApps())
        allowUsage(true)
        assertEquals(listOf("example.a", "example.b"), exampleApps().map { it.pkg })
    }

    @Test fun foregroundFallbackFollowsSwitchAndLosesAccessImmediately() = runBlocking {
        val events = shadowOf(context.getSystemService(UsageStatsManager::class.java))
        val source = ForegroundPlaybackSource(context, AndroidScreenEventSource(context), emptySet())
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        shadowOf(context.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
        allowUsage(true)
        events.addEvent("example.video", now - 10, ACTIVITY_RESUMED)
        assertEquals("example.video", source.current(now))
        events.addEvent("example.shop", now + 100, ACTIVITY_RESUMED)
        events.addEvent("example.video", now + 200, ACTIVITY_PAUSED)
        assertEquals("example.shop", source.current(now + 250))
        allowUsage(false)
        assertNull(source.current(now + 500))
    }

    @Test fun historyExpiresAndDiagnosticsDeduplicateButRecordPause() = runBlocking {
        val repository = PlaybackAppRepository(context, AndroidScreenEventSource(context), { _, _ ->
            ScreenTimeResult.DISABLED
        }, { now })
        repository.record("example.expired", now - 14 * 24 * 60 * 60_000L - 1, true)
        repository.record("example.video", now - 1, true)
        assertEquals(listOf(PlaybackApp("example.video", "example.video")), repository.recentSpeakerApps())
        repository.forget(now - 1, now)
        assertTrue(repository.recentSpeakerApps().isEmpty())

        val diagnostics = PlaybackDiagnostics(context)
        val source = PlaybackSource("example.video", PlaybackSourceKind.Foreground)
        val observation = PlaybackObservation(PlaybackState(true, true), true, true, false,
            listOf(PlaybackConfigSnapshot(1, 2)))
        diagnostics.record(now, observation, source, PlaybackOverride.NoRecord, false)
        diagnostics.record(now + 1, observation, source, PlaybackOverride.NoRecord, false)
        diagnostics.record(now + 2, observation, source, PlaybackOverride.NoRecord, true)
        val rows = PlaybackDiagnostics(context).dump().lines()
        assertEquals(2, rows.size)
        assertTrue(rows.last().contains("usage=1/route=2"))
        assertTrue(rows.last().contains("App=example.video 途径=Foreground 档位=NoRecord 外放暂停=true"))
    }

    private fun allowUsage(allowed: Boolean) {
        shadowOf(context.getSystemService(AppOpsManager::class.java)).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName,
            if (allowed) AppOpsManager.MODE_ALLOWED else AppOpsManager.MODE_IGNORED,
        )
    }
}
