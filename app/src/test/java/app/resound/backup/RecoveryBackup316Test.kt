package app.resound.backup

import android.app.Application
import app.resound.data.CaptureDatabase
import app.resound.data.open
import app.resound.data.testSql
import app.resound.diagnostics.FailureNotes
import app.resound.digest.SecretStore
import app.resound.official.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.KeyGenerator

class RecoveryTestApp : Application(), RecoveryOwner {
    private var key = KeyGenerator.getInstance("AES").generateKey()
    var unreadable = false
    override lateinit var recovery: AndroidRecoveryStore
    fun reopen(reinstall: Boolean = false) {
        val prefs = getSharedPreferences(PreferenceBackupPolicy.RECOVERY, 0)
        if (reinstall) {
            key = KeyGenerator.getInstance("AES").generateKey()
            prefs.edit().clear().commit()
            getSharedPreferences("official-device", 0).edit().clear().commit()
        }
        recovery = AndroidRecoveryStore(this, SecretStore(prefs) {
            if (unreadable) error("模拟密钥不可用")
            key
        })
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = RecoveryTestApp::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RecoveryBackup316Test {
    private val app get() = RuntimeEnvironment.getApplication() as RecoveryTestApp
    private val first = "0123456789ABCDEFGHJK"
    private val second = "9".repeat(20)
    private val third = "A".repeat(20)
    private val root by lazy { File(app.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() } }
    private fun work() = File(root, UUID.randomUUID().toString()).apply { mkdirs() }
    private var calls = 0
    private var answer: () -> OfficialResponse = { success(first) }
    private fun success(code: String) = OfficialResponse(200,
        """{"code":"$code","wallet":{"trialMillicredits":0,"paidMillicredits":0,"revision":1}}""")
    private fun refusal(error: OfficialError) = OfficialResponse(409, """{"error":{"code":"${error.wire}"}}""")
    private fun service(): OfficialClient {
        val identity = object : OfficialIdentity {
            override val registered = true
            override val recovery = app.recovery
            override fun nonce() = "nonce"
            override fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
            override suspend fun resolve(registrar: OfficialRegistrar, startNew: Boolean) =
                OfficialDevice("local") { "signed" }
        }
        val discovery = OfficialDiscovery(emptyList(), { error("不联网") }, { _, _ -> false }, { null }, {},
            OfficialConfig.direct("https://fixture.invalid"))
        val requests = OfficialRequests({ _, _, _ -> calls++; answer() }, identity, { 123L }, { null })
        return OfficialClient(discovery, requests, Dispatchers.Unconfined, 1) { 0L }
    }

    @Before fun setup() {
        app.reopen(true)
        app.getSharedPreferences("official-device", 0).edit().putString("id", "local").commit()
        app.deleteDatabase("capture.db")
        listOf("backup-restore", "restore-journal", "backup-restore-done").forEach {
            File(app.noBackupFilesDir, it).deleteRecursively()
        }
    }
    @After fun cleanup() { root.deleteRecursively(); app.deleteDatabase("capture.db") }

    private inline fun withDatabase(block: (CaptureDatabase) -> Unit) {
        val db = CaptureDatabase.open(app)
        try { db.testSql; block(db) } finally { db.close() }
    }

    private fun capture(): File = work().also { BackupSettings.capture(app, it) }
    private fun code(dir: File = capture()) = BackupSettings.recoveryCode(JSONObject(File(dir, "secrets.json").readText()))

    @Test fun fullZipAcceptedByPreviewAndReinstallOnlyOffersConfirmation() = runBlocking {
        service().createRecoveryCode()
        val zip = File(root, "backup.zip")
        withDatabase { db ->
            BackupArchive.create(app, db, work(), zip, 1)
        }
        val verified = File(root, "verified")
        BackupArchive.verify(zip, verified, CaptureDatabase.VERSION)
        assertLegacyCompatible(verified)
        assertEquals(first, code(verified))
        assertFalse(File(verified, "settings.json").readText().contains(first))
        assertFalse(File(verified, "shared_prefs/official-recovery.xml").exists())
        app.reopen(true)
        val service = service()
        BackupRestore.stage(app, verified)
        BackupRestore.applyPending(app)
        assertEquals(SavedRecovery(found = first), service.savedRecovery.value)
        assertEquals(first, code())
        assertEquals(1, calls)
        service.dismissFoundRecovery()
        assertNull(code())
    }

    // 固定 v0.8.8-preview.1 的分类和校验条件，不引用新版分类表。v0.8.0 起密钥校验相同。
    private fun assertLegacyCompatible(dir: File) {
        val groups = setOf("digest-secrets", "push-secrets", "backup-secrets", "transcribe",
            "transcribe-header-secrets", "location-secrets", "backup-encryption-secrets")
        val asr = setOf("encryptedKey", "customEncryptedKey", "qwenEncryptedKey", "planEncryptedKey")
        val prefs = ("search-history zone-history marks transcribe local-asr capture ui review push diary digest backup " +
            "ask-selection usage inputs voice-input llm-providers llm-balance asr-speed night env-sound redo-choices " +
            "import-kinds app-update folder-imports devices device-cards device-drivers location quick_prefs device-ui " +
            "playback-title screen-time playback-hints").split(" ")
        val settings = JSONObject(File(dir, "settings.json").readText())
        settings.keys().forEach { name ->
            require(name in prefs)
            settings.getJSONObject(name).keys().forEach { key ->
                val item = settings.getJSONObject(name).getJSONObject(key)
                require(item.getString("type") in setOf("boolean", "int", "long", "float", "set", "string"))
                item.get("value")
            }
        }
        val secrets = JSONObject(File(dir, "secrets.json").readText())
        secrets.keys().forEach { name ->
            require(name in groups)
            secrets.getJSONObject(name).keys().forEach { key ->
                require(name != "transcribe" || key in asr)
                secrets.getJSONObject(name).getString(key)
            }
        }
        // 旧版 LocalSecretWriter 在此分类只导入 passphrase。
        assertTrue(secrets.getJSONObject("backup-encryption-secrets").keys().asSequence().none { it == "passphrase" })
    }

    @Test fun encryptedIncrementalAndInterruptedUploadUseNewestCodeEvenWithoutRowChanges() = runBlocking {
        val disk = DirectoryVolumeStore(work())
        val pass = "fixture-password"
        val service = service()
        val verified = File(root, "verified")
        withDatabase { db ->
            var interrupt = false
            val store = object : VolumeStore by disk {
                override fun put(path: String, source: File) {
                    if (interrupt && historyPath(path)) throw IOException()
                    disk.put(path, source)
                }
            }
            fun sync() = HistoryVolumes.sync(app, db, store, work(), pass,
                pending = PendingWebDavBackup(File(root, "pending"), "test", pass))
            service.createRecoveryCode()
            sync()
            interrupt = true
            assertTrue(runCatching { sync() }.exceptionOrNull() is IOException)
            answer = { success(second) }
            service.createRecoveryCode()
            interrupt = false
            sync()
            DayVolumes.restore(app, HistoryVolumes.latest(store, work()), work(), verified, pass, null)
        }
        assertEquals(second, code(verified))
        app.reopen(true)
        BackupRestore.stage(app, verified)
        BackupRestore.applyPending(app)
        assertEquals(SavedRecovery(found = second), service().savedRecovery.value)
        assertEquals(2, calls)
    }

    @Test fun oldBackupAndFailedRestoreLeaveBothSlotsIntact() = runBlocking {
        val empty = capture()
        val service = service()
        service.createRecoveryCode()
        val original = capture()
        answer = { success(second) }
        service.createRecoveryCode()
        BackupSettings.apply(app, original)
        val expected = SavedRecovery(second, first)
        assertEquals(expected, service.savedRecovery.value)
        BackupSettings.apply(app, empty)
        assertEquals(expected, service.savedRecovery.value)
        assertEquals(second, code())
        val pending = capture()
        File(pending, "secrets.json").apply { writeText(readText().replace(second, third)) }
        File(pending, "day-volumes").writeText("37")
        File(pending, BackupArchive.DATABASE).apply { parentFile!!.mkdirs(); writeText("fixture") }
        BackupRestore.stage(app, pending)
        var reached = false
        BackupRestore.applyPending(app) {
            reached = service.savedRecovery.value == SavedRecovery(second, third)
            throw IOException()
        }
        assertTrue(reached)
        assertEquals(expected, service.savedRecovery.value)
        app.reopen()
        assertEquals(expected, app.recovery.saved.value)
    }

    @Test fun oldCodeIsAlreadyAbsentAtSendAndOnlyExplicitRefusalBringsItBack() = runBlocking {
        val service = service()
        service.createRecoveryCode()
        answer = { refusal(OfficialError.InvalidRequest) }
        assertTrue(runCatching { service.createRecoveryCode() }.isFailure)
        assertEquals(first, code())
        answer = {
            assertNull(code())
            app.reopen()
            assertNull(app.recovery.saved.value.current)
            throw IOException()
        }
        val failure = runCatching { service.createRecoveryCode() }.exceptionOrNull()
        assertEquals(OfficialError.Network, (failure as OfficialException).error)
        app.reopen()
        assertNull(code())
    }

    @Test fun lostRestoreKeepsInputUntilSuccessOrInvalidAndMovedOnlyClearsItsOwner() = runBlocking {
        val service = service()
        service.createRecoveryCode()
        answer = { throw IOException() }
        assertTrue(runCatching { service.restore(second) }.isFailure)
        app.reopen()
        val restarted = service()
        assertEquals(SavedRecovery(found = second), restarted.savedRecovery.value)
        answer = { success(third) }
        assertEquals(third, restarted.restore(second).second)
        assertEquals(SavedRecovery(third), restarted.savedRecovery.value)
        app.recovery.found(first)
        answer = { refusal(OfficialError.RecoveryInvalid) }
        assertTrue(runCatching { restarted.restore(first) }.isFailure)
        assertEquals(SavedRecovery(third), restarted.savedRecovery.value)
        app.recovery.moved("other")
        assertEquals(third, code())
        answer = { refusal(OfficialError.WalletMoved) }
        assertTrue(runCatching { restarted.refreshWallet() }.isFailure)
        assertNull(code())
    }

    @Test fun unreadableCodeDoesNotBlockBackupAndSaveFailureDoesNotReviveOldCode() = runBlocking {
        val service = service()
        service.createRecoveryCode()
        assertFalse(app.getSharedPreferences(PreferenceBackupPolicy.RECOVERY, 0).all.toString().contains(first))
        app.unreadable = true
        assertNull(code())
        assertTrue(FailureNotes.dump().contains("official/recovery-read"))
        assertFalse(FailureNotes.dump().contains(first))
        answer = { success(second) }
        assertEquals(second, service.createRecoveryCode())
        app.unreadable = false
        app.reopen()
        assertNull(code())
    }
}
