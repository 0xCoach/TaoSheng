package app.resound.review

import app.resound.ask.AskSource
import app.resound.ask.core.*
import app.resound.ask.sources.*
import org.json.JSONArray
import java.time.LocalDate

internal fun SourceDatabase.reviews(): AskSourceProvider {
    val info = AskSourceInfo("reviews", "每日与每周回顾", "提供按日期与类型保存的回顾正文摘要",
        setOf("reviews"), "endDate", "index_reviews_endDate",CollectionMode.OnDemand, setOf("review"))
    val records = RecordSource(info, zone, { null }, { null }) { range, accept ->
        val from = range.from?.take(10) ?: "0001-01-01"
        val until = range.to?.take(10) ?: "9999-12-31"
        // 周回顾覆盖七个自然日；使用结束日期索引找出与窗口相交的两类回顾。
        val upper = range.to?.let { LocalDate.parse(until).plusDays(6).toString() } ?: until
        scan("""SELECT id,type,startDate,endDate,brief,sectionsJson FROM reviews WHERE endDate BETWEEN ? AND ?
            AND startDate<=? ORDER BY (startDate=endDate) DESC,endDate DESC,id DESC""", arrayOf(from, upper, until)) { c ->
            val at = AskTime.timestamp(c.text(2), false, zone)
            val title = if (c.text(2) == c.text(3)) "日回顾" else "周回顾"
            val sections = JSONArray(c.text(5).ifBlank { "[]" })
            val paragraphs = buildList {
                for (i in 0 until sections.length()) {
                    val section = sections.optJSONObject(i) ?: continue
                    val lines = section.optJSONArray("lines") ?: continue
                    val content = (0 until lines.length()).mapNotNull { lines.opt(it) as? String }.filter(String::isNotBlank)
                    if (content.isEmpty()) continue
                    val label = (section.opt("title") as? String).orEmpty()
                    add((if (label.isBlank()) "" else "$label：") + content.joinToString("\n"))
                }
            }
            val brief = c.text(4).ifBlank { paragraphs.firstOrNull().orEmpty() }
            val body = (listOf(c.text(4)) + paragraphs).filter(String::isNotBlank).joinToString("\n")
            accept(Observation(AskSource("review", c.getLong(0), at, title,
                "${c.text(2)} 至 ${c.text(3)} $body".take(900)), brief = brief, fields = app.resound.net.Obj().put("start", "${c.text(2)} 00:00").put("end", "${c.text(3)} 23:59")))
        }
    }
    return object : AskSourceProvider by records {
        override suspend fun daySummary(day: kotlinx.datetime.LocalDate) = records.firstBrief(day)
    }
}
