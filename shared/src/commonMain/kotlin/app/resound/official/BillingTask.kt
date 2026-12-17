package app.resound.official

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random

/**
 * 一份整理工作的编号，服务端靠它保证同一份工作最多扣一次点。重试、换模型、中断后继续都沿用；
 * 用户主动重新整理才取新的。每次发送的请求编号仍各不相同（见 [OfficialLlmRequest]）。
 * 拆批后各份用 [part]，服务端据此认出它们属于同一份工作。[id] 为空表示里面的请求不属于外层的工作。
 */
class BillingTask(val id: String?) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<BillingTask> {
        fun newId() = Random.nextBytes(16).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        fun part(id: String, index: Int) = "$id.$index"
    }
}
