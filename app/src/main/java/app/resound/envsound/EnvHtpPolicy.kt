package app.resound.envsound

/** 经实测的固定图只接受 10 秒。短片段沿用变长 CPU，不能补静音改变分类。 */
internal object EnvHtpPolicy {
    const val SAMPLES = 160_000
    const val CLASSES = 527

    fun eligible(soc: String, windows: List<IntRange>, threads: Int): Boolean =
        soc == "SM8650" && threads == 1 && windows.isNotEmpty() &&
            windows.all { it.last - it.first + 1 == SAMPLES }

    fun labels(lines: List<String>): List<String> {
        require(lines.size == CLASSES + 1 && lines.first() == "index,mid,display_name")
        val names = lines.drop(1).mapIndexed { index, line ->
            val fields = line.split(',', limit = 3)
            require(fields.size == 3 && fields[0] == index.toString())
            fields[2].removeSurrounding("\"").also { require(it.isNotBlank()) }
        }
        require(names.distinct().size == CLASSES && names.containsAll(EnvSoundRules.storedNames))
        return names
    }

    fun scores(names: List<String>, values: FloatArray): Map<String, Float> {
        require(names.size == CLASSES && values.size == CLASSES)
        require(values.all { it in 0f..1f } && values.any { it > 0f })
        return names.indices.associate { names[it] to values[it] }
    }

    // 整段合并后再判断。可能跳过转写或不进整理时，仍让 CPU 复核整段。
    fun needsReview(scores: Map<String, Float>): Boolean =
        EnvSoundRules.decide(scores, EnvSoundSettings(enabled = true), false).verdict != SegmentVerdict.Keep
}
