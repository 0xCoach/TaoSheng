package app.resound.push

import app.resound.platform.ZoneHistory
import app.resound.platform.HistoricalZones
import app.resound.night.NightState
import app.resound.night.WeeklyReport
import kotlinx.datetime.toKotlinLocalDate
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.time.LocalDate
import java.time.ZoneId

internal val additionalRecords = listOf(PushContent.Topics, PushContent.Things)
internal val additionalContents = additionalRecords.toSet() + PushContent.Sleep
internal const val SLEEP_READY_AT = "sleepReadyAt"
internal const val SLEEP_CLOCK_AT = "sleepClockAt"
internal const val EXTRA_BATCH_AT = "extraBatchAt"
internal val additionalDeadlines = additionalRecords.map(SubscriptionPlan::contentKey) + listOf(SLEEP_READY_AT, SLEEP_CLOCK_AT)

internal fun PushSubscription.ordinaryConfig() = copy(
    sleep = false, sleepAt = null,
    topics = false, topicsTiming = PushTiming.OnChange(),
    things = false, thingsTiming = PushTiming.OnChange(),
)

internal fun additionalDue(s: PushSubscription, due: JSONObject, at: Long, manual: Boolean): Set<PushContent> =
    SubscriptionRules.contents(s).intersect(additionalContents).filterTo(mutableSetOf()) { content ->
        manual || if (content == PushContent.Sleep) due.optLong(SLEEP_READY_AT) in 1..at || due.optLong(SLEEP_CLOCK_AT) in 1..at
        else due.optLong(SubscriptionPlan.contentKey(content)) in 1..at
    }

