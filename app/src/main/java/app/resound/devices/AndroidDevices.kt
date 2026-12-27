package app.resound.devices

import app.resound.diagnostics.FailureNotes

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import app.resound.ResoundApp
import app.resound.AppGraph
import app.resound.importer.deviceImport
import app.resound.importer.AndroidAudioImporter
import app.resound.importer.ImportFingerprint
import app.resound.importer.audioFingerprint
import app.resound.devices.driver.SettingValue
import app.resound.devices.driver.LocalFileNetworkPhase
import app.resound.backup.AndroidBackupRepository
import app.resound.update.UpdateDiagnostics
import app.resound.devices.android.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

internal class AndroidPairedDeviceStore(private val prefs: SharedPreferences) : PairedDeviceStore {
    override fun read(): List<RememberedDevice> = runCatching {
        val rows = JSONArray(prefs.getString("paired", "[]"))
        (0 until rows.length()).map { rows.getJSONObject(it) }.map { row ->
            RememberedDevice(row.getString("address"), row.getString("cardId"), row.getString("name"),
                if (row.has("gapStart")) row.getLong("gapStart") else null,
                if (row.has("clockOffset")) row.getLong("clockOffset") else null)
        }.filter { BluetoothAdapter.checkBluetoothAddress(it.address) }.distinctBy { it.address }
    }.onFailure {
        FailureNotes.record("devices/AndroidDevices.kt:28", it)
    }.getOrDefault(emptyList())
    override fun write(devices: List<RememberedDevice>) {
        val rows = JSONArray()
        devices.forEach { rows.put(JSONObject().put("address", it.address).put("cardId", it.cardId).put("name", it.name)
            .put("gapStart", it.gapStart).put("clockOffset", it.clockOffset)) }
        check(prefs.edit().putString("paired", rows.toString()).commit()) { "设备设置保存失败" }
    }
}

@SuppressLint("MissingPermission")
internal class AndroidDeviceBond(private val context: Context) {
    private val adapter get() = context.getSystemService(BluetoothManager::class.java)?.adapter
    private fun permission(scan: Boolean) {
        val permissions = if (Build.VERSION.SDK_INT >= 31) listOfNotNull(Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN.takeIf { scan }) else if (scan) listOf(Manifest.permission.ACCESS_FINE_LOCATION) else emptyList()
        if (permissions.any { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED })
            throw SecurityException("缺少蓝牙权限")
    }
    suspend fun pair(address: String, bond: Boolean) {
        permission(false)
        if (!bond) return
        val device = requireNotNull(adapter?.takeIf { it.isEnabled }).getRemoteDevice(address)
        if (device.bondState == BluetoothDevice.BOND_BONDED) return
        if (device.bondState != BluetoothDevice.BOND_BONDING) check(device.createBond()) { "系统拒绝配对" }
        withTimeout(30_000) {
            do { delay(250) } while (device.bondState == BluetoothDevice.BOND_BONDING)
            check(device.bondState == BluetoothDevice.BOND_BONDED) { "系统配对未完成" }
        }
    }
}

