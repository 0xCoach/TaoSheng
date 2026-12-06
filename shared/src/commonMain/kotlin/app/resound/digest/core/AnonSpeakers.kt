package app.resound.digest.core

import app.resound.data.readSql
import app.resound.data.writeSql
import app.resound.net.Arr as JSONArray

/**
 * 事件文字里不出现“说话人1”这类匿名标签：它只在同段录音内区分声音，读者无法对应到人，
 * 而部分模型会照抄原话里的标签。程序统一改写，不依赖模型遵守提示词。
 * 未认出的声音里常有负责人本人，所以一般不写“对方”（只有紧跟“我和/我向”等之后的才写）：并列的写“双方”/“几人”；
 * 单独出现的按在这段文字里首次出现的先后写“有人”“另一人”“又一人”，同一标签再次出现写“此人”。
 * “说话人”后面不跟数字的正常用词不动。
 */
object AnonSpeakers {
    private const val LABEL = """说话人\s*\d+"""
    private val group = Regex("""$LABEL(?:\s*(?:与|和|跟|同|及|、|，)\s*$LABEL)+""")
    private val single = Regex(LABEL)
    private val withMe = Regex("""我\s*(?:与|和|跟|同|向|对|给|问|告诉|请|让)\s*说话人\s*(\d+)""")

    fun clean(text: String): String {
        if (!single.containsMatchIn(text)) return text
        val grouped = group.replace(text) { if (single.findAll(it.value).count() == 2) "双方" else "几人" }
        // “我和/我向……”后面的人一定不是负责人，写“对方”；其余不判断是不是负责人
        val names = withMe.findAll(grouped).associateTo(mutableMapOf()) { it.groupValues[1] to "对方" }
        var order = 0
        return single.replace(grouped) { m ->
            val id = m.value.filter(Char::isDigit)
            when (val known = names[id]) {
                "对方" -> "对方"
                null -> NAMES.getOrElse(order++) { NAMES.last() }.also { names[id] = it }
                else -> "此人"
            }
        }
    }

    private val NAMES = listOf("有人", "另一人", "又一人")

    fun clean(points: List<String>): List<String> = points.map(::clean)

    /** pointsJson 字符串数组；解析不了的原样返回 */
    fun cleanJson(json: String?): String? {
        if (json == null || !single.containsMatchIn(json)) return json
        return runCatching { val a = JSONArray(json); JSONArray((0 until a.length()).map { clean(a.optString(it)) }).toString() }.getOrDefault(json)
    }

    fun DigestPrompt.ParsedEvent.withoutAnonSpeakers() = copy(title = clean(title), summary = clean(summary), points = clean(points))

    /** 旧版本已存的事件里也改写一次（含原始版本字段，恢复原文时也不再出现标签）。可重复执行，返回改动条数。 */
    suspend fun cleanStored(db: androidx.room.RoomDatabase): Int {
        val columns = listOf("title", "summary", "pointsJson", "originalTitle", "originalSummary", "originalPointsJson")
        val rows = db.readSql("SELECT id, ${columns.joinToString()} FROM memory_events WHERE " +
            columns.joinToString(" OR ") { "$it GLOB '*说话人*[0-9]*'" }) { s ->
            buildList { while (s.step()) add(s.getLong(0) to columns.indices.map { i -> if (s.isNull(i + 1)) null else s.getText(i + 1) }) }
        }
        var changed = 0
        for ((id, values) in rows) {
            val cleaned = values.mapIndexed { i, v -> if (columns[i].endsWith("Json")) cleanJson(v) else v?.let(::clean) }
            if (cleaned == values) continue
            db.writeSql("UPDATE memory_events SET ${columns.joinToString { "$it = ?" }} WHERE id = ?", (cleaned + id).toTypedArray())
            changed++
        }
        return changed
    }
}
