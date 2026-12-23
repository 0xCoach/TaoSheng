package app.resound.push

import kotlinx.coroutines.flow.Flow

/*
 * 推送通道与界面之间的约定。界面（Claude）只依赖这里；底层（Codex）实现。
 * 密钥类字段只进系统安全区，读回界面时只给脱敏摘要。
 */

enum class PushKind(val title: String) {
    // 顺序即界面顺序（按名字存储，调顺序不影响已存的通道）：消息推送 → 文档与笔记 → 自定义接口放最后
    PushPlus("PushPlus"), WeCom("企业微信机器人"), ServerChan("Server酱"), Feishu("飞书机器人"), DingTalk("钉钉机器人"), Telegram("Telegram"),
    Email("邮件"), Notion("Notion"), Ima("ima 笔记"), MarkdownFolder("同步到网盘文件夹（坚果云 / WebDAV / S3）"), LocalFolder("手机里的文件夹"),
    Webhook("自定义接口（Webhook）"),
}

enum class PushFormat(val title: String) { Text("纯文本"), Markdown("Markdown"), Json("JSON") }

/** 某种通道要填的项 */
data class PushField(val key: String, val label: String, val hint: String, val secret: Boolean)

data class PushChannel(
    val id: Long,
    val kind: PushKind,
    val name: String,
    val enabled: Boolean,
    val topics: Set<PushTopic>,
    val format: PushFormat,
    /** 脱敏后的配置摘要，如“token ••••3f9a” */
    val summary: String,
    /** 每日记忆文档是否附上当天原话（默认不附）；卡 042 后由 subscription.lines 取代，保留兼容 */
    val memoryWithLines: Boolean = false,
    /** 推送订阅（卡 042） */
    val subscription: PushSubscription = PushSubscription(),
    /** 坚果云同步文件夹：用数据备份里已连接的坚果云账号（不用另填账号密码） */
    val useLinkedNutstore: Boolean = false,
    /** 已保存的非密钥配置（地址、Chat ID、文件夹等），编辑时原样填回，改格式不用重填；密钥不在这里 */
    val plainValues: Map<String, String> = emptyMap(),
)

// ---------- 推送订阅（卡 042）：每个通道单独设置 推什么 / 什么时候推 / 增量还是全量 / 推成什么样 ----------

/** 整理结果里可选的几类 */
enum class RecordKind(val title: String) {
    Timeline("时间线"), Todos("待办与约定"), Ideas("灵感"), Decisions("决定与关键信息"), Starred("我的重点"),
}

/** 原话：默认不推 */
enum class LinesMode(val title: String) { Off("不推"), MeOnly("只推我说的"), All("全部") }

/** 整理结果和原话什么时候推（摘要类生成即推、提醒类到点推，不受这里影响） */
sealed interface RecordTrigger {
    /** 有新内容就推；两次之间至少隔 minGapMinutes 分钟 */
    data class OnChange(val minGapMinutes: Int = 30) : RecordTrigger

    /** 按时间推：每天这些时刻（一天里的分钟数）；weekdays 空表示每天，否则只在这些星期几（1=周一…7=周日） */
    data class Schedule(val times: List<Int>, val weekdays: Set<Int> = emptySet()) : RecordTrigger

    /** 只在点“现在推一次”时推 */
    data object Manual : RecordTrigger
}

/** 一天里的时刻用当地时间的分钟数表示。星期用 1（周一）到 7（周日），空集合表示每天。 */
sealed interface PushTiming {
    data class OnChange(val minGapMinutes: Int = 30) : PushTiming
    data class Today(val times: List<Int>, val weekdays: Set<Int> = emptySet()) : PushTiming
    data class Yesterday(val at: Int) : PushTiming
    data object Manual : PushTiming
}

enum class MessageUpdate { OnlyChanges, WholeDay }

enum class PushContent { Records, Lines, DailyReview, WeeklyReview, SkillCards, Reminders, Footprint, ScreenTime, Sleep, Topics, Things }

