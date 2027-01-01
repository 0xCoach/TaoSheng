package app.resound.capture

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.provider.Settings
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.data.CaptureDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], manifest = Config.NONE, application = Application::class)
class CaptureRecoveryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val manager get() = app.getSystemService(NotificationManager::class.java)

    @Test fun staleNoticeCannotOverridePauseQuietOrStop() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val db = Room.inMemoryDatabaseBuilder(app, CaptureDatabase::class.java).setDriver(AndroidSQLiteDriver()).build()
        try {
            val store = CaptureStore(app, db.capture())
            val controller = AndroidCaptureController(app, store)
            val schedule = AndroidQuietSchedule(store.prefs)
            store.prefs.edit().putBoolean("enabled", true).putBoolean("unclean", true)
                .putLong("manualPausedUntil", Long.MAX_VALUE).commit()
            controller.recoverInForeground(schedule, true)
            assertNull(shadowOf(app).nextStartedService)
            store.prefs.edit().putLong("manualPausedUntil", 0).commit()
            schedule.save(QuietRule("test", "停录", 0, 12 * 60))
            schedule.save(QuietRule("test2", "停录", 12 * 60, 0))
            controller.recoverInForeground(schedule, true)
            assertNull(shadowOf(app).nextStartedService)
            assertFalse(store.prefs.contains("quietSkipUntil"))
            schedule.delete("test"); schedule.delete("test2")
            controller.recoverInForeground(schedule, true)
            val started = shadowOf(app).nextStartedService
            assertEquals(CaptureService.START, started.action)
            assertEquals("recovery-notice", started.getStringExtra("route"))
            controller.stop()
            controller.recoverInForeground(schedule, true)
            assertNull(shadowOf(app).nextStartedService)
            assertFalse(store.prefs.getBoolean("unclean", true))
        } finally { db.close() }
    }

    @Test fun inactiveServiceCanRecoverEvenWithAStaleListeningScreen() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val db = Room.inMemoryDatabaseBuilder(app, CaptureDatabase::class.java).setDriver(AndroidSQLiteDriver()).build()
        try {
            val store = CaptureStore(app, db.capture())
            val controller = AndroidCaptureController(app, store)
            val schedule = AndroidQuietSchedule(store.prefs)
            store.prefs.edit().putBoolean("enabled", true).putBoolean("unclean", true).commit()
            controller.update(CaptureState.Listening)
            controller.recoverInForeground(schedule, false)
            assertEquals("foreground-recovery", shadowOf(app).nextStartedService.getStringExtra("route"))
        } finally { db.close() }
    }

    @Test fun twoMissingIntervalsRequireContinuouslyActivePhoneAndElapsedTime() {
        val guard = PhoneInputProgress()
        val minute = CaptureTuning.HEARTBEAT_MS
        fun check(t: Long, received: Long, processed: Long, state: CaptureState = CaptureState.Listening, phone: Boolean = true) =
            guard.stalled(phone, state, received, processed, t * minute)
        assertFalse(check(0, 3, 1))
        assertFalse(check(1, 3, 1))
        assertFalse(check(1, 3, 1)) // 同时到达的积压命令
        assertFalse(check(2, 3, 2)) // 处理仍在推进
        assertFalse(check(3, 3, 2))
        assertTrue(check(4, 3, 2)) // 曾经让麦丢弃的帧不会拦住真正的停滞
        repeat(4) {
            assertFalse(check(5L + it, 3, 3, CaptureState.MicBusy))
            assertFalse(check(5L + it, 3, 3, CaptureState.Paused))
            assertFalse(check(5L + it, 3, 3, phone = false))
        }
    }

    @Test fun timeoutCannotReopenTheMicWhileThePreviousInputIsFinishing() = kotlinx.coroutines.test.runTest {
        val guard = PhoneInputProgress()
        val input = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { withContext(NonCancellable) { delay(9_000) } }
        }
        assertFalse(guard.closeStalled(input))
        guard.reset()
        assertTrue(guard.waitingForClose)
        input.join()
        assertFalse(guard.waitingForClose)
    }

    @Test fun oneNoticePerInterruptionOpensActivityAndNewSessionCanAlertAgain() {
        val notifications = shadowOf(manager)
        CaptureNotifications.interrupted(app)
        val open = notifications.getNotification(CaptureNotifications.INTERRUPTED).contentIntent
        assertTrue(shadowOf(open).isActivity)
        assertEquals(CaptureNotifications.OPEN_RECOVERY, shadowOf(open).savedIntent.action)
        manager.cancel(CaptureNotifications.INTERRUPTED)
        CaptureNotifications.interrupted(app)
        assertNull(notifications.getNotification(CaptureNotifications.INTERRUPTED))
        CaptureNotifications.clearInterruption(app)
        CaptureNotifications.interrupted(app)
        assertNotNull(notifications.getNotification(CaptureNotifications.INTERRUPTED))
    }

    @Test fun disabledRecoveryChannelHasItsOwnSettingsLink() {
        manager.createNotificationChannel(NotificationChannel("interrupted", "需要恢复", NotificationManager.IMPORTANCE_NONE))
        val guide = AndroidSetupGuide(app)
        assertEquals(false, guide.items().single { it.key == "recovery" }.done)
        guide.open("recovery")
        val target = shadowOf(app).nextStartedActivity
        assertEquals(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS, target.action)
        assertEquals("interrupted", target.getStringExtra(Settings.EXTRA_CHANNEL_ID))
    }

    @Test fun rebootAndAlarmGrantRestoreOnePauseCheckWithoutOpeningTheMic() {
        val prefs = app.getSharedPreferences("capture", 0)
        val until = System.currentTimeMillis() + 30 * 60_000L
        prefs.edit().putBoolean("enabled", true).putLong("manualPausedUntil", until).apply()
        val alarms = shadowOf(app.getSystemService(android.app.AlarmManager::class.java))
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(false)
        CaptureResumeReceiver.restore(app, prefs)
        assertEquals(until, alarms.scheduledAlarms.single().triggerAtMs)
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        CaptureResumeReceiver.restore(app, prefs)
        val pending = alarms.scheduledAlarms.single().operation
        assertEquals(CaptureResumeReceiver::class.java.name, shadowOf(pending).savedIntent.component!!.className)
        assertNull(shadowOf(app).nextStartedService)
        CaptureResumeReceiver.cancel(app)
        prefs.edit().putBoolean("enabled", false).apply()
        CaptureResumeReceiver.restore(app, prefs)
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test fun earlyCheckAndPeriodicCheckHaveSeparateDeadlines() {
        assertFalse(CaptureWatchdog.overdue(1_000, 60_999, true))
        assertTrue(CaptureWatchdog.overdue(1_000, 61_000, true))
        assertFalse(CaptureWatchdog.overdue(1_000, 61_000, false))
        assertTrue(CaptureWatchdog.overdue(1_000, 181_000, false))
    }

    @Test fun liveButStuckServiceMustRespondOrShowWarning() = kotlinx.coroutines.test.runTest {
        var overdue = true
        assertFalse(CaptureWatchdog.needsAlert(true, true, { fail() }) { overdue })
        assertFalse(CaptureWatchdog.needsAlert(false, true, { overdue = false }) { overdue })
        assertTrue(CaptureWatchdog.needsAlert(false, true, {}) { true })
        assertTrue(CaptureWatchdog.needsAlert(true, false, { fail() }) { true })
        CaptureNotifications.interrupted(app, stalled = true)
        assertNotNull(shadowOf(manager).getNotification(CaptureNotifications.INTERRUPTED))
        CaptureNotifications.heartbeatRestored(app)
        assertNull(shadowOf(manager).getNotification(CaptureNotifications.INTERRUPTED))
    }

    @Test fun diagnosticsCannotAbortHeartbeatAndCancellationStillPropagates() {
        captureMaintenance("test/power") { throw IllegalStateException() }
        assertThrows(CancellationException::class.java) {
            captureMaintenance("test/power") { throw CancellationException() }
        }
    }
}
