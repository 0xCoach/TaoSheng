package app.resound.diagnostics

import android.app.Application
import android.content.Context
import androidx.room.Room
import app.resound.capture.RoomCaptureStatsRepository
import app.resound.data.CaptureDatabase
import app.resound.digest.LlmError
import app.resound.digest.LlmException
import app.resound.official.AndroidOfficialSettings
import app.resound.update.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class ProblemReportsTest {
    private val context get() = RuntimeEnvironment.getApplication() as Context
    private val updater = object : AppUpdater {
        override val currentVersion = "0.2.12-preview.1"
        override val state = MutableStateFlow<UpdateState>(UpdateState.Idle)
        override val autoCheck = MutableStateFlow(true)
        override val previewChannel = MutableStateFlow(true)
        override val isPreviewBuild = true
        override fun setAutoCheck(enabled: Boolean) {}
        override fun check(manual: Boolean) {}
        override fun download() {}
        override fun install() {}
        override fun later() {}
        override fun skip() {}
        override fun canInstall() = true
    }

    @Test fun crashesOmitMessagesRetainTenAndDelegateToOriginalHandler() {
        File(context.filesDir, "crash").deleteRecursively()
        val crashes = CrashRecords(context)
        val error = IllegalStateException("私人原话 sk-secret", IllegalArgumentException("私人地点"))
        repeat(12) { crashes.record(Thread.currentThread(), error, 1000L + it) }
        assertEquals(10, crashes.files().size)
        assertEquals(1011L, crashes.latestAt())
        assertTrue(crashes.files().first().name.startsWith("0000000000000001002"))
        var delegated = false
        crashes.handler(Thread.UncaughtExceptionHandler { _, caught ->
            assertSame(error, caught); delegated = true
        }).uncaughtException(Thread.currentThread(), error)
        assertTrue(delegated)
        assertEquals(10, crashes.files().size)
        val text = crashes.dump()
        assertTrue(text.contains("java.lang.IllegalStateException"))
        assertFalse(text.contains("私人")); assertFalse(text.contains("sk-secret"))
    }

    @Test fun supportHistoryAndWalletIdAreLocalAndSurviveReopeningSettings() {
        val prefs = context.getSharedPreferences("official-settings", Context.MODE_PRIVATE)
        val settings = AndroidOfficialSettings(prefs)
        assertNull(settings.supportId.value)
        settings.rememberSupportId("TS-7K3M-9QXA")
        settings.rememberSupportId(null)
        assertEquals("TS-7K3M-9QXA", AndroidOfficialSettings(prefs).supportId.value)
        assertFalse(app.resound.backup.BackupArchive.allowed("shared_prefs/official-settings.xml"))

        val diagnostics = LlmDiagnostics(context)
        repeat(22) { i ->
            diagnostics.problem(SupportFeature.Recovery, IllegalArgumentException("测试异常"), null, 100L + i)
        }
        val problems = LlmDiagnostics(context).supportProblems()
        assertEquals((121L downTo 102L).toList(), problems.map { it.at })
        assertTrue(problems.all { it.reason == "服务处理失败" && it.ref == null })
    }

    @Test fun exportIncludesDiagnosticsScrubsKeysAndCrashNoticeStaysDismissedAfterRestart() = runBlocking {
        File(context.filesDir, "crash").deleteRecursively()
        context.getSharedPreferences("problem-reports", 0).edit().clear().commit()
        val crashes = CrashRecords(context)
        crashes.record(Thread.currentThread(), RuntimeException("不要导出"), 2000)
        val database = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java).setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).allowMainThreadQueries().build()
        try {
            val key = "sk-" + "secret".repeat(10)
            val hex = "abcdef12".repeat(4)
            val stats = RoomCaptureStatsRepository(context, database.capture(), app.resound.platform.SystemZone) { "步骤=12 $key $hex" }
            val reports = LocalProblemReports(context, crashes, stats, updater, database.memory(), supportId = { "TS-7K3M-9QXA" })
            context.getSharedPreferences("onboarding", 0).edit()
                .putLong("count_wizard_shown", 2)
                .putLong(app.resound.onboarding.LocalOnboarding.ELAPSED, 1500).commit()
            assertEquals(2000L, reports.lastCrashAt.value)
            // 卡 210：下载安装步骤保留最近 80 行（例行检查另存）
            repeat(85) { UpdateDiagnostics.record(context, "step=$it") }
            val diagnostics = LlmDiagnostics(context)
            val exceptionText = listOf("假的原话只在异常里", "sk-exception-secret", "https://exception.example/private")
            val failure = LlmException(LlmError.TooSlow, detail = exceptionText.joinToString(" "))
            diagnostics.start("整理", app.resound.digest.LlmPreset("fixture", "测试服务商", "https://example.com/v1", "model")).also {
                it.content("测试原话不能导出")
                it.complete(failure)
                it.complete(failure)
            }
            diagnostics.problem(SupportFeature.Ask, failure, "E-4F2K9A7C")
            val problems = diagnostics.supportProblems()
            assertEquals(2, problems.size)
            val localRef = problems.single { it.feature == SupportFeature.Digest }.ref!!
            assertTrue(localRef.matches(Regex("L-[0123456789ABCDEFGHJKMNPQRSTVWXYZ]{6}")))
            val copy = supportContactText("TS-7K3M-9QXA", "0.7.0", "测试手机", "15", "官方", "本地", problems)
            context.getSharedPreferences("llm-providers", 0).edit().putString("saved",
                """[{"id":"test","name":"测试","model":"test","baseUrl":"https://example.com/v1?key=$key","headers":{"X-Private-Header":"private-header-value"}}]""").commit()
            val file = reports.export()
            assertTrue(file.canonicalPath.startsWith(context.cacheDir.canonicalPath + "/"))
            val text = file.readText()
            for (output in listOf(copy, text)) {
                listOf("TS-7K3M-9QXA", "E-4F2K9A7C", localRef, LlmError.TooSlow.human).forEach {
                    assertTrue(it, output.contains(it))
                }
                exceptionText.forEach { assertFalse(it, output.contains(it)) }
            }
            assertTrue(text.contains("预览通道=true")); assertTrue(text.contains("步骤=12"))
            assertTrue(text.contains("step=84")); assertFalse(text.contains("step=0\n"))
            assertFalse(text.contains(key)); assertFalse(text.contains(hex)); assertFalse(text.contains("不要导出"))
            assertTrue(text.contains("整理与大模型诊断")); assertTrue(text.contains("最近大模型响应摘要"))
            assertFalse(text.contains("测试原话不能导出")); assertFalse(text.contains("private-header-value"))
            assertFalse(text.contains("X-Private-Header"))
            assertTrue(text.contains("新手上手（仅本地计数与耗时）"))
            assertTrue(text.contains("wizard_shown count=2"))
            assertTrue(text.contains("first_transcript_after_wizard_ms=1500"))
            reports.dismissCrashNotice()
            assertNull(reports.lastCrashAt.value)
            assertNull(LocalProblemReports(context, crashes, stats, updater).lastCrashAt.value)
        } finally { database.close() }
    }
}
