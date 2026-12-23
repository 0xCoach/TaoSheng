package app.resound.push

import app.resound.diagnostics.FailureNotes

import kotlinx.serialization.json.*

object SubscriptionJson {
    fun encode(s: PushSubscription, includeLegacyContent: Boolean = false): JsonObject = buildJsonObject {
        val firstTiming = if (s.records.isNotEmpty()) s.recordsTiming else s.linesTiming
        put("summaries", if (s.legacyTiming) s.summaries else SubscriptionRules.hasSummaries(s)); put("reminders", s.reminders)
        put("records", JsonArray(s.records.sortedBy { it.ordinal }.map { JsonPrimitive(it.name) })); put("lines", s.lines.name)
        put("trigger", buildJsonObject {
            when (val t = if (s.legacyTiming) s.trigger else SubscriptionRules.legacyTrigger(firstTiming)) {
                is RecordTrigger.OnChange -> { put("type", "change"); put("gap", t.minGapMinutes) }
                is RecordTrigger.Schedule -> {
                    put("type", "schedule"); put("times", JsonArray(t.times.distinct().sorted().map(::JsonPrimitive)))
                    put("weekdays", JsonArray(t.weekdays.sorted().map(::JsonPrimitive)))
                }
                RecordTrigger.Manual -> put("type", "manual")
            }
        })
        put("incremental", s.incremental); put("fullCheckAt", s.fullCheckAt?.let(::JsonPrimitive) ?: JsonNull)
        put("layout", s.layout.name); put("rangeDays", s.rangeDays?.let(::JsonPrimitive) ?: JsonNull); put("excludeMedia", s.excludeMedia)
        put("backfillDays", s.backfillDays?.let(::JsonPrimitive) ?: JsonNull); put("lineContext", s.lineContext)
        if (s.audioLayout != AudioLayout.PerSegment) put("audioLayout", s.audioLayout.name)
        put("audioText", s.audioText.name); put("audioChargingOnly", s.audioChargingOnly)
        put("audioCalls", s.audioCalls); put("audioPrivacyDelete", s.audioPrivacyDelete); put("audioImports", s.audioImports)
        put("audio", s.audio.name); put("audioWithText", s.audioWithText); put("audioWifiOnly", s.audioWifiOnly)
        put("footprint", s.footprint); put("footprintAt", s.footprintAt)
        put("screenTime", s.screenTime); put("screenTimeAt", s.screenTimeAt)
        if (!s.legacyTiming || includeLegacyContent || s.sleep || s.sleepAt != null || s.topics || s.things ||
            s.topicsTiming != PushTiming.OnChange() || s.thingsTiming != PushTiming.OnChange()) {
            put("sleep", s.sleep); put("sleepAt", s.sleepAt?.let(::JsonPrimitive) ?: JsonNull)
            put("topics", s.topics); put("topicsTiming", encodeTiming(SubscriptionRules.currentTiming(s.topicsTiming)))
            put("things", s.things); put("thingsTiming", encodeTiming(SubscriptionRules.currentTiming(s.thingsTiming)))
        }
        if (!s.legacyTiming || includeLegacyContent) {
            put("legacyTiming", s.legacyTiming)
            put("dailyReview", if (s.legacyTiming) s.summaries else s.dailyReview)
            put("weeklyReview", if (s.legacyTiming) s.summaries else s.weeklyReview)
            put("skillCards", if (s.legacyTiming) s.summaries else s.skillCards)
            put("recordsTiming", encodeTiming(if (s.legacyTiming) SubscriptionRules.timing(s.trigger) else s.recordsTiming))
            put("linesTiming", encodeTiming(if (s.legacyTiming) SubscriptionRules.timing(s.trigger) else s.linesTiming))
            put("messageUpdate", (if (!s.legacyTiming) s.messageUpdate
                else if (s.incremental) MessageUpdate.OnlyChanges else MessageUpdate.WholeDay).name)
            if (s.migratedYesterday) put("migratedYesterday", true)
        }
    }
    private fun encodeTiming(t: PushTiming): JsonObject = buildJsonObject {
        when (t) {
            is PushTiming.OnChange -> { put("type", "change"); put("gap", t.minGapMinutes) }
            is PushTiming.Today -> {
                put("type", "today"); put("times", JsonArray(t.times.distinct().sorted().map(::JsonPrimitive)))
                put("weekdays", JsonArray(t.weekdays.sorted().map(::JsonPrimitive)))
            }
            is PushTiming.Yesterday -> { put("type", "yesterday"); put("at", t.at) }
            PushTiming.Manual -> put("type", "manual")
        }
    }

