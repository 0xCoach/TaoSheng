package app.resound.net

internal fun Obj.tokenUsage(): NetReply {
    val prompt = optLong("prompt_tokens").coerceAtLeast(0)
    val hit = optJSONObject("prompt_tokens_details")?.optLong("cached_tokens", -1)?.takeIf { it >= 0 }
        ?: optLong("prompt_cache_hit_tokens")
    return NetReply("", prompt, optLong("completion_tokens").coerceAtLeast(0), hit.coerceIn(0, prompt))
}
