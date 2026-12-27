package app.resound.official

import app.resound.net.consume
import app.resound.net.limitedText
import io.ktor.client.HttpClient
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

fun officialSigningBytes(method: String, path: String, time: Long, nonce: String, body: ByteArray,
                         sha256: (ByteArray) -> ByteArray): ByteArray =
    listOf(method.uppercase(), path, time.toString(), nonce, sha256(body).toHexString())
        .joinToString("\n").encodeToByteArray()

data class OfficialResponse(val status: Int, val body: String, val ref: String? = null) {
    override fun toString() = "OfficialResponse(status=$status)"
}
internal const val PROCESSORS_HEADER = "X-TaoEcho-Processors-Revision"

/** 与生成请求绑定，独立于服务用途和重试凭据。 */
class OfficialStrategyTrace(module: String, version: String? = null, customized: Boolean = false) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<OfficialStrategyTrace>

    val value = "$module:${if (customized) "custom" else version ?: "builtin"}"
}

fun interface OfficialTransport {
    suspend fun send(url: String, headers: List<Pair<String, String>>, body: ByteArray?): OfficialResponse

    suspend fun <T> consume(url: String, headers: List<Pair<String, String>>, body: ByteArray?,
                            read: suspend (Int, String?, String?, ByteReadChannel) -> T): T {
        val response = send(url, headers, body)
        return read(response.status, null, response.ref, ByteReadChannel(response.body.encodeToByteArray()))
    }
}

class OfficialHttpTransport(
    private val chatClient: (suspend () -> HttpClient)? = null,
    private val client: suspend () -> HttpClient,
) : OfficialTransport {
    override suspend fun send(url: String, headers: List<Pair<String, String>>, body: ByteArray?) =
        client().consume(url, headers, body) {
            val limit = if (url.endsWith("/v1/bind/start") || url.endsWith("/v1/store/code")) 1536 * 1024 else 1024 * 1024
            OfficialResponse(it.status.value, it.limitedText(limit, "官方响应过大"), it.headers[REF_HEADER])
        }

    override suspend fun <T> consume(url: String, headers: List<Pair<String, String>>, body: ByteArray?,
                                     read: suspend (Int, String?, String?, ByteReadChannel) -> T): T =
        (chatClient ?: client)().consume(url, headers, body) {
            read(it.status.value, it.headers[HttpHeaders.ContentType], it.headers[REF_HEADER], it.bodyAsChannel())
        }
}

