package app.resound.transcribe

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapLatest

/** 首次观测立即生效。只有从“不录”离开才等停播稳定，再次外放会取消等待。 */
@OptIn(ExperimentalCoroutinesApi::class)
fun Flow<Boolean>.stablePlaybackPause(): Flow<Boolean> = flow {
    var first = true
    emitAll(distinctUntilChanged().mapLatest { pause ->
        if (!first && !pause) delay(2_000)
        first = false
        pause
    }.distinctUntilChanged())
}
