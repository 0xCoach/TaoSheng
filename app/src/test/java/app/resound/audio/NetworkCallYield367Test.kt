package app.resound.audio

import android.Manifest
import android.app.Application
import android.media.*
import android.os.Looper
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadows.*
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** 卡 367：微信等网络通话里被系统静音时，真的放开麦克风；挂断后自己接着录 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], manifest = Config.NONE, application = Application::class)
class NetworkCallYield367Test {
    private val comm = AudioManager.MODE_IN_COMMUNICATION

    @Test fun holdsWhileOthersRecordAndEndsWithTheCall() {
        val hold = NetworkCallHold(0, allowEarlyProbe = true)
        assertTrue(hold.waiting(comm, true, 0))
        assertTrue(hold.waiting(comm, true, 60 * 60_000L))
        assertFalse(hold.waiting(AudioManager.MODE_NORMAL, true, 60 * 60_000L + 500))
        // 中途来了普通电话：交给来电那套等
        assertFalse(NetworkCallHold(0, allowEarlyProbe = true).waiting(AudioManager.MODE_RINGTONE, true, 500))
    }

    @Test fun comesBackWhenNobodyRecordsEvenIfTheCallStateIsStuck() {
        val hold = NetworkCallHold(0, allowEarlyProbe = true)
        assertTrue(hold.waiting(comm, true, 0))
        assertTrue(hold.waiting(comm, false, 1_000))
        assertTrue("短暂空档不算结束", hold.waiting(comm, true, 2_500))
        assertTrue(hold.waiting(comm, false, 3_000))
        assertFalse(hold.waiting(comm, false, 3_000 + NetworkCallHold.QUIET_MS))
    }

    @Test fun retriesLaterAfterTheFirstProbeWasSilenced() {
        val hold = NetworkCallHold(0, allowEarlyProbe = false)
        assertTrue(hold.waiting(comm, false, 0))
        assertTrue(hold.waiting(comm, false, NetworkCallHold.UNSEEN_RETRY_MS - 1))
        assertFalse(hold.waiting(comm, false, NetworkCallHold.UNSEEN_RETRY_MS))
        assertFalse(NetworkCallHold(0, allowEarlyProbe = true).apply { waiting(comm, true, 0) }.waiting(comm, true, MicYield.CALL_LIMIT_MS))
    }

    @Test fun transientSilenceHasOneEarlyProbeOnlyAfterConfirmedQuiet() {
        val hold = NetworkCallHold(0, allowEarlyProbe = true)
        assertTrue(hold.waiting(comm, false, 0))
        assertTrue(hold.waiting(comm, null, 2_000))
        assertTrue(hold.waiting(comm, false, 3_000))
        assertTrue(hold.waiting(comm, false, 4_999))
        assertFalse(hold.waiting(comm, false, 5_000))
    }

    private fun config(session: Int, silenced: Boolean): AudioRecordingConfiguration {
        val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(16_000).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
        val effects = emptyArray<android.media.audiofx.AudioEffect.Descriptor>()
        return ReflectionHelpers.callConstructor(AudioRecordingConfiguration::class.java,
            from(Int::class.javaPrimitiveType, 0), from(Int::class.javaPrimitiveType, session), from(Int::class.javaPrimitiveType, MediaRecorder.AudioSource.MIC),
            from(AudioFormat::class.java, format), from(AudioFormat::class.java, format), from(Int::class.javaPrimitiveType, 0), from(String::class.java, ""),
            from(Int::class.javaPrimitiveType, 0), from(Boolean::class.javaPrimitiveType, silenced), from(Int::class.javaPrimitiveType, MediaRecorder.AudioSource.MIC),
            from(effects.javaClass, effects), from(effects.javaClass, effects))
    }
    private fun ownSession(): Int = ReflectionHelpers.getField<Set<Int>>(OwnRecordingSessions, "ids").last()

