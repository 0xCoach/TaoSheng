package app.resound.testing

import android.content.Context
import android.os.Looper
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.impl.ExecutionListener
import androidx.work.impl.WorkManagerImpl
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers

// 测试收尾：后台真正停下以后才能关数据库、删文件。
// 只取消不等待时，后台会读到已关闭的数据库，异常会算到后面某个无关的测试头上。

private const val LIMIT = 10_000L

/** 后台可能要回主线程才能结束，等待时要让主线程队列继续走。 */
private fun waitUntil(what: () -> String, done: () -> Boolean) = runBlocking {
    // 不带安卓模拟环境的纯逻辑测试没有主线程队列，取它会直接抛错。
    val main = runCatching { Looper.getMainLooper() }.getOrNull()?.takeIf { it.thread === Thread.currentThread() }
    withTimeoutOrNull(LIMIT) {
        while (!done()) {
            main?.let { shadowOf(it).idle() }
            delay(2)
        }
    } ?: error("测试收尾时后台没有停下：${what()}")
}

fun CoroutineScope.cancelAndWait() {
    cancel()
    val job = coroutineContext[Job]!!
    waitUntil({ job.children.joinToString() }) { job.isCompleted }
}

/** 照原来的线程运行，只多记下跑过的任务，收尾时好等它们真正结束。 */
private class TrackedDispatcher(private val real: CoroutineDispatcher, private val jobs: MutableSet<Job>) : CoroutineDispatcher() {
    override fun dispatch(context: CoroutineContext, block: Runnable) {
        // 任务自己包在 NonCancellable 里的片段没有单独的结束时刻，由外层任务代表。
        context[Job]?.takeIf { it !== NonCancellable }?.let(jobs::add)
        real.dispatch(context, block)
    }
}

/** 测试用的 WorkManager 会重建配置并丢掉自定义线程，所以在创建每个任务时接入。 */
private class TrackingFactory(private val factory: WorkerFactory?) : WorkerFactory() {
    val started = AtomicInteger()
    val jobs: MutableSet<Job> = ConcurrentHashMap.newKeySet()
    override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker? {
        started.incrementAndGet()
        val real = workerParameters.workerContext[ContinuationInterceptor] as CoroutineDispatcher
        ReflectionHelpers.setField(workerParameters, "mWorkerContext", workerParameters.workerContext + TrackedDispatcher(real, jobs))
        return factory?.createWorker(appContext, workerClassName, workerParameters)
    }
}

private class TestWork(val manager: WorkManagerImpl, val workers: TrackingFactory) {
    val finished = AtomicInteger()
    val listener = ExecutionListener { _, _ -> finished.incrementAndGet() }
    val idle get() = workers.jobs.all { it.isCompleted } && finished.get() >= workers.started.get()
    override fun toString() = "开始 ${workers.started}，结束 $finished，${workers.jobs.filterNot { it.isCompleted }}"
}
private var current: TestWork? = null

/** 与 [closeTestWork] 成对使用。 */
fun startTestWork(context: Context, factory: WorkerFactory? = null) {
    val workers = TrackingFactory(factory)
    WorkManagerTestInitHelper.initializeTestWorkManager(context,
        Configuration.Builder().setExecutor(SynchronousExecutor()).setWorkerFactory(workers).build())
    val manager = WorkManager.getInstance(context) as WorkManagerImpl
    current = TestWork(manager, workers).also { manager.processor.addExecutionListener(it.listener) }
}

/**
 * 取消任务后，WorkManager 立刻把它移出运行名单，但任务可能还在读写数据库，它结束时还会再读一次任务库安排下一轮。
 * 所以要等任务本身和它的收尾都结束，再让排队中的操作跑完，最后才关任务库。
 */
fun closeTestWork() {
    val work = checkNotNull(current) { "没有用 startTestWork 启动" }
    current = null
    val manager = work.manager
    manager.cancelAllWork().result.get()
    waitUntil({ work.toString() }) { work.idle }
    val drained = CountDownLatch(1)
    manager.workTaskExecutor.serialTaskExecutor.execute { drained.countDown() }
    check(drained.await(LIMIT, TimeUnit.MILLISECONDS)) { "WorkManager 收尾任务没有跑完" }
    WorkManagerTestInitHelper.closeWorkDatabase()
}
