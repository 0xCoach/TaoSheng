package app.resound.ui.link

import app.resound.link.AgentLinkState
import app.resound.link.LinkAccess
import app.resound.link.LinkError
import app.resound.link.LinkException
import app.resound.link.LinkRange
import app.resound.link.LinkSpan
import app.resound.link.LinkSync
import app.resound.link.WeekStage
import app.resound.link.WeekSync
import app.resound.official.Wallet
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** 还没向官方查过时，先按本机钱包显示：按可用状态显示；钱包也没有才算“未知” */
internal fun AgentLinkState.withWallet(wallet: Wallet?, now: Long = System.currentTimeMillis()): AgentLinkState =
    if (access != LinkAccess.Unknown || wallet == null) this
    else copy(access = if (app.resound.link.connectionAvailable(wallet.membership?.expiresAt ?: 0, wallet.trialMillicredits, wallet.trialExpiresAt, now)) LinkAccess.Member else LinkAccess.NonMember)

internal val AgentLinkState.transcript get() = shares[app.resound.link.LinkShare.Transcript]?.on == true
/** 有智能体第一次同步还没传完 */
internal val AgentLinkState.syncingFirst get() = links.any { it.syncedUntil == null }

/** 智能体连接的文案规则（卡 349），与界面分开便于测试。 */
internal object AgentLinkText {
    const val TITLE = "智能体连接"
    const val PITCH = "一键复制提示词，让你的智能体助手(Agent)也能访问你的记忆"

    enum class Tone { Quiet, Live, Alert }
    data class Status(val text: String, val tone: Tone = Tone.Quiet)

    /** 官方服务页那张卡片右上角的状态 */
    fun status(s: AgentLinkState, now: Long): Status? = when {
        !s.loaded -> null
        s.access == LinkAccess.Expired && s.links.isNotEmpty() -> Status("已暂停", Tone.Alert)
        s.access == LinkAccess.NonMember || s.access == LinkAccess.Expired -> Status("会员", Tone.Live)
        s.request != null -> Status("${s.request.name} 想更新", Tone.Alert)
        // 等待连接时通道已经对它开放，先说等待
        s.pending != null && s.pending.expiresAt > now -> Status("等待连接", Tone.Live)
        s.opening != null && s.opening.until > now -> Status("正在开放 · ${minutesLeft(s.opening.until, now)} 分钟", Tone.Live)
        s.links.isNotEmpty() -> Status("已连接 ${s.links.size} 个")
        s.access == LinkAccess.Unknown -> null
        else -> Status("未连接")
    }

    /** 不满一分钟也算一分钟，避免显示“还剩 0 分钟” */
    fun minutesLeft(until: Long, now: Long): Int = (((until - now).coerceAtLeast(0) + 59_999) / 60_000).toInt()

    /** 倒计时旁边的说明：每次读取都会续到 30 分钟，要说清楚，不然数字忽大忽小像出错 */
    fun opened(o: app.resound.link.LinkOpening): String = when {
        o.reconnecting -> "网络断开了，恢复后会接着传"
        o.until < o.latest -> "每次读取会续到 30 分钟，不用时自动关闭"
        else -> "已到单次最长 2 小时，到点自动关闭"
    }

    fun range(r: LinkRange) = when (r.span) {
        LinkSpan.Month -> "最近 1 个月"
        LinkSpan.Quarter -> "最近 3 个月"
        LinkSpan.HalfYear -> "最近半年"
        LinkSpan.All -> "全部"
        LinkSpan.Since -> r.since?.let { "${it.year}年${it.monthValue}月${it.dayOfMonth}日起" } ?: "从某天开始"
    }

    /** 复制按钮和等待卡片上的一行：开始之前就说清楚要传多少 */
    fun willSync(s: AgentLinkState, size: app.resound.link.LinkSize?): String {
        val what = if (s.range.span == LinkSpan.All) "全部记录" else range(s.range) + "的记录"
        return "将同步$what" + size?.let { "，" + size(it.digest + if (s.transcript) it.transcript else 0) }.orEmpty()
    }

