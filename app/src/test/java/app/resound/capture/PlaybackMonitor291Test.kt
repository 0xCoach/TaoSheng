package app.resound.capture

import app.resound.audio.PlaybackConfigSnapshot
import app.resound.audio.PlaybackState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackMonitor291Test {
    private val idle = PlaybackState(false, false)
    private val speaker = PlaybackState(true, true)
    private val headset = PlaybackState(true, false)

    @Test fun callbacksPublishStartRouteChangesAndStopWithoutWaitingForFallback() = runTest {
        val changes = Channel<Unit>(Channel.CONFLATED)
        val observed = mutableListOf<PlaybackState>()
        var sample = observation(idle, false)
        var reads = 0
        backgroundScope.launch {
            playbackUpdates(changes) { reads++; sample }.map { it.state }.distinctUntilChanged().collect { observed += it }
        }
        runCurrent()
        advanceTimeBy(10_000)
        assertEquals(1, reads)
        for (state in listOf(speaker, headset, speaker, idle)) {
            sample = observation(state, true) // 停播后配置仍可能挂着
            changes.trySend(Unit)
            runCurrent()
            assertEquals(state, observed.last())
        }
        assertEquals(listOf(idle, speaker, headset, speaker, idle), observed)
        assertEquals(5, reads)
    }

    @Test fun shortSettlingCatchesDelayedStartThenSlowFallbackCatchesMissingStopEvent() = runTest {
        val changes = Channel<Unit>(Channel.CONFLATED)
        val observed = mutableListOf<PlaybackState>()
        var sample = observation(idle, true)
        var reads = 0
        backgroundScope.launch {
            playbackUpdates(changes) { reads++; sample }.map { it.state }.distinctUntilChanged().collect { observed += it }
        }
        runCurrent()
        sample = observation(speaker, true)
        advanceTimeBy(500); runCurrent()
        assertEquals(listOf(idle, speaker), observed)
        advanceTimeBy(500); runCurrent()
        assertEquals(3, reads)

        sample = observation(idle, true)
        advanceTimeBy(2_999); runCurrent()
        assertEquals(3, reads)
        advanceTimeBy(1); runCurrent()
        assertEquals(listOf(idle, speaker, idle), observed)
        assertEquals(4, reads)
    }

    private fun observation(state: PlaybackState, hasPlayers: Boolean) = PlaybackObservation(
        state = state,
        speakerRoute = state.speakerPlaying,
        musicActive = state.playing,
        volumeZero = false,
        configs = if (hasPlayers) listOf(PlaybackConfigSnapshot(usage = 1, routedType = null)) else emptyList(),
    )
}
