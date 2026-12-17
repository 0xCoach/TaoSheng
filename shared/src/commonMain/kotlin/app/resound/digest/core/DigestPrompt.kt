@file:OptIn(kotlin.time.ExperimentalTime::class)
package app.resound.digest.core

import app.resound.digest.core.AnonSpeakers.withoutAnonSpeakers

import app.resound.prompts.BuiltinPromptTemplates
import app.resound.digest.*
import app.resound.net.Obj as JSONObject
import app.resound.net.Arr as JSONArray
import app.resound.net.NetLlmException as LlmException
import app.resound.net.NetLlmError as LlmError
import kotlinx.datetime.*
import kotlin.time.Instant


/** 提示词里的日历、原话排版，以及把大模型回复解析回事件和提取项。纯逻辑，便于单元测试。 */
object DigestPrompt {
    val VOICE_INPUT_RULES get() = BuiltinPromptTemplates.render("digest.voice_input_rules")
    private const val WEEK = "一二三四五六日"

    /** 今天、前 7 天、后 14 天，带周几和“本周/下周/明天”等说法。日期换算全靠查表，不让模型自己算。 */
    fun calendar(today: LocalDate): String {
        val monday = today.minus(today.dayOfWeek.isoDayNumber - 1, DateTimeUnit.DAY)
        return (-7..14).joinToString("\n") { k ->
            val d = today.plus(k, DateTimeUnit.DAY)
            val w = WEEK[d.dayOfWeek.isoDayNumber - 1]
            val week = monday.daysUntil(d).floorDiv(7)
            val rel = mapOf(0 to "今天", 1 to "明天", 2 to "后天", -1 to "昨天", -2 to "前天")[k]
            val wk = mapOf(0 to "本周", 1 to "下周", 2 to "下下周", -1 to "上周")[week]
            "$d 周$w（${wk?.let { "${it}周$w" } ?: ""}${rel?.let { "，$it" } ?: ""}）"
        }
    }

    /** 用户规则最多这么多字，超出部分不发给模型 */
    const val USER_RULES_MAX = 500

    /**
     * 负责人在“我的整理规则”里补充的规则：插在“# 待办上下文”之前（自定义指令没有这一节就追加到末尾），
     * 官方指令以后更新照样生效。只能补充提取口径，不能改输出格式。
     */
    fun withUserRules(template: String, rules: String): String {
        val text = rules.trim().take(USER_RULES_MAX)
        if (text.isEmpty()) return template
        val section = BuiltinPromptTemplates.render("digest.user_rules", "RULES" to text.lines().map { it.trim().removePrefix("-").removePrefix("•").trim() }
            .filter { it.isNotEmpty() }.joinToString("\n") { "- $it" })
        val at = template.indexOf("# 待办上下文")
        return if (at >= 0) template.substring(0, at) + section + template.substring(at) else template.trimEnd() + "\n\n" + section.trimEnd()
    }

    fun system(template: String, today: LocalDate, appName: String) =
        template.replace("{{CALENDAR}}", calendar(today)).replace("{{APP_NAME}}", appName) + "\n\n" + VOICE_INPUT_RULES

    /**
     * 给原话编号（从 1 开始）。返回正文和“编号 → 句子”。
     * “说话人1”这类匿名标签是每段录音各自编的号，跨段同名不一定是同一人；
     * 只在可能撞名的地方加分隔行：上一条分隔行之后已出现过匿名标签，而新的一段也有匿名标签。
     * 全天录音会被切成很多几秒到几分钟的小段，不在每段之间都插分隔行，免得把一场对话切得七零八落。
     */
    fun transcript(lines: List<TranscriptLineData>, zone: TimeZone, unseparated: Set<Long> = emptySet(), situationHeadings: Map<Int, String> = emptyMap()): Pair<String, List<TranscriptLineData>> {
        val anonymous = lines.filter { it.segmentId !in unseparated && anonymous(it) }.mapTo(HashSet()) { it.segmentId }
        val text = buildString {
            var segment: Long? = null
            var anonymousSinceSeparator = false
            lines.forEachIndexed { i, line ->
                if (segment != null && line.segmentId != segment && line.segmentId in anonymous && anonymousSinceSeparator) {
                    appendLine(SEGMENT_SEPARATOR); anonymousSinceSeparator = false
                }
                if (line.segmentId in anonymous) anonymousSinceSeparator = true
                situationHeadings[i]?.let { appendLine(it) }
                if (segment != line.segmentId && line.segmentId in unseparated)
                    appendLine(BuiltinPromptTemplates.render("digest.unseparated_user"))
                segment = line.segmentId
                val at = clock(line.startAt, zone, seconds = true)
                appendLine("[${i + 1}] $at ${if (line.segmentId in unseparated) "某人" else speaker(line)}：${line.text.replace('\n', ' ')}")
                voiceContext(line.voiceInputJson)?.let { metadata ->
                    appendLine(BuiltinPromptTemplates.render("digest.voice_context_user", "LINE_NUMBER" to (i + 1).toString()))
                    appendLine(metadata)
                }
            }
        }
        return text to lines
    }

