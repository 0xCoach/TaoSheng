package app.resound.push

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import app.resound.data.CaptureDatabase
import app.resound.data.MemoryEventEntity
import app.resound.data.ReviewEntity
import app.resound.data.SegmentEntity
import app.resound.data.TranscriptLineEntity
import app.resound.data.open
import app.resound.data.writeSql
import app.resound.platform.HistoricalZones
import app.resound.platform.ZoneHistory
import kotlinx.coroutines.runBlocking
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
import java.net.SocketTimeoutException
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class IncrementalPush288Test {
    @get:Rule val temp = TemporaryFolder()
    private val today = LocalDate.of(2026, 11, 19)
    private val zone = ZoneOffset.UTC
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private fun at(date: LocalDate, hour: Int = 12) = date.atTime(hour, 0).toInstant(zone).toEpochMilli()

    private class Receiver : SubscriptionDelivery, FolderStorage {
        val files = linkedMapOf<String, String>()
        val deleted = mutableListOf<String>()
        val sent = mutableListOf<PushMessage>()
        val documents = linkedMapOf<String, String>()
        var failDate: LocalDate? = null
        var failPart: String? = null
        val uploads = mutableListOf<String>()
        var beforeSync: () -> Unit = {}

        override fun syncFolder(values: Map<String, String>, state: PushSyncState, files: Map<String, String>, category: Boolean,
                                now: Long, limit: Int, deleteWithin: Set<String>?): SyncBatch {
            beforeSync()
            return FolderSync(this, state).run(files, category, now, limit, deleteWithin)
        }
        override fun directories(path: String) = Unit
        override fun delete(path: String) { deleted.add(path); files.remove(path) }
        override fun put(path: String, content: String, state: PushSyncState) { uploads.add(path); files[path] = content }
        override fun deleteNotionDay(values: Map<String, String>, date: String) { documents.remove(date) }
        override suspend fun send(kind: PushKind, format: PushFormat, values: Map<String, String>, message: PushMessage): Result<Unit> {
            val payload = message.memory ?: run {
                if (failPart?.let { it in message.title } == true) return Result.failure(SocketTimeoutException())
                sent.add(message)
                return Result.success(Unit)
            }
            val date = payload.optString("date")
            if (date == failDate?.toString()) return Result.failure(SocketTimeoutException("合成传输内容"))
            sent.add(message)
            if (payload.optString("type") == "daily_memory") {
                documents[date] = if (kind == PushKind.Ima && date in documents) documents.getValue(date) + payload.optString("imaAppend")
                    else payload.getString("markdown")
                if (kind == PushKind.Ima) payload.put("imaNoteId", date)
            }
            return Result.success(Unit)
        }
    }

    private inner class Fixture(
        val db: CaptureDatabase, kind: PushKind, subscription: PushSubscription, val receiver: Receiver = Receiver(),
    ) {
        val prefs = context.getSharedPreferences(UUID.randomUUID().toString(), 0)
        val directory = temp.newFolder()
        val stateFile = File(directory, "1.json")
        var clock = at(today)
        var channel = PushChannel(1, kind, "模拟通道", true, emptySet(), PushFormat.Markdown, "", subscription = subscription)
        var values = mapOf("url" to "https://example.test/dav/", "to" to "first@example.test")
        var catalogReads = 0
        var error: String? = null
        val runtime = buildRuntime()

        fun buildRuntime() = SubscriptionRuntime(prefs, directory, { channel }, { channel to values }, receiver,
            { _, _, _ -> }, { _, _, result -> error = result.exceptionOrNull()?.message }, { clock }, { zone }).apply {
            attachPublicationSources(db) { at(day(clock, zone), 0) }
            val dates = publicationDates
            publicationDates = { from, through, sub -> catalogReads++; dates(from, through, sub) }
        }

        fun state() = PushSyncState(stateFile, indexed = true)
        fun due(vararg keys: String) {
            prefs.edit().putString("subscription-1", JSONObject().apply { keys.forEach { put(it, clock) } }.toString()).commit()
        }

        suspend fun push(manual: Boolean = false) = runtime.run(1, manual = manual).getOrThrow()

        suspend fun event(id: Long, date: LocalDate, title: String = "合成事件$id", starred: Boolean = false) {
            val start = at(date, 10)
            db.memory().insertEvent(MemoryEventEntity(id, start, start + 1000, "工作", title, "合成摘要", "[]", "[]",
                null, null, null, false, false, start, "test", starred = starred))
        }

        suspend fun review(brief: String) = db.review().save(ReviewEntity(1, "daily", "$today", "$today", brief, "[]", clock, "test"))

        suspend fun line(id: Long, date: LocalDate, body: String) {
            val start = at(date, 10)
            db.capture().segment(SegmentEntity(id, start, start + 1000, "mic", "synthetic-$id", 4, "Done"))
            db.transcribe().insertLines(listOf(TranscriptLineEntity(id, id, start, start + 500, body, null)))
        }

        suspend fun fullReference(): Receiver = Fixture(db, channel.kind, channel.subscription.copy(incremental = false)).let { full ->
            full.clock = clock
            full.push(manual = true)
            repeat(4) {
                if (!JSONObject(full.prefs.getString("subscription-1", "{}").orEmpty()).has("batchAt")) return@let full.receiver
                full.push()
            }
            assertFalse(JSONObject(full.prefs.getString("subscription-1", "{}").orEmpty()).has("batchAt"))
            full.receiver
        }
    }

    private val subscription = PushSubscription(records = setOf(RecordKind.Timeline), layout = FolderLayout.ByDay,
        backfillDays = null, fullCheckAt = null)

    private fun scenario(kind: PushKind, sub: PushSubscription = subscription, block: suspend Fixture.() -> Unit) = runBlocking {
        val db = CaptureDatabase.open(context, temp.newFolder().resolve("capture.db").path)
        val history = HistoricalZones.history
        try {
            HistoricalZones.history = { ZoneHistory(emptyList(), "UTC") }
            Fixture(db, kind, sub).block()
        } finally {
            HistoricalZones.history = history
            db.close()
        }
    }

    private fun normalized(files: Map<String, String>) = files.mapValues { (_, body) ->
        body.replace(Regex("(?m)^更新: \"[^\"]*\"$"), "更新: \"时间\"")
    }

    private val timed = PushSubscription(summaries = false, records = setOf(RecordKind.Timeline), lines = LinesMode.All,
        backfillDays = null, fullCheckAt = null, legacyTiming = false)
    private val timedKinds = listOf(PushKind.MarkdownFolder, PushKind.Email, PushKind.Notion, PushKind.Webhook)
    private val linesOnChange = timed.copy(records = emptySet(), layout = FolderLayout.ByDay,
        linesTiming = PushTiming.OnChange(5), fullCheckAt = 22 * 60)

    private suspend fun Fixture.firstLinesPush(days: Int) {
        repeat(days) { offset -> line(offset + 1L, today.minusDays(offset.toLong()), "历史原话 $offset") }
        runtime.configure(channel, true)
        assertEquals(NextPush(clock, setOf(PushContent.Lines)), runtime.nextPush(channel))
        assertFalse(runtime.scheduled(channel.id))
        // 首批包含使用说明，19 天原话加上它正好写满 20 个文件。
        assertEquals(20, receiver.files.size)
    }

    @Test fun markingAnOlderRecordingUpdatesOnlyItsTranscriptAndUndoRestoresIt() =
        scenario(PushKind.MarkdownFolder, linesOnChange) {
            firstLinesPush(19)
            val old = today.minusDays(12)
            val path = MemoryFolder.transcriptPath(old)
            val original = receiver.files.getValue(path)
            val repo = app.resound.marks.MarkRepository(db, { clock }, { app.resound.marks.MarkRange() }) { _, _ -> error("unexpected topic") }
            suspend fun sync() {
                receiver.uploads.clear()
                runtime.changed(channel, contents = setOf(PushContent.Lines))
                clock += 5 * 60_000
                assertFalse(runtime.scheduled(channel.id))
                assertEquals(listOf(path), receiver.uploads.filter { it.endsWith("_transcript.md") })
            }
            val mark = repo.atAudio(at(old, 10) + 200, 13)
            sync()
            assertTrue("📍标记 M${mark.id} " in receiver.files.getValue(path))
            repo.undo(mark.id)
            sync()
            assertEquals(normalized(mapOf(path to original)), normalized(mapOf(path to receiver.files.getValue(path))))
        }

    @Test fun folderResumesSplitPacketFromBeforePaging() = scenario(PushKind.MarkdownFolder, linesOnChange) {
        val path = MemoryFolder.transcriptPath(today)
        val packet = TimedPacket()
        packet.json.put("started", clock).put("due", JSONObject())
            .put("selected", org.json.JSONArray(listOf("Lines")))
        packet.files.put(path, "已冻结的原话")
        packet.deletePaths.put(path)
        packet.days.put(today.toString(), JSONObject().put("Lines", JSONObject().put("body", "已冻结的原话")))
        val stored = state()
        stored.json.put("timedPending", packet.json)
        stored.save()
        due("batchAt")
        buildRuntime().run(1, manual = false).getOrThrow()
        assertEquals("已冻结的原话", receiver.files[path])
        val complete = state()
        assertFalse(complete.json.has("timedPending"))
        assertEquals("已冻结的原话", complete.timedDays.getJSONObject(today.toString()).getJSONObject("Lines").getString("body"))
    }

    @Test fun singleBatchSchedulesNewLinesAtTheChangeInterval() = scenario(PushKind.LocalFolder, linesOnChange) {
        val started = clock
        firstLinesPush(days = 19)
        assertEquals(NextPush(at(today, 22), setOf(PushContent.Lines)), runtime.nextPush(channel))

        clock = started + 10_000
        line(100, today, "单批完成后的新原话")
        runtime.changed(channel, contents = setOf(PushContent.Lines))

        clock = started + 5 * 60_000
        assertEquals(NextPush(clock, setOf(PushContent.Lines)), runtime.nextPush(channel))
        assertFalse(runtime.scheduled(channel.id))
        assertTrue("单批完成后的新原话" in receiver.files.getValue(MemoryFolder.transcriptPath(today)))
    }

    @Test fun batchWithoutNewLinesLeavesOnlyTheDailyCheck() = scenario(PushKind.LocalFolder, linesOnChange) {
        val started = clock
        firstLinesPush(days = 20)
        clock = started + 30_000
        assertEquals(NextPush(clock, setOf(PushContent.Lines)), runtime.nextPush(channel))
        assertFalse(runtime.scheduled(channel.id))
        assertEquals(21, receiver.files.size)
        assertEquals(NextPush(at(today, 22), setOf(PushContent.Lines)), runtime.nextPush(channel))
    }

    @Test fun linesAddedBetweenBatchesKeepTheirNextPush() = scenario(PushKind.LocalFolder, linesOnChange) {
        val started = clock
        firstLinesPush(days = 20)
        assertEquals(NextPush(started + 30_000, setOf(PushContent.Lines)), runtime.nextPush(channel))

        clock += 10_000
        val newLine = "两批之间新增的原话"
        val path = MemoryFolder.transcriptPath(today)
        line(100, today, newLine)
        runtime.changed(channel, contents = setOf(PushContent.Lines))

        clock += 20_000
        assertFalse(runtime.scheduled(channel.id))
        assertEquals(21, receiver.files.size)
        assertFalse(newLine in receiver.files.getValue(path))
        assertEquals(NextPush(started + 5 * 60_000, setOf(PushContent.Lines)), runtime.nextPush(channel))

        clock = started + 5 * 60_000
        assertFalse(runtime.scheduled(channel.id))
        assertTrue(newLine in receiver.files.getValue(path))
    }

    private fun Fixture.save(subscription: PushSubscription) {
        channel = channel.copy(subscription = subscription)
        runtime.configure(channel, true)
    }

    /** #111：自动的首批之后改成“只手动推”，余下的等用户点了才写 */
    @Test fun switchingToManualStopsTheAutomaticContinuation() = scenario(PushKind.LocalFolder, linesOnChange) {
        val started = clock
        firstLinesPush(days = 21)
        clock += 10_000
        save(linesOnChange.copy(linesTiming = PushTiming.Manual, fullCheckAt = null))
        assertNull(runtime.nextPush(channel))

        clock = started + 30_000
        assertFalse(buildRuntime().scheduled(channel.id))
        // 旧任务没取消掉、直接执行也一样不写
        buildRuntime().run(channel.id, manual = false).getOrThrow()
        assertEquals(20, receiver.files.size)

        push(manual = true)
        assertEquals(22, receiver.files.size)
        assertNull(runtime.nextPush(channel))
    }

    /** 用户点过“现在推一次”的，后台接着写完 */
    @Test fun manualPushStillFinishesInTheBackground() = scenario(PushKind.LocalFolder,
        linesOnChange.copy(linesTiming = PushTiming.Manual, fullCheckAt = null)) {
        repeat(21) { line(it + 1L, today.minusDays(it.toLong()), "历史原话 $it") }
        runtime.configure(channel, true)
        assertNull(runtime.nextPush(channel))
        push(manual = true)
        assertEquals(20, receiver.files.size)
        runtime.configure(channel, true)
        clock += 30_000
        assertFalse(buildRuntime().scheduled(channel.id))
        assertEquals(22, receiver.files.size)
    }

    /** 同一批里只把原话改成手动：事件照常自动推完，原话停下 */
    @Test fun onlyTheManualContentLeavesTheBatch() = scenario(PushKind.LocalFolder, timed.copy(layout = FolderLayout.ByDay,
        recordsTiming = PushTiming.OnChange(5), linesTiming = PushTiming.OnChange(5))) {
        val started = clock
        repeat(21) { event(it + 1L, today.minusDays(it.toLong())); line(it + 1L, today.minusDays(it.toLong()), "历史原话 $it") }
        runtime.configure(channel, true)
        assertFalse(runtime.scheduled(channel.id))
        val lines = receiver.files.keys.filter { it.startsWith("transcripts/") }.toSet()
        clock += 10_000
        save(channel.subscription.copy(linesTiming = PushTiming.Manual))
        assertEquals(setOf(PushContent.Records), runtime.nextPush(channel)!!.contents)
        clock = started + 30_000
        repeat(4) { if (runtime.nextPush(channel) != null) { assertFalse(runtime.scheduled(channel.id)); clock += 30_000 } }
        assertEquals(lines, receiver.files.keys.filter { it.startsWith("transcripts/") }.toSet())
        repeat(21) { assertTrue(MemoryFolder.dailyPath(today.minusDays(it.toLong())) in receiver.files) }
    }

    /** 邮件发到一半失败后改成手动：自动重试停下，下次手动只补没发过的日期 */
    @Test fun manualPushAfterAStoppedMailBatchDoesNotRepeatSentDays() = scenario(PushKind.Email, timed.copy(
        recordsTiming = PushTiming.OnChange(5), lines = LinesMode.Off)) {
        val yesterday = today.minusDays(1)
        event(1, yesterday)
        event(2, today)
        runtime.configure(channel, true)
        receiver.failDate = today
        assertTrue(runtime.scheduled(channel.id))
        assertEquals(listOf("$yesterday"), receiver.sent.map { it.memory!!.getString("date") })
        receiver.failDate = null
        save(channel.subscription.copy(recordsTiming = PushTiming.Manual))
        clock += 60_000
        buildRuntime().run(channel.id, manual = false).getOrThrow()
        assertEquals(1, receiver.sent.size)
        push(manual = true)
        assertEquals(listOf("$yesterday", "$today"), receiver.sent.map { it.memory!!.getString("date") })
    }

    @Test fun yesterdayIsFinalAcrossRestartsAndNewDaysForEveryDocumentTransport() {
        for (kind in timedKinds) scenario(kind, timed.copy(
            recordsTiming = PushTiming.Yesterday(22 * 60), linesTiming = PushTiming.Yesterday(22 * 60),
            layout = FolderLayout.ByCategory, records = setOf(RecordKind.Timeline, RecordKind.Starred),
        )) {
            val yesterday = today.minusDays(1)
            event(1, yesterday, "昨日原稿", starred = true)
            line(1, yesterday, "昨日原话")
            event(2, today, "当天未定稿", starred = true)
            val reopened = buildRuntime()
            reopened.configure(channel, true)
            val next = reopened.nextPush(channel)!!
            assertEquals(NextPush(at(today, 22), setOf(PushContent.Records, PushContent.Lines)), next)
            val preview = reopened.preview(channel)
            assertTrue(preview.entries.isNotEmpty())
            assertTrue(receiver.files.isEmpty() && receiver.sent.isEmpty())
            reopened.run(1).getOrThrow()
            val originalFiles = receiver.files.toMap()
            val originalSent = receiver.sent.size
            if (kind == PushKind.MarkdownFolder) {
                assertTrue("昨日原稿" in receiver.files.getValue(MemoryFolder.dailyPath(yesterday)))
                assertFalse("当天未定稿" in receiver.files.getValue("starred-highlights.md"))
                assertTrue("昨日原话" in receiver.files.getValue(MemoryFolder.transcriptPath(yesterday)))
            } else {
                val body = receiver.documents.getValue(yesterday.toString())
                assertTrue("昨日原稿" in body && "昨日原话" in body)
                assertFalse("当天未定稿" in body)
            }
            db.writeSql("UPDATE memory_events SET title='迟到修订' WHERE id=1")
            clock = at(today, 22)
            buildRuntime().run(1).getOrThrow()
            assertEquals(originalFiles, receiver.files)
            assertEquals(originalSent, receiver.sent.size)
            clock = at(today.plusDays(1), 22)
            assertFalse(buildRuntime().scheduled(1))
            if (kind == PushKind.MarkdownFolder) {
                assertEquals(originalFiles[MemoryFolder.dailyPath(yesterday)], receiver.files[MemoryFolder.dailyPath(yesterday)])
                assertTrue("当天未定稿" in receiver.files.getValue("starred-highlights.md"))
                assertFalse("迟到修订" in receiver.files.getValue("starred-highlights.md"))
            } else assertTrue("当天未定稿" in receiver.documents.getValue(today.toString()))
        }
    }

    @Test fun todayAndOnChangeDoNotReleaseManualLines() {
        val timings = listOf(PushTiming.Today(listOf(13 * 60), setOf(today.dayOfWeek.value)), PushTiming.OnChange(30))
        for (kind in timedKinds) for (records in timings) {
            scenario(kind, timed.copy(recordsTiming = records, linesTiming = PushTiming.Manual)) {
                event(1, today)
                line(1, today, "仅手动原话")
                runtime.configure(channel, true)
                val scheduled = runtime.nextPush(channel)!!
                assertEquals(setOf(PushContent.Records), scheduled.contents)
                clock = scheduled.at
                assertFalse(runtime.scheduled(1))
                assertFalse(receiver.files.values.any { "仅手动原话" in it })
                assertFalse(receiver.sent.any { "仅手动原话" in it.memory.toString() })
                val preview = runtime.preview(channel)
                assertEquals(setOf(PushContent.Lines), preview.contents)
                runtime.run(1).getOrThrow()
                if (kind == PushKind.MarkdownFolder) assertTrue("仅手动原话" in receiver.files.getValue(MemoryFolder.transcriptPath(today)))
                else if (kind == PushKind.Email) assertTrue("仅手动原话" in receiver.sent.last().body)
                else assertTrue("仅手动原话" in receiver.sent.last().memory.toString())
                if (kind == PushKind.Notion) assertTrue("合成事件1" in receiver.documents.getValue(today.toString()))
            }
        }
    }

    @Test fun yesterdayRetryAfterMidnightKeepsTheFailedDeliveryDate() = scenario(PushKind.Email, timed.copy(
        recordsTiming = PushTiming.Yesterday(22 * 60), lines = LinesMode.Off,
    )) {
        val yesterday = today.minusDays(1)
        event(1, yesterday, "失败前的正文")
        event(2, today)
        runtime.configure(channel, true)
        receiver.failDate = yesterday
        clock = at(today, 22)
        assertTrue(runtime.scheduled(1))
        db.writeSql("UPDATE memory_events SET title='失败后的修订' WHERE id=1")
        receiver.failDate = null
        clock = at(today.plusDays(1), 1)
        assertFalse(buildRuntime().scheduled(1))
        assertTrue("失败前的正文" in receiver.documents.getValue(yesterday.toString()))
        assertFalse(receiver.documents.containsKey(today.toString()))
        buildRuntime().run(1).getOrThrow()
        assertEquals(listOf(yesterday.toString(), today.toString()), receiver.documents.keys.toList())
    }

    @Test fun aLateSummaryKeepsTheFinalDailyFileAndHonorsIndependentSwitches() = scenario(PushKind.MarkdownFolder,
        timed.copy(recordsTiming = PushTiming.Yesterday(22 * 60), lines = LinesMode.Off, dailyReview = true)) {
        event(1, today)
        clock = at(today.plusDays(1))
        runtime.run(1).getOrThrow()
        val path = MemoryFolder.dailyPath(today)
        val finalized = receiver.files.getValue(path)
        review("合成每日回顾")
        db.review().save(ReviewEntity(2, "weekly", "$today", "$today", "关闭的每周回顾", "[]", clock, "test"))
        runtime.changed(channel, summary = true)
        clock += 30 * 60_000
        assertFalse(runtime.scheduled(1))
        assertEquals(finalized, receiver.files.getValue(path))
        assertTrue(receiver.files.values.any { "合成每日回顾" in it })
        assertFalse(receiver.files.values.any { "关闭的每周回顾" in it })
    }

    private val withTodos = timed.copy(records = setOf(RecordKind.Timeline, RecordKind.Todos),
        lines = LinesMode.Off, layout = FolderLayout.ByDay)

    private suspend fun Fixture.oldTodoReceipts() {
        val created = today.minusDays(80)
        val completed = today.minusDays(43)
        event(1, created)
        event(2, completed)
        push(true)
        // 旧版核对时已把这项从创建日和完成日滤掉。保留当时的正文及指纹，去掉新格式标记。
        state().apply {
            json.remove("todoHistoryDate")
            for (date in listOf(created, completed)) {
                timedDays.optJSONObject("$date")?.optJSONObject("Records")?.remove("todoHistory")
                files.optJSONObject(MemoryFolder.dailyPath(date))?.remove("todoHistory")
            }
            save()
        }
        db.memory().insertItems(listOf(app.resound.data.MemoryItemEntity(1, null, "待办", null, "历史已完成",
            null, null, null, null, "Done", at(created), doneAt = at(completed))))
        receiver.sent.clear()
    }

    @Test fun upgradeBackfillsOnlyMissingTodosForBothMailModes334() {
        for (mode in MessageUpdate.entries) scenario(PushKind.Email, withTodos.copy(messageUpdate = mode)) {
            oldTodoReceipts()
            buildRuntime().run(1, manual = true).getOrThrow()
            assertTrue("$mode 不应重发", receiver.sent.isEmpty())
            for (date in listOf(today.minusDays(80), today.minusDays(43))) {
                val records = state().timedDays.getJSONObject("$date").getJSONObject("Records").getJSONObject("records")
                assertTrue(records.has("item:1"))
            }
            db.writeSql("UPDATE memory_events SET title='真实修改' WHERE id=1")
            push(true)
            val message = receiver.sent.single()
            if (mode == MessageUpdate.OnlyChanges) {
                assertNull(message.memory)
                assertTrue("修改 · E1" in message.body && "真实修改" in message.body && "历史已完成" !in message.body)
            } else {
                assertTrue("真实修改" in message.memory!!.getString("markdown"))
            }
        }
    }

    @Test fun upgradeFromLegacyMailHashesUsesSameTodoHistory334() {
        for (mode in MessageUpdate.entries) scenario(PushKind.Email, withTodos.copy(legacyTiming = true,
            incremental = mode == MessageUpdate.OnlyChanges, messageUpdate = mode)) {
            oldTodoReceipts()
            state().apply {
                timedDays.remove("${today.minusDays(80)}")
                val date = today.minusDays(43)
                val sent = timedDays.remove("$date") as JSONObject
                val path = MemoryFolder.dailyPath(date)
                val records = sent.getJSONObject("Records").getJSONObject("records")
                files.put(path, JSONObject().put("sourceHash", sha256(templates.getString(path) + canonical(records))))
                save()
            }
            push(true)
            assertTrue(receiver.sent.isEmpty())
            save(channel.subscription.copy(legacyTiming = false))
            db.writeSql("UPDATE memory_events SET title='迁移后编辑' WHERE id=2")
            push(true)
            val message = receiver.sent.single()
            if (mode == MessageUpdate.OnlyChanges)
                assertTrue("迁移后编辑" in message.body && "历史已完成" !in message.body)
            else assertTrue("迁移后编辑" in message.memory!!.getString("markdown"))
        }
    }

    @Test fun upgradeKeepsSimultaneousEventEditAndLaterTodoChanges334() =
        scenario(PushKind.Telegram, withTodos) {
            oldTodoReceipts()
            db.writeSql("UPDATE memory_events SET title='同时改动' WHERE id=2")
            push(true)
            val update = receiver.sent.single()
            assertTrue("同时改动" in update.body && "历史已完成" !in update.body)
            db.writeSql("UPDATE memory_items SET content='修改旧待办' WHERE id=1")
            buildRuntime().run(1).getOrThrow()
            assertTrue(receiver.sent.drop(1).any { "修改 · I1" in it.body && "修改旧待办" in it.body })
        }

    @Test fun upgradeDoesNotUploadUnchangedHistory334() {
        for (kind in listOf(PushKind.MarkdownFolder, PushKind.Notion)) for (legacy in listOf(false, true)) {
            scenario(kind, withTodos.copy(legacyTiming = legacy)) {
                oldTodoReceipts()
                receiver.files.clear()
                buildRuntime().run(1).getOrThrow()
                assertTrue("$kind 旧排程=$legacy", receiver.sent.isEmpty() && receiver.files.keys.none { it.startsWith("daily/") })
                db.writeSql("UPDATE memory_events SET title='触发更新' WHERE id=1")
                push(true)
                val date = today.minusDays(80)
                val doc = if (kind == PushKind.Notion) receiver.sent.single().memory!!.getString("markdown")
                    else receiver.files.getValue(MemoryFolder.dailyPath(date))
                assertTrue("触发更新" in doc && "历史已完成" in doc)
            }
        }
    }

    @Test fun completedTodoStaysInEveryDayAndLeavesOnlyTheRollingList334() =
        scenario(PushKind.LocalFolder, timed.copy(records = setOf(RecordKind.Todos), lines = LinesMode.Off)) {
            val created = today.minusDays(12)
            val due = today.minusDays(3)
            db.memory().insertItems(listOf(app.resound.data.MemoryItemEntity(1, null, "待办", null, "合成待办",
                null, at(due), null, null, "Done", at(created), doneAt = at(today))))
            val zones = HistoricalZones.history()
            suspend fun documents(reference: LocalDate): List<String> {
                val days = PublishedDays(channel.subscription, reference, zones, zone) {
                    runtime.archiveSource(it, false, true, zones)
                }
                return listOf(created, due, today).map { days.load(it)!!.body }
            }
            val before = documents(today)
            assertTrue(before.all { "合成待办" in it })
            assertEquals(before, documents(today.plusDays(40)))
            push(true)
            val daily = receiver.files.filterKeys { it.startsWith("daily/") }
            assertEquals(3, daily.size)
            assertTrue("合成待办" in receiver.files.getValue("todos-and-appointments.md"))
            clock = at(today.plusDays(40))
            push(true)
            assertEquals(daily, receiver.files.filterKeys { it.startsWith("daily/") })
            assertFalse("合成待办" in receiver.files.getValue("todos-and-appointments.md"))
        }

    @Test fun rollingCategoryDoesNotReadCreationDayAgain334() =
        scenario(PushKind.MarkdownFolder, subscription.copy(layout = FolderLayout.ByCategory, records = setOf(RecordKind.Todos))) {
            val created = today.minusDays(86)
            val completed = today.minusDays(29)
            db.memory().insertItems(listOf(app.resound.data.MemoryItemEntity(1, null, "待办", null, "旧待办",
                null, null, null, null, "Done", at(created), doneAt = at(completed))))
            push()
            val path = "todos-and-appointments.md"
            assertTrue("旧待办" in receiver.files.getValue(path))
            val original = runtime.archiveSource
            runtime.archiveSource = { date, lines, manual, history ->
                assertNotEquals(created, date)
                original(date, lines, manual, history)
            }
            clock = at(today.plusDays(1))
            push()
            assertFalse("旧待办" in receiver.files.getValue(path))
            assertTrue("旧待办" in receiver.files.getValue(MemoryFolder.dailyPath(created)))
        }

    @Test fun mailSendsOnlyNewEventsAfterOrganizingExistingLines334() = scenario(PushKind.Email, timed) {
        line(1, today, "不应再发的原话")
        event(1, today, "不变的事件")
        push(true)
        val mail = values + ("account" to "sender@example.test")
        assertTrue("attachment" in SmtpSender.mime(mail, channel.format, receiver.sent.single()))
        event(2, today)
        event(3, today)
        db.writeSql("UPDATE transcript_lines SET eventId=2 WHERE id=1")
        push(true)
        val update = receiver.sent.drop(1).single()
        assertTrue("$today" in update.title)
        assertEquals(2, update.body.lines().count { it.startsWith("- 新增") })
        assertTrue("合成事件2" in update.body && "合成事件3" in update.body)
        assertFalse("不应再发的原话" in update.body || "不变的事件" in update.body)
        assertNull(update.memory)
        assertFalse("attachment" in SmtpSender.mime(mail, channel.format, update))
        buildRuntime().run(1).getOrThrow()
        assertEquals(2, receiver.sent.size)
    }

    @Test fun telegramReportsChangedEventsAndOnlyNewLines334() = scenario(PushKind.Telegram, timed) {
        event(1, today)
        event(2, today)
        line(1, today, "历史原话")
        push(true)
        db.writeSql("UPDATE memory_events SET title='新标题' WHERE id=1")
        db.writeSql("UPDATE memory_events SET deleted=1 WHERE id=2")
        line(2, today, "第二句")
        push(true)
        val update = receiver.sent.drop(1).single()
        assertNull(update.memory)
        assertTrue("修改 · E1" in update.body && "新标题" in update.body && "删除 · E2" in update.body)
        assertTrue("新增 · L2" in update.body && "第二句" in update.body && "历史原话" !in update.body)
        db.writeSql("UPDATE memory_events SET deleted=1 WHERE id=1")
        push(true)
        assertTrue("删除 · E1" in receiver.sent.last().body)
    }

    @Test fun telegramResumesLongChangeListWithoutTruncation334() = scenario(PushKind.Telegram, timed) {
        event(1, today)
        push(true)
        val text = "新原话🎙".repeat(1000)
        line(1, today, text)
        receiver.failPart = "（2/"
        assertTrue(runtime.run(1).isFailure)
        receiver.failPart = null
        buildRuntime().run(1).getOrThrow()
        val parts = receiver.sent.drop(1)
        assertEquals(2, parts.size)
        assertTrue(parts.all { it.memory == null && it.body.length + it.title.length < 4000 })
        assertTrue(text in parts.joinToString("") { it.body })
    }

    @Test fun hashOnlyMailReceiptsSurviveMigrationAndTimingEdit334() {
        for (edit in listOf(false, true)) scenario(PushKind.Email, subscription) {
            val old = today.minusDays(6)
            event(1, old)
            push(true)
            state().apply {
                timedDays.remove("$old")
                templates.remove(MemoryFolder.dailyPath(old))
                save()
            }
            val migrated = timed.copy(lines = LinesMode.Off, migratedYesterday = edit)
            val chosen = if (edit) migrated.copy(recordsTiming = PushTiming.Manual).fromEditor(migrated) else migrated
            assertFalse(chosen.migratedYesterday)
            save(Subscriptions.read(Subscriptions.json(chosen), PushKind.Email))
            buildRuntime().run(1).getOrThrow()
            assertEquals(1, receiver.sent.size)
            event(2, old)
            push(true)
            assertTrue("新增 · E2" in receiver.sent.drop(1).single().body)
        }
    }

    @Test fun legacyTemplatesKeepAdditionsMadeBeforeFirstCheck334() = scenario(PushKind.Email,
        subscription.copy(lines = LinesMode.All)) {
        event(1, today)
        line(1, today, "原稿")
        push(true)
        state().apply { timedDays.remove("$today"); save() }
        save(timed)
        event(2, today)
        line(2, today, "补充")
        push(true)
        val update = receiver.sent.drop(1).single()
        assertNull(update.memory)
        assertTrue("新增 · E2" in update.body && "补充" in update.body)
        assertFalse("合成事件1" in update.body || "原稿" in update.body)
    }

    @Test fun manualMailSkipsDirectReviewAndCardButFindsAnotherCard334() =
        scenario(PushKind.Email, timed.copy(dailyReview = true, skillCards = true)) {
            channel = channel.copy(topics = Subscriptions.topics(channel.subscription))
            review("已经推过的回顾")
            val review = app.resound.review.DailyReview(kotlinx.datetime.LocalDate.parse("$today"), "已经推过的回顾", emptyList(), clock)
            val card = app.resound.skills.SkillCardRow(1, "test", 1, "技能", "", today.toEpochDay(), "day",
                clock, null, "第一张卡", "摘要", "[]", "{}", "[]", clock, false)
            db.skills().save(card)
            runtime.sendSummary(1, PushMessage("回顾", review.brief, PushTopic.DailyReview, null, clock, review)).getOrThrow()
            runtime.sendSummary(1, PushMessage("卡片", card.title, PushTopic.SkillCard, "resound://card?open=card&id=1", clock)).getOrThrow()
            assertEquals(2, receiver.sent.size)
            clock = at(today.plusDays(4))
            buildRuntime().run(1).getOrThrow()
            assertEquals(2, receiver.sent.size)
            db.skills().save(card.copy(id = 2, title = "第二张卡"))
            push(true)
            val update = receiver.sent.drop(2).single()
            assertTrue("第二张卡" in update.body && "第一张卡" !in update.body && review.brief !in update.body)
            db.review().save(ReviewEntity(1, "daily", "$today", "$today", review.brief,
                """[{"title":"进展","lines":["更新后的内容"]}]""", clock, "test"))
            push(true)
            assertTrue("更新后的内容" in receiver.sent.drop(3).single().body)
        }

    @Test fun wholeDayStillIncludesUnchangedTranscript334() =
        scenario(PushKind.Email, timed.copy(messageUpdate = MessageUpdate.WholeDay)) {
            line(1, today, "原有原话")
            push(true)
            event(1, today)
            push(true)
            val markdown = receiver.sent.drop(1).single().memory!!.getString("markdown")
            assertTrue("原有原话" in markdown && "合成事件1" in markdown)
        }

    @Test fun migratedYesterdayRetainsTheSuccessfulLegacyMailReceipt() = scenario(PushKind.Email,
        subscription.copy(rangeDays = 1, trigger = RecordTrigger.Schedule(listOf(1320)))) {
        event(1, today.minusDays(1))
        runtime.run(1).getOrThrow()
        assertEquals(1, receiver.sent.size)
        val migrated = Subscriptions.read(Subscriptions.json(channel.subscription), PushKind.Email)
        channel = channel.copy(subscription = migrated)
        val reopened = buildRuntime()
        reopened.configure(channel, false)
        db.writeSql("UPDATE memory_events SET title='升级后的迟到编辑' WHERE id=1")
        reopened.run(1).getOrThrow()
        assertEquals(1, receiver.sent.size)
    }

    @Test fun legacyCalendarAnchorRetainsMailReceipts() = scenario(PushKind.Email) {
        val old = today.minusDays(20)
        event(1, old)
        event(2, today)
        push()
        val legacy = JSONObject(state().json.toString()).put("archiveCursorDate", "旧版日期")
        SQLiteDatabase.deleteDatabase(File(directory, "1.receipts"))
        stateFile.writeText(legacy.toString())
        clock = at(today.plusDays(1))
        db.writeSql("UPDATE memory_events SET title='合成修订' WHERE id=2")
        buildRuntime().run(1, manual = false).getOrThrow()
        assertEquals(listOf("$old", "$today"), receiver.sent.mapNotNull { it.memory?.getString("date") })
        val update = receiver.sent.drop(2).single()
        assertTrue("$today" in update.title && "修改 · E2" in update.body && "合成修订" in update.body)
        assertNull(update.memory)
    }

    @Test fun folderWithNullLegacyInventoryCountMatchesAFullPushAfterChange() = scenario(PushKind.MarkdownFolder) {
        val old = today.minusDays(28)
        event(1, old)
        event(2, today)
        push()
        state().apply { json.put("generatedCount", JSONObject.NULL); save() }
        event(3, today)
        push()
        assertTrue(receiver.deleted.isEmpty())
        assertEquals(normalized(fullReference().files), normalized(receiver.files))
    }

    @Test fun summaryDoesNotReplaceCategoryFilesWithOnlyTheChangedWeek() = scenario(PushKind.MarkdownFolder,
        subscription.copy(records = setOf(RecordKind.Timeline, RecordKind.Starred), layout = FolderLayout.ByCategory)) {
        event(1, today.minusDays(50), starred = true)
        event(2, today, starred = true)
        push()
        review("合成回顾一")
        due("summaryAt")
        assertFalse(runtime.scheduled(1))
        review("合成回顾二")
        due("summaryAt")
        assertFalse(buildRuntime().scheduled(1))
        assertEquals(normalized(fullReference().files), normalized(receiver.files))
        assertTrue(receiver.deleted.isEmpty())
    }

    @Test fun rebuildDeletionContinuesAfterAnInterleavedFinalizationAndMidnight() = scenario(PushKind.MarkdownFolder) {
        for (i in 0L..24L) event(i + 1, today.minusDays(i))
        push()
        push()
        val original = receiver.files.keys.toSet()
        assertEquals(26, original.size)
        runtime.run(1, rebuild = true).getOrThrow()
        assertEquals(20, receiver.deleted.size)
        runtime.run(1, manual = false, dayFinal = true).getOrThrow()
        clock = at(today.plusDays(1))
        val resumed = buildRuntime()
        assertFalse(resumed.scheduled(1))
        clock += 60_000
        assertFalse(resumed.scheduled(1))
        assertEquals(original, receiver.deleted.toSet())
        assertEquals(normalized(fullReference().files), normalized(receiver.files))
    }

    /** 旧共同排程的完整核对会经过全部历史。原话只能逐日经过内存，结果与原来一样。 */
    @Test fun fullFolderCheckReadsTranscriptsOneDayAtATime352() = scenario(PushKind.MarkdownFolder,
        subscription.copy(legacyTiming = true, lines = LinesMode.All, layout = FolderLayout.ByCategory)) {
        val days = 30; val perDay = 40
        for (d in 0 until days) for (i in 0 until perDay) line(d * 100L + i + 1, today.minusDays(d.toLong()), "第 $d 天第 $i 句")
        event(1, today, "合成事件"); event(2, today.minusDays(20), "旧事件")
        val loaded = java.util.Collections.synchronizedList(mutableListOf<java.lang.ref.WeakReference<TranscriptLineEntity>>())
        var alive = -1
        val runtime = buildRuntime().apply {
            val read = archiveSource
            archiveSource = { date, lines, manual, zones ->
                read(date, lines, manual, zones).also { day -> day.lines.forEach { loaded += java.lang.ref.WeakReference(it) } }
            }
        }
        receiver.beforeSync = {
            repeat(5) { System.gc(); Thread.sleep(20) }
            alive = loaded.count { it.get() != null }
        }
        suspend fun fullCheck() { receiver.uploads.clear(); receiver.deleted.clear(); due("fullAt", "scheduleAt"); runtime.run(1, manual = false).getOrThrow() }
        repeat(5) { fullCheck() }
        assertEquals(days, receiver.files.keys.count { it.startsWith("transcripts/") })
        assertTrue(receiver.files.getValue(MemoryFolder.transcriptPath(today.minusDays(29))).contains("第 29 天第 39 句"))

        loaded.clear()
        fullCheck()
        assertTrue("应读到全部原话", loaded.size >= days * perDay)
        assertTrue("同步时仍留着 $alive 句", alive <= days * 4)
        assertEquals(emptyList<String>(), receiver.uploads); assertEquals(emptyList<String>(), receiver.deleted)

        // 改一天、删一天：只动这两天，README 条数与从头生成的一致
        val edited = today.minusDays(12); val gone = today.minusDays(9)
        db.writeSql("UPDATE transcript_lines SET text='改过的话' WHERE id=1201")
        db.writeSql("DELETE FROM transcript_lines WHERE id BETWEEN 901 AND 999")
        fullCheck()
        assertTrue(receiver.files.getValue(MemoryFolder.transcriptPath(edited)).contains("改过的话"))
        assertTrue(MemoryFolder.transcriptPath(gone) in receiver.deleted)
        assertTrue(receiver.uploads.filter { it.startsWith("transcripts/") } == listOf(MemoryFolder.transcriptPath(edited)))
        val saved = state().apply { loadPaths(listOf(MemoryFolder.transcriptPath(gone), MemoryFolder.transcriptPath(edited))) }
        assertFalse("删掉的文件不留旧正文", saved.templates.has(MemoryFolder.transcriptPath(gone)))
        assertTrue(saved.templates.getString(MemoryFolder.transcriptPath(edited)).contains("改过的话"))
        assertEquals(normalized(fullReference().files), normalized(receiver.files))
    }

    @Test fun mailFailureRetryManualPushAndScheduledCheckKeepEachSentVersion() = scenario(PushKind.Email,
        subscription.copy(fullCheckAt = 13 * 60)) {
        val yesterday = today.minusDays(1)
        event(1, yesterday)
        event(2, today)
        receiver.failDate = today
        assertTrue(runtime.run(1, manual = false).isFailure)
        assertEquals(listOf("$yesterday"), receiver.documents.keys.toList())
        receiver.failDate = null
        clock = at(today.plusDays(1))
        event(3, today.plusDays(1))
        push(manual = true)
        channel = channel.copy(subscription = channel.subscription.copy(summaries = false))
        runtime.configure(channel, true)
        val before = catalogReads
        clock = at(today.plusDays(1), 13)
        assertFalse(runtime.scheduled(1))
        assertTrue(catalogReads > before)
        assertEquals(listOf("$yesterday", "$today", "${today.plusDays(1)}"), receiver.sent.map { it.memory!!.getString("date") })
        assertTrue(receiver.sent.none { it.title.startsWith("更新") })
        assertEquals(normalized(fullReference().documents), normalized(receiver.documents))

        values = values + ("to" to "second@example.test")
        receiver.sent.clear()
        prefs.edit().putLong(messageBaselineKey(1), clock).commit()
        val reopened = buildRuntime()
        reopened.initializeMessageDocuments(1)
        assertTrue(reopened.retryDocument(1, today))
        reopened.run(1).getOrThrow()
        assertEquals(listOf("$today", "$yesterday", "${today.plusDays(1)}"), receiver.sent.map { it.memory!!.getString("date") })
        assertTrue(receiver.sent.none { it.title.startsWith("更新") })
    }

    @Test fun notionAndImaKeepUnloadedReceiptsWhenChangingAnOldDay() {
        for (kind in listOf(PushKind.Notion, PushKind.Ima)) scenario(kind, subscription.copy(rangeDays = 120)) {
            val old = today.minusDays(80)
            val unchanged = today.minusDays(30)
            event(1, old)
            event(2, unchanged)
            push()
            val before = receiver.documents.getValue("$unchanged")
            val extra = today.minusDays(79)
            event(3, extra)
            clock = at(today.plusDays(1))
            push()
            assertEquals(listOf("$old", "$unchanged", "$extra"), receiver.sent.map { it.memory!!.getString("date") })
            assertEquals(before, receiver.documents["$unchanged"])
            assertEquals(normalized(fullReference().documents), normalized(receiver.documents))
        }
    }

    @Test fun markdownWebhookCanDeliverAnIncrementalRecordDelta() = scenario(PushKind.Webhook) {
        event(1, today)
        push()
        val message = receiver.sent.single()
        val request = PushTransport().request(PushKind.Webhook, PushFormat.Markdown, values, message)
        val buffer = okio.Buffer()
        request.body!!.writeTo(buffer)
        assertTrue(buffer.readUtf8().contains("合成事件1"))
        event(2, today)
        push()
        val changes = receiver.sent.last().memory!!.getJSONArray("changes")
        assertEquals(2L, changes.getJSONObject(0).getLong("id"))
        assertEquals(1, changes.length())
    }

    @Test fun failuresDistinguishInternalExceptionsAndNetworkWithoutExportingContent() = scenario(PushKind.Email) {
        event(1, today)
        val read = runtime.archiveSource
        runtime.archiveSource = { _, _, _, _ -> throw IllegalStateException("合成私人正文") }
        assertTrue(runtime.run(1).isFailure)
        val internal = runtime.status(1).value.lastError.orEmpty()
        assertEquals(internal, error)
        assertTrue(internal, internal.contains("程序内部出错（IllegalStateException @ IncrementalPush288Test.kt:"))
        runtime.archiveSource = read
        receiver.failDate = today
        assertTrue(runtime.run(1).isFailure)
        assertTrue(runtime.status(1).value.lastError.orEmpty().contains("超时"))
        val report = PushDiagnostics.dump(prefs)
        assertTrue(report.contains("IncrementalPush288Test"))
        assertTrue(report.contains("stack"))
        assertFalse(report.contains("合成私人正文"))
        assertFalse(report.contains("合成传输内容"))
    }
}
