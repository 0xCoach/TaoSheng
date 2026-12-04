package app.resound.push

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import app.resound.data.CaptureDatabase
import app.resound.data.ReviewEntity
import app.resound.data.MemoryEventEntity
import app.resound.data.open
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
        val messages = mutableListOf<JSONObject>()
        val files = mutableMapOf<String, String>()
        val notes = mutableMapOf<String, String>()
        override suspend fun send(kind: PushKind, format: PushFormat, values: Map<String, String>, message: PushMessage): Result<Unit> {
            val payload = requireNotNull(message.memory)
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
                                now: Long, limit: Int, partial: Boolean) = FolderSync(this, state).run(files, category, now, limit, partial)
        override fun directories(path: String) = Unit
        override fun delete(path: String) { files.remove(path) }
        override fun put(path: String, content: String, state: PushSyncState) { files[path] = content }
    }

    private inner class Fixture(val kind: PushKind, val db: CaptureDatabase, rangeDays: Int?) {
        val output = Destination()
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences(UUID.randomUUID().toString(), 0)
        val directory = temp.newFolder()
        val subscription = PushSubscription(records = setOf(RecordKind.Timeline), layout = FolderLayout.ByDay,
            incremental = kind in setOf(PushKind.LocalFolder, PushKind.MarkdownFolder, PushKind.Notion, PushKind.Ima),
            fullCheckAt = null, backfillDays = null,
            rangeDays = rangeDays)
        val channel = PushChannel(1, kind, "测试", true, emptySet(), PushFormat.Markdown, "", subscription = subscription)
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
        suspend fun event(id: Long, whenAt: Long, media: Boolean = false) {
            db.memory().insertEvent(MemoryEventEntity(id, whenAt, whenAt + 60_000, if (media) "媒体" else "工作", "测试事件$id",
                "合成摘要", "[]", "[]", null, null, null, false, false, whenAt, "test"))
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

    private fun fixture(kind: PushKind, rangeDays: Int? = 1, action: suspend Fixture.() -> Unit) = runBlocking {
        val db = CaptureDatabase.open(RuntimeEnvironment.getApplication(), temp.newFolder().resolve("capture.db").path)
        try { Fixture(kind, db, rangeDays).action() } finally { db.close() }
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
        val expected = db.push().dayEventIds(at(date, 0), at(date.plusDays(1), 0), true, false).toSet()
        assertEquals(setOf(1L, 2L, 3L), expected)
        clock = at(date.plusDays(1), 4)
        val fullReads = runtime.automaticSource!!
        runtime.automaticSource = { _, _ -> error("定稿不应遍历历史") }
        finalizeDay()
        runtime.automaticSource = fullReads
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

    @Test fun emptyProjectionCannotSendASummaryOverExistingEvents() = fixture(PushKind.Email) {
        event(1, clock)
        db.review().save(ReviewEntity(1, "daily", date.toString(), date.toString(), "合成回顾", "[]", clock, "test"))
        val read = runtime.automaticSource!!
        runtime.automaticSource = { from, lines -> read(from, lines).copy(events = emptyList()) }
        assertTrue(runtime.run(1, manual = false).isFailure)
        assertTrue(output.messages.isEmpty())
        assertTrue(PushDiagnostics.dump(prefs).contains("$date 的记忆文档缺少事件"))
        runtime.automaticSource = read
        ordinary()
        document(setOf(1))
    }

    @Test fun staleEmptyMailIsWithheldThenRebuiltFromItsOwnDay() = fixture(PushKind.Email, rangeDays = null) {
        val old = date.minusMonths(1)
        event(1, at(old, 12))
        ordinary()
        val file = File(directory, "1.receipts")
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("UPDATE replay_day SET body=? WHERE day=?", arrayOf("只有标题", old.toString()))
        }
        output.messages.clear()
        assertTrue(runtime.run(1, manual = false).isFailure)
        assertTrue(output.messages.isEmpty())
        assertTrue(PushDiagnostics.dump(prefs).contains("$old 的记忆文档缺少事件"))
        ordinary()
        val mail = output.messages.single { it.getString("date") == old.toString() }
        assertTrue(mail.getString("markdown").contains("### E1 ·"))
        assertEquals(1, mail.getJSONObject("data").getJSONArray("events").length())
    }
}