    fun withHotwords(text: String, words: List<String>): String = if (words.isEmpty()) text else
        BuiltinPromptTemplates.render("digest.hotwords_user", "HOTWORDS" to words.joinToString("、"), "TRANSCRIPT" to text)

    /** 上下文只作为资料；原话编号仍从 1 开始，item_id 使用数据库真实 id。 */
    fun withTodoContext(text: String, unfinished: List<MemoryItemData>, ignored: List<MemoryItemData>): String {
        val context = JSONObject().put("unfinished_items", JSONArray(unfinished.map {
            JSONObject().put("id", it.id).put("category", it.category).put("content", it.content)
                .put("who", it.who).put("due", it.dueText)
        })).put("ignored_items", JSONArray(ignored.map {
            JSONObject().put("category", it.category).put("content", it.content)
        }))
        return BuiltinPromptTemplates.render("digest.todo_context_user", "TODO_CONTEXT" to context.toString(), "TRANSCRIPT" to text)
    }

    fun doneHints(content: String, lines: List<TranscriptLineData>, allowed: Set<Long>): List<Pair<Long, Long>> {
        val json = digestObject(content)
        val hints = json.optJSONArray("done_hints") ?: return emptyList()
        return (0 until hints.length()).mapNotNull { i ->
            val hint = hints.optJSONObject(i) ?: return@mapNotNull null
            val item = hint.optLong("item_id", -1)
            val line = lines.getOrNull(hint.optInt("line_id", -1) - 1)
            if (item !in allowed || line == null) null else item to line.id
        }.distinct()
    }

    const val SEGMENT_SEPARATOR = "—— 换了一段录音，匿名说话人重新编号 ——"

    /** 只靠分离编号区分的说话人（说话人1、说话人2…），没有名字 */
    fun anonymous(line: TranscriptLineData): Boolean = line.speakerName == null && line.speakerTag != null && !line.speakerTag.startsWith("uncertain:")

    fun speaker(line: TranscriptLineData): String =
        line.speakerName ?: line.speakerTag?.toIntOrNull()?.let { "说话人${it + 1}" } ?: line.speakerTag?.let { if (it.startsWith("uncertain:")) "身份待确认" else "说话人$it" } ?: "某人"

    @kotlinx.serialization.Serializable
    data class ParsedEvent(
        val lineIds: List<Long>,
        val startAt: Long,
        val endAt: Long,
        val scene: String,
        val title: String,
        val summary: String,
        val points: List<String>,
        val people: List<String>,
        val place: String?,
        val emotion: String?,
        val intensity: Int?,
        val important: Boolean,
    )

    @kotlinx.serialization.Serializable
    data class ParsedItem(
        /** 属于第几个事件（parse 结果里的下标） */
        val eventIndex: Int,
        val category: String,
        val kind: String?,
        val content: String,
        val dueText: String?,
        val dueAt: Long?,
        val who: String?,
        val lineId: Long?,
        val attributionUncertain: Boolean = false,
    )

    /** 模型没写概要、或概要被丢弃时，用前两条要点代替。 */
    fun summaryOf(points: List<String>): String = points.filter { it.isNotBlank() }.take(2).joinToString("；")

    /** 归属只看依据行：认出是负责人或来自语音输入才算明确。模型自报的归属不可靠，不采用。 */
    internal fun attributionUncertain(source: TranscriptLineData?): Boolean =
        source == null || (source.speakerName != "我" && source.voiceInputJson.isNullOrBlank())

    val CATEGORIES = setOf("待办", "约定", "备忘", "灵感", "关键信息", "决定", "知识")

