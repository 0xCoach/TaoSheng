package app.resound.link

import kotlinx.coroutines.flow.StateFlow
import java.time.LocalDate

/*
 * 智能体连接（卡 348）：界面与底层之间的约定。界面（Claude）只依赖这里，底层（Codex）负责实现。
 * 改签名需双方确认。时间一律毫秒时间戳。
 *
 * 手机把记忆打包、加密后交给官方通道转发，解密密钥只在提示词里，不上传。
 */

/** 能不能用：会员或体验点任一没到期都是 [Member]，由官方判断。[Unknown] 是还没查到（如没网），界面不能当成不能用 */
enum class LinkAccess { Unknown, Member, NonMember, Expired }

/** 用户可以开关的内容。[default] 是没动过时的状态：原话含身边的人说的话，由用户自己打开 */
enum class LinkShare(val default: Boolean = true) {
    Transcript(false), Places, Sleep, ScreenTime;
    companion object { val offByDefault = entries.filterNot { it.default }.toSet() }
}

/** [available] 为 false：App 里没启用这项功能，没有数据可给 */
data class LinkShareState(val on: Boolean = true, val available: Boolean = true)

/** [weeks] 含当前这一周；[All]、[Since] 没有固定周数 */
enum class LinkSpan(val weeks: Int?) { Month(5), Quarter(14), HalfYear(27), All(null), Since(null) }

/** 从什么时候开始给，结束总是今天。[since] 只在 [LinkSpan.Since] 时有值，当天之前的内容不给 */
data class LinkRange(val span: LinkSpan = LinkSpan.Quarter, val since: LocalDate? = null)

/** 预计要传多少字节 */
data class LinkSize(val digest: Long, val transcript: Long)

enum class WeekStage { Waiting, Sending, Done }

/** 一个自然周（周一到周日）。[month]、[index] 即“12月第3周”，跨月、跨年的周归周四所在的月份 */
data class WeekSync(
    val month: Int, val index: Int, val from: LocalDate, val to: LocalDate, val stage: WeekStage,
    /** 0～1，只在 [WeekStage.Sending] 时有意义 */
    val progress: Float = 0f,
) {
    /** 开头可能不是周一（用户选了从某天开始），按周日往回推到周四 */
    val year: Int get() = to.minusDays(3).year
}

/** 首次同步或补传的进度。[weeks] 从近到远；整理结果全部传完后才传原话 */
data class LinkSync(
    val weeks: List<WeekSync>, val transcriptsLeft: Int = 0,
    /** 没有在传：用户暂停了，或智能体有一会儿没来取了 */
    val paused: Boolean = false,
) {
    /** 本周和上周已经传完，可以开始提问 */
    val usable: Boolean get() = weeks.isNotEmpty() && weeks.take(2).all { it.stage == WeekStage.Done }

    /** 停下时留住进度；[start] 之前的不再传，从格子里去掉 */
    fun held(start: LocalDate? = null): LinkSync {
        val left = weeks.filter { start == null || it.to >= start }.map { if (it.stage == WeekStage.Sending) it.copy(stage = WeekStage.Waiting, progress = 0f) else it }
        return LinkSync(left, transcriptsLeft.coerceAtMost(left.size), paused = true)
    }
}

data class AgentLink(
    val id: String,
    /** 智能体自己报的名字，如 Muse；来自外部，界面按纯文本显示 */
    val name: String,
    val connectedAt: Long,
    /** 已同步到什么时候的记录；还没同步过为 null */
    val syncedUntil: Long?,
    val lastReadAt: Long?,
    /** 正在同步时有值 */
    val sync: LinkSync? = null,
) {
    /** 第一次同步停下后还要看到传到哪了；平时的更新很短，停下就不显示 */
    fun held(start: LocalDate? = null) = copy(sync = if (syncedUntil == null) sync?.held(start) else null)
}

/** 正在等待连接的提示词 */
data class PendingLink(val id: String, val prompt: String, val expiresAt: Long)

/** 通道正在开放。[until] 会随实际下载延后，最晚到 [latest] */
data class LinkOpening(
    val until: Long, val latest: Long,
    /** null 表示全部已连接的智能体 */
    val linkId: String?,
    /** 开放中但和官方通道断开，正在重连 */
    val reconnecting: Boolean = false,
)

/** 智能体想更新，而通道没开 */
data class LinkRequest(val linkId: String, val name: String, val at: Long)

data class AgentLinkState(
    /** 本机记录是否读完；false 时界面不显示空状态 */
    val loaded: Boolean = false,
    val access: LinkAccess = LinkAccess.Unknown,
    val maxLinks: Int = 5,
    val links: List<AgentLink> = emptyList(),
    val pending: PendingLink? = null,
    val opening: LinkOpening? = null,
    val request: LinkRequest? = null,
    val shares: Map<LinkShare, LinkShareState> = LinkShare.entries.associateWith { LinkShareState(it.default) },
    val range: LinkRange = LinkRange(),
)

/** [Offline] 手机没有网络；[Unreachable] 有网络，但到官方服务的线路不通 */
enum class LinkError { Offline, Unreachable, NotMember, TooMany, StorageFull, Unavailable }
class LinkException(val error: LinkError) : Exception(error.name)

interface AgentLinkService {
    val state: StateFlow<AgentLinkState>

    /** 查会员、连接列表和更新请求。没有连接、也没打开过这页的用户，不得因此发起网络请求 */
    suspend fun refresh()

    /** 生成一份新提示词并开始等待连接；已有未连接的提示词时换成新的。失败抛 [LinkException] */
    suspend fun prepare(): PendingLink
    /** 不等了（离开连接页） */
    fun cancelPending()

    /** 开放 30 分钟；[linkId] 为 null 时对全部已连接的智能体。失败抛 [LinkException] */
    suspend fun open(linkId: String? = null)
    /** 用户主动结束。没停下来的智能体两分钟内再来请求也不提示 */
    fun close()

    /** 对方点了“这次不用”：同一个智能体 30 分钟内不再提示 */
    fun dismissRequest(linkId: String)

    /** 断开。本机立即生效，没网也算成功，联网后再通知官方 */
    suspend fun disconnect(linkId: String)
    fun setShare(share: LinkShare, on: Boolean)
    /** 调大只补更早的；调小后，对方已经下载的收不回来 */
    fun setRange(range: LinkRange)
    /** 各个范围大约要传多少，按本机记录估算 */
    suspend fun measure(ranges: List<LinkRange>): List<LinkSize>
}
