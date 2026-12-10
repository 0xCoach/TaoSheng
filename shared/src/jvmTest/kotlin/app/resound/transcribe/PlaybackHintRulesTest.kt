package app.resound.transcribe

import org.junit.Assert.*
import org.junit.Test

/** 首页外放提醒：有新情况才出、一天最多一张、关掉或自己改过设置后不再出。 */
class PlaybackHintRulesTest {
    private fun PlaybackHintState.play(pkg: String?, day: String, ms: Long = 1_000, recorded: Boolean = true, decided: Boolean = false) =
        PlaybackHintRules.tick(this, pkg, day, ms, recorded, decided)

    @Test fun firstNewAppAndHeavyEachRaiseOnceAndAtMostOnePerDay() {
        var s = PlaybackHintState().play("douyin", "d1")
        assertEquals(PlaybackHint("douyin", PlaybackHintReason.First, "d1"), s.pending)
        s = PlaybackHintRules.dismissed(s).play("music", "d1")
        assertNull("同一天不出第二张", s.pending)
        s = s.play("music", "d2")
        assertEquals(PlaybackHint("music", PlaybackHintReason.NewApp, "d2"), s.pending)
        s = PlaybackHintRules.dismissed(s).play("douyin", "d3")
        assertNull("提醒过的 App 外放不长就不再提醒", s.pending)
        repeat(30) { s = s.play("douyin", "d3", 60_000) }
        assertEquals(PlaybackHint("douyin", PlaybackHintReason.Heavy, "d3"), s.pending)
        s = PlaybackHintRules.dismissed(s)
        repeat(40) { s = s.play("douyin", "d4", 60_000) }
        assertNull("外放偏长每个 App 只提醒一次", s.pending)
    }

    @Test fun durationResetsEachDayAndOnlyCountsRecordedPlayback() {
        var s = PlaybackHintRules.dismissed(PlaybackHintState().play("douyin", "d0"))
        repeat(20) { s = s.play("douyin", "d1", 60_000) }
        repeat(20) { s = s.play("douyin", "d2", 60_000) }
        repeat(20) { s = s.play("douyin", "d2", 60_000, recorded = false) }
        assertNull(s.pending)
        assertEquals(20 * 60_000L, s.millis["douyin"])
    }

    @Test fun notRecordedOrUserDecidedAppsDoNotRaise() {
        var s = PlaybackHintState().play("douyin", "d1", recorded = false)
        assertNull(s.pending); assertFalse(s.started)
        s = PlaybackHintRules.dismissed(s.play("podcast", "d1", decided = true))
        assertFalse("用户单独设过的 App 不算提醒过", "podcast" in s.apps)
        s = s.play("podcast", "d2", decided = true)
        assertNull(s.pending)
    }

    @Test fun unknownSourceStillGetsTheFirstHint() {
        val s = PlaybackHintState().play(null, "d1")
        assertEquals(PlaybackHint(null, PlaybackHintReason.First, "d1"), s.pending)
        assertNull(PlaybackHintRules.dismissed(s).play(null, "d2").pending)
    }

    @Test fun turnedOffNeverRaisesAgain() {
        var s = PlaybackHintRules.turnedOff(PlaybackHintState().play("douyin", "d1"))
        assertNull(s.pending)
        s = s.play("music", "d2")
        repeat(40) { s = s.play("music", "d3", 60_000) }
        assertNull(s.pending)
    }

    @Test fun defaultMigrationOnlyTouchesNoRecordFromNewInstalls() {
        assertEquals(PlaybackMode.Digest, migratePlaybackDefault(PlaybackMode.NoRecord, NO_RECORD_DEFAULT_SINCE))
        assertEquals(PlaybackMode.NoRecord, migratePlaybackDefault(PlaybackMode.NoRecord, NO_RECORD_DEFAULT_SINCE - 1))
        for (m in PlaybackMode.entries - PlaybackMode.NoRecord) assertEquals(m, migratePlaybackDefault(m, NO_RECORD_DEFAULT_SINCE))
        assertEquals(PlaybackMode.Digest, PlaybackPreferences().mode)
    }
}
