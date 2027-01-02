package app.resound.transcribe.local

import app.resound.diagnostics.FailureNotes

import app.resound.transcribe.TranscribePowerDiagnostics
import app.resound.transcribe.SharedSpeech
import app.resound.voiceprint.SpeakerTurns

import android.app.ActivityManager
import android.app.Service
import android.content.Intent
import android.os.*
import app.resound.transcribe.AsrAudioReader
import app.resound.transcribe.AsrPart
import app.resound.voiceprint.LocalSpeakerDiarizer
import com.k2fsa.sherpa.onnx.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** 一个分人请求对应一次进度，保留首帧和完成帧，合并密集的跨进程通知。 */
internal class DiarizationProgress {
    private var lastPercent = -1
    private var lastAt = 0L

    fun shouldSend(done: Int, total: Int, now: Long): Boolean {
        val percent = (done * 100L / total.coerceAtLeast(1)).toInt()
        if (percent == lastPercent) return false
        if (lastPercent >= 0 && done < total && now - lastAt < 200L) return false
        lastPercent = percent
        lastAt = now
        return true
    }
}

/** 单消费者队列 + 会话模型；忙时排队，空闲解绑由客户端控制。 */
class LocalAsrService : Service() {
    private val processInstance = java.util.UUID.randomUUID().toString()
    @Volatile private var activeWake: Pair<String, InferenceWakeLock>? = null
    private data class Request(val id:String,val data:Bundle,val reply:Messenger)
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default.limitedParallelism(1))
    private val queue=Channel<Request>(Channel.UNLIMITED)
    private val cancelled=ConcurrentHashMap.newKeySet<String>()
    private val queued=AtomicInteger()
    private val accepted=ConcurrentHashMap.newKeySet<String>()
    // 仅串行消费者装卸模型。CPU 并行期间只读同一个识别器，各流独立。
    private val recognizers = mutableMapOf<Boolean, OfflineRecognizer>()
    private val kirin by lazy { KirinRecognizer(this) }
    private var dual: DualRecognizer? = null
    private var dualFailed = false
    private var cpuParallelFailed = false
    private var candidate: AsrCandidate? = null
    private var candidateKey: String? = null
    private val failedCandidates = mutableSetOf<String>()
    private var family = ""
    private var shortKey = ""
    private var dropShort = false
    private var loads=0
    private val shortSpeech by lazy { ShortSpeechSession(this, scope) }
    private val diarizer by lazy { LocalSpeakerDiarizer(this) }
    private val incoming=Messenger(Handler(Looper.getMainLooper()){msg->
        val id=msg.data.getString("id") ?: return@Handler true
        when(msg.what){
            1->{
                val reply=msg.replyTo ?: return@Handler true
                accepted.add(id)
                val position=queued.incrementAndGet()
                val request=Request(id,Bundle(msg.data),reply)
                if(queue.trySend(request).isFailure) {queued.decrementAndGet();accepted.remove(id);send(request,4){putString("phase","asr")}}
                else send(request,5){putInt("position",position)}
            }
            7->if(id in accepted){
                cancelled.add(id)
                // 客户端超时/取消后即释放；不等待可能阻塞的 JNI 返回。
                activeWake?.takeIf { it.first == id }?.second?.release()
            }
        }
        true
    })
    override fun onCreate(){
        super.onCreate()
        scope.launch {for(request in queue){
            try {if(request.id !in cancelled){
                val wake = InferenceWakeLock(getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "resound:local-asr")) { startedAt, millis ->
                    TranscribePowerDiagnostics.held(this@LocalAsrService, startedAt, millis)
                }
                activeWake = request.id to wake
                try {
                    if(request.id !in cancelled) wake.run(request.data.getLong("timeoutMillis", InferenceWakeLock.MAX_MILLIS)) { process(request) }
                } finally { wake.release(); activeWake = null }
            }}
            finally{cancelled.remove(request.id);accepted.remove(request.id);queued.decrementAndGet()}
        }}
    }
    private fun send(request:Request,type:Int,fields:Bundle.()->Unit={}): Boolean {
        return runCatching {request.reply.send(Message.obtain(null,type).apply{data=Bundle().apply{
            putString("id",request.id);putString("processInstance",processInstance);putInt("pid",Process.myPid())
            putLong("processStartMs", Process.getStartElapsedRealtime())
            putLong("cpuMs", Process.getElapsedCpuTime())
            if (type == 3 || type == 4 || type == 8) {
                val runtime = Runtime.getRuntime()
                putLong("heap", runtime.totalMemory() - runtime.freeMemory())
                putLong("limit", runtime.maxMemory())
                putLong("native", runCatching { Debug.getNativeHeapAllocatedSize() }.getOrDefault(0L))
            }
            fields()
        }})}.onFailure {
            FailureNotes.record("transcribe/local/LocalAsrService.kt:69", it)
        }.isSuccess
    }
    private fun release(short: Boolean) {
        if (!short) {
            dual?.close()
            dual = null
        }
        recognizers.remove(short)?.release()
    }

    private fun memoryTight(): Boolean {
        val manager = getSystemService(ActivityManager::class.java)
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        // 冷加载时存在模型文件、解码缓冲及硬件上下文，预留至少三个模型大小。
        return manager.isLowRamDevice || info.lowMemory || info.availMem - info.threshold < 3 * LocalModels.npu.modelBytes
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level in TRIM_MEMORY_RUNNING_LOW..TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_BACKGROUND) {
            scope.launch { dropShort = true; release(true) }
        }
    }

    private fun model(backend:LocalBackend,language:LocalAsrLanguage,spec:ModelSpec, singleThread: Boolean = false):OfflineRecognizer {
        require(backend!=LocalBackend.Npu || LocalModels.npuSupported())
        check(spec.modelHash != QnnPool.DUAL_HASH)
        val base=if (backend == LocalBackend.Npu) LocalModels.singleNpu else LocalModels.cpu
        val dir=LocalModels.directory(this,base)
        check(ModelVerification.ensure(dir,base))
        val key=localRecognizerKey(base,dir,language)
        if (family != key) {
            release(true)
            release(false)
            family = key
        }
        val short = spec.id != base.id
        if (short) {
            val target = localRecognizerKey(spec,dir,language)
            if (shortKey != target) release(true)
            shortKey = target
        }
        recognizers[short]?.let { return it }
        if (!short && true in recognizers && memoryTight()) release(true)
        val libs=applicationInfo.nativeLibraryDir
        OfflineRecognizer.prependAdspLibraryPath(libs)
        val config = localRecognizerConfig(backend,language,spec,dir,libs)
        if (backend == LocalBackend.Cpu && singleThread) config.modelConfig.numThreads = 1
        return OfflineRecognizer(config=config).also {
            recognizers[short]=it
            loads++
        }
    }

    private val cpuTuning = CpuTuning()
    private fun cpuCeiling(): Int {
        val manager = getSystemService(ActivityManager::class.java)
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        val power = getSystemService(PowerManager::class.java)
        val battery = getSystemService(BatteryManager::class.java)
        val thermal = power.currentThermalStatus
        return cpuCeiling(
            Runtime.getRuntime().availableProcessors(),
            ((info.availMem - info.threshold) / LocalModels.npu.modelBytes).toInt(),
            manager.isLowRamDevice || info.lowMemory || power.isPowerSaveMode ||
                thermal >= PowerManager.THERMAL_STATUS_MODERATE,
            thermal >= PowerManager.THERMAL_STATUS_LIGHT, battery.isCharging,
            battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        )
    }

    private fun runStream(rec: OfflineRecognizer, input: FloatArray): OfflineRecognizerResult {
        val stream = rec.createStream()
        try {
            stream.acceptWaveform(input, 16000)
            rec.decode(stream)
            return rec.getResult(stream)
        } finally { stream.release() }
    }

    private suspend fun process(request:Request) {
        var phase="audio"
        var speakerDecision="未提供"
        val times=mutableMapOf<String,Long>()
        suspend fun <T> timed(name:String, block:suspend () -> T):T {
            val at=SystemClock.elapsedRealtime()
            try { return block() } finally { times[name]=(times[name] ?: 0L)+SystemClock.elapsedRealtime()-at }
        }
        fun Bundle.timingFields() { times.forEach { (name,value) -> putLong(name,value) }; putString("speakerDecision",speakerDecision) }
        send(request,6)
        var opened: WindowedPcm? = null
        try {
            val shared=request.data.getString("pcmPath")
            val pcm=timed("Prepare") { if(shared != null) readLocalAudio(shared, filesDir, cacheDir) { file ->
                require(file.canonicalPath.startsWith(cacheDir.canonicalPath + "/asr-shared-"))
                WindowedPcm.open(file)
            } else readLocalAudio(request.data.getString("path"), filesDir, cacheDir) { file ->
                val temp = File.createTempFile("asr-voiceprint-", ".pcm", cacheDir)
                try {
                    AsrAudioReader(cacheDir).decodeForExport(file, temp)
                    WindowedPcm.open(temp)
                } finally { temp.delete() }
            } }
            opened = pcm
            // 音频已解码；后续进度文件 I/O 失败不能误判为录音损坏。
            phase="asr"
            val segment = requireNotNull(request.data.getString("segment"))
            val files = LocalResumeFiles(File(noBackupFilesDir, "asr-progress")) { reason ->
                send(request,8){putString("reason",reason);putString("segment",segment)}
            }
            val separateSpeakers=request.data.getBoolean("separateSpeakers",true)
            val backend=LocalBackend.valueOf(request.data.getString("backend")!!)
            val language=LocalAsrLanguage.fromCode(request.data.getString("language"))
            val spec=LocalModels.spec(backend)
            val trial = request.data.getString("candidate")
                ?.takeIf { candidateFactory != null && backend == LocalBackend.Cpu }
                ?.takeUnless { it in failedCandidates }
            if (candidateKey != trial) {
                candidate?.close()
                candidate = null
                candidateKey = trial
            }
            var candidateChunks = 0
            var candidateFallbacks = 0
            var acceleratorRuns = 0
            val speakerSpec=LocalModels.speakers
            val speakerFile=File(LocalModels.directory(this,speakerSpec),speakerSpec.modelName)
            val speakers=separateSpeakers && (request.data.getInt("speakerCount", -1) == 2 || LocalModels.speakersEnabled(this))
            var shortChunks = 0
            var retries = 0
            var qnnSingle = 0
            var kirinChunks = 0
            var htpShort = 0
            var htpLong = 0
            // 同一段录音切换对照组时，不能复用另一组的断点。
            val balance = spec.modelHash == QnnPool.DUAL_HASH && request.data.getBoolean("allowPause")
            val progressKey=LocalResumeKey(segment,pcm.size,pcm.fingerprint(),
                (trial?.let { "$it:" } ?: "") + backend.name + ":" +
                    localRecognizerKey(spec,LocalModels.directory(this,spec),language),language.code,
                separateSpeakers,request.data.getInt("speakerCount",-1),request.data.getString("hotwords") ?: "",
                "${packageManager.getPackageInfo(packageName,0).longVersionCode}:${speakerFile.length()}:${speakerFile.lastModified()}",speakers,
                format = if (balance) 2 else 1)
            val saved=files.prepare(progressKey) {
                phase="speakers"
                val turns=if (!separateSpeakers) listOf(SpeakerTurns.Turn(0,pcm.size,null)) else timed("Diarize") {
                    val speech = request.data.getByteArray("vadFrames")?.let {
                        SharedSpeech(request.data.getString("vadPcm").orEmpty(), it).ranges(pcm.size, progressKey.fingerprint)
                    }
                    // 原生引擎会启动多个工作线程，在本地识别进程内读取累计 CPU 增量。
                    val progress = DiarizationProgress()
                    val cpuStart = Process.getElapsedCpuTime()
                    try {
                        diarizer.turns(pcm, request.data.getInt("speakerCount",-1), speech) { done,total ->
                            if (progress.shouldSend(done,total,SystemClock.elapsedRealtime()) && request.id !in cancelled) {
                                send(request,2){putInt("done",done);putInt("total",total);putString("phase","区分说话人")}
                            }
                        }
                    } finally {
                        if (speakers) times[AsrPart.DiarizeCpu.name] = Process.getElapsedCpuTime() - cpuStart
                    }
                }
                speakerDecision=if(separateSpeakers)diarizer.lastDecision else "关闭"
                phase="asr"
                LocalResumeProgress(progressKey,turns.map { ResumeTurn(it.start,it.end,it.speaker) },speakerDecision,
                    pcm.split().map { ResumeChunk(it.start,it.end,it.speaker,it.overlapSamples,it.groupStart) })
            }
            val progress=requireNotNull(saved)
            speakerDecision=progress.speakerDecision
            if(request.id in cancelled)return
            phase="asr"
            val chunks=progress.chunks.map { PauseChunks.Chunk(it.start,it.end,it.speaker,it.overlap,it.groupStart) }
            val sentences=TimedSentences()
            // 卡 222：切块不再看说话人，每个字按时间查是谁说的
            val tags=TurnTags(progress.turns,speakers)
            val detectedLanguages=linkedSetOf<String>()
            fun replay(value: ResumeDecoded, chunk: PauseChunks.Chunk) {
                detectedLanguages.add(value.language)
                sentences.append(OfflineRecognizerResult(value.text,value.tokens.toTypedArray(),
                    value.timestampBits.map { Float.fromBits(it) }.toFloatArray(),value.language,"","",floatArrayOf()),chunk,tags::at,value.tag)
            }
            progress.decoded.forEachIndexed { index,value -> replay(value,chunks[index]) }
            send(request,8){putString("reason","resume-start");putString("segment",segment);putInt("total",chunks.size);putInt("done",progress.decoded.size)}
            val resumedChunks = progress.decoded.size
            var completedChunks = resumedChunks
            fun commit(index: Int, decoded: OfflineRecognizerResult, usedKirin: Boolean, usedVox: Boolean = false) {
                check(index == completedChunks)
                val chunk = chunks[index]
                val value=ResumeDecoded(decoded.text,decoded.tokens.toList(),decoded.timestamps.map { it.toBits() },
                    decoded.lang,tags.dominant(chunk.start,chunk.end))
                files.append(segment, index, value)
                completedChunks++
                replay(value,chunk)
                send(request, 2) {
                    putInt("done", index + 1)
                    putInt("total", chunks.size)
                    putBoolean("kirin", usedKirin)
                    putBoolean("vox", usedVox)
                }
            }
            var lanes = 1
            var finalLanes = 1
            val remaining = chunks.size - resumedChunks
            val limit = request.data.getInt("cpuLimit", 1)
            val ecoThread = backend == LocalBackend.Cpu && limit > 1 && app.resound.BuildConfig.QNN_DUAL &&
                (Runtime.getRuntime().availableProcessors() <= 2 || getSystemService(ActivityManager::class.java).isLowRamDevice ||
                    getSystemService(PowerManager::class.java).isPowerSaveMode)
            if (trial == null && backend == LocalBackend.Cpu && limit > 1 && !cpuParallelFailed && remaining >= 4 &&
                !request.data.getBoolean("allowShort") && app.resound.BuildConfig.QNN_DUAL) {
                val frames = IntArray(remaining) { i ->
                    val c = chunks[i + resumedChunks]
                    senseVoiceFrames(c.end - c.start)
                }
                val width = cpuTuning.choose(frames, minOf(limit, cpuCeiling()))
                if (width > 1 && request.id !in cancelled) {
                    val rec = timed("ModelLoad") { model(backend, language, spec, singleThread = true) }
                    val threads = rec.config.modelConfig.numThreads
                    lanes = minOf(width, cpuStreams(cpuCeiling(), threads))
                    if (lanes > 1) {
                        val at = SystemClock.elapsedRealtime()
                        val startedCpu = Process.getElapsedCpuTime()
                        var checked = at
                        finalLanes = lanes
                        if (app.resound.BuildConfig.DEBUG) android.util.Log.i("TaoRoute", "CPU lanes=$lanes")
                        fun ceiling(): Int {
                            val now = SystemClock.elapsedRealtime()
                            if (now - checked >= 500) {
                                checked = now
                                finalLanes = minOf(finalLanes, cpuStreams(cpuCeiling(), threads))
                            }
                            return finalLanes
                        }
                        send(request,9) { putBoolean("active", true); putBoolean("cpu",true) }
                        try {
                            timed("Recognize") {
                                decodeCpuChunks(resumedChunks, chunks.size, lanes, { request.id in cancelled }, ::ceiling,
                                    decode = { i ->
                                        val c = chunks[i]
                                        runStream(rec, pcm.waveform(c.start, c.end))
                                    }, commit = { i, result -> commit(i, result, false) })
                            }
                            if (threads == 1 && finalLanes == lanes && completedChunks == chunks.size) {
                                cpuTuning.observe(lanes, frames.sum(), SystemClock.elapsedRealtime() - at,
                                    Process.getElapsedCpuTime() - startedCpu)
                            }
                        } catch (e: CpuStreamFailure) {
                            // 所有并发流已退出。仅对尚未持久化的后缀走下面的串行路径。
                            cpuParallelFailed = true
                            finalLanes = 1
                            android.util.Log.w("TaoRoute", "CPU serial fallback", e)
                        } finally { send(request,9) { putBoolean("active", false) } }
                    }
                }
            }
            for(index in completedChunks until chunks.size){
                val chunk=chunks[index]
                currentCoroutineContext().ensureActive()
                if(request.id in cancelled)return
                val samples = chunk.end - chunk.start
                val pcmBlock = pcm.waveform(chunk.start, chunk.end)
                suspend fun decode(selected: ModelSpec): OfflineRecognizerResult {
                    val rec = timed("ModelLoad") { model(backend,language,selected, singleThread = ecoThread) }
                    val value = timed("Recognize") { runStream(rec, pcmBlock) }
                    if (backend == LocalBackend.Npu) qnnSingle++
                    return value
                }
                suspend fun sharedDecode(): OfflineRecognizerResult {
                    val frames = senseVoiceFrames(samples)
                    require(frames <= 500)
                    val allow = request.data.getBoolean("allowShort")
                    if (allow && !dualFailed && frames > 0) {
                        send(request,9) { putBoolean("active",true) }
                        try {
                            val result = tryShortOrBase(short = {
                                val engine = timed("ModelLoad") {
                                    dual ?: run {
                                        release(true)
                                        release(false)
                                        family = ""
                                        DualRecognizer(LocalModels.directory(this@LocalAsrService, spec),
                                            spec, applicationInfo.nativeLibraryDir).also { dual = it; loads++ }
                                    }
                                }
                                timed("Recognize") {
                                    fun runGraph(input: FloatArray, short: Boolean): OfflineRecognizerResult =
                                        engine.decode(input, language, short).also {
                                            if (short) htpShort++ else htpLong++
                                        }
                                    val canShort = !dropShort && !shortSpeech.failed
                                    val cut = if (balance && canShort)
                                        ShortPause.cut(pcmBlock, chunks.size) else null
                                    if (cut != null) {
                                        val pair = tryShortOrBase(short = {
                                            decodeShortPair(pcmBlock, cut) { runGraph(it, true) }
                                        }, disable = { shortSpeech.failed = true }, base = { null })
                                        if (pair == null) {
                                            retries++
                                            runGraph(pcmBlock, false)
                                        } else {
                                            shortChunks += 2
                                            pair
                                        }
                                    } else if (canShort && frames in 1..ShortPause.MAX_FRAMES) {
                                        tryShortOrBase(short = {
                                            runGraph(pcmBlock, true).also { shortChunks++ }
                                        }, disable = {
                                            shortSpeech.failed = true
                                            retries++
                                        }, base = { runGraph(pcmBlock, false) })
                                    } else runGraph(pcmBlock, false)
                                }
                            }, disable = {
                                dualFailed = true
                                release(false)
                                retries++
                                android.util.Log.w("TaoDual", "fallback to single", it)
                            }, base = { null })
                            if (result != null) return result
                        } finally { send(request,9) { putBoolean("active",false) } }
                    }
                    // 共享上下文异常或服务重连后才准备独立长图，绝不把双图交给单图加载器。
                    val single = LocalModels.singleNpu
                    if (dual != null) release(false)
                    if (!LocalModels.ready(this@LocalAsrService, single))
                        BundledAsr.install(this@LocalAsrService, single)
                    return decode(single)
                }
                var usedKirin = false
                var usedVox = false
                suspend fun kirinOrCpu(): OfflineRecognizerResult {
                    for (graph in KirinPolicy.graphs(senseVoiceFrames(samples),language)) {
                        currentCoroutineContext().ensureActive()
                        if (request.id in cancelled) break
                        send(request,9) { putBoolean("active",true) }
                        val value = try {
                            timed("Recognize") { kirin.decode(graph, pcmBlock) }
                        } finally { send(request,9) { putBoolean("active",false) } }
                        if (value != null) {
                            if (graph == 128) shortChunks++
                            kirinChunks++
                            usedKirin = true
                            return value
                        }
                    }
                    android.util.Log.i("TaoKirin", "backend=CPU frames=${senseVoiceFrames(samples)}")
                    return decode(spec)
                }
                suspend fun trialOrCpu(key: String): OfflineRecognizerResult {
                    if (key !in failedCandidates) {
                        send(request,9) { putBoolean("active",true); putBoolean("candidate",true) }
                        try {
                            val engine = candidate ?: timed("ModelLoad") {
                                release(true)
                                release(false)
                                requireNotNull(candidateFactory).open(this@LocalAsrService,key)
                                    .also { candidate=it; loads++ }
                            }
                            val value = timed("Recognize") { engine.decode(pcmBlock) }
                            acceleratorRuns += engine.acceleratorRuns
                            candidateChunks++
                            usedVox = true
                            return value
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            if (e !is Exception && e !is LinkageError) throw e
                            failedCandidates.add(key)
                            candidate?.close()
                            candidate = null
                            android.util.Log.w("LocalTrial","fallback: ${e.javaClass.simpleName}")
                        } finally {
                            send(request,9) { putBoolean("active",false) }
                        }
                    }
                    // 失败的块未写入进度，复用同一份完整 PCM，后续块不反复试错。
                    candidateFallbacks++
                    return decode(spec)
                }
                val decoded = if (trial != null) trialOrCpu(trial)
                else if (backend == LocalBackend.Cpu && request.data.getBoolean("allowShort") &&
                    KirinRecognizer.candidate) kirinOrCpu()
                else if (spec.modelHash == QnnPool.DUAL_HASH) sharedDecode()
                else if (backend == LocalBackend.Npu && request.data.getBoolean("allowShort")) {
                    tryShortOrBase(short = {
                        val short = if (dropShort) null else shortSpeech.select(spec, samples)
                            ?.takeUnless { true !in recognizers && false in recognizers && memoryTight() }
                        if (short == null) null else {
                            send(request,9) { putBoolean("active",true) }
                            try { decode(short).also { shortChunks++ } }
                            finally { send(request,9) { putBoolean("active",false) } }
                        }
                    }, disable = {
                        shortSpeech.failed = true
                        runCatching { release(true) }
                        retries++
                        android.util.Log.w("ShortSpeech","fallback: ${it.javaClass.simpleName}")
                    }, base = { null }) ?: decode(spec)
                } else decode(spec)
                commit(index, decoded, usedKirin, usedVox)
            }
            if(request.id in cancelled)return
            val result=sentences.result()
            val delivered=send(request,3){
                timingFields()
                putStringArrayList("texts",ArrayList(result.map{it.text}));putStringArrayList("tags",ArrayList(result.map{it.speakerTag ?: ""}))
                putLongArray("starts",result.map{it.startMillis}.toLongArray());putLongArray("ends",result.map{it.endMillis}.toLongArray());putLong("duration",pcm.size/16L)
                if (app.resound.BuildConfig.QNN_SHORT) {
                    putLong("samples", pcm.size.toLong())
                    putInt("resumedChunks", resumedChunks)
                    putInt("qnnSingle", qnnSingle)
                    putInt("kirinChunks", kirinChunks)
                    putInt("cpuLanes", lanes)
                    putInt("finalLanes", finalLanes)
                    if (backend == LocalBackend.Cpu) putInt("cpuThreads", recognizers[false]?.config?.modelConfig?.numThreads ?: 0)
                }
                if (trial != null) {
                    putString("candidate", trial)
                    putInt("candidateChunks", candidateChunks)
                    putInt("candidateFallbacks", candidateFallbacks)
                    putInt("acceleratorRuns", acceleratorRuns)
                    if (candidateChunks > 0 && candidateFallbacks == 0) putInt("cpuThreads",1)
                }
                putInt("shortChunks", shortChunks);putInt("shortRetries", retries)
                putInt("htpShort", htpShort);putInt("htpLong", htpLong)
                putInt("pid",Process.myPid());putInt("loads",loads);putInt("timedChunks",sentences.timedChunks);putInt("chunks",chunks.size)
                putString("language",language.code);putStringArrayList("detectedLanguages",ArrayList(detectedLanguages))
            }
            if(delivered) files.deleteProgress(segment)
        } catch(e:CancellationException){throw e}
        catch(e:Exception){
            if(phase=="asr"){runCatching{
                // 仅释放/清除临时资源；失败不改变已确定的业务结果，可忽略。
                release(true); release(false)}}
            send(request,4){LocalAsrFailure.write(this,phase,e);timingFields()}
        } catch(e:LinkageError){send(request,4){LocalAsrFailure.write(this,phase,e);timingFields()}}
        finally { runCatching { opened?.close() } }
    }
    override fun onBind(intent:Intent):IBinder=incoming.binder
    override fun onDestroy(){
        activeWake?.second?.release()
        queue.close();scope.cancel()
        // 进程退出统一回收原生资源，避免取消时与尚在执行的 JNI 并发释放。
        super.onDestroy();Process.killProcess(Process.myPid())
    }
}
