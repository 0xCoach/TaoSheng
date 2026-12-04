package app.resound.night

import app.resound.ask.AskSource
import app.resound.ask.core.*
import app.resound.ask.sources.*
import app.resound.data.readSql
import app.resound.net.Obj
import java.time.LocalDate
import org.json.JSONObject

internal fun SourceDatabase.sleep(access: () -> MissingReason?): RecordSource {
    val info = AskSourceInfo("sleep","睡眠","提供睡眠时间、卧室里的夜间事件、记梦与周报",
        setOf("nights","night_events","night_dreams","night_weeks","night_tag_links","night_tags"),"start","index_nights_start",setOf("night","night_event","night_week","dream"))
    return RecordSource(info, zone, access, { db.readSql("SELECT MAX(date) FROM nights") { if (it.step()) it.text(0).ifBlank { null } else null } }) { range, accept ->
        val args = arrayOf(range.start(zone), range.end(zone))
        var more = true
        scan("""SELECT n.id,n.start,n.payload,
            (SELECT group_concat(t.name) FROM night_tag_links l JOIN night_tags t ON t.id=l.tagId WHERE l.nightId=n.id AND l.state='on')
            FROM nights n WHERE ${overlap("nights","n.start","n.end")} ORDER BY n.start DESC""", args) { c ->
            val p = JSONObject(c.text(2))
            val times = p.optJSONObject("times")
            val duration = p.optLong("sleepMillis").takeUnless { p.isNull("sleepMillis") }
            val quote = listOfNotNull(times?.let { "入睡 ${time(it.getLong("onset"))}，起床 ${time(it.getLong("wake"))}" },
                duration?.let { "睡眠 ${it / 60000} 分钟" }, p.optString("sentence"), c.text(3)).filter(String::isNotBlank).joinToString("，")
            more = accept(Observation(AskSource("night", c.getLong(0), c.getLong(1), "睡眠", quote.ifBlank { "记录中" }), duration = duration,
                counts = mapOf("talkCount" to p.optLong("talkCount")),
                fields = Obj().put("onset",times?.let { time(it.getLong("onset")) }).put("wake",times?.let { time(it.getLong("wake")) })
                    .put("sleepMs",duration).put("talkCount",p.optInt("talkCount"))))
            more
        }
        if (more) scan("""SELECT id,start,end,kind,payload FROM night_events WHERE ${overlap("night_events","start","end")}
            AND vetoed=0 ORDER BY start DESC""", args) { c ->
            val p = JSONObject(c.text(4))
            if (p.optString("feedback") != "No") {
                val kind = when (val raw = c.text(3)) {
                    "SleepTalk" -> if (p.optBoolean("mine")) "疑似梦话" else "夜间人声"
                    "Snore" -> "卧室里的疑似鼾声"
                    "Cough" -> "卧室里的疑似咳嗽或清嗓"
                    "Awake" -> "醒来"
                    "Turn" -> "疑似翻身"
                    "Loud" -> "很响的声音"
                    "Gap" -> "记录中断"
                    "Playback" -> "设备播放"
                    "SnoreBreak" -> "鼾声中断"
                    else -> raw
                }
                more = accept(Observation(AskSource("night_event",c.getLong(0),c.getLong(1),kind,
                    "${time(c.getLong(1))} 至 ${time(c.getLong(2))} $kind ${p.optString("text","")}".take(900)), counts = mapOf(kind to 1L)))
            }
            more
        }
        if (more) scan("""SELECT id,at,payload FROM night_dreams WHERE ${overlap("night_dreams","at","until")} ORDER BY at DESC""",args) { c ->
            more = accept(Observation(AskSource("dream", c.getLong(0), c.getLong(1), "记梦", JSONObject(c.text(2)).optString("text","记梦记录").take(900))))
            more
        }
        if (more) scan("SELECT weekStart,payload FROM night_weeks WHERE weekStart BETWEEN ? AND ? ORDER BY weekStart DESC",
            arrayOf(range.from?.let { LocalDate.parse(it.take(10)).minusDays(6).toString() } ?: "", range.to?.take(10) ?: "9999-12-31")) { c ->
            val at = AskTime.timestamp(c.text(0), false, zone)
            accept(Observation(AskSource("night_week",at,at,"睡眠周报",JSONObject(c.text(1)).optString("markdown").take(900))))
        }
    }
}
