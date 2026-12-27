package app.resound.transcribe

data class AsrSentence(val startMillis: Long, val endMillis: Long, val text: String, val speakerTag: String?, val originalText: String? = null)
data class AsrResult(val sentences: List<AsrSentence>, val durationMillis: Long, val logId: String?,
    val inputTokens: Long? = null, val outputTokens: Long? = null, val customCapability: CustomCapability? = null)
enum class AsrError(val human: String, val retryable: Boolean = false) {
    Speakers("说话人分段失败，请重新下载分段模型或在人物与声纹中关闭多人分段"),
    ModelMissing("请在转写设置中下载所需的本地模型"), LocalEngine("本机识别失败，可改用 CPU 识别或重新下载模型"), Auth("密钥无效或未开通"), Network("网络连接失败，等待重试", true), Timeout("转写超时，等待重试", true),
    Server("服务暂时不可用，等待重试", true), Protocol("识别响应不完整或格式异常"), Audio("录音文件不可读取或解码失败"),
    Interrupted("任务中断，等待重试", true), Storage("本地存储失败，等待重试", true)
}
/** 仅使用固定文案，禁止将 Throwable、服务端消息或请求对象作为 cause/日志保存。 */
class AsrException(val type: AsrError, val logId: String? = null, val detail: String = type.human, val concurrencyLimited: Boolean = false,
    val status: Int? = null, val diagnosis: app.resound.net.ServiceErrorKind? = null,
    /** 连接没建起来，录音没发出去。 */
    val unsent: Boolean = false) : Exception(detail)
data class DoubaoConfig(
    val url: String = "wss://openspeech.bytedance.com/api/v3/sauc/bigmodel_nostream",
    val resourceId: String = "volc.seedasr.sauc.duration",
    /** 仅测试/特殊接入显式覆盖；默认随时长增长。 */
    val timeoutMillis: Long? = null,
    val paceMillis: Long = 0,
    /** 073 负责人定案默认增量；内部诊断/回退可显式传 false，界面不另加开关。 */
    val incrementalResults: Boolean = true,
) {
    /** #52：火山方舟 Agent Plan 走套餐专属地址（路径多一段 plan/），请求头、资源编号与收发协议不变 */
    fun plan(): DoubaoConfig = copy(url = url.replace("/api/v3/sauc/", "/api/v3/plan/sauc/"))
    // 短段保留原有 90 秒余量；5 分钟段为 480 秒，单请求不超过 Worker 的 10 分钟窗口。
    fun timeoutFor(durationMillis: Long): Long = timeoutMillis
        ?: maxOf(90_000L, 30_000L + durationMillis.coerceAtLeast(0) * 3 / 2)
}
object TranscribePolicy {
    /** 仅自动转写（非手动指定来源、非重转）的豆包正常返回零句后，才需要查自定义配置和凭据。 */
    fun shouldTryCustomFallback(source: TranscribeSource?, manuallySelected: Boolean, result: AsrResult, enabled: Boolean): Boolean {
        if (!enabled || manuallySelected || source != TranscribeSource.Doubao) return false
        return result.sentences.isEmpty()
    }

    /**
     * 豆包、自定义服务出错后是否当场改用本机转写（负责人定：服务返回错误一律本地兜底）。
     * 服务拒绝类（返回错误、鉴权失败）立即改；服务故障、超时第二次起改；断网等网络恢复；手动重转不改。
     */
    fun shouldFallBackToLocal(source: TranscribeSource?, manuallySelected: Boolean, error: AsrError, attempt: Int): Boolean {
        if (manuallySelected || (source != TranscribeSource.Doubao && source != TranscribeSource.Custom)) return false
        return when (error) {
            AsrError.Protocol, AsrError.Auth -> true
            AsrError.Server, AsrError.Timeout -> attempt >= 2
            else -> false
        }
    }

    val ROUND_STOPPERS = setOf(AsrError.Speakers, AsrError.Network, AsrError.Server, AsrError.ModelMissing, AsrError.LocalEngine)
    fun retryAt(type: AsrError, attempts: Int, now: Long): Long? =
        if (type.retryable && attempts < 5) now + (60_000L shl (attempts - 1).coerceIn(0, 4)) else null
    /** 不耗次数的重试没有次数可用来退避，按已经连不上多久拉长间隔（1 到 16 分钟）。 */
    fun retryWhenUnreachableAt(firstFailedAt: Long, now: Long): Long = now + (now - firstFailedAt).coerceIn(60_000L, 960_000L)
    fun safeLogId(value: String?, key: String): String? = value?.takeIf {
        it.matches(Regex("[A-Za-z0-9_-]{1,128}")) &&
            (listOf(key) + key.split('-')).filter { part -> part.isNotEmpty() }.none { part -> it.contains(part, true) }
    }
}
