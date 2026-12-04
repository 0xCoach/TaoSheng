package app.resound.push

import app.resound.diagnostics.FailureNotes

import app.resound.digest.AppointmentReminders

import android.content.SharedPreferences
import app.resound.platform.NowMillis
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.*
import java.util.concurrent.ConcurrentHashMap

/** 每通道串行；失败不推进指纹/触发游标，Worker 自身指数退避。 */
internal class SubscriptionRuntime(
    private val prefs: SharedPreferences, private val directory: File,
    private val channelById: (Long) -> PushChannel?,
    private val resolve: (Long) -> Pair<PushChannel, Map<String, String>>?, private val transport: SubscriptionDelivery,
    private val schedule: (Long, Long, Boolean) -> Unit,
    private val log: (PushChannel, String, Result<Unit>) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    var dayThreadSource: (suspend (LocalDate, PushSnapshot, PushSubscription, app.resound.platform.ZoneHistory, Boolean) -> DayThreadSource)? = null
    var nightWeekSource: suspend () -> List<app.resound.night.WeeklyReport> = ::currentNightWeeks
    var reminderSettings: () -> AppointmentReminders = { AppointmentReminders() }
    var reviewsEnding: suspend (LocalDate) -> List<LocalDate> = { emptyList() }
    var reminderSource: (suspend () -> PushSnapshot)? = null
    var publicationChanges: PublicationChanges? = null
    var archiveSource: (suspend (LocalDate, Boolean, Boolean, app.resound.platform.ZoneHistory)->PushSnapshot)? = null
    var documentEventSource: (suspend (LocalDate, Boolean, app.resound.platform.ZoneHistory) -> List<app.resound.data.MemoryEventEntity>)? = null
    var automaticSource: (suspend (LocalDate?, Boolean) -> PushSnapshot)? = null
    var source: suspend (LocalDate?, Boolean) -> PushSnapshot = { _, _ -> throw PushFailure("记忆数据尚未就绪") }
    var screenTimeMarkdown: suspend (LocalDate) -> String? = { null }
    private val gates = ConcurrentHashMap<Long, Mutex>()
    private val states = ConcurrentHashMap<Long, MutableStateFlow<PushChannelStatus>>()
    private val queued = ConcurrentHashMap<Long, Long>()
    private fun meta(id: Long): JSONObject = try { JSONObject(prefs.getString("subscription-$id", "{}")!!) }
    catch (caught: org.json.JSONException) {
        FailureNotes.record("push/SubscriptionRuntime.kt:36", caught)

        File(directory, "$id.json").delete()
        android.database.sqlite.SQLiteDatabase.deleteDatabase(File(directory,"$id.receipts"))
        check(prefs.edit().putString("subscription-$id", "{}").putBoolean("state-reset-$id", true).commit())
        JSONObject()
    }
    @Synchronized private fun change(id: Long, block: (JSONObject) -> Unit) {
        val j = meta(id); block(j)
        check(prefs.edit().putString("subscription-$id", j.toString()).commit())
    }
    fun status(id: Long): StateFlow<PushChannelStatus> = states.getOrPut(id) {
        val j = meta(id)
        MutableStateFlow(PushChannelStatus(j.optLong("lastPushAt").takeIf { it > 0 }, j.optString("lastResult").takeIf { it.isNotEmpty() }, j.optString("lastError").takeIf { it.isNotEmpty() }, false))
    }
    private fun update(id: Long, running: Boolean, result: Result<String>? = null) {
        status(id)
        if (result != null) change(id) { j ->
            if (result.isSuccess) j.put("lastPushAt", now()).put("lastResult", result.getOrThrow()).remove("lastError")
            else j.put("lastError", result.exceptionOrNull()?.message)
        }
        val j = meta(id)
        states.getValue(id).value = PushChannelStatus(j.optLong("lastPushAt").takeIf { it > 0 }, j.optString("lastResult").takeIf { it.isNotEmpty() }, j.optString(
            "lastError").takeIf { it.isNotEmpty() }, running)
    }
    fun messageResult(id: Long, result: Result<String>) = update(id, status(id).value.running, result)
    fun forget(id: Long) {
        File(directory, "$id.json").delete()
        android.database.sqlite.SQLiteDatabase.deleteDatabase(File(directory,"$id.receipts"))
        prefs.edit().remove("subscription-$id").commit()
        queued.remove(id); states.remove(id); gates.remove(id)
    }
    private fun reminderLedger(id:Long) = if (publicationChanges==null) null else ReminderLedger(File(directory,"$id.receipts"))

    private fun reminders(channel: PushChannel, data: PushSnapshot, state: JSONObject, at: Long): List<SubscriptionReminder> {
        val config=reminderSettings()
        val localZone=zone()
        val legacy=state.optJSONObject("reminded")
        fun candidates(sent:JSONObject) = SubscriptionReminders.candidates(data,channel.subscription,sent,config,localZone,at)
        return reminderLedger(channel.id)?.candidates(legacy,::candidates)?.also { state.remove("reminded") }
            ?: candidates(legacy ?: JSONObject())
    }

    private fun acknowledgeReminder(id: Long, state: JSONObject, keys: List<String>, at: Long) {
        val ledger=reminderLedger(id)
        if (ledger==null) {
            val sent=state.optJSONObject("reminded") ?: JSONObject().also { state.put("reminded",it) }
            keys.forEach { sent.put(it,at) }
        } else {
            state.optJSONObject("reminded")?.let { ledger.remember(it.keys().asSequence().toList(),0) }
            ledger.remember(keys,at)
            state.remove("reminded")
        }
    }

    fun reminderSchedule(channel: PushChannel, data: PushSnapshot) {
        change(channel.id) { j ->
            j.remove("reminderAt")
            if (channel.subscription.reminders) reminders(channel,data,j,now())
                .minOfOrNull { it.at }?.let { j.put("reminderAt", maxOf(now(), it)) }
        }
        plan(channel.id)
    }
    fun reset(id: Long) {
        // 改目的地不能把旧目录的拥有权带到新目录。旧远端文件保留，不跨账号删除。
        File(directory, "$id.json").delete()
        android.database.sqlite.SQLiteDatabase.deleteDatabase(File(directory,"$id.receipts"))
        change(id) { it.remove("repairAt"); it.remove("batchAt"); it.remove("changeAt"); it.remove("lastPushAt") }
    }
    private fun hasRecords(s: PushSubscription) = SubscriptionPlan.hasRecords(s)
    private fun JSONObject.times() = (SubscriptionPlan.deadlines + "lastRecordsAt" + "lastSummaryAt").filter { has(it) }.associateWith { optLong(it) }
    private fun JSONObject.applyTimes(edits: Map<String, Long?>) {
        edits.forEach { (key, value) -> if (value == null) remove(key) else put(key, value) }
    }
    fun configure(channel: PushChannel, fresh: Boolean) {
        if (fresh) queued.remove(channel.id)
        change(channel.id) { j -> j.applyTimes(SubscriptionPlan.configure(channel.subscription, fresh, j.times(), NowMillis(now)) { zone().id }) }
        plan(channel.id)
    }
    fun changed(channel: PushChannel, summary: Boolean = false) {
        if (!channel.enabled) return
        change(channel.id) { j -> j.applyTimes(SubscriptionPlan.changed(channel.subscription, summary, j.times(), { status(channel.id).value.running }, NowMillis(now))) }
        plan(channel.id)
    }
    private fun deadline(id: Long): Long? {
        val due = meta(id)
        return listOfNotNull(SubscriptionPlan.deadline(due.times()), due.optLong("repairAt").takeIf { it > 0 }).minOrNull()
    }
    private fun plan(id: Long, continuation: Boolean = false) {
        if (channelById(id)?.enabled != true || status(id).value.running) return
        deadline(id)?.let { at ->
            if (!continuation && queued[id]?.let { it <= at } == true) return
            runCatching { schedule(id, at, continuation); queued[id] = at }.onFailure {
                FailureNotes.record("push/SubscriptionRuntime.kt:98", it)
            }.onFailure { update(id, false, Result.failure(PushFailure("调度保存失败，请重试"))) } }
    }
    private val THROTTLE_MS = 10 * 60_000L
    suspend fun scheduled(id: Long): Boolean {
        queued.remove(id)
        if (channelById(id)?.enabled != true) return false
        if ((deadline(id) ?: Long.MAX_VALUE) > now()) { plan(id, true); return false }
        val result = run(id, manual = false)
        // 卡 210：被坚果云等限流时不按 30 秒起的指数退避猛试（日志里 17:59/18:01/18:05 连撞），隔 10 分钟再续传；ima 的说法是“限频”
        if (result.exceptionOrNull()?.message?.let { "限流" in it || "太频繁" in it || "限频" in it } == true) {
            change(id) { it.put("batchAt", now() + THROTTLE_MS) }
            plan(id, true)
            return false
        }
        return result.isFailure.also { if (it) queued[id] = 0L }
    }
    suspend fun run(id: Long, rebuild: Boolean = false, manual: Boolean = true, dayFinal: Boolean = false): Result<String> = withContext(Dispatchers.IO) {
        gates.getOrPut(id) { Mutex() }.withLock {
          PushTrace.run { trace ->
            val channel = channelById(id) ?: return@run Result.failure(PushFailure("通道不存在，请重新打开"))
            if (!manual && !channel.enabled) return@run Result.success("通道已停用")
            update(id, true)
            if (prefs.getBoolean("state-reset-$id", false)) {
                trace.notices += "订阅状态损坏，已重置该通道，下次全量重推"
                prefs.edit().remove("state-reset-$id").commit()
            }
            val started = now()
            val due = meta(id)
            var more = false
            val result = try {
                val (_, values) = resolve(id) ?: throw PushFailure("通道不存在")
                val s = channel.subscription
                if (!hasRecords(s) && !s.summaries && !s.reminders) throw PushFailure("请先选择要推送的内容")
                val indexed=publicationChanges!=null
                val state=PushSyncState(File(directory,"$id.json"),indexed,partial=indexed)
                var partialDay=dayFinal && indexed && !rebuild && !state.json.optBoolean("rebuilding")
                val identity = sha256(channel.kind.name + canonical(JSONObject(values.filterKeys { it in setOf("account", "url", "folder", "treeUri", "databaseId", "chatId", "to", "cloudKind", "s3") })))
                if (state.json.has("destination") && state.json.getString("destination") != identity) {
                    partialDay=false
                    state.loadAll()
                    state.files.keys().asSequence().toList().forEach { state.files.remove(it) }
                    state.records.keys().asSequence().toList().forEach { state.records.remove(it) }
                    state.templates.keys().asSequence().toList().forEach { state.templates.remove(it) }
                    state.json.optJSONObject("deferralCounts")?.let { days -> days.keys().asSequence().toList().forEach(days::remove) }
                    state.json.remove("deferredDays")
                    state.json.remove("repairDay");state.json.remove("replayCursor");state.json.remove("recordDatesReady");state.json.remove("summaryCursor");state.json.remove("dayFinalCursor");state.json.remove("archiveCursor");state.json.remove("dayThreads"); state.json.remove("dayThreadInitialized"); state.json.remove("since"); state.json.remove("temporary"); state.json.remove("rebuilding"); state.json.remove("directoriesReady")
                }
                state.json.put("destination", identity); state.save()
                val today = day(started, zone())
                val since = state.since(s, today, rebuild)
                if (rebuild && channel.kind in setOf(PushKind.MarkdownFolder, PushKind.LocalFolder)) { state.json.put("rebuilding", true); state.save() }
                val deferrals = DayDocumentDeferrals(state, trace)
                val pending = deferrals.pending
                val normalDue = listOf("scheduleAt", "fullAt", "changeAt", "summaryAt", "batchAt").any { due.optLong(it) in 1..started }
                val repairOnly = !manual && !dayFinal && !normalDue && pending.isNotEmpty() && archiveSource != null &&
                    due.optLong("repairAt") in 1..started
                val summaryOnly = pending.isEmpty() && !dayFinal && !manual && !state.json.optBoolean("rebuilding") && (due.optBoolean("summaryBatch") || !due.has("batchAt") && due.optLong("summaryAt")
                    .let { it > 0 && it <= started } &&
                    listOf("scheduleAt", "fullAt", "changeAt", "batchAt").none { due.optLong(it).let { at -> at > 0 && at <= started } })
                val archived = state.json.optJSONObject("dayThreads")?.length()?.let { it > 0 } == true ||
                    dayThreadSource != null && DayThreadPolicy.eligible(channel.kind, s)
                val historical = app.resound.platform.HistoricalZones.history()
                val archiveLoader = archiveSource
                val settingsKey = manual.toString() + s.toString() +
                    (if (app.resound.AppGraph.isEnvSoundReady) app.resound.AppGraph.envSound.settings.value.toString() else "") + historical.changes.toString() + historical.zoneAt(0).id +
                    (if (app.resound.AppGraph.isNightReady) app.resound.AppGraph.night.settings.value.toString() else "")
                val full = !s.incremental || rebuild || due.optLong("fullAt").let { it > 0 && it <= started }
                val replay = if (indexed && !dayFinal && !manual && !rebuild &&
                    (channel.kind in setOf(PushKind.Telegram,PushKind.Email) ||
                     !summaryOnly && (channel.kind==PushKind.Webhook && full || channel.kind==PushKind.Notion && !s.incremental)))
                    ReplayDocuments(File(directory,"$id.receipts")) else null
                val cursorKey=when { dayFinal -> "dayFinalCursor"; summaryOnly -> "summaryCursor"; replay!=null -> "replayCursor"; else -> "archiveCursor" }
                val configKey=when { dayFinal -> "dayFinalConfig"; summaryOnly -> "summaryConfig"; replay!=null -> "replayConfig"; else -> "archiveConfig" }
                if (!repairOnly && channel.kind in setOf(PushKind.MarkdownFolder,PushKind.LocalFolder,PushKind.Webhook)) refreshPublishedWeeks()
                val archiveWindow = if(archiveLoader!=null && !repairOnly) publicationChanges?.seal(
                    state.json.optString(cursorKey).takeIf { state.json.optString(configKey)==settingsKey && !rebuild },
                    zone()) else null
                val changed = if (repairOnly) pending else archiveWindow?.days?.flatMapTo(mutableSetOf()) { listOf(it.minusDays(1),it,it.plusDays(1)) }?.also { it.addAll(pending) }
                // 同日、同订阅的成功增量轮次若无写入，只复核最近三个可变日和周报。
                // 分通道保留显式全量、定时全量、不可去重的发送，以及尚未完成的分批同步。
                val unchanged = pending.isEmpty() && replay==null && !dayFinal && !manual && s.incremental && !s.reminders && changed?.isEmpty()==true &&
                    state.json.optString(cursorKey+"Date")==today.toString() && !due.has("batchAt") &&
                    !state.json.optBoolean("rebuilding") && !state.json.has("temporary") &&
                    due.optLong("fullAt").let { it<=0 || it>started } &&
                    channel.kind in setOf(PushKind.MarkdownFolder,PushKind.LocalFolder,PushKind.Webhook,PushKind.Notion,PushKind.Ima)
                val dayWorkOnly=dayFinal || unchanged || repairOnly
                partialDay=(partialDay && changed!=null) || unchanged || repairOnly
                val dueDates=DayThreadPolicy.dates(today.toKotlinLocalDate(),Instant.ofEpochMilli(started).atZone(zone()).hour,
                    !state.json.optBoolean("dayThreadInitialized")).map { LocalDate.parse(it.toString()) }
                val summaryPatch = !dayWorkOnly && summaryOnly && changed!=null && (reminderSource != null || !s.reminders) &&
                    (channel.kind in setOf(PushKind.LocalFolder,PushKind.MarkdownFolder,PushKind.Notion,PushKind.Ima) ||
                        replay!=null && state.json.optBoolean("replayReady"))
                val lastDay=state.json.optString(cursorKey+"Date")
                val folderChannel = channel.kind in setOf(PushKind.LocalFolder,PushKind.MarkdownFolder)
                val categories = if (folderChannel && indexed && s.layout == FolderLayout.ByCategory)
                    CategoryDocuments(File(directory, "$id.receipts")) else null
                val changedDocs = !dayWorkOnly && !manual && !summaryOnly && (folderChannel || s.incremental || replay!=null || channel.kind==PushKind.Ima) && (reminderSource != null || !s.reminders) && changed!=null &&
                    state.json.optString(configKey)==settingsKey &&
                    lastDay.isNotEmpty() &&
                    (replay!=null || folderChannel || channel.kind in setOf(PushKind.Notion,PushKind.Ima) || due.optLong("fullAt").let { it<=0 || it>started }) &&
                    (replay!=null || channel.kind in setOf(PushKind.Notion,PushKind.Ima) || folderChannel && state.json.has("generatedCount") &&
                        (categories == null || state.json.optBoolean("categoryRowsReady")))
                val recordPatch = replay==null && !dayWorkOnly && !manual && channel.kind==PushKind.Webhook && (s.incremental || summaryOnly) &&
                    (reminderSource != null || !s.reminders) && changed!=null && (state.json.optBoolean("recordDatesReady") || summaryOnly && state.json.optBoolean("summaryDatesReady")) &&
                    lastDay.isNotEmpty() &&
                    (summaryOnly || due.optLong("fullAt").let { it<=0 || it>started })
                val archivedData = mutableMapOf<LocalDate,PushSnapshot>()
                suspend fun forDay(date: LocalDate): PushSnapshot {
                    return archivedData.getOrPut(date) {
                        requireNotNull(archiveLoader)(date, s.lines != LinesMode.Off && (since==null || date>=since), manual, historical)
                    }
                }
                val workDates = changed.orEmpty().toMutableSet()
                workDates.addAll(pending)
                if (!repairOnly && lastDay != today.toString()) {
                    workDates.add(today)
                    workDates.add(today.minusDays(1))
                    if (changedDocs || recordPatch) {
                        var date = LocalDate.parse(lastDay)
                        while (date < today) {
                            val edges = buildSet {
                                s.rangeDays?.let { add(date.minusDays(it - 1L)) }
                                if (RecordKind.Todos in s.records) add(date.minusDays(29))
                            }
                            for (edge in edges) {
                                workDates.add(edge)
                                // 旧日待办退出订阅时，来源事件、创建日、完成日、到期日都可能显示同一条。
                                val part = forDay(edge)
                                val dates = part.items.flatMap { listOfNotNull(it.createdAt,it.doneAt,it.dueAt) } +
                                    part.events.map { it.startAt } + part.cards.map { it.at }
                                dates.forEach { at -> workDates.add(day(at,ZoneId.of(historical.zoneAt(at).id))) }
                                workDates.addAll(reviewsEnding(edge))
                            }
                            date = date.plusDays(1)
                        }
                    }
                    if (changedDocs && categories != null) {
                        // 30 天索引滚动，跨过一周年的条目从当前分类移往年度文件。
                        workDates.addAll((0L..29L).map(today::minusDays))
                        var cutoff = LocalDate.parse(lastDay).minusYears(1)
                        while (cutoff < today.minusYears(1)) {
                            workDates.add(cutoff)
                            cutoff = cutoff.plusDays(1)
                        }
                    }
                }
                val summaryDates = if(summaryPatch || changedDocs) (workDates+dueDates).flatMapTo(sortedSetOf()) { date ->
                    val monday=date.minusDays((date.dayOfWeek.value-1).toLong())
                    (0L..6L).map(monday::plusDays)
                } else emptySet()
                if(indexed) {
                    if (repairOnly) state.loadDays(pending + today)
                    else if(partialDay || summaryPatch || recordPatch || changedDocs)state.loadDays(workDates+dueDates+summaryDates) else state.loadAll()
                    if(recordPatch)state.loadRecordDates(workDates)
                    if(replay!=null && changedDocs && channel.kind==PushKind.Webhook)state.loadRecordDates(summaryDates)
                }
                val lower = if (archived && archiveLoader==null) null else listOfNotNull(since, s.rangeDays?.let { today.minusDays(it-1L) }).maxOrNull()
                val threadDates = if (dayThreadSource != null && DayThreadPolicy.eligible(channel.kind, s))
                    publicationThreadDates(dueDates, state.json.optJSONObject("dayThreads"), changed, today) else emptyList()
                val scopedFinal = dayWorkOnly && archiveLoader != null
                val loaded = when {
                    repairOnly -> mergePublicationDays(pending.map { forDay(it) })
                    scopedFinal -> mergePublicationDays(threadDates.map { forDay(it) })
                    summaryPatch || changedDocs -> mergePublicationDays(summaryDates.map { forDay(it) })
                    recordPatch -> mergePublicationDays(workDates.map { forDay(it) })
                    else -> (if (manual) source else automaticSource ?: source)(lower,s.lines!=LinesMode.Off)
                }
                val raw = if (archived && since != null) loaded.copy(lines=loaded.lines.filter { day(it.startAt, zone()) >= since }) else loaded
                val reminderDue = !dayFinal && !manual && due.optLong("reminderAt").let { it > 0 && it <= started }
                val refreshReminders = !dayFinal && (!repairOnly || reminderDue)
                val reminderData = if (s.reminders && refreshReminders && indexed) reminderSource?.invoke() ?: raw else raw
                val reminders = if (reminderDue) reminders(channel,reminderData,due,started).filter { it.at <= started } else emptyList()
                val reminderOnly = reminderDue && !normalDue && !repairOnly
                val expectedEvents = mutableMapOf<LocalDate, Boolean>()
                suspend fun checkEvents(date: LocalDate, containsEvents: Boolean, document: Boolean): DayDocumentCheck {
                    if (containsEvents || since != null && date < since ||
                        RecordKind.Timeline !in s.records && RecordKind.Starred !in s.records) return DayDocumentCheck.Ready
                    val expected = expectedEvents.getOrPut(date) {
                        val events = documentEventSource?.invoke(date, manual, historical) ?: raw.events
                        val selection = if (dayWorkOnly || lower != null && date < lower) s.copy(rangeDays = null) else s
                        val selected = PushSnapshot(events = events).select(selection, since, today, zone())
                        selected.documentEvents(s).any { historical.documentDate(it.startAt) == date }
                    }
                    return if (expected) deferrals.mismatch(date, document) else DayDocumentCheck.Ready
                }
                suspend fun checkDay(date: LocalDate, markdown: String, hasRows: Boolean) =
                    checkEvents(date, hasRows && markdown.hasDocumentTimeline(), document = true)
                if (reminders.isNotEmpty()) {
                    val reminderDay = if (channel.kind in setOf(PushKind.LocalFolder, PushKind.MarkdownFolder, PushKind.Notion))
                        (if (archiveLoader != null) forDay(today) else raw).select(s, since, today, zone())
                        else PushSnapshot()
                    sendReminders(channel, values, reminders, state, started, reminderDay, ::checkDay)
                    val sentDaily = state.templates.optString(MemoryFolder.dailyPath(today))
                    val reachedDocument = channel.kind !in setOf(PushKind.MarkdownFolder, PushKind.LocalFolder, PushKind.Notion) ||
                        reminders.all { it.text in sentDaily }
                    if (reachedDocument) change(id) { j ->
                        acknowledgeReminder(id,j,reminders.flatMap { it.keys },started)
                    }
                }
                // 定稿日已经按日期限界；滚动窗口不能再以发送当天为基准截掉昨天。
                val data = if (dayWorkOnly) raw.select(s.copy(rangeDays = null), since, today, zone())
                    else raw.select(s, since, today, zone())
                val generator = MemoryFolder(today, zone())
                val files = (if (summaryOnly) summaryFiles(data, s, state, generator) else generator.generate(data, s)).toMutableMap()
                val generated=state.json.optJSONObject("generatedPaths")
                var rememberPaths: Set<String>?=null
                var generatedCount=0
                val categoryPaths = generator.categoryPaths(s)
                var categoryDirty: Set<String> = emptySet()
                if (categories != null && !dayWorkOnly && !summaryOnly) {
                    val added = if (changedDocs && lastDay != today.toString()) categoryPaths.intersect(setOf("ideas.md","decisions-and-facts.md")) else emptySet()
                    categoryDirty = categories.update(generator.categoryRows(data.validated(),s), if (changedDocs) summaryDates else null, added)
                    if (changedDocs) state.loadPaths(categoryDirty + "recent-days-index.md")
                }
                if(folderChannel && !dayWorkOnly && !summaryOnly && !changedDocs && generated!=null) {
                    rememberPaths=files.keys-"README.md"
                    generatedCount=rememberPaths.size
                }
                if(changedDocs) {
                    // 外部来源事件也随日窗加载，不能用这些局部行改写来源事件所属日期。
                    val allowedPaths=summaryDates.flatMap { listOf(MemoryFolder.dailyPath(it),MemoryFolder.weekPath(it),MemoryFolder.transcriptPath(it)) }.toSet()
                    val readme=files.getValue("README.md")
                    val recent=files["recent-days-index.md"]
                    files.keys.retainAll(allowedPaths)
                    if (categories != null && recent != null) {
                        for (path in categoryDirty) {
                            val parts = categories.body(path)
                            if (parts.isNotEmpty() || path in categoryPaths) files[path] = generator.categoryDocument(path,parts)
                        }
                        // 索引固定 30 行，局部生成时保留本轮未查询日期的摘要。
                        val previous = state.templates.optString("recent-days-index.md").lineSequence()
                            .filter { it.startsWith("- ") }.associateBy { it.take(12) }
                        files["recent-days-index.md"] = recent.split('\n').joinToString("\n") { line ->
                            if (line.startsWith("- ") && LocalDate.parse(line.substring(2,12)) !in summaryDates)
                                previous[line.take(12)] ?: line else line
                        }
                    }
                    if(folderChannel && generated!=null) {
                        val saved=generated.keys().asSequence().toSet()
                        rememberPaths=files.keys.toSet()
                        generatedCount=state.json.getInt("generatedCount") - saved.size + rememberPaths.size
                        files["README.md"]=readme.replace(Regex("(?m)^条数: [0-9]+$"), "条数: $generatedCount")
                    }
                }
                // 封存日仍使用完整来源清理正文，不因订阅滚动范围丢掉旧线索或恢复旧事件。
                val saved = state.json.optJSONObject("dayThreads")
                if (!dayWorkOnly && saved!=null) {
                    val archive = if(archiveLoader==null) generator.generate(raw.select(s.copy(rangeDays=null),since,today,zone()),s) else emptyMap()
                    saved.keys().forEach { key ->
                        val date=LocalDate.parse(key)
                        val path=MemoryFolder.dailyPath(date)
                        if(path !in files) {
                            val body = when {
                                archiveLoader==null -> archive[path]
                                changed!=null && date !in changed && !DayThreadPolicy.mutable(kotlinx.datetime.LocalDate.parse(key),kotlinx.datetime.LocalDate.parse(today.toString())) ->
                                    state.templates.optString(path).takeIf(String::isNotBlank)
                                else -> generator.generate(forDay(date).select(s.copy(rangeDays=null),since,today,zone()),s)[path]
                            }
                            if(body!=null)files[path]=body
                        }
                    }
                }
                // “最近一天”跨零点后，昨天会退出普通查询。已经开始推送的日文档仍要收齐昨晚的事件。
                val yesterday = today.minusDays(1)
                val closingDates = (threadDates + pending).toMutableSet()
                val publishedYesterday = lastDay == yesterday.toString() || state.files.has(MemoryFolder.dailyPath(yesterday))
                if (!summaryOnly && publishedYesterday &&
                    (channel.kind in setOf(PushKind.Email, PushKind.Telegram, PushKind.Ima) || channel.kind == PushKind.Webhook && full))
                    closingDates.add(yesterday)
                val extraDays = if (dayWorkOnly || archiveLoader == null || lower == null) emptyList() else
                    closingDates.filter { it < lower && (since == null || it >= since) }.map { date ->
                        val part = forDay(date).select(s.copy(rangeDays = null), since, today, zone())
                        val dayFiles = generator.generate(part, s)
                        for (path in listOf(MemoryFolder.dailyPath(date), MemoryFolder.transcriptPath(date)))
                            dayFiles[path]?.let { files[path] = it }
                        part
                    }
                val documentData = if (extraDays.isEmpty()) data else mergePublicationDays(extraDays + data)
                val threadScope = when {
                    repairOnly -> pending
                    pending.isNotEmpty() && !dayFinal -> (threadDates + pending).toSet()
                    else -> null
                }
                val preparedDays = dayThreadSource?.let { loader -> prepareDayThreads(files,state,channel,raw,today,
                    Instant.ofEpochMilli(started).atZone(zone()).hour,historical,changed,threadScope) { date,_,sub,zones,frozen ->
                    loader(date,if(archiveLoader==null) raw else forDay(date),sub,zones,frozen)
                } }.orEmpty()
                if (dayThreadSource == null) applyScreenTime(files, s, today)
                val nightWeeks = when {
                    repairOnly -> emptyList()
                    channel.kind !in setOf(PushKind.MarkdownFolder,PushKind.LocalFolder,PushKind.Webhook) -> emptyList()
                    changed==null -> nightWeekSource()
                    else -> changedNightWeeks(changed)
                }
                val weekFiles = nightWeeks.associate { app.resound.night.NightWeeks.path(it.weekStart) to it.markdown }
                val oldWeeks = state.json.optJSONObject("nightWeeks") ?: JSONObject()
                if(changed!=null) {
                    oldWeeks.keys().forEach { key ->
                        if(LocalDate.parse(key) !in changed) {
                            val path=app.resound.night.NightWeeks.path(kotlinx.datetime.LocalDate.parse(key))
                            state.templates.optString(path).takeIf(String::isNotEmpty)?.let { files[path]=it }
                        }
                    }
                }
                val removedWeeks = oldWeeks.keys().asSequence().filter { old -> !repairOnly && (changed==null || LocalDate.parse(old) in changed) && nightWeeks.none { it.weekStart.toString()==old } }.toList()
                weekFiles.forEach { (path,body) -> files[path]=body }
                removedWeeks.forEach { start -> files[app.resound.night.NightWeeks.path(kotlinx.datetime.LocalDate.parse(start))]="" }

                if (dayWorkOnly) {
                    val finalized = preparedDays.map { MemoryFolder.dailyPath(it.date) }.toSet() + weekFiles.keys + removedWeeks.map { app.resound.night.NightWeeks.path(kotlinx.datetime.LocalDate.parse(it)) }
                    // 定稿只写本轮生成的日期。传输层按局部写入处理，其他日子的文件不参与删除。
                    val paths = if (repairOnly) buildSet {
                        for (date in pending) {
                            add(MemoryFolder.dailyPath(date))
                            add(MemoryFolder.transcriptPath(date))
                            if (!folderChannel) add(MemoryFolder.weekPath(date))
                        }
                    } else finalized
                    files.keys.retainAll(paths)
                    if (!repairOnly) for (day in preparedDays) {
                        val transcript = MemoryFolder.transcriptPath(day.date)
                        state.templates.optString(transcript).takeIf(String::isNotEmpty)?.let { files[transcript] = it }
                    }
                }
                val current = RecordDelta.records(data, s)
                if (!reminderOnly && !dayFinal && nightWeeks.isEmpty() && removedWeeks.isEmpty() && oldWeeks.length()==0) trace.requireContent(if (summaryOnly) current.keys.count { it.startsWith("card:") || it.startsWith("review:") } else current.size)
                val description = when {
                    repairOnly && channel.kind == PushKind.Webhook -> sendDocuments(channel, values, documentData, s, files, state,
                        false, started, partial = true, scopedDays = deferrals.pendingDocuments, replay = replay, replayOnly = true, checkDay = ::checkDay)
                    dayWorkOnly && channel.kind == PushKind.Webhook -> "已检查每日线索"
                    reminderOnly -> "推了 ${reminders.size} 条提醒"
                    channel.kind in setOf(PushKind.MarkdownFolder, PushKind.LocalFolder) -> {
                        // 摘要即时推只刷新已有记录中的摘要，不提前发送尚未到触发点的整理结果。
                        for ((path, markdown) in files) {
                            if (!path.startsWith("daily/")) continue
                            if (!state.json.optBoolean("rebuilding") && state.files.optJSONObject(path)?.optString("sourceHash") == sha256(markdown)) continue
                            val date = LocalDate.parse(path.substringAfterLast('/').take(10))
                            if (checkDay(date, markdown, true) == DayDocumentCheck.Hold) state.protectedPaths += listOf(path, MemoryFolder.transcriptPath(date))
                        }
                        val batch = transport.syncFolder(values, state, files - state.protectedPaths, s.layout == FolderLayout.ByCategory, started, if (reminders.isNotEmpty()) 18 else 20,dayWorkOnly || summaryPatch)
                        more = batch.more; batch.description
                    }
                    channel.kind == PushKind.Webhook -> {
                        val selected = current.filter { (key,value) ->
                            (!summaryOnly || key.startsWith("card:") || key.startsWith("review:")) &&
                                (!recordPatch || state.recordDate(value,zone()) in workDates)
                        }
                        val previous = if (summaryOnly) JSONObject().also { j -> state.records.keys().asSequence().filter { it.startsWith("card:") || it.startsWith(
                            "review:") }.forEach { j.put(it, state.records.get(it)) } } else state.records
                        if (!full || summaryOnly) {
                            val delta = RecordDelta.changes(selected, previous)
                            val count = delta.getJSONArray("changes").length()
                            if (count > 0) transport.send(channel.kind, channel.format, values, PushMessage("整理结果变化", "", PushTopic.DailyMemory, null, started, memory = delta)).getOrThrow()
                            if (deferrals.pendingDocuments.isNotEmpty()) sendDocuments(channel, values, documentData, s, files, state,
                                false, started, partial = true, scopedDays = deferrals.pendingDocuments, checkDay = ::checkDay)
                            state.acknowledgeRecords(selected,zone(),summaryOnly)
                            if (summaryOnly) state.json.put("summaryDatesReady",true) else state.json.put("recordDatesReady",true)
                            "推了 $count 条变化"
                        } else {
                            sendDocuments(channel, values, documentData, s, files, state, false, started, checkDay = ::checkDay, scopedDays=if(changedDocs) summaryDates else null, replay=replay).also {
                                val acknowledged=if(changedDocs) current.filterValues { state.recordDate(it,zone()) in summaryDates } else current
                                state.acknowledgeRecords(acknowledged,zone())
                                state.json.put("recordDatesReady",true)
                            }
                        }
                    }
                    // ima 只能追加，没有“整篇重发”可言，始终按天比对。
                    channel.kind in setOf(PushKind.Notion, PushKind.Ima, PushKind.Telegram, PushKind.Email) -> sendDocuments(channel, values, documentData, s, files, state,
                        channel.kind == PushKind.Ima || channel.kind == PushKind.Notion && (dayFinal || s.incremental && !rebuild), started, summaryOnly,dayWorkOnly || summaryPatch, if (repairOnly) pending else if(changedDocs || summaryPatch && replay!=null) summaryDates else null,replay, repairOnly, ::checkDay)
                    else -> throw PushFailure("这个通道只支持摘要和提醒")
                }
                if(channel.kind==PushKind.Webhook) {
                    for(report in nightWeeks) {
                        val key=report.weekStart.toString();val payload=nightWeekPayload(report);val hash=sha256(payload.toString())
                        if(oldWeeks.optString(key)!=hash) {
                            transport.send(channel.kind,PushFormat.Json,values,PushMessage("夜里周报 · $key","",PushTopic.DailyMemory,null,started,memory=payload)).getOrThrow()
                            oldWeeks.put(key,hash);state.json.put("nightWeeks",oldWeeks);state.save()
                        }
                    }
                    for(key in removedWeeks) {
                        transport.send(channel.kind,PushFormat.Json,values,PushMessage("夜里周报已移除","",PushTopic.DailyMemory,null,started,memory=JSONObject().put("type","night_week").put("weekStart",key).put("deleted",true))).getOrThrow()
                        oldWeeks.remove(key);state.save()
                    }
                } else if(channel.kind in setOf(PushKind.MarkdownFolder, PushKind.LocalFolder)) {
                    for(report in nightWeeks)if(state.templates.optString(app.resound.night.NightWeeks.path(report.weekStart))==report.markdown)oldWeeks.put(report.weekStart.toString(),sha256(report.markdown))
                    removedWeeks.filter {state.templates.optString(app.resound.night.NightWeeks.path(kotlinx.datetime.LocalDate.parse(it))).isEmpty()}.forEach {oldWeeks.remove(it)}
                    state.json.put("nightWeeks",oldWeeks);state.save()
                }
                for (prepared in preparedDays) {
                    val path = MemoryFolder.dailyPath(prepared.date)
                    if (channel.kind == PushKind.Webhook) {
                        val previousHash = state.json.optJSONObject("dayThreads")?.optJSONObject(prepared.date.toString())?.optString("hash")
                        if (previousHash != prepared.hash) {
                            if (checkEvents(prepared.date, prepared.thread.overview.events > 0, document = false) == DayDocumentCheck.Hold) continue
                            transport.send(channel.kind, PushFormat.Json, values, PushMessage("一天的线索 · ${prepared.date}", "", PushTopic.DailyMemory, null, started,
                                memory = dayThreadPayload(prepared.thread, historical))).getOrThrow()
                            acknowledgeDay(state, prepared, started)
                        }
                    } else if (path !in state.protectedPaths && dayThreadSection(state.templates.optString(path)) == prepared.section) acknowledgeDay(state, prepared, started)
                }
                if (!repairOnly && preparedDays.isNotEmpty() && preparedDays.all { state.json.optJSONObject("dayThreads")?.optJSONObject(it.date.toString())?.optString("hash") == it.hash }) {
                    state.json.put("dayThreadInitialized", true); state.save()
                }
                if (!dayFinal && !repairOnly) change(id) { j ->
                    j.applyTimes(SubscriptionPlan.completed(s, j.times(), due.times(), started, more, summaryOnly, reminderOnly, NowMillis(now)) { zone().id })
                    if (more) j.put("summaryBatch", summaryOnly) else j.remove("summaryBatch")
                }
                val summaryCounts = state.json.optJSONObject("summaryCounts") ?: JSONObject()
                data.cards.map { LocalDate.ofEpochDay(it.date) }.plus(data.reviews.filter { it.type == "daily" }.map { LocalDate.parse(it.startDate) }).distinct().forEach { date ->
                    val path = MemoryFolder.dailyPath(date)
                    if (state.templates.optString(path) == files[path]) summaryCounts.put(path, data.cards.count { LocalDate.ofEpochDay(it.date) == date } + data.reviews
                        .count { it.type == "daily" && it.startDate == date.toString() })
                }
                state.json.put("summaryCounts", summaryCounts); state.save()
                if (!more && !reminderOnly) deferrals.complete(if (dayFinal) threadDates.toSet() - deferrals.pendingDocuments else pending)
                if (deferrals.hasPending || due.has("repairAt")) change(id) { j ->
                    if (deferrals.hasPending) {
                        val queuedAt = j.optLong("repairAt").takeIf { it > started }
                        j.put("repairAt", minOf(queuedAt ?: Long.MAX_VALUE, now() + 30_000))
                    } else j.remove("repairAt")
                }
                if (refreshReminders) reminderSchedule(channel, reminderData)
                if (dayFinal && more) throw PushFailure("每日线索尚有文件待写，稍后继续")
                if (!more && !reminderOnly && archiveWindow!=null) {
                    if (replay!=null) state.json.put("replayReady",true)
                    rememberPaths?.let { next ->
                        generated!!.keys().asSequence().toList().filter { it !in next }.forEach(generated::remove)
                        next.forEach { generated.put(it,true) }
                        state.json.put("generatedCount",generatedCount)
                        if (categories != null) {
                            categories.acknowledge()
                            state.json.put("categoryRowsReady",true)
                        }
                    }
                    state.json.put(configKey,settingsKey).put(cursorKey,archiveWindow.token)
                    if(trace.skipped.isEmpty()) state.json.put(cursorKey+"Date",today.toString())
                    else state.json.remove(cursorKey+"Date")
                    state.save()
                }
                Result.success(trace.success(description + if (more) "，余下文件已排队" else ""))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (trace.exception.isEmpty()) trace.exception = e.javaClass.simpleName; Result.failure(PushFailure(if (e is PushFailure) e
                .message ?: "同步失败" else "同步失败，请检查网络和通道配置")) }
            finally { update(id, false) }
            PushDiagnostics.record(prefs, channel, PushTopic.DailyMemory, result, trace)
            update(id, false, result)
            log(channel, (if (channel.kind in setOf(PushKind.MarkdownFolder, PushKind.LocalFolder)) "同步文件夹 · " else "推送订阅 · ") + (result.getOrNull() ?: "失败"), result.map { Unit })
            if (result.isSuccess && (!dayFinal || meta(id).has("repairAt"))) { if (manual) queued.remove(id); plan(id, !manual) }
            else if (manual) { change(id) { it.put("batchAt", now() + 30_000) }; plan(id) }
            result
          }
        }
    }
    private suspend fun sendReminders(channel: PushChannel, values: Map<String, String>, reminders: List<SubscriptionReminder>, state: PushSyncState, at: Long,
        data: PushSnapshot, checkDay: suspend (LocalDate, String, Boolean) -> DayDocumentCheck) {
        val body = reminders.joinToString("\n") { "- ${it.text}" }
        suspend fun sendStandalone() {
            for (reminder in reminders) {
                transport.send(channel.kind, channel.format, values,
                    PushMessage("待办提醒", reminder.text, PushTopic.TodoReminder, null, at)).getOrThrow()
                change(channel.id) { j ->
                    acknowledgeReminder(channel.id,j,reminder.keys,at)
                }
            }
        }
        if (channel.kind !in setOf(PushKind.MarkdownFolder, PushKind.LocalFolder, PushKind.Notion)) return sendStandalone()
        val date = day(at, zone()); val path = MemoryFolder.dailyPath(date)
        val generated = MemoryFolder(date, zone()).generate(data, channel.subscription)
        val base = state.templates.optString(path).takeIf(String::isNotBlank) ?: generated[path]
            ?: MemoryFolder.card("每日记录", "$date", "提醒", "$date · 提醒", reminders.size, "")
        val markdown = replaceScreenTimeSection(base, null).substringBefore("<!-- resound:reminders -->").trimEnd() +
            "\n\n<!-- resound:reminders -->\n## 提醒\n$body\n"
        val files = mutableMapOf(path to markdown)
        val transcript = MemoryFolder.transcriptPath(date)
        state.templates.optString(transcript).takeIf(String::isNotBlank)?.let { files[transcript] = it }
        val historical = app.resound.platform.HistoricalZones.history()
        val rows = channel.kind != PushKind.Notion || data.documentEvents(channel.subscription).any { historical.documentDate(it.startAt) == date }
        if (checkDay(date, markdown, rows) == DayDocumentCheck.Hold) return sendStandalone()
        if (channel.kind in setOf(PushKind.MarkdownFolder, PushKind.LocalFolder)) {
            if (!state.templates.has("README.md")) files["README.md"] = generated.getValue("README.md")
            transport.syncFolder(values, state, files, channel.subscription.layout == FolderLayout.ByCategory, at, partial = true)
        } else sendDocuments(channel, values, data, channel.subscription, files, state, true, at, partial = true, checkDay = checkDay)
    }
    private suspend fun summaryFiles(data: PushSnapshot, s: PushSubscription, state: PushSyncState, generator: MemoryFolder): Map<String, String> {
        val fresh = generator.generate(data.copy(events = emptyList(), items = emptyList(), lines = emptyList()), s.copy(records = emptySet(), lines = LinesMode.Off))
        val old = state.json.optJSONObject("summaryCounts") ?: JSONObject()
        val dates = data.cards.map { LocalDate.ofEpochDay(it.date).toString() } + data.reviews.filter { it.type == "daily" }.map { it.startDate }
        return SummaryTemplates.merge(fresh, state.templates.keys().asSequence().associateWith { state.templates.getString(it) },
            old.keys().asSequence().associateWith { old.optInt(it) }, dates.groupingBy { it }.eachCount())
    }
    private suspend fun sendDocuments(channel: PushChannel, values: Map<String, String>, data: PushSnapshot, s: PushSubscription,
        files: Map<String, String>, state: PushSyncState, incremental: Boolean, at: Long, summariesOnly: Boolean = false,partial:Boolean=false,
        scopedDays:Set<LocalDate>?=null, replay:ReplayDocuments?=null, replayOnly:Boolean=false,
        checkDay: suspend (LocalDate, String, Boolean) -> DayDocumentCheck): String {
        val documents = dayDocuments(data, files)
        val scopedPaths = scopedDays?.mapTo(hashSetOf(), MemoryFolder::dailyPath)
        if (scopedPaths != null) documents.keys.retainAll(scopedPaths)
        val present = documents.keys.toSet()
        if (channel.kind == PushKind.Webhook) state.files.keys().asSequence().toList().filter { PushTrace.current()?.skipped.isNullOrEmpty() && it.startsWith("daily/") &&
            it !in documents && (scopedPaths == null || it in scopedPaths) }.forEach { path ->
            documents[path] = MemoryFolder.card("每日记录", path.substringAfterLast('/').take(10), "已删除或移出范围", "当天已无记录", 0, "")
        }
        val zones = app.resound.platform.HistoricalZones.history()
        val rowsByDate = RecordDelta.records(data,s).entries.groupBy { (_, row) ->
            val atMillis = row.optLong("start", row.optLong("at"))
            state.recordDate(row, ZoneId.of(zones.zoneAt(atMillis).id)).toString()
        }
        var count = 0
        val replayRows=mutableListOf<ReplayDocuments.Entry>()
        suspend fun sendDay(date:String,payload:JSONObject) {
            transport.send(channel.kind,channel.format,values,PushMessage("每日记忆文档 · $date","$date 的记忆文档",
                PushTopic.DailyMemory,null,at,memory=payload)).getOrThrow()
        }
        for ((path, markdown) in documents) {
            val date = path.substringAfterLast('/').take(10)
            val transcript = files[MemoryFolder.transcriptPath(LocalDate.parse(date))].orEmpty()
            val body = markdown + if (transcript.isNotEmpty()) "\n$transcript" else ""
            val hash = sha256(body)
            if (incremental && state.files.optJSONObject(path)?.optString("sourceHash") == hash) continue
            val records = rowsByDate[date].orEmpty().associate { it.key to it.value }
            if (replay == null && path in present && checkDay(LocalDate.parse(date), markdown, records.keys.any { it.startsWith("event:") }) == DayDocumentCheck.Hold) continue
            val ima = if (channel.kind == PushKind.Ima) ImaAppend.build(data, s, records, state.files.optJSONObject(path), summariesOnly, LocalDate.parse(date), at, zone()) else null
            // ima 的标题取自一级标题，要固定下来才搜得到；文件头是给智能体看的，不带。
            val payload = JSONObject().put("type", "daily_memory").put("version", 1).put("app", "resound").put("date", date).put("generatedAt", at)
                .put("utcOffset", app.resound.platform.HistoricalZones.history().let { h -> h.offset(h.zonesOn(kotlinx.datetime.LocalDate.parse(date)).first().from) })
                .put("markdown", if (ima == null) body.replace(MemoryFolder.UPDATED, MemoryFolder.updatedText(at)) else "# 每日记忆文档 · $date\n\n" + imaBody(markdown, transcript))
                .put("data", JSONObject().apply {
                    listOf("event" to "events", "item" to "items", "card" to "cards", "review" to "reviews", "line" to "lines").forEach { (kind, key) ->
                        if (kind != "line" || s.lines != LinesMode.Off) put(key, JSONArray(records.filterKeys { it.startsWith("$kind:") }.values.toList()))
                    }
                    put("review", records.filterKeys { it.startsWith("review:") }.values.firstOrNull() ?: JSONObject.NULL)
                })
            ima?.let { append ->
                append.markdown?.let { payload.put("imaAppend", it) }
                state.files.optJSONObject(path)?.optString("noteId")?.takeIf(String::isNotBlank)?.let { payload.put("imaNoteId", it) }
            }
            if (replay != null) {
                replayRows.add(ReplayDocuments.Entry(date,body,payload.put("markdown",""),channel.kind==PushKind.Webhook && path !in present))
                continue
            }
            sendDay(date,payload)
            val fingerprint = JSONObject().put("sourceHash", hash)
            // 记下已写进笔记的记录指纹和笔记编号，下次只追加变化；笔记编号由发送层写回。
            ima?.let { fingerprint.put("records", JSONObject(it.hashes)); payload.optString("imaNoteId").takeIf(String::isNotBlank)?.let { id -> fingerprint.put("noteId", id) } }
            state.files.put(path, fingerprint)
            state.templates.put(path, files[path] ?: markdown)
            files.filterKeys { it.startsWith("weekly/") }.forEach { (key, value) -> state.templates.put(key, value) }
            if (transcript.isNotEmpty()) state.templates.put(MemoryFolder.transcriptPath(LocalDate.parse(date)), transcript)
            if (channel.kind == PushKind.Webhook && path !in files) { state.files.remove(path); state.templates.remove(path) }
            state.save(); count++
        }
        if (replay != null) {
            replay.replace(scopedDays,replayRows)
            val touched=replayRows.mapTo(hashSetOf()) { it.date }
            count=replay.publish(if (replayOnly) replayRows else null) { row ->
                val hasRows = row.payload.optJSONObject("data")?.optJSONArray("events")?.length()?.let { it > 0 } == true
                val timeline = row.body.hasDocumentTimeline()
                if (!row.removed && (!timeline || !hasRows)) {
                    when (row.cachedCheck(timeline, hasRows)) {
                        DayDocumentCheck.Ready -> Unit
                        DayDocumentCheck.Release -> PushTrace.current()?.notices?.add(DayDocumentDeferrals.releaseNotice(row.date))
                        else -> {
                            val check = checkDay(LocalDate.parse(row.date), row.body, hasRows)
                            if (check == DayDocumentCheck.Hold) return@publish false
                            replay.rememberCheck(row, timeline, hasRows, check)
                        }
                    }
                }
                val payload=row.payload.put("generatedAt",at).put("markdown",row.body.replace(MemoryFolder.UPDATED,MemoryFolder.updatedText(at)))
                sendDay(row.date,payload)
                if(row.date in touched) {
                    val date=LocalDate.parse(row.date)
                    val path=MemoryFolder.dailyPath(date)
                    if(row.removed || channel.kind==PushKind.Webhook && path !in files) {
                        state.files.remove(path)
                        state.templates.remove(path)
                    } else {
                        state.files.put(path,JSONObject().put("sourceHash",sha256(row.body)))
                        state.templates.put(path,files[path] ?: documents.getValue(path))
                        files[MemoryFolder.transcriptPath(date)]?.let { state.templates.put(MemoryFolder.transcriptPath(date),it) }
                    }
                    state.save()
                }
                true
            }
            files.filterKeys { it.startsWith("weekly/") }.forEach { (path,body) -> state.templates.put(path,body) }
            state.save()
        }
        if (channel.kind == PushKind.Notion && !partial) state.files.keys().asSequence().toList().filter { PushTrace.current()?.skipped.isNullOrEmpty() && it.startsWith("daily/") &&
            it !in documents }.forEach { path ->
            transport.deleteNotionDay(values, path.substringAfterLast('/').take(10))
            state.files.remove(path); state.templates.remove(path); state.save(); count++
        }
        return "更新 $count 天的文档"
    }
    private suspend fun applyScreenTime(files: MutableMap<String, String>, s: PushSubscription, today: LocalDate) {
        files.keys.toList().filter { it.startsWith("daily/") }.forEach { path ->
            files[path] = replaceScreenTimeSection(files.getValue(path), null)
        }
    }
}

