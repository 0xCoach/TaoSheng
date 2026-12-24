package app.resound.official

import app.resound.net.NetworkTimeouts
import app.resound.net.networkClient
import app.resound.transcribe.AsrError
import app.resound.transcribe.AsrException
import app.resound.transcribe.AsrResult
import app.resound.transcribe.AsrSentence
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.fullPath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest

class OfficialCloudAsrTest {
    private class Settings : OfficialSettings {
        override val allowCreditFallback = MutableStateFlow(false)
        override val cloudAsrEnabled = MutableStateFlow(true)
        override val cloudAsrDailyCap = MutableStateFlow<Int?>(null)
        override val consentedProcessorsRevision = MutableStateFlow<String?>("p1")
        override fun setAllowCreditFallback(on: Boolean) { allowCreditFallback.value = on }
        override fun setCloudAsrEnabled(on: Boolean) { cloudAsrEnabled.value = on }
        override fun setCloudAsrDailyCap(credits: Int?) { cloudAsrDailyCap.value = credits }
        override fun consentProcessors(revision: String) { consentedProcessorsRevision.value = revision }
    }

    private class FakeServer(asrEnabled: Boolean = true) : AutoCloseable {
        val settings = Settings()
        val paths = mutableListOf<String>()
        val uploads = mutableListOf<Pair<String, String>>()
        val runs = mutableListOf<String?>()
        val bytes = byteArrayOf(0, 1, -128, -1)
        var entries = "[]"
        var processorsRevision = "p1"
        var trialPurposes: List<String>? = null
        var error: OfficialError? = null
        var clockSkew = false
        var now = 89_000_000L
        var reads = 0
        var sends = 0
        var locals = 0
        val local = AsrResult(listOf(AsrSentence(0, 900, "本地", null)), 1500, null)
        private var nonce = 0
        var lost = false
        private val identity = object : OfficialIdentity {
            override val registered = true
            override suspend fun resolve(registrar: OfficialRegistrar, startNew: Boolean): OfficialDevice {
                if (lost) throw OfficialException(OfficialError.IdentityLost)
                return OfficialDevice("phone", ::sign)
            }
            override fun nonce() = "nonce-${++nonce}"
            override fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
            fun sign(bytes: ByteArray) = sha256(bytes).toHexString()
        }
        var deviceWallet = """{"trialMillicredits":0,"paidMillicredits":1000,"revision":1,"trialClaimed":true}"""
        private val engine = MockEngine { request ->
            val path = request.url.fullPath
            paths += path
            when (path.substringBefore('?')) {
                "/v1/processors" -> {
                    val policy = trialPurposes?.joinToString(prefix = ""","trialAllowedPurposes":[""", postfix = "]") { "\"$it\"" }.orEmpty()
                    respond("""{"revision":"$processorsRevision","processors":[],"trainingUse":"none"$policy}""")
                }
                "/v1/catalog" -> respond("""{"products":[],"payments":[],"minutesPerCredit":{"asr":1},"notices":[],"trialCredits":1}""")
                "/v1/trial/claim" -> respond(deviceWallet)
                "/v1/wallet" -> respond("""{"wallet":$deviceWallet,"entries":$entries}""")
                "/v1/asr" -> {
                    val headers = request.headers
                    val body = request.body.toByteArray()
                    val signedPath = "/v1/asr?format=ogg&durationMs=1500&requestId=req-7"
                    assertEquals(signedPath, path)
                    assertEquals("POST", request.method.value)
                    assertEquals("application/octet-stream", (request.body as OutgoingContent.ByteArrayContent).contentType.toString())
                    assertArrayEquals(bytes, body)
                    assertEquals("p1", headers["X-TaoEcho-Processors-Revision"])
                    assertEquals("phone", headers["X-TS-Device"])
                    val time = headers["X-TS-Time"]!!.toLong()
                    val random = headers["X-TS-Nonce"]!!
                    assertEquals(identity.sign(officialSigningBytes("POST", path, time, random, bytes, identity::sha256)), headers["X-TS-Signature"])
                    uploads += path to random
                    runs += headers["X-TS-Run"]
                    if (clockSkew && uploads.size == 1) {
                        respond("""{"error":{"code":"CLOCK_SKEW","serverTime":89001000}}""", HttpStatusCode.Unauthorized)
                    } else if (error != null) {
                        respond("""{"error":{"code":"${error!!.wire}"}}""", HttpStatusCode.Forbidden)
                    } else respond("""{"sentences":[{"startMs":100,"endMs":900,"text":"云端","speakerTag":"s1"}],
                        "taoecho_credit_charge":{"requestId":"req-7","chargedMillicredits":25,
                        "sources":{"trial":0,"subscription":0,"creditPack":25},
                        "entitlements":{"allowanceUnit":"millicredit","revision":2,"trialTokensRemaining":0,"paidTokensRemaining":975}}}""")
                }
                else -> error("意外请求 $path")
            }
        }
        private val http = networkClient(engine, NetworkTimeouts(1000, 1000, 1000))
        private val config = OfficialConfig.direct("https://official.example").copy(switches = mapOf("asr" to asrEnabled))
        private val discovery = OfficialDiscovery(emptyList(), { error("意外发现请求") }, { _, _ -> false }, { null }, {}, config)
        val client = OfficialClient(discovery,
            OfficialRequests(OfficialHttpTransport { http }, identity, { now }, { settings.consentedProcessorsRevision.value },
                audioTransport = OfficialAudioHttpTransport { http }),
            Dispatchers.Unconfined, 10) { 0 }
        // UTC+1 的两个自然日，避免测试依赖运行机器的时区。
        val cloud = OfficialCloudAsr(client, settings, { now }) { if (it < 82_800_000L) 0L until 82_800_000L else 82_800_000L until 169_200_000L }

