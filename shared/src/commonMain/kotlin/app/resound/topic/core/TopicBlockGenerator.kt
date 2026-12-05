@file:OptIn(kotlin.time.ExperimentalTime::class)
package app.resound.topic.core

import app.resound.prompts.BuiltinPromptTemplates
import app.resound.digest.core.*
import app.resound.skills.*
import app.resound.skills.core.*
import app.resound.topic.TopicKind
import app.resound.net.Obj
import app.resound.net.Arr
import kotlinx.datetime.*
import kotlin.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable data class TopicBlockSummary(val text: String, val card: SkillCardData? = null)

/** 请求、时钟、时区与提示词由平台注入；导入长录音的 ImportSummary 不走这里。 */
class TopicBlockGenerator(
    private val digestTemplate: () -> String,
    private val summaryTemplate: (TopicKind) -> Pair<Skill, String>,
    private val request: suspend (String, String) -> String,
    private val hotwords: () -> List<String>,
    private val now: () -> Long,
    private val zone: () -> TimeZone,
    private val appName: String,
) {
    fun words(g: TopicGroup) = (hotwords() + TopicPolicy.words(g.row.name)).distinct()
    fun promptKey(g: TopicGroup): String = digestTemplate() + when (val kind = TopicKind.valueOf(g.row.kind)) {
        TopicKind.Normal -> NORMAL_SUMMARY
        TopicKind.Script -> TopicGenerationRules.SCRIPT_PROMPT
        else -> summaryTemplate(kind).let { (skill, prompt) -> "$skill\n$prompt" }
    }
    private fun date(at: Long) = Instant.fromEpochMilliseconds(at).toLocalDateTime(zone()).date
    private fun prior(lines: List<TranscriptLineData>) = if (lines.isEmpty()) "" else
        BuiltinPromptTemplates.render("topic.previous", "LINES" to lines.joinToString("\n") { "${DigestPrompt.speaker(it)}：${it.text}" })
    // 汇总只写整场的标题、摘要和单段文字（主题、结论）；列表由各块逐条合并，汇总回答因此很短，不会被长度上限截断。
    private fun headline(kind: TopicKind): Skill = summaryTemplate(kind).first.let { s ->
        s.copy(fields = s.fields.filter { it.type == FieldType.Text || it.type == FieldType.Paragraph }) }
    private fun parseCard(text: String, kind: TopicKind, g: TopicGroup, lines: List<TranscriptLineData>): SkillCardData {
        // 汇总阶段（没有原话）只解析整场字段；原话引用和列表随后由 TopicFactMerge 从各分块合并回来。
        val skill = if (lines.isNotEmpty()) summaryTemplate(kind).first else headline(kind)
        // 先在本地把回答整理成一张合格的卡（补收尾、合并多张、对上键名），再按原规则解析。
        val json = Obj(TopicCardFormat.normalize(text, skill.fields, g.row.name ?: kind.title, single = lines.isEmpty()))
        json.getJSONArray("cards").getJSONObject(0).put("entity", "topic:${g.row.id}")
        return SkillOutput.parse(json.toString(), skill, date(g.spans.first().startAt),
            SkillInput("", lines.associateBy { "L${it.id}" }), now(), true).rows.singleOrNull()
            // 本地补救后仍拿不出卡属于模型回答不合格，交给格式处理，不能落成“本地处理未完成”。
            ?: throw SkillFormatException()
    }
    // 专题每次只要一张卡：字段表之外再给出具体键名的结构，避免“最多几张”“类型名当键”之类的误读。
    private fun summarySystem(kind: TopicKind, g: TopicGroup, whole: Boolean = false): String = summaryTemplate(kind).let { (full, instructions) ->
        val skill = if (whole) headline(kind) else full
        SkillPrompt.system(skill.copy(maxCardsPerDay = 1), instructions, date(g.spans.first().startAt), appName) +
            BuiltinPromptTemplates.render(if (whole) "topic.summary_card_suffix" else "topic.card_suffix", "SKELETON" to TopicCardFormat.skeleton(skill.fields))
    }
    suspend fun block(g: TopicGroup, lines: List<TranscriptLineData>, previous: List<TranscriptLineData>,
        todoContext: String, extra: String, unseparated: Set<Long>, session: TopicProcessingSession): TopicBlockResult {
        val kind = TopicKind.valueOf(g.row.kind)
        val events = mutableListOf<DigestPrompt.ParsedEvent>()
        val items = mutableListOf<DigestPrompt.ParsedItem>()
        val cards = mutableListOf<SkillCardData>()
        val organized = mutableListOf<String>(); val verbatim = mutableListOf<String>()
        val visibleLines = if (kind == TopicKind.Training) lines.map { it.copy(speakerName = null, speakerTag = null) } else lines
        val chunks = TopicProcessingRules.chunks(visibleLines, { line, text -> line.copy(text = text) }) { it.text }
        val header = TopicGenerationRules.context(g, lines) + "\n$extra\n" + prior(previous)
        session.phase("提取要点", chunks.size)
        for (chunk in chunks) {
            val results = session.splitRead(chunk) { part ->
                val plain = DigestPrompt.transcript(part, zone(), if (kind == TopicKind.Training) part.map { it.segmentId }.toSet() else unseparated).first
                val mapping = part.mapIndexed { i, line -> "L${line.id}=[${i + 1}]" }.joinToString("、")
                val user = BuiltinPromptTemplates.render(
                    "topic.digest_user", "HEADER" to header, "LINE_MAPPING" to mapping, "TODO_CONTEXT" to todoContext,
                ) + DigestPrompt.withHotwords(plain, words(g))
                val system = DigestPrompt.system(digestTemplate(), date(part.first().startAt), appName) + TopicGenerationRules.DIGEST_SUFFIX
                val requireEvidence = app.resound.digest.core.DigestEvidence.required(system)
                val text = session.request(system, user, request, { DigestPrompt.parse(it, part, zone(), unseparated, requireEvidence) })
                DigestPrompt.parse(text, part, zone(), unseparated, requireEvidence)
            }
            results.forEach { events += it.first; items += it.second }; session.advance()
        }
        // 普通专题的事件要点本身即纪要分段，不再重复提取同样的要点。
        if (kind != TopicKind.Normal) {
            session.phase(if (kind == TopicKind.Script) "整理口播稿" else "整理纪要", chunks.size)
            for (chunk in chunks) {
                session.splitRead(chunk) { part ->
                    val text = part.joinToString("\n") { "[L${it.id}] ${clock(it.startAt, zone(), true)} ${DigestPrompt.speaker(it)}：${it.text}" }
                    val user = "$header\n$todoContext\n" + DigestPrompt.withHotwords(text, words(g))
                    if (kind == TopicKind.Script) {
                        val raw = session.request(TopicGenerationRules.SCRIPT_PROMPT, user, request, { TopicGenerationRules.parseScript(it) })
                        val parsed = TopicGenerationRules.parseScript(raw); organized += parsed.first; verbatim += parsed.second
                    } else {
                        val visible = if (kind == TopicKind.Training) part.map { it.copy(speakerName = null, speakerTag = null) } else part
                        val raw = session.request(summarySystem(kind, g), user, request, { parseCard(it, kind, g, visible) })
                        // 没有打点的片段不应出现“★ 重点”；行号只放在引用里，不留在文字中。
                        // 记下这张卡对应的原话时间，汇总时据此把列表按时间分段。
                        cards += TopicCardFormat.clean(parseCard(raw, kind, g, visible), TopicGenerationRules.marked(g, part))
                            .copy(at = part.first().startAt, endAt = part.last().endAt)
                    }
                }
                session.advance()
            }
        }
        return TopicBlockResult(events, items, cards, organized, verbatim, lines.map { it.id })
    }
    suspend fun summarize(g: TopicGroup, results: List<TopicBlockResult>, missing: String, session: TopicProcessingSession): TopicBlockSummary {
        val kind = TopicKind.valueOf(g.row.kind)
        val leaves = results.flatMap { it.cards }
        val chunks = when (kind) {
            TopicKind.Normal -> results.map { it.events.joinToString("\n") { e -> e.summary + "\n" + e.points.joinToString("\n") } }
            TopicKind.Script -> results.map { Obj().put("organized", it.organized.joinToString("\n\n")).put("verbatim", it.verbatim.joinToString("\n\n")).toString() }
            // 交给模型的分块卡用和它要写的同一种格式；内部存储格式（text/items/quotes 对象）会被模型照抄回来。
            // 只给各块的标题、摘要和单段文字：列表在本地合并，给了模型会照抄一遍，长专题因此撞上输出上限。
            else -> leaves.map { Obj().put("title", it.title).put("summary", it.summary).put("values",
                Obj(TopicCardFormat.output(headline(kind).fields, SkillJson.values(Obj(it.valuesJson))).toString())).toString() }
        }.filter { it.isNotBlank() }
        val system = when (kind) {
            TopicKind.Normal -> NORMAL_SUMMARY
            TopicKind.Script -> TopicGenerationRules.SCRIPT_PROMPT
            else -> summarySystem(kind, g, whole = true)
        }
        fun validate(raw: String) { when (kind) {
            TopicKind.Normal -> require(Obj(raw).getString("summary").isNotBlank())
            TopicKind.Script -> TopicGenerationRules.parseScript(raw)
            else -> parseCard(raw, kind, g, emptyList())
        } }
        suspend fun ask(parts: List<String>): String = session.request(system,
            BuiltinPromptTemplates.render("topic.summary_user", "TOPIC_NAME" to (g.row.name ?: kind.title),
                "PARTS" to parts.joinToString("\n\n")), request, ::validate)
        fun long(level: List<String>) = level.size > 6 && level.sumOf { it.length } > TopicBlocks.SUMMARY_CHARS
        // 进度按预计调用次数显示：第一层分组数 + 最后一次合成（更长的会议可能再多一层）。
        session.phase("汇总纪要", if (long(chunks)) TopicBlocks.summaryGroups(chunks) { it }.count { it.size > 1 } + 1 else 1)
        // 汇总回答不合格或被拒收时不让整场失败：退回由各块结果在本地拼出纪要。网络等暂时故障照常上抛，稍后再试。
        val raw = if (chunks.isEmpty()) null else try {
            // 小于 12000 字一次；超长按字数装满一组（约 12000 字）再合并，逐层收敛，避免无界上下文。
            var level = chunks
            while (long(level)) {
                level = TopicBlocks.summaryGroups(level) { it }.map { if (it.size == 1) it.single() else ask(it).also { session.advance() } }
            }
            ask(level)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            if (session.kind(e) !in setOf(TopicFailureKind.Format, TopicFailureKind.Capacity)) throw e
            app.resound.diagnostics.FailureNotes.record("topic/core/TopicBlockGenerator:summary-local", e)
            null
        }
        val suffix = missing.takeIf { it.isNotBlank() }?.let { "\n\n未整理时段：\n$it" }.orEmpty()
        val summary = when (kind) {
            TopicKind.Normal -> TopicBlockSummary((raw?.let { Obj(it).getString("summary") }
                ?: chunks.joinToString("\n\n").ifBlank { "这段专题没有可用的转写原话" }) + suffix)
            TopicKind.Script -> {
                // 原话版由分块原样拼接，禁止汇总丢失原话；整理版使用汇总结果。
                val card = TopicGenerationRules.scriptCard(g, raw?.let { listOf(TopicGenerationRules.parseScript(it).first) } ?: results.flatMap { it.organized }, results.flatMap { it.verbatim }, results.flatMap { it.lineIds }, now)
                TopicBlockSummary(card.summary + suffix, card.copy(summary = card.summary + suffix))
            }
            else -> {
                val card = raw?.let { parseCard(it, kind, g, emptyList()) } ?: localCard(g, kind, leaves)
                val fields = summaryTemplate(kind).first.fields
                // 汇总写出的结论保留；列表按时间合并各块、去掉重复，并记下每条所属的时间段。
                val merged = TopicFactMerge.values(fields, SkillJson.values(Obj(card.valuesJson)), leaves.map { SkillJson.values(Obj(it.valuesJson)) }, keepWritten = raw != null)
                    .toMutableMap()
                val labels = sections(g, leaves)
                val lists = fields.filter { it.type == FieldType.Bullets || it.type == FieldType.Checklist }
                val kept = lists.associate { field ->
                    val pairs = leaves.indices.flatMap { i -> SkillJson.values(Obj(leaves[i].valuesJson))[field.key]?.items.orEmpty().map { it to labels[i] } }
                    field.key to TopicCardFormat.keep(pairs.map { it.first }).map { pairs[it] }
                }
                // 每个时间段再整理一次：要点合并成几条并写一句概括；决定、行动只合并同一件事。失败就保留这一段的原列表。
                val order = labels.distinct()
                val local = order.associateWith { label -> lists.associate { f -> f.key to kept.getValue(f.key).filter { it.second == label }.map { it.first } } }
                val worth = order.filter { label -> order.size > 1 || lists.any { f -> f.key !in FACT_KEYS && f.type == FieldType.Bullets && local.getValue(label)[f.key].orEmpty().size > SECTION_POINTS } }
                if (worth.isNotEmpty()) session.phase("整理各时段", worth.size)
                val tidy = worth.associateWith { label -> section(kind, g, lists, local.getValue(label), session).also { session.advance() } }
                for (field in lists) {
                    val rows = order.flatMap { label ->
                        val t = tidy[label]
                        val heading = t?.summary?.let { "$label｜$it" } ?: label
                        (t?.values?.get(field.key) ?: local.getValue(label).getValue(field.key)).map { it to heading }
                    }
                    if (rows.isEmpty()) continue
                    val old = merged[field.key] ?: FieldValue()
                    merged[field.key] = old.copy(items = rows.map { it.first }, sections = rows.map { it.second },
                        checked = if (field.type == FieldType.Checklist) rows.map { false } else emptyList())
                }
                val complete = card.copy(at = g.spans.minOf { it.startAt }, endAt = g.spans.maxOf { it.endAt!! }, entity = "topic:${g.row.id}",
                    summary = card.summary + suffix, valuesJson = SkillJson.values(merged).toString(),
                    evidenceJson = Arr(results.flatMap { it.lineIds }.distinct()).toString())
                TopicBlockSummary(complete.summary, complete)
            }
        }
        session.advance()
        return summary
    }
    /**
     * 每张分块卡所属的时间段：从专题开始每 [SECTION_MINUTES] 分钟一段，标签取该段内各卡的实际起止时刻。
     * 旧检查点里的分块卡没有记录原话时间（都在同一时刻），只会得到一段，界面照常平铺。
     */
    private fun sections(g: TopicGroup, leaves: List<SkillCardData>): List<String> {
        val start = g.spans.minOf { it.startAt }; val size = SECTION_MINUTES * 60_000L
        val bucket = leaves.map { ((it.at - start).coerceAtLeast(0) / size).toInt() }
        val label = bucket.distinct().associateWith { b ->
            val inside = leaves.indices.filter { bucket[it] == b }
            "${clock(inside.minOf { leaves[it].at }, zone())}–${clock(inside.maxOf { leaves[it].endAt ?: leaves[it].at }, zone())}"
        }
        return bucket.map { label.getValue(it) }
    }
    private class SectionTidy(val summary: String, val values: Map<String, List<String>>)
    /** 一个时间段的列表交给模型整理一次；回答不合格或被拒收返回 null，由调用处保留原列表。 */
    private suspend fun section(kind: TopicKind, g: TopicGroup, lists: List<SkillField>, items: Map<String, List<String>>,
        session: TopicProcessingSession): SectionTidy? {
        val present = lists.filter { items[it.key].orEmpty().isNotEmpty() }
        if (present.isEmpty()) return null
        fun names(fs: List<SkillField>) = fs.joinToString("、") { "${it.key}（${it.label}）" }.ifEmpty { "无" }
        val (merge, keep) = present.partition { it.type == FieldType.Bullets && it.key !in FACT_KEYS }
        val system = BuiltinPromptTemplates.render("topic.section_system", "KIND" to kind.title, "MAX" to SECTION_POINTS.toString(),
            "COMPRESS" to names(merge), "KEEP" to names(keep),
            "SKELETON" to TopicCardFormat.sectionSkeleton(present.map { it.key }))
        val user = Obj().apply { present.forEach { put(it.key, Arr(items.getValue(it.key))) } }.toString()
        // 只认条数没变多、也没整个丢掉的字段；对不上的字段由调用处保留原列表。至少要有概括。
        // 合并后仍超过上限也照用：已经去掉了重复，再硬截会丢内容。
        fun parse(raw: String): SectionTidy {
            val tidy = TopicCardFormat.section(raw, present.map { it.key })
            return SectionTidy(tidy.first, tidy.second.filter { (key, got) -> got.size in 1..items.getValue(key).size })
        }
        return try { parse(session.request(system, user, request, { parse(it) })) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            if (session.kind(e) !in setOf(TopicFailureKind.Format, TopicFailureKind.Capacity)) throw e
            app.resound.diagnostics.FailureNotes.record("topic/core/TopicBlockGenerator:section-local", e)
            null
        }
    }
    /** 汇总失败时用各块卡在本地合成：标题取第一块，摘要按时间拼接；字段由调用处的 TopicFactMerge 合并。 */
    private fun localCard(g: TopicGroup, kind: TopicKind, leaves: List<SkillCardData>): SkillCardData {
        if (leaves.isEmpty()) return emptyCard(g, kind)
        val fields = summaryTemplate(kind).first.fields
        val parsed = leaves.map { SkillJson.values(Obj(it.valuesJson)) }
        // 单行的主题类字段取第一块；段落、列表、原话由调用处与各块合并。
        val texts = fields.filter { it.type == FieldType.Text }
            .associate { f -> f.key to FieldValue(text = parsed.firstNotNullOfOrNull { it[f.key]?.text }) }
        return emptyCard(g, kind).copy(title = g.row.name ?: leaves.first().title,
            summary = leaves.map { it.summary }.filter { it.isNotBlank() }.distinct().joinToString("\n"),
            valuesJson = SkillJson.values(texts).toString(), manual = true)
    }
    private fun emptyCard(g: TopicGroup, kind: TopicKind): SkillCardData {
        val skill = summaryTemplate(kind).first
        return SkillCardData(skillId = skill.id, skillVersion = skill.version, skillName = skill.name, icon = skill.icon,
            date = date(g.spans.first().startAt).toEpochDays().toLong(), entity = "topic:${g.row.id}", at = g.spans.first().startAt,
            endAt = g.spans.last().endAt, title = g.row.name ?: kind.title, summary = "这段专题没有可用的转写原话",
            fieldsJson = SkillJson.fields(skill.fields).toString(), valuesJson = "{}", evidenceJson = "[]", generatedAt = now(), manual = true)
    }
    companion object {
        val NORMAL_SUMMARY get() = BuiltinPromptTemplates.render("topic.normal_summary_system")
        /** 纪要列表分段的长度：半小时一段，两小时的专题约四段。 */
        const val SECTION_MINUTES = 30
        /** 每段要点最多几条。 */
        const val SECTION_POINTS = 5
        /** 只合并同一件事、不压缩条数的列表：决定与约定（勾选清单本来就不压缩）。 */
        val FACT_KEYS = setOf("decisions", "agreements")
    }
}
