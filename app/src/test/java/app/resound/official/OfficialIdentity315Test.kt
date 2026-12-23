package app.resound.official

import android.app.Application
import android.content.SharedPreferences
import app.resound.diagnostics.ServiceDiagnostics
import app.resound.digest.SecretStore
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.security.*
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class OfficialIdentity315Test {
    private val context get() = RuntimeEnvironment.getApplication()
    private val disk = context.getSharedPreferences("official-device", 0)
    private val diagnostics = ServiceDiagnostics(context)
    private var failCommit = 0
    private val prefs = object : SharedPreferences by disk {
        override fun edit(): SharedPreferences.Editor {
            val editor = disk.edit()
            return object : SharedPreferences.Editor by editor {
                override fun commit(): Boolean {
                    val saved = editor.commit() // 模拟即使写盘失败，进程里的偏好也已经改变
                    return saved && --failCommit != 0
                }
            }
        }
    }

    private val encoder = Base64.getEncoder()
    private val decoder = Base64.getDecoder()
    private fun pair() = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    private fun KeyPair.spki() = encoder.encodeToString(public.encoded)
    private fun KeyPair.fingerprint() = MessageDigest.getInstance("SHA-256").digest(public.encoded).toHexString()
    private val entries = mutableMapOf<String, KeyPair>()
    private val generated = mutableMapOf<String, String>()
    private val deleted = mutableListOf<String>()
    private val invalidated = mutableSetOf<String>()
    private var readErrors = 0
    private val keys = object : OfficialKeys {
        override val strongBox = false
        override fun contains(alias: String) = alias in entries
        override fun aliases() = entries.keys.toList()
        override fun read(alias: String): KeyPair? {
            if (readErrors-- > 0) throw KeyStoreException()
            return entries[alias]
        }
        override fun generate(alias: String, challenge: ByteArray?, strongBox: Boolean): KeyPair {
            assertTrue(alias.startsWith(OFFICIAL_PREFIX))
            assertFalse(alias in entries || alias in generated)
            generated[alias] = encoder.encodeToString(challenge!!)
            return pair().also { entries[alias] = it }
        }
        override fun chain(alias: String) = emptyList<ByteArray>()
        override fun delete(alias: String) {
            assertTrue(entries.getValue(alias).spki() in invalidated)
            assertNotEquals(alias, disk.getString("alias", null))
            assertEquals(devices.values.single(), disk.getString("id", null))
            entries.remove(alias)
            deleted += alias
        }
    }

    private val devices = mutableMapOf<String, String>()
    private val paths = mutableListOf<String>()
    private val cancelled = mutableSetOf<String>()
    private var sequence = 0
    private var id: String? = null
    private var beforeRegister: suspend () -> Unit = {}
    private var afterRegister: () -> Unit = {}
    private var resumeReply: (() -> OfficialResponse)? = null
    private val codes = mutableListOf<String>()
    private val wallet = """{"trialMillicredits":0,"paidMillicredits":0,"revision":1,"recoveryCode":"new"}"""
    private fun JsonObject.field(name: String) = getValue(name).jsonPrimitive.content
    private fun verify(spki: String, bytes: ByteArray, signature: String) {
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(decoder.decode(spki)))
        assertTrue(Signature.getInstance("SHA256withECDSA").run {
            initVerify(key)
            update(bytes)
            verify(decoder.decode(signature))
        })
    }

    private val transport = OfficialTransport { url, headers, bytes ->
        val path = url.substringAfter("/v1/")
        paths += path
        val json = bytes?.let { Json.parseToJsonElement(it.decodeToString()).jsonObject } ?: buildJsonObject {}
        if (path == "challenges" || path.startsWith("devices/")) assertTrue(headers.isEmpty())
        when (path) {
            "challenges" -> {
                sequence++
                val challenge = encoder.encodeToString(ByteArray(32) { sequence.toByte() })
                OfficialResponse(200, """{"challenge":"$challenge"}""")
            }
            "devices/register" -> {
                val alias = disk.getString("alias", null)!!
                val key = entries.getValue(alias)
                assertEquals(key.spki(), json.field("publicKey"))
                assertEquals(key.fingerprint(), disk.getString("fingerprint", null))
                assertEquals(generated[alias], json.field("challenge"))
                assertEquals(disk.getString("pendingChallenge", null), json.field("challenge"))
                assertFalse(json.field("challenge") in cancelled)
                assertFalse("androidIdHash" in json)
                beforeRegister()
                devices[key.spki()] = "device-$sequence"
                assertEquals(1, devices.size)
                afterRegister()
                OfficialResponse(200, """{"deviceId":"${devices.values.single()}"}""")
            }
            "devices/resume" -> {
                val publicKey = json.field("publicKey")
                val fresh = json.field("challenge")
                val pending = json["pendingChallenge"]?.jsonPrimitive?.content
                assertEquals(disk.getString("pendingChallenge", null), pending)
                assertNotEquals(pending, fresh)
                verify(publicKey, "app.resound:official:resume:v1\n$fresh\n${pending.orEmpty()}".encodeToByteArray(), json.field("signature"))
                resumeReply?.invoke() ?: devices[publicKey]?.let {
                    OfficialResponse(200, """{"status":"found","deviceId":"$it"}""")
                } ?: run {
                    pending?.let(cancelled::add)
                    invalidated += publicKey
                    OfficialResponse(200, """{"status":"not_found"}""")
                }
            }
            else -> {
                val h = headers.toMap()
                assertEquals(devices.values.single(), h["X-TS-Device"])
                val data = officialSigningBytes(if (bytes == null) "GET" else "POST", "/v1/$path", 123,
                    h.getValue("X-TS-Nonce"), bytes ?: byteArrayOf()) { MessageDigest.getInstance("SHA-256").digest(it) }
                verify(devices.keys.single(), data, h.getValue("X-TS-Signature"))
                if ("code" in json) {
                    codes += json.field("code")
                    if (codes.size % 2 == 1) throw IOException()
                }
                OfficialResponse(200, wallet)
            }
        }
    }

    private val recoveryKey = KeyGenerator.getInstance("AES").generateKey()
    private fun recoveryStore() = AndroidRecoveryStore(context,
        SecretStore(context.getSharedPreferences("official-recovery", 0)) { recoveryKey })
    private fun identity() = AndroidOfficialIdentity(prefs, keys, { id }, diagnostics::recordIdentity, recoveryStore())
    private fun client(bindingStore: OfficialBindingStore? = null): OfficialClient {
        val discovery = OfficialDiscovery(emptyList(), { error("禁止联网") }, { _, _ -> false }, { null }, {},
            OfficialConfig.direct("https://fixture.invalid"))
        val requests = OfficialRequests(transport, identity(), { 123L }, { null }, bindingStore = bindingStore)
        return OfficialClient(discovery, requests, Dispatchers.Unconfined, 1) { 0L }
    }

    private fun legacy(record: Boolean = true): KeyPair {
        val key = pair()
        entries[LEGACY_ALIAS] = key
        devices[key.spki()] = "legacy"
        if (record) disk.edit().putString("id", "legacy").putString("fingerprint", key.fingerprint()).commit()
        return key
    }

    private suspend fun failure(error: OfficialError, call: suspend () -> Any) {
        val e = runCatching { call() }.exceptionOrNull()
        assertEquals(error, (e as? OfficialException)?.error)
        assertTrue(devices.size <= 1)
        assertTrue(deleted.isEmpty())
    }

    private fun intact() {
        assertEquals(1, devices.size)
        assertTrue(deleted.isEmpty())
        assertEquals(devices.values.single(), disk.getString("id", null))
        assertEquals(devices.keys.single(), entries.values.single().spki())
        assertFalse(disk.contains("pendingChallenge"))
    }

    @Test fun lostReplyResumesFollowingRestart() = runBlocking {
        afterRegister = { throw IOException() }
        failure(OfficialError.Network) { client().refreshWallet() }
        val original = devices.toMap()
        client().refreshWallet()
        assertEquals(original, devices)
        assertEquals(listOf("challenges", "devices/register", "challenges", "devices/resume", "wallet"), paths)
        assertTrue("已找回" in diagnostics.identitySummary())
        intact()
    }

    @Test fun removedDeviceArchivesWorkingKeyAndRegistersOnlyOnce() = runBlocking {
        val old = legacy()
        devices.remove(old.spki())
        val settings = AndroidOfficialSettings(context.getSharedPreferences("official-settings", 0))
        settings.saveRemovedDevice("legacy")
        val service = client(settings)
        assertTrue(service.removed.value)
        service.startNewIdentity()
        service.startNewIdentity()
        assertEquals(listOf("challenges", "devices/register"), paths)
        assertEquals("device-1", disk.getString("id", null))
        assertTrue(disk.contains("archive:$LEGACY_ALIAS"))
        assertEquals(old, entries[LEGACY_ALIAS])
        assertFalse(service.removed.value)
        assertNull(settings.removedDevice())
    }

    @Test fun failedConfirmationCannotPublishInMemoryId() = runBlocking {
        failCommit = 2
        val service = client()
        failure(OfficialError.IdentityUnavailable) { service.refreshWallet() }
        assertFalse(service.registered)
        assertTrue(disk.contains("pendingChallenge"))
        service.refreshWallet()
        assertEquals(1, paths.count { it == "devices/resume" })
        intact()
    }

    @Test fun failedPendingCommitSendsNothingAndOrphanIsCheckedFirst() = runBlocking {
        failCommit = 1
        failure(OfficialError.IdentityUnavailable) { client().refreshWallet() }
        assertEquals(listOf("challenges"), paths)
        val old = entries.keys.single()
        client().refreshWallet()
        assertTrue(paths.indexOf("devices/resume") in 0 until paths.indexOf("devices/register"))
        assertEquals(listOf(old), deleted)
        assertEquals(1, devices.size)
    }

    @Test fun undeliveredRequestIsRevokedBeforeFreshAttestedKey() = runBlocking {
        beforeRegister = { throw IOException() }
        failure(OfficialError.Network) { client().refreshWallet() }
        val old = entries.keys.single()
        beforeRegister = {}
        client().refreshWallet()
        assertEquals(setOf(generated.getValue(old)), cancelled)
        assertEquals(2, generated.values.distinct().size)
        assertEquals(listOf(old), deleted)
        assertEquals(1, devices.size)
    }

    @Test fun inconclusiveResumeNeverReplacesPendingIdentity() = runBlocking {
        afterRegister = { throw IOException() }
        failure(OfficialError.Network) { client().refreshWallet() }
        val before = disk.all
        val original = entries.toMap()
        val moved = """{"error":{"code":"WALLET_MOVED"}}"""
        val replies = listOf(null, OfficialResponse(503, moved), OfficialResponse(404, """{"status":"not_found"}"""),
            OfficialResponse(429, "{}"), OfficialResponse(200, "{"), OfficialResponse(200, """{"status":"found","deviceId":null}"""),
            OfficialResponse(401, """{"error":{"code":"ASSERTION_INVALID"}}"""))
        for (response in replies) {
            resumeReply = { response ?: throw IOException() }
            val expected = when (response?.status) {
                null -> OfficialError.Network
                503 -> OfficialError.WalletMoved
                401 -> OfficialError.AssertionInvalid
                else -> OfficialError.Unknown
            }
            failure(expected) { client().refreshWallet() }
            assertEquals(before, disk.all)
            assertEquals(original, entries)
        }
        resumeReply = null
        client().refreshWallet()
        intact()
    }

    @Test fun keystoreExceptionsAreRetryableAndDoNotChangeRecords() = runBlocking {
        legacy()
        val before = disk.all
        readErrors = 3
        failure(OfficialError.IdentityUnavailable) { client().refreshWallet() }
        assertTrue(OfficialError.IdentityUnavailable.retryable)
        assertTrue(paths.isEmpty())
        assertEquals(before, disk.all)
        readErrors = 1
        client().refreshWallet()
        assertEquals(listOf("wallet"), paths)
        intact()
    }

    @Test fun missingKeyWaitsForUserAndCanReturnBeforeRestart() = runBlocking {
        val key = legacy()
        val service = client()
        entries.clear()
        failure(OfficialError.IdentityLost) { service.refreshWallet() }
        assertTrue(paths.isEmpty())
        assertEquals("legacy", disk.getString("id", null))
        entries[LEGACY_ALIAS] = key
        service.refreshWallet()
        intact()
        assertEquals(listOf("wallet"), paths)
    }

    @Test fun onlyUserCanArchiveMissingIdentityAndRepeatedTapsAreSafe() = runBlocking {
        disk.edit().putString("id", "legacy").putString("fingerprint", pair().fingerprint()).commit()
        val service = client()
        failure(OfficialError.IdentityLost) { service.refreshWallet() }
        assertTrue(paths.isEmpty())
        assertFalse(disk.contains("archive:$LEGACY_ALIAS"))
        service.startNewIdentity()
        assertNull(service.wallet.value)
        assertTrue(disk.contains("archive:$LEGACY_ALIAS"))
        service.startNewIdentity()
        service.refreshWallet()
        assertEquals(1, paths.count { it == "devices/register" })
        intact()
    }

    @Test fun lostIdentityTransfersItsCodeToConfirmationEvenAfterRestart() = runBlocking {
        legacy()
        val service = client()
        val code = service.createRecoveryCode()
        entries.clear()
        failure(OfficialError.IdentityLost) { service.refreshWallet() }
        assertEquals(SavedRecovery(code), service.savedRecovery.value)
        devices.clear()
        service.startNewIdentity()
        assertEquals(SavedRecovery(found = code), service.savedRecovery.value)
        assertEquals(service.savedRecovery.value, recoveryStore().saved.value)
    }

    @Test fun onlyExplicitMovedConflictPermitsReplacingLegacyKey() = runBlocking {
        val old = pair()
        entries[LEGACY_ALIAS] = old
        resumeReply = {
            invalidated += old.spki()
            OfficialResponse(409, """{"error":{"code":"WALLET_MOVED"}}""")
        }
        client().refreshWallet()
        assertEquals(listOf(LEGACY_ALIAS), deleted)
        assertEquals(1, devices.size)
        assertEquals(devices.keys.single(), entries.values.single().spki())
    }

    @Test fun legacyUpgradeDoesNotRegisterOrResume() = runBlocking {
        legacy()
        client().refreshWallet()
        assertEquals(listOf("wallet"), paths)
        intact()
    }

    @Test fun orphanLegacyKeyCanBeFoundWithoutPendingChallenge() = runBlocking {
        legacy(false)
        client().refreshWallet()
        assertEquals(listOf("challenges", "devices/resume", "wallet"), paths)
        intact()
    }

    @Test fun concurrentFirstCallsShareSuccessAndSignWithSameDevice() = runBlocking {
        val service = client()
        val gate = CompletableDeferred<Unit>()
        beforeRegister = { gate.await() }
        val calls = List(8) { async(start = CoroutineStart.UNDISPATCHED) { service.refreshWallet() } }
        gate.complete(Unit)
        calls.awaitAll()
        assertEquals(1, paths.count { it == "devices/register" })
        assertEquals(8, paths.count { it == "wallet" })
        intact()
    }

    @Test fun concurrentFirstCallsShareRegistrationEvenOnLostReply() = runBlocking {
        val service = client()
        val gate = CompletableDeferred<Unit>()
        beforeRegister = { gate.await() }
        afterRegister = { throw IOException() }
        val calls = List(8) { async(start = CoroutineStart.UNDISPATCHED) {
            failure(OfficialError.Network) { service.refreshWallet() }
        } }
        gate.complete(Unit)
        calls.awaitAll()
        assertEquals(listOf("challenges", "devices/register"), paths)
        service.refreshWallet()
        intact()
    }

    @Test fun absentAndroidIdIsOmittedAndSameCodesCanBeRetried() = runBlocking {
        listOf(null, "", "  ", "0000000000000000", "9774D56D682E549C").forEach {
            id = it
            assertNull(identity().anonymousInstallId())
        }
        val service = client()
        failure(OfficialError.Network) { service.redeem("redeem") }
        service.redeem("redeem")
        failure(OfficialError.Network) { service.restore("restore") }
        assertEquals("new", service.restore("restore").second)
        assertEquals(listOf("redeem", "redeem", "restore", "restore"), codes)
        intact()
    }

    @Test fun permanentlyUnreadableKeyStillAllowsUserToStartOver() = runBlocking {
        legacy()
        val service = client()
        readErrors = 3
        failure(OfficialError.IdentityUnavailable) { service.refreshWallet() }
        assertEquals(OfficialError.IdentityUnavailable, service.identityIssue.value)
        devices.clear() // 原设备仍在服务端，这里只数新建的身份
        readErrors = 3
        service.startNewIdentity()
        assertNull(service.identityIssue.value)
        assertTrue(disk.contains("archive:$LEGACY_ALIAS"))
        assertTrue(LEGACY_ALIAS in entries && deleted.isEmpty())
        assertEquals(devices.values.single(), disk.getString("id", null))
    }

    @Test fun startOverReusesKeyThatBecameReadableAgain() = runBlocking {
        legacy()
        val service = client()
        readErrors = 3
        failure(OfficialError.IdentityUnavailable) { service.refreshWallet() }
        service.startNewIdentity()
        assertNull(service.identityIssue.value)
        assertFalse("devices/register" in paths)
        intact()
    }

    @Test fun unreadableOrphanBlocksQuietlyUntilUserStartsOver() = runBlocking {
        legacy(record = false)
        val service = client()
        readErrors = 3
        failure(OfficialError.IdentityUnavailable) { service.refreshWallet() }
        assertTrue(paths.isEmpty())
        devices.clear()
        readErrors = 3
        service.startNewIdentity()
        assertTrue(LEGACY_ALIAS in entries && deleted.isEmpty())
        assertEquals(1, devices.size)
    }

    @Test fun unconfirmedIdentityWithoutKeyRegistersAgainByItself() = runBlocking {
        beforeRegister = { throw IOException() }
        failure(OfficialError.Network) { client().refreshWallet() }
        entries.clear()
        beforeRegister = {}
        client().refreshWallet()
        intact()
    }
}
