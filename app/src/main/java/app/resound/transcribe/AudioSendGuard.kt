package app.resound.transcribe

import app.resound.data.TranscribeDao
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 每次识别单独创建。重发前仍须检查录音是否存在，同一次识别只登记一次时长。 */
internal fun TranscribeDao.audioSendGuard(segmentId: Long?, record: suspend () -> Unit): suspend () -> Unit {
    val lock = Mutex()
    var recorded = false
    return {
        lock.withLock {
            if (segmentId != null) check(findSegment(segmentId) != null)
            if (!recorded) {
                record()
                recorded = true
            }
        }
    }
}
