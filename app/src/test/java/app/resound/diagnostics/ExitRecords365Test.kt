package app.resound.diagnostics

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import app.resound.capture.*
import app.resound.scheduling.BackgroundSystem
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class ExitRecords365Test {
    private val context get() = RuntimeEnvironment.getApplication()
    private fun exit(at: Long, reason: Int, process: String = context.packageName, description: String = "", summary: String = "", pid: Int = 1) {
        Shadows.shadowOf(context.getSystemService(ActivityManager::class.java)).addApplicationExitInfo(
            ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder().setProcessName(process).setPid(pid).setTimestamp(at)
                .setReason(reason).setImportance(125).setDescription(description).setProcessStateSummary(summary.toByteArray()).build())
    }

    @Test fun keepsMainProcessExitsOnceAcrossRestarts() {
        exit(1_000, ApplicationExitInfo.REASON_USER_REQUESTED, description = "clean\n by  system")
        exit(2_000, ApplicationExitInfo.REASON_LOW_MEMORY, process = context.packageName + ":local_asr")
        ExitRecords(context).collect()
        exit(3_000, ApplicationExitInfo.REASON_SIGNALED)
        val lines = ExitRecords(context).dump().lines()
        assertEquals(listOf(1_000L, 3_000L), lines.map { it.substringBefore(' ').toLong() })
        assertTrue(lines[0].contains("应用被停止或移除(10)") && lines[0].endsWith("说明=clean by system"))
        assertEquals(lines, ExitRecords(context).dump().lines())
    }

    @Test fun causeRequiresSameFreshActiveMainProcessHeartbeat() {
        val active = "fg=1 cap=1 state=Listening hb=1000 paused=false"
        exit(2_000, 10, description = "SwipeUpClean", summary = active)
        exit(3_000, 4, process = context.packageName + ":local_asr", summary = active)
        exit(4_000, 3, summary = active.replace("paused=false", "paused=true"))
        val records = ExitRecords(context)
        records.collect()
        assertEquals(CaptureExit.TaskCleanup, records.captureCause(1_000, 5_000))
        assertNull(records.captureCause(1_001, 5_000))
        assertNull(records.captureCause(1_000, 1_999))
        assertNull(CaptureExit.activeHeartbeat(active, 200_000))
    }

    @Test fun frozenHeartbeatOnlyMatchesExplicitSystemCleanupAndSameSession() {
        val active = "fg=1 cap=1 state=Recording hb=1000 paused=false"
        exit(1_100_000, 13, description = "iAwareF[SmartClean]", summary = active)
        val records = ExitRecords(context)
        records.collect()
        assertEquals(CaptureExit.SmartCleanup, records.captureCause(1_000, 1_200_000))
        assertNull(records.captureCause(1_001, 1_200_000))
        assertEquals(CaptureExit.SleepCleanup, CaptureExit.classify(10, "[FORCE STOP] iAwareF[PowerGenie sleep clean]"))
        assertNull(CaptureExit.activeHeartbeat(active, 1_100_000, CaptureExit.Stopped))
    }

    @Test fun localHeapFailureRequiresTheSamePidTimeAndCrashReason() {
        org.robolectric.shadows.ShadowProcess.setPid(5432)
        val pid = android.os.Process.myPid()
        val crashes = CrashRecords(context)
        crashes.record(Thread.currentThread(), OutOfMemoryError(), 20_000L)
        assertFalse(crashes.heapExhausted(pid + 1, 20_100L))
        assertFalse(crashes.heapExhausted(pid, 35_000L))
        val active = "fg=1 cap=1 state=Recording hb=19000 paused=false"
        exit(20_100, ApplicationExitInfo.REASON_CRASH, summary = active, pid = pid)
        val records = ExitRecords(context)
        records.collect()
        assertEquals(CaptureExit.HeapExhausted, records.captureCause(19_000, 21_000))
        assertTrue(records.dump().contains("应用内存耗尽"))
        assertEquals(CaptureExit.Memory, CaptureExit.classify(ApplicationExitInfo.REASON_LOW_MEMORY, null))
    }

    @Test fun recognizesOnlyDocumentedCleanupSignalsAndKnownFailures() {
        assertEquals(CaptureExit.SecurityCenter, CaptureExit.classify(10, "[FORCE STOP] by com.miui.securitycenter"))
        assertEquals(CaptureExit.VendorCleanup, CaptureExit.classify(13, "o-kill(4012)"))
        assertEquals(CaptureExit.Stopped, CaptureExit.classify(10, null))
        assertNull(CaptureExit.classify(13, "other"))
        assertEquals(CaptureExit.Crash, CaptureExit.classify(4, "SwipeUpClean"))
        assertEquals(CaptureExit.Memory, CaptureExit.classify(3, null))
    }

    @Test fun keepsOnlyRecentExits() {
        // 系统自己也有条数上限，分两次抄，验证本机这份也不会无限变长
        repeat(3) { round ->
            repeat(10) { exit(1_000L * (round * 10 + it + 1), ApplicationExitInfo.REASON_OTHER) }
            ExitRecords(context).collect()
        }
        val at = ExitRecords(context).dump().lines().map { it.substringBefore(' ').toLong() }
        assertEquals(ExitRecords.LIMIT, at.size)
        assertEquals(30_000L, at.last())
    }

    @Test fun vendorGuideOnlyForBrandsThatNeedIt() {
        assertEquals(PhoneVendor.Oppo, PhoneVendor.of("OnePlus"))
        assertEquals(PhoneVendor.Vivo, PhoneVendor.of("vivo"))
        val oppo = vendorSetupItems(PhoneVendor.Oppo, "涛声") { if (it == VENDOR_AUTOSTART) true else null }
        assertEquals(listOf<Boolean?>(null, true), oppo.map { it.done })
        assertEquals(2, vendorSetupItems(PhoneVendor.Vivo, "涛声") { null }.size)
        assertTrue(vendorSetupItems(PhoneVendor.Xiaomi, "涛声") { null }.isEmpty())
        assertTrue(keepAliveText(BackgroundSystem.Type.Android, PhoneVendor.Oppo).contains("完全后台行为"))
        assertTrue(keepAliveText(BackgroundSystem.Type.Container, PhoneVendor.Other).contains("卓易通"))
    }

    @Test fun guideRemembersManualConfirmation() {
        org.robolectric.shadows.ShadowBuild.setManufacturer("OPPO")
        val guide = AndroidSetupGuide(context)
        assertNull(guide.items().single { it.key == VENDOR_BACKGROUND }.done)
        guide.markDone(VENDOR_BACKGROUND)
        assertEquals(true, AndroidSetupGuide(context).items().single { it.key == VENDOR_BACKGROUND }.done)
        guide.open(VENDOR_BACKGROUND)
        assertEquals(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Shadows.shadowOf(context).nextStartedActivity.action)
    }
}
