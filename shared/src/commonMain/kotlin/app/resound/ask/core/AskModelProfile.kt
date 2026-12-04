package app.resound.ask.core

import app.resound.net.Obj
import app.resound.official.StrategyValues
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

enum class AskDelivery { structured, tools }

data class AskModelProfile(
    val delivery: AskDelivery = AskDelivery.structured,
    val understand: Boolean = true,
    val maxSupplementRounds: Int = 3,
    val maxQueriesPerRound: Int = 3,
    val evidenceChars: Int = AskPrefetchCore.MATERIAL_BUDGET,
    val historyTurns: Int = 12,
    val maxItemsPerSource: Int = AskPrefetchCore.WIDE_LIMIT,
    val constrainedOutput: Boolean = false,
) {
    init {
        require(maxSupplementRounds in 0..3 && maxQueriesPerRound in 1..6)
        require(evidenceChars in 1..64000 && historyTurns in 0..12 && maxItemsPerSource in 1..100)
    }

    fun json() = Obj().put("delivery", delivery.name).put("understand", understand)
        .put("maxSupplementRounds", maxSupplementRounds).put("maxQueriesPerRound", maxQueriesPerRound)
        .put("evidenceChars", evidenceChars).put("historyTurns", historyTurns)
        .put("maxItemsPerSource", maxItemsPerSource).put("constrainedOutput", constrainedOutput)

    fun overlay(fields: Obj): AskModelProfile {
        require(fields.keys().all { it in json().keys() })
        fun flag(key: String, fallback: Boolean) = if (fields.has(key)) fields.opt(key) as? Boolean
            ?: throw IllegalArgumentException(key) else fallback
        fun number(key: String, fallback: Int) = if (fields.has(key)) fields.getString(key).toInt() else fallback
        return copy(delivery = AskDelivery.valueOf(fields.optString("delivery", delivery.name)),
            understand = flag("understand", understand), constrainedOutput = flag("constrainedOutput", constrainedOutput),
            maxQueriesPerRound = number("maxQueriesPerRound", maxQueriesPerRound),
            maxSupplementRounds = number("maxSupplementRounds", maxSupplementRounds),
            evidenceChars = number("evidenceChars", evidenceChars), historyTurns = number("historyTurns", historyTurns),
            maxItemsPerSource = number("maxItemsPerSource", maxItemsPerSource))
    }

    fun withStrategy(values: StrategyValues?): AskModelProfile {
        if (values == null) return this
        val fields = Obj()
        when (values.switches["strategy"]?.content) {
            "tools" -> fields.put("delivery","tools").put("understand",true)
            "plan","prefetch" -> fields.put("delivery","structured").put("understand",true)
        }
        for ((key, value) in values.params) {
            fields.put(if (key == "maxToolCalls") "maxQueriesPerRound" else key, value)
        }
        return overlay(fields)
    }

    companion object {
        fun match(table: Obj, provider: String, model: String): AskModelProfile {
            val base = AskModelProfile().overlay(table.getJSONObject("default"))
            val row = table.rows("models").firstOrNull {
                it.getString("provider") == provider && it.getString("model") == model
            }
            return row?.let { base.overlay(it.getJSONObject("profile")) } ?: base
        }
    }
}

/** 只在这次请求携带输出约束，重试普通作答时自动退出。 */
class AskResponseFormat(schema: Obj) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<AskResponseFormat>
    val format = Obj().put("type","json_schema").put("json_schema",Obj().put("name","ask_response")
        .put("strict",true).put("schema",strictResponseSchema(schema)))
}
