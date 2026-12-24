package app.resound.audio

import android.Manifest
import android.app.Application
import android.media.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.util.ReflectionHelpers

/** 卡 372：麦克风一直开着、中间少收了几小时声音，后面的帧要带上正确时间，并告诉采集服务另起一段 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], manifest = Config.NONE, application = Application::class, shadows = [RoutedMicShadow::class])
class CaptureClock372Test {
    @Test fun framesAfterALongPauseCarryTheRealTime() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val port = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_MIC).build()
        val native = ReflectionHelpers.getField<Any>(port, "mPort")
        listOf("mSamplingRates", "mChannelMasks", "mChannelIndexMasks").forEach {
            ReflectionHelpers.setField(Class.forName("android.media.AudioPort"), native, it, IntArray(0))
        }
        ReflectionHelpers.setField(Class.forName("android.media.AudioPort"), native, "mRole", 1)
        RoutedMicShadow.device = port
        // 测试时钟从 100 毫秒起，走过 2 秒才会查实际麦克风
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(10))
        val base = 1_700_000_000_000L; val frozen = 7 * 3_600_000L
        var reads = 0
        // 每次读 60 毫秒；第 20 次读之前被暂停了 7 小时
        val recording = RoutedRecording(context, { port }, InputKind.Phone, wallMillis = { reads++; base + reads * 60L + if (reads >= 20) frozen else 0 }) {}
        val seen = withTimeout(20_000) {
            recording.events().filterIsInstance<AudioEvent.Frame>().map { recording.clockRevision to recording.frameEpochMillis!! }.take(80).toList()
        }
        assertEquals(listOf(0, 1), seen.map { it.first }.distinct())
        assertTrue(seen.filter { it.first == 0 }.all { it.second < base + 20 * 60 })
        val after = seen.filter { it.first == 1 }
        assertEquals(base + frozen + 19 * 60, after.first().second)
        after.zipWithNext { a, b -> assertEquals(30L, b.second - a.second) }
        assertTrue(CaptureClockLog.lines().last().contains("偏早 25200 秒"))
    }
}

/** 测试框架自带的录音替身不报告实际用的麦克风，收音循环会一直等；这里补上，声音给固定的非零值 */
@Implements(AudioRecord::class)
class RoutedMicShadow {
    @Implementation fun getRoutedDevice(): AudioDeviceInfo? = device
    @Implementation fun getActiveRecordingConfiguration(): AudioRecordingConfiguration? = null
    @Suppress("FunctionName") @Implementation fun native_start(event: Int, session: Int) = AudioRecord.SUCCESS
    @Suppress("FunctionName") @Implementation fun native_setInputDevice(id: Int) = true
    @Suppress("FunctionName") @Implementation fun native_read_in_short_array(data: ShortArray, offset: Int, size: Int, blocking: Boolean): Int {
        data.fill(100, offset, offset + size); return size
    }
    companion object {
        var device: AudioDeviceInfo? = null
        @Suppress("FunctionName") @JvmStatic @Implementation fun native_get_min_buff_size(rate: Int, channels: Int, format: Int) = rate * channels * 2
    }
}
