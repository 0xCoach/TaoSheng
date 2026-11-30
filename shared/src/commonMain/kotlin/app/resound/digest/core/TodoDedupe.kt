package app.resound.digest.core

/**
 * 待办去重的兜底：模型偶尔把同一件事在一批里提好几遍，或把已有的待办再提一次。
 * 只管待办和约定：与本批前面的、或已有的未完成/已忽略待办说的是同一件事，就不再新建。
 * 判断用二字组重合度（不调模型、不花钱），两边都有截止时间且相差超过半天的算两件事（“明天七点出门”和“后天七点出门”）。
 */
object TodoDedupe {
    data class Todo(val content: String, val dueAt: Long?)

    private const val THRESHOLD = 0.7
    private const val HALF_DAY = 12L * 3_600_000

    /** 返回要保留的下标（按原顺序）；isTodo 为 false 的一律保留 */
    fun keep(items: List<Todo>, isTodo: List<Boolean>, existing: List<Todo>): List<Int> {
        val seen = existing.map { it to grams(it.content) }.toMutableList()
        return items.indices.filter { i ->
            if (!isTodo[i]) return@filter true
            val item = items[i]
            val g = grams(item.content)
            if (seen.any { (other, og) -> same(item, g, other, og) }) false
            else { seen += item to g; true }
        }
    }

    private fun same(a: Todo, ag: Set<String>, b: Todo, bg: Set<String>): Boolean {
        if (ag.isEmpty() || bg.isEmpty()) return false
        if (a.dueAt != null && b.dueAt != null && kotlin.math.abs(a.dueAt - b.dueAt) > HALF_DAY) return false
        return (ag intersect bg).size.toDouble() / minOf(ag.size, bg.size) >= THRESHOLD
    }

    internal fun grams(text: String): Set<String> {
        val s = text.filter { it.isLetterOrDigit() }.removePrefix("我").lowercase()
        if (s.length < 2) return emptySet()
        return (0 until s.length - 1).map { s.substring(it, it + 2) }.toSet()
    }
}
