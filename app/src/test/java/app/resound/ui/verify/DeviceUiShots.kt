package app.resound.ui.verify

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.resound.audio.*
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.ui.unit.dp
import app.resound.devices.DeviceState
import app.resound.devices.DeviceStatus
import app.resound.devices.driver.*
import app.resound.ui.theme.ResoundTheme
import app.resound.ui.theme.Rs
import app.resound.ui.theme.RsType
import app.resound.ui.theme.ThemeMode
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 卡 144 设备详情截图（人工看效果，不做像素比对）。SCREEN_SHOTS=目录 时才画 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "w393dp-h1500dp-xhdpi")
class DeviceUiShots {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test fun detail() {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        val now = System.currentTimeMillis()
        val meta = DriverMeta("demo", DriverTier.Plugin, Stability.Trial, LocalizedText("示例录音豆 X1"), maintainer = "someone")
        val status = DeviceStatusModel(listOf(
            BatteryPart(1, percent = 73, charging = false, readAtMillis = now - 60_000),
            BatteryPart(2, percent = 50, charging = true, readAtMillis = now - 6 * 60_000)),
            StorageInfo(32L shl 30, 12L shl 30, null), RecordingState.Recording)
        val info = LiveInfo(setOf(Capability.Battery, Capability.Storage, Capability.Record, Capability.AndroidOnlyLight, Capability.Files, Capability.Settings),
            listOf(LightMode(0, LightKind.Default, LocalizedText("默认")), LightMode(1, LightKind.Off, LocalizedText("关闭")), LightMode(0x80, LightKind.Preset, LocalizedText("暖橙常亮"))),
            0, listOf(
                SettingItem("autoSync", SettingKind.Switch, LocalizedText("连上后自动补传"), SettingValue.Bool(true)),
                SettingItem("autoStart", SettingKind.Switch, LocalizedText("开始收音时让设备也开始录"), SettingValue.Bool(false)),
                SettingItem("noise", SettingKind.Choice, LocalizedText("降噪"), SettingValue.Choice(1),
                    options = listOf(SettingOption(0, LocalizedText("关")), SettingOption(1, LocalizedText("会议")), SettingOption(2, LocalizedText("户外")))),
                SettingItem("fw", SettingKind.ReadOnly, LocalizedText("充电盒固件"), SettingValue.Text("1.2.2"))), status)
        val d = DeviceState("AA:BB", "我的录音豆", "demo", DeviceStatus.Live, battery = 73)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            ResoundTheme(ThemeMode.Light) {
                Column(Modifier.fillMaxSize().background(Rs.colors.card).verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(d.name, style = RsType.title, color = Rs.colors.text)
                    Text(deviceSubtitle(d, meta), style = RsType.subhead, color = Rs.colors.textSecondary)
                    Spacer(Modifier.height(10.dp))
                    DeviceDetailBody(d, null, meta, {}, status, info)
                }
            }
        }
        save(dir, "设备详情")
    }

    /** 卡 366：试连失败的原因要能在列表里看全 */
    @Test fun list() {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        val devices = object : app.resound.devices.Devices {
            override val devices = kotlinx.coroutines.flow.MutableStateFlow(listOf(DeviceState("AA", "录音豆", "d3200", DeviceStatus.Disconnected,
                lastError = "配对了，但还用不了：设备回的数据看不懂，可能是固件不兼容（固件 03.66）")))
            override val found = kotlinx.coroutines.flow.MutableStateFlow(listOf(app.resound.devices.FoundDevice("BB", "另一台录音豆", "d3200", true, -50)))
            override fun startScan() {}
            override fun stopScan() {}
            override fun pair(device: app.resound.devices.FoundDevice) {}
            override fun forget(address: String) {}
        }
        val cards = object : app.resound.devices.DeviceCards {
            override val cards = kotlinx.coroutines.flow.MutableStateFlow(emptyList<app.resound.devices.InstalledCard>())
            override fun parse(json: String): Result<app.resound.devices.DeviceCard> = Result.failure(UnsupportedOperationException())
            override fun setEnabled(cardId: String, enabled: Boolean) {}
        }
        compose.mainClock.autoAdvance = false
        compose.setContent {
            ResoundTheme(ThemeMode.Light) {
                Column(Modifier.fillMaxSize().background(Rs.colors.background).padding(16.dp)) {
                    DeviceSection(devices, cards, kotlinx.coroutines.flow.MutableStateFlow("没搜到支持的设备。把设备从充电盒取出、靠近手机；如果它正连着官方 App 或别的手机，先断开再搜。"))
                }
            }
        }
        save(dir, "设备列表")
    }

    /** 卡 373：按键绑定的每一步 */
    @Test fun bindSteps() {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        val guide = app.resound.devices.android.DriverCatalog.registered().first { it.driver.meta.bindingGuide != null }.driver.meta.bindingGuide!!
        val step = androidx.compose.runtime.mutableStateOf<app.resound.devices.android.BindStep>(app.resound.devices.android.BindStep.Connecting)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            ResoundTheme(ThemeMode.Light) {
                Column(Modifier.fillMaxSize().background(Rs.colors.card).padding(20.dp)) {
                    Text("连接 DayoTag 1A2B", style = RsType.title, color = Rs.colors.text)
                    DeviceBindBody(guide, step.value, {}, {})
                }
            }
        }
        save(dir, "连接1-正在连接")
        for ((name, next) in listOf("连接2-按键" to app.resound.devices.android.BindStep.Press(System.currentTimeMillis() + 30_000),
            "连接3-还绑着别的App" to app.resound.devices.android.BindStep.Release, "连接4-完成" to app.resound.devices.android.BindStep.Done,
            "连接5-没按到" to app.resound.devices.android.BindStep.Failed("没等到按键，再试一次"))) {
            compose.runOnUiThread { step.value = next }
            save(dir, name)
        }
    }

    /** 卡 373：只同步录音的设备在列表里的几种状态 */
    @Test fun filesOnlyRows() {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        val id = app.resound.devices.android.DriverCatalog.registered().first { !it.liveInput }.driver.meta.id
        val d = DeviceState("AA", "DayoTag V2 1A2B", id, DeviceStatus.Disconnected)
        val detail = app.resound.devices.DeviceSyncDetail(app.resound.devices.DeviceSyncPhase.Downloading, position = 3, expected = 12)
        val meta = app.resound.devices.android.DriverCatalog.registered().first { !it.liveInput }.driver.meta
        val status = DeviceStatusModel(listOf(BatteryPart(1, percent = 64, charging = false, readAtMillis = System.currentTimeMillis() - 60_000)))
        compose.mainClock.autoAdvance = false
        compose.setContent {
            ResoundTheme(ThemeMode.Light) {
                Column(Modifier.fillMaxSize().background(Rs.colors.card).padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PairedRow(d, status, null, false, fileDeviceLine(d, false, false, false, null)) {}
                    PairedRow(d, status, null, false, fileDeviceLine(d, false, false, true, detail)) {}
                    PairedRow(d, status, null, false, fileDeviceLine(d, true, false, false, null)) {}
                    PairedRow(d, status, null, false, fileDeviceLine(d, false, true, false, null)) {}
                    Spacer(Modifier.height(12.dp))
                    DeviceSyncDetailView(detail.copy(currentName = "12.24.09.opus", receivedBytes = 3_000_000, totalBytes = 7_000_000), true)
                    Spacer(Modifier.height(12.dp))
                    DeviceDetailBody(d, null, meta, {}, status, null)
                }
            }
        }
        save(dir, "只同步录音的设备")
    }

    @Test fun manageDisconnectedHeadset() {
        val dir = System.getenv("SCREEN_SHOTS")?.let { File(it).also { path -> path.mkdirs() } }
        val old = InputDevice("Bluetooth:示例耳机:AA:BB:CC:DD:EE:01", "示例耳机", InputKind.BluetoothCall, true)
        val current = old.copy(key = "Bluetooth:示例耳机:AA:BB:CC:DD:EE:02")
        val inputs = object : InputDevices {
            override val choice = MutableStateFlow<InputChoice>(InputChoice.Auto().learn(listOf(old, current)))
            override val devices = MutableStateFlow(listOf(InputDevices.PHONE, current))
            override val status = MutableStateFlow(InputStatus(InputDevices.PHONE, null))
            override fun choose(choice: InputChoice) { this.choice.value = choice }
        }
        compose.setContent {
            ResoundTheme(ThemeMode.Light) {
                Column(Modifier.fillMaxSize().background(Rs.colors.card).padding(16.dp)) { InputSection(inputs) }
            }
        }
        compose.onNodeWithText("管理").performClick()
        dir?.let { save(it, "管理录音输入") }
        compose.onNodeWithText("移除").performClick()
        compose.onNodeWithText("取消").performClick()
        compose.onNodeWithText("移除").performClick()
        compose.onNodeWithText("确认移除").performClick()
        compose.waitForIdle()
        org.junit.Assert.assertEquals(InputChoice.Auto().learn(listOf(current)), inputs.choice.value)
        compose.onNodeWithText("管理").assertDoesNotExist()
    }

    /** 卡 374：能挑以前录音的录音卡 */
    @Test fun recorderCard() {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        val meta = app.resound.devices.android.DriverCatalog.registered().first { it.liveInput && it.autoSync && it.pickFiles }.driver.meta
        val d = DeviceState("AA", "SoniCloud 录音卡 CB08", meta.id, DeviceStatus.Disconnected)
        val status = DeviceStatusModel(listOf(BatteryPart(1, percent = 88, charging = false, readAtMillis = System.currentTimeMillis() - 60_000)), StorageInfo(32L shl 30, 27L shl 30), RecordingState.Stopped)
        val info = LiveInfo(setOf(Capability.Battery, Capability.Storage, Capability.Files), emptyList(), null, emptyList(), status)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            ResoundTheme(ThemeMode.Light) {
                Column(Modifier.fillMaxSize().background(Rs.colors.card).padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PairedRow(d, status, null, true, fileDeviceLine(d, false, false, false, null)) {}
                    PairedRow(d, status, null, true, fileDeviceLine(d, false, false, true, app.resound.devices.DeviceSyncDetail(app.resound.devices.DeviceSyncPhase.Downloading, position = 2, expected = 6), linked = true)) {}
                    DeviceDetailBody(d, null, meta, {}, status, info)
                }
            }
        }
        save(dir, "录音卡")
    }

    @Test fun recorderFiles() {
        val dir = File(System.getenv("SCREEN_SHOTS") ?: return).also { it.mkdirs() }
        val now = java.time.LocalDateTime.of(2026, 12, 24, 15, 30).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val files = listOf(1L to 45L, 5L to 118L, 26L to 9L, 50L to 73L).mapIndexed { i, (hours, minutes) ->
            RecordingFile("n$i", FileState.Complete, minutes * 120_000, AudioFileFormat.Opus20, DeviceTime(now - hours * 3_600_000), minutes * 60_000) }
        val list = DeviceFileList(files, setOf("n0", "n1", "n2"), true)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            ResoundTheme(ThemeMode.Light) {
                Column(Modifier.fillMaxSize().background(Rs.colors.card).padding(20.dp), verticalArrangement = Arrangement.spacedBy(28.dp)) {
                    DeviceFilesBody(list, setOf("n1", "n3")) {}
                    DeviceDeleteWarning(listOf(files[1], files[3]), list.synced, 7)
                }
            }
        }
        save(dir, "录音卡文件")
    }

    private fun save(dir: File, name: String) {
        repeat(4) { compose.mainClock.advanceTimeBy(400); org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle() }
        val bitmap = compose.runOnUiThread {
            val view = compose.activity.window.decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(android.graphics.Canvas(it)) }
        }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
