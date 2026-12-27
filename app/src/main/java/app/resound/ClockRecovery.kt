package app.resound

import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.resound.diagnostics.FailureNotes
import app.resound.night.NightWork
import app.resound.review.ReviewScheduler
import app.resound.transcribe.TranscribeScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** 只检查已存在的任务。校时后 KEEP 可能保留按错误日期排到几个月后的任务。 */
internal fun ResoundApp.recoverSchedules(clockChanged: Boolean = false) = scope.launch {
    val manager = WorkManager.getInstance(this@recoverSchedules)
    fun pending(name: String) = manager.getWorkInfosForUniqueWork(name).get()
        .firstOrNull { it.state == WorkInfo.State.ENQUEUED }
    try {
        val now = System.currentTimeMillis()
        // 这两项每 15 分钟执行，留出系统最大退避时间（5 小时）。
        fun stranded(name: String) = pending(name)?.nextScheduleTimeMillis?.let { it > now + 6 * 3_600_000L } == true
        if (stranded(TranscribeScheduler.PIPELINE_PERIODIC)) transcribeScheduler.scheduleFallback(replace = true)
        if (stranded(NightWork.PERIODIC)) NightWork.schedule(this@recoverSchedules, replace = true)
        transcribeScheduler.recoverClock(now)
        val review = pending(ReviewScheduler.NAME) ?: return@launch
        // 已到期的保留补跑机会，正在重试的保留退避。
        val remaining = review.nextScheduleTimeMillis - now
        if (remaining > 26 * 3_600_000L || (remaining > 0 && review.runAttemptCount == 0 &&
                (ReviewScheduler.ALIGNED !in review.tags || clockChanged))) {
            ReviewScheduler(this@recoverSchedules).schedule(AppGraph.review.state.value.dailyAtMinutes, changed = true)
        }
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) { FailureNotes.record("schedule/clock", e) }
}
