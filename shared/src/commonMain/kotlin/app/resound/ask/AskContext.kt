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
    private val remaining = previous.filterNot { (old, _) ->
        currentSources.any { it.kind == old.kind && it.id == old.id }
    }
    val sources = currentSources + remaining.map { it.first }
    val previousText = if (remaining.isEmpty()) "" else {
        val rows = Arr()
        remaining.forEachIndexed { index, (_, json) -> rows.put(Obj(json).put("ref", currentSources.size + index + 1)) }
        BuiltinPromptTemplates.render("ask.refreshed_user", "RESULTS" to Obj().put("results", rows).toString())
    }
    val text = listOf(currentText, previousText).filter { it.isNotEmpty() }.joinToString("\n\n")

    fun forFollowUp(value: Boolean?): AskContext = if (value == null) this else
        AskContext(currentText, currentSources, selected, if (value) previous else emptyList(), value)

    internal fun withCurrent(text: String, sources: List<AskSource>) =
        AskContext(text, sources, selected, previous, followUp)
}
