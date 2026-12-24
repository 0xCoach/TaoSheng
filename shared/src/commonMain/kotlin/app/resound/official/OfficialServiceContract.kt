package app.resound.official

import kotlinx.coroutines.flow.StateFlow

/*
 * 官方额度（安卓 1.0）客户端约定。方案见 docs/方案/官方额度方案.md。
 * 界面（Claude）只依赖这里；底层（Codex，卡 A2–A5）实现。改签名需双方确认。
 *
 * 金额一律用整数 millicredit：1000 millicredit = 1 点。客户端显示的余额只是展示，以服务端回执为准。
 */

/** 请求和明细使用细分用途，七天用量仍按既有三个功能汇总。 */
sealed interface OfficialPurpose {
    val wire: String
    val group: OfficialFeature

    companion object {
        val all: List<OfficialPurpose> = OfficialFeature.entries + OfficialFeature.DigestPurpose.entries
        fun fromWire(value: String?) = all.firstOrNull { it.wire == value }
    }
}

enum class OfficialFeature(override val wire: String) : OfficialPurpose {
    Digest("digest"), Ask("ask"), Asr("asr");
    override val group get() = this

    enum class DigestPurpose(override val wire: String) : OfficialPurpose {
        Review("review"), Skill("skill"), Draft("draft"), Topic("topic"), Todo("todo"), Things("things");
        override val group get() = Digest
    }
}

/** 支付方式。哪些可用由渠道包（AppChannel）和服务端目录共同决定，两者都开才显示。 */
enum class PaymentKind(val wire: String) { Redeem("redeem"), Wechat("wechat"), Alipay("alipay") }

/** 钱包快照（来自 /v1/wallet 或扣点回执里的 entitlements）。[revision] 大的覆盖小的，防并发回包乱序。 */
data class Wallet(
    val trialMillicredits: Long,
    val paidMillicredits: Long,
    /** 本期会员剩余（毫点）；没有会员时为 null */
    val subscriptionMillicredits: Long?,
    val revision: Long,
    /** 当前处理方名单版本；与本机已同意的版本不同时，要先重新征求同意 */
    val processorsRevision: String?,
    /** 是否已领过体验点数 */
    val trialClaimed: Boolean,
    /** 是否已经生成过恢复码（第一次充值后为 true） */
    val hasRecoveryCode: Boolean,
    /** 会员状态；没有会员时为 null */
    val membership: Membership? = null,
    val supportId: String? = null,
    val features: Set<String> = emptySet(),
    /** 体验点到期时刻；没领过为 0。点数用完后仍保留 */
    val trialExpiresAt: Long = 0,
) {
    val totalMillicredits: Long get() = trialMillicredits + paidMillicredits + (subscriptionMillicredits ?: 0)
    /** 除体验点以外的：会员和加量包 */
    val paidTotalMillicredits: Long get() = paidMillicredits + (subscriptionMillicredits ?: 0)
    val miniProgramStore: Boolean get() = "miniProgramStore" in features
}

/** 会员（Plus / Pro）。每期 30 天，期初发满 [periodTotalMillicredits]，期末清零。 */
data class Membership(
    val tier: MemberTier,
    /** 档位名称（服务端下发，已按界面语言选好） */
    val tierName: String,
    val periodStartedAt: Long,
    /** 本期结束、下一期重置的时刻 */
    val periodResetsAt: Long,
    val periodUsedMillicredits: Long,
    val periodTotalMillicredits: Long,
    /** 会员（含排队中的）最后一期结束时刻 */
    val expiresAt: Long,
    /** 排在当前之后的会员（顺延、降档） */
    val queue: List<QueuedMembership> = emptyList(),
    val reminders: Set<MemberReminder> = emptySet(),
) {
    val periodLeftMillicredits: Long get() = (periodTotalMillicredits - periodUsedMillicredits).coerceAtLeast(0)
}
data class QueuedMembership(val tier: MemberTier, val startsAt: Long, val endsAt: Long, val tierName: String = tier.wire)
/** 会员档位：编号、名字和高低都由服务端下发，App 不写死档位，服务端加档不用发版 */
data class MemberTier(val wire: String) {
    companion object { val Plus = MemberTier("plus"); val Pro = MemberTier("pro") }
}
/** 本期剩余不到 20%；会员 3 天内到期 */
enum class MemberReminder(val wire: String) { PeriodLow("periodLow"), ExpiringSoon("expiringSoon") }

