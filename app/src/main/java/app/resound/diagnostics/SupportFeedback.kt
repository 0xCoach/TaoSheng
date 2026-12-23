package app.resound.diagnostics

import app.resound.digest.LlmError
import app.resound.digest.LlmException
import app.resound.digest.LlmInputLimitException
import app.resound.digest.LlmProviders
import app.resound.digest.OfficialLlmProvider
import app.resound.net.NetLlmException
import app.resound.official.OfficialError
import app.resound.official.OfficialException
import app.resound.official.OfficialOperation
import app.resound.official.validOfficialRef
import app.resound.official.validSupportId
import app.resound.transcribe.AsrException
import app.resound.transcribe.EndpointKind
import app.resound.transcribe.OpenAiEndpoint
import app.resound.transcribe.TranscribeSource
import java.net.SocketTimeoutException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.random.Random

private const val LOCAL_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
private val localRefPattern = Regex("L-[$LOCAL_ALPHABET]{6}")
private val problemTime = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT)

internal fun localProblemRef() = "L-" + (1..6).map { LOCAL_ALPHABET.random(Random.Default) }.joinToString("")
internal fun validProblemRef(ref: String?) = validOfficialRef(ref) ?: ref?.takeIf(localRefPattern::matches)

internal enum class SupportFeature(val title: String) {
    Review("回顾"), Skill("技能"), Draft("技能生成"), Topic("专题整理"), Todo("手动待办"), Things("寻物"),
    Digest("整理"), Ask("问问"), Asr("转写"), Wallet("额度查询"), Trial("体验点"),
    Redeem("兑换"), Recovery("恢复码"), Order("订单"), Catalog("官方服务信息"),
    Processors("处理方名单"), Asset("官方资源"), Binding("微信绑定"), Store("小程序购买页"), Other("模型调用");

    companion object {
        fun llm(purpose: String) = when (purpose) {
            "整理", "整理（缓存解析）", "重新整理", "合并事件" -> Digest
            "专题整理", "导入纪要" -> Topic
            "手动待办" -> Todo
            "回顾", "夜里周报" -> Review
            "技能", "重做技能" -> Skill
            "技能生成" -> Draft
            "寻物" -> Things
            "问问", "问答", "问答推荐" -> Ask
            else -> Other
        }
        fun official(operation: OfficialOperation) = valueOf(operation.name)
    }
}

internal data class SupportProblem(val at: Long, val feature: SupportFeature, val reason: String, val ref: String?) {
    fun line(zone: ZoneId): String {
        val time = problemTime.withZone(zone).format(Instant.ofEpochMilli(at))
        val number = validProblemRef(ref)?.let { " $it" }.orEmpty()
        return "最近问题$number（$time ${feature.title}失败：$reason）"
    }
}

internal fun supportFailureReason(error: Throwable): String = when (error) {
    is LlmException -> error.type.human
    is NetLlmException -> LlmError.valueOf(error.type.name).human
    is AsrException -> error.type.human
    is LlmInputLimitException -> "模型输入过长"
    is SocketTimeoutException -> "服务超时"
    is OfficialException -> when (error.error) {
        OfficialError.InsufficientCredits -> "额度不够了"
        OfficialError.DailyLimit -> "今天的用量到上限了"
        OfficialError.IdentityLost -> "找不到本机的官方服务密钥，请用恢复码找回或重新开通"
        OfficialError.IdentityUnavailable -> "暂时无法读取或保存本机官方服务身份，请稍后再试"
        OfficialError.WalletMoved -> "额度已经转到另一台手机上了"
        OfficialError.DeviceRemoved -> "这台手机已从微信钱包移除"
        OfficialError.WalletFrozen -> "官方服务暂时无法处理这台手机的请求"
        OfficialError.ProcessorsChanged -> "数据处理方有变化，请重新确认"
        OfficialError.RedeemInvalid -> "兑换码不对或已经用过"
        OfficialError.RedeemLocked -> "兑换码试错太多次"
        OfficialError.TrialUnavailable -> "暂时领不了体验点"
        OfficialError.RecoveryInvalid -> "恢复码不对"
        OfficialError.RecoveryLimit -> "最近转移太频繁"
        OfficialError.OrderInvalid -> "订单有问题，请重新下单"
        OfficialError.UpdateRequired -> "请更新涛声"
        OfficialError.ClockSkew -> "手机时间不准"
        OfficialError.Network -> LlmError.Network.human
        else -> "官方服务暂时不可用"
    }
    is java.io.IOException -> LlmError.Network.human
    else -> "服务处理失败"
}

internal const val NO_OFFICIAL_SUPPORT = "未开通官方服务"

internal fun digestSupportType(providers: LlmProviders?): String {
    val active = providers?.activeId?.value ?: return "未配置"
    if (active == OfficialLlmProvider.ID) return "官方"
    val saved = providers.saved.value.firstOrNull { it.id == active } ?: return "未配置"
    if (OpenAiEndpoint.kind(saved.baseUrl) == EndpointKind.LocalHttp) return "本地"
    if (saved.templateId == "ark") return "豆包"
    return providers.templates.firstOrNull { it.id == saved.templateId }?.name ?: "自定义（OpenAI 兼容）"
}

internal fun transcribeSupportType(source: TranscribeSource?): String = when (source) {
    TranscribeSource.OfficialCloud -> "官方"
    null -> "未配置"
    else -> source.title
}

internal fun supportContactText(
    supportId: String?, version: String, device: String, android: String, digest: String, transcribe: String,
    problems: List<SupportProblem>, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault(),
): String = buildList {
    add(validSupportId(supportId)?.let { "涛声支持编号 $it" } ?: "涛声 · $NO_OFFICIAL_SUPPORT")
    add("版本 $version · $device · Android $android")
    add("整理：$digest · 转写：$transcribe")
    val cutoff = now.minusSeconds(7 * 24 * 60 * 60).toEpochMilli()
    problems.asSequence().filter { it.at in cutoff..now.toEpochMilli() }.sortedByDescending { it.at }
        .take(3).forEach { add(it.line(zone)) }
}.joinToString("\n")