    /** 范围面板底部的说明 */
    fun rangeNote(s: AgentLinkState): String {
        val rule = "改小后，更早的不再传，已经传过去的要让智能体自己删除。"
        return when {
            s.links.isEmpty() -> "以后随时能改。$rule"
            s.syncingFirst -> rule + if (s.opening == null) "改好后点“继续同步”。" else "如果它停下了，对它说“继续同步”。"
            else -> "改好后，对智能体说“更新涛声的记录”。改大只补更早的。$rule"
        }
    }

    /** 估算值，只给个量级 */
    fun size(bytes: Long): String {
        val mb = bytes / 1_048_576.0
        return when { mb < 1 -> "不到 1 MB"; mb < 10 -> "约 ${Math.round(mb)} MB"; else -> "约 ${Math.round(mb / 5) * 5} MB" }
    }

    /** 一周的日期：“12/14–20”；跨月写全，如“11/30–12/6” */
    fun days(w: WeekSync): String = "${w.from.monthValue}/${w.from.dayOfMonth}–" +
        (if (w.from.monthValue == w.to.monthValue) "" else "${w.to.monthValue}/") + w.to.dayOfMonth

    /** 进度上方的一行：范围加上真正的起点（没录过的不传，可能比范围短），年份也写在这里 */
    fun scope(range: LinkRange, sync: LinkSync): String {
        val first = sync.weeks.lastOrNull()?.from
        if (first == null || range.span == LinkSpan.Since) return range(range)
        return "${range(range)} · ${first.year}年${first.monthValue}月${first.dayOfMonth}日起"
    }

    /** 首次同步的一行标题 */
    fun syncTitle(sync: LinkSync): String {
        val sending = sync.weeks.firstOrNull { it.stage == WeekStage.Sending }
        return when {
            sync.paused -> "已暂停"
            sync.weeks.isEmpty() -> "正在准备第一次同步"
            sending != null -> "正在同步 ${days(sending)}"
            sync.weeks.any { it.stage == WeekStage.Waiting } -> "正在准备下一周"
            sync.transcriptsLeft > 0 -> "正在补充原话，还剩 ${sync.transcriptsLeft} 周"
            else -> "同步完成"
        }
    }

    fun ago(at: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val minutes = (now - at).coerceAtLeast(0) / 60_000
        if (minutes < 1) return "刚刚"
        if (minutes < 60) return "$minutes 分钟前"
        val then = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val days = ChronoUnit.DAYS.between(then, today)
        return when {
            days <= 0 -> "${minutes / 60} 小时前"
            days == 1L -> "昨天"
            days < 30 -> "$days 天前"
            days < 365 -> "${days / 30} 个月前"
            else -> "一年多以前"
        }
    }

    /** “今天 14:20”“昨天 9:05”“12月3日” */
    fun moment(at: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val then = Instant.ofEpochMilli(at).atZone(zone)
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val clock = "%d:%02d".format(then.hour, then.minute)
        return when (ChronoUnit.DAYS.between(then.toLocalDate(), today)) {
            0L -> "今天 $clock"
            1L -> "昨天 $clock"
            else -> "${then.monthValue}月${then.dayOfMonth}日"
        }
    }

    fun error(e: Throwable): String = when ((e as? LinkException)?.error) {
        LinkError.Offline -> "现在没有网络，联网后再试。"
        LinkError.Unreachable -> "当前网络连不上涛声的服务，可能是被网络拦截了。换个 Wi‑Fi 或手机流量再试；开着 VPN 的话，先关掉。"
        LinkError.NotMember -> "会员有效，或体验点未到期且有余额时可用，只买加量包不包含。开通会员后就能用。"
        LinkError.TooMany -> "最多连接 5 个，先断开一个不用的。"
        LinkError.StorageFull -> "手机空间不够打包，清理一些空间后再试。"
        LinkError.Unavailable, null -> "官方通道暂时连不上，稍后再试。"
    }
}
