@file:OptIn(kotlin.time.ExperimentalTime::class)
package app.resound.skills.core

import app.resound.prompts.BuiltinPromptTemplates
import app.resound.diagnostics.FailureNotes

import app.resound.digest.core.clock
import app.resound.net.Obj
import app.resound.platform.HistoricalZones

import app.resound.skills.*


import app.resound.digest.core.TranscriptLineData
import app.resound.digest.core.MemoryEventData
import app.resound.digest.core.DigestPrompt

import kotlinx.datetime.*
import kotlin.time.Instant


data class SkillInput(val data: String, val lines: Map<String, TranscriptLineData>)
data class SkillSource(val events: List<MemoryEventData>, val lines: List<TranscriptLineData>)

object SkillInputs {
    fun time(at: Long): String = Instant.fromEpochMilliseconds(at).toLocalDateTime(SKILL_ZONE(at)).let { "${it.date} ${clock(it.time, true)}" }
    fun speaker(l: TranscriptLineData): String = l.speakerName?.takeIf { it.isNotBlank() }
        ?: if ((l.speakerScore ?: 0f) >= 0.45f) "可能是我（未确认）"
        else l.speakerTag?.takeUnless { it.startsWith("uncertain:") }?.let { "说话人${it.toIntOrNull()?.plus(1) ?: it}" } ?: "待确认"

    /** 按实际排版后的字数限流，删除的行不会留在引用映射里。 */
    fun boundedLines(raw: List<TranscriptLineData>, speakers: SkillSpeakers, limit: Int = 40_000): List<TranscriptLineData> {
        val lines = raw.filter { speakers != SkillSpeakers.MeOnly || it.speakerName == "我" }.sortedWith(compareBy({ it.startAt }, { it.id })).toMutableList()
        fun size(l: TranscriptLineData) = l.text.length + speaker(l).length + 40
        var count = lines.sumOf(::size)
        val iterator = lines.iterator()
        while (iterator.hasNext() && count > limit) {
            val l = iterator.next()
            if (speaker(l) == "待确认" && l.text.length < 40) { count -= size(l); iterator.remove() }
        }
        var cut = 0
        while (count > limit && cut < lines.size) count -= size(lines[cut++])
        return lines.drop(cut)
    }
    fun gateLines(raw: List<TranscriptLineData>, speakers: SkillSpeakers, events: List<MemoryEventData> = emptyList()): List<SkillGateLine> =
        raw.filter { speakers != SkillSpeakers.MeOnly || it.speakerName == "我" }
            .map { SkillGateLine(it.startAt, speaker(it), it.voiceInputJson != null,
                events.any { event -> event.scene == "会议" && it.startAt <= event.endAt && it.endAt >= event.startAt }) }

    data class Gated(val source: SkillSource, val failure: String?)

    /**
     * 卡 299：门槛按一段段对话判断。相邻事件间隔不到 [joinGapMs] 的并成一段（被整理切开的同一场会还是一段），
     * 每段用自己的原话过门槛，只保留过了的段；一段都没过时给出最长那段没过的原因。
     */
    fun gatedSource(source: SkillSource, gate: SkillGate, speakers: SkillSpeakers, joinGapMs: Long = 20 * 60_000L): Gated {
        if (gate.scenes.isNotEmpty() && source.events.none { it.scene in gate.scenes })
            return Gated(SkillSource(emptyList(), emptyList()), "没出卡：新整理的事件里没有${gate.scenes.joinToString("、")}")
        if (gate.scenes.isNotEmpty()) {
            val kept = source.events.filter { it.scene in gate.scenes }
            val ids = kept.mapTo(HashSet()) { it.id }
            return gatedSource(SkillSource(kept, source.lines.filter { it.eventId in ids }), gate.copy(scenes = emptyList()), speakers, joinGapMs)
        }
        if (source.events.isEmpty()) return Gated(source, SkillGateRules.failure(gate, gateLines(source.lines, speakers, source.events)))
        val clusters = mutableListOf<MutableList<app.resound.digest.core.MemoryEventData>>()
        var end = Long.MIN_VALUE
        for (e in source.events.sortedWith(compareBy({ it.startAt }, { it.id }))) {
            if (clusters.isNotEmpty() && e.startAt - end <= joinGapMs) clusters.last() += e else clusters += mutableListOf(e)
            end = if (clusters.last().size == 1) e.endAt else maxOf(end, e.endAt)
        }
        val byEvent = source.lines.groupBy { it.eventId }
        val judged = clusters.map { events ->
            val lines = events.flatMap { byEvent[it.id].orEmpty() }
            Triple(events, lines, SkillGateRules.failure(gate, gateLines(lines, speakers, events)))
        }
        val passed = judged.filter { it.third == null }
        if (passed.isEmpty()) return Gated(SkillSource(emptyList(), emptyList()), judged.maxBy { it.second.size }.third)
        val events = passed.flatMap { it.first }
        val ids = events.mapTo(HashSet()) { it.id }
        return Gated(SkillSource(events, source.lines.filter { it.eventId in ids }), null)
    }