/** 唯一扫描入口和连接工厂均来自平台容器，实时录音改由 DeviceHub 持有连接。 */
internal fun createDevices(app: ResoundApp, cards: DeviceCards): DeviceInputs {
    val platform = AndroidDevicePlatform(app, app.scope)
    AppGraph.devicePlatform = platform
    val syncs = mutableMapOf<String, DeviceSync>()
    val plugins = emptyList<FileSourcePlugin>()
    val ingest = deviceImport(app, app.database, AppGraph.importer as AndroidAudioImporter)
    val registered = DriverCatalog.registered()
    val archives = DeviceArchiveRepository(app,app.database,platform.clock,
        backup = { if (AppGraph.isBackupReady) AppGraph.backup as? AndroidBackupRepository else null },
        encode = DriverCatalog::encode, importArchive = { record,source ->
            val file = DeviceFile(record.fileId,"完整归档",record.archiveBytes,record.startedAtMillis,record.durationMillis,FileFormat.valueOf(record.archiveFormat))
            val start = record.startedAtMillis ?: record.firstSeenClosedAtMillis-record.durationMillis
            ingest(source,file,DeviceSlice(0,record.durationMillis,start),"archive-restore-${record.id}-${java.util.UUID.randomUUID()}")
        })
    val transferDetails = MutableStateFlow<Map<String,DeviceSyncDetail>>(emptyMap())
    fun detail(address: String, value: DeviceSyncDetail) {
        val previous = transferDetails.value[address]
        if (previous?.phase != value.phase || previous.receivedBytes == 0L && value.receivedBytes > 0 ||
            (previous?.receivedBytes ?: 0L)/262144 != value.receivedBytes/262144)
            android.util.Log.i("ResoundDeviceTransfer","phase=${value.phase} received=${value.receivedBytes} total=${value.totalBytes}")
        transferDetails.update { it + (address to value) }
    }
    val paired = AndroidPairedDeviceStore(app.getSharedPreferences("devices", Context.MODE_PRIVATE))
    val routes = BleRoutes(registered, paired, platform.repository, platform.clock::monotonicMillis, platform.bluetooth::results)
    return DeviceInputs(cards, paired, platform.repository, { address, card ->
        val peer = routes.resolve(address, card.id)
        platform.connector(peer) { card.link.mtu }.connect(address)
    }, platform.toolbox, platform.clock, platform.extras, routes::scan,
        AndroidDeviceBond(app)::pair, AndroidDevicePlatform::legacyIdentity, app.scope, plugins,
        onLinked = { row, card, link, start, end, offset, progress ->
            val sync = syncs.getOrPut(row.address) { DeviceSync(row.address, File(app.filesDir, "device-sync/downloads"),
                app.database, plugins, ingest, elapsedMillis = platform.clock::monotonicMillis,
                onDetail = { detail(row.address,it) }) }
            coroutineScope {
                val observer = launch { sync.progress.collect(progress) }
                try { sync.onLinked(card, link, start, end, offset) }
                finally { observer.cancelAndJoin(); progress(null) }
            }
        }, report = { address, stats ->
            val label = MessageDigest.getInstance("SHA-256").digest(address.toByteArray()).take(6).joinToString("") { "%02x".format(it) }
            UpdateDiagnostics.record(app,
                "device_link 设备 $label 收包=${stats.received} 丢包=${stats.lost} 校验失败=${stats.crcFailures} 解码失败=${stats.decodeFailures}")
        }, registered = registered, extrasFor = platform::extrasFor, transferDetails = transferDetails,
        fileNetworkStates = platform.fileNetworkStates,archives = archives,
        scheduleManual = { address,ids,quiet -> DeviceSyncScheduler.enqueue(app,address,ids,quiet) },
        cancelManual = { address -> DeviceSyncScheduler.cancel(app,address) },
        synced = { address,files -> syncedFiles(app.database.deviceSync().rows(address),files) },
        onDriverLinked = { row, connection, link, manual, selectedIds, progress ->
            val auto = connection.settings?.schema()?.firstOrNull { it.key == "autoSync" }?.value as? SettingValue.Bool
            if (manual || auto?.value != false) {
                val files = connection.files
                val registration = registered.first { it.driver.meta.id == row.cardId }
                if (files != null && files.caps.sequential) {
                    app.segmentFiles.awaitReady()
                    var at = 0; var expected: Int? = null
                    val failed = DeviceOneByOneSync(row.address,row.cardId,files,app.database,archives::allowsSource,
                        position = { position,total -> at = position; expected = total }) { adapter,file ->
                        DeviceSync(row.address,File(app.filesDir,"device-sync/downloads"),app.database,listOf(adapter),ingest,
                            elapsedMillis = platform.clock::monotonicMillis,
                            onDetail = { if (it.phase !in setOf(DeviceSyncPhase.Waiting,DeviceSyncPhase.Listing,DeviceSyncPhase.Completed))
                                detail(row.address,it.copy(position = at,expected = expected)) },
                            mayImportSource = archives::allowsSource)
                            .importSelected(registration.transport.copy(filePlugin = adapter.id),link,row.clockOffset,setOf(file.id))
                    }.also { detail(row.address,DeviceSyncDetail(DeviceSyncPhase.Listing)) }.run()
                    detail(row.address,DeviceSyncDetail(if (failed == 0) DeviceSyncPhase.Completed else DeviceSyncPhase.Failed,doneTasks = at-failed))
                    check(failed == 0) { "有录音没能导入，设备里还留着" }
                } else if (files != null) {
                    val adapter = DriverFileAdapter(row.cardId, files)
                    // 有起点的设备（卡里可能存着几百小时旧录音）只自动取起点以后的，加上用户挑过、还没传完的
                    val from = files.autoFrom()
                    val unfinished = if (from == null) emptySet() else app.database.deviceSync().rows(row.address).filter { !it.imported }.map { it.fileId }.toSet()
                    val listed = filesToSync(adapter.list(link),selectedIds,from,unfinished)
                    val wanted = selectedIds ?: if (from == null) null else listed.map { it.id }.toSet()
                    if (wanted != null && listed.isEmpty() && registration.autoSync) {
                        detail(row.address,DeviceSyncDetail(DeviceSyncPhase.Completed)); return@DeviceInputs
                    }
                    val selection = platform.repository.selections().first { it.platformHandle == row.address }
                    val storeKey = selection.deviceId?.let { "id:${it.value}" } ?: "handle:${row.address}"
                    val driverStore = platform.repository.store(selection.driverId,storeKey)
                    app.segmentFiles.awaitReady()
                    if (registration.liveInput) for (file in listed) {
                        // 卡内转码的 WAV 时间轴未校准，无法确认和实时裸帧一一对应时，保留整份。
                        if (registration.separateLiveAndFiles && file.format != FileFormat.Opus) continue
                        val covered = adapter.original(file).liveCovered + recoverDriverCoverage(app.database,File(app.filesDir,"segment-spool"),file,driverStore)
                        seedLiveCoverage(app.database,row.address,file,covered)
                    }
                    val card = registration.transport.copy(filePlugin = adapter.id)
                    val sync = DeviceSync(row.address,File(app.filesDir,"device-sync/downloads"),app.database,listOf(adapter),
                        ingest = { source,file,slice,key ->
                            val converted = File(app.cacheDir,"device-import-$key.ogg")
                            try {
                                if (DriverCatalog.encode(row.cardId,source,converted)) {
                                    ingest(converted,file.copy(format=FileFormat.Ogg,bytes=converted.length()),slice,key)
                                    if (slice.from == 0L && slice.to == file.durationMillis)
                                        app.database.folderImports().remember(ImportFingerprint(audioFingerprint(source),System.currentTimeMillis()))
                                } else ingest(source,file,slice,key)
                            } finally { converted.delete() }
                        },newestFirst=connection.policy.newestFirst,elapsedMillis=platform.clock::monotonicMillis,
                        onDetail = { detail(row.address,if (!registration.autoSync || it.tasks == 0) it
                            else it.copy(position = (it.doneTasks+1).coerceAtMost(it.tasks),expected = it.tasks)) },
                        onVerifiedSource = { file,source,hash -> if (registration.archive) archives.archive(row.cardId,connection.identity.id.value,row.address,file,source,hash) },
                        onImportedSource = { file -> archives.refreshImports(connection.identity.id.value,file.id) },
                        needsArchive = { file -> registration.archive && archives.needsArchive(connection.identity.id.value,file) },
                        mayImportSource = archives::allowsSource)
                    coroutineScope {
                        val observer = launch { sync.progress.collect(progress) }
                        try {
                            if (wanted == null) sync.importAll(card,link,row.clockOffset)
                            else sync.importSelected(card,link,row.clockOffset,wanted)
                            check(app.database.deviceSync().rows(row.address).none { !it.imported &&
                                (wanted == null || it.fileId in wanted) }) { "设备文件尚未完成导入" }
                            if (registration.archive && platform.fileNetworkStates.value[row.address]?.phase != LocalFileNetworkPhase.Transferring)
                                archives.cleanup(connection,selectedIds = selectedIds?.let { ids -> archives.records.value.filter {
                                    it.deviceIdentity == connection.identity.id.value && it.fileId in ids }.map { it.id }.toSet() })
                        }
                        finally { observer.cancelAndJoin(); progress(null) }
                    }
                }
            }
        })
}
