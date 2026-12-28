package app.resound.capture

import app.resound.diagnostics.FailureNotes
import app.resound.AppGraph
import app.resound.topic.TopicPolicy

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import kotlinx.datetime.isoDayNumber
import java.time.ZoneId

class AndroidQuietSchedule(
    private val prefs: SharedPreferences,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val arm: (Long?) -> Unit = {},
    private val changed: () -> Unit = {},
) : QuietSchedule {
    init {
        if (!prefs.contains("quietRules")) {
            check(prefs.edit().putString("quietRules", encode(listOf(QuietRule(QuietSchedule.SLEEP_ID, QuietSchedule.SLEEP_NAME, 23 * 60, 7 * 60, enabled = false)))).commit())
        }
        // 只在升级时迁移旧的手动暂停；之后 pausedUntil 是两种暂停的有效结束时间。
        if (!prefs.contains("manualPausedUntil")) check(prefs.edit().putLong("manualPausedUntil", prefs.getLong("pausedUntil", 0)).commit())
    }
    private val currentRules = MutableStateFlow(decode(prefs.getString("quietRules", "[]")!!).map {
        // 卡 331：预置那条旧名“睡眠”，容易当成夜间睡眠记录。只换预置名，用户自己起的名字不动。
        if (it.id == QuietSchedule.SLEEP_ID && it.name == "睡眠") it.copy(name = QuietSchedule.SLEEP_NAME) else it
    })
    override val rules = currentRules.asStateFlow()
    private val currentActive = MutableStateFlow<QuietWindow?>(null)
    override val active = currentActive.asStateFlow()
    private data class Plan(
        val rules: List<QuietRule>, val zone: ZoneId, val skip: Long,
        val computedAt: Long, val validUntil: Long, val alarm: Long?,
    )
    private var plan: Plan? = null
    init { refresh() }

    @Synchronized override fun save(rule: QuietRule) {
        require(rule.id.isNotBlank() && rule.name.isNotBlank())
        require(rule.startMinute in 0..1439 && rule.endMinute in 0..1439)
        val list = rules.value.toMutableList()
        val index = list.indexOfFirst { it.id == rule.id }
        if (index >= 0) list[index] = rule else list += rule
        persist(list)
    }
    @Synchronized override fun delete(id: String) = persist(rules.value.filterNot { it.id == id })
    private fun persist(list: List<QuietRule>) {
        check(prefs.edit().putString("quietRules", encode(list)).commit())
        currentRules.value = list
        refresh(); changed()
    }
    @Synchronized fun refresh(forceArm: Boolean = false): QuietWindow? {
        val at = now()
        val skip = prefs.getLong("quietSkipUntil", 0)
        val tz = zone()
        val old = plan
        // 只在同一天、同一规则和时区、未跨任何边界时复用。系统校时和闹钟广播强制重算。
        if (!forceArm && old != null && old.rules === rules.value && old.zone == tz && old.skip == skip &&
            at >= old.computedAt && at < old.validUntil) return active.value
        currentActive.value = QuietRules.windowAt(rules.value, at, tz).takeUnless { at < skip }
        val boundary = QuietRules.nextChange(rules.value, at, tz)
        val next = listOfNotNull(boundary, skip.takeIf { it > at && it != Long.MAX_VALUE }).minOrNull()
        if (old == null || forceArm || next != old.alarm) {
            plan = null
            arm(next)
        }
        val midnight = java.time.Instant.ofEpochMilli(at).atZone(tz).toLocalDate().plusDays(1)
            .atStartOfDay(tz).toInstant().toEpochMilli()
        plan = Plan(rules.value, tz, skip, at, minOf(next ?: Long.MAX_VALUE, midnight), next)
        return active.value
    }
    /** 所有恢复途径遵守同一套规则。进行中的专题仍可覆盖计划停录，不能覆盖手动暂停。 */
    internal fun capturePlan(at: Long = now()): CapturePausePlan? {
        val quiet = refresh().takeUnless { AppGraph.isTopicsReady && TopicPolicy.overridesQuiet(AppGraph.topics.current.value, at) }
        return capturePausePlan(at, prefs.getLong("manualPausedUntil", 0), quiet)
    }

    /** 只由用户恢复触发；定时器/闹钟只能 refresh，不能跳过规则。 */
    @Synchronized fun resume() {
        val window = QuietRules.windowAt(rules.value, now(), zone())
        if (window != null) check(prefs.edit().putLong("quietSkipUntil", window.endsAt).commit())
        refresh(); changed()
    }
    companion object {
        private fun encode(rules: List<QuietRule>) = JSONArray().apply {
            rules.forEach { rule -> put(JSONObject().put("id", rule.id).put("name", rule.name)
                .put("startMinute", rule.startMinute).put("endMinute", rule.endMinute).put("enabled", rule.enabled)
                .put("days", JSONArray(rule.days.sortedBy { it.isoDayNumber }.map { it.isoDayNumber }))) }
        }.toString()
        private fun decode(json: String): List<QuietRule> = runCatching {
            val rows = JSONArray(json)
            (0 until rows.length()).map { i ->
                val row = rows.getJSONObject(i); val days = row.getJSONArray("days")
                QuietRule(row.getString("id"), row.getString("name"), row.getInt("startMinute"), row.getInt("endMinute"),
                    (0 until days.length()).map { kotlinx.datetime.DayOfWeek.valueOf(DayOfWeek.of(days.getInt(it)).name) }.toSet(), row.getBoolean("enabled"))
            }.filter { it.startMinute in 0..1439 && it.endMinute in 0..1439 }
        }.onFailure {
            FailureNotes.record("capture/AndroidQuietSchedule.kt:71", it)
        }.getOrDefault(emptyList())

        fun arm(context: Context, at: Long?) {
            val manager = context.getSystemService(AlarmManager::class.java)
            val intent = PendingIntent.getBroadcast(context, 56, Intent(context, CaptureResumeReceiver::class.java)
                .setAction(CaptureService.RECHECK), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            manager.cancel(intent)
            if (at == null) return
            try {
                if (Build.VERSION.SDK_INT < 31 || manager.canScheduleExactAlarms()) manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
                else manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
            } catch (caught: SecurityException) {
                FailureNotes.record("capture/AndroidQuietSchedule.kt:89", caught)
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent) }
        }
    }
}
