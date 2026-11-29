package app.resound.net

import app.resound.digest.LlmPreset
import io.ktor.http.Url

internal fun Obj.tokenUsage(): NetReply {
    val prompt = optLong("prompt_tokens").coerceAtLeast(0)
    val hit = optJSONObject("prompt_tokens_details")?.optLong("cached_tokens", -1)?.takeIf { it >= 0 }
        ?: optLong("prompt_cache_hit_tokens")
    return NetReply("", prompt, optLong("completion_tokens").coerceAtLeast(0), hit.coerceIn(0, prompt))
}

/** 官方代理按实际路由在首条 system 上加标记。自带密钥时，只有支持的百炼直连模型使用文本块。 */
internal fun Arr.markBailianPrefix(preset: LlmPreset) {
    val host = runCatching { Url(preset.baseUrl).host }.getOrNull() ?: return
    val beijing = host == "dashscope.aliyuncs.com" || host.endsWith(".cn-beijing.maas.aliyuncs.com")
    val singapore = host == "dashscope-intl.aliyuncs.com" || host.endsWith(".ap-southeast-1.maas.aliyuncs.com")
    if (!beijing && !singapore || preset.model !in commonModels && !(beijing && preset.model in beijingModels)) return
    val system = optJSONObject(0) ?: return
    val text = system.opt("content") as? String ?: return
    // 不为探针或短前缀创建缓存。实际分词和 1024 token 下限由上游判定。
    if (system.optString("role") != "system" || text.sumOf { if (it.code > 127) 3L else 1L } < 4096) return
    system.put("content", Arr().put(Obj().put("type", "text").put("text", text)
        .put("cache_control", Obj().put("type", "ephemeral"))))
}


// 两个地域均支持 OpenAI 兼容接口的显式文本缓存。qwen4-max 使用独立协议。
private val commonModels = setOf(
    "qwen3.8-max", "qwen3.8-max-0902", "qwen3.7-max", "qwen3.7-max-2026-05-20", "qwen3.7-max-2026-06-08",
    "qwen3.8-2.4t-a95b", "qwen3.8-27b", "qwen3.7-plus", "qwen3.7-plus-2026-05-26", "qwen3.6-plus",
    "qwen3.5-plus", "qwen3.5-plus-2026-04-20", "qwen-plus", "qwen3.8-flash", "qwen3.7-flash",
    "qwen3.7-flash-2026-07-15", "qwen3.6-flash", "qwen3.5-flash", "qwen-flash", "qwen3-coder-flash", "qwen3-vl-plus",
)
private val beijingModels = setOf("qwen-plus-character", "qwen-doc-turbo", "kimi-k2.6", "kimi-k2.5", "kimi-k2.7-code", "glm-5.1")
