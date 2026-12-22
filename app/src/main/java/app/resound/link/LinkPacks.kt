package app.resound.link

import app.resound.data.CaptureDatabase
import app.resound.data.readSql
import app.resound.platform.HistoricalZones
import app.resound.push.PublicationChanges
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

internal data class ShareSelection(val settings: Map<LinkShare, LinkShareState>) {
    val enabled = settings.filterValues { it.on && it.available }.keys
    val closed = settings.filterValues { !it.on }.keys.map { it.title }
    val disabled = settings.filterValues { it.on && !it.available }.keys.map { it.title }
}

internal data class PackInfo(val spec: PackSpec, val id: String, val size: Long) {
    fun json() = spec.describe().put("id", id).put("bytes", size)
}

internal data class LinkIndex(val packs: List<PackInfo>, val covered: Long, val zone: ZoneId, val shares: ShareSelection) {
    fun sync(done: Set<String>, sending: String? = null, fraction: Float = 0f) = LinkSync(
        packs.filter { it.spec.kind == "digest" }.map {
            weekOf(it.spec.from).copy(stage = when (it.id) {
                sending -> WeekStage.Sending
                in done -> WeekStage.Done
                else -> WeekStage.Waiting
            }, progress = if (it.id == sending) fraction else 0f)
        }, packs.count { it.spec.kind == "transcript" && it.id !in done })

    fun updates(link: String) = JSONObject().put("v", 1).put("link", link).put("madeAt", System.currentTimeMillis())
        .put("zone", zone.id).put("coveredUntil", covered).put("closed", JSONArray(shares.closed))
        .put("disabled", JSONArray(shares.disabled)).put("packs", JSONArray(packs.map { it.json() }))
}

/** 只保存版本和包编号，正文缓存随通道清理。低优先级线程在闲置后自行退出。 */
internal class LinkPacks(private val db: CaptureDatabase, private val cache: File, private val metadata: File) {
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

    suspend fun prepare(link: String, keys: LinkKeys, shares: ShareSelection, warm: Boolean): LinkIndex =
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
                val all = packSpecs(today, shares.enabled)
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
                        else -> {
                            val sealed = sealPack(cache, keys, spec.kind, spec.from.toString()) { docs.write(this, link, spec) }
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
                LinkIndex(packs, now, zone, shares)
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
