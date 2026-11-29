package app.resound.digest

import org.junit.Assert.*
import org.junit.Test

class DigestBatchPauseTest {
    private data class L(val at: Long, val text: String = "话")

    @Test fun fullBatchCutsAtLongestPauseInLastThirty() {
        // 20 句一批；第 16 句前停了 60 秒，其余每句隔 2 秒
        val lines = (0 until 30).map { i -> L(i * 2_000L + if (i >= 16) 60_000 else 0) }
        val out = DigestBatches.batches(lines, maxLines = 20, start = { it.at }) { it.text }
        assertEquals(16, out[0].size)
        assertEquals(lines, out.flatten())
    }

    @Test fun noClearPauseKeepsHardCut() {
        val lines = (0 until 30).map { i -> L(i * 2_000L) }
        assertEquals(listOf(20, 10), DigestBatches.batches(lines, maxLines = 20, start = { it.at }) { it.text }.map { it.size })
    }

    @Test fun withoutTimeBehavesAsBefore() {
        val lines = (0 until 30).map { i -> L(i * 2_000L + if (i >= 16) 60_000 else 0) }
        assertEquals(listOf(20, 10), DigestBatches.batches(lines, maxLines = 20) { it.text }.map { it.size })
    }
}
