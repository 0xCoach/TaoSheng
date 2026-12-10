package app.resound.push

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.time.LocalDate

/** 安卓读 SQLite 一行最多约 2 MB。通道状态里的待发消息包（meta 行）和一份模板（receipt 行）超过时也要能读回来。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PublicationStateRowTest {
    private val groups = listOf("records", "files", "templates", "timedDays")

    @Test fun oversizedMetaAndReceiptRowsAreReadBackWhole() {
        val file = File(RuntimeEnvironment.getApplication().cacheDir, "rows-test/${System.nanoTime()}.json")
        file.parentFile!!.mkdirs()
        // 55 万组「汉字 + 表情」约 3.9 MB；表情占两个 UTF-16 单元，用来确认分段处不会切坏
        val big = "字😀".repeat(550_000)
        val path = "daily/2026-12/2026-12-09-Wed_daily-record.md"
        val first = PublicationStateFile(file, groups)
        first.json.put("timedPending", JSONObject().put("blob", big))
        first.json.getJSONObject("templates").put(path, big)
        first.save()

        val again = PublicationStateFile(file, groups)
        assertEquals(big, again.json.getJSONObject("timedPending").getString("blob"))
        again.keys("templates", listOf(path))
        assertEquals(big, again.json.getJSONObject("templates").getString(path))
    }

    /** 旧版本把整个待推送包写在 meta 一行里（几 MB）。打开时读得出来，并立即按条拆开：内容不变，meta 只剩包头。 */
    @Test fun legacyInlinePendingPacketIsSplitIntoRowsOnOpen() {
        val file = File(RuntimeEnvironment.getApplication().cacheDir, "rows-legacy/${System.nanoTime()}.json")
        file.parentFile!!.mkdirs()
        PublicationStateFile(file, groups).save()
        val day = "第一句原话，" + "内容".repeat(300_000)
        val packet = JSONObject().put("started", 1L).put("completed", false)
            .put("files", JSONObject().put("daily/a.md", day))
            .put("messages", JSONObject().put("2026-12-08", JSONObject().put("title", "t").put("body", day))
                .put("2026-12-09", JSONObject().put("title", "u").put("body", day)))
            .put("days", JSONObject().put("2026-12-09", JSONObject().put("n", 1)))
        val expected = packet.toString()
        SQLiteDatabase.openOrCreateDatabase(File(file.parentFile, file.nameWithoutExtension + ".receipts"), null).use {
            it.execSQL("UPDATE meta SET value=?", arrayOf(JSONObject().put("since", "2026-12-01").put("timedPending", packet).toString()))
        }

        val opened = PublicationStateFile(file, groups)
        assertEquals(JSONObject(expected).toString(), opened.json.getJSONObject("timedPending").toString())
        assertEquals("2026-12-01", opened.json.getString("since"))
        SQLiteDatabase.openOrCreateDatabase(File(file.parentFile, file.nameWithoutExtension + ".receipts"), null).use { db ->
            db.rawQuery("SELECT length(CAST(value AS BLOB)) FROM meta", null).use { assertTrue(it.moveToFirst()); assertTrue(it.getLong(0) < 1024) }
            db.rawQuery("SELECT COUNT(*) FROM receipt WHERE section LIKE 'timedPending/%'", null).use { assertTrue(it.moveToFirst()); assertEquals(4, it.getInt(0)) }
        }
        // 再打开一次，从按条存的行拼回同一个包；推完删包，各条随之删掉
        val again = PublicationStateFile(file, groups)
        assertEquals(JSONObject(expected).toString(), again.json.getJSONObject("timedPending").toString())
        again.json.remove("timedPending"); again.save()
        SQLiteDatabase.openOrCreateDatabase(File(file.parentFile, file.nameWithoutExtension + ".receipts"), null).use { db ->
            db.rawQuery("SELECT COUNT(*) FROM receipt WHERE section LIKE 'timedPending/%'", null).use { assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0)) }
        }
        assertFalse(PublicationStateFile(file, groups).json.has("timedPending"))
    }

    /** 重投包一天一行，原话特别多时超过 2 MB，也要原样读回。 */
    @Test fun oversizedReplayPacketIsReadBack() {
        val database = File(RuntimeEnvironment.getApplication().cacheDir, "rows-replay/${System.nanoTime()}.receipts")
        database.parentFile!!.mkdirs()
        val date = LocalDate.of(2026, 12, 9)
        val replay = ReplayDocuments(database)
        replay.replace(null, setOf(date))
        val payload = JSONObject().put("date", date.toString()).put("markdown", "字😀".repeat(550_000))
        replay.acknowledge(date, payload)
        val delivery = replay.deliveries().single()
        assertEquals(date, delivery.date)
        assertEquals(payload.toString(), delivery.packet.toString())
    }
}
