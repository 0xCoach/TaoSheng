package app.resound.digest.core

/** 提取项去重按二字组重合度比较内容，两边的截止时间相差超过半天时分别保留。 */
object TodoDedupe {
    data class Todo(val content: String, val dueAt: Long?)

    private const val THRESHOLD = 0.7
    private const val HALF_DAY = 12L * 3_600_000

    /** 返回要保留的下标（按原顺序）；isTodo 为 false 的一律保留 */
    fun keep(items: List<Todo>, isTodo: List<Boolean>, existing: List<Todo>): List<Int> {
        val index = Index<Int>()
        existing.forEach { index.add(it, -1) }
        return items.indices.filter { i -> !isTodo[i] || index.findOrAdd(items[i], i) == null }
    }

    /** 每组保留首个匹配项；调用方可将后续项的归属证据归入该项。 */
    class Index<T : Any> {
        private data class Entry<T>(val todo: Todo, val grams: Set<String>, val value: T)
        private val seen = mutableListOf<Entry<T>>()

        fun add(todo: Todo, value: T) {
            seen += Entry(todo, grams(todo.content), value)
        }

        fun findOrAdd(todo: Todo, value: T): T? {
            val grams = grams(todo.content)
            val match = seen.firstOrNull { same(todo, grams, it.todo, it.grams) }
            if (match == null) seen += Entry(todo, grams, value)
            return match?.value
        }
    }

    private fun same(a: Todo, ag: Set<String>, b: Todo, bg: Set<String>): Boolean {
        if (a.dueAt != null && b.dueAt != null && kotlin.math.abs(a.dueAt - b.dueAt) > HALF_DAY) return false
        if (ag.isEmpty() || bg.isEmpty()) return a.content.isNotBlank() && a.content.trim() == b.content.trim()
        return (ag intersect bg).size.toDouble() / minOf(ag.size, bg.size) >= THRESHOLD
    }

    internal fun grams(text: String): Set<String> {
        val s = text.filter { it.isLetterOrDigit() }.removePrefix("我").lowercase()
        if (s.length < 2) return emptySet()
        return (0 until s.length - 1).map { s.substring(it, it + 2) }.toSet()
    }
}
