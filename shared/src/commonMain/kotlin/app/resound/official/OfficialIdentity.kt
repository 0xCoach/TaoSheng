package app.resound.official

import kotlinx.serialization.json.*

/** 设备号和签名句柄必须来自同一次读取，不能在签名时再按当前别名查找。 */
class OfficialDevice(val id: String, val sign: suspend (ByteArray) -> String)

interface OfficialIdentity {
    val registered: Boolean
    val recovery: RecoveryStore? get() = null
    suspend fun resolve(registrar: OfficialRegistrar, startNew: Boolean): OfficialDevice
    fun nonce(): String
    fun sha256(bytes: ByteArray): ByteArray
}

fun officialResumeBytes(challenge: String, pendingChallenge: String?): ByteArray =
    "app.resound:official:resume:v1\n$challenge\n${pendingChallenge.orEmpty()}".encodeToByteArray()

/** 公开路由。只有明确作废才能返回 null，其余失败一律向上传递。 */
class OfficialRegistrar internal constructor(
    private val post: suspend (String, JsonObject) -> OfficialResponse,
    private val trace: OfficialResponseTrace,
    val onArchived: () -> Unit,
    /** 仅当本机仍持有已被服务端移除的设备身份时，确认后归档。 */
    val replacedDeviceId: String? = null,
) {
    private fun JsonObject.stringField(name: String): String =
        (get(name) as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
            ?: throw OfficialException(OfficialError.Unknown)

    private suspend fun call(path: String, body: JsonObject): JsonObject? {
        val response = post(path, body)
        val json = try { Json.parseToJsonElement(response.body).jsonObject }
        catch (_: Exception) { throw OfficialException(OfficialError.Unknown) }
        trace.inspect(json)
        if (response.status !in 200..299 || "error" in json) {
            val failure = parseError(json)
            if (path == "devices/resume" && response.status == 409 && failure.error == OfficialError.WalletMoved) return null
            throw failure
        }
        if (path == "devices/resume" && response.status != 200) throw OfficialException(OfficialError.Unknown)
        return json
    }

    suspend fun challenge(): String = call("challenges", buildJsonObject {})!!.stringField("challenge")

    suspend fun register(body: JsonObject): String = call("devices/register", body)!!.stringField("deviceId")

    suspend fun resume(publicKey: String, pendingChallenge: String?, sign: suspend (ByteArray) -> String): String? {
        val fresh = challenge()
        val signature = sign(officialResumeBytes(fresh, pendingChallenge))
        val json = call("devices/resume", buildJsonObject {
            put("publicKey", publicKey)
            put("challenge", fresh)
            pendingChallenge?.let { put("pendingChallenge", it) }
            put("signature", signature)
        }) ?: return null
        return when (json.stringField("status")) {
            "found" -> json.stringField("deviceId")
            "not_found" -> if ("deviceId" !in json) null else throw OfficialException(OfficialError.Unknown)
            else -> throw OfficialException(OfficialError.Unknown)
        }
    }
}
