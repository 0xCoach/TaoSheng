package app.resound.ask

import app.resound.net.Arr
import app.resound.net.Obj
import app.resound.prompts.BuiltinPromptTemplates

/** 本轮资料使用连续 ref；上一轮仍有效且本轮未查回的记录排在末尾。 */
class AskContext(
    val currentText: String,
    val currentSources: List<AskSource>,
    val selected: Boolean = false,
    val previous: List<Pair<AskSource, String>> = emptyList(),
    val followUp: Boolean? = null,
) {
    private val remaining = if (previous.isEmpty()) emptyList() else {
        val current = currentSources.mapTo(mutableSetOf()) { it.kind to it.id }
        previous.filterNot { (old, _) -> old.kind to old.id in current }
    }
    val sources = currentSources + remaining.map { it.first }
    val previousText = if (remaining.isEmpty()) "" else {
        val rows = Arr()
        remaining.forEachIndexed { index, (_, json) -> rows.put(Obj(json).put("ref", currentSources.size + index + 1)) }
        BuiltinPromptTemplates.render("ask.refreshed_user", "RESULTS" to Obj().put("results", rows).toString())
    }
    val text = listOf(currentText, previousText).filter { it.isNotEmpty() }.joinToString("\n\n")

    /** 批量追加出处时，旧资料的正文、逗号只量一次。只有连续 ref 的位数随新出处变化。 */
    internal fun previousSizeAfterAdding(): (AskSource) -> Int {
        if (remaining.isEmpty()) return { 0 }
        var current = currentSources.size
        var left = remaining.size
        fun digitsThrough(number: Int): Long {
            var first = 1L
            var sum = 0L
            while (first <= number) {
                sum += number - first + 1
                first *= 10
            }
            return sum
        }
        fun digits() = digitsThrough(current + left) - digitsThrough(current)
        var fixed = previousText.length - digits()
        val oldRows = remaining.groupBy({ (source, _) -> source.kind to source.id }, { (_, json) ->
            // 一位占位数字恰好抵消被移除行的一个分隔逗号。最后一行移除时整个资料块消失。
            Obj(json).put("ref", 0).toString().length
        }).toMutableMap()
        return { source ->
            current++
            oldRows.remove(source.kind to source.id)?.let { sizes ->
                left -= sizes.size
                fixed -= sizes.sumOf(Int::toLong)
            }
            if (left == 0) 0 else (fixed + digits()).toInt()
        }
    }

    fun forFollowUp(value: Boolean?): AskContext = if (value == null) this else
        AskContext(currentText, currentSources, selected, if (value) previous else emptyList(), value)

    internal fun withCurrent(text: String, sources: List<AskSource>) =
        AskContext(text, sources, selected, previous, followUp)
}
