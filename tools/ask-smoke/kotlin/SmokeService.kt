package app.resound.smoke

import app.resound.ask.core.AskStrategyDefaults
import app.resound.net.*
import app.resound.official.*
import app.resound.official.strategy.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

internal class SmokeService(config: JSONObject) {
    private val base = "http://127.0.0.1:" + config.getInt("port")
    private val device = config.getString("device")
    private val http = OkHttpClient.Builder().followRedirects(false).proxy(java.net.Proxy.NO_PROXY)
        .retryOnConnectionFailure(false).readTimeout(3, TimeUnit.MINUTES).build()
    private val revision by lazy { JSONObject(request("/v1/processors").bytes.decodeToString()).getString("revision") }
    private fun request(path: String, data: ByteArray? = null, tag: String? = null): StrategyResponse {
        val builder = Request.Builder().url(base + path).header("X-TS-Device", device)
        if (data != null) builder.post(data.toRequestBody("application/json".toMediaType()))
        if (tag != null) builder.header("If-None-Match", tag)
        if (path == "/v1/chat/completions") builder.header("X-TaoEcho-Processors-Revision", revision)
        return http.newCall(builder.build()).execute().use {
            check(it.isSuccessful || it.code == 304) { "联调接口 $path HTTP ${it.code}" }
            StrategyResponse(it.code, it.body!!.bytes(), it.header("ETag"), it.header("X-TS-Strategy-Signature"))
        }
    }

    private val cache = StrategyCache(StrategySignature(config.getString("publicKey"))::verify, { device },
        { it.minApp <= app.resound.BuildConfig.VERSION_CODE && it.locale == "zh-CN" && it.schema == 1 },
        { null }, {}, { path, tag -> request(path, tag = tag) })
    private val queue = StrategyOutcomes({ null }, {}, { rows ->
        val ack = JSONObject(request("/v1/strategy/outcomes", rows).bytes.decodeToString())
        check(ack.getInt("discarded") == 0 && ack.getInt("accepted") == JSONArray(rows.decodeToString()).length())
    }, System::currentTimeMillis)
    val reports = mutableListOf<JSONObject>()
    val provider = StrategyProvider({ if (it == "ask") AskStrategyDefaults.values else StrategyValues() }, cache::active) {
            module, version, group, outcome ->
        queue.report(module, version, group, outcome)
        reports += JSONObject().put("module", module).put("version", version).put("group", group).put("outcome", outcome)
    }
    suspend fun start() {
        cache.refresh()
        check(cache.manifestVersion > 0)
    }
    suspend fun flush() = queue.flush()

    suspend fun chat(module: String, messages: JSONArray, onText: (String) -> Unit = {}): NetStreamReply {
        val stream = module == "ask"
        val body = JSONObject().put("requestId", UUID.randomUUID().toString()).put("purpose", module)
            .put("messages", messages).put("stream", stream)
        if (coroutineContext[OfficialAskPlan.Key] != null) body.put("temperature", OfficialAskPlan.TEMPERATURE)
        if (stream) body.put("stream_options", JSONObject().put("include_usage", true))
        else body.put("response_format", JSONObject().put("type", "json_object"))
        val raw = request("/v1/chat/completions", body.toString().encodeToByteArray()).bytes.decodeToString()
        if (raw.trimStart().startsWith("{")) {
            val choice = JSONObject(raw).getJSONArray("choices").getJSONObject(0)
            check(choice.getString("finish_reason") == "stop")
            val text = choice.getJSONObject("message").getString("content")
            onText(text)
            return NetStreamReply(text, emptyList(), null)
        }
        val parser = NetSseParser(onText, { _, _ -> })
        raw.lineSequence().forEach(parser::line)
        check(parser.done)
        return parser.finish()
    }
}