    private fun run(mode: Int, check: suspend (opens: AtomicInteger, closes: AtomicInteger, seen: List<AudioEvent>, manager: AudioManager, until: suspend (() -> Boolean) -> Unit) -> Unit) = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val manager = context.getSystemService(AudioManager::class.java)
        manager.mode = mode
        val port = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_MIC).build()
        // 模拟设备没填支持的采样率和声道，也没标明是输入设备
        val native = ReflectionHelpers.getField<Any>(port, "mPort")
        listOf("mSamplingRates", "mChannelMasks", "mChannelIndexMasks").forEach {
            ReflectionHelpers.setField(Class.forName("android.media.AudioPort"), native, it, IntArray(0))
        }
        ReflectionHelpers.setField(Class.forName("android.media.AudioPort"), native, "mRole", 1)
        val opens = AtomicInteger(); val closes = AtomicInteger(); val seen = CopyOnWriteArrayList<AudioEvent>()
        val ended = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val job = launch(Dispatchers.Default) {
            runCatching { RoutedRecording(context, { port }, InputKind.Phone) { if (it) opens.incrementAndGet() else closes.incrementAndGet() }
                .events().collect { if (it !is AudioEvent.Frame) seen.add(it) } }
                .onFailure { ended.set(it) }
        }
        val until: suspend (() -> Boolean) -> Unit = { done ->
            withTimeout(8_000) { while (!done()) { ended.get()?.let { throw AssertionError("录音提前结束", it) }; shadowOf(Looper.getMainLooper()).idle(); delay(10) } }
        }
        try {
            until { opens.get() == 1 }
            check(opens, closes, seen, manager, until)
        } finally { job.cancelAndJoin() }
    }

    @Test fun silencedInWeChatCallReleasesTheMicrophoneUntilHangup() = run(comm) { opens, closes, seen, manager, until ->
        shadowOf(manager).setActiveRecordingConfigurations(listOf(config(ownSession(), true), config(999_999, false)), true)
        until { closes.get() == 1 && seen.lastOrNull() == AudioEvent.Busy(MicYield.IN_CALL) }
        repeat(150) { shadowOf(Looper.getMainLooper()).idle(); delay(10) }
        assertEquals("通话没结束，不能又去占麦克风", 1, opens.get())
        shadowOf(manager).setActiveRecordingConfigurations(emptyList(), true)
        manager.mode = AudioManager.MODE_NORMAL
        until { opens.get() == 2 }
        until { seen.last() == AudioEvent.Available }
    }

    @Test fun transientMuteReopensEvenWhenCommunicationModeStaysOn() = run(comm) { opens, closes, seen, manager, until ->
        shadowOf(manager).setActiveRecordingConfigurations(listOf(config(ownSession(), true), config(999_999, true)), true)
        until { closes.get() == 1 && seen.lastOrNull() == AudioEvent.Busy(MicYield.IN_CALL) }
        shadowOf(manager).setActiveRecordingConfigurations(listOf(config(999_999, true)), true)
        // Busy 先于首次安静采样发出。逐步推进模拟时钟，避免一次跳时落在采样前。
        until {
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(20))
            opens.get() == 2 && seen.lastOrNull() == AudioEvent.Available
        }
        assertEquals(comm, manager.mode)
        shadowOf(manager).setActiveRecordingConfigurations(listOf(config(ownSession(), true)), true)
        until { closes.get() == 2 }
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(10))
        delay(1_700)
        assertEquals("再次被静音，不应循环抢占", 2, opens.get())
        shadowOf(manager).setActiveRecordingConfigurations(emptyList(), true)
        manager.mode = AudioManager.MODE_NORMAL
        until { opens.get() == 3 && seen.lastOrNull() == AudioEvent.Available }
    }

    /** 不在通话时被别的应用静音（例如语音输入），照旧只丢静音、不关录音 */
    @Test fun silencedOutsideACallKeepsTheMicrophoneOpen() = run(AudioManager.MODE_NORMAL) { opens, closes, seen, manager, until ->
        shadowOf(manager).setActiveRecordingConfigurations(listOf(config(ownSession(), true), config(999_999, false)), true)
        until { seen.lastOrNull() == AudioEvent.Busy(MicYield.OTHER_APP) }
        repeat(80) { shadowOf(Looper.getMainLooper()).idle(); delay(10) }
        assertEquals(1, opens.get()); assertEquals(0, closes.get())
        assertTrue(micSignalHistory.lines().any { "input=Phone" in it && "持有 silenced=true otherCallback=Unsilenced" in it })
    }
}
