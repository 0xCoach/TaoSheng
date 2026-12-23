package app.resound.capture

import app.resound.quick.QuickPrefsRules

internal fun CaptureTilePolicy.click(controller: CaptureController, lastPauseMinutes: Int = QuickPrefsRules.DEFAULT_PAUSE) = when (action(controller.status.value.state)) {
    CaptureTilePolicy.Action.Pause -> controller.pause(QuickPrefsRules.pauseMinutes(lastPauseMinutes))
    CaptureTilePolicy.Action.Resume -> controller.resume()
    CaptureTilePolicy.Action.Start -> controller.start()
}

internal fun CaptureTilePolicy.subtitle(status: CaptureStatus, offsetSeconds: Int = 0): String =
    // 卡 343：自定义暂停可以超过一天，只写时刻会误会成今天
    status.pausedUntil?.takeIf { action(status.state) == CaptureTilePolicy.Action.Resume && moreThanADay(it) }
        ?.let { "已暂停到 ${app.resound.ui.verify.formatUpcoming(it)}" }
        ?: subtitle(status.state, status.pausedUntil, offsetSeconds)

internal fun moreThanADay(at: Long, now: Long = System.currentTimeMillis()) = at < Long.MAX_VALUE / 2 && at - now > 86_400_000L
