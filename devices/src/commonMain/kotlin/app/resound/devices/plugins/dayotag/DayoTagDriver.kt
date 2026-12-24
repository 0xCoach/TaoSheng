package app.resound.devices.plugins.dayotag

import app.resound.devices.driver.*
import app.resound.devices.plugins.dayotag.DayoTagProtocol.Offer
import app.resound.devices.plugins.dayotag.DayoTagProtocol.flag
import app.resound.devices.plugins.dayotag.DayoTagProtocol.hex
import app.resound.devices.plugins.dayotag.DayoTagProtocol.number
import app.resound.devices.plugins.dayotag.DayoTagProtocol.text
import app.resound.devices.plugins.dayotag.DayoTagProtocol.texts
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.JsonObject

/**
 * DayoTag 录音配饰（圆屏 V1、墨水屏 V2 共用一套协议）。它自己录音，只在连上后把录好的文件推过来，没有实时声音。
 * 按公开的通信协议自行实现，没有使用对方的代码、固件或标志。两版的差别只看设备自报的能力，不按版本号写死。
 */
class DayoTagDriver : DeviceDriver {
    override val meta = DriverMeta("dayotag", DriverTier.Plugin, Stability.Trial, LocalizedText("DayoTag"),
        aliases = listOf("Micband"), platforms = setOf(Platform.Android),
        bindingGuide = BindingGuide(
            press = LocalizedText("按一下 DayoTag 的按键", "Press the DayoTag button once"),
            pressNote = LocalizedText("只按一下就行。墨水屏那款刷新慢，不用等屏幕变化"),
            release = listOf(LocalizedText("先在原来的 App 里把录音同步完，没同步的可能带不过来"),
                LocalizedText("再快速按两下 DayoTag 的按键，解开原来的绑定")),
            notes = listOf(LocalizedText("DayoTag 同一时间只能绑定一个 App，绑定涛声后原来的 App 会连不上"),
                LocalizedText("手机和 DayoTag 同时录同一段时间，会出现两份内容"))))

    override fun match(ad: Advertisement): MatchConfidence =
        // 服务编号是很多开发板示例都在用的通用值，要连名字一起认；名字在第二个广播包里，还没收到就先等
        if (DayoTagProtocol.SERVICE in ad.services && DayoTagProtocol.advertised(ad.name)) MatchConfidence.Certain else MatchConfidence.None

    override fun label(ad: Advertisement): String = listOfNotNull("DayoTag", DayoTagProtocol.number(ad.name)).joinToString(" ")

    override suspend fun open(session: DriverSession): DriverConnection {
        val identity = session.store.getString("platformIdentity") ?: throw DeviceException(ErrorCode.BadArgs, "platform identity missing")
        val connection = DayoTagConnection(session, identity)
        try { connection.initialize(); return connection }
        catch (e: Exception) { withContext(NonCancellable) { connection.close() }; throw e }
    }
}

