package app.resound.ui.transcript

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.resound.AppGraph
import app.resound.transcribe.TranscriptLine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * 界面上"这段有没有原声"的判断。
 * 查不出来（原声模块还没就绪、查询出错）返回 null，表示不知道；界面不能因此说"已过保留期"。
 */
internal object AudioAvailability {
    // 恢复只补原声，原话内容不会变。在一批恢复结束时更新已打开的详情，不逐段重查。
    @Composable
    fun rememberPlayable(lines: List<TranscriptLine>, extraId: Long = 0): State<Set<Long>?> {
        val revision = AppGraph.recordingRestore?.revision?.collectAsStateWithLifecycle()?.value
        return produceState<Set<Long>?>(null, lines, extraId, revision) {
            value = null
            val ids = buildSet {
                if (extraId > 0) add(extraId)
                lines.forEach { if (it.segmentId > 0) add(it.segmentId) }
            }
            value = of(ids)
        }
    }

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

    // 换机后可能只恢复了原话，不能根据录音日期断言原声已被自动清理。
    const val MISSING = "这段原声不在本机"
    fun missingHint(line: TranscriptLine) = when {
        line.voiceInput != null -> "语音输入，没有录音"
        AppGraph.recordingRestore != null -> "$MISSING。有录音包可在录音管理中尝试恢复"
        else -> MISSING
    }
}
