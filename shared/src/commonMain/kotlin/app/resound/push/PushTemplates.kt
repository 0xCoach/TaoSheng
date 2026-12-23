package app.resound.push

object PushTemplates {
    fun textOnly() = PushSubscription(summaries = false, records = RecordKind.entries.toSet(), lines = LinesMode.All)
    fun keepRecordings() = PushSubscription(summaries = false, reminders = false, records = emptySet(),
        lines = LinesMode.Off, audio = AudioPush.Speech, audioText = AudioText.Daily, audioLayout = AudioLayout.Bundled, excludeMedia = true,
        audioWifiOnly = true, audioChargingOnly = true, backfillDays = null, fullCheckAt = null)
}

/** 这个通道存不存文字（整理结果、摘要、原话） */
val PushSubscription.keepsText get() = summaries || records.isNotEmpty() || lines != LinesMode.Off

/** 文件夹类通道的“存什么”：只换文字、录音两大类，其余细调保留 */
fun PushSubscription.keeping(text: Boolean, audio: Boolean): PushSubscription {
    val base = when {
        !text -> copy(summaries = false, reminders = false, records = emptySet(), lines = LinesMode.Off, footprint = false, screenTime = false)
        keepsText -> this
        else -> copy(summaries = true, records = RecordKind.entries.toSet())
    }
    return base.pushingAudio(audio)
}

/** 开关录音。新打开的用每 2 小时一个；一直开着的不改原来的放法 */
fun PushSubscription.pushingAudio(on: Boolean): PushSubscription = when {
    !on -> copy(audio = AudioPush.Off)
    audio != AudioPush.Off -> this
    else -> copy(audio = AudioPush.Speech, audioLayout = AudioLayout.Bundled)
}