class OfficialRequests(
    private val transport: OfficialTransport, private val identity: OfficialIdentity,
    private val now: () -> Long, private val consent: () -> String?,
    private val audioTransport: OfficialTransport = transport,
    /** 界面语言（BCP 47），服务端据此下发对应语言的商品名与文案；不参与签名 */
    private val language: () -> String? = { null },
    private val onFailure: (OfficialOperation, Exception, String?) -> Unit = { _, _, _ -> },
    internal val bindingStore: OfficialBindingStore? = null,
) {
    /** 本机是否已注册过（只读本地，不发请求） */
    val registered: Boolean get() = identity.registered
    internal val recovery get() = identity.recovery

    private class Flight(val startNew: Boolean) {
        val result = CompletableDeferred<OfficialDevice>()
    }
    private val registration = MutableStateFlow<Flight?>(null)
    private val issue = MutableStateFlow<OfficialError?>(null)
    /** 最近一次取本机身份的结果：[OfficialError.IdentityLost]、[OfficialError.IdentityUnavailable] 或 null（正常） */
    val identityIssue = issue.asStateFlow()
    private val offset = MutableStateFlow(0L)
    private val removalLock = Mutex()
    private class Removal(val deviceId: String?)
    private val removal = MutableStateFlow(Removal(bindingStore?.removedDevice()))
    internal val removedDevice get() = removal.value.deviceId
    private val removedState = MutableStateFlow(removedDevice != null)
    internal val removed = removedState.asStateFlow()

    private suspend fun markRemoved(expected: Removal, id: String) = removalLock.withLock {
        if (removal.value === expected && expected.deviceId != id) {
            bindingStore?.saveRemovedDevice(id)
            removal.value = Removal(id)
            removedState.value = true
        }
    }

    internal suspend fun clearRemoved() = removalLock.withLock {
        if (removedDevice != null) {
            bindingStore?.saveRemovedDevice(null)
        }
        // 已切换钱包时，丢弃此前在途请求上的移除结果。
        removal.value = Removal(null)
        removedState.value = false
    }

    internal suspend fun <T> observe(operation: OfficialOperation, call: suspend (OfficialResponseTrace) -> T): T {
        val trace = OfficialResponseTrace()
        return try { call(trace) }
        catch (e: CancellationException) { throw e }
        catch (e: OfficialAsrDeclined) { throw e }
        catch (e: Exception) {
            runCatching { onFailure(operation, e, trace.ref) }
            throw e
        }
    }

    private suspend fun exchange(url: String, headers: List<Pair<String, String>>, body: ByteArray?,
                             trace: OfficialResponseTrace, using: OfficialTransport = transport): OfficialResponse {
        trace.received(null)
        val response = try { using.send(url, headers, body) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { throw OfficialException(OfficialError.Network) }
        trace.received(response.ref)
        return response
    }

    private suspend fun send(url: String, headers: List<Pair<String, String>>, body: ByteArray?,
                             trace: OfficialResponseTrace, using: OfficialTransport = transport): JsonElement {
        val response = exchange(url, headers, body, trace, using)
        val json = Json.parseToJsonElement(response.body)
        if (json is JsonObject) trace.inspect(json)
        if (response.status !in 200..299 || (json is JsonObject && "error" in json)) throw parseError(json.jsonObject)
        return json
    }

    // 等待者共享失败和成功。发起者被取消时，仍在运行的请求从磁盘记录接续。
    internal suspend fun device(api: String, trace: OfficialResponseTrace, onArchived: (() -> Unit)? = null,
                                replacedDeviceId: String? = null): OfficialDevice {
        val mine = Flight(onArchived != null)
        while (!registration.compareAndSet(null, mine)) {
            val active = registration.value ?: continue
            try {
                val device = active.result.await()
                if (device.id != replacedDeviceId) return device
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
            } catch (e: OfficialException) {
                if (!mine.startNew || active.startNew || !e.error.identityProblem) throw e
            }
        }
        val registrar = OfficialRegistrar({ path, body ->
            exchange("$api/v1/$path", emptyList(), body.toString().encodeToByteArray(), trace)
        }, trace, onArchived ?: {}, replacedDeviceId)
        val result = runCatching { identity.resolve(registrar, mine.startNew) }
        // 断网等其他失败说明不了密钥好坏，保留原来的判断。
        val error = (result.exceptionOrNull() as? OfficialException)?.error
        if (result.isSuccess || error?.identityProblem == true) issue.value = error
        registration.value = null
        result.fold(mine.result::complete, mine.result::completeExceptionally)
        return result.getOrThrow()
    }

    private fun commonHeaders() = consent()?.let { listOf(PROCESSORS_HEADER to it) }.orEmpty() +
        language()?.let { listOf("Accept-Language" to it) }.orEmpty()

    internal suspend fun request(api: String, path: String, payload: JsonObject?, signed: Boolean,
                                 trace: OfficialResponseTrace): JsonElement {
        val body = payload?.toString()?.encodeToByteArray()
        val url = api + path
        val consentHeader = commonHeaders()
        if (!signed) return send(url, consentHeader, body, trace)
        return signed(api, path, body, consentHeader, trace) { _, headers -> send(url, headers, body, trace) }
    }

    internal suspend fun <T> recover(api: String, input: String?, trace: OfficialResponseTrace,
                                     read: (JsonObject, String) -> T): T {
        val path = if (input == null) "/v1/recovery/create" else "/v1/recovery/restore"
        val body = buildJsonObject { input?.let { put("code", it) } }.toString().encodeToByteArray()
        return signed(api, path, body, commonHeaders(), trace) { device, headers ->
            val attempt = recovery?.begin(device, input)
            val response = exchange(api + path, headers, body, trace)
            // 解析异常常带回包原文。只将已知错误和安全的关联编号交给问题记录。
            try {
                val json = Json.parseToJsonElement(response.body).jsonObject
                trace.inspect(json)
                if (response.status !in 200..299 || "error" in json) {
                    val failure = parseError(json)
                    val refusal = (json["error"] as? JsonObject)?.get("code") as? JsonPrimitive
                    if (response.status in 200..499 && refusal?.isString == true && refusal.content.isNotBlank()) {
                        attempt?.rejected(failure.error)
                    }
                    throw failure
                }
                val code = (json["code"] ?: json["recoveryCode"]) as? JsonPrimitive
                require(code != null && code.isString && code.content.isNotBlank())
                val result = read(json, code.content)
                try { attempt?.succeeded(code.content) } catch (_: Exception) {
                    app.resound.diagnostics.FailureNotes.note("official/recovery-save")
                }
                result
            } catch (e: OfficialException) { throw e }
            catch (_: Exception) { throw OfficialException(OfficialError.Unknown) }
        }
    }

    /** 取服务端图片资源（不签名），超过 [limit] 字节或状态不是 2xx 都算失败 */
    internal suspend fun bytes(api: String, path: String, trace: OfficialResponseTrace, limit: Int = 1024 * 1024): ByteArray = try {
        transport.consume(api + path, emptyList(), null) { status, _, ref, channel ->
            trace.received(ref)
            var out = ByteArray(0)
            val buffer = ByteArray(8 * 1024)
            while (!channel.isClosedForRead) {
                val n = channel.readAvailable(buffer, 0, buffer.size)
                if (n > 0) out += buffer.copyOf(n)
                if (out.size > limit) throw OfficialException(OfficialError.Network)
            }
            if (status !in 200..299) {
                runCatching { Json.parseToJsonElement(out.decodeToString()) as? JsonObject }.getOrNull()?.let(trace::inspect)
                throw OfficialException(OfficialError.Network)
            }
            out
        }
    } catch (e: CancellationException) { throw e }
    catch (e: OfficialException) { throw e }
    catch (_: Exception) { throw OfficialException(OfficialError.Network) }

    internal suspend fun <T> chat(api: String, payload: JsonObject, revision: String, purpose: OfficialPurpose, trace: OfficialResponseTrace,
                                  read: suspend (Int, String?, ByteReadChannel) -> T): T {
        val path = "/v1/chat/completions"
        val body = payload.toString().encodeToByteArray()
        val strategy = currentCoroutineContext()[OfficialStrategyTrace] ?: OfficialStrategyTrace(purpose.wire)
        val extra = listOf(PROCESSORS_HEADER to revision, "X-TS-Strategy" to strategy.value)
        return signed(api, path, body, extra, trace) { _, headers ->
            transport.consume(api + path, headers, body) { status, type, ref, source ->
                trace.received(ref)
                read(status, type, source)
            }
        }
    }

    internal suspend fun postAudio(api: String, path: String, body: ByteArray, revision: String, run: LedgerRun, trace: OfficialResponseTrace,
                                   checkAllowed: () -> Unit): JsonElement =
        signed(api, path, body, listOf(PROCESSORS_HEADER to revision, "X-TS-Run" to run.wire().toString()), trace) { _, headers ->
            checkAllowed()
            send(api + path, headers, body, trace, audioTransport)
        }

    suspend fun linkTicket(api: String, using: OfficialTransport = transport): String {
        val path = "/v1/link/ticket"
        val body = buildJsonObject {}.toString().encodeToByteArray()
        val trace = OfficialResponseTrace()
        return signed(api, path, body, commonHeaders(), trace) { _, headers -> send(api + path, headers, body, trace, using) }.toString()
    }

    suspend fun clawAccess(api: String, using: OfficialTransport = transport): String {
        val path = "/v1/claw/access"
        val body = buildJsonObject {}.toString().encodeToByteArray()
        val trace = OfficialResponseTrace()
        return signed(api, path, body, commonHeaders(), trace) { _, headers -> send(api + path, headers, body, trace, using) }.toString()
    }

    /** 反馈只需设备签名。保留 HTTP 状态供客户端区分限流和请求过大。 */
    suspend fun feedback(api: String, path: String, payload: String?): OfficialResponse {
        require(if (payload == null) path.matches(Regex("/v1/feedback[?]since=[0-9]+"))
            else path == "/v1/feedback" || path.matches(Regex("/v1/feedback/FB-[A-Za-z0-9_-]+/(messages|delete)")))
        val body = payload?.encodeToByteArray()
        val trace = OfficialResponseTrace()
        return signed(api, path, body, emptyList(), trace) { _, headers ->
            val response = exchange(api + path, headers, body, trace)
            if (response.status !in 200..299) {
                val failure = runCatching { parseError(Json.parseToJsonElement(response.body).jsonObject) }.getOrNull()
                if (failure?.error == OfficialError.ClockSkew) throw failure
            }
            response
        }
    }

    /** 策略清单和模块须保留 HTTP 解码后的原始字节，沿用设备签名、校时与 nonce。 */
    suspend fun strategy(http: HttpClient, api: String, path: String, etag: String? = null,
                         payload: ByteArray? = null): StrategyResponse {
        require(path == "/v1/strategy/manifest" || path == "/v1/strategy/outcomes" ||
            path.matches(Regex("/v1/strategy/modules/[a-z_]+/[A-Za-z0-9][A-Za-z0-9._-]{0,95}")))
        val limit = if (path == "/v1/strategy/manifest") 128 * 1024 else 65536
        // 策略请求不进「联系客服」的最近问题，错误编号不需要留
        return signed(api, path, payload, etag?.let { listOf(HttpHeaders.IfNoneMatch to it) }.orEmpty(), OfficialResponseTrace()) { _, headers ->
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
                                   trace: OfficialResponseTrace,
                                   send: suspend (String, List<Pair<String, String>>) -> T): T {
        val before = removal.value
        val device = device(api, trace)
        val rawPath = api.substringAfter("://").substringAfter('/', "").let { if (it.isEmpty()) path else "/$it$path" }
        suspend fun attempt(): T {
            trace.received(null)
            val time = now() + offset.value
            val nonce = identity.nonce()
            val bytes = officialSigningBytes(if (body == null) "GET" else "POST", rawPath, time, nonce,
                body ?: byteArrayOf(), identity::sha256)
            // 密钥读得到却签不了名，同样要让界面给出找回入口
            val signature = try { device.sign(bytes) } catch (e: OfficialException) {
                if (e.error.identityProblem) issue.value = e.error
                throw e
            }
            val headers = extra + listOf("X-TS-Device" to device.id, "X-TS-Time" to time.toString(),
                "X-TS-Nonce" to nonce, "X-TS-Signature" to signature)
            return try { send(device.id, headers) } catch (e: OfficialException) {
                if (e.error == OfficialError.WalletMoved) recovery?.moved(device.id)
                if (e.error == OfficialError.DeviceRemoved) markRemoved(before, device.id)
                throw e
            }
        }
        return try { attempt() } catch (e: OfficialException) {
            if (e.error != OfficialError.ClockSkew || e.serverTime == null) throw e
            offset.value = e.serverTime - now()
            attempt()
        }
    }
}

data class StrategyResponse(val status: Int, val bytes: ByteArray, val etag: String? = null, val signature: String? = null)
