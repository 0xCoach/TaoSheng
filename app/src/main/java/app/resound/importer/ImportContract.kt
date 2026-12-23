package app.resound.importer

import app.resound.transcribe.TranscribeSource

import android.net.Uri
import kotlinx.coroutines.flow.StateFlow

/*
 * 导入录音与界面之间的约定。界面（Claude）只依赖这里；底层（Codex）实现。
 *
 * 最常见的用法：在录音机等 App 里点“分享 → 回响”，把音频推过来转写和整理。
 * 导入的录音和平时录的一样，按“原声保留天数”保存（卡 077 起），可以回放。
 */

/** 文件信息：名字、时长、建议的开始时间 */
data class ImportInfo(
    val displayName: String,
    val durationMillis: Long,
    /** 接收时给确认页的建议值。读不到原始时间时为“导入时间 − 时长”，并标 [importTime]。 */
    val suggestedStartAt: Long?,
    val startEstimated: Boolean = false,
    /** 卡 336：文件里读不到原始时间（录制元数据、文件名、修改时间都没有），建议值按导入时间算。一定同时 [startEstimated]。 */
    val importTime: Boolean = false,
)

/** 收到但还没开始的导入（等用户确认开始时间） */
data class PendingImport(val id: String, val info: ImportInfo,
    val existingRecordId: Long? = null, val alreadyImported: Boolean = false)

/** 导入进度：解码 → 切段 → 入库；之后片段进入正常转写队列 */
data class ImportProgress(
    val running: Boolean,
    val fileName: String?,
    val percent: Int,
    /** 排在后面还没开始的文件数 */
    val queued: Int,
    val segments: Int,
    val error: String?,
)

interface AudioImporter {
    /**
     * 收到文件（别的 App 分享过来，或在回响里选的）：立刻复制到缓存（分享来的读权限是临时的），读出信息，
     * 放进 [pending] 等用户确认。读不出声音的返回失败（给人看的原因），不进 pending。
     */
    suspend fun receive(uris: List<Uri>): List<Result<PendingImport>>

    /** 等确认的导入（界面看到不为空就弹确认面板） */
    val pending: StateFlow<List<PendingImport>>

    /** 用户确认开始时间后开始；多个文件排队依次导入 */
    fun start(id: String, startAt: Long)

    /** 卡 071：指定这次用哪种方式转写（null = 设置里当前用的）；只对这次导入生效，不改设置 */
    fun start(id: String, startAt: Long, asr: TranscribeSource?) = start(id, startAt)

    /** 不导入了：删掉缓存副本 */
    fun discard(id: String)

    val progress: StateFlow<ImportProgress>

    /** 卡 345：导入文件里还没转写完的段数（切好段、等着或正在转写） */
    val transcribing: StateFlow<Int>

    /** 卡 345：停掉全部导入和它们没转完的转写，重启后也不再继续；转好的保留，原文件不动 */
    fun stopAll()
}
