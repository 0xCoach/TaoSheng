package app.resound.recordings

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.audio.OggOpusWriter
import app.resound.audio.OpusJoiner
import app.resound.data.*
import app.resound.platform.ZoneChange
import app.resound.platform.ZoneHistory
import app.resound.privacy.ForgetResult
import app.resound.push.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RecordingBundle360Test {
    private val context get() = RuntimeEnvironment.getApplication() as Context
    private lateinit var root: File
    private lateinit var db: CaptureDatabase
    private lateinit var channels: AndroidPushChannels
    private lateinit var remote: Remote
    private var channel = 0L
    private var clock = 0L
    private val day = LocalDate.of(2026, 12, 3)
    private val zone = ZoneId.of("Asia/Shanghai")
    private val history = ZoneHistory(emptyList(), zone.id)
    private fun at(hour: Int, minute: Int, second: Int = 0) = day.atTime(hour, minute, second).atZone(zone).toInstant().toEpochMilli()

    private class Remote : RecordingRemote {
        val files = sortedMapOf<String, ByteArray>(); val texts = sortedMapOf<String, String>()
        val writes = mutableListOf<String>(); var fail = false
        override suspend fun audio(path: String, file: File) { writes += path; if (fail) throw PushFailure("断网"); files[path] = file.readBytes() }
        override suspend fun text(path: String, content: String) { writes += path; texts[path] = content }
        override suspend fun size(path: String): Long? = files[path]?.size?.toLong()
    }

    @Before fun setup() = runBlocking {
        root = createTempDir(prefix = "bundle360-")
        File(context.filesDir, "recording-uploads").deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java).setDriver(AndroidSQLiteDriver()).build()
        channels = AndroidPushChannels(context.getSharedPreferences("360channels", 0).also { it.edit().clear().commit() },
            context.getSharedPreferences("360outbox", 0), object : PushSecrets {
                override fun read(ref: String) = ""; override fun write(ref: String, value: String) {}; override fun remove(ref: String) {}
            }, PushTransport(), {}, stateDirectory = File(root, "push"))
        remote = Remote()
        channel = save(PushSubscription(audio = AudioPush.Speech, audioLayout = AudioLayout.Bundled, backfillDays = null))
        clock = at(10, 0)
    }
    @After fun cleanup() { db.close(); root.deleteRecursively(); File(context.filesDir, "recording-uploads").deleteRecursively() }
    private suspend fun save(s: PushSubscription, id: Long? = null) = channels.saveWithSubscription(id, PushKind.LocalFolder, "手机",
        mapOf("treeUri" to "content://test/tree/folder", "displayName" to "folder"), s, PushFormat.Markdown, false).getOrThrow()

    private fun push(): RecordingAudioPush {
        val sources = RecordingSources(db, root, includeImports = true)
        return RecordingAudioPush(context, channels, sources::loadIds, { _, _ -> remote }, {}, changes = RecordingSourceChanges(db),
            continueUpload = {}, titles = sources::titles, zones = { history }, now = { clock })
    }
    /** 每包 20 毫秒，内容里带编号，便于核对顺序 */
    private fun opus(id: Long, packets: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        OggOpusWriter(out, HEAD).apply { repeat(packets) { write(byteArrayOf(0xF8.toByte(), id.toByte(), it.toByte()) + ByteArray(300) { 7 }) }; finish(null) }
        return out.toByteArray()
    }
    private suspend fun segment(id: Long, at: Long, text: String? = "第${id}句", event: Long? = null, status: String = "Done", source: String = "mic", ext: String = "ogg") {
        val file = File(root, "$id.$ext").apply { writeBytes(if (ext == "ogg") opus(id, 50) else ByteArray(64)) }
        db.capture().segment(SegmentEntity(id, at, at + 1000, source, file.path, file.length(), status))
        text?.let { db.transcribe().insertLines(listOf(TranscriptLineEntity(id * 10, id, at + 200, at + 900, it, null, eventId = event))) }
    }
    private suspend fun event(id: Long, title: String, from: Long) =
        db.memory().insertEvent(MemoryEventEntity(id, from, from + 1000, "会议", title, "", "[]", "[]", null, null, null, false, false, from, "test"))
    private fun state() = RecordingUploadState(File(context.filesDir, "recording-uploads/$channel.json"))
    private val folder = "录音/2026-12-03/"

    @Test fun joinsPacketsInOrderWithoutTouchingThem() {
        val files = (1L..3L).map { File(root, "j$it.ogg").apply { writeBytes(opus(it, 40 + it.toInt())) } }
        val target = File(root, "joined.ogg")
        val starts = OpusJoiner(target).use { j -> files.map { j.append(OpusJoiner.read(it)!!) }.also { j.finish() } }
        val joined = OpusJoiner.read(target)!!
        val gap = List(25) { listOf<Byte>(-8, -1, -2) }
        assertEquals(files.flatMapIndexed { i, f -> (if (i > 0) gap else emptyList()) + OpusJoiner.read(f)!!.packets.map { it.toList() } }, joined.packets.map { it.toList() })
        // 第一段 820 毫秒 + 静音 500 毫秒，减去文件开头约定丢弃的 6.5 毫秒
        assertEquals(listOf(0L, 1313L, 2653L), starts)
        File(root, "cut.ogg").apply { writeBytes(files[0].readBytes().dropLast(20).toByteArray()) }.let { assertNull(OpusJoiner.read(it)) }
    }

    @Test fun bundlesAfterTheSlotEndsAndOnlyRewritesTextLater() = runBlocking {
        event(1, "很短的事", at(8, 5)); event(2, "招聘/排期", at(8, 20))
        segment(1, at(8, 5), event = 1); segment(2, at(8, 20), event = 2); segment(3, at(9, 59, 59), event = 2)
        segment(4, at(10, 0), event = 2)
        clock = at(9, 59, 59)
        assertFalse(push().run(channel))
        assertTrue(remote.writes.isEmpty())
        assertEquals(setOf(1L, 2L, 3L, 4L), push().protectedIds(setOf(1, 2, 3, 4)))

        clock = at(10, 0)
        assertFalse(push().run(channel))
        val name = "2026-12-03 08.00-10.00 UTC+8 招聘排期 等2件事"
        assertEquals(listOf("$folder$name.ogg", "$folder$name.txt", "${folder}2026-12-03 目录.txt"), remote.writes)
        assertEquals(setOf(4L), push().protectedIds(setOf(1, 2, 3, 4)))
        val text = remote.texts.getValue("$folder$name.txt")
        assertTrue(text, text.contains("2026-12-03 08:00-10:00（UTC+8）\n录音：$name.ogg（00:03）"))
        assertTrue(text, text.contains("  08:20  招聘/排期（录音 00:01）"))
        assertTrue(text, text.contains("[08:20:00 | 录音 00:01] 第2句"))
        val index = remote.texts.getValue("${folder}2026-12-03 目录.txt")
        assertTrue(index, index.contains("08:00-10:00（UTC+8）  录音 00:03\n  文件：$name.ogg\n  08:05 很短的事\n  08:20 招聘/排期"))

        // 没变化时什么都不写；改了标题和说话人只重写文字，录音和文件名不动
        remote.writes.clear()
        assertFalse(push().run(channel)); assertTrue(remote.writes.isEmpty())
        db.writeSql("UPDATE memory_events SET title='面试安排' WHERE id=2")
        db.writeSql("UPDATE transcript_lines SET speakerName='小王' WHERE id=20")
        assertFalse(push().run(channel))
        assertEquals(listOf("$folder$name.txt", "${folder}2026-12-03 目录.txt"), remote.writes)
        assertTrue(remote.texts.getValue("$folder$name.txt").contains("小王：第2句"))

        // 晚到的另存一个，跟在后面
        remote.writes.clear()
        segment(5, at(9, 0), event = 1)
        assertFalse(push().run(channel))
        assertEquals("${folder}2026-12-03 08.00-10.00 UTC+8 很短的事 补1.ogg", remote.writes.first())
        assertEquals(1, remote.writes.count { it.endsWith(".ogg") })
    }

    @Test fun waitsForTranscriptionAndTitleButNotForever() = runBlocking {
        segment(1, at(8, 5), event = null); segment(2, at(8, 6), text = null, status = "Pending")
        clock = at(11, 0)
        push().run(channel); assertTrue(remote.writes.isEmpty())
        db.writeSql("UPDATE segments SET status='Empty' WHERE id=2")
        clock = at(11, 30)
        push().run(channel); assertTrue(remote.writes.isEmpty()) // 等标题，从转写完算起两小时
        clock = at(13, 29)
        push().run(channel); assertTrue(remote.writes.isEmpty())
        clock = at(13, 41)
        push().run(channel)
        assertEquals("${folder}2026-12-03 08.00-10.00 UTC+8 未整理.ogg", remote.writes.first())

        // 一直转写不出来的，一天后不再拖住其他录音
        segment(3, at(14, 5), event = null); segment(4, at(14, 6), text = null, status = "Failed")
        clock = at(16, 0) + 86_400_000 - 60_000
        push().run(channel); assertEquals(1, remote.files.size)
        clock += 11 * 60_000
        push().run(channel); assertEquals(2, remote.files.size)
    }

    @Test fun retriesWithTheSameNameAfterFailure() = runBlocking {
        event(1, "第一个标题", at(8, 5)); segment(1, at(8, 5), event = 1)
        remote.fail = true
        assertTrue(push().run(channel))
        assertEquals(setOf(1L), push().protectedIds(setOf(1)))
        db.writeSql("UPDATE memory_events SET title='改过的标题' WHERE id=1")
        segment(2, at(8, 7), event = 1)
        remote.fail = false
        assertFalse(push().run(channel))
        assertEquals(setOf("${folder}2026-12-03 08.00-10.00 UTC+8 第一个标题.ogg"), remote.writes.filter { it.endsWith(".ogg") }.toSet())
        assertTrue(state().uploaded(1) && state().uploaded(2))
        assertEquals(0, File(context.noBackupFilesDir, "recording-bundles").listFiles().orEmpty().size)
    }

    @Test fun forgettingRebuildsWhenOriginalsRemain() = runBlocking {
        event(1, "谈话", at(8, 5))
        for (id in 1L..3L) segment(id, at(8, 5, id.toInt() * 5), event = 1)
        push().run(channel)
        val path = remote.files.keys.single()
        suspend fun forget(id: Long) = push().withPrivacy(listOf(id)) { db.transcribe().deleteSegmentRow(id); ForgetResult(1, 1, 0, 0) }
        forget(2)
        assertEquals(2, push().pendingDeletes.first().size)
        assertFalse(push().run(channel))
        val kept = OpusJoiner.read(File(root, "check.ogg").apply { writeBytes(remote.files.getValue(path)) })!!
        assertEquals(setOf<Byte>(1, 3, -1), kept.packets.map { it[1] }.toSet())
        assertFalse(remote.texts.getValue(path.replace(".ogg", ".txt")).contains("第2句"))
        assertTrue(push().pendingDeletes.first().isEmpty()) // 已经覆盖，不用用户再删

        // 剩下的原录音已经到期清理：没法重新生成，文字照样去掉，录音留给用户自己删
        File(root, "3.ogg").delete()
        forget(1)
        assertFalse(push().run(channel))
        assertEquals(listOf(path), push().pendingDeletes.first().map { it.path })
        assertFalse(remote.texts.getValue(path.replace(".ogg", ".txt")).contains("第1句"))

        // 全部删掉后，目录里也不再留标题
        forget(3)
        assertFalse(push().run(channel))
        assertFalse(remote.texts.getValue("${folder}2026-12-03 目录.txt").contains("谈话"))
    }

    @Test fun importsAndOtherFormatsStaySeparate() = runBlocking {
        save(PushSubscription(audio = AudioPush.Speech, audioLayout = AudioLayout.Bundled, audioImports = true, backfillDays = null), channel)
        event(1, "会议", at(8, 5))
        segment(1, at(8, 5), event = 1); segment(2, at(8, 5), event = 1, source = "import"); segment(3, at(8, 6), event = 1, source = "import", ext = "m4a")
        assertFalse(push().run(channel))
        assertEquals(setOf("${folder}2026-12-03 08.00-10.00 UTC+8 会议.ogg", "${folder}2026-12-03 08.00-10.00 UTC+8 会议 导入.ogg"),
            remote.files.keys.filter { it.endsWith(".ogg") }.toSet())
        val single = remote.files.keys.single { it.endsWith(".m4a") }
        assertTrue(remote.texts.getValue(single.replace(".m4a", ".txt")).contains("第3句"))
        assertTrue(push().protectedIds(setOf(1, 2, 3)).isEmpty())
        remote.writes.clear(); assertFalse(push().run(channel)); assertTrue(remote.writes.isEmpty())
    }

    @Test fun switchingLayoutNeverResendsOrOverwrites() = runBlocking {
        val single = PushSubscription(audio = AudioPush.Speech, audioText = AudioText.PerSegment, backfillDays = null)
        event(1, "会议", at(8, 5))
        save(single, channel); segment(1, at(8, 5), event = 1); push().run(channel)
        save(single.copy(audioLayout = AudioLayout.Bundled), channel); segment(2, at(8, 6), event = 1); push().run(channel)
        val bundle = remote.files.keys.single { "08.00-10.00" in it }
        val text = remote.texts.getValue(bundle.replace(".ogg", ".txt"))
        assertTrue(text.contains("第2句") && !text.contains("第1句"))
        remote.writes.clear()
        save(single, channel); push().run(channel)
        assertTrue(remote.writes.toString(), remote.writes.isEmpty())
        assertEquals(2, remote.files.size)
    }

    @Test fun slotsFollowLocalTime() {
        fun key(at: String, vararg changes: Pair<String, String>) = RecordingSlot.of(Instant.parse(at).toEpochMilli(),
            ZoneHistory(changes.map { ZoneChange(Instant.parse(it.first).toEpochMilli(), it.second) }, "Asia/Shanghai")).key
        assertEquals("2026-12-03 22.00-24.00 UTC+8", key("2026-12-03T15:59:59Z"))
        assertEquals("2026-12-04 00.00-02.00 UTC+8", key("2026-12-03T16:00:00Z"))
        val trip = arrayOf("2026-01-01T00:00:00Z" to "Asia/Shanghai", "2026-12-03T10:00:00Z" to "Asia/Kolkata")
        assertEquals("2026-12-03 16.00-18.00 UTC+8", key("2026-12-03T09:00:00Z", *trip))
        assertEquals("2026-12-03 16.00-18.00 UTC+5.30", key("2026-12-03T11:00:00Z", *trip))
        assertTrue(RecordingPrivacyRules.owned("录音/2026-12-03/${key("2026-12-03T11:00:00Z", *trip)} 会议 等2件事 补1.ogg"))
    }

    @Test fun onlyNewlyTurnedOnChannelsUseBundles() {
        val existing = PushSubscription(audio = AudioPush.Speech)
        assertEquals(AudioLayout.PerSegment, SubscriptionJson.read(SubscriptionJson.encode(existing)).audioLayout)
        assertEquals(existing, existing.pushingAudio(true))
        val fresh = PushSubscription().pushingAudio(true)
        assertEquals(AudioLayout.Bundled, SubscriptionJson.read(SubscriptionJson.encode(fresh)).audioLayout)
    }

    private companion object {
        /** 单声道，开头丢弃 312 个样本 */
        val HEAD = "OpusHead".toByteArray() + byteArrayOf(1, 1, 0x38, 1, -128, -69, 0, 0, 0, 0, 0)
    }
}
