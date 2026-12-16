package app.resound.transcribe

import app.resound.audio.PlaybackSource
import app.resound.audio.PlaybackSourceKind
import app.resound.screentime.DevicePlayback
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

fun migratePlayback(skip: Boolean?, digest: Boolean?): PlaybackMode = when {
    skip == null && digest == null -> PlaybackPreferences().mode
    digest == true -> PlaybackMode.Digest
    skip == false -> PlaybackMode.Transcribe
    else -> PlaybackMode.Skip
}

class PlaybackSettingsStore(
    initial: PlaybackPreferences,
    private val persist: (PlaybackPreferences) -> Unit,
) : PlaybackSettings {
    private val current = MutableStateFlow(initial)
    override val preferences = current.asStateFlow()

    override fun setDefault(mode: PlaybackMode) = save(current.value.copy(mode = mode))

    override fun setApp(pkg: String, rule: PlaybackOverride) {
        require(pkg.isNotBlank())
        save(current.value.copy(apps = current.value.apps + (pkg to rule)))
    }

    override fun removeApp(pkg: String) = save(current.value.copy(apps = current.value.apps - pkg))

    private fun save(value: PlaybackPreferences) {
        persist(value)
        current.value = value
    }
}

@Serializable
data class SpeakerInterval(
    val from: Long, val until: Long, val remembered: Boolean = false,
    val source: PlaybackSource? = null,
)

data class PlaybackDecision(val intervals: List<SpeakerInterval>, val millis: Long, val skip: Boolean, val digest: Int)

/** 区间为左闭右开、绝对毫秒；采样区间有序且不重叠，同一 App 的重叠记录只计一次。 */
fun decidePlayback(start: Long, end: Long, spans: List<SpeakerInterval>,
                   rows: List<DevicePlayback>, prefs: PlaybackPreferences): PlaybackDecision {
    val durations = mutableMapOf<String?, Long>()
    val kept = mutableListOf<SpeakerInterval>()
    var remembered = false
    for (span in spans) {
        val from = maxOf(start, span.from)
        val until = minOf(end, span.until)
        if (from >= until) continue
        val matches = if (span.source == null) rows.filter { it.from < until && it.until > from } else emptyList()
        val bounds = (listOf(from, until) + matches.flatMap { listOf(maxOf(from, it.from), minOf(until, it.until)) }).distinct().sorted()
        for ((a, b) in bounds.zipWithNext()) {
            val active = if (span.source != null) listOfNotNull(span.source.pkg)
                else matches.filter { it.from < b && it.until > a }.map { it.pkg }.distinct()
            val audible = active.filter { prefs.rule(it) != PlaybackOverride.NotPlayback }
            if (active.isNotEmpty() && audible.isEmpty()) continue
            for (pkg in audible) durations[pkg] = (durations[pkg] ?: 0) + b - a
            if (span.source != null && span.source.pkg == null) durations[null] = (durations[null] ?: 0) + b - a
            remembered = remembered || span.remembered
            val last = kept.lastOrNull()
            if (last?.until == a && last.source == span.source) kept[kept.lastIndex] = last.copy(until = b)
            else kept += SpeakerInterval(a, b, source = span.source)
        }
    }
    val ms = kept.sumOf { it.until - it.from }
    val rule = if (remembered) PlaybackOverride.Digest else prefs.rule(durations.maxByOrNull { it.value }?.key)
    val majority = end > start && ms >= (end - start + 1) / 2
    return PlaybackDecision(kept, ms, majority && rule == PlaybackOverride.Skip,
        if (!majority) 0 else if (rule == PlaybackOverride.Digest) 2 else 1)
}

fun sentencePlayback(id: Long, from: Long, until: Long, spans: List<SpeakerInterval>?,
                     millis: Long, duration: Long, rows: List<DevicePlayback>): SentencePlayback {
    if (millis <= 0) return SentencePlayback(id, false)
    val audible = spans?.filter { it.from < until && it.until > from }
    val attributed = audible?.filter { it.source != null }.orEmpty()
    if (attributed.isNotEmpty()) {
        val byPackage = attributed.groupingBy { it.source?.pkg }.fold(0L) { total, span ->
            total + minOf(until, span.until) - maxOf(from, span.from)
        }
        val pkg = byPackage.maxByOrNull { it.value }?.key ?: return SentencePlayback(id, true)
        val sessionSpans = attributed.filter { it.source?.pkg == pkg && it.source.kind == PlaybackSourceKind.Session }
        val track = rows.asSequence().filter { it.pkg == pkg }.map { row ->
            val overlap = sessionSpans.sumOf { span ->
                (minOf(until, row.until, span.until) - maxOf(from, row.from, span.from)).coerceAtLeast(0)
            }
            row to overlap
        }.maxByOrNull { it.second }?.takeIf { it.second > 0 }?.first
        return SentencePlayback(id, true, track?.name ?: pkg, track?.title)
    }
    fun overlap(row: DevicePlayback): Long {
        val a = maxOf(from, row.from)
        val b = minOf(until, row.until)
        return audible?.sumOf { (minOf(b, it.until) - maxOf(a, it.from)).coerceAtLeast(0) } ?: (b - a).coerceAtLeast(0)
    }
    val match = rows.maxByOrNull(::overlap)?.takeIf { overlap(it) > 0 }
    val playing = audible?.isNotEmpty() ?: (match != null || duration > 0 && millis >= duration)
    return SentencePlayback(id, playing, match?.name, match?.title)
}

@Serializable
data class PlaybackSnapshot private constructor(
    val spans: List<SpeakerInterval>, private val preferences: SavedPreferences,
) {
    constructor(spans: List<SpeakerInterval>, preferences: PlaybackPreferences) :
        this(spans, SavedPreferences(preferences.mode, preferences.apps))

    fun decide(start: Long, end: Long, rows: List<DevicePlayback>) =
        decidePlayback(start, end, spans, rows, PlaybackPreferences(preferences.mode, preferences.apps))

    /** 旧暂存文件省略的 mode 一直表示 Digest。 */
    @Serializable
    private data class SavedPreferences(
        val mode: PlaybackMode = PlaybackMode.Digest, val apps: Map<String, PlaybackOverride> = emptyMap(),
    )
}
