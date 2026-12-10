package app.resound.capture

import android.app.Application
import app.resound.transcribe.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.ZoneOffset

/** 外放提醒的计时与持久化：复查间隔封顶、提醒重启后还在、关掉后不再出现。 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class PlaybackHintsTest {
    private val prefs get() = RuntimeEnvironment.getApplication().getSharedPreferences("playback-hints-test", 0)
    private fun hints() = PlaybackHints(prefs) { ZoneOffset.UTC }
    private val day = 1_796_688_000_000L // 2026-12-08 08:00 UTC

    @Test fun pendingHintSurvivesRestartAndGapsAreCapped() {
        prefs.edit().clear().commit()
        val a = hints()
        a.observe(day, true, "douyin", PlaybackOverride.Digest, false)
        assertEquals(PlaybackHintReason.First, a.pending.value?.reason)
        a.dismiss()
        // 一小时没有复查（进程被挂起）只算 5 秒
        a.observe(day + 3_600_000, true, "douyin", PlaybackOverride.Digest, false)
        val b = hints()
        assertNull(b.pending.value)
        // 第二天：一秒一次复查，累计满 30 分钟出“外放偏长”
        val next = day + 86_400_000
        var at = next
        b.observe(at, true, "douyin", PlaybackOverride.Digest, false)
        repeat(30 * 60) { at += 1_000; b.observe(at, true, "douyin", PlaybackOverride.Digest, false) }
        assertEquals(PlaybackHint("douyin", PlaybackHintReason.Heavy, "2026-12-09"), b.pending.value)
        assertEquals(b.pending.value, hints().pending.value)
        b.turnOff()
        assertNull(hints().pending.value)
    }

    @Test fun stoppedPlaybackDoesNotCountTheSilence() {
        prefs.edit().clear().commit()
        val h = hints()
        h.observe(day, true, "douyin", PlaybackOverride.Digest, false); h.dismiss()
        val next = day + 86_400_000
        h.observe(next, true, "douyin", PlaybackOverride.Digest, false)
        h.observe(next + 1_000, false, null, PlaybackOverride.Digest, false)
        // 停了 40 分钟再放，中间不算外放
        h.observe(next + 2_400_000, true, "douyin", PlaybackOverride.Digest, false)
        h.observe(next + 2_401_000, true, "douyin", PlaybackOverride.Digest, false)
        assertNull(h.pending.value)
    }
}
