package app.resound.push

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import app.resound.data.CaptureDatabase
import app.resound.data.MemoryEventEntity
import app.resound.data.ReviewEntity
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

        override fun syncFolder(values: Map<String, String>, state: PushSyncState, files: Map<String, String>, category: Boolean,
                                now: Long, limit: Int, deleteWithin: Set<String>?) = FolderSync(this, state).run(files, category, now, limit, deleteWithin)
        override fun directories(path: String) = Unit
        override fun delete(path: String) { deleted.add(path); files.remove(path) }
        override fun put(path: String, content: String, state: PushSyncState) { files[path] = content }
        override fun deleteNotionDay(values: Map<String, String>, date: String) { documents.remove(date) }
        override suspend fun send(kind: PushKind, format: PushFormat, values: Map<String, String>, message: PushMessage): Result<Unit> {
            val payload = requireNotNull(message.memory)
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
        assertEquals(listOf("$old", "$today", "$today"), receiver.sent.map { it.memory!!.getString("date") })
        assertTrue(receiver.sent.last().title.startsWith("更新"))
        assertEquals(normalized(fullReference().documents), normalized(receiver.documents))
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
