package app.resound.official

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

private val supportIdPattern = Regex("TS-[0-9A-Z]{4}-[0-9A-Z]{4}")
private val refPattern = Regex("E-[0-9A-Z]{8}")

fun validSupportId(value: String?): String? = value?.takeIf(supportIdPattern::matches)
fun validOfficialRef(value: String?): String? = value?.takeIf(refPattern::matches)

enum class OfficialOperation {
    Digest, Ask, Asr, Review, Skill, Draft, Topic, Todo, Things, Wallet, Trial, Redeem, Recovery, Order, Catalog, Processors, Asset, Binding, Store, Other;

    internal companion object {
        fun forPath(path: String): OfficialOperation = when (path.substringBefore('?').substringBefore('/')) {
            "wallet", "usage" -> Wallet
            "trial" -> Trial
            "redeem" -> Redeem
            "recovery" -> Recovery
            "orders" -> Order
            "catalog" -> Catalog
            "processors" -> Processors
            "bind" -> Binding
            "store" -> Store
            else -> Other
        }
    }
}

internal const val REF_HEADER = "X-TS-Ref"

/** 一次调用独享。遇到签名时间重试时，以最后一次回包为准。 */
internal class OfficialResponseTrace {
    private var headerRef: String? = null
    private var bodyRef: String? = null
    private var chargeRef: String? = null
    val ref get() = bodyRef ?: chargeRef ?: headerRef

    fun received(header: String?) {
        headerRef = validOfficialRef(header)
        bodyRef = null
        chargeRef = null
    }

    fun inspect(json: JsonObject) {
        val error = json["error"] as? JsonObject
        bodyRef = json.readRef() ?: error?.readRef() ?: bodyRef
        chargeRef = (json["taoecho_credit_charge"] as? JsonObject)?.readRef() ?: chargeRef
    }

    private fun JsonObject.readRef() = validOfficialRef((get("ref") as? JsonPrimitive)?.contentOrNull)
}
