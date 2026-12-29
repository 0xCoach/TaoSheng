package app.resound.transcribe.local

import org.junit.Assert.*
import org.junit.Test

class DualRecognizerTest {
    @Test fun mapsLanguagePrompts() {
        assertEquals(listOf(0,3,7,4,11,12), LocalAsrLanguage.entries.map(::dualPrompt))
    }
    @Test fun preservesWordsAndFrameTimes() {
        val result = dualResult(intArrayOf(0,0,1,1,2,2,3,3,4,6,5,9),
            listOf("<|en|>", "emotion", "event", "ITN", "▁Hi", "▁there"))
        assertEquals("Hi there", result.text)
        assertEquals("<|en|>", result.lang)
        assertArrayEquals(floatArrayOf(0.12f,0.30f), result.timestamps, 0.00001f)
        assertTrue(dualResult(intArrayOf(),emptyList()).text.isEmpty())
    }
}
