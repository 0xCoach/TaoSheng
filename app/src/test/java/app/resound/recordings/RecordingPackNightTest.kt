package app.resound.recordings

import android.app.Application
import app.resound.data.CaptureDatabase
import app.resound.data.open
import app.resound.night.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.zip.ZipInputStream

/** 录音包“附上睡眠声音”：只带还保存着、已处理完的片段，按事件命名，放进“睡眠声音”文件夹。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RecordingPackNightTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun keptNightClipsAreNamedByEventAndPackedInTheirOwnFolder() = runBlocking {
        val db = CaptureDatabase.open(RuntimeEnvironment.getApplication(), temp.newFolder().resolve("capture.db").path)
        val nightRoot = temp.newFolder("night")
        val zone = ZoneId.systemDefault()
        val day = LocalDate.of(2026, 12, 9)
        val at = { h: Int, m: Int -> day.atTime(h, m).atZone(zone).toInstant().toEpochMilli() }
        val json = Json { encodeDefaults = true }
        try {
            val dao = db.night()
            val night = dao.insert(NightRow(date = day.toString(), start = at(0, 0), end = at(7, 0), state = "Ready", payload = "{}", signals = "{}", createdAt = 0, updatedAt = 0))
            fun clip(start: Long, name: String?, candidate: Boolean = false): Long = runBlocking {
                name?.let { File(nightRoot, "$night/$it").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(10)) } }
                dao.insertClip(NightClipRow(nightId = night, start = start, end = start + 4_000, path = name?.let { "$night/$it" } ?: "$night/9-gone.ogg",
                    scores = byteArrayOf(), features = "{}", confirmed = false, expiresAt = Long.MAX_VALUE, candidate = candidate))
            }
            suspend fun event(kind: NightEventKind, clip: Long, feedback: Feedback = Feedback.None) {
                val e = NightEvent(0, kind, 0, 1, clipId = clip, feedback = feedback)
                dao.insertEvent(NightEventRow(nightId = night, start = 0, end = 1, kind = kind.name, payload = json.encodeToString(e), certainty = 1.0, vetoed = false))
            }
            event(NightEventKind.Snore, clip(at(2, 10), "1-snore.ogg"))
            event(NightEventKind.Cough, clip(at(3, 20), "2-cough.m4a"))
            event(NightEventKind.Snore, clip(at(4, 30), "3-notsnore.ogg"), Feedback.No) // 用户说不是鼾声
            clip(at(5, 0), "4-candidate.ogg", candidate = true) // 还没处理完
            clip(at(5, 30), null) // 声音已删
            clip(day.plusDays(1).atTime(2, 0).atZone(zone).toInstant().toEpochMilli(), "5-later.ogg") // 不在所选时间

            val sources = RecordingSources(db, temp.newFolder("segments"), nightFile = { File(nightRoot, it) })
            val clips = sources.nightClips(RecordingRange(day, day))
            assertEquals(listOf("鼾声", "咳嗽清嗓", "夜间声音"), clips.map { it.label })

            val out = ByteArrayOutputStream()
            RecordingZip.write(out, emptyList(), true, clips) {}
            val names = ZipInputStream(out.toByteArray().inputStream()).use { zip -> generateSequence { zip.nextEntry?.name }.toList() }
            assertEquals(listOf("睡眠声音/2026-12-09/2026-12-09 02.10.00 鼾声.ogg", "睡眠声音/2026-12-09/2026-12-09 03.20.00 咳嗽清嗓.m4a",
                "睡眠声音/2026-12-09/2026-12-09 04.30.00 夜间声音.ogg"), names)
        } finally { db.close() }
    }
}
