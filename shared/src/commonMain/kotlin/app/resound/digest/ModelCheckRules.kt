package app.resound.digest

import app.resound.net.Obj

/** 检测判定与 JSON 合法性；问问兼容状态和诊断记录留安卓。 */
object ModelCheckRules {
    val rejected = setOf(400, 405, 415, 422)
    fun compatible(type: String, status: Int, truncated: Boolean) = !truncated && (status in rejected || type == "Format")
    fun validJson(content: String) = runCatching { Obj(content) }.isSuccess
    /** 检测只发固定的模拟资料，才能把服务的回复摘给用户看；疑似密钥的长串遮掉。正常整理的回复可能含原话，不能用。 */
    fun replyExcerpt(content: String): String {
        val text = content.trim().replace(SPACES, " ").replace(SECRET, "***")
        return if (text.isEmpty()) "服务返回了空内容" else "服务返回：“${text.take(EXCERPT)}${if (text.length > EXCERPT) "…" else ""}”"
    }
    private const val EXCERPT = 80
    private val SPACES = Regex("\\s+")
    private val SECRET = Regex("[A-Za-z0-9_\\-]{20,}")
    fun fatal(type: String, status: Int, detail: String, human: String): String? = when {
        type == "Auth" -> if (detail != human) detail else "密钥无效或没开通"
        type == "Network" -> detail
        status == 404 -> "找不到这个模型或服务地址，请检查"
        status == 429 -> "请求太频繁或额度已用完"
        status >= 500 -> "大模型服务暂时不可用，请稍后再检测"
        else -> null
    }
}
