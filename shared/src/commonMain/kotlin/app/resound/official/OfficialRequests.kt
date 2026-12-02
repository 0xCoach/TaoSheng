package app.resound.official

import app.resound.net.consume
import app.resound.net.limitedText
import io.ktor.client.HttpClient
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

fun officialSigningBytes(method: String, path: String, time: Long, nonce: String, body: ByteArray,
                         sha256: (ByteArray) -> ByteArray): ByteArray =
    listOf(method.uppercase(), path, time.toString(), nonce, sha256(body).toHexString())
        .joinToString("\n").encodeToByteArray()

interface OfficialIdentity {
    fun registeredId(): String?
    fun registration(challenge: String): JsonObject
    fun remember(deviceId: String)
    fun nonce(): String
    fun sha256(bytes: ByteArray): ByteArray
    fun sign(bytes: ByteArray): String
}

data class OfficialResponse(val status: Int, val body: String)
internal const val PROCESSORS_HEADER = "X-TaoEcho-Processors-Revision"

fun interface OfficialTransport {
    suspend fun send(url: String, headers: List<Pair<String, String>>, body: ByteArray?): OfficialResponse

    suspend fun <T> consume(url: String, headers: List<Pair<String, String>>, body: ByteArray?,
                            read: suspend (Int, String?, ByteReadChannel) -> T): T {
        val response = send(url, headers, body)
        return read(response.status, null, ByteReadChannel(response.body.encodeToByteArray()))
    }
}

class OfficialHttpTransport(
    private val chatClient: (suspend () -> HttpClient)? = null,
    private val client: suspend () -> HttpClient,
) : OfficialTransport {
    override suspend fun send(url: String, headers: List<Pair<String, String>>, body: ByteArray?) =
        client().consume(url, headers, body) {
            OfficialResponse(it.status.value, it.limitedText(1024 * 1024, "官方响应过大"))
        }

    override suspend fun <T> consume(url: String, headers: List<Pair<String, String>>, body: ByteArray?,
                                     read: suspend (Int, String?, ByteReadChannel) -> T): T =
        (chatClient ?: client)().consume(url, headers, body) { read(it.status.value, it.headers[HttpHeaders.ContentType], it.bodyAsChannel()) }
}

