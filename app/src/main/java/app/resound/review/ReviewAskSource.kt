package app.resound.review

import app.resound.ask.AskSource
import app.resound.ask.core.*
import app.resound.ask.sources.*
import app.resound.data.readSql
import java.time.LocalDate

internal fun SourceDatabase.reviews(): RecordSource {
    val info = AskSourceInfo("reviews", "每日与每周回顾", "提供按日期与类型保存的回顾正文摘要",
        setOf("reviews"), "endDate", "index_reviews_endDate",setOf("review"))
    return RecordSource(info, zone, { null }, {
        db.readSql("SELECT MAX(endDate) FROM reviews") { if (it.step()) it.text(0).ifBlank { null } else null }
    }) { range, accept ->
        val from = range.from?.take(10) ?: "0001-01-01"
        val until = range.to?.take(10) ?: "9999-12-31"
        // 周回顾覆盖七个自然日；使用结束日期索引找出与窗口相交的两类回顾。
        val upper = range.to?.let { LocalDate.parse(until).plusDays(6).toString() } ?: until
        scan("""SELECT id,type,startDate,endDate,brief,sectionsJson FROM reviews WHERE endDate BETWEEN ? AND ?
            AND startDate<=? ORDER BY endDate DESC,id DESC""", arrayOf(from, upper, until)) { c ->
            val at = AskTime.timestamp(c.text(2), false, zone)
            val title = "${c.text(1)}回顾"
            accept(Observation(AskSource("review", c.getLong(0), at, title,
                "${c.text(2)} 至 ${c.text(3)} ${c.text(4)} ${c.text(5)}".take(900))))
        }
    }
}
