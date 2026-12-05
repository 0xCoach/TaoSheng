package app.resound.transcribe

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class Playback285Test {
    @Test fun exceptionsOverrideEveryDefaultAndUnknownSourcesInheritIt() {
        for (mode in PlaybackMode.entries) {
            val prefs = PlaybackPreferences(mode, PlaybackOverride.entries.associateBy { it.name })
            val inherited = PlaybackOverride.valueOf(mode.name)
            assertEquals(inherited, prefs.rule(null))
            assertEquals(inherited, prefs.rule("unknown"))
            for (rule in PlaybackOverride.entries) {
                assertEquals(if (rule == PlaybackOverride.Default) inherited else rule, prefs.rule(rule.name))
            }
        }
    }

    @Test fun quietMustLastTwoUninterruptedSecondsBeforeRecordingAgain() = runTest {
        val playback = MutableStateFlow(false)
        val pauses = mutableListOf<Boolean>()
        backgroundScope.launch { playback.stablePlaybackPause().toList(pauses) }
        runCurrent()
        playback.value = true
        runCurrent()
        assertEquals(listOf(false, true), pauses)
        playback.value = false
        advanceTimeBy(1_900)
        playback.value = true
        advanceTimeBy(200)
        playback.value = false
        advanceTimeBy(1_999)
        assertEquals(listOf(false, true), pauses)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(false, true, false), pauses)
    }
}
