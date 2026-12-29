package app.resound.capture

import app.resound.audio.AudioEvent
import app.resound.audio.AudioSourceException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onCompletion

/** 停录、换路由、输入中断时，在关闭检测模型前交付已经收到的尾音。
 * 隐私删除直接丢弃。写盘或推理失败时不重入失败的消费者。 */
internal fun Flow<AudioEvent>.withCaptureTail(discarding: () -> Boolean, flush: () -> Unit): Flow<AudioEvent> =
    onCompletion { cause ->
        if (!discarding() && (cause == null || cause is CancellationException || cause is AudioSourceException)) flush()
    }