class OfficialRequests(
    private val transport: OfficialTransport, private val identity: OfficialIdentity,
    private val now: () -> Long, private val consent: () -> String?,
    private val audioTransport: OfficialTransport = transport,
    /** 界面语言（BCP 47），服务端据此下发对应语言的商品名与文案；不参与签名 */
    private val language: () -> String? = { null },
) {
    /** 本机是否已注册过（只读本地，不发请求） */
    val registered: Boolean get() = identity.registeredId() != null

    private val registrationLock = Mutex()
    private val offset = MutableStateFlow(0L)

    private suspend fun send(url: String, headers: List<Pair<String, String>>, body: ByteArray?,
                             using: OfficialTransport = transport): JsonElement {
        val response = try { using.send(url, headers, body) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { throw OfficialException(OfficialError.Network) }
        val json = Json.parseToJsonElement(response.body)
        if (response.status !in 200..299) throw parseError(json.jsonObject)
        return json
    }

    private suspend fun device(api: String): String = registrationLock.withLock {
        identity.registeredId()?.let { return it }
        val challenge = send("$api/v1/challenges", emptyList(), "{}".encodeToByteArray()).jsonObject.text("challenge")
        val request = identity.registration(challenge).toString().encodeToByteArray()
        send("$api/v1/devices/register", emptyList(), request).jsonObject.text("deviceId").also(identity::remember)
    }

    suspend fun request(api: String, path: String, payload: JsonObject?, signed: Boolean): JsonElement {
        val body = payload?.toString()?.encodeToByteArray()
        val url = api + path
        val consentHeader = consent()?.let { listOf(PROCESSORS_HEADER to it) }.orEmpty() +
            language()?.let { listOf("Accept-Language" to it) }.orEmpty()
        if (!signed) return send(url, consentHeader, body)
        return signed(api, path, body, consentHeader) { headers -> send(url, headers, body) }
    }

    /** 取服务端图片资源（不签名），超过 [limit] 字节或状态不是 2xx 都算失败 */
    suspend fun bytes(api: String, path: String, limit: Int = 1024 * 1024): ByteArray = try {
        transport.consume(api + path, emptyList(), null) { status, _, channel ->
            if (status !in 200..299) throw OfficialException(OfficialError.Network)
            var out = ByteArray(0)
            val buffer = ByteArray(8 * 1024)
            while (!channel.isClosedForRead) {
                val n = channel.readAvailable(buffer, 0, buffer.size)
                if (n > 0) out += buffer.copyOf(n)
                if (out.size > limit) throw OfficialException(OfficialError.Network)
            }
            out
        }
    } catch (e: CancellationException) { throw e }
    catch (e: OfficialException) { throw e }
    catch (_: Exception) { throw OfficialException(OfficialError.Network) }

    internal suspend fun <T> chat(api: String, payload: JsonObject, revision: String,
                                  read: suspend (Int, String?, ByteReadChannel) -> T): T {
        val path = "/v1/chat/completions"
        val body = payload.toString().encodeToByteArray()
        return signed(api, path, body, listOf(PROCESSORS_HEADER to revision)) { headers ->
            transport.consume(api + path, headers, body, read)
        }
    }

    internal suspend fun postAudio(api: String, path: String, body: ByteArray, revision: String,
                                   checkAllowed: () -> Unit): JsonElement =
        signed(api, path, body, listOf(PROCESSORS_HEADER to revision)) { headers ->
            checkAllowed()
            send(api + path, headers, body, audioTransport)
        }

    /** 策略清单和模块须保留 HTTP 解码后的原始字节，沿用设备签名、校时与 nonce。 */
    suspend fun strategy(http: HttpClient, api: String, path: String, etag: String? = null,
                         payload: ByteArray? = null): StrategyResponse {
        require(path == "/v1/strategy/manifest" || path == "/v1/strategy/outcomes" ||
            path.matches(Regex("/v1/strategy/modules/[a-z_]+/[A-Za-z0-9][A-Za-z0-9._-]{0,95}")))
        val limit = if (path == "/v1/strategy/manifest") 128 * 1024 else 65536
        return signed(api, path, payload, etag?.let { listOf(HttpHeaders.IfNoneMatch to it) }.orEmpty()) { headers ->
            http.consume(api + path, headers, payload) { response ->
                if (response.status.value !in 200..299 && response.status.value != 304) {
                    throw parseError(Json.parseToJsonElement(response.limitedText(8192, "策略响应过大")).jsonObject)
                }
                val bytes = ByteArray(limit + 1)
                val channel = response.bodyAsChannel()
                var size = 0
                while (size < bytes.size) {
                    val n = channel.readAvailable(bytes, size, bytes.size - size)
                    if (n < 0) break
                    size += n
                }
                require(size <= limit)
                StrategyResponse(response.status.value, bytes.copyOf(size), response.headers[HttpHeaders.ETag],
                    response.headers["X-TS-Strategy-Signature"])
            }
        }
    }

    private suspend fun <T> signed(api: String, path: String, body: ByteArray?, extra: List<Pair<String, String>>,
                                   send: suspend (List<Pair<String, String>>) -> T): T {
        val device = device(api)
        val rawPath = api.substringAfter("://").substringAfter('/', "").let { if (it.isEmpty()) path else "/$it$path" }
        suspend fun attempt(): T {
            val time = now() + offset.value
            val nonce = identity.nonce()
            val bytes = officialSigningBytes(if (body == null) "GET" else "POST", rawPath, time, nonce,
                body ?: byteArrayOf(), identity::sha256)
            val headers = extra + listOf("X-TS-Device" to device, "X-TS-Time" to time.toString(),
                "X-TS-Nonce" to nonce, "X-TS-Signature" to identity.sign(bytes))
            return send(headers)
        }
        return try { attempt() } catch (e: OfficialException) {
            if (e.error != OfficialError.ClockSkew || e.serverTime == null) throw e
            offset.value = e.serverTime - now()
            attempt()
        }
    }
}

data class StrategyResponse(val status: Int, val bytes: ByteArray, val etag: String? = null, val signature: String? = null)
