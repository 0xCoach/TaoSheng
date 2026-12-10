package app.resound.ui.transcript

import app.resound.AppGraph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * 界面上"这段有没有原声"的判断。
 * 查不出来（原声模块还没就绪、查询出错）返回 null，表示不知道；界面不能因此说"已过保留期"。
 */
internal object AudioAvailability {
    private const val DAY = 24 * 60 * 60 * 1000L

    suspend fun of(segmentIds: Set<Long>, waitMillis: Long = 5_000L): Set<Long>? {
        if (segmentIds.isEmpty()) return emptySet()
        var waited = 0L
        while (!AppGraph.isOriginalAudioReady) {
            if (waited >= waitMillis) return null
            delay(100); waited += 100
        }
        // 查文件在不在放到后台线程：首页一屏好几张卡同时查，不占主线程
        return try { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { AppGraph.originalAudio.available(segmentIds) } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
    }

    /**
     * 原声不在本机时的说法。各段按转写完成时间到期，录音开始时刻比它早，
     * 所以多留一天余量：只有确实超过保留天数才说"已过保留期"，否则只说不在本机（可能被手动清除等）。
     */
    fun goneReason(segmentStartAt: Long, now: Long = System.currentTimeMillis()): String {
        val days = if (AppGraph.isOriginalAudioReady) AppGraph.originalAudio.retentionDays.value else null
        return if (days != null && now - segmentStartAt > (days + 1) * DAY) "原声已过 $days 天保留期，已清理" else "这段原声已不在本机"
    }
}