    fun read(j: JsonObject, kind: PushKind? = null, legacySleep: Boolean = false): PushSubscription {
        fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
        fun JsonObject.flag(key: String, default: Boolean? = null): Boolean = when (val value = get(key)?.jsonPrimitive?.content?.lowercase()) {
            "true" -> true; "false" -> false; else -> default ?: error("Invalid boolean: $key ($value)")
        }
        fun JsonObject.number(key: String): Int? = get(key)?.takeUnless { it == JsonNull }?.jsonPrimitive?.content?.let { it.toIntOrNull() ?: it.toDouble().toInt() }
        val t = j.getValue("trigger").jsonObject
        val base = PushSubscription(j.flag("summaries"), j.flag("reminders"),
            j.getValue("records").jsonArray.map { RecordKind.valueOf(it.jsonPrimitive.content) }.toSet(), LinesMode.valueOf(j.text("lines")),
            when (t.text("type")) {
                "change" -> RecordTrigger.OnChange(t.number("gap") ?: error("Missing gap"))
                "schedule" -> RecordTrigger.Schedule(t.getValue("times").jsonArray.map { it.jsonPrimitive.content.toInt() },
                    t.getValue("weekdays").jsonArray.map { it.jsonPrimitive.content.toInt() }.toSet())
                else -> RecordTrigger.Manual
            }, j.flag("incremental"), j.number("fullCheckAt"), FolderLayout.valueOf(j.text("layout")), j.number("rangeDays"),
            j.flag("excludeMedia"), j.number("backfillDays"), lineContext = j.flag("lineContext", true),
            audio = AudioPush.entries.find { it.name == j["audio"]?.jsonPrimitive?.content } ?: AudioPush.Off,
            audioText = j["audioText"]?.jsonPrimitive?.content?.let { v -> AudioText.entries.find { it.name == v } }
                ?: if (j.flag("audioWithText", true)) AudioText.PerSegment else AudioText.None,
            audioLayout = AudioLayout.entries.find { it.name == j["audioLayout"]?.jsonPrimitive?.content } ?: AudioLayout.PerSegment,
            audioChargingOnly = j.flag("audioChargingOnly", false),
            audioCalls = j.flag("audioCalls", false), audioPrivacyDelete = j.flag("audioPrivacyDelete", false), audioImports = j.flag("audioImports", false),
            audioWithText = j.flag("audioWithText", true), audioWifiOnly = j.flag("audioWifiOnly", true),
            footprint = j.flag("footprint", false), footprintAt = (runCatching { j.number("footprintAt") }.onFailure {
                FailureNotes.record("push/SubscriptionJson.kt:43", it)
            }.getOrNull() ?: 22 * 60).coerceIn(0, 1439),
            screenTime = j.flag("screenTime", false), screenTimeAt = (runCatching { j.number("screenTimeAt") }.onFailure {
                FailureNotes.record("push/SubscriptionJson.kt:screenTimeAt", it)
            }.getOrNull() ?: 22 * 60).coerceIn(0, 1439))
        fun timing(key: String, default: PushTiming): PushTiming {
            val value = j[key] as? JsonObject ?: return default
            fun numbers(field: String) = value.getValue(field).jsonArray.map { it.jsonPrimitive.content.toInt() }
            return when (value.text("type")) {
                "change" -> PushTiming.OnChange(value.number("gap") ?: error("Missing gap"))
                "today" -> PushTiming.Today(numbers("times"), numbers("weekdays").toSet())
                "yesterday" -> PushTiming.Yesterday(value.number("at") ?: error("Missing at"))
                "manual" -> PushTiming.Manual
                else -> default
            }
        }
        val legacy = base.copy(
            sleep = j.flag("sleep", legacySleep && kind in sleepDocumentKinds),
            sleepAt = j.number("sleepAt")?.coerceIn(0, 1439),
            topics = j.flag("topics", false) && kind !in summaryOnlyKinds,
            topicsTiming = SubscriptionRules.currentTiming(timing("topicsTiming", base.topicsTiming)),
            things = j.flag("things", false) && kind !in summaryOnlyKinds,
            thingsTiming = SubscriptionRules.currentTiming(timing("thingsTiming", base.thingsTiming)),
        )
        if ("recordsTiming" in j || "linesTiming" in j) return legacy.copy(
            dailyReview = j.flag("dailyReview", legacy.summaries),
            weeklyReview = j.flag("weeklyReview", legacy.summaries),
            skillCards = j.flag("skillCards", legacy.summaries),
            recordsTiming = timing("recordsTiming", legacy.recordsTiming),
            linesTiming = timing("linesTiming", legacy.linesTiming),
            messageUpdate = MessageUpdate.entries.find { it.name == j["messageUpdate"]?.jsonPrimitive?.content } ?: legacy.messageUpdate,
            legacyTiming = j.flag("legacyTiming", false),
            migratedYesterday = j.flag("migratedYesterday", false),
        )
        val schedule = legacy.trigger as? RecordTrigger.Schedule
        val yesterday = schedule?.times?.firstOrNull()?.takeIf {
            legacy.rangeDays == 1 && kind in setOf(PushKind.Email, PushKind.Telegram)
        }?.let(PushTiming::Yesterday)
        return if (yesterday == null) legacy else legacy.copy(
            rangeDays = null, recordsTiming = yesterday, linesTiming = yesterday, legacyTiming = false, migratedYesterday = true,
        )
    }
}
