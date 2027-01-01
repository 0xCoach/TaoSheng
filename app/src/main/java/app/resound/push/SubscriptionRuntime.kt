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
    var additionalSources: AdditionalPushSources? = null
    var sleepSource: suspend (LocalDate, app.resound.platform.ZoneHistory, Boolean) -> SleepPublication? = ::readSleepPublication
    var nightWeekSource: suspend (Set<LocalDate>?) -> List<app.resound.night.WeeklyReport> =
        { dates -> if (dates == null) currentNightWeeks() else changedNightWeeks(dates) }
    var reminderSettings: () -> AppointmentReminders = { AppointmentReminders() }
    var reviewsEnding: suspend (LocalDate) -> List<LocalDate> = { emptyList() }
    var reminderSource: (suspend () -> PushSnapshot)? = null
    var publicationChanges: PublicationChanges? = null
    lateinit var publicationDates: suspend (LocalDate?, LocalDate, PushSubscription) -> Set<LocalDate>
    lateinit var archiveSource: suspend (LocalDate, Boolean, Boolean, app.resound.platform.ZoneHistory) -> PushSnapshot
    var screenTimeMarkdown: suspend (LocalDate) -> String? = { null }
    var summarySource: suspend (PushMessage) -> PushSnapshot? = { null }

    /** 单条直发（含发件箱重试）和按天投递串行。只确认真正送达的那张卡片或回顾。 */
    suspend fun sendSummary(id: Long, message: PushMessage): Result<Unit> = gate(id).withLock {
        val (channel, values) = resolve(id) ?: return@withLock Result.success(Unit)
        if (!channel.enabled || message.topic !in channel.topics || !channel.kind.sendsDocumentMessages)
            return@withLock Result.success(Unit)
        val data = summarySource(message) ?: return@withLock transport.send(channel, values, message)
        val content = if (message.topic == PushTopic.DailyReview) PushContent.DailyReview else PushContent.SkillCards
        val date = data.reviews.singleOrNull()?.let { LocalDate.parse(it.startDate) }
            ?: LocalDate.ofEpochDay(data.cards.single().date)
        val (key, record) = RecordDelta.selectedRecords(data, channel.subscription, emptyList())
            .forMessage(data, channel.subscription, date, app.resound.platform.HistoricalZones.history()).entries.single()
        val state = openState(channel, values)
        state.loadDays(setOf(date))
        val sent = state.timedDays.optJSONObject(date.toString()) ?: JSONObject()
        val pending = state.json.optJSONObject("timedPending")?.optJSONObject("days")?.optJSONObject(date.toString())
        fun records(day: JSONObject) = day.optJSONObject(content.name)?.optJSONObject("records")
        if (listOfNotNull(sent, pending).any { canonical(records(it)?.opt(key)) == canonical(record) })
            return@withLock Result.success(Unit)
        transport.send(channel, values, message).onSuccess {
            for (day in listOfNotNull(sent, pending)) {
                val rows = if (content == PushContent.SkillCards) records(day) ?: JSONObject() else JSONObject()
                day.put(content.name, JSONObject().put("records", rows.put(key, record)))
            }
            state.timedDays.put(date.toString(), sent)
            state.save()
        }
    }

    suspend fun retryDocument(id: Long, date: LocalDate): Boolean =
        gate(id).withLock {
            val (channel, values) = resolve(id) ?: return@withLock false
            val s = channel.subscription
            if (!s.legacyTiming) {
                // 旧发件箱里的日文档必须服从现在的订阅；真正的重试走当前批次回执。
                return@withLock false
            }
            val zones = app.resound.platform.HistoricalZones.history()
            val at = now()
            val today = day(at, zone())
            if (channel.kind.sendsDocumentMessages && s.rangeDays == 1 && date != today.minusDays(1)) return@withLock false
            val days = PublishedDays(s, today, zones, zone()) { d -> archiveSource(d, s.lines != LinesMode.Off, false, zones).forChannel(channel.kind) }
            val state = openState(channel, values)
            state.loadDays(setOf(date))
            val thread = prepareThreads(days, state, channel, today, at, zones, setOf(date), setOf(date)).singleOrNull()
            val doc = days.load(date, thread?.section, sleep = state.sentSleep(channel, date)) ?: return@withLock false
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
        val state = PushSyncState(File(directory, "${channel.id}.json"), indexed, partial = indexed, folder = channel.kind in folderKinds)
        if (channel.kind in folderKinds) {
            state.folderStart = channel.subscription.rangeDays?.let { day(now(), zone()).minusDays(it - 1L) }
        }
        val identity = if (channel.kind == PushKind.Ima) {
            val previous = state.json.optString("destination")
            val account = values["clientId"]?.takeIf(String::isNotBlank)?.let { "ima:" + sha256(it) } ?: previous
            // 旧版以笔记本名称识别目的地。迁移到账号标识时保留已有回执。
            if (!previous.startsWith("ima:")) state.json.put("destination", account)
            account
        } else {
            val destination = values.filterKeys { it in setOf("account", "url", "folder", "treeUri", "databaseId", "chatId", "to", "cloudKind", "s3") }
            sha256(channel.kind.name + canonical(JSONObject(destination)))
        }
        val key = messageBaselineKey(channel.id)
        val pendingBaseline = prefs.getLong(key, 0L)
        if (state.useDestination(identity, pendingBaseline)) {
            if (pendingBaseline != 0L) check(prefs.edit().remove(key).commit())
        } else {
            seedMessageDocuments(channel, state)
        }
        if ((channel.kind.sendsDocumentMessages || channel.kind in folderKinds || channel.kind == PushKind.Notion) &&
            !state.json.has("todoHistoryDate")) {
            state.todoHistoryDate(day(now(), zone()))
            state.save()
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
            val through = if (s.rangeDays == 1 || s.migratedYesterday) today.minusDays(1) else today
            val since = if (state.json.has("since")) state.since(s, today) else null
            val lower = if (s.migratedYesterday) through else listOfNotNull(since, s.rangeDays?.let { through.minusDays(it - 1L) }).maxOrNull()
            val historical = app.resound.platform.HistoricalZones.history()
            val dates = publicationDates(lower, through, s)
            state.loadDays(dates)
            val days = PublishedDays(s, today, historical, localZone) { archiveSource(it, s.lines != LinesMode.Off, false, historical).forChannel(channel.kind) }
            for (date in dates) {
                val path = MemoryFolder.dailyPath(date)
                val receipt = state.files.optJSONObject(path) ?: JSONObject()
                if (receipt.optString("messageHash").isNotEmpty()) continue
                val doc = days.load(date) ?: continue
                state.files.put(path, receipt.put("messageHash", sha256(doc.body)))
                val sent = state.timedDays.optJSONObject(date.toString()) ?: JSONObject()
                sent.rememberMessages(doc.records.forMessage(doc.source, s, date, historical), s.messageContents())
                state.timedDays.put(date.toString(), sent)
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
        change(id) {
            it.remove("batchAt"); it.remove("summaryBatch"); it.remove("changeAt"); it.remove("lastPushAt")
            it.remove("timedBatch"); it.remove("batchManual"); it.remove(EXTRA_BATCH_AT); it.remove("extraBatchContents")
            it.remove("sleepFromDate"); it.remove("folderRetryAt")
            additionalDeadlines.forEach(it::remove)
            additionalRecords.forEach { content -> it.remove(SubscriptionPlan.lastKey(content)) }
            SubscriptionPlan.timedContents.forEach { content -> it.remove(SubscriptionPlan.lastKey(content)) }
        }
    }
    private fun hasRecords(s: PushSubscription) = SubscriptionPlan.hasRecords(s)
    private fun JSONObject.times() = (SubscriptionPlan.deadlines + SubscriptionPlan.history).filter { has(it) }.associateWith { optLong(it) }
    private fun JSONObject.isDue(key: String, at: Long) = optLong(key) in 1L..at
    private fun JSONObject.applyTimes(edits: Map<String, Long?>) {
        edits.forEach { (key, value) -> if (value == null) remove(key) else put(key, value) }
    }

    // 两类续传都沿用首批快照，通知在执行中或续传空档到达时都要更新排期。
    private fun inFlight(id: Long, due: JSONObject): Boolean =
        status(id).value.running || due.optBoolean("timedBatch") || due.has(EXTRA_BATCH_AT)

    private fun JSONObject.completeOnChange(content: PushContent, timing: PushTiming.OnChange,
        original: JSONObject, started: Long) {
        val key = SubscriptionPlan.contentKey(content)
        val current = optLong(key)
        put(SubscriptionPlan.lastKey(content), started)
        // 只消费首批已到期的排期，用首批开始时间约束仍待处理的变化。
        if (current in 1L..started && current == original.optLong(key)) remove(key)
        else if (current > 0) put(key, SubscriptionPlan.onChangeAt(timing, started, current))
    }

    /**
     * 分批续传沿用首批选好的内容，其间设置可能改过。内容已关闭、或自动发起的一批里有内容改成“只手动推”时，
     * 这一批不能照旧续传，要按当前设置重选（#111）。用户点“现在推一次”发起的照常推完。
     */
    private fun outdated(s: PushSubscription, contents: List<PushContent>, manual: Boolean): Boolean {
        val enabled = SubscriptionRules.contents(s)
        return contents.any { it !in enabled || !manual && SubscriptionRules.timing(s, it) == PushTiming.Manual }
    }
    /** 升级前留下的包没有 manual 标记，分不清由谁发起，按手动照常推完 */
    private fun outdated(s: PushSubscription, pending: JSONObject, kind: PushKind): Boolean {
        if (pending.optBoolean("completed")) return false
        // 旧包可能带有已经取消的记录类型或原话。预览和续传按同一规则重选。
        if (kind == PushKind.Ima && pending.optString("imaConfig") != sha256(s.ordinaryConfig().toString())) return true
        if (kind in folderKinds && pending.has("folderRange") && pending.optInt("folderRange") != (s.rangeDays ?: 0)) return true
        return outdated(s, pending.optJSONArray("selected")?.strings().orEmpty().map(PushContent::valueOf), pending.optBoolean("manual", true))
    }

    /** 自动发起的旧批次不再适用时连续传时间一起撤掉；仍要自动推的内容由 configure 重新排期 */
    private fun JSONObject.dropOutdatedBatches(s: PushSubscription) {
        fun stale(key: String) = optJSONArray(key)?.let { outdated(s, it.strings().map(PushContent::valueOf), manual = false) } == true
        if (optBoolean("timedBatch") && !optBoolean("batchManual", true) && stale("batchContents"))
            listOf("batchAt", "timedBatch", "batchContents", "batchManual").forEach(::remove)
        if (has(EXTRA_BATCH_AT) && !optBoolean("extraRetryManual") && stale("extraBatchContents"))
            listOf(EXTRA_BATCH_AT, "extraBatchContents", "extraRetryManual").forEach(::remove)
    }

    fun configure(channel: PushChannel, fresh: Boolean) {
        if (fresh) queued.remove(channel.id)
        change(channel.id) { j ->
            if (fresh) j.dropOutdatedBatches(channel.subscription)
            if (fresh) { j.remove("summaryBatch"); j.remove("summaryContents") }
            j.applyTimes(SubscriptionPlan.configure(channel.subscription, fresh, j.times(), NowMillis(now)) { zone().id })
            val at = now()
            val s = channel.subscription
            for (content in additionalRecords) {
                val key = SubscriptionPlan.contentKey(content)
                val timing = SubscriptionRules.timing(s, content)
                if (fresh || !j.has(key) || timing == null || timing == PushTiming.Manual) {
                    j.put(key, when (timing) {
                        is PushTiming.OnChange -> SubscriptionPlan.onChangeAt(timing, j.optLong(SubscriptionPlan.lastKey(content)), at)
                        is PushTiming.Today -> SubscriptionPlan.next(timing, at, zone().id)
                        else -> null
                    })
                }
            }
            if (!s.sleep) listOf(SLEEP_CLOCK_AT, SLEEP_READY_AT, "sleepFromDate").forEach(j::remove)
            else {
                val minutes = s.sleepAt
                if (!j.has("sleepFromDate")) j.put("sleepFromDate", day(at, zone()).toString())
                if (fresh || !j.has(SLEEP_CLOCK_AT) || minutes == null) {
                    j.put(SLEEP_CLOCK_AT, minutes?.let {
                        val todayAt = SubscriptionRules.atOnLocalDay(at, it, zone().id)
                        maxOf(at, todayAt)
                    })
                }
                if (fresh || !j.has(SLEEP_READY_AT)) j.put(SLEEP_READY_AT, at)
            }
        }
        plan(channel.id)
    }
    fun changed(channel: PushChannel, summary: Boolean = false,
        contents: Set<PushContent> = if (summary) SubscriptionPlan.summaries else SubscriptionPlan.timedContents.toSet()) {
        if (!channel.enabled) return
        val s = channel.subscription
        val requested = if (summary) contents.intersect(SubscriptionRules.contents(s))
            else contents.intersect(SubscriptionPlan.timedContents.toSet())
        if (requested.isEmpty()) return
        change(channel.id) { j ->
            if (summary && !s.legacyTiming) {
                val pending = if (j.has("summaryAt")) j.summaryContents() else emptySet()
                j.put("summaryContents", JSONArray((pending + requested).map { it.name }))
            }
            val active = inFlight(channel.id, j)
            j.applyTimes(SubscriptionPlan.changed(s, summary, j.times(), { active }, NowMillis(now), contents))
        }
        plan(channel.id)
    }
    fun additionalChanged(channel: PushChannel, contents: Set<PushContent>) {
        if (!channel.enabled) return
        val enabled = contents.intersect(SubscriptionRules.contents(channel.subscription))
        if (enabled.isEmpty()) return
        change(channel.id) { j ->
            val at = now()
            val active = inFlight(channel.id, j)
            for (content in enabled) {
                val timing = SubscriptionRules.timing(channel.subscription, content)
                val key = if (content == PushContent.Sleep) SLEEP_READY_AT else SubscriptionPlan.contentKey(content)
                val next = when {
                    content == PushContent.Sleep -> at
                    timing is PushTiming.OnChange -> SubscriptionPlan.onChangeAt(timing, j.optLong(SubscriptionPlan.lastKey(content)), at)
                    else -> continue
                }
                if (active || !j.has(key)) j.put(key, maxOf(next, if (active) at + 1 else at))
            }
        }
        plan(channel.id)
    }

    private fun baseDeadline(due: JSONObject): Long? =
        if (due.optBoolean("timedBatch")) due.optLong("batchAt").takeIf { it > 0 }
        else SubscriptionPlan.deadline(due.times())

    private fun additionalDeadline(due: JSONObject): Long? =
        due.optLong(EXTRA_BATCH_AT).takeIf { it > 0 }
            ?: additionalDeadlines.mapNotNull { due.optLong(it).takeIf { at -> at > 0 } }.minOrNull()

    private fun contentDeadline(due: JSONObject): Long? = listOfNotNull(baseDeadline(due), additionalDeadline(due)).minOrNull()

    private fun deadline(id: Long): Long? = meta(id).let { due ->
        contentDeadline(due)?.let { maxOf(it, due.optLong("folderRetryAt")) }
    }

    fun nextPush(channel: PushChannel): NextPush? {
        if (!channel.enabled) return null
        val s = channel.subscription
        val due = meta(channel.id)
        val scheduledAt = contentDeadline(due) ?: return null
        val at = maxOf(scheduledAt, due.optLong("folderRetryAt"))
        fun dueForNextRun(key: String) = due.optLong(key) in scheduledAt..at
        val enabled = SubscriptionRules.contents(s)
        val contents = buildSet {
            for (content in SubscriptionPlan.timedContents) if (content in enabled &&
                (dueForNextRun(SubscriptionPlan.contentKey(content)) ||
                    s.legacyTiming && (dueForNextRun("changeAt") || dueForNextRun("scheduleAt")) ||
                    dueForNextRun("fullAt") && (s.legacyTiming ||
                        SubscriptionRules.timing(s, content).let { it is PushTiming.OnChange || it is PushTiming.Today }))) add(content)
            if (additionalDeadline(due)?.let { it <= at } == true) {
                val batch = due.optJSONArray("extraBatchContents")
                if (due.has(EXTRA_BATCH_AT) && batch != null) addAll(batch.strings().map(PushContent::valueOf).filter { it in enabled })
                else addAll(additionalDue(s, due, at, manual = false))
            }
            if (dueForNextRun("summaryAt")) addAll(enabled.intersect(due.summaryContents()))
            if (dueForNextRun("reminderAt") && s.reminders) add(PushContent.Reminders)
            if (dueForNextRun("batchAt")) {
                val batch = due.optJSONArray("batchContents")
                if (batch != null) addAll(batch.strings().map(PushContent::valueOf))
                else addAll(enabled - additionalContents - setOf(PushContent.Footprint, PushContent.ScreenTime, PushContent.Reminders))
            }
        }
        return NextPush(at, contents)
    }

    suspend fun preview(channel: PushChannel): PushPreview = withContext(Dispatchers.IO) {
        gate(channel.id).withLock {
            val at = now()
            val zone = zone()
            val original = channel.subscription
            val timing = if (channel.kind.sendsDocumentMessages && original.rangeDays == 1)
                PushTiming.Yesterday(0) else SubscriptionRules.timing(original.trigger)
            val s = if (original.legacyTiming) original.copy(legacyTiming = false,
                recordsTiming = timing, linesTiming = timing, dailyReview = original.summaries,
                weeklyReview = original.summaries, skillCards = original.summaries,
                messageUpdate = if (original.incremental) MessageUpdate.OnlyChanges else MessageUpdate.WholeDay) else original
            val file = File(directory, "${channel.id}.json")
            val indexed = publicationChanges != null && File(directory, "${channel.id}.receipts").exists()
            val state = PushSyncState(file, indexed, partial = indexed)
            val selection = TimedSelection.select(s, JSONObject(), at, zone, manual = true)
            val pending = state.json.optJSONObject("timedPending")?.takeUnless { it.optBoolean("completed") || outdated(s, it, channel.kind) }
            val packet = if (pending == null) prepareTimed(channel.copy(subscription = s), state, selection, at, zone,
                manual = true, rebuild = false, resume = false) else TimedPacket(pending)
            state.loadPaths(packet.deletePaths.strings() + "README.md")
            val due = meta(channel.id)
            val additions = state.json.optJSONObject("extraPending")?.takeUnless { it.optBoolean("completed") }?.let(::TimedPacket)
                ?: additionalPacket(channel, state, at, zone, additionalDue(s, due, at, manual = true), due, manual = true)
            state.loadPaths(additions.deletePaths.strings())
            val base = packet.preview(state, channel.format)
            val extra = additions.preview(state, channel.format)
            val preview = base.copy(contents = base.contents + extra.contents, entries = base.entries + extra.entries, files = base.files + extra.files)
            val reminderData = if (s.reminders && due.isDue("reminderAt", at)) reminderSource?.invoke() else null
            val upcoming = reminderData?.let { reminders(channel, it, due, at) }.orEmpty().filter { it.at <= at }
            if (upcoming.isEmpty()) preview else preview.copy(contents = preview.contents + PushContent.Reminders,
                entries = preview.entries + upcoming.take(5).map { PushPreviewEntry("待办提醒", it.text.lines().take(18)) })
        }
    }
    private fun plan(id: Long, continuation: Boolean = false) {
        // 续传空档也要提交任务。只有执行中的任务会在退出时统一排期。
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
            if ((result.exceptionOrNull() as? PushFailure)?.retryAt != null) return@withLock false
            if (result.exceptionOrNull()?.message?.startsWith("$IMA_TOO_LARGE，") == true) return@withLock false
            // 被限流时隔 10 分钟再续传，ima 的说法是“限频”。
            if (result.exceptionOrNull()?.message?.let { "限流" in it || "太频繁" in it || "限频" in it } == true) {
                change(id) {
                    val key = if (it.has(EXTRA_BATCH_AT) && additionalDeadline(it)!! <= now()) EXTRA_BATCH_AT else "batchAt"
                    it.put(key, now() + THROTTLE_MS)
                }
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
                val extra = if (dayFinal) null else runAdditional(channel, values, started, manual)
                val ordinary = hasRecords(s) || (if (s.legacyTiming) s.summaries else SubscriptionRules.hasSummaries(s)) || s.reminders
                if (extra != null && (extra.second || !ordinary || !manual && (baseDeadline(meta(id)) ?: Long.MAX_VALUE) > started)) {
                    more = extra.second
                    Result.success(trace.success(extra.first))
                } else if (!s.legacyTiming) {
                    val timed = runTimed(channel, values, started, manual, rebuild, dayFinal)
                    more = timed.second
                    Result.success(trace.success(listOfNotNull(extra?.first, timed.first).joinToString("，") + if (more) "，余下内容已排队" else ""))
                } else {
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
                var oversizeDay: LocalDate? = null
                val fullCheck = due.isDue("fullAt", started)
                val recordsDue = fullCheck || due.isDue("scheduleAt", started) || due.isDue("changeAt", started)
                val summaryOnly = !dayFinal && !manual && !rebuilding && !recordsDue &&
                    if (due.has("batchAt")) due.optBoolean("summaryBatch") else due.isDue("summaryAt", started)
                val historical = app.resound.platform.HistoricalZones.history()
                val settingsKey = "calendar-day-v2/$manual/${channel.format}/${s.ordinaryConfig()}" +
                    (if (app.resound.AppGraph.isEnvSoundReady) app.resound.AppGraph.envSound.settings.value.toString() else "") + historical.changes.toString() + historical.zoneAt(0).id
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
                        archiveSource(date, s.lines != LinesMode.Off, manual, historical).forChannel(channel.kind)
                    }
                }
                val workDates = changed.orEmpty().toMutableSet()
                val expiredTodos = mutableMapOf<Long, LocalDate>()
                if (lastDay != today) {
                    workDates.add(today)
                    workDates.add(today.minusDays(1))
                    if (lastDay != null && (changedDocs || recordPatch || summaryPatch)) {
                        var date: LocalDate = lastDay
                        while (date < today) {
                            val previousThrough = if (messageChannel && s.rangeDays == 1) date.minusDays(1) else date
                            // 待办到期只移除分类行，不把完成日和关联日加入日文档重算。
                            if (changedDocs && categories != null && RecordKind.Todos in s.records) {
                                val edge = date.minusDays(29)
                                for (item in forDay(edge).items) {
                                    if (item.status == "Done" && item.doneAt?.let(historical::documentDate) == edge)
                                        expiredTodos[item.id] = historical.documentDate(item.createdAt)
                                }
                            }
                            s.rangeDays?.let { range ->
                                val edge = previousThrough.minusDays(range - 1L)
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
                    else state.loadAll(transcriptBodies = !folderChannel)
                    if (recordPatch) state.loadRecordDates(workDates)
                    if (replay != null && changedDocs && channel.kind == PushKind.Webhook) state.loadRecordDates(summaryDates)
                }
                val lower = listOfNotNull(since, s.rangeDays?.let { through.minusDays(it-1L) }).maxOrNull()
                if (folderChannel) state.folderStart = lower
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
                // 文件夹完整核对会经过全部历史。逐日读、逐日放，不让全部原话同时留在内存里。
                val dayByDay = folderChannel && !dayWorkOnly && !changedDocs && !summaryPatch
                val raw = if (datesOnly) PushSnapshot() else mergePublicationDays(sourceDates.map { date ->
                    if (dayByDay) forDay(date).linesForCatalog(s, historical, zone()).also { archivedData.remove(date) } else forDay(date)
                })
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
                val publishDocuments: suspend () -> Result<String> = {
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
                        val sleep = state.sentSleep(channel, date)
                        val doc = days.load(date, section, notes, sleep) ?: return null
                        if (!rebuilding && !rebuild && (folderChannel || channel.kind == PushKind.Notion && s.incremental)) {
                            val receipt = state.files.optJSONObject(MemoryFolder.dailyPath(date))
                            if (receipt != null && !receipt.optBoolean(TODO_HISTORY)) {
                                val previous = doc.source.beforeTodoHistory(s, state.todoHistoryDate(today), zone())
                                if (previous !== doc.source) {
                                    val old = PublishedDays(s, today, historical, zone()) { previous }.load(date, section, notes, sleep)
                                    fun hash(d: PublishedDay) = if (folderChannel) sha256(d.markdown) else d.fingerprint()
                                    // 只迁移源指纹。远端实际内容的哈希和上次上传模板仍保留。
                                    if (old != null && receipt.optString("sourceHash") == hash(old))
                                        receipt.put("sourceHash", hash(doc))
                                }
                                receipt.put(TODO_HISTORY, true)
                            }
                        }
                        return doc
                    }
                    if (reminders.isNotEmpty() && !attachReminder) for (reminder in reminders) {
                        transport.send(channel, values,
                            PushMessage("待办提醒", reminder.text, PushTopic.TodoReminder, null, started)).getOrThrow()
                        change(id) { acknowledgeReminder(id, it, reminder.keys, started) }
                    }
                    val categoryPaths = generator.categoryPaths(s)
                    val categoryDirty = if (categories != null && regularFolder) {
                        val added = if (changedDocs && lastDay != today) categoryPaths.intersect(setOf("ideas.md", "decisions-and-facts.md")) else emptySet()
                        categories.update(generator.categoryRows(data.validated(), s), summaryDates.takeIf { changedDocs }, added, expiredTodos)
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
                    if (dayWorkOnly) files.clear()
                    if (reminderOnly) files.keys.retainAll(setOf("README.md"))
                    if (s.sleep && channel.kind in folderKinds + setOf(PushKind.Notion, PushKind.Ima))
                        state.extraRows("sleepPush", candidateDates.map(LocalDate::toString))
                    if (folderChannel) {
                        // 部分更新只触碰已重新取数的日期，其他日文件交由远端保留。
                        val same = mutableSetOf<String>()
                        fun add(path: String, content: String) {
                            // 全部重写时旧文件会先删掉，都要带上正文
                            val verify = channel.kind == PushKind.LocalFolder && (manual || fullCheck)
                            if (dayByDay && !verify && !rebuilding && state.files.optJSONObject(path)?.optString("sourceHash") == sha256(content)) {
                                files.remove(path); same += path
                            } else files[path] = content
                        }
                        for (date in candidateDates) {
                            document(date)?.let { doc ->
                                add(MemoryFolder.dailyPath(date), doc.markdown)
                                doc.transcript?.let { add(MemoryFolder.transcriptPath(date), it) }
                            }
                            if (dayByDay) { days.release(date); archivedData.remove(date) }
                        }
                        state.unchangedPaths = same
                    }
                    // 逐条内容只有网络回调用得到，其他通道只数条数
                    val current = if (channel.kind == PushKind.Webhook) RecordDelta.records(data, s) else emptyMap()
                    if (!datesOnly && !reminderOnly && !dayFinal && extra == null) {
                        trace.requireContent(RecordDelta.count(data, s, summaryOnly))
                    }
                    val deliverAndCheckpoint: suspend () -> Result<String> = {
                        val description = when {
                            dayWorkOnly && channel.kind == PushKind.Webhook -> "已检查每日线索"
                            reminderOnly && !attachReminder -> "推了 ${reminders.size} 条提醒"
                            folderChannel -> {
                                val deleteWithin = when {
                                    reminderOnly -> emptySet()
                                    dayWorkOnly || summaryOnly -> emptySet()
                                    changedDocs -> scopedDocumentPaths + categoryDirty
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
                                        transport.send(channel, values,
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
                                if (reminderOnly) null else replay, manualCheck = manual && !rebuild,
                                oversized = { oversizeDay = it }, load = ::document)
                            else -> throw PushFailure("这个通道只支持摘要和提醒")
                        }
                        if (attachReminder && reminders.isNotEmpty() && reminders.all { it.text in state.templates.optString(MemoryFolder.dailyPath(today)) })
                            change(id) { acknowledgeReminder(id, it, reminders.flatMap { r -> r.keys }, started) }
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
                        if (!more && !reminderOnly && archiveWindow != null && oversizeDay == null) {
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
                                if (more) j.put("summaryBatch", summaryOnly) else if (!reminderOnly) j.remove("summaryBatch")
                            }
                            reminderSchedule(channel, reminderData)
                        }
                        if (oversizeDay != null) throw PushFailure("$IMA_TOO_LARGE，$oversizeDay 未送达")
                        Result.success(trace.success(listOfNotNull(extra?.first, description).joinToString("，") + if (more) "，余下文件已排队" else ""))
                    }
                    deliverAndCheckpoint()
                }
                publishDocuments()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { Result.failure(PushErrors.failure(e, emptyMap())) }
            finally { update(id, false) }
            PushDiagnostics.record(prefs, channel, PushTopic.DailyMemory, result, trace)
            update(id, false, result)
            log(channel, (if (channel.kind in folderKinds) "同步文件夹 · " else "推送订阅 · ") + (result.getOrNull() ?: "失败"), result.map { Unit })
            val retryAt = (result.exceptionOrNull() as? PushFailure)?.retryAt
            if (retryAt != null && !dayFinal) {
                change(id) { j ->
                    j.put("folderRetryAt", retryAt)
                    if (contentDeadline(j) == null) j.put("batchAt", retryAt)
                }
                if (manual) queued.remove(id)
                plan(id, !manual)
            } else if (!dayFinal && (result.isSuccess || result.exceptionOrNull()?.message?.startsWith("$IMA_TOO_LARGE，") == true)) {
                // 超限日未确认，但同批其他日期已完成。按原排期继续，不在 30 秒后反复重发。
                change(id) { it.remove("folderRetryAt") }
                if (manual) queued.remove(id)
                plan(id, !manual)
            } else if (manual) {
                change(id) { j ->
                    val key = if (j.has(EXTRA_BATCH_AT)) EXTRA_BATCH_AT else "batchAt"
                    j.put(key, now() + 30_000)
                }
                queued.remove(id)
                plan(id)
            }
            result
        }

    private suspend fun additionalPacket(channel: PushChannel, state: PushSyncState, at: Long, zone: ZoneId,
        selected: Set<PushContent>, due: JSONObject, manual: Boolean): TimedPacket =
        AdditionalPush(channel, state, at, zone, additionalSources, sleepSource, nightWeekSource).prepare(selected, due, manual)

    private suspend fun runAdditional(channel: PushChannel, values: Map<String, String>, at: Long, manual: Boolean): Pair<String, Boolean>? {
        val id = channel.id
        val due = meta(id)
        val selected = additionalDue(channel.subscription, due, at, manual)
        if (!manual && due.optLong(EXTRA_BATCH_AT) > at || selected.isEmpty() && !due.has(EXTRA_BATCH_AT)) return null
        val state = openState(channel, values)
        val enabled = SubscriptionRules.contents(channel.subscription)
        val previous = state.json.optJSONObject("extraPending")?.takeIf { pending ->
            pending.getJSONArray("selected").strings().all {
                val content = PushContent.valueOf(it)
                content in enabled && (pending.optBoolean("manual") || SubscriptionRules.timing(channel.subscription, content) != PushTiming.Manual)
            }
        }
        val retryManual = manual || due.optBoolean("extraRetryManual")
        val requested = if (retryManual) additionalDue(channel.subscription, due, at, manual = true) else selected
        change(id) { it.put(EXTRA_BATCH_AT, at).put("extraRetryManual", retryManual) }
        val packet = previous?.let(::TimedPacket) ?: additionalPacket(channel, state, at, zone(), requested, due, retryManual)
        if (previous == null) {
            state.json.put("extraPending", packet.json)
            state.save()
        }
        change(id) { it.put("extraBatchContents", packet.contents) }
        val started = packet.json.getLong("started")
        var count = 0
        if (!packet.json.optBoolean("completed")) {
            if (channel.kind in folderKinds && packet.deletePaths.length() > 0) {
                val paths = packet.deletePaths.strings().toSet()
                state.loadPaths(paths)
                val batch = transport.syncFolder(values, state, packet.files.texts(), channel.subscription.layout == FolderLayout.ByCategory,
                    started, deleteWithin = paths)
                val sent = packet.json.getJSONObject("receipts").optJSONObject("sleepPush")
                for (path in paths) {
                    val date = dailyReceiptDate(path)?.toString() ?: continue
                    val section = sent?.opt(date) as? String ?: continue
                    if (packet.files.has(path) && state.templates.optString(path) == packet.files.optString(path)) {
                        state.rememberSleep(date, section)
                    }
                }
                state.save()
                if (batch.more) {
                    change(id) { it.put(EXTRA_BATCH_AT, now() + 30_000) }
                    return "已同步一批文件" to true
                }
                count += batch.updated + batch.deleted
            }
            for ((key, row) in packet.messages.entries().toList()) {
                val message = PushMessage.from(row)
                transport.send(channel, values, message).getOrThrow()
                if (key.startsWith("sleep:") && channel.kind in setOf(PushKind.Notion, PushKind.Ima)) {
                    val path = MemoryFolder.dailyPath(LocalDate.parse(key.substringAfter(':')))
                    val memory = checkNotNull(message.memory)
                    state.loadPaths(listOf(path))
                    state.templates.put(path, memory.getString("markdown"))
                    val noteId = memory.optString("imaNoteId")
                    if (noteId.isNotBlank()) state.files.put(path, (state.files.optJSONObject(path) ?: JSONObject()).put("noteId", noteId))
                }
                val (type, entry) = key.split(':', limit = 2)
                val section = when (type) {
                    "sleep" -> "sleepPush"
                    "topic" -> "topicPush"
                    "thing" -> "thingPush"
                    "week" -> "nightWeeks"
                    else -> error("未知推送内容 $type")
                }
                val edit = packet.json.getJSONObject("receipts").getJSONObject(section)
                val receipts = state.extraRows(section, listOf(entry))
                if (edit.isNull(entry)) receipts.remove(entry) else receipts.put(entry, edit.get(entry))
                packet.messages.remove(key)
                state.save()
                count++
            }
            for ((section, edits) in packet.json.getJSONObject("receipts").entries()) {
                val rows = state.extraRows(section, edits.keys().asSequence().toList())
                for (key in edits.keys()) if (edits.isNull(key)) rows.remove(key) else rows.put(key, edits.get(key))
            }
            packet.json.getJSONObject("cursors").let { values ->
                for (key in values.keys()) state.json.put(key, values.get(key))
            }
            packet.json.put("completed", true)
            state.save()
        }
        val original = packet.json.getJSONObject("due")
        val contents = packet.json.getJSONArray("selected").strings().map(PushContent::valueOf)
        change(id) { j ->
            j.remove(EXTRA_BATCH_AT)
            j.remove("extraBatchContents")
            j.remove("extraRetryManual")
            for (content in contents) {
                if (content == PushContent.Sleep) {
                    val ready = original.optLong(SLEEP_READY_AT)
                    if (ready in 1..started && j.optLong(SLEEP_READY_AT) == ready) j.remove(SLEEP_READY_AT)
                    val clock = original.optLong(SLEEP_CLOCK_AT)
                    if (clock in 1..started && j.optLong(SLEEP_CLOCK_AT) == clock) {
                        j.put(SLEEP_CLOCK_AT, channel.subscription.sleepAt?.let {
                            SubscriptionPlan.next(PushTiming.Today(listOf(it)), maxOf(started, now()), zone().id)
                        })
                    }
                    continue
                }
                val key = SubscriptionPlan.contentKey(content)
                val timing = SubscriptionRules.timing(channel.subscription, content)
                val current = j.optLong(key)
                if (timing is PushTiming.OnChange) {
                    j.completeOnChange(content, timing, original, started)
                }
                if (timing is PushTiming.Today && current == original.optLong(key) && current in 1..started)
                    j.put(key, SubscriptionPlan.next(timing, maxOf(started, now()), zone().id))
            }
        }
        state.json.remove("extraPending")
        state.save()
        val next = if (previous != null && manual) runAdditional(channel, values, at, true) else null
        val description = if (count > 0) "推了 $count 项睡眠、专题或物品更新" else "睡眠、专题和物品暂无待推更新"
        return if (next == null || count == 0) next ?: (description to false)
            else (description + "，" + next.first) to next.second
    }

    private suspend fun prepareTimed(channel: PushChannel, state: PushSyncState, selection: TimedSelection, at: Long,
        localZone: ZoneId, manual: Boolean, rebuild: Boolean, resume: Boolean): TimedPacket {
        val history = app.resound.platform.HistoricalZones.history()
        return TimedPush(channel, state, at, localZone, history, publicationDates, { date, lines ->
            archiveSource(date, lines, manual, history).forChannel(channel.kind)
        }, publicationChanges, resume) { date, timeline ->
            val loader = dayThreadSource
            if (loader == null || channel.kind !in folderKinds + PushKind.Notion || date >= day(at, localZone)) null
            else {
                val input = loader(date, timeline, channel.subscription, history, false)
                val thread = app.resound.context.DayThreads.build(input.input, history)
                "$DAY_THREAD_MARKER\n本文时间为 ${history.caption(date.toKotlinLocalDate())}\n\n" +
                    app.resound.context.DayThreads.markdown(thread, history) + "\n$DAY_THREAD_END"
            }
        }.prepare(selection, manual, rebuild)
    }

    private suspend fun runTimed(channel: PushChannel, values: Map<String, String>, started: Long, manual: Boolean,
        rebuild: Boolean, dayFinal: Boolean): Pair<String, Boolean> {
        val id = channel.id
        val s = channel.subscription
        if (dayFinal) return "已检查每日线索" to false
        val state = openState(channel, values)
        val localZone = zone()
        var due = meta(id)
        var reminderCount = 0
        if (s.reminders && due.isDue("reminderAt", started)) {
            reminderSource?.invoke()?.let { data ->
                for (reminder in reminders(channel, data, due, started).filter { it.at <= started }) {
                    transport.send(channel, values,
                        PushMessage("待办提醒", reminder.text, PushTopic.TodoReminder, null, started)).getOrThrow()
                    change(id) { acknowledgeReminder(id, it, reminder.keys, started) }
                    reminderCount++
                }
                reminderSchedule(channel, data)
            } ?: change(id) { it.remove("reminderAt") }
            due = meta(id)
        }
        var pending = state.json.optJSONObject("timedPending")
        // 手动发起的一批因内容关闭而重选时，其余内容仍算手动，接着推完
        var byUser = manual
        var rebuilding = rebuild
        if (pending != null && outdated(s, pending, channel.kind)) {
            byUser = manual || pending.optBoolean("manual", true)
            rebuilding = rebuild || pending.optBoolean("rebuild")
            // 消息发出去就收不回：已经发完的日期先记下，重选时不再发一遍。文件靠路径回执去重。
            if (channel.kind !in folderKinds) {
                val old = TimedPacket(pending)
                for ((key, row) in old.days.entries().toList()) if (!old.messages.has(key)) state.timedDays.put(key, row)
            }
            state.json.remove("timedPending")
            state.save()
            change(id) { it.remove("batchAt"); it.remove("timedBatch"); it.remove("batchContents"); it.remove("batchManual") }
            due = meta(id)
            pending = null
        }
        val resumed = pending != null
        if (pending == null) {
            val selection = TimedSelection.select(s, due, started, localZone, byUser)
            if (selection.contents.isEmpty()) {
                change(id) { it.remove("batchAt"); it.remove("timedBatch"); it.remove("batchContents"); it.remove("batchManual") }
                return (if (reminderCount > 0) "推了 $reminderCount 条提醒" else "没有待推送的内容") to false
            }
            if (!state.json.has("since")) state.since(s, day(started, localZone))
            pending = prepareTimed(channel, state, selection, started, localZone, byUser, rebuilding, resume = true).json
            pending.put("selected", JSONArray(selection.contents.keys.map { it.name })).put("manual", byUser)
            if (channel.kind == PushKind.Ima) pending.put("imaConfig", sha256(s.ordinaryConfig().toString()))
            if (channel.kind in folderKinds) pending.put("folderRange", s.rangeDays ?: 0)
            state.json.put("timedPending", pending)
            state.save()
        }
        // 自动的一批由“现在推一次”接手后也算手动
        if (manual) pending.put("manual", true)
        val packet = TimedPacket(pending)
        val at = pending.getLong("started")
        change(id) { it.put("batchManual", pending.optBoolean("manual", true)) }
        if (!due.optBoolean("timedBatch")) change(id) {
            it.put("batchAt", started).put("timedBatch", true).put("batchContents", packet.contents)
        }
        val description = if (pending.optBoolean("completed")) "已完成推送" else deliverTimed(channel, values, state, packet, at)
        if (description == null) {
            change(id) {
                it.put("batchAt", now() + 30_000)
                it.put("timedBatch", true).put("batchContents", packet.contents)
            }
            return "已同步一批文件" to true
        }
        val originalDue = pending.getJSONObject("due")
        val selected = pending.getJSONArray("selected").strings().map(PushContent::valueOf)
        change(id) { j ->
            j.remove("batchAt"); j.remove("timedBatch"); j.remove("batchContents"); j.remove("batchManual")
            for (content in SubscriptionPlan.timedContents.intersect(selected.toSet())) {
                val t = SubscriptionRules.timing(s, content) ?: continue
                when (t) {
                    is PushTiming.OnChange -> j.completeOnChange(content, t, originalDue, at)
                    else -> {
                        val key = SubscriptionPlan.contentKey(content)
                        val deadline = originalDue.optLong(key)
                        val future = j.optLong(key)
                        j.put(SubscriptionPlan.lastKey(content), at)
                        val manualCovered = manual && t is PushTiming.Yesterday && future > at &&
                            day(future, localZone) == day(at, localZone)
                        if (deadline > 0 && future == deadline || manualCovered) {
                            val after = if (t is PushTiming.Yesterday) future else now()
                            j.put(key, SubscriptionPlan.next(t, after, localZone.id))
                        }
                    }
                }
            }
            if (selected.any { it in SubscriptionPlan.summaries }) {
                if (j.optLong("summaryAt") == originalDue.optLong("summaryAt")) {
                    j.remove("summaryAt")
                    j.remove("summaryContents")
                }
                j.put("lastSummaryAt", at)
            }
            if (originalDue.has("fullAt") && j.optLong("fullAt") == originalDue.optLong("fullAt")) {
                j.put("fullAt", s.fullCheckAt?.let { SubscriptionPlan.next(PushTiming.Today(listOf(it)), now(), localZone.id) })
            }
        }
        state.json.remove("timedPending")
        state.save()
        if (pending.has("oversizeDate")) throw PushFailure("$IMA_TOO_LARGE，${pending.getString("oversizeDate")} 未送达")
        if (resumed && manual) return runTimed(channel, values, started, manual, rebuild, dayFinal)
        return description to false
    }

    /** 按已冻结的文件逐页投递。失败时沿用原包，当前页传到一半靠路径回执去重。 */
    private fun deliverFolderPages(channel: PushChannel, values: Map<String, String>, state: PushSyncState,
        packet: TimedPacket, at: Long): String? {
        val index = requireNotNull(state.folderIndex)
        val paths = packet.deletePaths.strings().toMutableList()
        if (index.folderPart("timedPending/files", "README.md") != null) paths += "README.md"
        var position = packet.json.optInt("filePosition")
        var updated = 0
        var deleted = 0
        while (position < paths.size) {
            val remaining = 20 - updated - deleted
            if (remaining <= 0) return null
            val page = paths.subList(position, minOf(paths.size, position + minOf(remaining, 4)))
            state.loadPaths(page)
            val files = mutableMapOf<String, String>()
            val scope = mutableSetOf<String>()
            for (path in page) {
                val content = index.folderPart("timedPending/files", path) as? String
                val date = dailyReceiptDate(path)
                val sleep = date?.let { state.sentSleep(channel, it) }
                if (content != null) files[path] = if (date == null) content else withSleepSection(content, sleep)
                if (path != "README.md" && (content != null || sleep == null)) scope += path
            }
            if (packet.json.optBoolean("rebuild") && !packet.json.optBoolean("pageStarted")) {
                state.json.put("rebuilding", true).put("scopedRebuild", true)
                packet.json.put("pageStarted", true)
                state.save()
            }
            val batch = transport.syncFolder(values, state, files, channel.subscription.layout == FolderLayout.ByCategory,
                at, remaining, scope)
            updated += batch.updated
            deleted += batch.deleted
            if (batch.more) return null
            position += page.size
            packet.json.put("filePosition", position).remove("pageStarted")
            state.save()
            state.releaseFolderPage()
        }
        return SyncBatch(updated, deleted, false).description
    }

    private suspend fun sendDayMessage(channel: PushChannel, values: Map<String, String>, state: PushSyncState,
        message: PushMessage) {
        if (channel.kind != PushKind.Telegram || message.memory != null || message.topic != PushTopic.DailyMemory) {
            transport.send(channel, values, message).getOrThrow()
            return
        }
        val parts = message.telegramParts()
        val fingerprint = sha256(message.title + message.body)
        val progress = state.json.optJSONObject("telegramProgress")?.takeIf { it.optString("hash") == fingerprint }
        for (index in (progress?.optInt("next") ?: 0) until parts.size) {
            transport.send(channel, values, parts[index]).getOrThrow()
            if (index < parts.lastIndex) {
                state.json.put("telegramProgress", JSONObject().put("hash", fingerprint).put("next", index + 1))
                state.save()
            }
        }
        state.json.remove("telegramProgress")
    }

    private suspend fun deliverTimed(channel: PushChannel, values: Map<String, String>, state: PushSyncState,
        packet: TimedPacket, at: Long): String? {
        val description = if (packet.json.optBoolean("pagedFolder")) {
            deliverFolderPages(channel, values, state, packet, at) ?: return null
        } else if (channel.kind in folderKinds && packet.files.length() + packet.deletePaths.length() > 0) {
            val paths = packet.deletePaths.strings().toSet()
            state.loadPaths(paths + "README.md")
            if (packet.json.optBoolean("rebuild") && !packet.json.optBoolean("rebuildStarted")) {
                state.json.put("rebuilding", true).put("scopedRebuild", true)
                packet.json.put("rebuildStarted", true)
                state.save()
            }
            val files = packet.files.texts().toMutableMap()
            val protected = paths.filterTo(mutableSetOf()) { path ->
                val date = dailyReceiptDate(path) ?: return@filterTo false
                val sleep = state.sentSleep(channel, date)
                if (path in files) files[path] = withSleepSection(files.getValue(path), sleep)
                sleep != null && path !in files
            }
            val batch = transport.syncFolder(values, state, files, channel.subscription.layout == FolderLayout.ByCategory,
                at, deleteWithin = paths - protected)
            if (batch.more) return null
            batch.description
        } else {
            var count = 0
            for ((key, row) in packet.messages.entries().toList()) {
                if (row.optBoolean("delete")) {
                    if (state.sentSleep(channel, LocalDate.parse(key)) == null) transport.deleteNotionDay(values, key)
                } else {
                    val message = PushMessage.from(row)
                    if (channel.kind == PushKind.Notion && message.memory?.optString("type") == "daily_memory") {
                        val sleep = state.sentSleep(channel, LocalDate.parse(key))
                        message.memory.put("markdown", withSleepSection(message.memory.getString("markdown"), sleep))
                    }
                    try {
                        sendDayMessage(channel, values, state, message)
                    } catch (e: PushFailure) {
                        if (channel.kind != PushKind.Ima || e.message != IMA_TOO_LARGE) throw e
                        // 不把失败日写成已送达，下一批仍从原始数据核对。
                        packet.days.remove(key)
                        packet.json.remove("checkpoints")
                        packet.json.put("oversizeDate", key)
                        packet.messages.remove(key)
                        state.save()
                        continue
                    }
                    if (channel.kind in setOf(PushKind.Notion, PushKind.Ima, PushKind.Webhook) && message.memory?.optString("type") == "daily_memory") {
                        val path = MemoryFolder.dailyPath(LocalDate.parse(key))
                        state.loadPaths(listOf(path))
                        state.templates.put(path, message.memory.getString("markdown"))
                    }
                    if (channel.kind == PushKind.Ima && message.memory?.optString("type") == "daily_memory") {
                        val path = MemoryFolder.dailyPath(LocalDate.parse(key))
                        val records = packet.days.optJSONObject(key)?.entries()?.flatMap { (_, part) ->
                            part.optJSONObject("records")?.entries() ?: emptySequence()
                        }?.associate { (id, record) -> id to sha256(canonical(record)) }.orEmpty()
                        state.files.put(path, JSONObject().put("records", JSONObject(records))
                            .put("noteId", message.memory.optString("imaNoteId")))
                    }
                }
                packet.messages.remove(key)
                state.save()
                count++
            }
            "推了 $count 项内容"
        }
        for ((key, row) in packet.days.entries()) state.timedDays.put(key, row)
        packet.json.optJSONObject("checkpoints")?.entries()?.forEach { (key, value) -> state.timedCheckpoints.put(key, value) }
        if (packet.json.has("categoryDate")) state.json.put("categoryDate", packet.json.getString("categoryDate"))
        packet.json.put("completed", true)
        state.save()
        return description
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
        scopedDays: Set<LocalDate>? = null, replay: ReplayDocuments? = null, manualCheck: Boolean = false,
        oversized: (LocalDate) -> Unit = { throw PushFailure("$IMA_TOO_LARGE，$it 未送达") },
        load: suspend (LocalDate) -> PublishedDay?): String {
        val messageChannel = channel.kind.sendsDocumentMessages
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
                transport.send(channel, values, PushMessage("${prefix}每日记忆文档 · $date",
                    "$prefix$date 的记忆文档", PushTopic.DailyMemory, null, at, memory = payload)).getOrThrow()
            }
            if (packet != null) {
                deliver(packet)
                documents++
                count++
                continue
            }
            val doc = if (date in removals) null else load(date)
            if (messageChannel) {
                if (doc == null) replay?.acknowledge(date, null)
                if (date in removals) continue
                if (doc != null) documents++
                if ((incremental || manualCheck) && !PushTrace.current()?.skipped.isNullOrEmpty()) continue
                val s = channel.subscription
                val contents = s.messageContents()
                val sent = state.timedDays.optJSONObject(date.toString())
                val zones = app.resound.platform.HistoricalZones.history()
                val rows = doc?.records?.forMessage(doc.source, s, date, zones).orEmpty()
                val hash = sha256(doc?.body.orEmpty())
                val previous = state.files.optJSONObject(path)
                // 旧排程的“现在推一次”也先核对，重发整天只决定有改动时的消息格式。
                var whole = true
                if ((incremental || manualCheck) && (sent != null || state.hasLegacyMessage(date))) {
                    val prior = sent?.copyJson() ?: JSONObject()
                    val records = prior.optJSONObject(PushContent.Records.name)
                    val upgrade = doc != null && PushContent.Records in contents && records != null && !records.optBoolean(TODO_HISTORY)
                    if (upgrade) {
                        val reference = state.todoHistoryDate(day(at, zone()))
                        prior.put(PushContent.Records.name, records.upgradeMessageTodos(doc.source, s, reference, zone(), rows))
                    }
                    val missing = contents.filterNotTo(mutableSetOf()) { prior.has(it.name) }
                    val migrate = missing.isNotEmpty() && state.hasLegacyMessage(date)
                    if (migrate) prior.rememberMessages(state.legacyBaseline(date, rows), missing)
                    val update = MessageChanges(zones).message(date, at, prior.messageRecords(contents), rows)
                    if (update == null && !migrate && !upgrade) continue
                    whole = update != null && !incremental
                    if (update != null && incremental) {
                        sendDayMessage(channel, values, state, update)
                        count++
                    }
                }
                if (whole) {
                    if (doc == null) continue
                    val updated = previous != null && (previous.optString("messageHash") != hash &&
                        previous.optString("sourceHash") != doc.fingerprint())
                    val payload = doc.payload(at)
                    deliver(payload, updated)
                    replay?.acknowledge(date, payload)
                    count++
                }
                // 仅在成功后推进，删除最后一条后仍保留当天的空回执。
                val receipt = sent ?: JSONObject()
                receipt.rememberMessages(rows, contents)
                state.timedDays.put(date.toString(), receipt)
                state.files.put(path, JSONObject().put("messageHash", hash))
                state.templates.put(path, doc?.markdown)
                state.templates.put(transcript, doc?.transcript)
                state.save()
                continue
            }
            if (doc == null) {
                replay?.acknowledge(date, null)
                if (!removeMissing || date !in previouslySent || !PushTrace.current()?.skipped.isNullOrEmpty() ||
                    state.sentSleep(channel, date) != null) continue
                when (channel.kind) {
                    PushKind.Notion -> transport.deleteNotionDay(values, date.toString())
                    PushKind.Webhook -> {
                        val removed = JSONObject().put("type", "daily_memory_removed").put("date", date).put("deleted", true)
                            .put("version", 1).put("app", "resound").put("markdown", "当天已无记录或已移出订阅范围")
                        transport.send(channel, values, PushMessage("移除每日记忆 · $date", "",
                            PushTopic.DailyMemory, null, at, memory = removed)).getOrThrow()
                    }
                    else -> continue
                }
                for (key in listOf(path, transcript)) { state.files.remove(key); state.templates.remove(key) }
            } else {
                documents++
                val previous = state.files.optJSONObject(path)
                val hash = doc.fingerprint()
                if (incremental && previous?.optString("sourceHash") == hash) continue
                val payload = doc.payload(at, channel.kind == PushKind.Ima)
                val fingerprint = JSONObject().put("sourceHash", hash)
                if (channel.kind == PushKind.Ima) {
                    val append = ImaAppend.build(doc.source, channel.subscription, doc.records, previous, date, at, zone())
                    append.markdown?.let { payload.put("imaAppend", it) }
                    previous?.optString("noteId")?.takeIf(String::isNotBlank)?.let { payload.put("imaNoteId", it) }
                    fingerprint.put("records", JSONObject(append.hashes))
                }
                try { deliver(payload) } catch (e: PushFailure) {
                    if (channel.kind != PushKind.Ima || e.message != IMA_TOO_LARGE) throw e
                    oversized(date)
                    continue
                }
                replay?.acknowledge(date, payload)
                payload.optString("imaNoteId").takeIf(String::isNotBlank)?.let { fingerprint.put("noteId", it) }
                if (channel.kind == PushKind.Notion) fingerprint.put(TODO_HISTORY, true)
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
