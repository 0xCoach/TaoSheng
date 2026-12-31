package app.resound.envsound

import org.json.JSONException
import org.json.JSONObject

/** 展示时细分已有的宠物和交通标签，不改变历史分类、搜索或导出格式。 */
internal enum class SoundSource { Dog, Cat, Train, Vehicle }

internal data class EventSoundDetails(
    val sound: EventSounds,
    val sources: Set<SoundSource> = emptySet(),
)

internal fun describeEventSounds(
    sound: EventSounds, rows: List<EnvSoundRow>, minTags: Int,
): EventSoundDetails {
    val pets = EnvTag.Pet in sound.tags
    val traffic = EnvTag.Traffic in sound.tags
    if (!pets && !traffic) return EventSoundDetails(sound)
    val counts = IntArray(SoundSource.entries.size)
    for (row in rows) {
        if (row.tags.isEmpty()) continue
        val tags = names<EnvTag>(row.tags)
        val pet = pets && EnvTag.Pet in tags
        val road = traffic && EnvTag.Traffic in tags
        if (!pet && !road) continue
        // 只读 Tiny 已命中的间隙标签。旧模型会保存全部类别分数，不能凭键存在推断物种。
        val scores = try {
            val json = JSONObject(row.scores)
            if (json.optJSONObject("_tiny")?.optInt("version") != 2) continue
            val gap = json.optJSONObject("_gap075") ?: continue
            if (gap.optString("status") != "ready") continue
            gap.optJSONObject("scores") ?: continue
        } catch (_: JSONException) { continue }
        for (source in SoundSource.entries) {
            val allowed = when (source) {
                SoundSource.Dog, SoundSource.Cat -> pet
                SoundSource.Train, SoundSource.Vehicle -> road
            }
            if (!allowed) continue
            val value = (scores.opt(source.name) as? Number)?.toDouble() ?: continue
            if (value > 0.0 && value <= 1.0) counts[source.ordinal]++
        }
    }
    return EventSoundDetails(sound, SoundSource.entries.filterTo(mutableSetOf()) { counts[it.ordinal] >= minTags })
}
