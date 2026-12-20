package app.resound.official

import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64

class MiniProgramCode(val mime: String, val bytes: ByteArray)

class BindStart(val bindId: String, val checkCode: String, val expiresAt: Long, val image: MiniProgramCode)

enum class BindingStatus(val wire: String) {
    Pending("pending"), Bound("bound"), Expired("expired"), Cancelled("cancelled"),
}

data class BindStatus(
    val status: BindingStatus,
    val expiresAt: Long?,
    val maskedOpenid: String?,
    val deviceCount: Int?,
    val grantedCredits: Int?,
    /** 没绑定时，这台手机首次绑定能领的点数；不送时为 null */
    val giftCredits: Int? = null,
)

sealed interface BindingState {
    data object Idle : BindingState
    /** 恢复进程后只保留绑定编号和到期时刻。 */
    class Waiting(val bindId: String, val checkCode: String?, val expiresAt: Long, val image: MiniProgramCode?) : BindingState
    data class Bound(val maskedOpenid: String?, val grantedCredits: Int?) : BindingState
    data object Expired : BindingState
    data class Failed(val message: String) : BindingState
}

class PendingBinding(val bindId: String, val expiresAt: Long)

/** 官方设置中的本机绑定记录。写入完成后才能发布新的状态。 */
interface OfficialBindingStore {
    fun pendingBinding(): PendingBinding?
    fun savePendingBinding(binding: PendingBinding?)
    fun removedDevice(): String?
    fun saveRemovedDevice(id: String?)
}

internal fun JsonObject.miniProgramCode(): MiniProgramCode {
    val mime = text("mime")
    require(mime == "image/png" || mime == "image/jpeg")
    val bytes = Base64.decode(text("imageBase64"))
    require(bytes.isNotEmpty() && bytes.size <= 1024 * 1024)
    return MiniProgramCode(mime, bytes)
}

internal fun JsonObject.bindStart(): BindStart {
    val id = text("bindId")
    val code = text("checkCode")
    require(id.isNotBlank() && code.length == 4 && code.all { it in '0'..'9' })
    return BindStart(id, code, getValue("expiresAt").jsonPrimitive.long, miniProgramCode())
}

internal fun JsonObject.bindStatus() = BindStatus(
    BindingStatus.entries.first { it.wire == text("status") },
    get("expiresAt")?.jsonPrimitive?.longOrNull,
    get("maskedOpenid")?.jsonPrimitive?.contentOrNull,
    get("deviceCount")?.jsonPrimitive?.intOrNull,
    get("grantedCredits")?.jsonPrimitive?.intOrNull,
    get("giftCredits")?.jsonPrimitive?.intOrNull,
)

fun OfficialError.bindingMessage(): String = when (this) {
    OfficialError.BindCancelled -> "绑定已取消，请重新获取小程序码"
    OfficialError.BindExpired -> "小程序码已过期，请重新获取"
    OfficialError.NotFound, OfficialError.FeatureDisabled -> "绑定暂不可用"
    OfficialError.WechatCodeFailed, OfficialError.WechatCodeTimeout -> "暂时无法获取小程序码，请稍后再试"
    OfficialError.WechatRateLimit -> "请求太频繁，请稍后再试"
    OfficialError.DeviceRemoved -> "这台手机已从微信钱包移除"
    OfficialError.Network -> "网络连接失败，请稍后再试"
    else -> "绑定暂时失败，请稍后再试"
}
