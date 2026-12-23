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
            val old = System.currentTimeMillis() - 200L * 86_400_000
            db.memory().insertEvent(MemoryEventEntity(0, old, old + 1, "工作", "早先", "内容", "[]", "[]",
                null, null, null, false, createdAt = old, model = "test"))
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

    /** 卡 359：范围大时分几批给，最近的先给；换范围不重传已有的；自选日期当天之前的一点都不带 */
    @Test fun rangeIsServedInBatchesAndNeverLeaksEarlierDays() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, CaptureDatabase::class.java)
            .setDriver(AndroidSQLiteDriver()).configureCapture().build()
        val cache = app.cacheDir.resolve("range")
        val metadata = app.noBackupFilesDir.resolve("range-index")
        val packs = LinkPacks(db, cache, metadata)
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        fun shares(range: LinkRange) = ShareSelection(LinkShare.entries.associateWith { LinkShareState(on = it == LinkShare.Transcript) }, range)
        suspend fun event(day: LocalDate, title: String) {
            val at = day.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            val id = db.memory().insertEvent(MemoryEventEntity(0, at, at + 1000, "工作", title, "内容", "[]", "[]",
                null, null, null, false, createdAt = at, model = "test"))
            db.memory().insertItems(listOf(MemoryItemEntity(eventId = id, category = "待办", kind = null, content = "待办$title",
                dueText = null, dueAt = null, who = null, lineId = null, status = "Pending", createdAt = at)))
        }
        fun unzip(file: java.io.File) = ZipInputStream(ByteArrayInputStream(verified(file.readBytes()))).use { zip ->
            generateSequence { zip.nextEntry }.associate { it.name to zip.readBytes().decodeToString() }
        }
        try {
            event(today, "今天"); event(today.minusWeeks(20), "二十周前"); event(today.minusWeeks(60), "六十周前")
            // 预算为 0：每次只打两个，但一直往前走，直到给完
            val all = shares(LinkRange(LinkSpan.All))
            var index = packs.prepare("a", vectorKeys, all, warm = false, budget = 0)
            assertTrue(index.more)
            assertEquals(index.specs.take(2), index.packs.map { it.spec })
            assertEquals(index.specs.count { it.kind == "digest" }, index.sync(emptySet()).weeks.size)
            var rounds = 1
            while (index.more) { val before = index.packs.size; index = packs.prepare("a", vectorKeys, all, warm = false, budget = 0); assertTrue(index.packs.size > before); rounds++ }
            assertTrue(rounds > 5)
            // 最近 14 周都在，更早的只有真有记录的两周
            val weeks = index.specs.filter { it.kind == "digest" }
            assertEquals(16, weeks.size)
            assertTrue(today.minusWeeks(60) in weeks.last().from..weeks.last().to)
            val list = JSONObject(verified(packs.updates("a", vectorKeys, index).readBytes()).decodeToString())
            assertFalse(list.getBoolean("more"))
            // 换小范围：同一周的编号不变，不用重新下载；更早的待办也不再给
            val month = packs.prepare("a", vectorKeys, shares(LinkRange(LinkSpan.Month)), warm = false)
            assertEquals(5, month.specs.count { it.kind == "digest" })
            val known = index.packs.map { it.id }.toSet()
            assertTrue(month.packs.filter { it.spec.kind != "library" }.all { it.id in known })
            val todos = unzip(packs.materialize("a", vectorKeys, month, month.packs.first { it.spec.kind == "library" })!!).getValue("todos.md")
            assertTrue(todos.contains("待办今天") && !todos.contains("周前"))
            // 从某天开始：这一周里更早的几天不能出现
            val since = today.minusWeeks(20)
            event(since.minusDays(1), "前一天")
            val custom = packs.prepare("a", vectorKeys, shares(LinkRange(LinkSpan.Since, since)), warm = false)
            assertEquals(since, custom.specs.first { it.kind == "library" }.from)
            assertTrue(custom.specs.all { it.from >= since })
            for (pack in custom.packs) for ((name, text) in unzip(packs.materialize("a", vectorKeys, custom, pack)!!))
                assertFalse("${pack.spec} $name", text.contains("前一天") || name.contains(since.minusDays(1).toString()))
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
