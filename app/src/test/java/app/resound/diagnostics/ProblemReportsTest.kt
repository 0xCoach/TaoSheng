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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class ProblemReportsTest {
    @get:Rule val temp = TemporaryFolder()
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
            val recovery = "01234-56789-ABCDE-FGHJK"
            val secrets = listOf("原话=假装说的话", "转写文字=假转写", "待办内容=假待办", "记忆内容=假记忆",
                "录音文件=/fake/私密录音.ogg", "api_key=short-key", "Bearer short-token", "token=short-value", "id=fixture-device")
            context.getSharedPreferences("official-device", 0).edit().putString("id", "fixture-device").commit()
            context.getSharedPreferences("diary-sync", 0).edit().putLong("lastFailureAt", 100).putString("lastFailure", "日记私密原文").commit()
            val stats = RoomCaptureStatsRepository(context, database.capture(), app.resound.platform.SystemZone) { "步骤=12 $key $hex 恢复码=$recovery\n" + secrets.joinToString("\n") }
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
            writeSizedFile(context.noBackupFilesDir, "voiceprint-samples/sample", 100)
            val file = reports.export()
            assertTrue(file.canonicalPath.startsWith(context.cacheDir.canonicalPath + "/"))
            val text = file.readText()
            for (output in listOf(copy, text)) {
                listOf("TS-7K3M-9QXA", "E-4F2K9A7C", localRef, LlmError.TooSlow.human).forEach {
                    assertTrue(it, output.contains(it))
                }
                exceptionText.forEach { assertFalse(it, output.contains(it)) }
            }
            secrets.forEach { assertFalse(it, it.substringAfter('=').substringAfter("Bearer ") in text) }
            assertFalse("日记私密原文" in text)
            assertTrue(text.contains("预览通道=true")); assertTrue(text.contains("步骤=12"))
            assertTrue(text.contains("step=84")); assertFalse(text.contains("step=0\n"))
            assertTrue("恢复码=[恢复码已隐藏]" in text)
            assertFalse(recovery in text)
            assertFalse(text.contains(key)); assertFalse(text.contains(hex)); assertFalse(text.contains("不要导出"))
            assertTrue(text.contains("整理与大模型诊断")); assertTrue(text.contains("最近大模型响应摘要"))
            assertTrue(text.contains("\n本机占用\n")); assertTrue(text.contains("databases / capture.db-wal"))
            assertTrue(text.contains("noBackupFilesDir / voiceprint-samples  100 字节"))
            assertFalse(text.contains("测试原话不能导出")); assertFalse(text.contains("private-header-value"))
            assertFalse(text.contains("X-Private-Header"))
            assertTrue(text.contains("新手上手（仅本地计数与耗时）"))
            assertTrue(text.contains("收音情况（最近 48 小时，只有音量数字）"))
            assertTrue(text.contains("wizard_shown count=2"))
            assertTrue(text.contains("first_transcript_after_wizard_ms=1500"))
            reports.dismissCrashNotice()
            assertNull(reports.lastCrashAt.value)
            assertNull(LocalProblemReports(context, crashes, stats, updater).lastCrashAt.value)
        } finally { database.close() }
    }

    @Test fun reportLimitKeepsHeaderAndLatestMultibyteRowsAcrossSections() {
        val text = buildString {
            appendLine("版本名=测试\n手机型号=测试机\n安卓版本=15\n通道\n时间\n支持")
            appendLine("时间=1800000000000 最新")
            repeat(3000) { appendLine("时间=${1700000000000L + it} 模拟多字节记录") }
        }
        val limited = limitProblemReport(text)
        assertTrue(limited.toByteArray().size <= 65536)
        assertTrue("手机型号=测试机" in limited && "最新" in limited && "1700000002999" in limited)
        assertFalse("1700000000000" in limited)
    }

    @Test fun reportLimitProtectsCrashTimesAndExitReasons() {
        val text = buildString {
            appendLine("版本名=测试")
            appendLine("\n最近闪退（最多 10 条）")
            appendLine("at=1700000000000 versionName=0.9.3 versionCode=149")
            appendLine("thread=main id=2")
            appendLine("\n系统记录的退出原因（最近 20 次，更新和正常退出也算）")
            repeat(20) { appendLine("${1700000000000L + it} 2023-11-14 22:13:20 原因=内存不足(3) status=0 importance=125 pss=100MB rss=200MB") }
            appendLine("\n其他运行日志")
            appendLine("心跳缺口 1700000000000..1700000600000，600000ms（含暂停/休眠，不能单凭此判定被杀）")
            appendLine("当前尚未恢复的心跳缺口 1700000000000..1700000600000，600000ms（可能暂停/休眠）")
            repeat(3000) { appendLine("时间=${1750000000000L + it} 模拟多字节记录") }
        }
        val limited = limitProblemReport(text)
        assertTrue(limited.toByteArray().size <= 65536)
        assertTrue("at=1700000000000 versionName=0.9.3" in limited)
        assertEquals(20, limited.lines().count { "原因=内存不足(3)" in it })
        assertTrue("心跳缺口 1700000000000" in limited)
        assertTrue("当前尚未恢复的心跳缺口 1700000000000" in limited)
    }

    @Test fun truncatedReportKeepsRecoveryQueueAndPushStatusWithoutPrivateText() {
        val report = buildString {
            appendLine("版本名=测试\n其他运行日志")
            appendLine("服务重启=1700000000000 最近守护提醒请求=无记录")
            appendLine("转写队列 pending=12 lastRunAt=1700000000001")
            appendLine("收音状态 1699999999999 input=Phone source=1 mode=0 持有 silenced=true")
            appendLine("收音等待 事件数={连续全零=2} 当天配对时长=1000ms")
            appendLine("收音事件 1699999999998 MicBusy 连续全零")
            repeat(2400) { appendLine("流水线 重复的统计记录") }
            appendLine("推送诊断")
            appendLine("类型=LocalFolder 文本模式=Off 范围天数=7 上次结果=已推送")
            appendLine("最近 30 次推送日志")
            appendLine("1700000000002 原话=私密样例")
            appendLine("文件夹导入失败（最近 30 条）")
        }
        val result = limitProblemReport(scrubProblemReport(report))
        assertTrue(result.toByteArray().size <= 65536)
        assertTrue("服务重启=1700000000000" in result && "pending=12" in result)
        assertTrue("收音状态 1699999999999" in result && "收音等待 事件数=" in result && "收音事件 1699999999998" in result)
        assertTrue("范围天数=7 上次结果=已推送" in result && "1700000000002" in result)
        assertFalse("私密样例" in result)
    }

    @Test fun localStorageSortsBySizeAndOnlyShowsDirectoryNamesAndDatabaseFiles() {
        val storage = isolatedStorage()
        writeSizedFile(storage.filesDir, "segments/2026-01-01/私人录音.ogg", 3_000_000)
        writeSizedFile(storage.filesDir, "segments/2026-01-02/b.m4a", 400)
        File(storage.filesDir, "segments/2026-01-03").mkdirs()
        writeSizedFile(storage.noBackupFilesDir, "models/nested/model", 2_000_000)
        writeSizedFile(storage.cacheDir, "私人文件名称", 1_500_000)
        writeSizedFile(storage.cacheDir, "tiny", 1)
        val databases = storage.getDatabasePath("capture.db").parentFile!!
        writeSizedFile(databases, "capture.db", 1_000_000)
        writeSizedFile(databases, "capture.db-wal", 600)
        writeSizedFile(databases, "capture.db-shm", 80)

        assertEquals(listOf(
            "filesDir / segments  3000400 字节（2 天）",
            "noBackupFilesDir / models  2000000 字节",
            "cacheDir / 大文件  1500000 字节",
            "databases / capture.db  1000000 字节",
            "databases / capture.db-wal  600 字节",
            "databases / capture.db-shm  80 字节",
            "cacheDir / 小文件合计  1 字节",
            "合计  7501081 字节",
        ), LocalStorageDiagnostics(storage).dump().lines())
    }

    @Test fun localStorageContinuesAfterOneDirectoryTimesOut() {
        val storage = isolatedStorage()
        repeat(40) { writeSizedFile(storage.filesDir, "many/$it", 1) }
        writeSizedFile(storage.cacheDir, "kept/result", 12)
        var nanos = 0L
        val report = LocalStorageDiagnostics(storage) { nanos.also { nanos += 50_000_000 } }.dump()
        assertTrue(report.contains("filesDir / many  统计超时"))
        assertTrue(report.contains("cacheDir / kept  12 字节"))
        assertTrue(report.endsWith("已统计合计  12 字节"))
    }

    private fun isolatedStorage(): Context = object : android.content.ContextWrapper(context) {
        private val files = temp.newFolder("files")
        private val noBackup = temp.newFolder("no-backup")
        private val cache = temp.newFolder("cache")
        private val databases = temp.newFolder("databases")
        override fun getFilesDir() = files
        override fun getNoBackupFilesDir() = noBackup
        override fun getCacheDir() = cache
        override fun getDatabasePath(name: String) = File(databases, name)
    }

    private fun writeSizedFile(root: File, path: String, size: Long) {
        val file = File(root, path)
        file.parentFile!!.mkdirs()
        RandomAccessFile(file, "rw").use { it.setLength(size) }
    }
}
