package app.resound.official

import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OfficialBindingTest {
    private val bindId = "ticket+1"
    private val expireAt = 601_000L
    private val image = """"mime":"image/png","imageBase64":"AQID""""
    private val ticket = """{"bindId":"$bindId","checkCode":"0123","expiresAt":$expireAt,$image}"""
    private val wallet = """{"trialMillicredits":2000,"paidMillicredits":0,"supportId":"TS-AAAA-BBBB","revision":1}"""

    private class Store : OfficialBindingStore {
        private var pending: PendingBinding? = null
        private var removed: String? = null
        override fun pendingBinding() = pending
        override fun savePendingBinding(binding: PendingBinding?) { pending = binding }
        override fun removedDevice() = removed
        override fun saveRemovedDevice(id: String?) { removed = id }
    }

    private class Identity : OfficialIdentity {
        override val registered = true
        var id = "device"
        var replacements = 0
        override suspend fun resolve(registrar: OfficialRegistrar, startNew: Boolean): OfficialDevice {
            if (id == registrar.replacedDeviceId) {
                replacements++
                id = "new-device"
                registrar.onArchived()
            }
            return OfficialDevice(id) { it.decodeToString().lineSequence().take(2).joinToString(" ") }
        }
        override fun nonce() = "nonce"
        override fun sha256(bytes: ByteArray) = byteArrayOf(0)
    }

    private fun TestScope.service(store: Store = Store(), identity: Identity = Identity(),
                                  serve: (String, List<Pair<String, String>>, ByteArray?) -> OfficialResponse): OfficialClient {
        val origin = "https://fixture.invalid"
        val discovery = OfficialDiscovery(emptyList(), { error("禁止联网") }, { _, _ -> false },
            { null }, {}, OfficialConfig.direct(origin))
        val requests = OfficialRequests({ url, headers, body -> serve(url.removePrefix(origin), headers, body) },
            identity, { 1000L }, { null }, bindingStore = store)
        return OfficialClient(discovery, requests, StandardTestDispatcher(testScheduler), 1) { 0L }
    }

    @Test fun walletFeaturesFollowServerAndCarryForwardInOldReceipts() = runTest {
        val enabled = wallet.dropLast(1) + ""","features":["miniProgramStore","future"]}"""
        val disabled = wallet.dropLast(1) + ""","features":[]}"""
        var reply = enabled
        val client = service { _, _, _ -> OfficialResponse(200, reply) }
        val previous = client.refreshWallet()
        assertTrue(previous.miniProgramStore)
        assertEquals(setOf("miniProgramStore", "future"), previous.features)
        val receipt = """{"taoecho_credit_charge":{"requestId":"req","chargedMillicredits":1,
            "sources":{"trial":1,"creditPack":0,"subscription":0},"entitlements":$wallet}}"""
        assertEquals(previous.features, parseOfficialCharge(receipt, OfficialFeature.Digest, 0, previous)?.wallet?.features)
        assertFalse(parseWallet(Json.parseToJsonElement(disabled).jsonObject, previous).miniProgramStore)
        reply = wallet
        assertTrue(client.refreshWallet().features.isEmpty())
    }

    @Test fun signedBindingPollsAndRefreshesMovedWallet() = runTest {
        val store = Store()
        var polls = 0
        var walletReads = 0
        val starts = mutableListOf<String>()
        val client = service(store) { path, headers, body ->
            assertEquals("${if (body == null) "GET" else "POST"} $path", headers.toMap().getValue("X-TS-Signature"))
            OfficialResponse(200, when (path) {
                "/v1/wallet" -> if (++walletReads == 1) wallet else
                    wallet.replace("TS-AAAA-BBBB", "TS-CCCC-DDDD").replace("revision\":1", "revision\":2")
                "/v1/bind/start" -> {
                    starts += body?.decodeToString().orEmpty()
                    ticket
                }
                "/v1/bind/status?bindId=ticket%2B1" -> if (++polls == 1) """{"status":"pending"}""" else
                    """{"status":"bound","maskedOpenid":"abc***1234","deviceCount":2,"grantedCredits":3}"""
                "/v1/store/code" -> {
                    assertEquals("{}", body?.decodeToString())
                    "{$image}"
                }
                else -> error(path)
            })
        }
        client.refreshWallet()
        assertArrayEquals(byteArrayOf(1, 2, 3), client.storeCode().bytes)
        client.bindStart("Test Phone", forPurchase = true)
        client.bindStart("Test Phone")
        assertEquals(listOf("""{"deviceName":"Test Phone","intent":"buy"}""", """{"deviceName":"Test Phone"}"""), starts)
        val waiting = client.binding.value as BindingState.Waiting
        assertEquals("0123", waiting.checkCode)
        assertEquals(bindId, store.pendingBinding()?.bindId)
        val poll = launch { client.pollBinding() }
        runCurrent()
        advanceTimeBy(2_999)
        assertEquals(1, polls)
        advanceTimeBy(1)
        poll.join()
        assertEquals("TS-CCCC-DDDD", client.wallet.value?.supportId)
        assertEquals(BindingState.Bound("abc***1234", 3), client.binding.value)
        assertNull(store.pendingBinding())
    }

    @Test fun restartKeepsPendingThroughOfflineAndStopsPollingOnPageExit() = runTest {
        val store = Store()
        store.savePendingBinding(PendingBinding(bindId, expireAt))
        var checks = 0
        val client = service(store) { _, _, _ ->
            if (++checks < 2) throw IOException()
            OfficialResponse(200, """{"status":"expired"}""")
        }
        val waiting = client.binding.value as BindingState.Waiting
        assertEquals(bindId, waiting.bindId)
        assertEquals(expireAt, waiting.expiresAt)
        assertNull(waiting.image)
        assertNull(waiting.checkCode)
        val poll = launch { client.pollBinding() }
        runCurrent()
        poll.cancel()
        advanceTimeBy(9_000)
        assertEquals(1, checks)
        assertNotNull(store.pendingBinding())
        client.resumeBinding()
        assertEquals(BindingState.Expired, client.binding.value)
        assertNull(store.pendingBinding())
    }

    @Test fun removalSurvivesRestartAndClearsOnlyAfterSuccessfulRebindOrNewDevice() = runTest {
        val store = Store()
        val identity = Identity()
        var failWallet = true
        fun client() = service(store, identity) { path, _, _ ->
            when {
                path.startsWith("/v1/bind/status") -> OfficialResponse(200, """{"status":"bound"}""")
                failWallet -> OfficialResponse(409, """{"error":{"code":"DEVICE_REMOVED"}}""")
                else -> OfficialResponse(200, wallet)
            }
        }
        var client = client()
        assertEquals(OfficialError.DeviceRemoved, runCatching { client.refreshWallet() }.officialError())
        assertTrue(client.removed.value)
        store.savePendingBinding(PendingBinding(bindId, expireAt))
        client = client()
        assertTrue(client.removed.value)
        client.resumeBinding()
        assertTrue(client.removed.value)
        assertNotNull(store.pendingBinding())
        failWallet = false
        client.resumeBinding()
        assertFalse(client.removed.value)
        assertNull(store.pendingBinding())
        assertEquals(0, identity.replacements)
        failWallet = true
        assertEquals(OfficialError.DeviceRemoved, runCatching { client.refreshWallet() }.officialError())
        client.startNewIdentity()
        client.startNewIdentity()
        assertEquals(1, identity.replacements)
        assertFalse(client.removed.value)
        assertNull(store.removedDevice())
    }

    @Test fun signedEndpointSurfacesTypedErrors() = runTest {
        var reply = OfficialResponse(404, """{"error":{"code":"NOT_FOUND"}}""")
        val client = service { _, _, _ -> reply }
        assertEquals(OfficialError.NotFound, runCatching { client.storeCode() }.officialError())
        reply = OfficialResponse(504, """{"error":{"code":"WX_CODE_TIMEOUT"}}""")
        assertEquals(OfficialError.WechatCodeTimeout, runCatching { client.bindStart("Test Phone") }.officialError())
        assertTrue(client.binding.value is BindingState.Failed)
    }

    private fun Result<*>.officialError() = (exceptionOrNull() as? OfficialException)?.error

    @Test fun readsGiftOnlyWhenServerOffersIt() {
        fun gift(json: String) = kotlinx.serialization.json.Json.parseToJsonElement(json).let { it as kotlinx.serialization.json.JsonObject }.bindStatus().giftCredits
        assertEquals(100, gift("""{"status":"cancelled","giftCredits":100}"""))
        assertEquals(null, gift("""{"status":"cancelled"}"""))
    }
}
