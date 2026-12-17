@file:OptIn(kotlin.time.ExperimentalTime::class)
package app.resound.topic.core

import app.resound.diagnostics.FailureNotes
import app.resound.digest.core.*
import app.resound.marks.MarkPrompt
import app.resound.marks.MarkRow
import app.resound.net.Obj
import app.resound.prompts.BuiltinPromptTemplates
import app.resound.skills.*
import app.resound.skills.core.*
import app.resound.topic.TopicKind
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.*
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** 只影响本次生成，不改变专题存储或观察结果。 */
enum class NotesMode { Topic, File, ShortFile }

/** [event]、[items] 由整场笔记得出；口播稿为空，沿用各块的事件与条目。 */
@Serializable data class TopicBlockSummary(val text: String, val card: SkillCardData? = null,
    val event: DigestPrompt.ParsedEvent? = null, val items: List<DigestPrompt.ParsedItem> = emptyList())

/**
 * 请求、时钟、时区与提示词由平台注入。
 * 口播稿逐块整理再合成；其他专题每段原话只读一遍记成笔记，最后编排一次目录，正文在本地拼装（见 [TopicNotes]）。
 */
class TopicBlockGenerator(
    private val digestTemplate: () -> String,
    private val cardSkill: (TopicKind) -> Skill,
    private val request: suspend (String, String) -> String,
    private val hotwords: () -> List<String>,
    private val now: () -> Long,
    private val zone: () -> TimeZone,
    private val appName: String,
    private val userRules: () -> String = { "" },
    private val mode: NotesMode = NotesMode.Topic,
) {
    internal val file get() = mode != NotesMode.Topic
    private fun kind(g: TopicGroup) = TopicKind.valueOf(g.row.kind)
    fun words(g: TopicGroup) = (hotwords() + TopicPolicy.words(g.row.name)).distinct()
    fun promptKey(g: TopicGroup): String = when (val kind = kind(g)) {
        TopicKind.Script -> digestTemplate() + TopicGenerationRules.SCRIPT_PROMPT
        else -> notesSystem(kind) + outlineSystem(kind, 0, 0)
    }
    private fun date(at: Long) = Instant.fromEpochMilliseconds(at).toLocalDateTime(zone()).date
    private fun prior(lines: List<TranscriptLineData>) = if (lines.isEmpty()) "" else
        BuiltinPromptTemplates.render("topic.previous", "LINES" to lines.joinToString("\n") { "${DigestPrompt.speaker(it)}：${it.text}" })
    suspend fun block(g: TopicGroup, lines: List<TranscriptLineData>, previous: List<TranscriptLineData>,
        todoContext: String, marks: List<MarkRow>, unseparated: Set<Long>, session: TopicProcessingSession): TopicBlockResult =
        if (kind(g) == TopicKind.Script) script(g, lines, previous, todoContext, marks, unseparated, session)
        else TopicBlockResult(lineIds = lines.map { it.id }, extract = notes(g, lines, previous, marks, unseparated, session))
    suspend fun summarize(g: TopicGroup, results: List<TopicBlockResult>, missing: String, session: TopicProcessingSession): TopicBlockSummary =
        if (kind(g) == TopicKind.Script) scriptSummary(g, results, missing, session) else compose(g, results, missing, session)
    private fun suffix(missing: String) = missing.takeIf { it.isNotBlank() }?.let { "\n\n未整理时段：\n$it" }.orEmpty()

    // ---- 笔记 ----
    private fun label(kind: TopicKind) = if (kind == TopicKind.Normal) "" else kind.title
    private fun notesSystem(kind: TopicKind): String {
        val training = kind == TopicKind.Training
        return DigestPrompt.withUserRules(BuiltinPromptTemplates.render("topic.notes_system", "KIND" to label(kind),
            "PERSON_RULE" to BuiltinPromptTemplates.render(if (training) "topic.notes_person_training" else "topic.notes_person"),
            "WHO_RULE" to BuiltinPromptTemplates.render(if (training) "topic.notes_who_training" else "topic.notes_who")), userRules())
    }
    private fun outlineSystem(kind: TopicKind, chapters: Int, highlights: Int) = BuiltinPromptTemplates.render("topic.outline_system",
        "KIND" to label(kind), "CHAPTERS" to chapters.toString(), "POINTS" to highlights.toString(),
        "SKELETON" to TopicNotes.skeleton(chapters, highlights))
    /** 培训不分说话人，提示词里也不出现；其他专题沿用平常整理的排版（换段、未分离、语音输入都有标注）。 */
    private fun speech(kind: TopicKind, lines: List<TranscriptLineData>, unseparated: Set<Long>) = if (kind == TopicKind.Training)
        lines.mapIndexed { i, l -> "[${i + 1}] ${clock(l.startAt, zone(), true)} ${l.text.replace('\n', ' ')}" }.joinToString("\n")
        else DigestPrompt.transcript(lines, zone(), unseparated).first
    private suspend fun notes(g: TopicGroup, lines: List<TranscriptLineData>, previous: List<TranscriptLineData>, marks: List<MarkRow>,
        unseparated: Set<Long>, session: TopicProcessingSession): TopicExtract {
        val kind = kind(g); val system = notesSystem(kind)
        val marked = TopicGenerationRules.markedIds(g, lines, marks)
        val chunks = TopicProcessingRules.chunks(lines, { line, text -> line.copy(text = text) }, TopicNotes.READ_CHARS) { it.text }
        session.phase("提取要点", chunks.size)
        var refused: Exception? = null; var read = 0
        val parts = chunks.flatMapIndexed { index, chunk ->
            session.splitRead(chunk, index.takeIf { file }) { part ->
                val picked = part.indices.filter { part[it].id in marked }
                val user = buildString {
                    if (previous.isNotEmpty() && part.first().id == lines.first().id) appendLine("前情：\n" + previous.joinToString("\n") { it.text } + "\n")
                    if (picked.isNotEmpty()) appendLine("用户标的重点：" + picked.joinToString("、") { "[${it + 1}]" } + "\n")
                    append(DigestPrompt.withHotwords("原话：\n" + speech(kind, part, unseparated), if (file) words(g) else hotwords()))
                }
                val rules = if (part.any { !it.voiceInputJson.isNullOrBlank() }) system + "\n\n" + DigestPrompt.VOICE_INPUT_RULES else system
                // 归属仍按原话判断；培训没有声纹归属，待办一律由用户确认。
                val source = if (kind == TopicKind.Training) part.map { it.copy(speakerName = null, speakerTag = null) } else part
                try {
                    TopicNotes.extract(session.request(rules, user, request, { TopicNotes.extract(it, source) }, repair = false), source, marked).also { read++ }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    // 拆到只剩几句仍被拒收：记下这几句没整理，不让整段十分钟都没有笔记。
                    if (file) {
                        // 文件先拆到单句。超时、断网、账号等故障不能冒充内容拒收。
                        if (part.size > 1 || !session.canSkip(e)) throw e
                    } else {
                        if (part.size > TopicNotes.SKIP_LINES || session.kind(e) != TopicFailureKind.Capacity) throw e
                        refused = e
                    }
                    TopicExtract(skipped = listOf(TopicBlockRange(part.first().startAt, part.last().endAt)))
                }
            }.also { session.advance() }
        }
        if (read == 0) refused?.let { throw it }
        val people = if (kind == TopicKind.Training) emptyList() else lines.filter { it.segmentId !in unseparated }.mapNotNull { it.speakerName }.filter { it != "我" }.distinct()
        return parts.fold(TopicExtract(people = people)) { a, b -> a + b }
    }
    private suspend fun compose(g: TopicGroup, results: List<TopicBlockResult>, missing: String, session: TopicProcessingSession): TopicBlockSummary {
        val kind = kind(g)
        val parts = results.mapNotNull { it.extract }.fold(TopicExtract()) { a, b -> a + b }
        session.phase("汇总纪要", 1)
        val outline = try {
            when {
                file -> fileOutline(g, results, session)
                parts.sections.isEmpty() -> null
                else -> arrange(g, parts, session)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (session.kind(e) != TopicFailureKind.Format &&
                (if (file) !session.canSkip(e) else session.kind(e) != TopicFailureKind.Capacity)) throw e
            FailureNotes.record("topic/core/TopicBlockGenerator:outline-local", e)
            null
        }
        // 导入按录音内位置定位，跨天、估算时间及后来改时都不改变跳转位置。
        val gaps = parts.skipped.joinToString("\n") {
            if (file) {
                val start = g.spans.minOf { span -> span.startAt }
                fun offset(ms: Long): String {
                    val s = (ms - start).coerceAtLeast(0) / 1000
                    return listOf(s / 3600, s / 60 % 60, s % 60).joinToString(":") { n -> n.toString().padStart(2, '0') }
                }
                "录音 ${offset(it.startAt)}–${offset(it.endAt)} 有几句没整理（模型拒收）"
            } else "${clock(it.startAt, zone())}–${clock(it.endAt, zone())} 有几句没整理（模型拒收）"
        }
        val skill = if (kind == TopicKind.Normal) null else cardSkill(kind)
        val summary = TopicNotesCard.build(g, kind, skill, parts, outline, results.flatMap { it.lineIds }.distinct(),
            suffix(listOf(missing, gaps).filter { it.isNotBlank() }.joinToString("\n")), date(g.spans.minOf { it.startAt }), zone(), now, mode, gaps)
        session.advance()
        return summary
    }
    /** 超出一场时长的文件分组编排，各组只读自己的笔记。拼目录时平移引用编号，正文和行动始终取自所有块。 */
    private suspend fun fileOutline(g: TopicGroup, results: List<TopicBlockResult>, session: TopicProcessingSession): TopicOutline? {
        val groups = results.chunked((TopicPolicy.MAX_DURATION / TopicBlocks.MILLIS).toInt())
        val outlines = mutableListOf<TopicOutline>()
        var sections = 0
        var notes = 0
        var actions = 0
        var chapters = 0
        for (group in groups) {
            val part = group.mapNotNull { it.extract }.fold(TopicExtract(), TopicExtract::plus)
            if (part.sections.isEmpty() && part.actions.isEmpty()) continue
            val outline = if (part.sections.isEmpty() || mode == NotesMode.ShortFile && part.actions.none { it.due.isNotBlank() }) {
                if (groups.size == 1) return null
                TopicOutline("", "", emptyList(), emptyMap(), emptyList(), emptyMap())
            } else arrange(g, part, session)
            outlines += outline.copy(
                assign = outline.assign.entries.associate { it.key + sections to it.value + chapters },
                highlights = outline.highlights.map { h -> h.copy(notes = h.notes.map { it + notes }) },
                todos = outline.todos.entries.associate { it.key + actions to it.value })
            sections += part.sections.size
            notes += part.sections.sumOf { it.notes.size }
            actions += part.actions.size
            chapters += outline.chapters.size
        }
        if (outlines.isEmpty()) return null
        return TopicOutline(outlines.firstOrNull { it.title.isNotBlank() }?.title.orEmpty(),
            outlines.map { it.summary }.filter { it.isNotBlank() }.distinct().joinToString("\n"),
            outlines.flatMap { it.chapters }, outlines.flatMap { it.assign.toList() }.toMap(),
            outlines.flatMap { it.highlights }, outlines.flatMap { it.todos.toList() }.toMap())
    }

    private suspend fun arrange(g: TopicGroup, parts: TopicExtract, session: TopicProcessingSession): TopicOutline {
        val system = outlineSystem(kind(g), TopicNotes.chapterCount(parts.sections.size), TopicNotes.highlightCount(parts.sections.sumOf { it.notes.size }))
        val user = buildString {
            g.row.name?.takeIf { it.isNotBlank() }?.let { appendLine("专题名称：$it\n") }
            append(TopicNotes.outlineInput(parts))
            if (parts.actions.any { it.due.isNotBlank() }) append("\n\n日历（今天是专题当天）\n" + DigestPrompt.calendar(date(g.spans.minOf { it.startAt })))
        }
        // 目录只有一次机会毁掉整场的可读性：第一次按严格标准，不合格或写跑偏被截断都重问一次，第二次放宽。
        suspend fun ask(strict: Boolean): String {
            var tries = 0
            return session.request(system, user, request, { TopicNotes.outline(it, parts, strict && tries++ == 0) }, repair = false)
        }
        val raw = try { ask(true) } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (session.kind(e) != TopicFailureKind.Capacity) throw e; ask(false) }
        return TopicNotes.outline(raw, parts, false)
    }

    // ---- 口播稿 ----
    private suspend fun script(g: TopicGroup, lines: List<TranscriptLineData>, previous: List<TranscriptLineData>, todoContext: String,
        marks: List<MarkRow>, unseparated: Set<Long>, session: TopicProcessingSession): TopicBlockResult {
        val events = mutableListOf<DigestPrompt.ParsedEvent>()
        val items = mutableListOf<DigestPrompt.ParsedItem>()
        val organized = mutableListOf<String>(); val verbatim = mutableListOf<String>()
        val chunks = TopicProcessingRules.chunks(lines, { line, text -> line.copy(text = text) }) { it.text }
        val header = TopicGenerationRules.context(g, lines) + "\n" + MarkPrompt.context(marks, lines, true) + "\n" + prior(previous)
        session.phase("提取要点", chunks.size)
        for (chunk in chunks) {
            val results = session.splitRead(chunk) { part ->
                val plain = DigestPrompt.transcript(part, zone(), unseparated).first
                val mapping = part.mapIndexed { i, line -> "L${line.id}=[${i + 1}]" }.joinToString("、")
                val user = BuiltinPromptTemplates.render(
                    "topic.digest_user", "HEADER" to header, "LINE_MAPPING" to mapping, "TODO_CONTEXT" to todoContext,
                ) + DigestPrompt.withHotwords(plain, words(g))
                val system = DigestPrompt.system(digestTemplate(), date(part.first().startAt), appName) + TopicGenerationRules.DIGEST_SUFFIX
                val requireEvidence = DigestEvidence.required(system)
                val text = session.request(system, user, request, { DigestPrompt.parse(it, part, zone(), unseparated, requireEvidence) })
                DigestPrompt.parse(text, part, zone(), unseparated, requireEvidence)
            }
            results.forEach { events += it.first; items += it.second }; session.advance()
        }
        session.phase("整理口播稿", chunks.size)
        for (chunk in chunks) {
            session.splitRead(chunk) { part ->
                val text = part.joinToString("\n") { "[L${it.id}] ${clock(it.startAt, zone(), true)} ${DigestPrompt.speaker(it)}：${it.text}" }
                val user = "$header\n$todoContext\n" + DigestPrompt.withHotwords(text, words(g))
                val parsed = TopicGenerationRules.parseScript(session.request(TopicGenerationRules.SCRIPT_PROMPT, user, request, { TopicGenerationRules.parseScript(it) }))
                organized += parsed.first; verbatim += parsed.second
            }
            session.advance()
        }
        return TopicBlockResult(events, items, organized, verbatim, lines.map { it.id })
    }
    private suspend fun scriptSummary(g: TopicGroup, results: List<TopicBlockResult>, missing: String, session: TopicProcessingSession): TopicBlockSummary {
        val chunks = results.map { Obj().put("organized", it.organized.joinToString("\n\n")).put("verbatim", it.verbatim.joinToString("\n\n")).toString() }
        suspend fun ask(parts: List<String>): String = session.request(TopicGenerationRules.SCRIPT_PROMPT,
            BuiltinPromptTemplates.render("topic.summary_user", "TOPIC_NAME" to (g.row.name ?: TopicKind.Script.title),
                "PARTS" to parts.joinToString("\n\n")), request, { TopicGenerationRules.parseScript(it) })
        fun long(level: List<String>) = level.size > 6 && level.sumOf { it.length } > TopicBlocks.SUMMARY_CHARS
        // 进度按预计调用次数显示：第一层分组数 + 最后一次合成（更长的稿子可能再多一层）。
        session.phase("汇总纪要", if (long(chunks)) TopicBlocks.summaryGroups(chunks) { it }.count { it.size > 1 } + 1 else 1)
        // 汇总回答不合格或被拒收时不让整场失败：退回由各块结果在本地拼出。网络等暂时故障照常上抛，稍后再试。
        val raw = if (chunks.isEmpty()) null else try {
            // 超长按字数装满一组（约 12000 字）再合并，逐层收敛，避免无界上下文。
            var level = chunks
            while (long(level)) level = TopicBlocks.summaryGroups(level) { it }.map { if (it.size == 1) it.single() else ask(it).also { session.advance() } }
            ask(level)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (session.kind(e) !in setOf(TopicFailureKind.Format, TopicFailureKind.Capacity)) throw e
            FailureNotes.record("topic/core/TopicBlockGenerator:summary-local", e)
            null
        }
        // 原话版由分块原样拼接，禁止汇总丢失原话；整理版使用汇总结果。
        val card = TopicGenerationRules.scriptCard(g, raw?.let { listOf(TopicGenerationRules.parseScript(it).first) } ?: results.flatMap { it.organized },
            results.flatMap { it.verbatim }, results.flatMap { it.lineIds }, now)
        session.advance()
        return TopicBlockSummary(card.summary + suffix(missing), card.copy(summary = card.summary + suffix(missing)))
    }
}
