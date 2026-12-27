package app.resound.devices.android

import app.resound.diagnostics.FailureNotes

import app.resound.devices.driver.DriverCatalog

import app.resound.audio.*
import app.resound.devices.*
import app.resound.devices.card.*
import app.resound.devices.driver.*
import app.resound.devices.hub.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.selects.select

/** 原配置行及字段不变；配对配置和中枢选择各司其职。 */
internal data class RememberedDevice(val address: String, val cardId: String, val name: String,
    val gapStart: Long? = null, val clockOffset: Long? = null)
internal interface PairedDeviceStore {
    fun read(): List<RememberedDevice>
    fun write(devices: List<RememberedDevice>)
}

/** 注册表由装配层提供；卡片只为旧蓝牙连接工厂提供链路参数。 */
internal data class RegisteredDriver(
    val driver: DeviceDriver,
    val transport: DeviceCard,
    /** 能当麦克风用；只存文件的设备为 false，不出现在“录音输入”里 */
    val liveInput: Boolean = true,
    /** 完整原声归档：只适合一次列全、文件时间连续的设备 */
    val archive: Boolean = true,
    /** 打开涛声时设备在附近就自动同步 */
    val autoSync: Boolean = false,
    /** 能一次列出全部录音，让用户自己挑以前的 */
    val pickFiles: Boolean = liveInput,
    /** 实时流和文件通道不能抢占同一连接。手动传文件期间沿用手机收音。 */
    val separateLiveAndFiles: Boolean = false,
    val discovery: BleDiscovery? = null,
)

/** 绑定走到哪一步；界面照着提示用户 */
internal sealed interface BindStep {
    data object Connecting : BindStep
    /** 还绑着别的 App，等用户解开 */
    data object Release : BindStep
    data class Press(val until: Long) : BindStep
    data object Done : BindStep
    data class Failed(val message: String) : BindStep
}
internal data class ManualSyncState(val running: Boolean, val pausing: Boolean = false, val message: String? = null,
                                    val errorCode: ErrorCode? = null)

