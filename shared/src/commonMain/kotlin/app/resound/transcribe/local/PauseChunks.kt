package app.resound.transcribe.local

import app.resound.voiceprint.SpeakerTurns
import kotlin.math.sqrt

/**
 * 把一段录音切成交给识别模型的小块。
 *
 * 卡 222：不再按说话人切（一换人就切会碎成平均 4 秒一块），整段只按停顿切：
 * 快到 [TARGET] 时在前 5 秒里找最后一个停顿；找不到就往后找，最晚到 [LIMIT]；
 * 还没有才在最安静处硬切，并让后一块重叠 1 秒防丢字。说话人由 [TurnTags] 按每个字的时间贴回去。
 * 实测（AliMeeting 8 场 × 6 分钟）：错字率不变，块数 779 → 153，识别时间约减半。
 */
object PauseChunks {
    /** 目标长度：15～20 秒之间实测最好 */
    const val TARGET = 20 * 16000
    /** 硬上限：NPU 一次只能看 30 秒，留 2 秒余量 */
    const val LIMIT = 28 * 16000
    data class Chunk(val start: Int, val end: Int, val speaker: Int?, val overlapSamples: Int = 0, val groupStart: Int = start)

    private const val SEARCH = 5 * 16000
    private data class Pauses(val first: Int?, val last: Int?, val quiet: Int)

    /** 仅需首尾两个停顿。向前找时，顺便在末 5 秒中选出硬切点。 */
    private fun pauses(pcm: ShortArray, from: Int, until: Int, offset: Int = 0): Pauses {
        var first: Int? = null
        var last: Int? = null
        var silenceStart = -1
        var quiet = until - 320
        var quietEnergy = Double.MAX_VALUE
        fun close(end: Int) {
            if (silenceStart < 0 || end - silenceStart < 3200) return
            val middle = offset + silenceStart + (end - silenceStart) / 2
            if (first == null) first = middle
            last = middle
        }
        var at = from
        while (at < until) {
            val end = minOf(at + 320, until)
            var energy = 0.0
            for (i in at until end) { val x = pcm[i] / 32768.0; energy += x * x }
            val rms = sqrt(energy / (end - at))
            if (at >= until - SEARCH && rms <= quietEnergy) { quietEnergy = rms; quiet = at + (end - at) / 2 }
            if (rms < 0.006) { if (silenceStart < 0) silenceStart = at }
            else { close(at); silenceStart = -1 }
            at = end
        }
        close(until)
        return Pauses(first, last, offset + quiet)
    }

    fun split(pcm: ShortArray, turns: List<SpeakerTurns.Turn>): List<Chunk> =
        splitTurns(turns) { from, until -> pauses(pcm, from, until) }

    /** 文件输入只读 15～20 秒，实际需要继续寻找停顿时才读 20～28 秒。 */
    fun splitWindowed(size: Int, read: (start: Int, target: ShortArray, count: Int) -> Unit): List<Chunk> {
        require(size >= 0)
        if (size == 0) return emptyList()
        if (size <= TARGET) return listOf(Chunk(0, size, null))
        val buffer = ShortArray(maxOf(SEARCH, LIMIT - TARGET))
        return splitTurns(listOf(SpeakerTurns.Turn(0, size, null))) { from, until ->
            val count = until - from
            read(from, buffer, count)
            pauses(buffer, 0, count, offset = from)
        }
    }

    private inline fun splitTurns(turns: List<SpeakerTurns.Turn>, scan: (Int, Int) -> Pauses): List<Chunk> = buildList {
        for (turn in turns) {
            var start = turn.start; var overlap = 0
            while (turn.end - start > TARGET) {
                val back = scan(start + TARGET - SEARCH, start + TARGET).last
                val cut: Int; val hard: Boolean
                if (back != null) { cut = back; hard = false }
                else if (turn.end - start <= LIMIT) break
                else {
                    // 两段搜索边界均对齐 320 样本帧，硬切在同一遍扫描中完成。
                    val forward = scan(start + TARGET, start + LIMIT)
                    cut = forward.first ?: forward.quiet
                    hard = forward.first == null
                }
                add(Chunk(start, cut, turn.speaker, overlap, turn.start))
                overlap = if (hard) 16000 else 0
                start = cut - overlap
            }
            if (turn.end > start) add(Chunk(start, turn.end, turn.speaker, overlap, turn.start))
        }
    }

    /** 整段录音一起切，不看说话人 */
    fun split(pcm: ShortArray): List<Chunk> = split(pcm, listOf(SpeakerTurns.Turn(0, pcm.size, null)))
}

/** 按时间查说话人：识别出的每个字落在哪段说话人区间，就标成谁 */
class TurnTags(turns: List<ResumeTurn>, private val speakers: Boolean) {
    private val turns = turns.sortedBy { it.start }
    private fun turnAt(sample: Int): ResumeTurn? {
        if (turns.isEmpty()) return null
        var lo = 0; var hi = turns.lastIndex
        while (lo < hi) { val mid = (lo + hi) / 2; if (turns[mid].end <= sample) lo = mid + 1 else hi = mid }
        return turns[lo]
    }
    private fun tag(t: ResumeTurn?): String? = t?.speaker?.toString() ?: if (speakers && t != null) "uncertain:${t.start}" else null
    /** ms：在整段录音里的毫秒位置 */
    fun at(ms: Long): String? = tag(turnAt((ms * 16).toInt()))
    /** 没有逐字时间时，整块标成占时最长的那个人 */
    fun dominant(start: Int, end: Int): String? {
        val share = linkedMapOf<ResumeTurn, Int>()
        for (t in turns) { val o = minOf(end, t.end) - maxOf(start, t.start); if (o > 0) share[t] = (share[t] ?: 0) + o }
        return tag(share.maxByOrNull { it.value }?.key ?: turnAt(start))
    }
}