        suspend fun recognize(online: Boolean = true, chosen: Boolean = false, localError: AsrException? = null): AsrResult =
            cloud.recognize("req-7", 7, "ogg", 1500, { online }, { reads++; bytes }, { sends++ }, chosen) {
                locals++
                if (localError != null) throw localError
                local
            }

        fun assertFallback(reason: OfficialAsrFallbackReason) {
            assertEquals(1, locals)
            assertEquals(OfficialAsrFallback(7, reason, now), cloud.lastFallback.value)
        }

        override fun close() = http.close()
    }

    @Test fun lostIdentityNeedsUserAndFallsBackBeforeReadingAudio() = runTest {
        FakeServer().use { server ->
            server.lost = true
            assertEquals(server.local, server.recognize())
            val error = server.cloud.lastFallback.value!!.identityError!!
            assertEquals(OfficialError.IdentityLost, error)
            assertTrue(error.needsUser)
            assertFalse(error.retryable)
            assertEquals(0, server.reads)
            assertTrue(server.uploads.isEmpty())
        }
    }

    @Test fun signedRawAudioAndReceiptSurviveClockSkewWithSameRequestId() = runTest {
        FakeServer().use { server ->
            server.clockSkew = true
            val result = server.recognize()
            assertEquals(listOf(AsrSentence(100, 900, "云端", "s1")), result.sentences)
            assertEquals(975L, server.client.wallet.value!!.totalMillicredits)
            assertEquals(2L, server.client.wallet.value!!.revision)
            assertEquals(1, server.sends)
            assertEquals(2, server.uploads.size)
            assertNotEquals(server.uploads[0].second, server.uploads[1].second)
            assertNull(server.cloud.lastFallback.value)
        }
    }

    @Test fun serverInsufficientCreditsFallsBack() = runTest {
        FakeServer().use { server ->
            server.error = OfficialError.InsufficientCredits
            assertEquals(server.local, server.recognize())
            server.assertFallback(OfficialAsrFallbackReason.InsufficientCredits)
        }
    }

    @Test fun liveAudioIsGroupedByDayAndFilesKeepTheirOwnRun() = runTest {
        FakeServer().use { server ->
            server.recognize()
            kotlinx.coroutines.withContext(LedgerRun("0123456789abcdef", "import_asr", RunAction.Manual)) { server.recognize() }
            assertEquals(listOf("""{"id":"asr-day-0000082800000","action":"auto"}""",
                """{"id":"0123456789abcdef","name":"import_asr","action":"manual"}"""), server.runs)
        }
    }

    @Test fun restrictedTrialCannotCoverAnAsrShortfallBeforeAudioRead() = runTest {
        FakeServer().use { server ->
            server.trialPurposes = listOf("digest", "ask")
            server.deviceWallet = """{"trialMillicredits":1000,"paidMillicredits":1,"revision":1,"trialClaimed":true}"""
            assertEquals(server.local, server.recognize())
            server.assertFallback(OfficialAsrFallbackReason.TrialNotAccepted)
            assertEquals(0, server.reads)
            assertEquals(0, server.sends)
            assertTrue(server.uploads.isEmpty())
        }
    }

    @Test fun trialOnlyIsReportedUntilPaidCreditsArrive() = runTest {
        FakeServer().use { server ->
            server.trialPurposes = listOf("digest", "ask")
            assertFalse("还没用过官方服务，不发请求", server.client.trialCannotTranscribe())
            assertTrue(server.paths.isEmpty())
            server.deviceWallet = """{"trialMillicredits":1000,"paidMillicredits":0,"revision":1,"trialClaimed":true}"""
            server.client.claimTrialIfEligible()
            assertTrue(server.client.trialCannotTranscribe())
            server.trialPurposes = listOf("digest", "ask", "asr")
            assertFalse("服务端放开后不再提醒", server.client.trialCannotTranscribe())
            server.trialPurposes = listOf("digest", "ask")
            server.deviceWallet = """{"trialMillicredits":1000,"paidMillicredits":1000,"revision":2,"trialClaimed":true}"""
            assertFalse("刚充值，按最新余额", server.client.trialCannotTranscribe())
        }
        FakeServer().use { server ->
            server.trialPurposes = listOf("digest", "ask")
            server.deviceWallet = """{"trialMillicredits":0,"paidMillicredits":0,"revision":1,"trialClaimed":true}"""
            server.client.claimTrialIfEligible()
            assertFalse("体验点用完是另一回事", server.client.trialCannotTranscribe())
            server.recognize()
            server.assertFallback(OfficialAsrFallbackReason.InsufficientCredits)
        }
    }

