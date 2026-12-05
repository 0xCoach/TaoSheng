package app.resound.envsound

/** 整段证据用于过滤，间隙证据用于环境音标签和特别声音。 */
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

    data class Decision(val verdict: SegmentVerdict, val reason: String?, val tags: Set<EnvTag>, val sounds: Set<SpecialSound>, val skip: Boolean, val markMedia: Boolean)
    fun decide(evidence: EnvSoundEvidence, settings: EnvSoundSettings, me: Boolean): Decision =
        decide(evidence.whole, settings, me,
            evidence.gaps.takeIf { !evidence.gapFailed && evidence.usedGapSamples >= EnvSoundGaps.MIN_SAMPLES } ?: emptyMap())

    fun decide(scores: Map<String, Float>, settings: EnvSoundSettings, me: Boolean, gapScores: Map<String, Float> = emptyMap()): Decision {
        fun max(names: List<String>) = names.maxOfOrNull { scores[it] ?: 0f } ?: 0f
        val s = max(speech); val h = max(human); val music = scores["Music"] ?: 0f
        // 不完整/非法输出不能以缺省零分触发过滤。
        val valid = wholeNames.all { scores[it]?.let { v -> v in 0f..1f } == true }
        val gapValid = gapNames.all { gapScores[it]?.let { v -> v in 0f..1f } == true }
        val media = settings.enabled && valid && !me && s >= mediaSpeech && music >= mediaMusic
        val skip = settings.enabled && valid && !me && settings.skip != SkipMode.Off && s < speechLimit && h < humanLimit &&
            gapNames.any { (scores[it] ?: 0f) >= contentLimit }
        val verdict = when { media -> SegmentVerdict.Media; skip && settings.skip == SkipMode.On -> SegmentVerdict.Skipped; skip -> SegmentVerdict.Skippable; else -> SegmentVerdict.Keep }
        val labels = labels(if (valid && gapValid) gapScores else emptyMap(), settings, media)
        return Decision(verdict, when(verdict) { SegmentVerdict.Media -> "疑似影视"; SegmentVerdict.Keep -> null; else -> if(music >= contentLimit) "音乐" else "环境音" },
            labels.tags, labels.sounds,
            verdict == SegmentVerdict.Skipped || media && settings.media == MediaMode.SkipTranscribe, media && settings.media == MediaMode.MarkMedia)
    }

    internal data class Labels(val tags: Set<EnvTag>, val sounds: Set<SpecialSound>)

    internal fun labels(gaps: Map<String, Float>, settings: EnvSoundSettings, media: Boolean): Labels {
        fun hit(rule: Pair<Float, List<String>>) = rule.second.any { (gaps[it] ?: 0f) in rule.first..1f }
        return Labels(
            if (settings.enabled && settings.tags) tags.filterValues(::hit).keys else emptySet(),
            if (settings.enabled && settings.specialSounds && !media) sounds.filterValues(::hit).keys else emptySet(),
        )
    }
    fun windows(samples: Int): List<IntRange> {
        require(samples > 0)
        if(samples <= 30 * 16000) return listOf(0 until samples)
        val width = 10 * 16000
        return listOf(0, (samples-width)/2, samples-width).distinct().map { it until it+width }
    }
}
