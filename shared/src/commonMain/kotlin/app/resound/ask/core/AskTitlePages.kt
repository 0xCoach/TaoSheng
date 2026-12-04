package app.resound.ask.core

import app.resound.net.Obj

/** 与 SQL 的 ORDER BY time DESC, id DESC 一致；无标记时间排在最后。 */
internal data class StarCursor(val time: Long?, val id: Long) : Comparable<StarCursor> {
    override fun compareTo(other: StarCursor) = compareValues(time, other.time).takeIf { it != 0 }
        ?: id.compareTo(other.id)

    fun wire() = "v1.${time?.toString(36).orEmpty()}.${id.toString(36)}"
    fun legacy() = "${time ?: ""}/$id"

    companion object {
        fun parse(raw: String): StarCursor? {
            val versioned = raw.startsWith("v1.")
            val radix = if (versioned) 36 else 10
            val parts = if (versioned) raw.removePrefix("v1.").split('.') else raw.split('/')
            if (parts.size != 2) return null
            val time = if (parts[0].isEmpty()) null else parts[0].toLongOrNull(radix) ?: return null
            return StarCursor(time, parts[1].toLongOrNull(radix) ?: return null)
        }
    }
}

/** 只有本页贡献了新主键且下一位置严格向后时才续读。返回值表示读到了自然末页。 */
internal suspend fun collectTitlePages(
    first: Obj, key: String, accept: (Obj) -> Boolean, next: suspend (String) -> Obj,
): Boolean {
    val ids = mutableSetOf<Long>()
    var page = first
    var previous: StarCursor? = null
    while (true) {
        val before = ids.size
        for (row in page.rows(key)) {
            if (!row.has("id") || !ids.add(row.getLong("id"))) continue
            if (!accept(row)) return false
        }
        val cursor = page.opt("nextCursor") as? String ?: return ids.size > before || previous == null
        val position = StarCursor.parse(cursor) ?: return false
        if (ids.size == before || previous != null && position >= previous) return false
        previous = position
        page = next(cursor)
    }
}
