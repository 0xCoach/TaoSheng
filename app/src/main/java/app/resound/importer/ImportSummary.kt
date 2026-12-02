package app.resound.importer

import app.resound.prompts.BuiltinPromptTemplates
import app.resound.diagnostics.FailureNotes

import app.resound.data.MemoryItemEntity

import app.resound.data.TranscriptLineEntity
import app.resound.digest.*
import app.resound.skills.*
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import app.resound.topic.core.*

internal data class ImportTodo(val content: String, val lineId: Long)
internal data class ImportSummaryResult(val card: SkillCardRow, val todos: List<ImportTodo>)

/** 不按行数截掉尾部；时间/字符双上限，跨块附带上一句作为上下文。 */
internal object ImportChunks {
    const val MILLIS = 25 * 60_000L
    const val CHARS = 18_000
    fun split(lines: List<TranscriptLineEntity>): List<List<TranscriptLineEntity>> {
        val chunks = mutableListOf<MutableList<TranscriptLineEntity>>()
        var chars = 0
        for (line in lines.sortedWith(compareBy({ it.startAt }, { it.id }))) {
            val chunk = chunks.lastOrNull()
            if (chunk == null || (chunk.isNotEmpty() && (line.startAt - chunk.first().startAt >= MILLIS || chars + line.text.length + 100 > CHARS))) {
                chunks += mutableListOf<TranscriptLineEntity>(); chars = 0
            }
            chunks.last() += line; chars += line.text.length + 100
        }
        return chunks
    }
}

