package app.resound.digest

import app.resound.prompts.BuiltinPromptTemplates
object DigestBatches {
        const val MAX_LINES = 600
        /** 官方服务整理先思考、输出上限更大；按真实录音评测，同一轮不再切碎、每批这么大时质量不降、请求减少 */
        const val OFFICIAL_MAX_LINES = 400
        const val OFFICIAL_MAX_CHARS = 20_000
        const val MAX_FORMAT_FAILURES = 3
        val PROBE_SYSTEM get() = BuiltinPromptTemplates.render("probe.digest_system")
        val PROBE_USER get() = BuiltinPromptTemplates.render("probe.digest_user")
        const val MAX_BATCH_CHARS = 40_000
        /** 每句除正文外的编号、时间、说话人（如“[123] 12:34:56 说话人1：”）约 20 字，留点余量 */
        const val LINE_OVERHEAD_CHARS = 30

        fun <T> batches(lines: List<T>, maxChars: Int = MAX_BATCH_CHARS, maxLines: Int = MAX_LINES,
                        start: ((T) -> Long)? = null, text: (T) -> String): List<List<T>> =
            batchesByLength(lines, maxChars, maxLines, start) { text(it).length }

        fun <T> batchesByLength(lines: List<T>, maxChars: Int, maxLines: Int,
                                start: ((T) -> Long)?, length: (T) -> Int): List<List<T>> {
            require(maxChars > 0)
            val chunks = mutableListOf<MutableList<T>>()
            var chars = 0
            for (line in lines) {
                val size = length(line) + LINE_OVERHEAD_CHARS
                if (size > MAX_BATCH_CHARS) throw DigestBatchLimitException()
                if (chunks.isEmpty() || chunks.last().size >= maxLines || chars + size > maxChars) {
                    // 满了：有时间就在这批最后三成里停顿最长处切，少把一场对话从中间切开（切开的两段整理后合不回来）
                    val carry = if (start != null && chunks.isNotEmpty()) tailAfterLongestPause(chunks.last(), start) else emptyList()
                    repeat(carry.size) { chunks.last().removeAt(chunks.last().lastIndex) }
                    chunks += carry.toMutableList(); chars = carry.sumOf { length(it) + LINE_OVERHEAD_CHARS }
                    if (chunks.last().isNotEmpty() && (chunks.last().size >= maxLines || chars + size > maxChars)) {
                        chunks += mutableListOf<T>(); chars = 0
                    }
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

        /** 零碎对话合成一次请求的上限（含每句开销）。再大就更容易超时、被截断，所以只合小段，长对话照旧单独一批 */
        const val MERGE_MAX_CHARS = 6_000
        /** 新原话不到这么多（含每句开销）先攒着，最多攒 [HOLD_MAX_MS] */
        const val HOLD_MIN_CHARS = 1_500
        const val HOLD_MAX_MS = 60 * 60_000L

        fun <T> size(lines: List<T>, text: (T) -> String): Int = lines.sumOf { text(it).length + LINE_OVERHEAD_CHARS }

        /** 攒多些再整理：字数少、最早一句说完还不到一小时。只看原话本身，重启、删改都不会让它一直等下去。 */
        fun <T> tooFew(lines: List<T>, now: Long, end: (T) -> Long, text: (T) -> String): Boolean =
            tooFewByLength(lines, now, end) { text(it).length }

        fun <T> tooFewByLength(lines: List<T>, now: Long, end: (T) -> Long, length: (T) -> Int): Boolean =
            lines.isNotEmpty() && lines.sumOf { length(it) + LINE_OVERHEAD_CHARS } < HOLD_MIN_CHARS && now - lines.minOf(end) < HOLD_MAX_MS

        /** 同一天里相邻的小段合成一批；一段对话不会因此被拆开。[day] 不同不合，原话时间只显示时分秒。 */
        fun <T, D> mergeSmall(sessions: List<List<T>>, maxLines: Int, maxChars: Int, day: (T) -> D, text: (T) -> String): List<List<T>> =
            mergeSmallByLength(sessions, maxLines, maxChars, day) { text(it).length }

        fun <T, D> mergeSmallByLength(sessions: List<List<T>>, maxLines: Int, maxChars: Int, day: (T) -> D, length: (T) -> Int): List<List<T>> {
            fun chars(lines: List<T>) = lines.sumOf { length(it) + LINE_OVERHEAD_CHARS }
            val out = mutableListOf<List<T>>()
            for (session in sessions) {
                if (session.isEmpty()) continue
                val last = out.lastOrNull()
                if (last != null && day(last.first()) == day(session.last()) && last.size + session.size <= maxLines &&
                    chars(last) + chars(session) <= minOf(maxChars, MERGE_MAX_CHARS)) out[out.lastIndex] = last + session
                else out += session
            }
            return out
        }

        /** 按时间间隔分段 */
        fun <T> sessions(lines: List<T>, gapMillis: Long, start: (T) -> Long, end: (T) -> Long): List<List<T>> {
            val out = mutableListOf<MutableList<T>>()
            var latestEnd = Long.MIN_VALUE
            for (line in lines) {
                val current = out.lastOrNull()
                if (current != null && start(line) - latestEnd <= gapMillis) {
                    current += line
                    latestEnd = maxOf(latestEnd, end(line))
                } else {
                    out += mutableListOf(line)
                    latestEnd = end(line)
                }
            }
            return out
        }
}
