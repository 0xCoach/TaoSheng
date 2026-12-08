package app.resound.backup

import android.content.Context
import android.content.SharedPreferences
import java.security.MessageDigest
import java.util.Locale

/** 同一设备的备份、恢复和文件夹推送按坚果云账号共享滚动额度。 */
internal class NutstoreRequests(
    private val prefs: SharedPreferences,
    private val limit: Int = REQUESTS_PER_WINDOW,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private data class Usage(val minutes: MutableMap<Long, Int>, var blockedUntil: Long, var pushAfter: Long)
    private val usage = mutableMapOf<String, Usage>()
    private fun key(account: String) = MessageDigest.getInstance("SHA-256")
        .digest(account.trim().lowercase(Locale.ROOT).toByteArray()).joinToString("") { "%02x".format(it) }

    private fun usage(key: String) = usage.getOrPut(key) {
        val minutes = prefs.getString("requests-$key", "").orEmpty().split(',').mapNotNull { entry ->
            val minute = entry.substringBefore(':').toLongOrNull() ?: return@mapNotNull null
            entry.substringAfter(':').toIntOrNull()?.let { minute to it }
        }.toMap(sortedMapOf())
        Usage(minutes, prefs.getLong("blocked-$key", 0), prefs.getLong("push-$key", 0))
    }

    inner class Account internal constructor(private val key: String) {
        fun request(firstFolderRequest: Boolean = false) = synchronized(this@NutstoreRequests) {
            val time = now()
            val state = usage(key)
            if (time < state.blockedUntil) throw WebDavRateLimit(state.blockedUntil, server = true)
            // 按分钟记录，保留整个最早的分钟，避免在窗口边界超额。
            state.minutes.keys.removeAll { it + WINDOW_MS + MINUTE_MS <= time || it > time }
            if (state.minutes.values.sum() >= limit) throw WebDavRateLimit(state.minutes.keys.first() + WINDOW_MS + MINUTE_MS)
            if (firstFolderRequest && prefs.getBoolean("backup-$key", false) && time < state.pushAfter)
                throw WebDavRateLimit(state.pushAfter)

            val minute = time - time % MINUTE_MS
            state.minutes[minute] = state.minutes.getOrDefault(minute, 0) + 1
            if (firstFolderRequest) state.pushAfter = time + PUSH_INTERVAL_MS
            check(prefs.edit().putString("requests-$key", state.minutes.entries.joinToString(",") { "${it.key}:${it.value}" })
                .putLong("push-$key", state.pushAfter).commit())
        }

        fun rejected(): WebDavRateLimit = synchronized(this@NutstoreRequests) {
            val state = usage(key)
            state.blockedUntil = maxOf(state.blockedUntil, now() + WINDOW_MS)
            check(prefs.edit().putLong("blocked-$key", state.blockedUntil).commit())
            WebDavRateLimit(state.blockedUntil, server = true)
        }

        fun backupPending(value: Boolean) = synchronized(this@NutstoreRequests) {
            check(prefs.edit().putBoolean("backup-$key", value).commit())
        }
    }

    fun account(account: String) = Account(key(account))

    companion object {
        const val HOST = "dav.jianguoyun.com"
        const val MINUTE_MS = 60_000L
        const val WINDOW_MS = 30 * MINUTE_MS
        const val REQUESTS_PER_WINDOW = 480
        private const val PUSH_INTERVAL_MS = 10 * MINUTE_MS

        private var shared: NutstoreRequests? = null
        @Synchronized fun shared(context: Context): NutstoreRequests = shared ?: NutstoreRequests(
            context.applicationContext.getSharedPreferences("nutstore-requests", Context.MODE_PRIVATE),
        ).also { shared = it }
    }
}

internal fun backupRetryAt(now: Long, since: Long, pause: WebDavRateLimit): Long {
    if (!pause.server) return pause.until
    val hours = (now - since) / 3_600_000L
    val delay = when {
        hours < 6 -> NutstoreRequests.WINDOW_MS
        hours < 12 -> 3_600_000L
        hours < 24 -> 7_200_000L
        else -> 14_400_000L
    }
    return maxOf(pause.until, now + delay)
}
