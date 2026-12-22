package app.resound.backup

import app.resound.diagnostics.FailureNotes

import app.resound.diary.DiaryRepository
import app.resound.onboarding.LocalOnboarding

import android.content.Context
import android.net.Uri
import app.resound.data.CaptureDatabase
import app.resound.digest.SecretStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID

class AndroidBackupRepository internal constructor(
    private val context: Context,
    private val database: CaptureDatabase,
    private val config: BackupConfig = BackupConfig(),
    private val diary: DiaryRepository? = null,
    private val passphrases: BackupPassphrases = SecureBackupPassphrases(context),
    private val localFiles: LocalBackupFiles = LocalBackupFiles(context),
    // 解析成功后先不关库、不重启：等用户在确认框点下去再真正提交。测试可注入自己的回调观察这两个时点。
    private val closeDatabase: () -> Unit = { },
    private val restartProcess: () -> Unit = { },
    // 暂存前落“待确认”标记，防止暂存与标记之间进程中断后重启绕过用户确认。
    private val beforeStage: () -> Unit = { BackupRestore.markAwaitingConfirm(context) },
    // 用户确认后真正关库重启；与准备阶段的回调分开，便于测试观察
    private val confirmClose: () -> Unit = { database.close() },
    private val confirmRestart: () -> Unit = { BackupRestore.restart(context) },
    private val clientFactory: (() -> RemoteStore)? = null,
) : BackupRepository {
    private val _restoreProgress = MutableStateFlow(RestoreProgress(""))
    override val restoreProgress: StateFlow<RestoreProgress> get() = _restoreProgress.asStateFlow()
    private val prefs = context.getSharedPreferences("backup", Context.MODE_PRIVATE)
    private val secrets = SecretStore(context, "backup-secrets", "resound-backup-aes-v1")
    private val cloud = CloudSettings(prefs, object : CloudSecrets {
        override fun has(key: String) = secrets.has(key)
        override fun read(key: String) = secrets.read(key)
        override fun write(key: String, value: String) = secrets.write(key, value)
        override fun remove(key: String) = secrets.remove(key)
    })
    override val s3Presets: List<S3Preset> get() = CloudPresets.all
    private val scheduler = BackupScheduler(context)
    private val requests by lazy { NutstoreRequests.shared(context) }
    private val mutable = MutableStateFlow(readState())
    override val state = mutable.asStateFlow()
    private fun readState() = BackupState(prefs.getBoolean("enabled", false), cloud.account,
        cloud.hasSecret, false, prefs.getLong("lastAt", 0).takeIf { it > 0 },
        prefs.getLong("lastBytes", -1).takeIf { it >= 0 }, prefs.getInt("count", -1).takeIf { it >= 0 },
        prefs.getString("error", null), encrypted = passphrases.has(), keep = prefs.getInt("keep", 7),
        cloud = cloud.kind, webDavUrl = cloud.webDavUrl, s3 = cloud.s3)
    @Synchronized private fun refresh(running: Boolean = mutable.value.running) { mutable.value = readState().copy(running = running) }
    @Synchronized private fun error(message: String?) { check(prefs.edit().putString("error", message).commit()); refresh() }
    private val mutableLocal = MutableStateFlow(readLocal())
    override val local = mutableLocal.asStateFlow()
    private fun downloadsSelected() = prefs.getBoolean("localDownloads", false)
    private fun readLocal() = LocalBackupState(if (downloadsSelected()) DownloadsBackupFiles.label(context) else prefs.getString("localFolderName", null),
        prefs.getBoolean("localAuto", false), prefs.getInt("localKeep", 7), false,
        prefs.getLong("localLastAt", 0).takeIf { it > 0 }, prefs.getLong("localLastBytes", -1).takeIf { it >= 0 },
        prefs.getInt("localCount", -1).takeIf { it >= 0 },
        if (!downloadsSelected() && (folderAccess() in setOf(LocalFolderAccess.NeedsReauthorize, LocalFolderAccess.Unsupported) ||
            prefs.getString("localFolderError", null) == LocalBackupFiles.INACCESSIBLE)) LocalBackupFiles.INACCESSIBLE else prefs.getString("localError", null),
        folderAccess = folderAccess(), sessionOnly = !downloadsSelected() && prefs.getString("localTree", null)?.let { localFiles.sessionOnly(Uri.parse(it)) } == true,
        downloads = downloadsSelected())
    private fun folderAccess(): LocalFolderAccess? {
        if (downloadsSelected()) return LocalFolderAccess.Ok
        val tree = prefs.getString("localTree", null)?.let(Uri::parse)
        if (tree != null && localFiles.status(tree) == LocalFolderAccess.NeedsReauthorize) return LocalFolderAccess.NeedsReauthorize
        return when (prefs.getString("localFolderError", null)) {
            LocalBackupFiles.REAUTHORIZE -> LocalFolderAccess.NeedsReauthorize
            LocalBackupFiles.UNSUPPORTED -> LocalFolderAccess.Unsupported
            else -> tree?.let { LocalFolderAccess.Ok }
        }
    }
    private fun folderError(message: String?) {
        check(prefs.edit().putString("localFolderError", message).commit())
    }
    @Synchronized private fun refreshLocal(running: Boolean = mutableLocal.value.running) {
        mutableLocal.value = readLocal().copy(running = running)
    }
    @Synchronized private fun localError(message: String?) {
        check(prefs.edit().putString("localError", message).commit()); refreshLocal()
    }
    private fun schedule() = scheduler.schedule(state.value.enabled && state.value.hasPassword && state.value.account != null,
        local.value.auto && (downloadsSelected() || prefs.contains("localTree")))
    init {
        defaultLocalBackup()
        schedule()
        if (state.value.hasPassword) scheduleContinuation(state.value.enabled, false)
    }
    /**
     * 卡 223：小白不会选文件夹，默认就备份。新装的、以及从没设过任何备份（云端没填、本机没选文件夹）的老用户，
     * 自动存到 Download（下载）/TaoSheng、每晚一次；第一次备份成功后首页提示一次。设过备份的一律不动。只做一次。
     */
    private fun defaultLocalBackup() {
        if (prefs.getBoolean(DEFAULT_DONE, false)) return
        val configured = prefs.getBoolean("enabled", false) || cloud.account != null || downloadsSelected() || prefs.contains("localTree")
        check(prefs.edit().apply {
            if (!configured) putBoolean("localDownloads", true).putBoolean("localAuto", true)
                .putString("localFolderName", DownloadsBackupFiles.label(context)).putBoolean(DEFAULT_NOTICE, true)
        }.putBoolean(DEFAULT_DONE, true).commit())
        if (!configured) refreshLocal()
    }
    @Synchronized override fun saveCredentials(account: String, appPassword: String) =
        saveCloud(CloudKind.Nutstore, account, appPassword)
    @Synchronized override fun saveCloud(kind: CloudKind, account: String, secret: String?, webDavUrl: String?, s3: S3Settings?) {
        if (state.value.running) { error("云端备份正在运行，请完成后再修改存储设置"); return }
        try {
            val before = deviceArchiveDestination()
            val oldBudget = cloud.budget(config, requests)
            cloud.save(kind, account, secret, webDavUrl, s3)
            refresh()
            if (before != deviceArchiveDestination()) discardPending(oldBudget)
            schedule()
        }
        catch (e: IllegalArgumentException) { error(e.message ?: "云端设置不正确") }
        catch (caught: Exception) {
            FailureNotes.record("backup/AndroidBackupRepository.kt:85", caught)
            error("云端设置保存失败，请重试") }
    }
    @Synchronized override fun clearCredentials() {
        if (state.value.running) { error("云端备份正在运行，请完成后再清除账号"); return }
        try { discardPending(); cloud.clear(); scheduler.cancelCloud(); refresh(); schedule() }
        catch (caught: Exception) {
            FailureNotes.record("backup/AndroidBackupRepository.kt:90", caught)
            error("账号清除失败，请重试") }
    }
    @Synchronized override fun setEnabled(enabled: Boolean) {
        check(prefs.edit().putBoolean("enabled", enabled).commit())
        if (!enabled) cloud.budget(config, requests)?.backupPending(false)
        refresh(); schedule()
        if (enabled && state.value.hasPassword) scheduleContinuation(true, false)
    }
    @Synchronized override fun setEncryption(passphrase: String?) {
        require(passphrase == null || passphrase.isNotBlank()) { "备份口令不能为空" }
        if (state.value.running) { error("云端备份正在运行，请完成后再修改口令"); return }
        try {
            val previous = runCatching(::backupPassphrase)
            if (previous.isSuccess && previous.getOrNull() == passphrase) return
            passphrases.write(passphrase)
            discardPending(keepContinuation = true)
            // 新口令不能依赖旧口令加密的完整包；下一次两端各自开新套。
            check(prefs.edit().remove("base-cloud").remove("base-local").commit())
            error(null)
        }
        catch (caught: Exception) {
            FailureNotes.record("backup/AndroidBackupRepository.kt:104", caught)
            error("备份口令安全保存失败，请重试") }
    }
    @Synchronized private fun backupPassphrase(): String? = if (!passphrases.has()) null else {
        // 安全区读取失败不能静默降级成明文备份。
        try { passphrases.read().takeIf { it.isNotBlank() } ?: throw IllegalStateException() }
        catch (caught: Exception) {
            FailureNotes.record("backup/AndroidBackupRepository.kt:109", caught)
            throw BackupFailure("备份口令读取失败，请重新设置") }
    }
    override suspend fun remoteBackups(): Result<List<RemoteBackup>> = withContext(Dispatchers.IO) {
        gate.withLock {
            try { val remote = client(); Result.success((HistoryVolumes.list(remote.volumes()) + remote.backups()).sortedByDescending { it.at }) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { Result.failure(backupError(e)) }
        }
    }
    override fun backupNow() { scheduler.runNow() }
    @Synchronized private fun client(): RemoteStore = clientFactory?.invoke() ?: cloud.remote(config, requests)
    internal fun deviceArchiveDestination(): String? {
        if (!cloud.hasSecret && clientFactory == null) return null
        val identity = "${state.value.cloud}|${state.value.account}|${state.value.webDavUrl}|${state.value.s3}|${config.endpoint}"
        return java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString("") { "%02x".format(it) }
    }
    internal suspend fun backupDeviceArchive(record: app.resound.devices.DeviceArchiveRecord, source: File,
                                             now: () -> Long): app.resound.devices.DeviceArchiveBackupReceipt = withContext(Dispatchers.IO) {
        gate.withLock {
            val destination = requireNotNull(deviceArchiveDestination()) { "请先配置独立云端备份" }
            val remote = client(); remote.ensureDirectory()
            DeviceArchiveBackup.upload(remote.volumes(),record,source,backupPassphrase(),destination,now,context.cacheDir)
        }
    }
    internal suspend fun discoverDeviceArchives(identity: String): List<app.resound.devices.DeviceArchiveRecord> = withContext(Dispatchers.IO) {
        gate.withLock {
            val destination = requireNotNull(deviceArchiveDestination()) { "请先配置原独立备份目的地" }
            DeviceArchiveBackup.discover(client().volumes(),identity,destination,context.cacheDir)
        }
    }
    internal suspend fun verifyDeviceArchiveBackup(record: app.resound.devices.DeviceArchiveRecord): Boolean = withContext(Dispatchers.IO) {
        gate.withLock {
            if (record.backup?.destination != deviceArchiveDestination()) return@withLock false
            DeviceArchiveBackup.verify(client().volumes(),record,backupPassphrase(),context.cacheDir)
        }
    }
    internal suspend fun restoreDeviceArchive(record: app.resound.devices.DeviceArchiveRecord, target: File) = withContext(Dispatchers.IO) {
        gate.withLock {
            check(record.backup?.destination == deviceArchiveDestination()) { "归档备份目的地已变化" }
            DeviceArchiveBackup.restore(client().volumes(),record,backupPassphrase(),context.cacheDir,target)
        }
    }
    /** 发送时现取所选存储和安全区凭据，不复制到推送配置。 */
    @Synchronized internal fun pushCredentials(): Map<String, String>? = cloud.credentials(config)
    override suspend fun test(): Result<String> = withContext(Dispatchers.IO) {
        gate.withLock {
            refresh(true)
            try { client().testWrite(); error(null); Result.success("连接成功，可以备份") }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { val failure = backupError(e); error(failure.human); Result.failure(failure) }
            finally { refresh(false) }
        }
    }
    private val pendingFolder get() = File(context.noBackupFilesDir, "webdav-upload")
    private fun discardPending(budget: NutstoreRequests.Account? = cloud.budget(config, requests), keepContinuation: Boolean = false) {
        check(pendingFolder.deleteRecursively())
        if (!keepContinuation) {
            budget?.backupPending(false)
            scheduler.cancelContinuation()
        }
        check(prefs.edit().remove("limitedPercent").apply {
            if (!keepContinuation) remove("limitedSince").remove("limitedUntil").remove("limitedPeriodic")
        }.commit())
    }

    internal fun scheduleContinuation(periodic: Boolean, continuation: Boolean, allowOverdue: Boolean = true): Boolean {
        val until = prefs.getLong("limitedUntil", 0)
        if (until == 0L || !allowOverdue && until <= System.currentTimeMillis()) return false
        val automatic = prefs.getBoolean("limitedPeriodic", periodic)
        if (!automatic || state.value.enabled) scheduler.resumeAt(until, automatic, continuation)
        return true
    }

    /** 返回是否需要 WorkManager 退避重试。 */
    internal suspend fun runBackup(periodic: Boolean, respectCooldown: Boolean = false, continuation: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        gate.withLock {
            if (continuation && !prefs.contains("limitedUntil")) return@withLock false
            val automatic = if (continuation) prefs.getBoolean("limitedPeriodic", periodic) else periodic
            if (automatic && !state.value.enabled) return@withLock false
            if (respectCooldown && System.currentTimeMillis() < prefs.getLong("limitedUntil", 0)) {
                if (!automatic) {
                    check(prefs.edit().putBoolean("limitedPeriodic", false).commit())
                    cloud.budget(config, requests)?.backupPending(true)
                }
                return@withLock true
            }
            refresh(true)
            var pending: PendingWebDavBackup? = null
            var budget: NutstoreRequests.Account? = null
            var paused = false
            val workspace = File(context.cacheDir, "backup-${UUID.randomUUID()}")
            try {
                check(workspace.mkdirs())
                val client = client()
                val passphrase = backupPassphrase()
                if (client is WebDavClient) {
                    budget = client.budget
                    budget?.backupPending(true)
                    pending = PendingWebDavBackup(pendingFolder, requireNotNull(deviceArchiveDestination()), passphrase)
                }
                client.ensureDirectory()
                ensureActive()
                val started = System.nanoTime()
                val job = currentCoroutineContext().job
                val summary = HistoryVolumes.sync(context, database, client.volumes(), workspace, passphrase, state.value.keep,
                    pending = pending, checkActive = job::ensureActive)
                BackupDiagnostics.success(context, "cloud", started, summary)
                check(prefs.edit().putLong("lastAt", summary.lastAt!!).putLong("lastBytes", summary.lastUploadBytes!!)
                    .putInt("count", summary.days).remove("limitedSince").remove("limitedUntil").remove("limitedPercent")
                    .remove("limitedPeriodic").remove("error").commit())
                LocalOnboarding.backupSucceeded(context)
                BackupRestore.clearSnapshots(context)
                if (automatic) syncDiary(client)
                false
            } catch (e: CancellationException) { throw e }
            catch (e: WebDavRateLimit) {
                val now = System.currentTimeMillis()
                val since = prefs.getLong("limitedSince", now)
                val until = backupRetryAt(now, since, e)
                val minutes = ((until - now + 59_999L) / 60_000L).coerceAtLeast(1)
                val progress = (pending?.percent ?: 0).takeIf { it > 0 } ?: prefs.getInt("limitedPercent", 0)
                val advice = if (e.server && now - since >= 6 * 3_600_000L) "。持续限流时可改用其他网盘" else ""
                val message = "网盘限制了请求次数，已传 ${progress}%，约 $minutes 分钟后继续$advice"
                check(prefs.edit().apply {
                    if (e.server) putLong("limitedSince", since)
                    putLong("limitedUntil", until)
                    putInt("limitedPercent", progress)
                    putBoolean("limitedPeriodic", automatic)
                    putString("error", message)
                }.commit())
                paused = true
                true
            }
            catch (e: Exception) {
                val failure = backupError(e)
                paused = continuation && failure.retryable
                if (!paused) check(prefs.edit().remove("limitedUntil").commit())
                error(failure.human)
                failure.retryable
            }
            finally {
                if (!paused) budget?.backupPending(false)
                workspace.deleteRecursively(); refresh(false)
            }
        }
    }
    /** 日记错误单独记一次诊断，绝不改已成功的备份状态。取消仍正常向上传递。 */
    private suspend fun syncDiary(client: RemoteStore) {
        val repository = diary ?: return
        if (!repository.cloudSync.value) return
        var failed = false
        val today = java.time.LocalDate.now()
        for (date in listOf(today.minusDays(1), today)) {
            try {
                client.uploadDiary(date, repository.markdown(date, date, false))
            } catch (e: CancellationException) { throw e }
            catch (caught: Exception) {
                FailureNotes.record("backup/AndroidBackupRepository.kt:164", caught)
                failed = true }
        }
        if (failed) {
            // 不保存原文、响应体、账号或异常信息；诊断写盘失败也不影响 ZIP 备份。
            runCatching {
                context.getSharedPreferences("diary-sync", Context.MODE_PRIVATE).edit()
                    .putLong("lastFailureAt", System.currentTimeMillis())
                    .putString("lastFailure", "日记上传失败，下次定时备份时重试").commit()
            }.onFailure {
                FailureNotes.record("backup/AndroidBackupRepository.kt:168", it)
            }
            android.util.Log.w("DiarySync", "日记上传失败，下次定时备份时重试")
        }
    }

    private fun restoreClient(): RemoteStore {
        val remote = client()
        return if (remote is WebDavClient) remote.forRestore { pause ->
            val until = pause.until.takeIf { it > 0L } ?: System.currentTimeMillis() + NutstoreRequests.WINDOW_MS
            while (true) {
                val remaining = until - System.currentTimeMillis()
                if (remaining <= 0) break
                error("网盘限制了请求次数，${(remaining + 59_999) / 60_000} 分钟后继续")
                Thread.sleep(minOf(60_000L, remaining))
            }
            error(null)
        } else remote
    }

    override suspend fun restore(name: String, passphrase: String?): Result<Unit> = withContext(Dispatchers.IO) {
        gate.withLock {
            refresh(true)
            try {
                ensureActive()
                val remote = restoreClient()
                runInterruptible {
                    if (historyPath(name)) restoreVolumes(remote.volumes(), passphrase, name)
                    else BackupRestore.restore(context, remote, name, database,
                        storedPassphrase = runCatching { passphrases.read() }.onFailure {
                            FailureNotes.record("backup/AndroidBackupRepository.kt:184", it)
                        }.getOrNull(), suppliedPassphrase = passphrase,
                        closeDatabase = closeDatabase, restartProcess = restartProcess,
                        onStage = { _restoreProgress.value = RestoreProgress(it) }, beforeStage = beforeStage)
                }
                error(null)
                Result.success(Unit)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { val failure = backupError(e); error(failure.human); Result.failure(failure) }
            finally { refresh(false) }
        }
    }
    override suspend fun confirmRestore(): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            BackupRestore.confirmStaged(context, confirmClose, confirmRestart)
            Result.success(Unit)
        } catch (e: Exception) { Result.failure(backupError(e)) }
    }
    override fun cancelRestore() { BackupRestore.cancelStaged(context) }
    override fun hasStagedRestore() = BackupRestore.hasStaged(context)

    @Synchronized override fun setLocalFolder(tree: Uri) {
        try {
            val name = localFiles.select(tree)
            // 换手机时还没有备份口令，也必须先保存文件夹，随后恢复入口才能接收用户输入的口令。
            val count = runCatching {
                withWorkspace { HistoryVolumes.summary(localFiles.volumes(tree), it, runCatching { passphrases.read() }.onFailure {
                    FailureNotes.record("backup/AndroidBackupRepository.kt:197", it)
                }.getOrNull())?.days ?: 0 }
            }.onFailure {
                FailureNotes.record("backup/AndroidBackupRepository.kt:196", it)
            }.getOrDefault(-1)
            check(prefs.edit().apply {
                if (prefs.getString("localTree", null) != tree.toString()) remove("localLastAt").remove("localLastBytes")
            }.putBoolean("localDownloads", false).putString("localTree", tree.toString()).putString("localFolderName", name)
                .putInt("localCount", count).remove("localError").remove("localFolderError").commit())
            refreshLocal(); schedule()
        } catch (e: Exception) {
            BackupDiagnostics.record(context, "setLocalFolder", e)
            val message = (e as? BackupFailure)?.human ?: if (e is SecurityException) LocalBackupFiles.REAUTHORIZE else LocalBackupFiles.INACCESSIBLE
            folderError(message); localError(LocalBackupFiles.INACCESSIBLE)
        }
    }
    @Synchronized override fun useDownloadsFolder() {
        check(prefs.edit().apply {
            if (!downloadsSelected()) remove("localLastAt").remove("localLastBytes").remove("localCount")
        }.putBoolean("localDownloads", true).remove("localTree")
            .putString("localFolderName", DownloadsBackupFiles.label(context))
            .remove("localError").remove("localFolderError").commit())
        refreshLocal(); schedule()
    }
    private fun localVolumes(): VolumeStore = if (downloadsSelected()) DownloadsBackupFiles(context) else localFiles.volumes(localTree())
    private fun localSource(name: String): Uri = if (downloadsSelected()) DownloadsBackupFiles(context).source(name) else localFiles.source(localTree(), name)
    @Synchronized override fun setLocalAuto(enabled: Boolean) {
        check(prefs.edit().putBoolean("localAuto", enabled).commit()); refreshLocal(); schedule()
    }
    @Synchronized override fun setKeep(count: Int) {
        require(count in setOf(3, 7, 30))
        check(prefs.edit().putInt("keep", count).commit()); refresh()
    }
    @Synchronized override fun setLocalKeep(count: Int) {
        require(count in setOf(1, 3, 7, 30))
        check(prefs.edit().putInt("localKeep", count).commit()); refreshLocal()
    }
    private fun localTree(): Uri = prefs.getString("localTree", null)?.let(Uri::parse)
        ?: throw BackupFailure(LocalBackupFiles.INACCESSIBLE)
    override fun backupLocalNow() { scheduler.runLocalNow() }
    override suspend fun localBackups(): Result<List<RemoteBackup>> = localOperation(readOnly = true) {
        HistoryVolumes.list(localVolumes())
    }
    internal suspend fun runLocalBackup(periodic: Boolean): Boolean {
        if (periodic && !local.value.auto) return false
        val result = localOperation {
            val store = localVolumes()
            withWorkspace { work ->
                val started = System.nanoTime()
                val summary = HistoryVolumes.sync(context, database, store, work, backupPassphrase(), local.value.keep)
                BackupDiagnostics.success(context, "local", started, summary)
                check(prefs.edit().putLong("localLastAt", summary.lastAt!!).putLong("localLastBytes", summary.lastUploadBytes!!)
                    .putInt("localCount", summary.days).commit())
                LocalOnboarding.backupSucceeded(context)
                BackupRestore.clearSnapshots(context)
            }
        }
        return (result.exceptionOrNull() as? BackupFailure)?.retryable == true
    }
    override suspend fun exportTo(target: Uri): Result<Unit> {
        val job=currentCoroutineContext().job
        return localOperation(folderOperation = false) {
            withWorkspace { work ->
                val file = File(work, "export.zip")
                DayVolumes.export(context, database, work, file, backupPassphrase(),job::ensureActive)
                localFiles.export(file, target,job::ensureActive)
                check(prefs.edit().putLong("localLastAt", System.currentTimeMillis()).putLong("localLastBytes", file.length()).commit())
                LocalOnboarding.backupSucceeded(context)
                BackupRestore.clearSnapshots(context)
            }
        }
    }
    private fun <T> withWorkspace(block: (File) -> T): T {
        val workspace = File(context.cacheDir, "resound-volumes-${UUID.randomUUID()}").apply { check(mkdirs()) }
        return try { block(workspace) } finally { workspace.deleteRecursively() }
    }
    override suspend fun cloudSummary(): Result<BackupSummary?> = cloudOperation(readOnly = true) {
        withWorkspace { HistoryVolumes.summary(client().volumes(), it, runCatching { passphrases.read() }.onFailure {
            FailureNotes.record("backup/AndroidBackupRepository.kt:266", it)
        }.getOrNull()) }
    }
    override suspend fun localSummary(): Result<BackupSummary?> = localOperation(readOnly = true) {
        withWorkspace { HistoryVolumes.summary(localVolumes(), it, runCatching { passphrases.read() }.onFailure {
            FailureNotes.record("backup/AndroidBackupRepository.kt:269", it)
        }.getOrNull()) }
    }
    override suspend fun restoreAllFromCloud(passphrase: String?): Result<Unit> = cloudOperation {
        runInterruptible { restoreVolumes(restoreClient().volumes(), passphrase) }
    }
    override suspend fun restoreAllFromLocal(passphrase: String?): Result<Unit> = localOperation {
        restoreVolumes(localVolumes(), passphrase)
    }
    private fun restoreVolumes(store: VolumeStore, passphrase: String?, checkpoint: String? = null) {
        BackupRestore.restoreVolumes(context, store, database, runCatching { passphrases.read() }.onFailure {
            FailureNotes.record("backup/AndroidBackupRepository.kt:278", it)
        }.getOrNull(),
            passphrase, closeDatabase, restartProcess, checkpoint,
            onStage = { _restoreProgress.value = RestoreProgress(it) }, beforeStage = beforeStage)
    }
    private suspend fun <T> cloudOperation(readOnly: Boolean = false, block: suspend () -> T): Result<T> = withContext(Dispatchers.IO) {
        gate.withLock {
            if (!readOnly) refresh(true)
            try { ensureActive(); Result.success(block()).also { if (!readOnly) error(null) } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { val failure = backupError(e); if (!readOnly) error(failure.human); Result.failure(failure) }
            finally { if (!readOnly) refresh(false) }
        }
    }
    override suspend fun restoreLocal(name: String, passphrase: String?): Result<Unit> = localOperation {
        if (historyPath(name)) restoreVolumes(localVolumes(), passphrase, name)
        else restoreSource(localSource(name), passphrase, name)
    }
    override suspend fun restoreFrom(source: Uri, passphrase: String?): Result<Unit> = localOperation(folderOperation = false) {
        restoreSource(source, passphrase)
    }
    private fun restoreSource(source: Uri, passphrase: String?, name: String? = null) {
        val download = File(context.cacheDir, "resound-import-${UUID.randomUUID()}")
        try {
            _restoreProgress.value = RestoreProgress("正在读取备份文件…")
            localFiles.read(source, download)
            BackupRestore.restoreFile(context, download, database,
                storedPassphrase = runCatching { passphrases.read() }.onFailure {
                    FailureNotes.record("backup/AndroidBackupRepository.kt:302", it)
                }.getOrNull(), suppliedPassphrase = passphrase,
                closeDatabase = closeDatabase, restartProcess = restartProcess,
                fetchBase = { base, target -> localFiles.read(localSource(base), target) }, expectedName = name,
                onStage = { _restoreProgress.value = RestoreProgress(it) }, beforeStage = beforeStage)
        } finally { download.delete() }
    }
    private suspend fun <T> localOperation(readOnly: Boolean = false, folderOperation: Boolean = true, block: () -> T): Result<T> = withContext(Dispatchers.IO) {
        gate.withLock {
            if (!readOnly) refreshLocal(true)
            try { ensureActive(); val result = block(); if (folderOperation && !readOnly) folderError(null); if (!readOnly) localError(null); Result.success(result) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val failure = e as? BackupFailure ?: BackupFailure(
                    if (e is SecurityException) LocalBackupFiles.REAUTHORIZE
                    else if (e is java.io.FileNotFoundException) LocalBackupFiles.INACCESSIBLE
                    else "本机备份处理失败，请重试")
                if (folderOperation) { folderError(failure.human); refreshLocal() }
                if (!readOnly) localError(failure.human); Result.failure(failure)
            } finally { if (!readOnly) refreshLocal(false) }
        }
    }
    internal companion object {
        private val gate = Mutex()
        const val DEFAULT_DONE = "localDefault223"
        /** 首页提示“已自动备份到 Download/TaoSheng”：自动打开的才提示，第一次备份成功后显示 */
        const val DEFAULT_NOTICE = "localDefaultNotice"
    }
}
