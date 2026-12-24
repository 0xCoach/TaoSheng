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

    @Test fun resumeTextAndDerSignatureWithAndWithoutPendingChallenge() {
        val decoder = Base64.getDecoder()
        val spki = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEetfIZq0nU4pwxd8zOCjGROAeM7tPyp0n5jWLOei+h3oIcDSFLuUgPvrDMvh0vNaxIuU9FumoueFWdyiS51ZykQ=="
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(decoder.decode(spki)))
        val signatures = mapOf(
            "AQID" to "MEQCIEv1INy5GYdLuCiEad+voy9pyPhvzXZ2QvrZ+Zgq9aaLAiAG89hQgHD3w9+CCRRuY4yS5i7UumXhn2Xq1p8oi96HYg==",
            null to "MEQCIEb30XRyrlqWGxqArLyrK5dh02giviVxQA6xJD6LMz8iAiBEDVYbbrflKsl9JJnn53xe2ujTdYrJiIFhlydQ4Klikw==",
        )
        signatures.forEach { (pending, signature) ->
            val bytes = officialResumeBytes("BAUG", pending)
            assertArrayEquals("app.resound:official:resume:v1\nBAUG\n${pending.orEmpty()}".encodeToByteArray(), bytes)
            assertTrue(Signature.getInstance("SHA256withECDSA").run {
                initVerify(key)
                update(bytes)
                verify(decoder.decode(signature))
            })
        }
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

    @Test fun splitUsageCombinesInOriginalGroupsAndLedgerKeepsDetailedNote() {
        val usage = parseUsage(listOf(Json.parseToJsonElement("""{"date":"2026-01-01","byFeature":{
            "digest":1,"review":2,"skill":3,"draft":4,"topic":5,"todo":6,"things":7,"ask":8,"asr":9}}""").jsonObject)).single()
        assertEquals(mapOf(OfficialFeature.Digest to 28L, OfficialFeature.Ask to 8L, OfficialFeature.Asr to 9L), usage.byFeature)
        val entries = parseLedger(Json.parseToJsonElement("""{"entries":[
            {"id":"1","at":1,"kind":"chat","deltaMillicredits":-1,"feature":"skill","note":"技能扣点"},
            {"id":"2","at":2,"kind":"chat","deltaMillicredits":-1,"feature":"digest","note":"整理扣点"}]}""").jsonObject)
        assertEquals(listOf("技能扣点", "整理扣点"), entries.map { it.note })
        assertTrue(entries.all { it.feature == OfficialFeature.Digest })
    }

    @Test fun sseReceiptBeforeDone() {
        val frames = listOf("data: {\"choices\":[]}", "data: $receipt", "data: [DONE]")
        val charge = frames.mapNotNull { parseOfficialCharge(it, OfficialFeature.Ask, 42) }.single()
        assertEquals(OfficialFeature.Ask, charge.feature)
        assertEquals(3L, charge.wallet.revision)
    }

    private class Device(var id: String? = null) : OfficialIdentity {
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        override val registered get() = id != null
        override suspend fun resolve(registrar: OfficialRegistrar, startNew: Boolean): OfficialDevice {
            val device = id ?: registrar.register(buildJsonObject {
                put("challenge", registrar.challenge())
                put("publicKey", Base64.getEncoder().encodeToString(keys.public.encoded))
            }).also { id = it }
            return OfficialDevice(device, ::sign)
        }
        var count = 0
        override fun nonce() = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).apply { this[0] = (++count).toByte() })
        override fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
        fun sign(bytes: ByteArray): String = Signature.getInstance("SHA256withECDSA").run {
            initSign(keys.private)
            update(bytes)
            Base64.getEncoder().encodeToString(sign())
        }
    }

    @Test fun strategyGetSignsPathAndPreservesRawEntityAndOpaqueHeaders() = runTest {
        val device = Device("registered")
        val bytes = " { \"label\" : \"测试\" }\n".encodeToByteArray()
        val etag = "\"opaque-v2\""
        val path = "/v1/strategy/manifest"
        val engine = MockEngine { request ->
            assertEquals(etag, request.headers[HttpHeaders.IfNoneMatch])
            assertEquals(device.id, request.headers["X-TS-Device"])
            val signed = officialSigningBytes("GET", "/api$path", 1000, request.headers["X-TS-Nonce"]!!,
                byteArrayOf(), device::sha256)
            assertTrue(Signature.getInstance("SHA256withECDSA").run {
                initVerify(device.keys.public)
                update(signed)
                verify(Base64.getDecoder().decode(request.headers["X-TS-Signature"]))
            })
            respond(bytes, headers = headersOf(HttpHeaders.ETag to listOf(etag),
                "X-TS-Strategy-Signature" to listOf("detached")))
        }
        val http = networkClient(engine, NetworkTimeouts(1000, 1000, 1000))
        try {
            val requests = OfficialRequests({ _, _, _ -> error("不应注册") }, device, { 1000L }, { null })
            val response = requests.strategy(http, "$base/api", path, etag)
            assertArrayEquals(bytes, response.bytes)
            assertEquals(etag, response.etag)
            assertEquals("detached", response.signature)
        } finally { http.close() }
    }

    private val base = "https://official.example"
    private val direct = OfficialDiscovery(emptyList(), { error("意外访问托管站") }, { _, _ -> false }, { null }, {}, OfficialConfig.direct(base))
    private fun service(device: Device = Device(), transport: OfficialTransport) =
        service(OfficialRequests(transport, device, { 1000L }, { "p1" }))
    private fun service(requests: OfficialRequests) = OfficialClient(direct, requests, Dispatchers.Unconfined, 10) { 420_001L }

    private fun chat(client: OfficialClient, requests: OfficialRequests, experienceChannel: Boolean = false,
                     newRequestId: () -> String = { "request-ask" }) =
        OfficialLlm(client, requests, object : OfficialSettings {
        override val allowCreditFallback = MutableStateFlow(false)
        override val cloudAsrEnabled = MutableStateFlow(false)
        override val cloudAsrDailyCap = MutableStateFlow<Int?>(null)
        override val consentedProcessorsRevision = MutableStateFlow<String?>("p1")
        override fun setAllowCreditFallback(on: Boolean) { allowCreditFallback.value = on }
        override fun setCloudAsrEnabled(on: Boolean) { cloudAsrEnabled.value = on }
        override fun setCloudAsrDailyCap(credits: Int?) { cloudAsrDailyCap.value = credits }
        override fun consentProcessors(revision: String) { consentedProcessorsRevision.value = revision }
    }, Dispatchers.Unconfined, { 1000L }, experienceChannel, newRequestId = newRequestId)

    /** 服务端拒绝处理过的编号：同一批内容重新请求时必须换编号，否则这批会一直卡住。 */
    @Test fun sameDigestContentGetsFreshRequestIdEveryTime() = runBlocking {
        val charged = mutableSetOf<String>()
        val tasks = mutableListOf<String?>()
        val engine = MockEngine { request ->
            if (request.url.fullPath == "/v1/trial/claim") return@MockEngine respond(walletJson.replace("\"revision\":3", "\"revision\":2"))
            val id = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject.text("requestId")
            tasks += Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject["taskId"]?.jsonPrimitive?.content
            if (!charged.add(id)) return@MockEngine respond("""{"error":{"code":"INVALID_REQUEST"}}""", HttpStatusCode.BadRequest)
            respond("""{"choices":[{"message":{"content":"不是整理结果"}}]}""")
        }
        val http = networkClient(engine, NetworkTimeouts(1000, 1000, 1000))
        val requests = OfficialRequests(OfficialHttpTransport { http }, Device("phone"), { 1000L }, { java.util.UUID.randomUUID().toString() })
        var next = 0
        val llm = chat(service(requests), requests) { "request-${next++}" }
        try {
            withContext(OfficialLlmRequest(OfficialFeature.Digest)) {
                withContext(BillingTask("task-1")) {
                    repeat(2) { assertEquals("不是整理结果", llm.json("整理", "同一批原话", null).content) }
                    // 合并等附带请求不算这份工作
                    withContext(BillingTask(null)) { llm.json("整理", "同一批原话", null) }
                }
            }
        } finally { http.close() }
        assertEquals(3, charged.size)
        assertEquals(listOf("task-1", "task-1", null), tasks)
    }

    /** 卡 370：重装后领不到体验点、一点都没有：直接说点数用完，不让人去确认名单 */
    @Test fun emptyWalletSaysCreditsInsteadOfAskingForConsent() = runBlocking {
        val engine = MockEngine { request ->
            when (val path = request.url.fullPath) {
                "/v1/processors" -> respond("""{"revision":"trial-v1","processors":[],"trainingUse":"unverified"}""")
                "/v1/trial/claim" -> respond("""{"error":{"code":"TRIAL_UNAVAILABLE"}}""", HttpStatusCode.Forbidden)
                "/v1/wallet" -> respond("""{"trialMillicredits":0,"paidMillicredits":0,"revision":1,"trialClaimed":false}""")
                else -> error("意外请求：$path")
            }
        }
        val http = networkClient(engine, NetworkTimeouts(1000, 1000, 1000))
        val requests = OfficialRequests(OfficialHttpTransport { http }, Device("phone"), { 1000L }, { "p1" })
        val llm = chat(service(requests), requests, experienceChannel = true)
        try {
            try { llm.json("整理", "原话", null); fail() }
            catch (e: OfficialException) { assertEquals(OfficialError.InsufficientCredits, e.error) }
        } finally { http.close() }
    }

    @Test fun experienceTrialIsUsedRightAwayWithoutConfirmation() = runBlocking {
        var processorCalls = 0
        val sent = mutableListOf<String>()
        val strategies = mutableListOf<String>()
        val engine = MockEngine { request ->
            when (val path = request.url.fullPath) {
                "/v1/processors" -> { processorCalls++; respond("""{"revision":"trial-v1","processors":[],"trainingUse":"unverified"}""") }
                "/v1/trial/claim", "/v1/wallet" -> respond(walletJson)
                "/v1/chat/completions" -> {
                    assertEquals("trial-v1", request.headers["X-TaoEcho-Processors-Revision"])
                    val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    assertEquals("v1", body.text("experienceConsent"))
                    sent += body.text("purpose")
                    strategies += request.headers.getAll("X-TS-Strategy")!!.single()
                    respond("""{"choices":[{"message":{"content":"完成"}}]}""",
                        headers = headersOf(HttpHeaders.ContentType, "application/json"))
                }
                else -> error("意外请求：$path")
            }
        }
        val http = networkClient(engine, NetworkTimeouts(1000, 1000, 1000))
        val requests = OfficialRequests(OfficialHttpTransport { http }, Device("phone"), { 1000L }, { "p1" })
        val llm = chat(service(requests), requests, experienceChannel = true)
        try {
            // 不弹确认、不等人：整理和问问直接用体验点
            assertEquals("完成", withTimeout(2_000) { llm.json("整理", "原话", null) }.content)
            withContext(OfficialStrategyTrace("ask", "7")) {
                withTimeout(2_000) { llm.stream("""[{"role":"user","content":"问答"}]""", {}, { _, _ -> }, null) }
            }
            withContext(OfficialStrategyTrace("merge", customized = true)) {
                assertEquals("完成", withTimeout(2_000) { llm.json("合并", "事件", null) }.content)
            }
            assertEquals(listOf("digest", "ask", "digest"), sent)
            assertEquals(listOf("digest:builtin", "ask:7", "merge:custom"), strategies)
            assertEquals("处理方名单缓存，不必每次请求都拉", 1, processorCalls)
        } finally { http.close() }
    }

    @Test fun a3SignedDigestKeepsIdAcrossClockRetryAndUpdatesWallet() = kotlinx.coroutines.runBlocking {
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
            assertEquals(listOf("digest:7"), request.headers.getAll("X-TS-Strategy"))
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
            assertTrue(requestBody.getValue("splitPurposes").jsonPrimitive.boolean)
            assertEquals(0, requestBody.getValue("temperature").jsonPrimitive.int)
            assertEquals(1, requestBody.getValue("top_k").jsonPrimitive.int)
            assertEquals("request-ask", requestBody.text("requestId"))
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
            val reply = withContext(OfficialLlmRequest(OfficialFeature.Digest, deterministic = true) +
                OfficialStrategyTrace("digest", "7")) {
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
            assertFalse("model" in body || "tools" in body || "top_k" in body)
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

    @Test fun supportIdIsOptionalAndCanArriveAtTheSameWalletRevision() {
        fun withId(value: String) = walletJson.replaceFirst("{", """{"supportId":$value,""")
        fun parse(json: String) = parseWallet(Json.parseToJsonElement(json).jsonObject)
        val old = parse(walletJson)
        assertNull(old.supportId)
        assertNull(parse(withId("null")).supportId)
        assertNull(parse(withId("""{"invalid":true}""")).supportId)
        val id = "TS-7K3M-9QXA"
        val client = service { _, _, _ -> error("意外联网") }
        client.accept(old)
        assertEquals(id, client.accept(parse(withId("\"$id\""))).supportId)
        assertEquals(id, client.accept(old.copy(revision = old.revision + 1)).supportId)
        val charge = parseOfficialCharge(receipt.replace(walletJson, withId("\"$id\"")), OfficialFeature.Asr, 42)
        assertEquals(id, charge?.wallet?.supportId)
    }

    @Test fun failedCallsObserveBodyThenHeaderAndKeepLegacyErrors() = runTest {
        val problems = mutableListOf<Triple<OfficialOperation, OfficialError, String?>>()
        val replies = ArrayDeque(listOf(
            OfficialResponse(400, """{"error":{"code":"REDEEM_INVALID"},"ref":"E-4F2K9A7C"}""", "E-9A7C4F2K"),
            OfficialResponse(400, """{"error":{"code":"REDEEM_INVALID"},"ref":"https://example.test/private"}""", "E-9A7C4F2K"),
            OfficialResponse(400, """{"error":{"code":"REDEEM_INVALID"}}"""),
        ))
        val requests = OfficialRequests(OfficialTransport { _, _, _ -> replies.removeFirst() }, Device("phone"),
            { 1000L }, { "p1" }, onFailure = { operation, error, ref ->
                problems += Triple(operation, (error as OfficialException).error, ref)
            })
        val client = service(requests)
        repeat(3) {
            val failure = runCatching { client.redeem("fixture") }.exceptionOrNull() as OfficialException
            assertEquals(OfficialError.RedeemInvalid, failure.error)
        }
        assertEquals(listOf("E-4F2K9A7C", "E-9A7C4F2K", null).map {
            Triple(OfficialOperation.Redeem, OfficialError.RedeemInvalid, it)
        }, problems)
    }

    @Test fun streamFailureUsesEventRefAndCanFallBackToReceiptRef() = runBlocking {
        val failures = mutableListOf<Pair<OfficialOperation, String?>>()
        val charge = receipt.replace("\"requestId\":", "\"ref\":\"E-9A7C4F2K\",\"requestId\":")
        var count = 0
        val engine = MockEngine { request ->
            if (request.url.fullPath == "/v1/trial/claim") return@MockEngine respond(walletJson)
            val ref = if (count++ == 0) ""","ref":"E-4F2K9A7C"""" else ""
            val frames = listOf("""{"choices":[{"delta":{"content":"你好"}}]}""", charge,
                """{"error":{"code":"UPSTREAM_ERROR"}$ref}""", "[DONE]")
            respond(frames.joinToString("") { frame ->
                frame.lineSequence().joinToString("\n") { "data: $it" } + "\n\n"
            }, headers = headersOf(
                HttpHeaders.ContentType to listOf("text/event-stream"), REF_HEADER to listOf("E-12345678")))
        }
        val http = networkClient(engine, NetworkTimeouts(1000, 1000, 1000))
        val requests = OfficialRequests(OfficialHttpTransport { http }, Device("phone"), { 1000L }, { "p1" },
            onFailure = { operation, _, ref -> failures += operation to ref })
        val llm = chat(service(requests), requests)
        try {
            repeat(2) {
                val delta = StringBuilder()
                val failure = runCatching { llm.stream("[]", { delta.append(it) }, { _, _ -> }, null) }
                    .exceptionOrNull() as OfficialException
                assertEquals("你好", delta.toString())
                assertEquals(OfficialError.Upstream, failure.error)
            }
            assertEquals(listOf(OfficialOperation.Ask to "E-4F2K9A7C", OfficialOperation.Ask to "E-9A7C4F2K"), failures)
        } finally { http.close() }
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

    private class Kept : OfficialSnapshots {
        val values = mutableMapOf<String, String>()
        override fun load(key: String) = values[key]
        override fun save(key: String, value: String?) { if (value == null) values.remove(key) else values[key] = value }
    }

    @Test fun lastWalletSurvivesRestartButNeverCountsAsFresh() = runTest {
        val kept = Kept()
        val offline = OfficialRequests(OfficialHttpTransport { io.ktor.client.HttpClient(MockEngine { error("断网") }) }, Device(), { 1000L }, { "p1" })
        fun client() = OfficialClient(direct, offline, Dispatchers.Unconfined, 10, snapshots = kept) { 0L }
        assertNull(client().lastWallet)
        kept.values["wallet"] = walletJson
        val next = client()
        assertEquals(3L, next.lastWallet!!.revision)
        assertNull("旧余额不能进实时余额", next.wallet.value)
        runCatching { next.refreshWallet() }
        assertEquals("断网时旧余额还在", 3L, next.lastWallet!!.revision)
        assertNull(next.wallet.value)
        kept.values["wallet"] = "坏了"
        assertNull(client().lastWallet)
    }
}
