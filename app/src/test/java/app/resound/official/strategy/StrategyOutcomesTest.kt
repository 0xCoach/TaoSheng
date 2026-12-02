package app.resound.official.strategy

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class StrategyOutcomesTest {
    private var disk: String? = null
    private var time = 0L
    private fun queue(post: suspend (ByteArray) -> Unit) =
        StrategyOutcomes({ disk }, { disk = it }, post) { time }
    private fun rows() = Json.parseToJsonElement(disk!!).jsonArray
    private fun count() = rows().single().jsonObject.getValue("count").jsonPrimitive.int

    @Test fun failedBatchSurvivesRestartAndConcurrentReportsSurviveAcknowledgement() = runBlocking {
        val offline = queue { error("offline") }
        repeat(3) { offline.report("ask", "v1", "rollout", "ok") }
        assertTrue(runCatching { offline.flush() }.isFailure)
        lateinit var restored: StrategyOutcomes
        restored = queue { payload ->
            assertArrayEquals(disk!!.encodeToByteArray(), payload)
            restored.report("ask", "v1", "rollout", "ok")
        }
        restored.flush()
        assertEquals(1, count())
        queue { }.flush()
        assertTrue(rows().isEmpty())
    }

    @Test fun queueCapsCountsLabelsAndWireSize() = runBlocking {
        val q = queue { bytes ->
            assertTrue(bytes.size <= 16384)
            val batch = Json.parseToJsonElement(bytes.decodeToString()).jsonArray
            assertTrue(batch.size <= 100)
            assertEquals(100, batch.first().jsonObject.getValue("count").jsonPrimitive.int)
        }
        repeat(StrategyOutcomes.MAX_COUNT + 5) { q.report("ask", "v1", "rollout", "ok") }
        assertEquals(StrategyOutcomes.MAX_COUNT, count())
        repeat(StrategyOutcomes.MAX_LABELS + 5) { q.report("ask", "x".repeat(91) + it, "fallback", "format_error") }
        assertEquals(StrategyOutcomes.MAX_LABELS, rows().size)
        q.flush()
    }
}
