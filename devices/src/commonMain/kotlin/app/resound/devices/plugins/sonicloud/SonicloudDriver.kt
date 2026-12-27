package app.resound.devices.plugins.sonicloud

import app.resound.devices.driver.*
import app.resound.devices.plugins.sonicloud.SonicloudProtocol.Entry
import app.resound.devices.plugins.sonicloud.SonicloudProtocol.Frame
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

/**
 * 声云录音卡、QS668（CB08）。只有选中实时输入并开始收音后才会请求录音。
 * 卡没有“已存好”的概念，涛声不会自动删；只有用户自己勾选并确认才删，一份一份删，删完重新列目录核对。
 */
class SonicloudDriver : DeviceDriver {
    override val meta = DriverMeta("sonicloud", DriverTier.Plugin, Stability.Trial, LocalizedText("SoniCloud / QS668 录音卡", "SoniCloud / QS668 recorder card"),
        aliases = listOf("声云", "QS668", "CB08", "SoniCloud"))

    override fun match(ad: Advertisement): MatchConfidence =
        if (SonicloudProtocol.SERVICE in ad.services) MatchConfidence.Certain else MatchConfidence.None

    /** 广播名就是型号：QS668 直接用型号，其余（如 CB08）前面加品牌 */
    override fun label(ad: Advertisement): String {
        val model = ad.name?.trim().orEmpty()
        return when {
            model.contains("QS668", ignoreCase = true) -> "$model 录音卡"
            model.contains("SoniCloud", ignoreCase = true) -> model
            else -> "SoniCloud 录音卡 $model".trim()
        }
    }

    override suspend fun open(session: DriverSession): DriverConnection {
        val identity = session.store.getString("platformIdentity") ?: throw DeviceException(ErrorCode.BadArgs, "platform identity missing")
        val connection = SonicloudConnection(session, identity)
        try { connection.initialize(); return connection }
        catch (e: Exception) { withContext(NonCancellable) { connection.close() }; throw e }
    }
}

