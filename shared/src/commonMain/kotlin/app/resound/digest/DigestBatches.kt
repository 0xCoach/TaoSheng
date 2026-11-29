package app.resound.digest

object DigestBatches {
        const val MAX_LINES = 600
        /** 官方服务的模型输出上限 8192 token：密集对话 600 句一批会写不完，减半 */
        const val OFFICIAL_MAX_LINES = 300
        const val OFFICIAL_MAX_CHARS = 20_000
        const val MAX_FORMAT_FAILURES = 2
        const val PROBE_SYSTEM = "你是格式检测助手，只输出 JSON。"
        const val PROBE_USER = "请原样返回这个 JSON：{\"ok\":true}"
        const val MAX_BATCH_CHARS = 40_000
        /** 每句除正文外的编号、时间、说话人（如“[123] 12:34:56 说话人1：”）约 20 字，留点余量 */
        const val LINE_OVERHEAD_CHARS = 30

        fun <T> batches(lines: List<T>, maxChars: Int = MAX_BATCH_CHARS, maxLines: Int = MAX_LINES,
                        start: ((T) -> Long)? = null, text: (T) -> String): List<List<T>> {
            require(maxChars > 0)
            val chunks = mutableListOf<MutableList<T>>()
            var chars = 0
            for (line in lines) {
                val size = text(line).length + LINE_OVERHEAD_CHARS
                if (size > MAX_BATCH_CHARS) throw DigestBatchLimitException()
                if (chunks.isEmpty() || chunks.last().size >= maxLines || chars + size > maxChars) {
                    // 满了：有时间就在这批最后三成里停顿最长处切，少把一场对话从中间切开（切开的两段整理后合不回来）
                    val carry = if (start != null && chunks.isNotEmpty()) tailAfterLongestPause(chunks.last(), start) else emptyList()
                    repeat(carry.size) { chunks.last().removeAt(chunks.last().lastIndex) }
                    chunks += carry.toMutableList(); chars = carry.sumOf { text(it).length + LINE_OVERHEAD_CHARS }
                    if (chunks.last().size >= maxLines || chars + size > maxChars) { chunks += mutableListOf<T>(); chars = 0 }
                }
                chunks.last() += line; chars += size
            }
            return chunks
        }

        /** 最后三成里停顿最长处之后的那些句子；没有明显停顿（不到 5 秒）就不挪 */
        private fun <T> tailAfterLongestPause(chunk: List<T>, start: (T) -> Long): List<T> {
            if (chunk.size < 10) return emptyList()
            val from = maxOf(1, chunk.size * 7 / 10)
            val cut = (from until chunk.size).maxByOrNull { start(chunk[it]) - start(chunk[it - 1]) } ?: return emptyList()
            return if (start(chunk[cut]) - start(chunk[cut - 1]) >= 5_000) chunk.subList(cut, chunk.size).toList() else emptyList()
        }

        /** 按时间间隔分段 */
        fun <T> sessions(lines: List<T>, gapMillis: Long, start: (T) -> Long, end: (T) -> Long): List<List<T>> {
            val out = mutableListOf<MutableList<T>>()
            for (line in lines) {
                val current = out.lastOrNull()
                if (current != null && start(line) - current.maxOf { end(it) } <= gapMillis) current += line
                else out += mutableListOf(line)
            }
            return out
        }
}
