package app.resound.link

import app.resound.data.CaptureDatabase
import app.resound.data.readSql
import app.resound.platform.HistoricalZones
import app.resound.platform.ZoneHistory
import app.resound.push.PublicationChanges
import app.resound.push.documentBounds
import app.resound.push.documentDate
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal val LinkShare.title get() = when (this) {
    LinkShare.Transcript -> "原话"
    LinkShare.Places -> "位置足迹"
    LinkShare.Sleep -> "睡眠"
    LinkShare.ScreenTime -> "屏幕时间"
}

internal data class ShareSelection(val settings: Map<LinkShare, LinkShareState>, val range: LinkRange = LinkRange()) {
    val enabled = settings.filterValues { it.on && it.available }.keys
    val closed = settings.filterValues { !it.on }.keys.map { it.title }
    val disabled = settings.filterValues { it.on && !it.available }.keys.map { it.title }
}

internal data class PackInfo(val spec: PackSpec, val id: String, val size: Long) {
    fun json() = spec.describe().put("id", id).put("bytes", size)
}

/** [specs] 是范围内的全部，[packs] 是已经准备好、能下载的 */
internal data class LinkIndex(val specs: List<PackSpec>, val packs: List<PackInfo>, val covered: Long, val zone: ZoneId, val shares: ShareSelection) {
    private val ready = packs.associate { it.spec to it.id }
    val more get() = packs.size < specs.size

    fun sync(done: Set<String>, sending: String? = null, fraction: Float = 0f) = LinkSync(
        specs.filter { it.kind == "digest" }.map { spec ->
            val id = ready[spec]
            weekOf(spec.from).copy(from = spec.from, stage = when (id) {
                null -> WeekStage.Waiting
                sending -> WeekStage.Sending
                in done -> WeekStage.Done
                else -> WeekStage.Waiting
            }, progress = if (id != null && id == sending) fraction else 0f)
        }, specs.count { it.kind == "transcript" && ready[it] !in done })

    fun updates(link: String) = JSONObject().put("v", 1).put("link", link).put("madeAt", System.currentTimeMillis())
        .put("zone", zone.id).put("since", specs.first { it.kind == "library" }.from.toString()).put("coveredUntil", covered)
        .put("more", more).put("closed", JSONArray(shares.closed))
        .put("disabled", JSONArray(shares.disabled)).put("packs", JSONArray(packs.map { it.json() }))
}

