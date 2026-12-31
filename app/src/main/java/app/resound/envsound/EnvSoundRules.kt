package app.resound.envsound

/** 过滤只用整段证据。Tiny 标签需要与原声对齐的清晰间隙。 */
object EnvSoundRules {
    const val speechLimit = .2f
    const val humanLimit = .05f
    const val contentLimit = .2f
    const val mediaSpeech = .05f
    const val mediaMusic = .9f
    val speech = listOf("Speech", "Male speech, man speaking", "Female speech, woman speaking", "Child speech, kid speaking", "Conversation", "Narration, monologue",
        "Whispering", "Speech synthesizer")
    val human = listOf("Baby cry, infant cry", "Crying, sobbing", "Laughter", "Cough", "Breathing", "Screaming", "Shout")
    val tags = linkedMapOf(
        EnvTag.Music to (.8f to listOf("Music")),
        EnvTag.Keyboard to (.2f to listOf("Computer keyboard", "Typing")),
        EnvTag.Rain to (.2f to listOf("Rain", "Rain on surface", "Raindrop")),
        EnvTag.Pet to (.3f to listOf("Dog", "Bark", "Cat", "Meow", "Purr")),
        EnvTag.Water to (.2f to listOf("Water", "Water tap, faucet", "Pour", "Drip")),
        EnvTag.Appliance to (.05f to listOf("Vacuum cleaner", "Air conditioning", "Mechanical fan")),
        EnvTag.Footsteps to (.2f to listOf("Walk, footsteps")),
        EnvTag.AlarmClock to (.1f to listOf("Alarm clock")),
        EnvTag.Traffic to (.3f to listOf("Vehicle", "Traffic noise, roadway noise", "Car", "Train", "Aircraft", "Helicopter", "Vehicle horn, car horn, honking", "Siren")))
    val sounds = linkedMapOf(
        SpecialSound.BabyCry to (.2f to listOf("Baby cry, infant cry")),
        SpecialSound.Knock to (.3f to listOf("Knock")),
        SpecialSound.DogBark to (.3f to listOf("Dog", "Bark")),
        SpecialSound.Siren to (.3f to listOf("Siren", "Police car (siren)", "Ambulance (siren)", "Fire engine, fire truck (siren)")))
    private val gapNames = (tags.values + sounds.values).flatMap { it.second }.toSet()
    private val wholeNames = gapNames + speech + human
    internal val storedNames = wholeNames + listOf("Subway, metro, underground", "Rail transport")

    data class Decision(val verdict: SegmentVerdict, val reason: String?, val tags: Set<EnvTag>, val sounds: Set<SpecialSound>, val skip: Boolean, val hold: Boolean)
    fun decide(evidence: EnvSoundEvidence, settings: EnvSoundSettings, me: Boolean, mayFilter: Boolean = true): Decision {
        val gaps = evidence.gaps.takeIf { !evidence.gapFailed && evidence.usedGapSamples >= EnvSoundGaps.MIN_SAMPLES }
            ?: emptyMap()
        val scene = evidence.tiny
        if (scene == null) {
            // 兼容旧证据。导入和外放仍保留原有分类，只取消拦截动作。
            val previous = decide(evidence.whole, settings, me, gaps)
            return if (mayFilter) previous else previous.copy(skip = false, hold = false)
        }
        val enabled = settings.enabled && mayFilter && !me
        // 照常记录只落背景提示。Media 会被后续查询排除，不能用于这一档。
        val media = enabled && scene.media && scene.confirmed && settings.media != MediaMode.Keep
        val music = enabled && !scene.media && scene.musicOnly
        val label = tinyLabels(if (evidence.audibleMs?.isEmpty() == false) gaps else emptyMap(), settings, media)
        val verdict = when {
            media -> SegmentVerdict.Media
            music -> SegmentVerdict.Skippable
            else -> SegmentVerdict.Keep
        }
        val reason = when {
            media -> "疑似影视"
            music -> "音乐"
            settings.enabled && scene.media -> MEDIA_BACKGROUND
            else -> null
        }
        return Decision(verdict, reason, label.tags, label.sounds,
            media && settings.media == MediaMode.SkipTranscribe,
            music || media && settings.media == MediaMode.NoDigest)
    }

