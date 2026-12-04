package app.resound.ask

import app.resound.net.Obj

/** 最近的问答诊断随进程释放，含查询词的明细不写日志或备份。 */
internal object AskObservations {
    private val recent = ArrayDeque<Obj>()

    @Synchronized fun record(question: Obj) {
        if (recent.size == 20) recent.removeFirst()
        recent.addLast(question)
    }

    @Synchronized fun snapshot(): List<String> = recent.map(Obj::toString)
}
