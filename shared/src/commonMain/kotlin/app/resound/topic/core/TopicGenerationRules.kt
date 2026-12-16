package app.resound.topic.core

import app.resound.prompts.BuiltinPromptTemplates
import app.resound.topic.*
import app.resound.skills.*
import app.resound.skills.core.*
import app.resound.digest.core.*
import app.resound.net.Arr as JSONArray
import app.resound.net.Obj as JSONObject
import kotlin.math.ceil
object TopicGenerationRules {
    /** 卡 227：专题标题取第一件有标题的事；模型没给标题时解析出的“未命名”不算。整理中的暂定标题和最后合成用同一规则。 */
    fun eventTitle(events: List<app.resound.digest.core.DigestPrompt.ParsedEvent>): String? =
        events.firstNotNullOfOrNull { e -> e.title.trim().takeIf { it.isNotEmpty() && it != "未命名" } }
    val DIGEST_SUFFIX get() = BuiltinPromptTemplates.render("topic.digest_suffix")
    fun scriptInput(context: String, lines: List<TranscriptLineData>, words: List<String>): String =
        context + "\n" + DigestPrompt.withHotwords(lines.joinToString("\n") { "[L${it.id}] ${DigestPrompt.speaker(it)}：${it.text}" }, words)
    /** 输入在平台边界按旧宽容语法规范化；这里只校验纪要字段。 */
    fun parseScript(json: String): Pair<String, String> {
        val value = JSONObject(json)
        val clean = value.optString("organized").trim()
        val raw = value.optString("verbatim").trim()
        require(clean.isNotBlank() && raw.isNotBlank())
        return clean to raw
    }

    private fun marks(g: TopicGroup) = g.marks.map { app.resound.marks.MarkRules.create(it.at, app.resound.marks.MarkRange(), null, "Topic", it.at) }
    /** 落在用户标的重点里的原话；[stored] 是在别处（录音、回放）标的。 */
    fun markedIds(g: TopicGroup, lines: List<TranscriptLineData>, stored: List<app.resound.marks.MarkRow>): Set<Long> = (marks(g) + stored).let { all ->
        lines.filter { l -> all.any { app.resound.marks.MarkRules.overlaps(it.startAt, it.endAt, l.startAt, l.endAt) } }.mapTo(HashSet()) { it.id } }
    fun context(g: TopicGroup, lines: List<TranscriptLineData>, marks: List<app.resound.marks.MarkRow> = marks(g),
        databaseIds: Boolean = true): String {
        val metadata = JSONObject().put("kind", g.row.kind).put("name", g.row.name ?: JSONObject.NULL)
        val markContext = app.resound.marks.MarkPrompt.context(marks, lines, databaseIds)
        return BuiltinPromptTemplates.render("topic.context", "TOPIC_JSON" to metadata.toString(), "MARK_CONTEXT" to markContext)
    }

    fun synthesize(g: TopicGroup, events: List<DigestPrompt.ParsedEvent>, lineCount: Int, acceptedCount: Int, model: String, now: () -> Long): MemoryEventData {
        val row = g.row
        val kind = TopicKind.valueOf(row.kind)
        val start = g.spans.minOf { it.startAt }; val end = g.spans.maxOf { requireNotNull(it.endAt) }
        val missing = lineCount > 0 && acceptedCount != lineCount
        val summary = events.map { it.summary }.filter { it.isNotBlank() }.distinct().joinToString("\n\n")
            .ifBlank { "这段专题没有可用的转写原话" } + if (missing) "\n部分原话被模型拒收，未纳入本次整理；原话仍保留。" else ""
        val event = MemoryEventData(startAt = start, endAt = end, scene = events.firstOrNull()?.scene ?: "其他",
            title = row.name ?: eventTitle(events) ?: kind.title, summary = summary,
            pointsJson = JSONArray(events.flatMap { it.points }.distinct()).toString(), peopleJson = JSONArray(events.flatMap { it.people }.distinct()).toString(),
            place = events.firstNotNullOfOrNull { it.place }, emotion = events.firstNotNullOfOrNull { it.emotion }, intensity = events.mapNotNull { it.intensity }.maxOrNull(),
            important = events.any { it.important }, createdAt = now(), model = model, starred = row.starred,
            starredAt = now().takeIf { row.starred })
        return event
    }
    fun scriptCard(g: TopicGroup, organized: List<String>, verbatim: List<String>, lineIds: List<Long>, now: () -> Long): SkillCardData {
        val clean = organized.joinToString("\n\n").ifBlank { "没有可用的转写原话" }
        val raw = verbatim.joinToString("\n\n").ifBlank { "没有可用的转写原话" }
        val fields = listOf(SkillField("organized", "整理版", FieldType.Paragraph, "保留本人说法", true),
            SkillField("verbatim", "原话版", FieldType.Paragraph, "只补标点、分段", true),
            SkillField("organized_size", "整理版字数与时长", FieldType.Text, "本地统计"),
            SkillField("verbatim_size", "原话版字数与时长", FieldType.Text, "本地统计"))
        val values = linkedMapOf("organized" to FieldValue(text = clean), "verbatim" to FieldValue(text = raw),
            "organized_size" to FieldValue(text = scriptSize(if (organized.isEmpty()) "" else clean)),
            "verbatim_size" to FieldValue(text = scriptSize(if (verbatim.isEmpty()) "" else raw)))
        val start = g.spans.minOf { it.startAt }
        return SkillCardData(skillId = "topic_script", skillVersion = 1, skillName = "口播稿", icon = "mic",
            date = SkillSchedule.date(start).toEpochDays().toLong(), entity = "topic:${g.row.id}", at = start,
            endAt = g.spans.maxOf { it.endAt!! }, title = g.row.name ?: "口播稿", summary = "整理版与原话版",
            fieldsJson = SkillJson.fields(fields).toString(), valuesJson = SkillJson.values(values).toString(),
            evidenceJson = JSONArray(lineIds).toString(), generatedAt = now(), manual = true)
    }
        val SCRIPT_PROMPT get() = BuiltinPromptTemplates.render("topic.script_system")
        fun scriptSize(text: String): String {
            val count = Regex("[\\p{L}\\p{Nd}]").findAll(text.replace("★ 重点", "")).count()
            return "$count 字 · 约念 ${ceil(count / 220.0).toInt()} 分钟"
        }

}
