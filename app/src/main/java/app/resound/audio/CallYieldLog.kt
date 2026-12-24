package app.resound.audio

/** 卡 346：最近几次为普通电话让出麦克风的时间，进问题记录；不含号码等通话内容。 */
internal object CallYieldLog {
    private const val LIMIT = 12
    private val rows = ArrayDeque<String>()
    @Synchronized fun note(step: String, mode: Int, input: InputKind, at: Long = System.currentTimeMillis()) {
        rows.addLast("$at $step mode=$mode input=$input")
        while (rows.size > LIMIT) rows.removeFirst()
    }
    @Synchronized fun lines(): List<String> = rows.toList()
}

/** 卡 372：录音时间和手机时间对不上、重新对时的记录，进问题记录。 */
internal object CaptureClockLog {
    private const val LIMIT = 12
    private val rows = ArrayDeque<String>()
    @Synchronized fun note(driftMillis: Long, input: InputKind, at: Long = System.currentTimeMillis()) {
        rows.addLast("$at 录音时间${if (driftMillis > 0) "偏早" else "偏晚"} ${kotlin.math.abs(driftMillis) / 1000} 秒 input=$input")
        while (rows.size > LIMIT) rows.removeFirst()
    }
    @Synchronized fun lines(): List<String> = rows.toList()
}
