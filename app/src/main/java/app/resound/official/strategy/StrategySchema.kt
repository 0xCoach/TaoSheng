package app.resound.official.strategy

import app.resound.official.StrategyValues
import kotlinx.serialization.json.*
import java.security.MessageDigest

internal fun ByteArray.sha256() = MessageDigest.getInstance("SHA-256").digest(this)

internal fun bucket(install: String, salt: String) =
    (install + salt).encodeToByteArray().sha256().fold(0) { mod, byte -> (mod * 256 + (byte.toInt() and 255)) % 100 }

internal fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.let {
    require(it.isString)
    it.content
}

private fun JsonPrimitive.integer() = int.also { require(!isString) }
internal val versionPattern = Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,95}")

internal data class Metadata(val version: String, val schema: Int, val minApp: Int, val locale: String, val hash: String) {
    companion object {
        fun parse(obj: JsonObject) = Metadata(obj.string("version"), obj.getValue("schema").jsonPrimitive.integer(),
            obj.getValue("minApp").jsonPrimitive.integer(), obj.string("locale"), obj.string("sha256")).also {
            require(it.version != "builtin" && versionPattern.matches(it.version) && it.minApp >= 0)
            require(it.hash.matches(Regex("[a-f0-9]{64}")))
            require(it.locale.matches(Regex("[a-z]{2,3}(?:-[A-Za-z0-9]{2,8}){0,3}")))
        }
    }
}

internal data class Selection(val group: String, val target: Metadata?)

internal fun select(entry: JsonObject, installation: String): Selection {
    val rollout = entry.getValue("rollout").jsonObject
    val percent = rollout.getValue("percent").jsonPrimitive.integer()
    require(percent in 1..100)
    if (bucket(installation, rollout.string("salt")) < percent) return Selection("rollout", Metadata.parse(entry))
    val fallback = entry.getValue("fallback").takeUnless { it == JsonNull }?.jsonObject?.let(Metadata::parse)
    require(rollout.getValue("fallbackVersion") == (fallback?.let { JsonPrimitive(it.version) } ?: JsonNull))
    return Selection("fallback", fallback)
}

private data class Rule(val prompts: Set<String>, val today: Boolean = false, val params: Map<String, IntRange> = emptyMap())
private val rules = mapOf(
    "voiceprint" to Rule(emptySet()),
    "ask" to Rule(setOf("plan", "answer"), true, mapOf("maxSupplementRounds" to 0..1,
        "maxToolCalls" to 1..6, "historyTurns" to 0..12, "evidenceChars" to 1..64000, "maxItemsPerSource" to 1..100)),
    "digest" to Rule(setOf("digest"), true, mapOf("maxBatchLines" to 1..500, "maxBatchChars" to 1..40000)),
    "merge" to Rule(setOf("merge"), params = mapOf("maxGapMinutes" to 0..60,
        "maxSpanMinutes" to 1..240, "maxMergesPerBatch" to 1..32)),
    "review" to Rule(setOf("review"), true, mapOf("maxEvents" to 1..200)),
    "things" to Rule(setOf("things")), "night_week" to Rule(setOf("night_week"), true),
)
internal val strategyModules = rules.keys
internal const val MODULE_LIMIT = 65536

internal fun validateBody(module: String, meta: Metadata, bytes: ByteArray): StrategyValues {
    require(meta.schema == 1 && bytes.size <= MODULE_LIMIT && bytes.sha256().toHexString() == meta.hash)
    val root = Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)).jsonObject
    require(root.keys == setOf("schema", "version", "prompts", "params", "switches"))
    require(root.getValue("schema").jsonPrimitive.integer() == meta.schema && root.string("version") == meta.version)
    val rule = rules.getValue(module)
    val prompts = root.getValue("prompts").jsonObject.mapValues { (key, value) ->
        require(key in rule.prompts && value.jsonPrimitive.isString)
        value.jsonPrimitive.content.also {
            val literal = if (rule.today) it.replace("{{TODAY}}", "") else it
            require(it.isNotBlank() && "{{" !in literal && "}}" !in literal)
        }
    }
    val params = root.getValue("params").jsonObject.mapValues { (key, value) ->
        value.jsonPrimitive.integer().also { require(it in rule.params.getValue(key)) }
    }
    val switches = root.getValue("switches").jsonObject.mapValues { (key, value) ->
        value.jsonPrimitive.also {
            require(when (module to key) {
                "voiceprint" to "improveOwner" -> !it.isString && it.booleanOrNull != null
                "ask" to "strategy" -> it.isString && it.content in setOf("plan", "prefetch", "tools")
                "digest" to "sampling" -> it.isString && it.content == "deterministic"
                "digest" to "includeContext" -> !it.isString && it.booleanOrNull != null
                else -> false
            })
        }
    }
    return StrategyValues(prompts, params, switches)
}
