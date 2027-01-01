package app.resound.push

import app.resound.platform.ZoneHistory
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.datetime.toKotlinLocalDate

internal val folderKinds = setOf(PushKind.LocalFolder, PushKind.MarkdownFolder)
internal val summaryDocumentKinds = folderKinds + setOf(PushKind.Notion, PushKind.Ima, PushKind.Webhook)
internal val documentKinds = summaryDocumentKinds + setOf(PushKind.Email, PushKind.Telegram)

internal fun JSONObject.copyJson() = JSONObject(toString())
internal fun JSONObject.entries() = keys().asSequence().map { it to getJSONObject(it) }
internal fun JSONObject.texts() = keys().asSequence().associateWith(::getString)
internal fun JSONObject.summaryContents(): Set<PushContent> =
    optJSONArray("summaryContents")?.strings()?.map(PushContent::valueOf)?.toSet() ?: SubscriptionPlan.summaries

internal data class TimedSelection(
    val contents: Map<PushContent, LocalDate?>,
    val deadlines: Map<String, Long>,
    val fullCheck: Boolean,
    val reconcileOnly: Set<PushContent>,
) {
    companion object {
        fun select(s: PushSubscription, due: JSONObject, at: Long, zone: ZoneId, manual: Boolean): TimedSelection {
            val full = due.optLong("fullAt") in 1L..at
            val deadlines = SubscriptionPlan.deadlines.associateWith { due.optLong(it) }.filterValues { it in 1L..at }
            val reconcile = mutableSetOf<PushContent>()
            val timings = SubscriptionPlan.timedContents.associateWith { SubscriptionRules.timing(s, it) }.filterValues { it != null }
            val contents = buildMap {
                for (content in SubscriptionPlan.timedContents) {
                    val timing = SubscriptionRules.timing(s, content) ?: continue
                    val scheduled = deadlines[SubscriptionPlan.contentKey(content)]
                    val reconciliation = full && (timing is PushTiming.OnChange || timing is PushTiming.Today)
                    if (manual || scheduled != null || reconciliation) {
                        if (!manual && scheduled == null && timing is PushTiming.Today) reconcile += content
                        put(content, if (timing is PushTiming.Yesterday)
                            day(if (manual) at else checkNotNull(scheduled), zone).minusDays(1) else null)
                    }
                }
                if (manual || "summaryAt" in deadlines)
                    for (content in SubscriptionRules.contents(s).intersect(if (manual) SubscriptionPlan.summaries else due.summaryContents())) {
                        val yesterday = manual && timings.isNotEmpty() && timings.values.all { it is PushTiming.Yesterday }
                        put(content, if (yesterday) day(at, zone).minusDays(1) else null)
                    }
            }
            return TimedSelection(contents, deadlines, full, reconcile)
        }
    }
}

/** 仅保存这轮要投递的正文与回执改动。跨日重试仍继续原来的日期和内容。 */
internal class TimedPacket(val json: JSONObject = JSONObject()) {
    val files = json.optJSONObject("files") ?: JSONObject().also { json.put("files", it) }
    val days = json.optJSONObject("days") ?: JSONObject().also { json.put("days", it) }
    val messages = json.optJSONObject("messages") ?: JSONObject().also { json.put("messages", it) }
    val deletePaths = json.optJSONArray("deletePaths") ?: JSONArray().also { json.put("deletePaths", it) }
    val contents = json.optJSONArray("contents") ?: JSONArray().also { json.put("contents", it) }

    fun preview(state: PushSyncState, format: PushFormat): PushPreview {
        val names = files.keys().asSequence().filter { path -> path == "README.md" ||
            state.files.optJSONObject(path)?.optString("sourceHash") != sha256(files.getString(path)) }.toList()
        val removed = deletePaths.strings().filter { !files.has(it) && state.files.has(it) }
        val entries = if (names.isNotEmpty()) {
            val path = names.firstOrNull { it.startsWith("daily/") } ?: names.first()
            listOf(PushPreviewEntry(path, excerpt(files.getString(path))))
        } else messages.entries().take(5).map { (key, row) ->
            if (row.optBoolean("delete")) return@map PushPreviewEntry("移除每日记忆 · $key", emptyList())
            val message = PushMessage.from(row)
            val body = message.memory?.optString("markdown")?.takeIf(String::isNotBlank)
                ?.let { PushTransport.renderedBody(it, format) } ?: message.rendered(format)
            PushPreviewEntry(message.title, excerpt(body))
        }.toList()
        return PushPreview(contents.strings().map(PushContent::valueOf).toSet(),
            entries + removed.take(5).map { PushPreviewEntry("移除 $it", emptyList()) }, names)
    }

