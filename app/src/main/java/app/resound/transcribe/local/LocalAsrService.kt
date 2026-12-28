package app.resound.transcribe.local

import app.resound.diagnostics.FailureNotes

import app.resound.transcribe.TranscribePowerDiagnostics
import app.resound.transcribe.readPcm16
import app.resound.voiceprint.SpeakerTurns

import android.app.ActivityManager
import android.app.Service
import android.content.Intent
import android.os.*
import app.resound.transcribe.AsrAudioReader
import app.resound.voiceprint.LocalSpeakerDiarizer
import com.k2fsa.sherpa.onnx.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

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
    // 同一语言和基础模型最多保留长短各一个。仅串行消费者操作原生对象。
    private val recognizers = mutableMapOf<Boolean, OfflineRecognizer>()
    private val kirin by lazy { KirinRecognizer(this) }
    private var dual: DualRecognizer? = null
    private var dualFailed = false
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
            putString("id",request.id);putString("processInstance",processInstance);putInt("pid",Process.myPid());fields()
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

    private fun model(backend:LocalBackend,language:LocalAsrLanguage,spec:ModelSpec):OfflineRecognizer {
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
        return OfflineRecognizer(config=localRecognizerConfig(backend,language,spec,dir,libs)).also {
            recognizers[short]=it
            loads++
        }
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
        try {
            val shared=request.data.getString("pcmPath")
            val pcm=timed("Prepare") { if(shared != null) readLocalAudio(shared, filesDir, cacheDir) { file ->
                require(file.canonicalPath.startsWith(cacheDir.canonicalPath + "/asr-shared-"))
                readPcm16(file)
            } else readLocalAudio(request.data.getString("path"), filesDir, cacheDir, AsrAudioReader(cacheDir)::readPcm) }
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
            val speakerSpec=LocalModels.speakers
            val speakerFile=File(LocalModels.directory(this,speakerSpec),speakerSpec.modelName)
            val speakers=separateSpeakers && (request.data.getInt("speakerCount", -1) == 2 || LocalModels.speakersEnabled(this))
            var shortChunks = 0
            var retries = 0
            val progressKey=LocalResumeKey(segment,pcm.size,LocalResumeFiles.pcmHash(pcm),
                backend.name + ":" + localRecognizerKey(spec,LocalModels.directory(this,spec),language),language.code,
                separateSpeakers,request.data.getInt("speakerCount",-1),request.data.getString("hotwords") ?: "",
                "${packageManager.getPackageInfo(packageName,0).longVersionCode}:${speakerFile.length()}:${speakerFile.lastModified()}",speakers)
            val saved=files.prepare(progressKey) {
                phase="speakers"
                val turns=if (!separateSpeakers) listOf(SpeakerTurns.Turn(0,pcm.size,null)) else timed("Diarize") {
                    diarizer.turns(pcm,request.data.getInt("speakerCount",-1)) { done,total ->
                        send(request,2){putInt("done",done);putInt("total",total);putString("phase","区分说话人")}
                    }
                }
                speakerDecision=if(separateSpeakers)diarizer.lastDecision else "关闭"
                phase="asr"
                LocalResumeProgress(progressKey,turns.map { ResumeTurn(it.start,it.end,it.speaker) },speakerDecision,
                    PauseChunks.split(pcm).map { ResumeChunk(it.start,it.end,it.speaker,it.overlapSamples,it.groupStart) })
            }
            var progress=requireNotNull(saved)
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
            for(index in progress.decoded.size until chunks.size){
                val chunk=chunks[index]
                currentCoroutineContext().ensureActive()
                if(request.id in cancelled)return
                val samples = chunk.end - chunk.start
                val pcmBlock = FloatArray(samples) { pcm[chunk.start + it] / 32768f }
                suspend fun decode(selected: ModelSpec): OfflineRecognizerResult {
                    val rec = timed("ModelLoad") { model(backend,language,selected) }
                    return timed("Recognize") {
                        val stream = rec.createStream()
                        try {
                            stream.acceptWaveform(pcmBlock, 16000)
                            rec.decode(stream)
                            rec.getResult(stream)
                        } finally { stream.release() }
                    }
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
                                    val canShort = !dropShort && !shortSpeech.failed
                                    val cut = if (canShort && request.data.getBoolean("allowPause") &&
                                        chunk.overlapSamples == 0 && (chunks.getOrNull(index+1)?.overlapSamples ?: 0) == 0)
                                        ShortPause.cut(pcmBlock) else null
                                    if (cut != null) {
                                        val pair = tryShortOrBase(short = {
                                            decodeShortPair(pcmBlock, cut) { engine.decode(it, language, true) }
                                        }, disable = { shortSpeech.failed = true }, base = { null })
                                        if (pair == null) {
                                            retries++
                                            engine.decode(pcmBlock, language, false)
                                        } else {
                                            shortChunks += 2
                                            pair
                                        }
                                    } else if (canShort && frames in 1..ShortPause.MAX_FRAMES) {
                                        tryShortOrBase(short = {
                                            engine.decode(pcmBlock, language, true).also { shortChunks++ }
                                        }, disable = {
                                            shortSpeech.failed = true
                                            retries++
                                        }, base = { engine.decode(pcmBlock, language, false) })
                                    } else engine.decode(pcmBlock, language, false)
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
                            usedKirin = true
                            return value
                        }
                    }
                    android.util.Log.i("TaoKirin", "backend=CPU frames=${senseVoiceFrames(samples)}")
                    return decode(spec)
                }
                val decoded = if (backend == LocalBackend.Cpu && request.data.getBoolean("allowShort") &&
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
                val value=ResumeDecoded(decoded.text,decoded.tokens.toList(),decoded.timestamps.map { it.toBits() },
                    decoded.lang,tags.dominant(chunk.start,chunk.end))
                progress=progress.append(value)
                files.save(progress)
                replay(value,chunk)
                send(request,2){putInt("done",index+1);putInt("total",chunks.size);putBoolean("kirin",usedKirin)}
            }
            if(request.id in cancelled)return
            val result=sentences.result()
            val delivered=send(request,3){
                timingFields()
                putStringArrayList("texts",ArrayList(result.map{it.text}));putStringArrayList("tags",ArrayList(result.map{it.speakerTag ?: ""}))
                putLongArray("starts",result.map{it.startMillis}.toLongArray());putLongArray("ends",result.map{it.endMillis}.toLongArray());putLong("duration",pcm.size/16L)
                if (app.resound.BuildConfig.QNN_SHORT) {
                    putLong("cpuMs", android.os.Process.getElapsedCpuTime())
                    putLong("samples", pcm.size.toLong())
                }
                putInt("shortChunks", shortChunks);putInt("shortRetries", retries)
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
    }
    override fun onBind(intent:Intent):IBinder=incoming.binder
    override fun onDestroy(){
        activeWake?.second?.release()
        queue.close();scope.cancel()
        // 进程退出统一回收原生资源，避免取消时与尚在执行的 JNI 并发释放。
        super.onDestroy();Process.killProcess(Process.myPid())
    }
}
