package app.resound.push

import app.resound.OutputTime
import app.resound.platform.ZoneHistory
import app.resound.skills.SkillJson
import app.resound.skills.core.SkillCardPush
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId

/** 消息的两种排程和单条摘要都按日期、板块、记录编号共用回执。 */
internal fun JSONObject.messageRecords(contents: Collection<PushContent>): Map<String, JSONObject> =
    contents.asSequence().flatMap { optJSONObject(it.name)?.optJSONObject("records")?.entries() ?: emptySequence() }.toMap()

internal fun JSONObject.rememberMessages(rows: Map<String, JSONObject>, contents: Set<PushContent>) {
    val groups = rows.entries.groupBy { (key, row) ->
        when (key.substringBefore(':')) {
            "review" -> if (row.optString("type") == "daily") PushContent.DailyReview else PushContent.WeeklyReview
            "card" -> PushContent.SkillCards
            "line" -> PushContent.Lines
            else -> PushContent.Records
        }
    }
    for (content in contents) {
        val records = JSONObject()
        groups[content]?.forEach { (key, row) -> records.put(key, row) }
        val part = JSONObject().put("records", records)
        if (content == PushContent.Records) part.put(TODO_HISTORY, true)
        put(content.name, part)
    }
}

internal fun PushSyncState.hasLegacyMessage(date: LocalDate): Boolean {
    val receipt = files.optJSONObject(MemoryFolder.dailyPath(date)) ?: return false
    return receipt.has("messageHash") || receipt.has("sourceHash")
}

/** 旧版只有整天指纹。有旧正文时按固定标题里的编号找出后补的事件、原话；
 * 缺少正文或不认识的旧格式不能推断差异，按当前内容建立逐条回执。 */
internal fun PushSyncState.legacyBaseline(date: LocalDate, current: Map<String, JSONObject>): Map<String, JSONObject> {
    fun ids(path: String, prefix: String) = templates.optString(path).lineSequence()
        .filter { it.startsWith(prefix) }
        .mapNotNull { it.removePrefix(prefix).substringBefore(" · ").toLongOrNull() }.toSet()
    val events by lazy { ids(MemoryFolder.dailyPath(date), "### E") }
    val lines by lazy { ids(MemoryFolder.transcriptPath(date), "### L") }
    return current.filter { (key, row) ->
        val previous = when (key.substringBefore(':')) {
            "event" -> events
            "line" -> lines
            else -> return@filter true
        }
        previous.isEmpty() || row.getLong("id") in previous
    }
}

/** 完成日、到期日也展示待办。消息需要逐条比对这些条目，Webhook 仍只按创建日输出。 */
internal fun Map<String, JSONObject>.forMessage(data: PushSnapshot, s: PushSubscription, date: LocalDate,
    zones: ZoneHistory): Map<String, JSONObject> {
    // 回执落盘后日期是字符串。投递前就统一类型，避免重启后把同一张卡判成修改。
    for (card in data.cards) {
        val row = this["card:${card.id}"] ?: continue
        row.put("date", LocalDate.ofEpochDay(card.date).toString())
        card.editedValuesJson?.let { row.put("values", JSONObject(it)) }
    }
    val extra = data.items.filter { item -> "item:${item.id}" !in this &&
        listOfNotNull(item.doneAt, item.dueAt).any { zones.documentDate(it) == date } }
    if (extra.isEmpty()) return this
    return this + RecordDelta.selectedRecords(PushSnapshot(items = extra, repeats = data.repeats), s, emptyList())
}

internal class MessageChanges(zones: ZoneHistory) {
    private val time = OutputTime(historicalZone = { ZoneId.of(zones.zoneAt(it).id) })
    private val sections = mapOf("event" to "时间线", "item" to "待办与提取项", "review" to "回顾",
        "card" to "技能卡片", "line" to "原话")

    fun message(date: LocalDate, at: Long, previous: Map<String, JSONObject>, current: Map<String, JSONObject>): PushMessage? {
        val groups = mutableMapOf<String, MutableList<String>>()
        for (key in current.keys + previous.keys) {
            val before = previous[key]
            val after = current[key]
            val kind = key.substringBefore(':')
            val op = when {
                before == null -> "新增"
                after == null -> "删除"
                same(kind, before, after) -> continue
                else -> "修改"
            }
            val row = after ?: requireNotNull(before)
            val text = describe(kind, row, after == null)
            groups.getOrPut(kind, ::mutableListOf).add("- $op · $text")
        }
        if (groups.isEmpty()) return null
        val body = sections.mapNotNull { (kind, name) ->
            groups[kind]?.let { "## $name\n" + it.joinToString("\n") }
        }.joinToString("\n\n")
        return PushMessage("更新 · $date 的记忆改动", body, PushTopic.DailyMemory, null, at)
    }

