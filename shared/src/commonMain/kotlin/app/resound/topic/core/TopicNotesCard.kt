package app.resound.topic.core

import app.resound.digest.core.DigestPrompt
import app.resound.net.Arr
import app.resound.skills.*
import app.resound.skills.core.*
import app.resound.topic.TopicKind
import kotlinx.datetime.*

/** 把笔记和目录拼成纪要卡、事件和条目；全部在本地完成，不再请求模型。 */
object TopicNotesCard {
    const val CHAPTERS = "chapters"
    const val SUGGESTIONS = "提到的建议"
    private const val EMPTY = "这段专题没有可用的转写原话"
    private class Row(val text: String, val refs: List<Long>, val section: String = "")
    private fun scene(kind: TopicKind) = when (kind) {
        TopicKind.Meeting -> "会议"; TopicKind.Training -> "上课"; TopicKind.Call -> "电话"; else -> "其他" }

    fun build(g: TopicGroup, kind: TopicKind, skill: Skill?, parts: TopicExtract, outline: TopicOutline?, lineIds: List<Long>, suffix: String,
        date: LocalDate, zone: TimeZone, now: () -> Long, mode: NotesMode = NotesMode.Topic, gaps: String = ""): TopicBlockSummary {
        val file = mode != NotesMode.Topic
        val compact = mode == NotesMode.ShortFile
        val notes = parts.sections.flatMap { it.notes }
        val start = g.spans.minOf { it.startAt }; val end = g.spans.maxOf { requireNotNull(it.endAt) }
        // 期限换算得出就用日期（“明天”隔几天看不懂），换算不出保留原话说法。
        class Action(val claim: TopicClaim, val kind: TopicTodoKind?, val dueAt: Long?)
        val actions = parts.actions.mapIndexed { i, a ->
            val check = outline?.todos?.get(i + 1)
            val at = check?.due?.let { DigestPrompt.parseDue(it, zone) }
            // 目录没编成时一律当待办交给用户确认；编成了却漏核对的按建议处理。
            Action(if (at == null || file) a else a.copy(due = check.due),
                if (outline == null || file && check == null) TopicTodoKind.Assigned else check?.kind ?: TopicTodoKind.Suggested, at)
        }
        val todos = actions.filter { it.kind == TopicTodoKind.Assigned || it.kind == TopicTodoKind.Promised }
            .let { rows -> if (file) rows.distinctBy { it.claim.line } else rows }
        val advice = actions.filter { it.kind == TopicTodoKind.Suggested || it.kind == TopicTodoKind.Method }
        val chapters = outline?.let { TopicNotes.chapters(parts, it) } ?: TopicNotes.plainChapters(parts)
        val highlights = if (compact) emptyList() else outline?.highlights?.map { h ->
            val from = h.notes.mapNotNull { notes.getOrNull(it - 1) }
            Row((if (from.any { it.marked }) "★ " else "") + h.text, from.flatMap { it.lineIds }.distinct())
        } ?: notes.filter { it.marked }.take(TopicNotes.highlightCount(notes.size)).map { Row(it.line, it.lineIds) }
        val body = chapters.flatMap { c -> c.notes.map { Row(it.line, it.lineIds, c.title) } } +
            advice.map { Row(it.claim.line, it.claim.lineIds, SUGGESTIONS) }
        val decided = parts.decisions.distinctBy { it.text }

        val fields = mutableListOf<SkillField>(); val values = linkedMapOf<String, FieldValue>()
        fun add(key: String, label: String, type: FieldType, rows: List<Row>) {
            if (rows.isEmpty()) return
            fields += SkillField(key, label, type, "")
            values[key] = FieldValue(items = rows.map { it.text }, refs = rows.map { it.refs },
                checked = if (type == FieldType.Checklist) rows.map { false } else emptyList(),
                sections = if (key == CHAPTERS) rows.map { it.section } else emptyList())
        }
        add("highlights", "重点", FieldType.Bullets, highlights)
        add("decisions", if (kind == TopicKind.Call) "约定的事" else "决定", FieldType.Bullets, decided.map { Row(it.text, it.lineIds) })
        add("actions", "待办", FieldType.Checklist, todos.map { Row(it.claim.line, it.claim.lineIds) })
        val missing = if (file && gaps.isNotBlank()) gaps.lines().map { Row(it, emptyList(), "未整理时段") } else emptyList()
        add(CHAPTERS, "章节笔记", FieldType.Bullets, (if (compact) emptyList() else body) + missing)

        val written = outline?.summary?.ifBlank { null } ?: when {
            file && (compact || chapters.none { it.title.isNotBlank() }) ->
                notes.joinToString("；") { it.line }.ifBlank { (decided + parts.actions).joinToString("；") { it.line } }
            chapters.isEmpty() && decided.isEmpty() && todos.isEmpty() -> EMPTY
            else -> chapters.take(5).joinToString("、", "主要内容：") { it.title }
        }
        val title = g.row.name?.takeUnless { file }?.ifBlank { null } ?: outline?.title?.ifBlank { null }
            ?: parts.sections.firstOrNull()?.title?.ifBlank { null } ?: if (file) written.take(30) else kind.title
        val card = SkillCardData(skillId = skill?.id ?: if (file) "import_normal" else "topic_notes", skillVersion = skill?.version ?: 1,
            skillName = skill?.name ?: if (file) "录音笔记" else "专题笔记",
            icon = skill?.icon ?: "bulb", date = date.toEpochDays().toLong(), entity = if (file) "import:${g.row.id}" else "topic:${g.row.id}", at = start, endAt = end,
            title = title, summary = written + suffix, fieldsJson = SkillJson.fields(fields).toString(),
            valuesJson = SkillJson.values(values).toString(), evidenceJson = Arr(lineIds).toString(), generatedAt = now(), manual = true)
        val event = DigestPrompt.ParsedEvent(lineIds, start, end, scene(kind), title, written + suffix, highlights.map { it.text }, parts.people, null, null, null, false)
        val items = decided.map { DigestPrompt.ParsedItem(0, "决定", null, it.text, null, null, null, it.lineIds.firstOrNull(), !it.mine) } +
            todos.mapNotNull { a ->
                // 明确归别人的不是用户的待办；安排给全体、听课的人或没写清是谁的，放进“待确认”由用户决定。
                val self = a.claim.who == "我"
                if (file && (a.kind == TopicTodoKind.Promised || a.claim.who !in SHARED && !self)) {
                    DigestPrompt.ParsedItem(0, "约定", when {
                        self -> "我答应别人"
                        a.kind == TopicTodoKind.Promised && a.claim.who !in SHARED -> "别人答应我"
                        else -> null
                    }, a.claim.text, a.claim.due.ifBlank { null }, a.dueAt, a.claim.who.ifBlank { null },
                        a.claim.lineIds.firstOrNull(), !(self && a.claim.mine))
                } else if (!self && a.claim.who !in SHARED) null else DigestPrompt.ParsedItem(0, "待办",
                    if (a.kind == TopicTodoKind.Promised) "我答应别人" else "我要做", a.claim.text, a.claim.due.ifBlank { null }, a.dueAt,
                    if (self) "我" else null, a.claim.lineIds.firstOrNull(), !(self && a.claim.mine))
            }
        // 文件中的建议只作备忘，不能变成用户的待办。明确标记的要点也保留原话依据。
        val memos = if (!file) emptyList() else (advice.map { it.claim.text to it.claim.lineIds } +
            notes.filter { it.marked }.map { it.text to it.lineIds }).map { (text, ids) ->
            DigestPrompt.ParsedItem(0, "备忘", null, text, null, null, null, ids.firstOrNull(), false)
        }
        return TopicBlockSummary(written + suffix, card, event, items + memos)
    }
    private val SHARED = setOf("", "学员", "全体", "大家", "所有人")
}
