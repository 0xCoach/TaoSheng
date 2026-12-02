package app.resound.net

/** 只携带分类，服务商错误码和响应正文不离开网络层。 */
enum class ServiceErrorKind { Auth, Quota, RateLimit, Model, Network, Timeout, Other }

internal fun serviceErrorKind(status: Int, raw: String = ""): ServiceErrorKind? {
    val json = runCatching { Obj(raw) }.getOrNull()
    val error = json?.optJSONObject("error")
    val codes = listOfNotNull(error?.optString("code"), error?.optString("type"),
        json?.optString("code"), json?.optString("type")).map { it.lowercase() }
    return when {
        status == 402 || codes.any { it in setOf("insufficient_quota", "quota_exceeded", "quotaexceeded",
            "insufficient_balance", "insufficientbalance", "balance_not_enough", "billing_hard_limit_reached",
            "accountarrearage", "arrearage", "allocationquota.freetieronly", "1308", "1113") } ||
            (status == 429 && rateLimitReason(raw).first == NetLlmError.Quota) -> ServiceErrorKind.Quota
        status == 404 || codes.any { it in setOf("model_not_found", "modelnotfound", "invalid_model",
            "invalidmodel", "invalidmodel.notfound", "invalidendpointormodel.notfound", "model_not_available") } ->
            ServiceErrorKind.Model
        status in setOf(401, 403) || codes.any { it in setOf("invalid_api_key", "invalidapikey", "authentication_error") } ->
            ServiceErrorKind.Auth
        status == 429 || codes.any { it.startsWith("throttling") || it == "rate_limit_exceeded" } -> ServiceErrorKind.RateLimit
        status == 408 || status == 504 -> ServiceErrorKind.Timeout
        else -> null
    }
}
