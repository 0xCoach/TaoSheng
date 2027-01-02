package app.resound.digest

import android.app.Application
import androidx.room.Room
import app.resound.data.*
import app.resound.platform.ZoneProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.datetime.LocalDate
import kotlinx.datetime.YearMonth
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import kotlin.coroutines.CoroutineContext

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class MemoryRepository177Test {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: CaptureDatabase
    private lateinit var scope: CoroutineScope
    private lateinit var gate: StartGate
    private lateinit var originalZone: java.util.TimeZone
    private class StartGate : CoroutineDispatcher() {
        private val queued = mutableListOf<Pair<CoroutineContext, Runnable>>()
        private var started = false
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (started) Dispatchers.IO.dispatch(context, block) else queued.add(context to block)
        }
        fun start() { started = true; queued.toList().also { queued.clear() }.forEach { Dispatchers.IO.dispatch(it.first, it.second) } }
    }
    @Before fun setup() {
        originalZone = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))
        context.getSharedPreferences("digest-state", 0).edit().clear().putLong("lastRunAt", 123).putString("lastError", "旧错误").commit()
        context.getSharedPreferences("digest", 0).edit().clear().commit()
        db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java).setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).build()
        gate = StartGate(); scope = CoroutineScope(SupervisorJob() + gate)
    }
    @After fun close() = runBlocking { gate.start(); scope.coroutineContext[Job]!!.cancelAndJoin(); db.close(); java.util.TimeZone.setDefault(originalZone) }
    private fun fixture(name: String, text: String) {
        val file = File("src/test/resources/repo177/RoomMemoryRepository/$name.txt")
        // 搬家前快照的这一个字段使用本机上海时区；现在必须遵循注入的纽约时区。
        // 保留旧夹具原字节，只明确修正这一项预期，其他输出仍逐字比较。
        assertEquals(file.readText().replace(
            "updated=[修改条目, 1793462400000, 2026-11-01, 甲, true]",
            "updated=[修改条目, 1793505600000, 2026-11-01, 甲, true]"), text)
    }
    @Test fun pendingItemsPickUpEditedHintWithoutRebuildingForUnrelatedLines() = runBlocking {
        val client = LlmClient()
        val runner = DigestRunner(context, db.memory(), client, AndroidDigestSettings(context, client), { "" }, { false })
        val repo = RoomMemoryRepository(db.memory(), runner, {}, scope, AndroidAppointmentSettings(context), {},
            ZoneProvider { "UTC" }, app.resound.platform.NowMillis { 10000L }, Dispatchers.IO)
        db.capture().segment(SegmentEntity(1, 1, 3000, "mic", "synthetic", 1, "Done"))
        db.transcribe().insertLines(listOf(TranscriptLineEntity(1, 1, 1, 100, "已办", null),
            TranscriptLineEntity(2, 1, 100, 200, "无关", null)))
        db.memory().insertItems((1L..2L).map { MemoryItemEntity(it, null, "待办", null, "事项$it", null,
            null, null, null, "Pending", 10, doneHintLineId = 1, doneHintAt = 1) })
        gate.start()
        val emissions = kotlinx.coroutines.channels.Channel<List<String?>>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val job = scope.launch { repo.pendingItems().collect { rows -> emissions.send(rows.map { it.doneHint?.text }) } }
        try {
            assertEquals(listOf("已办", "已办"), withTimeout(5000) { emissions.receive() })
            db.transcribe().editLineText(2, "其他", 100)
            assertNull(withTimeoutOrNull(250) { emissions.receive() })
            db.transcribe().editLineText(1, "已完成", 200)
            assertEquals(listOf("已完成", "已完成"), withTimeout(5000) { emissions.receive() })
        } finally { job.cancelAndJoin() }
    }

    @Test fun queriesAndCommandsMatchOldRepository() = runBlocking {
        val client = LlmClient()
        val runner = DigestRunner(context, db.memory(), client, AndroidDigestSettings(context, client), { "" }, { false })
        var runs = 0; var changed = 0
        val repo = RoomMemoryRepository(db.memory(), runner, { runs++ }, scope, AndroidAppointmentSettings(context), { changed++ }, ZoneProvider { "America/New_York" }, app.resound.platform.NowMillis { 1793505660000L }, Dispatchers.IO)
        val out = StringBuilder(); fun save(key: String, value: Any?) { out.appendLine("$key=$value") }
        val day = LocalDate(2026, 11, 1)
        val at = java.time.LocalDate.of(2026, 11, 1).atStartOfDay(java.time.ZoneId.of("America/New_York")).toInstant().toEpochMilli()
        val dao = db.memory()
        save("initial", repo.state.value)
        dao.insertEvent(MemoryEventEntity(1, at, at + 2000, "会议", "旧标题", "旧摘要", "[\"一/二\",3,null,{\"a\":1}]", "['宽松旧数据']", null, "平静", 1, true, createdAt = at, model = "test", starred = true, starredAt = at))
        dao.insertEvent(MemoryEventEntity(2, at + 90_000_000, at + 90_001_000, "独白", "次日", "", "坏JSON", "[]", null, null, null, false, createdAt = at, model = "test"))
        db.capture().segment(SegmentEntity(1, at, at + 3000, "mic", "synthetic-memory", 1, "Done"))
        db.transcribe().insertLines(listOf(TranscriptLineEntity(1, 1, at, at + 1000, "合成原话", "0", eventId = 1), TranscriptLineEntity(2, 1, at + 1000, at + 2000, "做完了", "0", eventId = 1)))
        dao.insertItems(listOf(
            MemoryItemEntity(1, 1, "待办", null, "待确认", null, at + 1000, "甲", 1, "Pending", at, doneHintLineId = 2, doneHintAt = at + 1000, origin = "MANUAL", sourceText = "来源", strongReminder = true),
            MemoryItemEntity(2, 1, "约定", null, "约见", null, at + 2000, null, 1, "Accepted", at),
            MemoryItemEntity(3, 1, "备忘", null, "已做", null, null, null, 1, "Done", at, doneAt = at + 3000),
            MemoryItemEntity(4, 1, "灵感", null, "根灵感", null, null, null, 1, "UnknownLegacyStatus", at),
            MemoryItemEntity(5, 1, "灵感", null, "子灵感", null, null, null, 2, "Pending", at + 1, mergedInto = 4)))
        dao.addUsage("2026-11-01", 20, 3)
        gate.start()
        save("state.loaded", withTimeout(5000) { repo.state.first { it.tokensToday == 23L && it.pendingLines == 2 } })
        save("events", repo.events(day).first()); save("important", repo.importantEvents().first()); save("starred", repo.starredEvents().first())
        save("byId", repo.eventById(1)); save("missing", repo.eventById(999)); save("badJson", repo.eventById(2))
        save("eventLines", repo.eventLines(1).first()); save("sourceLines", repo.sourceLines(1)); save("missingLines", repo.sourceLines(999))
        save("pending", repo.pendingItems().first()); save("items", repo.items(setOf("待办", "灵感"), setOf(ItemStatus.Pending)).first())
        save("item", repo.item(1).first()); save("inProgress", repo.inProgress().first()); save("appointments", repo.appointments().first()); save("ongoing", repo.ongoing().first())
        save("done", repo.doneItems(day).first()); save("day", repo.dayItems(day).first()); save("days", repo.activeDays(YearMonth(2026, 11)).first().sorted())
        save("merged", repo.mergedItems(4).first())
        suspend fun command(block: () -> Unit) {
            val before = scope.coroutineContext[Job]!!.children.toSet(); block()
            withTimeout(5000) { scope.coroutineContext[Job]!!.children.filter { it !in before }.toList().forEach { it.join() } }
        }
        command { repo.unmerge(5) }; save("unmerge", repo.mergedItems(4).first())
        command { repo.editEvent(1, "修改", "新摘要", listOf("引号\"与/斜杠", "反\\线")) }
        val edited = repo.eventById(1)!!; save("edited", edited.copy(editedAt = null)); save("edit.clock", edited.editedAt!! >= at)
        command { repo.restoreEvent(1) }; save("restored", repo.eventById(1)); save("changed", changed)
        command { repo.setStarred(1, false) }; save("unstar", repo.starredEvents().first())
        command { repo.setImportant(1, true) }; save("star", repo.starredEvents().first().map { it.id }); save("star.accepts", repo.item(1).first()!!.status)
        command { repo.updateItem(1, " 修改条目 ", at + 12345, false, " 甲 ") }
        save("updated", dao.itemIncludingDeleted(1)!!.let { listOf(it.content, it.dueAt, it.dueText, it.who, it.editedAt != null) })
        command { repo.setStrongReminder(1, false) }; save("strong", repo.item(1).first()!!.strongReminder)
        command { repo.setItemsStatus(listOf(1, 2), ItemStatus.Done) }; save("batch", listOf(repo.item(1).first()!!.status, repo.item(2).first()!!.status))
        command { repo.setItemStatus(1, ItemStatus.Accepted) }; save("status", repo.item(1).first()!!.let { it.status to it.doneAt })
        command { repo.dismissDoneHint(1) }; save("dismissed", dao.itemIncludingDeleted(1)!!.dismissedDoneLinesJson)
        command { repo.reorder(listOf(2, 1)) }; save("reorder", dao.itemIncludingDeleted(1)!!.sortOrder)
        save("reminders.initial", repo.appointmentReminders.value); repo.setAppointmentReminders(AppointmentReminders(false, 3000, 0)); save("reminders", repo.appointmentReminders.value)
        repo.runNow(); save("run", runs)
        command { repo.deleteItem(1) }; save("delete.item", repo.item(1).first())
        command { repo.deleteEvent(1) }; save("delete.event", repo.eventById(1))
        fixture("all", out.toString())
    }
}
