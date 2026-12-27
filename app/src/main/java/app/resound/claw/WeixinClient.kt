package app.resound.claw

import app.resound.transcribe.awaitResponse
import java.io.IOException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal class LoginExpired : IOException()
internal class WeixinLogin(val host: String, val token: String, val owner: String)
internal class Incoming(val id: String, val text: String, val context: String, val time: Long)
internal class Batch(val cursor: String, val messages: List<Incoming>)

internal fun incoming(m: JSONObject, owner: String, since: Long, now: Long): Incoming? {
    if (owner.isBlank() || m.optString("from_user_id") != owner || m.optInt("message_type") != 1 ||
        m.optString("group_id").isNotBlank()) return null
    val time = m.optLong("create_time_ms")
    if (time < since || time < now - 86_400_000 || time > now + 30_000) return null
    val context = m.optString("context_token")
    val items = m.optJSONArray("item_list") ?: return null
    if (context.isBlank() || items.length() != 1) return null
    val text = items.optJSONObject(0)?.optJSONObject("text_item")?.optString("text")?.trim().orEmpty()
    if (text.isBlank()) return null
    val id = m.optString("message_id").takeUnless { it.isBlank() || it == "0" }
        ?: MessageDigest.getInstance("SHA-256").digest("$time:$text".toByteArray()).toHexString()
    return Incoming(id, text, context, time)
}

internal interface ClawTransport {
    suspend fun login(show: (String) -> Unit): WeixinLogin
    suspend fun poll(login: WeixinLogin, cursor: String, since: Long): Batch
    suspend fun send(login: WeixinLogin, context: String, reply: Reply, verify: suspend () -> Unit)
}

/** 微信凭据只发给微信 API，附件上传单独构造请求，不转发认证头。 */
internal class WeixinClient(builder: OkHttpClient.Builder = OkHttpClient.Builder()) : ClawTransport {
    private val http = builder.followRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(40, TimeUnit.SECONDS)
        .callTimeout(50, TimeUnit.SECONDS).build()
    private val random = SecureRandom()
    private val info = JSONObject().put("channel_version", "3.0.0-beta-1").put("bot_agent", "TaoSheng")
    private val base = "ilinkai.weixin.qq.com"
    private fun host(value: String): String {
        require(value.matches(Regex("([A-Za-z0-9-]+[.])+weixin[.]qq[.]com")))
        return value
    }

    private suspend fun call(path: String, data: JSONObject?, login: WeixinLogin? = null, server: String = login?.host ?: base): JSONObject {
        val request = Request.Builder().url("https://${host(server)}/ilink/bot/$path")
            .header("iLink-App-Id", "bot").header("iLink-App-ClientVersion", "196608")
        if (data != null) {
            if (login != null) {
                request.header("Authorization", "Bearer ${login.token}")
                data.put("base_info", info)
            }
            request.header("AuthorizationType", "ilink_bot_token")
                .header("X-WECHAT-UIN", Base64.getEncoder().encodeToString(random.nextInt().toUInt().toString().toByteArray()))
                .post(data.toString().toRequestBody("application/json".toMediaType()))
        }
        return http.newCall(request.build()).awaitResponse().use { response ->
            if (response.code == 401) throw LoginExpired()
            if (!response.isSuccessful) throw IOException()
            val src = checkNotNull(response.body).source()
            if (src.request(2_097_153)) throw IOException()
            val result = JSONObject(src.readUtf8())
            if (result.optInt("errcode") == -14 || result.optInt("ret") == -14) throw LoginExpired()
            if (result.optInt("ret") != 0 || result.optInt("errcode") != 0) throw IOException()
            result
        }
    }