    /** 自动整理只收这些类别。备忘只能手动添加：自动提出的备忘几乎都没有负责人留记的意图。 */
    val EXTRACTED_CATEGORIES = CATEGORIES - "备忘"
    const val OTHERS_PROMISED = "别人答应我"
    internal val NO_ITEMS_SCENES = setOf("媒体")

    /**
     * 解析大模型回复。行号越界的忽略；事件按行号裁剪、去重叠；
     * 提取项挂到包含它那一行的事件上，找不到就挂最近的事件；媒体事件下的提取项丢弃。
     * 事件补齐覆盖本批全部句子；格式完全不对、或有原话却没有任何有效事件时抛 [LlmException]（Format）。
     */
    fun parse(content: String, lines: List<TranscriptLineData>, zone: TimeZone, unseparated: Set<Long> = emptySet(), requireEvidence: Boolean = false): Pair<List<ParsedEvent>, List<ParsedItem>> {
        val json = digestObject(content)
        val n = lines.size
        val rawEvents = json.optJSONArray("events") ?: throw LlmException(LlmError.Format)
        val ranges = mutableListOf<Pair<IntRange, JSONObject>>()
        for (i in 0 until rawEvents.length()) {
            val e = rawEvents.optJSONObject(i) ?: continue
            val from = e.optInt("from", -1).coerceAtLeast(1)
            val to = e.optInt("to", -1).coerceAtMost(n)
            if (from > n || to < from) continue
            ranges += (from..to) to e
        }
        ranges.sortBy { it.first.first }
        // 去重叠：后一个事件从前一个的结束行之后开始
        var covered = 0
        val kept = mutableListOf<Pair<IntRange, JSONObject>>()
        for ((range, e) in ranges) {
            val start = maxOf(range.first, covered + 1)
            if (start > range.last) continue
            kept += (start..range.last) to e
            covered = range.last
        }
        // 一段像样的对话却一件事都没给：当格式错误，交给重试和拆批，不能把整批标成已整理而什么都不留。
        // 只有几句的零碎声音，模型不出事件是正常的，照旧放行。
        if (n >= EMPTY_RESULT_MIN_LINES && kept.isEmpty()) throw LlmException(LlmError.Format)
        // 模型漏掉的行不能就此消失：并入相邻事件，空档在停顿最长处分给前后两件
        val events = coverAll(kept.map { it.first }, lines).zip(kept.map { it.second })
        val parsedEvents = events.mapIndexed { index, (range, e) ->
            val slice = lines.subList(range.first - 1, range.last)
            val refs = e.optJSONObject("evidence")
            val modelRange = kept[index].first
            fun statement(field: String): String = e.optStringOrNull(field).orEmpty().takeIf {
                !requireEvidence || DigestEvidence.supported(refs?.optJSONArray(field), modelRange)
            }.orEmpty()
            val points = if (requireEvidence) DigestEvidence.points(e, refs?.optJSONArray("points"), modelRange) else e.optJSONArray("points").strings()
            ParsedEvent(
                lineIds = slice.map { it.id },
                startAt = slice.first().startAt,
                endAt = slice.maxOf { it.endAt },
                scene = scene(e.optString("scene"), requireEvidence),
                // 标题只是话题标签，不按依据清空
                title = e.optStringOrNull("title")?.trim().orEmpty().ifBlank { "未命名" }.take(30),
                // 有要点就不留空概要
                summary = statement("summary").ifBlank { summaryOf(points) },
                points = points,
                people = e.optJSONArray("people").strings().filterNot { it.startsWith("说话人") }.filter {
                    !requireEvidence || DigestEvidence.named(it, slice, unseparated)
                },
                place = e.optStringOrNull("place")?.takeIf { place -> !requireEvidence || slice.any { place in it.text } },
                emotion = e.optStringOrNull("emotion"),
                intensity = e.optInt("intensity", 0).takeIf { it in 1..5 },
                important = e.optBoolean("important", false),
            ).withoutAnonSpeakers()
        }
        val rawItems = json.optJSONArray("items") ?: JSONArray()
        val items = mutableListOf<ParsedItem>()
        if (parsedEvents.isNotEmpty()) for (i in 0 until rawItems.length()) {
            val it = rawItems.optJSONObject(i) ?: continue
            val category = it.optString("category")
            val content = it.optStringOrNull("content").orEmpty()
            if (category !in EXTRACTED_CATEGORIES || content.isEmpty()) continue
            // 待办只记负责人自己要做的事；别人答应负责人的事不自动提取（手动添加不受影响）。
            if (category == "待办" && it.optStringOrNull("kind") == OTHERS_PROMISED) continue
            val line = it.optString("line").toIntOrNull()?.takeIf { l -> l in 1..n }
            if (requireEvidence && (line == null || events.none { (range, _) -> line in range })) continue
            val eventIndex = line?.let { l -> events.indexOfFirst { (r, _) -> l in r } }?.takeIf { idx -> idx >= 0 }
                ?: line?.let { l -> events.indices.minBy { idx -> minOf(kotlin.math.abs(events[idx].first.first - l), kotlin.math.abs(events[idx].first.last - l)) } }
                ?: 0
            if (parsedEvents[eventIndex].scene in NO_ITEMS_SCENES) continue
            val due = it.optStringOrNull("due")
            val source = line?.let { lines[it - 1] }
            items += ParsedItem(
                eventIndex = eventIndex,
                category = category,
                kind = if (category == "待办") it.optStringOrNull("kind") else null,
                content = content,
                dueText = due,
                dueAt = due?.let { d -> parseDue(d, zone) },
                who = it.optStringOrNull("who")?.takeIf { name ->
                    category == "待办" || !requireEvidence || DigestEvidence.named(name, lines.slice(events[eventIndex].first.let { (it.first - 1) until it.last }), unseparated)
                },
                lineId = source?.id,
                attributionUncertain = attributionUncertain(source),
            )
        }
        return parsedEvents to items
    }