/** 旧界面/AudioSource 到设备中枢的兼容层。仅指定设备且正在录音时建立中枢生命周期。 */
internal class DeviceInputs(
    private val cards: DeviceCards,
    private val store: PairedDeviceStore,
    private val repository: HubRepository,
    private val connector: suspend (String, DeviceCard) -> HubLink,
    private val toolbox: Toolbox,
    private val clock: ClockPort,
    private val extras: PlatformExtras,
    private val scan: () -> Flow<Advertisement>,
    private val bond: suspend (String, Boolean) -> Unit,
    private val identity: (String) -> DeviceIdentity,
    private val scope: CoroutineScope,
    private val plugins: List<FileSourcePlugin> = emptyList(),
    private val onLinked: suspend (RememberedDevice, DeviceCard, DeviceLink, Long?, Long?, Long?, (BackfillProgress?) -> Unit) -> Unit = { _, _, _, _, _, _, _ -> },
    private val report: (String, LinkDiagnostics) -> Unit = { _, _ -> },
    private val registered: List<RegisteredDriver> = emptyList(),
    private val extrasFor: (String, String) -> PlatformExtras = { _, _ -> extras },
    private val onDriverLinked: suspend (RememberedDevice, DriverConnection, DeviceLink, Boolean, Set<String>?, (BackfillProgress?) -> Unit) -> Unit = { _, _, _, _, _, _ -> },
    val transferDetails: StateFlow<Map<String, DeviceSyncDetail>> = MutableStateFlow(emptyMap()),
    val fileNetworkStates: StateFlow<Map<String,LocalFileNetworkStatus>> = MutableStateFlow(emptyMap()),
    val archives: DeviceArchiveRepository? = null,
    private val scheduleManual: ((String,Set<String>?,Boolean) -> Unit)? = null,
    private val cancelManual: (String) -> Unit = {},
    private val synced: suspend (String, List<RecordingFile>) -> Set<String> = { _, _ -> emptySet() },
) : Devices {
    private val savedLock = Mutex()
    private val remembered = MutableStateFlow(store.read())
    private val cachedStatus = MutableStateFlow(remembered.value.mapNotNull { row ->
        if (registered.none { it.driver.meta.id == row.cardId }) return@mapNotNull null
        val selection = repository.selections().firstOrNull { it.platformHandle == row.address && it.driverId == row.cardId }
            ?: return@mapNotNull null
        val key = selection.deviceId?.let { "id:${it.value}" } ?: "handle:${row.address}"
        repository.store(selection.driverId,key).getString("lastStatus")?.let(DeviceStatusCache::decode)?.let { row.address to it }
    }.toMap())
    /** 上次成功读取的状态；断开后保留原始读取时间供界面标记新鲜度。 */
    val lastDeviceStatus = cachedStatus.asStateFlow()
    private fun RememberedDevice.state() = DeviceState(address, name, cardId, DeviceStatus.Disconnected,
        battery = cachedStatus.value[address]?.batteries?.firstOrNull { it.part == 1 }?.percent,
        lastError = if (available(cardId, cards.cards.value)) null else "设备说明卡不可用")
    private fun available(id: String, cards: List<InstalledCard>) =
        registered.any { it.driver.meta.id == id } || cards.any { it.enabled && it.card.id == id }
    fun hasLiveInput(id: String, installed: List<InstalledCard>) =
        registered.any { it.driver.meta.id == id && it.liveInput } || installed.any { it.enabled && it.card.id == id && it.card.audio != null }
    private fun registration(address: String) = remembered.value.firstOrNull { it.address == address }
        ?.let { row -> registered.firstOrNull { it.driver.meta.id == row.cardId } }
    private val states = MutableStateFlow(remembered.value.map { it.state() })
    override val devices = states.asStateFlow()
    private val hubStates = MutableStateFlow<Map<String, HubDevice>>(emptyMap())
    val currentDeviceStates = hubStates.asStateFlow()
    private val experience = MutableStateFlow<Map<String, DeviceExperience>>(emptyMap())
    val deviceExperiences = experience.asStateFlow()
    private val discoveries = MutableStateFlow<List<FoundDevice>>(emptyList())
    override val found = discoveries.asStateFlow()
    private val discoveryTimes = MutableStateFlow<Map<String,Long>>(emptyMap())
    val discoverySeenAt = discoveryTimes.asStateFlow()
    private val error = MutableStateFlow<String?>(null)
    val lastError = error.asStateFlow()
    private data class ManualSyncEntry(val task: Job, val state: ManualSyncState)
    private val syncTasks = MutableStateFlow<Map<String, ManualSyncEntry>>(emptyMap())
    val manualSyncStates = syncTasks.map { rows -> rows.mapValues { it.value.state } }
        .stateIn(scope, SharingStarted.Eagerly, emptyMap())
    private val selected = MutableStateFlow<String?>(null)
    private val active = MutableStateFlow(false)
    private val fileSessions = MutableStateFlow<Set<String>>(emptySet())
    val preferredInput = combine(selected, active) { key, recording -> key.takeIf { recording } }
        .stateIn(scope, SharingStarted.Eagerly, null)
    private fun prefersLive(address: String) = active.value && selected.value == deviceKey(address) &&
        registration(address)?.separateLiveAndFiles == true
    private val stream = MutableStateFlow<Feed?>(null)
    private val scanJob = MutableStateFlow<Job?>(null)
    private val pairing = MutableStateFlow<Map<String, Job>>(emptyMap())
    private val pairingNow = MutableStateFlow<Set<String>>(emptySet())
    /** 正在配对的设备；配对失败后要能再点一次 */
    val pairingDevices = pairingNow.asStateFlow()
    private val checkedNow = MutableStateFlow<Set<String>>(emptySet())
    /** 配对后已经实际连上过一次的设备；只在内存里，用来告诉用户下一步怎么用 */
    val checkedDevices = checkedNow.asStateFlow()
    private val bindJobs = MutableStateFlow<Map<String, Job>>(emptyMap())
    private val bindNow = MutableStateFlow<Map<String, BindStep>>(emptyMap())
    val bindSteps = bindNow.asStateFlow()
    private val unboundNow = MutableStateFlow<Set<String>>(emptySet())
    /** 设备不认这部手机了（在设备上解绑，或绑给了别的 App）；重新连接之前不再自动同步，免得反复连接耗电 */
    val unboundDevices = unboundNow.asStateFlow()
    private val leavingNow = MutableStateFlow<Set<String>>(emptySet())
    /** 正在解除绑定、马上要忘记的设备 */
    val leavingDevices = leavingNow.asStateFlow()
    /** 自动同步连不上很平常（设备不在身边），不当成错误显示和记录 */
    private val quietNow = MutableStateFlow<Set<String>>(emptySet())
    private val nextAuto = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val autoScan = MutableStateFlow<Job?>(null)
    private data class ActiveHub(val handle: String, val hub: DeviceHub)
    private val runningHub = MutableStateFlow<ActiveHub?>(null)
    private val connectionLocks = MutableStateFlow<Map<String, Mutex>>(emptyMap())
    private fun connectionLock(handle: String): Mutex {
        while (true) {
            val old = connectionLocks.value
            old[handle]?.let { return it }
            val lock = Mutex()
            if (connectionLocks.compareAndSet(old, old + (handle to lock))) return lock
        }
    }

    init {
        scope.launch {
            cards.cards.collect { installed ->
                discoveries.update { rows -> rows.filter { d -> available(d.cardId, installed) } }
                states.update { rows -> rows.map { row ->
                    if (!available(row.cardId, installed))
                        row.copy(status = DeviceStatus.Disconnected, backfill = null, lastError = "设备说明卡不可用")
                    else if (row.lastError == "设备说明卡不可用") row.copy(lastError = null) else row
                } }
            }
        }
        scope.launch {
            combine(selected, active, remembered, cards.cards, fileSessions) { key, recording, rows, installed, files ->
                val row = rows.find { deviceKey(it.address) == key && it.address !in files }
                val enabled = installed.filter { it.enabled }
                if (recording && row != null && (registered.any { it.driver.meta.id == row.cardId && it.liveInput } || enabled.any { it.card.id == row.cardId && it.card.audio != null }))
                    row.copy(gapStart = null, clockOffset = null) to enabled else null
            }.distinctUntilChanged().collectLatest { target ->
                if (target != null) runTarget(target.first, target.second)
            }
        }
    }

    private class Port(val link: CardLink, val ready: CompletableDeferred<Long?>) {
        val disconnectedAt = MutableStateFlow<Long?>(null)
        val failures = MutableSharedFlow<DeviceException>(replay = 1)
    }

    private suspend fun runTarget(row: RememberedDevice, installed: List<InstalledCard>) =
        connectionLock(row.address).withLock { runOwnedTarget(row,installed) }

    private suspend fun runOwnedTarget(row: RememberedDevice, installed: List<InstalledCard>) = coroutineScope {
        val registeredDriver = registered.firstOrNull { it.driver.meta.id == row.cardId }
        val card = registeredDriver?.transport ?: installed.first { it.card.id == row.cardId }.card
        val driverId = registeredDriver?.driver?.meta?.id ?: "card:${card.id}"
        val ports = MutableStateFlow<Port?>(null)
        val catalog = object : DriverCatalog {
            override val drivers = installed.map { item -> CardDriver(item.card, true,
                plugins.firstOrNull { it.id == item.card.filePlugin },
                report = { report(row.address, it) }, readTimeout = CaptureHealth.STALL_MS,
                zeroLimitMillis = CaptureHealth.ZERO_LIMIT_MS) } + registered.map { it.driver }
        }
        val hub = DeviceHub(catalog, repository, HubConnector { handle ->
            val transport = connector(handle, card)
            val ready = CompletableDeferred<Long?>()
            val port = Port(CardLink(transport.gatt, identity(handle)) { ready.complete(it) }, ready)
            ports.value = port
            object : HubLink {
                override val gatt = port.link
                override val disconnected = merge(transport.disconnected, port.failures).onEach {
                    // 在中枢释放连接前记时，避免把清理/重试等待时间算进断开起点。
                    port.disconnectedAt.compareAndSet(null,
                        (transport.gatt as? AndroidGattLink)?.disconnectedAt ?: clock.nowEpochMillis())
                    gap(row.address, port.disconnectedAt.value!!)
                }
                override suspend fun close() = transport.close()
            }
        }, toolbox, clock, extrasFor(row.address, driverId), this)
        val activeHub = ActiveHub(row.address,hub)
        runningHub.value = activeHub
        try {
            hub.select(Advertisement(row.address, row.name, emptySet(), emptyMap(), null), driverId)
            if (registeredDriver != null) {
                val prior = repository.selections().firstOrNull { it.platformHandle == row.address && it.driverId == driverId }
                val key = prior?.deviceId?.let { "id:${it.value}" } ?: "handle:${row.address}"
                repository.store(driverId, key).apply {
                    putString("platformHandle", row.address)
                    putString("platformIdentity", identity(row.address).id.value)
                }
            }
            hub.connect(row.address)
            launch {
                hub.devices.collect { values -> values.firstOrNull { it.platformHandle == row.address }?.let { device ->
                    if (device.connection == ConnectionState.WaitingReconnect)
                        gap(row.address, ports.value?.disconnectedAt?.value ?: clock.nowEpochMillis())
                    render(row.address, device)
                } }
            }
            hub.devices.map { rows -> rows.firstOrNull { it.platformHandle == row.address }?.connection.let {
                it == ConnectionState.Connected || it == ConnectionState.Backfilling
            } }.distinctUntilChanged().collectLatest { connected ->
                if (connected) consume(row, card, hub, requireNotNull(ports.value), registeredDriver != null)
            }
        } finally {
            withContext(NonCancellable) { hub.close() }
            runningHub.compareAndSet(activeHub, null)
            hubStates.update { it - row.address }
            update(row.address) { it.copy(status = DeviceStatus.Disconnected, backfill = null,
                lastError = if (!available(row.cardId, cards.cards.value)) "设备说明卡不可用" else it.lastError) }
        }
    }

    private suspend fun consume(row: RememberedDevice, card: DeviceCard, hub: DeviceHub, port: Port, plugin: Boolean) = coroutineScope {
        val feed = Feed(deviceKey(row.address))
        var live: LiveAudio? = null
        var failure: AudioSourceException? = null
        val before = remembered.value.firstOrNull { it.address == row.address } ?: return@coroutineScope
        val beforeLive = try {
            if (plugin) hub.withConnection(row.address,LeaseOwner.Management) { it.policy.backfillBeforeLive } else false
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            port.failures.emit(e as? DeviceException ?: DeviceException(ErrorCode.Disconnected,cause=e))
            return@coroutineScope
        }
        val separate = registration(row.address)?.separateLiveAndFiles == true
        val sync = launch(start = if (plugin && !beforeLive) CoroutineStart.LAZY else CoroutineStart.DEFAULT) {
            try {
                if (separate) return@launch
                if (plugin) {
                    hub.withConnection(row.address, LeaseOwner.Backfill) { connection ->
                        try { onDriverLinked(before, connection, CardDeviceLink(port.link), false,null) { progress -> update(row.address) { it.copy(backfill = progress) } } }
                        catch (e: DeviceException) { if (e.code != ErrorCode.StateConflict) throw e }
                    }
                    return@launch
                }
                val offset = port.ready.await()
                val restored = clock.nowEpochMillis()
                if (card.offline == OfflineMode.Files) hub.withConnection(row.address, LeaseOwner.Backfill) {
                    onLinked(before, card, CardDeviceLink(port.link), before.gapStart,
                        before.gapStart?.let { restored }, before.clockOffset) { progress -> update(row.address) { it.copy(backfill = progress) } }
                }
                saveRow(row.address) { if (port.disconnectedAt.value == null) it.copy(gapStart = null, clockOffset = offset) else it }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { port.failures.emit(e as? DeviceException ?: DeviceException(ErrorCode.ProtocolError, cause = e)) }
        }
        try {
            if (plugin && beforeLive) sync.join()
            // 租约保护启动/控制，持续通知的收集不占住补传租约；与旧链路的实时+文件并行行为一致。
            live = hub.withConnection(row.address, LeaseOwner.LiveAudio) { connection ->
                (connection.live ?: throw DeviceException(ErrorCode.Unsupported)).also { it.start() }
            }
            if (plugin && !beforeLive) sync.start()
            live.frames.collect { chunk ->
                if (chunk.pcm.any { it.toInt() != 0 }) CaptureHealth.lastSoundAt = clock.monotonicMillis()
                if (stream.value !== feed) {
                    stream.value = feed
                    update(row.address) { it.copy(status = DeviceStatus.Live, lastError = null) }
                }
                feed.send(Feed.Frame(chunk, live, remembered.value.firstOrNull { it.address == row.address }?.clockOffset))
            }
            throw DeviceException(ErrorCode.Disconnected)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            failure = audioError(e)
            port.failures.emit(e as? DeviceException ?: DeviceException(ErrorCode.Disconnected, cause = e))
            gap(row.address, port.disconnectedAt.value ?: clock.nowEpochMillis())
        } finally {
            // 中枢收到 closed 后可能先取消收集；仍保留驱动已确认的全零等具体错误。
            if (failure == null) failure = port.link.failure.value?.let(::audioError)
            stream.compareAndSet(feed, null)
            feed.close(failure ?: AudioSourceException(AudioSourceException.Reason.Disconnected))
            if (separate) update(row.address) { it.copy(status = DeviceStatus.Waiting) }
            withContext(NonCancellable) {
                sync.cancelAndJoin()
                if (failure != null) gap(row.address, port.disconnectedAt.value ?: clock.nowEpochMillis())
                // 不重新申请租约，物理断开时旧连接已不在中枢；stop 仅取消本连接的声音流。
                runCatching {
                    // 仅释放/清除临时资源；失败不改变已确定的业务结果，可忽略。
                     live?.stop() }
            }
            update(row.address) { it.copy(status = if (failure == null) DeviceStatus.Disconnected else DeviceStatus.Waiting,
                backfill = null, lastError = failure?.message ?: it.lastError) }
        }
    }

    private fun cacheStatus(address: String, status: DeviceStatusModel) {
        if (status == DeviceStatusModel()) return
        val selection = repository.selections().firstOrNull { it.platformHandle == address } ?: return
        if (registered.none { it.driver.meta.id == selection.driverId }) return
        if (cachedStatus.value[address] == status) return
        cachedStatus.update { it + (address to status) }
        val key = selection.deviceId?.let { "id:${it.value}" } ?: "handle:$address"
        runCatching { repository.store(selection.driverId,key).putString("lastStatus",DeviceStatusCache.encode(status)) }.onFailure {
            FailureNotes.record("devices/android/DeviceInputs.kt:261", it)
        }
    }
    /** 只记驱动、错误码和固件号，不记地址、名称和序列号；自己导入的说明卡统一写成 card。 */
    private fun noteFailure(address: String, device: HubDevice?, code: ErrorCode) {
        if (address in quietNow.value && code in AWAY) return
        val driver = remembered.value.firstOrNull { it.address == address }?.cardId
            ?.takeIf { id -> registered.any { it.driver.meta.id == id } } ?: "card"
        FailureNotes.note("devices/connect:$driver $code${firmwareText(device?.identity)?.let { " 固件$it" }.orEmpty()}")
    }
    private fun firmwareText(identity: DeviceIdentity?): String? =
        identity?.firmware?.firstOrNull { it.part == 1 }?.version?.takeIf { Regex("[0-9.]{1,12}").matches(it) }

    private fun render(address: String, device: HubDevice) {
        val before = hubStates.value[address]
        device.lastError?.let { if (before?.lastError != it) noteFailure(address, device, it) }
        hubStates.update { it + (address to device) }
        cacheStatus(address,device.status)
        update(address) { old ->
        val available = stream.value?.key == deviceKey(address)
        old.copy(status = when (device.connection) {
            ConnectionState.Connecting -> DeviceStatus.Connecting
            ConnectionState.Connected -> if (available) DeviceStatus.Live else DeviceStatus.Connecting
            ConnectionState.Backfilling -> if (available) DeviceStatus.Backfilling else DeviceStatus.Connecting
            ConnectionState.WaitingReconnect -> DeviceStatus.Waiting
            else -> DeviceStatus.Disconnected
        }, battery = device.status.batteries.firstOrNull { it.part == 1 }?.percent ?: old.battery,
            lastError = when {
                device.disabledReason != null -> "设备驱动已停用"
                device.connection == ConnectionState.Connecting -> null
                device.lastError == ErrorCode.PermissionDenied -> "缺少蓝牙连接权限"
                device.lastError in AWAY && address in quietNow.value -> old.lastError
                device.lastError != null -> old.lastError ?: requireNotNull(device.lastError).text()
                else -> old.lastError
            })
        }
    }
    private fun audioError(error: Exception): AudioSourceException = when {
        error is AudioSourceException -> error
        error is DeviceException && error.code == ErrorCode.PermissionDenied -> AudioSourceException(AudioSourceException.Reason.NoPermission, "缺少蓝牙连接权限")
        error is DeviceException && error.detail == "zero-pcm" -> AudioSourceException(AudioSourceException.Reason.Disconnected, CaptureHealth.ZERO_PCM)
        else -> AudioSourceException(AudioSourceException.Reason.Disconnected,
            (error as? DeviceException)?.code?.text() ?: "设备连接或声音协议失败")
    }
    /** 卡 144：这台设备当前用的驱动是否被停用（连续出错或用户停用） */
    fun disabledReason(address: String): DisableReason? {
        val selection = repository.selections().firstOrNull { it.platformHandle == address } ?: return null
        val key = selection.deviceId?.let { "id:${it.value}" } ?: "handle:$address"
        return repository.disabled(selection.driverId, key)
    }
    /** 卡 144：用户手动重新启用被停用的驱动；下次收音或管理时重新连接 */
    fun enableDriver(address: String) {
        val selection = repository.selections().firstOrNull { it.platformHandle == address } ?: return
        val key = selection.deviceId?.let { "id:${it.value}" } ?: "handle:$address"
        repository.setDisabled(selection.driverId, key, null)
        update(address) { it.copy(lastError = null) }
    }
    fun select(choice: InputChoice) {
        val streaming = stream.value?.key
        val previous = selected.getAndUpdate { (choice as? InputChoice.Device)?.key }
        if (active.value && previous != selected.value && streaming == previous) syncAfterLive(previous)
        states.value.forEach { refreshExperience(it.address) }
    }
    fun recording(value: Boolean) {
        val streaming = stream.value?.key
        if (active.getAndUpdate { value } && !value) syncAfterLive(streaming)
        states.value.forEach { refreshExperience(it.address) }
    }

    private fun syncAfterLive(key: String?) {
        val row = remembered.value.firstOrNull { deviceKey(it.address) == key } ?: return
        val driver = registration(row.address) ?: return
        if (driver.separateLiveAndFiles && driver.autoSync && row.address !in leavingNow.value &&
            row.address !in fileSessions.value)
            startSyncDevice(row.address, quiet = true)
    }

    fun savesOnCard(key: String) = remembered.value.any {
        deviceKey(it.address) == key && registration(it.address)?.separateLiveAndFiles == true
    }
    fun stableIdentity(address: String): String? = hubStates.value[address]?.identity?.id?.value
        ?: repository.selections().firstOrNull { it.platformHandle == address }?.deviceId?.value
    fun archiveMaintenanceEnabled(): Boolean = remembered.value.any { row ->
        stableIdentity(row.address)?.let { archives?.configuration(it)?.retention?.enabled } == true
    }
    suspend fun withArchivePrivacyDeletion(from: Long,until: Long,
        block: suspend (List<String>) -> app.resound.privacy.ForgetResult): app.resound.privacy.ForgetResult {
        // A paused foreground transfer cannot recreate an original while it is being erased.
        val jobs = syncTasks.value.values.filter { it.state.running }.map { it.task }
        remembered.value.forEach { pauseSyncDevice(it.address) }
        jobs.forEach { it.cancelAndJoin() }
        return archives?.withPrivacyDeletion(from,until,block) ?: block(emptyList())
    }
    suspend fun maintainDeviceStorage() {
        val archive = archives ?: return
        for (row in remembered.value) {
            val identity = stableIdentity(row.address) ?: continue
            if (!archive.configuration(identity).retention.enabled) continue
            archive.backupPending(identity)
            if (active.value || syncTasks.value[row.address]?.state?.running == true) continue
            withDevice(row.address) { archive.cleanup(it) }
        }
    }

    /** 在收音会话退出、释放连接锁之后再打开文件连接。结束、取消、异常都会重新评估所选输入。 */
    suspend fun <T> withFileDevice(address: String, action: suspend (DriverConnection) -> T): T {
        if (registration(address)?.separateLiveAndFiles != true) return withDevice(address, action)
        if (address in fileSessions.getAndUpdate { it + address }) throw DeviceException(ErrorCode.BusyRetry)
        try { return accessDevice(address, separate = true, action = action) }
        finally { fileSessions.update { it - address } }
    }

    /** 管理操作与收音共用连接租约；未收音时只短暂连接，不启动声音或补传。 */
    suspend fun <T> withDevice(address: String, action: suspend (DriverConnection) -> T): T =
        accessDevice(address, separate = false, action = action)

    private suspend fun <T> accessDevice(address: String, separate: Boolean, action: suspend (DriverConnection) -> T): T {
        // 自己开的连接：设备明确拒绝或数据不对时，再等重连也没用，直接给出原因，不攒到自动停用。
        suspend fun use(hub: DeviceHub, owned: Boolean): T {
            try {
                withTimeout(20_000) {
                    val device = hub.devices.mapNotNull { rows -> rows.firstOrNull { it.platformHandle == address } }.first {
                        it.connection in setOf(ConnectionState.Connected, ConnectionState.Backfilling, ConnectionState.Disabled) ||
                            (owned && it.connection == ConnectionState.WaitingReconnect && it.lastError !in setOf(null, ErrorCode.Disconnected, ErrorCode.Timeout))
                    }
                    if (device.connection == ConnectionState.Disabled) throw DeviceException(ErrorCode.StateConflict)
                    if (device.connection == ConnectionState.WaitingReconnect) {
                        noteFailure(address, device, requireNotNull(device.lastError))
                        throw DeviceException(requireNotNull(device.lastError))
                    }
                }
            } catch (e: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                throw DeviceException(ErrorCode.Timeout,cause=e)
            }
            return hub.withConnection(address,LeaseOwner.Management) { connection ->
                action(connection).also { cacheStatus(address,connection.status.value) }
            }
        }
        if (!separate) runningHub.value?.takeIf { it.handle == address }?.let { return use(it.hub, owned = false) }
        return coroutineScope {
            val mutex = connectionLock(address)
            val waiter = if (separate) null else async(start=CoroutineStart.UNDISPATCHED) { runningHub.first { it?.handle == address }!! }
            val active = try {
                select<ActiveHub?> {
                    mutex.onLock { null }
                    if (waiter != null) waiter.onAwait { it }
                }
            } finally { waiter?.cancel() }
            if (active != null) return@coroutineScope use(active.hub, owned = false)
            try {
            val row = remembered.value.firstOrNull { it.address == address } ?: throw DeviceException(ErrorCode.NotFound)
            val installed = cards.cards.value.filter { it.enabled }
            val registration = registered.firstOrNull { it.driver.meta.id == row.cardId }
            val card = registration?.transport ?: installed.firstOrNull { it.card.id == row.cardId }?.card
                ?: throw DeviceException(ErrorCode.NotFound)
            val id = registration?.driver?.meta?.id ?: "card:${card.id}"
            val catalog = object : DriverCatalog {
                override val drivers = installed.map { item -> CardDriver(item.card,true,plugins.firstOrNull { it.id == item.card.filePlugin }) } + registered.map { it.driver }
            }
            coroutineScope {
                val hub = DeviceHub(catalog,repository,HubConnector { handle ->
                    val transport = connector(handle,card)
                    object : HubLink {
                        override val gatt: GattLink = CardLink(transport.gatt,identity(handle))
                        override val disconnected = transport.disconnected
                        override suspend fun close() = transport.close()
                    }
                },toolbox,clock,extrasFor(address,id),this)
                var observer: Job? = null
                try {
                    hub.select(Advertisement(address,row.name,emptySet(),emptyMap(),null),id)
                    observer = launch(start = CoroutineStart.UNDISPATCHED) {
                        hub.devices.collect { rows -> rows.firstOrNull { it.platformHandle == address }?.let { render(address,it) } }
                    }
                    if (registration != null) {
                        val selection = repository.selections().firstOrNull { it.platformHandle == address && it.driverId == id }
                        val key = selection?.deviceId?.let { "id:${it.value}" } ?: "handle:$address"
                        repository.store(id,key).apply {
                            putString("platformHandle",address)
                            putString("platformIdentity",identity(address).id.value)
                        }
                    }
                    hub.connect(address)
                    use(hub, owned = true)
                } finally { withContext(NonCancellable) {
                    observer?.cancelAndJoin(); hub.close()
                    hubStates.update { it - address }
                    update(address) { it.copy(status = DeviceStatus.Disconnected) }
                } }
            }
            } finally { mutex.unlock() }
        }
    }

    /** 手动补传由应用持有；关闭详情不取消，暂停则等待连接清理并保留续传记录。[quiet]：自动同步，连不上不报错。 */
    /** 列表里哪些已经整份存进涛声 */
    suspend fun syncedRecordings(address: String, files: List<RecordingFile>): Set<String> = synced(address, files)

    /**
     * 删除用户勾选并确认过的录音，一份一份删，出错就停，后面的不动。
     * 删之前重新列一次，和用户看到的对不上的跳过。[deleted] 每确认删掉一份回报一次。
     */
    suspend fun deleteRecordings(address: String, files: List<RecordingFile>, deleted: (RecordingFile) -> Unit) = withFileDevice(address) { connection ->
        val source = connection.files?.takeIf { it.caps.delete } ?: throw DeviceException(ErrorCode.Unsupported)
        val now = source.list().associateBy { it.id }
        for (file in files) {
            val current = now[file.id] ?: continue
            if (current.bytes != file.bytes || current.start != file.start || current.durationMillis != file.durationMillis) continue
            source.delete(current); deleted(file)
        }
        try { connection.controls.refresh() } catch (e: CancellationException) { throw e } catch (_: Exception) { /* 已经删好，剩余空间下次再读 */ }
    }

    fun startSyncDevice(address: String, fileIds: Set<String>? = null, quiet: Boolean = false) {
        require(fileIds == null || fileIds.isNotEmpty())
        if (scheduleManual != null) scheduleManual.invoke(address,fileIds,quiet)
        else scope.launch { runManualSync(address,fileIds,quiet) }
    }

    /**
     * 打开涛声时调用：设备在附近就同步一次。先搜几秒再连，不在身边时不会反复尝试连接。
     * 刚同步过、正在同步、已解绑、用户刚暂停的都跳过。
     */
    fun syncNearby() {
        val now = clock.monotonicMillis()
        val targets = remembered.value.filter { row ->
            registered.any { it.driver.meta.id == row.cardId && it.autoSync } && !prefersLive(row.address) && row.address !in unboundNow.value &&
                row.address !in bindNow.value && row.address !in leavingNow.value &&
                syncTasks.value[row.address]?.state?.running != true && now >= (nextAuto.value[row.address] ?: 0)
        }.map { it.address }.toSet()
        if (targets.isEmpty() || autoScan.value?.isActive == true) return
        targets.forEach { postpone(it, SCAN_GAP) }
        autoScan.value = scope.launch {
            try {
                withTimeoutOrNull(8_000) {
                    scan().map { it.platformHandle }.filter { it in targets }.runningFold(emptySet<String>()) { found, address ->
                        if (address !in found) startSyncDevice(address, quiet = true)
                        found + address
                    }.first { it.size == targets.size }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* 蓝牙关着或没权限：自动同步不打扰用户，打开设备页时会提示。 */ }
        }
    }
    private fun postpone(address: String, millis: Long) = nextAuto.update { it + (address to clock.monotonicMillis() + millis) }

    /** Worker owns this scope: lock screen, process recreation and cancellation keep the same durable queue. */
    suspend fun runManualSync(address: String, fileIds: Set<String>? = null, quiet: Boolean = false): Boolean = coroutineScope {
        require(fileIds == null || fileIds.isNotEmpty())
        if (quiet && prefersLive(address)) return@coroutineScope true
        val oneByOne = registration(address)?.autoSync == true
        var message: String? = if (oneByOne) "设备里的录音都同步好了" else "离线录音已检查完；未成功的任务可再次检查"
        var errorCode: ErrorCode? = null
        val task = launch(start = CoroutineStart.LAZY) {
            var moved = false
            val watcher = if (!oneByOne) null else launch { transferDetails.map { it[address] }.distinctUntilChanged().drop(1).collect {
                if (it != null && (it.phase == DeviceSyncPhase.Importing || it.phase == DeviceSyncPhase.Downloading && it.receivedBytes > 0)) moved = true
            } }
            var progressed = false
            try {
                var idle = 0
                while (true) try { syncDevice(address,fileIds); break }
                catch (e: DeviceException) {
                    if (e.code != ErrorCode.Disconnected && !(oneByOne && e.code == ErrorCode.Timeout)) throw e
                    currentCoroutineContext().ensureActive()
                    // One bounded reconnect; durable bytes survive transport handoff failure.
                    // 逐份给的设备一次要传很久：只要这次有进展就接着连，没进展最多再试一次。
                    progressed = progressed || moved
                    if (moved) idle = 0
                    if (++idle > 1 || quiet && !progressed) throw e
                    moved = false
                    delay(if (oneByOne) 3_000 else 1_500)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: DeviceException) {
                if (quiet && !progressed && !moved && e.code in AWAY) message = null
                else {
                    errorCode = e.code
                    message = "检查没有完成，已保留进度，请稍后重试"
                }
                if (oneByOne && e.code in setOf(ErrorCode.NotBound, ErrorCode.AlreadyBound)) unboundNow.update { it + address }
            } catch (caught: Exception) {
                FailureNotes.record("devices/android/DeviceInputs.kt:383", caught)
                errorCode = ErrorCode.ProtocolError
                message = "检查没有完成，已保留进度，请稍后重试"
            } finally { watcher?.cancel() }
        }
        while (true) {
            val old = syncTasks.value
            if (old[address]?.state?.running == true) { task.cancel(); return@coroutineScope false }
            if (syncTasks.compareAndSet(old, old + (address to ManualSyncEntry(task, ManualSyncState(true))))) break
        }
        if (quiet) quietNow.update { it + address }
        task.invokeOnCompletion { cause ->
            quietNow.update { it - address }
            if (oneByOne) postpone(address, if (cause == null && errorCode == null && message != null) SYNC_GAP else RETRY_GAP)
            if (cause is CancellationException) {
                message = "补传已暂停，已保存的进度会在下次检查时继续"
                errorCode = null
            }
            // 过程中有过的小失败（重试后好了）不留在列表上
            val clean = oneByOne && cause == null && errorCode == null
            update(address) { it.copy(backfill = null, lastError = if (clean) null else it.lastError) }
            syncTasks.update { rows ->
                if (rows[address]?.task === task) rows + (address to ManualSyncEntry(task, ManualSyncState(false, message = message, errorCode = errorCode))) else rows
            }
        }
        // 用户在自动同步过程中改选实时输入时，让下载保存进度并交还连接。
        val yieldToLive = if (quiet && registration(address)?.separateLiveAndFiles == true) launch(start = CoroutineStart.UNDISPATCHED) {
            preferredInput.first { it == deviceKey(address) && prefersLive(address) }
            task.cancel()
        } else null
        try { task.start(); task.join() } finally { yieldToLive?.cancel() }
        errorCode == null
    }

    fun pauseSyncDevice(address: String) {
        cancelManual(address)
        val entry = syncTasks.value[address]?.takeIf { it.state.running } ?: return
        syncTasks.update { rows ->
            if (rows[address] === entry) rows + (address to entry.copy(state = entry.state.copy(pausing = true))) else rows
        }
        entry.task.cancel()
    }

    /** 显式检查已保存录音；即使关闭自动补传也执行，设备录音中由驱动返回 StateConflict。 */
    suspend fun syncDevice(address: String, fileIds: Set<String>? = null) {
        val row = remembered.value.firstOrNull { it.address == address } ?: throw DeviceException(ErrorCode.NotFound)
        if (registered.none { it.driver.meta.id == row.cardId }) throw DeviceException(ErrorCode.Unsupported)
        withFileDevice(address) { connection ->
            if (connection.files == null) throw DeviceException(ErrorCode.Unsupported)
            onDriverLinked(row,connection,NoDeviceLink,true,fileIds) { progress -> update(address) { it.copy(backfill=progress) } }
        }
    }
    fun audioSource(key: String): AudioSource = object : AudioSource, AudioTimeline {
        override val id = key
        override val displayName = devices.value.find { deviceKey(it.address) == key }?.name ?: "专用录音设备"
        private var current: Feed.Frame? = null
        private var lastLive: LiveAudio? = null
        private var beforeWall = 0L
        private var beforeMono = 0L
        private var anchorId: String? = null
        override val frameEpochMillis: Long?
            get() = current?.let { frame ->
                val time = frame.chunk.deviceTime?.epochMillis
                val offset = frame.clockOffset
                if (time == null || offset == null) null else time + offset
            }
        override val frameArchiveId: String?
            get() = current?.chunk?.origin?.let { origin ->
                anchorId ?: "$key:${origin.fileId}:${origin.offsetMillis}:$beforeWall".also { anchorId = it }
            }
        override fun processed(samples: Int) {
            current?.let { frame -> frame.chunk.origin?.let { origin ->
                frame.live.processed(origin, samples)
                val id = anchorId
                if (id != null) {
                    val afterWall = clock.nowEpochMillis()
                    val afterMono = clock.monotonicMillis()
                    val elapsed = afterMono - beforeMono
                    if (elapsed >= 0 && kotlin.math.abs((afterWall - beforeWall) - elapsed) <= 100) {
                        val exact = frame.chunk.deviceTime?.epochMillis?.let { t -> frame.clockOffset?.let { t + it } }
                        val duration = frame.chunk.pcm.size.toLong() * 1000 / AudioSource.SAMPLE_RATE
                        val lower = exact ?: (beforeWall - duration)
                        val upper = exact ?: (afterWall - duration)
                        val saved = repository.selections().firstOrNull { deviceKey(it.platformHandle) == key }
                        if (saved != null) {
                            val storageKey = saved.deviceId?.let { "id:${it.value}" } ?: "handle:${saved.platformHandle}"
                            repository.store(saved.driverId, storageKey).putString("audioAnchor:$id",
                                "${origin.offsetMillis}|$lower|$upper|${origin.fileId}")
                        }
                    }
                    anchorId = null
                }
            } }
        }
        override fun finished(discarded: Boolean) { lastLive?.captureFinished(discarded); current = null; lastLive = null }
        override fun events(): Flow<AudioEvent> = flow {
            val feed = stream.value?.takeIf { it.key == key && selected.value == key }
                ?: throw AudioSourceException(AudioSourceException.Reason.Disconnected)
            feed.events().collect { frame ->
                current = frame
                lastLive = frame.live
                anchorId = null
                beforeWall = clock.nowEpochMillis()
                beforeMono = clock.monotonicMillis()
                emit(AudioEvent.Frame(frame.chunk.pcm))
            }
        }
    }
    private fun update(address: String, change: (DeviceState) -> DeviceState) {
        states.update { rows -> rows.map { if (it.address == address) change(it) else it } }
        refreshExperience(address)
    }
    private fun refreshExperience(address: String) {
        val row = states.value.firstOrNull { it.address == address } ?: return
        val snapshot = hubStates.value[address]
        val link = when (snapshot?.connection) {
            ConnectionState.Connecting -> DeviceLinkPhase.Connecting
            ConnectionState.Connected -> DeviceLinkPhase.Connected
            ConnectionState.Backfilling -> DeviceLinkPhase.Backfilling
            ConnectionState.WaitingReconnect -> DeviceLinkPhase.WaitingReconnect
            ConnectionState.Disabled -> DeviceLinkPhase.Disabled
            else -> DeviceLinkPhase.Disconnected
        }
        val recording = when (snapshot?.status?.recording) {
            RecordingState.Recording -> DeviceRecorderPhase.Recording
            RecordingState.Paused -> DeviceRecorderPhase.Paused
            RecordingState.Stopped -> DeviceRecorderPhase.Stopped
            else -> null
        }
        val activity = deviceActivity(link,recording,active.value && selected.value == deviceKey(address),
            stream.value?.key == deviceKey(address),row.backfill != null)
        experience.update { it + (address to (it[address] ?: DeviceExperience()).advance(activity,clock.nowEpochMillis())) }
    }
    private suspend fun saveRow(address: String, change: (RememberedDevice) -> RememberedDevice) = savedLock.withLock {
        val next = remembered.value.map { if (it.address == address) change(it) else it }
        store.write(next); remembered.value = next
    }
    private suspend fun gap(address: String, at: Long) = saveRow(address) { if (it.gapStart == null) it.copy(gapStart = at) else it }

    override fun startScan() {
        stopScan(); discoveries.value = emptyList(); discoveryTimes.value = emptyMap(); error.value = null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val ended = withTimeoutOrNull(30_000) {
                    scan().collect { ad ->
                        val match = cards.cards.value.firstOrNull { CardDriver(it.card, it.enabled).match(ad) == MatchConfidence.Certain }
                        val plugin = if (match == null) registered.firstOrNull { it.driver.match(ad) == MatchConfidence.Certain } else null
                        if (match == null && plugin == null) return@collect
                        val id = match?.card?.id ?: requireNotNull(plugin).driver.meta.id
                        val name = match?.card?.name ?: requireNotNull(plugin).driver.meta.name.zh
                        val trial = match?.card?.status == CardStatus.Trial || plugin?.driver?.meta?.stability == Stability.Trial
                        val device = FoundDevice(ad.platformHandle, plugin?.driver?.label(ad) ?: ad.name?.takeIf { it.isNotBlank() } ?: name, id, trial, ad.rssi)
                        discoveries.update { rows ->
                            if (rows.any { it.address == device.address }) rows.map { if (it.address == device.address) device else it }
                            else (rows + device).takeLast(100)
                        }
                        discoveryTimes.update { times -> (times + (device.address to clock.nowEpochMillis())).filterKeys { handle -> discoveries.value.any { it.address == handle } } }
                    }
                }
                if (ended == null && discoveries.value.isEmpty()) {
                    FailureNotes.note("devices/scan:NothingFound")
                    error.value = "没搜到支持的设备。把设备从充电盒取出、靠近手机；如果它正连着官方 App 或别的手机，先断开再搜。"
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val message = if (e is SecurityException || (e is DeviceException && e.code == ErrorCode.PermissionDenied))
                    "缺少蓝牙搜索或连接权限" else "蓝牙搜索不可用，请检查权限和蓝牙开关"
                error.value = message; states.update { rows -> rows.map { it.copy(lastError = message) } }
            }
        }
        scanJob.value = job; job.start()
    }
    override fun stopScan() { scanJob.getAndUpdate { null }?.cancel() }
    override fun pair(device: FoundDevice) {
        val card = cards.cards.value.find { it.enabled && it.card.id == device.cardId }?.card
            ?: registered.firstOrNull { it.driver.meta.id == device.cardId }?.transport ?: return
        if (found.value.none { it.address == device.address && it.cardId == device.cardId }) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                error.value = null
                bond(device.address, card.link.bond)
                savedLock.withLock {
                    currentCoroutineContext().ensureActive()
                    if (!available(card.id, cards.cards.value)) return@withLock
                    if (remembered.value.any { it.address == device.address }) return@withLock
                    val row = RememberedDevice(device.address, card.id, device.name)
                    val next = remembered.value + row
                    store.write(next); remembered.value = next
                    states.update { it.filterNot { old -> old.address == row.address } + row.state() }
                }
                if (registration(device.address)?.driver?.meta?.bindingGuide != null) startBinding(device.address)
                else scope.launch {
                    checkPaired(device.address)
                    val driver = registration(device.address)
                    if (device.address in checkedNow.value && driver?.autoSync == true)
                        startSyncDevice(device.address, quiet = driver.separateLiveAndFiles)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                FailureNotes.record("devices/DeviceInputs:pair", e)
                error.value = if (e is SecurityException) "缺少蓝牙连接权限" else "配对失败，请检查蓝牙开关和系统配对提示，再点一次“配对”"
            }
        }
        while (true) {
            val prior = pairing.value
            if (prior[device.address]?.let { !it.isCompleted } == true) { job.cancel(); return }
            if (pairing.compareAndSet(prior, prior + (device.address to job))) break
        }
        pairingNow.update { it + device.address }
        job.invokeOnCompletion { pairingNow.update { it - device.address } }
        job.start()
    }
    /** 配对只是记住设备，紧接着真连一次：能不能用、为什么不能用，当场告诉用户。
     * 内置驱动再读一次文件列表：有的固件连得上，但不认证就拒绝读录音。 */
    private suspend fun checkPaired(address: String) {
        checkedNow.update { it - address }
        val builtin = remembered.value.any { row -> row.address == address && registered.any { it.driver.meta.id == row.cardId } }
        var firmware: String? = null
        try {
            withDevice(address) { connection ->
                firmware = firmwareText(connection.identity)
                if (builtin && connection.status.value.recording == RecordingState.Stopped) try { connection.files?.list() }
                    catch (e: DeviceException) { if (e.code != ErrorCode.Timeout) throw e } // 录音太多读得慢，不算连不上
            }
            checkedNow.update { it + address }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            val code = (e as? DeviceException)?.code ?: ErrorCode.ProtocolError
            noteFailure(address, null, code)
            update(address) { it.copy(lastError = "配对了，但还用不了：" + code.text() + firmware?.let { v -> "（固件 $v）" }.orEmpty()) }
        }
    }
    /** 要在设备上按键确认的设备：连上、绑定、改成带型号的名字，然后马上同步第一次。设备中途断开（解绑时会）就重连接着来。 */
    fun startBinding(address: String) {
        val driver = registration(address)?.driver ?: return
        if (driver.meta.bindingGuide == null || bindJobs.value[address]?.isActive == true) return
        bindNow.update { it + (address to BindStep.Connecting) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val deadline = clock.monotonicMillis() + BIND_LIMIT
            var released = false
            var waiting = false // 停在“先解开旧绑定”这一步
            var misses = 0
            fun show(step: BindStep) = bindNow.update { if (address in it) it + (address to step) else it }
            while (true) try {
                withDevice(address) { connection ->
                    val binding = connection.binding ?: throw DeviceException(ErrorCode.Unsupported)
                    if (!binding.isBound()) binding.bind { prompt ->
                        misses = 0
                        when (prompt) {
                            BindPrompt.PressButton -> { waiting = false; show(BindStep.Press(clock.nowEpochMillis() + binding.confirmMillis)) }
                            BindPrompt.ReleaseOldOwner -> { released = true; waiting = true; show(BindStep.Release) }
                            BindPrompt.ConfirmBlink -> throw DeviceException(ErrorCode.Unsupported)
                        }
                        true
                    }
                    val base = driver.meta.name.zh; val model = connection.identity.model
                    if (model != null && model.startsWith(base)) rename(address) { if (it.startsWith(model)) it else it.replaceFirst(base, model) }
                }
                unboundNow.update { it - address }
                update(address) { it.copy(lastError = null) }
                show(BindStep.Done)
                startSyncDevice(address)
                return@launch
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val code = (e as? DeviceException)?.code ?: ErrorCode.ProtocolError
                if (code in AWAY && clock.monotonicMillis() < deadline && (released || ++misses < 3)) { show(BindStep.Connecting); delay(1_500); continue }
                noteFailure(address, null, code)
                show(BindStep.Failed(if (waiting && code in AWAY) "原来的绑定还没解开，解开后再试一次" else when (code) {
                    ErrorCode.BindTimeout -> "没等到按键，再试一次"
                    in AWAY -> "没连上。让设备靠近手机，确认它开着机，再试一次"
                    else -> code.text()
                }))
                return@launch
            }
        }
        bindJobs.update { it + (address to job) }
        job.start()
    }
    /** 关掉绑定面板。没绑成的新设备不留在列表里，想连时重新搜 */
    fun endBinding(address: String) {
        val finished = bindNow.value[address] == BindStep.Done
        bindNow.update { it - address }
        val job = bindJobs.getAndUpdate { it - address }[address]
        job?.cancel()
        if (finished || address in unboundNow.value) return
        scope.launch { job?.join(); remove(address) }
    }
    private suspend fun rename(address: String, change: (String) -> String) {
        saveRow(address) { it.copy(name = change(it.name)) }
        update(address) { it.copy(name = change(it.name)) }
    }

    override fun forget(address: String) {
        val guided = registration(address)?.driver?.meta?.bindingGuide != null
        pauseSyncDevice(address)
        pairing.getAndUpdate { it - address }[address]?.cancel()
        bindNow.update { it - address }
        bindJobs.getAndUpdate { it - address }[address]?.cancel()
        scope.launch {
            // 先解除绑定，设备才能直接连别的 App；它不在身边时照样忘记，界面已说明这时怎么办
            if (guided && address !in unboundNow.value) {
                leavingNow.update { it + address }; quietNow.update { it + address }
                try { withTimeoutOrNull(30_000) { withDevice(address) { it.binding?.unbind() } } }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* 尽力而为：连不上时只删本机记录。 */ }
            }
            remove(address)
            leavingNow.update { it - address }; quietNow.update { it - address }
        }
    }
    private suspend fun remove(address: String) {
        savedLock.withLock {
            val next = remembered.value.filterNot { it.address == address }
            store.write(next); remembered.value = next
            states.update { it.filterNot { row -> row.address == address } }
            cachedStatus.update { it - address }
            unboundNow.update { it - address }; syncTasks.update { it - address }
        }
        connectionLock(address).withLock { repository.forget(address) }
    }
    companion object {
        fun deviceKey(address: String) = "CardDevice:$address"
        private val AWAY = setOf(ErrorCode.Disconnected, ErrorCode.Timeout)
        private const val BIND_LIMIT = 300_000L
        private const val SCAN_GAP = 60_000L
        private const val RETRY_GAP = 5 * 60_000L
        private const val SYNC_GAP = 10 * 60_000L
    }

    /** 有界广播加独立结束信号：迟来的收集器也能收到断开，取消收集不会关闭后台连接。 */
    private class Feed(val key: String) {
        data class Frame(val chunk: AudioChunk, val live: LiveAudio, val clockOffset: Long?)
        private val frames = MutableSharedFlow<Frame>(extraBufferCapacity = 64)
        private val ended = CompletableDeferred<AudioSourceException>()
        fun events(): Flow<Frame> = channelFlow {
            launch { frames.collect { send(it) } }
            throw ended.await()
        }.buffer(0)
        fun send(event: Frame) {
            if (!frames.tryEmit(event)) throw AudioSourceException(AudioSourceException.Reason.Disconnected, "设备声音消费超时")
        }
        fun close(error: AudioSourceException) { ended.complete(error) }
    }
}