    /** 卡 299：今天的卡已到上限，且新事件和已有的卡在时间上都不挨着（前后 [nearMs] 内），返回不运行的原因 */
    suspend fun fullFor(dao: SkillInputStore, skill: Skill, date: LocalDate, source: SkillSource, nearMs: Long = 10 * 60_000L): String? {
        val cards = dao.dayRows(skill.id, date.toEpochDay()).filter { it.deletedAt == null }
        if (cards.size < skill.maxCardsPerDay || source.events.isEmpty()) return null
        val touches = source.events.any { e -> cards.any { c -> e.startAt <= (c.endAt ?: c.at) + nearMs && e.endAt >= c.at - nearMs } }
        return if (touches) null else "今天已经有 ${cards.size} 张，达到每天上限"
    }

    suspend fun load(dao: SkillInputStore, skill: Skill, date: LocalDate, since: Long?, until: Long): SkillInput =
        prepare(dao, skill, date, until, source(dao, skill, date, since, until))

    /** 只读取完整范围，尚未组织模型输入，也没有按字数裁剪。 */
    suspend fun source(dao: SkillInputStore, skill: Skill, date: LocalDate, since: Long?, until: Long): SkillSource {
        val range = skill.scope.range
        val dayStart = date.startMillis()
        val startDate = if (range == SkillRange.Week) date.monday() else date
        // “上次以来”也只取归属日当天发生的事；别的日子的新事件由 runDays 按日补跑。
        val start = startDate.startMillis()
        val end = date.endMillis()
        val events = dao.events(start, end, if (range == SkillRange.SinceLastRun) since ?: (dayStart - 1) else -1, until)
        val ids = events.map { it.id }
        // 门槛独立于是否把原话送给模型；按周、不带原话的技能也要用完整范围判定。
        val raw = if (skill.gate == null && (!skill.scope.includeLines || range == SkillRange.Week)) emptyList()
            else if (range == SkillRange.SinceLastRun) dao.eventLines(ids) else dao.lines(start, end)
        return SkillSource(events, raw)
    }

    /** [existing]=false 时不列“已出的卡”，只用来判断资料有没有变（见 [SkillInputFingerprint]） */
    suspend fun prepare(dao: SkillInputStore, skill: Skill, date: LocalDate, until: Long, source: SkillSource, existing: Boolean = true): SkillInput {
        val range = skill.scope.range
        val startDate = if (range == SkillRange.Week) date.monday() else date
        val start = startDate.startMillis()
        val end = date.endMillis()
        val events = source.events
        val ids = events.map { it.id }
        val raw = if (!skill.scope.includeLines || range == SkillRange.Week) emptyList() else source.lines
        val lines = boundedLines(raw, skill.scope.speakers)
        val indexed = lines.mapIndexed { i, l -> "L${i + 1}" to l }.toMap()
        val data = buildString {
            appendLine(BuiltinPromptTemplates.render(
                "skill.input_header", "DATE" to date.toString(), "UTC_OFFSET" to HistoricalZones.history().label(date.startMillis()),
            ))
            appendLine(BuiltinPromptTemplates.render("skill.input_events"))
            events.forEach { appendLine("${time(it.startAt)}～${time(it.endAt)} ${it.title}：${it.summary}") }
            appendLine(BuiltinPromptTemplates.render("skill.input_items"))
            dao.items(ids).forEach { appendLine("${it.category} / ${it.status} / 谁：${it.who ?: "待确认"} / ${it.content}") }
            if (range == SkillRange.Week) {
                appendLine(BuiltinPromptTemplates.render("skill.input_week_todos"))
                dao.standaloneItems(start, end).filter { it.createdAt <= until }.forEach {
                    appendLine("I${it.id} / ${it.category} / ${it.status} / 谁：${it.who ?: "待确认"} / ${it.content} / 时间：${it.dueText ?: "未定"}")
                }
                appendLine(BuiltinPromptTemplates.render("skill.input_week_starred"))
                val starred = dao.starredEvents(start, end, until)
                val starredItems = dao.items(starred.map { it.id }).groupBy { it.eventId }
                starred.forEach { e ->
                    appendLine("事件#${e.id} / starred=true / 标重点：${time(e.starredAt!!)} / 发生：${time(e.startAt)} / ${e.title}：${e.summary}")
                    starredItems[e.id].orEmpty().forEach { i ->
                        appendLine("  ${i.category} / ${i.status} / ${i.content} / 完成：${i.doneAt?.let(::time) ?: "未完成"} / 状态变更：${i.statusChangedAt?.let(::time) ?: "无"}")
                    }
                }
                appendLine(BuiltinPromptTemplates.render("skill.input_week_reviews"))
                dao.reviews(startDate.toString(), date.toString()).forEach { appendLine("${it.startDate} ${it.brief}\n${it.sectionsJson}") }
            }
            if (existing) {
                appendLine(BuiltinPromptTemplates.render("skill.input_existing"))
                dao.dayRows(skill.id, date.toEpochDay()).filter { it.deletedAt == null }.forEach {
                    appendLine("entity=${it.entity} ${time(it.at)}～${it.endAt?.let(::time) ?: "无结束时间"} ${it.title}")
                }
            }
            if (lines.size < raw.size) appendLine(BuiltinPromptTemplates.render("skill.input_truncated"))
            appendLine(BuiltinPromptTemplates.render("skill.input_lines"))
            indexed.forEach { (key, l) ->
                // 语音输入：我用输入法说出来、发进某个应用的文字，不是现场说话；标出来，免得被当成会议/通话
                val typed = voiceMeta(l.voiceInputJson)?.let { m -> "${speaker(l)}（⌨ 语音输入 · ${m.app}${m.title?.let { t -> " · $t" } ?: ""}）" }
                appendLine("[$key] ${time(l.startAt)} ${typed ?: speaker(l)}：${l.text.replace('\n', ' ')}")
            }
        }
        return SkillInput(data, indexed)
    }
    fun user(input: SkillInput, hotwords: List<String>): String {
        val data = BuiltinPromptTemplates.render("skill.user_data", "HOTWORDS" to hotwords.joinToString("、"), "DATA" to input.data)
        return BuiltinPromptTemplates.render("skill.user", "ESCAPED_DATA" to escape(data))
    }
    // 输入里的伪闭合标签不得逃出数据块。
    private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}