/** 一次扣点（对应服务端回执 taoecho_credit_charge）。 */
data class CreditCharge(
    /** 与请求一一对应，本机据此去重 */
    val requestId: String,
    val feature: OfficialFeature,
    val chargedMillicredits: Long,
    val fromTrial: Long,
    val fromPaid: Long,
    /** 发生时间，Unix 毫秒 */
    val at: Long,
    val wallet: Wallet,
)

/** 服务端逐笔流水，只用来核算当天云端转写扣了多少；给用户看的明细用 [LedgerDay]。 */
data class LedgerEntry(
    val id: String,
    val at: Long,
    val kind: LedgerKind,
    /** 正数为入账，负数为扣点 */
    val deltaMillicredits: Long,
    /** 用途（扣点时有值） */
    val feature: OfficialFeature?,
    /** 简短说明，如“兑换码”“微信支付 ¥29”，服务端给出，已本地化 */
    val note: String,
    /** 从哪里扣、记到哪里：体验点、会员、加量包；旧服务端不给时为 null */
    val source: CreditSource? = null,
    /** 兑换或购买会员时的档位与期数 */
    val tier: MemberTier? = null,
    val periods: Int = 0,
)

/** 额度明细的一页，按天从近到远；[next] 传给下一次查询，没有更早的记录时为 null */
data class LedgerPage(val days: List<LedgerDay>, val next: String?)
/** 一天。[date] 为北京时间的 yyyy-MM-dd，和每日用量同一种分法。[usage] 每类一行，用得多的在前 */
data class LedgerDay(val date: String, val usedMillicredits: Long, val usage: List<LedgerUsage>, val credits: List<LedgerCredit>)
/** 一天里某一类用了多少；技能按名字分开。 */
data class LedgerUsage(
    val category: LedgerCategory,
    val title: String,
    /** 名字只在本机有，不能写进反馈信息 */
    val custom: Boolean,
    val charge: LedgerAmount,
    /** 各用了几次；旧记录没有，为空 */
    val times: Map<RunTrigger, Int>,
    val lastAt: Long,
    val unfinishedAt: Long? = null,
)
/** 入账、退款、到期等点数进出 */
data class LedgerCredit(val id: String, val at: Long, val kind: LedgerKind, val title: String, val charge: LedgerAmount,
    val tier: MemberTier? = null, val periods: Int = 0)
/** 正数为入账，负数为扣点。[unfinished]：其中没完成、但已产生用量的请求数 */
data class LedgerAmount(val deltaMillicredits: Long, val sources: Map<CreditSource, Long>, val unfinished: Int = 0)
enum class RunTrigger(val wire: String) { Auto("auto"), Manual("manual"), Redo("redo") }
enum class LedgerCategory(val wire: String) {
    Digest("digest"), Transcribe("asr"), Skill("skill"), Topic("topic"), Import("import"), Ask("ask"), Review("review"), Other("other")
}

enum class LedgerKind { Trial, Redeem, Purchase, Charge, Refund, Adjust, Expire }
enum class CreditSource(val wire: String) { Trial("trial"), Subscription("subscription"), Pack("pack") }

/** 一天的分项合计，用于额度明细的按天视图。[date] 为本地日期 yyyy-MM-dd。 */
data class DailyUsage(val date: String, val byFeature: Map<OfficialFeature, Long>)

