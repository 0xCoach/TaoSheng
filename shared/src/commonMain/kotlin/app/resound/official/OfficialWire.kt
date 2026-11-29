package app.resound.official

import kotlinx.serialization.json.*

internal fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
private fun JsonObject.optional(key: String) = get(key)?.jsonPrimitive?.contentOrNull
private fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.long
internal fun JsonObject.rows(key: String) = getValue(key).jsonArray.map { it.jsonObject }
private fun feature(value: String?) = OfficialFeature.entries.find { it.wire == value }
private fun <T> JsonObject.features(parse: (JsonPrimitive) -> T) = entries.mapNotNull { (key, value) ->
    feature(key)?.let { it to parse(value.jsonPrimitive) }
}.toMap()

internal fun JsonObject.notices() = rows("notices").map {
    Notice(it.text("id"), it.text("text"), it["effectiveAt"]?.jsonPrimitive?.longOrNull,
        title = it.optional("title").orEmpty(), important = it.optional("level") == "important",
        endsAt = it["endsAt"]?.jsonPrimitive?.longOrNull, audience = it.optional("audience") ?: "all")
}

internal fun parseCatalog(o: JsonObject) = Catalog(
    o.rows("products").map {
        Product(it.text("id"), it.number("priceFen"), it.getValue("credits").jsonPrimitive.int,
            it.getValue("bonusCredits").jsonPrimitive.int, it.optional("badge"))
    },
    o.getValue("payments").jsonArray.mapNotNull { p -> PaymentKind.entries.find { it.wire == p.jsonPrimitive.content } }.toSet(),
    o.getValue("minutesPerCredit").jsonObject.features { it.int }, o.optional("pricingUrl"), o.notices(),
    o.getValue("trialCredits").jsonPrimitive.int,
)

internal fun parseWallet(o: JsonObject, previous: Wallet? = null): Wallet {
    val w = o["wallet"]?.jsonObject ?: o
    val entitlements = "trialTokensRemaining" in w
    if (entitlements) require(w.text("allowanceUnit") == "millicredit")
    return Wallet(
        w.number(if (entitlements) "trialTokensRemaining" else "trialMillicredits"),
        w.number(if (entitlements) "paidTokensRemaining" else "paidMillicredits"), null, w.number("revision"),
        w.optional("processorsRevision"),
        w["trialClaimed"]?.jsonPrimitive?.boolean ?: previous?.trialClaimed ?: false,
        w["hasRecoveryCode"]?.jsonPrimitive?.boolean ?: previous?.hasRecoveryCode ?: false,
    )
}

/** 传入完整 JSON 或单条 SSE data 行，用途与接收时间由调用方提供。 */
fun parseOfficialCharge(data: String, feature: OfficialFeature, at: Long, previous: Wallet? = null): CreditCharge? {
    val payload = data.removePrefix("data:").trim()
    if (payload == "[DONE]" || payload.isEmpty()) return null
    val charge = Json.parseToJsonElement(payload).jsonObject["taoecho_credit_charge"]?.jsonObject ?: return null
    val sources = charge.getValue("sources").jsonObject
    val charged = charge.number("chargedMillicredits")
    val trial = sources.number("trial")
    val paid = sources.number("creditPack")
    val subscription = sources.number("subscription")
    require(trial in 0..charged && paid in 0..charged - trial && subscription == charged - trial - paid)
    return CreditCharge(charge.text("requestId"), feature, charged, trial, paid, at,
        parseWallet(charge.getValue("entitlements").jsonObject, previous))
}

internal fun parseLedger(o: JsonObject) = o.rows("entries").map {
    LedgerEntry(it.optional("id") ?: it.text("sequence"), it["at"]?.jsonPrimitive?.long ?: it.number("createdAt"),
        if (it.text("kind") == "chat") LedgerKind.Charge else LedgerKind.entries.first { kind -> kind.name.equals(it.text("kind"), true) },
        it["deltaMillicredits"]?.jsonPrimitive?.long ?: (it.number("trialDelta") + it.number("paidDelta")),
        feature(it.optional("feature")), it.optional("note").orEmpty())
}
internal fun parseUsage(rows: List<JsonObject>) = rows.map {
    DailyUsage(it.text("date"), it.getValue("byFeature").jsonObject.features { value -> value.long })
}
internal fun parseProcessors(o: JsonObject) = Processors(o.text("revision"), o.rows("processors").map {
    // 服务端对外不再公开名称和链接，缺省为空
    Processor(it.optional("name").orEmpty(), it.text("role"), it.text("country"), it.optional("privacyUrl").orEmpty())
}, o.text("trainingUse"))
internal fun parseOrder(o: JsonObject) = Order(o.text("id"), o.text("productId"),
    PaymentKind.entries.first { it.wire == o.text("kind") }, o.number("priceFen"),
    OrderState.entries.first { it.name.equals(o.text("state"), true) })

internal fun parseError(response: JsonObject): OfficialException {
    val error = response["error"]?.jsonObject
    return OfficialException(OfficialError.fromWire(error?.optional("code")),
        (response["serverTime"] ?: error?.get("serverTime"))?.jsonPrimitive?.longOrNull)
}
