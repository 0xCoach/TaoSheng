package app.resound.capture

import app.resound.capture.DraftCutter.Utterance
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LiveDraftRecognizerTest {
    @get:Rule val temp = TemporaryFolder()
    private fun sentence(start: Long) = Utterance(start, start + 500, ShortArray(8000))
    private val elapsed = { System.nanoTime() / 1_000_000 }

    @Test fun deletionCancelsAndRejectsResultsEvenIfRecognitionReturnsLate() = runBlocking {
        withTimeout(5_000) {
            val store = LiveDraftStore(temp.root, true)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val pcm = File(temp.root, "asr-shared-draft-test.pcm")
            val calls = mutableListOf<Long>()
            val worker = LiveDraftRecognizer(store, this, recognize = { sentence, _ ->
                calls += sentence.startAt
                pcm.writeBytes(byteArrayOf(1, 2))
                try {
                    withContext(NonCancellable) { entered.complete(Unit); release.await(); "迟到的结果" }
                } finally { pcm.delete() }
            }, identify = { _, _ -> null }, record = {}, elapsed = elapsed)
            val old = requireNotNull(store.generation)
            worker.enqueue(old, sentence(1000), "mic")
            entered.await()
            worker.enqueue(old, sentence(4000), "mic")
            val deleting = launch(start = CoroutineStart.UNDISPATCHED) {
                worker.withDeletion {
                    assertFalse(pcm.exists())
                    store.drop(listOf(1200L to 1300L))
                }
            }
            assertNull(store.generation)
            release.complete(Unit)
            deleting.join()
            assertEquals(listOf(1000L), calls)
            assertTrue(store.drafts.value.isEmpty())
            assertEquals("invalidated", store.publish(old, 4000, 4500, "在删除之前切出", null))
            assertEquals("privacy", store.publish(requireNotNull(store.generation), 1250, 1600, "重叠", null))
            assertFalse(File(temp.root, "live-drafts.jsonl").readText().contains("迟到"))
        }
    }

    @Test fun keepsOnlyTwoWaitingSentencesAndSkipsPunctuationOnlyResult() = runBlocking {
        withTimeout(5_000) {
            val store = LiveDraftStore(temp.root, true)
            val release = CompletableDeferred<Unit>()
            val empty = CompletableDeferred<Unit>()
            val calls = mutableListOf<Long>()
            val diagnostics = mutableListOf<String>()
            val worker = LiveDraftRecognizer(store, this, recognize = { sentence, _ ->
                calls += sentence.startAt
                release.await()
                if (sentence.startAt == 4000L) "（…？！）" else "测试草稿"
            }, identify = { _, _ -> "我" }, record = { line ->
                diagnostics += line
                if (line.contains("drop=empty")) empty.complete(Unit)
            }, elapsed = elapsed)
            val ticket = requireNotNull(store.generation)
            for (start in 1L..4L) worker.enqueue(ticket, sentence(start * 1000), "mic")
            release.complete(Unit)
            empty.await()
            assertEquals(listOf(1000L, 3000L, 4000L), calls)
            assertEquals(listOf(1000L, 3000L), store.drafts.value.map { it.id })
            assertEquals("我", store.drafts.value.last().speaker)
            assertTrue(diagnostics.any { it.contains("drop=queue_full dropped_oldest=1") })
            assertTrue(diagnostics.none { it.contains("测试草稿") || it.contains("我") })
        }
    }
}
