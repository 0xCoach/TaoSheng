package app.resound.envsound

import app.resound.diagnostics.FailureNotes

import android.content.Context
import app.resound.transcribe.local.*
import com.k2fsa.sherpa.onnx.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File

/** 只下载，不修改本地 ASR 运行库；所有文件校验成功才可加载。 */
class EnvSoundModel(private val context: Context) {
    private val dir = File(context.noBackupFilesDir, "env-sound/zipformer-small-2024-04-15")
    val state = MutableStateFlow<EnvModelState>(EnvModelState.NotDownloaded)
    private val lock = Mutex()
    private var verified = false
    suspend fun checkReady(): Boolean = withContext(Dispatchers.IO) {
        if (!verified) verified = files.all { (name, info) -> File(dir, name).let { it.isFile && it.length() == info.first && LocalModels.hash(it) == info.second } }
        if (verified) state.value = EnvModelState.Ready
        verified
    }
    suspend fun download() = lock.withLock {
        if(checkReady()) return@withLock
        state.value = EnvModelState.Downloading(0f)
        try {
            dir.mkdirs()
            try {
                files.entries.forEachIndexed { index, (name, info) ->
                    val spec = ModelSpec(name, "$mirror/$name", info.first, info.second, name, info.first, info.second, false)
                    val part = File(dir, "$name.part")
                    downloadModelFile(spec, part, status = {
                        val percent = Regex("下载 ([0-9]+)%").find(it)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f
                        state.value = EnvModelState.Downloading((index + percent / 100) / files.size)
                    })
                    check(part.renameTo(File(dir, name)))
                }
            } catch(e: java.io.IOException) {
                val archive = File(dir, "upstream.part")
                val spec = ModelSpec("env-sound", upstream, 111034072, "07e2fafcdcbc461f2816188d9b0bbafced12584030cf67d5652e549ef256a2c6", "model.int8.onnx", 27038066,
                    files.getValue("model.int8.onnx").second, false)
                downloadModelFile(spec, archive, status = {
                    val percent = Regex("下载 ([0-9]+)%").find(it)?.groupValues?.get(1)?.toFloatOrNull()
                    if(percent != null) state.value = EnvModelState.Downloading(percent/100)
                })
                TarArchiveInputStream(BZip2CompressorInputStream(archive.inputStream().buffered())).use { tar ->
                    while(true) {
                        currentCoroutineContext().ensureActive()
                        val entry = tar.nextTarEntry ?: break
                        val name = entry.name.substringAfterLast('/')
                        if(!entry.isFile || name !in files) continue
                        check(entry.size == files.getValue(name).first)
                        File(dir, name).outputStream().use { tar.copyTo(it) }
                    }
                }
                archive.delete()
            }
            check(checkReady()) { "模型校验失败" }
        } catch(e: CancellationException) { state.value = EnvModelState.NotDownloaded; throw e }
        catch(caught: Exception) {
            FailureNotes.record("envsound/EnvSoundModel.kt:62", caught)
            state.value = EnvModelState.Failed("模型下载或校验失败，请重试") }
    }
    /** 加载模型时取一次。没有人在等结果时用单线程：手机后台核实测 CPU 少用一到两成，耗时多约六成。 */
    var threads: () -> Int = { 2 }
    private var htp: EnvHtpClient? = null
    private var htpFailed = false
    private val labelNames by lazy {
        EnvHtpPolicy.labels(File(dir, "class_labels_indices.csv").readLines())
    }
    private fun closeHtp() {
        val client = htp
        htp = null
        client?.close()
    }
    private var batch = 0
    private var retained: AudioTagging? = null
    @Synchronized fun beginBatch() { batch += 1 }
    @Synchronized fun endBatch() {
        if (batch == 0) return
        batch--
        if (batch > 0) return
        closeHtp()
        val tagger = retained
        retained = null
        tagger?.release()
    }

