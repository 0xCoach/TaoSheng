package app.resound.push

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import app.resound.data.CaptureDatabase
import app.resound.data.MemoryEventEntity
import app.resound.data.SegmentEntity
import app.resound.data.TranscriptLineEntity
import app.resound.data.open
import app.resound.platform.HistoricalZones
import app.resound.platform.ZoneHistory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.net.SocketTimeoutException
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/** 原话多的 ima 通道：一轮几天的消息存进通道状态后，比安卓一行能读的 2 MB 大得多。发到一半失败后，下次要能接着发完，每条只发一遍。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class OversizedPendingPacketTest {
    @get:Rule val temp = TemporaryFolder()
    private val today = LocalDate.of(2026, 11, 19)
    private val zone = ZoneOffset.UTC
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private fun at(date: LocalDate, hour: Int = 12) = date.atTime(hour, 0).toInstant(zone).toEpochMilli()

    private class Receiver : SubscriptionDelivery, FolderStorage {
        var failAt: Int? = null
        var count = 0
        val sent = mutableListOf<PushMessage>()
        override fun syncFolder(values: Map<String, String>, state: PushSyncState, files: Map<String, String>, category: Boolean,
                                now: Long, limit: Int, deleteWithin: Set<String>?) = FolderSync(this, state).run(files, category, now, limit, deleteWithin)
        override fun directories(path: String) = Unit
        override fun delete(path: String) = Unit
        override fun put(path: String, content: String, state: PushSyncState) = Unit
        override fun deleteNotionDay(values: Map<String, String>, date: String) = Unit
        override suspend fun send(kind: PushKind, format: PushFormat, values: Map<String, String>, message: PushMessage): Result<Unit> {
            count++
            if (count == failAt) return Result.failure(SocketTimeoutException("合成传输内容"))
            sent += message
            message.memory!!.put("imaNoteId", "n$count")
            return Result.success(Unit)
        }
    }

    @Test fun pendingPacketBiggerThanOneRowIsResumedAfterAFailedSend() = runBlocking {
        val db = CaptureDatabase.open(context, temp.newFolder().resolve("capture.db").path)
        val history = HistoricalZones.history
        try {
            HistoricalZones.history = { ZoneHistory(emptyList(), "UTC") }
            val prefs = context.getSharedPreferences(UUID.randomUUID().toString(), 0)
            val directory = temp.newFolder()
            val subscription = PushSubscription(summaries = false, records = setOf(RecordKind.Timeline), lines = LinesMode.All,
                backfillDays = null, fullCheckAt = null, legacyTiming = false)
            val channel = PushChannel(1, PushKind.Ima, "测试", true, emptySet(), PushFormat.Markdown, "", subscription = subscription)
            val receiver = Receiver()
            val clock = at(today)
            fun runtime() = SubscriptionRuntime(prefs, directory, { channel }, { channel to emptyMap() }, receiver,
                { _, _, _ -> }, { _, _, _ -> }, { clock }, { zone }).apply { attachPublicationSources(db) { at(day(clock, zone), 0) } }
            // 三天，每天 1 件事 + 3000 句原话
            var id = 1L
            repeat(3) { back ->
                val date = today.minusDays(back.toLong())
                val start = at(date, 10)
                db.memory().insertEvent(MemoryEventEntity(id, start, start + 1000, "工作", "合成事件$id", "合成摘要", "[]", "[]",
                    null, null, null, false, false, start, "test"))
                val lines = (1..3000).map { i ->
                    TranscriptLineEntity(id * 10_000 + i, id, start + i * 1000L, start + i * 1000L + 500, "第 $i 句原话，" + "内容".repeat(9), null)
                }
                db.capture().segment(SegmentEntity(id, start, start + 3_100_000L, "mic", "synthetic-$id", 4, "Done"))
                lines.chunked(500).forEach { db.transcribe().insertLines(it) }
                id++
            }
            runtime().configure(channel, true)
            receiver.failAt = 2
            assertTrue(runtime().run(1, manual = true).isFailure)
            assertEquals(1, receiver.sent.size)
            // 没发完的消息留在通道状态里，这一行比一行能读的 2 MB 大
            SQLiteDatabase.openOrCreateDatabase(File(directory, "1.receipts"), null).use { sqlite ->
                sqlite.rawQuery("SELECT length(CAST(value AS BLOB)) FROM meta", null).use {
                    assertTrue(it.moveToFirst()); assertTrue(it.getLong(0) > 2 * 1024 * 1024)
                }
            }
            // 重新打开状态（相当于下一次推送）接着发完，每条只发一遍
            runtime().run(1, manual = true).getOrThrow()
            assertEquals((0..2).map { today.minusDays(it.toLong()).toString() }.sorted(), receiver.sent.map { it.memory!!.getString("date") }.sorted())
            assertEquals(4, receiver.count)
            // ima 的消息只带 markdown 和 imaAppend，不带用不到的 body 和 data
            receiver.sent.forEach { assertTrue(it.body.isEmpty()); assertFalse(it.memory!!.has("data")) }
        } finally {
            HistoricalZones.history = history
            db.close()
        }
    }
}
