package app.resound.devices.android

import app.resound.devices.driver.*
import app.resound.diagnostics.FailureNotes
import app.resound.devices.hub.HubRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withTimeoutOrNull

internal data class BleScan(val ad: Advertisement, val connectable: Boolean, val device: android.bluetooth.BluetoothDevice? = null)
internal class BleDiscovery(val service: String, val legacyKey: String, val identity: (Advertisement) -> String?)

/** 配对地址是录音、断点和选择的索引。只有建立物理连接时才换成新广播地址。 */
internal class BleRoutes(
    registered: List<RegisteredDriver>,
    private val paired: PairedDeviceStore,
    private val repository: HubRepository,
    private val now: () -> Long,
    private val search: (Set<String>) -> Flow<BleScan>,
) {
    private val drivers = registered.filter { it.discovery != null }.associateBy { it.driver.meta.id }
    private data class Peer(val result: BleScan, val time: Long)
    private val recent = linkedMapOf<Pair<String, String>, Peer>()

    private fun storage(id: String, handle: String): DriverStore {
        val selection = repository.selections().firstOrNull { it.driverId == id && it.platformHandle == handle }
        return repository.store(id, selection?.deviceId?.let { "id:${it.value}" } ?: "handle:$handle")
    }

    private fun DriverStore.saved(rule: BleDiscovery) = getString("broadcastIdentity") ?: getString(rule.legacyKey)

    fun scan() = flow {
        val handles = mutableMapOf<Pair<String, String>, String>()
        val known = paired.read().associateBy { it.address }
        for (row in known.values) {
            val rule = drivers[row.cardId]?.discovery ?: continue
            storage(row.cardId, row.address).saved(rule)?.let { handles.putIfAbsent(row.cardId to it, row.address) }
        }
        search(emptySet()).collect { result ->
            val ad = result.ad
            val driver = drivers.values.firstOrNull { it.discovery!!.service in ad.services }
            if (driver == null) { emit(ad); return@collect }
            val id = driver.driver.meta.id
            val key = driver.discovery!!.identity(ad)
            val handle = if (key == null || ad.platformHandle in known) ad.platformHandle
                else handles.getOrPut(id to key) { ad.platformHandle }
            synchronized(recent) {
                recent[id to handle] = Peer(result, now())
                if (recent.size > 100) recent.remove(recent.keys.first())
            }
            if (!result.connectable) return@collect
            emit(ad.copy(platformHandle = handle))
        }
    }

    suspend fun resolve(handle: String, id: String): BleScan? {
        val driver = drivers[id] ?: return null
        val rule = requireNotNull(driver.discovery)
        val store = storage(id, handle)
        val expected = store.saved(rule)
        val prior = repository.selections().firstOrNull { it.driverId == id && it.platformHandle == handle }?.deviceId?.value
        if (prior != store.getString("expectedDeviceId")) store.putString("expectedDeviceId", prior)
        var conflict = false
        var unavailable = false
        fun matches(result: BleScan): Boolean {
            val ad = result.ad
            val key = rule.identity(ad)
            if (expected != null && key != null && expected != key) {
                if (ad.platformHandle == handle) conflict = true
                return false
            }
            if (ad.platformHandle != handle && (expected == null || key != expected)) return false
            if (!result.connectable) unavailable = true
            return result.connectable
        }
        // 只消费一次，连接失败后重新扫描。不可连接的广播可以在原地址变为可连接。
        val cached = synchronized(recent) { recent.remove(id to handle) }
        val result = cached?.takeIf { now() - it.time in 0..30_000L }?.result?.takeIf(::matches) ?: try {
            withTimeoutOrNull(2_500) { search(setOf(rule.service)).firstOrNull { matches(it) } }
        } catch (e: CancellationException) { throw e }
        catch (_: DeviceException) { null } // 已配对的设备可能只授予了连接权限
        if (result == null) {
            if (conflict || unavailable) {
                FailureNotes.note("devices/scan:conflict=$conflict unavailable=$unavailable")
                throw DeviceException(ErrorCode.Disconnected)
            }
            return null
        }
        val ad = result.ad
        val key = rule.identity(ad)
        if (key != null && store.getString("broadcastIdentity") != key) store.putString("broadcastIdentity", key)
        driver.driver.match(ad.copy(platformHandle = handle))
        return result
    }
}
