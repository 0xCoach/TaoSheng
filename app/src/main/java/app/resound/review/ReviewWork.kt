package app.resound.review

import android.content.Context
import androidx.work.*
import app.resound.AppGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

class ReviewWork(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val repository = AppGraph.review as RoomReviewRepository
        val now = ZonedDateTime.now()
        val minutes = repository.state.value.dailyAtMinutes
        val date = ReviewTime.targetDate(now, minutes)
        val log = applicationContext.getSharedPreferences("review-schedule", Context.MODE_PRIVATE)
        log.edit().putString("last", "应到=${ReviewTime.cutoff(date, minutes, now.zone)} 启动=$now 重试=$runAttemptCount").apply()
        val retry = withReviewForeground { repository.run(date, scheduled = true) }
        log.edit().putString("last", "${log.getString("last", "")} 结束=${ZonedDateTime.now()} 需要重试=$retry").apply()
        if (retry && runAttemptCount < 2) return Result.retry()
        // 只改当前任务的下一轮。设置变更后本任务已取消，不能覆盖新任务。
        val next = ReviewTime.cutoff(date.plusDays(1), repository.state.value.dailyAtMinutes, java.time.ZoneId.systemDefault())
        val request = ReviewScheduler.request().setId(id).setNextScheduleTimeOverride(next.toInstant().toEpochMilli()).build()
        withContext(Dispatchers.IO) { WorkManager.getInstance(applicationContext).updateWork(request).get() }
        return Result.success()
    }
}

class ReviewScheduler(private val context: Context) {
    fun schedule(minutes: Int, changed: Boolean = false) {
        val now = ZonedDateTime.now()
        val delay = delayMinutes(minutes, now)
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(NAME,
            if (changed) ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE else ExistingPeriodicWorkPolicy.KEEP,
            request().setInitialDelay(delay, TimeUnit.MILLISECONDS).build())
    }
    companion object {
        const val NAME = "daily-review"
        internal const val ALIGNED = "review-wall-clock"
        internal fun request() = PeriodicWorkRequestBuilder<ReviewWork>(1, TimeUnit.DAYS)
            .addTag(ALIGNED)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.MINUTES)

        internal fun delayMinutes(minutes: Int, now: ZonedDateTime = ZonedDateTime.now()): Long {
            val date = ReviewTime.targetDate(now, minutes).plusDays(1)
            return Duration.between(now, ReviewTime.cutoff(date, minutes, now.zone)).toMillis()
        }
    }
}