data class NextPush(val at: Long, val contents: Set<PushContent>)

data class PushPreviewEntry(val title: String, val lines: List<String>)

data class PushPreview(
    val contents: Set<PushContent> = emptySet(),
    val entries: List<PushPreviewEntry> = emptyList(),
    val files: List<String> = emptyList(),
    val error: String? = null,
)

/** 文件夹类通道怎么放文件 */
enum class FolderLayout(val title: String) { ByCategory("按类别分文件"), ByDay("一天一个文件") }

data class PushSubscription(
    /** 摘要类：每日回顾、每周回顾、技能卡片 */
    val summaries: Boolean = true,
    /** 提醒类：待办到期、标星 3 天没进展 */
    val reminders: Boolean = false,
    /** 整理结果里推哪几类；空 = 不推整理结果 */
    val records: Set<RecordKind> = emptySet(),
    val lines: LinesMode = LinesMode.Off,
    val trigger: RecordTrigger = RecordTrigger.OnChange(),
    /** true 增量（只推变化，带新增 / 修改 / 删除）；false 每次全量 */
    val incremental: Boolean = true,
    /** 每天全量校对一次的时刻（分钟数）；null 不校对。只对增量有意义 */
    val fullCheckAt: Int? = 22 * 60,
    val layout: FolderLayout = FolderLayout.ByCategory,
    /** 只推最近多少天；null 不限 */
    val rangeDays: Int? = null,
    /** 排除电视、视频等媒体的内容 */
    val excludeMedia: Boolean = true,
    /** 第一次开启时补多少天：null 全部，0 从今天开始；默认 30 */
    val backfillDays: Int? = 30,
    /** 卡 048：推原话时带上语音输入的上下文（别人的消息、AI 回复等） */
    val lineContext: Boolean = true,
    /** 卡 072：推录音（原始 OGG）；只有 capabilities.audio 的通道可用 */
    val audio: AudioPush = AudioPush.Off,
    /** 推录音时同名附上原话 .txt */
    val audioWithText: Boolean = true,
    /** 只在连 WiFi 时推录音 */
    val audioWifiOnly: Boolean = true,
    val audioText: AudioText = AudioText.Daily,
    val audioLayout: AudioLayout = AudioLayout.PerSegment,
    val audioChargingOnly: Boolean = false,
    val audioCalls: Boolean = false,
    /** 卡 214：隐私删除时同时删掉本通道里推过的那段录音（默认关=只推不删，列进“需要你自己删”清单） */
    val audioPrivacyDelete: Boolean = false,
    val audioImports: Boolean = false,
    /** 每日足迹：默认不推（位置敏感） */
    val footprint: Boolean = false,
    /** 每天几点推足迹（一天里的分钟数） */
    val footprintAt: Int = 22 * 60,
    /** 每日屏幕时间：默认不推 */
    val screenTime: Boolean = false,
    /** 每天几点推屏幕时间（一天里的分钟数） */
    val screenTimeAt: Int = 22 * 60,
    /** 卡 289：每晚睡眠（所有通道都能收；消息通道只收短摘要） */
    val sleep: Boolean = false,
    /** 几点推昨晚的睡眠（一天里的分钟数）；null 表示这一晚整理完就推 */
    val sleepAt: Int? = null,
    /** 卡 289：专题（能推整理结果的通道才能收） */
    val topics: Boolean = false,
    /** 专题什么时候推：只用 OnChange / Today / Manual，不用 Yesterday */
    val topicsTiming: PushTiming = PushTiming.OnChange(30),
    /** 卡 289：物品清单（东西放在哪；能推整理结果的通道才能收） */
    val things: Boolean = false,
    /** 物品什么时候推：只用 OnChange / Today / Manual，不用 Yesterday */
    val thingsTiming: PushTiming = PushTiming.OnChange(30),
    val dailyReview: Boolean = summaries,
    val weeklyReview: Boolean = summaries,
    val skillCards: Boolean = summaries,
    val recordsTiming: PushTiming = SubscriptionRules.timing(trigger),
    val linesTiming: PushTiming = SubscriptionRules.timing(trigger),
    val messageUpdate: MessageUpdate = if (incremental) MessageUpdate.OnlyChanges else MessageUpdate.WholeDay,
    /** 兼容仍使用旧模板的调用方和已经保存的共同排程。 */
    val legacyTiming: Boolean = true,
    /** 旧版消息通道已保存的昨日投递回执可用作定稿依据。 */
    val migratedYesterday: Boolean = false,
) {
    companion object {
        fun defaults(kind: PushKind): PushSubscription = when (kind) {
            PushKind.Email, PushKind.Telegram -> PushSubscription(
                reminders = true, records = RecordKind.entries.toSet(), skillCards = false,
                recordsTiming = PushTiming.Yesterday(22 * 60), fullCheckAt = null, legacyTiming = false,
            )
            PushKind.MarkdownFolder, PushKind.LocalFolder, PushKind.Notion, PushKind.Ima, PushKind.Webhook ->
                PushSubscription(records = RecordKind.entries.toSet(), fullCheckAt = (22 * 60).takeUnless { kind == PushKind.Ima },
                    legacyTiming = false)
            else -> PushSubscription(reminders = true, skillCards = false, incremental = false, fullCheckAt = null,
                legacyTiming = false)
        }

        /** 一键模板：选了再细调 */
        val PhoneNotice = PushSubscription(summaries = true, reminders = true, records = emptySet(), incremental = false, fullCheckAt = null)
        val ForAgents = PushSubscription(summaries = true, reminders = false, records = RecordKind.entries.toSet(),
            lines = LinesMode.Off, trigger = RecordTrigger.OnChange(30), incremental = true, fullCheckAt = 22 * 60, layout = FolderLayout.ByCategory)
        val FullArchive = PushSubscription(summaries = true, reminders = false, records = RecordKind.entries.toSet(),
            lines = LinesMode.All, trigger = RecordTrigger.Schedule(listOf(22 * 60)), incremental = false, fullCheckAt = null, layout = FolderLayout.ByDay)
    }
}