/** 商品目录（/v1/catalog）。App 不写死任何价格和点数。 */
data class Catalog(
    val products: List<Product>,
    /** 服务端开放的支付方式 */
    val payments: Set<PaymentKind>,
    /** 对外换算说明：每点大约能用多少分钟（已按保守方向取值），用于“1 点约 X 分钟” */
    val minutesPerCredit: Map<OfficialFeature, Int>,
    /** 扣点标准说明页地址（公开） */
    val pricingUrl: String?,
    val notices: List<Notice>,
    /** 体验点数（点），0 表示当前不发 */
    val trialCredits: Int,
    /** 购买页文案与规则（后台配置下发）；旧服务端没有时为 null，界面不显示这些说明 */
    val storefront: Storefront? = null,
)

/** 购买页的标题、说明、期数名称与提醒文案，全部来自后台配置，App 不写死 */
data class Storefront(
    val planTitle: String, val packTitle: String,
    val planNote: String, val packNote: String, val refundNote: String, val upgradeNote: String,
    /** 期数 → 名称，如 1 → 月卡、3 → 季卡 */
    val periodLabels: Map<Int, String>,
    /** 多期会员是否显示“折合每月” */
    val monthlyEquivalent: Boolean,
    /** 提醒文案，占位符 {tier}、{date} */
    val periodLowText: String, val expiringSoonText: String,
    /** 购买页显示什么；旧服务端没有这一项时全部显示（与 M12 之前一致） */
    val display: StoreDisplay = StoreDisplay(),
    /** 内测社群入口（公众号二维码）；没有或关闭时为 null */
    val community: Community? = null,
    /** 兑换入口文字，如“有兑换码？去兑换” */
    val redeemLabel: String? = null,
    /** 商品下面的用量说明（“分钟数按实际使用估算……”）；旧服务端没有 */
    val usageNote: String? = null,
    /** 1 点约能整理几分钟说话，可以是小数；旧服务端没有时用 [Catalog.minutesPerCredit] */
    val digestMinutesPerCredit: Double? = null,
    /** 余额下面那句，含 {minutes}；没有时用 App 自带的 */
    val balanceLine: String? = null,
    /** 官方服务页的规则；没有时用 App 自带的 */
    val rules: List<String> = emptyList(),
    /** 点购买去哪，由服务端下发 */
    val purchase: StorePurchase = StorePurchase.MiniProgram,
)

sealed interface StorePurchase {
    /** 打开网页；[note] 是按钮下面的说明，没有时用 App 自带的 */
    data class Web(val url: String, val note: String?) : StorePurchase
    /** 去小程序，只对开放了小程序的用户显示；旧服务端也按这个 */
    data object MiniProgram : StorePurchase
    data object None : StorePurchase
}

/** 按这个用户自己最近的用量估算 1 点能整理几分钟；[line] 是对应的说明，含 {minutes} */
data class UsageEstimate(val minutesPerCredit: Double, val line: String?)

data class StoreDisplay(
    val showPrices: Boolean = true, val showBadges: Boolean = true,
    val showPeriods: Boolean = true, val showPurchase: Boolean = true,
)

data class Community(
    /** 默认折叠，点开才显示二维码 */
    val collapsed: Boolean,
    /** 有会员或付费点数的设备不显示 */
    val hideForMembers: Boolean,
    val rowTitle: String, val body: String,
    /** 公众号名称（复制用）与回复关键词 */
    val accountName: String, val keyword: String,
    val scanHint: String,
    /** 服务端资源路径 /v1/assets/<id>，用 [OfficialService.asset] 取 */
    val imagePath: String?,
)

