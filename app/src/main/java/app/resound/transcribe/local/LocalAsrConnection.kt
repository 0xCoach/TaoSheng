package app.resound.transcribe.local

import app.resound.diagnostics.FailureNotes
import app.resound.MediaWorkBudget

import app.resound.capture.CaptureTuning

import android.content.*
import android.os.*
import app.resound.transcribe.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/** 应用进程持有一个共享连接，最后一个请求结束后按 [localAsrIdle] 释放绑定（转写进程随之退出）。 */
internal class LocalAsrConnection(private val context:Context) {
    data class Metrics(val pid:Int,val modelLoads:Int,val timedChunks:Int,val chunks:Int,val language:String="auto",val detectedLanguages:List<String> = emptyList(),
        val shortChunks:Int=0, val shortRetries:Int=0, val loadMs:Long=0, val inferMs:Long=0, val cpuMs:Long=0, val samples:Long=0,
        val htpShort:Int=0, val htpLong:Int=0, val cpuLanes:Int=1, val cpuThreads:Int=0, val finalLanes:Int=1,
        val qnnSingle:Int=0, val kirinChunks:Int=0, val resumedChunks:Int=0,
        val candidate:String?=null, val candidateChunks:Int=0, val candidateFallbacks:Int=0, val acceleratorRuns:Int=0)
    private data class Pending(val started:CompletableDeferred<Unit>,val result:CompletableDeferred<AsrResult>,val progress:(String)->Unit,val backend:LocalBackend,val timings:SegmentTimings?,var activeTrial:String?=null)
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val pending=linkedMapOf<String,Pending>()
    private var idle:Job?=null
    private var bound=false
    private var connection:ServiceConnection?=null
    private var binding:CompletableDeferred<Messenger>?=null
    private var death=CompletableDeferred<Unit>()
    private var closing:CompletableDeferred<Unit>?=null
    private var processInstance:String?=null
    private var processRecreated="unknown"
    private var processPid:Int?=null
    var lastMetrics:Metrics?=null;private set
    // 只保留最近完成的小段。设备支持、设置偏好和实际执行结果可能不同。
    private val recent = MutableStateFlow<String?>(null)
    val lastEngine = recent.asStateFlow()
    private val receiver=Messenger(Handler(Looper.getMainLooper()){message->
        val data=message.data
        LocalAsrCpu.meter.observe(data.getLong("processStartMs", -1L), data.getLong("cpuMs", -1L))
        observeProcess(data)
        val request=pending[data.getString("id")] ?: return@Handler true
        if (data.containsKey("heap")) MediaWorkBudget.asrSample(data.getLong("heap"), data.getLong("limit"), data.getLong("native"))
        if(message.what in setOf(3,4)) request.timings?.speakerDecision = data.getString("speakerDecision") ?: "未提供"
        if(message.what in setOf(3,4)) for(part in listOf(AsrPart.Prepare,AsrPart.Diarize,AsrPart.DiarizeCpu,AsrPart.ModelLoad,AsrPart.Recognize)) {
            if(data.containsKey(part.name)) request.timings?.add(part,data.getLong(part.name))
        }
        when(message.what){
            9 -> request.activeTrial = when {
                !data.getBoolean("active") -> null
                data.getBoolean("candidate") -> "candidate-lost"
                data.getBoolean("cpu") -> "cpu-streams-lost"
                else -> "short-engine-lost"
            }
            8 -> {
                val reason=data.getString("reason")?.takeIf { it in setOf("resume-start","progress-corrupt","progress-invalidated","progress-read-failed") } ?: "other"
                val segment=data.getString("segment")?.takeIf { it.matches(Regex("(segment:[0-9]+|audio:[a-f0-9]{64})")) } ?: "unknown"
                PipelineTimes.record(context,"192续转 id=$segment 原因=$reason 总块=${data.getInt("total")} 起始块=${data.getInt("done")+1} 已完成=${data.getInt("done")}")
            }
            // 分人进度的数字是模型内部的分析窗口数，不是人数：显示成百分比，并注明分人始终在 CPU 上跑
            2->{
                val done=data.getInt("done");val total=data.getInt("total").coerceAtLeast(1)
                if (data.getString("phase") != null) {
                    request.progress("区分说话人 · ${done*100/total}%")
                } else {
                    val engine = when {
                        data.getBoolean("vox") -> "VoxNexus 28M · CPU"
                        data.getBoolean("kirin") -> "SenseVoice · HiAI"
                        request.backend == LocalBackend.Npu -> "SenseVoice · NPU"
                        else -> "SenseVoice · CPU"
                    }
                    recent.value = engine
                    request.progress("$engine · 第 $done/$total 小段")
                }
            }
            5->if(data.getInt("position")>1)request.progress("等待前面的本地转写 · 队列 ${data.getInt("position")}")
            6->request.started.complete(Unit)
            3->{
                runCatching {
                    val texts=data.getStringArrayList("texts").orEmpty();val starts=requireNotNull(data.getLongArray("starts"));val ends=requireNotNull(data.getLongArray(
                        "ends"));val tags=data.getStringArrayList("tags")
                    check(texts.size==starts.size && starts.size==ends.size)
                    val result=AsrResult(texts.mapIndexed{i,text->AsrSentence(starts[i],ends[i],text,tags?.getOrNull(i)?.takeIf{it.isNotBlank()})},data.getLong("duration"),null)
                    lastMetrics=Metrics(data.getInt("pid"),data.getInt("loads"),data.getInt("timedChunks"),data.getInt("chunks"),data.getString("language") ?: "auto",data
                        .getStringArrayList("detectedLanguages").orEmpty(),data.getInt("shortChunks"),
                        data.getInt("shortRetries"),data.getLong("ModelLoad"),data.getLong("Recognize"),data.getLong("cpuMs"),data.getLong("samples"),
                        data.getInt("htpShort"), data.getInt("htpLong"), data.getInt("cpuLanes",1), data.getInt("cpuThreads"), data.getInt("finalLanes", 1),
                        data.getInt("qnnSingle"), data.getInt("kirinChunks"), data.getInt("resumedChunks"),
                        data.getString("candidate"), data.getInt("candidateChunks"), data.getInt("candidateFallbacks"), data.getInt("acceleratorRuns"))
                    request.result.complete(result)
                }.onFailure {
                    FailureNotes.record("transcribe/local/LocalAsrConnection.kt:45", it)
                }.onFailure{request.result.completeExceptionally(AsrException(AsrError.Protocol))}
                request.started.complete(Unit)
            }
            4->{
                PipelineTimes.record(context, "${System.currentTimeMillis()} ${LocalAsrFailure.diagnostic(data)}")
                request.started.complete(Unit)
                request.result.completeExceptionally(LocalAsrFailure.exception(data))
            }
        }
        true
    })
    private fun diagnostic(stage:String) = BackgroundTranscribeDiagnostics.record(context,stage,processRecreated,processPid)
    private fun observeProcess(data:Bundle) {
        val instance=data.getString("processInstance") ?: return
        if(instance==processInstance)return
        val prefs=context.getSharedPreferences("local-asr-process",Context.MODE_PRIVATE)
        val previous=prefs.getString("instance",null)
        processRecreated=previous?.let{(it!=instance).toString()} ?: "unknown"
        processInstance=instance;processPid=data.getInt("pid")
        prefs.edit().putString("instance",instance).apply()
        diagnostic("local-process-connected")
    }
    private fun broken() {
        diagnostic("local-binding-lost")
        // Main.immediate 可能在 complete 内立刻发起重试。先摘掉旧连接，再唤醒其请求快照。
        val lost = pending.values.toList()
        val old = binding
        death.complete(Unit)
        disconnect()
        old?.completeExceptionally(AsrException(AsrError.LocalEngine))
        for (request in lost) {
            request.started.complete(Unit)
            val reason = request.activeTrial ?: "local-unbound"
            request.result.completeExceptionally(AsrException(AsrError.LocalEngine, detail = reason))
        }
    }
    private fun disconnect() {
        MediaWorkBudget.disconnected()
        idle?.cancel();idle=null
        if(bound){closing=death;runCatching{
            // 仅释放/清除临时资源；失败不改变已确定的业务结果，可忽略。
            context.unbindService(connection!!)};diagnostic("local-unbound")}
        bound=false;connection=null;binding=null
    }
    private suspend fun connect():Messenger {
        binding?.let{return awaitBinding(it)}
        closing?.let{withTimeoutOrNull(3000){it.await()};closing=null}
        binding?.let{return awaitBinding(it)}
        val ready=CompletableDeferred<Messenger>();binding=ready;death=CompletableDeferred()
        val generation=death
        val conn=object:ServiceConnection {
            override fun onServiceConnected(name:ComponentName,binder:IBinder){
                if(binding!==ready)return
                try {binder.linkToDeath({scope.launch{generation.complete(Unit);if(binding===ready)broken()}},0);ready.complete(Messenger(binder))}
                catch(caught:Exception){
                    FailureNotes.record("transcribe/local/LocalAsrConnection.kt:97", caught)
                   broken()}
            }
            override fun onServiceDisconnected(name:ComponentName){if(binding===ready)broken()}
            override fun onBindingDied(name:ComponentName){if(binding===ready)broken()}
            override fun onNullBinding(name:ComponentName){if(binding===ready)broken()}
        }
        connection=conn
        bound=context.bindService(Intent(context,LocalAsrService::class.java),conn,BIND_FLAGS)
        if(!bound)broken()
        return awaitBinding(ready)
    }
    private suspend fun awaitBinding(ready:CompletableDeferred<Messenger>):Messenger = try {
        withTimeout(15_000){ready.await()}
    } catch(e:TimeoutCancellationException) {
        diagnostic("local-bind-timeout")
        // 绑定超时也属于引擎失败，清掉旧连接后 CPU 才能重新绑定。
        if(binding===ready)broken()
        throw AsrException(AsrError.LocalEngine)
    }
    private var shortCrashed = false
    internal var baselineOnly = false
    // 改变切点会改变部分录音的识别结果，仅供独立对照实验显式打开。
    internal var allowPause = false
    internal var cpuLimit = if (app.resound.BuildConfig.QNN_DUAL) 4 else 1
    private var cpuCrashed = false
    private var candidateCrashed = false
    suspend fun recognize(audio:AsrAudio,backend:LocalBackend,language:LocalAsrLanguage=LocalAsrLanguage.Auto,progress:(String)->Unit):AsrResult=withContext(Dispatchers.Main.immediate){
        val kirin = backend == LocalBackend.Cpu && language == LocalAsrLanguage.Auto &&
            KirinRecognizer.candidate && context.getSharedPreferences("local-asr", 0).getBoolean("kirinAuto", true)
        val allow = ((app.resound.BuildConfig.QNN_SHORT && backend == LocalBackend.Npu) || kirin) &&
            !baselineOnly && !shortCrashed
        val limit = if (backend == LocalBackend.Cpu && !kirin && !cpuCrashed && !baselineOnly) cpuLimit else 1
        val candidate = if (backend == LocalBackend.Cpu && !baselineOnly && !candidateCrashed)
            candidateFactory?.select(language, currentCoroutineContext()[CandidateRequest]?.mode) else null
        try { runRequest(audio,backend,language,allow,limit,progress,candidate) }
        catch (e: AsrException) {
            // 加速 JNI 导致服务退出时只重新绑定一次，从已保存的完整块继续。
            when {
                e.detail == "candidate-lost" && candidate != null -> candidateCrashed = true
                e.detail == "cpu-streams-lost" && limit > 1 -> cpuCrashed = true
                e.detail == "short-engine-lost" && allow -> shortCrashed = true
                else -> throw e
            }
            runRequest(audio,backend,language,false,1,progress,null)
        }
    }
    private suspend fun runRequest(audio:AsrAudio,backend:LocalBackend,language:LocalAsrLanguage,allowShort:Boolean,cpuLimit:Int,progress:(String)->Unit,candidate:String?):AsrResult {
        idle?.cancel();idle=null
        val id=UUID.randomUUID().toString()
        val request=Pending(CompletableDeferred(),CompletableDeferred(),progress,backend,currentCoroutineContext()[SegmentTimings])
        pending[id]=request
        var messenger:Messenger?=null
        try {
            messenger=connect()
            messenger.send(Message.obtain(null,1).apply{replyTo=receiver;data=Bundle().apply{putBoolean("allowShort",allowShort);putBoolean("allowPause",allowPause);putInt("cpuLimit",cpuLimit);putString("id",id);putString("segment", request.timings?.segmentId?.let { "segment:$it" } ?: "audio:${LocalResumeFiles.hash(audio.file.path.toByteArray())}");putString("hotwords", currentCoroutineContext()[LocalResumeRequest]?.hotwords ?: "");putString("path",audio.file.path);putString("pcmPath",
                audio.pcmFile?.path)
                if (candidate != null) putString("candidate",candidate)
                audio.sharedSpeech?.let { putString("vadPcm", it.fingerprint); putByteArray("vadFrames", it.frames) }
                putString("backend",backend.name);putString("language",language.code);putBoolean("separateSpeakers",audio.separateSpeakers);putInt(
                "speakerCount", audio.speakerCount ?: -1);putLong("timeoutMillis",InferenceWakeLock.timeoutMillis(audio.durationMillis))}})
            // 排队期间不消耗模型执行超时，调用方取消仍会立即生效。
            request.started.await()
            return try { withTimeout(InferenceWakeLock.timeoutMillis(audio.durationMillis)){request.result.await()} }
            catch(e:TimeoutCancellationException){diagnostic("local-inference-timeout");throw AsrException(AsrError.Interrupted, detail = "local-inference-timeout")}
        } finally {
            if(!request.result.isCompleted)runCatching{
                // 仅释放/清除临时资源；失败不改变已确定的业务结果，可忽略。
                messenger?.send(Message.obtain(null,7).apply{data=Bundle().apply{putString("id",id)}})}
            pending.remove(id)
            if (pending.isEmpty()) idle = scope.launch {
                // 真正空闲后再缩短驻留。新请求会取消计时，绝不解绑在途推理。
                localAsrIdle({ batching() || MediaWorkBudget.releaseIdleModel(context) })
                if (pending.isEmpty()) disconnect()
            }
        }
    }
    private fun batching()=EarlyTranscribe.shouldBatch(context.getSystemService(PowerManager::class.java).isInteractive,
        context.getSystemService(BatteryManager::class.java).isCharging,mayRunLocally=true)
    companion object {
        // API 14 起支持；继承主进程（包括录音前台服务）的优先级，不额外申请传感器能力。
        internal const val BIND_FLAGS = Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
        /** 比一段录音最长 5 分钟多 1 分钟：一直有人说话时模型常驻、录完就转不用反复加载；安静下来才退出省内存。
         *  再延长省不了几次启动，缩短则启动次数成倍增加。 */
        val IDLE_MILLIS = CaptureTuning.MAX_SEGMENT_SAMPLES * 1000L / CaptureTuning.SAMPLE_RATE + 60_000L
        private val instances=mutableMapOf<String,LocalAsrConnection>()
        @Synchronized fun get(context:Context)=instances.getOrPut(context.packageName){LocalAsrConnection(context.applicationContext)}
    }
}

/** 引擎转完后留多久。锁屏攒批时下一批至少 10 分钟后才来，多留也等不到，转完一分钟就退；其余情况留满 [LocalAsrConnection.IDLE_MILLIS]。 */
internal suspend fun localAsrIdle(batching:()->Boolean) {
    var waited=0L
    while(waited<LocalAsrConnection.IDLE_MILLIS) {
        delay(60_000L);waited+=60_000L
        if(batching())return
    }
}
