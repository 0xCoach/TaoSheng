package app.resound.official

import app.resound.net.consume
import app.resound.net.limitedText
import io.ktor.client.HttpClient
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
fun interface OfficialTransport {
    suspend fun send(url: String, headers: List<Pair<String, String>>, body: ByteArray?): OfficialResponse
}

class OfficialHttpTransport(private val client: suspend () -> HttpClient) : OfficialTransport {
    override suspend fun send(url: String, headers: List<Pair<String, String>>, body: ByteArray?) =
        client().consume(url, headers, body) {
            OfficialResponse(it.status.value, it.limitedText(1024 * 1024, "官方响应过大"))
        }
}

class OfficialRequests(
    private val transport: OfficialTransport, private val identity: OfficialIdentity,
    private val now: () -> Long, private val consent: () -> String?,
) {
    private val registrationLock = Mutex()
    private val offset = MutableStateFlow(0L)

    private suspend fun send(url: String, headers: List<Pair<String, String>>, body: ByteArray?): JsonElement {
        val response = try { transport.send(url, headers, body) }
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
        val consentHeader = consent()?.let { listOf("X-TaoEcho-Processors-Revision" to it) }.orEmpty()
        if (!signed) return send(url, consentHeader, body)
        val device = device(api)
        val rawPath = api.substringAfter("://").substringAfter('/', "").let { if (it.isEmpty()) path else "/$it$path" }
        suspend fun attempt(): JsonElement {
            val time = now() + offset.value
            val nonce = identity.nonce()
            val bytes = officialSigningBytes(if (body == null) "GET" else "POST", rawPath, time, nonce,
                body ?: byteArrayOf(), identity::sha256)
            val headers = consentHeader + listOf("X-TS-Device" to device, "X-TS-Time" to time.toString(),
                "X-TS-Nonce" to nonce, "X-TS-Signature" to identity.sign(bytes))
            return send(url, headers, body)
        }
        return try { attempt() } catch (e: OfficialException) {
            if (e.error != OfficialError.ClockSkew || e.serverTime == null) throw e
            offset.value = e.serverTime - now()
            attempt()
        }
    }
}
