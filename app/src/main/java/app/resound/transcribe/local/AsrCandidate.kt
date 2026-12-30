package app.resound.transcribe.local

import android.content.Context
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** 单次评测的选择，不改变应用设置，也不影响同时排队的其他请求。 */
internal class CandidateRequest(val mode: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CandidateRequest>
}

internal interface AsrCandidate : AutoCloseable {
    fun decode(samples: FloatArray): OfflineRecognizerResult
    val acceleratorRuns: Int
}

internal interface CandidateFactory {
    fun select(language: LocalAsrLanguage, requested: String?): String?
    fun open(context: Context, key: String): AsrCandidate
}
