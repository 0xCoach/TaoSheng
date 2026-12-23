package app.resound.testing

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = android.app.Application::class)
class TeardownTest {
    companion object {
        lateinit var entered: CountDownLatch
        @Volatile var stopped = false
        suspend fun stopSlowly() {
            entered.countDown()
            try { awaitCancellation() } finally { withContext(NonCancellable) { delay(200); stopped = true } }
        }
    }
    class SlowStop(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
        override suspend fun doWork(): Result { stopSlowly(); return Result.success() }
    }
    @Before fun reset() { entered = CountDownLatch(1); stopped = false }

    @Test fun scopeIsFullyStopped() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch { stopSlowly() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        scope.cancelAndWait()
        assertTrue(stopped)
    }

    @Test fun runningWorkIsFullyStopped() = work { }

    /** 测试自己先取消过，任务已不在运行名单里，也要等它结束。 */
    @Test fun alreadyCancelledWorkIsFullyStopped() = work { it.cancelAllWork().result.get() }

    private fun work(before: (WorkManager) -> Unit) {
        val context = RuntimeEnvironment.getApplication()
        startTestWork(context)
        val manager = WorkManager.getInstance(context)
        manager.enqueue(OneTimeWorkRequestBuilder<SlowStop>().build()).result.get()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        before(manager)
        closeTestWork()
        assertTrue(stopped)
    }
}

/** 不带安卓模拟环境时也能用。 */
class PlainTeardownTest {
    @Test fun scopeIsFullyStoppedWithoutAndroid() {
        TeardownTest.entered = CountDownLatch(1); TeardownTest.stopped = false
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch { TeardownTest.stopSlowly() }
        assertTrue(TeardownTest.entered.await(5, TimeUnit.SECONDS))
        scope.cancelAndWait()
        assertTrue(TeardownTest.stopped)
    }
}