    override suspend fun login(show: (String) -> Unit): WeixinLogin {
        val qr = call("get_bot_qrcode?bot_type=3", JSONObject().put("local_token_list", JSONArray()))
        val link = qr.getString("qrcode_img_content").toHttpUrl()
        require(link.isHttps && link.host == "liteapp.weixin.qq.com")
        show(link.toString())
        val code = java.net.URLEncoder.encode(qr.getString("qrcode"), "UTF-8")
        var server = base
        while (true) {
            val r = try { call("get_qrcode_status?qrcode=$code", null, server = server) }
                catch (_: SocketTimeoutException) { continue }
            when (r.getString("status")) {
                "wait", "scaned" -> Unit
                "scaned_but_redirect" -> server = host(r.getString("redirect_host"))
                "confirmed" -> {
                    val api = r.optString("baseurl").ifBlank { "https://$server" }.toHttpUrl()
                    val token = r.getString("bot_token")
                    val user = r.getString("ilink_user_id")
                    require(api.isHttps && token.isNotBlank() && user.isNotBlank())
                    return WeixinLogin(host(api.host), token, user)
                }
                "expired" -> throw LoginExpired()
                else -> throw UnsupportedOperationException()
            }
            kotlinx.coroutines.delay(1000)
        }
    }

    override suspend fun poll(login: WeixinLogin, cursor: String, since: Long): Batch {
        val json = try { call("getupdates", JSONObject().put("get_updates_buf", cursor), login) }
            catch (_: SocketTimeoutException) { return Batch(cursor, emptyList()) }
        val msgs = json.optJSONArray("msgs") ?: JSONArray()
        val now = System.currentTimeMillis()
        return Batch(json.optString("get_updates_buf").ifBlank { cursor },
            (0 until msgs.length()).mapNotNull { incoming(msgs.getJSONObject(it), login.owner, since, now) })
    }

    override suspend fun send(login: WeixinLogin, context: String, reply: Reply, verify: suspend () -> Unit) {
        verify()
        val item = when (reply) {
            is Reply.Text -> {
                val text = if (reply.value.length > 1200) reply.value.take(1160) + "\n…内容较长，请缩小查询范围。" else reply.value
                JSONObject().put("type", 1).put("text_item", JSONObject().put("text", text))
            }
            is Reply.File -> attachment(login, reply, verify)
            Reply.Disconnect -> error("断开连接无需发送")
        }
        if (reply is Reply.File) verify()
        val msg = JSONObject().put("from_user_id", "").put("to_user_id", login.owner)
            .put("message_type", 2).put("message_state", 2).put("client_id", UUID.randomUUID().toString())
            .put("context_token", context).put("item_list", JSONArray().put(item))
        val ack = call("sendmessage", JSONObject().put("msg", msg), login)
        if (!ack.has("message_id") && !ack.has("ret")) throw IOException()
    }

    private suspend fun attachment(login: WeixinLogin, file: Reply.File, verify: suspend () -> Unit): JSONObject {
        // 按微信附件协议编码。摘要用于上传校验。
        val key = ByteArray(16).also(random::nextBytes)
        val fileKey = ByteArray(16).also(random::nextBytes).toHexString()
        val body = Cipher.getInstance("AES/ECB/PKCS5Padding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
            doFinal(file.bytes)
        }
        val result = call("getuploadurl", JSONObject().put("filekey", fileKey).put("media_type", 3)
            .put("to_user_id", login.owner).put("rawsize", file.bytes.size).put("filesize", body.size)
            .put("rawfilemd5", MessageDigest.getInstance("MD5").digest(file.bytes).toHexString())
            .put("no_need_thumb", true).put("aeskey", key.toHexString()), login)
        val url = result.optString("upload_full_url").takeIf { it.isNotBlank() }?.toHttpUrl()
            ?: "https://novac2c.cdn.weixin.qq.com/c2c/upload".toHttpUrl().newBuilder()
                .addQueryParameter("encrypted_query_param", result.getString("upload_param"))
                .addQueryParameter("filekey", fileKey).build()
        require(url.isHttps && url.host.endsWith(".weixin.qq.com") && url.username.isEmpty() && url.password.isEmpty())
        verify()
        val upload = Request.Builder().url(url).post(body.toRequestBody("application/octet-stream".toMediaType())).build()
        val param = http.newCall(upload).awaitResponse().use {
            if (it.code != 200) throw IOException()
            it.header("x-encrypted-param")?.takeIf(String::isNotEmpty) ?: throw IOException()
        }
        val media = JSONObject().put("encrypt_query_param", param).put("encrypt_type", 1)
            .put("aes_key", Base64.getEncoder().encodeToString(key.toHexString().toByteArray()))
        return JSONObject().put("type", 4).put("file_item", JSONObject().put("media", media)
            .put("file_name", file.name).put("len", file.bytes.size.toString()))
    }
}
