package app.resound.link

import android.app.Application
import androidx.room.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import app.resound.data.*
import app.resound.platform.ZoneHistory
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.time.LocalDate
import java.time.ZoneId
import java.util.zip.ZipInputStream
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class LinkRoom348Test {
    @Test fun reuseUnchangedWeeksAndInvalidateOnEdit() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, CaptureDatabase::class.java)
            .setDriver(AndroidSQLiteDriver()).configureCapture().build()
        val cache = app.cacheDir.resolve("reuse")
        val metadata = app.noBackupFilesDir.resolve("index")
        val packs = LinkPacks(db, cache, metadata)
        val shares = ShareSelection(LinkShare.entries.associateWith { LinkShareState(on = false) })
        try {
            val first = packs.prepare("test", vectorKeys, shares, warm = false)
            packs.clear()
            val same = packs.prepare("test", vectorKeys, shares, warm = false)
            assertEquals(first.packs, same.packs)
            assertFalse(cache.resolve(first.packs.first().id).exists())
            val at = System.currentTimeMillis()
            db.memory().insertEvent(MemoryEventEntity(0, at, at + 1, "工作", "标题", "内容", "[]", "[]",
                null, null, null, false, createdAt = at, model = "test"))
            val changed = packs.prepare("test", vectorKeys, shares, warm = false)
            assertNotEquals(first.packs.first().id, changed.packs.first().id)
            assertEquals(first.packs[5], changed.packs[5])
            val updates = JSONObject(verified(packs.updates("test", vectorKeys, changed).readBytes()).decodeToString())
            assertEquals(4, updates.getJSONArray("closed").length())
            assertFalse(updates.toString().contains("transcript"))
        } finally {
            db.close()
            cache.deleteRecursively()
            metadata.deleteRecursively()
        }
        Unit
    }

    @Test fun syntheticHistory() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, CaptureDatabase::class.java)
            .setDriver(AndroidSQLiteDriver()).configureCapture().build()
        val zone = ZoneId.systemDefault()
        val today = LocalDate.parse("2026-12-22")
        val dir = app.cacheDir.resolve("synthetic").apply { mkdirs() }
        try {
            db.writeTransaction {
                repeat(90) { day ->
                    val start = today.minusDays(day.toLong()).atStartOfDay(zone).toInstant().toEpochMilli()
                    val segment = day + 1L
                    db.capture().segment(SegmentEntity(segment, start, start + 3600000, "test", "fake-$day", 0, "Done"))
                    repeat(10) { n ->
                        val at = start + n * 180000L
                        db.memory().insertEvent(MemoryEventEntity(0, at, at + 120000,
                            if (n == 0) "媒体" else "讨论", "合成事件$n", "第${day}天的合成摘要", "[]", "[]",
                            null, null, null, false, createdAt = at, model = "test"))
                    }
                    db.transcribe().insertLines(List(240) { n ->
                        val at = start + n * 10000L
                        TranscriptLineEntity(segmentId = segment, startAt = at, endAt = at + 8000,
                            text = "合成原话 $day-$n", speakerTag = "甲")
                    })
                }
            }
            val docs = LinkDocuments(db, zone, today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1,
                setOf(LinkShare.Transcript), ZoneHistory(emptyList(), zone.id))
            val specs = packSpecs(today, setOf(LinkShare.Transcript))
            suspend fun render(spec: PackSpec) = sealPack(dir, vectorKeys, spec.kind, spec.from.toString()) {
                docs.write(this, "test", spec)
            }
            fun read(pack: SealedPack, name: String): String {
                val input = ZipInputStream(ByteArrayInputStream(verified(pack.file.readBytes())))
                return input.use { zip ->
                    while (zip.nextEntry?.name != name) check(zip.available() > 0)
                    zip.readBytes().decodeToString()
                }
            }
            val first = render(specs.first())
            val day = JSONObject(read(first, "days/$today.json"))
            assertEquals(9, day.getJSONArray("events").length())
            assertEquals(1, day.getJSONArray("media").length())
            assertFalse(read(first, "stats.json").contains("媒体"))
            assertFalse(read(first, "days/$today.md").contains("合成原话"))
            val raw = read(render(specs.first { it.kind == "transcript" }), "transcript/$today.md")
            assertTrue(raw.contains("合成原话 0-239") && raw.contains("甲"))
            val runtime = Runtime.getRuntime()
            fun used() = runtime.totalMemory() - runtime.freeMemory()
            System.gc()
            val base = used()
            val peak = AtomicLong()
            var live = 0L
            var elapsed = 0L
            var bytes = 0L
            val monitor = thread(isDaemon = true) {
                try {
                    while (true) {
                        peak.accumulateAndGet(used() - base, ::maxOf)
                        Thread.sleep(1)
                    }
                } catch (_: InterruptedException) { }
            }
            try {
              for (spec in specs) {
                val start = System.nanoTime()
                val pack = render(spec)
                elapsed += System.nanoTime() - start
                bytes += pack.file.length()
                if (spec == specs.first()) assertEquals(first.id, pack.id)
                peak.accumulateAndGet(used() - base, ::maxOf)
                System.gc()
                live = maxOf(live, used() - base)
              }
            } finally { monitor.interrupt(); monitor.join() }
            println("Link348 packs=${specs.size} ms=${elapsed / 1000000} sealedBytes=$bytes postGcDelta=$live peakDelta=${peak.get()}")
            assertTrue(bytes > 0)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
        Unit
    }
}