    private fun createTagger(): AudioTagging {
        // ORT 会为每种输入形状保存内存规划，直到整个会话销毁。变长的整段和间隙几乎不能复用它。
        // sherpa 1.13.8 通过 provider 指定配置文件，保留 CPU 工作区复用。文件和模型一起放在私有目录。
        val options = File(dir, "session.conf")
        val content = "EnableMemPattern=0\n"
        if (!options.isFile || options.readText() != content) options.writeText(content)
        return AudioTagging(config = AudioTaggingConfig(
            model = AudioTaggingModelConfig(
                zipformer = OfflineZipformerAudioTaggingModelConfig(File(dir, "model.int8.onnx").path),
                numThreads = threads(),
                provider = "cpu:${options.absolutePath}",
            ),
            labels = File(dir, "class_labels_indices.csv").path,
            topK = 527,
        ))
    }

    @Synchronized fun infer(pcm: ShortArray, timing: (String) -> Unit = {}, metrics: (Long, Long, Long) -> Unit = { _, _, _ -> }): Map<String, Float> {
        check(verified)
        val started = android.os.SystemClock.elapsedRealtime()
        val windows = EnvSoundRules.windows(pcm.size)
        if (app.resound.BuildConfig.ENV_HTP && !htpFailed &&
            EnvHtpPolicy.eligible(NpuModels.normalize(LocalModels.soc()), windows, threads())) {
            try {
                val client = htp ?: EnvHtpClient(context.applicationContext).also { htp = it }
                val result = EnvSoundRules.merge(pcm.size, windows.map { window ->
                    val samples = if (windows.size == 1) pcm else pcm.copyOfRange(window.first, window.last + 1)
                    EnvHtpPolicy.scores(labelNames, client.run(samples))
                })
                if (!EnvHtpPolicy.needsReview(result)) {
                    val elapsed = android.os.SystemClock.elapsedRealtime() - started
                    metrics(0, 0, elapsed)
                    timing("环境音 HTP 窗口=${windows.size} 总耗时=${elapsed}ms")
                    return result
                }
                timing("环境音 HTP 过滤前复核")
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
                closeHtp()
                throw failure
            } catch (failure: Exception) {
                htpFailed = true
                closeHtp()
                timing("环境音 HTP 不可用，回退 CPU " + failure.javaClass.simpleName)
            } finally {
                if (batch == 0) closeHtp()
            }
        }
        val tagger = retained ?: createTagger().also { if (batch > 0) retained = it }
        val loaded = android.os.SystemClock.elapsedRealtime()
        var prepareMs = 0L
        var inferenceMs = 0L
        try {
            val scores = windows.map { window ->
                val stream = tagger.createStream()
                try {
                    val prepareAt = android.os.SystemClock.elapsedRealtime()
                    val samples = EnvSoundSamples.window(pcm, window)
                    prepareMs += android.os.SystemClock.elapsedRealtime() - prepareAt
                    val inferAt = android.os.SystemClock.elapsedRealtime()
                    stream.acceptWaveform(samples, 16000)
                    val events = tagger.compute(stream, 527)
                    inferenceMs += android.os.SystemClock.elapsedRealtime() - inferAt
                    check(events.size == 527 && events.all { it.prob.isFinite() && it.prob in 0f..1f })
                    events.associate { it.name to it.prob }
                } finally { stream.release() }
            }
            return EnvSoundRules.merge(pcm.size, scores)
        } finally {
            if (batch == 0) tagger.release()
            metrics(loaded-started, prepareMs, inferenceMs)
            timing("加载=${loaded-started}ms 采样准备=${prepareMs}ms 推理=${inferenceMs}ms")
        }
    }
    companion object {
        const val mirror = "https://modelscope.cn/models/OpenRecode/TaoSheng-models/resolve/master/audio-tagging/zipformer-small-2024-04-15"
        const val upstream = "https://github.com/k2-fsa/sherpa-onnx/releases/download/audio-tagging-models/sherpa-onnx-zipformer-small-audio-tagging-2024-04-15.tar.bz2"
        val files = linkedMapOf("model.int8.onnx" to (27038066L to "69304b8a1b96bbe6b7d16c24079f0732c65faf3568a14cb82a8238c709afe76c"),
            "class_labels_indices.csv" to (14675L to "cdd1049833c4b86127c2773ac0d14a2754b6a6d0d1798002ed5c66e699708429"))
    }
}
