package app.resound.devices

import android.app.Application
import android.content.Context
import app.resound.devices.android.*
import app.resound.devices.driver.*
import app.resound.devices.hub.*
import app.resound.diagnostics.FailureNotes
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 卡 366：配对后马上真连一次；连不上写清原因，搜不到、配对失败也有说法 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], manifest = Config.NONE, application = Application::class)
class DeviceConnect366Test {
    private val address = "AA:BB:CC:DD:EE:FF"

    private class Driver(val openError: () -> Exception?, val listError: () -> Exception?) : DeviceDriver {
        var opens = 0; var lists = 0
        override val meta = DriverMeta("test-driver", DriverTier.Plugin, Stability.Trial, LocalizedText("测试豆"))
        override fun match(ad: Advertisement) = MatchConfidence.Certain
        override suspend fun open(session: DriverSession): DriverConnection {
            opens++; openError()?.let { throw it }
            return object : DriverConnection {
                override val identity = DeviceIdentity(DeviceId("id"), IdScope.PlatformLocal, firmware = listOf(PartVersion(1, "03.66")))
                override val capabilities = setOf(Capability.Files)
                override val live: LiveAudio? = null
                override val files: DeviceFiles = object : DeviceFiles {
                    override val caps = app.resound.devices.driver.FileCaps(false, false, false, null, Reclaim.Never)
                    override suspend fun list(): List<RecordingFile> { lists++; listError()?.let { throw it }; return emptyList() }
                    override fun read(file: RecordingFile, fromOffset: Long) = emptyFlow<ByteArray>()
                    override suspend fun confirm(file: RecordingFile, checksum: ByteArray?) {}
                    override suspend fun delete(file: RecordingFile) {}
                }
                override val status = MutableStateFlow(DeviceStatusModel(recording = RecordingState.Stopped))
                override val controls = object : DeviceControls { override suspend fun refresh() {} }
                override val settings: DeviceSettings? = null
                override val policy = DriverPolicy()
                override val binding: DeviceBinding? = null
                override val closed = MutableSharedFlow<DeviceException>()
                override suspend fun close() {}
            }
        }
    }
    private class Link : HubLink, GattLink {
        override val gatt get() = this
        override val disconnected = MutableSharedFlow<DeviceException>()
        override fun maxWriteLength(withResponse: Boolean) = 200
        override suspend fun read(service: String, characteristic: String) = byteArrayOf()
        override suspend fun write(service: String, characteristic: String, bytes: ByteArray, withResponse: Boolean) {}
        override fun notifications(service: String, characteristic: String) = emptyFlow<ByteArray>()
        override suspend fun close() {}
    }

    private fun TestScope.inputs(openError: () -> Exception? = { null }, listError: () -> Exception? = { null },
        connect: () -> HubLink = { Link() }, bond: suspend () -> Unit = {}, ads: Flow<Advertisement>? = null): Pair<DeviceInputs, Driver> {
        FailureNotes.install { }
        var rows = emptyList<RememberedDevice>()
        val driver = Driver(openError, listError)
        val cards = object : DeviceCards {
            override val cards = MutableStateFlow<List<InstalledCard>>(emptyList())
            override fun parse(json: String): Result<DeviceCard> = Result.failure(UnsupportedOperationException())
            override fun setEnabled(cardId: String, enabled: Boolean) {}
        }
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("connect-366", Context.MODE_PRIVATE).apply { edit().clear().commit() }
        val clock = object : ClockPort {
            override fun nowEpochMillis() = testScheduler.currentTime
            override fun monotonicMillis() = testScheduler.currentTime
            override fun zoneOffsetMinutes() = 0
        }
        return DeviceInputs(cards, object : PairedDeviceStore {
            override fun read() = rows
            override fun write(devices: List<RememberedDevice>) { rows = devices }
        }, AndroidHubRepository(prefs), { _, _ -> connect() }, object : Toolbox {
            override val crypto: CryptoPort get() = error("unused")
            override fun opusDecoder(sampleRate: Int, channels: Int): OpusDecoder = error("unused")
        }, clock, object : PlatformExtras {}, { ads ?: flow { emit(Advertisement(address, "录音豆", emptySet(), emptyMap(), -50)); awaitCancellation() } },
            { _, _ -> bond() }, { DeviceIdentity(DeviceId("id"), IdScope.PlatformLocal) }, backgroundScope,
            registered = listOf(RegisteredDriver(driver, DeviceCard("test-driver", "test", 1, "0", CardStatus.Trial, Transport.Ble, CardMatch())))) to driver
    }
    private fun TestScope.pair(target: DeviceInputs) { target.startScan(); runCurrent(); target.pair(target.found.value.single()) }

    @Test fun pairingConnectsOnceAndSaysItWorks() = runTest {
        val (target, driver) = inputs()
        pair(target); advanceTimeBy(1_000)
        assertEquals(setOf(address), target.checkedDevices.value)
        assertEquals(1, driver.opens); assertEquals(1, driver.lists)
        assertNull(target.devices.value.single().lastError)
        assertEquals(DeviceStatus.Disconnected, target.devices.value.single().status)
        assertTrue(target.pairingDevices.value.isEmpty())
    }
    @Test fun refusedFileListExplainsFirmwareAndLeavesATrace() = runTest {
        val (target, _) = inputs(listError = { IllegalArgumentException("refused") })
        pair(target); advanceTimeBy(1_000)
        assertTrue(target.checkedDevices.value.isEmpty())
        assertEquals("配对了，但还用不了：" + ErrorCode.ProtocolError.text() + "（固件 03.66）", target.devices.value.single().lastError)
        val notes = FailureNotes.dump()
        assertTrue(notes.contains("devices/connect:test-driver ProtocolError"))
        assertFalse(notes.contains(address))
    }
    @Test fun definiteRefusalStopsRetryingAtOnce() = runTest {
        val (target, driver) = inputs(openError = { DeviceException(ErrorCode.VendorError) })
        pair(target); advanceTimeBy(1_000)
        assertEquals(1, driver.opens)
        assertTrue(target.devices.value.single().lastError!!.contains(ErrorCode.VendorError.text()))
    }
    @Test fun droppedConnectionIsRetriedWithinTheTimeLimit() = runTest {
        var tries = 0
        val (target, _) = inputs(connect = { if (++tries == 1) throw DeviceException(ErrorCode.Disconnected) else Link() })
        pair(target); advanceTimeBy(5_000)
        assertEquals(2, tries); assertEquals(setOf(address), target.checkedDevices.value)
        assertNull(target.devices.value.single().lastError)
    }
    @Test fun failedPairingCanBeTriedAgain() = runTest {
        var fail = true
        val (target, _) = inputs(bond = { if (fail) error("bond") })
        pair(target); runCurrent()
        assertTrue(target.pairingDevices.value.isEmpty()); assertTrue(target.devices.value.isEmpty())
        assertTrue(target.lastError.value!!.startsWith("配对失败"))
        fail = false
        target.pair(target.found.value.single()); advanceTimeBy(1_000)
        assertNull(target.lastError.value); assertEquals(setOf(address), target.checkedDevices.value)
    }
    @Test fun emptySearchSaysWhatToDo() = runTest {
        val (target, _) = inputs(ads = flow { awaitCancellation() })
        target.startScan(); advanceTimeBy(29_000); assertNull(target.lastError.value)
        advanceTimeBy(2_000); assertTrue(target.lastError.value!!.startsWith("没搜到支持的设备"))
    }
}