/** 只保存版本和包编号，正文缓存随通道清理。低优先级线程在闲置后自行退出。 */
internal class LinkPacks(private val db: CaptureDatabase, private val cache: File, private val metadata: File) {
    private companion object {
        /** 转发端等第一段最多 20 秒，留出上传的时间 */
        const val BUDGET = 10_000L
        const val DAY = 86_400_000L
        const val EVENT_BYTES = 460
        const val LINE_BYTES = 20
        const val CHAR_PERCENT = 65
    }
    private val lock = Mutex()
    private val dispatcher = ThreadPoolExecutor(0, 1, 10L, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            task.run()
        }, "link-pack")
    }.asCoroutineDispatcher()
    private val changes = PublicationChanges(db)

    suspend fun clear(forget: String? = null) = lock.withLock {
        cache.deleteRecursively()
        if (forget != null) File(metadata, forget).delete()
    }

    private fun forget(link: String, spec: PackSpec) {
        val file = File(metadata, link)
        runCatching { file.writeText(JSONObject(file.readText()).apply { remove(spec.kind + spec.from) }.toString()) }
            .onFailure { file.delete() }
    }

    fun checkSpace() {
        if ((!cache.isDirectory && !cache.mkdirs()) || cache.usableSpace < 1024 * 1024)
            throw LinkException(LinkError.StorageFull)
    }

    private suspend fun earliest(zones: ZoneHistory): LocalDate? = db.readSql("""SELECT min(at) FROM (
        SELECT min(startAt) AS at FROM memory_events WHERE deleted=0 AND startAt>0
        UNION ALL SELECT min(startAt) FROM transcript_lines WHERE startAt>0)""") { if (it.step() && !it.isNull(0)) it.getLong(0) else null }
        ?.let(zones::documentDate)

    private suspend fun specs(range: LinkRange, enabled: Set<LinkShare>, today: LocalDate, zones: ZoneHistory): List<PackSpec> {
        val start = range.start(today, earliest(zones))
        // 只有比默认范围更早的才逐周查：早年导入过一两次录音的，中间大片空周不用传
        val old = today.minusWeeks(LinkSpan.Quarter.weeks!! - 1L).with(java.time.DayOfWeek.MONDAY)
        val recorded = mutableSetOf<LocalDate>()
        var week = old.minusWeeks(1)
        while (week.plusDays(6) >= start) {
            val from = zones.documentBounds(week).first
            val to = zones.documentBounds(week.plusDays(6)).second
            if (db.readSql("""SELECT EXISTS(SELECT 1 FROM memory_events WHERE startAt>=? AND startAt<? AND deleted=0)
                OR EXISTS(SELECT 1 FROM transcript_lines WHERE startAt>=? AND startAt<?)""", arrayOf(from, to, from, to)) { it.step(); it.getLong(0) } != 0L) recorded += week
            week = week.minusWeeks(1)
        }
        return packSpecs(today, enabled, start) { it in recorded }
    }

    /** 按本机记录估算，不打包。系数来自真实记录打包后的大小。几个范围共用一遍扫描，按天归总后再加。 */
    suspend fun measure(ranges: List<LinkRange>): List<LinkSize> = withContext(dispatcher) {
        val zones = HistoricalZones.history()
        val today = LocalDate.now(ZoneId.systemDefault())
        suspend fun daily(sql: String): List<Pair<Long, Long>> = db.readSql(sql) { buildList { while (it.step()) add(it.getLong(0) to it.getLong(1)) } }
        val events = daily("SELECT startAt/$DAY,count(*)*$EVENT_BYTES FROM memory_events WHERE deleted=0 AND startAt>0 GROUP BY 1")
        val lines = daily("SELECT startAt/$DAY,count(*)*$LINE_BYTES+sum(length(text))*$CHAR_PERCENT/100 FROM transcript_lines WHERE startAt>0 GROUP BY 1")
        val earliest = earliest(zones)
        ranges.map { range ->
            val from = zones.documentBounds(range.start(today, earliest)).first / DAY
            fun List<Pair<Long, Long>>.total() = sumOf { (day, bytes) -> if (day >= from) bytes else 0L }
            LinkSize(events.total(), lines.total())
        }
    }

    /** 编号由内容算出，要先打包才能列出来。范围大时不让对方干等：每次最多花 [budget] 毫秒打包新的，
     * 已经准备好的先列出去，剩下的等它再来取列表时接着准备。 */
    suspend fun prepare(link: String, keys: LinkKeys, shares: ShareSelection, warm: Boolean, budget: Long = BUDGET): LinkIndex =
        withContext(dispatcher) {
            lock.withLock {
                checkSpace()
                val zone = ZoneId.systemDefault()
                val today = LocalDate.now(zone)
                val now = System.currentTimeMillis()
                val zones = HistoricalZones.history()
                val stamp = JSONObject().put("zone", zone.id).put("history", zones.changes.hashCode())
                    .put("shares", shares.enabled.joinToString()).put("version", 1)
                if (LinkShare.Places in shares.enabled) stamp.put("places", db.readSql(
                    "SELECT count(*),max(at),sum(home) FROM location_places") {
                    it.step()
                    "${it.getLong(0)}:${it.getLong(1)}:${it.getLong(2)}"
                })
                val file = File(metadata, link)
                val old = runCatching { JSONObject(file.readText()) }.getOrNull()
                    ?.takeIf { it.optString("stamp") == stamp.toString() }
                val window = changes.seal(old?.optString("token"), ZoneId.of("UTC"))
                val changed = window.days?.flatMapTo(mutableSetOf()) { listOf(it.minusDays(1), it, it.plusDays(1)) }
                val all = specs(shares.range, shares.enabled, today, zones)
                val began = System.nanoTime()
                var sealedCount = 0
                val next = JSONObject().put("stamp", stamp.toString()).put("token", window.token).put("today", today.toString())
                val docs = LinkDocuments(db, zone, now, shares.enabled, zones)
                val packs = mutableListOf<PackInfo>()
                for ((index, spec) in all.withIndex()) {
                    ensureActive()
                    val key = spec.kind + spec.from
                    val cached = old?.optJSONObject(key)?.takeIf {
                        spec.kind != "library" && changed != null && changed.none { it in spec.from..spec.to } &&
                            // 那一周过完以后才打的包才算定稿，最后一天当天打的还会变
                            (spec.to < today && old.optString("today") > spec.to.toString() ||
                                old.optString("today") == today.toString())
                    }
                    val pack = when {
                        cached != null -> PackInfo(spec, cached.getString("id"), cached.getLong("bytes"))
                        warm && index >= 2 -> continue
                        // 当前这一周随时在变，几乎每次都要重打，所以至少打两个才算有进展
                        sealedCount >= 2 && (System.nanoTime() - began) / 1_000_000 >= budget -> continue
                        else -> {
                            val sealed = sealPack(cache, keys, spec.kind, spec.from.toString()) { docs.write(this, link, spec) }
                            sealedCount++
                            PackInfo(spec, sealed.id, sealed.file.length())
                        }
                    }
                    packs.add(pack)
                    next.put(key, pack.json())
                }
                metadata.mkdirs()
                try {
                    file.writeText(next.toString())
                } catch (_: IOException) {
                    throw LinkException(LinkError.StorageFull)
                }
                LinkIndex(all, packs, now, zone, shares)
            }
        }

    /** 关闭后再次开放，只有真正被请求的历史包才需要重建。发生并发修改时绝不用新数据续旧包。 */
    suspend fun materialize(link: String, keys: LinkKeys, index: LinkIndex, pack: PackInfo): File? =
        withContext(dispatcher) {
            lock.withLock {
                checkSpace()
                val file = File(cache, pack.id)
                if (file.isFile && file.length() == pack.size) return@withLock file
                val docs = LinkDocuments(db, index.zone, index.covered, index.shares.enabled)
                val rebuilt = sealPack(cache, keys, pack.spec.kind, pack.spec.from.toString()) { docs.write(this, link, pack.spec) }
                if (rebuilt.id == pack.id) return@withLock rebuilt.file
                // 内容变了但没进变更记录（如地名、睡眠重算）：作废旧编号，下次取列表时给新的，否则会一直说“已更新”
                forget(link, pack.spec)
                null
            }
        }

    suspend fun updates(link: String, keys: LinkKeys, index: LinkIndex): File = lock.withLock {
        checkSpace()
        File(cache, "$link.updates").also { file ->
            file.outputStream().buffered().use { stream ->
                keys.encrypt(stream, randomBytes(16)) { it.write(index.updates(link).toString().toByteArray()) }
            }
        }
    }
}
