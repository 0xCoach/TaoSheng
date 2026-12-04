package app.resound.screentime

import app.resound.ask.AskSource
import app.resound.ask.core.*
import app.resound.ask.sources.*
import app.resound.data.readSql

internal fun SourceDatabase.screenSource(
    screen: AskScreenToolsCore, status: suspend (AskDataSource) -> AskPlanningStatus,
): AskSourceProvider {
    val info = AskSourceInfo("screen","手机使用","各 App 的使用时段与时长，以及播放过的内容",
        setOf("screen_events","screen_app_names","screen_pull_state","screen_coverage_gaps","playback_rows"),
        "at","index_screen_events_at_pkg_type_cls",CollectionMode.Continuous, setOf("screen","playback"))
    return RecordSource(info, zone, {
        val state = status(AskDataSource.screen)
        MissingReason.entries.find { it.name == state.reason }
    }, { status(AskDataSource.screen).coverageUntil }) { range, accept ->
        val earliest = range.from?.let { AskTime.timestamp(it,false,zone) } ?: db.readSql(
            "SELECT MIN(at) FROM (SELECT MIN(at) at FROM screen_events UNION ALL SELECT MIN(fromAt) FROM playback_rows)") {
            if (it.step() && !it.isNull(0)) it.getLong(0) else null
        }
        val last = range.to ?: status(AskDataSource.screen).coverageUntil
        if (earliest != null && last != null) {
            var since: Long = earliest
            val end = AskTime.timestamp(last,true,zone)
            var more = true
            while (more && since < end) {
                val until = minOf(end,since + 7 * 86_400_000L)
                val rows = screen.records(since,until)
                if (!rows.enabled) break
                for (s in rows.sessions) {
                    more = accept(Observation(AskSource("screen",s.from,s.from,s.name,
                        "${time(s.from)} 至 ${time(s.until)} 使用 ${s.name}"),s.name,s.until - s.from, fields = interval(s.from,s.until)))
                    if (!more) break
                }
                if (more) for (p in rows.devicePlayback) {
                    more = accept(Observation(AskSource("playback",p.from,p.from,p.name,
                        "${time(p.from)} 至 ${time(p.until)} 设备播放 ${p.name} ${p.title.orEmpty()} ${p.subtitle.orEmpty()}"),
                        "${p.name}设备播放", counts = mapOf("playbacks" to 1L), fields = interval(p.from,p.until)))
                    if (!more) break
                }
                since = until
            }
        }
    }
}
