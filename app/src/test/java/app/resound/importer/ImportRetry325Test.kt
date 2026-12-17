package app.resound.importer

import android.app.Application
import androidx.work.*
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 暂时失败的重试单独排队，不能挡住后来导入的和用户点的“重新整理” */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ImportRetry325Test {
    private val context get() = RuntimeEnvironment.getApplication()
    @Before fun setup() = WorkManagerTestInitHelper.initializeTestWorkManager(context)
    private fun infos(name: String) = WorkManager.getInstance(context).getWorkInfosForUniqueWork(name).get()

    @Test fun retryWaitsOutsideTheNormalQueue() {
        AndroidImportKinds.retryLater(context, null)
        val waiting = infos("import-summaries-retry").single()
        assertEquals(60_000L, waiting.initialDelayMillis)
        assertEquals(NetworkType.CONNECTED, waiting.constraints.requiredNetworkType)
        assertTrue(infos("import-summaries").isEmpty())
        // 正常队列再次失败时，已有的重试保留，不重复排
        AndroidImportKinds.retryLater(context, null)
        assertEquals(waiting.id, infos("import-summaries-retry").single().id)
    }

    @Test fun retryIntervalGrowsThenStaysAtHalfHour() =
        assertEquals(listOf(1L, 2L, 4L, 8L, 16L, 30L, 30L), (0..6).map(AndroidImportKinds::retryMinutes))
}
