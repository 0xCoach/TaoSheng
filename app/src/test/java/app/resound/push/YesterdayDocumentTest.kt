package app.resound.push

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import app.resound.data.CaptureDatabase
import app.resound.data.ReviewEntity
import app.resound.data.MemoryItemEntity
import app.resound.data.MemoryEventEntity
import app.resound.data.open
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class YesterdayDocumentTest {
    @get:Rule val temp = TemporaryFolder()
    private val date = LocalDate.of(2025, 5, 14)
    private val zone = ZoneId.systemDefault()
    private fun at(day: LocalDate, hour: Int) = day.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()
    private var clock = at(date, 9)

    private class Destination : SubscriptionDelivery, FolderStorage {
        val reminders = mutableListOf<PushMessage>()
        val documentMessages = mutableListOf<PushMessage>()
        val written = mutableListOf<Pair<String, String>>()
        var oversizeDate: String? = null
        var failNext = false
        var failDate: LocalDate? = null
        private fun checkDelivery() { if (failNext) { failNext = false; throw PushFailure("测试传输失败") } }
        val messages = mutableListOf<JSONObject>()
        val files = mutableMapOf<String, String>()
        val notes = mutableMapOf<String, String>()
        override suspend fun send(kind: PushKind, format: PushFormat, values: Map<String, String>, message: PushMessage): Result<Unit> {
            checkDelivery()
            if (message.topic == PushTopic.TodoReminder) {
                reminders += message
                return Result.success(Unit)
            }
            val payload = message.memory ?: run {
                documentMessages += message
                return Result.success(Unit)
            }
            if (payload.optString("date") == oversizeDate) throw PushFailure(IMA_TOO_LARGE)
            if (payload.optString("date") == failDate?.toString()) throw PushFailure("测试日期传输失败")
            documentMessages += message
            messages += payload
            if (kind == PushKind.Ima) {
                val date = payload.getString("date")
                notes[date] = notes[date]?.plus(payload.optString("imaAppend")) ?: payload.getString("markdown")
                payload.put("imaNoteId", date)
            }
            return Result.success(Unit)
        }
        override fun deleteNotionDay(values: Map<String, String>, date: String) = Unit
        override fun syncFolder(values: Map<String, String>, state: PushSyncState, files: Map<String, String>, category: Boolean,
                                now: Long, limit: Int, deleteWithin: Set<String>?) = FolderSync(this, state).run(files, category, now, limit, deleteWithin)
        override fun directories(path: String) = Unit
        override fun delete(path: String) { files.remove(path) }
        override fun put(path: String, content: String, state: PushSyncState) { checkDelivery(); written += path to content; files[path] = content }
    }

    private inner class Fixture(val kind: PushKind, val db: CaptureDatabase, rangeDays: Int?, reminders: Boolean, incremental: Boolean?) {
        val output = Destination()
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences(UUID.randomUUID().toString(), 0)
        val directory = temp.newFolder()
        val subscription = PushSubscription(records = setOf(RecordKind.Timeline), layout = FolderLayout.ByDay,
            incremental = incremental ?: (kind in setOf(PushKind.LocalFolder, PushKind.MarkdownFolder, PushKind.Notion, PushKind.Ima)),
            fullCheckAt = null, backfillDays = null,
            rangeDays = rangeDays, reminders = reminders)
        var channel = PushChannel(1, kind, "测试", true, emptySet(), PushFormat.Markdown, "", subscription = subscription)
        val runtime = SubscriptionRuntime(prefs, directory, { channel }, { channel to emptyMap() }, output,
            { _, _, _ -> }, { _, _, _ -> }, { clock }, { zone }).apply {
            attachPublicationSources(db) { at(day(clock, zone), 0) }
            dayThreadSource = { d, snapshot, s, zones, frozen -> loadDayThread(db, d, snapshot, s, zones, frozen) }
            configure(channel, true)
        }
        suspend fun ordinary() {
            runtime.changed(channel)
            runtime.run(1, manual = false).getOrThrow()
        }
        suspend fun finalizeDay() {
            if (DayThreadPolicy.eligible(kind, subscription)) runtime.run(1, manual = false, dayFinal = true).getOrThrow()
        }
        suspend fun event(id: Long, whenAt: Long, media: Boolean = false, starred: Boolean = false) {
            db.memory().insertEvent(MemoryEventEntity(id, whenAt, whenAt + 60_000, if (media) "媒体" else "工作", "测试事件$id",
                "合成摘要", "[]", "[]", null, null, null, false, false, whenAt, "test", starred = starred))
        }
        fun document(expected: Set<Long>, finalized: Boolean = false) {
            val files = kind == PushKind.LocalFolder || kind == PushKind.MarkdownFolder
            val markdown = if (files) output.files.getValue(MemoryFolder.dailyPath(date)) else {
                val document = output.messages.last { it.optString("type") == "daily_memory" && it.optString("date") == date.toString() }
                val rows = document.getJSONObject("data").getJSONArray("events")
                assertEquals(expected, (0 until rows.length()).map { rows.getJSONObject(it).getLong("id") }.toSet())
                if (kind == PushKind.Ima) output.notes.getValue(date.toString()) else document.getString("markdown")
            }
            val ids = Regex("""(?m)^### E([0-9]+) · """).findAll(markdown).map { it.groupValues[1].toLong() }.toSet()
            assertEquals(expected, ids)
            if (finalized) assertTrue(markdown.contains(DAY_THREAD_MARKER))
        }
    }

    private fun fixture(kind: PushKind, rangeDays: Int? = if (kind.sendsDocumentMessages) 7 else 1, reminders: Boolean = false,
                        incremental: Boolean? = null, action: suspend Fixture.() -> Unit) = runBlocking {
        val db = CaptureDatabase.open(RuntimeEnvironment.getApplication(), temp.newFolder().resolve("capture.db").path)
        try { Fixture(kind, db, rangeDays, reminders, incremental).action() } finally { db.close() }
    }

    private fun incrementalMessages(kind: PushKind) = fixture(kind, incremental = true) {
        val yesterday = date.minusDays(1)
        event(1, at(yesterday, 10), starred = true)
        event(2, clock)
        ordinary()
        assertEquals(listOf("$yesterday", "$date"), output.messages.map { it.getString("date") })
        clock = at(date, 12)
        ordinary()
        assertEquals(2, output.messages.size)
        db.memory().setStarred(1, true, clock)
        ordinary()
        assertEquals(2, output.messages.size)

        event(3, at(yesterday, 15))
        ordinary()
        assertEquals(2, output.messages.size)
        val update = output.documentMessages.drop(2).single()
        assertNull(update.memory)
        assertTrue("$yesterday" in update.title && "新增 · E3" in update.body)
        assertFalse("测试事件1" in update.body)

        val tomorrow = date.plusDays(1)
        clock = at(tomorrow, 10)
        event(4, clock)
        ordinary()
        assertEquals(listOf("$tomorrow"), output.messages.drop(2).map { it.getString("date") })
        assertFalse(output.documentMessages.last().title.startsWith("更新"))
        runtime.run(1, rebuild = true).getOrThrow()
        assertEquals(listOf("$yesterday", "$date", "$tomorrow"), output.messages.drop(3).map { it.getString("date") })
    }

    @Test fun timedRollingWindowKeepsExportedDay() = fixture(PushKind.LocalFolder, rangeDays = 7) {
        channel = channel.copy(subscription = subscription.copy(legacyTiming = false))
        runtime.configure(channel, true)
        val edge = date.minusDays(6)
        event(1, at(edge, 10))
        runtime.run(1).getOrThrow()
        val before = output.files.getValue(MemoryFolder.dailyPath(edge))
        clock = at(date.plusDays(1), 10)
        event(2, clock)
        runtime.run(1).getOrThrow()
        assertEquals(before, output.files[MemoryFolder.dailyPath(edge)])
        assertTrue(output.files.containsKey(MemoryFolder.dailyPath(date.plusDays(1))))
    }

    @Test fun oversizedDayDoesNotBlockTheNextDayOrMarkFirstAsSent() = fixture(PushKind.Ima, rangeDays = 7) {
        channel = channel.copy(subscription = subscription.copy(legacyTiming = false))
        runtime.configure(channel, true)
        val yesterday = date.minusDays(1)
        event(1, at(yesterday, 10))
        event(2, clock)
        output.oversizeDate = yesterday.toString()
        assertTrue(runtime.run(1).isFailure)
        assertEquals(setOf(date.toString()), output.notes.keys)
        assertFalse(runtime.nextPush(channel)?.at == clock + 30_000)
        output.oversizeDate = null
        runtime.run(1).getOrThrow()
        assertEquals(listOf(date.toString(), yesterday.toString()), output.messages.map { it.getString("date") })
    }

    @Test fun changedRecordKindsDiscardTheUnsentImaBody() = fixture(PushKind.Ima) {
        channel = channel.copy(subscription = subscription.copy(legacyTiming = false))
        runtime.configure(channel, true)
        event(1, clock)
        output.failNext = true
        assertTrue(runtime.run(1).isFailure)
        channel = channel.copy(subscription = channel.subscription.copy(records = setOf(RecordKind.Todos)))
        runtime.configure(channel, true)
        assertFalse(runtime.preview(channel).toString().contains("测试事件1"))
        runtime.run(1).getOrThrow()
        assertTrue(output.notes.values.none { "测试事件1" in it })
    }

    @Test fun incrementalEmail() = incrementalMessages(PushKind.Email)
    @Test fun incrementalTelegram() = incrementalMessages(PushKind.Telegram)

    @Test fun upgradeSeedsHistoryWithAndWithoutReceipts() = fixture(PushKind.Email) {
        val yesterday = date.minusDays(1)
        event(1, at(yesterday, 10))
        ordinary() // 昨天有真实回执。
        val state = PushSyncState(File(directory, "1.json"), indexed = true, partial = true)
        state.loadDays(setOf(yesterday))
        state.files.put(MemoryFolder.dailyPath(yesterday), JSONObject().put("sourceHash", sha256("旧版回执")))
        state.save()
        event(2, clock) // 今天已有内容，旧版状态无法证明它送达。
        val legacy = JSONObject().put("id", 1).put("kind", kind.name).put("name", "旧通道").put("enabled", true)
            .put("format", PushFormat.Markdown.name).put("topics", JSONArray(listOf(PushTopic.DailyMemory.name)))
            .put("subscription", Subscriptions.json(subscription)).put("values", JSONObject()).put("secrets", JSONObject())
        prefs.edit().putString("channels", JSONArray().put(legacy).toString()).commit()
        fun openChannels() = AndroidPushChannels(prefs, context.getSharedPreferences("277-outbox", 0), object : PushSecrets {
            override fun read(ref: String) = ""
            override fun write(ref: String, value: String) = Unit
            override fun remove(ref: String) = Unit
        }, PushTransport(), {}, stateDirectory = directory)
        channel = openChannels().channels.value.single()
        assertTrue(channel.subscription.incremental)
        assertTrue(prefs.contains(messageBaselineKey(1)))
        prefs.edit().putLong(messageBaselineKey(1), clock).commit()
        runtime.initializeMessageDocuments(1)
        assertFalse(prefs.contains(messageBaselineKey(1)))
        channel = openChannels().channels.value.single()
        ordinary()
        assertEquals(1, output.messages.size)
        assertFalse(prefs.contains(messageBaselineKey(1)))

        event(3, at(date, 14))
        ordinary()
        assertEquals(1, output.messages.size)
        val update = output.documentMessages.drop(1).single()
        assertTrue("$date" in update.title && "新增 · E3" in update.body)
        assertFalse("测试事件2" in update.body)
    }

    @Test fun oneDaySendsOnlyYesterdayIncludingAfterMidnight() = fixture(PushKind.Telegram, rangeDays = 1, incremental = true) {
        val yesterday = date.minusDays(1)
        event(1, at(yesterday.minusDays(1), 10))
        event(2, at(yesterday, 10))
        event(3, clock)
        ordinary()
        assertEquals(listOf("$yesterday"), output.messages.map { it.getString("date") })
        assertFalse(runtime.retryDocument(channel.id, date))

        clock = at(date.plusDays(1), 9)
        event(4, clock)
        ordinary()
        assertEquals(listOf("$yesterday", "$date"), output.messages.map { it.getString("date") })
        channel = channel.copy(subscription = channel.subscription.copy(incremental = false))
        ordinary()
        assertEquals(listOf("$yesterday", "$date", "$date"), output.messages.map { it.getString("date") })
    }

    @Test fun partialFailureAndEmptyDateKeepOtherReceipts() = fixture(PushKind.Email, incremental = true) {
        val empty = date.minusDays(2)
        val yesterday = date.minusDays(1)
        event(1, at(empty, 10), media = true)
        event(2, at(yesterday, 10))
        event(3, clock)
        output.failDate = date
        assertTrue(runtime.run(1, manual = false).isFailure)
        assertEquals(listOf("$yesterday"), output.messages.map { it.getString("date") })
        output.failDate = null
        ordinary()
        assertEquals(listOf("$yesterday", "$date"), output.messages.map { it.getString("date") })

        event(4, at(empty, 12))
        ordinary()
        assertEquals(listOf("$yesterday", "$date", "$empty"), output.messages.map { it.getString("date") })
    }
    private fun timeline(kind: PushKind) = fixture(kind) {
        finalizeDay() // 已有上一轮定稿水位
        event(1, clock)
        ordinary()
        document(setOf(1))
        clock = at(date, 17)
        event(2, clock)
        ordinary()
        document(setOf(1, 2))
        event(3, at(date, 21))
        event(4, at(date, 22), media = true)
        val expected = db.push().archivedEvents(at(date, 0), at(date.plusDays(1), 0)).filter { it.scene != "媒体" }.map { it.id }.toSet()
        assertEquals(setOf(1L, 2L, 3L), expected)
        clock = at(date.plusDays(1), 4)
        val fullReads = runtime.publicationDates
        runtime.publicationDates = { _, _, _ -> error("定稿不应枚举全部日期") }
        finalizeDay()
        runtime.publicationDates = fullReads
        when (kind) {
            PushKind.Webhook -> {
                val thread = output.messages.last { it.optString("type") == "day_context" && it.getString("date") == date.toString() }
                val entries = thread.getJSONArray("entries").objects().filter { it.optString("kind") == "Event" }
                assertEquals(expected, entries.flatMap { it.getJSONArray("eventIds").strings().map(String::toLong) }.toSet())
            }
            PushKind.Notion, PushKind.LocalFolder, PushKind.MarkdownFolder -> document(expected, finalized = true)
            else -> Unit
        }
        clock = at(date.plusDays(1), 8)
        ordinary()
        document(expected)
    }

    @Test fun email() = timeline(PushKind.Email)
    @Test fun notion() = timeline(PushKind.Notion)
    @Test fun ima() = timeline(PushKind.Ima)
    @Test fun cloudFolder() = timeline(PushKind.MarkdownFolder)
    @Test fun localFolder() = timeline(PushKind.LocalFolder)
    @Test fun webhook() = timeline(PushKind.Webhook)

    @Test fun morningIncludesYesterdaysFirstLateEvent() = fixture(PushKind.Email) {
        ordinary()
        assertTrue(output.messages.isEmpty())
        clock = at(date.plusDays(1), 8)
        event(1, at(date, 23))
        ordinary()
        document(setOf(1))
    }

    @Test fun emptyDiscoverySnapshotCannotEmptyTheDocument() = fixture(PushKind.Email) {
        event(1, clock)
        db.review().save(ReviewEntity(1, "daily", date.toString(), date.toString(), "合成回顾", "[]", clock, "test"))
        runtime.publicationDates = { _, _, _ -> setOf(date) }
        ordinary()
        document(setOf(1))
    }

    @Test fun replayUsesIntactPacketAndRebuildsStaleOrDamagedDate() = fixture(PushKind.Email, rangeDays = null) {
        val old = date.minusYears(1)
        event(1, at(old, 10))
        val read = runtime.archiveSource
        val reads = mutableListOf<LocalDate>()
        runtime.archiveSource = { d, lines, manual, zones -> reads += d; read(d, lines, manual, zones) }

        ordinary()
        val original = output.messages.single().toString()
        reads.clear()
        ordinary()
        assertEquals(original, output.messages.last().toString())
        assertFalse(old in reads)
        SQLiteDatabase.openDatabase(File(directory, "1.receipts").path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("UPDATE day_delivery SET packet='{}' WHERE day=?", arrayOf(old.toString()))
        }
        ordinary()
        assertTrue(old in reads)
        assertEquals(original, output.messages.last().toString())
        event(2, at(old, 15))
        ordinary()
        val last = output.messages.last()
        assertEquals(listOf(1L, 2L), last.getJSONObject("data").getJSONArray("events").objects().map { it.getLong("id") })
        for (id in 1..2) assertTrue(last.getString("markdown").contains("### E$id ·"))
    }

    @Test fun repeatedCalendarDateAfterTravelUsesSubscriptionAndEventTimeZone() = fixture(PushKind.Email) {
        val start = date.atStartOfDay(ZoneId.of("UTC")).toInstant().toEpochMilli()
        val hour = 3_600_000L
        val zones = app.resound.platform.ZoneHistory(listOf(
            app.resound.platform.ZoneChange(0, "UTC"),
            app.resound.platform.ZoneChange(start + 26 * hour, "America/Los_Angeles")), "America/Los_Angeles")
        for ((id, h) in listOf(1L to 10, 2L to 25, 3L to 27, 4L to 28, 5L to 29)) {
            val t = start + h * hour
            db.memory().insertEvent(MemoryEventEntity(id, t, t + 1000, if (id == 5L) "媒体" else "工作", "测试$id",
                "合成", "[]", "[]", null, null, null, false, false, t, "test", starred = id != 4L))
        }
        val starred = subscription.copy(records = setOf(RecordKind.Starred))
        val doc = PublishedDays(starred, date.plusDays(2), zones, zone) { d -> runtime.archiveSource(d, false, false, zones) }.load(date)!!
        assertEquals(setOf(1L, 3L), doc.payload(clock).getJSONObject("data").getJSONArray("events").objects().map { it.getLong("id") }.toSet())
        assertEquals(setOf(1L, 3L), Regex("""(?m)^### E([0-9]+) · """).findAll(doc.markdown).map { it.groupValues[1].toLong() }.toSet())
    }

    @Test fun eachTriggerPublishesExactlyTheEventsOfEachDate() {
        for (kind in listOf(PushKind.Email, PushKind.Notion, PushKind.Ima, PushKind.LocalFolder, PushKind.MarkdownFolder, PushKind.Webhook)) {
            clock = at(date, 8)
            fixture(kind, rangeDays = null, reminders = true) {
                var nextId = 1L
                suspend fun verify(stage: String, action: suspend () -> Unit) {
                    output.messages.clear()
                    output.written.clear()
                    action()
                    suspend fun expected(d: LocalDate) = db.memory().dayEvents(at(d, 0), at(d.plusDays(1), 0))
                        .filter { it.scene != "媒体" }.map { it.id }.toSet()
                    fun ids(text: String) = Regex("""(?m)^### E([0-9]+) · """).findAll(text).map { it.groupValues[1].toLong() }.toSet()
                    for ((path, body) in output.written) if (path.startsWith("daily/")) {
                        val d = LocalDate.parse(path.substringAfterLast('/').take(10))
                        assertEquals("$kind $stage $d", expected(d), ids(body))
                    }
                    for (payload in output.messages) {
                        val d = LocalDate.parse(payload.getString("date"))
                        when (payload.getString("type")) {
                            "daily_memory" -> {
                                val want = expected(d)
                                assertEquals("$kind $stage markdown $d", want, ids(payload.getString("markdown")))
                                assertEquals("$kind $stage JSON $d", want, payload.getJSONObject("data").getJSONArray("events").objects().map { it.getLong("id") }.toSet())
                            }
                            "day_context" -> assertEquals("$kind $stage thread $d", expected(d), payload.getJSONArray("entries").objects()
                                .filter { it.getString("kind") == "Event" }.flatMap { it.getJSONArray("eventIds").strings() }.map(String::toLong).toSet())
                        }
                    }
                    assertFalse(PushDiagnostics.dump(prefs).contains("缺少事件"))
                }
                val tomorrow = date.plusDays(1)
                for ((phase, moment) in listOf("白天" to at(date, 9), "下午" to at(date, 17), "跨日" to at(tomorrow, 0),
                        "定稿" to at(tomorrow, 4), "早上" to at(tomorrow, 8), "迟到入库" to at(tomorrow, 9))) {
                    clock = moment
                    val eventAt = if (phase == "迟到入库") at(date, 22) else clock
                    event(nextId++, eventAt)
                    event(nextId++, eventAt, media = true)
                    verify("$phase 普通", ::ordinary)
                    verify("$phase 定稿", ::finalizeDay)
                    verify("$phase 局部定稿", ::finalizeDay)
                    verify("$phase 手动") { runtime.run(1).getOrThrow() }
                    verify("$phase 重建") { runtime.run(1, rebuild = true).getOrThrow() }
                    val todo = MemoryItemEntity(nextId++, null, "待办", null, "合成提醒$nextId", null, clock, null, null, "Accepted", clock)
                    val reminder = PushSnapshot(items = listOf(todo))
                    runtime.reminderSource = { reminder }
                    runtime.reminderSchedule(channel, reminder)
                    val reminderCount = output.reminders.size
                    verify("$phase 提醒") { runtime.run(1, manual = false).getOrThrow() }
                    when (kind) {
                        PushKind.MarkdownFolder, PushKind.LocalFolder -> assertTrue(output.written.any { (path, text) ->
                            path == MemoryFolder.dailyPath(day(clock, zone)) && todo.content in text })
                        PushKind.Notion -> assertTrue(output.messages.any { todo.content in it.optString("markdown") })
                        else -> assertTrue(output.reminders.size > reminderCount)
                    }
                    event(nextId++, eventAt)
                    output.failNext = true
                    assertTrue("$kind $phase 未触发发送失败", runtime.run(1, rebuild = true).isFailure)
                    verify("$phase 失败补发") { runtime.run(1, rebuild = true).getOrThrow() }
                    verify("$phase 重发", ::ordinary)
                }
            }
        }
    }
}
