package app.resound.feedback

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import app.resound.official.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Base64
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Feedback337Test {
    @get:Rule val temp = TemporaryFolder()
    private val file get() = File(temp.root, "feedback.json")
    private val created = OfficialResponse(201, """{"ticketId":"FB-12345678","createdAt":123}""")

    @Test fun screenshotIsResizedAndCompressed() {
        val source = temp.newFile("noise.png")
        val random = java.util.Random(337)
        val bitmap = Bitmap.createBitmap(IntArray(2100 * 1800) { random.nextInt() or -0x1000000 },
            2100, 1800, Bitmap.Config.ARGB_8888)
        source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val jpeg = Base64.getDecoder().decode(feedbackImage(ImageDecoder.createSource(java.nio.ByteBuffer.wrap(source.readBytes()))))
        assertTrue(jpeg.size in 1..500_000)
        val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, info)
        assertEquals("image/jpeg", info.outMimeType)
        assertTrue(info.outWidth in 1..1600 && info.outHeight in 1..1600)
    }

    @Test fun retryRestoresIdenticalRequestAfterRestartAndDropsAttachmentsOnSuccess() = runBlocking {
        val draft = FeedbackDraft(FeedbackSource.official, "E-4F2K9A7C", "", listOf("ZmFrZQ=="), "假记录")
        val requests = mutableListOf<String>()
        fun repo() = FeedbackRepository(file, {}, {}, { true }) { path, payload ->
            assertEquals("/v1/feedback", path)
            requests += payload!!
            if (requests.size == 1) OfficialResponse(429, """{"error":{"code":"RATE_LIMITED"}}""") else created
        }
        val error = runCatching { repo().submit(null, draft) }.exceptionOrNull() as FeedbackFailure
        assertEquals("提交太频繁了，过一会儿再试", error.hint)
        val reopened = repo()
        reopened.start()
        reopened.submit(null, reopened.state.value.pending.getValue(""))
        assertEquals(requests.first(), requests.last())
        val json = JSONObject(requests.first())
        assertEquals(UUID.fromString(draft.requestId).toString(), json.getString("clientRequestId"))
        assertEquals("official", json.getString("source"))
        assertEquals("E-4F2K9A7C", json.getString("errorRef"))
        assertEquals("假记录", json.getString("diagnostics"))
        assertFalse("假记录" in file.readText() || "ZmFrZQ==" in file.readText())
        assertFalse(FeedbackDraft(diagnostics = "假记录").canSubmit)
    }

    @Test fun syncMergesRepliesAndPersistsReadPositionAndCursor() = runBlocking {
        val notices = mutableListOf<String>()
        val checks = mutableListOf<String>()
        fun repo() = FeedbackRepository(file, {}, { notices += it.id }, { true }) { path, payload ->
            when {
                path.endsWith("/messages") -> {
                    assertFalse(JSONObject(payload!!).has("app"))
                    OfficialResponse(200, """{"messageId":"m3","at":130}""")
                }
                payload != null -> created
                else -> {
                    checks += path
                    OfficialResponse(200, """{"serverTime":200,"tickets":[{"id":"FB-12345678","status":"open",
                        "createdAt":123,"updatedAt":130,"messages":[
                        {"id":"m1","at":123,"from":"me","text":"测试","hasDiagnostics":true,"screenshots":0},
                        {"id":"m2","at":125,"from":"team","text":"收到","hasDiagnostics":false,"screenshots":0}]}]}""")
                }
            }
        }
        val repository = repo()
        val id = repository.submit(null, FeedbackDraft(text = "测试"))
        repository.refresh()
        assertTrue(repository.state.value.unread)
        repository.read(id)
        repository.submit(id, FeedbackDraft(text = "补充"))
        val reopened = repo()
        reopened.refresh(foreground = true)
        reopened.refresh()
        assertEquals(listOf("/v1/feedback?since=0", "/v1/feedback?since=200"), checks)
        assertEquals(listOf(id), notices)
        assertFalse(reopened.state.value.unread)
        assertEquals(listOf("m1","m2","m3"), reopened.state.value.tickets.single().messages.map { it.id })
        val closed = reopened.state.value.tickets.single().copy(closed = true)
        assertFalse(FeedbackState(listOf(closed)).active(130 + 30 * 86_400_000L))
    }

    @Test fun deleteKeepsTicketUntilServerConfirms() = runBlocking {
        var online = false
        val scheduled = mutableListOf<Boolean>()
        val repository = FeedbackRepository(file, { scheduled += it }, {}, { true }) { path, body ->
            if (path == "/v1/feedback") created else {
                assertEquals("/v1/feedback/FB-12345678/delete", path)
                assertEquals("{}", body)
                if (online) OfficialResponse(200, """{"ok":true}""") else throw java.io.IOException()
            }
        }
        val id = repository.submit(null, FeedbackDraft(text = "测试"))
        assertTrue(runCatching { repository.delete(id) }.isFailure)
        assertEquals(1, repository.state.value.tickets.size)
        online = true
        repository.delete(id)
        assertTrue(repository.state.value.tickets.isEmpty())
        assertTrue("删完反馈也要能收到团队留言", scheduled.last())
        assertFalse(id in file.readText())
    }

    @Test fun previewShowsRecordTaskAndOnlySubmitShowsSending() = runBlocking {
        val seen = mutableListOf<FeedbackTask?>()
        lateinit var editor: FeedbackEditor
        val repository = FeedbackRepository(file, {}, {}, { true }) { _, _ -> seen += editor.state.value.task; created }
        editor = FeedbackEditor(repository) { seen += editor.state.value.task; "记录" }
        editor.text("测试")
        editor.preview()
        assertNull(editor.state.value.task)
        editor.submit()
        assertEquals(listOf(FeedbackTask.Record, FeedbackTask.Send), seen)
        assertNull(editor.state.value.task)
    }

    @Test fun previewAndRetryShareSnapshotAndEditsGetNewId() = runBlocking {
        var count = 0
        val bodies = mutableListOf<JSONObject>()
        val repository = FeedbackRepository(file, {}, {}, { true }) { _, body ->
            bodies += JSONObject(body!!)
            if (bodies.size < 3) throw java.io.IOException()
            created
        }
        val editor = FeedbackEditor(repository) { "记录${++count}" }
        assertFalse(editor.state.value.canSubmit)
        assertEquals("记录1", editor.preview())
        editor.text("问题")
        assertNull(editor.submit())
        assertEquals(SEND_FAILED, editor.state.value.hint)
        assertNull(editor.submit())
        assertEquals(bodies[0].getString("clientRequestId"), bodies[1].getString("clientRequestId"))
        assertEquals("记录1", bodies[1].getString("diagnostics"))
        editor.text("补充描述")
        editor.attach(false)
        assertEquals("FB-12345678", editor.submit())
        assertNotEquals(bodies[0].getString("clientRequestId"), bodies[2].getString("clientRequestId"))
        assertFalse(bodies[2].has("diagnostics"))
        assertFalse(editor.state.value.canSubmit)
        val follow = FeedbackEditor(repository, "FB-12345678") { "记录" }
        assertFalse(follow.state.value.attach)
    }

    @Test fun refreshingRestoredRecordChangesIdOnlyAfterSuccessAndSendsPreviewedBytes() = runBlocking {
        val old = "涛声问题记录\n版本名=0.10.0 versionCode=154\n生成时间=2026-12-30T08:41:00Z"
        val fresh = "涛声问题记录\n版本名=0.10.1 versionCode=157\n生成时间=2027-01-01T03:34:00Z"
        val bodies = mutableListOf<JSONObject>()
        fun repo() = FeedbackRepository(file, {}, {}, { true }) { _, body ->
            bodies += JSONObject(body!!)
            if (bodies.size < 3) throw java.io.IOException()
            created
        }
        val initial = FeedbackEditor(repo()) { old }
        initial.text("问题")
        assertNull(initial.submit())
        val reopened = repo().also { it.start() }
        var attempts = 0
        val editor = FeedbackEditor(reopened) { if (++attempts == 1) error("生成失败") else fresh }
        val info = feedbackRecordInfo(editor.preview()!!)!!
        assertEquals("0.10.0", info.version)
        assertEquals("2026-12-30T08:41:00Z", info.at.toString())
        assertNull(editor.refreshRecord())
        assertNull(editor.submit())
        assertEquals(bodies[0].toString(), bodies[1].toString())
        editor.refreshRecord()
        assertEquals(fresh, editor.preview())
        assertEquals("FB-12345678", editor.submit())
        assertNotEquals(bodies[1].getString("clientRequestId"), bodies[2].getString("clientRequestId"))
        assertEquals(fresh, bodies[2].getString("diagnostics"))
        assertEquals("问题", bodies[2].getString("text"))
        assertEquals(2, attempts)
    }

    @Test fun attachingAfterPreviewKeepsTheRecordWhileOptingOutSendsNothing() = runBlocking {
        val repository = FeedbackRepository(file, {}, {}, { true }) { _, _ -> created }
        var count = 0
        val editor = FeedbackEditor(repository, "FB-12345678") { "记录${++count}" }
        assertFalse(editor.state.value.attach)
        assertEquals("记录1", editor.preview())
        editor.attach(true)
        assertEquals("记录1", editor.preview())
        editor.attach(false)
        assertNull(editor.state.value.draft.diagnostics)
    }

    @Test fun signedRequestResolvesDeviceWithoutProcessorConsent() = runBlocking {
        val device = object : OfficialIdentity {
            override val registered = false
            override suspend fun resolve(registrar: OfficialRegistrar, startNew: Boolean) =
                OfficialDevice("fixture") { "signed" }
            override fun nonce() = "nonce"
            override fun sha256(bytes: ByteArray) = ByteArray(32)
        }
        val transport = OfficialTransport { url, headers, _ ->
            assertEquals("https://example.test/v1/feedback", url)
            assertEquals("signed", headers.toMap()["X-TS-Signature"])
            assertFalse(headers.any { it.first.contains("Processors") })
            created
        }
        val requests = OfficialRequests(transport, device, { 100 }, { error("不需要模型授权") })
        assertEquals(created, requests.feedback("https://example.test", "/v1/feedback", "{}"))
    }
}
