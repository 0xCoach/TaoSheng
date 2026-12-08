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

internal val PushKind.sendsDocumentMessages: Boolean get() = this == PushKind.Email || this == PushKind.Telegram
internal fun messageBaselineKey(id: Long) = "message-document-baseline-$id"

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
    var dayThreadSource: (suspend (LocalDate, List<app.resound.data.MemoryEventEntity>, PushSubscription, app.resound.platform.ZoneHistory, Boolean) -> DayThreadSource)? = null
    var nightWeekSource: suspend () -> List<app.resound.night.WeeklyReport> = ::currentNightWeeks
    var reminderSettings: () -> AppointmentReminders = { AppointmentReminders() }
    var reviewsEnding: suspend (LocalDate) -> List<LocalDate> = { emptyList() }
    var reminderSource: (suspend () -> PushSnapshot)? = null
    var publicationChanges: PublicationChanges? = null
    lateinit var publicationDates: suspend (LocalDate?, LocalDate, PushSubscription) -> Set<LocalDate>
    lateinit var archiveSource: suspend (LocalDate, Boolean, Boolean, app.resound.platform.ZoneHistory) -> PushSnapshot
    var screenTimeMarkdown: suspend (LocalDate) -> String? = { null }
    suspend fun retryDocument(channel: PushChannel, values: Map<String, String>, date: LocalDate): Boolean =
        gates.getOrPut(channel.id) { Mutex() }.withLock {
            val s = channel.subscription
            val zones = app.resound.platform.HistoricalZones.history()
            val at = now()
            val today = day(at, zone())
            if (channel.kind.sendsDocumentMessages && s.rangeDays == 1 && date != today.minusDays(1)) return@withLock false
            val days = PublishedDays(s, today, zones, zone()) { d -> archiveSource(d, s.lines != LinesMode.Off, false, zones) }
            val state = PushSyncState(File(directory, "${channel.id}.json"), indexed = publicationChanges != null, partial = true)
            seedMessageDocuments(channel, state)
            state.loadDays(setOf(date))
            val thread = prepareThreads(days, state, channel, today, at, zones, setOf(date), setOf(date)).singleOrNull()
            val doc = days.load(date, thread?.section) ?: return@withLock false
            if (channel.kind in setOf(PushKind.LocalFolder, PushKind.MarkdownFolder)) {
                val files = mutableMapOf(MemoryFolder.dailyPath(date) to doc.markdown)
                doc.transcript?.let { files[MemoryFolder.transcriptPath(date)] = it }
                transport.syncFolder(values, state, files, s.layout == FolderLayout.ByCategory, at, partial = true)
            } else sendDocuments(channel, values, setOf(date), state, channel.kind.sendsDocumentMessages && s.incremental, at, partial = true) { doc }
            if (thread != null && state.templates.optString(MemoryFolder.dailyPath(date)) == doc.markdown) acknowledgeDay(state, thread, at)
            true
        }

    private suspend fun prepareThreads(days: PublishedDays, state: PushSyncState, channel: PushChannel, today: LocalDate,
        at: Long, zones: app.resound.platform.ZoneHistory, changed: Set<LocalDate>?, only: Set<LocalDate>? = null): List<PreparedDay> {
        val loader = dayThreadSource ?: return emptyList()
        return prepareDayThreads(state, channel, today, Instant.ofEpochMilli(at).atZone(zone()).hour, zones, changed, only) { date, sub, history, frozen ->
            val input = days.input(date)
            loader(date, input.timeline, sub, history, frozen)
        }
    }

    private val gates = ConcurrentHashMap<Long, Mutex>()
    private val states = ConcurrentHashMap<Long, MutableStateFlow<PushChannelStatus>>()
    private val queued = ConcurrentHashMap<Long, Long>()

    suspend fun initializeMessageDocuments(id: Long) {
        if (!prefs.contains(messageBaselineKey(id))) return
        gates.getOrPut(id) { Mutex() }.withLock {
            val channel = channelById(id) ?: return@withLock
            update(id, true)
            try {
                seedMessageDocuments(channel, PushSyncState(File(directory, "$id.json"), indexed = publicationChanges != null, partial = true))
            } finally { update(id, false) }
        }
    }

    private suspend fun seedMessageDocuments(channel: PushChannel, state: PushSyncState) {
        if (!channel.kind.sendsDocumentMessages) return
        val key = messageBaselineKey(channel.id)
        val upgradeAt = prefs.getLong(key, 0)
        if (upgradeAt == 0L) return
        if (state.json.optLong("messageBaselineAt") != upgradeAt) {
            val s = channel.subscription
            val localZone = zone()
            val today = day(upgradeAt, localZone)
            val through = if (s.rangeDays == 1) today.minusDays(1) else today
            val since = if (state.json.has("since")) state.since(s, today) else null
            val lower = listOfNotNull(since, s.rangeDays?.let { through.minusDays(it - 1L) }).maxOrNull()
            val historical = app.resound.platform.HistoricalZones.history()
            for (date in publicationDates(lower, through, s)) {
                val days = PublishedDays(s, today, historical, localZone) { archiveSource(it, s.lines != LinesMode.Off, false, historical) }
                val doc = days.load(date) ?: continue
                state.files.put(MemoryFolder.dailyPath(date), JSONObject().put("messageHash", sha256(doc.body)))
            }
            state.json.put("messageBaselineAt", upgradeAt)
            state.save()
        }
        check(prefs.edit().remove(key).commit())
    }

    private fun meta(id: Long): JSONObject = try { JSONObject(prefs.getString("subscription-$id", "{}")!!) }
    catch (caught: org.json.JSONException) {
        FailureNotes.record("push/SubscriptionRuntime.kt:36", caught)

        File(directory, "$id.json").delete()
        android.database.sqlite.SQLiteDatabase.deleteDatabase(File(directory,"$id.receipts"))
        check(prefs.edit().putString("subscription-$id", "{}").putBoolean("state-reset-$id", true).commit())
        JSONObject()
    }
    @Synchronized private fun change(id: Long, block: (JSONObject) -> Unit) {
        val j = meta(id)
        j.remove("repairAt") // 清理旧版任务时间
        block(j)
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
        prefs.edit().remove("subscription-$id").remove(messageBaselineKey(id)).commit()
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
        prefs.edit().remove(messageBaselineKey(id)).commit()
        change(id) { it.remove("batchAt"); it.remove("changeAt"); it.remove("lastPushAt"); it.remove("folderRetryAt") }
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
    private fun deadline(id: Long): Long? = meta(id).let { meta ->
        SubscriptionPlan.deadline(meta.times())?.let { maxOf(it, meta.optLong("folderRetryAt")) }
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
        if ((result.exceptionOrNull() as? PushFailure)?.retryAt != null) return false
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
                seedMessageDocuments(channel, state)
                val messageChannel = channel.kind.sendsDocumentMessages
                val incrementalMessages = messageChannel && s.incremental && !rebuild
                var partialDay=dayFinal && indexed && !rebuild && !state.json.optBoolean("rebuilding")
                val identity = sha256(channel.kind.name + canonical(JSONObject(values.filterKeys { it in setOf("account", "url", "folder", "treeUri", "databaseId", "chatId", "to", "cloudKind", "s3") })))
                if (state.json.has("destination") && state.json.getString("destination") != identity) {
                    partialDay=false
                    state.loadAll()
                    state.files.keys().asSequence().toList().forEach { state.files.remove(it) }
                    state.records.keys().asSequence().toList().forEach { state.records.remove(it) }
                    state.templates.keys().asSequence().toList().forEach { state.templates.remove(it) }
                    state.json.remove("replayCursor");state.json.remove("recordDatesReady");state.json.remove("summaryCursor");state.json.remove("dayFinalCursor");state.json.remove("archiveCursor");state.json.remove("dayThreads"); state.json.remove("dayThreadInitialized"); state.json.remove("since"); state.json.remove("temporary"); state.json.remove("rebuilding"); state.json.remove("directoriesReady")
                }
                state.json.put("destination", identity); state.save()
                val today = day(started, zone())
                val through = if (messageChannel && s.rangeDays == 1) today.minusDays(1) else today
                val since = state.since(s, today, rebuild && !messageChannel).takeUnless { messageChannel && rebuild }
                if (rebuild && channel.kind in setOf(PushKind.MarkdownFolder, PushKind.LocalFolder)) { state.json.put("rebuilding", true); state.save() }
                val summaryOnly = !dayFinal && !manual && !state.json.optBoolean("rebuilding") && (due.optBoolean("summaryBatch") || !due.has("batchAt") && due.optLong("summaryAt")
                    .let { it > 0 && it <= started } &&
                    listOf("scheduleAt", "fullAt", "changeAt", "batchAt").none { due.optLong(it).let { at -> at > 0 && at <= started } })
                val historical = app.resound.platform.HistoricalZones.history()
                val settingsKey = "calendar-day-v1/" + manual.toString() + s.toString() +
                    (if (app.resound.AppGraph.isEnvSoundReady) app.resound.AppGraph.envSound.settings.value.toString() else "") + historical.changes.toString() + historical.zoneAt(0).id +
                    (if (app.resound.AppGraph.isNightReady) app.resound.AppGraph.night.settings.value.toString() else "")
                val full = !s.incremental || rebuild || due.optLong("fullAt").let { it > 0 && it <= started }
                val replay = if (indexed && !dayFinal && !summaryOnly && !manual && !rebuild &&
                    (messageChannel && !s.incremental && s.rangeDays != 1 ||
                     (channel.kind==PushKind.Webhook && full || channel.kind==PushKind.Notion && !s.incremental)))
                    ReplayDocuments(File(directory,"$id.receipts")) else null
                val cursorKey=when { dayFinal -> "dayFinalCursor"; summaryOnly -> "summaryCursor"; replay!=null -> "replayCursor"; else -> "archiveCursor" }
                val configKey=when { dayFinal -> "dayFinalConfig"; summaryOnly -> "summaryConfig"; replay!=null -> "replayConfig"; else -> "archiveConfig" }
                if (channel.kind in setOf(PushKind.MarkdownFolder,PushKind.LocalFolder,PushKind.Webhook)) refreshPublishedWeeks()
                val archiveWindow = publicationChanges?.seal(
                    state.json.optString(cursorKey).takeIf { state.json.optString(configKey)==settingsKey && !rebuild },
                    zone())
                val changed = archiveWindow?.days?.flatMapTo(mutableSetOf()) { listOf(it.minusDays(1),it,it.plusDays(1)) }
                // 同日、同订阅的成功增量轮次若无写入，只复核最近三个可变日和周报。
                // 分通道保留显式全量、定时全量、不可去重的发送，以及尚未完成的分批同步。
                val unchanged = replay==null && !dayFinal && !manual && s.incremental && !s.reminders && changed?.isEmpty()==true &&
                    state.json.optString(cursorKey+"Date")==today.toString() && !due.has("batchAt") &&
                    !state.json.optBoolean("rebuilding") && !state.json.has("temporary") &&
                    due.optLong("fullAt").let { it<=0 || it>started } &&
                    channel.kind in setOf(PushKind.MarkdownFolder,PushKind.LocalFolder,PushKind.Webhook,PushKind.Notion,PushKind.Ima)
                val dayWorkOnly=dayFinal || unchanged
                partialDay=(partialDay && changed!=null) || unchanged
                val dueDates=DayThreadPolicy.dates(today.toKotlinLocalDate(),Instant.ofEpochMilli(started).atZone(zone()).hour,
                    !state.json.optBoolean("dayThreadInitialized")).map { LocalDate.parse(it.toString()) }
                val summaryPatch = !dayWorkOnly && summaryOnly && changed!=null && (reminderSource != null || !s.reminders) &&
                    channel.kind in setOf(PushKind.LocalFolder, PushKind.MarkdownFolder, PushKind.Notion, PushKind.Ima, PushKind.Email, PushKind.Telegram)
                val lastDay=state.json.optString(cursorKey+"Date")
                val folderChannel = channel.kind in setOf(PushKind.LocalFolder,PushKind.MarkdownFolder)
                val categories = if (folderChannel && indexed && s.layout == FolderLayout.ByCategory)
                    CategoryDocuments(File(directory, "$id.receipts")) else null
                val changedDocs = !dayWorkOnly && !manual && !summaryOnly && (folderChannel || s.incremental || replay!=null || channel.kind==PushKind.Ima) && (reminderSource != null || !s.reminders) && changed!=null &&
                    state.json.optString(configKey)==settingsKey &&
                    lastDay.isNotEmpty() &&
                    (replay!=null || folderChannel || channel.kind in setOf(PushKind.Notion,PushKind.Ima) || due.optLong("fullAt").let { it<=0 || it>started }) &&
                    (replay!=null || incrementalMessages || channel.kind in setOf(PushKind.Notion,PushKind.Ima) || folderChannel && state.json.has("generatedCount") &&
                        (categories == null || state.json.optBoolean("categoryRowsReady")))
                val recordPatch = replay==null && !dayWorkOnly && !manual && channel.kind==PushKind.Webhook && (s.incremental || summaryOnly) &&
                    (reminderSource != null || !s.reminders) && changed!=null && (state.json.optBoolean("recordDatesReady") || summaryOnly && state.json.optBoolean("summaryDatesReady")) &&
                    lastDay.isNotEmpty() &&
                    (summaryOnly || due.optLong("fullAt").let { it<=0 || it>started })
                val archivedData = mutableMapOf<LocalDate,PushSnapshot>()
                suspend fun forDay(date: LocalDate): PushSnapshot {
                    return archivedData.getOrPut(date) {
                        archiveSource(date, s.lines != LinesMode.Off, manual, historical)
                    }
                }
                val workDates = changed.orEmpty().toMutableSet()
                if (lastDay != today.toString()) {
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
                    if(partialDay || summaryPatch || recordPatch || changedDocs)state.loadDays(workDates+dueDates+summaryDates) else state.loadAll()
                    if(recordPatch)state.loadRecordDates(workDates)
                    if(replay!=null && changedDocs && channel.kind==PushKind.Webhook)state.loadRecordDates(summaryDates)
                }
                val lower = listOfNotNull(since, s.rangeDays?.let { through.minusDays(it-1L) }).maxOrNull()
                val threadDates = if (dayThreadSource != null && DayThreadPolicy.eligible(channel.kind, s))
                    publicationThreadDates(dueDates, state.json.optJSONObject("dayThreads"), changed, today) else emptyList()
                val catalog = if (!dayWorkOnly && !summaryPatch && !changedDocs && !recordPatch)
                    publicationDates(lower, through, s) else null
                val datesOnly = indexed && catalog != null && !folderChannel && channel.kind != PushKind.Webhook && !summaryOnly
                val loaded = when {
                    dayWorkOnly -> mergePublicationDays(threadDates.map { forDay(it) })
                    summaryPatch || changedDocs -> mergePublicationDays(summaryDates.map { forDay(it) })
                    recordPatch -> mergePublicationDays(workDates.map { forDay(it) })
                    datesOnly -> PushSnapshot() // 目录只决定日期。日文档在投递时按日读取。
                    else -> mergePublicationDays(requireNotNull(catalog).map { forDay(it) })
                }
                val raw = loaded
                val reminderDue = !dayFinal && !manual && due.optLong("reminderAt").let { it > 0 && it <= started }
                val reminderData = if (s.reminders && !dayFinal) reminderSource?.invoke() ?: raw else raw
                val reminders = if (reminderDue) reminders(channel,reminderData,due,started).filter { it.at <= started } else emptyList()
                val reminderOnly = !dayFinal && reminderDue && listOf("scheduleAt", "fullAt", "changeAt", "summaryAt", "batchAt").none { due.optLong(it).let { at -> at > 0 && at <= started } }
                val data = if (through == today) raw.select(s, since, today, zone())
                    else raw.select(s.copy(rangeDays = null), lower, today, zone())
                val generator = MemoryFolder(today, zone())
                val inventory = generator.catalog(data, s)
                val files = inventory.files.toMutableMap()
                val dayPaths = inventory.dayPaths.toMutableSet()
                val days = PublishedDays(s, today, historical, zone(), ::forDay)
                val preparedDays = prepareThreads(days, state, channel, today, started, historical, changed)
                val threads = preparedDays.associateBy { it.date }.toMutableMap()
                val attachReminder = channel.kind in setOf(PushKind.LocalFolder, PushKind.MarkdownFolder, PushKind.Notion)
                suspend fun document(date: LocalDate): PublishedDay? {
                    if (date !in threads && state.json.optJSONObject("dayThreads")?.has(date.toString()) == true) {
                        prepareThreads(days, state, channel, today, started, historical, setOf(date), setOf(date))
                            .singleOrNull()?.let { threads[date] = it }
                    }
                    val section = threads[date]?.section
                    val notes = if (attachReminder && date == today) reminders.map { it.text } else emptyList()
                    return days.load(date, section, notes)
                }
                if (reminders.isNotEmpty() && !attachReminder) for (reminder in reminders) {
                    transport.send(channel.kind, channel.format, values,
                        PushMessage("待办提醒", reminder.text, PushTopic.TodoReminder, null, started)).getOrThrow()
                    change(id) { acknowledgeReminder(id, it, reminder.keys, started) }
                }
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
                    rememberPaths=(files.keys - "README.md") + dayPaths
                    generatedCount=rememberPaths.size
                }
                if(changedDocs) {
                    // 外部来源事件也随日窗加载，不能用这些局部行改写来源事件所属日期。
                    val allowedPaths=summaryDates.flatMap { listOf(MemoryFolder.dailyPath(it),MemoryFolder.weekPath(it),MemoryFolder.transcriptPath(it)) }.toSet()
                    val readme=files.getValue("README.md")
                    val recent=files["recent-days-index.md"]
                    files.keys.retainAll(allowedPaths)
                    dayPaths.retainAll(allowedPaths)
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
                        rememberPaths=files.keys + dayPaths
                        generatedCount=state.json.getInt("generatedCount") - saved.size + rememberPaths.size
                        files["README.md"]=readme.replace(Regex("(?m)^条数: [0-9]+$"), "条数: $generatedCount")
                    }
                }
                val candidateDates = dayPaths.filter { it.startsWith("daily/") }
                    .mapTo(sortedSetOf()) { LocalDate.parse(it.substringAfterLast('/').take(10)) }
                if (datesOnly) candidateDates.addAll(requireNotNull(catalog))
                val reportDates = data.reviews.map { LocalDate.parse(it.startDate) } + data.cards.map { LocalDate.ofEpochDay(it.date) }
                if (summaryOnly) candidateDates.retainAll(reportDates.toSet())
                if (dayWorkOnly) candidateDates.clear()
                candidateDates.addAll(threads.keys)
                if (!folderChannel && !dayWorkOnly) candidateDates.addAll(reportDates.filter { date ->
                    (lower == null || date >= lower) && (!changedDocs || date in summaryDates)
                })
                val yesterday = today.minusDays(1)
                if (!dayWorkOnly && !summaryOnly && (since == null || yesterday >= since) &&
                    (lastDay == yesterday.toString() || state.files.has(MemoryFolder.dailyPath(yesterday))) &&
                    (channel.kind in setOf(PushKind.Email, PushKind.Telegram, PushKind.Ima) || channel.kind == PushKind.Webhook && full))
                    candidateDates.add(yesterday)
                if (!dayWorkOnly && !summaryOnly && !reminderOnly) {
                    state.files.keys().asSequence().filter { it.startsWith("daily/") }.forEach { path ->
                        val date = LocalDate.parse(path.substringAfterLast('/').take(10))
                        if ((lower == null || date >= lower) && date <= today && (!changedDocs || date in summaryDates))
                            candidateDates.add(date)
                    }
                }
                if (reminderOnly) candidateDates.clear()
                if (attachReminder && reminders.isNotEmpty()) candidateDates.add(today)
                if (messageChannel) candidateDates.removeAll { it > through || (lower != null && it < lower) }
                val nightWeeks = when {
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
                val removedWeeks = oldWeeks.keys().asSequence().filter { old -> (changed==null || LocalDate.parse(old) in changed) && nightWeeks.none { it.weekStart.toString()==old } }.toList()
                weekFiles.forEach { (path,body) -> files[path]=body }
                removedWeeks.forEach { start -> files[app.resound.night.NightWeeks.path(kotlinx.datetime.LocalDate.parse(start))]="" }

                if (dayWorkOnly) files.keys.retainAll(weekFiles.keys + removedWeeks.map {
                    app.resound.night.NightWeeks.path(kotlinx.datetime.LocalDate.parse(it)) })
                if (reminderOnly) files.keys.retainAll(setOf("README.md"))
                if (folderChannel) {
                    // 部分更新只触碰已重新取数的日期，其他日文件交由远端保留。
                    for (date in candidateDates) {
                        val doc = document(date) ?: continue
                        files[MemoryFolder.dailyPath(date)] = doc.markdown
                        doc.transcript?.let { files[MemoryFolder.transcriptPath(date)] = it }
                    }
                }
                val current = RecordDelta.records(data, s)
                if (!reminderOnly && !dayFinal && nightWeeks.isEmpty() && removedWeeks.isEmpty() && oldWeeks.length()==0) trace.requireContent(if (summaryOnly) current.keys.count { it.startsWith("card:") || it.startsWith("review:") } else current.size)
                val description = when {
                    dayWorkOnly && channel.kind == PushKind.Webhook -> "已检查每日线索"
                    reminderOnly && !attachReminder -> "推了 ${reminders.size} 条提醒"
                    channel.kind in setOf(PushKind.MarkdownFolder, PushKind.LocalFolder) -> {
                        val outgoing = files
                        val batch = transport.syncFolder(values, state, outgoing, s.layout == FolderLayout.ByCategory, started, if (reminders.isNotEmpty()) 18 else 20,dayWorkOnly || summaryOnly || reminderOnly)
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
                            state.acknowledgeRecords(selected,zone(),summaryOnly)
                            if (summaryOnly) state.json.put("summaryDatesReady",true) else state.json.put("recordDatesReady",true)
                            "推了 $count 条变化"
                        } else {
                            sendDocuments(channel, values, candidateDates, state, false, started, scopedDays=if(changedDocs) summaryDates else null, replay=replay, load=::document).also {
                                val acknowledged=if(changedDocs) current.filterValues { state.recordDate(it,zone()) in summaryDates } else current
                                state.acknowledgeRecords(acknowledged,zone())
                                state.json.put("recordDatesReady",true)
                            }
                        }
                    }
                    // ima 只能追加，没有“整篇重发”可言，始终按天比对。
                    channel.kind in setOf(PushKind.Notion, PushKind.Ima, PushKind.Telegram, PushKind.Email) -> sendDocuments(channel, values, candidateDates, state,
                        incrementalMessages || channel.kind == PushKind.Ima || channel.kind == PushKind.Notion && (dayFinal || reminderOnly || s.incremental && !rebuild),
                        started, dayWorkOnly || summaryOnly || reminderOnly,
                        if (reminderOnly) setOf(today) else if (changedDocs || summaryPatch) summaryDates + candidateDates else null,
                        if (reminderOnly) null else replay, ::document)
                    else -> throw PushFailure("这个通道只支持摘要和提醒")
                }
                if (attachReminder && reminders.isNotEmpty() && reminders.all { it.text in state.templates.optString(MemoryFolder.dailyPath(today)) })
                    change(id) { acknowledgeReminder(id, it, reminders.flatMap { r -> r.keys }, started) }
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
                            transport.send(channel.kind, PushFormat.Json, values, PushMessage("一天的线索 · ${prepared.date}", "", PushTopic.DailyMemory, null, started,
                                memory = dayThreadPayload(prepared.thread, historical))).getOrThrow()
                            acknowledgeDay(state, prepared, started)
                        }
                    } else if (dayThreadSection(state.templates.optString(path)) == prepared.section) acknowledgeDay(state, prepared, started)
                }
                if (preparedDays.isNotEmpty() && preparedDays.all { state.json.optJSONObject("dayThreads")?.optJSONObject(it.date.toString())?.optString("hash") == it.hash }) {
                    state.json.put("dayThreadInitialized", true); state.save()
                }
                if (!dayFinal) change(id) { j ->
                    j.applyTimes(SubscriptionPlan.completed(s, j.times(), due.times(), started, more, summaryOnly, reminderOnly, NowMillis(now)) { zone().id })
                    if (more) j.put("summaryBatch", summaryOnly) else j.remove("summaryBatch")
                }
                if (!dayFinal) reminderSchedule(channel, reminderData)
                if (dayFinal && more) throw PushFailure("每日线索尚有文件待写，稍后继续")
                if (!more && !reminderOnly && archiveWindow!=null) {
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
            catch (e: Exception) {
                if (trace.exception.isEmpty()) trace.exception = e.javaClass.simpleName
                Result.failure(if (e is PushFailure) e else PushFailure("同步失败，请检查网络和通道配置"))
            }
            finally { update(id, false) }
            PushDiagnostics.record(prefs, channel, PushTopic.DailyMemory, result, trace)
            update(id, false, result)
            log(channel, (if (channel.kind in setOf(PushKind.MarkdownFolder, PushKind.LocalFolder)) "同步文件夹 · " else "推送订阅 · ") + (result.getOrNull() ?: "失败"), result.map { Unit })
            val retryAt = (result.exceptionOrNull() as? PushFailure)?.retryAt
            if (retryAt != null && !dayFinal) {
                change(id) {
                    it.put("folderRetryAt", retryAt)
                    if (SubscriptionPlan.deadline(it.times()) == null || manual) it.put("batchAt", retryAt)
                }
                if (manual) queued.remove(id)
                plan(id, !manual)
            } else if (result.isSuccess && !dayFinal) {
                change(id) { it.remove("folderRetryAt") }
                if (manual) queued.remove(id)
                plan(id, !manual)
            }
            else if (manual) { change(id) { it.put("batchAt", now() + 30_000) }; plan(id) }
            result
          }
        }
    }
    private suspend fun sendDocuments(channel: PushChannel, values: Map<String, String>, dates: Set<LocalDate>,
        state: PushSyncState, incremental: Boolean, at: Long, partial: Boolean = false,
        scopedDays: Set<LocalDate>? = null, replay: ReplayDocuments? = null,
        load: suspend (LocalDate) -> PublishedDay?): String {
        val messageChannel = channel.kind.sendsDocumentMessages
        val hashField = if (messageChannel) "messageHash" else "sourceHash"
        val candidates = dates.filterTo(sortedSetOf()) { scopedDays == null || it in scopedDays }
        val previouslySent = state.files.keys().asSequence().filter { it.startsWith("daily/") }
            .map { LocalDate.parse(it.substringAfterLast('/').take(10)) }.toSet()
        val removals = if (partial || !PushTrace.current()?.skipped.isNullOrEmpty()) emptySet() else
            previouslySent.filter { it !in candidates && (scopedDays == null || it in scopedDays) }.toSet()
        var count = 0
        val outgoing = (candidates + removals).toSortedSet()
        replay?.replace(scopedDays, outgoing)
        val deliveries = replay?.deliveries() ?: outgoing.asSequence().map { ReplayDocuments.Delivery(it, null) }
        for ((date, packet) in deliveries) {
            val path = MemoryFolder.dailyPath(date)
            val transcript = MemoryFolder.transcriptPath(date)
            suspend fun deliver(payload: JSONObject, updated: Boolean = false) {
                val prefix = if (updated) "更新 · " else ""
                transport.send(channel.kind, channel.format, values, PushMessage("${prefix}每日记忆文档 · $date",
                    "$prefix$date 的记忆文档", PushTopic.DailyMemory, null, at, memory = payload)).getOrThrow()
            }
            if (packet != null) {
                deliver(packet)
                count++
                continue
            }
            val doc = if (date in removals) null else load(date)
            if (doc == null) {
                replay?.acknowledge(date, null)
                if (date !in previouslySent) continue
                when (channel.kind) {
                    PushKind.Notion -> transport.deleteNotionDay(values, date.toString())
                    PushKind.Webhook -> {
                        val removed = JSONObject().put("type", "daily_memory_removed").put("date", date).put("deleted", true)
                            .put("version", 1).put("app", "resound").put("markdown", "当天已无记录或已移出订阅范围")
                        transport.send(channel.kind, channel.format, values, PushMessage("移除每日记忆 · $date", "",
                            PushTopic.DailyMemory, null, at, memory = removed)).getOrThrow()
                    }
                    else -> continue
                }
                for (key in listOf(path, transcript)) { state.files.remove(key); state.templates.remove(key) }
            } else {
                val previous = state.files.optJSONObject(path)
                val hash = if (messageChannel) sha256(doc.body) else doc.fingerprint()
                val previousHash = previous?.optString(hashField)?.takeIf(String::isNotEmpty)
                val unchanged = previousHash?.let { it == hash } ?: (messageChannel && previous != null &&
                    previous.optString("sourceHash") == doc.fingerprint())
                if (incremental && unchanged) continue
                val payload = doc.payload(at, channel.kind == PushKind.Ima)
                val fingerprint = JSONObject().put(hashField, hash)
                if (channel.kind == PushKind.Ima) {
                    val append = ImaAppend.build(doc.source, channel.subscription, doc.records, previous, date, at, zone())
                    append.markdown?.let { payload.put("imaAppend", it) }
                    previous?.optString("noteId")?.takeIf(String::isNotBlank)?.let { payload.put("imaNoteId", it) }
                    fingerprint.put("records", JSONObject(append.hashes))
                }
                deliver(payload, updated = messageChannel && previous != null && !unchanged)
                replay?.acknowledge(date, payload)
                payload.optString("imaNoteId").takeIf(String::isNotBlank)?.let { fingerprint.put("noteId", it) }
                state.files.put(path, fingerprint)
                state.templates.put(path, doc.markdown)
                if (doc.transcript == null) state.templates.remove(transcript) else state.templates.put(transcript, doc.transcript)
            }
            state.save()
            count++
        }
        return "更新 $count 天的文档"
    }

}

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