internal class SonicloudConnection(private val session: DriverSession, platformIdentity: String) :
    DriverConnection, DeviceFiles, DeviceControls {
    private lateinit var scope: CoroutineScope
    private val frames = MutableSharedFlow<Frame>(extraBufferCapacity = 256)
    private val transfer = Channel<Frame>(Channel.UNLIMITED)
    private val receipts = Channel<Int>(Channel.UNLIMITED)
    private val failures = MutableSharedFlow<DeviceException>(replay = 1)
    private val mutableStatus = MutableStateFlow(DeviceStatusModel())
    private var sequence = 0
    private var listed = emptyMap<String, Entry>()

    override var identity = DeviceIdentity(DeviceId(platformIdentity), IdScope.PlatformLocal, model = "录音卡")
        private set
    override val capabilities = setOf(Capability.LiveAudio, Capability.Files, Capability.Battery, Capability.Storage, Capability.Clock)
    override val live = SonicloudLive(session, mutableStatus, sendAudio = { send(SonicloudProtocol.AUDIO, it) },
        currentFile = { writing(readRecording()) })
    override val files: DeviceFiles get() = this
    override val status = mutableStatus.asStateFlow()
    override val controls: DeviceControls get() = this
    override val settings: DeviceSettings? = null
    override val policy = DriverPolicy(newestFirst = true, exclusiveBackfill = true)
    override val binding: DeviceBinding? = null
    override val closed = failures.asSharedFlow()
    override val caps = FileCaps(resume = true, confirm = false, delete = true, checksum = null, reclaim = Reclaim.Never, exactSize = true, listMillis = 45_000)

    suspend fun initialize() {
        scope = CoroutineScope(currentCoroutineContext().minusKey(Job) + SupervisorJob())
        listen(SonicloudProtocol.NOTIFY, required = true)
        listen(SonicloudProtocol.KEYS, required = false)
        // 官方 SDK 对收到的每一帧都回一个同序号的应答；单独排队，不耽误收数据
        scope.launch { for (seq in receipts) try { write(SonicloudProtocol.frame(seq, SonicloudProtocol.KEY, null)) }
            catch (e: CancellationException) { throw e } catch (_: Exception) { /* 应答没发出去不影响已收到的内容 */ } }
        // 用同一个服务编号的不一定是这种卡：答得上电量才算
        val battery = ask(SonicloudProtocol.CONTROL, 3, 4, attempts = 3) ?: throw DeviceException(ErrorCode.Timeout, "battery")
        if (session.store.getString(SINCE) == null) session.store.putString(SINCE, (session.clock.nowEpochMillis() - DAY).toString())
        syncTime()
        readBattery(battery)
        ask(SonicloudProtocol.CONTROL, 10, 11)?.let { reply ->
            val version = SonicloudProtocol.clean(reply.body).filter { it in ' '..'~' }.take(24)
            if (version.isNotEmpty()) identity = identity.copy(firmware = listOf(PartVersion(1, version)))
        }
        readStorage(); readRecording()
    }

    private fun listen(characteristic: String, required: Boolean) {
        val parser = SonicloudProtocol.Parser()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                session.link.notifications(SonicloudProtocol.SERVICE, characteristic).collect { bytes ->
                    for (frame in parser.feed(bytes)) {
                        receipts.send(frame.seq)
                        // 主通道中间可能穿插电量等通知，不能只检查音频包本身的跳号。
                        if (frame.discontinuous && characteristic == SonicloudProtocol.NOTIFY) live.lostPosition()
                        when {
                            frame.type == SonicloudProtocol.AUDIO -> live.receive(frame)
                            frame.type == SonicloudProtocol.KEY && frame.command in setOf(1, 3, 5, 7) -> live.button(frame.command)
                            frame.type == SonicloudProtocol.FILES && frame.command in 3..5 -> transfer.send(frame)
                            else -> frames.emit(frame)
                        }
                    }
                }
                if (required) failures.emit(DeviceException(ErrorCode.Disconnected))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (required) failures.emit(e as? DeviceException ?: DeviceException(ErrorCode.Disconnected, cause = e))
                else session.log(LogLevel.Warn, "no key channel")
            }
        }
    }

    /** 整条命令一次写入：拆开后卡会认错文件名 */
    private suspend fun write(bytes: ByteArray) {
        if (bytes.size > session.link.maxWriteLength(false)) throw DeviceException(ErrorCode.WriteTooLong, "command ${bytes.size}")
        session.link.write(SonicloudProtocol.SERVICE, SonicloudProtocol.WRITE, bytes, withResponse = false)
    }
    private suspend fun send(type: Int, command: Int, body: ByteArray = ByteArray(0)) = write(SonicloudProtocol.frame(sequence++ and 255, type, command, body))
    private suspend fun ask(type: Int, command: Int, reply: Int, attempts: Int = 1, body: ByteArray = ByteArray(0)): Frame? = coroutineScope {
        repeat(attempts) {
            val answer = async(start = CoroutineStart.UNDISPATCHED) { frames.first { it.type == type && it.command == reply && it.body.isNotEmpty() } }
            try { send(type, command, body); withTimeoutOrNull(4_000) { answer.await() }?.let { return@coroutineScope it } } finally { answer.cancel() }
        }
        null
    }

    private fun readBattery(reply: Frame) {
        val value = reply.body[0].toInt() and 255
        // 110 只表示正在充电，不带百分比
        mutableStatus.update { it.copy(batteries = listOf(BatteryPart(1, percent = value.takeIf { it <= 100 },
            charging = value == 110, readAtMillis = session.clock.nowEpochMillis()))) }
    }
    private suspend fun readStorage() {
        val body = ask(SonicloudProtocol.CONTROL, 1, 2)?.body?.takeIf { it.size >= 8 } ?: return
        mutableStatus.update { it.copy(storage = StorageInfo(SonicloudProtocol.le(body, 4, 4) * 1024, SonicloudProtocol.le(body, 0, 4) * 1024)) }
    }
    /** 没收到答复时清空旧读数，不能据此推断设备已停止。 */
    private suspend fun readRecording(): RecordingState? {
        val state = when (ask(SonicloudProtocol.KEY, 19, 20)?.body?.get(0)?.toInt()) {
            1 -> RecordingState.Recording; 2 -> RecordingState.Stopped; 3 -> RecordingState.Paused; else -> null
        }
        mutableStatus.update { it.copy(recording = state) }
        return state
    }
    override suspend fun refresh() {
        readBattery(ask(SonicloudProtocol.CONTROL, 3, 4, attempts = 2) ?: throw DeviceException(ErrorCode.Timeout, "battery"))
        readStorage(); readRecording()
    }
    override suspend fun syncClock(epochMillis: Long, zoneOffsetMinutes: Int) = send(SonicloudProtocol.CONTROL, 0, SonicloudProtocol.time(epochMillis, zoneOffsetMinutes))

    // ---------- 时间 ----------

    /**
     * 卡按当地时间给文件命名，不带时区。记下每次对时用的时区，从哪个当地时刻起生效，
     * 以后换了时区，旧录音算出来的时间仍然不变，不会被当成新录音再导入一遍。
     */
    private suspend fun syncTime() {
        val now = session.clock.nowEpochMillis(); val offset = session.clock.zoneOffsetMinutes()
        syncClock(now, offset)
        val known = zones()
        if (known.isEmpty()) session.store.putString(ZONES, "${Long.MIN_VALUE}:$offset")
        else if (known.last().second != offset) session.store.putString(ZONES,
            (known + (now + offset * 60_000L to offset)).takeLast(40).joinToString(",") { "${it.first}:${it.second}" })
    }
    private fun zones() = session.store.getString(ZONES).orEmpty().split(',').mapNotNull { part ->
        val from = part.substringBefore(':').toLongOrNull(); val offset = part.substringAfter(':').toIntOrNull()
        if (from == null || offset == null) null else from to offset
    }
    private fun startOf(entry: Entry, duration: Long, first: Boolean): Long {
        val now = session.clock.nowEpochMillis()
        SonicloudProtocol.localTime(entry.name)?.let { local ->
            val zones = zones(); val offset = (zones.lastOrNull { it.first <= local } ?: zones.first()).second
            (local - offset * 60_000L).takeIf { it in EARLIEST..now + 600_000 }?.let { return it }
        }
        // 卡没对过时就录的：第一次连时已有的算旧录音，之后才出现的按刚录完算。记下来，下次不变
        val key = "start:${entry.name}:${entry.size}"
        return session.store.getString(key)?.toLongOrNull() ?: (if (first) requireNotNull(autoFrom()) - duration - 1 else now - duration)
            .also { session.store.putString(key, it.toString()) }
    }
    override fun autoFrom(): Long? = session.store.getString(SINCE)?.toLongOrNull()

    // ---------- 文件 ----------

    override suspend fun list(): List<RecordingFile> {
        live.requireIdle()
        val state = readRecording()
        val writing = writing(state)
        val entries = readList()
        val first = session.store.getString(LISTED) == null
        val now = session.clock.nowEpochMillis()
        // 有的固件能答“在录”，却不报文件名。试取格式也会发起下载，必须先排除可能还在写的文件。
        val uncertain = state != RecordingState.Stopped && entries.none { it.name == writing }
        val ready = entries.filter { entry ->
            if (entry.size <= MINIMUM || entry.name == writing) return@filter false
            if (!uncertain) return@filter true
            val duration = maxOf(entry.seconds * 1000, entry.opusDuration() ?: 0L)
            startOf(entry, duration, first) + duration < now - 120_000
        }
        if (session.store.getString(FORMAT) == null) ready.lastOrNull()?.let { probe(it) }
        val wavOnly = session.store.getString(FORMAT) == "wav"
        val result = ready.map { entry ->
            // 大小和时长对得上每秒 2000 字节的，才按公开的压缩格式取；对不上的让卡转成 WAV 再取
            val opus = if (wavOnly) null else entry.opusDuration()
            val duration = opus ?: entry.seconds * 1000
            RecordingFile(entry.name, FileState.Complete, entry.size.takeIf { opus != null }, if (opus != null) AudioFileFormat.Opus20 else AudioFileFormat.Wav,
                DeviceTime(startOf(entry, duration, first)), duration, name = entry.name,
                liveCovered = if (opus == null) emptyList() else live.coverage(entry.name, duration))
        }.filter { requireNotNull(it.durationMillis) > 0 }
            .sortedBy { it.start.epochMillis }
        listed = entries.associateBy { it.name }
        if (entries.isNotEmpty()) session.store.putString(LISTED, "1")
        return result
    }

    private fun Entry.opusDuration(): Long? {
        val real = size * 1000 / SonicloudProtocol.BYTES_PER_SECOND
        val listedMillis = seconds * 1000
        return real.takeIf { seconds == 0L || real in listedMillis * 8 / 10 - 5_000..listedMillis * 12 / 10 + 5_000 }
    }

    private suspend fun writing(state: RecordingState?): String? = if (state == null || state == RecordingState.Stopped) null
        else ask(SonicloudProtocol.KEY, 23, 24)?.let { SonicloudProtocol.clean(it.body).ifBlank { null } }

    private suspend fun readList(): List<Entry> = coroutineScope {
        val replies = Channel<Frame>(Channel.UNLIMITED)
        val listener = launch(start = CoroutineStart.UNDISPATCHED) { frames.collect { if (it.type == SonicloudProtocol.FILES && (it.command == 1 || it.command == 18)) replies.send(it) } }
        try {
            send(SonicloudProtocol.FILES, 0)
            val found = LinkedHashMap<String, Entry>(); var any = false
            while (true) {
                // 老固件不发结束标记，最后一帧之后安静一会儿就算完
                val frame = withTimeoutOrNull(if (any) 1_500L else 8_000L) { replies.receive() }
                if (frame == null) break // 空卡可能什么都不回；电量刚答过，连接是通的
                if (frame.command == 18) break
                any = true
                SonicloudProtocol.entries(frame.body).forEach { found[it.name] = it }
            }
            found.values.toList()
        } finally { listener.cancel() }
    }

    /** 第一次先试取一小段：能直接给压缩文件就用它，体积只有 WAV 的十六分之一 */
    private suspend fun probe(entry: Entry) {
        drain()
        send(SonicloudProtocol.FILES, 2, SonicloudProtocol.download("${entry.name}.opus", 0))
        val answer = withTimeoutOrNull(12_000) {
            var frame = transfer.receive()
            while (frame.command == 3) frame = transfer.receive()
            frame
        }
        stop()
        val format = when {
            answer == null -> return // 没答，先按压缩格式处理，下次再试
            answer.command == 5 -> if (answer.body.firstOrNull()?.toInt() == 1) "wav" else return
            answer.body.size >= 4 && answer.body.copyOf(4).decodeToString() == "RIFF" -> "wav"
            else -> "opus"
        }
        session.store.putString(FORMAT, format); session.log(LogLevel.Info, "file format $format")
    }
    private fun drain() { while (transfer.tryReceive().isSuccess) Unit }
    /** 让卡停下，把路上的数据收完再走 */
    private suspend fun stop() {
        send(SonicloudProtocol.FILES, 7)
        withTimeoutOrNull(3_000) { while (withTimeoutOrNull(400) { transfer.receive() } != null) Unit }
        drain()
    }

    override fun read(file: RecordingFile, fromOffset: Long): Flow<ByteArray> = flow {
        live.requireIdle()
        val entry = listed[file.id] ?: throw DeviceException(ErrorCode.NotFound)
        val raw = file.format == AudioFileFormat.Opus20
        val name = entry.name + if (raw) ".opus" else ".wav"
        var at = fromOffset
        // 收够多少才算完整：WAV 事先不知道大小，看文件头声明的长度
        var total = if (raw) entry.size else Long.MAX_VALUE
        var retries = 0
        var buffer = ByteArray(0)
        var finished = false
        try {
            while (!finished) {
                drain()
                // 现转的 WAV 不能确定续传位置算的是哪边，从头要，跳过已有的
                var skip = if (raw) 0L else at
                send(SonicloudProtocol.FILES, 2, SonicloudProtocol.download(name, if (raw) at else 0))
                var started = false
                var progressed = false
                var head = ByteArray(0)
                while (true) {
                    val frame = withTimeoutOrNull(12_000) { transfer.receive() } ?: throw DeviceException(ErrorCode.Timeout, "no data")
                    if (frame.command == 3) { started = true; continue }
                    // 中间丢了数据（丢的是最后一帧时，缺口出现在结束帧上）：停下，从丢的地方接着要
                    val ended = frame.command == 5 && frame.body.firstOrNull()?.toInt() == 0
                    if (started && frame.gap && (frame.command == 4 || ended && at < total)) {
                        retries = if (progressed) 1 else retries + 1
                        if (retries > 5) throw DeviceException(ErrorCode.Timeout, "too many gaps")
                        stop(); break
                    }
                    if (frame.command == 5) {
                        when (frame.body.firstOrNull()?.toInt()) {
                            0 -> finished = true
                            1 -> throw DeviceException(ErrorCode.NotFound, "file")
                            else -> throw DeviceException(ErrorCode.BusyRetry, "stopped ${frame.body.firstOrNull()}")
                        }
                        break
                    }
                    if (!started) continue // 上一次停下前还在路上的
                    var data = frame.body
                    if (!raw && head.size < 8) {
                        head += data.copyOf(minOf(8 - head.size, data.size))
                        if (head.size == 8) total = SonicloudProtocol.le(head, 4, 4) + 8
                    }
                    if (skip > 0) { val drop = minOf(skip, data.size.toLong()).toInt(); skip -= drop; data = data.copyOfRange(drop, data.size) }
                    if (data.isNotEmpty()) progressed = true
                    if (raw && at + data.size > entry.size) throw DeviceException(ErrorCode.ProtocolError, "past end")
                    buffer += data; at += data.size
                    if (buffer.size >= BLOCK) { val ready = buffer; buffer = ByteArray(0); emit(ready) }
                }
            }
            if (buffer.isNotEmpty()) emit(buffer)
        } finally {
            if (!finished) withContext(NonCancellable) { withTimeoutOrNull(1_000) { try { send(SonicloudProtocol.FILES, 7) } catch (_: Exception) { } } }
        }
    }
    override suspend fun confirm(file: RecordingFile, checksum: ByteArray?): Unit = throw DeviceException(ErrorCode.Unsupported)

    /**
     * 删一份。老固件不回结果，两种公开写法又分不清固件，所以不信应答，只看重新列出来的目录：
     * 这份没了、别的都还在，才算删掉。
     */
    override suspend fun delete(file: RecordingFile) {
        live.requireIdle()
        val state = readRecording()
        if (state != null && state != RecordingState.Stopped && writing(state).let { it == null || it == file.id }) throw DeviceException(ErrorCode.StateConflict)
        val before = readList()
        val entry = before.firstOrNull { it.name == file.id } ?: throw DeviceException(ErrorCode.NotFound)
        // 列表之后内容变了（同名的新录音），不删
        if (entry.size != listed[file.id]?.size) throw DeviceException(ErrorCode.StateConflict)
        val others = before.map { it.name }.toSet() - entry.name
        for (body in SonicloudProtocol.deletions(entry)) {
            val answer = ask(SonicloudProtocol.FILES, 8, 13, body = body)?.body?.first()?.toInt()
            var left = readList().map { it.name }.toSet()
            // 目录偶尔会丢一帧：少了别的，再列一次才下结论
            if (!left.containsAll(others)) left = readList().map { it.name }.toSet()
            if (!left.containsAll(others)) throw DeviceException(ErrorCode.ProtocolError, "list changed after delete")
            if (entry.name in left) continue
            // 只剩这一份时目录是空的，和“没答”分不开，要有明确答复
            if (left.isEmpty() && answer != 0) throw DeviceException(ErrorCode.Timeout, "delete not confirmed")
            listed = listed - entry.name
            session.store.putString("start:${entry.name}:${entry.size}", null)
            live.forgetCoverage(entry.name)
            return
        }
        throw DeviceException(ErrorCode.VendorError, "not deleted")
    }

    override suspend fun close() {
        live.stop()
        if (::scope.isInitialized) scope.coroutineContext.job.cancelAndJoin()
        receipts.close(); transfer.close()
    }

    private companion object {
        const val SINCE = "since"; const val ZONES = "zones"; const val FORMAT = "format"; const val LISTED = "listed"
        const val DAY = 86_400_000L
        const val EARLIEST = 1_577_836_800_000L // 2020 年
        const val BLOCK = 8_192
        /** 不到 1 秒的不算录音 */
        const val MINIMUM = SonicloudProtocol.BYTES_PER_SECOND
    }
}
