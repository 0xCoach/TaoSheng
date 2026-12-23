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