internal class DayoTagConnection(private val session: DriverSession, platformIdentity: String) :
    DriverConnection, DeviceFiles, DeviceControls, DeviceBinding {
    /** Mine：密钥对得上；Free：设备没绑定任何 App；Others：绑着别的 App，或我们的密钥已作废 */
    private enum class Owner { Mine, Free, Others }

    private lateinit var scope: CoroutineScope
    private val messages = MutableSharedFlow<JsonObject>(extraBufferCapacity = 256)
    private val chunks = Channel<DayoTagProtocol.Chunk>(Channel.UNLIMITED)
    private val failures = MutableSharedFlow<DeviceException>(replay = 1)
    private val mutableStatus = MutableStateFlow(DeviceStatusModel())
    private val features = MutableStateFlow<Set<String>?>(null)
    private val owner = MutableStateFlow(Owner.Free)
    private val assembler = DayoTagProtocol.OfferAssembler()
    /** 设备现在要给的一份；回了 done 或放弃后清空 */
    private val offer = MutableStateFlow<Offer?>(null)
    /** 设备已发完（file_end）的那份的编号 */
    private val ended = MutableStateFlow<String?>(null)
    private data class Batch(val id: String, val status: String?)
    private val batch = MutableStateFlow<Batch?>(null)
    /** 已经交给核心、还没 confirm 的那份 */
    private var handed: Offer? = null
    private var opened: String? = null
    /** 有录音已存好，但设备等太久先给了别的，要再走一轮才能确认 */
    private var owed = false

    override var identity = DeviceIdentity(DeviceId(platformIdentity), IdScope.PlatformLocal, model = "DayoTag")
        private set
    override val capabilities = setOf(Capability.Files, Capability.Battery, Capability.Clock)
    override val live: LiveAudio? = null
    override val files: DeviceFiles get() = this
    override val status = mutableStatus.asStateFlow()
    override val controls: DeviceControls get() = this
    override val settings: DeviceSettings? = null
    override val policy = DriverPolicy()
    override val binding: DeviceBinding get() = this
    override val closed = failures.asSharedFlow()
    // 设备空间不够时才自己删已确认的录音，不需要核心来删
    override val caps = FileCaps(resume = true, confirm = true, delete = false, checksum = ChecksumAlgo.Crc32, reclaim = Reclaim.Auto, sequential = true)

    // ---------- 连接 ----------

    suspend fun initialize() {
        scope = CoroutineScope(currentCoroutineContext().minusKey(Job) + SupervisorJob())
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                session.link.notifications(DayoTagProtocol.SERVICE, DayoTagProtocol.NOTIFY).collect(::receive)
                failures.emit(DeviceException(ErrorCode.Disconnected))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { failures.emit(e as? DeviceException ?: DeviceException(ErrorCode.Disconnected, cause = e)) }
        }
        readStatus()
        val caps = withTimeoutOrNull(3_000) { features.filterNotNull().first() }.orEmpty()
        if ("button_pair" !in caps || "sync_now" !in caps) {
            session.log(LogLevel.Warn, "missing capability: $caps")
            throw DeviceException(ErrorCode.FirmwareTooOld)
        }
        authenticate()
        if (owner.value == Owner.Mine) settle()
    }

    /** 认出自己以后：对时，清掉上次临时跳过的记号，再读一次电量（没认证前设备不给） */
    private suspend fun settle() {
        syncTime()
        if (session.store.getString(SKIPPED) != null) {
            val id = requestId()
            // 旧跳过没清掉也只影响那几份，下次连接再清
            if (ask(5_000, { it.text("type") == "skip_result" && it.text("request_id") == id }) { send(DayoTagProtocol.skipReset(id)) } != null)
                session.store.putString(SKIPPED, null)
        }
        readStatus()
    }

    private suspend fun receive(bytes: ByteArray) {
        DayoTagProtocol.chunk(bytes)?.let { chunks.send(it); return }
        val message = DayoTagProtocol.parse(bytes) ?: return
        when (message.text("type")) {
            "device_status" -> readStatus(message)
            "device_features" -> features.value = message.texts("caps")
            "file_start" -> assembler.start(message)?.let(::offered)
            "file_spans" -> assembler.spans(message)?.let(::offered)
            "file_end" -> offer.value?.takeIf { it.name == message.text("name") }?.let { ended.value = it.id }
            "sync_now_done" -> batch.update { if (it != null && it.id == message.text("request_id")) it.copy(status = message.text("status") ?: "failed") else it }
            // 用户在设备上按了两下：绑定已清，设备随后会自己断开
            "unpaired" -> owner.value = Owner.Free
        }
        messages.emit(message)
    }
    private fun offered(value: Offer) {
        // 发完后还收到同一份：核心还在导入，设备等不及又从头给了，之前的“发完”不再算数
        if (offer.value != value || ended.value == value.id) ended.value = null
        offer.value = value
    }

    private fun readStatus(message: JsonObject) {
        val model = when (message.number("hw")) { 1L -> "DayoTag V1"; 2L -> "DayoTag V2"; else -> "DayoTag" }
        val firmware = message.text("fw_version")?.takeIf { it.length <= 24 }
        identity = identity.copy(model = model, firmware = listOfNotNull(firmware?.let { PartVersion(1, it) }))
        if (message.flag("battery_available") == true) mutableStatus.value = DeviceStatusModel(listOf(BatteryPart(1,
            percent = message.number("battery_percent")?.toInt()?.coerceIn(0, 100), charging = message.flag("charging"),
            readAtMillis = session.clock.nowEpochMillis())))
    }
    private suspend fun readStatus() {
        ask(6_000, { it.text("type") == "device_status" }) { send(DayoTagProtocol.STATUS) } ?: throw DeviceException(ErrorCode.Timeout, "status")
    }
    override suspend fun refresh() = readStatus()
    override suspend fun syncClock(epochMillis: Long, zoneOffsetMinutes: Int) { requireMine(); send(DayoTagProtocol.timeSync(epochMillis, zoneOffsetMinutes)) }
    private suspend fun syncTime() = send(DayoTagProtocol.timeSync(session.clock.nowEpochMillis(), session.clock.zoneOffsetMinutes().coerceIn(-720, 840)))

    private suspend fun send(command: String) =
        session.link.write(DayoTagProtocol.SERVICE, DayoTagProtocol.CONTROL, command.encodeToByteArray(), withResponse = true)
    private fun requestId() = DayoTagProtocol.uuid(session.toolbox.crypto.randomBytes(16))

    /** 先挂好接收再发命令；超时返回 null，由调用方决定算不算失败 */
    private suspend fun ask(timeoutMillis: Long, wanted: (JsonObject) -> Boolean, command: suspend () -> Unit): JsonObject? = coroutineScope {
        val reply = async(start = CoroutineStart.UNDISPATCHED) { messages.first(wanted) }
        try { command(); withTimeoutOrNull(timeoutMillis) { reply.await() } } finally { reply.cancel() }
    }

    override suspend fun close() {
        if (::scope.isInitialized) scope.coroutineContext.job.cancelAndJoin()
        chunks.close()
    }

    // ---------- 认证与绑定 ----------

    private fun token(): ByteArray? = session.store.getString(TOKEN)?.let { DayoTagProtocol.unhex(it, 16) }
    private fun requireMine() {
        when (owner.value) {
            Owner.Mine -> Unit
            Owner.Free -> throw DeviceException(ErrorCode.NotBound)
            Owner.Others -> throw DeviceException(ErrorCode.AlreadyBound)
        }
    }

    /** 没绑定不算连接失败：还要留着这条连接去绑定，用到录音时才报错。旧密钥不在这里删，重新绑定时覆盖。 */
    private suspend fun authenticate() {
        repeat(4) { attempt ->
            val reply = ask(4_000, { it.text("type") in setOf("auth_challenge", "auth_result") }) { send(DayoTagProtocol.AUTH_BEGIN) }
                ?: throw DeviceException(ErrorCode.Timeout, "auth")
            if (reply.text("type") == "auth_challenge") {
                val key = token() ?: run { owner.value = Owner.Others; return }
                val nonce = DayoTagProtocol.unhex(reply.text("nonce").orEmpty(), 16)
                val result = ask(4_000, { it.text("type") == "auth_result" }) { send(DayoTagProtocol.auth(session.toolbox.crypto.hmacSha256(key, nonce))) }
                    ?: throw DeviceException(ErrorCode.Timeout, "auth")
                when (result.text("status")) {
                    "ok" -> { owner.value = Owner.Mine; return }
                    "fail" -> { owner.value = Owner.Others; return }
                }
            } else if (reply.text("status") == "open") { owner.value = Owner.Free; return }
            if (attempt < 3) delay(600) // not_ready：设备刚开机或正在恢复
        }
        throw DeviceException(ErrorCode.BusyRetry, "auth not ready")
    }

    override suspend fun isBound() = owner.value == Owner.Mine

    override suspend fun bind(prompt: suspend (BindPrompt) -> Boolean): Unit = coroutineScope {
        val replies = Channel<JsonObject>(Channel.UNLIMITED)
        val listener = launch(start = CoroutineStart.UNDISPATCHED) {
            messages.collect { if (it.text("type") == "pair_ready" || it.text("type") == "pair_result") replies.send(it) }
        }
        var active: String? = null
        try {
            var asked = false
            var retries = 0
            while (true) {
                val id = requestId()
                // 墨水屏那款失败时不带编号，没有编号的也认；带了别的编号的是上一次的迟到回复
                suspend fun next(limit: Long): JsonObject? = withTimeoutOrNull(limit) {
                    var value = replies.receive()
                    while (value.text("request_id").let { it != null && it != id }) value = replies.receive()
                    value
                }
                while (replies.tryReceive().isSuccess) Unit
                active = id
                send(DayoTagProtocol.pairBegin(id))
                // 圆屏那款要等屏幕显示好才回，最多约 5 秒
                var reply = next(10_000) ?: throw DeviceException(ErrorCode.Timeout, "pair")
                if (reply.text("type") == "pair_ready") {
                    if (!prompt(BindPrompt.PressButton)) throw DeviceException(ErrorCode.BindTimeout, "cancelled")
                    val wait = (reply.number("confirm_ms") ?: confirmMillis).coerceIn(1_000, 120_000)
                    reply = next(wait + 3_000) ?: throw DeviceException(ErrorCode.BindTimeout)
                }
                active = null
                when (val result = reply.text("status")) {
                    "ok" -> {
                        val value = reply.text("token").orEmpty()
                        DayoTagProtocol.unhex(value, 16)
                        session.store.putString(TOKEN, value)
                        break
                    }
                    "already_bonded" -> {
                        if (!asked && !prompt(BindPrompt.ReleaseOldOwner)) throw DeviceException(ErrorCode.BindTimeout, "cancelled")
                        asked = true
                        // 用户按两下后设备通常会断开重连；没断开时靠询问发现。不反复发绑定请求，免得它的屏幕一直刷新
                        do {
                            delay(2_500)
                            try { authenticate() } catch (e: DeviceException) { if (e.code != ErrorCode.BusyRetry) throw e }
                        } while (owner.value != Owner.Free)
                    }
                    "busy", "not_ready", "stale" -> { if (++retries > 10) throw DeviceException(ErrorCode.BusyRetry, "pair $result"); delay(1_500) }
                    "expired", "cancelled" -> throw DeviceException(ErrorCode.BindTimeout)
                    "unsupported_method" -> throw DeviceException(ErrorCode.FirmwareTooOld)
                    else -> throw DeviceException(ErrorCode.VendorError, "pair ${result?.take(24)}")
                }
            }
        } finally {
            listener.cancel()
            active?.let { id -> withContext(NonCancellable) { withTimeoutOrNull(1_000) { try { send(DayoTagProtocol.pairCancel(id)) } catch (_: Exception) { } } } }
        }
        // 设备先发密钥、后把这条连接标成已认证；重新认证一次最稳
        repeat(4) { authenticate(); if (owner.value != Owner.Mine) delay(400) }
        if (owner.value != Owner.Mine) throw DeviceException(ErrorCode.ProtocolError, "bound but not authenticated")
        settle()
    }

    override suspend fun unbind() {
        if (owner.value == Owner.Mine) {
            val result = ask(6_000, { it.text("type") == "pair_result" }) { send(DayoTagProtocol.UNPAIR) } ?: throw DeviceException(ErrorCode.Timeout, "unpair")
            if (result.text("status") != "unpaired") throw DeviceException(ErrorCode.BusyRetry, "unpair ${result.text("status")?.take(24)}")
            owner.value = Owner.Free
        }
        session.store.putString(TOKEN, null)
    }

    // ---------- 录音 ----------

    override suspend fun remaining(): Int? {
        requireMine()
        val id = requestId()
        return ask(6_000, { it.text("type") == "storage_info_result" && it.text("request_id") == id }) { send(DayoTagProtocol.storageInfo(id)) }
            ?.takeIf { it.text("status") == "ok" }?.number("unsynced")?.toInt()
    }

    override suspend fun list(): List<RecordingFile> {
        requireMine()
        // 上一份没有确认：核心这次没存成，先跳过它，别挡住后面的
        handed?.let { giveUp(it) }
        while (true) {
            val next = nextOffer() ?: return emptyList()
            if (next.nothingToImport) { acknowledge(next); continue }
            handed = next
            return listOf(RecordingFile(next.id, FileState.Complete, next.size, AudioFileFormat.OggOpus,
                DeviceTime(startOf(next)), next.realMillis, next.checksum, name = next.name, timeline = next.timeline))
        }
    }

    /** 设备时间明显不对（没对过时、电池耗尽过）时按收到的时刻往前推，并记住，重连后不变，免得同一份导入两次 */
    private fun startOf(value: Offer): Long {
        val now = session.clock.nowEpochMillis()
        if (value.startTs in EARLIEST..now + 600_000) return value.startTs
        val key = START + value.id
        return session.store.getString(key)?.toLongOrNull()
            ?: (now - value.realMillis).also { session.store.putString(key, it.toString()); session.log(LogLevel.Warn, "implausible start time") }
    }

    /** 等设备给出下一份；它说全部给完了返回 null */
    private suspend fun nextOffer(): Offer? {
        var failed = 0
        while (true) {
            offer.value?.let { return it }
            var current = batch.value
            if (current?.status == null) {
                if (current == null) {
                    // 编号不能重复用，用过的会被当成重发
                    current = Batch(requestId(), null)
                    batch.value = current
                    val id = current.id
                    val reply = ask(15_000, { it.text("type") == "sync_now_result" && it.text("request_id") == id }) { send(DayoTagProtocol.syncNow(id)) }
                    // busy：设备已经在给了，继续等它的下一份
                    if (reply?.text("status") == "failed") { batch.value = null; throw DeviceException(ErrorCode.BusyRetry, "sync refused") }
                    if (reply?.text("status") == "busy") {
                        withTimeoutOrNull(10_000) { offer.filterNotNull().first() }
                        batch.value = null
                        if (offer.value == null && ++failed > 3) throw DeviceException(ErrorCode.BusyRetry, "sync busy")
                        continue
                    }
                }
                withTimeoutOrNull(50_000) { combine(offer, batch) { a, b -> a != null || b?.status != null }.first { it } }
                    ?: throw DeviceException(ErrorCode.Timeout, "next recording")
                continue
            }
            batch.value = null
            if (owed) { owed = false; continue }
            // 有临时跳过的录音时设备也会说没做完，但能给的已经给完
            if (current.status == "ok" || session.store.getString(SKIPPED) != null) return null
            if (++failed > 1) throw DeviceException(ErrorCode.BusyRetry, "sync ${current.status?.take(24)}")
        }
    }

    override fun read(file: RecordingFile, fromOffset: Long): Flow<ByteArray> = flow {
        requireMine()
        var target = handed?.takeIf { it.id == file.id } ?: throw DeviceException(ErrorCode.NotFound)
        if (fromOffset !in 0..target.size) throw DeviceException(ErrorCode.BadArgs, "offset")
        if (opened == target.id) target = offerAgain(target)
        while (chunks.tryReceive().isSuccess) Unit
        opened = target.id
        send(DayoTagProtocol.ready(target, fromOffset))
        var at = fromOffset
        var started = false
        var rewinding = false
        var stalls = 0
        var buffer = ByteArray(0)
        while (at < target.size) {
            val chunk = withTimeoutOrNull(8_000) { chunks.receive() }
            if (chunk == null) {
                // 还没来过数据时设备不认 retry，要重发 ready
                if (++stalls > 2) throw DeviceException(ErrorCode.Timeout, "no data")
                send(if (started) DayoTagProtocol.retry(target, at) else DayoTagProtocol.ready(target, at))
                continue
            }
            started = true
            val end = chunk.offset + chunk.data.size
            if (end > target.size) throw DeviceException(ErrorCode.ProtocolError, "past end")
            if (chunk.offset > at) {
                // 中间丢了一块：请设备从断点重发，已在路上的后续块不用管
                if (!rewinding) { rewinding = true; send(DayoTagProtocol.retry(target, at)) }
                continue
            }
            if (end <= at) continue
            stalls = 0; rewinding = false
            buffer += chunk.data.copyOfRange((at - chunk.offset).toInt(), chunk.data.size)
            at = end
            // 每次交出都会落盘；攒够半个发送窗口再交，既不停顿也不频繁写盘
            if (buffer.size >= BLOCK || at == target.size) {
                emit(buffer); buffer = ByteArray(0)
                send(DayoTagProtocol.chunk(target, at))
            }
        }
        awaitEnd(target)
    }

    private suspend fun awaitEnd(target: Offer) {
        withTimeoutOrNull(10_000) { ended.first { it == target.id } } ?: throw DeviceException(ErrorCode.Timeout, "file end")
    }
    /** 同一份要重读：让设备收回去再给一次。它先给了别的就算这份没拿到，留到下次 */
    private suspend fun offerAgain(target: Offer): Offer {
        release(target)
        val again = nextOffer()
        if (again?.id != target.id) { handed = null; throw DeviceException(ErrorCode.NotFound, "offered another") }
        return again
    }
    /** 让设备收回当前这份；进行中的一批会以 failed 结束，之后要重新发起 */
    private suspend fun release(target: Offer) {
        val running = batch.value?.status == null && batch.value != null
        offer.value = null; ended.value = null; opened = null
        send(DayoTagProtocol.error(target))
        if (running) withTimeoutOrNull(5_000) { batch.first { it?.status != null } }
        batch.value = null
    }
    private suspend fun giveUp(target: Offer) {
        handed = null
        if (offer.value?.id != target.id) return
        session.log(LogLevel.Warn, "skip one recording")
        session.store.putString(SKIPPED, "1")
        val id = requestId()
        ask(5_000, { it.text("type") == "skip_result" && it.text("request_id") == id }) { send(DayoTagProtocol.skipAdd(id, target)) }
        release(target)
    }

    override suspend fun confirm(file: RecordingFile, checksum: ByteArray?) {
        requireMine()
        val target = handed?.takeIf { it.id == file.id } ?: throw DeviceException(ErrorCode.NotFound)
        handed = null
        // 设备还没听到“存好了”时，它下一轮会再给这份：估出来的时间要留着，不然重算出另一个时间，导入两次
        if (offer.value?.id != target.id) { owed = true; return }
        acknowledge(target)
        session.store.putString(START + target.id, null)
    }
    /** 设备只认刚发完那份的 done */
    private suspend fun acknowledge(target: Offer) {
        if (ended.value != target.id) {
            // 从末尾开始要，等于不重传内容
            opened = target.id
            send(DayoTagProtocol.ready(target, target.size))
            awaitEnd(target)
        }
        // 先清空再回 done：设备收到后马上就会给下一份
        offer.value = null; ended.value = null; opened = null
        send(DayoTagProtocol.done(target))
    }
    override suspend fun delete(file: RecordingFile) = throw DeviceException(ErrorCode.Unsupported)

    private companion object {
        const val TOKEN = "token"
        const val SKIPPED = "skipped"
        const val START = "start:"
        const val BLOCK = 8_192
        const val EARLIEST = 1_577_836_800_000L
    }
}
