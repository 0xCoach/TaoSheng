package app.resound.official

import app.resound.net.*
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.security.*
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

class OfficialClientTest {
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    private val vector = Json.parseToJsonElement(requireNotNull(javaClass.getResource("/official/s3-signature.json")).readText()).jsonObject

    @Test fun serverBytesAndDerSignature() {
        val body = vector.text("body").encodeToByteArray()
        assertEquals(vector.text("bodyHex"), body.toHexString())
        val raw = officialSigningBytes(vector.text("method").lowercase(), vector.text("path"),
            vector.text("time").toLong(), vector.text("nonce"), body, ::sha256)
        assertArrayEquals(vector.text("content").encodeToByteArray(), raw)
        val der = Base64.getDecoder()
        val publicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der.decode(vector.text("publicKeySpki"))))
        assertTrue(Signature.getInstance("SHA256withECDSA").run {
            initVerify(publicKey)
            update(raw)
            verify(der.decode(vector.text("signature")))
        })
    }

    private val walletJson = """{"allowanceUnit":"millicredit","revision":3,"trialTokensRemaining":1250,
        "subscriptionTokensRemaining":0,"paidTokensRemaining":750,"processorsRevision":"p1","trialClaimed":true}"""
    private val receipt = """{"taoecho_credit_charge":{"requestId":"req1","chargedMillicredits":9,
        "sources":{"trial":8,"subscription":0,"creditPack":1},"entitlements":$walletJson}}"""
    @Test fun jsonReceipt() {
        val charge = parseOfficialCharge(receipt, OfficialFeature.Digest, 120)!!
        assertEquals("req1", charge.requestId)
        assertEquals(8L, charge.fromTrial)
        assertEquals(1L, charge.fromPaid)
        assertEquals(2000L, charge.wallet.totalMillicredits)
        assertNull(charge.wallet.subscriptionMillicredits)
    }

    @Test fun sseReceiptBeforeDone() {
        val frames = listOf("data: {\"choices\":[]}", "data: $receipt", "data: [DONE]")
        val charge = frames.mapNotNull { parseOfficialCharge(it, OfficialFeature.Ask, 42) }.single()
        assertEquals(OfficialFeature.Ask, charge.feature)
        assertEquals(3L, charge.wallet.revision)
    }

    private class Device(var id: String? = null) : OfficialIdentity {
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        override fun registeredId() = id
        override fun remember(deviceId: String) { id = deviceId }
        override fun registration(challenge: String) = buildJsonObject {
            put("challenge", challenge)
            put("publicKey", Base64.getEncoder().encodeToString(keys.public.encoded))
        }
        var count = 0
        override fun nonce() = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).apply { this[0] = (++count).toByte() })
        override fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
        override fun sign(bytes: ByteArray): String = Signature.getInstance("SHA256withECDSA").run {
            initSign(keys.private)
            update(bytes)
            Base64.getEncoder().encodeToString(sign())
        }
    }

    private val base = "https://official.example"
    private val direct = OfficialDiscovery(emptyList(), { error("意外访问托管站") }, { _, _ -> false }, { null }, {}, OfficialConfig.direct(base))
    private fun service(device: Device = Device(), transport: OfficialTransport) = OfficialClient(direct,
        OfficialRequests(transport, device, { 1000L }, { "p1" }), Dispatchers.Unconfined, 10) { 420_001L }

    @Test fun registrationClaimAndWallet() = kotlinx.coroutines.runBlocking {
        val paths = mutableListOf<String>()
        val device = Device()
        val engine = MockEngine { request ->
            val path = request.url.fullPath
            val body = request.body.toByteArray()
            paths += path
            val h = request.headers
            val reply = when (path) {
                "/v1/challenges" -> """{"challenge":"abc"}"""
                "/v1/devices/register" -> {
                    assertEquals("abc", Json.parseToJsonElement(body.decodeToString()).jsonObject.text("challenge"))
                    """{"deviceId":"phone"}"""
                }
                else -> {
                    assertEquals("phone", h["X-TS-Device"])
                    assertEquals("p1", h["X-TaoEcho-Processors-Revision"])
                    val bytes = officialSigningBytes(request.method.value, path, h["X-TS-Time"]!!.toLong(),
                        h["X-TS-Nonce"]!!, body, ::sha256)
                    assertTrue(Signature.getInstance("SHA256withECDSA").run {
                        initVerify(device.keys.public)
                        update(bytes)
                        verify(Base64.getDecoder().decode(h["X-TS-Signature"]!!))
                    })
                    walletJson
                }
            }
            respond(reply)
        }
        val http = networkClient(engine, NetworkTimeouts(1000, 1000, 1000))
        val client = service(device, OfficialHttpTransport { http })
        try {
            assertTrue(client.claimTrialIfEligible().trialClaimed)
            assertEquals(2000L, client.refreshWallet().totalMillicredits)
        } finally { http.close() }
        assertEquals(listOf("/v1/challenges", "/v1/devices/register", "/v1/trial/claim", "/v1/wallet"), paths)
        assertTrue(client.available.value)
    }

    @Test fun staleWalletDoesNotReplaceCurrent() {
        val client = service { _, _, _ -> error("意外联网") }
        val fresh = parseWallet(Json.parseToJsonElement(walletJson).jsonObject)
        client.accept(fresh)
        for (revision in listOf(2L, 3L)) assertEquals(fresh, client.accept(fresh.copy(revision = revision, paidMillicredits = 0)))
    }

    @Test fun skewRetriesOnceAndRetainsOffset() = runTest {
        val times = mutableListOf<String>()
        val nonces = mutableSetOf<String>()
        val client = service(Device("phone")) { _, headers, _ ->
            val h = headers.toMap()
            times += h.getValue("X-TS-Time")
            assertTrue(nonces.add(h.getValue("X-TS-Nonce")))
            if (times.size <= 2) OfficialResponse(401, """{"error":{"code":"CLOCK_SKEW"},"serverTime":5000}""")
            else OfficialResponse(200, walletJson)
        }
        val failure = runCatching { client.refreshWallet() }.exceptionOrNull() as OfficialException
        assertEquals(OfficialError.ClockSkew, failure.error)
        client.refreshWallet()
        assertEquals(listOf("1000", "5000", "5000"), times)
    }

    @Test fun discoveryRejectsForgedFileAndVerifiesCache() = runTest {
        val good = """{"api":"$base","minVersionCode":10,"switches":{"digest":true,"ask":true,"asr":false,"purchase":true},"notices":[]}""".encodeToByteArray()
        val cached = SignedConfig(good, sha256(good))
        val discovery = OfficialDiscovery(listOf("one", "two"), { SignedConfig(good, byteArrayOf()) },
            { bytes, sig -> sha256(bytes).contentEquals(sig) }, { cached }, { fail("错误签名被写入缓存") }, null)
        val config = discovery.resolve()
        assertEquals(base, config.api)
        assertFalse(config.switches.getValue("asr"))
    }

    @Test fun estimateUsesServerRateAndRoundsUp() = runTest {
        val client = service { url, headers, _ ->
            assertEquals("$base/v1/catalog", url)
            assertFalse(headers.toMap().containsKey("X-TS-Device"))
            OfficialResponse(200, """{"products":[],"payments":[],"minutesPerCredit":{"asr":1},"notices":[],"trialCredits":0}""")
        }
        assertEquals(2, client.estimateDailyAsrCredits())
    }
}
