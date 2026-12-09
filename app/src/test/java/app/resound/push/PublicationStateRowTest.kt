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
import java.io.File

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
}
