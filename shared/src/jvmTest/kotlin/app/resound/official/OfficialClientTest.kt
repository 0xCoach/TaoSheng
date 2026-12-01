package app.resound.official

import app.resound.net.*
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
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
    private fun service(device: Device = Device(), transport: OfficialTransport) =
        service(OfficialRequests(transport, device, { 1000L }, { "p1" }))
    private fun service(requests: OfficialRequests) = OfficialClient(direct, requests, Dispatchers.Unconfined, 10) { 420_001L }

    private fun chat(client: OfficialClient, requests: OfficialRequests, experience: ExperienceConsentSettings? = null) =
        OfficialLlm(client, requests, object : OfficialSettings {
        override val allowCreditFallback = MutableStateFlow(false)
        override val cloudAsrEnabled = MutableStateFlow(false)
        override val cloudAsrDailyCap = MutableStateFlow<Int?>(null)
        override val consentedProcessorsRevision = MutableStateFlow<String?>("p1")
        override fun setAllowCreditFallback(on: Boolean) { allowCreditFallback.value = on }
        override fun setCloudAsrEnabled(on: Boolean) { cloudAsrEnabled.value = on }
        override fun setCloudAsrDailyCap(credits: Int?) { cloudAsrDailyCap.value = credits }
        override fun consentProcessors(revision: String) { consentedProcessorsRevision.value = revision }
    }, Dispatchers.Unconfined, { 1000L }, experience) { "request-ask" }

    private class ExperienceRig(val llm: OfficialLlm, val sent: MutableList<String>, val experience: TestExperience,
                                val processorCalls: () -> Int, val close: () -> Unit)
    private class TestExperience : ExperienceConsentSettings {
        var accepted: String? = null
        var declined: String? = null
        override fun acceptedExperienceRevision() = accepted
        override fun acceptExperienceRevision(revision: String) { accepted = revision }
        override fun declinedExperienceRevision() = declined
        override fun declineExperienceRevision(revision: String) { declined = revision }
    }

    /** sent 记每次真正发出的请求：purpose/体验或已购 */
    private fun experienceRig(wallet: String = walletJson): ExperienceRig {
        var processorCalls = 0
        val sent = mutableListOf<String>()
        val engine = MockEngine { request ->
            when (val path = request.url.fullPath) {
                "/v1/processors" -> { processorCalls++; respond("""{"revision":"trial-v1","processors":[],"trainingUse":"unverified"}""") }
                "/v1/trial/claim", "/v1/wallet" -> respond(wallet)
                "/v1/chat/completions" -> {
                    assertEquals("trial-v1", request.headers["X-TaoEcho-Processors-Revision"])
                    val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    val trial = body["experienceConsent"] != null
                    assertEquals("体验点与已购点数二选一", trial, body["creditSource"] == null)
                    sent += body.text("purpose") + "/" + if (trial) "体验" else "已购"
                    respond("""{"choices":[{"message":{"content":"完成"}}]}""",
                        headers = headersOf(HttpHeaders.ContentType, "application/json"))
                }
                else -> error("意外请求：$path")
            }
        }
        val http = networkClient(engine, NetworkTimeouts(1000, 1000, 1000))
        val requests = OfficialRequests(OfficialHttpTransport { http }, Device("phone"), { 1000L }, { "p1" })
        val experience = TestExperience()
        return ExperienceRig(chat(service(requests), requests, experience), sent, experience, { processorCalls }, { http.close() })
    }

    private suspend fun ExperienceRig.confirmation() = withTimeout(5_000) { llm.experienceConfirmation.filterNotNull().first() }

    @Test fun experienceAgreeUsesTrialForDigestAndAskAndAsksOnce() = runBlocking {
        val rig = experienceRig()
        try {
            val accepted = async { rig.llm.json("整理", "原话", null) }
            rig.confirmation().resolve(true)
            assertEquals("完成", accepted.await().content)
            assertEquals("trial-v1", rig.experience.accepted)
            withTimeout(5_000) { rig.llm.stream("""[{"role":"user","content":"问答"}]""", {}, { _, _ -> }, null) }
            assertNull(rig.llm.experienceConfirmation.value)
            assertEquals(listOf("digest/体验", "ask/体验"), rig.sent)
        } finally { rig.close() }
    }

    @Test fun experienceDeclineStillDigestsWithPaidCreditsAndDoesNotAskAgain() = runBlocking {
        val rig = experienceRig()
        try {
            val declined = async { rig.llm.json("整理", "原话", null) }
            rig.confirmation().resolve(false)
            assertEquals("完成", declined.await().content)
            assertEquals("trial-v1", rig.experience.declined)
            assertNull(rig.experience.accepted)
            assertEquals("完成", withTimeout(2_000) { rig.llm.json("整理", "原话", null) }.content)
            assertNull(rig.llm.experienceConfirmation.value)
            assertEquals(listOf("digest/已购", "digest/已购"), rig.sent)
        } finally { rig.close() }
    }

    @Test fun backgroundExperienceDigestsWithPaidThenAsksOnOpen() = runBlocking {
        val rig = experienceRig()
        try {
            // 后台：不弹框不干等，先扣已购点数照常整理，记下等打开 App 再问
            assertEquals("完成", withContext(DeferExperienceConfirmation) { rig.llm.json("整理", "原话", null) }.content)
            // 界面不在前台（没人看确认框）也一样
            assertEquals("完成", withTimeout(2_000) { rig.llm.json("整理", "原话", null) }.content)
            assertEquals("trial-v1", rig.llm.experiencePending.value?.revision)
            assertTrue(rig.llm.acceptPendingExperience())
            assertNull(rig.llm.experiencePending.value)
            assertEquals("完成", withContext(DeferExperienceConfirmation) { rig.llm.json("整理", "原话", null) }.content)
            assertEquals(listOf("digest/已购", "digest/已购", "digest/体验"), rig.sent)
            assertEquals("处理方名单缓存，不必每次请求都拉", 1, rig.processorCalls())
        } finally { rig.close() }
    }

    @Test fun trialOnlyWalletWaitsForAnswerThenReportsNoCreditsOnDecline() = runBlocking {
        val rig = experienceRig(walletJson.replace("\"paidTokensRemaining\":750", "\"paidTokensRemaining\":0"))
        try {
            val waiting = runCatching { withContext(DeferExperienceConfirmation) { rig.llm.json("整理", "原话", null) } }.exceptionOrNull() as OfficialException
            assertEquals(OfficialError.ProcessorsChanged, waiting.error)
            rig.llm.dismissPendingExperience()
            assertEquals("trial-v1", rig.experience.declined)
            val none = runCatching { withContext(DeferExperienceConfirmation) { rig.llm.json("整理", "原话", null) } }.exceptionOrNull() as OfficialException
            assertEquals(OfficialError.InsufficientCredits, none.error)
            assertTrue(rig.sent.isEmpty())
        } finally { rig.close() }
    }

    @Test fun a3SignedDigestUsesBatchIdAndUpdatesWallet() = kotlinx.coroutines.runBlocking {
        val device = Device("phone")
        val paths = mutableListOf<String>()
        val nonces = mutableSetOf<String>()
        val bodies = mutableListOf<String>()
        val engine = MockEngine { request ->
            val path = request.url.fullPath
            paths += path
            if (path == "/v1/trial/claim") return@MockEngine respond(walletJson.replace("\"revision\":3", "\"revision\":2"))
            assertEquals("/v1/chat/completions", path)
            assertEquals("phone", request.headers["X-TS-Device"])
            assertEquals("p1", request.headers["X-TaoEcho-Processors-Revision"])
            val nonce = request.headers["X-TS-Nonce"]!!
            assertTrue(nonces.add(nonce))
            val body = request.body.toByteArray()
            bodies += body.decodeToString()
            val bytes = officialSigningBytes("POST", path, request.headers["X-TS-Time"]!!.toLong(), nonce, body, ::sha256)
            assertTrue(Signature.getInstance("SHA256withECDSA").run {
                initVerify(device.keys.public)
                update(bytes)
                verify(Base64.getDecoder().decode(request.headers["X-TS-Signature"]!!))
            })
            if (bodies.size == 1) return@MockEngine respond("""{"error":{"code":"CLOCK_SKEW","serverTime":5000}}""", HttpStatusCode.Unauthorized)
            val requestBody = Json.parseToJsonElement(bodies.last()).jsonObject
            assertEquals("digest", requestBody.text("purpose"))
            assertEquals("batch-v2:abc", requestBody.text("requestId"))
            assertFalse("model" in requestBody)
            assertFalse(requestBody.getValue("stream").jsonPrimitive.boolean)
            assertEquals("中文原话", requestBody.rows("messages").last().text("content"))
            val reply = Json.parseToJsonElement("""{"choices":[{"message":{"content":"{\"events\":[]}"}}],"usage":{"prompt_tokens":9}}""").jsonObject
            respond(JsonObject(Json.parseToJsonElement(receipt).jsonObject + reply).toString())
        }
        val http = networkClient(engine, NetworkTimeouts(1000, 1000, 1000))
        val requests = OfficialRequests(OfficialHttpTransport { http }, device, { 1000L }, { "p1" })
        val client = service(requests)
        try {
            val reply = withContext(OfficialLlmRequest(OfficialFeature.Digest, "batch-v2:abc")) {
                chat(client, requests).json("只输出 JSON", "中文原话", null)
            }
            assertEquals("""{"events":[]}""", reply.content)
            assertEquals(9L, reply.promptTokens)
            assertEquals(3L, client.wallet.value!!.revision)
        } finally { http.close() }
        assertEquals(listOf("/v1/trial/claim", "/v1/chat/completions", "/v1/chat/completions"), paths)
        assertEquals(bodies.first(), bodies.last())
    }

    @Test fun a3AskStreamsTextAndAppliesSeparateReceiptBeforeDone() = kotlinx.coroutines.runBlocking {
        val text = mutableListOf<String>()
        val tokenCounts = mutableListOf<Pair<Long, Long>>()
        val engine = MockEngine { request ->
            if (request.url.fullPath == "/v1/trial/claim") return@MockEngine respond(walletJson.replace("\"revision\":3", "\"revision\":2"))
            val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            assertEquals("ask", body.text("purpose"))
            assertEquals("request-ask", body.text("requestId"))
            assertFalse("model" in body || "tools" in body)
            assertTrue(body.getValue("stream").jsonPrimitive.boolean)
            respond(listOf(
                """{"choices":[{"delta":{"content":"你好"}}]}""",
                """{"choices":[{"finish_reason":"stop"}],"usage":{"prompt_tokens":4,"completion_tokens":2}}""",
                receipt, "[DONE]",
            ).joinToString("") { frame ->
                frame.lineSequence().joinToString("\r\n") { "data: $it" } + "\r\n\r\n"
            }, headers = headersOf(HttpHeaders.ContentType, "text/event-stream"))
        }
        val http = networkClient(engine, NetworkTimeouts(1000, 1000, 1000))
        val requests = OfficialRequests(OfficialHttpTransport { http }, Device("phone"), { 1000L }, { "p1" })
        val client = service(requests)
        try {
            val reply = chat(client, requests).stream("""[{"role":"user","content":"你好"}]""", { text += it },
                { p, c -> tokenCounts += p to c }, null)
            assertEquals("你好", reply.content)
            assertEquals(listOf("你好"), text)
            assertEquals(listOf(4L to 2L), tokenCounts)
            assertEquals(3L, client.wallet.value!!.revision)
        } finally { http.close() }
    }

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
            assertFalse(client.registered)
            assertTrue(paths.isEmpty())
            assertTrue(client.claimTrialIfEligible().trialClaimed)
            assertTrue(client.registered)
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
