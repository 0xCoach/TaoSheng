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
        Product(it.text("id"), it.number("priceFen"), it["credits"]?.jsonPrimitive?.intOrNull ?: 0,
            it["bonusCredits"]?.jsonPrimitive?.intOrNull ?: 0, it.optional("badge"),
            kind = ProductKind.entries.find { k -> k.wire == it.optional("kind") } ?: ProductKind.Pack,
            tier = it.optional("tier")?.takeIf { t -> t.isNotBlank() }?.let(::MemberTier),
            periods = it["periods"]?.jsonPrimitive?.intOrNull ?: 0,
            creditsPerPeriod = it["creditsPerPeriod"]?.jsonPrimitive?.intOrNull ?: 0,
            name = it.optional("name").orEmpty(), featured = it["featured"]?.jsonPrimitive?.booleanOrNull ?: false,
            tierName = it.optional("tierName"), tierRank = it["tierRank"]?.jsonPrimitive?.intOrNull ?: 0,
            periodLabel = it.optional("periodLabel"), periodDays = it["periodDays"]?.jsonPrimitive?.intOrNull ?: 0,
            usageLine = it.optional("usageLine")?.takeIf { line -> line.isNotBlank() },
            usageRow = it.optional("usageRow")?.takeIf { line -> line.isNotBlank() })
    },
    o.getValue("payments").jsonArray.mapNotNull { p -> PaymentKind.entries.find { it.wire == p.jsonPrimitive.content } }.toSet(),
    o.getValue("minutesPerCredit").jsonObject.features { it.int }, o.optional("pricingUrl"), o.notices(),
    o.getValue("trialCredits").jsonPrimitive.int,
    (o["storefront"] as? JsonObject)?.let(::parseStorefront),
)