private fun String.hasDocumentTimeline() = contains("\n## 时间线\n<a id=\"E")

internal const val SCREEN_TIME_MARKER = "<!-- resound:screen-time -->"
internal const val SCREEN_TIME_END = "<!-- /resound:screen-time -->"

internal fun replaceScreenTimeSection(content: String, markdown: String?): String {
    val start = content.indexOf(SCREEN_TIME_MARKER)
    val prefix: String
    val suffix: String
    if (start < 0) {
        prefix = content.trimEnd()
        suffix = ""
    } else {
        prefix = content.substring(0, start).trimEnd()
        val after = start + SCREEN_TIME_MARKER.length
        val end = content.indexOf(SCREEN_TIME_END, after)
        suffix = when {
            end >= 0 -> content.substring(end + SCREEN_TIME_END.length).trimStart()
            else -> {
                val rest = content.substring(after)
                val next = rest.indexOf("<!-- resound:")
                if (next >= 0) rest.substring(next).trimStart() else ""
            }
        }
    }
    val body = markdown?.trimEnd()?.takeIf { it.isNotEmpty() }
    val core = if (body == null) prefix else prefix + "\n\n$SCREEN_TIME_MARKER\n## 屏幕时间\n$body\n$SCREEN_TIME_END"
    val joined = if (suffix.isEmpty()) core else core.trimEnd() + "\n\n" + suffix.trimEnd()
    return if (joined.isEmpty()) joined else joined + "\n"
}
