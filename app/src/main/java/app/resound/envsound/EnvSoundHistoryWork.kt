package app.resound.envsound

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.resound.AppGraph
import app.resound.ResoundApp
import app.resound.diagnostics.FailureNotes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class EnvSoundHistoryWork(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext as ResoundApp
        try {
            EnvSoundHistory(app.database, app.getSharedPreferences(EnvSoundHistory.PREFS, Context.MODE_PRIVATE),
                { AppGraph.envSound.settings.value }).run()
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FailureNotes.record("envsound/EnvSoundHistoryWork", e)
            Result.retry()
        }
    }

    companion object {
        internal fun schedule(context: Context) {
            val progress = context.getSharedPreferences(EnvSoundHistory.PREFS, Context.MODE_PRIVATE)
            if (progress.getBoolean(EnvSoundHistory.DONE, false)) return
            WorkManager.getInstance(context).enqueueUniqueWork(EnvSoundHistory.PREFS, ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<EnvSoundHistoryWork>().build())
        }
    }
}