/** 这种通道支持什么，界面据此只显示能用的选项 */
data class PushCapabilities(
    /** 能推整理结果和原话（聊天类不能，只能摘要和提醒） */
    val records: Boolean,
    /** 支持增量 */
    val incremental: Boolean,
    /** 有文件夹布局可选 */
    val folder: Boolean,
    val formats: Set<PushFormat>,
    /** 卡 072：能推录音文件（目前只有坚果云同步文件夹） */
    val audio: Boolean = false,
)

/** 卡 072：推哪些录音 */
enum class AudioPush(val title: String) {
    Off("不推"),
    /** 有人说话、已转写成功的段（跳过媒体、环境音已跳过、转写为空的） */
    Speech("只推人声"),
    All("全部录音"),
}

enum class AudioText { Daily, PerSegment, Both, None }

/** 录音怎么放：每 2 小时拼成一个，或每段一个文件。已经在用的保持每段一个 */
enum class AudioLayout { Bundled, PerSegment }

data class PendingRemoteDelete(val channelName: String, val path: String, val channelId: Long = 0, val manual: Boolean = false)

/** 卡 072：某通道推录音的情况，通道详情里显示 */
data class AudioPushStatus(
    val uploaded: Int,
    val pending: Int,
    /** 本月已上传字节（坚果云免费版每月上传 1 GB） */
    val bytesThisMonth: Long,
    /** 按最近 7 天估算的每月上传量 */
    val monthlyEstimateBytes: Long?,
    val lastAt: Long?,
    val lastError: String?,
    val quotaHint: String? = null,
    val held: Int = 0,
)

