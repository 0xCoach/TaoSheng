package app.resound.capture

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class BackgroundTraceTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun recoveryLinksLastSampleAndAlertOnlyOnce() {
        ShadowBuild.setManufacturer("OnePlus")
        BackgroundTrace.heartbeat(app, CaptureState.MicBusy, false)
        BackgroundTrace.alert(app, 200)
        BackgroundTrace.started(app, 300, 100, "notification")
        val row = BackgroundTrace.dump(app)
        assertTrue(row.contains("途径=notification 上次心跳=100 收音=MicBusy 亮屏=false"))
        assertTrue(row.contains("最近守护提醒请求=200"))
        BackgroundTrace.started(app, 500, 400, "private-input")
        val latest = BackgroundTrace.dump(app).trim().lines().last()
        assertTrue(latest.contains("途径=unknown") && latest.contains("状态未知") && latest.contains("无记录"))
        assertFalse(latest.contains("private-input"))
    }

    @Test fun honorReportsInspectionSeparatelyFromNotificationRequest() {
        ShadowBuild.setManufacturer("HONOR")
        val start = System.currentTimeMillis()
        BackgroundTrace.inspected(app, false)
        BackgroundTrace.started(app, start + 1000, start, "foreground-recovery")
        val row = BackgroundTrace.dump(app)
        assertTrue(row.contains("服务在运行=false") && row.contains("最近守护提醒请求=无记录"))
        assertTrue(row.contains("手动启动管理"))
    }

    @Test fun boundedAndOnlyForTargetVendors() {
        ShadowBuild.setManufacturer("OPPO")
        repeat(12) { BackgroundTrace.started(app, 100L + it, 90, "controller") }
        assertEquals(8, BackgroundTrace.dump(app).lines().count { it.startsWith("服务重启=") })
        ShadowBuild.setManufacturer("Xiaomi")
        app.getSharedPreferences("setup", 0).edit().putBoolean("powerkeeper", true).putBoolean("lock", true).apply()
        BackgroundTrace.started(app, 300, 200, "foreground-recovery")
        val latest = BackgroundTrace.dump(app).trim().lines().last()
        assertTrue(latest.contains("途径=foreground-recovery") && latest.contains("确认无限制=true") && latest.contains("锁定=true"))
        ShadowBuild.setManufacturer("Google")
        assertEquals("", BackgroundTrace.dump(app))
    }
}