internal fun parseStorefront(s: JsonObject): Storefront {
    val r = s["reminders"] as? JsonObject
    fun t(o: JsonObject?, key: String) = o?.optional(key).orEmpty()
    return Storefront(t(s, "planTitle"), t(s, "packTitle"), t(s, "planNote"), t(s, "packNote"), t(s, "refundNote"), t(s, "upgradeNote"),
        (s["periodLabels"] as? JsonObject).orEmpty().mapNotNull { (k, v) -> k.toIntOrNull()?.let { it to v.jsonPrimitive.content } }.toMap(),
        s["monthlyEquivalent"]?.jsonPrimitive?.booleanOrNull ?: false, t(r, "periodLowText"), t(r, "expiringSoonText"),
        parseDisplay(s["display"] as? JsonObject), parseCommunity(s["community"] as? JsonObject),
        s.optional("redeemLabel")?.takeIf { it.isNotBlank() }, s.optional("usageNote")?.takeIf { it.isNotBlank() },
        (s["digestMinutesPerCredit"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it > 0 }, minutesLine(s, "balanceLine"),
        (s["rules"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) },
        parsePurchase(s["purchase"] as? JsonObject))
}

/** 没下发按小程序；网址不合规或去处不认识，就不显示购买 */
private fun parsePurchase(o: JsonObject?): StorePurchase = when (o?.optional("target")) {
    null, "miniProgram" -> StorePurchase.MiniProgram
    "web" -> o.optional("url")?.takeIf(::isWebLink)?.let { url -> StorePurchase.Web(url, o.optional("note")?.takeIf { it.isNotBlank() }) } ?: StorePurchase.None
    else -> StorePurchase.None
}

/** 只打开 https 网页，别的协议当作没配 */
private fun isWebLink(value: String) = value.startsWith("https://") && value.length > 8 && value.none(Char::isWhitespace)

/** 没有 {minutes} 的句子填不进数字，当作没配 */
private fun minutesLine(o: JsonObject, key: String) = o.optional(key)?.takeIf { "{minutes}" in it }

internal fun parseEstimate(o: JsonObject) = (o["minutesPerCredit"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it > 0 }
    ?.let { UsageEstimate(it, minutesLine(o, "line")) }

private fun parseDisplay(d: JsonObject?): StoreDisplay {
    if (d == null) return StoreDisplay()
    fun flag(key: String) = d[key]?.jsonPrimitive?.booleanOrNull ?: true
    return StoreDisplay(flag("showPrices"), flag("showBadges"), flag("showPeriods"), flag("showPurchase"))
}

internal fun parseCommunity(o: JsonObject?): Community? {
    if (o == null || o["enabled"]?.jsonPrimitive?.booleanOrNull != true) return null
    fun t(key: String) = o.optional(key).orEmpty()
    val path = o.optional("imageUrl")?.takeIf { ASSET_PATH.matches(it) }
    return Community(o["collapsed"]?.jsonPrimitive?.booleanOrNull ?: true, o["hideForMembers"]?.jsonPrimitive?.booleanOrNull ?: true,
        t("rowTitle"), t("body"), t("accountName"), t("keyword"), t("scanHint"), path)
}

/** 服务端图片资源路径：/v1/assets/ 加 32 位十六进制 */
internal val ASSET_PATH = Regex("/v1/assets/[0-9a-f]{32}")

internal fun parseWallet(o: JsonObject, previous: Wallet? = null, previousFeatures: Set<String> = previous?.features.orEmpty()): Wallet {
    val w = o["wallet"]?.jsonObject ?: o
    val entitlements = "trialTokensRemaining" in w
    val membership = parseMembership(w)
    if (entitlements) require(w.text("allowanceUnit") == "millicredit")
    return Wallet(
        w.number(if (entitlements) "trialTokensRemaining" else "trialMillicredits"),
        w.number(if (entitlements) "paidTokensRemaining" else "paidMillicredits"), membership?.periodLeftMillicredits, w.number("revision"),
        w.optional("processorsRevision"),
        w["trialClaimed"]?.jsonPrimitive?.boolean ?: previous?.trialClaimed ?: false,
        w["hasRecoveryCode"]?.jsonPrimitive?.boolean ?: previous?.hasRecoveryCode ?: false,
        membership,
        validSupportId((w["supportId"] as? JsonPrimitive)?.contentOrNull) ?: previous?.supportId,
        (w["features"] as? JsonArray)?.mapNotNull {
            (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
        }?.toSet() ?: previousFeatures,
        w["trialExpiresAt"]?.jsonPrimitive?.longOrNull ?: previous?.trialExpiresAt ?: 0L,
    )
}

/** 会员字段（M10）；没开会员或旧服务端时返回 null */
internal fun parseMembership(w: JsonObject): Membership? {
    if (w["subscriptionActive"]?.jsonPrimitive?.booleanOrNull != true) return null
    val tier = w.optional("subscriptionTier")?.takeIf { it.isNotBlank() }?.let(::MemberTier) ?: return null
    fun long(key: String) = w[key]?.jsonPrimitive?.longOrNull ?: 0L
    val total = long("subscriptionPeriodTotal")
    val left = w["subscriptionMillicredits"]?.jsonPrimitive?.longOrNull ?: long("subscriptionTokensRemaining")
    return Membership(tier, w.optional("subscriptionTierName") ?: tier.wire, long("subscriptionPeriodStartedAt"), long("subscriptionPeriodResetsAt"),
        w["subscriptionPeriodUsed"]?.jsonPrimitive?.longOrNull ?: (total - left).coerceAtLeast(0), total, long("subscriptionExpiresAt"),
        (w["subscriptionQueue"] as? JsonArray).orEmpty().mapNotNull { q ->
            val o = q.jsonObject
            o.optional("tier")?.takeIf { it.isNotBlank() }?.let(::MemberTier)?.let { QueuedMembership(it, o.number("startsAt"), o.number("endsAt"), o.optional("tierName") ?: it.wire) }
        },
        (w["reminders"] as? JsonArray).orEmpty().mapNotNull { r -> MemberReminder.entries.find { it.wire == r.jsonPrimitive.contentOrNull } }.toSet())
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
        if (it.text("kind") == "chat") LedgerKind.Charge else LedgerKind.entries.firstOrNull { kind -> kind.name.equals(it.text("kind"), true) } ?: LedgerKind.Adjust,
        it["deltaMillicredits"]?.jsonPrimitive?.long ?: (it.number("trialDelta") + it.number("paidDelta") +
            (it["subscriptionDelta"]?.jsonPrimitive?.longOrNull ?: 0L)),
        OfficialPurpose.fromWire(it.optional("feature"))?.group, it.optional("note").orEmpty(),
        CreditSource.entries.find { s -> s.wire == it.optional("source") },
        it.optional("tier")?.takeIf { t -> t.isNotBlank() }?.let(::MemberTier), it["periods"]?.jsonPrimitive?.intOrNull ?: 0)
}

private fun ledgerAmount(o: JsonObject): LedgerAmount {
    val sources = o.getValue("sources").jsonObject
    return LedgerAmount(o.number("deltaMillicredits"),
        CreditSource.entries.associateWith { sources[it.wire]?.jsonPrimitive?.longOrNull ?: 0L }.filterValues { it != 0L },
        o["unfinished"]?.jsonPrimitive?.intOrNull ?: 0)
}

internal fun parseLedgerDays(o: JsonObject, names: RunNameStore? = null) = LedgerPage(o.rows("days").map { day ->
    LedgerDay(day.text("date"), day.number("usedMillicredits"), mergeUsage(day.rows("usage").map {
        val custom = it.optional("name") == LedgerRun.CUSTOM_SKILL
        val local = it.optional("runId")?.takeIf { custom }?.let { id -> runCatching { names?.lookup(id) }.getOrNull() }
        val times = it.getValue("times").jsonObject
        LedgerUsage(LedgerCategory.entries.find { c -> c.wire == it.text("category") } ?: LedgerCategory.Other, local ?: it.text("title"), custom,
            ledgerAmount(it), RunTrigger.entries.associateWith { t -> times[t.wire]?.jsonPrimitive?.intOrNull ?: 0 }.filterValues { n -> n > 0 },
            it.number("lastAt"), it["unfinishedAt"]?.jsonPrimitive?.longOrNull)
    }), day.rows("credits").map {
        LedgerCredit(it.text("id"), it.number("at"), LedgerKind.entries.firstOrNull { k -> k.name.equals(it.text("kind"), true) } ?: LedgerKind.Adjust,
            it.text("title"), ledgerAmount(it), it.optional("tier")?.takeIf { t -> t.isNotBlank() }?.let(::MemberTier),
            it["periods"]?.jsonPrimitive?.intOrNull ?: 0)
    })
}, o.optional("next"))

/** 服务端不知道自定义技能叫什么，按次给；换成本机的名字后，同名的并成一行。 */
private fun mergeUsage(rows: List<LedgerUsage>) = rows.groupBy { Triple(it.category, it.custom, it.title) }.values.map { same ->
    same.reduce { a, b ->
        fun <K> add(x: Map<K, Long>, y: Map<K, Long>) = (x.keys + y.keys).associateWith { (x[it] ?: 0) + (y[it] ?: 0) }
        a.copy(charge = LedgerAmount(a.charge.deltaMillicredits + b.charge.deltaMillicredits, add(a.charge.sources, b.charge.sources),
            a.charge.unfinished + b.charge.unfinished),
            times = RunTrigger.entries.associateWith { (a.times[it] ?: 0) + (b.times[it] ?: 0) }.filterValues { it > 0 },
            lastAt = maxOf(a.lastAt, b.lastAt), unfinishedAt = listOfNotNull(a.unfinishedAt, b.unfinishedAt).maxOrNull())
    }
}.sortedBy { it.charge.deltaMillicredits }

internal fun parseUsage(rows: List<JsonObject>) = rows.map {
    val totals = mutableMapOf<OfficialFeature, Long>()
    for ((wire, amount) in it.getValue("byFeature").jsonObject) {
        val group = OfficialPurpose.fromWire(wire)?.group ?: continue
        totals[group] = totals.getOrElse(group) { 0L } + amount.jsonPrimitive.long
    }
    DailyUsage(it.text("date"), totals)
}
internal fun parseProcessors(o: JsonObject) = Processors(o.text("revision"), o.rows("processors").map {
    // 服务端对外不再公开名称和链接，缺省为空
    Processor(it.optional("name").orEmpty(), it.text("role"), it.text("country"), it.optional("privacyUrl").orEmpty())
}, o.text("trainingUse"))
internal fun parseOrder(o: JsonObject) = Order(o.optional("id") ?: o.text("orderId"), o.text("productId"),
    PaymentKind.entries.first { it.wire == (o.optional("kind") ?: o.text("channel")) }, o.number("priceFen"),
    OrderState.entries.first { it.name.equals(o.text("state"), true) },
    (o["payParams"] as? JsonObject).orEmpty().mapValues { (_, v) -> v.jsonPrimitive.content })

internal fun parseError(response: JsonObject): OfficialException {
    val error = response["error"] as? JsonObject
    return OfficialException(OfficialError.fromWire(error?.optional("code")),
        (response["serverTime"] ?: error?.get("serverTime"))?.jsonPrimitive?.longOrNull)
}
