package app.resound.envsound

import kotlinx.serialization.json.*

/** Tiny 只展示能还原到录音时间轴的声音。旧版 Tiny 的整段最高分不提供时间依据。 */
fun soundInterval(scores: String, start: Long, end: Long): LongRange? {
    if (end <= start) return null
    if (!scores.contains("\"_tiny\"")) return start until end // 兼容其他分类器
    val tiny = try {
        (Json.parseToJsonElement(scores) as? JsonObject)?.get("_tiny") as? JsonObject
    } catch (_: IllegalArgumentException) { null } ?: return null
    fun number(key: String) = (tiny[key] as? JsonPrimitive)?.intOrNull
    if (number("version") != 2) return null
    val from = number("fromMs") ?: return null
    val to = number("toMs") ?: return null
    if (from < 0 || to <= from || to > end - start) return null
    return (start + from) until (start + to)
}

internal fun EnvSoundRow.labelInterval(): LongRange? =
    if (reportedWrong || tags.isEmpty() && sounds.isEmpty()) null else soundInterval(scores, startAt, endAt)
