package app.resound.envsound

import app.resound.platform.FileRef
import kotlinx.datetime.LocalDate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/*
 * 卡 070 环境音识别：界面与底层之间的约定。界面（Claude）只依赖这里的类型；底层（Codex）负责实现。
 * 改动这里的签名需要双方确认。只分析已录下的人声片段（录音逻辑不变），在转写前判断一次。
 */

/**
 * 电视等其他设备的影视声（有人声 + 强配乐 + 没认出“我”）怎么处理。和外放声音同一套说法，每往下一档多做一步；
 * 没有“不录音”，因为要先录下来才听得出。标记不算一档，始终会标。
 */
enum class MediaMode(val title: String) { SkipTranscribe("不转写"), NoDigest("不整理"), Keep("照常记录") }

data class EnvSoundSettings(
    /** 总开关；打开后才下载模型 */
    val enabled: Boolean = false,
    val media: MediaMode = MediaMode.Keep,
    /** 在事件里记下环境（标签） */
    val tags: Boolean = true,
    /** 记录对话中的特别声音 */
    val specialSounds: Boolean = true,
    /** 在摘要、回顾和卡片里显示环境；关掉后数据照存、搜索照用 */
    val showInSummaries: Boolean = true,
)

/** 已验证的 9 类环境标签（title 即给用户看的写法） */
enum class EnvTag(val title: String) {
    Music("音乐"), Keyboard("键盘声"), Rain("雨"), Pet("宠物"), Water("流水"),
    Appliance("家电"), Footsteps("脚步"), AlarmClock("闹钟"), Traffic("附近有车流"),
}

/** 对话中出现的特别声音：只记录、不提醒 */
enum class SpecialSound(val title: String) { BabyCry("婴儿哭声"), Knock("敲门"), DogBark("狗叫"), Siren("警笛") }

/** 一段录音的判断结果 */
enum class SegmentVerdict {
    /** 正常（含人声），照常转写 */
    Keep,
    /** 没人说话、只有音乐或环境声（多是歌词触发了人声检测）：照常转写并标出，不参与整理 */
    Skippable,
    /** 旧版“不转写”档跳过的：未转写，可找回 */
    Skipped,
    /** 疑似影视外放（按 MediaMode 处理） */
    Media,
}

data class SegmentSound(
    val segmentId: Long,
    val startAt: Long,
    val endAt: Long,
    val verdict: SegmentVerdict,
    /** 给用户看的原因，如“音乐”“环境音”“疑似影视”；Keep 为 null */
    val reason: String?,
    val tags: Set<EnvTag>,
    val sounds: Set<SpecialSound>,
    /** 用户点过“转写这段”找回 */
    val restored: Boolean = false,
    /** 用户点过“判断错了” */
    val reportedWrong: Boolean = false,
    /** 录音文件还在（保留期内）才能试听、找回 */
    val audioAvailable: Boolean,
    /** 没有转写，点“转写这段”可以找回 */
    val untranscribed: Boolean = false,
)

/** 一件事期间（按时间范围合并其录音段）出现的环境 */
data class EventSounds(val eventId: Long, val tags: Set<EnvTag>, val sounds: Set<SpecialSound>, val media: Boolean)

/** 某小时说话时的主要环境（时长最长的那种），给节奏卡用；没有录音的小时不出现；tagMs 是每种环境在这小时里的毫秒数 */
data class HourSound(val hour: Int, val tag: EnvTag?, val sounds: Set<SpecialSound>, val speechMinutes: Int, val tagMs: Map<EnvTag, Long> = emptyMap())

/** 节奏卡上的一段环境：from～to 点（含 to）都是这种环境，ms 是这几小时里的合计时长 */
data class EnvSpan(val tag: EnvTag, val from: Int, val to: Int, val ms: Long)

/** 标出的段数和纠正次数，给用户判断认得准不准 */
data class EnvStats(val days: Int, val marked: Int, val restored: Int, val reportedWrong: Int, val savedMinutes: Int)

sealed interface EnvModelState {
    data object NotDownloaded : EnvModelState
    data class Downloading(val progress: Float) : EnvModelState
    data object Ready : EnvModelState
    data class Failed(val message: String) : EnvModelState
}

interface EnvSoundRepository {
    val settings: StateFlow<EnvSoundSettings>
    fun update(settings: EnvSoundSettings)

    val model: StateFlow<EnvModelState>
    /** 打开总开关时界面调用；已下载则立即 Ready */
    fun downloadModel()

    /** 某天被判为 可跳过 / 已跳过 / 疑似影视 的录音段（原话页“已跳过 N 段”用），按时间排 */
    fun flagged(date: LocalDate): Flow<List<SegmentSound>>

    /** 某天各件事的环境；没有记录的事不在表里 */
    fun eventSounds(date: LocalDate): Flow<Map<Long, EventSounds>>

    fun hourly(date: LocalDate): Flow<List<HourSound>>

    fun stats(days: Int = 7): Flow<EnvStats>

    /** 找回：把这段送去转写（Skipped / 不转写的 Media）；保留期过了返回失败 */
    suspend fun restore(segmentId: Long): Result<Unit>

    /** 判断错了：本机记下这段的分数用于以后调阈值；若是 Skippable/Skipped 同时视为 Keep */
    fun reportWrong(segmentId: Long)

    /** 试听用：录音文件还在就返回，过期为 null */
    suspend fun audio(segmentId: Long): FileRef?
}
