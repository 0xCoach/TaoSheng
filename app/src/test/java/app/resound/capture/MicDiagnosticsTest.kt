package app.resound.capture

import app.resound.audio.CaptureHealth
import app.resound.audio.InputKind
import app.resound.audio.MicSignalHistory
import app.resound.audio.MicYield
import app.resound.audio.OtherInput
import app.resound.data.EventEntity
import org.junit.Assert.*
import org.junit.Test

class MicDiagnosticsTest {
    @Test fun waitsAreCategorizedWithoutExportingAppNamesOrExceptionText() {
        fun event(at: Long, detail: String?) = EventEntity(
            at = at, type = if (detail != null) "MicBusy" else "MicReleased", detail = detail,
            batteryPercent = null, charging = null,
        )
        val result = micEventSummary(listOf(
            event(0, "${MicYield.OTHER_APP}；私密应用名"),
            event(100, null),
            event(200, "${CaptureHealth.ZERO_PCM}，第 1 次重开"),
            event(300, "${CaptureHealth.ZERO_PCM}，第 2 次重开"),
            event(400, null),
            event(500, PhoneMicGate.DETAIL),
            event(600, "Unknown: 私密异常"),
        ))
        assertTrue("被静音或并发录音=1" in result && "连续全零=2" in result)
        assertTrue("系统麦克风关闭=1" in result && "采集异常=1" in result)
        assertTrue("当天配对时长=300ms" in result)
        assertFalse("私密" in result || "麦克风被其他应用占用" in result)
    }

    @Test fun historyRetainsOnlyRecentChangesAndDistinguishesUnknownFromUnmuted() {
        val history = MicSignalHistory()
        fun note(muted: Boolean?, released: Boolean = false) =
            history.note(InputKind.Phone, 1, 0, muted, OtherInput.Unknown, released)
        repeat(30) { note(null) }
        note(false)
        assertEquals(2, history.lines().size)
        assertTrue("silenced=unknown" in history.lines().first())
        repeat(30) { note(it % 2 == 0) }
        note(false, released = true)
        assertEquals(16, history.lines().size)
        assertTrue("已释放" in history.lines().last())
    }
}