    @Test fun restrictedTrialAllowsPaidBalanceAndLegacyServerAllowsTrialBalance() = runTest {
        FakeServer().use { server ->
            server.trialPurposes = emptyList()
            assertEquals("req-7", server.recognize().logId)
        }
        FakeServer().use { server ->
            server.deviceWallet = """{"trialMillicredits":1000,"paidMillicredits":0,"revision":1,"trialClaimed":true}"""
            assertEquals("req-7", server.recognize().logId)
        }
    }

    @Test fun capUsesOnlyAsrChargesWithinPhoneDayAndAllowsAnExactFit() = runTest {
        val sameDay = """{"id":"3","at":82800001,"kind":"Charge","feature":"asr","deltaMillicredits":-975}"""
        val digest = """{"id":"2","at":82800000,"kind":"Charge","feature":"digest","deltaMillicredits":-1000}"""
        val previousDay = """{"id":"1","at":82799999,"kind":"Charge","feature":"asr","deltaMillicredits":-1000}"""
        FakeServer().use { server ->
            server.settings.setCloudAsrDailyCap(1)
            server.entries = "[$sameDay,$digest,$previousDay]"
            assertEquals("req-7", server.recognize().logId)
        }
        FakeServer().use { server ->
            server.settings.setCloudAsrDailyCap(1)
            server.entries = "[${sameDay.replace("975", "976")},$digest,$previousDay]"
            assertEquals(server.local, server.recognize())
            assertEquals(0, server.reads)
            assertEquals(0, server.uploads.size)
            server.assertFallback(OfficialAsrFallbackReason.DailyLimit)
        }
    }

    @Test fun chosenForThisRecordingWorksWithSwitchOffButStillNeedsConsent() = runTest {
        FakeServer().use { server ->
            server.settings.setCloudAsrEnabled(false)
            assertEquals("req-7", server.recognize(chosen = true).logId)
            assertEquals(0, server.locals)
        }
        FakeServer().use { server ->
            server.settings.setCloudAsrEnabled(false)
            server.settings.consentedProcessorsRevision.value = null
            assertEquals(server.local, server.recognize(chosen = true))
            server.assertFallback(OfficialAsrFallbackReason.ConsentRequired)
            assertTrue(server.uploads.isEmpty())
        }
    }

    @Test fun disabledAndOfflineIssueNoRequestOrAudioRead() = runTest {
        FakeServer().use { server ->
            server.settings.setCloudAsrEnabled(false)
            assertEquals(server.local, server.recognize())
            assertEquals(emptyList<String>(), server.paths)
            assertEquals(0, server.reads)
            server.assertFallback(OfficialAsrFallbackReason.Disabled)
        }
        FakeServer().use { server ->
            assertEquals(server.local, server.recognize(online = false))
            assertEquals(emptyList<String>(), server.paths)
            server.assertFallback(OfficialAsrFallbackReason.Network)
        }
    }

    @Test fun missingOrChangedConsentStopsBeforeAudio() = runTest {
        FakeServer().use { server ->
            server.settings.consentedProcessorsRevision.value = null
            assertEquals(server.local, server.recognize())
            assertTrue(server.paths.isEmpty())
            assertTrue(server.cloud.needsConsent.first())
        }
        FakeServer().use { server ->
            server.processorsRevision = "p2"
            assertEquals(server.local, server.recognize())
            assertEquals(listOf("/v1/processors"), server.paths)
            server.assertFallback(OfficialAsrFallbackReason.ConsentRequired)
            assertTrue(server.cloud.needsConsent.first())
            server.settings.consentProcessors("p2")
            assertFalse(server.cloud.needsConsent.first())
        }
    }

    @Test fun featureSwitchAndWalletPauseFallBackAndLocalFailurePropagates() = runTest {
        FakeServer(asrEnabled = false).use { server ->
            assertEquals(server.local, server.recognize())
            assertTrue(server.paths.isEmpty())
            server.assertFallback(OfficialAsrFallbackReason.ServiceDisabled)
        }
        FakeServer().use { server ->
            server.error = OfficialError.WalletFrozen
            val problem = AsrException(AsrError.ModelMissing)
            assertSame(problem, runCatching { server.recognize(localError = problem) }.exceptionOrNull())
            server.assertFallback(OfficialAsrFallbackReason.Paused)
        }
    }
}
