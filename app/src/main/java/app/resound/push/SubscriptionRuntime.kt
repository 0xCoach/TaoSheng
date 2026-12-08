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
private val folderKinds = setOf(PushKind.LocalFolder, PushKind.MarkdownFolder)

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
    suspend fun retryDocument(id: Long, date: LocalDate): Boolean =
        gate(id).withLock {
            val (channel, values) = resolve(id) ?: return@withLock false
            val s = channel.subscription
            val zones = app.resound.platform.HistoricalZones.history()
            val at = now()
            val today = day(at, zone())
            if (channel.kind.sendsDocumentMessages && s.rangeDays == 1 && date != today.minusDays(1)) return@withLock false
            val days = PublishedDays(s, today, zones, zone()) { d -> archiveSource(d, s.lines != LinesMode.Off, false, zones) }
            val state = openState(channel, values)
            state.loadDays(setOf(date))
            val thread = prepareThreads(days, state, channel, today, at, zones, setOf(date), setOf(date)).singleOrNull()
            val doc = days.load(date, thread?.section) ?: return@withLock false
            if (channel.kind in folderKinds) {
                val files = mutableMapOf(MemoryFolder.dailyPath(date) to doc.markdown)
                doc.transcript?.let { files[MemoryFolder.transcriptPath(date)] = it }
                transport.syncFolder(values, state, files, s.layout == FolderLayout.ByCategory, at, deleteWithin = emptySet())
            } else sendDocuments(channel, values, setOf(date), state, channel.kind.sendsDocumentMessages && s.incremental, at, removeMissing = false) { doc }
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
    private fun gate(id: Long) = gates.getOrPut(id) { Mutex() }
    fun lockIfIdle(id: Long): Mutex? = gate(id).takeIf { it.tryLock() }
    private val states = ConcurrentHashMap<Long, MutableStateFlow<PushChannelStatus>>()
    private val queued = ConcurrentHashMap<Long, Long>()

    suspend fun initializeMessageDocuments(id: Long) {
        if (!prefs.contains(messageBaselineKey(id))) return
        gate(id).withLock {
            val (channel, values) = resolve(id) ?: return@withLock
            update(id, true)
            try {
                openState(channel, values)
            } finally { update(id, false) }
        }
    }

    private suspend fun openState(channel: PushChannel, values: Map<String, String>): PushSyncState {
        val indexed = publicationChanges != null
        val state = PushSyncState(File(directory, "${channel.id}.json"), indexed, partial = indexed)
        val destination = values.filterKeys { it in setOf("account", "url", "folder", "treeUri", "databaseId", "chatId", "to", "cloudKind", "s3") }
        val identity = sha256(channel.kind.name + canonical(JSONObject(destination)))
        val key = messageBaselineKey(channel.id)
        val pendingBaseline = prefs.getLong(key, 0L)
        if (state.useDestination(identity, pendingBaseline)) {
            if (pendingBaseline != 0L) check(prefs.edit().remove(key).commit())
        } else {
            seedMessageDocuments(channel, state)
        }
        return state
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
            val dates = publicationDates(lower, through, s)
            state.loadDays(dates)
            val days = PublishedDays(s, today, historical, localZone) { archiveSource(it, s.lines != LinesMode.Off, false, historical) }
            for (date in dates) {
                val path = MemoryFolder.dailyPath(date)
                val receipt = state.files.optJSONObject(path) ?: JSONObject()
                if (receipt.optString("messageHash").isNotEmpty()) continue
                val doc = days.load(date) ?: continue
                state.files.put(path, receipt.put("messageHash", sha256(doc.body)))
            }
            state.json.put("messageBaselineAt", upgradeAt)
            state.save()
        }
        check(prefs.edit().remove(key).commit())
    }

    private fun meta(id: Long): JSONObject = try { JSONObject(prefs.getString("subscription-$id", "{}")!!) }
    catch (caught: org.json.JSONException) {
        FailureNotes.record("push/SubscriptionRuntime.kt:36", caught)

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
        queued.remove(id); states.remove(id)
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
        change(id) { it.remove("batchAt"); it.remove("summaryBatch"); it.remove("changeAt"); it.remove("lastPushAt") }
    }
    private fun hasRecords(s: PushSubscription) = SubscriptionPlan.hasRecords(s)
    private fun JSONObject.times() = (SubscriptionPlan.deadlines + "lastRecordsAt" + "lastSummaryAt").filter { has(it) }.associateWith { optLong(it) }
    private fun JSONObject.isDue(key: String, at: Long) = optLong(key) in 1L..at
    private fun JSONObject.applyTimes(edits: Map<String, Long?>) {
        edits.forEach { (key, value) -> if (value == null) remove(key) else put(key, value) }
    }
    fun configure(channel: PushChannel, fresh: Boolean) {
        if (fresh) queued.remove(channel.id)
        change(channel.id) { j ->
            if (fresh) j.remove("summaryBatch")
            j.applyTimes(SubscriptionPlan.configure(channel.subscription, fresh, j.times(), NowMillis(now)) { zone().id })
        }
        plan(channel.id)
    }
    fun changed(channel: PushChannel, summary: Boolean = false) {
        if (!channel.enabled) return
        change(channel.id) { j -> j.applyTimes(SubscriptionPlan.changed(channel.subscription, summary, j.times(), { status(channel.id).value.running }, NowMillis(now))) }
        plan(channel.id)
    }
    private fun deadline(id: Long): Long? = SubscriptionPlan.deadline(meta(id).times())
    private fun plan(id: Long, continuation: Boolean = false) {
        if (channelById(id)?.enabled != true || status(id).value.running) return
        deadline(id)?.let { at ->
            if (!continuation && queued[id]?.let { it <= at } == true) return
            runCatching { schedule(id, at, continuation); queued[id] = at }.onFailure {
                FailureNotes.record("push/SubscriptionRuntime.kt:98", it)
            }.onFailure { update(id, false, Result.failure(PushFailure("调度保存失败，请重试"))) } }
    }
    private val THROTTLE_MS = 10 * 60_000L
    suspend fun scheduled(id: Long): Boolean = withContext(Dispatchers.IO) {
        gate(id).withLock {
            queued.remove(id)
            if (channelById(id)?.enabled != true) return@withLock false
            // 排队期间手动推送可能已经完成了本轮工作。
            if ((deadline(id) ?: Long.MAX_VALUE) > now()) {
                plan(id, true)
                return@withLock false
            }
            val result = runLocked(id, rebuild = false, manual = false, dayFinal = false)
            // 被限流时隔 10 分钟再续传，ima 的说法是“限频”。
            if (result.exceptionOrNull()?.message?.let { "限流" in it || "太频繁" in it || "限频" in it } == true) {
                change(id) { it.put("batchAt", now() + THROTTLE_MS) }
                plan(id, true)
                return@withLock false
            }
            result.isFailure.also { if (it) queued[id] = 0L }
        }
    }

    suspend fun run(id: Long, rebuild: Boolean = false, manual: Boolean = true, dayFinal: Boolean = false): Result<String> =
        withContext(Dispatchers.IO) { gate(id).withLock { runLocked(id, rebuild, manual, dayFinal) } }

    private suspend fun runLocked(id: Long, rebuild: Boolean, manual: Boolean, dayFinal: Boolean): Result<String> =
        PushTrace.run { trace ->
            val channel = channelById(id) ?: return@run Result.failure(PushFailure("通道不存在，请重新打开"))
            if (!manual && !channel.enabled) return@run Result.success("通道已停用")
            update(id, true)
            if (prefs.getBoolean("state-reset-$id", false)) {
                trace.notices += "订阅状态损坏，已重新建立调度记录"
                prefs.edit().remove("state-reset-$id").commit()
            }
            val started = now()
            var more = false
            val result = try {
                val (_, values) = resolve(id) ?: throw PushFailure("通道不存在")
                val s = channel.subscription
                if (!hasRecords(s) && !s.summaries && !s.reminders) throw PushFailure("请先选择要推送的内容")
                if (manual && !dayFinal) change(id) { if (!it.has("batchAt")) it.put("batchAt", started + 30_000L) }
                val due = meta(id)
                val indexed = publicationChanges != null
                val state = openState(channel, values)
                val messageChannel = channel.kind.sendsDocumentMessages
                val incrementalMessages = messageChannel && s.incremental && !rebuild
                val folderChannel = channel.kind in folderKinds
                val today = day(started, zone())
                val through = if (messageChannel && s.rangeDays == 1) today.minusDays(1) else today
                if (rebuild && folderChannel) state.json.put("rebuilding", true)
                val since = state.since(s, today, rebuild && !messageChannel).takeUnless { messageChannel && rebuild }
                val rebuilding = folderChannel && state.json.optBoolean("rebuilding")
                val fullCheck = due.isDue("fullAt", started)
                val recordsDue = fullCheck || due.isDue("scheduleAt", started) || due.isDue("changeAt", started)
                val summaryOnly = !dayFinal && !manual && !rebuilding && !recordsDue &&
                    if (due.has("batchAt")) due.optBoolean("summaryBatch") else due.isDue("summaryAt", started)
                val historical = app.resound.platform.HistoricalZones.history()
                val settingsKey = "calendar-day-v2/$manual/${channel.format}/$s" +
                    (if (app.resound.AppGraph.isEnvSoundReady) app.resound.AppGraph.envSound.settings.value.toString() else "") + historical.changes.toString() + historical.zoneAt(0).id +
                    (if (app.resound.AppGraph.isNightReady) app.resound.AppGraph.night.settings.value.toString() else "")
                val full = !s.incremental || rebuild || fullCheck
                val replay = if (indexed && !dayFinal && !summaryOnly && !manual && !rebuild &&
                    (messageChannel && !s.incremental && s.rangeDays != 1 ||
                     (channel.kind==PushKind.Webhook && full || channel.kind==PushKind.Notion && !s.incremental)))
                    ReplayDocuments(File(directory,"$id.receipts")) else null
                val cursor = when {
                    dayFinal -> PublicationCursor.FinalDay
                    summaryOnly -> PublicationCursor.Summary
                    replay != null -> PublicationCursor.Replay
                    else -> PublicationCursor.Archive
                }
                if (channel.kind in setOf(PushKind.MarkdownFolder,PushKind.LocalFolder,PushKind.Webhook)) refreshPublishedWeeks()
                val checkpoint = state.checkpoint(cursor, settingsKey, today)?.takeUnless { rebuild || rebuilding || fullCheck && replay == null }
                val archiveWindow = publicationChanges?.seal(checkpoint?.token, zone())
                val changed = archiveWindow?.days?.flatMapTo(mutableSetOf()) { listOf(it.minusDays(1),it,it.plusDays(1)) }
                val lastDay = checkpoint?.date?.takeIf { changed != null }
                val categories = if (folderChannel && indexed && s.layout == FolderLayout.ByCategory)
                    CategoryDocuments(File(directory, "$id.receipts")) else null
                val categoryBaseline = categories == null || lastDay != null && state.json.optBoolean("categoryRowsReady") && categories.initialized()
                // 同日、同订阅的成功增量轮次若无写入，只复核最近三个可变日和周报。
                // 分通道保留显式全量、定时全量、不可去重的发送，以及尚未完成的分批同步。
                val unchanged = replay == null && !dayFinal && !manual && s.incremental && !s.reminders && changed?.isEmpty() == true &&
                    lastDay == today && categoryBaseline && !due.has("batchAt") && !rebuilding && !state.json.has("temporary") && !fullCheck &&
                    channel.kind in setOf(PushKind.MarkdownFolder,PushKind.LocalFolder,PushKind.Webhook,PushKind.Notion,PushKind.Ima)
                val dayWorkOnly=dayFinal || unchanged
                val dueDates=DayThreadPolicy.dates(today.toKotlinLocalDate(),Instant.ofEpochMilli(started).atZone(zone()).hour,
                    !state.json.optBoolean("dayThreadInitialized")).map { LocalDate.parse(it.toString()) }
                val summaryPatch = !dayWorkOnly && summaryOnly && changed!=null && (reminderSource != null || !s.reminders) &&
                    channel.kind in setOf(PushKind.LocalFolder, PushKind.MarkdownFolder, PushKind.Notion, PushKind.Ima, PushKind.Email, PushKind.Telegram)
                val canPatch = lastDay != null && (reminderSource != null || !s.reminders)
                val changedDocs = canPatch && !dayWorkOnly && !manual && !summaryOnly && when {
                    folderChannel -> categoryBaseline
                    channel.kind == PushKind.Webhook -> replay != null && state.json.optBoolean("recordDatesReady")
                    else -> replay != null || incrementalMessages || channel.kind == PushKind.Notion || channel.kind == PushKind.Ima
                }
                val recordPatch = canPatch && replay == null && !dayWorkOnly && !manual && channel.kind == PushKind.Webhook && (s.incremental || summaryOnly) &&
                    (state.json.optBoolean("recordDatesReady") || summaryOnly && state.json.optBoolean("summaryDatesReady"))
                val archivedData = mutableMapOf<LocalDate,PushSnapshot>()
                suspend fun forDay(date: LocalDate): PushSnapshot {
                    return archivedData.getOrPut(date) {
                        archiveSource(date, s.lines != LinesMode.Off, manual, historical)
                    }
                }
                val workDates = changed.orEmpty().toMutableSet()
                if (lastDay != today) {
                    workDates.add(today)
                    workDates.add(today.minusDays(1))
                    if (lastDay != null && (changedDocs || recordPatch || summaryPatch)) {
                        var date: LocalDate = lastDay
                        while (date < today) {
                            val previousThrough = if (messageChannel && s.rangeDays == 1) date.minusDays(1) else date
                            val edges = buildSet {
                                s.rangeDays?.let { add(previousThrough.minusDays(it - 1L)) }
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
                            // 上次校对时尚未进入范围的日期可能已在本机留有记录。
                            workDates.add(if (messageChannel && s.rangeDays == 1) date.minusDays(1) else date)
                        }
                    }
                    if (changedDocs && categories != null) {
                        // 30 天索引滚动，跨过一周年的条目从当前分类移往年度文件。
                        workDates.addAll((0L..29L).map(today::minusDays))
                        var cutoff = lastDay.minusYears(1)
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
                if (indexed) {
                    if (dayWorkOnly && changed != null || summaryPatch || recordPatch || changedDocs) state.loadDays(workDates + dueDates + summaryDates)
                    else state.loadAll()
                    if (recordPatch) state.loadRecordDates(workDates)
                    if (replay != null && changedDocs && channel.kind == PushKind.Webhook) state.loadRecordDates(summaryDates)
                }
                val lower = listOfNotNull(since, s.rangeDays?.let { through.minusDays(it-1L) }).maxOrNull()
                val threadDates = if (dayThreadSource != null && DayThreadPolicy.eligible(channel.kind, s))
                    publicationThreadDates(dueDates, state.json.optJSONObject("dayThreads"), changed, today) else emptyList()
                val sourceDates = when {
                    dayWorkOnly -> threadDates.toSet()
                    summaryPatch || changedDocs -> summaryDates
                    recordPatch -> workDates
                    else -> publicationDates(lower, through, s)
                }
                // 完整日目录只决定日期。日文档在投递时读取。
                val datesOnly = indexed && !dayWorkOnly && !changedDocs && !folderChannel && channel.kind != PushKind.Webhook && !summaryOnly
                val raw = if (datesOnly) PushSnapshot() else mergePublicationDays(sourceDates.map { forDay(it) })
                val reminderDue = !dayFinal && !manual && due.isDue("reminderAt", started)
                val reminderData = if (s.reminders && !dayFinal) reminderSource?.invoke() ?: raw else raw
                val reminders = if (reminderDue) reminders(channel,reminderData,due,started).filter { it.at <= started } else emptyList()
                val reminderOnly = reminderDue && !recordsDue && !due.isDue("summaryAt", started) && !due.isDue("batchAt", started)
                val regularFolder = folderChannel && !dayWorkOnly && !summaryOnly && !reminderOnly
                if (regularFolder && !changedDocs) {
                    // 完整清单的所有批次共用一个完成点。期间每份成功回执仍可用于去重。
                    state.invalidate(PublicationCursor.Archive)
                    state.json.remove("categoryRowsReady")
                    state.save()
                }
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
                val categoryPaths = generator.categoryPaths(s)
                val categoryDirty = if (categories != null && regularFolder) {
                    val added = if (changedDocs && lastDay != today) categoryPaths.intersect(setOf("ideas.md", "decisions-and-facts.md")) else emptySet()
                    categories.update(generator.categoryRows(data.validated(), s), summaryDates.takeIf { changedDocs }, added)
                } else emptySet()
                val scopedDocumentPaths = folderDocumentPaths(summaryDates)
                if (changedDocs) {
                    // 外部来源事件也随日窗加载，不能用这些局部行改写来源事件所属日期。
                    dayPaths.retainAll(scopedDocumentPaths)
                    files.keys.retainAll(scopedDocumentPaths + setOf("README.md", "recent-days-index.md"))
                    if (categories != null) {
                        state.loadPaths(categoryDirty)
                        for (path in categoryDirty) {
                            val parts = categories.body(path)
                            if (parts.isNotEmpty() || path in categoryPaths) files[path] = generator.categoryDocument(path,parts)
                        }
                    }
                }
                if (folderChannel) {
                    state.loadPaths(listOf("README.md", "recent-days-index.md"))
                    if (changedDocs || summaryPatch) mergeRecentIndex(files, state, summaryDates)
                    if (summaryOnly) files.keys.retainAll { it.startsWith("weekly/") || it in setOf("README.md", "recent-days-index.md") }
                }
                val candidateDates = dayPaths.mapNotNullTo(sortedSetOf(), ::dailyReceiptDate)
                if (datesOnly) candidateDates.addAll(sourceDates)
                val reportDates = data.reviews.map { LocalDate.parse(it.startDate) } + data.cards.map { LocalDate.ofEpochDay(it.date) }
                if (summaryOnly) candidateDates.retainAll(reportDates.toSet())
                if (dayWorkOnly) candidateDates.clear()
                candidateDates.addAll(threads.keys)
                if (!folderChannel && !dayWorkOnly) candidateDates.addAll(reportDates.filter { date ->
                    (lower == null || date >= lower) && (!changedDocs || date in summaryDates)
                })
                val yesterday = today.minusDays(1)
                if (!dayWorkOnly && !summaryOnly && (since == null || yesterday >= since) &&
                    (lastDay == yesterday || state.files.has(MemoryFolder.dailyPath(yesterday))) &&
                    (channel.kind in setOf(PushKind.Email, PushKind.Telegram, PushKind.Ima) || channel.kind == PushKind.Webhook && full))
                    candidateDates.add(yesterday)
                if (!dayWorkOnly && !summaryOnly && !reminderOnly) {
                    for (date in state.sentDays()) {
                        if ((lower == null || date >= lower) && date <= today && (!changedDocs || date in summaryDates))
                            candidateDates.add(date)
                    }
                }
                if (reminderOnly) candidateDates.clear()
                if (attachReminder && reminders.isNotEmpty()) candidateDates.add(today)
                if (messageChannel) candidateDates.removeAll { it > through || (lower != null && it < lower) }
                val weekChanges = changed.takeUnless { regularFolder && !changedDocs }
                val nightWeeks = when {
                    reminderOnly -> emptyList()
                    channel.kind !in setOf(PushKind.MarkdownFolder,PushKind.LocalFolder,PushKind.Webhook) -> emptyList()
                    weekChanges == null -> nightWeekSource()
                    else -> changedNightWeeks(weekChanges)
                }
                val weekFiles = nightWeeks.associate { app.resound.night.NightWeeks.path(it.weekStart) to it.markdown }
                val oldWeeks = state.json.optJSONObject("nightWeeks") ?: JSONObject()
                val removedWeeks = if (reminderOnly) emptyList() else oldWeeks.keys().asSequence().mapNotNull(::publicationDate).filter { date ->
                    (weekChanges == null || date in weekChanges) && nightWeeks.none { it.weekStart == date.toKotlinLocalDate() }
                }.toList()
                val removedWeekPaths = removedWeeks.mapTo(mutableSetOf()) { app.resound.night.NightWeeks.path(it.toKotlinLocalDate()) }
                if (folderChannel) {
                    state.loadPaths(weekFiles.keys + removedWeekPaths)
                    files.putAll(weekFiles)
                }
                if (dayWorkOnly) files.keys.retainAll(weekFiles.keys)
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
                if (!datesOnly && !reminderOnly && !dayFinal && nightWeeks.isEmpty() && removedWeeks.isEmpty() && oldWeeks.length() == 0) {
                    trace.requireContent(if (summaryOnly) current.keys.count { it.startsWith("card:") || it.startsWith("review:") } else current.size)
                }
                val description = when {
                    dayWorkOnly && channel.kind == PushKind.Webhook -> "已检查每日线索"
                    reminderOnly && !attachReminder -> "推了 ${reminders.size} 条提醒"
                    folderChannel -> {
                        val deleteWithin = when {
                            reminderOnly -> emptySet()
                            dayWorkOnly || summaryOnly -> removedWeekPaths
                            changedDocs -> scopedDocumentPaths + categoryDirty + removedWeekPaths
                            else -> null
                        }
                        val batch = transport.syncFolder(values, state, files, s.layout == FolderLayout.ByCategory, started,
                            if (reminders.isNotEmpty()) 18 else 20, deleteWithin)
                        more = batch.more
                        batch.description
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
                            if (count > 0) {
                                if (channel.format != PushFormat.Json) delta.put("markdown", "# 整理结果变化\n\n```json\n${delta.toString(2)}\n```")
                                transport.send(channel.kind, channel.format, values,
                                    PushMessage("整理结果变化", "", PushTopic.DailyMemory, null, started, memory = delta)).getOrThrow()
                            }
                            state.acknowledgeRecords(selected, zone(), summaryOnly)
                            "推了 $count 条变化"
                        } else {
                            sendDocuments(channel, values, candidateDates, state, false, started, scopedDays=if(changedDocs) summaryDates else null, replay=replay, load=::document).also {
                                val acknowledged=if(changedDocs) current.filterValues { state.recordDate(it,zone()) in summaryDates } else current
                                state.acknowledgeRecords(acknowledged,zone())
                            }
                        }
                    }
                    // ima 只能追加，没有“整篇重发”可言，始终按天比对。
                    channel.kind in setOf(PushKind.Notion, PushKind.Ima, PushKind.Telegram, PushKind.Email) -> sendDocuments(channel, values, candidateDates, state,
                        incrementalMessages || channel.kind == PushKind.Ima || channel.kind == PushKind.Notion && (dayFinal || reminderOnly || s.incremental && !rebuild),
                        started, !dayWorkOnly && !summaryOnly && !reminderOnly,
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
                    for (date in removedWeeks) {
                        val key = date.toString()
                        transport.send(channel.kind,PushFormat.Json,values,PushMessage("夜里周报已移除","",PushTopic.DailyMemory,null,started,memory=JSONObject().put("type","night_week").put("weekStart",key).put("deleted",true))).getOrThrow()
                        oldWeeks.remove(key);state.save()
                    }
                } else if (folderChannel) {
                    for(report in nightWeeks)if(state.templates.optString(app.resound.night.NightWeeks.path(report.weekStart))==report.markdown)oldWeeks.put(report.weekStart.toString(),sha256(report.markdown))
                    removedWeeks.filter { !state.files.has(app.resound.night.NightWeeks.path(it.toKotlinLocalDate())) }
                        .forEach { oldWeeks.remove(it.toString()) }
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
                if (dayFinal && more) throw PushFailure("每日线索尚有文件待写，稍后继续")
                if (!more && !reminderOnly && archiveWindow != null) {
                    val indexReady = trace.skipped.isEmpty()
                    if (regularFolder && categories != null) {
                        state.json.put("categoryRowsReady", indexReady)
                    }
                    state.complete(cursor, settingsKey, archiveWindow.token, today.takeIf { indexReady })
                    if (indexReady && regularFolder) categories?.acknowledge()
                }
                if (!dayFinal) {
                    change(id) { j ->
                        j.applyTimes(SubscriptionPlan.completed(s, j.times(), due.times(), started, more, summaryOnly, reminderOnly, NowMillis(now)) { zone().id })
                        if (more) j.put("summaryBatch", summaryOnly) else j.remove("summaryBatch")
                    }
                    reminderSchedule(channel, reminderData)
                }
                Result.success(trace.success(description + if (more) "，余下文件已排队" else ""))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { Result.failure(PushErrors.failure(e, emptyMap())) }
            finally { update(id, false) }
            PushDiagnostics.record(prefs, channel, PushTopic.DailyMemory, result, trace)
            update(id, false, result)
            log(channel, (if (channel.kind in folderKinds) "同步文件夹 · " else "推送订阅 · ") + (result.getOrNull() ?: "失败"), result.map { Unit })
            if (result.isSuccess && !dayFinal) { if (manual) queued.remove(id); plan(id, !manual) }
            else if (manual) { change(id) { it.put("batchAt", now() + 30_000) }; plan(id) }
            result
        }

    private fun mergeRecentIndex(files: MutableMap<String, String>, state: PushSyncState, dates: Set<LocalDate>) {
        val path = "recent-days-index.md"
        val recent = files[path] ?: return
        val previous = state.templates.optString(path).lineSequence().filter { it.startsWith("- ") }.associateBy { it.take(12) }
        files[path] = recent.split('\n').joinToString("\n") { line ->
            val date = if (line.startsWith("- ")) publicationDate(line.drop(2).take(10)) else null
            if (date != null && date !in dates) previous[line.take(12)] ?: line else line
        }
    }
    private suspend fun sendDocuments(channel: PushChannel, values: Map<String, String>, dates: Set<LocalDate>,
        state: PushSyncState, incremental: Boolean, at: Long, removeMissing: Boolean = true,
        scopedDays: Set<LocalDate>? = null, replay: ReplayDocuments? = null,
        load: suspend (LocalDate) -> PublishedDay?): String {
        val messageChannel = channel.kind.sendsDocumentMessages
        val hashField = if (messageChannel) "messageHash" else "sourceHash"
        val candidates = dates.filterTo(sortedSetOf()) { scopedDays == null || it in scopedDays }
        val previouslySent = state.sentDays().filterTo(mutableSetOf()) { scopedDays == null || it in scopedDays }
        val removals = if (!removeMissing || !PushTrace.current()?.skipped.isNullOrEmpty()) emptySet() else previouslySent - candidates
        var count = 0
        var documents = 0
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
                documents++
                count++
                continue
            }
            val doc = if (date in removals) null else load(date)
            if (doc == null) {
                replay?.acknowledge(date, null)
                if (!removeMissing || date !in previouslySent || !PushTrace.current()?.skipped.isNullOrEmpty()) continue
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
                documents++
                val previous = state.files.optJSONObject(path)
                val hash = if (messageChannel) sha256(doc.body) else doc.fingerprint()
                val previousHash = (previous?.opt(hashField) as? String)?.takeIf(String::isNotEmpty)
                val legacyHash = if (messageChannel) (previous?.opt("sourceHash") as? String)?.takeIf(String::isNotEmpty) else null
                val matchesLegacy = previousHash == null && legacyHash != null && legacyHash == doc.fingerprint()
                val unchanged = previousHash == hash || matchesLegacy
                if (incremental && unchanged) {
                    if (matchesLegacy) {
                        previous?.put(hashField, hash)
                        state.save()
                    }
                    continue
                }
                val payload = doc.payload(at, channel.kind == PushKind.Ima)
                val fingerprint = JSONObject().put(hashField, hash)
                if (channel.kind == PushKind.Ima) {
                    val append = ImaAppend.build(doc.source, channel.subscription, doc.records, previous, date, at, zone())
                    append.markdown?.let { payload.put("imaAppend", it) }
                    previous?.optString("noteId")?.takeIf(String::isNotBlank)?.let { payload.put("imaNoteId", it) }
                    fingerprint.put("records", JSONObject(append.hashes))
                }
                deliver(payload, updated = messageChannel && (previousHash != null || legacyHash != null) && !unchanged)
                replay?.acknowledge(date, payload)
                payload.optString("imaNoteId").takeIf(String::isNotBlank)?.let { fingerprint.put("noteId", it) }
                state.files.put(path, fingerprint)
                state.templates.put(path, doc.markdown)
                if (doc.transcript == null) state.templates.remove(transcript) else state.templates.put(transcript, doc.transcript)
            }
            state.save()
            count++
        }
        if (candidates.isNotEmpty()) PushTrace.current()?.requireContent(documents)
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
