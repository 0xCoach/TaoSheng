package app.resound.transcribe

import app.resound.net.NetDoubao
import app.resound.net.NetworkAsrMetrics
import app.resound.net.defaultAndroidHttp
import app.resound.net.withAndroidSocket

import app.resound.digest.HeaderEntry
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class DoubaoAsrProvider(
    private val reader: AsrAudioReader,
    private val config: DoubaoConfig = DoubaoConfig(),
    private val client: OkHttpClient = defaultAndroidHttp.newBuilder().connectTimeout(15,TimeUnit.SECONDS)
        .readTimeout(0,TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build(),
    private val headers: () -> List<HeaderEntry> = { emptyList() },
    private val hotwords: () -> List<String> = { emptyList() },
    /** #52：选了 Agent Plan 时连套餐专属地址；失败照常报错，不退回按量接口 */
    private val plan: () -> Boolean = { false },
) : AsrProvider {
    override suspend fun recognize(audio: AsrAudio, key: String, beforeAudio: suspend () -> Unit): AsrResult =
        recognize(audio, key, beforeAudio, plan())

    internal suspend fun recognize(audio: AsrAudio, key: String, beforeAudio: suspend () -> Unit, onPlan: Boolean): AsrResult {
        val selected = if (onPlan) config.plan() else config
        return DoubaoConcurrency.global.withPermit {
            try {
                withContext(Dispatchers.IO) {
                    try {
                        kotlinx.coroutines.withTimeout(selected.timeoutFor(audio.durationMillis)) {
                            measureAsr(AsrPart.Prepare) { reader.prepare(audio) }.use { prepared ->
                                request(selected, audio.durationMillis, prepared.format, audio.separateSpeakers,
                                    Hotwords.doubao(hotwords()), key, beforeAudio) { emit ->
                                    AsrAudioReader.chunks(prepared, emit)
                                }
                            }
                        }
                    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        throw AsrException(AsrError.Timeout)
                    }
                }
            } catch (e: AsrException) {
                if (e.concurrencyLimited) DoubaoConcurrency.global.reduce()
                throw e
            }
        }
    }

    internal suspend fun testConnection(key: String, onPlan: Boolean) {
        request(if (onPlan) config.plan() else config, 0, "pcm", false, emptyList(), key, {},
            authenticateOnly = true) {}
    }

    private suspend fun request(config: DoubaoConfig, duration: Long, format: String, separateSpeakers: Boolean,
        words: List<String>, key: String, beforeAudio: suspend () -> Unit, authenticateOnly: Boolean = false,
        chunks: suspend (suspend (ByteArray, Boolean) -> Unit) -> Unit): AsrResult {
        val connectId = java.util.UUID.randomUUID().toString()
        return withAndroidSocket(client, connectId) { network, sockets, configureSocket ->
            NetDoubao(network, config, ::gunzip, object : NetworkAsrMetrics {
                override suspend fun <T> measure(part: String, block: suspend () -> T): T =
                    if (authenticateOnly) block() else measureAsr(AsrPart.valueOf(part), block)
            }, sockets, configureSocket).recognize(duration, format, separateSpeakers, words, key, connectId,
                headers(), beforeAudio, authenticateOnly, chunks)
        }
    }

    private fun gunzip(bytes: ByteArray,limit: Int): ByteArray = java.util.zip.GZIPInputStream(bytes.inputStream()).use { input ->
        val out = java.io.ByteArrayOutputStream()
        val block = ByteArray(8192)
        while(true) { val n = input.read(block); if(n < 0) break; require(out.size() + n <= limit); out.write(block,0,n) }
        out.toByteArray()
    }
}
