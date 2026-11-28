package app.resound.ask.core

import app.resound.net.Obj

internal data class AskEvidenceRequest(val keywords: List<String>, val missing: String, val partial: String) {
    companion object {
        private const val marker = "[补查]"
        val instruction = """
            本机已经预查。证据足够就直接按要求回答。用户要查的事实仍有明确缺口，而且能用新的人名、代号或短词找到时，从行首输出下面这种单行格式，中文键值照用，不加代码围栏或其它说明：
            [补查]{"missing":"缺的具体信息","keywords":["新短词"],"partial":"已能证实的简短回答，附 [^n]；完全没证据则留空"}
            keywords 最多 3 个，每个用具体短词。能顺着已查到的人名或代号继续查时，优先用这些词。只补查一次。缺口无法具体描述或本来无需查记录时，直接回答。
        """.trimIndent()

        private fun unwrapped(text: String) = text.trim().removePrefix("```json").removePrefix("```")
            .removeSuffix("```").trim()

        fun isRequest(text: String) = unwrapped(text).let { start ->
            start.startsWith(marker) || (start.isNotEmpty() && marker.startsWith(start))
        }

        fun hideWhileStreaming(text: String): Boolean {
            val start = text.trimStart()
            return marker.startsWith(start) || start.startsWith(marker) || start.startsWith("```")
        }

        fun parse(text: String): AskEvidenceRequest? = runCatching {
            val obj = Obj(unwrapped(text).removePrefix(marker).trim())
            val missing = (obj.opt("missing") as? String)?.trim().orEmpty()
            val partial = (obj.opt("partial") as? String)?.trim().orEmpty()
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