object SkillPrompt {
    fun rules(appDisplayName: String, offset: String) =
        BuiltinPromptTemplates.render("skill.rules", "APP_NAME" to appDisplayName, "UTC_OFFSET" to offset)

    fun system(s: Skill, requirements: String, date: LocalDate, appName: String): String {
        val rules = rules(appName, HistoricalZones.history().label(date.startMillis()))
        val fields = buildString {
            s.fields.forEach { appendLine("${it.key} | ${it.label} | ${it.type} | ${it.hint} | ${if (it.required) "必填" else "可选"}") }
        }
        val meOnly = if (s.scope.speakers == SkillSpeakers.MeOnly) BuiltinPromptTemplates.render("skill.me_only") else ""
        val entity = if (s.maxCardsPerDay == 1) BuiltinPromptTemplates.render("skill.single_entity", "DATE" to date.toString()) else ""
        return BuiltinPromptTemplates.render(
            "skill.system", "RULES" to rules, "CALENDAR" to DigestPrompt.calendar(date), "REQUIREMENTS" to requirements,
            "ME_ONLY_RULE" to meOnly, "FIELDS" to fields, "MAX_CARDS" to s.maxCardsPerDay.toString(), "ENTITY_RULE" to entity,
        )
    }
}

private data class VoiceMeta(val app: String, val title: String?)
private fun voiceMeta(raw: String?): VoiceMeta? = raw?.let { runCatching {
 val j = Obj(it)
 j.getString("package_name")
 VoiceMeta(j.getString("app"), if(j.isNull("title")) null else j.optString("title").takeIf(String::isNotBlank))
}.onFailure {
    FailureNotes.record("skills/core/SkillInput.kt:146", it)
}.getOrNull() }

/**
 * 卡 299：自动运行的技能，资料和上次成功运行时一模一样就不再调模型（结果必然相同，白花 token）。
 * 资料不含“已出的卡”：上次出了卡，这一栏就变了，但该出的卡已经出过。
 * 只记在内存里：App 重启后最多多跑一次，不用改数据库。
 */
class SkillInputFingerprint {
    private val last = HashMap<Pair<String, LocalDate>, String>()
    /** 存完整文字逐字比较，不会撞哈希；每个技能每天只留最近一份，最多几十 KB */
    fun of(system: String, user: String): String = system + "\u0000" + user
    // 只在 SkillExecution 的串行锁里用，不用另加锁
    fun unchanged(skillId: String, date: LocalDate, fingerprint: String): Boolean = last[skillId to date] == fingerprint
    fun remember(skillId: String, date: LocalDate, fingerprint: String) {
        if (last.size > 64) last.clear()
        last[skillId to date] = fingerprint
    }
}
