package app.resound.ask.core

import app.resound.net.Arr
import app.resound.net.Obj

enum class AskFilterType(val wire: String) { Text("string"), Flag("boolean") }

data class AskFilter(
    val name: String, val type: AskFilterType, val description: String,
    val label: String, val choices: List<String> = emptyList(), val maxLength: Int = 80,
) {
    fun accepts(value: Any?) = when (type) {
        AskFilterType.Flag -> value is Boolean
        AskFilterType.Text -> value is String && value.isNotBlank() && value.length <= maxLength &&
            (choices.isEmpty() || value in choices)
    }

    fun schema() = Obj().put("type",type.wire).put("description",description).apply {
        if (type == AskFilterType.Text) put("minLength",1).put("maxLength",maxLength)
        if (choices.isNotEmpty()) put("enum",Arr(choices))
    }

    /** 无计划的本地预查只提取明确的筛选表达，剩余文本继续用于关键词检索。 */
    internal fun extract(text: String): Pair<Any, String>? {
        if (this == Starred) {
            val match = marked.find(text) ?: return null
            return true to text.removeRange(match.range)
        }
        val match = Regex(Regex.escape(label) + """\s*[:：=]\s*([^\s，,。；;？?]+)""").find(text) ?: return null
        val value = match.groupValues[1]
        return if (accepts(value)) value to text.removeRange(match.range) else null
    }

    companion object {
        private val marked = Regex("""(?:我(?:自己)?|用户)?(?:标(?:记)?(?:了|为|成|过)?(?:哪些|的)?重点|标星(?:了|的)?(?:事件)?|只看重点)""")
        val Starred = AskFilter("starred_only",AskFilterType.Flag,"只查用户标为重点的事件","重点")
        val Speaker = AskFilter("speaker",AskFilterType.Text,"按说话人名字或原始标签查找","说话人")
        val Place = AskFilter("place",AskFilterType.Text,"按地点名称筛选","地点")
    }
}

private val markingAction = Regex("标(?:记)?(?:了|过|为|成)")

internal fun Obj.withMarkingTime(question: String, dated: Boolean): Obj {
    if (dated && opt("starred_only") == true && !has("time_basis") && markingAction.containsMatchIn(question))
        return Obj(toString()).put("time_basis","marked")
    return this
}