    // 整理后原话会关联事件，标星时间也可能刷新；这些内部字段不改变读者看到的内容。
    private fun same(kind: String, a: JSONObject, b: JSONObject): Boolean {
        val ignored = when (kind) {
            "line" -> setOf("eventId", "end")
            "event" -> setOf("starredAt")
            "item" -> setOf("sourceText")
            else -> emptySet()
        }
        return (a.keys().asSequence().toSet() + b.keys().asSequence()).all {
            it in ignored || canonical(a.opt(it)) == canonical(b.opt(it))
        }
    }

    private fun describe(kind: String, row: JSONObject, deleted: Boolean): String = with(row) {
        val id = getLong("id")
        when (kind) {
            "event" -> buildString {
                append("E$id · ${time.event(row.getLong("start"), row.getLong("end"))} · ${row.getString("title")}")
                if (!deleted) {
                    if (row.optBoolean("starred")) append(" · ★ 重点")
                    if (row.optBoolean("important")) append(" · 要紧")
                    val details = listOf(row.optString("scene"), row.getJSONArray("people").strings().joinToString("、"),
                        row.optString("summary")) + row.getJSONArray("points").strings()
                    details.filter(String::isNotBlank).forEach { append(" · $it") }
                }
            }
            "item" -> {
                val status = when (optString("status")) {
                    "Done" -> "已完成"
                    "Accepted" -> "进行中"
                    else -> "待确认"
                }
                val due = when (val d = opt("due")) {
                    is Number -> " · 到期 ${time.moment(d.toLong())}"
                    is String -> " · $d"
                    else -> ""
                }
                "I$id · ${getString("category")} · ${getString("content")}" +
                    if (deleted) "" else " · $status" + (opt("who") as? String)?.let { " · $it" }.orEmpty() + due
            }
            "line" -> "L$id · ${time.moment(getLong("at"))} · ${getString("speaker")}" +
                if (deleted) "" else "：${getString("text")}"
            "card" -> "${getString("skill")} · ${getString("title")}（#$id）" +
                if (deleted) "" else {
                    val values = SkillJson.values(getJSONObject("values"))
                    val lines = SkillJson.fields(getJSONArray("fields")).flatMap { field ->
                        val value = values[field.key] ?: return@flatMap emptyList()
                        SkillCardPush.lines(field, value, time::moment, Double::toString).map { "  ${field.label}：$it" }
                    }
                    (listOf(" · ${optString("summary")}") + lines).joinToString("\n")
                }
            else -> {
                val title = if (optString("type") == "daily") "每日回顾" else "每周回顾"
                val lines = if (deleted) emptyList() else getJSONArray("sections").objects().flatMap { section ->
                    val entries = section.optJSONArray("lines") ?: return@flatMap emptyList()
                    List(entries.length()) { i ->
                        val text = entries.optJSONObject(i)?.optString("text") ?: entries.optString(i)
                        "  ${section.optString("title")}：$text"
                    }
                }
                (listOf("$title · ${optString("brief")}") + lines).joinToString("\n")
            }
        }
    }
}

internal fun PushSubscription.messageContents(): Set<PushContent> = buildSet {
    if (records.isNotEmpty()) add(PushContent.Records)
    if (lines != LinesMode.Off) add(PushContent.Lines)
    if (legacyTiming && summaries) addAll(SubscriptionPlan.summaries)
    if (!legacyTiming) addAll(SubscriptionRules.contents(this@messageContents).intersect(SubscriptionPlan.summaries))
}

/** Telegram 的纯消息路径有长度上限。优先在换行处分段，保留表情的代理对。 */
internal fun PushMessage.telegramParts(): List<PushMessage> {
    if (memory != null || body.length <= 3800) return listOf(this)
    val chunks = buildList {
        var start = 0
        while (start < body.length) {
            var end = minOf(start + 3800, body.length)
            if (end < body.length) {
                val newline = body.lastIndexOf('\n', end - 1)
                if (newline > start + 1900) end = newline + 1
                else if (body[end - 1].isHighSurrogate()) end--
            }
            add(body.substring(start, end))
            start = end
        }
    }
    return chunks.mapIndexed { index, text -> copy(title = "$title（${index + 1}/${chunks.size}）", body = text) }
}