    // 仅接受经过 TinyAudibility 的候选，旧模型阈值不适用于这些分数。
    private fun tinyLabels(gaps: Map<String, Float>, settings: EnvSoundSettings, media: Boolean): Labels {
        fun hit(rule: Pair<Float, List<String>>) = rule.second.any { key ->
            gaps[key]?.let { it in .90f..1f } == true
        }
        return Labels(
            if (settings.enabled && settings.tags) tags.filterValues(::hit).keys else emptySet(),
            if (settings.enabled && settings.specialSounds && !media) sounds.filterValues(::hit).keys else emptySet(),
        )
    }

    fun decide(scores: Map<String, Float>, settings: EnvSoundSettings, me: Boolean, gapScores: Map<String, Float> = emptyMap()): Decision {
        fun max(names: List<String>) = names.maxOfOrNull { scores[it] ?: 0f } ?: 0f
        val s = max(speech); val h = max(human); val music = scores["Music"] ?: 0f
        // 不完整/非法输出不能以缺省零分触发过滤。
        val valid = wholeNames.all { scores[it]?.let { v -> v in 0f..1f } == true }
        val gapValid = gapNames.all { gapScores[it]?.let { v -> v in 0f..1f } == true }
        val media = settings.enabled && valid && !me && s >= mediaSpeech && music >= mediaMusic
        val background = settings.enabled && valid && !me && s < speechLimit && h < humanLimit &&
            gapNames.any { (scores[it] ?: 0f) >= contentLimit }
        val verdict = when { media -> SegmentVerdict.Media; background -> SegmentVerdict.Skippable; else -> SegmentVerdict.Keep }
        val labels = labels(if (valid && gapValid) gapScores else emptyMap(), settings, media)
        return Decision(verdict, when(verdict) { SegmentVerdict.Media -> "疑似影视"; SegmentVerdict.Keep -> null; else -> if(music >= contentLimit) "音乐" else "环境音" },
            labels.tags, labels.sounds,
            media && settings.media == MediaMode.SkipTranscribe,
            // 没人说话时录到的多是歌词：留下文字，但不进事件
            verdict == SegmentVerdict.Skippable || media && settings.media == MediaMode.NoDigest)
    }

    internal data class Labels(val tags: Set<EnvTag>, val sounds: Set<SpecialSound>)

    internal fun labels(gaps: Map<String, Float>, settings: EnvSoundSettings, media: Boolean): Labels {
        fun hit(rule: Pair<Float, List<String>>) = rule.second.any { (gaps[it] ?: 0f) in rule.first..1f }
        return Labels(
            if (settings.enabled && settings.tags) tags.filterValues(::hit).keys else emptySet(),
            if (settings.enabled && settings.specialSounds && !media) sounds.filterValues(::hit).keys else emptySet(),
        )
    }
    private const val width = 10 * 16000
    private const val covered = 30 * 16000
    /** 模型的临时内存随窗口长度成平方增长，单窗不超过 10 秒。30 秒以内均分并完整覆盖，更长的取首、中、尾三窗。 */
    fun windows(samples: Int): List<IntRange> {
        require(samples > 0)
        if(samples <= covered) {
            val count = (samples + width - 1) / width
            return List(count) { (samples.toLong() * it / count).toInt() until (samples.toLong() * (it + 1) / count).toInt() }
        }
        return listOf(0, (samples-width)/2, samples-width).distinct().map { it until it+width }
    }
    /**
     * 各窗取最大值。均分的窗口里音乐改取平均：前面说话、后面放音乐时，两窗的最大值会拼成影视声，
     * 选了“不转写”就会漏掉说的话（#103）。取平均最多少标一段影视，照常转写。
     */
    fun merge(samples: Int, windows: List<Map<String, Float>>): Map<String, Float> {
        val merged = mutableMapOf<String, Float>()
        for (window in windows) for ((name, score) in window) merged[name] = maxOf(merged[name] ?: 0f, score)
        if (samples <= covered && windows.size > 1 && windows.all { "Music" in it })
            merged["Music"] = windows.map { it.getValue("Music") }.average().toFloat()
        return merged
    }
}
