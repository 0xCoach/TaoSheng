package app.resound.update

import app.resound.testing.cancelAndWait
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

class UpdateEngineTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun skippedVersionAndAutoCheckOffOnlyShowOnManualCheck() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val platform = FakePlatform()
            val engine = engine(server, scope, platform, MemoryUpdateStore())
            try {
                server.enqueue(MockResponse().setBody(fixtureManifest().json()))
                engine.checkNow()
                engine.skip()
                engine.awaitState { it is UpdateState.UpToDate }
                // 跳过后：自动检查当作已是最新、不再通知；手动检查照样显示
                server.enqueue(MockResponse().setBody(fixtureManifest().json()))
                engine.checkNow()
                assertTrue(engine.state.value is UpdateState.UpToDate)
                server.enqueue(MockResponse().setBody(fixtureManifest().json()))
                engine.checkNow(manual = true)
                assertTrue(engine.state.value is UpdateState.Available)
                // 关掉自动检查：后台检查不发请求
                engine.setAutoCheck(false)
                val before = server.requestCount
                engine.checkNow()
                assertEquals(before, server.requestCount)
                assertFalse(engine.autoCheck.value)
            } finally { scope.cancelAndWait() }
        }
    }

    @Test fun incrementalLifecycleWaitsForUserAndRestoresReadyAfterCancellationAndRestart() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val platform = FakePlatform()
            val store = MemoryUpdateStore()
            val engine = engine(server, scope, platform, store)
            val states = CopyOnWriteArrayList<UpdateState>()
            val collector = scope.launch(Dispatchers.Unconfined) { engine.state.collect { states.add(it) } }
            try {
                server.enqueue(MockResponse().setBody(fixtureManifest().json()))
                engine.checkNow()
                assertTrue(engine.state.value.toString(), engine.state.value is UpdateState.Available)
                assertEquals(1, server.requestCount) // 检查不会下载。
                engine.checkNow(startup = true)
                assertEquals(1, server.requestCount) // 一小时内进程启动跳过。
                server.enqueue(MockResponse().setBody(fixtureManifest().json()))
                engine.checkNow()
                assertEquals(1, platform.notifications) // 同版本只通知一次。
                server.enqueue(MockResponse().setBody(Buffer().write(fixture("update.patch").readBytes())))
                engine.download()
                engine.awaitState { it is UpdateState.Ready }
                // Ready 发布后下载协程仍持有 gate 做下载后备份；借一次不联网的启动检查等它做完再点安装，
                // 否则点安装恰好落在备份进行中时会显示“正在保存本机数据”，下面的断言时好时坏。
                engine.checkNow(startup = true)
                assertEquals(0, platform.installs)
                engine.install()
                withTimeout(5000) { platform.submitted.await() }
                val kinds = states.map { it.javaClass.simpleName }
                var at = -1
                for (kind in listOf("Available", "Downloading", "Assembling", "Ready", "Installing")) {
                    val next = kinds.indices.firstOrNull { it > at && kinds[it] == kind }
                    assertNotNull("$kind missing from $kinds", next); at = next!!
                }
                assertFalse(states.any { it is UpdateState.Installing && it.backingUp })
                assertEquals(1, platform.backups)
                assertEquals(fixtureManifest().apk.sha256, store.string("preBackupFor"))
                assertTrue(store.long("preBackupAt") > 0)
                assertTrue(states.any { it is UpdateState.Installing && !it.backingUp })
                // 用户在确认窗口里取消（确认窗口弹出过），不属于“秒中止”，不自动重提（卡 210）
                assertTrue(engine.pending(51))
                engine.installResult(51, cancelled = true)
                assertTrue(engine.state.value is UpdateState.Ready)
                val restarted = engine(server, scope, platform, store)
                restarted.checkNow(startup = true)
                assertTrue(restarted.state.value is UpdateState.Ready)
                assertEquals(1, platform.installs)
            } finally { collector.cancel(); scope.cancelAndWait() }
        }
    }

    @Test fun assembledHashMismatchAutomaticallyDownloadsFullApkAndChangesDisplayedSize() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val full = temporary.newFile("newer.bin")
            // 保留同长度，让补丁能完整拼出旧的目标，再由新整包摘要发现不一致。
            full.writeBytes(fixture("new.bin").readBytes().apply { this[0] = (this[0] + 1).toByte() })
            val manifest = fixtureManifest(newFile = full)
            val engine = engine(server, scope, FakePlatform(), MemoryUpdateStore())
            try {
                server.enqueue(MockResponse().setBody(manifest.json()))
                server.enqueue(MockResponse().setBody(Buffer().write(fixture("update.patch").readBytes())))
                server.enqueue(MockResponse().setBody(Buffer().write(full.readBytes())))
                engine.checkNow(); engine.download()
                val ready = engine.awaitState { it is UpdateState.Ready } as UpdateState.Ready
                assertFalse(ready.info.incremental)
                assertEquals(full.length(), ready.info.downloadBytes)
                assertEquals(manifest.apk.sha256, File(temporary.root, "update/${manifest.apk.sha256}.apk").updateSha256())
                assertFalse(File(temporary.root, "update/assembled.part").exists())
                assertEquals(3, server.requestCount)
            } finally { scope.cancelAndWait() }
        }
    }

    @Test fun insufficientSpaceAndFailedMandatoryBackupPreventDownloadOrInstallationButAllowRetry() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val platform = FakePlatform().apply { backupFails = true }
            var space = 0L
            val engine = engine(server, scope, platform, MemoryUpdateStore()) { space }
            try {
                server.enqueue(MockResponse().setBody(fixtureManifest(null).json()))
                engine.checkNow(); engine.download()
                val failure = engine.awaitState { it is UpdateState.Failed } as UpdateState.Failed
                assertTrue(failure.message, failure.message.startsWith("手机空间不够，还差 "))
                assertEquals(1, server.requestCount)
                space = Long.MAX_VALUE / 2
                server.enqueue(MockResponse().setBody(Buffer().write(fixture("new.bin").readBytes())))
                engine.download(); engine.awaitState { it is UpdateState.Ready }
                engine.install()
                val backupFailure = engine.awaitState { it is UpdateState.Failed } as UpdateState.Failed
                assertEquals("更新前备份没成功，没有安装", backupFailure.message)
                assertEquals(0, platform.installs)
                platform.backupFails = false
                engine.install()
                withTimeout(5000) { platform.submitted.await() }
                assertEquals(1, platform.installs)
                assertEquals(3, platform.backups)
            } finally { scope.cancelAndWait() }
        }
    }

    @Test fun fallbackRechecksAssembledFileBeforeSharing() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val platform = FakePlatform()
            val updater = engine(server, scope, platform, MemoryUpdateStore())
            try {
                val release = fixtureManifest()
                server.enqueue(MockResponse().setBody(release.json()))
                server.enqueue(MockResponse().setBody(Buffer().write(fixture("update.patch").readBytes())))
                updater.checkNow()
                updater.download()
                updater.awaitState { it is UpdateState.Ready }
                updater.install()
                withTimeout(5000) { platform.submitted.await() }
                updater.installResult(51, diagnosticStatus = 2)
                assertEquals(release.versionCode, updater.systemInstallerAvailable.value?.versionCode)
                val apk = File(temporary.root, "update/${release.apk.sha256}.apk")
                assertTrue(updater.handToSystem { assertEquals(apk, it) })
                apk.writeBytes(apk.readBytes().apply { this[0] = this[0].inc() })
                assertFalse(updater.handToSystem { fail("校验失败的包不能交给系统") })
                assertEquals(2, server.requestCount)
            } finally { scope.cancelAndWait() }
        }
    }

    /** 卡 210：进了“用系统安装器”退路后点“重试”，原先被忽略；现在应重新提交安装且不重新下载 */
    @Test fun retryFromFallbackReinstallsWithoutDownloading() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val platform = FakePlatform()
            val updater = engine(server, scope, platform, MemoryUpdateStore())
            try {
                val release = fixtureManifest(null)
                server.enqueue(MockResponse().setBody(release.json()))
                server.enqueue(MockResponse().setBody(Buffer().write(fixture("new.bin").readBytes())))
                updater.checkNow()
                updater.download()
                updater.awaitState { it is UpdateState.Ready }
                updater.install()
                withTimeout(5000) { platform.submitted.await() }
                updater.installResult(51, diagnosticStatus = 2)
                assertNotNull(updater.systemInstallerAvailable.value)
                updater.download()
                withTimeout(5000) { while (platform.installs < 2) delay(20) }
                assertNull(updater.systemInstallerAvailable.value)
                assertEquals(2, server.requestCount)
            } finally { scope.cancelAndWait() }
        }
    }

    @Test fun unresolvedReturnSurvivesRestartAndIgnoresOldCancellationAfterHandoff() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val platform = FakePlatform()
            val store = MemoryUpdateStore()
            try {
                val updater = engine(server, scope, platform, store)
                val release = fixtureManifest(null)
                server.enqueue(MockResponse().setBody(release.json()))
                server.enqueue(MockResponse().setBody(Buffer().write(fixture("new.bin").readBytes())))
                updater.checkNow()
                updater.download()
                updater.awaitState { it is UpdateState.Ready }
                updater.install()
                withTimeout(5000) { platform.submitted.await() }
                assertTrue(updater.pending(51))
                updater.confirmationReturned(51)
                val restarted = engine(server, scope, platform, store)
                restarted.checkNow(startup = true)
                assertTrue(restarted.handToSystem { assertTrue(it.isFile) })
                restarted.installResult(51, cancelled = true)
                assertEquals(release.versionCode, restarted.systemInstallerAvailable.value?.versionCode)
                assertEquals(2, server.requestCount)
            } finally { scope.cancelAndWait() }
        }
    }

    /** 卡 210：提交后几秒内被系统中止、确认窗口没出现过 → 自动重提，并要求系统弹确认 */
    @Test fun quickAbortWithoutConfirmationRetriesWithRequiredAction() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val platform = FakePlatform()
            val updater = engine(server, scope, platform, MemoryUpdateStore())
            try {
                val release = fixtureManifest(null)
                server.enqueue(MockResponse().setBody(release.json()))
                server.enqueue(MockResponse().setBody(Buffer().write(fixture("new.bin").readBytes())))
                updater.checkNow(manual = true)
                updater.download()
                updater.awaitState { it is UpdateState.Ready }
                updater.install()
                withTimeout(5000) { platform.submitted.await() }
                platform.nextSession = 52
                updater.installResult(51, cancelled = true, diagnosticStatus = 3)
                withTimeout(5000) { while (platform.installs < 2) delay(20) }
                assertEquals(listOf(false, true), platform.requireActions)
                assertNull(updater.systemInstallerAvailable.value)
                // 第二次弹出了确认、用户取消：不再自动重提
                assertTrue(updater.pending(52))
                updater.installResult(52, cancelled = true, diagnosticStatus = 3)
                delay(200); assertEquals(2, platform.installs)
            } finally { scope.cancelAndWait() }
        }
    }

    /** 卡 210：自动检查发现新版本，能后台准备就先下载、备份，好了才发“已准备好”通知 */
    @Test fun automaticCheckPreparesThenNotifiesReady() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val platform = FakePlatform().apply { prepare = true }
            val updater = engine(server, scope, platform, MemoryUpdateStore())
            try {
                val release = fixtureManifest(null)
                server.enqueue(MockResponse().setBody(release.json()))
                server.enqueue(MockResponse().setBody(Buffer().write(fixture("new.bin").readBytes())))
                updater.checkNow()
                withTimeout(5000) { while (!updater.prepared.value || platform.readyNotifications == 0) delay(20) }
                assertTrue(updater.state.value is UpdateState.Ready)
                assertEquals(1, platform.backups)
                assertEquals(0, platform.notifications)
                assertEquals(1, platform.readyNotifications)
            } finally { scope.cancelAndWait() }
        }
    }

    private fun engine(server: MockWebServer, scope: CoroutineScope, platform: FakePlatform, store: MemoryUpdateStore,
        space: () -> Long = { Long.MAX_VALUE / 2 }) = UpdateEngine(25, "0.2.10", fixture("old.bin"),
        File(temporary.root, "update"), scope, store, remote(server), platform, { println(it) }, space)
}

