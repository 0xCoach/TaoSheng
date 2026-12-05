package app.resound.envsound

import app.resound.data.MemoryEventEntity
import org.junit.Assert.*
import org.junit.Test

class EnvMergeConsistencyTest {
    private fun event(id: Long, from: Long, to: Long) = MemoryEventEntity(id, from, to, "其他", "测试", "", "[]", "[]", null, null, null, false, createdAt = 0, model = "test")

    @Test fun longEventDoesNotLeakFutureSoundsIntoNestedShortEvent() {
        val rows = listOf(
            EnvSoundRow(1, 0, 2, "", "Keep", null, "Rain", "", "", false, false),
            EnvSoundRow(2, 4, 6, "", "Keep", null, "Music", "", "", false, false))
        val result = mergeSounds(listOf(event(3, 6, 8), event(1, 0, 10), event(2, 1, 3)), rows)
        assertEquals(setOf(EnvTag.Rain, EnvTag.Music), result.getValue(1).tags)
        assertEquals(setOf(EnvTag.Rain), result.getValue(2).tags)
        assertFalse(3L in result)
    }

    @Test fun tagsAndSpecialSoundsRequireEnoughDistinctSegments() {
        val rows = (0L until 11).map { i ->
            EnvSoundRow(i, i, i + 1, "", if (i >= 9) "Media" else "Keep", null,
                when (i) { 0L -> "Footsteps,Footsteps,Rain"; 1L -> "Rain"; else -> "" },
                when (i) { 0L -> "Knock,Siren,Siren"; 1L -> "Knock"; else -> "" }, "", false, false,
                reportedWrong = i == 9L)
        }
        val result = mergeSounds(listOf(event(1, 0, 9), event(2, 0, 10), event(3, 0, 11)), rows)
        assertEquals(setOf(EnvTag.Footsteps, EnvTag.Rain), result.getValue(2).tags)
        assertEquals(setOf(EnvTag.Rain), result.getValue(3).tags)
        assertEquals(setOf(SpecialSound.Knock, SpecialSound.Siren), result.getValue(1).sounds)
        assertEquals(setOf(SpecialSound.Knock), result.getValue(2).sounds)
        assertFalse(result.getValue(2).media)
        assertTrue(result.getValue(3).media)
    }
}
