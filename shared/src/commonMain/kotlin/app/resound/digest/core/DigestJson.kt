package app.resound.digest.core

import app.resound.net.NetLlmError
import app.resound.net.NetLlmException
import app.resound.net.Obj
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
private val digestJson = Json { allowTrailingComma = true }

/** 只修包装和标点。只在完整顶层数组后补根对象右括号，不猜缺失的字段或半句话。 */
fun normalizedDigest(content: String): String {
    var text = content.trim().removePrefix("\uFEFF").trimStart()
    if (text.startsWith("```")) {
        text = text.removePrefix("```").trimStart()
        if (text.startsWith("json", ignoreCase = true)) text = text.drop(4).trimStart()
        text = text.removeSuffix("```").trimEnd()
    }
    if (text.endsWith(']')) text += "}"
    val obj = try { digestJson.parseToJsonElement(text) as? JsonObject } catch (_: IllegalArgumentException) { null }
    return obj?.toString() ?: throw NetLlmException(NetLlmError.Format)
}

internal fun digestObject(content: String): Obj {
    if (content.trimStart().startsWith('{')) {
        try { return Obj(content) } catch (_: IllegalArgumentException) { /* 尝试修复标点 */ }
    }
    return Obj(normalizedDigest(content))
}
