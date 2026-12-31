@file:OptIn(kotlin.time.ExperimentalTime::class)
package app.resound.context

import app.resound.platform.ZoneProvider

import app.resound.envsound.*
import app.resound.location.*
import app.resound.screentime.DevicePlayback
import app.resound.screentime.NamedAppSession
import kotlinx.datetime.*
import kotlin.time.Instant
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 按当地自然日读取；缓存最近 4 天，表更新后失效。查询和聚类均在 IO 线程。 */
class SituationStore(
    private val available: () -> Boolean,
    private val points: suspend (Long, Long) -> List<LocationPoint>,
    private val cachedPlace: suspend (Double, Double) -> Place?,
    private val sounds: suspend (Long, Long) -> List<EnvSoundRow>,
    private val placeRevision: () -> Long = { 0 },
    private val soundRevision: () -> Long = { 0 },
    private val zone: ZoneProvider,
    private val io: kotlinx.coroutines.CoroutineDispatcher,
    private val permissionDenied: (Exception) -> Boolean,
    radians: (Double) -> Double,
    /** 定位记录的最早、最晚时间；没有记录为 null。用来收窄“不限日期”的查询，避免逐日遍历无限范围 */
    private val pointBounds: suspend () -> Pair<Long, Long>? = { null },
    /** [from, until) 内手机前台使用段；不受足迹开关 [available] 约束，由装配层传入，默认空。 */
    appSessions: suspend (Long, Long) -> List<NamedAppSession> = { _, _ -> emptyList() },
    /** [from, until) 内设备播放记录；不受足迹开关约束，默认空。 */
    devicePlayback: suspend (Long, Long) -> List<DevicePlayback> = { _, _ -> emptyList() },
) : SituationLookup {
    private val trackRules = TrackRules(radians)
    private val timeline = TimelineRules(trackRules::meters)
    private val places = DayCache<List<PlaceAt>>()
    private val environments = DayCache<List<EnvSoundRow>>()
    // 构造参数与接口方法同名，转发一份避免同名解析歧义。
    private val appSessionsQuery = appSessions
    private val devicePlaybackQuery = devicePlayback

    override suspend fun dayStays(from: Long, until: Long): List<PlaceAt> = withContext(io) {
        if (until <= from || !available()) return@withContext emptyList()
        try {
            val bounds = if (from == Long.MIN_VALUE || until == Long.MAX_VALUE)
                pointBounds() ?: return@withContext emptyList() else from to (until - 1)
            val lo = maxOf(from,bounds.first)
            val hi = minOf(until,bounds.second + 1)
            if (hi <= lo) return@withContext emptyList()
            days(lo, hi).toList().flatMap { dayPlaces(it) }
                .map { it.copy(start = maxOf(from, it.start), end = minOf(until, it.end)) }
                .filter { it.end > it.start }.toList().sortedBy { it.start }
        } catch (e: Exception) { if (permissionDenied(e)) emptyList() else throw e }
    }

    override suspend fun placeDuring(start: Long, end: Long): PlaceAt? = withContext(io) {
        if (end <= start) return@withContext null
        try {
            if (!available()) return@withContext null
            var best: PlaceAt? = null
            var longest = 0L
            for (day in days(start, end)) for (stay in dayPlaces(day)) {
                val duration = overlap(stay.start, stay.end, start, end)
                if (duration > longest) { best = stay; longest = duration }
            }
            // 用浮点比较避免毫秒取整把不足 1/3 的停留误收进来。
            best.takeIf { longest.toDouble() >= (end - start).toDouble() / 3 }
        } catch (e: Exception) { if (permissionDenied(e)) null else throw e }
    }

    override suspend fun staysAt(placeName: String, from: Long, to: Long): List<PlaceAt> = withContext(io) {
        if (to <= from || placeName.isBlank()) return@withContext emptyList()
        try {
            if (!available()) return@withContext emptyList()
            // 问问不限日期时会传很宽的范围：收窄到有定位记录的那些天
            val bounds = pointBounds()
            if (bounds == null && (from == Long.MIN_VALUE || to == Long.MAX_VALUE)) return@withContext emptyList()
            val (lo, hi) = bounds?.let { (a, b) -> maxOf(from, a) to minOf(to, b + 1) } ?: (from to to)
            if (hi <= lo) return@withContext emptyList()
            val q = placeName.trim()
            buildList {
                for (day in days(lo, hi)) for (stay in dayPlaces(day)) {
                    // “家”对应被认作家的地方；其余按名字包含
                    val match = if (q == "家") stay.home else stay.name.contains(q, ignoreCase = true)
                    if (match && overlap(stay.start, stay.end, from, to) > 0)
                        add(stay.copy(start = maxOf(from, stay.start), end = minOf(to, stay.end)))
                }
            }.sortedBy { it.start }
        } catch (e: Exception) { if (permissionDenied(e)) emptyList() else throw e }
    }

    override suspend fun envDuring(start: Long, end: Long, limit: Int): List<String> = withContext(io) {
        if (end <= start || limit <= 0) return@withContext emptyList()
        val durations = linkedMapOf<String, Long>()
        for (day in days(start, end)) {
            val rows = environments.get(day, soundRevision()) { sounds(day.start, day.end) }
            for (row in rows) {
                val span = row.labelInterval() ?: continue
                // 跨午夜的录音每天只累计本日的交集，不重复计时。
                val duration = overlap(span.first, span.last + 1, maxOf(start, day.start), minOf(end, day.end))
                if (duration <= 0) continue
                val labels = names<EnvTag>(row.tags).map { it.title } + names<SpecialSound>(row.sounds).map { it.title }
                for (label in labels.distinct()) durations[label] = (durations[label] ?: 0L) + duration
            }
        }
        durations.entries.sortedByDescending { it.value }.take(limit).map { it.key }
    }

    override suspend fun appSessions(from: Long, until: Long): List<NamedAppSession> = withContext(io) {
        if (until <= from) return@withContext emptyList()
        appSessionsQuery(from, until)
    }

    override suspend fun devicePlayback(from: Long, until: Long): List<DevicePlayback> = withContext(io) {
        if (until <= from) return@withContext emptyList()
        devicePlaybackQuery(from, until)
    }

    private suspend fun dayPlaces(day: Day): List<PlaceAt> = places.get(day, placeRevision()) {
        val track = trackRules.day(points(day.start, day.end))
        val groups = timeline.groups(track.stays, day.start)
        // 用现有 resolver 的手动名优先规则；绝不调用 resolve（会联网）。
        val names = groups.associate { (it.lat to it.lng) to cachedPlace(it.lat, it.lng) }
        timeline.groups(track.stays, day.start) { lat, lng -> names[lat to lng]?.home == true }
            .flatMap { group ->
                val place = names[group.lat to group.lng]
                val name = place?.name?.takeIf { it.isNotBlank() }
                    ?: place?.address?.takeIf { it.isNotBlank() } ?: "某地"
                group.stays.map { PlaceAt(name, group.home, it.start, it.end) }
            }.sortedBy { it.start }
    }

    private data class Day(val date: LocalDate, val zone: TimeZone) {
        val start = date.atStartOfDayIn(zone).toEpochMilliseconds()
        val end = date.plus(1, DateTimeUnit.DAY).atStartOfDayIn(zone).toEpochMilliseconds()
    }

    private fun days(start: Long, end: Long): Sequence<Day> {
        val timezone = TimeZone.of(zone.zoneId())
        val first = Instant.fromEpochMilliseconds(start).toLocalDateTime(timezone).date
        return generateSequence(Day(first, timezone)) { Day(it.date.plus(1, DateTimeUnit.DAY), timezone) }.takeWhile { it.start < end }
    }

    private class DayCache<T> {
        private val lock = Mutex()
        private val entries = LinkedHashMap<Day, Pair<Long, T>>()
        suspend fun get(day: Day, revision: Long, read: suspend () -> T): T = lock.withLock {
            // 与原 access-order 映射相同：命中（即使版本已变）也先移到队尾。
            val cached = entries.remove(day)?.also { entries[day] = it }
            cached?.takeIf { it.first == revision }?.let { return@withLock it.second }
            read().also {
                entries[day] = revision to it
                if (entries.size > 4) entries.remove(entries.keys.first())
            }
        }
    }

    private fun overlap(a: Long, b: Long, c: Long, d: Long) = maxOf(0L, minOf(b, d) - maxOf(a, c))
}
