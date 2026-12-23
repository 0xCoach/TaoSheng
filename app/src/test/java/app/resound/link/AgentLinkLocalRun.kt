package app.resound.link

import android.app.Application
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.data.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId

/**
 * 与本机转发服务联调：用真实的打包、加密、上传代码扮演手机，把提示词写到文件，由外部脚本扮演智能体。
 * 只在需要时手动跑：LINK_LOCAL=目录（内有 ticket.json），LINK_PORT=本机端口；不给端口就按票据里的正式地址走。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class AgentLinkLocalRun {
    @Test fun phone() {
        val dir = File(System.getenv("LINK_LOCAL") ?: return)
        val port = System.getenv("LINK_PORT")?.toInt()
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, CaptureDatabase::class.java).setDriver(AndroidSQLiteDriver()).configureCapture().build()
        val http = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            if (port == null) return@addInterceptor chain.proceed(r)
            chain.proceed(r.newBuilder().url(r.url.newBuilder().scheme("http").host("127.0.0.1").port(port).build()).build())
        }.build()
        val relay = LinkRelay(http)
        val ticket = LinkTicket(JSONObject(File(dir, "ticket.json").readText()))
        val shares = ShareSelection(LinkShare.entries.associateWith { LinkShareState(on = it == LinkShare.Transcript) })
        val packs = LinkPacks(db, app.cacheDir.resolve("link"), app.noBackupFilesDir.resolve("index"))
        val zone = ZoneId.systemDefault()
        try {
            runBlocking(Dispatchers.IO) {
                db.writeTransaction {
                    repeat(90) { day ->
                        val start = LocalDate.now(zone).minusDays(day.toLong()).atStartOfDay(zone).toInstant().toEpochMilli()
                        db.capture().segment(SegmentEntity(day + 1L, start, start + 3_600_000, "test", "fake-$day", 0, "Done"))
                        repeat(12) { n -> db.memory().insertEvent(MemoryEventEntity(0, start + n * 180_000L, start + n * 180_000L + 120_000, if (n == 0) "媒体" else "讨论",
                            "合成事件$day-$n", "合成摘要$day-$n", "[]", "[]", "咖啡馆", null, null, false, createdAt = start, model = "test")) }
                        db.transcribe().insertLines(List(600) { n -> TranscriptLineEntity(segmentId = day + 1L, startAt = start + n * 5_000L, endAt = start + n * 5_000L + 4_000,
                            text = "合成原话 $day-$n " + (1..14).joinToString("") { Integer.toHexString((day * 7919 + n * 31 + it) * 104729 xor it * 0x5bd1e995.toInt()) }, speakerTag = "甲") })
                    }
                }
                val id = newLinkId(); val code = randomBytes(16).toHexString()
                val keys = LinkKeys(randomBytes(32), randomBytes(32))
                relay.post(ticket, "/links", JSONObject().put("id", id)
                    .put("pairHash", MessageDigest.getInstance("SHA-256").digest(code.toByteArray()).toHexString()))
                relay.post(ticket, "/open", JSONObject().put("until", System.currentTimeMillis() + 30 * MINUTE).put("links", "all"))
                File(dir, "prompt.txt").writeText(AgentLinkPrompt.build(if (port == null) "${ticket.public}/$id" else "http://127.0.0.1:$port/c/$id", code, keys.encryption.toHexString(), keys.authentication.toHexString()))
                var index: LinkIndex? = null
                val stream = launch {
                    val scope = this
                    relay.stream(ticket, {}) { type, data ->
                        println("$type ${data.optString("kind")} ${data.optString("name")}")
                        if (type == "job") scope.launch {
                            val list = if (data.getString("kind") == "updates") packs.prepare(id, keys, shares, false).also { index = it } else index!!
                            val file = if (data.getString("kind") == "updates") packs.updates(id, keys, list)
                                else list.packs.find { it.id == data.getString("pack") }?.let { packs.materialize(id, keys, list, it) }
                            if (file == null) relay.post(ticket, "/jobs/${data.getString("job")}/fail", JSONObject().put("code", "gone"))
                            else relay.upload(ticket, data.getString("job"), file, data.getLong("offset")) { _, _ -> }
                        }
                    }
                }
                withTimeoutOrNull(90_000) { while (!File(dir, "done").exists()) delay(100) }
                stream.cancel()
            }
        } finally { runBlocking { File(dir, "prompt.txt").takeIf { it.exists() }?.readText()?.let { Regex("/c/([a-z2-7]{26})").find(it)!!.groupValues[1] }?.let { relay.remove(ticket, it) } }; db.close() }
        check(File(dir, "done").readText() == "ok")
    }
}