internal class AdditionalPush(
    private val channel: PushChannel,
    private val state: PushSyncState,
    private val at: Long,
    private val zone: ZoneId,
    private val sources: AdditionalPushSources?,
    private val readSleep: suspend (LocalDate, ZoneHistory, Boolean) -> SleepPublication?,
    private val readWeeks: suspend (Set<LocalDate>?) -> List<WeeklyReport>,
) {
    private val packet = TimedPacket()
    private val folder = channel.kind in folderKinds
    private val webhook = channel.kind == PushKind.Webhook
    private val receipts = JSONObject()
    private val cursors = JSONObject()
    private val zones = HistoricalZones.history()

    suspend fun prepare(selected: Set<PushContent>, due: JSONObject, manual: Boolean): TimedPacket {
        packet.json.put("started", at).put("receipts", receipts).put("cursors", cursors)
        packet.json.put("selected", JSONArray(selected.map { it.name })).put("due", due).put("manual", manual)
        for (content in selected) {
            val filesBefore = packet.files.length() + packet.deletePaths.length()
            val messagesBefore = packet.messages.length()
            if (content == PushContent.Sleep) {
                sleep(due, manual)
                if (channel.kind in summaryDocumentKinds) weeks()
            } else {
                records(content, due, manual)
            }
            if (filesBefore != packet.files.length() + packet.deletePaths.length() || messagesBefore != packet.messages.length())
                packet.contents.put(content.name)
        }
        return packet
    }

    private fun patch(section: String) = receipts.optJSONObject(section) ?: JSONObject().also { receipts.put(section, it) }

    private suspend fun records(content: PushContent, due: JSONObject, manual: Boolean) {
        val timing = SubscriptionRules.timing(channel.subscription, content)
        val scheduled = due.optLong(SubscriptionPlan.contentKey(content))
        val date = day(if (scheduled in 1..at) scheduled else at, zone)
        val bounds = if (!manual && timing is PushTiming.Today) {
            date.atStartOfDay(zone).toInstant().toEpochMilli() until date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        } else null
        val source = sources ?: return
        val section = if (content == PushContent.Topics) "topicPush" else "thingPush"
        val cursorKey = "cursor-$section"
        val priorCursor = state.json.optString(cursorKey).takeIf(String::isNotBlank)
        val initialCatalog = folder && content == PushContent.Things && !state.json.optBoolean("thingCatalog")
        val window = source.journal.changes(content.name, priorCursor.takeUnless { bounds != null || initialCatalog }, bounds)
        if (bounds == null) cursors.put(cursorKey, window.cursor)
        if (window.keys.isEmpty()) return
        val oldItems = state.extraRows(section, window.keys.keys)
        val changes = patch(section)
        for ((id, changedAt) in window.keys.toSortedMap()) {
            val old = oldItems.optJSONObject(id)
            val current = if (content == PushContent.Topics) source.topic(id, zones) else source.thing(id, zones)
            if (canonical(current) == canonical(old?.optJSONObject("snapshot"))) continue
            val filePath = if (folder && content == PushContent.Topics) topicFile(id, current?.getString("title"), old) else null
            changes.put(id, current?.let { JSONObject().put("snapshot", it).put("path", filePath) } ?: JSONObject.NULL)
            when (content) {
                PushContent.Topics -> topic(id, old, current, filePath, changedAt)
                else -> if (!folder) thing(id, old?.optJSONObject("snapshot"), current)
            }
        }
        if (folder && content == PushContent.Things && changes.length() > 0) {
            val items = state.extraRows(section, null).entries().toMap().toMutableMap()
            if (initialCatalog && bounds != null) {
                // 只有今天有变化才首次写清单，写出时一次补齐其余物品。
                val catalog = source.journal.changes(content.name, null)
                for (id in catalog.keys.keys - changes.keys().asSequence().toSet()) {
                    val item = source.thing(id, zones) ?: continue
                    changes.put(id, JSONObject().put("snapshot", item))
                }
            }
            for (id in changes.keys()) {
                if (changes.isNull(id)) items.remove(id) else items[id] = changes.getJSONObject(id)
            }
            val rows = items.values.map { it.getJSONObject("snapshot") }.sortedBy { it.getString("name") }
            file("物品.md", "# 物品\n\n" + rows.joinToString("\n") { "- ${thingBody(it)}" } + "\n")
            cursors.put("thingCatalog", true)
        }
    }

    private fun topicFile(id: String, title: String?, old: JSONObject?): String? {
        val previous = old?.optString("path")?.takeIf(String::isNotBlank)
        if (title == old?.optJSONObject("snapshot")?.optString("title") && previous != null) return previous
        val paths = patch("topicPushPaths")
        previous?.let { paths.put(it.lowercase(), JSONObject.NULL) }
        if (title == null) return null
        val normalized = Normalizer.normalize(title, Normalizer.Form.NFC)
        val safe = normalized.replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_").trim(' ', '.')
            .take(60).trimEnd(' ', '.').ifEmpty { "专题" }
        val base = "专题/$safe"
        val candidates = sequenceOf("$base.md", "$base ($id).md") + generateSequence(2) { it + 1 }.map { "$base ($id-$it).md" }
        val path = candidates.first {
            val key = it.lowercase()
            if (paths.has(key)) paths.isNull(key) else !state.extraRows("topicPushPaths", listOf(key)).has(key)
        }
        paths.put(path.lowercase(), id)
        return path
    }

    private fun topic(id: String, old: JSONObject?, current: JSONObject?, path: String?, changedAt: Long) {
        val before = old?.optJSONObject("snapshot")
        val title = current?.getString("title") ?: before?.getString("title") ?: return
        val updated = zones.iso(changedAt)
        val markdown = current?.let { topicMarkdown(it, updated) }
        if (folder) {
            val previousPath = old?.optString("path")?.takeIf(String::isNotBlank)
            if (previousPath != null && previousPath != path) file(previousPath, null)
            if (path != null && markdown != null) file(path, markdown)
            return
        }
        val verb = if (current == null) "已删除" else if (before == null) "新增" else "更新"
        val full = markdown ?: "专题「$title」已删除"
        val body = if (before != null && current != null && channel.kind.sendsDocumentMessages &&
            channel.subscription.messageUpdate == MessageUpdate.OnlyChanges) topicDelta(before, current, updated) else full
        val structured = (current?.copyJson() ?: JSONObject().put("id", id.toLong()).put("title", title)).put("type", "topic")
            .put("updatedAt", updated).put("deleted", current == null).put("markdown", body)
        message("topic:$id", "$verb · 专题 · $title", body, structured,
            documentName = if (current != null) "专题-$id.md" else null)
    }

    private fun topicMarkdown(topic: JSONObject, updated: String) = buildString {
        appendLine("# ${topic.getString("title")}")
        appendLine().appendLine("更新时间 $updated")
        topic.getString("body").takeIf(String::isNotBlank)?.let { appendLine().appendLine(it) }
        val marks = topic.getJSONArray("marks").objects()
        if (marks.isNotEmpty()) {
            appendLine().appendLine("## 关键节点")
            marks.forEach { appendLine("- ${it.getString("time")}") }
        }
    }

    private fun topicDelta(before: JSONObject, after: JSONObject, updated: String): String = buildString {
        appendLine("更新时间 $updated")
        if (before.optString("title") != after.getString("title")) appendLine("标题改为 ${after.getString("title")}")
        if (before.optString("kind") != after.getString("kind") || before.optString("status") != after.getString("status"))
            appendLine("专题状态或类型已更新")
        val oldBody = before.getString("body").lines().filter(String::isNotBlank)
        val newBody = after.getString("body").lines().filter(String::isNotBlank)
        val added = newBody - oldBody.toSet()
        val removed = oldBody - newBody.toSet()
        if (added.isNotEmpty()) appendLine().appendLine("## 新增内容").appendLine(added.joinToString("\n"))
        if (removed.isNotEmpty()) appendLine("移除了 ${removed.size} 行正文")
        if (added.isEmpty() && removed.isEmpty() && oldBody != newBody) appendLine("正文顺序已更新")
        val oldMarks = before.getJSONArray("marks").objects().map { it.getString("time") }
        val newMarks = after.getJSONArray("marks").objects().map { it.getString("time") }
        (newMarks - oldMarks.toSet()).forEach { appendLine("- 新关键节点 $it") }
        (oldMarks - newMarks.toSet()).forEach { appendLine("- 移除关键节点 $it") }
    }

    private fun thingBody(item: JSONObject): String =
        "${item.getString("name")} · ${item.getString("location")} · 最后提到 ${item.getString("lastMentionAt")} · 原话时间 " +
            if (item.isNull("sourceAt")) "无" else item.getString("sourceAt")

    private fun thing(id: String, before: JSONObject?, after: JSONObject?) {
        val row = after ?: before ?: return
        val name = row.getString("name")
        val action = when {
            after == null -> "删除"
            before == null -> "新增"
            before.getString("location") != after.getString("location") -> "位置更新"
            before.getString("name") != name -> "名称更新"
            else -> return
        }
        val body = if (after == null) "物品「$name」已删除" else thingBody(row)
        val data = after?.copyJson() ?: JSONObject().put("id", id.toLong()).put("name", name)
        message("thing:$id", "$action · 物品 · $name", body, data.put("type", "thing")
            .put("change", action).put("deleted", after == null).put("markdown", body))
    }

    private suspend fun sleep(due: JSONObject, manual: Boolean) {
        val today = day(at, zone)
        val from = publicationDate(due.opt("sleepFromDate")) ?: today
        val clock = due.optLong(SLEEP_CLOCK_AT)
        val configured = channel.subscription.sleepAt
        val latest = if (configured == null || manual || SubscriptionRules.atOnLocalDay(at, configured, zone.id) <= at)
            today else today.minusDays(1)
        val window = sources?.journal?.changes("Sleep", state.json.optString("cursor-sleepPush"))
        window?.let { cursors.put("cursor-sleepPush", it.cursor) }
        val dates = buildSet {
            addAll(state.json.optJSONArray("sleepWaiting")?.strings().orEmpty().mapNotNull(::publicationDate))
            addAll(window?.keys?.keys.orEmpty().mapNotNull(::publicationDate))
            if (configured == null || manual || clock in 1..at) add(latest)
            if (!manual && clock in 1..at) add(day(clock, zone))
        }
        val sent = state.extraRows("sleepPush", dates.map(LocalDate::toString))
        val waiting = mutableSetOf<LocalDate>()
        val document = channel.kind in summaryDocumentKinds
        for (date in dates.sorted()) {
            if (date < from || date > today || sent.has(date.toString())) continue
            if (date > latest) {
                waiting += date
                continue
            }
            val night = readSleep(date, zones, document)?.takeIf { it.summary.state == NightState.Ready }
            if (night == null) continue // Processing -> Ready 会再次写入 nights，使这一天重新入队。
            val payload = night.payload(date, zones)
            val section = payload.getString("markdown")
            when (channel.kind) {
                in folderKinds -> {
                    val path = MemoryFolder.dailyPath(date)
                    state.loadPaths(listOf(path))
                    file(path, sleepDocument(date, section))
                }
                PushKind.Notion, PushKind.Ima -> {
                    val path = MemoryFolder.dailyPath(date)
                    state.loadPaths(listOf(path))
                    val daily = JSONObject().put("type", "daily_memory").put("date", date.toString())
                        .put("markdown", sleepDocument(date, section))
                    if (channel.kind == PushKind.Ima) {
                        daily.put("imaAppend", "\n\n$section")
                        state.files.optJSONObject(path)?.optString("noteId")?.takeIf(String::isNotBlank)?.let { daily.put("imaNoteId", it) }
                    }
                    message("sleep:$date", "每日记忆文档 · $date", section, daily)
                }
                PushKind.Webhook -> {
                    state.loadPaths(listOf(MemoryFolder.dailyPath(date)))
                    payload.put("markdown", sleepDocument(date, section))
                    message("sleep:$date", "昨晚 · $date", payload.getString("body"), payload)
                }
                else -> message("sleep:$date", "昨晚 · $date", payload.getString("body"))
            }
            patch("sleepPush").put(date.toString(), if (document && !webhook) section else true)
        }
        cursors.put("sleepWaiting", JSONArray(waiting.map(LocalDate::toString)))
    }

    private fun sleepDocument(date: LocalDate, section: String): String {
        val prior = state.templates.optString(MemoryFolder.dailyPath(date)).ifBlank {
            MemoryFolder.card("每日记录", date.toString(), "昨晚", "$date · 当日记录", 0, "")
        }
        return withSleepSection(prior, section)
    }

    private suspend fun weeks() {
        val previous = state.json.optString("cursor-sleepWeeks").takeIf(String::isNotBlank)
        val window = sources?.journal?.changes("Weeks", previous)
        val dates = window?.keys?.keys?.mapNotNull(::publicationDate)?.toSet()?.let {
            if (previous == null) it + state.nightWeekDates() else it
        }
        window?.let { cursors.put("cursor-sleepWeeks", it.cursor) }
        if (dates?.isEmpty() == true) return
        val reports = readWeeks(dates).associateBy { LocalDate.parse(it.weekStart.toString()) }
        val considered = dates ?: reports.keys + state.nightWeekDates()
        val sent = state.extraRows("nightWeeks", considered.map(LocalDate::toString))
        val updates = patch("nightWeeks")
        for (date in considered) {
            val key = date.toString()
            val report = reports[date]
            val payload = report?.let(::nightWeekPayload)
            val hash = payload?.let { if (folder) sha256(report.markdown) else sha256(it.toString()) }
            if (hash == null && !sent.has(key) || hash != null && sent.optString(key) == hash) continue
            updates.put(key, hash ?: JSONObject.NULL)
            val title = "夜里周报 · $date"
            if (folder) file(app.resound.night.NightWeeks.path(date.toKotlinLocalDate()), report?.markdown)
            else {
                val body = report?.markdown ?: "夜里周报已移除 · $date"
                val data = (payload ?: JSONObject().put("type", "night_week").put("weekStart", key).put("deleted", true))
                    .put("markdown", body)
                message("week:$date", title, body, data)
            }
        }
    }

    private fun file(path: String, body: String?) {
        if (body == null) {
            if (!packet.files.has(path)) packet.deletePaths.put(path)
        } else {
            packet.files.put(path, body)
            packet.deletePaths.put(path)
        }
    }

    private fun message(key: String, title: String, body: String, data: JSONObject? = null, documentName: String? = null) {
        val memory = if (channel.kind.sendsDocumentMessages && documentName == null) null else data
        if (documentName != null) memory?.put("fileName", documentName)?.put("date", day(at, zone).toString())
        val text = if (channel.kind.sendsDocumentMessages && documentName != null) title else body
        packet.messages.put(key, PushMessage(title, text, PushTopic.DailyMemory, null, at, memory = memory).json())
    }
}

