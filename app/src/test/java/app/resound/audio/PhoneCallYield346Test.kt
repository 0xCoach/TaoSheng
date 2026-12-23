package app.resound.audio

import android.Manifest
import android.app.Application
import android.media.AudioManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], manifest = Config.NONE, application = Application::class)
class PhoneCallYield346Test {
    /** 电话期间不打开录音，只报告让出；挂断后自己接着开 */
    @Test fun staysClosedDuringCallAndOpensAfterHangup() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val manager = context.getSystemService(AudioManager::class.java)
        manager.mode = AudioManager.MODE_IN_CALL
        val asked = java.util.concurrent.atomic.AtomicInteger()
        val seen = CopyOnWriteArrayList<AudioEvent>()
        val job = launch(Dispatchers.Default) {
            runCatching { RoutedRecording(context, { asked.incrementAndGet(); null }, InputKind.Phone) {}.events().collect { seen.add(it) } }
        }
        withTimeout(3_000) { while (seen.isEmpty()) delay(10) }
        delay(700)
        assertEquals(AudioEvent.Busy(MicYield.IN_CALL), seen.single())
        assertEquals(0, asked.get())
        manager.mode = AudioManager.MODE_NORMAL
        withTimeout(5_000) { while (asked.get() == 0) delay(10) }
        job.cancelAndJoin()
    }

    /** 挂断后等线路的 1 秒里又来电：仍要让出，不能当成通话状态卡住而照常录 */
    @Test fun yieldsAgainWhenCallReturnsRightAfterHangup() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val manager = context.getSystemService(AudioManager::class.java)
        manager.mode = AudioManager.MODE_IN_CALL
        val asked = java.util.concurrent.atomic.AtomicInteger()
        val seen = CopyOnWriteArrayList<AudioEvent>()
        val job = launch(Dispatchers.Default) {
            runCatching { RoutedRecording(context, { asked.incrementAndGet(); null }, InputKind.Phone) {}.events().collect { seen.add(it) } }
        }
        withTimeout(3_000) { while (seen.isEmpty()) delay(10) }
        manager.mode = AudioManager.MODE_NORMAL
        delay(800) // 轮询间隔 500 毫秒，此时已退出等待通话、还没开录
        manager.mode = AudioManager.MODE_RINGTONE
        delay(2_000)
        assertEquals(0, asked.get())
        manager.mode = AudioManager.MODE_NORMAL
        withTimeout(5_000) { while (asked.get() == 0) delay(10) }
        job.cancelAndJoin()
    }

    /** 上限按单通电话算：前一通快满上限时挂断、紧接着又来电，新电话重新计时 */
    @Test fun callReturningAfterHangupGetsItsOwnLimit() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val manager = context.getSystemService(AudioManager::class.java)
        manager.mode = AudioManager.MODE_IN_CALL
        val asked = java.util.concurrent.atomic.AtomicInteger()
        val seen = CopyOnWriteArrayList<AudioEvent>()
        val job = launch(Dispatchers.Default) {
            runCatching { RoutedRecording(context, { asked.incrementAndGet(); null }, InputKind.Phone) {}.events().collect { seen.add(it) } }
        }
        withTimeout(3_000) { while (seen.isEmpty()) delay(10) }
        ShadowSystemClock.advanceBy(Duration.ofMillis(MicYield.CALL_LIMIT_MS - 60_000))
        manager.mode = AudioManager.MODE_NORMAL
        delay(800)
        manager.mode = AudioManager.MODE_RINGTONE
        delay(1_500) // 等线路的 1 秒过完，新电话已被看到
        ShadowSystemClock.advanceBy(Duration.ofMillis(120_000))
        delay(2_000)
        assertEquals(0, asked.get())
        manager.mode = AudioManager.MODE_NORMAL
        withTimeout(5_000) { while (asked.get() == 0) delay(10) }
        job.cancelAndJoin()
    }
}
