package app.resound.push

import android.content.Context
import androidx.work.*
import app.resound.AppGraph
import app.resound.backup.AndroidBackupRepository
import app.resound.data.CaptureDatabase
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.time.ZoneId
import java.util.concurrent.TimeUnit

class RecordPushWork(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getLong("channelId", -1)
        val channels = AppGraph.push as? AndroidPushChannels ?: return Result.retry()
        return if (channels.subscriptions.scheduled(id)) Result.retry() else Result.success()
    }
}
internal class RecordPushScheduler(private val context: Context) {
    fun enqueue(id: Long, at: Long, continuation: Boolean) {
        WorkManager.getInstance(context).enqueueUniqueWork("push-subscription-$id",
            if (continuation) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE, request(id, at, AppGraph.isPushReady && (AppGraph.push as? AndroidPushChannels)?.channels?.value?.find { it.id == id }?.kind == PushKind.LocalFolder)).result.get()
    }
    fun cancel(id: Long) { WorkManager.getInstance(context).cancelUniqueWork("push-subscription-$id") }
    companion object {
        fun request(id: Long, at: Long, local: Boolean = false) = OneTimeWorkRequestBuilder<RecordPushWork>()
            .setInputData(workDataOf("channelId" to id)).addTag("push-subscription")
            .setInitialDelay((at - System.currentTimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(if (local) NetworkType.NOT_REQUIRED else NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
    }
}

internal fun SubscriptionRuntime.attachPublicationSources(database: CaptureDatabase, startOfToday: () -> Long = {
    java.time.LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
}) {
    suspend fun automatic(start: Long, lines: Boolean, date: java.time.LocalDate?=null, end:Long=Long.MAX_VALUE): PushSnapshot = database.push().transaction {
        val today = startOfToday()
        val raw=database.push().snapshot(start,lines,archived=date,end=end)
        val folder=database.folderRecordings()
        val references=(raw.lines.map { it.id } + raw.items.mapNotNull { it.lineId } + raw.lineOrigins.keys).distinct()
        val hidden=references.chunked(400).flatMap { folder.quietLines(today,it) }.toSet()
        val events=raw.events.map { it.id }.chunked(400).flatMap { folder.quietEvents(today,it) }.toSet()
        val cards=raw.cards.map { it.id }.chunked(400).flatMap { folder.quietCards(today,it) }.toSet()
        raw.copy(events=raw.events.filter { it.id !in events }, items=raw.items.filter { it.lineId !in hidden && it.eventId !in events },
            cards=raw.cards.filter { it.id !in cards }, lines=raw.lines.filter { it.id !in hidden },
            lineOrigins=raw.lineOrigins.filterKeys { it !in hidden }, repeats=raw.items.filter { it.lineId !in hidden && it.eventId !in events }.groupingBy { it.mergedInto ?: it.id }.eachCount())
    }
    summarySource = { message ->
        when (message.topic) {
            PushTopic.DailyReview -> message.review?.let { review ->
                database.push().archivedReviews(review.date.toString()).firstOrNull {
                    it.type == "daily" && it.brief == review.brief && (review.generatedAt == 0L || review.generatedAt == it.generatedAt)
                }?.let { PushSnapshot(reviews = listOf(it)) }
            }
            PushTopic.SkillCard -> message.deepLink?.substringAfter("&id=", "")?.toLongOrNull()?.let { id ->
                database.skills().activeCard(id)?.let { PushSnapshot(cards = listOf(it)) }
            }
            else -> null
        }
    }
    publicationDates = database::publicationDates
    publicationChanges = PublicationChanges(database)
    archiveSource = { date,lines,manual,zones ->
        val (start, end) = zones.documentBounds(date)
        if(manual)database.push().snapshot(start,lines,archived=date,end=end)
        else automatic(start,lines,date,end)
    }
    reviewsEnding = { day -> database.push().reviewsEnding(day.toString()).mapNotNull { runCatching { java.time.LocalDate.parse(it) }.getOrNull() } }
    reminderSource = { automatic(Long.MAX_VALUE, false) }
}


@OptIn(FlowPreview::class)
internal fun AndroidPushChannels.attachSubscriptions(context: Context, database: CaptureDatabase, backup: AndroidBackupRepository, scope: CoroutineScope) {
    linkedCredentials = backup::pushCredentials
    linkedAccount = backup.state.map { if (it.hasPassword) it.account else null }.distinctUntilChanged()
    subscriptions.attachPublicationSources(database)
    val additional = AdditionalPushSources(database)
    subscriptions.additionalSources = additional
    subscriptions.reminderSettings = { AppGraph.memory.appointmentReminders.value }
    phoneReminders = PhoneReminders(context.getSharedPreferences("phone-reminders", Context.MODE_PRIVATE),
        requireNotNull(subscriptions.reminderSource), subscriptions.reminderSettings, LocalNotifier(context), { at, continuation -> schedulePhoneReminder(context, at, continuation) },
        strongNotifier = StrongReminderNotifier(context),
        ledger = ReminderLedger(java.io.File(context.filesDir,"phone-reminders.receipts")),
        onRefresh = { snapshot -> StrongReminders.sweep(context, snapshot) })
    scope.launch(Dispatchers.IO) {
        AppGraph.memory.appointmentReminders.collect {
            recordsChanged()
        }
    }
    scope.launch(Dispatchers.IO) {
        additional.journal.initialize()
        restoreSubscriptions()
        observeRecordPush(database)
    }
}

@OptIn(FlowPreview::class)
internal suspend fun AndroidPushChannels.observeRecordPush(database: CaptureDatabase) {
    val records = database.invalidationTracker.createFlow("memory_events", "memory_items", "transcript_lines", "marks",
        "skill_cards", "reviews", "nights", "night_weeks", "topics", "topic_spans", "topic_marks",
        "things", "thing_records", emitInitialState = true)
    // 提醒只看事件和待办；每句新转写都会改 transcript_lines，录音时约每分钟一次，
    // 旧做法每次都把全部历史读两遍来算提醒。原话变了只需让推送按计划更新。
    val reminderTables = database.invalidationTracker.createFlow("memory_events", "memory_items", "folder_recordings",
        emitInitialState = true)
    val changes = java.util.concurrent.atomic.AtomicReference(emptySet<String>())
    val observed = mutableMapOf<String, Long>()
    merge(records, reminderTables, privacyChanges.receiveAsFlow().map { setOf("folder_recordings") })
        .onEach { tables -> changes.updateAndGet { it + tables } }.debounce(1000).collect {
            val tables = changes.getAndSet(emptySet())
            val refresh = tables.any { it in setOf("memory_events", "memory_items", "folder_recordings") }
            val contents = buildSet {
                if (refresh || "skill_cards" in tables || "reviews" in tables) add(PushContent.Records)
                if ("marks" in tables || "transcript_lines" in tables || tables.any { it == "memory_events" || it == "folder_recordings" }) add(PushContent.Lines)
            }
            recordsChanged(refresh, contents)
            val candidates = buildSet {
                if ("nights" in tables) add("Sleep")
                if ("night_weeks" in tables) add("Weeks")
                if (tables.any { it in setOf("topics", "topic_spans", "topic_marks", "memory_events", "skill_cards") }) add("Topics")
                if ("things" in tables || "thing_records" in tables) add("Things")
            }
            val active = channels.value.filter { it.enabled }
            val enabled = active.flatMapTo(mutableSetOf()) { SubscriptionRules.contents(it.subscription) }
            val watch = candidates.filterTo(mutableSetOf()) { key ->
                (if (key == "Weeks") PushContent.Sleep else PushContent.valueOf(key)) in enabled
            }
            val journal = subscriptions.additionalSources?.journal
            if (watch.isNotEmpty() && journal != null) {
                val additional = journal.revisions(watch).mapNotNullTo(mutableSetOf()) { (key, revision) ->
                    if ((observed.put(key, revision) ?: 0L) == revision) null
                    else if (key == "Weeks") PushContent.Sleep else PushContent.valueOf(key)
                }
                if (additional.isNotEmpty()) active.forEach { subscriptions.additionalChanged(it, additional) }
            }
            val summaries = buildSet {
                if ("reviews" in tables) addAll(setOf(PushContent.DailyReview, PushContent.WeeklyReview))
                if ("skill_cards" in tables || "folder_recordings" in tables) add(PushContent.SkillCards)
            }
            if (summaries.isNotEmpty()) summariesChanged(summaries)
        }
}
