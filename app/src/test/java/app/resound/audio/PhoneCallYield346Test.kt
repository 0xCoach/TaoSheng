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
}
