package app.resound.envsound

import app.resound.ask.AskSource
import app.resound.ask.core.*
import app.resound.ask.sources.*

internal fun SourceDatabase.environment(access: () -> MissingReason?) = rows("environment", "环境声音",
    "识别出的环境声音类别、次数和时段", "env_sounds", "startAt",
    """SELECT segmentId,startAt,endAt,tags,sounds,reason,scores FROM env_sounds
        WHERE ${overlap("env_sounds", "startAt", "endAt")} AND reportedWrong=0 ORDER BY startAt DESC""", CollectionMode.Continuous, kinds = setOf("sound"), access = access) { c, bounds ->
    val span = soundInterval(c.text(6), c.getLong(1), c.getLong(2))
        ?.takeIf { it.first < bounds.endExclusive && it.last >= bounds.first }
    val labels = if (span == null) emptyList() else
        names<EnvTag>(c.text(3)).map { it.title } + names<SpecialSound>(c.text(4)).map { it.title }
    val kinds = labels.ifEmpty { listOf(c.text(5)).filter(String::isNotBlank) }
    if (kinds.isEmpty()) null else {
        val start = span?.first ?: c.getLong(1)
        val end = span?.let { it.last + 1 } ?: c.getLong(2)
        val title = kinds.joinToString("、")
        Observation(AskSource("sound", c.getLong(0), start, title, "${time(start)} 至 ${time(end)}，$title"),
            title, minOf(end, bounds.endExclusive) - maxOf(start, bounds.first), groups = kinds.distinct(), counts = kinds.associateWith { 1L }, fields = interval(start,end))
    }
}
