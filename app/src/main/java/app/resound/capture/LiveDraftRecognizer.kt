package app.resound.capture

import app.resound.capture.DraftCutter.Utterance
import app.resound.transcribe.AsrException
import app.resound.transcribe.local.DraftAsrTiming
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** 应用级单队列，录音服务收尾后仍能处理最后一句。 */
internal class LiveDraftRecognizer(
    private val store: LiveDraftStore,
    private val scope: CoroutineScope,
    private val recognize: suspend (Utterance, DraftAsrTiming) -> String,
    private val identify: suspend (Utterance, String) -> String?,
    private val record: (String) -> Unit,
    private val elapsed: () -> Long,
) {
    private class Work(val ticket: Any, val sentence: Utterance, val sourceId: String, val queuedAt: Long) {
        val timing = DraftAsrTiming()
        var speaker = false
        var result = "cancelled"
        var cancellation: String? = null
    }
    private val queued = ArrayDeque<Work>()
    private var active: Pair<Work, Job>? = null
    private var droppedOldest = 0L

    @Synchronized fun enqueue(ticket: Any, sentence: Utterance, sourceId: String) {
        val work = Work(ticket, sentence, sourceId, elapsed())
        if (ticket !== store.generation || !scope.isActive) {
            report(work, "invalidated")
            return
        }
        if (queued.size == 2) {
            droppedOldest++
            report(queued.removeFirst(), "queue_full")
        }
        queued.addLast(work)
        startNext()
    }

    // 调用方持队列锁；任务的清理完成后才取下一句。
    private fun startNext() {
        if (active != null) return
        val work = queued.removeFirstOrNull() ?: return
        val job = scope.launch(start = CoroutineStart.LAZY) { process(work) }
        active = work to job
        job.invokeOnCompletion {
            synchronized(this) {
                report(work, work.cancellation ?: work.result)
                active = null
                startNext()
            }
        }
        job.start()
    }

    fun setEnabled(on: Boolean) {
        try { store.setEnabled(on) }
        finally { if (!on) cancelPending("disabled") }
    }

    suspend fun <T> withDeletion(block: suspend () -> T): T {
        store.beginDeletion()
        try {
            cancelPending("privacy")?.join()
            return block()
        } finally { store.endDeletion() }
    }

    @Synchronized private fun cancelPending(reason: String): Job? {
        while (queued.isNotEmpty()) report(queued.removeFirst(), reason)
        return active?.let { (work, job) ->
            work.cancellation = reason
            job.cancel()
            job
        }
    }

    fun reportCut(duration: Long, reason: String) {
        val line = "实时草稿 duration_ms=$duration queue_ms=0 recognize_ms=0 model_load_ms=0 speaker=false drop=$reason"
        scope.launch { record(line) }
    }

    private fun report(work: Work, reason: String) {
        val timing = work.timing
        val wait = ((timing.startedAt ?: elapsed()) - work.queuedAt).coerceAtLeast(0)
        val duration = work.sentence.endAt - work.sentence.startAt
        val line = "实时草稿 duration_ms=$duration queue_ms=$wait recognize_ms=${timing.recognizeMs} " +
            "model_load_ms=${timing.modelLoadMs} speaker=${work.speaker} drop=$reason dropped_oldest=$droppedOldest"
        scope.launch { record(line) }
    }

    private suspend fun process(work: Work) {
        if (store.generation !== work.ticket) {
            work.result = "invalidated"
            return
        }
        try {
            val text = recognize(work.sentence, work.timing).trim()
            currentCoroutineContext().ensureActive()
            if (!hasDraftText(text)) {
                work.result = "empty"
                return
            }
            val speaker = try { identify(work.sentence, work.sourceId) }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { null }
            catch (_: LinkageError) { null }
            work.speaker = speaker != null
            currentCoroutineContext().ensureActive()
            val sentence = work.sentence
            work.result = store.publish(work.ticket, sentence.startAt, sentence.endAt, text, speaker) ?: "none"
        } catch (error: CancellationException) { throw error }
        catch (error: AsrException) { work.result = error.type.name }
        catch (_: Exception) { work.result = "draft_error" }
    }
}

private val nonTextCategories = setOf(
    Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
    Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
    Character.OTHER_PUNCTUATION, Character.CONTROL, Character.FORMAT,
).map { it.toInt() }.toSet()

internal fun hasDraftText(text: String): Boolean = text.codePoints().anyMatch {
    !Character.isWhitespace(it) && !Character.isSpaceChar(it) && Character.getType(it) !in nonTextCategories
}
