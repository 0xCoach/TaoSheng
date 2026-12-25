package app.resound.voiceprint

import kotlinx.coroutines.flow.StateFlow

/*
 * 声纹（认出“我”）与界面之间的约定。界面（Claude）只依赖这里；底层（Codex）实现。改签名需双方确认。
 *
 * 认出的结果写在转写句的 speakerName（"我"）和 speakerScore（0..1 相似度）上；
 * 界面按 speakerScore 显示“我”或“可能是我？”。
 */

data class VoiceprintState(
    /** 已录入的“我”的样本条数 */
    val samples: Int,
    /** 样本总时长（秒） */
    val seconds: Int,
    /** 样本够不够用来认人（总时长 ≥ 30 秒且 ≥ 3 条） */
    val ready: Boolean,
    /** 已比对过声纹的录音段数 / 还在排队的段数 */
    val processedSegments: Int,
    val pendingSegments: Int,
    val lastError: String?,
    /** “我”的可信样本来自几个不同的日期；日子越分散，换了环境越认得准 */
    val days: Int = 0,
    /** 用来对照的别人的声音条数（不具名的加上已命名人物的）；满 5 条后判断更准 */
    val others: Int = 0,
)

/** “听一句，是不是你”：挑出来请用户确认的一句。回答用 [VoiceprintRepository.markMe] / [VoiceprintRepository.markNotMe]。 */
data class VoiceprintQuestion(val lineId: Long, val text: String, val at: Long, val millis: Long)

data class VoiceprintPerson(val id: Long, val name: String, val samples: Int, val seconds: Int, val ready: Boolean)

/** 一条声纹样本：来自原话标注、录入或自动学习；key 供删除使用。 */
data class VoiceprintSample(
    val key: String,
    val origin: SampleOrigin,
    /** 来自原话时的句子 id 与文字；原话已删时 text 为 null */
    val lineId: Long?,
    val text: String?,
    /** 原话开始时间，或录入时间 */
    val at: Long,
    val millis: Long,
    val state: SampleState,
    val note: String? = null,
    /** 能否回放：有保存的声音副本，或原录音还在 */
    val playable: Boolean = false,
)
enum class SampleOrigin { Line, Recorded, Auto }
enum class SampleState { Active, Pending, Failed }

/** 被标成（或认成）此人的原话；inVoiceprint 表示已作为声纹样本 */
data class PersonLine(val lineId: Long, val text: String, val startAt: Long, val endAt: Long, val manual: Boolean, val inVoiceprint: Boolean)

interface VoiceprintRepository {
    val people: StateFlow<List<VoiceprintPerson>>
    suspend fun addPerson(name: String): Result<Long>
    fun renamePerson(id: Long, name: String)
    fun deletePerson(id: Long)
    /** [onlyThis]：只改这一句，不动同组的其他句子；这一句从此单独成组 */
    suspend fun nameAndAssign(lineId: Long, name: String, onlyThis: Boolean = false): Result<Unit>
    fun assignPerson(lineId: Long, personId: Long)
    fun clearIdentity(lineId: Long, onlyThis: Boolean = false)
    /** 和这一句同组、会一起改的句子共有几句（含它自己） */
    suspend fun groupSize(lineId: Long): Int = 1
    suspend fun enrollPerson(personId: Long, pcm: ShortArray): Result<Unit>

    /** 此人的全部声纹样本（含等待上传/失败的） */
    fun samples(personId: Long): kotlinx.coroutines.flow.Flow<List<VoiceprintSample>>
    /** 最近被标成/认成此人的原话（最多 100 条） */
    fun lines(personId: Long): kotlinx.coroutines.flow.Flow<List<PersonLine>>
    /** 删除一条样本；原话上的人物标注保留 */
    fun deleteSample(key: String)
    /** 取样本的可播放 wav；没有声音（旧样本未保存且原录音已清理）返回 null */
    suspend fun sampleAudio(key: String): java.io.File?

    /** 样本回放副本及临时回放文件的字节数，不含识别向量和原录音。 */
    val sampleAudioBytes: StateFlow<Long>
    /** 仅清除回放声音；旧样本不再回退到原录音，声纹识别与人物标注保持。 */
    suspend fun clearSampleAudio(): Result<Unit>

    val state: StateFlow<VoiceprintState>

    /** 用户确认“这句是我说的”：把这句（连同同一段录音里同一编号的其他句子）的声音加为“我”的样本，并重新比对 */
    fun markMe(lineId: Long)

    /** 用户纠正“这句不是我”：清掉这句（及同组）的“我”，以后不再自动标成我；声音清楚时留作不具名的对照 */
    fun markNotMe(lineId: Long)

    /** 挑最值得确认的几句；可能要算几秒，可取消，不改任何身份。没有合适的返回空列表 */
    suspend fun questions(limit: Int = 10): List<VoiceprintQuestion> = emptyList()

    /** 这一句的可播放 wav；录音已清理返回 null */
    suspend fun questionAudio(lineId: Long): java.io.File? = null

    /** 删除全部“我”的样本和已有的认人结果 */
    fun reset()

    /** 用录音机界面录下的一段音频作为样本（录入流程用，PCM16 单声道 16k） */
    suspend fun enrollPcm(pcm: ShortArray): Result<Unit>
}

/** 判断阈值。10-23 真机：本人约 0.40–0.89（多数 ≥0.6），电脑合成音和视频 ≤0.25；样本还少，之后按“不是我”的纠正再调 */
object VoiceprintThresholds {
    /** 不低于这个分数，直接显示“我” */
    const val SURE = 0.65f

    /** 介于 MAYBE 与 SURE 之间，显示“可能是我？” */
    const val MAYBE = 0.45f
}