data class Product(
    val id: String,
    /** 价格，单位分 */
    val priceFen: Long,
    val credits: Int,
    val bonusCredits: Int,
    /** 角标文案，如“最划算”，可为空 */
    val badge: String?,
    /** 加量包或会员 */
    val kind: ProductKind = ProductKind.Pack,
    /** 会员档位（kind = Plan 时有值） */
    val tier: MemberTier? = null,
    /** 会员期数：月卡 1、季卡 3 */
    val periods: Int = 0,
    /** 会员每期点数 */
    val creditsPerPeriod: Int = 0,
    /** 商品名称（服务端下发，已按界面语言选好） */
    val name: String = "",
    /** 购买页默认选中 */
    val featured: Boolean = false,
    val tierName: String? = null,
    /** 档位高低，数字大的更高（决定升档提示） */
    val tierRank: Int = 0,
    /** 期数名称，如“季卡” */
    val periodLabel: String? = null,
    /** 每期天数 */
    val periodDays: Int = 0,
    /** 服务端算好的用量说明，如“本机转写加整理约 6,000 分钟，或云端转写加整理约 1,200 分钟”；旧服务端没有 */
    val usageLine: String? = null,
    /** 0.7.2 起：购买页这一行的小字整句（服务端可在线改措辞），“ · ”处可换行；旧服务端没有时 App 自己拼 */
    val usageRow: String? = null,
)
enum class ProductKind(val wire: String) { Pack("pack"), Plan("plan") }

/**
 * 公告。旧格式只有 text 与 effectiveAt；后台发的公告另带标题、级别、结束时间和受众（all / trial / paid）。
 */
data class Notice(
    val id: String,
    val text: String,
    val effectiveAt: Long?,
    val title: String = "",
    val important: Boolean = false,
    val endsAt: Long? = null,
    val audience: String = "all",
)

/** 首页要显示的官方公告：已生效、未结束、受众对得上、没被关掉 */
fun visibleNotices(notices: List<Notice>, now: Long, wallet: Wallet?, dismissed: Set<String>): List<Notice> = notices.filter { n ->
    (n.effectiveAt == null || n.effectiveAt <= now) && n.id !in dismissed && n.openTo(now, wallet)
}

private fun Notice.openTo(now: Long, wallet: Wallet?) = (endsAt == null || now < endsAt) && when (audience) {
    "paid" -> wallet != null && (wallet.paidMillicredits > 0 || wallet.hasRecoveryCode)
    "trial" -> wallet != null && wallet.trialClaimed && wallet.paidMillicredits == 0L && !wallet.hasRecoveryCode
    else -> true
}

/** 官方服务页的公告：首页关掉的、提前通知还没生效的都能看到；新的在前，没写时间的排最后 */
fun noticeHistory(notices: List<Notice>, now: Long, wallet: Wallet?): List<Notice> =
    notices.filter { it.openTo(now, wallet) }.sortedByDescending { it.effectiveAt ?: 0 }

/** 处理方名单（/v1/processors，与 iOS i64 同格式）。 */
data class Processors(val revision: String, val items: List<Processor>, val trainingUse: String)
data class Processor(val name: String, val role: String, val country: String, val privacyUrl: String)

/** 订单（微信 / 支付宝）。 */
data class Order(val id: String, val productId: String, val kind: PaymentKind, val priceFen: Long, val state: OrderState,
    /** 拉起微信 / 支付宝 SDK 所需参数，服务端给出，原样交给 [PaymentLauncher] */
    val payParams: Map<String, String> = emptyMap())
enum class OrderState { Pending, Paid, Credited, Failed, Closed }

/**
 * 官方服务的错误。[wire] 是服务端错误码（与 iOS 同名）。
 * [needsUser] 为 true 的，自动任务要按“需用户处理”对待（AGENTS.md 预留第 2 条），不能当成密钥错误，也不要自动重试。
 */
