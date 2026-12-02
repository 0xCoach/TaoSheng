package app.resound.smoke

import android.app.Application
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.data.*
import app.resound.digest.*
import app.resound.digest.core.DigestOutcome
import app.resound.official.OfficialLlmRequest
import app.resound.search.SearchIndex
import app.resound.things.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

private fun JSONArray.rows() = List(length()) { getJSONObject(it) }
private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
private fun JSONObject.optional(k: String) = optString(k).takeUnless { isNull(k) }
private fun JSONObject.line() = TranscriptLineEntity(getLong("id"), getLong("segmentId"), getLong("startAt"),
    getLong("endAt"), getString("text"), optional("speakerTag"), optional("speakerName"))

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class Digest251Test {
    private val root = File("../tools/digest-smoke/private").canonicalFile
    private val context get() = RuntimeEnvironment.getApplication()
    private val assets = File("src/main/assets/prompts")
    private val sample get() = File(root, "samples.json")
    private val fingerprint get() = File(root, "samples.sha256")

    private fun freeze() {
        check(!sample.exists() && !fingerprint.exists())
        val candidates = JSONArray(File(root, "candidates.json").readText()).rows().flatMap { batch ->
            val original = batch.getJSONArray("lines").rows().associateBy { it.getLong("id") }
            DigestRunner.sessions(original.values.map { it.line() }).flatMap { session ->
                DigestBatches.batches(session, DigestBatches.OFFICIAL_MAX_CHARS, DigestBatches.OFFICIAL_MAX_LINES,
                    { it.startAt }) { it.text }.map { chunk -> chunk.map { original.getValue(it.id) } }
            }
        }.filter { lines -> lines.all { it.getString("source") != "import" } }
            .sortedBy { sha(("251/" + it.first().getLong("id")).toByteArray()) }.toMutableList()
        val selected = JSONArray()
        fun pick(label: String, n: Int, predicate: (List<JSONObject>) -> Boolean) {
            val hits = candidates.filter(predicate).take(n)
            check(hits.size == n) { "覆盖不足 $label" }
            candidates.removeAll(hits.toSet())
            for (lines in hits) {
                val id = (if (label == "寻物") "T" else "D") + "%02d".format(selected.length() + 1)
                val fields = listOf("id","segmentId","startAt","endAt","text","speakerName","speakerTag","source")
                val clean = lines.map { row -> JSONObject().apply { fields.forEach { put(it, row.get(it)) } } }
                selected.put(JSONObject().put("id", id).put("stratum", label).put("lines", JSONArray(clean)))
            }
        }
        pick("寻物", 5) { l -> l.any { it.getBoolean("thing") } }
        pick("多人会议", 5) { l -> l.count { it.optString("scene") == "会议" } >= l.size / 2 &&
            l.size >= 6 && l.mapNotNull { it.optional("speakerName") ?: it.optional("speakerTag") }.distinct().size >= 2 }
        pick("独白", 5) { l -> l.size >= 2 && l.count { it.optString("scene") == "独白" } > l.size / 2 }
        pick("碎片", 5) { l -> l.size in 1..8 && l.any { it.optString("scene") in setOf("闲聊","对话","电话") } }
        pick("待办多", 5) { l -> l.sumOf { it.getInt("todo") } >= 2 }
        pick("少待办", 5) { l -> l.size >= 3 && l.none { it.getInt("todo") > 0 } }
        fun weekend(l: List<JSONObject>) = Instant.ofEpochMilli(l.first().getLong("startAt"))
            .atZone(ZoneId.systemDefault()).dayOfWeek.value >= 6
        pick("周末", 3) { weekend(it) }
        pick("工作日", 2) { !weekend(it) }
        check(sample.createNewFile())
        sample.writeText(selected.toString() + "\n")
        check(fingerprint.createNewFile())
        fingerprint.writeText(sha(sample.readBytes()) + "\n")
    }

    @Test fun runCard() {
        val mode = requireNotNull(System.getenv("DIGEST_251"))
        val old = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
        try {
            if (mode == "freeze") { freeze(); return }
            require(mode in setOf("fixture","A","B","C"))
            val bytes = sample.readBytes()
            check(sha(bytes) == fingerprint.readText().trim())
            val dir = File(root, mode).apply { mkdirs() }
            val transport = if (mode == "fixture") null else Transport(JSONObject(File(dir, "connection.json").readText()))
            val suite = JSONArray(bytes.decodeToString()).rows()
            if (transport != null) {
                val marker = File(dir, "started")
                if (marker.createNewFile()) marker.writeText(fingerprint.readText())
                check(marker.readText() == fingerprint.readText())
            }
            for (batch in suite) runBlocking {
                val id = batch.getString("id")
                val output = File(dir, "$id.json")
                if (transport != null && File(dir, "$id.sent").exists()) {
                    check(output.isFile) { "上次请求状态未知 $id" }
                    return@runBlocking
                }
                val row = replay(batch, transport)
                output.writeText(row.toString())
                check(row.getJSONArray("calls").length() > 0) { "未发起请求 $id" }
                check(row.getJSONArray("calls").rows().none { it.has("status") && it.getInt("status") != 200 }) { "官方接口异常，停止本组" }
                if (transport == null) check(row.getBoolean("parsed")) { "合成响应落库失败 " + row.optString("outcome") }
            }
        } finally { TimeZone.setDefault(old) }
    }

    private suspend fun replay(batch: JSONObject, transport: Transport?): JSONObject {
        val original = batch.getJSONArray("lines").rows()
        val lines = original.map { it.line() }
        val time = lines.maxOf { it.endAt } + 1
        val db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java).setDriver(AndroidSQLiteDriver())
            .allowMainThreadQueries().addCallback(SearchIndex.callback).addCallback(ThingSchema.callback).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            for (name in listOf("digest-state","llm-batch-budget")) context.getSharedPreferences(name, 0).edit().clear().commit()
            val client = LlmClient()
            val official = OfficialLlmProvider.ID
            context.getSharedPreferences("llm-providers", 0).edit()
                .putString("saved", """[{"id":"$official"}]""").putString("activeId", official).commit()
            val settings = AndroidDigestSettings(context, client)
            settings.setFailoverEnabled(false)
            settings.setIncludeSituation(false)
            check(settings.preset.id == official)
            for ((seg, members) in original.groupBy { it.getLong("segmentId") }) {
                db.capture().segment(SegmentEntity(seg, members.minOf { it.getLong("startAt") },
                    members.maxOf { it.getLong("endAt") }, members.first().getString("source"), "fixture-$seg", 0, "Done"))
            }
            db.transcribe().insertLines(lines)
            val repo = RoomThingRepository(db, scope, { error("手动寻物不在评测范围") }, now = { time })
            fun template(name: String) = File(assets, "$name.md").readText()
            val things = if (batch.getString("stratum") == "寻物")
                DigestThingExtraction(db, repo, { template("things") }, now = { time }) else null
            val calls = JSONArray()
            val runner = DigestRunner(context, db.memory(), client, settings, { template("digest") }, { true },
                now = { time }, readKey = { "" }, thingExtraction = things, request = { _, _, system, user ->
                    val digestId = requireNotNull(coroutineContext[OfficialLlmRequest]?.requestId)
                    val id = UUID.nameUUIDFromBytes(digestId.toByteArray()).toString()
                    val call = JSONObject().put("id", id).put("inputHash", sha((system + "\u0000" + user).toByteArray()))
                    if (calls.length() == 0 && transport != null) {
                        val fixture = JSONObject(File(root, "fixture/" + batch.getString("id") + ".json").readText())
                        check(call.getString("inputHash") == fixture.getJSONArray("calls").getJSONObject(0).getString("inputHash"))
                    }
                    if (transport != null && calls.length() == 0) {
                        check(File(root, System.getenv("DIGEST_251") + "/" + batch.getString("id") + ".sent").createNewFile())
                    }
                    calls.put(call)
                    val content = transport?.chat(id, system, user, call) ?: """{"events":[],"items":[],"things":[]}"""
                    call.put("raw", content)
                    LlmReply(content, call.optLong("input"), call.optLong("output"))
                })
            val start = System.nanoTime()
            val outcome = runner.runOutcome(force = true)
            val ms = (System.nanoTime() - start) / 1_000_000
            val events = db.memory().events(0, Long.MAX_VALUE).first().map {
                JSONObject().put("start", it.startAt).put("end", it.endAt).put("title", it.title).put("summary", it.summary)
                    .put("people", JSONArray(it.peopleJson)).put("points", JSONArray(it.pointsJson)).put("scene", it.scene)
            }
            val items = db.memory().itemsBetween(0, Long.MAX_VALUE).first().map {
                JSONObject().put("category", it.category).put("text", it.content).put("who", it.who)
                    .put("line", it.lineId).put("due", it.dueText).put("dueAt", it.dueAt)
            }
            val records = db.things().allRecords().map {
                JSONObject().put("name", it.name).put("action", it.action).put("place", it.place)
                    .put("who", it.who).put("line", it.sourceLineId)
            }
            return JSONObject().put("id", batch.getString("id")).put("ms", ms).put("outcome", outcome.toString())
                .put("parsed", outcome == DigestOutcome.Done && db.memory().undigestedLines().isEmpty())
                .put("calls", calls).put("events", JSONArray(events)).put("items", JSONArray(items)).put("things", JSONArray(records))
        } finally { scope.cancel(); db.close() }
    }

    private class Transport(val config: JSONObject) {
        val client = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).followRedirects(false)
            .retryOnConnectionFailure(false).readTimeout(330, TimeUnit.SECONDS).build()
        fun chat(id: String, system: String, user: String, call: JSONObject): String {
            val messages = JSONArray().put(JSONObject().put("role","system").put("content",system))
                .put(JSONObject().put("role","user").put("content",user))
            val body = JSONObject().put("requestId",id).put("purpose","digest").put("stream",false)
                .put("response_format",JSONObject().put("type","json_object")).put("messages",messages)
            val req = Request.Builder().url("http://127.0.0.1:" + config.getInt("port") + "/v1/chat/completions")
                .header("X-TS-Device",config.getString("device")).header("X-TaoEcho-Processors-Revision",config.getString("revision"))
                .post(body.toString().toRequestBody("application/json".toMediaType())).build()
            return client.newCall(req).execute().use { response ->
                call.put("status", response.code)
                if (!response.isSuccessful) throw LlmException(LlmError.OfficialTemporary, response.code)
                val json = JSONObject(response.body!!.string())
                val choice = json.getJSONArray("choices").getJSONObject(0)
                // 官方客户端响应会隐去 usage。用量由出站审计和服务端账本核对。
                if (choice.optString("finish_reason") == "length") throw LlmException(LlmError.Truncated)
                choice.getJSONObject("message").getString("content")
            }
        }
    }
}
