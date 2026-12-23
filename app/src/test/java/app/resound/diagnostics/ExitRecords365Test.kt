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
    private fun exit(at: Long, reason: Int, process: String = context.packageName, description: String = "") {
        Shadows.shadowOf(context.getSystemService(ActivityManager::class.java)).addApplicationExitInfo(
            ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder().setProcessName(process).setPid(1).setTimestamp(at)
                .setReason(reason).setImportance(125).setDescription(description).build())
    }

    @Test fun keepsMainProcessExitsOnceAcrossRestarts() {
        exit(1_000, ApplicationExitInfo.REASON_USER_REQUESTED, description = "clean\n by  system")
        exit(2_000, ApplicationExitInfo.REASON_LOW_MEMORY, process = context.packageName + ":local_asr")
        ExitRecords(context).collect()
        exit(3_000, ApplicationExitInfo.REASON_SIGNALED)
        val lines = ExitRecords(context).dump().lines()
        assertEquals(listOf(1_000L, 3_000L), lines.map { it.substringBefore(' ').toLong() })
        assertTrue(lines[0].contains("用户强行停止或划掉(10)") && lines[0].endsWith("说明=clean by system"))
        assertEquals(lines, ExitRecords(context).dump().lines())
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
