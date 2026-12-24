package app.resound.audio

import app.resound.diagnostics.FailureNotes

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.*
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal class ExternalAudioSource(
    private val context: Context,
    private val device: InputDevice,
    private val port: AudioDeviceInfo,
    private val onOpenChanged: (Boolean) -> Unit = {},
    private val readDurationMillis: () -> Int = { CaptureReadPolicy.INTERACTIVE_MS },
) : LiveMicSource, AudioTimeline {
    override val id = device.key
    override val displayName = device.name
    override var frameEpochMillis: Long? = null
        private set
    override var clockRevision = 0
        private set
    override fun events() = events(false)
    override fun captureEvents() = events(true)
    private fun events(borrowFrames: Boolean): Flow<AudioEvent> {
        val recording = RoutedRecording(context, { port }, device.kind, readDurationMillis, onOpenChanged = onOpenChanged)
        return recording.events(borrowFrames).onEach { frameEpochMillis = recording.frameEpochMillis; clockRevision = recording.clockRevision }
    }
    override val frameArchiveId: String? get() = null
    override fun processed(samples: Int) {}
    override fun finished(discarded: Boolean) {}
}

/** 手机和外接共用礼让/释放逻辑，只有设备、音源及原生格式不同。 */
internal class RoutedRecording(
    private val context: Context,
    private val target: () -> AudioDeviceInfo?,
    private val kind: InputKind,
    private val readDurationMillis: () -> Int = { CaptureReadPolicy.INTERACTIVE_MS },
    private val wallMillis: () -> Long = System::currentTimeMillis,
    private val onOpenChanged: (Boolean) -> Unit,
) {
    private val bluetooth = kind == InputKind.BluetoothCall || kind == InputKind.BluetoothLe
    var frameEpochMillis: Long? = null
        private set
    /** 卡 372：见 [AudioTimeline.clockRevision] */
    @Volatile var clockRevision = 0
        private set
    fun events(borrowFrames: Boolean = false): Flow<AudioEvent> = flow {
        fun permitted(permission: String) = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        if (!permitted(Manifest.permission.RECORD_AUDIO) ||
            bluetooth && Build.VERSION.SDK_INT >= 31 && !permitted(Manifest.permission.BLUETOOTH_CONNECT))
            throw AudioSourceException(AudioSourceException.Reason.NoPermission)
        val manager = context.getSystemService(AudioManager::class.java)
        // 卡 112：蓝牙要占通话模式，占着时别的应用（如语音输入法）拿不到话筒。
        // 发现别人要录音就整轮让出（释放录音和通话路由），等别人用完再接回来；手机麦克风由系统自动礼让，只在电话和网络通话被静音时才整轮放开。
        while (true) {
            waitForNetworkCall(manager)
            waitForCall(manager)
            if (bluetooth) while (CaptureHealth.othersRecording(manager)) { report(MicYield.OTHER_APP); delay(1_000) }
            val yielded = recordOnce(manager, borrowFrames)
            if (!yielded) return@flow
        }
    }.catch { error ->
        // Flow.catch 只处理采集上游错误。切段和写文件的异常仍交给各自调用方。
        throw when (error) {
            is CancellationException -> error
            is SecurityException -> AudioSourceException(AudioSourceException.Reason.NoPermission, error.message)
            is IllegalArgumentException, is IllegalStateException -> AudioSourceException(AudioSourceException.Reason.Unknown, error.message)
            else -> error
        }
    }

    /** 普通电话响铃到挂断期间不打开录音。挂断后再等 1 秒，让系统收回通话线路。 */
    private suspend fun FlowCollector<AudioEvent>.waitForCall(manager: AudioManager) {
        if (!MicYield.phoneCall(manager.mode)) { ignoreCallUntilNormal = false; return }
        if (ignoreCallUntilNormal) return
        var since = SystemClock.elapsedRealtime()
        CallYieldLog.note("让出", manager.mode, kind)
        while (true) {
            while (MicYield.phoneCall(manager.mode) && SystemClock.elapsedRealtime() - since < MicYield.CALL_LIMIT_MS) {
                report(MicYield.IN_CALL); delay(500)
            }
            // 只有等满上限仍在通话状态才算卡住；等线路的 1 秒里新来的电话照常让出
            if (MicYield.phoneCall(manager.mode)) { ignoreCallUntilNormal = true; break }
            delay(1_000)
            if (!MicYield.phoneCall(manager.mode)) break
            since = SystemClock.elapsedRealtime() // 上限按单通电话算，新来的电话重新计时
        }
        CallYieldLog.note("恢复", manager.mode, kind)
    }

    /** 卡 367：网络通话里被系统静音而放开麦克风后，等通话结束再接着录 */
    private suspend fun FlowCollector<AudioEvent>.waitForNetworkCall(manager: AudioManager) {
        if (!releasedForNetworkCall) return
        releasedForNetworkCall = false
        CallYieldLog.note("网络通话让出", manager.mode, kind)
        val hold = NetworkCallHold(SystemClock.elapsedRealtime())
        report(MicYield.IN_CALL)
        while (hold.waiting(manager.mode, CaptureHealth.othersRecording(manager), SystemClock.elapsedRealtime())) delay(500)
        delay(1_000)
        CallYieldLog.note("网络通话恢复", manager.mode, kind)
    }

    private var releasedForNetworkCall = false

    /** 等满上限仍显示通话时，按卡住处理照常录，直到模式恢复正常 */
    private var ignoreCallUntilNormal = false

    /** 录一轮；为电话或（蓝牙）别的应用让出话筒时返回 true（外层等别人用完再来），其余结束方式照旧抛异常或返回 false。 */
    private suspend fun FlowCollector<AudioEvent>.recordOnce(manager: AudioManager, borrowFrames: Boolean): Boolean {
        var record: AudioRecord? = null
        var ownsCommunication = false
        var requestedCommunication = false
        val signals = MicSignals(manager)
        fun yieldReason(): String? = MicYield.whileOpen(signals.silenced) { MicYield.inCall(manager.mode, ownsCommunication) }
        try {
            val port = target() ?: throw AudioSourceException(AudioSourceException.Reason.Disconnected, "输入已断开")
            if (bluetooth) {
                manager.mode = AudioManager.MODE_IN_COMMUNICATION
                ownsCommunication = true
                requestedCommunication = true
                if (Build.VERSION.SDK_INT >= 31) {
                    // API 要求传输出端口，系统自动配对输入端口，不能把输入 id 传进去。
                    val sink = manager.availableCommunicationDevices.firstOrNull { candidate ->
                        candidate.type == port.type && if (port.address.isNotBlank()) candidate.address == port.address
                        else candidate.productName.toString() == port.productName.toString()
                    } ?: throw AudioSourceException(AudioSourceException.Reason.Disconnected, "没有匹配的蓝牙通话设备")
                    if (!manager.setCommunicationDevice(sink))
                        throw AudioSourceException(AudioSourceException.Reason.Busy, "蓝牙通话路由未获接受")
                } else {
                    @Suppress("DEPRECATION")
                    manager.startBluetoothSco()
                }
            }
            val opened = withContext(Dispatchers.IO) { open(port, bluetooth).also { record = it } }
            signals.attach(opened)
            onOpenChanged(true)
            val converter = PcmInputConverter(opened.sampleRate, opened.channelCount)
            // 阻塞读每批切换一次 IO；转换和帧消费在同一协程，帧缓冲可在回调返回后复用。
            val buffer = ShortArray(CaptureReadPolicy.samples(opened.sampleRate, opened.channelCount, CaptureReadPolicy.BATCH_MS))
            val clock = PcmBatchClock(opened.sampleRate, opened.channelCount, wallMillis)
            var borrowed: AudioEvent.Frame? = null
            val consume: suspend (ShortArray) -> Unit = { samples ->
                val frame = if (borrowFrames) borrowed ?: AudioEvent.Frame(samples).also { borrowed = it }
                    else AudioEvent.Frame(samples.copyOf())
                frameEpochMillis = clock.nextFrame(samples.size)
                emit(frame)
            }
            var verified = false
            var routeDeadline = SystemClock.elapsedRealtime() + 2_000
            var lastDataAt = SystemClock.elapsedRealtime()
            val zeros = CaptureHealth.ZeroWatch()
            val readStartedAt = java.util.concurrent.atomic.AtomicLong(0)
            val stalled = java.util.concurrent.atomic.AtomicBoolean(false)
            var yielded = false
            coroutineScope {
                // 阻塞读在设备不出声时会一直等；看门狗超时没返回就停掉录音让它返回。取消时同样靠它解开阻塞。
                // 卡 112：让麦期间也要有上限，否则读卡死时永远出不来（原来让麦期间不计时）。
                val watchdog = launch(Dispatchers.IO) {
                    try {
                        while (true) {
                            delay(500)
                            val started = readStartedAt.get()
                            if (started == 0L) continue
                            val limit = if (yieldReason() != null) CaptureHealth.STALL_YIELDING_MS else CaptureHealth.STALL_MS
                            if (SystemClock.elapsedRealtime() - started > limit && readStartedAt.get() == started) { stalled.set(true); runCatching {
                                // 仅释放/清除临时资源；失败不改变已确定的业务结果，可忽略。
                                 opened.stop() }; break }
                        }
                    } finally { if (!stalled.get()) runCatching {
                        // 仅释放/清除临时资源；失败不改变已确定的业务结果，可忽略。
                         opened.stop() } }
                }
                try {
                    while (currentCoroutineContext().isActive) {
                        signals.refresh()
                        if (!signals.phoneCall) ignoreCallUntilNormal = false
                        if (signals.phoneCall && !ignoreCallUntilNormal) { yielded = true; break }
                        if (bluetooth && signals.othersRecording) { yielded = true; break }
                        val wait = yieldReason()
                        val wasBusy = reported != null
                        report(wait)
                        if (!bluetooth && wait == MicYield.IN_CALL && manager.mode == AudioManager.MODE_IN_COMMUNICATION) {
                            releasedForNetworkCall = true; yielded = true; break
                        }
                        if (wait != null) {
                            converter.reset(); clock.reset(); verified = false; zeros.reset()
                            routeDeadline = SystemClock.elapsedRealtime() + 2_000
                            lastDataAt = SystemClock.elapsedRealtime()
                        } else if (wasBusy) routeDeadline = SystemClock.elapsedRealtime() + 2_000
                        val count = CaptureReadPolicy.samples(opened.sampleRate, opened.channelCount, readDurationMillis())
                        val n = withContext(Dispatchers.IO) {
                            readStartedAt.set(SystemClock.elapsedRealtime())
                            try {
                                opened.read(buffer, 0, count, AudioRecord.READ_BLOCKING).also { read ->
                                    if (read > 0 && wait == null && clock.readCompleted(read)) {
                                        clockRevision++
                                        CaptureClockLog.note(clock.lastDriftMillis, kind)
                                    }
                                }
                            } finally { readStartedAt.set(0) }
                        }
                        if (stalled.get()) throw AudioSourceException(AudioSourceException.Reason.Disconnected, "输入设备没有送来声音")
                        if (n < 0) throw AudioSourceException(if (n == AudioRecord.ERROR_DEAD_OBJECT)
                            AudioSourceException.Reason.Disconnected else AudioSourceException.Reason.Unknown, "AudioRecord read=$n")
                        val routed = signals.routed
                        val matches = if (kind == InputKind.Phone) routed?.type == AudioDeviceInfo.TYPE_BUILTIN_MIC else routed?.id == port.id
                        if (wait == null) {
                            if (!matches) {
                                converter.reset(); clock.reset(); zeros.reset()
                                if (verified || SystemClock.elapsedRealtime() >= routeDeadline)
                                    throw AudioSourceException(AudioSourceException.Reason.Disconnected, "实际输入不是指定麦克风")
                            } else {
                                verified = true
                                if (n > 0) {
                                    val now = SystemClock.elapsedRealtime()
                                    lastDataAt = now
                                    // 卡 112：读到数据不等于有声音。连续全零超过上限按故障处理，交给采集服务重开。
                                    if (zeros.accept(buffer, n, now))
                                        throw AudioSourceException(AudioSourceException.Reason.Disconnected, CaptureHealth.ZERO_PCM)
                                    converter.consumeFrames(buffer, n, consume)
                                }
                                if (SystemClock.elapsedRealtime() - lastDataAt > 2_000)
                                    throw AudioSourceException(AudioSourceException.Reason.Disconnected, "输入设备没有送来声音")
                            }
                        }
                        // 正常情况下阻塞读自己控制节奏；个别系统读到 0 不等待时才歇一下，防止空转
                        if (n == 0) delay(10)
                    }
                } finally { watchdog.cancel() }
            }
            return yielded
        } finally {
            try {
                withContext(NonCancellable + Dispatchers.IO) {
                    record?.let { runCatching { it.stop() }; it.release() }
                }
            } finally {
                onOpenChanged(false)
                if (requestedCommunication) {
                    if (Build.VERSION.SDK_INT >= 31) runCatching {
                        // 仅释放/清除临时资源；失败不改变已确定的业务结果，可忽略。
                         manager.clearCommunicationDevice() }
                    else { @Suppress("DEPRECATION") runCatching {
                        // 仅释放/清除临时资源；失败不改变已确定的业务结果，可忽略。
                         manager.stopBluetoothSco() } }
                }
                // MODE_NORMAL 释放本进程的模式请求；不能恢复读到的全局模式，
                // 否则前一轮残留的通信模式会被重新申请，回放持续走听筒。
                if (ownsCommunication) runCatching {
                    // 仅释放/清除临时资源；失败不改变已确定的业务结果，可忽略。
                     manager.mode = AudioManager.MODE_NORMAL }
                signals.close()
            }
        }
    }

    /** 最近一次报给采集服务的让麦原因；每次 events() 都新建 RoutedRecording，所以按实例记即可 */
    private var reported: String? = null
    private suspend fun FlowCollector<AudioEvent>.report(next: String?) {
        if (next != reported) {
            reported = next
            frameEpochMillis = null
            emit(if (next == null) AudioEvent.Available else AudioEvent.Busy(next))
        }
    }

    @androidx.annotation.RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun open(port: AudioDeviceInfo, bluetooth: Boolean): AudioRecord {
        val rates = (listOf(AudioSource.SAMPLE_RATE) + port.sampleRates.toList() + listOf(48_000, 44_100, 32_000, 8_000)).distinct().filter { it > 0 }
        val channels = (listOf(1) + port.channelCounts.toList() + listOf(2)).distinct().filter { it in 1..2 }
        val sources = if (bluetooth) listOf(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            else listOf(MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.VOICE_RECOGNITION)
        for (source in sources) for (rate in rates) for (count in channels) {
            var record: AudioRecord? = null
            var keep = false
            try {
                val mask = if (count == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
                val minimum = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
                if (minimum <= 0) continue
                record = AudioRecord.Builder().setAudioSource(source).setAudioFormat(AudioFormat.Builder()
                    .setSampleRate(rate).setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(maxOf(minimum, rate * count * 2)).build()
                if (record.state != AudioRecord.STATE_INITIALIZED || !record.setPreferredDevice(port)) continue
                OwnRecordingSessions.add(record.audioSessionId)
                record.startRecording()
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { keep = true; return record }
            } catch (caught: IllegalArgumentException) {
                FailureNotes.record("audio/ExternalAudioSource.kt:217", caught)
                /* 下一种原生格式 */ }
            catch (caught: IllegalStateException) {
                FailureNotes.record("audio/ExternalAudioSource.kt:218", caught)
                /* 下一种原生格式 */ }
            finally { if (!keep) record?.let { runCatching {
                // 仅释放/清除临时资源；失败不改变已确定的业务结果，可忽略。
                 it.stop() }; it.release() } }
        }
        throw AudioSourceException(AudioSourceException.Reason.Busy, "无法打开输入设备")
    }
}

/**
 * 被系统静音、实际路由两项由系统回调推送，收音循环只读缓存，不每圈去问系统。
 * 每 2 秒再主动核对一次，防个别系统漏发回调。
 */
private class MicSignals(private val manager: AudioManager) : AutoCloseable {
    @Volatile var silenced = false
        private set
    @Volatile var routed: AudioDeviceInfo? = null
        private set
    /** 卡 112：有别的应用在录音（不含本应用自己的录音和系统唤醒词） */
    @Volatile var othersRecording = false
        private set
    /** 卡 346：普通电话响铃或接通。安卓 12 起由系统立即通知，更早的靠每次核对 */
    @Volatile var phoneCall = false
        private set
    private var record: AudioRecord? = null
    private var checkedAt = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val recordings = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
            val id = record?.audioSessionId ?: return
            configs.firstOrNull { it.clientAudioSessionId == id }?.let { silenced = it.isClientSilenced }
            othersRecording = CaptureHealth.others(configs)
        }
    }
    private val routing = AudioRouting.OnRoutingChangedListener { routed = it.routedDevice }
    private val modes: Any? = if (Build.VERSION.SDK_INT >= 31)
        AudioManager.OnModeChangedListener { phoneCall = MicYield.phoneCall(it) } else null
    init {
        manager.registerAudioRecordingCallback(recordings, handler)
        if (Build.VERSION.SDK_INT >= 31) manager.addOnModeChangedListener(handler::post, modes as AudioManager.OnModeChangedListener)
    }
    fun attach(opened: AudioRecord) {
        record = opened
        opened.addOnRoutingChangedListener(routing, handler)
        checkedAt = 0L; refresh()
    }
    fun refresh() {
        val opened = record ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - checkedAt < 2_000) return
        checkedAt = now
        // 卡 112：查不到配置（null）不等于没被静音，保留回调给的值，免得刚被占就误报“已恢复”
        opened.activeRecordingConfiguration?.let { silenced = it.isClientSilenced }
        routed = opened.routedDevice
        phoneCall = MicYield.phoneCall(manager.mode)
        othersRecording = CaptureHealth.othersRecording(manager)
    }
    override fun close() {
        manager.unregisterAudioRecordingCallback(recordings)
        if (Build.VERSION.SDK_INT >= 31) manager.removeOnModeChangedListener(modes as AudioManager.OnModeChangedListener)
        record?.removeOnRoutingChangedListener(routing)
    }
}
