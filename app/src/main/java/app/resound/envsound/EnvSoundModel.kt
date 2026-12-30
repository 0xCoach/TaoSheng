package app.resound.envsound

import android.content.Context
import android.os.SystemClock
import app.resound.diagnostics.FailureNotes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class TinyUnavailable(cause: Throwable? = null) : IllegalStateException("内置声音模型不可用", cause)

internal interface TinySession : AutoCloseable {
    fun infer(pcm: ShortArray, offset: Int, count: Int, full: Boolean): FloatArray
}

/** 昼夜共用一个内置模型。检查资源不创建推理会话，批次结束释放原生内存。 */
class EnvSoundModel internal constructor(
    private val verifyAsset: () -> Boolean,
    private val openSession: () -> TinySession,
) {
    constructor(context: Context) : this(
        { TinyEngine.verify(context.applicationContext) },
        { TinyEngine(context.applicationContext) },
    )

    val state = MutableStateFlow<EnvModelState>(EnvModelState.NotDownloaded)
    private val lock = Mutex()
    private var owners = 0
    private var active: TinySession? = null

    suspend fun checkReady(): Boolean {
        if (state.value == EnvModelState.Ready) return true
        return lock.withLock {
            if (state.value == EnvModelState.Ready) return@withLock true
            val ok = try {
                withContext(Dispatchers.IO) { verifyAsset() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FailureNotes.record("envsound/TinyAsset", e)
                false
            } catch (e: LinkageError) {
                FailureNotes.record("envsound/TinyAsset", e)
                false
            }
            state.value = if (ok) EnvModelState.Ready else EnvModelState.Failed("内置声音模型不可用，请检查安装包")
            ok
        }
    }

    /** 兼容旧设置页和夜间准备入口，不访问网络。 */
    suspend fun download() { checkReady() }

    @Synchronized fun beginBatch() { owners++ }

    @Synchronized fun endBatch() {
        if (owners == 0) return
        if (--owners == 0) release()
    }

    private fun release() {
        val old = active
        active = null
        old?.close()
    }

    internal suspend fun classify(
        pcm: ShortArray,
        purpose: TinyPurpose,
        timing: (String) -> Unit = {},
        metrics: (Long, Long, Long) -> Unit = { _, _, _ -> },
    ): TinyResult {
        val job = currentCoroutineContext()
        job.ensureActive()
        require(pcm.isNotEmpty())
        return synchronized(this) {
            if (state.value != EnvModelState.Ready) throw TinyUnavailable()
            try {
                inferLocked(pcm, purpose, timing, metrics, job)
            } catch (e: CancellationException) {
                throw e
            } catch (e: LinkageError) {
                unavailable(e)
            } catch (e: Exception) {
                unavailable(e)
            }
        }
    }

    private fun unavailable(error: Throwable): Nothing {
        state.value = EnvModelState.Failed("内置声音模型不可用，请检查安装包")
        throw TinyUnavailable(error)
    }

    private fun inferLocked(
        pcm: ShortArray,
        purpose: TinyPurpose,
        timing: (String) -> Unit,
        metrics: (Long, Long, Long) -> Unit,
        job: kotlin.coroutines.CoroutineContext,
    ): TinyResult {
        job.ensureActive()
        val started = SystemClock.elapsedRealtime()
        val session = active ?: openSession().also { active = it }
        val loaded = SystemClock.elapsedRealtime()
        var complete = false
        return try {
            TinyClassifier.analyze(session, pcm, purpose) { job.ensureActive() }
                .also { complete = true }
        } finally {
            if (owners == 0 || !complete) release()
            val elapsed = SystemClock.elapsedRealtime() - loaded
            metrics(loaded - started, 0, elapsed)
            timing("环境音 Tiny CPU $purpose 加载=" + (loaded - started) + "ms 推理=" + elapsed + "ms")
        }
    }
}
