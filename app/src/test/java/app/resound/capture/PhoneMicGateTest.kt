package app.resound.capture

import android.app.ActivityManager
import android.app.Application
import android.media.AudioManager
import android.provider.Settings
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], manifest = Config.NONE, application = Application::class)
class PhoneMicGateTest {
    @Test fun muteFinishesOnceThenWaitsWithoutRetriesAndUnmuteStartsOnce() = runTest {
        var muted: Boolean? = false
        val gate = PhoneMicGate { muted }
        val events = mutableListOf<String>()
        val job = launch {
            gate.run({ events += "wait" }) { resumed ->
                events += if (resumed) "resume" else "open"
                try { awaitCancellation() }
                finally { withContext(NonCancellable) { delay(10); events += "finish" } }
            }
        }
        runCurrent()
        muted = true; gate.refresh()
        advanceTimeBy(24 * 3_600_000L)
        assertEquals(listOf("open", "finish", "wait"), events)
        muted = null; gate.refresh(); runCurrent()
        assertEquals("wait", events.last())
        muted = false; repeat(3) { gate.refresh() }; runCurrent()
        assertEquals(listOf("open", "finish", "wait", "resume"), events)
        job.cancelAndJoin()
        gate.refresh(); runCurrent()
        assertEquals("finish", events.last())
    }

    @Test fun microphoneAlreadyOffDoesNotStartAndPauseCancelsPendingResume() = runTest {
        var muted = true
        val gate = PhoneMicGate { muted }
        var waiting = 0
        val job = launch { gate.run({ waiting++ }) { fail("不能启动录音") } }
        runCurrent()
        assertEquals(1, waiting)
        job.cancelAndJoin()
        muted = false; gate.refresh(); runCurrent()
    }

    @Test fun systemLimitsOverrideManualConfirmationAndUseCorrectSettings() {
        val app = RuntimeEnvironment.getApplication()
        val audio = app.getSystemService(AudioManager::class.java)
        val activity = shadowOf(app.getSystemService(ActivityManager::class.java))
        audio.isMicrophoneMute = true
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        assertNull(PhoneMicGate.read(audio))
        audio.mode = AudioManager.MODE_NORMAL
        activity.setBackgroundRestricted(true)
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val guide = AndroidSetupGuide(app)
        guide.markDone("powerkeeper")
        val blocked = guide.items().filter { it.done == false }.map { it.key }
        assertTrue(blocked.toString(), blocked.containsAll(listOf("system_mic", "restricted", "exact_alarm")))
        guide.open("exact_alarm")
        assertEquals(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, shadowOf(app).nextStartedActivity.action)
        guide.open("system_mic")
        assertEquals(Settings.ACTION_PRIVACY_SETTINGS, shadowOf(app).nextStartedActivity.action)
        audio.isMicrophoneMute = false
        activity.setBackgroundRestricted(false)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        assertFalse(guide.items().any { it.key in setOf("system_mic", "restricted", "exact_alarm") })
    }
}
