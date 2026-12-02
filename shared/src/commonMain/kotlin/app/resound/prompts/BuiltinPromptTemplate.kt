package app.resound.prompts

/** 已登记的内置文本及它允许替换的占位符。 */
class BuiltinPromptTemplate internal constructor(
    val id: String,
    val text: String,
    val placeholders: Set<String>,
    private val trimRenderedIndent: Boolean = false,
) {
    init {
        require(placeholder.findAll(text).map { it.groupValues[1] }.toSet() == placeholders) {
            "内置模板 $id 的占位符清单与正文不一致"
        }
    }

    fun render(vararg values: Pair<String, String>): String {
        if (placeholders.isEmpty() && values.isEmpty()) return if (trimRenderedIndent) text.trimIndent() else text
        val bindings = values.toMap()
        require(bindings.size == values.size && bindings.keys == placeholders) {
            "内置模板 $id 需要的占位符：$placeholders"
        }
        // 只扫描模板原文。插入的记录和自定义要求可以包含字面占位符。
        val rendered = placeholder.replace(text) { bindings.getValue(it.groupValues[1]) }
        return if (trimRenderedIndent) rendered.trimIndent() else rendered
    }

    private companion object {
        val placeholder = Regex("""\{\{([A-Z][A-Z0-9_]*)\}\}""")
    }
}