    private fun excerpt(body: String) =
        body.replace(MemoryFolder.UPDATED, MemoryFolder.updatedText(json.optLong("started")))
            .lineSequence().take(18).map { it.take(300) }.toList()
}

internal class TimedPush(
    private val channel: PushChannel,
    private val state: PushSyncState,
    private val at: Long,
    private val zone: ZoneId,
    private val history: ZoneHistory,
    private val dates: suspend (LocalDate?, LocalDate, PushSubscription) -> Set<LocalDate>,
    private val source: suspend (LocalDate, Boolean) -> PushSnapshot,
    private val changes: PublicationChanges?,
    private val resume: Boolean,
    private val dayThread: suspend (LocalDate, List<app.resound.data.MemoryEventEntity>) -> String?,
) {
    private val s = channel.subscription
    private val today = day(at, zone)
    private val folder = MemoryFolder(today, zone, history)
    private val isFolder = channel.kind in folderKinds
    private val baseline = state.timedDays
    private val pages = state.folderIndex.takeIf { isFolder && resume }
    private val summaries = SubscriptionPlan.summaries
    private val versionedRecords = channel.kind.sendsDocumentMessages || isFolder || channel.kind == PushKind.Notion
    private val historyDate by lazy { state.todoHistoryDate(today) }

    suspend fun prepare(selection: TimedSelection, manual: Boolean, rebuild: Boolean): TimedPacket {
        val packet = TimedPacket()
        packet.json.put("started", at).put("due", JSONObject(selection.deadlines)).put("rebuild", rebuild)
        if (selection.contents.isEmpty()) return packet
        val since = if (rebuild) null else state.timedSince(s, today)
        val lower = listOfNotNull(since, s.rangeDays?.let { today.minusDays(it - 1L) }).maxOrNull()
        val config = sha256(s.ordinaryConfig().copy(trigger = RecordTrigger.Manual).toString() + history.changes + history.zoneAt(0).id)
        val checkpoints = JSONObject()
        val targets = sortedMapOf<LocalDate, MutableMap<PushContent, Boolean>>()
        val previousDates by lazy { state.timedDates() }
        for ((content, closedDate) in selection.contents) {
            val key = content.name
            val scope = s.forContent(setOf(content))
            val rollingTodos = isFolder && content == PushContent.Records && s.layout == FolderLayout.ByCategory &&
                RecordKind.Todos in s.records
            val checkpoint = state.timedCheckpoints.optJSONObject(key)?.takeIf {
                it.optString("config") == config && (!rollingTodos || state.json.has("categoryDate"))
            }
            val lastDay = publicationDate(checkpoint?.opt("date"))?.takeIf { it <= today }
            val window = if (resume && closedDate == null && (isFolder || content !in summaries))
                changes?.seal(checkpoint?.optString("token")?.takeIf { lastDay != null && !manual && !selection.fullCheck }, zone)
                else null
            val changed = window?.days?.flatMapTo(sortedSetOf()) { listOf(it.minusDays(1), it, it.plusDays(1)) }
            val selectedDates = when {
                closedDate != null -> setOf(closedDate)
                content in selection.reconcileOnly -> previousDates
                changed == null -> dates(lower, today, scope) + previousDates
                else -> buildSet {
                    addAll(changed)
                    add(today)
                    add(today.minusDays(1))
                    if (lastDay != null && lastDay < today) {
                        addAll(dates(lastDay, today, scope))
                        if (lower != null) addAll(previousDates.filter { it < lower })
                    }
                }
            }
            val finalize = closedDate != null && content in SubscriptionPlan.timedContents
            for (date in selectedDates.filter { it <= today }) targets.getOrPut(date, ::linkedMapOf)[content] = finalize
            if (window != null && content !in selection.reconcileOnly)
                checkpoints.put(key, JSONObject().put("date", today).put("token", window.token).put("config", config))
        }
        packet.json.put("checkpoints", checkpoints)
        if (pages != null) {
            pages.beginFolder()
            packet.json.put("pagedFolder", true)
        } else state.loadDays(targets.keys)
        if (pages == null && s.sleep && channel.kind in folderKinds + setOf(PushKind.Notion, PushKind.Ima))
            state.extraRows("sleepPush", targets.keys.map(LocalDate::toString))
        val fileNames = mutableSetOf<String>()
        val included = linkedSetOf<PushContent>()
        for ((date, scopes) in targets) {
            if (pages != null) {
                state.releaseFolderPage()
                state.loadDays(setOf(date))
            }
            // 同一天的几个订阅共用快照，进入下一天即释放。
            var snapshot: PushSnapshot? = null
            val stored = baseline.optJSONObject(date.toString()) ?: JSONObject()
            val next = stored.copyJson()
            val message = channel.kind.sendsDocumentMessages
            val legacy = message && !rebuild && state.hasLegacyMessage(date)
            // 迁移只替换比较用的板块。原回执保持不变，待本批成功后再提交新格式。
            val prior = JSONObject(stored, stored.keys().asSequence().toList().toTypedArray())
            val selected = linkedSetOf<PushContent>()
            val fresh = linkedSetOf<PushContent>()
            var imaSource = PushSnapshot()
            for ((content, finalize) in scopes) {
                var old = prior.optJSONObject(content.name)
                if (old?.optBoolean("final") == true) continue
                if (old == null && content in selection.reconcileOnly) continue
                // 已投递的消息不会因退出订阅范围而被删除。
                if ((message || isFolder) && !finalize && lower != null && date < lower) continue
                if (legacy && finalize && (old == null || !old.has("body"))) {
                    next.put(content.name, (old?.copyJson() ?: JSONObject()).put("final", true))
                    continue
                }
                val part = if (!finalize && lower != null && date < lower) null else {
                    val raw = snapshot ?: source(date, PushContent.Lines in scopes && s.lines != LinesMode.Off).also { snapshot = it }
                    readPart(date, content, finalize, raw)
                }
                val current = part?.first
                if (!PushTrace.current()?.skipped.isNullOrEmpty()) {
                    // 无法证明当天正文完整时保留已发片段，也不确认定稿。
                    if (finalize) throw PushFailure("昨日内容有记录无法读取，修复后可重试")
                    continue
                }
                val recordPart = versionedRecords && content == PushContent.Records
                if (recordPart) current?.put(TODO_HISTORY, true)
                if (legacy && old == null) {
                    val rows = current?.optJSONObject("records")?.entries()?.toMap().orEmpty()
                    val before = state.legacyBaseline(date, rows)
                    prior.rememberMessages(before, setOf(content))
                    next.put(content.name, current ?: prior.getJSONObject(content.name))
                    if (current != null) selected += content
                    if (before.size != rows.size) fresh += content
                    continue
                }
                if (current == null && old == null && !finalize) continue
                if (recordPart && current != null && old?.optBoolean(TODO_HISTORY) != true && !rebuild &&
                    (old != null || message && baseline.has(date.toString()))) {
                    if (message) {
                        val rows = current.getJSONObject("records").entries().toMap()
                        old = (old ?: JSONObject()).upgradeMessageTodos(part.second, s, historyDate, zone, rows)
                    } else if (old != null) {
                        old = upgradeDocumentPart(date, old, current, part.second)
                    }
                    prior.put(content.name, old)
                }
                if (part != null && channel.kind == PushKind.Ima) {
                    imaSource = mergePublicationDays(listOf(imaSource, part.second))
                }
                val different = if (message)
                    canonical(old?.optJSONObject("records") ?: JSONObject()) != canonical(current?.optJSONObject("records") ?: JSONObject())
                else canonical(old) != canonical(current)
                selected += content
                if (finalize || different) fresh += content
                if (current != null || finalize) {
                    next.put(content.name, (current ?: JSONObject()).apply { if (finalize) put("final", true) })
                } else if (message) next.rememberMessages(emptyMap(), setOf(content))
                else next.remove(content.name)
            }
            val wholeDay = channel.kind.sendsDocumentMessages && s.messageUpdate == MessageUpdate.WholeDay
            val repeatToday = wholeDay && date == today && selected.any {
                SubscriptionRules.timing(s, it) is PushTiming.Today && (!legacy || prior.optJSONObject(it.name)?.has("body") == true)
            }
            val fullWebhook = channel.kind == PushKind.Webhook && !s.incremental && (manual || selection.fullCheck || date == today)
            val verifyLocal = channel.kind == PushKind.LocalFolder && (manual || selection.fullCheck)
            val force = rebuild || fullWebhook || repeatToday || verifyLocal
            val changedHere = fresh.isNotEmpty() || force && selected.isNotEmpty()
            if (canonical(stored) != canonical(next)) packet.days.put(date.toString(), next)
            if (!changedHere) {
                pages?.stageFolder(packet)
                continue
            }
            val sending = if (force || wholeDay || scopes.any { it.key in fresh && it.value }) selected else fresh
            val messages = packet.messages.length()
            val files = packet.files.length()
            val paths = fileNames.size
            if (isFolder) folderDay(packet, fileNames, date, next, sending)
            else messageDay(packet, date, prior, next, sending, fresh, scopes, imaSource)
            if (packet.messages.length() > messages || packet.files.length() > files || fileNames.size > paths) included += sending
            pages?.stageFolder(packet)
        }
        if (pages != null) state.releaseFolderPage()
        if (isFolder && s.layout == FolderLayout.ByCategory && PushContent.Records in selection.contents &&
            (PushContent.Records in included || RecordKind.Todos in s.records && state.json.optString("categoryDate") != today.toString())) {
            if (pages == null) state.loadTimedDays()
            categoryFiles(packet, fileNames, lower)
            packet.json.put("categoryDate", today.toString())
            included += PushContent.Records
        }
        if (isFolder && fileNames.isNotEmpty()) {
            if (pages == null) state.loadPaths(fileNames + "README.md")
            val readme = folder.catalog(PushSnapshot(), s).files.getValue("README.md")
            packet.files.put("README.md", readme)
            pages?.stageFolder(packet)
        }
        fileNames.forEach(packet.deletePaths::put)
        included.forEach { packet.contents.put(it.name) }
        if (!PushTrace.current()?.skipped.isNullOrEmpty()) packet.json.remove("checkpoints")
        return packet
    }

    /** 文件夹和 Notion 只有旧版成品与回执完全一致时才原地升级，真实变动仍会上传。 */
    private suspend fun upgradeDocumentPart(date: LocalDate, old: JSONObject, current: JSONObject, data: PushSnapshot): JSONObject {
        val saved = canonical(old)
        if (saved == canonical(current.inOldDocumentFormat())) return current
        val previous = data.beforeTodoHistory(s, historyDate, zone)
        if (previous === data) return old
        val original = readPart(date, PushContent.Records, false, previous, current)?.first ?: return old
        return if (saved == canonical(original.inOldDocumentFormat())) current else old
    }

    /** 正文按内容生成一次。文件与 Notion 重用已发布的其他片段。 */
    private suspend fun readPart(date: LocalDate, content: PushContent, finalize: Boolean, raw: PushSnapshot,
        reuseThread: JSONObject? = null): Pair<JSONObject, PushSnapshot>? {
        val scope = s.forContent(setOf(content))
        val referenceDay = if (finalize) date else today
        val selected = raw.select(scope.copy(rangeDays = null), null, referenceDay, zone)
        val timeline = selected.documentEvents(scope).filter { history.documentDate(it.startAt) == date }
        val local = selected.copy(
            items = selected.items.filter { item -> listOfNotNull(item.createdAt, item.doneAt, item.dueAt).any { history.documentDate(it) == date } },
            cards = selected.cards.filter { it.date == date.toEpochDay() },
            reviews = selected.reviews.filter { it.startDate == date.toString() },
            lines = selected.lines.filter { history.documentDate(it.startAt) == date },
        )
        val folderLines = isFolder && content == PushContent.Lines
        val rows = if (folderLines) emptyMap() else RecordDelta.selectedRecords(local, scope, timeline).filterValues { row ->
            row.has("date") || row.has("startDate") || history.documentDate(row.optLong("start", row.optLong("at"))) == date
        }
        val data = if (content == PushContent.Records) local else local.copy(events = emptyList())
        val count = if (folderLines) local.lines.size else rows.size
        if (count == 0 && local.items.isEmpty()) return null
        // 文件夹只比较成品内容，逐句结构仅供消息增量与结构化输出使用。
        val out = JSONObject().put("count", count)
        if (channel.kind == PushKind.Ima) out.put("scope", imaScope(content))
        if (!isFolder) out.put("records", JSONObject(if (channel.kind.sendsDocumentMessages)
            rows.forMessage(local, scope, date, history) else rows))
        if (content == PushContent.WeeklyReview) {
            out.put("body", folder.weekly(local.reviews).getValue(MemoryFolder.weekPath(date)))
        } else {
            val rendered = folder.sections(date, data, scope, timeline)
            if (content == PushContent.Lines) out.put("body", rendered.transcript)
            else out.put("body", rendered.body.lineSequence().drop(2).filterNot {
                it in setOf("<!-- resound:reviews:start -->", "<!-- resound:reviews:end -->", "<!-- resound:cards:start -->", "<!-- resound:cards:end -->")
            }.joinToString("\n").trim())
            if (content == PushContent.Records) {
                out.put("title", rendered.title).put("events", timeline.size).put("stars", timeline.count { it.starred })
                val thread = if (reuseThread == null) dayThread(date, timeline) else reuseThread.opt("thread")
                thread?.let { out.put("thread", it) }
                if (isFolder && s.layout == FolderLayout.ByCategory) {
                    out.put("categories", JSONArray(folder.categoryRows(data, scope, keepExpired = true).filter { it.date == date }.map {
                        JSONObject().put("path", it.path).put("at", it.at).put("id", it.id).put("body", it.body).put("done", it.done?.toString())
                    }))
                }
            }
        }
        return out to data
    }

    // 仅重用同一订阅范围的旧板块，避免只推小结时带上已经关闭的原话或记录。
    private fun imaScope(content: PushContent) = sha256(s.ordinaryConfig().forContent(setOf(content)).toString())

    private fun parts(row: JSONObject, contents: Collection<PushContent>) =
        contents.mapNotNull { row.optJSONObject(it.name) }.filter { it.optString("body").isNotBlank() }

    private fun daily(date: LocalDate, row: JSONObject): String? {
        val values = parts(row, listOf(PushContent.DailyReview, PushContent.Records, PushContent.SkillCards))
        val sleep = state.sentSleep(channel, date)
        if (values.isEmpty() && sleep == null) return null
        val title = row.optJSONObject(PushContent.Records.name)?.optString("title")?.takeIf(String::isNotBlank) ?: "$date · 当日记录"
        val caption = "本文时间为 ${history.caption(date.toKotlinLocalDate())}"
        val markdown = MemoryFolder.card("每日记录", date.toString(), "回顾、时间线、当天条目、技能卡片", title,
            values.sumOf { it.optInt("count") }, (listOf(caption) + values.map { it.getString("body") }).joinToString("\n\n"))
        val thread = row.optJSONObject(PushContent.Records.name)?.optString("thread")?.takeIf(String::isNotBlank)
        val document = if (thread == null) markdown else replaceDayThread(markdown, thread)
        return if (sleep == null) document else withSleepSection(document, sleep)
    }

    private fun folderDay(packet: TimedPacket, paths: MutableSet<String>, date: LocalDate, row: JSONObject, selected: Set<PushContent>) {
        fun file(path: String, body: String?) {
            if (body.isNullOrBlank() && !state.files.has(path)) return
            paths += path
            if (!body.isNullOrBlank()) packet.files.put(path, body)
        }
        val dayParts = selected.any { it in setOf(PushContent.Records, PushContent.DailyReview, PushContent.SkillCards) }
        if (dayParts) {
            val path = MemoryFolder.dailyPath(date)
            val closed = row.optJSONObject(PushContent.Records.name)?.optBoolean("final") == true
            if (closed || s.records.isNotEmpty() && s.recordsTiming is PushTiming.Yesterday) {
                if (closed && PushContent.Records in selected) {
                    file(path, daily(date, JSONObject().put(PushContent.Records.name, row.getJSONObject(PushContent.Records.name))))
                }
                for (content in selected.intersect(setOf(PushContent.DailyReview, PushContent.SkillCards))) {
                    val body = row.optJSONObject(content.name)?.optString("body")
                    val summary = "summaries/${date.toString().take(7)}/${date}_${content.name}.md"
                    state.loadPaths(listOf(summary))
                    file(summary, body)
                }
            } else {
                file(path, daily(date, row))
            }
        }
        if (PushContent.Lines in selected) file(MemoryFolder.transcriptPath(date), row.optJSONObject(PushContent.Lines.name)?.optString("body"))
        if (PushContent.WeeklyReview in selected) file(MemoryFolder.weekPath(date), row.optJSONObject(PushContent.WeeklyReview.name)?.optString("body"))
    }

    private fun categoryFiles(packet: TimedPacket, paths: MutableSet<String>, lower: LocalDate?) {
        // 分类按行合并，最近索引只保留 30 条标题和计数，不持有历史日正文。
        data class IndexEntry(val events: Int, val stars: Int, val title: String?, val hasDaily: Boolean)
        val recent = mutableMapOf<LocalDate, IndexEntry>()
        val categoryRows = mutableMapOf<String, MutableList<JSONObject>>()
        val keys = if (pages == null) baseline.keys().asSequence().toSet() + packet.days.keys().asSequence().toSet()
            else pages.sectionKeys("timedDays") + pages.sectionKeys("timedPending/days")
        for (key in keys.sorted()) {
            if (lower != null && key < lower.toString()) continue
            val row = if (pages == null) packet.days.optJSONObject(key) ?: baseline.getJSONObject(key)
                else (pages.folderPart("timedPending/days", key) ?: pages.folderPart("timedDays", key)) as JSONObject
            val record = row.optJSONObject(PushContent.Records.name)
            for (part in record?.optJSONArray("categories")?.objects().orEmpty()) {
                if (publicationDate(part.opt("done"))?.let { it < today.minusDays(29) } == true) continue
                categoryRows.getOrPut(part.getString("path"), ::mutableListOf).add(part)
            }
            val date = publicationDate(key) ?: continue
            if (date in today.minusDays(29)..today) {
                val sections = parts(row, listOf(PushContent.DailyReview, PushContent.Records, PushContent.SkillCards))
                recent[date] = IndexEntry(record?.optInt("events") ?: 0, record?.optInt("stars") ?: 0,
                    record?.optString("title"), sections.isNotEmpty() || state.sentSleep(channel, date) != null)
            }
        }
        val allPaths = folder.categoryPaths(s) + categoryRows.keys + state.categoryReceiptPaths()
        for (path in allPaths.sorted()) {
            paths += path
            if (path in folder.categoryPaths(s) || path in categoryRows) {
                val rows = categoryRows[path].orEmpty().sortedWith(compareBy({ it.getLong("at") }, { it.getLong("id") }))
                packet.files.put(path, folder.categoryDocument(path, rows.map { it.getString("body") }))
                pages?.stageFolder(packet)
            }
        }
        val index = "recent-days-index.md"
        paths += index
        packet.files.put(index, MemoryFolder.card("索引", "最近30天", "每天一行", "最近 30 天", 30, (0L..29L).joinToString("\n") {
            val date = today.minusDays(it)
            val entry = recent[date]
            val title = entry?.title?.substringAfter(" · ")?.takeIf(String::isNotBlank) ?: "暂无记录"
            "- $date · ${entry?.events ?: 0} 件事 · $title · ${entry?.stars ?: 0} 个重点" +
                if (entry?.hasDaily == true) " · [[${MemoryFolder.dailyPath(date)}]]" else ""
        }))
    }

    private suspend fun messageDay(packet: TimedPacket, date: LocalDate, prior: JSONObject, next: JSONObject,
        selected: Set<PushContent>, fresh: Set<PushContent>, scopes: Map<PushContent, Boolean>, source: PushSnapshot) {
        val delivered = when (channel.kind) {
            PushKind.Ima -> SubscriptionRules.contents(s).filterTo(linkedSetOf()) { content ->
                content in selected || next.optJSONObject(content.name)?.optString("scope") == imaScope(content)
            }
            PushKind.Notion -> PushContent.entries.toSet()
            else -> selected
        }
        val changed = parts(next, selected)
        val wasClosed = selected.any { scopes[it] == true }
        if (channel.kind.sendsDocumentMessages && s.messageUpdate == MessageUpdate.OnlyChanges &&
            prior.length() > 0 && !packet.json.optBoolean("rebuild")) {
            MessageChanges(history).message(date, at, prior.messageRecords(selected), next.messageRecords(selected))?.let {
                packet.messages.put(date.toString(), it.json())
            }
            return
        }
        val previousRecords = prior.messageRecords(selected)
        val current = parts(next, delivered).flatMap { it.getJSONObject("records").entries().toList() }.toMap()
        val old = JSONObject(previousRecords.mapValues { sha256(canonical(it.value)) })
        if (channel.kind == PushKind.Webhook && s.incremental && !wasClosed) {
            val delta = RecordDelta.changes(current, old)
            if (delta.getJSONArray("changes").length() > 0) {
                delta.put("markdown", "# 整理结果变化\n\n```json\n${delta.toString(2)}\n```")
                packet.messages.put(date.toString(), PushMessage("整理结果变化 · $date", "", PushTopic.DailyMemory, null, at, memory = delta).json())
            }
            return
        }
        if (changed.isEmpty() && (channel.kind != PushKind.Notion || current.isEmpty())) {
            if (channel.kind != PushKind.Notion || state.sentSleep(channel, date) == null) {
                if (channel.kind == PushKind.Notion && previousRecords.isNotEmpty()) packet.messages.put(date.toString(), JSONObject().put("delete", true))
                return
            }
        }
        if (channel.kind !in documentKinds) {
            for (content in selected.intersect(summaries)) {
                val part = next.optJSONObject(content.name) ?: continue
                val topic = when (content) {
                    PushContent.DailyReview -> PushTopic.DailyReview
                    PushContent.WeeklyReview -> PushTopic.WeeklyReview
                    else -> PushTopic.SkillCard
                }
                packet.messages.put("$date-$content", PushMessage("${topic.title} · $date", part.optString("body"), topic, null, at).json())
            }
            return
        }
        val outgoing = JSONObject().apply { for (content in delivered) next.optJSONObject(content.name)?.let { put(content.name, it) } }
        val subscription = s.forContent(delivered)
        val week = outgoing.optJSONObject(PushContent.WeeklyReview.name)?.optString("body")?.takeIf(String::isNotBlank)
        val lines = outgoing.optJSONObject(PushContent.Lines.name)?.optString("body")?.takeIf(String::isNotBlank)
        val doc = PublishedDay(date, daily(date, outgoing).orEmpty(), lines, week, source, current, subscription,
            history.offset(history.documentBounds(date).first))
        val updated = channel.kind.sendsDocumentMessages && previousRecords.isNotEmpty() && fresh.isNotEmpty() && !wasClosed
        val title = (if (updated) "更新 · " else "") + "每日记忆文档 · $date"
        val payload = doc.payload(at, channel.kind == PushKind.Ima)
        // 待发包按条存进通道状态，只存这个通道发送时用得到的字段
        val body = if (channel.keepsMessageBody()) doc.body else ""
        if (!channel.keepsMessageData()) payload.remove("data")
        if (channel.kind == PushKind.Ima) {
            val previous = state.files.optJSONObject(MemoryFolder.dailyPath(date))
            val append = ImaAppend.build(source, subscription, current, previous, date, at, zone)
            append.markdown?.let { payload.put("imaAppend", it) }
            previous?.optString("noteId")?.takeIf(String::isNotBlank)?.let { payload.put("imaNoteId", it) }
        }
        packet.messages.put(date.toString(), PushMessage(title, body, PushTopic.DailyMemory, null, at, memory = payload).json())
    }
}

internal fun PushSubscription.forContent(contents: Set<PushContent>) = copy(
    records = if (PushContent.Records in contents) records else emptySet(),
    lines = if (PushContent.Lines in contents) lines else LinesMode.Off,
    summaries = contents.any { it in SubscriptionPlan.summaries },
    dailyReview = dailyReview && PushContent.DailyReview in contents,
    weeklyReview = weeklyReview && PushContent.WeeklyReview in contents,
    skillCards = skillCards && PushContent.SkillCards in contents,
    legacyTiming = false,
)

/** 每日记忆消息里的结构化数据 data：只有整包原样发出去（PushPlus、Webhook 选 JSON 格式）时才用得到 */
internal fun PushChannel.keepsMessageData() = format == PushFormat.Json && kind in setOf(PushKind.PushPlus, PushKind.Webhook)
/** 每日记忆消息的正文 body：ima 用 markdown 建笔记，Webhook 发 markdown 或整包，都用不到 */
internal fun PushChannel.keepsMessageBody() = kind !in setOf(PushKind.Ima, PushKind.Webhook)
