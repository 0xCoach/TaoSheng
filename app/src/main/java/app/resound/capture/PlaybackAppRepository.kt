package app.resound.capture

import android.content.Context
import android.content.Intent
import app.resound.diagnostics.FailureNotes
import app.resound.screentime.AndroidScreenEventSource
import app.resound.screentime.ScreenTimeReader
import app.resound.screentime.appLabels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.Collator

data class PlaybackApp(val pkg: String, val name: String)

class PlaybackAppRepository internal constructor(
    private val context: Context,
    private val usage: AndroidScreenEventSource,
    private val screenTime: ScreenTimeReader,
    private val now: () -> Long,
) {
    private val history = context.getSharedPreferences("speaker-app-history", Context.MODE_PRIVATE)
    private val historyLock = Any()

    /** 本机可启动的 App。同一包的多个启动入口只显示一次。 */
    suspend fun launchableApps(): List<PlaybackApp> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val activities = pm.queryIntentActivities(launcher, 0)
        val packages = activities.map { it.activityInfo.packageName }.toSet()
        val apps = namedApps(packages)
        val at = now()
        val durations = if (usage.permitted()) foregroundMillis(at - HISTORY_MS, at) else emptyMap()
        val byName = Collator.getInstance()
        apps.sortedWith(compareByDescending<PlaybackApp> { durations[it.pkg] ?: 0L }
            .thenBy(byName) { it.name }.thenBy { it.pkg })
    }

    /** 最近 14 天实际观测到的外放来源，最近一次在前。已卸载的 App 回退显示包名。 */
    suspend fun recentSpeakerApps(): List<PlaybackApp> = withContext(Dispatchers.IO) {
        val at = now()
        val packages = synchronized(historyLock) {
            val entries = history.all.mapNotNull { (pkg, value) -> (value as? Long)?.let { pkg to it } }
            val recent = entries.filter { (_, seen) -> at - seen in 0..HISTORY_MS }
            if (recent.size != entries.size) {
                val expired = entries.filter { (_, seen) -> at - seen > HISTORY_MS }
                val edit = history.edit()
                expired.forEach { (pkg, _) -> edit.remove(pkg) }
                edit.apply()
            }
            recent.sortedWith(compareByDescending<Pair<String, Long>> { it.second }.thenBy { it.first }).map { it.first }
        }
        namedApps(packages)
    }

    internal fun record(pkg: String, at: Long, sourceChanged: Boolean) = synchronized(historyLock) {
        val last = history.getLong(pkg, 0)
        if (sourceChanged || at - last !in 0 until REFRESH_MS) {
            val edit = history.edit().putLong(pkg, at)
            history.all.forEach { (other, seen) ->
                if (other != pkg && seen is Long && at - seen > HISTORY_MS) edit.remove(other)
            }
            edit.apply()
        }
    }

    internal fun forget(from: Long, until: Long) = synchronized(historyLock) {
        val edit = history.edit()
        history.all.forEach { (pkg, seen) -> if (seen is Long && seen >= from && seen < until) edit.remove(pkg) }
        check(edit.commit())
    }

    private fun namedApps(packages: Iterable<String>): List<PlaybackApp> {
        val labels = appLabels(context, packages.toSet())
        return packages.map { PlaybackApp(it, labels[it] ?: it) }
    }

    private suspend fun foregroundMillis(from: Long, until: Long): Map<String, Long> = try {
        val result = screenTime.sessions(from, until)
        if (result.enabled) result.sessions.groupingBy { it.pkg }.fold(0L) { total, span ->
            total + span.until - span.from
        } else usage.foregroundMillis(from, until)
    } catch (failure: SecurityException) {
        FailureNotes.record("capture/playback-app-usage", failure)
        emptyMap()
    }

    private companion object {
        const val HISTORY_MS = 14 * 24 * 60 * 60_000L
        const val REFRESH_MS = 60_000L
    }
}
