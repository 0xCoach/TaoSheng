package app.resound.quick

import app.resound.capture.CaptureController
import app.resound.capture.CaptureState
import app.resound.capture.CaptureStatus
import app.resound.capture.click
import app.resound.capture.CaptureTilePolicy
import app.resound.topic.TopicKind
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class Quick147Test {
    private val policy = DefaultQuickActionsPolicy()

    @Test fun listeningUsesRememberedDurationAndTopicInMenuAndTile() {
        val entries = policy.entries(ListenState.Listening, TopicState.None, 60, TopicKind.Training)
        // 卡 163：“加待办”任何状态都排第一
        assertEquals(listOf(QuickEntry(QuickAction.AddTodo, "加待办"), QuickEntry(QuickAction.MarkTopic, "记一下"), QuickEntry(QuickAction.Pause, "暂停 1 小时"), QuickEntry(QuickAction.StartTopic, "开始培训专题")), entries)
        var paused = 0
        val controller = object : CaptureController {
            override val status = MutableStateFlow(CaptureStatus(CaptureState.Listening, 0))
            override fun start() = Unit
            override fun stop() = Unit
            override fun pause(minutes: Int) { paused = minutes }
            override fun resume() = Unit
        }
        CaptureTilePolicy.click(controller, 120)
        assertEquals(120, paused)
        assertTrue(policy.entries(ListenState.Stopped, TopicState.None, 30, TopicKind.Call).all { it.label.length <= 10 })
        // 卡 163：通知按钮用短词，避免被截断
        assertEquals("暂停", app.resound.capture.CaptureNotificationPolicy.ongoing("涛声", false, null, "", null, 60).toggle)
        assertEquals("恢复", app.resound.capture.CaptureNotificationPolicy.ongoing("涛声", true, null, "", null, 60).toggle)
    }

    @Test fun sleepNoticeNamesTheKindAndEndsWithTheRecord() {
        val p = app.resound.capture.CaptureNotificationPolicy
        fun text(state: app.resound.night.NightState, kind: app.resound.night.SleepWindowKind) = p.sleep(p.ongoing("涛声", false, null, "", null, 60),
            p.sleepKind(app.resound.night.NightLive(state, null, null, window = app.resound.night.SleepWindow("a", kind, "", true, false, 0, 60)))).text
        assertEquals("午休记录中", text(app.resound.night.NightState.Active, app.resound.night.SleepWindowKind.Nap))
        assertEquals("夜里记录中", text(app.resound.night.NightState.Provisional, app.resound.night.SleepWindowKind.Night))
        assertEquals("后台运行中", text(app.resound.night.NightState.Waiting, app.resound.night.SleepWindowKind.Nap))
    }

    @Test fun runningTopicTakesPriorityOverListeningPause() {
        assertEquals(listOf(QuickEntry(QuickAction.AddTodo, "加待办"), QuickEntry(QuickAction.MarkTopic, "记一下"), QuickEntry(QuickAction.Pause, "暂停专题"),
            QuickEntry(QuickAction.EndTopic, "结束专题")), policy.entries(ListenState.Listening, TopicState.Running, 30, TopicKind.Meeting))
        assertEquals("专题已暂停", QuickText.success(QuickAction.Pause, TopicState.Running, 60, TopicKind.Meeting))
    }

    @Test fun pausedTopicAndListeningResumeSeparatelyAndStaleTopicCannotRun() {
        assertEquals(listOf(QuickEntry(QuickAction.AddTodo, "加待办"), QuickEntry(QuickAction.Resume, "继续专题"), QuickEntry(QuickAction.EndTopic, "结束专题")),
            policy.entries(ListenState.Paused, TopicState.Paused, 30, TopicKind.Meeting))
        assertEquals(QuickEntry(QuickAction.Resume, "现在恢复"), policy.entries(ListenState.Paused, TopicState.None, 30, TopicKind.Meeting)[1])
        assertTrue(QuickExecutionRules.allowed(QuickAction.Resume, 7, 7, ListenState.Paused, TopicState.Paused, 30, TopicKind.Meeting))
        assertFalse(QuickExecutionRules.allowed(QuickAction.Resume, 6, 7, ListenState.Paused, TopicState.Paused, 30, TopicKind.Meeting))
    }
}
