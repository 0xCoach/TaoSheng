package app.resound.audio

import app.resound.capture.SpeechSegmenter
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

    @Test fun oldSessionDoesNotStealForegroundAndAppSwitchUpdatesTheResult() {
        val sessions = listOf(signal("podcast", now - 65_001), signal("zero", 0), signal("future", now + 1))
        val first = resolvePlaybackSource(sessions, foreground.pkg, now)
        val next = resolvePlaybackSource(sessions, "shop", now)
        assertEquals(PlaybackAttribution(foreground), first)
        assertEquals(PlaybackAttribution(PlaybackSource("shop", PlaybackSourceKind.Foreground)), next)
    }

    @Test fun withoutPermissionOrAfterSessionExpiryTheDefaultApplies() {
        val sessions = listOf(signal("podcast", now - 65_000))
        assertEquals("podcast", resolvePlaybackSource(sessions, null, now).source.pkg)
        val expired = resolvePlaybackSource(sessions, null, now + 1)
        assertEquals(PlaybackAttribution(PlaybackSource.Unknown), expired)
        val prefs = PlaybackPreferences(apps = mapOf("podcast" to PlaybackOverride.Digest))
        assertEquals(PlaybackOverride.NoRecord, prefs.rule(expired.source.pkg))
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