enum class OfficialError(val wire: String, val needsUser: Boolean, val retryable: Boolean) {
    InsufficientCredits("INSUFFICIENT_TOKENS", true, false),
    DailyLimit("DAILY_LIMIT", true, false),
    /** 多次用量异常后暂停 24 小时，到期自动恢复，点数不受影响（与 iOS 同名，HTTP 403）。对用户不说“冻结” */
    WalletFrozen("WALLET_FROZEN", false, true),
    WalletMoved("WALLET_MOVED", true, false),
    DeviceRemoved("DEVICE_REMOVED", true, false),
    NotFound("NOT_FOUND", false, false),
    BindExpired("BIND_EXPIRED", false, false),
    BindCancelled("BIND_CANCELLED", false, false),
    WechatCodeFailed("WX_CODE_FAILED", false, true),
    WechatCodeTimeout("WX_CODE_TIMEOUT", false, true),
    WechatRateLimit("WX_RATE_LIMIT", false, true),
    ProcessorsChanged("PROCESSORS_CHANGED", true, false),
    FeatureDisabled("FEATURE_DISABLED", false, true),
    ServiceBusy("MONTHLY_BUDGET_EXCEEDED", false, true),
    Concurrency("CONCURRENCY_LIMIT", false, true),
    ClockSkew("CLOCK_SKEW", false, true),
    NotRegistered("DEVICE_NOT_REGISTERED", false, true),
    TrialUnavailable("TRIAL_UNAVAILABLE", false, false),
    RedeemInvalid("REDEEM_INVALID", true, false),
    RedeemLocked("REDEEM_LOCKED", true, false),
    RecoveryInvalid("RECOVERY_INVALID", true, false),
    RecoveryLimit("RECOVERY_LIMIT", true, false),
    OrderInvalid("ORDER_INVALID", true, false),
    UpdateRequired("CLIENT_TOO_OLD", true, false),
    Upstream("UPSTREAM_ERROR", false, true),
    ChallengeInvalid("CHALLENGE_INVALID", false, true),
    AssertionInvalid("ASSERTION_INVALID", false, true),
    InvalidRequest("INVALID_REQUEST", false, true),
    IdentityLost("", true, false),
    IdentityUnavailable("", false, true),
    Network("", false, true),
    Unknown("", false, true);

    /** 本机身份用不了（缺钥或密钥库读不出），界面要给出找回入口 */
    val identityProblem: Boolean get() = this == IdentityLost || this == IdentityUnavailable

    companion object {
        fun fromWire(code: String?): OfficialError = entries.firstOrNull { it.wire.isNotEmpty() && it.wire == code } ?: Unknown
    }
}

class OfficialException(val error: OfficialError, val serverTime: Long? = null) : Exception(error.wire)

/** 恢复码格式：20 位 Crockford Base32，显示为 4 组各 5 位，如 ABCDE-FGHJK-MNPQR-STVWX。输入时忽略大小写、空格和连字符。 */
object RecoveryCodeFormat {
    const val LENGTH = 20
    const val GROUP = 5
}

/** 用户在本机的官方额度设置（不上传）。 */
interface OfficialSettings {
    /** 自己的密钥失败时，是否允许切到官方额度（默认关） */
    val allowCreditFallback: StateFlow<Boolean>
    fun setAllowCreditFallback(on: Boolean)

    /** 云端转写是否开启（默认关，转写默认本地） */
    val cloudAsrEnabled: StateFlow<Boolean>
    fun setCloudAsrEnabled(on: Boolean)

    /** 云端转写每日上限（点），null 表示不限 */
    val cloudAsrDailyCap: StateFlow<Int?>
    fun setCloudAsrDailyCap(credits: Int?)

    /** 用户已同意的处理方名单版本；null 表示还没同意过 */
    val consentedProcessorsRevision: StateFlow<String?>
    fun consentProcessors(revision: String)

    /** 是否已看过官方转写的开启说明（看过后再切回官方不再弹） */
    val cloudAsrIntroSeen: Boolean get() = false
    fun markCloudAsrIntroSeen() {}
}

/** 官方服务。所有方法失败时抛 [OfficialException]。 */
/** 体验点预查结果：能领时 credits 为这台手机能领的点数 */
data class TrialStatus(val available: Boolean, val credits: Int)

/** 存上次的原始回包，键为 wallet、catalog；值为 null 表示删掉 */
interface OfficialSnapshots {
    fun load(key: String): String?
    fun save(key: String, value: String?)
}

