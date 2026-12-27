package app.resound.devices

import android.app.Application
import android.content.Context
import app.resound.devices.android.*
import app.resound.devices.driver.Advertisement
import app.resound.devices.driver.DeviceException
import app.resound.devices.hub.DriverSelection
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], manifest = Config.NONE, application = Application::class)
class BleRoutesTest {
    private val drivers = DriverCatalog.registered()
    private val driver = drivers.single { it.discovery != null }
    private val id = driver.driver.meta.id
    private val service = requireNotNull(driver.discovery).service
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("routes", Context.MODE_PRIVATE)
    private val repository = AndroidHubRepository(prefs)
    private val paired = AndroidPairedDeviceStore(prefs)
    private val old = "AA:BB:CC:DD:EE:01"
    private val fresh = "AA:BB:CC:DD:EE:02"
    private fun ad(address: String, suffix: Byte = 1, available: Boolean = true) = BleScan(Advertisement(address, "同名", setOf(service),
        mapOf(0x2211 to byteArrayOf(3,4,5,suffix)), -50), available)
    private var broadcasts = listOf(ad(old))
    private var scans = 0
    private fun routes() = BleRoutes(drivers, paired, repository, { 0L }) {
        scans++
        broadcasts.asFlow()
    }
    private fun remember() {
        paired.write(listOf(RememberedDevice(old, id, "同名", 42)))
        repository.save(DriverSelection(old, id))
    }

    @Test fun failedFirstConnectionKeepsIndexAcrossAddressChange() = runTest {
        val first = routes()
        first.scan().toList()
        remember()
        assertEquals(old, first.resolve(old, id)?.ad?.platformHandle)
        assertEquals(1, scans)
        broadcasts = listOf(ad(fresh))
        val restarted = routes()
        assertEquals(old, restarted.scan().single().platformHandle)
        assertEquals(fresh, restarted.resolve(old, id)?.ad?.platformHandle)
        assertEquals(42L, paired.read().single().gapStart)
    }

    @Test fun retrySkipsSameNameAndAcceptsLegacyAddress() = runTest {
        remember()
        repository.store(id,"handle:$old").putString("classicAddress", "11:22:03:04:05:01")
        broadcasts = listOf(ad("AA:BB:CC:DD:EE:03",2), ad(fresh))
        val route = routes()
        assertEquals(fresh, route.resolve(old, id)?.ad?.platformHandle)
        broadcasts = emptyList()
        assertNull(route.resolve(old, id))
        assertEquals(2, scans)
    }

    @Test fun waitsForConnectableBroadcastAtSameAddress() = runTest {
        remember()
        broadcasts = listOf(ad(old, available = false), ad(old))
        val route = routes()
        assertEquals(old, route.scan().single().platformHandle)
        assertTrue(requireNotNull(route.resolve(old, id)).connectable)
        broadcasts = listOf(ad(old, available = false))
        assertTrue(runCatching { route.resolve(old, id) }.exceptionOrNull() is DeviceException)
    }

    @Test fun conflictOnOldAddressCannotFallBackToThatDevice() = runTest {
        remember()
        val route = routes()
        route.resolve(old, id)
        broadcasts = listOf(ad(old,2))
        assertTrue(runCatching { route.resolve(old, id) }.exceptionOrNull() is DeviceException)
    }
}
