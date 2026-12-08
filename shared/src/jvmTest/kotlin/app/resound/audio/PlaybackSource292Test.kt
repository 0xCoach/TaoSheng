package app.resound.audio

import app.resound.capture.SpeechSegmenter
import app.resound.capture.CaptureTuning
import app.resound.screentime.DevicePlayback
import app.resound.transcribe.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class PlaybackSource292Test {
    private val now = 100_000L
    private val foreground = PlaybackSource("video", PlaybackSourceKind.Foreground)

    @Test fun newestPlayingSessionWinsEvenIfAnotherSessionPausedMoreRecently() {
        val sessions = listOf(
            signal("older", now - 800), signal("paused", now, false), signal("music", now - 100),
        )
        val result = resolvePlaybackSource(sessions, foreground.pkg, now)
        assertEquals(PlaybackAttribution(PlaybackSource("music", PlaybackSourceKind.Session), "music:1"), result)
    }

    @Test fun longPlayingSessionKeepsItsRuleAndPausedSessionYieldsToForeground() {
        // 连续播放很久不再上报状态的会话仍算在播，规则不会中途变
        val playing = listOf(signal("podcast", now - 3_600_000))
        assertEquals(PlaybackSource("podcast", PlaybackSourceKind.Session), resolvePlaybackSource(playing, foreground.pkg, now).source)
        assertEquals(PlaybackSource("podcast", PlaybackSourceKind.Session), resolvePlaybackSource(playing, null, now).source)
        // 暂停但没释放的旧会话不抢来源：亮屏按前台 App，切 App 跟着变
        val paused = listOf(signal("podcast", now - 10, false))
        assertEquals(PlaybackAttribution(foreground), resolvePlaybackSource(paused, foreground.pkg, now))
        assertEquals(PlaybackAttribution(PlaybackSource("shop", PlaybackSourceKind.Foreground)), resolvePlaybackSource(paused, "shop", now))
    }

    @Test fun withoutAnyPlayingSessionOrForegroundTheDefaultApplies() {
        val unknown = resolvePlaybackSource(listOf(signal("podcast", now, false)), null, now)
        assertEquals(PlaybackAttribution(PlaybackSource.Unknown), unknown)
        val prefs = PlaybackPreferences(apps = mapOf("podcast" to PlaybackOverride.Digest))
        assertEquals(PlaybackOverride.NoRecord, prefs.rule(unknown.source.pkg))
    }

    @Test fun attributedRecordingUsesSamePackageForRulesAndLabels() {
        val oldTrack = DevicePlayback("podcast", "播客", "旧标题", null, 0, 100)
        val prefs = PlaybackPreferences(PlaybackMode.Digest, mapOf("video" to PlaybackOverride.Skip))
        val decision = decidePlayback(0, 100, listOf(SpeakerInterval(0, 100, source = foreground)), listOf(oldTrack), prefs)
        assertTrue(decision.skip)
        assertEquals(SentencePlayback(1, true, "video"), sentencePlayback(1, 0, 100, decision.intervals, 100, 100, listOf(oldTrack)))

        val unknown = SpeakerInterval(0, 100, source = PlaybackSource.Unknown)
        val otherPrefs = PlaybackPreferences(PlaybackMode.Transcribe, mapOf("podcast" to PlaybackOverride.NotPlayback))
        assertEquals(100L, decidePlayback(0, 100, listOf(unknown), listOf(oldTrack), otherPrefs).millis)
        assertEquals(SentencePlayback(1, true), sentencePlayback(1, 0, 100, listOf(unknown), 100, 100, listOf(oldTrack)))
    }

    @Test fun preRollRetainsSourcesAcrossAForegroundSwitch() {
        val ranges = mutableListOf<SpeakerInterval>()
        val second = PlaybackSource("shop", PlaybackSourceKind.Foreground)
        val segmenter = SpeechSegmenter(object : SpeechSegmenter.Sink {
            override fun begin(startSample: Long) = Unit
            override fun write(samples: ShortArray) = Unit
            override fun end(endSample: Long, keep: Boolean) = Unit
            override fun speakerRange(fromSample: Long, untilSample: Long, source: PlaybackSource) {
                ranges += SpeakerInterval(fromSample, untilSample, source = source)
            }
        })
        segmenter.accept(ShortArray(8), false, foreground)
        segmenter.accept(ShortArray(8), false, second)
        segmenter.accept(ShortArray(8), true, null)
        assertEquals(listOf(SpeakerInterval(0, 8, source = foreground), SpeakerInterval(8, 16, source = second)), ranges)
    }

    @Test fun wrappedPreRollKeepsPcmAndPlaybackSourcesAligned() {
        val capacity = CaptureTuning.PRE_ROLL_SAMPLES
        val second = PlaybackSource("shop", PlaybackSourceKind.Foreground)
        val ranges = mutableListOf<SpeakerInterval>()
        var preRoll = ShortArray(0)
        var start = -1L
        var playbackSamples = 0L
        val segmenter = SpeechSegmenter(object : SpeechSegmenter.Sink {
            override fun begin(startSample: Long) { start = startSample }
            override fun write(samples: ShortArray) {
                if (samples.size == capacity) preRoll = samples.copyOf()
            }
            override fun playback(samples: Long) { playbackSamples = samples }
            override fun end(endSample: Long, keep: Boolean) = Unit
            override fun speakerRange(fromSample: Long, untilSample: Long, source: PlaybackSource) {
                ranges += SpeakerInterval(fromSample, untilSample, source = source)
            }
        })
        segmenter.accept(ShortArray(capacity - 4) { 1 }, false, foreground)
        segmenter.accept(ShortArray(8) { 2 }, false, second)
        segmenter.accept(ShortArray(4) { 3 }, false, null)
        segmenter.accept(ShortArray(8) { 4 }, true, foreground)

        assertEquals(8L, start)
        assertArrayEquals(ShortArray(capacity - 12) { 1 } + ShortArray(8) { 2 } + ShortArray(4) { 3 }, preRoll)
        assertEquals(listOf(
            SpeakerInterval(8, capacity - 4L, source = foreground),
            SpeakerInterval(capacity - 4L, capacity + 4L, source = second),
            SpeakerInterval(capacity + 8L, capacity + 16L, source = foreground),
        ), ranges)
        assertEquals(capacity + 4L, playbackSamples)
    }

    @Test fun spoolWithoutSavedModeStillUsesDigest() {
        val legacy = Json.decodeFromString<PlaybackSnapshot>("""{"spans":[{"from":0,"until":100}],"preferences":{}}""")
        assertEquals(2, legacy.decide(0, 100, emptyList()).digest)
        val snapshot = PlaybackSnapshot(listOf(SpeakerInterval(0, 100, source = foreground)), PlaybackPreferences())
        val restored = Json.decodeFromString<PlaybackSnapshot>(Json.encodeToString(snapshot))
        assertEquals(snapshot.spans, restored.spans)
        assertEquals(1, restored.decide(0, 100, emptyList()).digest)
    }

    private fun signal(pkg: String, updated: Long, playing: Boolean = true) =
        PlaybackSessionSignal(pkg, "$pkg:1", playing, updated)
}
