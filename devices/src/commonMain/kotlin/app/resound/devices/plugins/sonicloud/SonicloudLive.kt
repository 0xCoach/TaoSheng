package app.resound.devices.plugins.sonicloud

import app.resound.audio.PcmInputConverter
import app.resound.devices.driver.*
import app.resound.devices.plugins.sonicloud.SonicloudProtocol.Frame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** 接收通道在发送启动命令前建立，首包可能先于 frames 的订阅到达。 */
internal class SonicloudLive(
    private val session: DriverSession,
    private val status: MutableStateFlow<DeviceStatusModel>,
    private val sendAudio: suspend (Int) -> Unit,
    private val currentFile: suspend () -> String?,
) : LiveAudio {
    private class Run(requested: Boolean) {
        val incoming = Channel<Frame>(64)
        val awaitingName = MutableStateFlow(requested)
        val owned = MutableStateFlow<String?>(null)
        val aligned = MutableStateFlow(false)
        val held = MutableStateFlow(false)
    }
    private val lifecycle = Mutex()
    private val active = MutableStateFlow<Run?>(null)
    private val pending = MutableStateFlow<Map<String, List<MillisRange>>>(emptyMap())

    fun requireIdle() {
        if (active.value != null) throw DeviceException(ErrorCode.StateConflict)
    }

    override suspend fun start() = lifecycle.withLock {
        requireIdle()
        // 设备自己在录、用户暂停、状态未知时只监听，不能重新开一份或自动解除暂停。
        val request = status.value.recording == RecordingState.Stopped && session.store.getString(HOLD) == null
        val run = Run(request)
        active.value = run
        try {
            if (request) sendAudio(0)
        } catch (e: Exception) {
            active.compareAndSet(run, null)
            run.incoming.close()
            throw e
        }
    }

    override suspend fun stop() = lifecycle.withLock {
        val run = active.getAndUpdate { null } ?: return@withLock
        run.incoming.close()
        val owned = run.owned.value ?: return@withLock
        // 只结束本次请求启动、且重新核对仍为同一文件的录音。断连时不能推断设备状态。
        try {
            withTimeoutOrNull(2_500) {
                if (currentFile() == owned && status.value.recording == RecordingState.Recording) sendAudio(2)
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { session.log(LogLevel.Warn, "live stop unconfirmed") }
        Unit
    }

    fun button(command: Int) {
        when (command) {
            1, 7 -> state(RecordingState.Recording)
            3 -> state(RecordingState.Stopped)
            5 -> state(RecordingState.Paused)
        }
    }

    fun lostPosition() { active.value?.aligned?.value = false }

    private fun state(value: RecordingState) {
        status.update { it.copy(recording = value) }
        if (value == RecordingState.Recording) {
            if (session.store.getString(HOLD) != null) session.store.putString(HOLD, null)
        } else {
            val run = active.value ?: return
            run.held.value = true
            session.store.putString(HOLD, "1")
            run.owned.value = null
            run.awaitingName.value = false
            run.incoming.close(DeviceException(ErrorCode.StateConflict, "recorder held"))
        }
    }

    fun receive(frame: Frame) {
        if (frame.command == 4) {
            when (frame.body.firstOrNull()?.toInt()) {
                0 -> state(RecordingState.Recording)
                1 -> state(RecordingState.Paused)
                2 -> state(RecordingState.Stopped)
            }
            return
        }
        val run = active.value ?: return
        if (run.held.value) return
        when (frame.command) {
            0 -> {
                val name = SonicloudProtocol.clean(frame.body).takeIf { it.isNotBlank() && it.length <= 128 }
                if (run.awaitingName.compareAndSet(true, false)) {
                    run.owned.value = name
                    // 只有本次启动后刚创建、时间可核对的文件才能从零计数。旧录音仅监听。
                    val start = name?.let(SonicloudProtocol::localTime)
                    val now = session.clock.nowEpochMillis() + session.clock.zoneOffsetMinutes() * 60_000L
                    run.aligned.value = start != null && start in (now - 5_000)..(now + 5_000) && !frame.discontinuous
                } else {
                    // 文件轮转或设备主动开录，旧的文件偏移不再适用。
                    run.owned.value = null
                    run.aligned.value = false
                }
                state(RecordingState.Recording)
            }
            1 -> {
                if (frame.body.isNotEmpty() && frame.body.size % SonicloudProtocol.FRAME == 0 &&
                    status.value.recording != RecordingState.Recording) state(RecordingState.Recording)
                if (run.awaitingName.getAndUpdate { false } || frame.discontinuous) run.aligned.value = false
                if (run.incoming.trySend(frame).isFailure)
                    run.incoming.close(DeviceException(ErrorCode.Timeout, "audio queue full"))
            }
        }
    }

    override val frames: Flow<AudioChunk> = flow {
        val run = active.value ?: throw DeviceException(ErrorCode.StateConflict)
        val converter = PcmInputConverter(16_000, 1)
        var emitted = 0L
        var heard = false
        var packetsWithoutPcm = 0
        var silent = 0
        var decoder: OpusDecoder? = null
        try {
            while (active.value === run) {
                // 首包前由手机继续收音，已切到设备后若通知停住必须退回手机。
                val result = if (decoder == null) run.incoming.receiveCatching() else
                    withTimeoutOrNull(6_000) { run.incoming.receiveCatching() } ?: throw DeviceException(ErrorCode.Timeout, "audio stalled")
                result.exceptionOrNull()?.let { throw it }
                val frame = result.getOrNull() ?: break
                val bytes = frame.body
                if (bytes.isEmpty() || bytes.size % SonicloudProtocol.FRAME != 0)
                    throw DeviceException(ErrorCode.ProtocolError, "invalid live packet size")
                val codec = decoder ?: session.toolbox.opusDecoder(16_000, 1).also { decoder = it }
                for (at in bytes.indices step SonicloudProtocol.FRAME) {
                    val pcm = codec.decode(bytes.copyOfRange(at, at + SonicloudProtocol.FRAME))
                    packetsWithoutPcm = if (pcm.isEmpty()) packetsWithoutPcm + 1 else 0
                    if (packetsWithoutPcm >= 100) throw DeviceException(ErrorCode.ProtocolError, "decoder stalled")
                    for (out in converter.accept(pcm, pcm.size)) {
                        silent = if (out.all { it.toInt() == 0 }) silent + out.size else 0
                        if (silent >= 16_000 * 6) throw DeviceException(ErrorCode.ProtocolError, "zero audio")
                        val origin = run.owned.value?.takeIf { run.aligned.value }?.let { ChunkOrigin(it, emitted / 16) }
                        if (silent == 0) heard = true
                        if (heard) emit(AudioChunk(out, origin = origin))
                        emitted += out.size
                    }
                }
            }
        } finally { decoder?.close() }
    }

    /** 只登记人声检测确实处理过的样本，排队等待切换麦克风的部分仍可补传。 */
    override fun processed(origin: ChunkOrigin, samples: Int) {
        if (samples <= 0) return
        val range = MillisRange(origin.offsetMillis, origin.offsetMillis + samples / 16)
        pending.update { all -> all + (origin.fileId to merge(all[origin.fileId].orEmpty() + range)) }
    }

    override fun captureFinished(discarded: Boolean) {
        val captured = pending.getAndUpdate { emptyMap() }
        if (!discarded) for ((file, spans) in captured) {
            val merged = merge(coverage(file, Long.MAX_VALUE) + spans)
            session.store.putString("liveRanges:$file", merged.joinToString(";") { "${it.fromMillis}:${it.toMillis}" })
        }
    }

    fun forgetCoverage(file: String) = session.store.putString("liveRanges:$file", null)

    fun coverage(file: String, duration: Long): List<MillisRange> =
        session.store.getString("liveRanges:$file").orEmpty().split(';').mapNotNull { span ->
            val from = span.substringBefore(':').toLongOrNull() ?: return@mapNotNull null
            val to = span.substringAfter(':').toLongOrNull() ?: return@mapNotNull null
            if (from < 0 || to <= from || to > duration) null else MillisRange(from, to)
        }

    private fun merge(spans: List<MillisRange>): List<MillisRange> = buildList {
        for (span in spans.sortedBy { it.fromMillis }) {
            val last = lastOrNull()
            if (last == null || span.fromMillis > last.toMillis) add(span)
            else set(lastIndex, MillisRange(last.fromMillis, maxOf(last.toMillis, span.toMillis)))
        }
    }

    private companion object { const val HOLD = "live:held" }
}
