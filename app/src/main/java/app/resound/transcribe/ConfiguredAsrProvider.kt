package app.resound.transcribe

import app.resound.diagnostics.FailureNotes
import app.resound.diagnostics.LlmDiagnostics
import app.resound.diagnostics.SupportFeature
import app.resound.diagnostics.localProblemRef

import app.resound.net.AudioUpload
import app.resound.net.androidNetwork
import app.resound.net.customRecognize
import app.resound.net.qwenRecognize
import app.resound.net.defaultAndroidHttp

import android.content.Context
import app.resound.official.OfficialCloudAsr
import app.resound.transcribe.local.LocalAsrProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** 自定义服务共用长超时客户端，按接口发送 OpenAI multipart 或千问 JSON。 */
class CustomAsrProvider(private val settings: AndroidTranscribeSettings, private val hotwords: () -> List<String> = { emptyList() }) : AsrProvider {
    override suspend fun recognize(audio: AsrAudio, key: String, beforeAudio: suspend () -> Unit): AsrResult = withContext(Dispatchers.IO) {
        val api = settings.customApi.value
        val speakerFormat = settings.customSpeakerFormat.value
        val attachPrompt = settings.customPrompt.value
        val headers = settings.headers(TranscribeSource.Custom.name)
        val endpoint = settings.customEndpoint
        val model = settings.customModel
        val mode = settings.customEndpointMode
        val urls = runCatching { if (api == CustomAsrApi.Qwen) listOf(fullEndpoint(endpoint)) else transcriptionEndpoints(endpoint, mode) }.onFailure {
            FailureNotes.record("transcribe/ConfiguredAsrProvider.kt:19", it)
        }.getOrElse { throw AsrException(AsrError.Protocol) }
        // 议题 #46：慢速链路（如约 7 KB/s 的中继）上传一段录音要几十秒，中途偶尔卡住；
        // 上传不能沿用默认的 10 秒写入限制，总时限也要容得下“上传 + 服务端转写”。固定值，避免每次新建一套网络客户端。
        val http = defaultAndroidHttp.newBuilder().connectTimeout(30,TimeUnit.SECONDS).writeTimeout(2,TimeUnit.MINUTES)
            .readTimeout(8,TimeUnit.MINUTES).callTimeout(15,TimeUnit.MINUTES).retryOnConnectionFailure(false)
            .followRedirects(false).followSslRedirects(false).build()
        val network = androidNetwork(http)
        try {
            val upload = AudioUpload(audio.file.name, audio.format, audio.file.length()) { consume ->
                audio.file.inputStream().use { input ->
                    val bytes = ByteArray(8192)
                    while(true) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        val n = input.read(bytes); if(n < 0) break
                        consume(bytes.copyOf(n))
                    }
                }
            }
            if (api == CustomAsrApi.Qwen) {
                qwenRecognize(network, urls.single(), key, headers, upload, audio.durationMillis, model,
                    if (attachPrompt) hotwords() else emptyList(), beforeAudio, audio.separateSpeakers)
            } else {
                val sendHotwords = mode == CustomEndpointMode.Auto || attachPrompt
                val prompt = if (sendHotwords) Hotwords.customPrompt(hotwords()) else null
                customRecognize(network, urls, key, headers, upload, audio.durationMillis, model, prompt,
                    java.util.UUID.randomUUID().toString(), beforeAudio, audio.separateSpeakers,
                    settings.customFormats(endpoint, model, mode), speakerFormat, if (sendHotwords) hotwords() else emptyList())
            }
        } catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(e:AsrException){throw e}
        catch(e:java.io.IOException){throw AsrException(AsrError.Network,detail=modelServiceError(endpoint,e,AsrError.Network.human))}
    }
}
class ConfiguredAsrProvider(
    context: Context,
    private val settings: AndroidTranscribeSettings,
    official: OfficialCloudAsr? = null,
    officialNetwork: () -> Boolean = { false },
    hotwords: () -> List<String> = { emptyList() },
) : SourceAsrProvider {
    private val diagnostics = LlmDiagnostics(context)
    private fun tracked(provider: AsrProvider) = object : AsrProvider {
        override suspend fun recognize(audio: AsrAudio, key: String, beforeAudio: suspend () -> Unit): AsrResult =
            try { provider.recognize(audio, key, beforeAudio) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                diagnostics.problem(SupportFeature.Asr, e, localProblemRef())
                throw e
            }
    }
    private val doubao = tracked(DoubaoAsrProvider(AsrAudioReader(context.cacheDir), hotwords = hotwords,
        headers = { settings.headers(TranscribeSource.Doubao.name) }, plan = { settings.doubaoPlan.value }))
    private val local = tracked(LocalAsrProvider(context, settings, hotwords))
    private val custom = tracked(CustomAsrProvider(settings, hotwords))
    private val cloud = official?.let { OfficialAsrProvider(it, local, officialNetwork) } ?: local
    override suspend fun recognize(audio:AsrAudio,key:String,beforeAudio:suspend()->Unit):AsrResult =
        recognize(settings.source.value.takeUnless { it == TranscribeSource.OfficialCloud } ?: TranscribeSource.Local, audio, key, beforeAudio)
    override suspend fun recognize(source: TranscribeSource, audio: AsrAudio, key: String, beforeAudio: suspend () -> Unit): AsrResult = when(source){
        // 073 审核：同批没有节省时长，默认不剪音，也不为剪音额外解码。
        TranscribeSource.Doubao->doubao.recognize(audio,key,beforeAudio)
        TranscribeSource.Local->local.recognize(audio,key,beforeAudio)
        TranscribeSource.Custom->custom.recognize(audio,key,beforeAudio)
        TranscribeSource.OfficialCloud->cloud.recognize(audio,"",beforeAudio)
    }
}
