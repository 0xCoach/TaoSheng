package app.resound.digest

import app.resound.net.Obj

/** 服务没给出结果时，把它实际说的话翻成用户看得懂的原因。
 * 只用于界面显示：回复里可能有原话，不进异常 message、运行记录和问题反馈。 */
object ServiceReply {
    private const val EXCERPT = 120
    /** 报错都很短；长文字多半是模型写的内容，不拿它猜原因 */
    private const val SHORT = 400
    private val SPACES = Regex("\\s+")
    private val SECRET = Regex("[A-Za-z0-9_\\-]{20,}")
    private val CODE = Regex("[A-Za-z_]+")
    private val CAUSES = listOf(
        "余额或额度不足" to listOf("余额", "欠费", "充值", "额度", "insufficient", "quota", "arrear", "billing", "credit"),
        "密钥不对或已失效" to listOf("api key", "apikey", "api_key", "密钥", "令牌", "unauthorized", "invalid token"),
        "模型名不对，或这个密钥没开通它" to listOf("model not", "model_not", "does not exist", "模型不存在", "模型未", "不支持的模型", "无可用渠道", "no available channel", "无权访问"),
        "请求太频繁" to listOf("rate limit", "rate_limit", "too many", "频繁", "并发"),
    )

    /** “看起来是余额或额度不足。服务返回：“…””；没有可说的返回 null。 */
    fun explain(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return "服务返回了空内容"
        if (text.startsWith("<")) return "服务返回的是网页，服务地址可能填错了"
        val said = message(text) ?: return null
        val lower = said.lowercase()
        val cause = if (said.length > SHORT) null else CAUSES.firstOrNull { (_, words) -> words.any { it in lower } }?.first
        val quote = said.replace(SPACES, " ").replace(SECRET, "***")
        return (cause?.let { "看起来是$it。" } ?: "") + "服务返回：“${quote.take(EXCERPT)}${if (quote.length > EXCERPT) "…" else ""}”"
    }

    /** 整理请求拿到了回复，但不是整理结果。第一行是结论，第二行是具体原因。 */
    fun notDigest(raw: String): String = when (val why = explain(raw)) {
        null -> "模型返回的整理结果不完整，读不出来"
        else -> "模型没返回整理结果\n$why"
    }

    /** 在已有的结论后面补上服务的原话。 */
    fun withReason(detail: String, raw: String?): String = raw?.let(::explain)?.let { "$detail\n$it" } ?: detail

    /** JSON 只取报错字段；没有报错字段的 JSON 是没写完或写错的结果，不当成服务的话。 */
    private fun message(text: String): String? {
        if (text[0] !in "{[`") return text.takeUnless { CODE.matches(it) }
        val json = runCatching { Obj(text) }.getOrNull() ?: return null
        val error = json.optJSONObject("error")
        return listOf(error?.optString("message"), json.optString("message"), json.optString("msg"),
            json.optString("error").takeIf { error == null }, json.optString("detail"))
            .firstOrNull { !it.isNullOrBlank() && it != "null" }?.trim()
    }
}