internal fun PushSyncState.rememberSleep(date: String, receipt: Any) {
    extraRows("sleepPush", listOf(date)).put(date, receipt)
}

internal fun PushSyncState.sentSleep(channel: PushChannel, date: LocalDate): String? =
    if (channel.subscription.sleep && channel.kind in folderKinds + setOf(PushKind.Notion, PushKind.Ima))
        extraRows("sleepPush", listOf(date.toString())).opt(date.toString()) as? String else null

internal const val SLEEP_MARKER = "<!-- resound:sleep -->"
private const val SLEEP_END = "<!-- /resound:sleep -->"

internal fun withSleepSection(document: String, section: String?): String {
    val start = document.indexOf(SLEEP_MARKER)
    val end = document.indexOf(SLEEP_END)
    val withoutCurrent = if (start >= 0 && end >= start)
        document.removeRange(start, end + SLEEP_END.length).trimEnd() else document.trimEnd()
    if (section == null) return if (start < 0) document else withoutCurrent + "\n"
    val legacy = dayThreadSection(withoutCurrent)
    val clean = if (legacy == null || "## 昨晚" !in legacy) withoutCurrent else {
        val oldNight = Regex("""(?ms)^## 昨晚[ \t]*$.*?(?=^## |^<!-- /resound:day-thread -->)""")
        withoutCurrent.replace(legacy, legacy.replace(oldNight, ""))
    }
    val headerEnd = if (clean.startsWith("---\n")) clean.indexOf("\n---\n").takeIf { it >= 0 }?.plus(5) ?: 0 else 0
    return clean.substring(0, headerEnd).trimEnd() + "\n\n$SLEEP_MARKER\n$section\n$SLEEP_END\n\n" +
        clean.substring(headerEnd).trimStart() + "\n"
}