internal suspend fun UpdateEngine.awaitState(predicate: (UpdateState) -> Boolean): UpdateState =
    withTimeout(5000) { state.first(predicate) }
internal class MemoryUpdateStore : UpdateStore {
    private val entries = ConcurrentHashMap<String, Any>()
    override fun string(key: String) = entries[key] as? String
    override fun long(key: String) = entries[key] as? Long ?: 0L
    override fun save(vararg values: Pair<String, Any?>) { values.forEach { (key, value) -> if (value == null) entries.remove(key) else entries[key] = value } }
}
internal class FakePlatform : UpdatePlatform {
    var notifications = 0
    var installs = 0
    var backups = 0
    var backupFails = false
    var duringBackup: suspend () -> Unit = {}
    /** 卡 210：测试从外面报备份进度 */
    @Volatile var lastProgress: ((String, Float) -> Unit)? = null
    val submitted = CompletableDeferred<Unit>()
    override fun verify(apk: File, manifest: UpdateManifest) {}
    override suspend fun backup(progress: (String, Float) -> Unit) {
        backups++
        lastProgress = progress
        duringBackup()
        if (backupFails) error("snapshot_failed")
    }
    val requireActions = mutableListOf<Boolean>()
    var nextSession = 51
    override fun install(apk: File, requireUserAction: Boolean, rememberSession: (Int) -> Unit) {
        requireActions += requireUserAction; rememberSession(nextSession); installs++; submitted.complete(Unit)
    }
    /** 卡 210：测试可开后台自动准备，并数“已准备好”通知 */
    var prepare = false
    var readyNotifications = 0
    override fun canPrepare(bytes: Long) = prepare
    override fun notifyReady(info: UpdateInfo): Boolean { readyNotifications++; return true }
    override fun canInstall() = true
    override fun sessionExists(id: Int) = false
    override fun notifyAvailable(info: UpdateInfo): Boolean { notifications++; return true }
    override fun dismissNotification() {}
    override fun afterReplacement() {}
}
