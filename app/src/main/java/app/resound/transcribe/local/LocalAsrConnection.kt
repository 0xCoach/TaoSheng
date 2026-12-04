package app.resound.transcribe.local

import app.resound.diagnostics.FailureNotes

import app.resound.capture.CaptureTuning

import android.content.*
import android.os.*
import app.resound.transcribe.*
import kotlinx.coroutines.*
import java.util.UUID

internal class DraftAsrTiming {
    @Volatile var startedAt: Long? = null
    @Volatile var modelLoadMs: Long = 0
    @Volatile var recognizeMs: Long = 0
}

/** 应用进程持有一个共享连接，最后一个请求结束后空闲 [IDLE_MILLIS] 释放绑定（转写进程随之退出）。 */
internal class LocalAsrConnection(private val context:Context) {
    data class Metrics(val pid:Int,val modelLoads:Int,val timedChunks:Int,val chunks:Int,val language:String="auto",val detectedLanguages:List<String> = emptyList())
    private data class Pending(val started:CompletableDeferred<Unit>,val result:CompletableDeferred<AsrResult>,val progress:(String)->Unit,val backend:LocalBackend,val timings:SegmentTimings?,val draft:DraftAsrTiming?)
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
    private val receiver=Messenger(Handler(Looper.getMainLooper()){message->
        val data=message.data
        observeProcess(data)
        val request=pending[data.getString("id")] ?: return@Handler true
        if(message.what in setOf(3,4)) request.timings?.speakerDecision = data.getString("speakerDecision") ?: "未提供"
        if(message.what in setOf(3,4)) for(part in listOf(AsrPart.Prepare,AsrPart.Diarize,AsrPart.ModelLoad,AsrPart.Recognize)) {
            if(data.containsKey(part.name)) request.timings?.add(part,data.getLong(part.name))
        }
        if(message.what in setOf(3,4)) request.draft?.let {
            it.modelLoadMs = data.getLong("ModelLoad")
            it.recognizeMs = data.getLong("Recognize")
        }
        when(message.what){
            8 -> {
                val reason=data.getString("reason")?.takeIf { it in setOf("resume-start","progress-corrupt","progress-invalidated","progress-read-failed") } ?: "other"
                val segment=data.getString("segment")?.takeIf { it.matches(Regex("(segment:[0-9]+|audio:[a-f0-9]{64})")) } ?: "unknown"
                PipelineTimes.record(context,"192续转 id=$segment 原因=$reason 总块=${data.getInt("total")} 起始块=${data.getInt("done")+1} 已完成=${data.getInt("done")}")
            }
            // 分人进度的数字是模型内部的分析窗口数，不是人数：显示成百分比，并注明分人始终在 CPU 上跑
            2->{
                val done=data.getInt("done");val total=data.getInt("total").coerceAtLeast(1)
                request.progress(if(data.getString("phase")!=null) "区分说话人 · ${done*100/total}%"
                    else "${if(request.backend==LocalBackend.Npu) "NPU" else "CPU"} 识别文字 · 第 $done/$total 小段")
            }
            5->if(data.getInt("position")>1)request.progress("等待前面的本地转写 · 队列 ${data.getInt("position")}")
            6->{
                request.draft?.startedAt = data.getLong("startedAt", SystemClock.elapsedRealtime())
                request.started.complete(Unit)
            }
            3->{
                runCatching {
                    val texts=data.getStringArrayList("texts").orEmpty();val starts=requireNotNull(data.getLongArray("starts"));val ends=requireNotNull(data.getLongArray(
                        "ends"));val tags=data.getStringArrayList("tags")
                    check(texts.size==starts.size && starts.size==ends.size)
                    val result=AsrResult(texts.mapIndexed{i,text->AsrSentence(starts[i],ends[i],text,tags?.getOrNull(i)?.takeIf{it.isNotBlank()})},data.getLong("duration"),null)
                    lastMetrics=Metrics(data.getInt("pid"),data.getInt("loads"),data.getInt("timedChunks"),data.getInt("chunks"),data.getString("language") ?: "auto",data
                        .getStringArrayList("detectedLanguages").orEmpty())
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
        death.complete(Unit)
        binding?.completeExceptionally(AsrException(AsrError.LocalEngine))
        for(request in pending.values){request.started.complete(Unit);request.result.completeExceptionally(AsrException(AsrError.LocalEngine, detail = "local-unbound"))}
        disconnect()
    }
    private fun disconnect() {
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
    suspend fun recognize(audio:AsrAudio,backend:LocalBackend,language:LocalAsrLanguage=LocalAsrLanguage.Auto,progress:(String)->Unit):AsrResult =
        recognize(audio, backend, language, null, progress)

    suspend fun recognizeDraft(audio: AsrAudio, backend: LocalBackend, language: LocalAsrLanguage, timing: DraftAsrTiming): AsrResult =
        recognize(audio, backend, language, timing) {}

    private suspend fun recognize(audio:AsrAudio,backend:LocalBackend,language:LocalAsrLanguage,draft:DraftAsrTiming?,progress:(String)->Unit):AsrResult=withContext(Dispatchers.Main.immediate){
        idle?.cancel();idle=null
        val id=UUID.randomUUID().toString()
        val request=Pending(CompletableDeferred(),CompletableDeferred(),progress,backend,
            if (draft == null) currentCoroutineContext()[SegmentTimings] else null,draft)
        pending[id]=request
        var messenger:Messenger?=null
        try {
            messenger=connect()
            val hotwords = if (draft == null) currentCoroutineContext()[LocalResumeRequest]?.hotwords else null
            messenger.send(Message.obtain(null,1).apply{replyTo=receiver;data=Bundle().apply{putString("id",id)
                if (draft != null) putBoolean("draft", true) else {
                    putString("segment", request.timings?.segmentId?.let { "segment:$it" } ?: "audio:${LocalResumeFiles.hash(audio.file.path.toByteArray())}")
                    putString("hotwords", hotwords ?: "")
                }
                putString("path",audio.file.path);putString("pcmPath",
                audio.pcmFile?.path);putString("backend",backend.name);putString("language",language.code);putBoolean("separateSpeakers",audio.separateSpeakers);putInt(
                "speakerCount", audio.speakerCount ?: -1);putLong("timeoutMillis",InferenceWakeLock.timeoutMillis(audio.durationMillis))}})
            // 排队期间不消耗模型执行超时，调用方取消仍会立即生效。
            request.started.await()
            try { withTimeout(InferenceWakeLock.timeoutMillis(audio.durationMillis)){request.result.await()} }
            catch(e:TimeoutCancellationException){diagnostic("local-inference-timeout");throw AsrException(AsrError.Interrupted, detail = "local-inference-timeout")}
        } finally {
            if(!request.result.isCompleted)runCatching{
                // 仅释放/清除临时资源；失败不改变已确定的业务结果，可忽略。
                messenger?.send(Message.obtain(null,7).apply{data=Bundle().apply{putString("id",id)}})}
            pending.remove(id)
            if(pending.isEmpty())idle=scope.launch{delay(IDLE_MILLIS);if(pending.isEmpty())disconnect()}
        }
    }
    companion object {
        // API 14 起支持；继承主进程（包括录音前台服务）的优先级，不额外申请传感器能力。
        internal const val BIND_FLAGS = Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
        /** 比一段录音最长 5 分钟多 1 分钟：一直有人说话时模型常驻、录完就转不用反复加载；安静下来才退出省内存 */
        val IDLE_MILLIS = CaptureTuning.MAX_SEGMENT_SAMPLES * 1000L / CaptureTuning.SAMPLE_RATE + 60_000L
        private val instances=mutableMapOf<String,LocalAsrConnection>()
        @Synchronized fun get(context:Context)=instances.getOrPut(context.packageName){LocalAsrConnection(context.applicationContext)}
    }
}