interface OfficialService {
    /** 最近一次的钱包快照；未注册时为 null */
    val wallet: StateFlow<Wallet?>
    /** 最近一次的目录；拉取前为 null */
    val catalog: StateFlow<Catalog?>
    /** 上次成功拿到、存在本机的钱包和目录。只给界面在新数据回来前先显示，扣点、同意和领取等判断一律用上面两个 */
    val lastWallet: Wallet? get() = null
    val lastCatalog: Catalog? get() = null
    /** 服务是否可用（服务发现与功能开关的综合结果），不可用时界面显示降级提示 */
    val available: StateFlow<Boolean>
    /** 本机是否已在官方服务注册过；没注册过的不要为了显示余额去调签名接口（会触发注册） */
    val registered: Boolean get() = false
    /** 本机身份的问题：IdentityLost、IdentityUnavailable，null 为正常或还没用过 */
    val identityIssue: StateFlow<OfficialError?>
    /** 本机记着的恢复码，以及从备份找到、等用户确认的恢复码。 */
    val savedRecovery: StateFlow<SavedRecovery>
    /** 用户选择不转回，忘掉找到的码。 */
    suspend fun dismissFoundRecovery()

    /** 仅在用户确认后调用。设备已被移除或密钥不可用时归档重开，已恢复或已重开则复用。 */
    suspend fun startNewIdentity()
    val removed: StateFlow<Boolean>
    val binding: StateFlow<BindingState>
    /** [forPurchase]：为了购买才来绑定，小程序确认后直接进购买页。旧服务端忽略它。 */
    suspend fun bindStart(deviceName: String, forPurchase: Boolean = false): BindStart
    suspend fun bindStatus(bindId: String? = null): BindStatus
    suspend fun storeCode(): MiniProgramCode
    /** 回到前台时查询一次本机保存的绑定。 */
    suspend fun resumeBinding()
    /** 由页面的协程调用，页面离开时取消。 */
    suspend fun pollBinding()
    suspend fun refreshCatalog(): Catalog
    suspend fun refreshWallet(): Wallet
    suspend fun processors(): Processors

    /** 第一次使用官方服务时调用：注册设备（如未注册）并领体验点数；领不到不算失败 */
    suspend fun claimTrialIfEligible(): Wallet

    /** 这台手机此刻能不能领体验点、能领多少（只查不发；未注册时会先注册）。查不到（网络等）返回 null */
    suspend fun trialStatus(): TrialStatus? = null

    /** 每天每类一行的明细；[before] 传上一页的 [LedgerPage.next]，[limit] 为天数 */
    suspend fun ledger(before: String?, limit: Int): LedgerPage
    suspend fun dailyUsage(days: Int): List<DailyUsage>
    /** 按自己最近的用量估算；用得太少、旧服务端或取不到时为 null */
    suspend fun usageEstimate(): UsageEstimate? = null

    suspend fun redeem(code: String): Wallet
    /** 取服务端图片资源（如公众号二维码）；只接受 /v1/assets/<id> */
    suspend fun asset(path: String): ByteArray = throw OfficialException(OfficialError.FeatureDisabled)
    suspend fun createOrder(productId: String, kind: PaymentKind): Order
    suspend fun orderState(orderId: String): Order

    /** 生成并返回新恢复码，服务端只存哈希 */
    suspend fun createRecoveryCode(): String
    /** 用恢复码把钱包迁到本机；成功后返回新的恢复码（旧码作废），界面要求用户重新保存 */
    suspend fun restore(code: String): Pair<Wallet, String>

    /** 手里只有体验点，而体验点不能用于官方转写（由服务端决定）。还没用过官方服务时为 false；查不到时抛 [OfficialException] */
    suspend fun trialCannotTranscribe(): Boolean = false

    /** 云端转写预计每天扣多少点（按最近 7 天本机录音估算） */
    suspend fun estimateDailyAsrCredits(): Int
}

/** 拉起第三方支付（微信 / 支付宝 SDK）。只负责拉起和返回用户操作结果；是否到账以服务端查单为准。 */
interface PaymentLauncher {
    val kind: PaymentKind
    suspend fun launch(order: Order): PaymentOutcome
}

enum class PaymentOutcome { Completed, Cancelled, Failed, NotInstalled }
