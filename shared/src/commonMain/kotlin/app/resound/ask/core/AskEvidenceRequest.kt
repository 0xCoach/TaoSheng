package app.resound.ask.core

import app.resound.net.Obj

internal data class AskEvidenceRequest(val keywords: List<String>, val missing: String, val partial: String) {
    companion object {
        private const val marker = "[补查]"
        private const val exampleMissing = "缺的具体信息"
        private const val exampleKeyword = "新短词"
        private val controlLine = Regex("^[\\t ]*\\[补查\\]", RegexOption.MULTILINE)
        val instruction = """
            本机已经预查。证据足够就直接回答。仍有明确缺口时，可先回答有出处的部分，再另起一行按下面格式请求本机补查。补查行不加代码围栏：
            [补查]{"missing":"$exampleMissing","keywords":["$exampleKeyword"],"partial":"已能证实的简短回答，附 [^n]；完全没证据则留空"}
            keywords 最多 3 个，按从具体到宽泛排序。如果已找到关联人名或代号，必须把它单独放在第一项。例如已知由王宁负责而缺提交时间，写 ["王宁","截止"]，避免只搜“最终提交截止时间”。已在前面回答过的部分无需在 partial 重复。只补查一次。
            缺口无法具体描述或本来无需查记录时，直接回答。
        """.trimIndent()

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