    /** 本批至少这么多句时，空结果按失败处理 */
    const val EMPTY_RESULT_MIN_LINES = 20

    val SCENES = setOf("会议", "上课", "闲聊", "电话", "独白", "媒体", "其他")

    /** 内置模板列出了固定场景，模型自造的场景记为“其他”，否则合并和会议判断都会失效；旧式自定义模板照旧保留原值。 */
    internal fun scene(raw: String, enumerated: Boolean): String {
        val value = raw.trim()
        return when {
            value.isEmpty() -> "其他"
            value in SCENES || !enumerated -> value
            else -> "其他"
        }
    }

    /** 事件区间首尾相接覆盖全部行。两件事之间的空档在停顿最长处切开，前半归前一件、后半归后一件，停顿一样长时整段归前一件；开头和结尾的空档归最近的一件。 */
    internal fun coverAll(ranges: List<IntRange>, lines: List<TranscriptLineData>): List<IntRange> {
        if (ranges.isEmpty()) return ranges
        val starts = ranges.map { it.first }.toMutableList().also { it[0] = 1 }
        val ends = ranges.map { it.last }.toMutableList().also { it[it.lastIndex] = lines.size }
        for (i in 0 until ranges.lastIndex) {
            val gapFirst = ranges[i].last + 1
            val gapLast = ranges[i + 1].first - 1
            if (gapFirst > gapLast) continue
            // 候选切点 k：第 k 行起归后一件。比较 k 与前一行之间的停顿
            val cut = (ranges[i + 1].first downTo gapFirst).maxBy { k -> lines[k - 1].startAt - lines[k - 2].endAt }
            ends[i] = cut - 1
            starts[i + 1] = cut
        }
        return starts.indices.map { starts[it]..ends[it] }
    }

    /** "2026-10-28 14:00" 或 "2026-10-28"（只给日期时记为当天 0 点） */
    fun parseDue(text: String, zone: TimeZone): Long? = runCatching {
        val t = text.trim()
        if (t.length > 10) parseSmartDateTime(t.take(16)).toInstant(zone).toEpochMilliseconds()
        else LocalDate.parse(t).atStartOfDayIn(zone).toEpochMilliseconds()
    }.getOrNull()

}

/** 取字符串数组里的非空项。放在文件顶层，方便 [MergePrompt] 等同包代码复用。 */
internal fun JSONArray?.strings(): List<String> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optString(it).trim().takeIf { s -> s.isNotEmpty() && s != "null" } }

/** 取可选字符串，缺失、空串或 "null" 返回 null。放在文件顶层，方便 [MergePrompt] 等同包代码复用。 */
internal fun JSONObject.optStringOrNull(name: String): String? =
    if (isNull(name)) null else optString(name).trim().takeIf { it.isNotEmpty() && it != "null" }
