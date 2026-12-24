package app.resound.redo

import app.resound.transcribe.TranscribeSource
import kotlinx.coroutines.flow.StateFlow

/*
 * 卡 071 重做与选转写模型：界面（Claude）与底层（Codex）的约定。改签名需双方确认。
 */

/** 一种转写方式；只有 ready 的能选。note 写不能用的原因（如“未填密钥”“模型未下载”） */
data class AsrOption(val source: TranscribeSource, val title: String, val ready: Boolean, val note: String? = null)

/** 一个整理模型；ready = 已填密钥（检测过且通过时 checked = true）；current = 平时整理正在用的那个 */
data class LlmOption(val presetId: String, val title: String, val ready: Boolean, val checked: Boolean = false, val note: String? = null, val current: Boolean = false)

/** 重做默认用平时正在用的模型；它用不了时先选别的自己的模型，官方服务放最后，不替用户决定花点数 */
internal fun defaultLlm(options: List<LlmOption>): String? = options.filter { it.ready }.let { ready ->
    (ready.firstOrNull { it.current } ?: ready.firstOrNull { it.presetId != app.resound.digest.OfficialLlmProvider.ID } ?: ready.firstOrNull())?.presetId
}

/** 按时长估算：用时按本机实测（本机识别）或经验值（云端），花费按各自单价；估不出为 null */
data class AsrEstimate(val etaMillis: Long?, val costYuan: Double?)

/** 转写方式的选项与估算：重做和导入共用 */
interface AsrChooser {
    val options: StateFlow<List<AsrOption>>
    /** 上次在重做/导入里选的；没选过为设置里当前用的 */
    val lastChoice: StateFlow<TranscribeSource>
    fun remember(source: TranscribeSource)
    fun estimate(durationMs: Long, source: TranscribeSource): AsrEstimate
}

enum class RedoScope {
    /** 原话不动，只重新整理 */
    DigestOnly,
    /** 重新转写后再重新整理 */
    TranscribeAndDigest,
    /** 只重新转写（原话页选录音段时） */
    TranscribeOnly,
    /** 把选中的几条记录合并成一条：原话不重转写，只把它们的原话合起来重新分析 */
    Merge,
}

/** 要不要重新转写原话 */
val RedoScope.transcribes: Boolean get() = this == RedoScope.TranscribeAndDigest || this == RedoScope.TranscribeOnly

/** 要不要让大模型重新分析原话 */
val RedoScope.digests: Boolean get() = this == RedoScope.DigestOnly || this == RedoScope.TranscribeAndDigest || this == RedoScope.Merge

/** 合并时相邻两条记录的最大允许间隔：超过就不让合（避免合出一条横跨很久的事） */
const val MERGE_MAX_GAP_MS = 30 * 60_000L

/** 首页选事件时给 eventIds；原话页选录音段时给 segmentIds。asr 只在需要转写时用 */
data class RedoRequest(
    val eventIds: List<Long> = emptyList(),
    val segmentIds: List<Long> = emptyList(),
    val scope: RedoScope,
    val asr: TranscribeSource? = null,
    val llmPresetId: String? = null,
)

data class RedoEstimate(
    val events: Int,
    val segments: Int,
    val audioMs: Long,
    /** 原声已过期、只能重新整理的事件 / 段数 */
    val expiredEvents: Int,
    val expiredSegments: Int,
    /** 手动编辑过的事件数（重做会覆盖，界面要提醒） */
    val editedEvents: Int,
    val etaMillis: Long?,
    val costYuan: Double?,
    /** 合并时：参与合并的原话行数 */
    val mergeLines: Int = 0,
    /** 合并时：相邻两条记录之间的最大间隔（毫秒）；不足两条为 null */
    val mergeGapMillis: Long? = null,
    /** 合并时：原话太长，一次读不完 */
    val mergeTooLong: Boolean = false,
    /** 卡 211：要重新转写的录音里人工改过几句（重转会覆盖） */
    val editedLines: Int = 0,
)

sealed interface RedoJobState {
    /** stage 给人看，如“重新转写 3/12 段”“重新整理” */
    data class Running(val stage: String, val fraction: Float) : RedoJobState
    /** 完成；undoable = 还能撤销到重做前 */
    data class Done(val summary: String, val undoable: Boolean) : RedoJobState
    data class Failed(val message: String) : RedoJobState
    data object Cancelled : RedoJobState
    data object Undone : RedoJobState
}

data class RedoJob(val id: String, val title: String, val request: RedoRequest, val state: RedoJobState, val createdAt: Long)

/**
 * 卡 219（#61）：一天内最近一次重做的撤销入口。以数据库里的撤销快照为准，点了“好”关掉任务后也还在，
 * 快照过期（1 天）或被下一次重做顶掉才消失。scope/title 为 null = 0.5.4 及以前关掉的任务，不知道是哪种重做。
 */
data class RedoUndoable(val jobId: String, val at: Long, val expiresAt: Long, val title: String?, val scope: RedoScope?)

interface RedoService {
    val asr: AsrChooser
    val llmOptions: StateFlow<List<LlmOption>>
    suspend fun estimate(request: RedoRequest): RedoEstimate
    /** 进行中和最近完成的（完成的保留到 dismiss 或 1 天） */
    val jobs: StateFlow<List<RedoJob>>
    /** 后台进行；同一时间只跑一个，其余排队 */
    fun start(request: RedoRequest): String
    fun cancel(id: String)
    /** 恢复到重做前（只保留最近一次）；失败给人看的原因 */
    suspend fun undo(id: String): Result<Unit>
    fun dismiss(id: String)
    /** 卡 219：还能撤销的最近一次重做（不管任务关没关） */
    val undoable: StateFlow<RedoUndoable?>
}

/** 点“重做完成”通知打开 App 时 Intent 里带的任务 id */
const val EXTRA_REDO_JOB = "app.resound.redoJob"