internal class ImportSummary(
    private val template: (ImportKind) -> Pair<Skill, String>,
    private val request: suspend (String, String) -> LlmReply,
    private val now: () -> Long = System::currentTimeMillis,
    private val session: TopicProcessingSession? = null,
    private val callName: suspend (Long) -> String? = { null },
) {
    suspend fun generate(record: ImportRecordRow, lines: List<TranscriptLineEntity>, existing: List<MemoryItemEntity> = emptyList(), extraContext: String = ""): ImportSummaryResult {
        val promptFileName = if (record.kind == ImportKind.Call.name) callName(record.id) ?: CallNamePolicy.prompt(
            CallFileNames.parse(record.fileName,null,null,null,kotlinx.datetime.TimeZone.of(SKILL_ZONE(record.startAt).id)).name) else record.fileName
        val (skill, instructions) = template(ImportKind.valueOf(record.kind))
        val date = Instant.ofEpochMilli(record.startAt).atZone(SKILL_ZONE(record.startAt)).toLocalDate()
        val indexed = lines.associateBy { "L${it.id}" }
        val input = SkillInput("", indexed)
        val existingData = JSONArray(existing.filter { !it.deleted }.map { JSONObject().put("content", it.content).put("status", it.status).put("line", "L${it.lineId}") }).toString()
        val system = SkillPrompt.system(skill, instructions, date) + BuiltinPromptTemplates.render("import.summary_suffix")
        val todos = linkedMapOf<Pair<Long, String>, ImportTodo>()
        val leaves = mutableListOf<JSONObject>()
        fun parse(text: String): JSONObject {
            val json = try { JSONObject(text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```")) }
                catch (caught: Exception) {
                    FailureNotes.record("importer/ImportSummary.kt:52", caught)
                    throw LlmException(LlmError.Format) }
            if (json.optJSONArray("cards")?.length() != 1) throw LlmException(LlmError.Format)
            json.optJSONArray("todos")?.let { list -> repeat(list.length()) { i ->
                val todo = list.optJSONObject(i) ?: return@repeat
                val line = indexed[todo.optString("line")] ?: return@repeat
                val content = todo.optString("content").trim()
                if (line.speakerName == "我" && content.isNotBlank()) todos[line.id to content] = ImportTodo(content, line.id)
            } }
            // 时段由文件给定，不能让模型解析午夜失败或把多日录音压进一天。
            json.getJSONArray("cards").getJSONObject(0).put("at", "00:00").put("end", JSONObject.NULL).put("entity", "import:${record.id}")
            SkillOutput.parse(json.toString(), skill, date, input, now(), true).rows.singleOrNull()
                ?: throw LlmException(LlmError.Format)
            return json
        }
        fun preview(text: String): String {
            val card = SkillOutput.parse(parse(text).toString(), skill, date, input, now(), true).rows.single()
            val values = SkillJson.values(JSONObject(card.valuesJson))
            return buildString {
                appendLine(card.summary)
                skill.fields.forEach { field -> values[field.key]?.let { v ->
                    val body = listOfNotNull(v.text) + v.items + v.quotes.map { it.text }
                    if (body.isNotEmpty()) { appendLine(field.label); body.forEach { appendLine(it) } }
                } }
            }.trim()
        }
        suspend fun ask(data: String): JSONObject {
            val inputText = BuiltinPromptTemplates.render(
                "import.summary_user", "CONTEXT" to extraContext, "EXISTING_TODOS" to existingData, "DATA" to data,
            )
            val user = SkillInputs.user(SkillInput(inputText, indexed), emptyList())
            var reply: LlmReply? = null
            val validate: (String) -> Unit = { text ->
                try { parse(text); reply?.diagnostics?.parsed(empty = false) }
                catch (e: LlmException) { reply?.diagnostics?.parsed(empty = text.isBlank(), error = e.type); throw e }
            }
            // 这里会把太慢/截断的一块切小重试（splitRead / splitTopicRead），先不切备用模型。
            val call: suspend (String, String) -> String = { a, b -> kotlinx.coroutines.withContext(app.resound.digest.LlmSplitsOnSlow) { request(a, b) }.also { reply = it }.content }
            val content = session?.request(system, user, call, validate, ::preview) ?: call(system, user)
            return parse(content)
        }
        val chunks = if (session != null) TopicProcessingRules.chunks(lines, { line, text -> line.copy(text = text) }) { it.text } else ImportChunks.split(lines)
        session?.phase("整理纪要", chunks.size)
        for ((i, chunk) in chunks.withIndex()) {
            val previous = chunks.getOrNull(i - 1)?.lastOrNull()
            val read: suspend (List<TranscriptLineEntity>) -> JSONObject = { part ->
                val text = buildString {
                    appendLine(BuiltinPromptTemplates.render(
                        "import.block_header", "FILE_NAME" to promptFileName, "BLOCK_NUMBER" to (i + 1).toString(),
                        "BLOCK_COUNT" to chunks.size.toString(), "START" to SkillInputs.time(part.first().startAt),
                        "END" to SkillInputs.time(part.maxOf { it.endAt }),
                    ))
                    previous?.let {
                        appendLine(BuiltinPromptTemplates.render(
                            "import.previous_line", "LINE_ID" to it.id.toString(),
                            "SPEAKER" to SkillInputs.speaker(it), "LINE_TEXT" to it.text,
                        ))
                    }
                    part.forEach { appendLine("[L${it.id}] ${SkillInputs.time(it.startAt)} ${SkillInputs.speaker(it)}：${it.text}") }
                }
                ask(text)
            }
            leaves += session?.splitRead(chunk, read) ?: splitTopicRead(chunk, {
                it is LlmException && it.type in setOf(LlmError.Format, LlmError.TooSlow, LlmError.Truncated)
            }, read)
            session?.advance()
        }
        // 没有可转写原话仍保存一份明确说明的纪要，不伪造会议内容。
        if (leaves.isEmpty()) leaves += JSONObject().put("cards", JSONArray().put(JSONObject()
            .put("entity", "import:${record.id}").put("title", skill.name).put("summary", "这份录音没有可用的转写原话")
            .put("at", "00:00").put("end", JSONObject.NULL).put("values", JSONObject().apply {
                skill.fields.filter { it.required }.forEach { put(it.key, "没有可用的转写原话，无法提取内容") }
            })))
        var level = leaves.toList()
        // 多级合成限制单次上下文；结论/行动另在下方合并，汇总模型不能把它们删掉。
        while (level.size > 1) {
            val groups: List<List<JSONObject>> = if (session != null) TopicProcessingRules.summaryGroups(level) else buildList<MutableList<JSONObject>> {
            for (part in level) {
                if (isEmpty() || last().size >= 4 ||
                    (last().size >= 2 && last().sumOf { it.toString().length } + part.toString().length > ImportChunks.CHARS)) add(mutableListOf())
                last() += part
            }
            }
            session?.phase("汇总纪要", groups.size)
            level = groups.map { group ->
                val result = if (group.size == 1) group.single() else ask(BuiltinPromptTemplates.render("import.combine_user") + JSONArray(group).toString())
                session?.advance()
                result
            }
        }
        val parsed = SkillOutput.parse(level.single().toString(), skill, date, input, now(), true).rows.single()
        val values = SkillJson.values(JSONObject(parsed.valuesJson)).toMutableMap()
        // 机器合并保留各块决定/约定/行动/作业；不会仅依赖末次模型的记忆。
        for (field in skill.fields.filter { it.type == FieldType.Checklist || it.key in setOf("decisions", "agreements", "conclusion") }) {
            val parts = leaves.map { SkillOutput.parse(it.toString(), skill, date, input, now(), true).rows.single() }
                .mapNotNull { SkillJson.values(JSONObject(it.valuesJson))[field.key] }
            val current = values[field.key] ?: FieldValue()
            values[field.key] = if (field.type == FieldType.Paragraph) current.copy(text =
                (listOfNotNull(current.text) + parts.mapNotNull { it.text }).distinct().joinToString("\n"))
            else {
                val items = (current.items + parts.flatMap { it.items }).distinct()
                current.copy(items = items, checked = if (field.type == FieldType.Checklist) items.map { false } else emptyList())
            }
        }
        if (session != null) {
            val leafValues = leaves.map { SkillOutput.parse(it.toString(), skill, date, input, now(), true).rows.single() }
                .map { SkillJson.values(JSONObject(it.valuesJson)) }
            values.putAll(TopicFactMerge.values(skill.fields, values, leafValues))
        }
        return ImportSummaryResult(parsed.copy(entity = "import:${record.id}", at = record.startAt, endAt = record.endAt,
            valuesJson = SkillJson.values(values).toString()), todos.values.toList())
    }
}
