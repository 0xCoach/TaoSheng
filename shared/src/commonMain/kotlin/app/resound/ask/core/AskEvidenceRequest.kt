package app.resound.ask.core

import app.resound.prompts.BuiltinPromptTemplates
import app.resound.net.Obj

internal data class AskEvidenceRequest(val keywords: List<String>, val missing: String, val partial: String) {
    companion object {
        private const val marker = "[补查]"
        private const val exampleMissing = "缺的具体信息"
        private const val exampleKeyword = "新短词"
        private val controlLine = Regex("^[\\t ]*\\[补查\\]", RegexOption.MULTILINE)
        val instruction = BuiltinPromptTemplates.render("ask.evidence_instruction", "EXAMPLE_MISSING" to exampleMissing, "EXAMPLE_KEYWORD" to exampleKeyword)

        private fun unfinishedMarker(text: String): Boolean {
            val tail = text.substringAfterLast('\n').trimStart()
            return tail.isNotEmpty() && marker.startsWith(tail)
        }

        fun isRequest(text: String) = controlLine.containsMatchIn(text) || unfinishedMarker(text)

        fun visibleText(text: String): String {
            val match = controlLine.find(text)
            val before = when {
                match != null -> text.substring(0, match.range.first)
                unfinishedMarker(text) -> text.substringBeforeLast('\n', "")
                else -> return text
            }
            return before.trimEnd().removeSuffix("```json").removeSuffix("```").trimEnd()
        }

        /** 模型把格式示例原样抄了回来（不是真缺口）：应当作普通回答，去掉补查行。 */
        fun isTemplateEcho(text: String): Boolean = runCatching {
            val match = controlLine.find(text) ?: return false
            val obj = Obj(text.substring(match.range.last + 1).trim().removeSuffix("```").trimEnd())
            val words = obj.optJSONArray("keywords")
            (obj.opt("missing") as? String)?.trim() == exampleMissing ||
                (words != null && (0 until words.length()).any { (words.get(it) as? String)?.trim() == exampleKeyword })
        }.getOrDefault(false)

        fun parse(text: String): AskEvidenceRequest? = runCatching {
            val match = controlLine.find(text) ?: return null
            val obj = Obj(text.substring(match.range.last + 1).trim().removeSuffix("```").trimEnd())
            val missing = (obj.opt("missing") as? String)?.trim().orEmpty()
            val leading = visibleText(text).take(500)
            val partial = leading.takeIf { "[^" in it } ?: (obj.opt("partial") as? String)?.trim().orEmpty()
            val words = obj.getJSONArray("keywords")
            require(words.length() in 1..3 && missing.length in 1..80 && partial.length <= 500)
            val keywords = (0 until words.length()).map { i ->
                val word = (words.get(i) as? String)?.trim().orEmpty()
                require(word.length in 2..32 && word.none(Char::isISOControl))
                word
            }.distinct()
            AskEvidenceRequest(keywords, missing, partial)
        }.getOrNull()
    }
}