/** 推送状态，通道详情里显示 */
data class PushChannelStatus(
    val lastPushAt: Long?,
    /** 上次推了什么，如“更新 3 个文件” */
    val lastResult: String?,
    val lastError: String?,
    /** 正在推（包括“全部重新生成”） */
    val running: Boolean,
)

data class PushLog(val id: Long, val channelId: Long, val channelName: String, val at: Long, val topic: PushTopic?, val title: String, val ok: Boolean, val error: String?)

interface PushChannels {
    val channels: Flow<List<PushChannel>>
    /** 关掉推录音会失去保护的到期录音段数；几秒内算不出来为 null，界面改用笼统提醒 */
    suspend fun audioOffPreview(id: Long): Int? = 0
    /**
     * 在后台跑 [block]，最多等 [waitMillis]：等到了返回结果，没等到返回 null，任务继续跑。
     * 第一次同步可能要几分钟，界面不能一直等；结果看 [status] 和 [logs]。
     */
    suspend fun detached(waitMillis: Long = 5_000, block: suspend () -> Result<String>): Result<String>? = block()
    val pendingRemoteDeletes: Flow<List<PendingRemoteDelete>> get() = kotlinx.coroutines.flow.flowOf(emptyList())
    suspend fun dismissRemoteDelete(channelId: Long, path: String) {}

    fun fields(kind: PushKind): List<PushField>

    /** 这种通道能推哪些内容；聊天类通道有长度限制，不支持每日记忆文档 */
    fun topics(kind: PushKind): Set<PushTopic>

    /** id 为 null 时新建。values 里密钥字段留空表示“不改原值”（编辑时） */
    suspend fun save(id: Long?, kind: PushKind, name: String, values: Map<String, String>, topics: Set<PushTopic>, format: PushFormat,
                     memoryWithLines: Boolean = false): Result<Long>

    fun setEnabled(id: Long, enabled: Boolean)

    // ---------- 卡 042 ----------

    fun capabilities(kind: PushKind): PushCapabilities

    /** 已连接的坚果云账号（数据备份里的）；没连为 null。坚果云同步文件夹可以一键用它 */
    val linkedNutstoreAccount: Flow<String?>

    /**
     * 新建或修改通道（含订阅）。useLinkedNutstore=true 时 values 里账号密码可以不填。
     * 文件夹已被别的通道占用时返回失败（“这个文件夹已经给“XX”通道用了，换个名字”）。
     */
    suspend fun saveWithSubscription(id: Long?, kind: PushKind, name: String, values: Map<String, String>,
                                     subscription: PushSubscription, format: PushFormat, useLinkedNutstore: Boolean): Result<Long>

    /** 现在推一次（按订阅推整理结果和原话；增量通道只推变化） */
    suspend fun pushNow(id: Long): Result<String>

    /** 最早已排程的一轮与同一时刻的内容。 */
    fun nextPush(channelId: Long): NextPush? = null

    /** 用本地数据预览“现在推一次”。 */
    suspend fun preview(channelId: Long): PushPreview = PushPreview()

    /** 全部重新生成：文件夹类清空回响写的文件后整个重建（my-notes/ 不碰） */
    suspend fun rebuild(id: Long): Result<String>

    fun status(id: Long): Flow<PushChannelStatus>

    fun delete(id: Long)

    /** 发一条测试消息；成功返回给人看的一句话 */
    suspend fun test(id: Long): Result<String>

    /** 同步文件夹“复制给智能体”的那段话（含应用密码）；不是 WebDAV 文件夹时为 null */
    suspend fun agentPrompt(id: Long): String? = null

    /** 最近的推送记录（新的在前） */
    fun logs(limit: Int = 50): Flow<List<PushLog>>

    /** 卡 072：这个通道推录音的情况；不推录音时各项为 0 */
    fun audioStatus(id: Long): Flow<AudioPushStatus> = kotlinx.coroutines.flow.flowOf(AudioPushStatus(0, 0, 0, null, null, null))
}
