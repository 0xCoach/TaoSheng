/**
 * 设置页：整理规则、录音开关、线程/内存参数，以及本地数据概览。
 * 整理规则保存后立即刷进 Digest.userRules，下一次整理即生效，不用重启。
 */
import { promptAction, router } from '@kit.ArkUI';
import { inputMethod } from '@kit.IMEKit';
import { common, Permissions } from '@kit.AbilityKit';
import { notificationManager } from '@kit.NotificationKit';
import { http } from '@kit.NetworkKit';
import { fileIo, picker } from '@kit.CoreFileKit';
import { Digest } from '../core/Digest';
import { Hotwords } from '../core/Hotwords';
import { CloudAsr, AsrResult } from '../core/CloudAsr';
import { DoubaoAsr } from '../core/DoubaoAsr';
import { LocalSecrets, LocalSecretsData, AsrLocal, NutstoreLocal, HeaderPair } from '../core/LocalSecrets';
import { LocationFootprintView } from './LocationFootprintView';
import { LocationStore } from '../core/LocationStore';
import { BackupHistory, BackupEntry, RestoreResult } from '../core/BackupHistory';
import { AsrRouter, ASR_CUSTOM, ASR_DOUBAO, ASR_LOCAL } from '../core/AsrRouter';
import { AsrQueue, QueueState } from '../core/AsrQueue';
import { AsrUsage, AsrUsageStats, AsrPrice } from '../core/AsrUsage';
import { inspectEndpoint, transcriptionUrls, endpointError, EndpointCheck, QWEN_ENDPOINT, QWEN_MODEL, EP_LOCAL_HTTP, EP_PUBLIC_HTTP, EP_INVALID } from '../core/AsrEndpoint';
import { Wav, WAV_RATE } from '../core/Wav';
import { Nutstore } from '../core/Nutstore';
import { MemoryStore } from '../core/MemoryStore';
import { PushDaily, PushRecord, PushSub, PushTiming } from '../core/PushDaily';
import { Prompts } from '../core/Prompts';
import { MailPush, MailCfg, mailMissing, mailDefaults, mailReady } from '../core/MailPush';
import { MailResult } from '../core/Smtp';
import { Reminders } from '../core/Reminders';
import { Sched } from '../core/Sched';
import { Settings, AppFlags, DIGEST_INTERVAL_MIN, DIGEST_INTERVAL_MAX,
  PAUSE_MIN_OPTIONS } from '../core/Settings';
import { NightWindow, SleepWindow, SleepWindows } from '../core/NightWindow';
import { NightSchedule, NightCustomWindow } from '../core/NightSchedule';
import { NightAuto } from '../core/NightAuto';
import { Runtime } from '../core/Runtime';
import { DEFAULT_TIER, TIER_SMALL_ZH, TIER_SENSE_VOICE, tierMeta } from '../core/ModelTier';
import { AppColors, AppMetrics, SectionCard } from '../common/AppUi';
import { ThemeManager } from '../common/AppTheme';
import { AppMotion } from '../common/AppMotion';
import { GlyphIcon, SettingsGlyph, SettingsIcon, SettingsTints } from '../common/SettingsIcons';
import { TabNav } from '../common/BottomDock';
import { ShellNav } from '../common/ShellNav';
import { Player, SPEED_STEPS } from '../core/Player';
import { Privacy, PrivacyPreview, PrivacyResult } from '../core/Privacy';
import { Voiceprint } from '../core/Voiceprint';
import { searchSettings, SettingsEntry } from '../core/SettingsSearch';
import { Skills, BUILTIN_SKILLS, BuiltinSkillDef, SkillDef, SkillFieldDef, SkillGateDef, SkillValue, SkillCard, SkillStatus,
  SkillPushWindow, FIELD_TYPES, SKILL_ICONS, BLANK_PROMPT, blankSkill, fieldTypeName } from '../core/Skills';
import { SkillDrafter, DraftTurn, DraftStep, SkillDraft } from '../core/SkillDrafter';
import { SkillIcon, SkillTints } from '../common/SkillIcon';
import { SkillEngine } from '../core/SkillEngine';
import { Providers, ProviderRec } from '../core/Providers';
import { Usage, UsageStats, UsageWindow, UsagePurpose } from '../core/Usage';
import { Pause } from '../core/Pause';
import { Quiet } from '../core/Quiet';
import { PendingJob, SegmentStore } from '../core/SegmentStore';
import { ACT_START, Widget } from '../core/Widget';
import { emptyHealthReport, factsText, healthReport, HealthInputs, HealthIssue, HealthReport,
  HealthSeverity, STALE_PENDING_MS } from '../core/SettingsHealth';
import { allAllowed, requestPermissions } from './Permission';
import {
  EnvSound, ENV_MODEL_DOWNLOADING, ENV_MODEL_FAILED, ENV_MODEL_READY,
} from '../core/EnvSound';
import {
  ENV_MEDIA_KEEP, ENV_MEDIA_NODIGEST, ENV_MEDIA_SKIP, EnvSoundSettings,
} from '../core/EnvSoundRules';
import { Diagnostics } from '../core/Diagnostics';
import { CaptureStats, DayData, DayStats, WatchdogEvent, dayKeyOf } from '../core/CaptureStats';
import { CaptureWave } from '../common/CaptureWave';
import { CaptureStoreSection } from '../common/CaptureStoreSection';
import { QuietSectionView } from '../common/QuietSectionView';
import { Marks, MarkSettings, MARK_RANGE_OPTIONS } from '../core/Marks';

const HEALTH_MIC: Permissions[] = ['ohos.permission.MICROPHONE'];

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function clock(ms: number): string {
  const d: Date = new Date(ms);
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

/** #247 自定义请求头编辑行（值是私密内容，默认掩码，可按「看」临时显示）。 */
interface HeaderDraft {
  name: string;
  value: string;
  reveal: boolean;
}

/** 历史版本时间：M月d日 HH:mm（对齐原版 BackupPage 列表的中文短时间）。 */
function backupWhen(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getMonth() + 1}月${d.getDate()}日 ${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

/** recording_state.json 只需要 startedAt 这一个字段。 */
interface CapStateFile {
  startedAt?: number;
}

/** 录音管理后台设置勾选（鸿蒙版设置引导的手动完成项，落本地文件）。 */
interface CapSetupPrefs {
  bgDone: boolean;
  lockDone: boolean;
}

function capSetupPath(ctx: common.Context): string {
  return `${ctx.filesDir}/capture_setup.json`;
}

function loadCapSetup(ctx: common.Context): CapSetupPrefs {
  try {
    const p: string = capSetupPath(ctx);
    if (fileIo.accessSync(p)) {
      const rd: CapSetupPrefs = JSON.parse(fileIo.readTextSync(p)) as CapSetupPrefs;
      if (rd !== null && rd !== undefined) {
        return { bgDone: rd.bgDone === true, lockDone: rd.lockDone === true };
      }
    }
  } catch (_e) {
  }
  return { bgDone: false, lockDone: false };
}

function saveCapSetup(ctx: common.Context, p: CapSetupPrefs): void {
  try {
    const f: fileIo.File = fileIo.openSync(capSetupPath(ctx),
      fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
    fileIo.writeSync(f.fd, JSON.stringify(p));
    fileIo.closeSync(f);
  } catch (_e) {
  }
}

/** 对齐原版 VerifyScreen.formatDuration。 */
function capFmtDuration(ms: number, seconds: boolean = false): string {
  const totalSec: number = Math.max(0, Math.floor(ms / 1000));
  const h: number = Math.floor(totalSec / 3600);
  const m: number = Math.floor((totalSec % 3600) / 60);
  const s: number = totalSec % 60;
  if (h > 0) {
    return `${h}小时${m}分`;
  }
  if (m > 0) {
    return seconds ? `${m}分${s}秒` : `${m}分钟`;
  }
  return seconds ? `${s}秒` : '0分钟';
}

/** 对齐原版 formatUpcoming：今天只写 HH:mm，明天写“明天 HH:mm”，更远写“M月d日 HH:mm”。 */
function capFmtUpcoming(ms: number, now: number): string {
  const d: Date = new Date(ms);
  const n: Date = new Date(now);
  const dayMs: number = 24 * 3600 * 1000;
  const today: number = new Date(n.getFullYear(), n.getMonth(), n.getDate()).getTime();
  const that: number = new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
  const diff: number = Math.round((that - today) / dayMs);
  const hm: string = clock(ms);
  if (diff === 0) {
    return hm;
  }
  if (diff === 1) {
    return `明天 ${hm}`;
  }
  return `${d.getMonth() + 1}月${d.getDate()}日 ${hm}`;
}

/** 打点范围文案（对齐原版 MarkRangeSection options）。 */
function markRangeLabel(ms: number): string {
  if (ms === 30000) {
    return '30 秒';
  }
  if (ms === 60000) {
    return '1 分钟';
  }
  if (ms === 120000) {
    return '2 分钟';
  }
  if (ms === 300000) {
    return '5 分钟';
  }
  if (ms === 600000) {
    return '10 分钟';
  }
  return `${Math.round(ms / 1000)} 秒`;
}

/** 录音时长写成「N 分 M 秒」。 */
function durText(ms: number): string {
  const s: number = Math.round(ms / 1000);
  const m: number = Math.floor(s / 60);
  const r: number = s % 60;
  return m > 0 ? `${m} 分 ${r} 秒` : `${r} 秒`;
}

function maskAccount(s: string): string {
  if (s.length <= 4) {
    return s === '' ? '未配置' : '已配置';
  }
  return `${s.substring(0, 2)}***${s.substring(s.length - 2)}`;
}

interface AppearanceOpt {
  key: string;
  label: string;
}

interface EnvMediaOpt {
  key: string;
  title: string;
  steps: number;
}

const ENV_MEDIA_OPTS: EnvMediaOpt[] = [
  { key: ENV_MEDIA_SKIP, title: '不转写', steps: 1 },
  { key: ENV_MEDIA_NODIGEST, title: '不整理', steps: 2 },
  { key: ENV_MEDIA_KEEP, title: '照常记录', steps: 3 },
];

/** #241 原版 DigestTimingCard 选项。 */
const DIGEST_INTERVAL_PRESETS: number[] = [15, 30, 60];
const DIGEST_PAUSE_PRESETS: number[] = [5, 10, 20];
const DIGEST_MAX_WAIT_PRESETS: number[] = [30, 60, 120];

function maxWaitLabel(n: number): string {
  if (n === 60) {
    return '1 小时';
  }
  if (n === 120) {
    return '2 小时';
  }
  return `${n} 分钟`;
}

/**
 * #270 技能页单选胶囊：必须是 @Component 而不是带多个按值参数的 @Builder。
 * ArkUI 的 @Builder 多参数按值传递不会随父组件状态刷新，点击后 this.skillTryOffset 已变但高亮仍停在旧项；
 * 改成 @Component + @Prop 后 selected 变化会正常重绘（试一下的今天/昨天/前天与编辑页各组 chip 共用）。
 */
@Component
struct SkillChip {
  @Prop textStr: string = '';
  @Prop selected: boolean = false;
  onTap: () => void = () => {};

  build() {
    Text(this.textStr)
      .fontSize(12)
      .fontWeight(this.selected ? FontWeight.Medium : FontWeight.Normal)
      .fontColor(this.selected ? AppColors.onSelected : AppColors.sub)
      .backgroundColor(this.selected ? AppColors.selected : AppColors.cardSoft)
      .padding({ left: 12, right: 12, top: 6, bottom: 6 })
      .borderRadius(15)
      .onClick(() => {
        this.onTap();
      })
  }
}

@Component
export struct SettingsView {
  /** #194 方案 B：作为 MainShell「设置」页签常驻嵌入。 */
  @Prop embedded: boolean = false;
  @Prop @Watch('onActiveChange') active: boolean = true;
  @Prop bottomPad: number = 0;
  @Prop @Watch('onShellShow') showSeq: number = 0;
  @StorageProp('shellReselectSeq') @Watch('onReselect') reselectSeq: number = 0;
  @StorageProp('shellReselectTab') reselectTab: number = 0;
  /** 当前外观偏好：System/Light/Dark，与首页主题胶囊共用 ThemeManager。 */
  @StorageProp('appThemeMode') themeMode: string = 'System';
  /** 当前解析后的深浅色：给原版矢量图标/搜索图标等 Canvas 色值用。 */
  @StorageProp('appThemeDark') isDark: boolean = false;
  /** MainShell.onBackPress 的二级页返回请求（先回设置首页）。 */
  @StorageProp('settingsBackSeq') @Watch('onSettingsBack') settingsBackSeq: number = 0;
  private homeScroller: Scroller = new Scroller();
  private subScroller: Scroller = new Scroller();
  /** #235 返回设置首页动效（对齐原版 AnimatedContent：从左侧 1/6 屏滑入 + 淡入）。 */
  @State homeA: number = 1;
  @State homeX: number = 0;
  private homeAnimTimer: number = -1;
  @State rules: string = '';
  @State rulesNote: string = '';
  @State hotwords: string = '';
  /** 声纹人物名自动并入的只读热词（不含「我」），从声纹页改名返回时刷新。 */
  @State autoHotwords: string = '';
  @State hotwordFix: boolean = false;
  @State msg: string = '';
  @State playSpeed: number = Player.speed;
  @State tier: number = DEFAULT_TIER;
  @State threads: number = 1;
  @State arenaOff: boolean = true;
  @State autoStart: boolean = false;
  @State autoDigest: boolean = false;
  @State autoDigestTimer: boolean = false;
  @State digestMode: string = 'interval';
  @State digestInterval: number = 30;
  @State digestTimes: string = '22:30';
  @State digestDeepThinking: boolean = false;
  @State digestPause: number = 10;
  @State digestMaxWait: number = 30;
  @State autoBackup: boolean = false;
  @State autoBackupAt: string = '23:00';
  @State backupKeep: number = 7;
  // #244 P1 对齐原版 BackupPage：历史版本保留 3/7/30 + 本机恢复点列表/按点恢复。
  @State backupHistory: BackupEntry[] = [];
  @State backupHistoryOpen: boolean = true;
  @State backupRestoreName: string = '';
  @State backupRestoreAt: number = 0;
  @State backupRestoreEnc: boolean = false;
  @State backupRestorePass: string = '';
  @State backupRestoreBusy: boolean = false;
  @State backupRestoreMsg: string = '';
  @State autoDiary: boolean = true;
  @State autoDiaryAt: string = '23:00';
  @State autoPush: boolean = true;
  @State autoPushAt: string = '23:00';
  @State pushChannel: string = 'nutstore';
  @State breakReminder: boolean = true;
  @State nightParallel: boolean = false;
  /** 睡眠监测是否正在跑（Record 的 startSleep/stopSleep 写入 AppStorage）。 */
  @StorageProp('recordSleeping') sleepingNow: boolean = false;
    /** 当前是否正在采集（日常录音或夜间监测）：设置首页「录音管理」显示「正在聆听」，由 refreshHealth 同步为响应式 State。 */
  @State listeningNow: boolean = false;
  /** 录音启停用 AppStorage 响应式事件即时同步，避免设置页刚打开时停在「启动即录」直到下一轮体检。 */
  @StorageProp('recordRunning') @Watch('onRecRunning') recRunning: boolean = false;

  onRecRunning(): void {
    this.listeningNow = TabNav.isRecording() || TabNav.isSleeping();
    if (this.page === 'capture') {
      if (!this.recRunning) {
        this.capSince = 0;
      }
      this.capRefresh();
    }
  }

  // ---- 录音管理状态卡 / 后台设置 / 打点范围（对齐原版 VerifyScreen） ----
  @StorageProp('homeVadActive') capVad: boolean = false;
  @State capNow: number = 0;
  @State capMicOk: boolean = true;
  @State capSince: number = 0;
  @State capSetupBg: boolean = false;
  @State capSetupLock: boolean = false;
  @State markBeforeMs: number = 120000;
  @State markAfterMs: number = 60000;
  private capTimer: number = -1;
  @State autoSleepOn: boolean = true;
  @State nightAuto: boolean = true;
  @State nightStartText: string = '20:00';
  @State nightEndText: string = '12:00';
  @State nightWindowHint: string = '自动 · 20:00 – 次日 12:00';
  @State nightAutoNote: string = '';
  @State nightFullNight: boolean = true;
  @State nightSharedRoom: boolean = false;
  @State nightLowBattery: boolean = true;
  @State nightDreamPrompt: boolean = true;
  @State nightPersonalModel: boolean = true;
  @State nightIncludeInPush: boolean = true;
  @State nightWeeklyReport: boolean = true;
  @State nightNap: boolean = false;
  @State nightNapStartText: string = '12:00';
  @State nightNapEndText: string = '15:00';
  /** #245 多睡眠时段（最多 3 条自定义补觉/夜班）与个人判断状态文案。 */
  @State nightCustom: NightCustomWindow[] = [];
  @State nightCustomOpen: string = '';
  @State nightCustomRev: number = 0;
  @State nightCustomNameDraft: string = '';
  @State nightPersonalStatus: string = '';
  private customStartScroller: Scroller = new Scroller();
  private customEndScroller: Scroller = new Scroller();
  @State skillLine: string = '开了 3 个';
  @State skillsOn: boolean[] = [true, true, true, false, false];
  // #242 整理技能完整页：列表 / 详情 / 编辑（内置与我的版本）
  @State skillList: SkillDef[] = [];
  @State skillDetailId: string = '';
  // #277 基础技能（时间线整理/每日回顾/问问）也可点开进一步设置（对齐原版 corePage）
  @State basicSkillId: string = '';
  @State basicSkillName: string = '';
  @State basicPromptView: string = '';
  @State basicPromptOpen: boolean = false;
  @State basicPromptText: string = '';
  @State basicMsg: string = '';
  @State skillDetailName: string = '';
  @State skillDetail: SkillDef | undefined = undefined;
  @State skillPromptView: string = '';
  @State skillPromptOpen: boolean = false;
  @State skillPromptText: string = '';
  @State skillTimeText: string = '21:00';
  @State skillPushStartText: string = '00:00';
  @State skillPushEndText: string = '08:00';
  @State skillTryOffset: number = 0;
  @State skillTryBusy: boolean = false;
  @State skillTryMsg: string = '';
  @State skillTryCards: SkillCard[] = [];
  @State skillListMsg: string = '';
  @State skillEditOpen: boolean = false;
  @State skillIsNew: boolean = false;
  @State skId: string = '';
  @State skName: string = '';
  @State skSummary: string = '';
  @State skIcon: string = 'star';
  @State skTrigger: string = 'Manual';
  @State skRange: string = 'Day';
  @State skSpeakers: string = 'All';
  @State skIncludeLines: boolean = true;
  @State skMaxCards: number = 1;
  @State skPush: boolean = false;
  @State skFields: SkillFieldDef[] = [];
  @State skPrompt: string = '';
  @State skMsg: string = '';
  @State skMinGap: number = 60;
  @State skGate: SkillGateDef | null = null;
  // #243 智能生成（原版 SkillDrafter）：对话轮次 / 可点选项 / 输入框 / 生成中 / 结果提示
  @State skDraftWish: string = '';
  @State skDrafting: boolean = false;
  @State skDraftNote: string = '';
  @State skDraftTurns: DraftTurn[] = [];
  @State skDraftOptions: string[] = [];
  @State pauseMin: number = 30;
  @State locationOn: boolean = false;
  @State includeSituation: boolean = true;
    @State todoLeadMin: number = 15;
  @State todoEvening: boolean = true;
  @State todoEveningHour: number = 21;
  @State modelSummary: string = '';
  // #246 整理用的大模型卡片（主用/备用 1/2、内联编辑、自动换备用、用量）
  @State pvRows: ProviderRec[] = [];
  @State pvFailover: boolean = true;
  @State pvLastSwitch: string = '';
  @State pvEditId: string = '';
  @State pvDraft: boolean = false;
  @State pvName: string = '';
  @State pvBaseUrl: string = '';
  @State pvModel: string = '';
  @State pvKey: string = '';
  @State pvTestMsg: string = '';
  @State pvTesting: boolean = false;
  @State usageRange: number = 0;
  @State usageToday: UsageWindow = { tokens: 0, prompt: 0, completion: 0, calls: 0, purposes: [] };
  @State usageWeek: UsageWindow = { tokens: 0, prompt: 0, completion: 0, calls: 0, purposes: [] };
  @State usage30d: UsageWindow = { tokens: 0, prompt: 0, completion: 0, calls: 0, purposes: [] };
  @State usageDaily30: number[] = [];
  @State asrSummary: string = '';
  @State asrSource: string = AppFlags.asrSource;
  /** #247 转写页 UI 镜像（timer 刷新：运行态只在值变化时才 set，避免无谓重绘）。 */
  @State asrUiTitle: string = '都转完了';
  @State asrUiDetail: string = '';
  @State asrUiRunLabel: string = '现在转写';
  @State asrUiRunning: boolean = false;
  @State asrUiPending: number = 0;
  @State asrUiFailed: number = 0;
  @State asrUiLastErr: string = '';
  @State asrUiUsage: string = '';
  @State asrUiUsageSub: string = '';
  @State asrUiDoneAt: number = 0;
  @State asrUiToast: string = '';
  @State asrTimerOn: boolean = false;
  private asrTimer: number = -1;
  @State asrUsageOpen: boolean = false;
  @State asrPriceOpen: boolean = false;
  @State pricePromptIn: string = AppFlags.pricePrompt;
  @State priceCompletionIn: string = AppFlags.priceCompletion;
  @State priceAsrIn: string = AppFlags.priceAsrHour;
  @State asrApi: string = AppFlags.asrApi;
  @State asrUrlMode: string = AppFlags.asrUrlMode;
  @State asrSpeakerMode: string = AppFlags.asrSpeakerMode;
  @State separateSpeakers: boolean = AppFlags.separateSpeakers;
  @State classModeUntil: number = AppFlags.classModeUntil;
  @State classMinutes: number = 120;
  @State classUnlimited: boolean = false;
  @State doubaoFallback: boolean = AppFlags.doubaoFallback;
  @State localLang: string = AppFlags.localLang;
  @State hdrOpen: boolean = false;
  @State hdrRows: HeaderDraft[] = [];
  @State hdrDirty: boolean = false;
  @State hdrMsg: string = '';
  @State asrImportMsg: string = '';
  @State asrCapability: string = '';
  @State asrPulling: boolean = false;
  @State asrModelList: string[] = [];
  @State asrModelPullMsg: string = '';
  @State sendHotwords: boolean = AppFlags.asrSendHotwords;
  @State asrTodayMin: number = 0;
  @State asrMonthMin: number = 0;
  @State asrTodayTokens: number = 0;
  @State asrMonthTokens: number = 0;
  @State asrMonthInput: number = 0;
  @State asrMonthOutput: number = 0;
  @State asrUiCost: string = '';
  @State doubaoPlan: boolean = AppFlags.doubaoPlan;
  // #244 P1 对齐原版「什么时候转」：实时/15/30/自定义 + 只在 WiFi 下转写 + 测试连接。
  @State asrWifiOnly: boolean = false;
  @State asrRealtime: boolean = true;
  @State asrIntervalMin: number = 15;
  @State asrCustomOpen: boolean = false;
  @State asrCustomInput: string = '';
  @State asrTesting: boolean = false;
  @State asrTestState: string = '';
  @State asrTestMsg: string = '';
  @State nutSummary: string = '';
  // #238 设置首页动态摘要（对齐原版各行的真实状态，不再用写死文案）
  @State providerLine: string = '未设置';
  @State transcriptLine: string = '实时';
  @State voiceprintLine: string = '还差 3 段样本';
  @State pushLine: string = '只发手机通知';
  @State backupLine: string = '未备份';
  // #239 环境声音（对齐原版 EnvSoundPage / 设置首页「环境声音」行）
  @StorageProp('envSoundSeq') @Watch('onEnvChanged') envSeq: number = 0;
  @StorageProp('envDataSeq') @Watch('onEnvChanged') envDataSeq: number = 0;
  @State envEnabled: boolean = false;
  @State envMedia: string = ENV_MEDIA_KEEP;
  @State envTags: boolean = true;
  @State envSounds: boolean = true;
  @State envShow: boolean = true;
  @State envModel: string = '';
  @State envProgress: number = 0;
  @State envMsgModel: string = '';
  @State envUsage: string = '';
  @State envLine: string = '未开启';
  // #238 本机私有密钥输入（不回显已保存密钥；留空沿用）
  @State asrEndpointInput: string = '';
  @State asrModelInput: string = '';
  @State asrKeyInput: string = '';
  @State arkKeyInput: string = '';
  @State nutUrlInput: string = '';
  @State nutAccountInput: string = '';
  @State nutPasswordInput: string = '';
  @State secretMsg: string = '';
  @State secretPageMsg: string = '';
  @State mailEnabled: boolean = false;
  @State mailHost: string = '';
  @State mailPort: string = '465';
  @State mailAccount: string = '';
  @State mailPassword: string = '';
  @State mailTo: string = '';
  @State mailMsg: string = '';
  @State mailBusy: boolean = false;
  @State pushLog: PushRecord[] = [];
  @State fpPush: boolean = false;
  @State fpAt: number = 22 * 60;
  @State fpMsg: string = '';
  /** 推送通道 → 推什么（对齐原版 PushPage 订阅项；落 push_sub.json 并过滤实际推送内容） */
  @State psDailyReview: boolean = true;
  @State psWeeklyReview: boolean = true;
  @State psSkillCards: boolean = true;
  @State psReminders: boolean = false;
  @State psRecTimeline: boolean = true;
  @State psRecTodos: boolean = true;
  @State psRecIdeas: boolean = true;
  @State psRecDecisions: boolean = true;
  @State psRecStarred: boolean = true;
  @State psLines: string = 'off';
  @State psTopics: boolean = false;
  @State psThings: boolean = false;
  @State psScreenTime: boolean = false;
  @State psSleep: boolean = true;
  @State psExcludeMedia: boolean = true;
  @State psRangeDays: number = 0;
  @State psLayout: string = 'category';
  @State psMsg: string = '';
  @State psRecordsOpen: boolean = false;
  @State psMoreOpen: boolean = false;
  // #277 推送「什么时候推」：各内容独立 timing（对齐原版 PushTiming）
  @State psRecordsTiming: PushTiming = PushDaily.timingChange(30);
  @State psLinesTiming: PushTiming = PushDaily.timingChange(30);
  @State psTopicsTiming: PushTiming = PushDaily.timingChange(30);
  @State psThingsTiming: PushTiming = PushDaily.timingChange(30);
  @State psSleepAt: number = -1;
  @State psTimingDetail: string = '';
  @State psGapOpen: boolean = false;
  @State itemCount: number = 0;
  @State activeCount: number = 0;
  /** 隐私删除（这段别记）最近一次的提示行。 */
  @State privacyMsg: string = '';
  // ── 高级诊断：每日统计（今天/昨天/前天）+ 守护记录（对齐原版 AdvancedPage） ──
  @State advDayOffset: number = 0;
  @State advLoading: boolean = false;
  @State advStats: DayStats = {
    date: '', segmentCount: 0, speechMillis: 0, runningMillis: 0, killedCount: 0,
    recoveredCount: 0, gapMillis: 0, dischargePerHour: null, storageBytes: 0, appPowerPerHour: null,
  };
  @State advEvents: WatchdogEvent[] = [];
  @State advExportBusy: boolean = false;
  @State advAllOpen: boolean = false;
  private advLoadSeq: number = 0;
  /** 设置内二级页：home=四组菜单，其余为各分组页（批次A 信息架构对齐 v0.8.12）。 */
  @State @Watch('onPageChanged') page: string = 'home';
  // #201 设置内搜索关键词；非空时首页分组替换为结果列表（对齐原版 SettingsHome）。
  @State query: string = '';
  // #202 设置体检卡（只读聚合，规则在 core/SettingsHealth.ets）。
  @State health: HealthReport = emptyHealthReport();
  /** 通知总开关（异步查询；拿到结果前按开处理，避免闪报）。 */
  @State notifOk: boolean = true;
  /** 体检卡 60 秒刷新定时器（仅停在设置首页时刷）。 */
  private healthTimer: number = -1;

  /** 页面级 onPageShow 迁移：MainShell 通过 showSeq 广播；只有当前页签是设置时才刷新。 */
  onShellShow(): void {
    if (!this.active) {
      return;
    }
    this.refreshOnShow();
  }

  /** 从别的页签切回设置：刷新模型/转写/备份/体检等摘要（等价原路由模式每次进入重新加载）。 */
  onActiveChange(): void {
    if (this.active) {
      // 首页模型/语音胶囊的二级页请求必须立刻消费，不能等延后刷新，否则会明显晚一帧才跳页。
      const requestedPage: string = ShellNav.takeSettingsPage();
      if (requestedPage !== '') {
        this.page = requestedPage;
      }
      // #232 性能：先完成切页绘制与约 2 帧的稳定期，再刷新摘要、体检与通知状态，避免点 Dock 后紧跟着一次读盘卡顿。
      setTimeout(() => {
        if (this.active) {
          this.refreshOnShow();
        }
      }, 120);
      if (this.page === 'capture') {
        this.enterCaptureUi();
      }
    } else {
      this.stopCaptureTimer();
    }
  }

  /** 底栏重复点「设置」：首页滚回顶部（二级页不滚，避免影响表单）。 */
  onReselect(): void {
    if (this.active && this.reselectTab === 4 && this.page === 'home') {
      this.homeScroller.scrollEdge(Edge.Top);
    }
  }

  /** MainShell 把系统返回键转成“二级页回首页”请求。 */
  onSettingsBack(): void {
    if (this.active && this.page !== 'home') {
      if (this.subBackSkill()) {
        return;
      }
      this.goHome();
    }
  }

  /** 二级页面的上一级：技能详情/编辑先退到技能列表，再退设置首页。 */
  private subBack(): void {
    if (this.subBackSkill()) {
      return;
    }
    if (this.page !== 'home') {
      this.goHome();
    }
  }

  /** 二级页开关同步到 AppStorage，MainShell.onBackPress 据此先回设置首页。 */
  onPageChanged(): void {
    ShellNav.setSettingsSub(this.page !== 'home');
    if (this.active && (this.page === 'transcript' || this.page === 'backup' || this.page === 'location')) {
      const ctx = getContext() as common.UIAbilityContext;
      this.refreshSecretForm(ctx);
      this.refreshNutSummary(ctx);
      if (this.page === 'transcript') {
        this.enterTranscriptUi();
      }
    }
    if (this.page === 'env') {
      const ctx = getContext() as common.UIAbilityContext;
      this.refreshEnvUi(ctx);
    }
    if (this.page === 'model') {
      const ctx = getContext() as common.UIAbilityContext;
      this.refreshModelUi(ctx);
    }
    if (this.page === 'advanced') {
      this.enterAdvanced();
    } else {
      this.advAllOpen = false;
    }
    if (this.page === 'capture') {
      this.enterCaptureUi();
    } else {
      this.stopCaptureTimer();
    }
  }

  /** 进入「录音管理」：刷新状态卡/后台设置/打点范围并启动 1 秒刷新（只在本页前台时跑）。 */
  private enterCaptureUi(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const p: CapSetupPrefs = loadCapSetup(ctx);
    this.capSetupBg = p.bgDone;
    this.capSetupLock = p.lockDone;
    const st: MarkSettings = Marks.loadSettings(ctx);
    this.markBeforeMs = st.beforeMs;
    this.markAfterMs = st.afterMs;
    this.capSince = 0;
    this.loadNotifState();
    this.capRefresh();
    if (this.active) {
      this.startCaptureTimer();
    }
  }

  private startCaptureTimer(): void {
    if (this.capTimer !== -1) {
      return;
    }
    this.capTimer = setInterval(() => {
      if (this.active && this.page === 'capture') {
        this.capRefresh();
      }
    }, 1000);
  }

  private stopCaptureTimer(): void {
    if (this.capTimer !== -1) {
      clearInterval(this.capTimer);
      this.capTimer = -1;
    }
  }

  /** 读 recording_state.json 里的 startedAt（仅录音刚起且尚未拿到时读一次）。 */
  private readCapSince(ctx: common.UIAbilityContext): number {
    try {
      const p: string = `${ctx.filesDir}/recording_state.json`;
      if (!fileIo.accessSync(p)) {
        return 0;
      }
      const rd: CapStateFile = JSON.parse(fileIo.readTextSync(p)) as CapStateFile;
      if (rd !== null && rd !== undefined && typeof rd.startedAt === 'number' && rd.startedAt > 0) {
        return rd.startedAt;
      }
    } catch (_e) {
    }
    return 0;
  }

  private capRefresh(): void {
    if (this.page !== 'capture') {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const now: number = Date.now();
    this.capNow = now;
    try {
      this.capMicOk = allAllowed(HEALTH_MIC);
    } catch (_e) {
      this.capMicOk = true;
    }
    if (this.recRunning) {
      if (this.capSince === 0) {
        this.capSince = this.readCapSince(ctx);
      }
    } else {
      this.capSince = 0;
    }
  }

  /** 状态：noperm / paused / sleeping / recording / listening / stopped（对齐原版 CaptureState）。 */
  private capState(): string {
    if (!this.capMicOk) {
      return 'noperm';
    }
    const now: number = this.capNow > 0 ? this.capNow : Date.now();
    const q = Quiet.active(now);
    const quietUntil: number = q !== null ? q.endsAt : 0;
    const quietName: string = q !== null ? q.rule.name : '';
    const plan = Pause.plan(now, Pause.until(), quietUntil, quietName);
    if (plan !== null) {
      return 'paused';
    }
    if (this.recRunning) {
      return this.capVad ? 'recording' : 'listening';
    }
    if (this.sleepingNow) {
      return 'sleeping';
    }
    return 'stopped';
  }

  private capTitle(): string {
    const st: string = this.capState();
    if (st === 'noperm') {
      return '缺少权限';
    }
    if (st === 'paused') {
      const now: number = this.capNow > 0 ? this.capNow : Date.now();
      const q = Quiet.active(now);
      const plan = Pause.plan(now, Pause.until(), q !== null ? q.endsAt : 0, q !== null ? q.rule.name : '');
      if (plan !== null && plan.quietName !== '') {
        return `${plan.quietName}中`;
      }
      return '已暂停';
    }
    if (st === 'sleeping') {
      return '夜间监测中';
    }
    if (st === 'recording') {
      return '正在录音';
    }
    if (st === 'listening') {
      return '正在聆听';
    }
    return '未开启';
  }

  private capDetail(): string {
    const st: string = this.capState();
    const now: number = this.capNow > 0 ? this.capNow : Date.now();
    if (st === 'noperm') {
      return '需要麦克风和通知权限';
    }
    if (st === 'paused') {
      const q = Quiet.active(now);
      const plan = Pause.plan(now, Pause.until(), q !== null ? q.endsAt : 0, q !== null ? q.rule.name : '');
      if (plan !== null) {
        return `将在 ${capFmtUpcoming(plan.until, now)} 自动恢复`;
      }
      return '手动暂停中';
    }
    if (st === 'sleeping') {
      return '正在记录睡眠声音；停止后回普通录音';
    }
    if (st === 'recording') {
      return `检测到人声 · 本段 ${capFmtDuration(now - this.capSince, true)}`;
    }
    if (st === 'listening') {
      return `安静中 · 已持续 ${capFmtDuration(now - this.capSince, false)}`;
    }
    return '点“开始聆听”后，有人说话才会录';
  }

  private capDotColor(): Resource {
    const st: string = this.capState();
    if (st === 'noperm') {
      return AppColors.danger;
    }
    if (st === 'paused') {
      return AppColors.amber;
    }
    if (st === 'recording') {
      return AppColors.primary;
    }
    if (st === 'listening' || st === 'sleeping') {
      return AppColors.success;
    }
    return AppColors.faint;
  }

  private sendCaptureCmd(cmd: string): void {
    const cur: number | undefined = AppStorage.get<number>('captureCmdSeq');
    const seq: number = (cur === undefined ? 0 : cur) + 1;
    AppStorage.setOrCreate<string>('captureCmd', cmd);
    AppStorage.setOrCreate<number>('captureCmdSeq', seq);
    setTimeout(() => {
      if (this.page === 'capture') {
        this.capRefresh();
      }
    }, 250);
  }

  private capStart(): void {
    if (!this.capMicOk) {
      requestPermissions(HEALTH_MIC).then((ok: boolean) => {
        this.capMicOk = ok;
        if (ok) {
          this.sendCaptureCmd('start');
        } else {
          this.msg = '没拿到麦克风权限：请到 系统设置 → 应用和元服务 → 涛声 里打开麦克风';
        }
      }).catch((e: Error) => {
        this.msg = `请求麦克风权限失败：${e.message}`;
      });
      return;
    }
    this.sendCaptureCmd('start');
  }

  private capAskNotif(): void {
    const ctx = getContext() as common.UIAbilityContext;
    notificationManager.requestEnableNotification(ctx).then(() => {
      this.loadNotifState();
      this.msg = '已请求开启通知';
    }).catch((e: Error) => {
      this.msg = `开启通知失败：${e.message}`;
    });
  }

  private capAskMic(): void {
    requestPermissions(HEALTH_MIC).then((ok: boolean) => {
      this.capMicOk = ok;
      this.msg = ok ? '已开启麦克风权限' : '没拿到麦克风权限：请到 系统设置 → 应用和元服务 → 涛声 里打开麦克风';
      this.capRefresh();
    }).catch((e: Error) => {
      this.msg = `请求麦克风权限失败：${e.message}`;
    });
  }

  private setCapSetupDone(kind: string): void {
    const ctx = getContext() as common.UIAbilityContext;
    if (kind === 'bg') {
      this.capSetupBg = true;
    } else if (kind === 'lock') {
      this.capSetupLock = true;
    }
    saveCapSetup(ctx, { bgDone: this.capSetupBg, lockDone: this.capSetupLock });
  }

  private capSetupDoneCount(): number {
    let n: number = 0;
    if (this.capMicOk) {
      n++;
    }
    if (this.notifOk) {
      n++;
    }
    if (this.capSetupBg) {
      n++;
    }
    if (this.capSetupLock) {
      n++;
    }
    return n;
  }

  private pickMarkRange(isBefore: boolean, ms: number): void {
    const ctx = getContext() as common.UIAbilityContext;
    const saved: MarkSettings = isBefore ? Marks.saveSettings(ctx, ms, this.markAfterMs) :
      Marks.saveSettings(ctx, this.markBeforeMs, ms);
    this.markBeforeMs = saved.beforeMs;
    this.markAfterMs = saved.afterMs;
    this.msg = '只影响之后新打的点';
  }

  /** 进入高级诊断：默认今天，按需在 TaskPool 读统计（切日不阻塞主线程）。 */
  private enterAdvanced(): void {
    this.advDayOffset = 0;
    this.advAllOpen = false;
    this.loadAdvDay();
  }

  private advKeyOfOffset(offset: number): string {
    return dayKeyOf(CaptureStats.startOfDay(Date.now(), offset));
  }

  private advReady(): boolean {
    return this.advStats.date !== '' && this.advStats.date === this.advKeyOfOffset(this.advDayOffset);
  }

  private loadAdvDay(): void {
    const seq: number = ++this.advLoadSeq;
    const ctx = getContext() as common.UIAbilityContext;
    this.advLoading = true;
    CaptureStats.load(ctx, this.advDayOffset).then((data: DayData) => {
      if (seq !== this.advLoadSeq) {
        return;
      }
      const sorted: WatchdogEvent[] = data.events.slice();
      sorted.sort((a: WatchdogEvent, b: WatchdogEvent): number => b.at - a.at);
      this.advStats = data.stats;
      this.advEvents = CaptureStats.compactEvents(sorted);
      this.advLoading = false;
    }).catch((e: Error) => {
      if (seq !== this.advLoadSeq) {
        return;
      }
      this.advLoading = false;
      this.msg = `每日统计读取失败：${e.message}`;
    });
  }

  private selectAdvDay(offset: number): void {
    if (offset === this.advDayOffset) {
      return;
    }
    this.advDayOffset = offset;
    this.advAllOpen = false;
    this.loadAdvDay();
  }

  private openDigestPrompt(): void {
    this.openBasicSkill('digest');
    this.page = 'skills';
  }

  private advDischargeText(): string {
    return this.advStats.dischargePerHour === null ? '数据不足' : `${this.advStats.dischargePerHour.toFixed(1)}%/时`;
  }

  private advPowerText(): string {
    return this.advStats.appPowerPerHour === null
      ? '数据不足' : `约 ${this.advStats.appPowerPerHour.toFixed(1)}%/时`;
  }

  private async exportAdvReport(): Promise<void> {
    if (this.advExportBusy) {
      return;
    }
    this.advExportBusy = true;
    try {
      const ctx = getContext() as common.UIAbilityContext;
      const msg: string = await Diagnostics.export(ctx);
      this.msg = msg;
      promptAction.showToast({ message: msg });
    } finally {
      this.advExportBusy = false;
    }
  }

  /** #239 环境声音状态同步到设置页（模型准备进度/用量行/首页菜单摘要）。 */
  onEnvChanged(): void {
    if (!this.active) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    this.refreshEnvUi(ctx);
  }

  private refreshEnvUi(ctx: common.UIAbilityContext): void {
    try {
      EnvSound.init(ctx);
      const s: EnvSoundSettings = EnvSound.getSettings();
      this.envEnabled = s.enabled;
      this.envMedia = s.media;
      this.envTags = s.tags;
      this.envSounds = s.specialSounds;
      this.envShow = s.showInSummaries;
      this.envModel = EnvSound.model();
      this.envProgress = EnvSound.modelPercent();
      this.envMsgModel = EnvSound.modelMessage();
      this.envUsage = EnvSound.usageLine(ctx);
      this.envLine = EnvSound.homeSummary(ctx);
    } catch (e) {
      this.envMsgModel = `环境声音状态读取失败：${e}`;
    }
  }

  private envNext(): EnvSoundSettings {
    return {
      enabled: this.envEnabled,
      enabledAt: 0,
      media: this.envMedia,
      tags: this.envTags,
      specialSounds: this.envSounds,
      showInSummaries: this.envShow,
    };
  }

  private saveEnv(next: EnvSoundSettings, okMsg: string): void {
    const ctx = getContext() as common.UIAbilityContext;
    const ok: boolean = EnvSound.update(ctx, next);
    this.refreshEnvUi(ctx);
    this.msg = ok ? okMsg : '保存失败：请检查本机存储空间';
  }

  private envModelDesc(): string {
    if (this.envModel === ENV_MODEL_READY) {
      return this.envEnabled ? '已开启' : '模型已下载';
    }
    if (this.envModel === ENV_MODEL_DOWNLOADING) {
      return `正在下载模型 ${Math.round(this.envProgress * 100)}%`;
    }
    if (this.envModel === ENV_MODEL_FAILED) {
      return this.envMsgModel !== '' ? this.envMsgModel : '模型下载失败';
    }
    return this.envEnabled ? '准备下载模型（约 27 MB）' : '打开后下载约 27 MB 的识别模型';
  }

  private envMediaDesc(): string {
    if (this.envMedia === ENV_MEDIA_SKIP) {
      return '录音保留，可以回听，不转成文字；原话页里可以单段找回';
    }
    if (this.envMedia === ENV_MEDIA_NODIGEST) {
      return '转成原话，标成“疑似影视”；不进事件和回顾，单段可以手动参与整理';
    }
    return '和其他声音一样处理，原话页里会标出“疑似影视”';
  }

  private refreshOnShow(): void {
    // 首页模型/语音胶囊可直接请求具体设置二级页；必须在刷新表单数据前切页。
    const requestedPage: string = ShellNav.takeSettingsPage();
    if (requestedPage !== '') {
      this.page = requestedPage;
    }
    // 从声纹页添加/改名/删除后返回，自动人名热词展示同步刷新。
    this.autoHotwords = Hotwords.automaticDisplay();
    this.refreshVisibleData();
  }

  /** 刷新设置首页/二级页可见摘要与体检（不包含切页请求消费）。 */
  private refreshVisibleData(): void {
    // 从“整理模型”页改完返回，摘要要立刻反映新的主备顺序，不能等退出重进设置。
    const ctx = getContext() as common.UIAbilityContext;
    Digest.refreshProviders(ctx);
    this.modelSummary = Digest.providerSummary();
    this.refreshModelUi(ctx);
    Voiceprint.load(ctx);
    // #202：从系统设置/停录时段等子页返回时重算体检（只读）；停录时段可能刚被改过，重读规则。
    Quiet.load(ctx);
    this.refreshNightWindowUi(ctx);
    this.refreshMenuSummaries(ctx);
    this.refreshEnvUi(ctx);
    this.refreshHealth();
    this.loadNotifState();
  }

  aboutToAppear(): void {
    // 设置页首次创建时 active 的 @Watch 不会触发；首页深链必须在这里先消费，
    // 否则 requestSettingsPage 已切到设置 Tab，但二级页请求会一直留在队列里。
    const initialRequestedPage: string = ShellNav.takeSettingsPage();
    if (initialRequestedPage !== '') {
      this.page = initialRequestedPage;
      ShellNav.setSettingsSub(true);
    } else {
      ShellNav.setSettingsSub(false);
    }
    const ctx = getContext() as common.UIAbilityContext;
    Settings.load(ctx);
    // #202 体检要判断“现在是不是停录时段/手动暂停中”，只读加载现有规则与暂停档。
    Quiet.load(ctx);
    Pause.load(ctx);
    Digest.load(ctx);
    Hotwords.load(ctx);
    Player.install(ctx);
    this.playSpeed = Player.speed;
    this.rules = Digest.userRules;
    this.hotwords = Hotwords.display();
    this.hotwordFix = AppFlags.hotwordFix;
    this.tier = Runtime.tier;
    this.threads = Runtime.numThreads;
    this.arenaOff = Runtime.arenaOff;
    this.autoStart = AppFlags.autoStart;
    this.autoDigest = AppFlags.autoDigest;
    this.autoDigestTimer = AppFlags.autoDigestTimer;
    this.digestMode = AppFlags.autoDigestMode;
    this.digestInterval = AppFlags.autoDigestIntervalMin;
    this.digestTimes = AppFlags.autoDigestTimes;
    this.digestDeepThinking = AppFlags.digestDeepThinking;
    this.digestPause = AppFlags.digestPauseMin;
    this.digestMaxWait = AppFlags.digestMaxWaitMin;
    this.autoBackup = AppFlags.autoBackup;
    this.autoBackupAt = AppFlags.autoBackupAt;
    this.backupKeep = AppFlags.backupKeep;
    this.autoDiary = AppFlags.autoDiary;
    this.autoDiaryAt = AppFlags.autoDiaryAt;
    this.autoPush = AppFlags.autoPush;
    this.autoPushAt = AppFlags.autoPushAt;
    this.pushChannel = AppFlags.pushChannel;
    this.breakReminder = AppFlags.breakReminder;
    this.nightParallel = AppFlags.nightParallel;
    this.nightAuto = AppFlags.nightAuto;
    this.nightStartText = NightWindow.clock(AppFlags.nightStartMin);
    this.nightEndText = NightWindow.clock(AppFlags.nightEndMin);
    this.nightFullNight = AppFlags.nightFullNight;
    this.nightSharedRoom = AppFlags.nightSharedRoom;
    this.nightLowBattery = AppFlags.nightLowBattery;
    this.nightDreamPrompt = AppFlags.nightDreamPrompt;
    this.nightPersonalModel = AppFlags.nightPersonalModel;
    this.nightIncludeInPush = AppFlags.nightIncludeInPush;
    this.nightWeeklyReport = AppFlags.nightWeeklyReport;
    this.nightNap = AppFlags.nightNap;
    this.nightNapStartText = NightWindow.clock(AppFlags.nightNapStartMin);
    this.nightNapEndText = NightWindow.clock(AppFlags.nightNapEndMin);
    this.nightCustom = NightSchedule.sanitize(AppFlags.nightCustomWindows);
    this.refreshNightPersonalUi();
    this.skillsOn = Skills.states(ctx);
    this.skillLine = Skills.summaryLine(ctx);
    this.skillList = Skills.list(ctx);
    this.refreshNightWindowUi(ctx);
    this.pauseMin = AppFlags.pauseMin;
    this.locationOn = AppFlags.locationOn;
    this.includeSituation = AppFlags.includeSituation;
        this.todoLeadMin = AppFlags.todoLeadMin;
    this.todoEvening = AppFlags.todoEveningBefore;
    this.todoEveningHour = AppFlags.todoEveningHour;
    this.modelSummary = Digest.providerSummary();
    this.refreshModelUi(ctx);
    CloudAsr.load(ctx);
    this.asrWifiOnly = AppFlags.asrWifiOnly;
    this.asrRealtime = AppFlags.asrRealtime;
    this.asrIntervalMin = AppFlags.asrIntervalMin;
    this.asrCustomOpen = !AppFlags.asrRealtime && AppFlags.asrIntervalMin !== 15 && AppFlags.asrIntervalMin !== 30;
    this.asrCustomInput = this.asrCustomOpen ? `${AppFlags.asrIntervalMin}` : '';
    Nutstore.load(ctx);
    LocalSecrets.load(ctx);
    this.refreshAsrSummary(ctx);
    this.refreshNutSummary(ctx);
    this.refreshSecretForm(ctx);
    if (this.page === 'transcript') {
      this.enterTranscriptUi();
    }
    EnvSound.warmup(ctx);
    this.refreshMenuSummaries(ctx);
    this.refreshEnvUi(ctx);
    this.pushLog = PushDaily.history(ctx);
    const sub: PushSub = PushDaily.loadSub(ctx);
    this.fpPush = sub.footprint;
    this.fpAt = sub.footprintAt;
    this.applyPushSub(sub);
    const mc: MailCfg = MailPush.load(ctx);
    this.mailEnabled = mc.enabled;
    this.mailHost = mc.host;
    this.mailPort = `${mc.port}`;
    this.mailAccount = mc.account;
    this.mailPassword = mc.password;
    this.mailTo = mc.to;
    this.itemCount = MemoryStore.loadItems(ctx).length;
    this.activeCount = MemoryStore.listTodos(ctx, false).length;
    // #202 体检卡：进页先按已读到的状态算一遍，再异步补通知权限，之后每 60 秒刷一次（停在首页时）。
    this.refreshHealth();
    this.loadNotifState();
    if (this.healthTimer !== -1) {
      clearInterval(this.healthTimer);
    }
    this.healthTimer = setInterval(() => {
      if (this.active && this.page === 'home') {
        this.refreshHealth();
      }
    }, 60000);
  }

  aboutToDisappear(): void {
    if (this.healthTimer !== -1) {
      clearInterval(this.healthTimer);
      this.healthTimer = -1;
    }
    if (this.homeAnimTimer >= 0) {
      clearTimeout(this.homeAnimTimer);
      this.homeAnimTimer = -1;
    }
    if (this.asrTimer !== -1) {
      clearInterval(this.asrTimer);
      this.asrTimer = -1;
    }
    ShellNav.setSettingsSub(false);
  }

  // ===================== #202 设置体检卡（只读） =====================

  /** 异步查通知总开关；查失败按开处理不闪报。 */
  private loadNotifState(): void {
    notificationManager.isNotificationEnabled().then((on: boolean) => {
      this.notifOk = on;
      this.refreshHealth();
    }).catch((e: Error) => {
      this.notifOk = true;
    });
  }

  /**
   * 只读采集各项状态并生成体检报告：不改任何设置值、不查网络、不触发转写/备份。
   * 各项输入口径与“鸿蒙没有对应数据源就不做假检查”的取舍见 core/SettingsHealth.ets 文件头。
   */
  private refreshHealth(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const now: number = Date.now();
    // 待转写队列：只统计排队超过 STALE_PENDING_MS 的段，刚录完正在转写的瞬时排队不算。
    const pending: PendingJob[] = SegmentStore.loadPending(ctx);
    let stale: number = 0;
    for (let i = 0; i < pending.length; i++) {
      if (now - pending[i].startMs > STALE_PENDING_MS) {
        stale++;
      }
    }
    const mc: MailCfg = MailPush.load(ctx);
    const hist: PushRecord[] = PushDaily.history(ctx);
    const lastPushOk: boolean = hist.length === 0 || hist[0].ok === true;
    this.listeningNow = TabNav.isRecording() || TabNav.isSleeping();
    const inputs: HealthInputs = {
      now: now,
      micGranted: allAllowed(HEALTH_MIC),
      notifGranted: this.notifOk,
      locationOn: AppFlags.locationOn,
      // 体检每次实查，绕开 30 秒缓存：刚从系统设置授权回来不能仍显示“没有定位权限”。
      locationPermitted: LocationStore.hasPermission(true),
      locationSystemOn: LocationStore.systemOn(),
      listening: this.listeningNow,
      inQuietPeriod: Quiet.active(now) !== null,
      manualPaused: Pause.active(now),
      transcriptReady: AsrRouter.ready(ctx),
      stalePending: stale,
      modelReady: Digest.providers.length > 0,
      autoBackup: AppFlags.autoBackup,
      autoBackupAt: AppFlags.autoBackupAt,
      lastBackupAt: AppFlags.lastBackupAt,
      autoPush: AppFlags.autoPush,
      pushChannel: AppFlags.pushChannel,
      mailReady: mc.enabled && mailReady(mc),
      nutstoreReady: Nutstore.base !== '' && Nutstore.account !== '' && Nutstore.password !== '',
      lastPushOk: lastPushOk,
    };
    this.health = healthReport(inputs);
  }

  /** 体检卡“去处理”：只做跳转或拉起系统授权弹窗，不直接改任何设置值。 */
  private runHealthFix(issue: HealthIssue): void {
    const ctx = getContext() as common.UIAbilityContext;
    if (issue.fix === 'permissions') {
      requestPermissions(HEALTH_MIC).then((ok: boolean) => {
        this.msg = ok ? '已开启麦克风权限' : '没拿到麦克风权限：请到 系统设置 → 应用和元服务 → 涛声 里打开麦克风';
        this.refreshHealth();
      }).catch((e: Error) => {
        this.msg = `请求麦克风权限失败：${e.message}`;
      });
    } else if (issue.fix === 'notify') {
      notificationManager.requestEnableNotification(ctx).then(() => {
        this.loadNotifState();
        this.msg = '已请求开启通知';
      }).catch((e: Error) => {
        this.msg = `开启通知失败：${e.message}`;
      });
    } else if (issue.fix === 'startListening') {
      // 复用桌面卡「开始」同一动作：Record 2 秒内取到命令即 startRecording(用户触发)，再跳回首页。
      Widget.pushCmd(ctx, ACT_START);
      ShellNav.goHome();
    } else if (issue.fix === 'openModel') {
      this.page = 'model';
    } else if (issue.fix === 'openTranscript') {
      this.page = 'transcript';
    } else if (issue.fix === 'openBackup') {
      this.page = 'backup';
    } else if (issue.fix === 'openPush') {
      this.psTimingDetail = '';
      this.page = 'push';
    } else if (issue.fix === 'openLocation') {
      this.page = 'location';
    }
  }

  private healthHasCritical(): boolean {
    for (let i = 0; i < this.health.issues.length; i++) {
      if (this.health.issues[i].severity === HealthSeverity.Critical) {
        return true;
      }
    }
    return false;
  }

  private healthFactsLine(): string {
    return factsText(this.health.facts, Date.now());
  }

  @Builder
  healthBadge(ok: boolean, critical: boolean) {
    Stack() {
      GlyphIcon({
        path: ok ? SettingsGlyph.Check : SettingsGlyph.Alert,
        color: ok ? (this.isDark ? '#55A86F' : '#34A853') :
          (critical ? (this.isDark ? '#E0686C' : '#E5484D') : (this.isDark ? '#D4A65E' : '#E6A23C')),
        iconSize: 15,
        strokeWidth: 2.6
      })
    }
    .width(28).height(28)
    .borderRadius(14)
    .backgroundColor(ok ? AppColors.successSoft : (critical ? AppColors.dangerSoft : AppColors.amberSoft))
    .alignContent(Alignment.Center)
  }

  /** 体检卡：一切正常收成一行；有问题列出（最多 3 条），每条一个“去处理”（对齐原版 SettingsHome.HealthCard）。 */
  @Builder
  healthCard() {
    if (this.health.issues.length === 0) {
      Row({ space: 10 }) {
        this.healthBadge(true, false)
        Text('一切正常').fontSize(14).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
        Text(this.healthFactsLine()).fontSize(11).fontColor(AppColors.sub).maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis }).layoutWeight(1)
      }
      .width('100%').padding({ left: 16, right: 16, top: 12, bottom: 12 })
      .alignItems(VerticalAlign.Center)
      .backgroundColor(AppColors.card).borderRadius(AppMetrics.cardRadius)
    } else {
      Column() {
        Row({ space: 10 }) {
          this.healthBadge(false, this.healthHasCritical())
          Column({ space: 2 }) {
            Text(`${this.health.issues.length} 件事要处理`).fontSize(15).fontWeight(FontWeight.Medium)
              .fontColor(AppColors.text)
            Text('处理完就恢复正常').fontSize(10).fontColor(AppColors.sub)
          }.alignItems(HorizontalAlign.Start).layoutWeight(1)
        }.width('100%').alignItems(VerticalAlign.Center)
        ForEach(this.health.issues, (issue: HealthIssue, idx: number) => {
          Column() {
            if (idx > 0) {
              Divider().color(AppColors.line).margin({ left: 18 })
            }
            Row() {
              Row().width(7).height(7).borderRadius(4)
                .backgroundColor(issue.severity === HealthSeverity.Critical ? AppColors.danger : AppColors.amber)
                .margin({ left: 4, right: 10 })
              Column({ space: 2 }) {
                Text(issue.title).fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.text).maxLines(1)
                  .textOverflow({ overflow: TextOverflow.Ellipsis })
                if (issue.detail !== '') {
                  Text(issue.detail).fontSize(10).fontColor(AppColors.sub).maxLines(1)
                    .textOverflow({ overflow: TextOverflow.Ellipsis })
                }
              }.alignItems(HorizontalAlign.Start).layoutWeight(1)
              Text(issue.fixLabel)
                .fontSize(11).fontWeight(FontWeight.Medium)
                .fontColor(idx === 0 ? AppColors.onAccent : AppColors.primary)
                .backgroundColor(idx === 0 ? AppColors.primary : AppColors.primarySoft)
                .borderRadius(14).padding({ left: 12, right: 12, top: 6, bottom: 6 })
                .onClick(() => {
                  this.runHealthFix(issue);
                })
            }
            .width('100%').padding({ top: 9, bottom: 9 }).alignItems(VerticalAlign.Center)
          }.width('100%')
        }, (issue: HealthIssue, idx: number) => `${issue.id}|${issue.title}|${issue.detail}|${idx}`)
      }
      .width('100%').padding({ left: 16, right: 16, top: 14, bottom: 8 })
      .backgroundColor(AppColors.card).borderRadius(AppMetrics.cardRadius)
    }
  }

  /**
   * 隐私删除 · 「这段别记」（对齐原版 ListenSheet 的删最近一段 + TimelineSelection 的两道门）：
   * 点时长先看会删多少，再点「彻底删除」才真删。删掉的是原话、录音、由它们整理出的事件和条目，删了无法恢复。
   * 已推到坚果云 / 邮箱的旧文档、旧备份在远端，涛声不删远端文件，需要用户自己去删（原版卡 214 同口径）。
   */
  private refreshAsrSummary(ctx: common.UIAbilityContext): void {
    const customOk: boolean = CloudAsr.endpoint !== '';
    const doubaoOk: boolean = AsrRouter.ready(ctx, ASR_DOUBAO);
    this.asrSummary = `自建服务：${customOk ? '已配置' : '未配置'}（模型 ${CloudAsr.model}）\n` +
      `豆包：${doubaoOk ? '已配置' : '未配置（需填写火山方舟 Key）'}${AppFlags.doubaoPlan ? ' · Agent Plan' : ''}\n` +
      `热词：${Hotwords.words.length}/200（设置页可改）`;
  }

  /** #238 对齐原版设置首页动态摘要：模型/转写/声纹/推送/备份都展示真实状态，不再写死。 */
  private refreshMenuSummaries(ctx: common.UIAbilityContext): void {
    this.skillLine = Skills.summaryLine(ctx);
    // 整理模型：原版“服务商名 · 每 N 分钟 / 时间点 / 停录整理”
    let pv: string = '未设置';
    const ms: string = this.modelSummary;
    if (ms !== '' && ms !== '未配置') {
      const first: string = ms.split(' → ')[0];
      const dot: number = first.indexOf(' · ');
      const name: string = dot > 0 ? first.substring(0, dot) : first;
      let when: string = '手动整理';
      if (this.autoDigestTimer) {
        when = this.digestMode === 'interval' ? `每 ${this.digestInterval} 分钟`
          : (this.digestTimes.split(',')[0].trim() || '按时间点');
      } else if (this.autoDigest) {
        when = '停录整理';
      }
      pv = `${name} · ${when}`;
    }
    this.providerLine = pv;

    // 语音转写：来源 · 实时；未配置密钥时明确提示
    const customReady: boolean = CloudAsr.endpoint !== '' && CloudAsr.apiKey !== '';
    const doubaoReady: boolean = DoubaoAsr.ready();
    const when: string = this.asrRealtime ? '实时' : `每 ${this.asrIntervalMin} 分钟`;
    if (this.asrSource === ASR_DOUBAO) {
      this.transcriptLine = doubaoReady ? `豆包 · ${when}` : '豆包 · 未配置密钥';
    } else if (this.asrSource === ASR_LOCAL) {
      const npuReady: boolean = Runtime.tier === TIER_SENSE_VOICE && AppFlags.localLang === 'auto';
      this.transcriptLine = npuReady ? `本地 · NPU · ${when}` : `本地 · ${when}`;
    } else {
      this.transcriptLine = customReady ? `自定义 · ${when}` : '自定义 · 未配置密钥';
    }

    // 人物声纹：原版“已能认出你 / 还差 N 段样本”
    const ps = Voiceprint.listPeople();
    let meReady: boolean = false;
    let meSamples: number = 0;
    for (let i = 0; i < ps.length; i++) {
      if (ps[i].me || ps[i].id === 0) {
        meReady = ps[i].ready;
        meSamples = ps[i].samples;
        break;
      }
    }
    if (meReady) {
      this.voiceprintLine = '已能认出你';
    } else {
      const lack: number = Math.max(0, 3 - meSamples);
      this.voiceprintLine = lack > 0 ? `还差 ${lack} 段样本` : '已能认出你';
    }

    // 推送通道：启用的通道数量（坚果云 + 邮件），都没配就是只发手机通知
    const mc: MailCfg = MailPush.load(ctx);
    const nutOn: boolean = Nutstore.base !== '' && Nutstore.account !== '' && Nutstore.password !== '';
    const mailOn: boolean = mc.enabled && mailReady(mc);
    const cnt: number = (nutOn ? 1 : 0) + (mailOn ? 1 : 0);
    this.pushLine = cnt > 0 ? `${cnt} 个通道` : '只发手机通知';

    // 备份恢复：最近一次本机备份时间；没有则按自动备份计划显示
    let latest: number = 0;
    try {
      const locals: BackupEntry[] = BackupHistory.listLocal(ctx);
      for (let i = 0; i < locals.length; i++) {
        if (locals[i].at > latest) {
          latest = locals[i].at;
        }
      }
    } catch (e) {
      latest = 0;
    }
    if (latest > 0) {
      const d: Date = new Date(latest);
      this.backupLine = `本机 · ${d.getMonth() + 1}/${d.getDate()} ${clock(latest)}`;
    } else {
      this.backupLine = this.autoBackup ? `每天 ${this.autoBackupAt}` : '未备份';
    }
  }

  private refreshSecretForm(ctx: common.UIAbilityContext): void {
    const d: LocalSecretsData = LocalSecrets.load(ctx);
    this.asrEndpointInput = CloudAsr.endpoint !== '' ? CloudAsr.endpoint : d.asr.endpoint;
    this.asrModelInput = CloudAsr.model !== '' ? CloudAsr.model : d.asr.model;
    this.asrKeyInput = '';
    this.arkKeyInput = '';
    this.nutUrlInput = Nutstore.base !== '' ? Nutstore.base : d.nutstore.url;
    this.nutAccountInput = Nutstore.account !== '' ? Nutstore.account : d.nutstore.account;
    this.nutPasswordInput = '';
  }

  private refreshNutSummary(ctx: common.UIAbilityContext): void {
    const cfg: NutstoreLocal = LocalSecrets.load(ctx).nutstore;
    const base: string = Nutstore.base !== '' ? Nutstore.base : cfg.url;
    const acc: string = Nutstore.account !== '' ? Nutstore.account : cfg.account;
    const mem: string = Nutstore.memoryRoot !== '' ? Nutstore.memoryRoot : (cfg.memoryRoot !== '' ? cfg.memoryRoot : '未配置');
    const bak: string = Nutstore.backupRoot !== '' ? Nutstore.backupRoot : (cfg.backupRoot !== '' ? cfg.backupRoot : '未配置');
    // #241 对齐原版 BackupPage：摘要补上最近一次云端成功备份时间（M月d日 HH:mm:ss）。
    let lastLine: string = '上次成功备份：还没有成功备份过';
    if (AppFlags.lastBackupAt > 0) {
      const d: Date = new Date(AppFlags.lastBackupAt);
      lastLine = `上次成功备份：${d.getMonth() + 1}月${d.getDate()}日 ` +
        `${pad2(d.getHours())}:${pad2(d.getMinutes())}:${pad2(d.getSeconds())}`;
    }
    this.nutSummary = `WebDAV：${base !== '' ? base : '未配置'}\n` +
      `账号：${maskAccount(acc)}\n` +
      `记忆目录：${mem}\n` +
      `备份目录：${bak}\n` +
      lastLine;
    this.refreshBackupHistory(ctx);
  }

  private refreshBackupHistory(ctx: common.UIAbilityContext): void {
    try {
      this.backupHistory = BackupHistory.listLocal(ctx);
    } catch (e) {
      this.backupHistory = [];
    }
  }

  private pickBackupRestore(e: BackupEntry): void {
    this.backupRestoreName = e.name;
    this.backupRestoreAt = e.at;
    this.backupRestoreEnc = e.name.endsWith('.zip.enc');
    this.backupRestorePass = '';
    this.backupRestoreMsg = '';
  }

  private cancelBackupRestore(): void {
    if (this.backupRestoreBusy) {
      return;
    }
    this.backupRestoreName = '';
    this.backupRestorePass = '';
    this.backupRestoreMsg = '';
  }

  private async doBackupRestore(): Promise<void> {
    if (this.backupRestoreBusy || this.backupRestoreName === '') {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    if (this.backupRestoreEnc && this.backupRestorePass.trim() === '') {
      this.backupRestoreMsg = '这份历史版本加了密，请输入当时设置的备份口令';
      return;
    }
    this.backupRestoreBusy = true;
    this.backupRestoreMsg = '正在读取历史版本并校验…';
    const name: string = this.backupRestoreName;
    const pass: string = this.backupRestorePass;
    try {
      const local: string = `${ctx.filesDir}/backups/${name}`;
      const r: RestoreResult = await BackupHistory.restore(ctx, local, pass, false);
      if (r.ok) {
        this.backupRestoreMsg = r.staged === true || r.needRestart === true
          ? `已校验并暂存（${r.verified} 个文件）。完全退出后重新打开涛声完成恢复；当前备份已自动保留。`
          : `已恢复 ${r.restored} 个文件（校验 ${r.verified} 个），当前数据已先自动备份。`;
        this.refreshBackupHistory(ctx);
        this.msg = '历史版本恢复完成，重启 App 后生效';
      } else {
        this.backupRestoreMsg = `恢复没成功：${r.err !== '' ? r.err : '未知错误'}`;
      }
    } catch (e) {
      this.backupRestoreMsg = `恢复没成功：${e}`;
    } finally {
      this.backupRestoreBusy = false;
    }
  }

  private saveAsrSecret(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const existing: AsrLocal = LocalSecrets.load(ctx).asr;
    if (this.asrSource === ASR_DOUBAO) {
      const oldArk: string = LocalSecrets.load(ctx).ark.apiKey;
      const newKey: string = this.arkKeyInput.trim() !== '' ? this.arkKeyInput.trim() : oldArk;
      if (newKey === '') {
        this.msg = '请填写火山方舟 API Key';
        return;
      }
      const ok: boolean = LocalSecrets.saveArk(ctx, newKey);
      if (ok) {
        DoubaoAsr.reload(ctx);
        this.arkKeyInput = '';
        this.refreshSecretForm(ctx);
        this.refreshAsrSummary(ctx);
        this.refreshMenuSummaries(ctx);
        this.msg = '豆包 Key 已存本机（不随包、不进备份，留空沿用已保存值）';
        this.asrTestState = '';
        this.asrTestMsg = '';
      } else {
        this.msg = '保存失败：请检查本机存储空间';
      }
      return;
    }
    if (this.asrSource === ASR_LOCAL) {
      this.msg = '本地模型随包内置，不需要保存密钥';
      return;
    }
    // 自建 / 阿里百炼 / OpenAI 兼容
    const qwen: boolean = this.asrApi === 'qwen';
    let endpoint: string = this.asrEndpointInput.trim();
    if (qwen && endpoint === '') {
      endpoint = QWEN_ENDPOINT;
    }
    const chk: EndpointCheck = inspectEndpoint(endpoint, this.asrUrlMode, this.asrApi);
    if (chk.kind === EP_INVALID) {
      this.msg = chk.error !== '' ? chk.error : '请填写合法的服务地址';
      return;
    }
    const key: string = this.asrKeyInput.trim() !== '' ? this.asrKeyInput.trim() : existing.apiKey;
    if (qwen && key === '') {
      this.msg = '请填写百炼 API Key';
      return;
    }
    let model: string = this.asrModelInput.trim();
    if (model === '') {
      model = qwen ? QWEN_MODEL : 'sensevoice-small';
      this.asrModelInput = model;
    }
    const ok: boolean = LocalSecrets.saveAsr(ctx, endpoint, model, key);
    if (ok) {
      CloudAsr.reload(ctx);
      this.refreshSecretForm(ctx);
      this.refreshAsrSummary(ctx);
      this.refreshMenuSummaries(ctx);
      this.asrTestState = '';
      this.asrTestMsg = '';
      const keySaved: boolean = key !== '';
      this.msg = chk.kind === EP_PUBLIC_HTTP ? '地址、密钥和模型已保存（公网 http 未加密，建议只在内网使用）'
        : (keySaved ? '地址、密钥和模型已保存' : '地址和模型已保存，本地模型不需要密钥');
      // 保存成功后自动测一次（对齐原版 CustomModelForm）。
      this.runAsrTest();
    } else {
      this.msg = '保存失败：请检查本机存储空间';
    }
  }

  private saveNutSecret(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const d: NutstoreLocal = LocalSecrets.load(ctx).nutstore;
    const pass: string = this.nutPasswordInput !== '' ? this.nutPasswordInput : d.password;
    if (this.nutAccountInput.trim() === '' || pass === '') {
      this.msg = '请填写坚果云账号和应用密码';
      return;
    }
    const mem: string = Nutstore.memoryRoot !== '' ? Nutstore.memoryRoot : '/dav/Resound-Memory/';
    const bak: string = Nutstore.backupRoot !== '' ? Nutstore.backupRoot : '/dav/Resound-Backup/';
    const ok: boolean = LocalSecrets.saveNutstore(ctx, this.nutUrlInput.trim(), this.nutAccountInput.trim(), pass, mem, bak);
    if (ok) {
      Nutstore.reload(ctx);
      this.refreshSecretForm(ctx);
      this.refreshNutSummary(ctx);
      this.refreshMenuSummaries(ctx);
      this.msg = Nutstore.loaded ? '坚果云凭据已存本机（不随包、不进备份）' : '已保存，但目录配置未通过校验，请检查坚果云目录';
    } else {
      this.msg = '保存失败：请检查本机存储空间';
    }
  }

  private pickAsrSource(ctx: common.UIAbilityContext, src: string): void {
    this.asrSource = src;
    Settings.saveAsrSource(ctx, src);
    this.asrTestState = '';
    this.asrTestMsg = '';
    this.refreshAsrSummary(ctx);
    this.refreshMenuSummaries(ctx);
    this.refreshAsrUi();
    if (src === ASR_CUSTOM || src === ASR_DOUBAO) {
      this.loadHeadersForSource(ctx);
    }
  }

  /** #247 进入转写二级页：同步开关/接口/请求头/队列状态，并启动 1.5 秒节拍（只在本页可见时跑）。 */
  private enterTranscriptUi(): void {
    const ctx = getContext() as common.UIAbilityContext;
    this.asrSource = AppFlags.asrSource;
    this.asrApi = AppFlags.asrApi;
    this.asrUrlMode = AppFlags.asrUrlMode;
    this.asrSpeakerMode = AppFlags.asrSpeakerMode;
    this.separateSpeakers = AppFlags.separateSpeakers;
    this.classModeUntil = AppFlags.classModeUntil;
    this.classUnlimited = AppFlags.classModeUntil === -1;
    this.doubaoFallback = AppFlags.doubaoFallback;
    this.localLang = AppFlags.localLang;
    this.sendHotwords = AppFlags.asrSendHotwords;
    this.pricePromptIn = AppFlags.pricePrompt;
    this.priceCompletionIn = AppFlags.priceCompletion;
    this.priceAsrIn = AppFlags.priceAsrHour;
    if (this.asrApi === 'qwen' && this.asrEndpointInput.trim() === '') {
      this.asrEndpointInput = QWEN_ENDPOINT;
      if (this.asrModelInput.trim() === '') {
        this.asrModelInput = QWEN_MODEL;
      }
    }
    this.refreshAsrUi();
    if (this.asrSource === ASR_CUSTOM || this.asrSource === ASR_DOUBAO) {
      this.loadHeadersForSource(ctx);
    }
    if (this.asrTimer === -1) {
      this.asrTimer = setInterval(() => {
        if (this.active && this.page === 'transcript') {
          this.tickTranscriptUi();
        }
      }, 1500);
    }
  }

  private tickTranscriptUi(): void {
    const ctx = getContext() as common.UIAbilityContext;
    if (this.classModeUntil > 0 && Date.now() >= this.classModeUntil) {
      // 课堂模式到点自动恢复区分说话人（对齐原版「到点自动恢复」）。
      Settings.saveClassModeUntil(ctx, 0);
      this.classModeUntil = 0;
      this.classUnlimited = false;
      this.msg = '课堂模式到点结束，已恢复区分说话人';
      this.refreshAsrUi();
    } else {
      this.refreshAsrUi();
    }
  }

  private refreshAsrUi(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const now: number = Date.now();
    const ready: boolean = AsrRouter.ready(ctx, this.asrSource);
    const q: QueueState = {
      pending: SegmentStore.loadPending(ctx).length,
      failed: AsrQueue.countFailed(ctx),
      running: Runtime.asrRunning,
      status: Runtime.asrStatusText,
      lastErr: Runtime.asrLastErr,
      runDone: Runtime.asrRunDone,
      runTotal: Runtime.asrRunTotal,
    };
    this.asrUiRunning = q.running;
    this.asrUiPending = q.pending;
    this.asrUiFailed = q.failed;
    this.asrUiLastErr = q.lastErr;
    this.asrUiDoneAt = Runtime.asrLastDoneAt;
    this.asrUiTitle = !ready ? '转写尚未就绪' : AsrQueue.title(q);
    this.asrUiDetail = !ready ? '请配置云端服务，或下载本地模型后开始转写'
      : AsrQueue.detail(q, ready, AppFlags.asrRealtime, AppFlags.asrIntervalMin,
        AppFlags.asrNextFlushAt, Runtime.asrLastDoneAt, now);
    this.asrUiRunLabel = AsrQueue.runLabel(q);
    this.classModeUntil = AppFlags.classModeUntil;
    const st: AsrUsageStats = AsrUsage.stats(ctx, now);
    const price: AsrPrice = AsrUsage.price();
    const plan: boolean = AppFlags.doubaoPlan && this.asrSource === ASR_DOUBAO;
    this.asrUiUsage = AsrUsage.rowText(st, plan, price);
    this.asrTodayMin = AsrUsage.minutes(st.todayMs);
    this.asrMonthMin = AsrUsage.minutes(st.monthMs);
    this.asrTodayTokens = st.todayTokens;
    this.asrMonthTokens = st.monthTokens;
    this.asrMonthInput = st.monthInput;
    this.asrMonthOutput = st.monthOutput;
    let cost: number = -1;
    if (st.monthTokens > 0 && (price.promptPerMillion !== null || price.completionPerMillion !== null)) {
      const pp: number = price.promptPerMillion !== null ? price.promptPerMillion : 0;
      const cp: number = price.completionPerMillion !== null ? price.completionPerMillion : 0;
      cost = st.monthInput * pp / 1000000 + st.monthOutput * cp / 1000000;
    } else if (price.asrPerHour !== null && st.monthMs > 0) {
      cost = st.monthMs / 3600000 * price.asrPerHour;
    }
    this.asrUiCost = cost >= 0 ? `近 30 天花费 ${AsrUsage.money(cost)}` : '设置单价后显示估算花费 ›';
  }

  /** #247 状态卡「现在转写」：运行中只提示不重入；未就绪给配置提示。 */
  private tapAsrNow(): void {
    if (Runtime.asrRunning) {
      promptAction.showToast({ message: '正在后台转写，请稍等', duration: 1600 });
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    if (!AsrRouter.ready(ctx, this.asrSource)) {
      promptAction.showToast({ message: '请先配置转写服务，或切到本地离线', duration: 2000 });
      return;
    }
    if (Runtime.asrHook === null) {
      promptAction.showToast({ message: '录音服务还没准备好，请稍后再试', duration: 1800 });
      return;
    }
    Runtime.asrHook('now');
    this.asrUiDetail = '正在准备转写…';
  }

  private tapAsrRetry(): void {
    if (Runtime.asrHook === null) {
      promptAction.showToast({ message: '录音服务还没准备好', duration: 1600 });
      return;
    }
    Runtime.asrHook('retry');
    this.asrUiLastErr = '';
    this.asrUiDetail = '正在重试没转成功的录音…';
  }

  private tapAsrIgnore(): void {
    if (Runtime.asrHook === null) {
      AsrQueue.clearFailed(getContext() as common.UIAbilityContext);
    } else {
      Runtime.asrHook('ignore');
    }
    this.asrUiFailed = AsrQueue.countFailed(getContext() as common.UIAbilityContext);
    promptAction.showToast({ message: '已忽略没转成功的录音', duration: 1600 });
  }

  /** #247 导入录音：系统文件选择器选一段音频，复制进应用私有目录并排进转写队列。 */
  private async importAudio(): Promise<void> {
    const ctx = getContext() as common.UIAbilityContext;
    this.asrImportMsg = '';
    try {
      const opts: picker.DocumentSelectOptions = new picker.DocumentSelectOptions();
      opts.maxSelectNumber = 1;
      opts.fileSuffixFilters = ['录音|.wav,.m4a,.mp3,.ogg'];
      const p: picker.DocumentViewPicker = new picker.DocumentViewPicker(ctx);
      const urls: string[] = await p.select(opts);
      if (urls.length === 0) {
        return;
      }
      const uri: string = urls[0];
      const lower: string = uri.toLowerCase();
      let ext: string = 'wav';
      if (lower.endsWith('.m4a')) {
        ext = 'm4a';
      } else if (lower.endsWith('.mp3')) {
        ext = 'mp3';
      } else if (lower.endsWith('.ogg')) {
        ext = 'ogg';
      }
      if (ext !== 'wav') {
        const src: string = AsrRouter.current();
        if (src !== ASR_CUSTOM || (AppFlags.asrApi === 'qwen' && ext === 'mp3')) {
          this.asrImportMsg = '导入 MP3/M4A/OGG 需要先切到自建服务（阿里百炼支持 m4a/ogg/wav，不支持 mp3）';
          return;
        }
      }
      const dir: string = `${ctx.filesDir}/imports`;
      if (!fileIo.accessSync(dir)) {
        fileIo.mkdirSync(dir);
      }
      const now: number = Date.now();
      const dest: string = `${dir}/import_${now}.${ext}`;
      const srcFile: fileIo.File = fileIo.openSync(uri, fileIo.OpenMode.READ_ONLY);
      fileIo.copyFileSync(srcFile.fd, dest);
      fileIo.closeSync(srcFile);
      const job: PendingJob = {
        id: `imp_${now}`, path: dest, day: SegmentStore.dayOf(now), startMs: now,
        attempts: 0, spkName: '', spkScore: 0, overlap: false, peakDb: 0,
      };
      const old: PendingJob[] = SegmentStore.loadPending(ctx);
      const merged: PendingJob[] = [job].concat(old);
      SegmentStore.savePending(ctx, merged);
      if (Runtime.asrHook !== null) {
        Runtime.asrHook('reload');
      }
      this.asrImportMsg = '已导入 1 段录音，正在排队转写';
      this.refreshAsrUi();
    } catch (e) {
      const be: Error = e as Error;
      this.asrImportMsg = `导入没成功：${be.message}`;
    }
  }

  private loadHeadersForSource(ctx: common.UIAbilityContext): void {
    const rows: HeaderPair[] = LocalSecrets.asrHeaders(ctx, this.asrSource);
    const out: HeaderDraft[] = [];
    for (let i = 0; i < rows.length; i++) {
      out.push({ name: rows[i].name, value: rows[i].value, reveal: false });
    }
    this.hdrRows = out;
    this.hdrDirty = false;
    this.hdrMsg = '';
  }

  private addHdrRow(): void {
    this.hdrRows = this.hdrRows.concat([{ name: '', value: '', reveal: false }]);
    this.hdrDirty = true;
    this.hdrMsg = '';
  }

  private setHdrCell(i: number, name: string, value: string): void {
    const next: HeaderDraft[] = this.hdrRows.slice();
    next[i] = { name: name, value: value, reveal: next[i].reveal };
    this.hdrRows = next;
    this.hdrDirty = true;
    this.hdrMsg = '';
  }

  private toggleHdrReveal(i: number): void {
    const next: HeaderDraft[] = this.hdrRows.slice();
    next[i] = { name: next[i].name, value: next[i].value, reveal: !next[i].reveal };
    this.hdrRows = next;
  }

  private removeHdrRow(i: number): void {
    const next: HeaderDraft[] = [];
    for (let k = 0; k < this.hdrRows.length; k++) {
      if (k !== i) {
        next.push(this.hdrRows[k]);
      }
    }
    this.hdrRows = next;
    this.hdrDirty = true;
    this.hdrMsg = '';
  }

  private saveHeaders(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const out: HeaderPair[] = [];
    for (let i = 0; i < this.hdrRows.length; i++) {
      const name: string = this.hdrRows[i].name.trim();
      if (name === '') {
        continue;
      }
      out.push({ name: name, value: this.hdrRows[i].value });
    }
    const ok: boolean = LocalSecrets.saveAsrHeaders(ctx, this.asrSource === ASR_DOUBAO ? ASR_DOUBAO : ASR_CUSTOM, out);
    if (ok) {
      if (this.asrSource === ASR_DOUBAO) {
        DoubaoAsr.reloadHeaders(ctx);
      } else {
        CloudAsr.reloadHeaders(ctx);
      }
      this.hdrDirty = false;
      this.hdrMsg = `已保存 ${out.length} 项`;
    } else {
      this.hdrMsg = '保存失败：请检查本机存储空间';
    }
  }

  private pickAsrApi(api: string): void {
    const ctx = getContext() as common.UIAbilityContext;
    const old: string = AppFlags.asrApi;
    this.asrApi = api;
    Settings.saveAsrApi(ctx, api);
    if (api === 'qwen' && old !== 'qwen') {
      this.asrEndpointInput = QWEN_ENDPOINT;
      this.asrModelInput = QWEN_MODEL;
      this.asrUrlMode = 'full';
      Settings.saveAsrUrlMode(ctx, 'full');
      Settings.saveAsrSpeakerMode(ctx, 'auto');
      this.asrSpeakerMode = 'auto';
    } else if (api === 'openai' && old === 'qwen') {
      if (this.asrEndpointInput.trim() === QWEN_ENDPOINT) {
        this.asrEndpointInput = '';
      }
      if (this.asrModelInput.trim() === QWEN_MODEL) {
        this.asrModelInput = '';
      }
      if (this.asrUrlMode === 'full') {
        this.asrUrlMode = 'auto';
        Settings.saveAsrUrlMode(ctx, 'auto');
      }
    }
    this.asrTestState = '';
    this.asrTestMsg = '';
    this.asrModelList = [];
    this.asrModelPullMsg = '';
  }

  private pickUrlMode(mode: string): void {
    const ctx = getContext() as common.UIAbilityContext;
    this.asrUrlMode = mode;
    Settings.saveAsrUrlMode(ctx, mode);
    this.asrTestState = '';
    this.asrTestMsg = '';
  }

  private pickSpeakerMode(mode: string): void {
    const ctx = getContext() as common.UIAbilityContext;
    this.asrSpeakerMode = mode;
    Settings.saveAsrSpeakerMode(ctx, mode);
    this.asrTestState = '';
    this.asrTestMsg = '';
  }

  private toggleSeparateSpeakers(on: boolean): void {
    const ctx = getContext() as common.UIAbilityContext;
    this.separateSpeakers = on;
    Settings.saveSeparateSpeakers(ctx, on);
  }

  private toggleDoubaoFallback(on: boolean): void {
    const ctx = getContext() as common.UIAbilityContext;
    this.doubaoFallback = on;
    Settings.saveDoubaoFallback(ctx, on);
  }

  private pickLocalLang(lang: string): void {
    const ctx = getContext() as common.UIAbilityContext;
    this.localLang = lang;
    Settings.saveLocalLang(ctx, lang);
  }

  private toggleSendHotwords(on: boolean): void {
    const ctx = getContext() as common.UIAbilityContext;
    this.sendHotwords = on;
    Settings.saveAsrSendHotwords(ctx, on);
  }

  private clearDoubaoKey(): void {
    const ctx = getContext() as common.UIAbilityContext;
    LocalSecrets.saveArk(ctx, '');
    DoubaoAsr.reload(ctx);
    this.arkKeyInput = '';
    this.refreshAsrSummary(ctx);
    this.refreshMenuSummaries(ctx);
    this.refreshSecretForm(ctx);
    this.msg = '已清除本机保存的豆包 Key';
  }

  private classModeLine(): string {
    if (this.classModeUntil === 0) {
      return '适合只有一个人主讲的上课、讲座：这段时间不区分说话人，转写更快，到点自动恢复。其他人插话可能漏转，多人讨论请别开';
    }
    if (this.classModeUntil < 0) {
      return '课堂模式中 · 手动结束前不区分说话人';
    }
    const left: number = Math.max(0, this.classModeUntil - Date.now());
    const mins: number = Math.max(1, Math.ceil(left / 60000));
    return `课堂模式中 · 约 ${mins} 分钟后自动结束（${clock(this.classModeUntil)}）`;
  }

  private startClassMode(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const n: number = Math.max(15, Math.min(240, Math.round(this.classMinutes)));
    const until: number = this.classUnlimited ? -1 : Date.now() + n * 60000;
    Settings.saveClassModeUntil(ctx, until);
    this.classModeUntil = until;
    this.msg = this.classUnlimited ? '课堂模式已开启：手动结束前不区分说话人'
      : `课堂模式已开启：${clock(until)} 自动结束`;
  }

  private endClassMode(): void {
    const ctx = getContext() as common.UIAbilityContext;
    Settings.saveClassModeUntil(ctx, 0);
    this.classModeUntil = 0;
    this.msg = '课堂模式已结束，已恢复区分说话人';
  }

  private startTrainingTopic(): void {
    Runtime.topicStartKind = 'Training';
    this.goHome();
    ShellNav.requestMemory({ goTab: 5 });
  }

  private savePrice(): void {
    const ctx = getContext() as common.UIAbilityContext;
    Settings.saveUsagePrice(ctx, this.pricePromptIn.trim(), this.priceCompletionIn.trim(), this.priceAsrIn.trim());
    this.asrPriceOpen = false;
    this.refreshAsrUi();
    promptAction.showToast({ message: '单价已保存，只用来估算花费', duration: 1600 });
  }

  private endpointHint(): string {
    const chk: EndpointCheck = inspectEndpoint(this.asrEndpointInput, this.asrUrlMode, this.asrApi);
    if (chk.kind === EP_INVALID) {
      return chk.error;
    }
    if (chk.kind === EP_PUBLIC_HTTP) {
      return '未加密的公网连接，密钥和内容可能被截获，建议只在内网使用。';
    }
    if (chk.kind === EP_LOCAL_HTTP) {
      return `局域网连接 · ${chk.tip}`;
    }
    return chk.tip;
  }

  private endpointHintColor(): ResourceColor {
    const chk: EndpointCheck = inspectEndpoint(this.asrEndpointInput, this.asrUrlMode, this.asrApi);
    if (chk.kind === EP_INVALID) {
      return AppColors.danger;
    }
    if (chk.kind === EP_PUBLIC_HTTP) {
      return '#C77C02';
    }
    return AppColors.sub;
  }

  private keyStatusLine(): string {
    const ctx = getContext() as common.UIAbilityContext;
    const has: boolean = LocalSecrets.load(ctx).asr.apiKey !== '';
    if (!has) {
      return this.asrApi === 'openai' ? '还没保存密钥 · 本地服务可不填' : '还没保存密钥';
    }
    if (this.asrTestState === 'ok') {
      return `已验证 · ${this.asrCapability !== '' ? this.asrCapability : '连接正常'}`;
    }
    return '已保存，未验证 · 点「测试」确认';
  }

  /** #247 拉取模型（仅 OpenAI 兼容 + 自动匹配地址）：GET {base}/v1/models，点结果填进模型框。 */
  private async pullModels(): Promise<void> {
    if (this.asrPulling) {
      return;
    }
    const urls: string[] = transcriptionUrls(this.asrEndpointInput, 'auto', 'openai');
    if (urls.length === 0) {
      this.asrModelPullMsg = '先填一个合法地址再拉取模型';
      return;
    }
    let base: string = urls[0];
    const suffix: string = '/audio/transcriptions';
    if (base.endsWith(suffix)) {
      base = base.substring(0, base.length - suffix.length);
    }
    this.asrPulling = true;
    this.asrModelPullMsg = '正在拉取模型…';
    try {
      const headers: Record<string, string> = CloudAsr.headersForRequest(true);
      const req = http.createHttp();
      try {
        const resp = await req.request(`${base}/models`, {
          method: http.RequestMethod.GET,
          header: headers,
          connectTimeout: 15000,
          readTimeout: 30000,
          expectDataType: http.HttpDataType.STRING,
        });
        if (resp.responseCode !== 200) {
          this.asrModelPullMsg = `拉取失败：HTTP ${resp.responseCode}`;
          return;
        }
        const txt: string = typeof resp.result === 'string' ? resp.result as string : '';
        const parsed: Record<string, Object> = JSON.parse(txt) as Record<string, Object>;
        const data: Object[] = parsed['data'] as Object[];
        const out: string[] = [];
        if (data !== undefined && data !== null) {
          for (let i = 0; i < data.length && out.length < 30; i++) {
            const item: Record<string, Object> = data[i] as Record<string, Object>;
            const id: string = `${item['id']}`;
            if (id !== '' && id !== 'undefined') {
              out.push(id);
            }
          }
        }
        this.asrModelList = out;
        this.asrModelPullMsg = out.length > 0 ? `拉到 ${out.length} 个模型，点一个填进上面` : '服务没返回模型，手动填写也可以';
      } finally {
        req.destroy();
      }
    } catch (e) {
      this.asrModelPullMsg = '拉取失败：请检查网络或地址';
    } finally {
      this.asrPulling = false;
    }
  }

  private toggleDoubaoPlan(ctx: common.UIAbilityContext, on: boolean): void {
    this.doubaoPlan = on;
    Settings.saveDoubaoPlan(ctx, on);
    this.refreshAsrSummary(ctx);
  }

  /** #244 测试连接：用 1 秒静音 WAV 走真实转写通道；HTTP 200/无网络错误即算连通。 */
  private async runAsrTest(): Promise<void> {
    if (this.asrTesting) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    if (this.asrSource === ASR_DOUBAO && !AsrRouter.ready(ctx, ASR_DOUBAO)) {
      this.asrTestState = 'fail';
      this.asrTestMsg = '还没保存火山方舟 API Key，先保存再测试';
      return;
    }
    if (this.asrSource === ASR_CUSTOM && !AsrRouter.ready(ctx, ASR_CUSTOM)) {
      this.asrTestState = 'fail';
      this.asrTestMsg = '还没保存服务地址或 API Key，先保存再测试';
      return;
    }
    const localSrc: boolean = this.asrSource === ASR_LOCAL;
    this.asrTesting = true;
    this.asrTestState = 'testing';
    this.asrCapability = '';
    this.asrTestMsg = localSrc ? '正在本地识别 5 秒样音…' : '正在测试连接…';
    const tmp: string = `${ctx.cacheDir}/asr_test_${Date.now()}.wav`;
    try {
      let res: AsrResult;
      if (localSrc) {
        // #250 本地测试连接改用随包真实中文样音（原 3 秒静音只能验模型加载，不能验真识别出字）。
        const bytes: Uint8Array = ctx.resourceManager.getRawFileContentSync('b5-a1.wav');
        const raw: ArrayBuffer = bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength);
        const f: fileIo.File = fileIo.openSync(tmp, fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE);
        fileIo.writeSync(f.fd, raw);
        fileIo.closeSync(f);
        res = await AsrRouter.transcribe(ctx, tmp);
      } else {
        const fd: number = Wav.openWrite(tmp);
        const samples: number = Math.round(WAV_RATE * 1);
        Wav.writeHead(fd, samples * 2);
        Wav.appendSilence(fd, 44, samples);
        Wav.close(fd);
        res = await AsrRouter.transcribe(ctx, tmp);
      }
      const reachable: boolean = localSrc ? (res.ok && res.text.trim() !== '')
        : (res.ok || res.httpCode === 200 || (res.err === '' && res.httpCode === 0));
      if (reachable) {
        this.asrTestState = 'ok';
        let cap: string = '只出文字';
        let speaker: boolean = false;
        for (let i = 0; i < res.segments.length; i++) {
          if (res.segments[i].speaker > 0) {
            speaker = true;
            break;
          }
        }
        if (speaker) {
          cap = '能分说话人';
        } else if (res.segments.length > 0) {
          cap = '只出文字，带逐句时间';
        }
        if (localSrc) {
          const got: string = res.text.trim();
          const short: string = got.length > 16 ? `${got.substring(0, 16)}…` : got;
          cap = `本地离线识别正常（${short}）`;
        }
        this.asrCapability = cap;
        this.asrTestMsg = localSrc ? `测试通过：${cap}`
          : (res.ok ? `测试通过：${cap}` : '测试通过：服务可访问（1 秒静音测试音频）');
        this.msg = localSrc ? '本地离线识别测试通过' : '语音转写测试连接通过';
      } else {
        this.asrTestState = 'fail';
        const detail: string = res.err !== '' ? res.err
          : (localSrc && res.ok ? '本地模型没有识别出文字' : `HTTP ${res.httpCode}`);
        this.asrTestMsg = `测试没通过：${detail.substring(0, 90)}`;
        this.msg = localSrc ? '本地离线识别测试没通过' : '语音转写测试连接没通过';
      }
    } catch (e) {
      this.asrTestState = 'fail';
      this.asrTestMsg = `测试没通过：${e}`;
    } finally {
      try {
        if (fileIo.accessSync(tmp)) {
          fileIo.unlinkSync(tmp);
        }
      } catch (e2) {
      }
      this.asrTesting = false;
    }
  }

  private saveAsrWhen(realtime: boolean, interval: number, customOpen: boolean): void {
    const ctx = getContext() as common.UIAbilityContext;
    Settings.saveAsrRealtime(ctx, realtime);
    if (!realtime) {
      Settings.saveAsrInterval(ctx, interval);
    }
    this.asrRealtime = AppFlags.asrRealtime;
    this.asrIntervalMin = AppFlags.asrIntervalMin;
    this.asrCustomOpen = customOpen;
    this.asrCustomInput = customOpen ? `${AppFlags.asrIntervalMin}` : '';
    this.refreshAsrSummary(ctx);
    this.refreshMenuSummaries(ctx);
    this.msg = realtime ? '已设为实时转写：录完一段就转'
      : `已设为每 ${AppFlags.asrIntervalMin} 分钟转写一次（攒下的录音到点一批转）`;
  }

  private saveAsrCustomInterval(): void {
    const n: number = parseInt(this.asrCustomInput.trim(), 10);
    if (Number.isNaN(n) || n < 15 || n > 720) {
      this.msg = '自定义转写间隔请填 15～720 之间的分钟数';
      return;
    }
    this.saveAsrWhen(false, n, false);
  }

  private toggleNightParallel(ctx: common.UIAbilityContext, on: boolean): void {
    this.nightParallel = on;
    Settings.saveNightParallel(ctx, on);
    this.msg = on
      ? '已开启夜间并行：日常转写与睡眠监测同时采集（实验性，异常可随时关回）'
      : '已切回接管式互斥：进夜间先停日常转写';
  }

  /** #190 刷新睡眠时段 UI：自动档展示最近两周作息学习值（记满 7 晚前 fallback 20:00–12:00）。 */
  private refreshNightWindowUi(ctx: common.UIAbilityContext): void {
    NightAuto.refresh(ctx);
    this.autoSleepOn = AppFlags.autoSleep;
    this.nightAuto = AppFlags.nightAuto;
    this.nightStartText = NightWindow.clock(AppFlags.nightStartMin);
    this.nightEndText = NightWindow.clock(AppFlags.nightEndMin);
    const cur: SleepWindow = NightAuto.currentWindow();
    this.nightWindowHint = `${this.nightAuto ? '自动' : '自己设'} · ${NightWindow.label(cur.startMinute, cur.endMinute)}`;
    const n: number = NightAuto.sampleCount();
    if (n >= SleepWindows.AUTO_MIN_NIGHTS) {
      this.nightAutoNote = `按你最近两周的作息：${NightAuto.autoLabel()}（参考 ${n} 晚可信睡眠）`;
    } else {
      this.nightAutoNote = `记满 ${SleepWindows.AUTO_MIN_NIGHTS} 晚之前先用 ${NightAuto.autoLabel()}` +
        `（当前已有 ${n} 晚可信睡眠）`;
    }
  }

  /** 原版“自动 / 自己设”：切自己设时带出当前生效值，避免数值跳变。 */
  private pickNightMode(ctx: common.UIAbilityContext, auto: boolean): void {
    if (auto) {
      Settings.saveNightAuto(ctx, true);
      this.msg = `睡眠时段：自动（按最近两周作息）${NightAuto.autoLabel()}`;
    } else {
      const cur: SleepWindow = NightAuto.currentWindow();
      Settings.saveNightWindow(ctx, cur.startMinute, cur.endMinute);
      this.msg = `睡眠时段：自己设 ${NightWindow.label(cur.startMinute, cur.endMinute)}`;
    }
    this.refreshNightWindowUi(ctx);
  }

  /** 失焦/提交时校验并保存自动入睡时段；非法格式回退为已生效值，避免半截输入被即时清空。 */
  private saveNightWindow(): void {
    if (this.nightAuto) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const s: number = Settings.clockMin(this.nightStartText);
    const e: number = Settings.clockMin(this.nightEndText);
    if (s < 0 || e < 0) {
      this.msg = '时间格式应为 HH:mm（如 20:00），时段未改动';
      this.nightStartText = NightWindow.clock(AppFlags.nightStartMin);
      this.nightEndText = NightWindow.clock(AppFlags.nightEndMin);
      return;
    }
    Settings.saveNightWindow(ctx, s, e);
    this.nightAuto = false;
    this.refreshNightWindowUi(ctx);
    this.msg = `自动入睡时段 ${NightWindow.label(AppFlags.nightStartMin, AppFlags.nightEndMin)}（自己设）；` +
      '只决定何时允许自动开始/暂定期撤销，不会到点硬停已经睡着的记录';
  }

  /** #241 午睡时段失焦时校验并保存（默认 12:00–15:00）。 */
  private saveNightNapWindow(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const s: number = Settings.clockMin(this.nightNapStartText);
    const e: number = Settings.clockMin(this.nightNapEndText);
    if (s < 0 || e < 0) {
      this.msg = '午睡时间格式应为 HH:mm（如 12:00），时段未改动';
      this.nightNapStartText = NightWindow.clock(AppFlags.nightNapStartMin);
      this.nightNapEndText = NightWindow.clock(AppFlags.nightNapEndMin);
      return;
    }
    Settings.saveNightNapWindow(ctx, s, e);
    this.msg = `午睡时段 ${NightWindow.label(AppFlags.nightNapStartMin, AppFlags.nightNapEndMin)}`;
  }

  // ---------- #245 多睡眠时段 / 个人判断状态 / 清空重学 ----------

  private refreshNightPersonalUi(): void {
    if (!AppFlags.nightPersonalModel) {
      this.nightPersonalStatus = '个人判断已关闭，当前用默认规则';
      return;
    }
    const yes: number = AppFlags.nightSnoreYes;
    const no: number = AppFlags.nightSnoreNo;
    if (Settings.nightPersonalActive()) {
      this.nightPersonalStatus = `鼾声：已启用 · 鼾声门槛 ${Settings.effectiveSnoreVeto().toFixed(2)}（规则阈值校准版）`;
      return;
    }
    if (yes >= 20 && no >= 10 && !AppFlags.nightPersonalReady) {
      this.nightPersonalStatus = `已清空重学 · 保留 是 ${yes} / 不是 ${no}，等下一次新反馈后从头再学`;
      return;
    }
    this.nightPersonalStatus = `还在学 · 判断“是”${yes}/20 · “不是”${no}/10`;
  }

  private resetNightPersonalConfirm(): void {
    promptAction.showDialog({
      title: '清空重学',
      message: '会忘掉已经学到的分辨方法，从头再学。你点过的‘是 / 不是’还在，录音不受影响。',
      buttons: [
        { text: '取消', color: '#66736F' },
        { text: '清空重学', color: '#B42318' },
      ],
    }).then((res: promptAction.ShowDialogSuccessResponse) => {
      if (res.index === 1) {
        const ctx = getContext() as common.UIAbilityContext;
        Settings.resetNightPersonal(ctx);
        this.refreshNightPersonalUi();
        this.msg = '已清空重学：个人判断回到默认门槛';
      }
    });
  }

  private halfHours(): number[] {
    const a: number[] = [];
    for (let i = 0; i < 48; i++) {
      a.push(i * 30);
    }
    return a;
  }

  private saveNightCustom(next: NightCustomWindow[]): void {
    const ctx = getContext() as common.UIAbilityContext;
    this.nightCustom = NightSchedule.sanitize(next);
    Settings.saveNightCustomWindows(ctx, this.nightCustom);
    this.nightCustomRev++;
  }

  private addNightCustom(): void {
    if (this.nightCustom.length >= NightSchedule.MAX_CUSTOM) {
      this.msg = `最多 ${NightSchedule.MAX_CUSTOM} 段自定义时段`;
      return;
    }
    const w: NightCustomWindow = NightSchedule.make(this.nightCustom.length + 1, Date.now());
    const next: NightCustomWindow[] = this.nightCustom.slice();
    next.push(w);
    this.saveNightCustom(next);
    this.nightCustomOpen = w.id;
    this.nightCustomNameDraft = w.name;
    this.msg = `已加一段：${w.name}（${NightSchedule.label(w)}）`;
  }

  private toggleNightCustom(id: string, on: boolean): void {
    const next: NightCustomWindow[] = this.nightCustom.map((w: NightCustomWindow): NightCustomWindow => {
      return {
        id: w.id, name: w.name, enabled: w.id === id ? on : w.enabled,
        startMinute: w.startMinute, endMinute: w.endMinute,
      };
    });
    this.saveNightCustom(next);
    this.msg = on ? '已开启这一段睡眠时段' : '已关闭这一段睡眠时段';
  }

  private renameNightCustom(id: string, name: string): void {
    const next: NightCustomWindow[] = this.nightCustom.map((w: NightCustomWindow): NightCustomWindow => {
      return {
        id: w.id, name: w.id === id ? name : w.name, enabled: w.enabled,
        startMinute: w.startMinute, endMinute: w.endMinute,
      };
    });
    this.nightCustom = next;
  }

  private setNightCustomTime(id: string, isStart: boolean, minute: number): void {
    const next: NightCustomWindow[] = this.nightCustom.map((w: NightCustomWindow): NightCustomWindow => {
      if (w.id !== id) {
        return w;
      }
      return {
        id: w.id, name: w.name, enabled: w.enabled,
        startMinute: isStart ? minute : w.startMinute,
        endMinute: isStart ? w.endMinute : minute,
      };
    });
    this.saveNightCustom(next);
    const cur: NightCustomWindow | undefined = this.nightCustom.find((w: NightCustomWindow): boolean => w.id === id);
    if (cur !== undefined) {
      this.msg = `${cur.name}：${NightSchedule.label(cur)}`;
    }
  }

  private removeNightCustom(id: string): void {
    const next: NightCustomWindow[] = this.nightCustom.filter((w: NightCustomWindow): boolean => w.id !== id);
    this.saveNightCustom(next);
    if (this.nightCustomOpen === id) {
      this.nightCustomOpen = '';
    }
    this.msg = '已删掉这一段';
  }

  private nightConflictNames(): string[] {
    return NightSchedule.conflicts(this.nightCustom, AppFlags.nightStartMin, AppFlags.nightEndMin,
      AppFlags.nightNap, AppFlags.nightNapStartMin, AppFlags.nightNapEndMin);
  }


  // ===================== #242 整理技能：列表 / 详情 / 试跑 / 编辑 =====================
  private refreshSkillList(): void {
    const ctx = getContext() as common.UIAbilityContext;
    this.skillList = Skills.list(ctx);
    this.skillsOn = Skills.states(ctx);
    this.skillLine = Skills.summaryLine(ctx);
  }

  private parseHmText(text: string): number {
    const m: RegExpMatchArray | null = text.trim().match(/^(\d{1,2})[:：](\d{2})$/);
    if (m === null) {
      return -1;
    }
    const h: number = Number.parseInt(m[1], 10);
    const mm: number = Number.parseInt(m[2], 10);
    if (h < 0 || h > 23 || mm < 0 || mm > 59) {
      return -1;
    }
    return h * 60 + mm;
  }

  private scrollSubTop(): void {
    setTimeout(() => {
      try {
        this.subScroller.scrollEdge(Edge.Top);
      } catch (e) {
      }
    }, 16);
  }

  private openSkillDetail(id: string): void {
    const ctx = getContext() as common.UIAbilityContext;
    const d: SkillDef | undefined = Skills.byId(ctx, id);
    if (d === undefined) {
      this.skillListMsg = '没找到这个技能';
      return;
    }
    this.skillDetailId = id;
    this.skillDetailName = d.name;
    this.skillDetail = d;
    this.skillPromptView = Skills.prompt(ctx, id);
    this.skillPromptOpen = false;
    this.skillPromptText = this.skillPromptView;
    this.skillTimeText = Skills.hm(d.triggerMinutes);
    const w: SkillPushWindow | null = Skills.pushWindowOf(ctx, id);
    this.skillPushStartText = w !== null ? Skills.hm(w.start) : '00:00';
    this.skillPushEndText = w !== null ? Skills.hm(w.end) : '08:00';
    this.skillTryOffset = 0;
    this.skillTryMsg = '';
    this.skillTryCards = [];
    this.skillListMsg = '';
    this.scrollSubTop();
  }

  private openBasicSkill(key: string): void {
    this.basicSkillId = key;
    this.basicSkillName = key === 'review' ? '每日回顾' : (key === 'ask' ? '问问' : '时间线整理');
    this.basicPromptOpen = false;
    this.basicMsg = '';
    const ctx = getContext() as common.UIAbilityContext;
    this.basicPromptView = Prompts.text(ctx, this.basicPromptId());
    this.basicPromptText = this.basicPromptView;
    this.scrollSubTop();
  }

  private closeBasicSkill(): void {
    this.basicSkillId = '';
    this.basicSkillName = '';
    this.basicPromptOpen = false;
    this.basicMsg = '';
  }

  private basicPromptId(): string {
    if (this.basicSkillId === 'review') { return 'review'; }
    if (this.basicSkillId === 'ask') { return 'ask'; }
    return 'digest';
  }

  private basicPromptTitle(): string {
    if (this.basicSkillId === 'review') { return '回顾要求（提示词）'; }
    if (this.basicSkillId === 'ask') { return '问问要求（提示词）'; }
    return '整理要求（提示词）';
  }

  private basicSavePrompt(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const err: string = Prompts.save(ctx, this.basicPromptId(), this.basicPromptText);
    if (err !== '') {
      this.basicMsg = `保存失败：${err}`;
      return;
    }
    this.basicPromptView = Prompts.text(ctx, this.basicPromptId());
    this.basicPromptText = this.basicPromptView;
    this.basicMsg = '提示词已保存，下一次运行生效';
  }

  private basicResetPrompt(): void {
    const ctx = getContext() as common.UIAbilityContext;
    Prompts.reset(ctx, this.basicPromptId());
    this.basicPromptView = Prompts.text(ctx, this.basicPromptId());
    this.basicPromptText = this.basicPromptView;
    this.basicMsg = '已恢复默认提示词';
  }

  private reloadSkillDetail(): void {
    if (this.skillDetailId === '') {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const d: SkillDef | undefined = Skills.byId(ctx, this.skillDetailId);
    if (d === undefined) {
      this.closeSkillDetail();
      return;
    }
    this.skillDetail = d;
    this.skillDetailName = d.name;
    this.skillPromptView = Skills.prompt(ctx, this.skillDetailId);
    this.refreshSkillList();
  }

  private closeSkillDetail(): void {
    this.skillDetailId = '';
    this.skillDetail = undefined;
    this.skillPromptOpen = false;
    this.skillTryCards = [];
    this.skillTryMsg = '';
    this.skillListMsg = '';
    this.refreshSkillList();
  }

  private subBackSkill(): boolean {
    if (this.page !== 'skills' && !(this.page === 'push' && this.psTimingDetail !== '')) {
      return false;
    }
    if (this.page === 'push') {
      this.psTimingDetail = '';
      this.psGapOpen = false;
      return true;
    }
    if (this.skillEditOpen) {
      this.skillEditOpen = false;
      this.skMsg = '';
      return true;
    }
    if (this.basicSkillId !== '') {
      this.closeBasicSkill();
      return true;
    }
    if (this.skillDetailId !== '') {
      this.closeSkillDetail();
      return true;
    }
    return false;
  }

  private skillSetEnable(id: string, on: boolean): void {
    const ctx = getContext() as common.UIAbilityContext;
    Skills.setEnabled(ctx, id, on);
    const d: SkillDef | undefined = Skills.byId(ctx, id);
    this.skillListMsg = `${on ? '已开启' : '已关闭'}「${d !== undefined ? d.name : id}」`;
    this.refreshSkillList();
    if (this.skillDetailId !== '') {
      this.reloadSkillDetail();
    }
  }

  private skillSaveSchedule(): void {
    const d: SkillDef | undefined = this.skillDetail;
    if (d === undefined) {
      return;
    }
    const m: number = this.parseHmText(this.skillTimeText);
    if (m < 0) {
      this.skillListMsg = '时间格式请写 HH:mm，例如 21:00';
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    Skills.setSchedule(ctx, d.id, m, d.weekdays);
    this.skillListMsg = `已改为 ${Skills.hm(m)}`;
    this.reloadSkillDetail();
  }

  private skillToggleWeekday(wd: number): void {
    const d: SkillDef | undefined = this.skillDetail;
    if (d === undefined) {
      return;
    }
    const next: number[] = [];
    let found: boolean = false;
    for (let i = 0; i < d.weekdays.length; i++) {
      if (d.weekdays[i] === wd) {
        found = true;
      } else {
        next.push(d.weekdays[i]);
      }
    }
    if (!found) {
      next.push(wd);
    }
    next.sort((a: number, b: number) => a - b);
    const ctx = getContext() as common.UIAbilityContext;
    Skills.setSchedule(ctx, d.id, d.triggerMinutes, next);
    this.reloadSkillDetail();
  }

  private skillTogglePush(on: boolean): void {
    const d: SkillDef | undefined = this.skillDetail;
    if (d === undefined) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    Skills.setPush(ctx, d.id, on);
    SkillEngine.dispatchPhone(ctx).catch((e: Error) => {});
    this.skillListMsg = on ? '已开启新卡片推送' : '已关闭新卡片推送';
    this.reloadSkillDetail();
  }

  private skillSavePushWindow(): void {
    const d: SkillDef | undefined = this.skillDetail;
    if (d === undefined) {
      return;
    }
    const a: number = this.parseHmText(this.skillPushStartText);
    const b: number = this.parseHmText(this.skillPushEndText);
    if (a < 0 || b < 0) {
      this.skillListMsg = '推送时段请写 HH:mm，例如 00:00 到 08:00';
      return;
    }
    if (a === b) {
      this.skillListMsg = '推送时段起止不能相同';
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    Skills.setPushWindow(ctx, d.id, { start: a, end: b });
    SkillEngine.dispatchPhone(ctx).catch((e: Error) => {});
    this.skillListMsg = `推送时段 ${Skills.windowLabel({ start: a, end: b })}`;
    this.reloadSkillDetail();
  }

  private skillClearPushWindow(): void {
    const d: SkillDef | undefined = this.skillDetail;
    if (d === undefined) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    Skills.setPushWindow(ctx, d.id, null);
    SkillEngine.dispatchPhone(ctx).catch((e: Error) => {});
    this.skillListMsg = '推送时段已恢复全天';
    this.reloadSkillDetail();
  }

  private skillPickPreset(presetId: string): void {
    const d: SkillDef | undefined = this.skillDetail;
    if (d === undefined) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    Skills.setPreset(ctx, d.id, presetId);
    this.skillListMsg = presetId === '' ? '已改为跟随整理模型' : '已指定这个技能用的模型';
    this.reloadSkillDetail();
  }

  private skillSavePrompt(): void {
    const d: SkillDef | undefined = this.skillDetail;
    if (d === undefined) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const ok: boolean = Skills.savePrompt(ctx, d.id, this.skillPromptText);
    this.skillListMsg = ok ? '提示词已保存' : '提示词保存失败（请检查文件权限）';
    this.skillPromptOpen = false;
    this.reloadSkillDetail();
  }

  private skillResetPrompt(): void {
    const d: SkillDef | undefined = this.skillDetail;
    if (d === undefined) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    Skills.resetPrompt(ctx, d.id);
    this.reloadSkillDetail();
    this.skillPromptText = this.skillPromptView;
    this.skillListMsg = '已恢复默认提示词';
  }

  private async skillTryRun(make: boolean): Promise<void> {
    const d: SkillDef | undefined = this.skillDetail;
    if (d === undefined || this.skillTryBusy) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const date: string = Skills.shiftDate(MemoryStore.today(), -this.skillTryOffset);
    this.skillTryBusy = true;
    this.skillTryCards = [];
    this.skillTryMsg = make ? '正在生成并保存为卡片…' : '正在试跑（不保存）…';
    try {
      const r = await SkillEngine.run(ctx, d.id, date, make ? 'manual' : 'trial', false);
      if (r.kind === 'failed') {
        this.skillTryMsg = `失败：${r.reason}`;
      } else if (r.kind === 'nothing') {
        this.skillTryMsg = r.reason !== '' ? r.reason : '没有出卡';
      } else {
        this.skillTryCards = r.cards;
        this.skillTryMsg = make
          ? `已生成 ${r.cards.length} 张卡片并放进 ${date} 的记忆`
          : `试跑成功：会出 ${r.cards.length} 张卡片（未保存）`;
      }
      if (make) {
        this.reloadSkillDetail();
      }
    } catch (e) {
      this.skillTryMsg = `失败：${(e as Error).message}`;
    }
    this.skillTryBusy = false;
  }

  private skillCopyMine(): void {
    const d: SkillDef | undefined = this.skillDetail;
    if (d === undefined) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const nid: string = Skills.copyAsMine(ctx, d.id);
    if (nid === '') {
      this.skillListMsg = '复制失败';
      return;
    }
    this.openSkillDetail(nid);
    this.skillListMsg = '已复制为我的版本，可以改字段/提示词/时间，官方原版不动';
  }

  private startSkillEdit(id: string, isNew: boolean): void {
    const ctx = getContext() as common.UIAbilityContext;
    let d: SkillDef;
    if (isNew) {
      d = blankSkill();
    } else {
      const got: SkillDef | undefined = Skills.byId(ctx, id);
      if (got === undefined || got.origin !== 'Mine') {
        this.skillListMsg = '只能编辑我的版本';
        return;
      }
      d = got;
    }
    this.skillIsNew = isNew;
    this.skId = d.id;
    this.skName = d.name;
    this.skSummary = d.summary;
    this.skIcon = d.icon;
    this.skTrigger = d.triggerType;
    this.skRange = d.range;
    this.skSpeakers = d.speakers;
    this.skIncludeLines = d.includeLines;
    this.skMaxCards = d.maxCardsPerDay;
    this.skPush = d.push;
    this.skFields = d.fields.slice();
    this.skPrompt = isNew ? BLANK_PROMPT : Skills.prompt(ctx, d.id);
    this.skMinGap = d.minGapMinutes > 0 ? d.minGapMinutes : 60;
    this.skGate = d.gate;
    this.skillTimeText = Skills.hm(d.triggerMinutes);
    this.skMsg = '';
    this.skDraftWish = '';
    this.skDrafting = false;
    this.skDraftNote = '';
    this.skDraftTurns = [];
    this.skDraftOptions = [];
    this.skillEditOpen = true;
    this.scrollSubTop();
  }

  /** #243 智能生成：发送一句描述/回答；模型追问则追加气泡与可点选项，信息够则回填下面各项。 */
  private async sendDraft(answer: string): Promise<void> {
    const text: string = answer.trim();
    if (this.skDrafting || text === '') {
      return;
    }
    const turns: DraftTurn[] = this.skDraftTurns.slice();
    turns.push({ fromUser: true, text: text });
    this.skDraftTurns = turns;
    this.skDraftWish = '';
    this.skDraftOptions = [];
    this.skDrafting = true;
    this.skDraftNote = '';
    const ctx = getContext() as common.UIAbilityContext;
    try {
      const step: DraftStep = await SkillDrafter.draft(ctx, turns);
      if (step.kind === 'ask') {
        const nextTurns: DraftTurn[] = this.skDraftTurns.slice();
        nextTurns.push({ fromUser: false, text: step.question });
        this.skDraftTurns = nextTurns;
        this.skDraftOptions = step.options.slice();
      } else if (step.draft !== null) {
        const draft: SkillDraft = step.draft;
        const g: SkillDef = draft.skill;
        this.skName = g.name;
        this.skSummary = g.summary;
        this.skIcon = g.icon;
        this.skTrigger = g.triggerType;
        this.skRange = g.range;
        this.skSpeakers = g.speakers;
        this.skIncludeLines = g.includeLines;
        this.skMaxCards = g.maxCardsPerDay;
        this.skPush = g.push;
        this.skMinGap = g.minGapMinutes;
        this.skGate = g.gate;
        this.skillTimeText = Skills.hm(g.triggerMinutes);
        this.skPrompt = draft.prompt;
        this.skFields = g.fields.slice();
        this.skDraftNote = '已按你说的填好下面各项，看一眼、改一改再点“创建”。还想调整，直接接着说。';
      }
    } catch (e) {
      // 失败：撤回最后一条用户气泡，把输入内容还回输入框，提示原因（对齐原版 SkillEditor.send onFailure）。
      const back: DraftTurn[] = this.skDraftTurns.slice();
      if (back.length > 0 && back[back.length - 1].fromUser) {
        back.pop();
      }
      this.skDraftTurns = back;
      this.skDraftWish = text;
      const msg: string = (e as Error).message !== undefined ? (e as Error).message : '';
      this.skDraftNote = msg !== '' ? msg : '没生成成功，换个说法再试一次';
    }
    this.skDrafting = false;
  }

  private skFieldUpdate(i: number, label: string, hint: string, required: boolean): void {
    const arr: SkillFieldDef[] = this.skFields.slice();
    if (i < 0 || i >= arr.length) {
      return;
    }
    const f: SkillFieldDef = arr[i];
    arr[i] = { key: f.key, label: label, type: f.type, hint: hint, required: required };
    this.skFields = arr;
  }

  private skFieldCycleType(i: number): void {
    const arr: SkillFieldDef[] = this.skFields.slice();
    if (i < 0 || i >= arr.length) {
      return;
    }
    const f: SkillFieldDef = arr[i];
    let idx: number = 0;
    for (let k = 0; k < FIELD_TYPES.length; k++) {
      if (FIELD_TYPES[k] === f.type) {
        idx = k;
      }
    }
    const nextType: string = FIELD_TYPES[(idx + 1) % FIELD_TYPES.length];
    arr[i] = { key: f.key, label: f.label, type: nextType, hint: f.hint, required: f.required };
    this.skFields = arr;
  }

  private skFieldAdd(): void {
    const arr: SkillFieldDef[] = this.skFields.slice();
    arr.push({ key: `f_${Date.now().toString(36)}`, label: '', type: 'Text', hint: '', required: false });
    this.skFields = arr;
  }

  private skFieldDelete(i: number): void {
    const arr: SkillFieldDef[] = this.skFields.slice();
    if (i >= 0 && i < arr.length) {
      arr.splice(i, 1);
      this.skFields = arr;
    }
  }

  private skFieldMove(i: number, dir: number): void {
    const j: number = i + dir;
    if (i < 0 || i >= this.skFields.length || j < 0 || j >= this.skFields.length) {
      return;
    }
    const arr: SkillFieldDef[] = this.skFields.slice();
    const tmp: SkillFieldDef = arr[i];
    arr[i] = arr[j];
    arr[j] = tmp;
    this.skFields = arr;
  }

  private saveSkillMine(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const d: SkillDef = blankSkill();
    d.id = this.skId;
    d.name = this.skName;
    d.summary = this.skSummary;
    d.icon = this.skIcon;
    d.origin = 'Mine';
    d.enabled = true;
    d.triggerType = this.skTrigger;
    d.triggerMinutes = this.parseHmText(this.skillTimeText) >= 0 ? this.parseHmText(this.skillTimeText) : 21 * 60;
    d.weekdays = [];
    d.range = this.skRange;
    d.speakers = this.skSpeakers;
    d.includeLines = this.skSpeakers === 'MeOnly' ? true : this.skIncludeLines;
    d.fields = this.skFields.slice();
    d.maxCardsPerDay = this.skMaxCards;
    d.push = this.skPush;
    d.presetId = '';
    d.minGapMinutes = this.skMinGap;
    d.gate = this.skGate;
    const old: SkillDef | undefined = Skills.byId(ctx, d.id);
    if (old !== undefined) {
      d.triggerMinutes = old.triggerMinutes;
      d.weekdays = old.weekdays.slice();
      d.enabled = old.enabled;
      d.sourceId = old.sourceId;
      d.sourceVersion = old.sourceVersion;
      d.gate = old.gate;
      d.minGapMinutes = old.minGapMinutes;
      d.order = old.order;
    }
    let pr: string = this.skPrompt;
    if (pr.indexOf('______') >= 0) {
      const topic: string = this.skSummary.trim() !== '' ? this.skSummary.trim() : this.skName.trim();
      pr = `从这天的记录里找出和「${topic}」相关的内容，整理成一张卡。\n只写有原话依据的内容；没有相关内容就不出卡。`;
    }
    const err: string = Skills.saveMine(ctx, d, pr);
    if (err !== '') {
      this.skMsg = err;
      return;
    }
    this.skillEditOpen = false;
    this.skMsg = '';
    this.scrollSubTop();
    this.openSkillDetail(d.id);
    this.skillListMsg = this.skillIsNew ? `已新建技能「${d.name}」` : `已保存「${d.name}」`;
  }

  private confirmDeleteMine(): void {
    const d: SkillDef | undefined = this.skillDetail;
    if (d === undefined || d.origin !== 'Mine') {
      return;
    }
    promptAction.showDialog({
      title: '删除我的技能？',
      message: `「${d.name}」删除后不再生成新卡片；已经生成的卡片会保留。`,
      buttons: [
        { text: '取消', color: '#666666' },
        { text: '删除', color: '#c0392b' },
      ],
    }).then((res: promptAction.ShowDialogSuccessResponse) => {
      if (res.index !== 1) {
        return;
      }
      const ctx = getContext() as common.UIAbilityContext;
      Skills.deleteMine(ctx, d.id);
      this.skillListMsg = `已删除「${d.name}」`;
      this.closeSkillDetail();
    });
  }

  private skillValText(v: SkillValue | undefined): string {
    if (v === undefined || v === null) {
      return '';
    }
    if (v.text !== undefined) {
      return v.text;
    }
    if (v.items !== undefined) {
      return v.items.join('\n');
    }
    if (v.sections !== undefined) {
      return v.sections.join('\n');
    }
    if (v.quotes !== undefined) {
      const out: string[] = [];
      for (let i = 0; i < v.quotes.length; i++) {
        out.push(`${v.quotes[i].speaker !== '' ? v.quotes[i].speaker + '：' : ''}${v.quotes[i].text}`);
      }
      return out.join('\n');
    }
    if (v.number !== undefined) {
      return `${v.number}${v.unit !== undefined ? v.unit : ''}`;
    }
    if (v.rating !== undefined) {
      return `${v.rating} 星`;
    }
    return '';
  }

  /** #241 整理技能开关：写偏好并刷新首页摘要。 */
  private toggleSkill(idx: number, on: boolean): void {
    if (idx < 0 || idx >= BUILTIN_SKILLS.length) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const def: BuiltinSkillDef = BUILTIN_SKILLS[idx];
    const next: boolean[] = this.skillsOn.slice();
    next[idx] = on;
    this.skillsOn = next;
    Skills.setEnabled(ctx, def.id, on);
    // 立即用刚改的状态算摘要，避免偏好异步落盘期间回读出旧值。
    this.skillLine = Skills.summaryOf(next);
    this.msg = on ? `已开启「${def.name}」` : `已关闭「${def.name}」`;
  }

  private pickPauseMin(min: number): void {
    const ctx = getContext() as common.UIAbilityContext;
    Settings.savePauseMin(ctx, min);
    this.pauseMin = AppFlags.pauseMin;
    this.msg = `桌面卡片/快捷暂停默认 ${this.pauseMin} 分钟后自动恢复`;
  }

  private confirmDeleteRecent(minutes: number): void {
    const ctx = getContext() as common.UIAbilityContext;
    const now: number = Date.now();
    const from: number = Privacy.recentStart(minutes, now);
    const pv: PrivacyPreview = Privacy.previewRange(ctx, from, now);
    if (pv.lines === 0) {
      this.privacyMsg = `最近 ${minutes} 分钟里没有可删的原话（这一段没有录音段）。`;
      promptAction.showToast({ message: `最近 ${minutes} 分钟没有要删的` });
      return;
    }
    promptAction.showDialog({
      title: `删除最近 ${minutes} 分钟？`,
      message: `将删掉 ${pv.lines} 条原话、${durText(pv.audioMs)} 录音` +
        (pv.events > 0 ? `，连带 ${pv.events} 件事` : '') +
        (pv.items > 0 ? `和 ${pv.items} 条提取` : '') +
        '。删除事件、原话和录音；已确认寻物记录、回顾和问问历史保留。删除后无法恢复。\n' +
        '已推到坚果云或邮箱的旧文档、旧备份不自动删，需要的话自己去删。',
      buttons: [
        { text: '取消', color: '#666666' },
        { text: '彻底删除', color: '#c62828' },
      ],
    }).then((res: promptAction.ShowDialogSuccessResponse) => {
      if (res.index === 1) {
        const r: PrivacyResult = Privacy.deleteRecent(ctx, minutes);
        this.itemCount = MemoryStore.loadItems(ctx).length;
        this.activeCount = MemoryStore.listTodos(ctx, false).length;
        this.privacyMsg = `已删最近 ${minutes} 分钟：原话 ${r.lines} 条 · 录音 ${r.parts} 段 · 事件 ${r.events} 件 · 提取 ${r.items} 条` +
          (r.marks > 0 ? ` · 标记 ${r.marks} 个` : '') + (r.stars > 0 ? ` · 重点 ${r.stars} 处` : '');
        promptAction.showToast({ message: this.privacyMsg });
      }
    });
  }

  private saveRules(): void {
    const ctx = getContext() as common.UIAbilityContext;
    if (Digest.saveUserRules(ctx, this.rules)) {
      this.rules = Digest.userRules;
      this.rulesNote = '已保存，下一轮整理开始生效';
    } else {
      this.rulesNote = '没保存成功，再试一次';
    }
  }

  /** 对齐原版 rulesLabel：有内容显示「N 条」，空显示「未设置」。 */
  private rulesSummary(): string {
    const lines: string[] = this.rules.split('\n');
    let n: number = 0;
    for (let i = 0; i < lines.length; i++) {
      if (lines[i].trim() !== '') {
        n++;
      }
    }
    return n === 0 ? '未设置' : `${n} 条`;
  }

  private addRuleExample(ex: string): void {
    const cur: string = this.rules.trimEnd();
    this.rules = (cur === '' ? ex : `${cur}\n${ex}`).substring(0, 500);
    this.rulesNote = '';
  }

  /** 表单 → 配置。端口填错不报错，回落 465（QQ/163/Gmail 都用得上） */
  private mailCfgFromForm(): MailCfg {
    const p: number = Number.parseInt(this.mailPort);
    const cfg: MailCfg = {
      enabled: this.mailEnabled,
      host: this.mailHost.trim(),
      port: isNaN(p) || p <= 0 ? 465 : p,
      account: this.mailAccount.trim(),
      password: this.mailPassword,
      to: this.mailTo.trim(),
      attach: true,
    };
    return cfg;
  }

  private saveMail(silent: boolean): boolean {
    const ctx = getContext() as common.UIAbilityContext;
    const cfg: MailCfg = this.mailCfgFromForm();
    const ok: boolean = MailPush.save(ctx, cfg);
    if (!ok) {
      this.mailMsg = '保存失败，请再试一次';
      return false;
    }
    if (!silent) {
      const miss: string = cfg.enabled ? mailMissing(cfg) : '';
      this.mailMsg = miss !== '' ? `已保存，但还不能发：${miss}`
        : (cfg.enabled ? '已保存，下次推送会同时发到邮箱' : '已保存（邮件通道未开启，不会发信）');
    }
    return true;
  }

  /**
   * 测试发送前先静默保存 —— 否则用户填完就点测试，测的是上一次保存的配置，
   * 改错了也看不出来。没填授权码时只验连通（Smtp.probeSmtp 返回 code 220）。
   */
  private async testMail(): Promise<void> {
    const ctx = getContext() as common.UIAbilityContext;
    if (!this.saveMail(true)) {
      return;
    }
    this.mailBusy = true;
    this.mailMsg = this.mailPassword === '' ? '正在连服务器…' : '正在发送测试邮件…';
    try {
      const r: MailResult = await MailPush.sendTest(ctx);
      if (r.ok && r.code === 220) {
        this.mailMsg = `已连上 ${this.mailHost}:${this.mailPort}，EHLO 正常（还没填授权码，所以没登录）。填上授权码再点一次就真发一封。`;
      } else if (r.ok) {
        this.mailMsg = `测试邮件已发出，去 ${this.mailTo} 看看收件箱（也可能在垃圾箱）。`;
      } else {
        this.mailMsg = r.err;
      }
    } catch (e) {
      this.mailMsg = `测试失败：${(e as Error).message}`;
    }
    this.mailBusy = false;
  }

  /** 推送渠道二选一：渠道是选其一，不是两边都推（对齐原版）。 */
  private setPushChannel(ch: string): void {
    const ctx = getContext() as common.UIAbilityContext;
    Settings.savePushChannel(ctx, ch);
    this.pushChannel = AppFlags.pushChannel;
    if (this.pushChannel === 'mail') {
      const miss: string = MailPush.load(ctx).enabled ? mailMissing(MailPush.load(ctx)) : '邮件推送还没开启';
      this.msg = miss !== '' ? `推送渠道：邮件（还不能发：${miss}）` : '推送渠道：邮件';
    } else {
      this.msg = `推送渠道：坚果云${Nutstore.load(ctx) ? '' : '（坚果云还没配置）'}`;
    }
  }

  /** 保留份数：1～30，落盘后下一轮备份按新数滚动。 */
  private setBackupKeep(n: number): void {
    const ctx = getContext() as common.UIAbilityContext;
    Settings.saveBackupKeep(ctx, n);
    this.backupKeep = AppFlags.backupKeep;
    this.msg = `已设历史版本保留 ${this.backupKeep} 份（每天一次＝滚动 ${this.backupKeep} 天）`;
  }

  /** 把落盘的 PushSub 灌进页面状态（老版本缺字段时由 loadSub 补默认）。 */
  private applyPushSub(sub: PushSub): void {
    this.psDailyReview = sub.dailyReview;
    this.psWeeklyReview = sub.weeklyReview;
    this.psSkillCards = sub.skillCards;
    this.psReminders = sub.reminders;
    this.psRecTimeline = sub.records.indexOf('timeline') >= 0;
    this.psRecTodos = sub.records.indexOf('todos') >= 0;
    this.psRecIdeas = sub.records.indexOf('ideas') >= 0;
    this.psRecDecisions = sub.records.indexOf('decisions') >= 0;
    this.psRecStarred = sub.records.indexOf('starred') >= 0;
    this.psLines = sub.lines;
    this.psTopics = sub.topics;
    this.psThings = sub.things;
    this.psScreenTime = sub.screenTime;
    this.psSleep = sub.sleep;
    this.psExcludeMedia = sub.excludeMedia;
    this.psRangeDays = sub.rangeDays;
    this.psLayout = sub.layout;
    this.psRecordsTiming = PushDaily.normalizeTiming(sub.recordsTiming, PushDaily.timingChange(30), true);
    this.psLinesTiming = PushDaily.normalizeTiming(sub.linesTiming, PushDaily.timingChange(30), true);
    this.psTopicsTiming = PushDaily.normalizeTiming(sub.topicsTiming, PushDaily.timingChange(30), false);
    this.psThingsTiming = PushDaily.normalizeTiming(sub.thingsTiming, PushDaily.timingChange(30), false);
    this.psSleepAt = sub.sleepAt !== undefined && sub.sleepAt !== null ? sub.sleepAt : -1;
  }

  private currentPushSub(): PushSub {
    const recs: string[] = [];
    if (this.psRecTimeline) { recs.push('timeline'); }
    if (this.psRecTodos) { recs.push('todos'); }
    if (this.psRecIdeas) { recs.push('ideas'); }
    if (this.psRecDecisions) { recs.push('decisions'); }
    if (this.psRecStarred) { recs.push('starred'); }
    return {
      footprint: this.fpPush, footprintAt: this.fpAt,
      dailyReview: this.psDailyReview, weeklyReview: this.psWeeklyReview, skillCards: this.psSkillCards,
      reminders: this.psReminders, records: recs, lines: this.psLines, topics: this.psTopics,
      things: this.psThings, screenTime: this.psScreenTime, sleep: this.psSleep,
      excludeMedia: this.psExcludeMedia, rangeDays: this.psRangeDays, layout: this.psLayout,
      recordsTiming: this.psRecordsTiming, linesTiming: this.psLinesTiming,
      topicsTiming: this.psTopicsTiming, thingsTiming: this.psThingsTiming,
      sleepAt: this.psSleepAt, screenTimeAt: 22 * 60,
    };
  }

  /** 推什么任一开关改动即落盘，并唤醒调度重算。 */
  private persistPushSub(note: string = '已保存，下一次推送按新的选择执行'): void {
    const ctx = getContext() as common.UIAbilityContext;
    PushDaily.saveSub(ctx, this.currentPushSub());
    this.psMsg = note;
    Sched.beat(ctx, true);
  }

  private setPushFlag(key: string, on: boolean): void {
    if (key === 'dailyReview') { this.psDailyReview = on; }
    else if (key === 'weeklyReview') { this.psWeeklyReview = on; }
    else if (key === 'skillCards') { this.psSkillCards = on; }
    else if (key === 'reminders') { this.psReminders = on; }
    else if (key === 'topics') { this.psTopics = on; }
    else if (key === 'things') { this.psThings = on; }
    else if (key === 'sleep') { this.psSleep = on; }
    else if (key === 'excludeMedia') { this.psExcludeMedia = on; }
    this.persistPushSub();
  }

  private toggleRec(key: string, on: boolean): void {
    if (key === 'timeline') { this.psRecTimeline = on; }
    else if (key === 'todos') { this.psRecTodos = on; }
    else if (key === 'ideas') { this.psRecIdeas = on; }
    else if (key === 'decisions') { this.psRecDecisions = on; }
    else if (key === 'starred') { this.psRecStarred = on; }
    this.persistPushSub();
  }

  private toggleAllRecs(on: boolean): void {
    this.psRecTimeline = on;
    this.psRecTodos = on;
    this.psRecIdeas = on;
    this.psRecDecisions = on;
    this.psRecStarred = on;
    this.persistPushSub(on ? '已选：整理结果五类都推' : '已关闭整理结果');
  }

  private recordCount(): number {
    let n: number = 0;
    if (this.psRecTimeline) { n++; }
    if (this.psRecTodos) { n++; }
    if (this.psRecIdeas) { n++; }
    if (this.psRecDecisions) { n++; }
    if (this.psRecStarred) { n++; }
    return n;
  }

  private recordsHint(): string {
    const n: number = this.recordCount();
    if (n === 5) { return '全选 5 类'; }
    if (n === 0) { return '未选择'; }
    return `已选 ${n} 类`;
  }

  private setPsLines(mode: string): void {
    this.psLines = mode;
    this.persistPushSub(mode === 'off' ? '已保存：不推原话' : '已保存：原话推送方式已更新');
  }

  private setPsRange(days: number): void {
    this.psRangeDays = days;
    this.persistPushSub();
  }

  private setPsLayout(layout: string): void {
    this.psLayout = layout;
    this.persistPushSub(layout === 'day' ? '已保存：一天一个文件' : '已保存：按内容分文件');
  }

  // ---- #277 什么时候推（对齐原版 PushTiming：有变化就推 / 每天定时推当天 / 每天一次推前一天 / 只手动推） ----
  private timingOf(key: string): PushTiming {
    if (key === 'lines') { return this.psLinesTiming; }
    if (key === 'topics') { return this.psTopicsTiming; }
    if (key === 'things') { return this.psThingsTiming; }
    return this.psRecordsTiming;
  }

  private setTiming(key: string, t: PushTiming, note: string = '已保存：什么时候推已更新'): void {
    const clean: PushTiming = PushDaily.normalizeTiming(t,
      PushDaily.timingChange(30), key !== 'topics' && key !== 'things');
    if (key === 'lines') { this.psLinesTiming = clean; }
    else if (key === 'topics') { this.psTopicsTiming = clean; }
    else if (key === 'things') { this.psThingsTiming = clean; }
    else { this.psRecordsTiming = clean; }
    this.persistPushSub(note);
  }

  private setTimingType(key: string, type: string): void {
    this.psGapOpen = false;
    const cur: PushTiming = this.timingOf(key);
    if (type === 'change') {
      this.setTiming(key, PushDaily.timingChange(cur.gap >= 5 ? cur.gap : 30));
    } else if (type === 'today') {
      const times: number[] = cur.times !== undefined && cur.times.length > 0 ? cur.times : [22 * 60];
      this.setTiming(key, PushDaily.timingToday(times, cur.weekdays));
    } else if (type === 'yesterday') {
      this.setTiming(key, PushDaily.timingYesterday(cur.at >= 0 ? cur.at : 8 * 60));
    } else {
      this.setTiming(key, PushDaily.timingManual());
    }
  }

  private setTimingGap(key: string, gap: number): void {
    const cur: PushTiming = this.timingOf(key);
    this.setTiming(key, PushDaily.timingChange(gap), `已保存：两次之间至少隔${this.gapLabel(gap)}`);
    this.psGapOpen = false;
  }

  private gapLabel(gap: number): string {
    if (gap >= 60 && gap % 60 === 0) {
      return `${gap / 60} 小时`;
    }
    return `${gap} 分钟`;
  }

  private pickClock(curMin: number, onPick: (min: number) => void): void {
    const safe: number = curMin >= 0 && curMin < 1440 ? curMin : 22 * 60;
    TimePickerDialog.show({
      selected: new Date(2000, 0, 1, Math.floor(safe / 60), safe % 60),
      useMilitaryTime: true,
      onAccept: (v: TimePickerResult) => {
        onPick(v.hour * 60 + v.minute);
      },
    });
  }

  private timingAddTime(key: string): void {
    const cur: PushTiming = this.timingOf(key);
    const times: number[] = cur.times !== undefined ? cur.times.slice() : [];
    let guess: number = 22 * 60;
    if (times.length > 0) {
      guess = (times[times.length - 1] + 60) % 1440;
    }
    this.pickClock(guess, (min: number) => {
      const next: number[] = this.timingOf(key).times.slice();
      if (next.indexOf(min) < 0) {
        next.push(min);
      }
      next.sort((a: number, b: number) => a - b);
      this.setTiming(key, PushDaily.timingToday(next, this.timingOf(key).weekdays),
        `已保存：每天 ${next.map((m: number) => PushDaily.clockText(m)).join('、')} 推`);
    });
  }

  private timingEditTime(key: string, idx: number): void {
    const cur: PushTiming = this.timingOf(key);
    const times: number[] = cur.times !== undefined ? cur.times.slice() : [];
    if (idx < 0 || idx >= times.length) {
      return;
    }
    this.pickClock(times[idx], (min: number) => {
      const latest: PushTiming = this.timingOf(key);
      const next: number[] = latest.times.slice();
      if (idx >= next.length) {
        return;
      }
      next[idx] = min;
      const uniq: number[] = [];
      for (let i = 0; i < next.length; i++) {
        if (uniq.indexOf(next[i]) < 0) {
          uniq.push(next[i]);
        }
      }
      uniq.sort((a: number, b: number) => a - b);
      this.setTiming(key, PushDaily.timingToday(uniq, latest.weekdays),
        `已保存：每天 ${uniq.map((m: number) => PushDaily.clockText(m)).join('、')} 推`);
    });
  }

  private timingRemoveTime(key: string, idx: number): void {
    const cur: PushTiming = this.timingOf(key);
    const times: number[] = cur.times !== undefined ? cur.times.slice() : [];
    if (times.length <= 1 || idx < 0 || idx >= times.length) {
      return;
    }
    times.splice(idx, 1);
    this.setTiming(key, PushDaily.timingToday(times, cur.weekdays), '已保存：已移除这个时间');
  }

  private timingToggleWeekday(key: string, wd: number): void {
    const cur: PushTiming = this.timingOf(key);
    const raw: number[] = cur.weekdays !== undefined ? cur.weekdays.slice() : [];
    let next: number[] = [];
    if (raw.length === 0) {
      next = [wd];
    } else if (raw.indexOf(wd) >= 0) {
      next = raw.filter((d: number) => d !== wd);
    } else {
      next = raw.slice();
      next.push(wd);
      next.sort((a: number, b: number) => a - b);
    }
    if (next.length >= 7) {
      next = [];
    }
    this.setTiming(key, PushDaily.timingToday(cur.times, next),
      next.length === 0 ? '已保存：每天' : `已保存：每周${PushDaily.weekdayText(next).replace('（周', '').replace('）', '')}`);
  }

  private setSleepMode(mode: string): void {
    if (mode === 'settled') {
      this.psSleepAt = -1;
      this.persistPushSub('已保存：整理完就推');
    } else {
      this.psSleepAt = this.psSleepAt >= 0 ? this.psSleepAt : 9 * 60;
      this.persistPushSub(`已保存：每天 ${PushDaily.clockText(this.psSleepAt)} 推昨晚`);
    }
  }

  private pickSleepTime(): void {
    const cur: number = this.psSleepAt >= 0 ? this.psSleepAt : 9 * 60;
    this.pickClock(cur, (min: number) => {
      this.psSleepAt = min;
      this.persistPushSub(`已保存：每天 ${PushDaily.clockText(min)} 推昨晚`);
    });
  }

  private openTimingDetail(key: string): void {
    this.psTimingDetail = key;
    this.psGapOpen = false;
    this.scrollSubTop();
  }

  private timingDetailTitle(): string {
    if (this.psTimingDetail === 'lines') { return '原话什么时候推'; }
    if (this.psTimingDetail === 'topics') { return '专题什么时候推'; }
    if (this.psTimingDetail === 'things') { return '物品什么时候推'; }
    if (this.psTimingDetail === 'sleep') { return '睡眠什么时候推'; }
    return '整理结果什么时候推';
  }

  private timingForYesterdayAllowed(): boolean {
    return this.psTimingDetail !== 'topics' && this.psTimingDetail !== 'things';
  }

  private hasAnyTimingRow(): boolean {
    return this.recordCount() > 0 || this.psLines !== 'off' || this.psTopics || this.psThings || this.psSleep ||
      this.psDailyReview || this.psWeeklyReview || this.psSkillCards || this.psReminders || this.fpPush;
  }

  private timingRowLabel(key: string): string {
    if (key === 'lines') { return '原话'; }
    if (key === 'topics') { return '专题'; }
    if (key === 'things') { return '物品'; }
    return '整理结果';
  }

  private timingRowDesc(key: string): string {
    const t: PushTiming = this.timingOf(key);
    if (t.type === 'change') {
      return `${PushDaily.timingText(t)}（至少隔 ${this.gapLabel(t.gap)}）`;
    }
    if (t.type === 'today' && t.weekdays !== undefined && t.weekdays.length > 0 && t.weekdays.length < 7) {
      return PushDaily.timingText(t);
    }
    return PushDaily.timingText(t);
  }

  @Builder
  pushSwitchRow(label: string, desc: string, on: boolean, enabled: boolean, key: string) {
    Row({ space: 10 }) {
      Column({ space: 2 }) {
        Text(label).fontSize(12).fontColor(AppColors.text).width('100%')
        if (desc !== '') {
          Text(desc).fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(14)
        }
      }.alignItems(HorizontalAlign.Start).layoutWeight(1)
      Toggle({ type: ToggleType.Switch, isOn: on })
        .selectedColor(AppColors.primary)
        .width(50).height(30)
        .enabled(enabled)
        .onChange((v: boolean) => {
          this.setPushFlag(key, v);
        })
    }.width('100%').opacity(enabled ? 1 : 0.45)
  }

  /** 足迹订阅：开关或时间一改就落盘，并立刻让到点任务重算一次（不必等下一次心跳）。 */
  private saveFpSub(): void {
    const ctx = getContext() as common.UIAbilityContext;
    PushDaily.saveSub(ctx, this.currentPushSub());
    this.fpMsg = this.fpPush
      ? `已保存：每天 ${this.fpClock()} 推当天足迹（当天没有定位点就不推）`
      : '已保存：不进订阅，足迹只随每日文档上坚果云';
    Sched.beat(ctx, true);
  }

  private fpClock(): string {
    const h: number = Math.floor(this.fpAt / 60);
    const m: number = this.fpAt % 60;
    return `${h < 10 ? '0' : ''}${h}:${m < 10 ? '0' : ''}${m}`;
  }

  @Builder
  fpStepBtn(text: string, delta: number) {
    Button(text).height(28).width(28).fontSize(15).padding(0)
      .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(14)
      .onClick(() => {
        // 按「一天里的分钟数」加减再回卷，18:00 点「分 −」不会翻成 17:55 之外的怪值
        this.fpAt = (((this.fpAt + delta) % 1440) + 1440) % 1440;
        this.saveFpSub();
      })
  }

  private clearMail(): void {
    const ctx = getContext() as common.UIAbilityContext;
    MailPush.clear(ctx);
    const d: MailCfg = mailDefaults();
    this.mailEnabled = d.enabled;
    this.mailHost = d.host;
    this.mailPort = `${d.port}`;
    this.mailAccount = d.account;
    this.mailPassword = d.password;
    this.mailTo = d.to;
    this.mailMsg = '邮件推送配置已清空（坚果云不受影响）';
  }

  private saveHotwords(): void {
    const ctx = getContext() as common.UIAbilityContext;
    if (Hotwords.save(ctx, this.hotwords)) {
      this.hotwords = Hotwords.display();
      this.msg = `热词已保存：${Hotwords.words.length} 个，下一次转写生效`;
    } else {
      this.msg = '热词保存失败，请再试一次';
    }
  }

  private cycleThreads(): void {
    const ctx = getContext() as common.UIAbilityContext;
    this.threads = this.threads === 1 ? 2 : (this.threads === 2 ? 4 : 1);
    Settings.saveThreads(ctx, this.threads);
    Runtime.numThreads = this.threads;
    this.msg = `线程数已改为 ${this.threads}，下次录音生效`;
  }

  private rebuildItems(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const days: string[] = MemoryStore.allDays(ctx);
    let added: number = 0;
    for (let d = 0; d < days.length; d++) {
      const items = MemoryStore.loadDay(ctx, days[d]).items;
      const before: number = MemoryStore.loadItems(ctx).length;
      MemoryStore.mergeItems(ctx, days[d], items);
      added += MemoryStore.loadItems(ctx).length - before;
    }
    this.itemCount = MemoryStore.loadItems(ctx).length;
    this.activeCount = MemoryStore.listTodos(ctx, false).length;
    this.msg = `归档已重建：补入 ${added} 条，共 ${this.itemCount} 条`;
  }

  @Builder
  settingLabel(title: string, hint: string) {
    Column({ space: 2 }) {
      Text(title).fontSize(13).fontColor(AppColors.text)
      if (hint !== '') {
        Text(hint).fontSize(10).fontColor(AppColors.faint).maxLines(3)
      }
    }.alignItems(HorizontalAlign.Start).layoutWeight(1)
  }

  // 返回四组首页。首页 Scroll 常驻（Visibility 切换），滚动位置由框架保留。
  private goHome() {
    this.page = 'home';
    this.playHomeEnter();
    // 二级页里可能刚改完模型/转写/备份/推送等，回首页立即重算摘要与体检卡（只读）。
    const ctx = getContext() as common.UIAbilityContext;
    // 位置足迹二级页内嵌组件直接改 AppFlags，返回首页时同步菜单摘要（已开启/未开启）。
    this.locationOn = AppFlags.locationOn;
    this.refreshMenuSummaries(ctx);
    this.refreshNutSummary(ctx);
    this.refreshHealth();
  }

  /** 返回设置首页：下一帧从左侧滑入并淡入（对应原版二级页退出时首页 -1/6 屏入场）。 */
  private playHomeEnter(): void {
    if (this.homeAnimTimer >= 0) {
      clearTimeout(this.homeAnimTimer);
      this.homeAnimTimer = -1;
    }
    this.homeA = 0;
    this.homeX = -48;
    this.homeAnimTimer = setTimeout(() => {
      this.homeAnimTimer = -1;
      this.getUIContext().animateTo(AppMotion.pageParam(), () => {
        this.homeA = 1;
        this.homeX = 0;
      });
    }, 16);
  }

  /** 二级页顶栏标题。 */
  private pageTitle(): string {
    switch (this.page) {
      case 'capture': return '录音管理';
      case 'playback': return '外放声音';
      case 'env': return '环境声音';
      case 'transcript': return '语音转写';
      case 'model': return '整理模型';
      case 'rules': return '我的整理规则';
      case 'skills':
        if (this.skillEditOpen) {
          return this.skillIsNew ? '新建技能' : '编辑技能';
        }
        return this.basicSkillId !== '' ? this.basicSkillName :
        (this.skillDetailId !== '' ? (this.skillDetailName !== '' ? this.skillDetailName : '整理技能') : '整理技能');
      case 'todo': return '待办提醒';
      case 'review': return '每日回顾';
      case 'push': return this.psTimingDetail !== '' ? '什么时候推' : '推送通道';
      case 'location': return '位置足迹';
      case 'night': return '夜间睡眠';
      case 'backup': return '备份恢复';
      case 'advanced': return '高级诊断';
      default: return '设置';
    }
  }

  // ===================== #201 设置内搜索 =====================

  private searchHits(): SettingsEntry[] {
    return searchSettings(this.query, 20);
  }

  /** 搜索结果跳转：内部二级页切 this.page；独立页走 router。 */
  private openSearchEntry(e: SettingsEntry): void {
    if (e.route !== '') {
      router.pushUrl({ url: e.route }).catch((err: Error) => {
        this.msg = `打开失败：${err.message}`;
      });
      return;
    }
    if (e.page === 'home') {
      // 「外观」是通用组首行的页内控件：回到设置首页并清空搜索，直接露出分段开关。
      this.query = '';
      this.page = 'home';
      try {
        this.homeScroller.scrollEdge(Edge.Top);
      } catch (err) {
      }
      return;
    }
    if (e.page !== '') {
      this.page = e.page;
    }
  }

  @Builder
  searchBar() {
    Row({ space: 8 }) {
      GlyphIcon({
        path: SettingsGlyph.Search,
        color: this.isDark ? '#7AFFFFFF' : '#8A847C',
        iconSize: 16
      })
      TextInput({ placeholder: '搜索设置，如「耗电」「不录」', text: this.query })
        .layoutWeight(1).height(22).fontSize(15)
        .fontColor(AppColors.text).placeholderColor(AppColors.faint)
        .placeholderFont({ size: 15 })
        .caretColor(AppColors.primary)
        .enterKeyType(EnterKeyType.Search)
        .backgroundColor(Color.Transparent).padding(0).borderRadius(0)
        .onChange((v: string) => {
          this.query = v;
        })
      if (this.query !== '') {
        Text('取消').fontSize(13).fontColor(AppColors.primary)
          .padding({ left: 4, right: 2, top: 4, bottom: 4 })
          .clickEffect(AppMotion.press())
          .onClick(() => {
            this.query = '';
            try {
              this.getUIContext().getFocusController().clearFocus();
              inputMethod.getController().stopInputSession();
            } catch (err) {
            }
          })
      }
    }
    .width('100%')
    .padding({ left: 12, right: 12, top: 10, bottom: 10 })
    .alignItems(VerticalAlign.Center)
    .backgroundColor($r('app.color.ts_search_bg'))
    .borderRadius(12)
  }

  @Builder
  searchResultRow(e: SettingsEntry, last: boolean) {
    Column() {
      Row({ space: 10 }) {
        Column({ space: 2 }) {
          Text(e.title).fontSize(15).fontColor(AppColors.text).maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
          Text(e.group).fontSize(12).fontColor(AppColors.faint).maxLines(1)
        }.alignItems(HorizontalAlign.Start).layoutWeight(1)
        Text('›').fontSize(16).fontColor(AppColors.faint)
      }
      .width('100%').constraintSize({ minHeight: 50 })
      .padding({ left: 18, right: 18, top: 8, bottom: 8 })
      .alignItems(VerticalAlign.Center)
      .clickEffect(AppMotion.press())
      .onClick(() => {
        this.openSearchEntry(e);
      })
      if (!last) {
        Divider().color(AppColors.line).strokeWidth(0.5).margin({ left: 18 })
      }
    }.width('100%')
  }

  @Builder
  searchResults() {
    if (this.searchHits().length === 0) {
      Text(`没找到“${this.query.trim()}”，换个说法试试`)
        .fontSize(13).fontColor(AppColors.faint).width('100%').padding({ left: 4, top: 4, bottom: 18 })
    } else {
      Column() {
        ForEach(this.searchHits(), (e: SettingsEntry, idx: number) => {
          this.searchResultRow(e, idx >= this.searchHits().length - 1)
        }, (e: SettingsEntry) => `${e.page}|${e.route}|${e.tab}|${e.title}`)
      }.width('100%').backgroundColor(AppColors.card).borderRadius(22).padding({ top: 2, bottom: 2 })
    }
  }

  // ===================== 批次A：四组设置首页 + 二级页（对齐 v0.8.12 信息架构） =====================

  /** 原版 SRow：28dp 彩色图标 + 15sp 标题 + 右侧状态 + ›；最小行高 50，分隔线从文字处（54dp）开始。 */
  @Builder
  menuRow(glyph: string, tint: string, title: string, value: string, divider: boolean, onTap: () => void,
    dynamicListen: boolean = false) {
    Column() {
      Row() {
        SettingsIcon({ glyph: glyph, tint: tint, iconSize: 28 })
        Text(title).fontSize(15).fontColor(AppColors.text).maxLines(1).margin({ left: 12 })
        // 注意：@Builder 按值参数不会响应状态变化；录音管理行必须在 Builder 内直接读 this.listeningNow/autoStart，
        // 否则进页或录音启停后右侧仍停在旧的「启动即录」，直到整块列表重建。
        Text(dynamicListen ? (this.listeningNow ? '正在聆听' : (this.autoStart ? '启动即录' : '未开启')) : value)
          .fontSize(13).fontColor(AppColors.faint).maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .textAlign(TextAlign.End).layoutWeight(1).margin({ left: 12 })
        Text('›').fontSize(16).fontColor(AppColors.faint).margin({ left: 8 })
      }
      .width('100%').constraintSize({ minHeight: 50 })
      .padding({ left: 14, right: 16 })
      .alignItems(VerticalAlign.Center)
      .clickEffect(AppMotion.press())
      .onClick(() => {
        onTap();
      })
      if (divider) {
        Divider().color(AppColors.line).strokeWidth(0.5).margin({ left: 54 })
      }
    }.width('100%')
  }

  @Builder
  groupTitle(text: string) {
    Text(text).fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.faint)
      .letterSpacing(0.4)
      .width('100%')
      .textAlign(TextAlign.Start)
      .padding({ left: 4, bottom: 7 })
  }

  /** 原版 SettingsHome 记录组「环境声音 ›」行：副标题直接读状态，随开关/模型准备进度刷新。 */
  @Builder
  envMenuRow() {
    Column() {
      Row() {
        SettingsIcon({ glyph: SettingsGlyph.Wave, tint: SettingsTints.env, iconSize: 28 })
        Text('环境声音').fontSize(15).fontColor(AppColors.text).maxLines(1).margin({ left: 12 })
        Text(this.envLine)
          .fontSize(13).fontColor(AppColors.faint).maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .textAlign(TextAlign.End).layoutWeight(1).margin({ left: 12 })
        Text('›').fontSize(16).fontColor(AppColors.faint).margin({ left: 8 })
      }
      .width('100%').constraintSize({ minHeight: 50 })
      .padding({ left: 14, right: 16 })
      .alignItems(VerticalAlign.Center)
      .clickEffect(AppMotion.press())
      .onClick(() => {
        this.page = 'env';
      })
      Divider().color(AppColors.line).strokeWidth(0.5).margin({ left: 54 })
    }.width('100%')
  }

  /** 整理模型行：右侧摘要直接读 this.providerLine，避免 @Builder 按值传参在改间隔/模型后不刷新。 */
  @Builder
  modelMenuRow() {
    Column() {
      Row() {
        SettingsIcon({ glyph: SettingsGlyph.Sparkle, tint: SettingsTints.model, iconSize: 28 })
        Text('整理模型').fontSize(15).fontColor(AppColors.text).maxLines(1).margin({ left: 12 })
        Text(this.providerLine)
          .fontSize(13).fontColor(AppColors.faint).maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .textAlign(TextAlign.End).layoutWeight(1).margin({ left: 12 })
        Text('›').fontSize(16).fontColor(AppColors.faint).margin({ left: 8 })
      }
      .width('100%').constraintSize({ minHeight: 50 })
      .padding({ left: 14, right: 16 })
      .alignItems(VerticalAlign.Center)
      .clickEffect(AppMotion.press())
      .onClick(() => {
        this.page = 'model';
      })
      Divider().color(AppColors.line).strokeWidth(0.5).margin({ left: 54 })
    }.width('100%')
  }

  /** 整理技能行：右侧「开了 N 个」直接读 this.skillLine，切开关返回首页即时刷新。 */
  @Builder
  skillMenuRow() {
    Column() {
      Row() {
        SettingsIcon({ glyph: SettingsGlyph.Grid, tint: SettingsTints.skills, iconSize: 28 })
        Text('整理技能').fontSize(15).fontColor(AppColors.text).maxLines(1).margin({ left: 12 })
        Text(this.skillLine)
          .fontSize(13).fontColor(AppColors.faint).maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .textAlign(TextAlign.End).layoutWeight(1).margin({ left: 12 })
        Text('›').fontSize(16).fontColor(AppColors.faint).margin({ left: 8 })
      }
      .width('100%').constraintSize({ minHeight: 50 })
      .padding({ left: 14, right: 16 })
      .alignItems(VerticalAlign.Center)
      .clickEffect(AppMotion.press())
      .onClick(() => {
        this.page = 'skills';
        this.refreshSkillList();
      })
      Divider().color(AppColors.line).strokeWidth(0.5).margin({ left: 54 })
    }.width('100%')
  }

  /** 原版 SettingsHome 通用组第一行：外观（自动/浅色/深色分段，点即切换全局主题）。 */
  @Builder
  appearanceRow() {
    Column() {
      Row() {
        SettingsIcon({ glyph: SettingsGlyph.Sun, tint: SettingsTints.look, iconSize: 28 })
        Text('外观').fontSize(15).fontColor(AppColors.text).maxLines(1).margin({ left: 12 })
        Blank()
        Row() {
          ForEach([
            { key: 'System', label: '自动' } as AppearanceOpt,
            { key: 'Light', label: '浅色' } as AppearanceOpt,
            { key: 'Dark', label: '深色' } as AppearanceOpt
          ], (o: AppearanceOpt) => {
            Text(o.label)
              .fontSize(13)
              .fontWeight(this.themeMode === o.key ? FontWeight.Medium : FontWeight.Regular)
              .fontColor(this.themeMode === o.key ? AppColors.text : AppColors.sub)
              .padding({ left: 11, right: 11, top: 5, bottom: 5 })
              .backgroundColor(this.themeMode === o.key ? AppColors.trackThumb : Color.Transparent)
              .borderRadius(7)
              .clickEffect(AppMotion.press())
              .onClick(() => {
                ThemeManager.setMode(getContext() as common.UIAbilityContext, o.key);
              })
          }, (o: AppearanceOpt) => `appearance_${o.key}_${this.themeMode === o.key ? 1 : 0}`)
        }
        .padding(2)
        .backgroundColor(AppColors.track)
        .borderRadius(9)
        .clip(true)
      }
      .width('100%').constraintSize({ minHeight: 50 })
      .padding({ left: 14, right: 14 })
      .alignItems(VerticalAlign.Center)
      Divider().color(AppColors.line).strokeWidth(0.5).margin({ left: 54 })
    }.width('100%')
  }

  /** 原版 SubPageBar：左「‹ 设置」主题色 + 居中标题，二级页固定顶栏。 */
  @Builder
  subPageBar() {
    Row() {
      Text('‹ 设置').fontSize(16).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
        .padding({ left: 16, right: 8, top: 10, bottom: 10 })
        .clickEffect(AppMotion.press())
        .onClick(() => {
          this.subBack();
        })
      Blank()
      Text(this.pageTitle()).fontSize(16).fontWeight(FontWeight.Medium).fontColor(AppColors.text).maxLines(1)
      Blank()
      Text('‹ 设置').fontSize(16).fontWeight(FontWeight.Medium).opacity(0)
        .padding({ left: 16, right: 8, top: 10, bottom: 10 })
    }
    .width('100%').padding({ top: 2, bottom: 2 })
    .alignItems(VerticalAlign.Center)
  }

  @Builder
  homePage() {
    // ---------- 体检（#202 只读，对齐原版设置首页：记录分组之上） ----------
    Column() {
      this.healthCard()
    }.width('100%').margin({ bottom: 18 })

    // ---------- 记录 ----------
    Column() {
      this.groupTitle('记录')
      Column() {
        this.menuRow(SettingsGlyph.Mic, SettingsTints.capture, '录音管理', '', true, () => {
            this.page = 'capture';
          }, true)
        this.menuRow(SettingsGlyph.Speaker, SettingsTints.playback, '外放声音',
          '照常记录', true, () => {
            this.page = 'playback';
          })
        this.envMenuRow()
        this.menuRow(SettingsGlyph.Lines, SettingsTints.transcript, '语音转写',
          this.transcriptLine, true, () => {
            this.page = 'transcript';
          })
        this.menuRow(SettingsGlyph.People, SettingsTints.voiceprint, '人物声纹',
          this.voiceprintLine, true, () => {
            router.pushUrl({ url: 'pages/VoiceprintPage' }).catch((e: Error) => {
              this.msg = `打开人物声纹失败：${e.message}`;
            });
          })
        this.menuRow(SettingsGlyph.Chat, SettingsTints.transcript, '转写标注',
          '听一句、标一句，分说话人', true, () => {
            router.pushUrl({ url: 'pages/LabelPage' }).catch((e: Error) => {
              this.msg = `打开转写标注失败：${e.message}`;
            });
          })
        this.menuRow(SettingsGlyph.Book, SettingsTints.playback, '会话记录',
          '按场次回看录音与整理', false, () => {
            router.pushUrl({ url: 'pages/Sessions' }).catch((e: Error) => {
              this.msg = `打开会话记录失败：${e.message}`;
            });
          })
      }.width('100%').backgroundColor(AppColors.card).borderRadius(22).padding({ top: 2, bottom: 2 })
    }.width('100%').margin({ bottom: 18 })

    // ---------- 整理 ----------
    Column() {
      this.groupTitle('整理')
      Column() {
        this.modelMenuRow()
        this.skillMenuRow()
        this.menuRow(SettingsGlyph.Send, SettingsTints.push, '推送通道',
          this.pushLine, true, () => {
          this.psTimingDetail = '';
          this.page = 'push';
        })
        this.menuRow(SettingsGlyph.Clock, SettingsTints.model, '待办提醒',
          this.todoLeadMin > 0 ? `提前 ${this.todoLeadMin} 分钟` : '提醒设置', true, () => {
          this.page = 'todo';
        })
                this.menuRow(SettingsGlyph.Sun, SettingsTints.transcript, '每日回顾',
          this.autoDiary ? `每天 ${this.autoDiaryAt}` : '未开启', false, () => {
          this.page = 'review';
        })
      }.width('100%').backgroundColor(AppColors.card).borderRadius(22).padding({ top: 2, bottom: 2 })
    }.width('100%').margin({ bottom: 18 })

    // ---------- 线索 ----------
    Column() {
      this.groupTitle('线索')
      Column() {
        this.menuRow(SettingsGlyph.Pin, SettingsTints.location, '位置足迹',
          this.locationOn ? '已开启' : '未开启', true, () => {
          this.page = 'location';
        })
        this.menuRow(SettingsGlyph.Moon, SettingsTints.night, '夜间睡眠',
          '记录睡眠、鼾声、咳嗽和梦话', false, () => {
          this.page = 'night';
        })
      }.width('100%').backgroundColor(AppColors.card).borderRadius(22).padding({ top: 2, bottom: 2 })
    }.width('100%').margin({ bottom: 18 })

    // ---------- 通用 ----------
    Column() {
      this.groupTitle('通用')
      Column() {
        this.appearanceRow()
        this.menuRow(SettingsGlyph.Cloud, SettingsTints.backup, '备份恢复',
          this.backupLine, false, () => {
          this.page = 'backup';
        })
      }.width('100%').backgroundColor(AppColors.card).borderRadius(22).padding({ top: 2, bottom: 2 })
    }.width('100%').margin({ bottom: 18 })

    // ---------- 帮助与关于 ----------
    Column() {
      this.groupTitle('帮助与关于')
      Column() {
        this.menuRow(SettingsGlyph.Tool, SettingsTints.advanced, '高级诊断',
          '运行记录 · 问题记录', true, () => {
          this.page = 'advanced';
        })
        this.menuRow(SettingsGlyph.Info, SettingsTints.about, '关于涛声',
          '', false, () => {
          router.pushUrl({ url: 'pages/AboutPage' }).catch((e: Error) => {
            this.msg = `打开关于失败：${e.message}`;
          });
        })
      }.width('100%').backgroundColor(AppColors.card).borderRadius(22).padding({ top: 2, bottom: 2 })
    }.width('100%').margin({ bottom: 18 })
  }

  @Builder
  capStatusCard() {
    Column() {
      Row({ space: 8 }) {
        Row().width(9).height(9).borderRadius(5).backgroundColor(this.capDotColor())
        Text(this.capTitle())
          .fontSize(16).lineHeight(22).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
          .maxLines(1).layoutWeight(1)
        Text('手机麦克风').fontSize(12).fontColor(AppColors.faint).maxLines(1)
      }.width('100%').alignItems(VerticalAlign.Center)

      Column() {
        Text(this.capDetail())
          .fontSize(13).lineHeight(18).fontColor(AppColors.sub).width('100%')
      }.width('100%').padding({ left: 17, top: 4 }).alignItems(HorizontalAlign.Start)

      Column() {
        CaptureWave({
          visible: this.active,
          active: this.capState() === 'listening' || this.capState() === 'recording' || this.capState() === 'sleeping',
          speaking: this.capState() === 'recording'
        })
      }.width('100%').height(84).padding({ top: 10, bottom: 10 })

      Row({ space: 10 }) {
        if (this.capState() === 'stopped' || this.capState() === 'noperm') {
          Button('开始聆听')
            .height(38).fontSize(13).padding({ left: 16, right: 16 })
            .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(19)
            .onClick(() => {
              this.capStart();
            })
        } else if (this.capState() === 'paused') {
          Button('现在恢复')
            .height(38).fontSize(13).padding({ left: 16, right: 16 })
            .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(19)
            .onClick(() => {
              this.sendCaptureCmd('resume');
            })
          Button('停止')
            .height(38).fontSize(13).padding({ left: 16, right: 16 })
            .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(19)
            .onClick(() => {
              this.sendCaptureCmd('stop');
            })
        } else if (this.capState() === 'sleeping') {
          Button('停止')
            .height(38).fontSize(13).padding({ left: 16, right: 16 })
            .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(19)
            .onClick(() => {
              this.sendCaptureCmd('stopSleep');
            })
        } else {
          Button('暂停 1 小时')
            .height(38).fontSize(13).padding({ left: 16, right: 16 })
            .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(19)
            .onClick(() => {
              this.sendCaptureCmd('pause60');
            })
          Button('停止')
            .height(38).fontSize(13).padding({ left: 16, right: 16 })
            .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(19)
            .onClick(() => {
              this.sendCaptureCmd('stop');
            })
        }
      }.width('100%').alignItems(VerticalAlign.Center)

      if (this.msg !== '') {
        Text(this.msg)
          .fontSize(12).lineHeight(16).fontColor(AppColors.primary)
          .width('100%').margin({ top: 10 })
      }
    }
    .width('100%')
    .padding({ left: 20, right: 20, top: 20, bottom: 18 })
    .backgroundColor(AppColors.card)
    .borderRadius(AppMetrics.cardRadius)
    .shadow({ radius: 10, color: AppColors.shadow, offsetX: 0, offsetY: 0 })
    .border({ width: this.isDark ? 0.5 : 0, color: AppColors.line })
    .alignItems(HorizontalAlign.Start)
  }

  private capSetupIsDone(kind: string): boolean {
    if (kind === 'mic') {
      return this.capMicOk;
    }
    if (kind === 'notify') {
      return this.notifOk;
    }
    if (kind === 'bg') {
      return this.capSetupBg;
    }
    return this.capSetupLock;
  }

  private capSetupManual(kind: string): boolean {
    return kind === 'bg' || kind === 'lock';
  }

  @Builder
  capSetupRow(kind: string, title: string, desc: string) {
    Row() {
      Stack() {
        Text(this.capSetupIsDone(kind) ? '✓' : (this.capSetupManual(kind) ? '?' : '!'))
          .fontSize(15).fontWeight(FontWeight.Bold)
          .fontColor(this.capSetupIsDone(kind) ? AppColors.success :
            (this.capSetupManual(kind) ? AppColors.faint : AppColors.primary))
      }
      .width(26).height(26).borderRadius(8)
      .backgroundColor(this.capSetupIsDone(kind) ? AppColors.successSoft :
        (this.capSetupManual(kind) ? AppColors.cardSoft : AppColors.primarySoft))

      Column({ space: 2 }) {
        Text(title).fontSize(15).lineHeight(21).fontColor(AppColors.text).width('100%')
        Text(desc).fontSize(12).lineHeight(16).fontColor(AppColors.sub).width('100%')
      }.padding({ left: 12, right: 8 }).alignItems(HorizontalAlign.Start).layoutWeight(1)

      if (!this.capSetupIsDone(kind) && this.capSetupManual(kind)) {
        Text('我已设置')
          .fontSize(13).fontColor(AppColors.primary).backgroundColor(AppColors.primarySoft)
          .padding({ left: 16, right: 16, top: 9, bottom: 9 }).borderRadius(18)
          .onClick(() => {
            this.setCapSetupDone(kind);
          })
      } else if (!this.capSetupIsDone(kind)) {
        Text('去设置 ›')
          .fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
          .padding({ top: 6, bottom: 6, left: 4 })
      }
    }
    .width('100%')
    .alignItems(VerticalAlign.Center)
    .padding({ top: 12, bottom: 12 })
    .onClick(() => {
      if (!this.capSetupIsDone(kind) && !this.capSetupManual(kind)) {
        if (kind === 'mic') {
          this.capAskMic();
        } else {
          this.capAskNotif();
        }
      }
    })
  }

  @Builder
  capMarkChips(isBefore: boolean) {
    Row({ space: 6 }) {
      ForEach(MARK_RANGE_OPTIONS, (ms: number) => {
        Text(markRangeLabel(ms))
          .fontSize(13)
          .fontColor((isBefore ? this.markBeforeMs : this.markAfterMs) === ms ? AppColors.onSelected : AppColors.sub)
          .backgroundColor((isBefore ? this.markBeforeMs : this.markAfterMs) === ms ?
            AppColors.selected : AppColors.cardSoft)
          .padding({ left: 10, right: 10, top: 7, bottom: 7 })
          .borderRadius(17)
          .onClick(() => {
            this.pickMarkRange(isBefore, ms);
          })
      }, (ms: number) => `${isBefore ? 'before' : 'after'}_${ms}`)
    }.width('100%')
  }

  @Builder
  captureSupplement() {
    Column({ space: 10 }) {
      Row() {
        Text('鸿蒙补充设置').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub).layoutWeight(1)
        Text('鸿蒙版独有').fontSize(12).fontColor(AppColors.faint)
      }.width('100%').padding({ left: 4, right: 4 }).alignItems(VerticalAlign.Center)

      Column({ space: 12 }) {
        Row({ space: 8 }) {
          Column({ space: 2 }) {
            Text('档位').fontSize(13).fontColor(AppColors.text)
            Text(tierMeta(this.tier).label).fontSize(10).fontColor(AppColors.faint)
          }.alignItems(HorizontalAlign.Start).layoutWeight(1)
          Button('切换').height(30).fontSize(11)
            .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(15)
            .onClick(() => {
              if (TabNav.isRecording() || TabNav.isSleeping()) {
                this.msg = '录音或睡眠监测中不能切档，先停录音';
                return;
              }
              const ctx = getContext() as common.UIAbilityContext;
              const next: number = this.tier === TIER_SMALL_ZH ? TIER_SENSE_VOICE : TIER_SMALL_ZH;
              Runtime.tier = next;
              Settings.saveTier(ctx, next);
              this.tier = Runtime.tier;
              this.msg = `档位已改为 ${tierMeta(this.tier).label}，重启 App 后生效`;
            })
        }.width('100%').alignItems(VerticalAlign.Center)
        Divider().color(AppColors.line)
        Row({ space: 8 }) {
          Column({ space: 2 }) {
            Text('线程数').fontSize(13).fontColor(AppColors.text)
            Text(`当前 ${this.threads}`).fontSize(10).fontColor(AppColors.faint)
          }.alignItems(HorizontalAlign.Start).layoutWeight(1)
          Button('切换').height(30).fontSize(11)
            .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(15)
            .onClick(() => {
              this.cycleThreads();
            })
        }.width('100%').alignItems(VerticalAlign.Center)
        Divider().color(AppColors.line)
        Row({ space: 10 }) {
          this.settingLabel('arena 关闭', '省内存；默认开启')
          Toggle({ type: ToggleType.Switch, isOn: this.arenaOff })
            .selectedColor(AppColors.primary)
            .width(50).height(30)
            .onChange((on: boolean) => {
              this.arenaOff = on;
              const ctx = getContext() as common.UIAbilityContext;
              Settings.saveArenaOff(ctx, on);
              Runtime.arenaOff = on;
              this.msg = on ? '已关闭 arena（省内存）' : '已开启 arena';
            })
        }.width('100%')
        Divider().color(AppColors.line)
        Row({ space: 10 }) {
          this.settingLabel('启动即录', '打开 App 自动开始记录')
          Toggle({ type: ToggleType.Switch, isOn: this.autoStart })
            .selectedColor(AppColors.primary)
            .width(50).height(30)
            .onChange((on: boolean) => {
              this.autoStart = on;
              const ctx = getContext() as common.UIAbilityContext;
              Settings.saveAutoStart(ctx, on);
              this.msg = on ? '已开启：打开 App 自动开始记录' : '已关闭自动记录';
            })
        }.width('100%')
        Divider().color(AppColors.line)
        Column({ space: 8 }) {
          Text('快捷暂停时长').fontSize(13).fontColor(AppColors.text).width('100%')
          Text('桌面卡片 / 快捷入口点暂停后，到点自动恢复').fontSize(10).fontColor(AppColors.faint).width('100%')
          Row({ space: 6 }) {
            ForEach(PAUSE_MIN_OPTIONS, (m: number) => {
              Text(m < 60 ? `${m} 分钟` : `${m / 60} 小时`)
                .fontSize(13)
                .fontColor(this.pauseMin === m ? AppColors.onSelected : AppColors.sub)
                .backgroundColor(this.pauseMin === m ? AppColors.selected : AppColors.cardSoft)
                .padding({ left: 14, right: 14, top: 7, bottom: 7 }).borderRadius(16)
                .onClick(() => {
                  this.pickPauseMin(m);
                })
            }, (m: number) => `pause_opt_${m}`)
          }.width('100%')
        }.width('100%').alignItems(HorizontalAlign.Start)
      }
      .width('100%')
      .padding(AppMetrics.cardPadding)
      .backgroundColor(AppColors.card)
      .borderRadius(AppMetrics.cardRadius)
      .shadow({ radius: 10, color: AppColors.shadow, offsetX: 0, offsetY: 0 })
      .border({ width: this.isDark ? 0.5 : 0, color: AppColors.line })
      .alignItems(HorizontalAlign.Start)

      Text('修改后下一次录音或重启生效')
        .fontSize(12).fontColor(AppColors.faint).width('100%').padding({ left: 4, right: 4 })
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder
  capturePage() {
    Column({ space: 22 }) {
      this.capStatusCard()

      CaptureStoreSection()

      QuietSectionView({ active: this.active })

      // 原版「后台设置」：麦克风 / 通知 / 后台常驻 / 最近任务锁定（鸿蒙系统对应的 4 项检查）。
      Column({ space: 10 }) {
        Row() {
          Text('后台设置').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub).layoutWeight(1)
          Text(`${this.capSetupDoneCount()} / 4 已完成`)
            .fontSize(12)
            .fontColor(this.capSetupDoneCount() >= 4 ? AppColors.success : AppColors.primary)
        }.width('100%').padding({ left: 4, right: 4 }).alignItems(VerticalAlign.Center)

        Column() {
          this.capSetupRow('mic', '麦克风权限', '录下声音必须的权限，没给就录不到声音')
          Divider().color(AppColors.line).strokeWidth(0.5)
          this.capSetupRow('notify', '通知权限', '没有通知权限，录音状态和提醒看不到')
          Divider().color(AppColors.line).strokeWidth(0.5)
          this.capSetupRow('bg', '后台常驻', '在系统设置里允许涛声后台活动，避免熄屏后被系统清理')
          Divider().color(AppColors.line).strokeWidth(0.5)
          this.capSetupRow('lock', '最近任务锁定', '在最近任务里把涛声卡片下划锁定，一键清理时不被关掉')
        }
        .width('100%')
        .padding({ left: 18, right: 18, top: 6, bottom: 6 })
        .backgroundColor(AppColors.card)
        .borderRadius(AppMetrics.cardRadius)
        .shadow({ radius: 10, color: AppColors.shadow, offsetX: 0, offsetY: 0 })
        .border({ width: this.isDark ? 0.5 : 0, color: AppColors.line })

        Text('带「我已设置」的项需要到鸿蒙系统设置里确认后，回来点一下。')
          .fontSize(12).fontColor(AppColors.faint).width('100%').padding({ left: 4, right: 4 })
      }.width('100%').alignItems(HorizontalAlign.Start)

      // 原版「打点“记一下”」：往前 / 往后包含多久，只影响之后新打的点。
      Column({ space: 10 }) {
        Row() {
          Text('打点“记一下”').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub).layoutWeight(1)
        }.width('100%').padding({ left: 4, right: 4 })

        Column({ space: 12 }) {
          Text('录音时在首页或桌面卡片点“记一下”，回放时点“📍记一下”。打点前后这段会整理得更细、附上关键原话，原声也按重点保留。')
            .fontSize(12).lineHeight(17).fontColor(AppColors.sub).width('100%')
          Column({ space: 8 }) {
            Text('往前包含').fontSize(13).fontColor(AppColors.sub).width('100%')
            this.capMarkChips(true)
          }.width('100%').alignItems(HorizontalAlign.Start)
          Column({ space: 8 }) {
            Text('往后包含').fontSize(13).fontColor(AppColors.sub).width('100%')
            this.capMarkChips(false)
          }.width('100%').alignItems(HorizontalAlign.Start)
          Text('只影响之后新打的点。').fontSize(12).fontColor(AppColors.faint).width('100%')
        }
        .width('100%')
        .padding(AppMetrics.cardPadding)
        .backgroundColor(AppColors.card)
        .borderRadius(AppMetrics.cardRadius)
        .shadow({ radius: 10, color: AppColors.shadow, offsetX: 0, offsetY: 0 })
        .border({ width: this.isDark ? 0.5 : 0, color: AppColors.line })
        .alignItems(HorizontalAlign.Start)
      }.width('100%').alignItems(HorizontalAlign.Start)

      this.captureSupplement()

      // 原版末尾固定 LinkRow：运行记录与诊断 → 高级诊断页
      Column() {
        Row() {
          Text('运行记录与诊断').fontSize(15).fontColor(AppColors.text).maxLines(1)
          Text('统计 · 守护 · 麦克风占用').fontSize(13).fontColor(AppColors.sub)
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
            .textAlign(TextAlign.End).layoutWeight(1).padding({ left: 12 })
          Text('›').fontSize(16).fontColor(AppColors.faint).margin({ left: 8 })
        }
        .width('100%')
        .alignItems(VerticalAlign.Center)
        .padding({ left: 18, right: 18, top: 15, bottom: 15 })
        .onClick(() => {
          this.page = 'advanced';
        })
      }
      .width('100%')
      .backgroundColor(AppColors.card)
      .borderRadius(AppMetrics.cardRadius)
      .shadow({ radius: 10, color: AppColors.shadow, offsetX: 0, offsetY: 0 })
      .border({ width: this.isDark ? 0.5 : 0, color: AppColors.line })
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder
  playbackPage() {
    SectionCard({ title: '外放声音', hint: '这台手机放的声音（刷视频、听音乐）' }) {
      Row({ space: 8 }) {
        Text('处理方式').fontSize(12).fontColor(AppColors.text).layoutWeight(1)
        Text('照常记录').fontSize(12).fontColor(AppColors.sub)
      }.width('100%')
      Text('当前鸿蒙版固定「照常记录」：媒体声在转写与整理链路做防误记，尚未接入原版的「不录音 / 不转写 / 不整理 / 按应用单独设置」。')
        .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(15)
    }

    SectionCard({ title: '原声播放倍速（鸿蒙补充项）', hint: '只改快慢，不改音调' }) {
      Row({ space: 6 }) {
        ForEach(SPEED_STEPS, (s: number) => {
          Button(`${s}`)
            .height(30).fontSize(10).layoutWeight(1)
            .padding({ left: 0, right: 0 })
            .backgroundColor(Math.abs(this.playSpeed - s) < 0.01 ? AppColors.primarySoft : AppColors.card)
            .fontColor(Math.abs(this.playSpeed - s) < 0.01 ? AppColors.primary : AppColors.sub)
            .border({ width: 1, color: Math.abs(this.playSpeed - s) < 0.01 ? AppColors.primary : AppColors.line })
            .borderRadius(15)
            .onClick(() => {
              this.playSpeed = s;
              Player.setSpeed(s);
              this.msg = s === 1 ? '播放已回到正常速度' : `播放倍速 ${Player.label(s)}`;
            })
        }, (s: number) => `${s}`)
      }.width('100%')
      Text('拔耳机、来电或被别的应用抢声音时，涛声会自动停，不会在后台继续响。')
        .fontSize(10).fontColor(AppColors.faint).margin({ top: 6 })
    }
  }

  /** #239 环境声音整页（对齐原版 EnvSoundViews.EnvSoundPage，文案按手机原版 0.8.13）。 */
  @Builder
  envSwitchRow(title: string, desc: string, on: boolean, kind: string) {
    Row() {
      Column({ space: 2 }) {
        Text(title).fontSize(15).fontColor(AppColors.text)
        Text(desc).fontSize(11).fontColor(AppColors.sub).lineHeight(16)
      }.alignItems(HorizontalAlign.Start).layoutWeight(1)
      Toggle({ type: ToggleType.Switch, isOn: on })
        .selectedColor(AppColors.primary)
        .width(50).height(30)
        .onChange((v: boolean) => {
          if (v === on) {
            return;
          }
          const next: EnvSoundSettings = this.envNext();
          if (kind === 'enabled') {
            next.enabled = v;
          } else if (kind === 'tags') {
            next.tags = v;
          } else if (kind === 'sounds') {
            next.specialSounds = v;
          } else {
            next.showInSummaries = v;
          }
          this.saveEnv(next, kind === 'enabled' ? (v ? '已开启环境声音识别' : '已关闭环境声音识别') :
            (kind === 'tags' ? (v ? '已开启：记下环境' : '已关闭：记下环境') :
              (kind === 'sounds' ? (v ? '已开启：记下特别声音' : '已关闭：记下特别声音') :
                (v ? '已开启：在卡片和回顾里显示' : '已关闭：卡片和回顾里不显示环境'))));
        })
    }.width('100%').alignItems(VerticalAlign.Center)
  }

  @Builder
  envPage() {
    Text('没人说话时本来就不录。这里识别录音里的背景声；偶尔录到的歌声、音乐会标出来，不整理成事件。全部在手机上完成，不上传。')
      .fontSize(13).fontColor(AppColors.sub).width('100%').lineHeight(19).padding({ left: 4, right: 4 })

    SectionCard({ title: '', hint: '' }) {
      this.envSwitchRow('识别环境声音', this.envModelDesc(), this.envEnabled, 'enabled')
      if (this.envEnabled && this.envModel === ENV_MODEL_DOWNLOADING) {
        Stack({ alignContent: Alignment.Start }) {
          Row().width('100%').height(4).borderRadius(2).backgroundColor(AppColors.primarySoft)
          Row().width(`${Math.round(Math.max(2, Math.min(100, this.envProgress * 100)))}%`)
            .height(4).borderRadius(2).backgroundColor(AppColors.primary)
        }.width('100%').margin({ top: 10 })
      }
      if (this.envEnabled && this.envModel === ENV_MODEL_FAILED) {
        Button('重新下载').height(32).fontSize(12).margin({ top: 10 })
          .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(16)
          .onClick(() => {
            const ctx = getContext() as common.UIAbilityContext;
            EnvSound.ensureModel(ctx).then((ok: boolean) => {
              this.refreshEnvUi(ctx);
              this.msg = ok ? '环境声音识别模型已就绪' : `模型准备失败：${EnvSound.modelMessage()}`;
            }).catch((e: Error) => {
              this.refreshEnvUi(ctx);
              this.msg = `模型准备失败：${e.message}`;
            });
          })
      }
    }

    if (this.envEnabled) {
      SectionCard({ title: '', hint: '' }) {
        Text('电视等其他设备的声音怎么处理').fontSize(15).fontColor(AppColors.text).width('100%')
        Text('电视、电脑、别人手机放的节目。要先录下来才听得出，所以没有「不录音」')
          .fontSize(11).fontColor(AppColors.sub).width('100%').lineHeight(16).margin({ top: 2 })
        Column() {
          Row() {
            Blank()
            Text('录音').fontSize(11).fontColor(AppColors.faint).width(48).textAlign(TextAlign.Center)
            Text('转写').fontSize(11).fontColor(AppColors.faint).width(48).textAlign(TextAlign.Center)
            Text('整理').fontSize(11).fontColor(AppColors.faint).width(48).textAlign(TextAlign.Center)
          }.width('100%').padding({ left: 12, right: 12, top: 4, bottom: 4 })
          ForEach(ENV_MEDIA_OPTS, (o: EnvMediaOpt) => {
            Row() {
              Text(o.title).fontSize(14)
                .fontWeight(this.envMedia === o.key ? FontWeight.Medium : FontWeight.Regular)
                .fontColor(this.envMedia === o.key ? AppColors.text : AppColors.sub)
                .layoutWeight(1).maxLines(1)
              ForEach([0, 1, 2], (i: number) => {
                Text(i < o.steps ? '✓' : '–').fontSize(14)
                  .fontWeight(i < o.steps ? FontWeight.Medium : FontWeight.Regular)
                  .fontColor(i < o.steps ? (this.envMedia === o.key ? AppColors.primary : AppColors.sub) : AppColors.faint)
                  .width(48).textAlign(TextAlign.Center)
              }, (i: number) => `${o.key}_${i}`)
            }
            .width('100%')
            .padding({ left: 12, right: 12, top: 10, bottom: 10 })
            .margin({ top: 4 })
            .backgroundColor(this.envMedia === o.key ? AppColors.primarySoft : Color.Transparent)
            .borderRadius(12)
            .border({ width: 1.5, color: this.envMedia === o.key ? AppColors.primary : Color.Transparent })
            .clickEffect(AppMotion.press())
            .onClick(() => {
              if (this.envMedia === o.key) {
                return;
              }
              const next: EnvSoundSettings = this.envNext();
              next.media = o.key;
              this.saveEnv(next, `电视等设备声音：${o.title}`);
            })
          }, (o: EnvMediaOpt) => `${o.key}_${this.envMedia === o.key ? 1 : 0}`)
        }.width('100%').margin({ top: 12 })

        Text(this.envMediaDesc()).fontSize(11).fontColor(AppColors.sub).width('100%').lineHeight(16).margin({ top: 10 })
        Text('靠听声音判断，可能认错；没有配乐的新闻、口播认不出来')
          .fontSize(11).fontColor(AppColors.faint).width('100%').lineHeight(16).margin({ top: 6 })
        if (this.envUsage !== '') {
          Text(this.envUsage).fontSize(11).fontColor(AppColors.faint).width('100%').lineHeight(16).margin({ top: 2 })
        }
      }
    }

    Column() {
      Row() {
        Column({ space: 2 }) {
          Text('外放声音').fontSize(15).fontColor(AppColors.text)
          Text('这台手机放的声音').fontSize(11).fontColor(AppColors.sub)
        }.alignItems(HorizontalAlign.Start).layoutWeight(1)
        Text('›').fontSize(16).fontColor(AppColors.faint)
      }
      .width('100%').constraintSize({ minHeight: 50 })
      .padding({ left: 14, right: 16 })
      .alignItems(VerticalAlign.Center)
      .clickEffect(AppMotion.press())
      .onClick(() => {
        this.page = 'playback';
      })
    }.width('100%').backgroundColor(AppColors.card).borderRadius(22).padding({ top: 2, bottom: 2 })

    if (this.envEnabled) {
      SectionCard({ title: '', hint: '' }) {
        this.envSwitchRow('记下环境', '雨、键盘声、宠物、流水、家电、脚步、闹钟、音乐、附近有车流', this.envTags, 'tags')
        Divider().color(AppColors.line).margin({ top: 14, bottom: 14 })
        this.envSwitchRow('记下对话中的特别声音', '婴儿哭声、敲门、狗叫、警笛；只记录，不提醒', this.envSounds, 'sounds')
        Divider().color(AppColors.line).margin({ top: 14, bottom: 14 })
        this.envSwitchRow('在卡片和回顾里显示', '关掉后照常记录，只是不显示', this.envShow, 'show')
      }
    }
  }

@Builder
  transcriptPage() {
    // #247 顶部队列状态卡（对齐原版 TranscriptScreen QueueCard：标题/详情/现在转写/重试/忽略/导入/云端用量）
    SectionCard({ title: '语音转写', hint: '录音转文字；可用随包本地模型，也可用自己的云端服务' }) {
      Row({ space: 8 }) {
        Text(this.asrUiTitle).fontSize(17).fontWeight(FontWeight.Medium).fontColor(AppColors.text).layoutWeight(1)
        if (this.asrUiRunning) {
          Text('转写中').fontSize(10).fontColor(AppColors.primary)
            .backgroundColor(AppColors.primarySoft).padding({ left: 8, right: 8, top: 3, bottom: 3 }).borderRadius(10)
        }
      }.width('100%')
      Text(this.asrUiDetail).fontSize(12).fontColor(AppColors.sub).width('100%').lineHeight(18)
      if (this.asrUiRunning && this.asrUiPending > 0) {
        Row({ space: 6 }) {
          LoadingProgress().width(14).height(14).color(AppColors.primary)
          Text(`正在逐段识别，还有 ${this.asrUiPending} 段`).fontSize(11).fontColor(AppColors.sub)
        }.width('100%')
      }
      Row({ space: 8 }) {
        Button(this.asrUiRunLabel).height(34).fontSize(12).layoutWeight(1)
          .backgroundColor(this.asrUiRunning ? AppColors.primarySoft : AppColors.primary)
          .fontColor(this.asrUiRunning ? AppColors.primary : AppColors.onAccent).borderRadius(17)
          .onClick(() => {
            this.tapAsrNow();
          })
        Button('导入录音').height(34).fontSize(12)
          .backgroundColor(AppColors.cardSoft).fontColor(AppColors.text).borderRadius(17)
          .onClick(() => {
            this.importAudio();
          })
      }.width('100%')
      if (this.asrUiFailed > 0 && !this.asrUiRunning) {
        Row({ space: 8 }) {
          Button('重试没转成功的').height(32).fontSize(12).layoutWeight(1)
            .backgroundColor(AppColors.blueSoft).fontColor(AppColors.blue).borderRadius(16)
            .onClick(() => {
              this.tapAsrRetry();
            })
          Button('忽略').height(32).fontSize(12)
            .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(16)
            .onClick(() => {
              this.tapAsrIgnore();
            })
        }.width('100%')
      }
      if (this.asrImportMsg !== '') {
        Text(this.asrImportMsg).fontSize(11).fontColor(AppColors.sub).width('100%').lineHeight(16)
      }
      if (this.asrUiUsage !== '') {
        Divider().color(AppColors.line)
        Row({ space: 8 }) {
          Text('云端转写').fontSize(12).fontColor(AppColors.text)
          Text(this.asrUiUsage).fontSize(11).fontColor(AppColors.sub).layoutWeight(1).textAlign(TextAlign.End)
          Text(this.asrUsageOpen ? '⌄' : '›').fontSize(12).fontColor(AppColors.faint)
        }.width('100%')
          .onClick(() => {
            this.asrUsageOpen = !this.asrUsageOpen;
          })
      }
      if (this.asrUsageOpen) {
        Divider().color(AppColors.line)
        Text('云端转写用量').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.text).width('100%')
        Row({ space: 10 }) {
          Column({ space: 2 }) {
            Text(`${this.asrTodayMin} 分钟`).fontSize(18).fontColor(AppColors.text)
            Text('今天').fontSize(10).fontColor(AppColors.faint)
          }.layoutWeight(1).alignItems(HorizontalAlign.Start)
          Column({ space: 2 }) {
            Text(`${this.asrMonthMin} 分钟`).fontSize(18).fontColor(AppColors.text)
            Text('近 30 天').fontSize(10).fontColor(AppColors.faint)
          }.layoutWeight(1).alignItems(HorizontalAlign.Start)
        }.width('100%')
        if (this.asrMonthTokens > 0) {
          Text(`按 token 计费的服务：今天 ${AsrUsage.tokensText(this.asrTodayTokens)} · 近 30 天 ${AsrUsage.tokensText(this.asrMonthTokens)} token`)
            .fontSize(11).fontColor(AppColors.sub).width('100%').lineHeight(17)
          Text(`输入 ${AsrUsage.tokensText(this.asrMonthInput)} · 输出 ${AsrUsage.tokensText(this.asrMonthOutput)}，费用以服务商控制台为准`)
            .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(16)
        }
        Text(this.asrUiCost).fontSize(12).fontColor(AppColors.blue).width('100%')
          .onClick(() => {
            this.asrPriceOpen = !this.asrPriceOpen;
          })
        if (this.asrPriceOpen) {
          Text('单价').fontSize(12).fontColor(AppColors.text).width('100%')
          Text('已按官网价格预填（DeepSeek 白天高峰价、豆包流式识别），夜间半价时实际更便宜。只用来估算花费，留空就不显示。')
            .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(15)
          TextInput({ placeholder: '大模型 输入（元 / 百万 token）', text: this.pricePromptIn })
            .height(34).width('100%').fontSize(12).type(InputType.Normal)
            .fontColor(AppColors.text).placeholderColor(AppColors.faint)
            .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
            .onChange((v: string) => {
              this.pricePromptIn = v;
            })
          TextInput({ placeholder: '大模型 输出（元 / 百万 token）', text: this.priceCompletionIn })
            .height(34).width('100%').fontSize(12).type(InputType.Normal)
            .fontColor(AppColors.text).placeholderColor(AppColors.faint)
            .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
            .onChange((v: string) => {
              this.priceCompletionIn = v;
            })
          TextInput({ placeholder: '云端转写（元 / 小时）', text: this.priceAsrIn })
            .height(34).width('100%').fontSize(12).type(InputType.Normal)
            .fontColor(AppColors.text).placeholderColor(AppColors.faint)
            .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
            .onChange((v: string) => {
              this.priceAsrIn = v;
            })
          Button('保存单价').height(32).fontSize(12).width('100%')
            .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(16)
            .onClick(() => {
              this.savePrice();
            })
        }
        Text('用本地转写不花钱，不计入这里。').fontSize(10).fontColor(AppColors.faint).width('100%')
      }
    }

    // #247 转写服务四卡之一：本地 / 豆包 / 自建（官方云端按用户决定暂不做）
    SectionCard({ title: '转写服务', hint: '换来源后下一段生效；密钥只存本机' }) {
      Row({ space: 6 }) {
        Text('本地').fontSize(11).textAlign(TextAlign.Center).layoutWeight(1)
          .fontColor(this.asrSource === ASR_LOCAL ? AppColors.onAccent : AppColors.sub)
          .backgroundColor(this.asrSource === ASR_LOCAL ? AppColors.primary : AppColors.cardSoft)
          .padding({ top: 7, bottom: 7 }).borderRadius(14)
          .onClick(() => {
            this.pickAsrSource(getContext() as common.UIAbilityContext, ASR_LOCAL);
          })
        Text('豆包').fontSize(11).textAlign(TextAlign.Center).layoutWeight(1)
          .fontColor(this.asrSource === ASR_DOUBAO ? AppColors.onAccent : AppColors.sub)
          .backgroundColor(this.asrSource === ASR_DOUBAO ? AppColors.primary : AppColors.cardSoft)
          .padding({ top: 7, bottom: 7 }).borderRadius(14)
          .onClick(() => {
            this.pickAsrSource(getContext() as common.UIAbilityContext, ASR_DOUBAO);
          })
        Text('自建').fontSize(11).textAlign(TextAlign.Center).layoutWeight(1)
          .fontColor(this.asrSource === ASR_CUSTOM ? AppColors.onAccent : AppColors.sub)
          .backgroundColor(this.asrSource === ASR_CUSTOM ? AppColors.primary : AppColors.cardSoft)
          .padding({ top: 7, bottom: 7 }).borderRadius(14)
          .onClick(() => {
            this.pickAsrSource(getContext() as common.UIAbilityContext, ASR_CUSTOM);
          })
      }.width('100%')
      Text('官方云端转写按决定暂不接入；自建支持 OpenAI 兼容与阿里百炼。').fontSize(10).fontColor(AppColors.faint).width('100%')

      if (this.asrSource === ASR_LOCAL) {
        Divider().color(AppColors.line)
        Text(Runtime.tier === TIER_SENSE_VOICE ? 'SenseVoice · 离线识别'
          : '轻量中文 paraformer-small · 离线识别')
          .fontSize(14).fontWeight(FontWeight.Medium).fontColor(AppColors.text).width('100%')
        Text(Runtime.tier === TIER_SENSE_VOICE
          ? '录音不出手机。按下面“多久转写一次”识别；语言“自动”时由手机 NPU 识别、模型常驻、打开后首句即用；指定语言走 CPU，安静 6 分钟后释放内存。'
          : '录音不出手机。当前轻量中文档只识别普通话；说话期间模型常驻，安静 6 分钟后释放内存。')
          .fontSize(11).fontColor(AppColors.sub).width('100%').lineHeight(17)
        if (Runtime.tier === TIER_SENSE_VOICE) {
          Text('语言').fontSize(11).fontColor(AppColors.faint).width('100%')
          Row({ space: 4 }) {
            Text('自动').fontSize(11).textAlign(TextAlign.Center).layoutWeight(1)
              .fontColor(this.localLang === 'auto' ? AppColors.onAccent : AppColors.sub)
              .backgroundColor(this.localLang === 'auto' ? AppColors.primary : AppColors.cardSoft)
              .padding({ top: 6, bottom: 6 }).borderRadius(12)
              .onClick(() => {
                this.pickLocalLang('auto');
              })
            Text('中文').fontSize(11).textAlign(TextAlign.Center).layoutWeight(1)
              .fontColor(this.localLang === 'zh' ? AppColors.onAccent : AppColors.sub)
              .backgroundColor(this.localLang === 'zh' ? AppColors.primary : AppColors.cardSoft)
              .padding({ top: 6, bottom: 6 }).borderRadius(12)
              .onClick(() => {
                this.pickLocalLang('zh');
              })
            Text('粤语').fontSize(11).textAlign(TextAlign.Center).layoutWeight(1)
              .fontColor(this.localLang === 'yue' ? AppColors.onAccent : AppColors.sub)
              .backgroundColor(this.localLang === 'yue' ? AppColors.primary : AppColors.cardSoft)
              .padding({ top: 6, bottom: 6 }).borderRadius(12)
              .onClick(() => {
                this.pickLocalLang('yue');
              })
            Text('英文').fontSize(11).textAlign(TextAlign.Center).layoutWeight(1)
              .fontColor(this.localLang === 'en' ? AppColors.onAccent : AppColors.sub)
              .backgroundColor(this.localLang === 'en' ? AppColors.primary : AppColors.cardSoft)
              .padding({ top: 6, bottom: 6 }).borderRadius(12)
              .onClick(() => {
                this.pickLocalLang('en');
              })
            Text('日语').fontSize(11).textAlign(TextAlign.Center).layoutWeight(1)
              .fontColor(this.localLang === 'ja' ? AppColors.onAccent : AppColors.sub)
              .backgroundColor(this.localLang === 'ja' ? AppColors.primary : AppColors.cardSoft)
              .padding({ top: 6, bottom: 6 }).borderRadius(12)
              .onClick(() => {
                this.pickLocalLang('ja');
              })
            Text('韩语').fontSize(11).textAlign(TextAlign.Center).layoutWeight(1)
              .fontColor(this.localLang === 'ko' ? AppColors.onAccent : AppColors.sub)
              .backgroundColor(this.localLang === 'ko' ? AppColors.primary : AppColors.cardSoft)
              .padding({ top: 6, bottom: 6 }).borderRadius(12)
              .onClick(() => {
                this.pickLocalLang('ko');
              })
          }.width('100%')
        } else {
          Text('当前为轻量中文档（仅普通话）；需要英文/粤语/日语/韩语，请到「录音管理」切到高精度多语 SenseVoice。')
            .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(15)
        }
        Row({ space: 8 }) {
          Column({ space: 2 }) {
            Text(Runtime.tier === TIER_SENSE_VOICE ? 'SenseVoice 高精度多语（228MB）'
              : 'paraformer-small 轻量中文（78MB）').fontSize(12).fontColor(AppColors.text)
            Text(Runtime.tier === TIER_SENSE_VOICE
              ? '已内置 · 语言「自动」用手机 NPU，指定语言用 CPU 兜底'
              : '已内置 · 识别在本机 CPU 完成').fontSize(10).fontColor(AppColors.success)
          }.layoutWeight(1).alignItems(HorizontalAlign.Start)
        }.width('100%')
        Text('模型随安装包内置，无需下载；SenseVoice 语言选「自动」时优先走 NPU 加速，NPU 不可用或其他语言自动回落 CPU。')
          .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(15)
        Button(this.asrTesting ? '测试中…' : '测试连接').height(34).fontSize(12).width('100%')
          .enabled(!this.asrTesting)
          .backgroundColor(AppColors.blueSoft).fontColor(AppColors.blue).borderRadius(17)
          .onClick(() => {
            this.runAsrTest();
          })
        if (this.asrTestMsg !== '') {
          Text(this.asrTestMsg).fontSize(11).width('100%').lineHeight(16)
            .fontColor(this.asrTestState === 'ok' ? AppColors.success
              : (this.asrTestState === 'fail' ? AppColors.danger : AppColors.sub))
        }
      }

      if (this.asrSource === ASR_DOUBAO) {
        Divider().color(AppColors.line)
        Text('接入方式').fontSize(11).fontColor(AppColors.faint).width('100%')
        Row({ space: 6 }) {
          Text('普通 API').fontSize(11).textAlign(TextAlign.Center).layoutWeight(1)
            .fontColor(!this.doubaoPlan ? AppColors.onAccent : AppColors.sub)
            .backgroundColor(!this.doubaoPlan ? AppColors.primary : AppColors.cardSoft)
            .padding({ top: 6, bottom: 6 }).borderRadius(12)
            .onClick(() => {
              this.toggleDoubaoPlan(getContext() as common.UIAbilityContext, false);
            })
          Text('Agent Plan').fontSize(11).textAlign(TextAlign.Center).layoutWeight(1)
            .fontColor(this.doubaoPlan ? AppColors.onAccent : AppColors.sub)
            .backgroundColor(this.doubaoPlan ? AppColors.primary : AppColors.cardSoft)
            .padding({ top: 6, bottom: 6 }).borderRadius(12)
            .onClick(() => {
              this.toggleDoubaoPlan(getContext() as common.UIAbilityContext, true);
            })
        }.width('100%')
        Row({ space: 8 }) {
          Text('火山方舟 API Key（豆包语音与 Agent Plan 共用）').fontSize(11).fontColor(AppColors.sub).layoutWeight(1)
          if (DoubaoAsr.ready()) {
            Text('已保存').fontSize(10).fontColor(AppColors.success)
          }
        }.width('100%')
        TextInput({ placeholder: DoubaoAsr.ready() ? '已保存，留空沿用' : '粘贴火山方舟 API Key', text: this.arkKeyInput })
          .height(36).width('100%').fontSize(13).type(InputType.Password)
          .fontColor(AppColors.text).placeholderColor(AppColors.faint)
          .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
          .onChange((v: string) => {
            this.arkKeyInput = v;
          })
        Row({ space: 8 }) {
          if (DoubaoAsr.ready()) {
            Button(this.asrTesting ? '测试中…' : '测试连接').height(32).fontSize(12).layoutWeight(1)
              .enabled(!this.asrTesting)
              .backgroundColor(AppColors.blueSoft).fontColor(AppColors.blue).borderRadius(16)
              .onClick(() => {
                this.runAsrTest();
              })
            Button('清除').height(32).fontSize(12)
              .backgroundColor(AppColors.cardSoft).fontColor(AppColors.danger).borderRadius(16)
              .onClick(() => {
                this.clearDoubaoKey();
              })
          }
          Button('保存豆包密钥').height(32).fontSize(12).layoutWeight(1)
            .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(16)
            .onClick(() => {
              this.saveAsrSecret();
            })
        }.width('100%')
        if (this.asrTestMsg !== '') {
          Text(this.asrTestMsg).fontSize(11).width('100%').lineHeight(16)
            .fontColor(this.asrTestState === 'ok' ? AppColors.success
              : (this.asrTestState === 'fail' ? AppColors.danger : AppColors.sub))
        }
        Divider().color(AppColors.line)
        Row({ space: 8 }) {
          Text('豆包没听出字时用自定义服务补').fontSize(12).fontColor(AppColors.text).layoutWeight(1)
          Toggle({ type: ToggleType.Switch, isOn: this.doubaoFallback })
            .selectedColor(AppColors.primary)
            .width(50).height(30)
            .onChange((on: boolean) => {
              this.toggleDoubaoFallback(on);
            })
        }.width('100%')
        Text(!this.doubaoFallback ? '关闭：豆包没听出字就留空，不再请求其他服务。'
          : (AsrRouter.ready(getContext() as common.UIAbilityContext, ASR_CUSTOM)
            ? '开启且自建服务已配置：豆包没听出字时会再发给自建服务识别，结果仍记在豆包通道。'
            : '开启但自建服务还没配置：请先在「自建」里保存地址和密钥，否则补发会失败。'))
          .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(15)
        this.transcribeHeadersCard()
      }

      if (this.asrSource === ASR_CUSTOM) {
        Divider().color(AppColors.line)
        Text('接口格式').fontSize(11).fontColor(AppColors.faint).width('100%')
        Row({ space: 6 }) {
          Text('OpenAI 兼容').fontSize(11).textAlign(TextAlign.Center).layoutWeight(1)
            .fontColor(this.asrApi === 'openai' ? AppColors.onAccent : AppColors.sub)
            .backgroundColor(this.asrApi === 'openai' ? AppColors.primary : AppColors.cardSoft)
            .padding({ top: 6, bottom: 6 }).borderRadius(12)
            .onClick(() => {
              this.pickAsrApi('openai');
            })
          Text('阿里百炼').fontSize(11).textAlign(TextAlign.Center).layoutWeight(1)
            .fontColor(this.asrApi === 'qwen' ? AppColors.onAccent : AppColors.sub)
            .backgroundColor(this.asrApi === 'qwen' ? AppColors.primary : AppColors.cardSoft)
            .padding({ top: 6, bottom: 6 }).borderRadius(12)
            .onClick(() => {
              this.pickAsrApi('qwen');
            })
        }.width('100%')
        if (this.asrApi === 'qwen') {
          Text('阿里云百炼千问录音识别（qwen-audio-3.1-asr-flash 等），每段最长 5 分钟，自带说话人区分。')
            .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(15)
        }
        if (this.asrApi !== 'qwen') {
          Text('地址匹配').fontSize(11).fontColor(AppColors.faint).width('100%')
          Row({ space: 6 }) {
            Text('自动匹配').fontSize(11).textAlign(TextAlign.Center).layoutWeight(1)
              .fontColor(this.asrUrlMode === 'auto' ? AppColors.onAccent : AppColors.sub)
              .backgroundColor(this.asrUrlMode === 'auto' ? AppColors.primary : AppColors.cardSoft)
              .padding({ top: 6, bottom: 6 }).borderRadius(12)
              .onClick(() => {
                this.pickUrlMode('auto');
              })
            Text('完整地址').fontSize(11).textAlign(TextAlign.Center).layoutWeight(1)
              .fontColor(this.asrUrlMode === 'full' ? AppColors.onAccent : AppColors.sub)
              .backgroundColor(this.asrUrlMode === 'full' ? AppColors.primary : AppColors.cardSoft)
              .padding({ top: 6, bottom: 6 }).borderRadius(12)
              .onClick(() => {
                this.pickUrlMode('full');
              })
          }.width('100%')
        }
        Text('服务地址').fontSize(11).fontColor(AppColors.faint).width('100%')
        TextInput({
          placeholder: this.asrUrlMode === 'full' || this.asrApi === 'qwen' ? '服务文档里的完整请求地址' : 'https://… 或 http://192.168.…',
          text: this.asrEndpointInput,
        })
          .height(36).width('100%').fontSize(13).type(InputType.Normal)
          .fontColor(AppColors.text).placeholderColor(AppColors.faint)
          .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
          .onChange((v: string) => {
            this.asrEndpointInput = v;
          })
        Text(this.endpointHint()).fontSize(10).width('100%').lineHeight(15).fontColor(this.endpointHintColor())
        Row({ space: 6 }) {
          Text('API Key').fontSize(11).fontColor(AppColors.faint)
          if (this.asrApi === 'openai') {
            Text('可选').fontSize(10).fontColor(AppColors.faint)
          }
        }.width('100%')
        TextInput({
          placeholder: CloudAsr.apiKey !== '' ? '已保存，留空沿用'
            : (this.asrApi === 'qwen' ? '填写百炼控制台的 API Key' : '本地模型不需要可留空'),
          text: this.asrKeyInput,
        })
          .height(36).width('100%').fontSize(13).type(InputType.Password)
          .fontColor(AppColors.text).placeholderColor(AppColors.faint)
          .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
          .onChange((v: string) => {
            this.asrKeyInput = v;
          })
        Text(this.keyStatusLine())
          .fontSize(10).width('100%').lineHeight(15)
          .fontColor(this.asrTestState === 'ok' ? AppColors.success : AppColors.faint)
        Text('模型').fontSize(11).fontColor(AppColors.faint).width('100%')
        TextInput({
          placeholder: this.asrUrlMode === 'full' || this.asrApi === 'qwen' ? '填写模型名' : '拉取后选择，或手动填写',
          text: this.asrModelInput,
        })
          .height(36).width('100%').fontSize(13).type(InputType.Normal)
          .fontColor(AppColors.text).placeholderColor(AppColors.faint)
          .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
          .onChange((v: string) => {
            this.asrModelInput = v;
          })
        if (this.asrApi === 'openai' && this.asrUrlMode === 'auto') {
          if (this.asrModelPullMsg !== '') {
            Text(this.asrModelPullMsg).fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(15)
          }
          if (this.asrModelList.length > 0) {
            Flex({ wrap: FlexWrap.Wrap }) {
              ForEach(this.asrModelList, (m: string) => {
                Text(m).fontSize(10).fontColor(this.asrModelInput === m ? AppColors.onAccent : AppColors.text)
                  .backgroundColor(this.asrModelInput === m ? AppColors.primary : AppColors.cardSoft)
                  .padding({ left: 8, right: 8, top: 5, bottom: 5 }).borderRadius(10)
                  .margin({ right: 6, bottom: 6 })
                  .onClick(() => {
                    this.asrModelInput = m;
                  })
              }, (m: string) => `model_${m}`)
            }.width('100%')
          }
        }
        if (this.asrApi !== 'qwen') {
          Text('说话人').fontSize(11).fontColor(AppColors.faint).width('100%')
          Row({ space: 6 }) {
            Text('自动').fontSize(11).textAlign(TextAlign.Center).layoutWeight(1)
              .fontColor(this.asrSpeakerMode === 'auto' ? AppColors.onAccent : AppColors.sub)
              .backgroundColor(this.asrSpeakerMode === 'auto' ? AppColors.primary : AppColors.cardSoft)
              .padding({ top: 6, bottom: 6 }).borderRadius(12)
              .onClick(() => {
                this.pickSpeakerMode('auto');
              })
            Text('分说话人').fontSize(11).textAlign(TextAlign.Center).layoutWeight(1)
              .fontColor(this.asrSpeakerMode === 'diarized' ? AppColors.onAccent : AppColors.sub)
              .backgroundColor(this.asrSpeakerMode === 'diarized' ? AppColors.primary : AppColors.cardSoft)
              .padding({ top: 6, bottom: 6 }).borderRadius(12)
              .onClick(() => {
                this.pickSpeakerMode('diarized');
              })
          }.width('100%')
          Text(this.asrSpeakerMode === 'diarized'
            ? '要 diarized_json 格式，需模型支持（如 OpenAI 的 gpt-4o-transcribe-diarize），不支持时会提示改回自动。热词另放在 definition 字段，服务不认会自动不带。'
            : '按服务默认格式返回；多数模型只出文字，带逐句时间。')
            .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(15)
        }
        if (this.asrUrlMode === 'full' || this.asrApi === 'qwen') {
          Row({ space: 8 }) {
            Text('附带热词').fontSize(12).fontColor(AppColors.text).layoutWeight(1)
            Toggle({ type: ToggleType.Switch, isOn: this.sendHotwords })
              .selectedColor(AppColors.primary)
              .width(50).height(30)
              .onChange((on: boolean) => {
                this.toggleSendHotwords(on);
              })
          }.width('100%')
          Text(this.asrApi === 'qwen' ? '把热词表发给千问，人名和专有名词更准。' : '服务支持时打开，人名和专有名词更准。')
            .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(15)
        }
        Row({ space: 8 }) {
          if (this.asrApi === 'openai' && this.asrUrlMode === 'auto') {
            Button(this.asrPulling ? '拉取中…' : '拉取模型').height(34).fontSize(12).layoutWeight(1)
              .enabled(!this.asrPulling)
              .backgroundColor(AppColors.cardSoft).fontColor(AppColors.text).borderRadius(17)
              .onClick(() => {
                this.pullModels();
              })
          }
          Button('保存').height(34).fontSize(12).layoutWeight(1)
            .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(17)
            .onClick(() => {
              this.saveAsrSecret();
            })
          Button(this.asrTesting ? '测试中…' : '测试连接').height(34).fontSize(12).layoutWeight(1)
            .enabled(!this.asrTesting)
            .backgroundColor(AppColors.blueSoft).fontColor(AppColors.blue).borderRadius(17)
            .onClick(() => {
              this.runAsrTest();
            })
        }.width('100%')
        if (this.asrTestMsg !== '') {
          Text(this.asrTestMsg).fontSize(11).width('100%').lineHeight(16)
            .fontColor(this.asrTestState === 'ok' ? AppColors.success
              : (this.asrTestState === 'fail' ? AppColors.danger : AppColors.sub))
        }
        Text('密钥仅保存在本机应用私有目录，不回显。模型列表不代表服务已通过测试。')
          .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(15)
        this.transcribeHeadersCard()
      }
    }

    // #244 P1 对齐原版 TranscriptScreen「什么时候转」：实时 / 15 / 30 / 自定义 + 只在 WiFi 下转写。
    SectionCard({ title: '什么时候转', hint: '实时或按间隔成批转写' }) {
      Text('多久转写一次').fontSize(12).fontColor(AppColors.text).width('100%')
      Row({ space: 6 }) {
        Text('实时').fontSize(11).textAlign(TextAlign.Center).layoutWeight(1)
          .fontColor(this.asrRealtime ? AppColors.onAccent : AppColors.sub)
          .backgroundColor(this.asrRealtime ? AppColors.primary : AppColors.cardSoft)
          .padding({ top: 7, bottom: 7 }).borderRadius(14)
          .onClick(() => {
            this.saveAsrWhen(true, this.asrIntervalMin, false);
          })
        Text('15 分钟').fontSize(11).textAlign(TextAlign.Center).layoutWeight(1)
          .fontColor(!this.asrRealtime && !this.asrCustomOpen && this.asrIntervalMin === 15 ? AppColors.onAccent : AppColors.sub)
          .backgroundColor(!this.asrRealtime && !this.asrCustomOpen && this.asrIntervalMin === 15 ? AppColors.primary : AppColors.cardSoft)
          .padding({ top: 7, bottom: 7 }).borderRadius(14)
          .onClick(() => {
            this.saveAsrWhen(false, 15, false);
          })
        Text('30 分钟').fontSize(11).textAlign(TextAlign.Center).layoutWeight(1)
          .fontColor(!this.asrRealtime && !this.asrCustomOpen && this.asrIntervalMin === 30 ? AppColors.onAccent : AppColors.sub)
          .backgroundColor(!this.asrRealtime && !this.asrCustomOpen && this.asrIntervalMin === 30 ? AppColors.primary : AppColors.cardSoft)
          .padding({ top: 7, bottom: 7 }).borderRadius(14)
          .onClick(() => {
            this.saveAsrWhen(false, 30, false);
          })
        Text('自定义').fontSize(11).textAlign(TextAlign.Center).layoutWeight(1)
          .fontColor(!this.asrRealtime && (this.asrCustomOpen || (this.asrIntervalMin !== 15 && this.asrIntervalMin !== 30))
            ? AppColors.onAccent : AppColors.sub)
          .backgroundColor(!this.asrRealtime && (this.asrCustomOpen || (this.asrIntervalMin !== 15 && this.asrIntervalMin !== 30))
            ? AppColors.primary : AppColors.cardSoft)
          .padding({ top: 7, bottom: 7 }).borderRadius(14)
          .onClick(() => {
            this.asrCustomOpen = true;
            if (this.asrCustomInput === '') {
              this.asrCustomInput = `${this.asrIntervalMin}`;
            }
          })
      }.width('100%')
      if (this.asrCustomOpen) {
        Row({ space: 8 }) {
          TextInput({ placeholder: '如 20', text: this.asrCustomInput })
            .height(36).width(96).fontSize(13).type(InputType.Number)
            .fontColor(AppColors.text).placeholderColor(AppColors.faint)
            .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
            .onChange((v: string) => {
              this.asrCustomInput = v;
            })
          Text('分钟（15～720）').fontSize(11).fontColor(AppColors.sub).layoutWeight(1)
          Button(!this.asrRealtime && this.asrIntervalMin === parseInt(this.asrCustomInput.trim(), 10) ? '已生效' : '保存').height(32).fontSize(12)
            .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(16)
            .onClick(() => {
              this.saveAsrCustomInterval();
            })
        }.width('100%')
        Text(this.asrCustomInput.trim() !== '' && (Number.isNaN(parseInt(this.asrCustomInput.trim(), 10))
          || parseInt(this.asrCustomInput.trim(), 10) < 15 || parseInt(this.asrCustomInput.trim(), 10) > 720)
          ? '请填 15～720 之间的数'
          : '可填 15～720 分钟；间隔越短越及时，也越费电')
          .fontSize(10).width('100%').lineHeight(15)
          .fontColor(this.asrCustomInput.trim() !== '' && (Number.isNaN(parseInt(this.asrCustomInput.trim(), 10))
            || parseInt(this.asrCustomInput.trim(), 10) < 15 || parseInt(this.asrCustomInput.trim(), 10) > 720)
            ? AppColors.danger : AppColors.faint)
      }
      Text(this.asrRealtime
        ? '录完一段就上传转写，更及时，也更耗电和流量。'
        : `每 ${this.asrIntervalMin} 分钟把攒下的录音转写一次。`)
        .fontSize(11).fontColor(AppColors.sub).width('100%').lineHeight(17)
      Text('多久整理成事件，另外在「整理模型」里设置。').fontSize(10).fontColor(AppColors.faint).width('100%')
      if (this.asrSource !== ASR_LOCAL) {
        Divider().color(AppColors.line)
        Row({ space: 10 }) {
          Column({ space: 2 }) {
            Text('只在 WiFi 下转写').fontSize(13).fontColor(AppColors.text)
            Text('关掉后用流量也会上传，每小时录音约 10 MB').fontSize(10).fontColor(AppColors.faint)
          }.alignItems(HorizontalAlign.Start).layoutWeight(1)
          Toggle({ type: ToggleType.Switch, isOn: this.asrWifiOnly })
            .selectedColor(AppColors.primary)
            .width(50).height(30)
            .onChange((on: boolean) => {
              this.asrWifiOnly = on;
              const ctx = getContext() as common.UIAbilityContext;
              Settings.saveAsrWifiOnly(ctx, on);
              this.msg = on ? '已开启：只在 WiFi 下转写，流量下录音先排队' : '已关闭：用流量也会上传转写';
            })
        }.width('100%')
      }
    }

    // #247 说话人卡（对齐原版 SpeakerOptions / ClassModeSlider）：区分说话人与认人、临时不区分、课堂模式、培训专题入口
    SectionCard({ title: '区分说话人与认人', hint: '原话标出谁在说；课堂/讲座可临时不区分' }) {
      Row({ space: 10 }) {
        Text(this.separateSpeakers ? '原话标出谁在说，认出“我”和已命名的人' : '原话不标是谁说的，转写更快、更省电；多人同时在场时，其他人的话可能漏转')
          .fontSize(11).fontColor(AppColors.sub).layoutWeight(1).lineHeight(17)
        Toggle({ type: ToggleType.Switch, isOn: this.separateSpeakers })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            this.toggleSeparateSpeakers(on);
          })
      }.width('100%')
      if (this.separateSpeakers) {
        Divider().color(AppColors.line)
        Column({ space: 6 }) {
          Text('临时不区分说话人').fontSize(12).fontColor(AppColors.text).width('100%')
          if (this.classModeUntil !== 0) {
            // 原版 SpeakerOptions：课堂模式已并进培训专题，升级前开着的仍可在这里看到并结束。
            Text(this.classModeLine()).fontSize(11).fontColor(AppColors.primary).width('100%').lineHeight(17)
            Button('结束课堂模式').height(34).fontSize(12).width('100%')
              .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(17)
              .onClick(() => {
                this.endClassMode();
              })
          } else {
            Text('上课、听讲座时开始一个“培训”专题：这段时间不分人，结束后出培训笔记')
              .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(15)
            Text('开始培训专题 ›').fontSize(12).fontColor(AppColors.blue).width('100%')
              .onClick(() => {
                this.startTrainingTopic();
              })
          }
        }.width('100%').alignItems(HorizontalAlign.Start)
      }
    }

    SectionCard({ title: '转写热词', hint: '一行一个，最多 200 个' }) {
      TextArea({ text: $$this.hotwords, placeholder: '例如：\n珠小海\n香山湖\n坚果云' })
        .height(104).width('100%').fontSize(13)
        .fontColor(AppColors.text).placeholderColor(AppColors.faint)
        .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(12)
      Row({ space: 8 }) {
        Text(`${Hotwords.parse(this.hotwords).length}/200`).fontSize(10).fontColor(AppColors.faint)
        Blank()
        Button('保存热词').height(32).fontSize(12)
          .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(16)
          .onClick(() => {
            this.saveHotwords();
          })
      }.width('100%')
      if (this.autoHotwords !== '') {
        Column({ space: 3 }) {
          Text('自动带上（来自声纹人物，不含“我”）').fontSize(10).fontColor(AppColors.faint)
          Text(this.autoHotwords).fontSize(12).fontColor(AppColors.sub).width('100%').lineHeight(18)
        }.width('100%').alignItems(HorizontalAlign.Start).margin({ top: 2 })
      }
      Divider().color(AppColors.line)
      Row({ space: 10 }) {
        this.settingLabel('热词同音纠正', '按读音把近音词改回热词，常用词和歧义一律不动；默认开')
        Toggle({ type: ToggleType.Switch, isOn: this.hotwordFix })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            this.hotwordFix = on;
            const ctx = getContext() as common.UIAbilityContext;
            Settings.saveHotwordFix(ctx, on);
            this.msg = on ? '已开启热词同音纠正（下一次转写生效）' : '已关闭热词同音纠正';
          })
      }.width('100%')
    }
  }

  /** #247 自定义请求头编辑器（对齐原版 HeadersEditor；豆包与自建各存一组，值只在本机私有文件）。 */
  @Builder
  transcribeHeadersCard() {
    Column({ space: 8 }) {
      Divider().color(AppColors.line)
      Row({ space: 8 }) {
        Text(this.hdrOpen ? '自定义请求头 ⌄'
          : (this.hdrRows.length > 0 ? `自定义请求头：${this.hdrRows.length} 项 ›` : '自定义请求头（可选）›'))
          .fontSize(12).fontColor(AppColors.text).layoutWeight(1)
        Text(this.hdrDirty ? '未保存' : '').fontSize(10).fontColor(AppColors.danger)
      }.width('100%')
        .onClick(() => {
          this.hdrOpen = !this.hdrOpen;
        })
      if (this.hdrOpen) {
        if (this.hdrRows.length === 0) {
          Text('暂无自定义请求头').fontSize(10).fontColor(AppColors.faint).width('100%')
        }
        ForEach(this.hdrRows, (item: HeaderDraft, i: number) => {
          Row({ space: 6 }) {
            TextInput({ placeholder: '名称', text: item.name })
              .height(32).width('31%').fontSize(12).type(InputType.Normal)
              .fontColor(AppColors.text).placeholderColor(AppColors.faint)
              .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(8)
              .onChange((v: string) => {
                this.setHdrCell(i, v, item.value);
              })
            TextInput({ placeholder: '值', text: item.value })
              .height(32).layoutWeight(1).fontSize(12)
              .type(item.reveal ? InputType.Normal : InputType.Password)
              .fontColor(AppColors.text).placeholderColor(AppColors.faint)
              .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(8)
              .onChange((v: string) => {
                this.setHdrCell(i, item.name, v);
              })
            Text(item.reveal ? '藏' : '看').fontSize(11).fontColor(AppColors.blue)
              .padding({ left: 6, right: 6, top: 6, bottom: 6 })
              .onClick(() => {
                this.toggleHdrReveal(i);
              })
            Text('✕').fontSize(12).fontColor(AppColors.danger).padding({ left: 4, right: 4, top: 6, bottom: 6 })
              .onClick(() => {
                this.removeHdrRow(i);
              })
          }.width('100%')
        }, (item: HeaderDraft, i: number) => `hdr_${i}`)
        Row({ space: 8 }) {
          Text('+ 添加一项').fontSize(12).fontColor(AppColors.blue)
            .onClick(() => {
              this.addHdrRow();
            })
          Blank()
          if (this.hdrDirty) {
            Button('保存请求头').height(30).fontSize(11)
              .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(15)
              .onClick(() => {
                this.saveHeaders();
              })
          }
        }.width('100%')
        if (this.hdrMsg !== '') {
          Text(this.hdrMsg).fontSize(10).fontColor(AppColors.sub).width('100%')
        }
        Text('值里可能有密钥：只存在本机应用私有目录，不随安装包、备份或导出携带。填了 Authorization 就不再自动加密钥。')
          .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(15)
      }
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  private refreshModelUi(ctx: common.UIAbilityContext): void {
    Providers.load(ctx);
    this.pvRows = Providers.ordered();
    this.pvFailover = AppFlags.digestFailover;
    this.includeSituation = AppFlags.includeSituation;
    this.modelSummary = Digest.providerSummary();
    this.pvLastSwitch = Providers.lastSwitchText();
    try {
      const st: UsageStats = Usage.stats(ctx, Date.now());
      this.usageToday = st.today;
      this.usageWeek = st.week;
      this.usage30d = st.days30;
      this.usageDaily30 = st.last30;
    } catch (e) {
    }
  }

  private pvIsPrimary(r: ProviderRec): boolean {
    return this.pvRows.length > 0 && this.pvRows[0].id === r.id;
  }

  private pvModelLine(r: ProviderRec, idx: number): string {
    if (!this.pvFailover) {
      return r.model;
    }
    if (idx === 1) {
      return `${r.model} · 备用 1`;
    }
    if (idx === 2) {
      return `${r.model} · 备用 2`;
    }
    return r.model;
  }

  private pvFailoverHint(): string {
    if (!this.pvFailover) {
      return '已关闭：只用当前模型';
    }
    if (this.pvRows.length < 2) {
      return '再添加一个服务商并填好密钥，就能当备用';
    }
    return '当前模型断网、出错、余额不足或密钥失效时，按顺序换用备用模型。这时内容会发给备用服务商。';
  }

  private pvPick(ctx: common.UIAbilityContext, r: ProviderRec): void {
    if (this.pvIsPrimary(r)) {
      return;
    }
    Providers.setPrimary(ctx, r.id);
    Digest.refreshProviders(ctx);
    this.refreshModelUi(ctx);
    this.msg = `已切换主用模型：${r.name}`;
  }

  private pvMoveUp(ctx: common.UIAbilityContext, r: ProviderRec): void {
    if (Providers.moveUp(ctx, r.id)) {
      Digest.refreshProviders(ctx);
      this.refreshModelUi(ctx);
      this.msg = `已上移备用模型：${r.name}`;
    }
  }

  private pvOpenEdit(r: ProviderRec): void {
    this.pvEditId = r.id;
    this.pvDraft = false;
    this.pvName = r.name;
    this.pvBaseUrl = r.baseUrl;
    this.pvModel = r.model;
    this.pvKey = r.apiKey;
    this.pvTestMsg = '';
  }

  private pvOpenAdd(ctx: common.UIAbilityContext): void {
    this.pvEditId = Providers.addCustom(ctx).id;
    this.pvDraft = true;
    this.pvName = '';
    this.pvBaseUrl = '';
    this.pvModel = '';
    this.pvKey = '';
    this.pvTestMsg = '';
  }

  private pvCancelEdit(): void {
    this.pvEditId = '';
    this.pvDraft = false;
    this.pvTestMsg = '';
  }

  private pvDraftRec(): ProviderRec {
    const old: ProviderRec | undefined = Providers.byId(this.pvEditId);
    return {
      id: this.pvEditId, name: this.pvName, baseUrl: this.pvBaseUrl,
      apiKey: this.pvKey, model: this.pvModel,
      enabled: old !== undefined ? old.enabled : true,
    };
  }

  private async pvTest(ctx: common.UIAbilityContext): Promise<void> {
    const rec: ProviderRec = this.pvDraftRec();
    if (rec.name.trim() === '' || rec.baseUrl.trim() === '' || rec.model.trim() === '' ||
      rec.apiKey.trim() === '') {
      this.pvTestMsg = '先把名称、接口地址、模型名和密钥填完整';
      return;
    }
    this.pvTesting = true;
    this.pvTestMsg = '正在测试连接…';
    try {
      const r = await Providers.test(rec);
      this.pvTestMsg = r.ok ? `测连通成功：${r.msg}` : `测连通失败：${r.msg}`;
    } catch (e) {
      this.pvTestMsg = `测连通失败：${e}`;
    }
    this.pvTesting = false;
  }

  private pvSave(ctx: common.UIAbilityContext): void {
    const rec: ProviderRec = this.pvDraftRec();
    if (!Providers.upsert(ctx, rec)) {
      this.pvTestMsg = '请填完整：名称、http(s) 接口地址、模型名和密钥';
      return;
    }
    if (this.pvRows.length === 0 || this.pvDraft && Providers.primary === '') {
      Providers.setPrimary(ctx, rec.id);
    }
    Digest.refreshProviders(ctx);
    this.refreshModelUi(ctx);
    this.msg = this.pvDraft ? `已添加服务商：${rec.name.trim()}` : `已保存服务商：${rec.name.trim()}`;
    this.pvCancelEdit();
  }

  private pvRemove(ctx: common.UIAbilityContext): void {
    if (this.pvDraft) {
      this.pvCancelEdit();
      return;
    }
    const name: string = this.pvName;
    if (Providers.remove(ctx, this.pvEditId)) {
      Digest.refreshProviders(ctx);
      this.refreshModelUi(ctx);
      this.msg = `已删除服务商：${name}`;
      this.pvCancelEdit();
    }
  }

  private pvFailoverChange(ctx: common.UIAbilityContext, on: boolean): void {
    Settings.saveDigestFailover(ctx, on);
    this.pvFailover = on;
    Digest.refreshProviders(ctx);
    this.refreshModelUi(ctx);
    this.msg = on ? '已开启自动换备用' : '已关闭自动换备用，只用当前模型';
  }

  private curUsage(): UsageWindow {
    if (this.usageRange === 0) {
      return this.usageToday;
    }
    if (this.usageRange === 1) {
      return this.usageWeek;
    }
    return this.usage30d;
  }

  private usageMax(): number {
    let m: number = 1;
    for (let i = 0; i < this.usageDaily30.length; i++) {
      if (this.usageDaily30[i] > m) {
        m = this.usageDaily30[i];
      }
    }
    return m;
  }

  private usageBarHeight(v: number): number {
    if (v <= 0) {
      return 3;
    }
    const h: number = Math.round(v / this.usageMax() * 54);
    return h < 5 ? 5 : h;
  }

  private usagePct(p: UsagePurpose): number {
    const total: number = this.curUsage().tokens;
    return total > 0 ? Math.round(p.tokens * 100 / total) : 0;
  }

  @Builder
  providerEditPanel() {
    Column({ space: 8 }) {
      Text(this.pvDraft ? '添加服务商' : `编辑 ${this.pvName}`)
        .fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.text).width('100%')
      Text('名称').fontSize(10).fontColor(AppColors.sub).width('100%')
      TextInput({ placeholder: '例如 MiniMax / 火山方舟', text: this.pvName })
        .height(36).width('100%').fontSize(13).fontColor(AppColors.text)
        .placeholderColor(AppColors.faint).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
        .onChange((v: string) => {
          this.pvName = v;
        })
      Text('接口地址').fontSize(10).fontColor(AppColors.sub).width('100%')
      TextInput({ placeholder: 'https://…/v1', text: this.pvBaseUrl })
        .height(36).width('100%').fontSize(13).fontColor(AppColors.text)
        .placeholderColor(AppColors.faint).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
        .onChange((v: string) => {
          this.pvBaseUrl = v;
        })
      Text('模型名').fontSize(10).fontColor(AppColors.sub).width('100%')
      TextInput({ placeholder: '模型 ID', text: this.pvModel })
        .height(36).width('100%').fontSize(13).fontColor(AppColors.text)
        .placeholderColor(AppColors.faint).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
        .onChange((v: string) => {
          this.pvModel = v;
        })
      Text('API Key').fontSize(10).fontColor(AppColors.sub).width('100%')
      TextInput({ placeholder: '只保存在本机应用私有目录', text: this.pvKey })
        .height(36).width('100%').fontSize(13).type(InputType.Password)
        .fontColor(AppColors.text).placeholderColor(AppColors.faint)
        .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
        .onChange((v: string) => {
          this.pvKey = v;
        })
      Row({ space: 8 }) {
        Button(this.pvTesting ? '测试中…' : '测连通').height(34).layoutWeight(1).fontSize(12)
          .enabled(!this.pvTesting).backgroundColor(AppColors.card).fontColor(AppColors.text)
          .borderRadius(17).onClick(() => {
            const ctx = getContext() as common.UIAbilityContext;
            this.pvTest(ctx);
          })
        Button('取消').height(34).layoutWeight(1).fontSize(12)
          .backgroundColor(AppColors.card).fontColor(AppColors.sub)
          .borderRadius(17).onClick(() => {
            this.pvCancelEdit();
          })
        Button('保存').height(34).layoutWeight(1).fontSize(12)
          .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent)
          .borderRadius(17).onClick(() => {
            const ctx = getContext() as common.UIAbilityContext;
            this.pvSave(ctx);
          })
      }.width('100%')
      if (this.pvEditId !== '' && !this.pvDraft) {
        Text('删除这个服务商').fontSize(11).fontColor(AppColors.danger).width('100%')
          .onClick(() => {
            const ctx = getContext() as common.UIAbilityContext;
            this.pvRemove(ctx);
          })
      }
      if (this.pvTestMsg !== '') {
        Text(this.pvTestMsg).fontSize(10).fontColor(AppColors.sub).width('100%').lineHeight(16)
      }
    }.width('100%').padding(12).backgroundColor(AppColors.cardSoft).borderRadius(14)
  }

  @Builder
  usageCard() {
    SectionCard({ title: '用量', hint: '只统计用自己密钥的调用' }) {
      Row({ space: 6 }) {
        Button('今天').layoutWeight(1).height(30).fontSize(11)
          .backgroundColor(this.usageRange === 0 ? AppColors.primary : AppColors.cardSoft)
          .fontColor(this.usageRange === 0 ? AppColors.onAccent : AppColors.sub).borderRadius(15)
          .onClick(() => {
            this.usageRange = 0;
          })
        Button('本周').layoutWeight(1).height(30).fontSize(11)
          .backgroundColor(this.usageRange === 1 ? AppColors.primary : AppColors.cardSoft)
          .fontColor(this.usageRange === 1 ? AppColors.onAccent : AppColors.sub).borderRadius(15)
          .onClick(() => {
            this.usageRange = 1;
          })
        Button('30 天').layoutWeight(1).height(30).fontSize(11)
          .backgroundColor(this.usageRange === 2 ? AppColors.primary : AppColors.cardSoft)
          .fontColor(this.usageRange === 2 ? AppColors.onAccent : AppColors.sub).borderRadius(15)
          .onClick(() => {
            this.usageRange = 2;
          })
      }.width('100%')
      Text(`${Usage.tokensText(this.curUsage().tokens)} token · ${this.curUsage().calls} 次`)
        .fontSize(20).fontWeight(FontWeight.Medium).fontColor(AppColors.text).width('100%')
      Text(`输入 ${Usage.tokensText(this.curUsage().prompt)} · 输出 ${Usage.tokensText(this.curUsage().completion)}`)
        .fontSize(11).fontColor(AppColors.sub).width('100%')
      if (this.curUsage().purposes.length > 0) {
        Row() {
          ForEach(this.curUsage().purposes, (p: UsagePurpose) => {
            Row().height(10).layoutWeight(p.tokens > 0 ? p.tokens : 1)
              .backgroundColor(Usage.purposeColor(p.name))
          }, (p: UsagePurpose) => p.name)
        }.width('100%').height(10).borderRadius(5)
        Column({ space: 4 }) {
          ForEach(this.curUsage().purposes, (p: UsagePurpose) => {
            Row({ space: 6 }) {
              Row().width(8).height(8).borderRadius(4).backgroundColor(Usage.purposeColor(p.name))
              Text(p.name).fontSize(11).fontColor(AppColors.text).layoutWeight(1)
              Text(`${Usage.tokensText(p.tokens)} · ${this.usagePct(p)}%`)
                .fontSize(11).fontColor(AppColors.sub)
            }.width('100%')
          }, (p: UsagePurpose) => `u-${this.usageRange}-${p.name}`)
        }.width('100%')
      } else {
        Text('这段时间还没有 token 用量').fontSize(11).fontColor(AppColors.faint).width('100%')
      }
      Divider().color(AppColors.line)
      Text('近 30 天').fontSize(11).fontColor(AppColors.sub).width('100%')
      Row({ space: 2 }) {
        ForEach(this.usageDaily30, (v: number, i: number) => {
          Row().layoutWeight(1).height(this.usageBarHeight(v))
            .backgroundColor(i === this.usageDaily30.length - 1 ? AppColors.primary
              : (v > 0 ? AppColors.primarySoft : AppColors.cardSoft))
            .borderRadius(2)
        }, (v: number, i: number) => `d-${i}-${v}`)
      }.width('100%').height(56).alignItems(VerticalAlign.Bottom)
      Text('只统计用自己密钥的调用；自动寻物与时间线共用一次整理，用量计入“整理”。')
        .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(15)
    }
  }

  @Builder
  modelPage() {
    SectionCard({ title: '整理用的大模型', hint: '点一下切换；整理、问问、回顾都用当前这个，技能可以另选。', stacked: true }) {
      if (this.pvRows.length === 0) {
        Text('还没有可用的服务商，点下面“添加服务商”填一个。')
          .fontSize(12).fontColor(AppColors.sub).width('100%')
      }
      ForEach(this.pvRows, (r: ProviderRec, idx: number) => {
        Column({ space: 4 }) {
          if (idx > 0) {
            Divider().color(AppColors.line)
          }
          Row({ space: 8 }) {
            Row({ space: 10 }) {
              Text(this.pvIsPrimary(r) ? '●' : '○')
                .fontSize(16).fontColor(this.pvIsPrimary(r) ? AppColors.primary : AppColors.faint)
              Column({ space: 2 }) {
                Text(r.name).fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
                Text(this.pvModelLine(r, idx)).fontSize(10).fontColor(AppColors.sub)
              }.alignItems(HorizontalAlign.Start).layoutWeight(1)
            }.layoutWeight(1).onClick(() => {
              const ctx = getContext() as common.UIAbilityContext;
              this.pvPick(ctx, r);
            })
            if (this.pvFailover && idx > 1) {
              Text('上移').fontSize(11).fontColor(AppColors.primary)
                .padding({ left: 6, right: 6, top: 4, bottom: 4 })
                .onClick(() => {
                  const ctx = getContext() as common.UIAbilityContext;
                  this.pvMoveUp(ctx, r);
                })
            }
            Text('编辑').fontSize(11).fontColor(AppColors.primary)
              .padding({ left: 6, right: 6, top: 4, bottom: 4 })
              .onClick(() => {
                this.pvOpenEdit(r);
              })
          }.width('100%').height(44)
        }.width('100%')
      }, (r: ProviderRec, idx: number) =>
        `${r.id}-${idx}-${this.pvIsPrimary(r) ? 1 : 0}-${this.pvEditId === r.id ? 1 : 0}-${this.pvFailover ? 1 : 0}`)
      if (this.pvEditId !== '') {
        this.providerEditPanel()
      }
      Button('＋ 添加服务商').width('100%').height(36).fontSize(12)
        .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(18)
        .onClick(() => {
          const ctx = getContext() as common.UIAbilityContext;
          this.pvOpenAdd(ctx);
        })
      Divider().color(AppColors.line)
      Row({ space: 10 }) {
        // #246：提示文案随 pvFailover 变化，必须在这里直接读状态；@Builder 按值传参不会刷新。
        Column({ space: 2 }) {
          Text('出问题时自动换备用').fontSize(13).fontColor(AppColors.text).width('100%')
          Text(this.pvFailoverHint()).fontSize(10).fontColor(AppColors.sub).width('100%').lineHeight(16)
        }.layoutWeight(1).alignItems(HorizontalAlign.Start)
        Toggle({ type: ToggleType.Switch, isOn: this.pvFailover })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            if (on === this.pvFailover) {
              return;
            }
            const ctx = getContext() as common.UIAbilityContext;
            this.pvFailoverChange(ctx, on);
          })
      }.width('100%')
      if (this.pvFailover && this.pvLastSwitch !== '') {
        Text(this.pvLastSwitch).fontSize(10).fontColor(AppColors.amber).width('100%').lineHeight(16)
      }
      Text('密钥只保存在本机应用私有目录；备份设置时不包含 provider 密钥。')
        .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(15)
    }

    SectionCard({ title: '什么时候整理', hint: '把转写好的原话整理成一件件事。', stacked: true }) {
      Text('多久转写一次，另外设置 ›').fontSize(11).fontColor(AppColors.primary).width('100%')
        .onClick(() => {
          this.page = 'transcript';
        })
      Divider().color(AppColors.line)
      Row({ space: 10 }) {
        this.settingLabel('停录自动整理', '每次停录后整理当天内容')
        Toggle({ type: ToggleType.Switch, isOn: this.autoDigest })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            this.autoDigest = on;
            const ctx = getContext() as common.UIAbilityContext;
            Settings.saveAutoDigest(ctx, on);
            this.msg = on ? '已开启：每次停录后自动整理当天内容' : '已关闭停录自动整理';
          })
      }.width('100%')
      Divider().color(AppColors.line)
      Row({ space: 10 }) {
        this.settingLabel('定时整理', '按间隔或每天固定时间点')
        Toggle({ type: ToggleType.Switch, isOn: this.autoDigestTimer })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            this.autoDigestTimer = on;
            const ctx = getContext() as common.UIAbilityContext;
            Settings.saveAutoDigestTimer(ctx, on);
            this.msg = on ? '已开启定时整理：按下面设置执行（App 存活时）' : '已关闭定时整理';
          })
      }.width('100%')
      if (this.autoDigestTimer) {
        Row({ space: 6 }) {
          Button('按间隔').layoutWeight(1).height(32).fontSize(11)
            .backgroundColor(this.digestMode === 'interval' ? AppColors.primary : AppColors.cardSoft)
            .fontColor(this.digestMode === 'interval' ? AppColors.onAccent : AppColors.sub).borderRadius(16)
            .onClick(() => {
              this.digestMode = 'interval';
              const ctx = getContext() as common.UIAbilityContext;
              Settings.saveAutoDigestMode(ctx, 'interval');
              Settings.saveAutoDigestLastAt(ctx, Date.now());
              this.msg = '整理时机：按间隔';
            })
          Button('按时间点').layoutWeight(1).height(32).fontSize(11)
            .backgroundColor(this.digestMode === 'time' ? AppColors.primary : AppColors.cardSoft)
            .fontColor(this.digestMode === 'time' ? AppColors.onAccent : AppColors.sub).borderRadius(16)
            .onClick(() => {
              this.digestMode = 'time';
              const ctx = getContext() as common.UIAbilityContext;
              Settings.saveAutoDigestMode(ctx, 'time');
              Settings.saveAutoDigestLastAt(ctx, Date.now());
              this.msg = '整理时机：按每日时间点';
            })
        }.width('100%')
        if (this.digestMode === 'interval') {
          Row({ space: 8 }) {
            Text('多久整理一次').fontSize(12).fontColor(AppColors.sub).width(104)
            TextInput({ placeholder: '30', text: `${this.digestInterval}` })
              .height(36).layoutWeight(1).fontSize(13).type(InputType.Number)
              .fontColor(AppColors.text).placeholderColor(AppColors.faint)
              .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
              .onChange((v: string) => {
                const n: number = Number.parseInt(v, 10);
                if (Number.isNaN(n)) {
                  return;
                }
                this.digestInterval = Settings.clampInterval(n);
                const ctx = getContext() as common.UIAbilityContext;
                Settings.saveAutoDigestInterval(ctx, this.digestInterval);
              })
            Text('分钟').fontSize(12).fontColor(AppColors.sub)
          }.width('100%')
          Row({ space: 6 }) {
            ForEach(DIGEST_INTERVAL_PRESETS, (m: number) => {
              Button(`${m} 分钟`).layoutWeight(1).height(30).fontSize(11)
                .backgroundColor(this.digestInterval === m ? AppColors.primary : AppColors.cardSoft)
                .fontColor(this.digestInterval === m ? AppColors.onAccent : AppColors.sub).borderRadius(15)
                .onClick(() => {
                  this.digestInterval = Settings.clampInterval(m);
                  const ctx = getContext() as common.UIAbilityContext;
                  Settings.saveAutoDigestInterval(ctx, this.digestInterval);
                  this.msg = `整理间隔：每 ${this.digestInterval} 分钟`;
                })
            }, (m: number) => `${m}`)
          }.width('100%')
          Text(`范围 ${DIGEST_INTERVAL_MIN}～${DIGEST_INTERVAL_MAX} 分钟。`)
            .fontSize(10).fontColor(AppColors.faint).width('100%')
          Text('整理要等转写完成；转写间隔比整理长时，以转写为准。')
            .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(16)
        } else {
          Row({ space: 8 }) {
            Text('每天几点').fontSize(12).fontColor(AppColors.sub).width(104)
            TextInput({ placeholder: '22:30, 08:00', text: this.digestTimes })
              .height(36).layoutWeight(1).fontSize(13)
              .fontColor(AppColors.text).placeholderColor(AppColors.faint)
              .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
              .onChange((v: string) => {
                this.digestTimes = v;
                const ctx = getContext() as common.UIAbilityContext;
                Settings.saveAutoDigestTimes(ctx, v);
              })
          }.width('100%')
          Text('可填多个时间，用中文或英文逗号分隔；到点整理，错过了不补，等下一个时间点。')
            .fontSize(10).fontColor(AppColors.faint).width('100%')
        }
      }
      Divider().color(AppColors.line)
      Column({ space: 8 }) {
        Text('停多久算说完了').fontSize(13).fontColor(AppColors.text).width('100%')
        Row({ space: 6 }) {
          ForEach(DIGEST_PAUSE_PRESETS, (m: number) => {
            Button(`${m} 分钟`).layoutWeight(1).height(32).fontSize(11)
              .backgroundColor(this.digestPause === m ? AppColors.primary : AppColors.cardSoft)
              .fontColor(this.digestPause === m ? AppColors.onAccent : AppColors.sub).borderRadius(16)
              .onClick(() => {
                this.digestPause = Settings.cleanDigestPause(m);
                const ctx = getContext() as common.UIAbilityContext;
                Settings.saveDigestPause(ctx, this.digestPause);
                this.msg = `停 ${this.digestPause} 分钟以上就算前面那段对话结束`;
              })
          }, (m: number) => `p${m}`)
        }.width('100%')
        Text(`两句话之间停了 ${this.digestPause} 分钟以上，就算前面那段对话结束。`)
          .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(16)
      }.width('100%').alignItems(HorizontalAlign.Start)
      Divider().color(AppColors.line)
      Column({ space: 8 }) {
        Text('一直在说时，最多等多久').fontSize(13).fontColor(AppColors.text).width('100%')
        Row({ space: 6 }) {
          ForEach(DIGEST_MAX_WAIT_PRESETS, (m: number) => {
            Button(maxWaitLabel(m)).layoutWeight(1).height(32).fontSize(11)
              .backgroundColor(this.digestMaxWait === m ? AppColors.primary : AppColors.cardSoft)
              .fontColor(this.digestMaxWait === m ? AppColors.onAccent : AppColors.sub).borderRadius(16)
              .onClick(() => {
                this.digestMaxWait = Settings.cleanDigestMaxWait(m);
                const ctx = getContext() as common.UIAbilityContext;
                Settings.saveDigestMaxWait(ctx, this.digestMaxWait);
                this.msg = `整理最长等待：${maxWaitLabel(this.digestMaxWait)}`;
              })
          }, (m: number) => `w${m}`)
        }.width('100%')
        Text(`对话超过 ${maxWaitLabel(this.digestMaxWait)} 还没结束，就在前面找个停顿切开，先整理前半截。`)
          .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(16)
        Text('想马上看结果，在“今天”页点“现在整理”。新内容很少时会先攒着，等说稳或到间隔再整理。每日回顾、每周回顾生成前会先整理一次。')
          .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(16)
      }.width('100%').alignItems(HorizontalAlign.Start)
      Divider().color(AppColors.line)
      Column({ space: 4 }) {
        Row({ space: 10 }) {
          this.settingLabel('整理前先思考',
            '建议打开：待办更准，不会把想法、决定或别人的事当成待办。费用约为不开时的 2～3 倍，整理也更慢。官方服务不受这个开关影响。')
          Toggle({ type: ToggleType.Switch, isOn: this.digestDeepThinking })
            .selectedColor(AppColors.primary)
            .width(50).height(30)
            .onChange((on: boolean) => {
              this.digestDeepThinking = on;
              const ctx = getContext() as common.UIAbilityContext;
              Settings.saveDigestDeepThinking(ctx, on);
              this.msg = on ? '已开启整理前先思考（下一次整理生效）' : '已关闭整理前先思考';
            })
        }.width('100%')
        Text('这个开关支持 DeepSeek、火山方舟、阿里云百炼的千问 Flash 和 Plus、硅基流动；其他服务按它自己的默认。')
          .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(16)
      }.width('100%')
      Divider().color(AppColors.line)
      Row({ space: 10 }) {
        this.settingLabel('整理时参考地点和环境音', '把当时的位置和环境声音作为整理参考；关掉后只整理原话')
        Toggle({ type: ToggleType.Switch, isOn: this.includeSituation })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            this.includeSituation = on;
            const ctx = getContext() as common.UIAbilityContext;
            Settings.saveIncludeSituation(ctx, on);
            this.msg = on ? '已开启整理时参考地点和环境音' : '已关闭整理时参考地点和环境音';
          })
      }.width('100%')
      Row({ space: 16 }) {
        Text('地点足迹 ›').fontSize(11).fontColor(AppColors.primary).onClick(() => {
          this.page = 'location';
        })
        Text('环境声音 ›').fontSize(11).fontColor(AppColors.primary).onClick(() => {
          this.page = 'env';
        })
      }.width('100%')
    }

    this.usageCard()
  }

  /** #242 整理技能页（对齐原版 SkillsPage）：列表 / 详情 / 编辑三个视图，都在「整理技能」二级页内。 */
  @Builder
  skillsPage() {
    if (this.skillEditOpen) {
      this.skillEditPage()
    } else if (this.basicSkillId !== '') {
      this.basicSkillPage()
    } else if (this.skillDetailId !== '' && this.skillDetail !== undefined) {
      this.skillDetailPage()
    } else {
      this.skillsListPage()
    }
  }

  private det(): SkillDef {
    return this.skillDetail as SkillDef;
  }

  @Builder
  skillsListPage() {
    SectionCard({ title: '整理技能', hint: '开哪些由你决定' }) {
      Column({ space: 10 }) {
        Text('涛声会做的这些事，由你决定开哪些。每张卡都会放进“记忆”的当天里。')
          .fontSize(11).fontColor(AppColors.sub).width('100%').lineHeight(16)
        Text('基础').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.sub).width('100%')
        Column({ space: 8 }) {
          this.skillBasicRow('时间线整理', '把说过的话整理成一件件事，并提取待办、灵感等', '一直开着', 'timeline')
          this.skillBasicRow('每日回顾', '每晚把一天整理成一页回顾', '一直开着', 'review')
          this.skillBasicRow('问问', '打字问你的记忆，回答附原话出处', '在“问问”页', 'ask')
          Row({ space: 8 }) {
            Column({ space: 2 }) {
              Text('我的整理规则').fontSize(13).fontColor(AppColors.text)
              Text('补充你自己的提取口径，比如哪些算待办、哪些不用记').fontSize(10).fontColor(AppColors.faint)
            }.alignItems(HorizontalAlign.Start).layoutWeight(1)
            Text(this.rulesSummary()).fontSize(11).fontColor(AppColors.sub)
            Text('›').fontSize(15).fontColor(AppColors.faint)
          }.width('100%')
            .onClick(() => {
              this.page = 'rules';
            })
        }.width('100%').padding(12).backgroundColor(AppColors.cardSoft).borderRadius(14)

        Text('技能').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.sub).width('100%')
          .margin({ top: 4 })
        ForEach(this.skillList, (d: SkillDef) => {
          Row({ space: 10 }) {
            SkillIcon({ icon: d.icon, sizeVp: 36 })
            Column({ space: 3 }) {
              Row({ space: 6 }) {
                Text(d.name).fontSize(14).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
                if (d.origin === 'Mine') {
                  Text('我的').fontSize(9).fontColor(AppColors.primary)
                    .padding({ left: 5, right: 5, top: 1, bottom: 1 })
                    .backgroundColor(AppColors.primarySoft).borderRadius(6)
                }
              }.alignItems(VerticalAlign.Center)
              Text(d.summary).fontSize(11).fontColor(AppColors.sub).lineHeight(16).maxLines(2)
                .textOverflow({ overflow: TextOverflow.Ellipsis })
              Text(`${Skills.triggerText(d)} · ${d.fields.map((f: SkillFieldDef) => f.label).join('、')}`)
                .fontSize(10).fontColor(AppColors.faint).lineHeight(15).maxLines(2)
                .textOverflow({ overflow: TextOverflow.Ellipsis })
            }.alignItems(HorizontalAlign.Start).layoutWeight(1)
            Toggle({ type: ToggleType.Switch, isOn: d.enabled })
              .selectedColor(AppColors.primary)
              .width(50).height(30)
              .onChange((on: boolean) => {
                if (on !== d.enabled) {
                  this.skillSetEnable(d.id, on);
                }
              })
          }.width('100%').padding(12).backgroundColor(AppColors.cardSoft).borderRadius(14)
            .alignItems(VerticalAlign.Top)
            .onClick(() => {
              this.openSkillDetail(d.id);
            })
        }, (d: SkillDef) => `sk_${d.id}_${d.enabled ? 1 : 0}_${d.version}_${this.skillListMsg}`)

        Button('＋ 新建技能').height(36).width('100%').fontSize(12)
          .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(18)
          .onClick(() => {
            this.skillListMsg = '';
            this.startSkillEdit('', true);
          })
        if (this.skillListMsg !== '') {
          Text(this.skillListMsg).fontSize(11).fontColor(AppColors.primary).width('100%')
        }
        Text('也可以点进任一技能，“改卡片和设置”会复制一份我的版本再改，官方原版不动。')
          .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(16)
      }.width('100%').alignItems(HorizontalAlign.Start)
    }
  }

  
  /**
   * 基础技能详情（对齐原版 corePage）：
   * 时间线整理/每日回顾/问问都能点进来；每日回顾带自动回顾设置，三者都可改自己的提示词。
   */
  @Builder
  basicSkillPage() {
    if (this.basicSkillId === 'review') {
      this.reviewPage()
    }
    SectionCard({ title: '说明', hint: this.basicSkillId === 'ask' ? '在「问问」页使用' : '常用基础技能' }) {
      Text(this.basicSkillId === 'review'
        ? '每晚把一天整理成一页回顾：当天没整理过会先整理，再生成回顾文档并随推送带走。'
        : (this.basicSkillId === 'ask'
          ? '打字问你的记忆，回答附原话出处；涉及用户经历必须查证，查不到会直接说没找到。'
          : '把说过的话整理成一件件事（时间线、待办、灵感、决定等），并提取待办项；一直开着。'))
        .fontSize(12).fontColor(AppColors.sub).width('100%').lineHeight(19)
      if (this.basicSkillId === 'ask') {
        Text('想直接提问，回首页底部点「问问」。')
          .fontSize(11).fontColor(AppColors.faint).width('100%').lineHeight(16)
      }
    }
    Column({ space: 8 }) {
      Row({ space: 8 }) {
        Text(this.basicPromptTitle()).fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
        Blank()
        Text(this.basicPromptOpen ? '收起' : '改 ›').fontSize(12).fontColor(AppColors.primary)
          .padding({ left: 8, right: 8, top: 4, bottom: 4 })
          .onClick(() => {
            this.basicPromptOpen = !this.basicPromptOpen;
            if (this.basicPromptOpen) {
              this.basicPromptText = this.basicPromptView;
            }
          })
      }.width('100%').alignItems(VerticalAlign.Center)
      if (!this.basicPromptOpen) {
        Text(this.basicPromptView).fontSize(12).fontColor(AppColors.sub).width('100%').lineHeight(19).maxLines(5)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
      } else {
        TextArea({ text: $$this.basicPromptText, placeholder: '写清楚要做什么、怎么整理、哪些不做' })
          .width('100%').height(190).fontSize(13).fontColor(AppColors.text)
          .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(12)
          .onChange((v: string) => {
            this.basicPromptText = v;
          })
        Row({ space: 10 }) {
          Text('恢复默认').fontSize(12).fontColor(AppColors.sub).padding({ left: 12, right: 12, top: 7, bottom: 7 })
            .backgroundColor(AppColors.cardSoft).borderRadius(15)
            .onClick(() => {
              this.basicResetPrompt();
            })
          Blank()
          Text('保存提示词').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.onAccent)
            .padding({ left: 14, right: 14, top: 7, bottom: 7 }).backgroundColor(AppColors.primary).borderRadius(15)
            .onClick(() => {
              this.basicSavePrompt();
            })
        }.width('100%')
      }
      if (this.basicMsg !== '') {
        Text(this.basicMsg).fontSize(11).fontColor(AppColors.primary).width('100%').lineHeight(16)
      }
    }.width('100%').padding(14).backgroundColor(AppColors.card).borderRadius(20).alignItems(HorizontalAlign.Start)
  }

  @Builder
  skillDetailPage() {
    Column({ space: 12 }) {
      // ---- 头部：名字 / 说明 / 总开关 ----
      Column({ space: 8 }) {
        Row({ space: 10 }) {
          SkillIcon({ icon: this.det().icon, sizeVp: 44 })
          Column({ space: 3 }) {
            Text(this.det().name).fontSize(18).fontWeight(FontWeight.Bold).fontColor(AppColors.text)
            Text(this.det().origin === 'Mine' ? '我的版本' : `官方 v${this.det().version}`)
              .fontSize(11).fontColor(AppColors.faint)
          }.alignItems(HorizontalAlign.Start).layoutWeight(1)
          Toggle({ type: ToggleType.Switch, isOn: this.det().enabled })
            .selectedColor(AppColors.primary)
            .width(50).height(30)
            .onChange((on: boolean) => {
              if (on !== this.det().enabled) {
                this.skillSetEnable(this.det().id, on);
              }
            })
        }.width('100%').alignItems(VerticalAlign.Center)
        Text(this.det().summary).fontSize(12).fontColor(AppColors.sub).width('100%').lineHeight(18)
      }.width('100%').padding(14).backgroundColor(AppColors.card).borderRadius(20)

      // ---- 什么时候做（触发） ----
      Column({ space: 10 }) {
        Text('什么时候做').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub).width('100%')
        Text(Skills.triggerText(this.det())).fontSize(14).fontColor(AppColors.text).width('100%')
        if (this.det().triggerType === 'Daily') {
          Row({ space: 8 }) {
            Text('每天').fontSize(13).fontColor(AppColors.text)
            TextInput({ text: $$this.skillTimeText, placeholder: '21:00' })
              .width(90).height(34).fontSize(13).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
              .onChange((v: string) => {
                this.skillTimeText = v;
              })
            Text('开始').fontSize(13).fontColor(AppColors.text)
            Blank()
            Text('保存').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
              .padding({ left: 12, right: 12, top: 6, bottom: 6 })
              .backgroundColor(AppColors.primarySoft).borderRadius(14)
              .onClick(() => {
                this.skillSaveSchedule();
              })
          }.width('100%').alignItems(VerticalAlign.Center)
          Text('周几做（不选=每天）').fontSize(11).fontColor(AppColors.faint).width('100%')
          Flex({ wrap: FlexWrap.Wrap }) {
            ForEach([1, 2, 3, 4, 5, 6, 7], (wd: number) => {
              Text(['一', '二', '三', '四', '五', '六', '日'][wd - 1])
                .fontSize(12).fontWeight(this.det().weekdays.indexOf(wd) >= 0 ? FontWeight.Medium : FontWeight.Normal)
                .fontColor(this.det().weekdays.indexOf(wd) >= 0 || this.det().weekdays.length === 0
                  ? AppColors.onSelected : AppColors.sub)
                .backgroundColor(this.det().weekdays.indexOf(wd) >= 0 || this.det().weekdays.length === 0
                  ? AppColors.selected : AppColors.cardSoft)
                .width(32).height(32).textAlign(TextAlign.Center).borderRadius(16)
                .onClick(() => {
                  this.skillToggleWeekday(wd);
                })
            }, (wd: number) => `wd_${wd}_${this.det().weekdays.join(',')}`)
          }.width('100%')
        }
        if (this.det().triggerType === 'AfterDigest' && this.det().gate !== null) {
          Text(this.skillGateText()).fontSize(11).fontColor(AppColors.faint).width('100%').lineHeight(16)
        }

      }.width('100%').padding(14).backgroundColor(AppColors.card).borderRadius(20).alignItems(HorizontalAlign.Start)

      // ---- 新卡片推送 ----
      Column({ space: 10 }) {
        Row({ space: 8 }) {
          Column({ space: 2 }) {
            Text('新卡片推送').fontSize(14).fontColor(AppColors.text)
            Text('出卡后发一条系统通知；不在下面时段内不打扰').fontSize(11).fontColor(AppColors.faint)
          }.layoutWeight(1).alignItems(HorizontalAlign.Start)
          Toggle({ type: ToggleType.Switch, isOn: this.det().push })
            .selectedColor(AppColors.primary)
            .width(50).height(30)
            .onChange((on: boolean) => {
              if (on !== this.det().push) {
                this.skillTogglePush(on);
              }
            })
        }.width('100%').alignItems(VerticalAlign.Center)
        if (this.det().push) {
          Row({ space: 6 }) {
            Text('不打扰时段').fontSize(12).fontColor(AppColors.sub)
            TextInput({ text: $$this.skillPushStartText, placeholder: '00:00' })
              .width(74).height(32).fontSize(12).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(9)
              .onChange((v: string) => {
                this.skillPushStartText = v;
              })
            Text('到').fontSize(12).fontColor(AppColors.sub)
            TextInput({ text: $$this.skillPushEndText, placeholder: '08:00' })
              .width(74).height(32).fontSize(12).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(9)
              .onChange((v: string) => {
                this.skillPushEndText = v;
              })
            Text('保存').fontSize(12).fontColor(AppColors.primary).padding({ left: 8, right: 8, top: 6, bottom: 6 })
              .onClick(() => {
                this.skillSavePushWindow();
              })
            Text('全天').fontSize(12).fontColor(AppColors.sub).padding({ left: 4, right: 4, top: 6, bottom: 6 })
              .onClick(() => {
                this.skillClearPushWindow();
              })
          }.width('100%').alignItems(VerticalAlign.Center)
          Text(`当前：${Skills.windowLabel(Skills.pushWindowOf(getContext() as common.UIAbilityContext, this.det().id))}`)
            .fontSize(10).fontColor(AppColors.faint).width('100%')
        }
      }.width('100%').padding(14).backgroundColor(AppColors.card).borderRadius(20).alignItems(HorizontalAlign.Start)

      // ---- 用哪个模型 ----
      Column({ space: 8 }) {
        Text('用哪个模型整理').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub).width('100%')
        Flex({ wrap: FlexWrap.Wrap }) {
          Text('跟随整理模型').fontSize(12)
            .fontColor(this.det().presetId === '' ? AppColors.onSelected : AppColors.sub)
            .backgroundColor(this.det().presetId === '' ? AppColors.selected : AppColors.cardSoft)
            .padding({ left: 12, right: 12, top: 6, bottom: 6 }).borderRadius(15).margin({ right: 6, bottom: 6 })
            .onClick(() => {
              this.skillPickPreset('');
            })
          ForEach(Providers.ordered(), (pv: ProviderRec) => {
            Text(pv.name).fontSize(12)
              .fontColor(this.det().presetId === pv.id ? AppColors.onSelected : AppColors.sub)
              .backgroundColor(this.det().presetId === pv.id ? AppColors.selected : AppColors.cardSoft)
              .padding({ left: 12, right: 12, top: 6, bottom: 6 }).borderRadius(15).margin({ right: 6, bottom: 6 })
              .onClick(() => {
                this.skillPickPreset(pv.id);
              })
          }, (pv: ProviderRec) => `preset_${pv.id}_${this.det().presetId}`)
        }.width('100%')
      }.width('100%').padding(14).backgroundColor(AppColors.card).borderRadius(20).alignItems(HorizontalAlign.Start)

      // ---- 卡片字段 ----
      Column({ space: 8 }) {
        Text(`卡片内容 · ${this.det().fields.length} 项`).fontSize(13).fontWeight(FontWeight.Medium)
          .fontColor(AppColors.sub).width('100%')
        ForEach(this.det().fields, (f: SkillFieldDef) => {
          Row({ space: 8 }) {
            Column({ space: 2 }) {
              Text(f.label).fontSize(14).fontColor(AppColors.text)
              Text(f.hint).fontSize(11).fontColor(AppColors.faint).lineHeight(16)
            }.layoutWeight(1).alignItems(HorizontalAlign.Start)
            Text(`${fieldTypeName(f.type)}${f.required ? ' · 必有' : ''}`).fontSize(10).fontColor(AppColors.faint)
              .padding({ left: 7, right: 7, top: 3, bottom: 3 }).backgroundColor(AppColors.cardSoft).borderRadius(8)
          }.width('100%').alignItems(VerticalAlign.Top).padding({ top: 5, bottom: 5 })
        }, (f: SkillFieldDef) => `df_${f.key}_${f.label}_${this.det().id}_${this.det().version}`)
      }.width('100%').padding(14).backgroundColor(AppColors.card).borderRadius(20).alignItems(HorizontalAlign.Start)

      // ---- 提示词 ----
      Column({ space: 8 }) {
        Row({ space: 8 }) {
          Text('整理要求（提示词）').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
          Blank()
          Text(this.skillPromptOpen ? '收起' : '改 ›').fontSize(12).fontColor(AppColors.primary)
            .padding({ left: 8, right: 8, top: 4, bottom: 4 })
            .onClick(() => {
              this.skillPromptOpen = !this.skillPromptOpen;
              if (this.skillPromptOpen) {
                this.skillPromptText = this.skillPromptView;
              }
            })
        }.width('100%').alignItems(VerticalAlign.Center)
        if (!this.skillPromptOpen) {
          Text(this.skillPromptView).fontSize(12).fontColor(AppColors.sub).width('100%').lineHeight(19).maxLines(5)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
        } else {
          TextArea({ text: $$this.skillPromptText, placeholder: '写清楚从这天的记录里找什么、怎么整理、什么时候不出卡' })
            .width('100%').height(170).fontSize(13).fontColor(AppColors.text)
            .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(12)
            .onChange((v: string) => {
              this.skillPromptText = v;
            })
          Row({ space: 10 }) {
            Text('恢复默认').fontSize(12).fontColor(AppColors.sub).padding({ left: 12, right: 12, top: 7, bottom: 7 })
              .backgroundColor(AppColors.cardSoft).borderRadius(15)
              .onClick(() => {
                this.skillResetPrompt();
              })
            Blank()
            Text('保存提示词').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.onAccent)
              .padding({ left: 14, right: 14, top: 7, bottom: 7 }).backgroundColor(AppColors.primary).borderRadius(15)
              .onClick(() => {
                this.skillSavePrompt();
              })
          }.width('100%')
        }
      }.width('100%').padding(14).backgroundColor(AppColors.card).borderRadius(20).alignItems(HorizontalAlign.Start)

      // ---- 试一下（对齐原版 TryCard：选日期、试跑不保存 / 生成保存） ----
      Column({ space: 10 }) {
        Text('试一下').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub).width('100%')
        Row({ space: 8 }) {
          SkillChip({ textStr: '今天', selected: this.skillTryOffset === 0, onTap: () => {
            this.skillTryOffset = 0;
          } })
          SkillChip({ textStr: '昨天', selected: this.skillTryOffset === 1, onTap: () => {
            this.skillTryOffset = 1;
          } })
          SkillChip({ textStr: '前天', selected: this.skillTryOffset === 2, onTap: () => {
            this.skillTryOffset = 2;
          } })
          Blank()
          Text(this.skillTryBusy ? '运行中…' : '试跑').fontSize(12).fontWeight(FontWeight.Medium)
            .fontColor(AppColors.primary).padding({ left: 12, right: 12, top: 7, bottom: 7 })
            .backgroundColor(AppColors.primarySoft).borderRadius(15)
            .onClick(() => {
              this.skillTryRun(false);
            })
          Text(this.skillTryBusy ? '…' : '生成').fontSize(12).fontWeight(FontWeight.Medium)
            .fontColor(AppColors.onAccent).padding({ left: 12, right: 12, top: 7, bottom: 7 })
            .backgroundColor(AppColors.primary).borderRadius(15)
            .onClick(() => {
              this.skillTryRun(true);
            })
        }.width('100%').alignItems(VerticalAlign.Center)
        Text('试跑不保存，只看结果；生成会把卡片放进所选日期的记忆。')
          .fontSize(10).fontColor(AppColors.faint).width('100%')
        if (this.skillTryMsg !== '') {
          Text(this.skillTryMsg).fontSize(12).fontColor(AppColors.primary).width('100%').lineHeight(18)
        }
        ForEach(this.skillTryCards, (c: SkillCard) => {
          Column({ space: 6 }) {
            Text(c.title).fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.text).width('100%')
            if (c.summary !== '') {
              Text(c.summary).fontSize(12).fontColor(AppColors.sub).width('100%').lineHeight(18)
            }
            ForEach(c.fields, (f: SkillFieldDef) => {
              Text(`${f.label}：${this.skillValText(c.values[f.key])}`).fontSize(12).fontColor(AppColors.sub)
                .width('100%').lineHeight(18)
            }, (f: SkillFieldDef) => `pc_${c.id}_${f.key}`)
          }.width('100%').padding(12).backgroundColor(AppColors.cardSoft).borderRadius(14)
            .alignItems(HorizontalAlign.Start)
        }, (c: SkillCard) => `try_${c.id}_${c.generatedAt}`)
      }.width('100%').padding(14).backgroundColor(AppColors.card).borderRadius(20).alignItems(HorizontalAlign.Start)

      // ---- 运行情况 ----
      Column({ space: 6 }) {
        Text('运行情况').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub).width('100%')
        Text(Skills.statusLine(getContext() as common.UIAbilityContext, this.det().id) !== ''
          ? Skills.statusLine(getContext() as common.UIAbilityContext, this.det().id) : '还没有运行过')
          .fontSize(12).fontColor(AppColors.text).width('100%').lineHeight(18)
        Text(`下一次：${this.skillNextText()} · 近 30 天用量 ` +
          `${Skills.status(getContext() as common.UIAbilityContext, this.det().id).tokens30d} tokens`)
          .fontSize(11).fontColor(AppColors.faint).width('100%').lineHeight(16)
      }.width('100%').padding(14).backgroundColor(AppColors.card).borderRadius(20).alignItems(HorizontalAlign.Start)

      if (this.skillListMsg !== '') {
        Text(this.skillListMsg).fontSize(12).fontColor(AppColors.primary).width('100%').lineHeight(18)
      }

      // ---- 我的版本：编辑 / 删除；官方：改卡片和设置（复制一份我的） ----
      if (this.det().origin === 'Mine') {
        Row({ space: 10 }) {
          Text('编辑我的版本').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.onAccent)
            .layoutWeight(1).textAlign(TextAlign.Center).padding({ top: 10, bottom: 10 })
            .backgroundColor(AppColors.primary).borderRadius(18)
            .onClick(() => {
              this.startSkillEdit(this.det().id, false);
            })
          Text('删除').fontSize(13).fontColor('#c0392b').padding({ left: 18, right: 18, top: 10, bottom: 10 })
            .backgroundColor(AppColors.card).borderRadius(18)
            .onClick(() => {
              this.confirmDeleteMine();
            })
        }.width('100%')
      } else {
        Text('改卡片和设置').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
          .width('100%').textAlign(TextAlign.Center).padding({ top: 10, bottom: 10 })
          .backgroundColor(AppColors.primarySoft).borderRadius(18)
          .onClick(() => {
            this.skillCopyMine();
          })
        Text('会复制一份「我的版本」，之后改字段/提示词/时间只动你的版本，官方原版不动。')
          .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(16)
      }
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  private skillGateText(): string {
    const g = this.det().gate;
    if (g === null) {
      return '';
    }
    return `自动出卡门槛：至少 ${g.minSpeakers} 人 · 至少 ${g.minSpanMinutes} 分钟 · 至少 ${g.minLines} 句`;
  }

  private skillNextText(): string {
    const st: SkillStatus = Skills.status(getContext() as common.UIAbilityContext, this.det().id);
    if (st.nextRunAt <= 0) {
      return this.det().triggerType === 'AfterDigest' ? '整理完成后' : '手动生成';
    }
    const d: Date = new Date(st.nextRunAt);
    const mm: number = d.getMinutes();
    return `${d.getMonth() + 1}月${d.getDate()}日 ${d.getHours()}:${mm < 10 ? '0' : ''}${mm}`;
  }

  /** #243 原版 SkillEditor「✨ 智能生成」卡片（仅新建技能时显示）。 */
  @Builder
  skillDrafterCard() {
    Column({ space: 10 }) {
      Text('✨ 智能生成').fontSize(19).fontWeight(FontWeight.Bold).fontColor(AppColors.primary).width('100%')
      Text('说说你想记什么、什么时候看。信息不够时涛声会追问，问清楚了帮你把技能设计好。')
        .fontSize(12).fontColor(AppColors.sub).width('100%').lineHeight(18)
      ForEach(this.skDraftTurns, (t: DraftTurn, i: number) => {
        Row() {
          if (t.fromUser) {
            Blank()
          }
          Text(t.text).fontSize(14).fontColor(t.fromUser ? AppColors.onAccent : AppColors.text)
            .backgroundColor(t.fromUser ? AppColors.primary : AppColors.card)
            .borderRadius(14).padding({ left: 12, right: 12, top: 8, bottom: 8 })
            .constraintSize({ maxWidth: '82%' })
          if (!t.fromUser) {
            Blank()
          }
        }.width('100%')
      }, (t: DraftTurn, i: number) => `dt_${i}_${t.fromUser ? 1 : 0}_${t.text}`)
      if (this.skDrafting) {
        Text(this.skDraftTurns.length <= 1 ? '正在理解你的需求…' : '正在想…').fontSize(12).fontColor(AppColors.faint).width('100%')
      }
      if (this.skDraftOptions.length > 0 && !this.skDrafting) {
        Flex({ wrap: FlexWrap.Wrap }) {
          ForEach(this.skDraftOptions, (op: string) => {
            Text(op).fontSize(14).fontColor(AppColors.primary).backgroundColor(AppColors.card)
              .borderRadius(16).padding({ left: 12, right: 12, top: 6, bottom: 6 }).margin({ right: 6, bottom: 6 })
              .onClick(() => {
                this.sendDraft(op);
              })
          }, (op: string, i: number) => `dopt_${i}_${op}`)
        }.width('100%')
      }
      TextArea({
        text: $$this.skDraftWish,
        placeholder: this.skDraftTurns.length === 0 ? '比如：每晚帮我记下孩子今天说的有趣的话和学到的新东西' : '回答，或者补充想法'
      })
        .width('100%').height(this.skDraftTurns.length === 0 ? 72 : 44).fontSize(14).fontColor(AppColors.text)
        .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(14)
      if (this.skDraftTurns.length === 0) {
        Flex({ wrap: FlexWrap.Wrap }) {
          ForEach(['每次和客户聊完，整理需求和下一步', '记下我的情绪和原因', '统计这周运动了几次'], (ex: string) => {
            Text(ex).fontSize(12).fontColor(AppColors.sub).backgroundColor(AppColors.card)
              .borderRadius(16).padding({ left: 10, right: 10, top: 5, bottom: 5 }).margin({ right: 6, bottom: 6 })
              .onClick(() => {
                this.skDraftWish = ex;
              })
          }, (ex: string) => `dex_${ex}`)
        }.width('100%')
      }
      Text(this.skDrafting ? '生成中…' : (this.skDraftTurns.length === 0 ? '智能生成' : '发送'))
        .fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.onAccent).width('100%').textAlign(TextAlign.Center)
        .padding({ top: 10, bottom: 10 }).backgroundColor(AppColors.primary).borderRadius(18)
        .opacity(this.skDrafting || this.skDraftWish.trim() === '' ? 0.45 : 1)
        .onClick(() => {
          if (!this.skDrafting && this.skDraftWish.trim() !== '') {
            this.sendDraft(this.skDraftWish);
          }
        })
      if (this.skDraftNote !== '') {
        Text(this.skDraftNote).fontSize(14).fontColor(AppColors.text).width('100%').lineHeight(20)
      }
    }.width('100%').padding(14).backgroundColor(AppColors.primarySoft).borderRadius(18).alignItems(HorizontalAlign.Start)
  }

  @Builder
  skillEditPage() {
    Column({ space: 12 }) {
      if (this.skillIsNew) {
        this.skillDrafterCard()
      }
      Column({ space: 10 }) {
        Text(this.skillIsNew ? '新建技能' : '编辑我的版本').fontSize(18).fontWeight(FontWeight.Bold)
          .fontColor(AppColors.text).width('100%')
        Text('名字').fontSize(12).fontColor(AppColors.sub).width('100%')
        TextInput({ text: $$this.skName, placeholder: '例如：读书笔记、健身复盘' })
          .width('100%').height(40).fontSize(14).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(12)
          .onChange((v: string) => {
            this.skName = v;
          })
        Text('一句话说明').fontSize(12).fontColor(AppColors.sub).width('100%')
        TextInput({ text: $$this.skSummary, placeholder: '这张卡帮你记什么' })
          .width('100%').height(40).fontSize(14).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(12)
          .onChange((v: string) => {
            this.skSummary = v;
          })
        Text('图标').fontSize(12).fontColor(AppColors.sub).width('100%')
        Flex({ wrap: FlexWrap.Wrap }) {
          ForEach(SKILL_ICONS, (ic: string) => {
            Stack() {
              SkillIcon({ icon: ic, sizeVp: 28 })
            }
            .backgroundColor(this.skIcon === ic ? AppColors.primarySoft : '#00000000')
            .borderRadius(10).padding(2).margin({ right: 6, bottom: 6 })
            .onClick(() => {
              this.skIcon = ic;
            })
          }, (ic: string) => `ic_${ic}_${this.skIcon}_${this.isDark ? 1 : 0}`)
        }.width('100%')
      }.width('100%').padding(14).backgroundColor(AppColors.card).borderRadius(20).alignItems(HorizontalAlign.Start)

      Column({ space: 10 }) {
        Text('什么时候做').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub).width('100%')
        Row({ space: 8 }) {
          SkillChip({ textStr: '每天定时', selected: this.skTrigger === 'Daily', onTap: () => {
            this.skTrigger = 'Daily';
          } })
          SkillChip({ textStr: '说完自动识别', selected: this.skTrigger === 'AfterDigest', onTap: () => {
            this.skTrigger = 'AfterDigest';
          } })
          SkillChip({ textStr: '只手动', selected: this.skTrigger === 'Manual', onTap: () => {
            this.skTrigger = 'Manual';
          } })
        }.width('100%')
        if (this.skTrigger === 'Daily') {
          Row({ space: 8 }) {
            Text('每天').fontSize(13).fontColor(AppColors.text)
            TextInput({ text: $$this.skillTimeText, placeholder: '21:00' })
              .width(90).height(34).fontSize(13).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
              .onChange((v: string) => {
                this.skillTimeText = v;
              })
            Text('开始（周几在保存后详情里改）').fontSize(11).fontColor(AppColors.faint)
          }.width('100%').alignItems(VerticalAlign.Center)
        }
        Text(this.skTrigger === 'Daily' ? `${this.skillTimeText} 运行；保存后可在技能页里调时间和星期`
          : (this.skTrigger === 'AfterDigest' ? `每轮整理后看新内容，发现了就出卡；最多每 ${this.skMinGap} 分钟一次`
            : '只在你点“生成”时运行')).fontSize(12).fontColor(AppColors.faint).width('100%').lineHeight(18)
        Text('看哪段记录').fontSize(12).fontColor(AppColors.sub).width('100%')
        Row({ space: 8 }) {
          SkillChip({ textStr: '当天', selected: this.skRange === 'Day', onTap: () => {
            this.skRange = 'Day';
          } })
          SkillChip({ textStr: '本周', selected: this.skRange === 'Week', onTap: () => {
            this.skRange = 'Week';
          } })
          SkillChip({ textStr: '上次以来', selected: this.skRange === 'SinceLastRun', onTap: () => {
            this.skRange = 'SinceLastRun';
          } })
        }.width('100%')
        Text('谁的记录').fontSize(12).fontColor(AppColors.sub).width('100%')
        Row({ space: 8 }) {
          SkillChip({ textStr: '所有人说的', selected: this.skSpeakers === 'All', onTap: () => {
            this.skSpeakers = 'All';
          } })
          SkillChip({ textStr: '只用我说的', selected: this.skSpeakers === 'MeOnly', onTap: () => {
            this.skSpeakers = 'MeOnly';
          } })
        }.width('100%')
        Row({ space: 8 }) {
          Text('带上原话').fontSize(13).fontColor(AppColors.text).layoutWeight(1)
          Toggle({ type: ToggleType.Switch, isOn: this.skSpeakers === 'MeOnly' ? true : this.skIncludeLines })
            .selectedColor(AppColors.primary).enabled(this.skSpeakers !== 'MeOnly')
            .width(50).height(30)
            .onChange((on: boolean) => {
              this.skIncludeLines = on;
            })
        }.width('100%')
        Row({ space: 8 }) {
          Text('每天最多几张').fontSize(13).fontColor(AppColors.text).layoutWeight(1)
          Text('−').fontSize(18).fontColor(AppColors.primary).padding({ left: 10, right: 10 })
            .onClick(() => {
              this.skMaxCards = Math.max(1, this.skMaxCards - 1);
            })
          Text(`${this.skMaxCards}`).fontSize(14).fontColor(AppColors.text)
          Text('＋').fontSize(18).fontColor(AppColors.primary).padding({ left: 10, right: 10 })
            .onClick(() => {
              this.skMaxCards = Math.min(20, this.skMaxCards + 1);
            })
        }.width('100%').alignItems(VerticalAlign.Center)
        Row({ space: 8 }) {
          Text('新卡片推送').fontSize(13).fontColor(AppColors.text).layoutWeight(1)
          Toggle({ type: ToggleType.Switch, isOn: this.skPush }).selectedColor(AppColors.primary)
            .width(50).height(30)
            .onChange((on: boolean) => {
              this.skPush = on;
            })
        }.width('100%')
      }.width('100%').padding(14).backgroundColor(AppColors.card).borderRadius(20).alignItems(HorizontalAlign.Start)

      Column({ space: 10 }) {
        Row() {
          Text(`卡片上有什么（${this.skFields.length} 项）`).fontSize(13).fontWeight(FontWeight.Medium)
            .fontColor(AppColors.sub)
          Blank()
          Text('＋ 加一项').fontSize(12).fontColor(AppColors.primary).padding({ left: 6, right: 6, top: 4, bottom: 4 })
            .onClick(() => {
              this.skFieldAdd();
            })
        }.width('100%').alignItems(VerticalAlign.Center)
        ForEach(this.skFields, (f: SkillFieldDef, i: number) => {
          Column({ space: 6 }) {
            Row({ space: 6 }) {
              Text(`${i + 1}`).fontSize(11).fontColor(AppColors.faint).width(18)
              TextInput({ text: f.label, placeholder: '这一项叫什么' })
                .layoutWeight(1).height(34).fontSize(13).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
                .onChange((v: string) => {
                  this.skFieldUpdate(i, v, f.hint, f.required);
                })
              Text(fieldTypeName(f.type)).fontSize(11).fontColor(AppColors.primary)
                .padding({ left: 8, right: 8, top: 6, bottom: 6 }).backgroundColor(AppColors.primarySoft).borderRadius(10)
                .onClick(() => {
                  this.skFieldCycleType(i);
                })
            }.width('100%').alignItems(VerticalAlign.Center)
            Row({ space: 6 }) {
              TextInput({ text: f.hint, placeholder: '给模型的说明（可选）' })
                .layoutWeight(1).height(32).fontSize(12).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
                .onChange((v: string) => {
                  this.skFieldUpdate(i, f.label, v, f.required);
                })
              Text(f.required ? '必须有 ✓' : '可以空').fontSize(11)
                .fontColor(f.required ? AppColors.onSelected : AppColors.sub)
                .backgroundColor(f.required ? AppColors.selected : AppColors.cardSoft)
                .padding({ left: 8, right: 8, top: 6, bottom: 6 }).borderRadius(10)
                .onClick(() => {
                  this.skFieldUpdate(i, f.label, f.hint, !f.required);
                })
              Text('↑').fontSize(12).fontColor(AppColors.sub).padding(5)
                .onClick(() => {
                  this.skFieldMove(i, -1);
                })
              Text('↓').fontSize(12).fontColor(AppColors.sub).padding(5)
                .onClick(() => {
                  this.skFieldMove(i, 1);
                })
              Text('删').fontSize(12).fontColor('#c0392b').padding(5)
                .onClick(() => {
                  this.skFieldDelete(i);
                })
            }.width('100%').alignItems(VerticalAlign.Center)
            Text(`英文标识：${f.key}（类型点右侧胶囊切换）`).fontSize(10).fontColor(AppColors.faint).width('100%')
          }.width('100%').padding(10).backgroundColor(AppColors.cardSoft).borderRadius(12)
            .alignItems(HorizontalAlign.Start)
        }, (f: SkillFieldDef, i: number) => `ef_${f.key}_${i}_${f.label}_${f.type}_${f.required ? 1 : 0}_${f.hint}`)
        Text('类型说明：Text 一句话 / Paragraph 段落 / Bullets 要点 / Checklist 清单 / Quotes 原话 / Tags 标签 / Number 数字 / Rating 评分')
          .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(16)
      }.width('100%').padding(14).backgroundColor(AppColors.card).borderRadius(20).alignItems(HorizontalAlign.Start)

      Column({ space: 8 }) {
        Row() {
          Text('给大模型的要求（提示词）').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
          Blank()
          if (!this.skillIsNew && this.skPrompt !== Skills.defaultPrompt(getContext() as common.UIAbilityContext, this.skId)) {
            Text('恢复默认要求').fontSize(12).fontColor(AppColors.primary).padding({ left: 8, right: 2, top: 2, bottom: 2 })
              .onClick(() => {
                this.skPrompt = Skills.defaultPrompt(getContext() as common.UIAbilityContext, this.skId);
              })
          }
        }.width('100%').alignItems(VerticalAlign.Center)
        TextArea({ text: $$this.skPrompt, placeholder: '写清楚从记录里找什么、怎么整理、没有内容时怎么办' })
          .width('100%').height(170).fontSize(13).fontColor(AppColors.text)
          .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(12)
          .onChange((v: string) => {
            this.skPrompt = v;
          })
      }.width('100%').padding(14).backgroundColor(AppColors.card).borderRadius(20).alignItems(HorizontalAlign.Start)

      if (this.skMsg !== '') {
        Text(this.skMsg).fontSize(12).fontColor('#c0392b').width('100%').lineHeight(18)
      }
      Row({ space: 10 }) {
        Text('取消').fontSize(13).fontColor(AppColors.sub).padding({ left: 18, right: 18, top: 10, bottom: 10 })
          .backgroundColor(AppColors.card).borderRadius(18)
          .onClick(() => {
            this.skillEditOpen = false;
            this.skMsg = '';
          })
        Text(this.skillIsNew ? '创建技能' : '保存修改').fontSize(13).fontWeight(FontWeight.Medium)
          .fontColor(AppColors.onAccent).layoutWeight(1).textAlign(TextAlign.Center)
          .padding({ top: 10, bottom: 10 }).backgroundColor(AppColors.primary).borderRadius(18)
          .onClick(() => {
            this.saveSkillMine();
          })
      }.width('100%')
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder
  skillBasicRow(title: string, sub: string, state: string, key: string) {
    Row({ space: 8 }) {
      Column({ space: 2 }) {
        Text(title).fontSize(13).fontColor(AppColors.text)
        Text(sub).fontSize(10).fontColor(AppColors.faint)
      }.alignItems(HorizontalAlign.Start).layoutWeight(1)
      Text(state).fontSize(11).fontColor(AppColors.sub)
      Text('›').fontSize(15).fontColor(AppColors.faint)
    }.width('100%').padding({ top: 4, bottom: 4 })
      .clickEffect(AppMotion.press())
      .onClick(() => {
        this.openBasicSkill(key);
      })
  }

  @Builder
  rulesPage() {
    Text('官方的提取规则照常生效，这里写你自己的补充，一行一条。和官方规则冲突时，以你写的为准；只影响以后的整理，已整理的内容不变。')
      .fontSize(12).fontColor(AppColors.sub).width('100%').lineHeight(18).padding({ left: 4, right: 4 })
    SectionCard({ title: '我的整理规则', hint: '最多 500 字，下一轮整理开始生效' }) {
      TextArea({ text: $$this.rules, placeholder: '例如：别人说的关键信息不用记' })
        .height(140).width('100%').fontSize(14)
        .fontColor(AppColors.text).placeholderColor(AppColors.faint)
        .backgroundColor(AppColors.cardSoft).borderRadius(12)
        .border({ width: 1, color: AppColors.line })
        .onChange(() => {
          this.rulesNote = '';
        })
      Text(`${this.rules.length} / 500`).fontSize(11).fontColor(AppColors.faint).width('100%').textAlign(TextAlign.End)
      Text('点一下加入').fontSize(11).fontWeight(FontWeight.Medium).fontColor(AppColors.sub).width('100%')
      Flex({ wrap: FlexWrap.Wrap }) {
        ForEach(['别人说的关键信息、知识不用记，只记和我有关的', '客户约的回电、回消息都算待办',
          '家务、买菜这类日常小事不用提成待办', '孩子学校布置的事算我的待办'], (ex: string) => {
          Text(`+ ${ex}`).fontSize(12).fontColor(AppColors.text)
            .backgroundColor(AppColors.cardSoft).borderRadius(14)
            .padding({ left: 12, right: 12, top: 8, bottom: 8 })
            .margin({ right: 8, bottom: 8 })
            .clickEffect(AppMotion.press())
            .onClick(() => {
              this.addRuleExample(ex);
            })
        }, (ex: string) => `rule_ex_${ex}`)
      }.width('100%')
      if (this.rulesNote !== '') {
        Text(this.rulesNote).fontSize(12).fontColor(AppColors.primary).width('100%')
      }
      Button('保存').height(38).width('100%').fontSize(13)
        .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(19)
        .enabled(this.rules.trim() !== Digest.userRules.trim())
        .onClick(() => {
          this.saveRules();
        })
      Text('规则会和原话一起发给整理模型，写得越具体越准；写太多会让模型顾此失彼，建议不超过 10 条。')
        .fontSize(11).fontColor(AppColors.faint).width('100%').lineHeight(16)
    }
  }

  @Builder
  todoPage() {
    SectionCard({ title: '待办提醒', hint: '对齐原版：开始前提醒 · 头一晚提醒 · 强提醒' }) {
      Row({ space: 8 }) {
        this.settingLabel('开始前', this.todoLeadMin === 0 ? '不提醒' : `${this.todoLeadMin} 分钟前`)
        Blank()
      }.width('100%')
      Row({ space: 6 }) {
        ForEach([[0, '不提醒'], [15, '15 分钟'], [30, '30 分钟'], [60, '1 小时'], [120, '2 小时']],
          (opt: Object[]) => {
            Text(`${opt[1]}`).fontSize(11)
              .fontColor(this.todoLeadMin === (opt[0] as number) ? AppColors.onAccent : AppColors.sub)
              .backgroundColor(this.todoLeadMin === (opt[0] as number) ? AppColors.primary : AppColors.cardSoft)
              .padding({ left: 10, right: 10, top: 6, bottom: 6 }).borderRadius(13)
              .onClick(() => {
                const ctx = getContext() as common.UIAbilityContext;
                this.todoLeadMin = opt[0] as number;
                Settings.saveTodoLead(ctx, this.todoLeadMin);
                Reminders.sync(ctx).catch((e: Error) => this.msg = `提醒排程失败：${e.message}`);
                this.msg = this.todoLeadMin === 0 ? '开始前不再提醒' : `开始前 ${this.todoLeadMin} 分钟提醒`;
              })
          }, (opt: Object[]) => `lead_${opt[0]}`)
      }.width('100%')
      Divider().color(AppColors.line)
      Row({ space: 10 }) {
        this.settingLabel('头一天晚上提醒', '第二天有时间的待办，前一晚先说一声')
        Toggle({ type: ToggleType.Switch, isOn: this.todoEvening })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            this.todoEvening = on;
            const ctx = getContext() as common.UIAbilityContext;
            Settings.saveTodoEvening(ctx, on);
            Reminders.sync(ctx).catch((e: Error) => this.msg = `提醒排程失败：${e.message}`);
            this.msg = on ? '已开启头一晚提醒' : '已关闭头一晚提醒';
          })
      }.width('100%')
      if (this.todoEvening) {
        Row({ space: 6 }) {
          ForEach([20, 21, 22], (h: number) => {
            Text(`${h}:00`).fontSize(11)
              .fontColor(this.todoEveningHour === h ? AppColors.onAccent : AppColors.sub)
              .backgroundColor(this.todoEveningHour === h ? AppColors.primary : AppColors.cardSoft)
              .padding({ left: 12, right: 12, top: 6, bottom: 6 }).borderRadius(13)
              .onClick(() => {
                const ctx = getContext() as common.UIAbilityContext;
                this.todoEveningHour = h;
                Settings.saveTodoEveningHour(ctx, h);
                Reminders.sync(ctx).catch((e: Error) => this.msg = `提醒排程失败：${e.message}`);
                this.msg = `头一晚 ${h}:00 提醒`;
              })
          }, (h: number) => `eve_${h}`)
        }.width('100%')
      }
      Text('强提醒在每条待办上单独开（待办列表点铃铛），到点响铃震动直到你回应；由系统代发，App 没在跑也会响。')
        .fontSize(10).fontColor(AppColors.faint).width('100%')
    }
  }

  
  @Builder
  reviewPage() {
    SectionCard({ title: '每日回顾', hint: '每天到点写一篇回顾，推送时一起带上' }) {
      Row({ space: 10 }) {
        this.settingLabel('每天自动生成', `到 ${this.autoDiaryAt} 若当天还没有回顾就生成一篇；当天没整理过会先整理`)
        Toggle({ type: ToggleType.Switch, isOn: this.autoDiary })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            this.autoDiary = on;
            const ctx = getContext() as common.UIAbilityContext;
            Settings.saveAutoDiary(ctx, on);
            this.msg = on ? `已开启：每天 ${this.autoDiaryAt} 自动出回顾` : '已关闭自动回顾';
          })
      }.width('100%')
      Row({ space: 8 }) {
        Text('生成时间').fontSize(12).fontColor(AppColors.sub).width(104)
        TextInput({ placeholder: '23:00', text: this.autoDiaryAt })
          .height(36).layoutWeight(1).fontSize(13)
          .fontColor(AppColors.text).placeholderColor(AppColors.faint)
          .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
          .onChange((v: string) => {
            const ctx = getContext() as common.UIAbilityContext;
            Settings.saveAutoDiaryAt(ctx, v);
            this.autoDiaryAt = AppFlags.autoDiaryAt;
          })
      }.width('100%').opacity(this.autoDiary ? 1 : 0.45)
    }
  }

  @Builder
  pushRecOption(label: string, on: boolean, key: string) {
    Row({ space: 8 }) {
      Text(label).fontSize(12).fontColor(AppColors.sub).layoutWeight(1)
      Toggle({ type: ToggleType.Switch, isOn: on })
        .selectedColor(AppColors.primary)
        .width(50).height(30)
        .onChange((v: boolean) => {
          this.toggleRec(key, v);
        })
    }.width('100%').padding({ left: 10, top: 2, bottom: 2 })
  }

  @Builder
  pushPage() {
    if (this.psTimingDetail !== '') {
      this.timingDetailPage()
    } else {
    SectionCard({ title: '每日推送', hint: '总开关与渠道；各类内容具体几点推见下方「什么时候推」' }) {
      Row({ space: 10 }) {
        this.settingLabel('每天自动推送', '按下方「什么时候推」执行；推过一次不重复，失败下一轮补')
        Toggle({ type: ToggleType.Switch, isOn: this.autoPush })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            this.autoPush = on;
            const ctx = getContext() as common.UIAbilityContext;
            Settings.saveAutoPush(ctx, on);
            this.msg = on ? `已开启：每天 ${this.autoPushAt} 自动推送` : '已关闭每日推送';
          })
      }.width('100%')
      Row({ space: 8 }) {
        Button('坚果云').layoutWeight(1).height(32).fontSize(12)
          .backgroundColor(this.pushChannel === 'nutstore' ? AppColors.primary : AppColors.cardSoft)
          .fontColor(this.pushChannel === 'nutstore' ? AppColors.onAccent : AppColors.sub).borderRadius(16)
          .onClick(() => {
            this.setPushChannel('nutstore');
          })
        Button('邮件').layoutWeight(1).height(32).fontSize(12)
          .backgroundColor(this.pushChannel === 'mail' ? AppColors.primary : AppColors.cardSoft)
          .fontColor(this.pushChannel === 'mail' ? AppColors.onAccent : AppColors.sub).borderRadius(16)
          .onClick(() => {
            this.setPushChannel('mail');
          })
      }.width('100%')
      Row({ space: 8 }) {
        Button('立即执行一次').height(34).fontSize(12).layoutWeight(1)
          .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(17)
          .onClick(() => {
            const ctx = getContext() as common.UIAbilityContext;
            this.msg = '正在执行：备份 / 回顾 / 推送…';
            Sched.dailyNow(ctx).then((note: string) => {
              this.msg = note === '' ? '没有需要补做的事' : `已执行：${note}`;
              this.pushLog = PushDaily.history(ctx);
            }).catch((e: Error) => {
              this.msg = `执行失败：${e.message}`;
            });
          })
        Text('当天做过的不重复做').fontSize(9).fontColor(AppColors.faint).layoutWeight(1)
      }.width('100%')
    }

    SectionCard({ title: '推什么', hint: '打开要推到这里的内容' }) {
      Text('回顾与提醒').fontSize(11).fontWeight(FontWeight.Medium).fontColor(AppColors.primary).width('100%')
      this.pushSwitchRow('每日回顾', '每天自动生成的当天回顾，随每日文档一起推', this.psDailyReview, true, 'dailyReview')
      this.pushSwitchRow('每周回顾', '每周回顾技能卡；关闭技能卡片时仍单独推每周回顾', this.psWeeklyReview, true, 'weeklyReview')
      this.pushSwitchRow('技能卡片', '会议速记、收工打卡、情绪日记等整理出的技能卡', this.psSkillCards, true, 'skillCards')
      this.pushSwitchRow('待办提醒', '到期和已过期的待办，随每日推送提醒一次', this.psReminders, true, 'reminders')
      Text('记录').fontSize(11).fontWeight(FontWeight.Medium).fontColor(AppColors.primary).width('100%').margin({ top: 4 })
      Row({ space: 10 }) {
        Column({ space: 2 }) {
          Text('整理结果').fontSize(12).fontColor(AppColors.text).width('100%')
          Text(`时间线、待办、灵感、决定、我的重点（${this.recordsHint()}）`).fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(14)
        }.alignItems(HorizontalAlign.Start).layoutWeight(1)
          .onClick(() => {
            this.psRecordsOpen = !this.psRecordsOpen;
          })
        Text(this.psRecordsOpen ? '收起' : '选类别').fontSize(10).fontColor(AppColors.primary)
          .padding({ left: 4, right: 4, top: 4, bottom: 4 })
          .clickEffect(AppMotion.press())
          .onClick(() => {
            this.psRecordsOpen = !this.psRecordsOpen;
          })
        Toggle({ type: ToggleType.Switch, isOn: this.recordCount() === 5 })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((v: boolean) => {
            this.toggleAllRecs(v);
          })
      }.width('100%')
      if (this.psRecordsOpen) {
        Column({ space: 2 }) {
          this.pushRecOption('时间线', this.psRecTimeline, 'timeline')
          this.pushRecOption('待办（待办与约定）', this.psRecTodos, 'todos')
          this.pushRecOption('灵感', this.psRecIdeas, 'ideas')
          this.pushRecOption('决定（决定与关键信息）', this.psRecDecisions, 'decisions')
          this.pushRecOption('我的重点（标星与进展）', this.psRecStarred, 'starred')
        }.width('100%').padding({ top: 2, bottom: 4 }).backgroundColor(AppColors.cardSoft).borderRadius(10)
      }
      Column({ space: 4 }) {
        Text('原话').fontSize(12).fontColor(AppColors.text).width('100%')
        Text('通过通道推逐字稿；只推我说的只保留本人原话（媒体声默认剔除）')
          .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(14)
        Row({ space: 6 }) {
          ForEach(['off', 'me', 'all'], (mode: string) => {
            Button(mode === 'off' ? '不推' : (mode === 'me' ? '只推我说的' : '全部'))
              .layoutWeight(1).height(30).fontSize(11).padding(0)
              .backgroundColor(this.psLines === mode ? AppColors.primary : AppColors.cardSoft)
              .fontColor(this.psLines === mode ? AppColors.onAccent : AppColors.sub)
              .borderRadius(15)
              .onClick(() => {
                this.setPsLines(mode);
              })
          }, (mode: string) => `ps_lines_${mode}`)
        }.width('100%')
      }.width('100%').margin({ top: 2 })
      Text('长期整理').fontSize(11).fontWeight(FontWeight.Medium).fontColor(AppColors.primary).width('100%').margin({ top: 4 })
      this.pushSwitchRow('专题', '长期跟进的事，有更新就推新版本', this.psTopics, true, 'topics')
      this.pushSwitchRow('物品', '东西放在哪，有变化就更新', this.psThings, true, 'things')
      Text('每日数据').fontSize(11).fontWeight(FontWeight.Medium).fontColor(AppColors.primary).width('100%').margin({ top: 4 })
      this.pushSwitchRow('每日屏幕时间', '当前版本还没接入屏幕时间模块，先保留开关位', this.psScreenTime, false, 'screenTime')
      this.pushSwitchRow('每晚睡眠', '昨晚睡眠摘要、鼾声/梦话与记梦（只文字，不含录音）', this.psSleep, true, 'sleep')
      Text('文件').fontSize(11).fontWeight(FontWeight.Medium).fontColor(AppColors.primary).width('100%').margin({ top: 4 })
      this.pushSwitchRow('录音', '当前通道还没接入录音文件推送，先保留开关位', false, false, 'audio')
      if (this.psMsg !== '') {
        Text(this.psMsg).fontSize(10).fontColor(AppColors.sub).width('100%').lineHeight(15)
      }
    }

    SectionCard({ title: '什么时候推', hint: '各类内容可以分别设时间（对齐原版）' }) {
      if (!this.hasAnyTimingRow()) {
        Text('还没有打开要推送的内容，先在上面的「推什么」里选一项。')
          .fontSize(11).fontColor(AppColors.faint).width('100%').lineHeight(16)
      }
      if (this.recordCount() > 0) {
        this.timingRow('整理结果', this.timingRowDesc('records'), 'records')
      }
      if (this.psLines !== 'off') {
        this.timingRow('原话', this.timingRowDesc('lines'), 'lines')
      }
      if (this.psTopics) {
        this.timingRow('专题', this.timingRowDesc('topics'), 'topics')
      }
      if (this.psThings) {
        this.timingRow('物品', this.timingRowDesc('things'), 'things')
      }
      if (this.psSleep) {
        this.timingRow('每晚睡眠', this.psSleepAt < 0 ? '整理完就推'
          : `每天 ${PushDaily.clockText(this.psSleepAt)} 推昨晚`, 'sleep')
      }
      if (this.psDailyReview || this.psWeeklyReview || this.psSkillCards) {
        Row({ space: 8 }) {
          Text('回顾和技能卡片').fontSize(12).fontColor(AppColors.text).layoutWeight(1)
          Text('生成后自动推').fontSize(11).fontColor(AppColors.faint)
        }.width('100%').padding({ top: 7, bottom: 7 })
      }
      if (this.psReminders) {
        Row({ space: 8 }) {
          Text('待办提醒').fontSize(12).fontColor(AppColors.text).layoutWeight(1)
          Text('到点推').fontSize(11).fontColor(AppColors.faint)
        }.width('100%').padding({ top: 7, bottom: 7 })
      }
      if (this.fpPush) {
        Row({ space: 8 }) {
          Text('每日足迹').fontSize(12).fontColor(AppColors.text).layoutWeight(1)
          Text(`每天 ${this.fpClock()}`).fontSize(11).fontColor(AppColors.sub)
            .onClick(() => {
              this.pickClock(this.fpAt, (min: number) => {
                this.fpAt = min;
                this.saveFpSub();
              });
            })
        }.width('100%').padding({ top: 7, bottom: 7 })
          .onClick(() => {
            this.pickClock(this.fpAt, (min: number) => {
              this.fpAt = min;
              this.saveFpSub();
            });
          })
      }
    }

    SectionCard({ title: '范围与文件', hint: '推多久以前的 · 文件怎么放' }) {
      Text('推多久以前的（自动补推只覆盖这个范围）').fontSize(12).fontColor(AppColors.text).width('100%')
      Row({ space: 6 }) {
        ForEach([0, 7, 30, 90], (d: number) => {
          Button(d === 0 ? '全部' : `近 ${d} 天`).layoutWeight(1).height(30).fontSize(11).padding(0)
            .backgroundColor(this.psRangeDays === d ? AppColors.primary : AppColors.cardSoft)
            .fontColor(this.psRangeDays === d ? AppColors.onAccent : AppColors.sub)
            .borderRadius(15)
            .onClick(() => {
              this.setPsRange(d);
            })
        }, (d: number) => `ps_range_${d}`)
      }.width('100%')
      this.pushSwitchRow('排除媒体声', '外放的音乐、视频、通话不算原话，也不推给模型', this.psExcludeMedia, true, 'excludeMedia')
      Text('文件怎么放').fontSize(12).fontColor(AppColors.text).width('100%')
      Row({ space: 6 }) {
        Button('按内容分文件').layoutWeight(1).height(32).fontSize(11).padding(0)
          .backgroundColor(this.psLayout === 'category' ? AppColors.primary : AppColors.cardSoft)
          .fontColor(this.psLayout === 'category' ? AppColors.onAccent : AppColors.sub).borderRadius(16)
          .onClick(() => {
            this.setPsLayout('category');
          })
        Button('一天一个文件').layoutWeight(1).height(32).fontSize(11).padding(0)
          .backgroundColor(this.psLayout === 'day' ? AppColors.primary : AppColors.cardSoft)
          .fontColor(this.psLayout === 'day' ? AppColors.onAccent : AppColors.sub).borderRadius(16)
          .onClick(() => {
            this.setPsLayout('day');
          })
      }.width('100%')
      Text(this.psLayout === 'day'
        ? '一天一个文件：每日文档与原话合并进 daily/，不再单独写 transcripts/。'
        : '按内容分文件：daily/ 每日文档、transcripts/ 原话、footprint/ 足迹分别存放（对齐原版）。')
        .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(14)
    }

    SectionCard({ title: '邮件推送', hint: '选「邮件」渠道时才发信；填好服务器与授权码再切渠道' }) {
      Row({ space: 8 }) {
        Text('开启邮件推送').fontSize(12).fontColor(AppColors.text).layoutWeight(1)
        Toggle({ type: ToggleType.Switch, isOn: this.mailEnabled })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            this.mailEnabled = on;
          })
      }.width('100%')
      TextInput({ placeholder: 'SMTP 服务器，如 smtp.qq.com', text: this.mailHost })
        .onChange((v: string) => {
          this.mailHost = v;
        }).height(36).width('100%')
        .fontColor(AppColors.text).placeholderColor(AppColors.faint)
        .backgroundColor(AppColors.cardSoft).borderRadius(10).border({ width: 1, color: AppColors.line })
      Row({ space: 6 }) {
        TextInput({ placeholder: '端口', text: this.mailPort })
          .onChange((v: string) => {
            this.mailPort = v;
          }).height(36).width(96).type(InputType.Number)
          .fontColor(AppColors.text).placeholderColor(AppColors.faint)
          .backgroundColor(AppColors.cardSoft).borderRadius(10).border({ width: 1, color: AppColors.line })
        TextInput({ placeholder: '收件邮箱', text: this.mailTo })
          .onChange((v: string) => {
            this.mailTo = v;
          }).height(36).layoutWeight(1).type(InputType.Email)
          .fontColor(AppColors.text).placeholderColor(AppColors.faint)
          .backgroundColor(AppColors.cardSoft).borderRadius(10).border({ width: 1, color: AppColors.line })
      }.width('100%')
      TextInput({ placeholder: '发信邮箱（就是账号）', text: this.mailAccount })
        .onChange((v: string) => {
          this.mailAccount = v;
        }).height(36).width('100%').type(InputType.Email)
        .fontColor(AppColors.text).placeholderColor(AppColors.faint)
        .backgroundColor(AppColors.cardSoft).borderRadius(10).border({ width: 1, color: AppColors.line })
      TextInput({ placeholder: '授权码（不是登录密码）', text: this.mailPassword })
        .onChange((v: string) => {
          this.mailPassword = v;
        }).height(36).width('100%').type(InputType.Password)
        .fontColor(AppColors.text).placeholderColor(AppColors.faint)
        .backgroundColor(AppColors.cardSoft).borderRadius(10).border({ width: 1, color: AppColors.line })
      Row({ space: 8 }) {
        Button(this.mailBusy ? '测试中…' : '保存').height(34).fontSize(12)
          .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(17)
          .enabled(!this.mailBusy)
          .onClick(() => {
            this.saveMail(false);
          })
        Button(this.mailBusy ? '请稍候' : '测试发送').height(34).fontSize(12)
          .backgroundColor(AppColors.blueSoft).fontColor(AppColors.blue).borderRadius(17)
          .enabled(!this.mailBusy)
          .onClick(() => {
            this.testMail().catch((e: Error) => {
              this.mailMsg = `测试失败：${e.message}`;
            });
          })
        Button('清空').height(34).fontSize(12)
          .backgroundColor(AppColors.card).fontColor(AppColors.sub).borderRadius(17)
          .onClick(() => {
            this.clearMail();
          })
      }.width('100%')
      Text('QQ/163 邮箱要填「授权码」不是登录密码（邮箱网页设置里生成）；465 是加密端口，587 会自动 STARTTLS。填完先点「测试发送」。')
        .fontSize(9).fontColor(AppColors.faint).width('100%').lineHeight(14)
      if (this.mailMsg !== '') {
        Text(this.mailMsg).fontSize(10)
          .fontColor(this.mailMsg.indexOf('已') === 0 || this.mailMsg.indexOf('测试邮件已发出') === 0 ? AppColors.primary : AppColors.danger)
          .width('100%').lineHeight(15)
      }
    }

    SectionCard({ title: '每日足迹', hint: '到点把当天足迹推到坚果云 footprint/（开了邮件就同时寄一份）' }) {
      Row({ space: 8 }) {
        Text('到点推送足迹').fontSize(12).fontColor(AppColors.text).layoutWeight(1)
        Toggle({ type: ToggleType.Switch, isOn: this.fpPush })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            this.fpPush = on;
            this.saveFpSub();
          })
      }.width('100%')
      Row({ space: 4 }) {
        Text('每天').fontSize(11).fontColor(AppColors.sub).width(32)
        this.fpStepBtn('−', -60)
        Text(`${Math.floor(this.fpAt / 60)}`)
          .fontSize(16).width(30).textAlign(TextAlign.Center)
        this.fpStepBtn('+', 60)
        Text('时').fontSize(11).fontColor(AppColors.faint).margin({ right: 6 })
        this.fpStepBtn('−', -5)
        Text(`${this.fpAt % 60 < 10 ? '0' : ''}${this.fpAt % 60}`)
          .fontSize(16).width(30).textAlign(TextAlign.Center)
        this.fpStepBtn('+', 5)
        Text('分').fontSize(11).fontColor(AppColors.faint)
        Blank()
        Text(this.fpPush ? '已开' : '已关').fontSize(10)
          .fontColor(this.fpPush ? AppColors.primary : AppColors.faint)
      }.width('100%').opacity(this.fpPush ? 1 : 0.45)
      if (this.fpMsg !== '') {
        Text(this.fpMsg).fontSize(10).fontColor(AppColors.sub).width('100%').lineHeight(15)
      }
    }

    SectionCard({ title: '最近推送', hint: '每日文档与逐字稿' }) {
      if (this.pushLog.length === 0) {
        Text('还没有推送记录').fontSize(11).fontColor(AppColors.faint).width('100%')
      }
      ForEach(this.pushLog.slice(0, 4), (rec: PushRecord) => {
        Column({ space: 2 }) {
          Text(`${rec.day} ${clock(rec.at)} · ${rec.ok ? '成功' : '失败'} · ${rec.events} 事件/${rec.items} 项${rec.targets ? ` · ${rec.targets}` : ''}`)
            .fontSize(11).fontColor(rec.ok ? AppColors.success : AppColors.danger).width('100%')
          if (!rec.ok && rec.err !== '') {
            Text(rec.err.substring(0, 100)).fontSize(9).fontColor(AppColors.faint).width('100%')
          }
        }.width('100%')
      }, (rec: PushRecord) => `${rec.day}|${rec.at}`)
    }
    }
  }

  /** 什么时候推：一行入口（右侧摘要 + ›）。 */
  @Builder
  timingRow(label: string, desc: string, key: string) {
    Row({ space: 8 }) {
      Text(label).fontSize(12).fontColor(AppColors.text)
      Text(desc).fontSize(11).fontColor(AppColors.sub).layoutWeight(1).textAlign(TextAlign.End)
        .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
      Text('›').fontSize(16).fontColor(AppColors.faint)
    }.width('100%').padding({ top: 8, bottom: 8 })
      .clickEffect(AppMotion.press())
      .onClick(() => {
        this.openTimingDetail(key);
      })
  }

  /** 什么时候推：选项行（标题 + 说明 + 单选圆点）。 */
  @Builder
  timingOption(title: string, desc: string, selected: boolean, allowTap: boolean, action: () => void) {
    Row({ space: 10 }) {
      Column({ space: 2 }) {
        Text(title).fontSize(13).fontColor(selected ? AppColors.primary : AppColors.text)
        Text(desc).fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(14)
      }.alignItems(HorizontalAlign.Start).layoutWeight(1)
      Text(selected ? '●' : '○').fontSize(16).fontColor(selected ? AppColors.primary : AppColors.faint)
    }.width('100%').padding(12).backgroundColor(AppColors.card).borderRadius(14)
      .border({ width: 1, color: selected ? AppColors.primary : AppColors.line })
      .opacity(allowTap ? 1 : 0.45)
      .onClick(() => {
        if (allowTap) {
          action();
        }
      })
  }

  /** 什么时候推：某一类内容的二级设置页（对齐原版 PushTimingSheet / SleepTimingSheet）。 */
  @Builder
  timingDetailPage() {
    Row({ space: 8 }) {
      Text('‹ 返回').fontSize(12).fontColor(AppColors.primary)
        .padding({ left: 4, right: 8, top: 6, bottom: 6 })
        .onClick(() => {
          this.psTimingDetail = '';
          this.psGapOpen = false;
        })
      Text(this.timingDetailTitle()).fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
      Blank()
    }.width('100%')

    if (this.psTimingDetail === 'sleep') {
      Column({ space: 10 }) {
        this.timingOption('整理完就推', '醒来后整理完就推昨晚的睡眠摘要', this.psSleepAt < 0, true, () => {
          this.setSleepMode('settled');
        })
        this.timingOption('每天定时推昨晚的', '每天到点推前一晚的睡眠摘要', this.psSleepAt >= 0, true, () => {
          this.setSleepMode('at');
        })
        if (this.psSleepAt >= 0) {
          Row({ space: 8 }) {
            Text('推送时间').fontSize(12).fontColor(AppColors.sub).layoutWeight(1)
            Text(PushDaily.clockText(this.psSleepAt)).fontSize(14).fontColor(AppColors.text)
            Text('›').fontSize(16).fontColor(AppColors.faint)
          }.width('100%').padding(12).backgroundColor(AppColors.card).borderRadius(14)
            .border({ width: 1, color: AppColors.line })
            .onClick(() => {
              this.pickSleepTime();
            })
        }
      }.width('100%').alignItems(HorizontalAlign.Start)

      Text('睡眠摘要只包含文字，不含录音文件；开关在「推什么 → 每晚睡眠」。')
        .fontSize(11).fontColor(AppColors.faint).width('100%').lineHeight(16)
    } else {
      Column({ space: 10 }) {
        this.timingOption('有变化就推', '整理出新内容就推，最快；推过的日子有改动也会更新',
          this.timingOf(this.psTimingDetail).type === 'change', true, () => {
            this.setTimingType(this.psTimingDetail, 'change');
          })
        if (this.timingOf(this.psTimingDetail).type === 'change') {
          Row({ space: 8 }) {
            Text('两次之间至少隔').fontSize(12).fontColor(AppColors.sub).layoutWeight(1)
            Text(this.gapLabel(this.timingOf(this.psTimingDetail).gap)).fontSize(13).fontColor(AppColors.primary)
            Text(this.psGapOpen ? '⌃' : '⌄').fontSize(13).fontColor(AppColors.faint)
          }.width('100%').padding(12).backgroundColor(AppColors.card).borderRadius(14)
            .border({ width: 1, color: AppColors.line })
            .onClick(() => {
              this.psGapOpen = !this.psGapOpen;
            })
          if (this.psGapOpen) {
            Column({ space: 2 }) {
              ForEach([15, 30, 60, 120, 240], (g: number) => {
                Row({ space: 8 }) {
                  Text(this.gapLabel(g)).fontSize(12).fontColor(AppColors.text).layoutWeight(1)
                  if (this.timingOf(this.psTimingDetail).gap === g) {
                    Text('✓').fontSize(13).fontColor(AppColors.primary)
                  }
                }.width('100%').padding({ left: 12, right: 12, top: 10, bottom: 10 })
                  .onClick(() => {
                    this.setTimingGap(this.psTimingDetail, g);
                  })
              }, (g: number) => `ps_gap_${g}`)
            }.width('100%').backgroundColor(AppColors.card).borderRadius(14)
              .border({ width: 1, color: AppColors.line })
          }
        }

        this.timingOption('每天定时，推当天的', '到点推当天的内容；可以加多个时间，也能只选几天',
          this.timingOf(this.psTimingDetail).type === 'today', true, () => {
            this.setTimingType(this.psTimingDetail, 'today');
          })
        if (this.timingOf(this.psTimingDetail).type === 'today') {
          Column({ space: 8 }) {
            ForEach(this.timingOf(this.psTimingDetail).times, (m: number, idx: number) => {
              Row({ space: 8 }) {
                Text(idx === 0 ? '推送时间' : `第 ${idx + 1} 次`).fontSize(12).fontColor(AppColors.sub).width(74)
                Text(PushDaily.clockText(m)).fontSize(14).fontColor(AppColors.text).layoutWeight(1)
                if (this.timingOf(this.psTimingDetail).times.length > 1) {
                  Text('移除').fontSize(11).fontColor(AppColors.danger)
                    .padding({ left: 6, right: 6, top: 4, bottom: 4 })
                    .onClick(() => {
                      this.timingRemoveTime(this.psTimingDetail, idx);
                    })
                }
                Text('›').fontSize(15).fontColor(AppColors.faint)
              }.width('100%').padding(10).backgroundColor(AppColors.card).borderRadius(12)
                .border({ width: 1, color: AppColors.line })
                .onClick(() => {
                  this.timingEditTime(this.psTimingDetail, idx);
                })
            }, (m: number, idx: number) => `ps_time_${idx}_${m}`)
            Text('＋ 再加一个时间').fontSize(12).fontColor(AppColors.primary).width('100%')
              .padding({ top: 6, bottom: 6 })
              .onClick(() => {
                this.timingAddTime(this.psTimingDetail);
              })
            Text('每周哪几天').fontSize(11).fontColor(AppColors.faint).width('100%')
            Row({ space: 4 }) {
              ForEach([1, 2, 3, 4, 5, 6, 7], (wd: number) => {
                Text(['一', '二', '三', '四', '五', '六', '日'][wd - 1])
                  .fontSize(12).textAlign(TextAlign.Center).layoutWeight(1).height(30)
                  .fontColor(this.timingOf(this.psTimingDetail).weekdays.length === 0 ||
                    this.timingOf(this.psTimingDetail).weekdays.indexOf(wd) >= 0
                    ? AppColors.onAccent : AppColors.sub)
                  .backgroundColor(this.timingOf(this.psTimingDetail).weekdays.length === 0 ||
                    this.timingOf(this.psTimingDetail).weekdays.indexOf(wd) >= 0
                    ? AppColors.primary : AppColors.cardSoft)
                  .borderRadius(15)
                  .onClick(() => {
                    this.timingToggleWeekday(this.psTimingDetail, wd);
                  })
              }, (wd: number) => `ps_wd_${wd}`)
            }.width('100%')
            Text(this.timingOf(this.psTimingDetail).weekdays.length === 0
              ? '每天都推；点某一天可以只在那天推'
              : `只在 ${PushDaily.weekdayText(this.timingOf(this.psTimingDetail).weekdays)} 推（点满一周等于每天）`)
              .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(14)
          }.width('100%').alignItems(HorizontalAlign.Start)
        }

        if (this.timingForYesterdayAllowed()) {
          this.timingOption('每天一次，推前一天的完整内容', '适合睡前才想起看；当天推的是前一天整理好的整份内容',
            this.timingOf(this.psTimingDetail).type === 'yesterday', true, () => {
              this.setTimingType(this.psTimingDetail, 'yesterday');
            })
          if (this.timingOf(this.psTimingDetail).type === 'yesterday') {
            Row({ space: 8 }) {
              Text('推送时间').fontSize(12).fontColor(AppColors.sub).layoutWeight(1)
              Text(PushDaily.clockText(this.timingOf(this.psTimingDetail).at)).fontSize(14).fontColor(AppColors.text)
              Text('›').fontSize(16).fontColor(AppColors.faint)
            }.width('100%').padding(12).backgroundColor(AppColors.card).borderRadius(14)
              .border({ width: 1, color: AppColors.line })
              .onClick(() => {
                const cur: number = this.timingOf(this.psTimingDetail).at >= 0
                  ? this.timingOf(this.psTimingDetail).at : 8 * 60;
                this.pickClock(cur, (min: number) => {
                  this.setTiming(this.psTimingDetail, PushDaily.timingYesterday(min),
                    `已保存：每天 ${PushDaily.clockText(min)} 推前一天的`);
                });
              })
          }
        }

        this.timingOption('只手动推', '不自动推，只在「立即执行一次」里推', 
          this.timingOf(this.psTimingDetail).type === 'manual', true, () => {
            this.setTimingType(this.psTimingDetail, 'manual');
          })
      }.width('100%').alignItems(HorizontalAlign.Start)

      Text('只影响之后到点的自动推送，已经推过的内容不会重推。')
        .fontSize(11).fontColor(AppColors.faint).width('100%').lineHeight(16)
    }
  }

  /**
   * 设置 → 位置足迹二级页（#265）：
   * 不再用“查看”跳三级 LocationPage；直接把当天轨迹/停留地点/位置记录/地名与整理合并在本页。
   * 同类设置项只保留一份（记录全天位置、位置地名查询、高德 Key、整理时带上当时在、清空当天位置），
   * 具体交互与独立 LocationPage 共用 LocationFootprintView，避免两处分叉。
   */
  @Builder
  locationPage() {
    LocationFootprintView()
  }

  /** 跨页给 Record 发睡眠监测指令：seq 自增触发 @Watch('onSleepCmd')（与桌面小组件同一通道）。 */
  private sendSleepCmd(cmd: string): void {
    const cur: number | undefined = AppStorage.get<number>('sleepCmdSeq');
    const seq: number = (cur === undefined ? 0 : cur) + 1;
    AppStorage.setOrCreate<string>('sleepCmd', cmd);
    AppStorage.setOrCreate<number>('sleepCmdSeq', seq);
  }

  @Builder
  nightPage() {
    SectionCard({ title: '夜间睡眠', hint: '鼾声、睡眠监测与夜间采集策略' }) {
      Column({ space: 10 }) {
        Row({ space: 8 }) {
          this.settingLabel('睡眠监测', `当前 ${this.sleepingNow ? '监测中' : (this.autoSleepOn ? '自动待命' : '手动')}`)
          Blank()
          Button(this.sleepingNow ? '停止睡眠监测' : '开始睡眠监测')
            .height(32).fontSize(12).padding({ left: 12, right: 12 })
            .backgroundColor(this.sleepingNow ? AppColors.danger : AppColors.primary)
            .fontColor('#FFFFFF').borderRadius(16)
            .onClick(() => {
              this.sendSleepCmd(this.sleepingNow ? 'stop' : 'start');
              this.msg = this.sleepingNow ? '已发送：停止睡眠监测' : '已发送：开始睡眠监测';
            })
        }.width('100%')
        Row({ space: 8 }) {
          this.settingLabel('夜里记录', `手机放床头，睡着后自动开始：记下几点睡、几点起，有没有打鼾、咳嗽、说梦话${this.autoSleepOn ? '' : '（已关闭）'}`)
          Toggle({ type: ToggleType.Switch, isOn: this.autoSleepOn })
            .selectedColor(AppColors.primary)
            .width(50).height(30)
            .enabled(!this.sleepingNow)
            .onChange((on: boolean) => {
              const ctx = getContext() as common.UIAbilityContext;
              this.autoSleepOn = on;
              Settings.saveAutoSleep(ctx, on);
              this.sendSleepCmd(on ? 'autoOn' : 'autoOff');
              this.msg = on ? `已开启自动睡眠：${this.nightWindowHint} 熄屏静置后自动开始` : '已关闭自动睡眠（仍可手动开始）';
            })
        }.width('100%')
        Row({ space: 8 }) {
          this.settingLabel('整晚完整识别', '当前鸿蒙始终实时整段识别；关闭后的“夜里先存声音、充电再认”暂存补认尚未实现')
          Toggle({ type: ToggleType.Switch, isOn: this.nightFullNight })
            .selectedColor(AppColors.primary)
            .width(50).height(30)
            .onChange((on: boolean) => {
              this.nightFullNight = on;
              const ctx = getContext() as common.UIAbilityContext;
              Settings.saveNightFullNight(ctx, on);
              this.msg = on ? '已开启整晚完整识别' : '已关闭整晚完整识别（鸿蒙暂未实现暂存补认，仍实时整段识别）';
            })
        }.width('100%')
      }.width('100%').alignItems(HorizontalAlign.Start)
      Divider().color(AppColors.line)
      Text('怎么记').fontSize(11).fontColor(AppColors.faint).width('100%')
      Column({ space: 8 }) {
        // 动态状态文案直接挂在 Text 上，避免 @Builder 按值传参切档后不刷新（真机验收发现）。
        Column({ space: 2 }) {
          Text('允许自动入睡时段').fontSize(13).fontColor(AppColors.text)
          Text(`当前 ${this.nightWindowHint}；按最近两周作息学习或自己设`)
            .fontSize(10).fontColor(AppColors.faint).maxLines(3)
        }.alignItems(HorizontalAlign.Start).width('100%')
        Row({ space: 6 }) {
          Button('自动（按作息）').layoutWeight(1).height(32).fontSize(11)
            .backgroundColor(this.nightAuto ? AppColors.primary : AppColors.cardSoft)
            .fontColor(this.nightAuto ? AppColors.onAccent : AppColors.sub).borderRadius(16)
            .onClick(() => {
              const ctx = getContext() as common.UIAbilityContext;
              this.pickNightMode(ctx, true);
            })
          Button('自己设').layoutWeight(1).height(32).fontSize(11)
            .backgroundColor(!this.nightAuto ? AppColors.primary : AppColors.cardSoft)
            .fontColor(!this.nightAuto ? AppColors.onAccent : AppColors.sub).borderRadius(16)
            .onClick(() => {
              const ctx = getContext() as common.UIAbilityContext;
              this.pickNightMode(ctx, false);
            })
        }.width('100%')
        if (this.nightAuto) {
          Text(this.nightAutoNote)
            .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(16)
        } else {
          Row({ space: 8 }) {
            Text('开始').fontSize(12).fontColor(AppColors.sub).width(36)
            TextInput({ text: this.nightStartText })
              .height(36).layoutWeight(1).fontSize(13)
              .fontColor(AppColors.text).placeholderColor(AppColors.faint)
              .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
              .onChange((v: string) => {
                this.nightStartText = v;
              })
              .onBlur(() => {
                this.saveNightWindow();
              })
            Text('至').fontSize(12).fontColor(AppColors.sub)
            TextInput({ text: this.nightEndText })
              .height(36).layoutWeight(1).fontSize(13)
              .fontColor(AppColors.text).placeholderColor(AppColors.faint)
              .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
              .onChange((v: string) => {
                this.nightEndText = v;
              })
              .onBlur(() => {
                this.saveNightWindow();
              })
            Text('结束').fontSize(12).fontColor(AppColors.sub).width(36)
          }.width('100%')
        }
        Text('跨午夜直接填，如 20:00 至 12:00。该时段只决定何时允许自动开始、暂定期出窗撤销；' +
          '已经确认睡着后不会因为到终点被硬停，起床由醒来证据判断。')
          .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(16)
      }.width('100%').alignItems(HorizontalAlign.Start)
      Row({ space: 8 }) {
        this.settingLabel('午睡', '午睡时段也能自动开始（默认关；默认 12:00–15:00）')
        Toggle({ type: ToggleType.Switch, isOn: this.nightNap })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            this.nightNap = on;
            const ctx = getContext() as common.UIAbilityContext;
            Settings.saveNightNap(ctx, on);
            this.msg = on ? `已开启午睡时段：${NightWindow.label(AppFlags.nightNapStartMin, AppFlags.nightNapEndMin)}` : '已关闭午睡时段';
          })
      }.width('100%')
      if (this.nightNap) {
        Row({ space: 8 }) {
          Text('开始').fontSize(12).fontColor(AppColors.sub).width(36)
          TextInput({ text: this.nightNapStartText })
            .height(36).layoutWeight(1).fontSize(13)
            .fontColor(AppColors.text).placeholderColor(AppColors.faint)
            .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
            .onChange((v: string) => {
              this.nightNapStartText = v;
            })
            .onBlur(() => {
              this.saveNightNapWindow();
            })
          Text('至').fontSize(12).fontColor(AppColors.sub)
          TextInput({ text: this.nightNapEndText })
            .height(36).layoutWeight(1).fontSize(13)
            .fontColor(AppColors.text).placeholderColor(AppColors.faint)
            .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
            .onChange((v: string) => {
              this.nightNapEndText = v;
            })
            .onBlur(() => {
              this.saveNightNapWindow();
            })
          Text('结束').fontSize(12).fontColor(AppColors.sub).width(36)
        }.width('100%')
      }
      Column({ space: 8 }) {
        Row({ space: 8 }) {
          Text('其他睡眠时段').fontSize(13).fontColor(AppColors.text)
          Text('夜班、白天补觉，最多 3 段').fontSize(10).fontColor(AppColors.faint).layoutWeight(1)
        }.width('100%')
        ForEach(this.nightCustom, (w: NightCustomWindow) => {
          Column({ space: 6 }) {
            Row({ space: 8 }) {
              Toggle({ type: ToggleType.Switch, isOn: w.enabled })
                .selectedColor(AppColors.primary)
                .width(50).height(30)
                .onChange((on: boolean) => {
                  this.toggleNightCustom(w.id, on);
                })
              Column({ space: 2 }) {
                Text(w.name).fontSize(12).fontColor(w.enabled ? AppColors.text : AppColors.faint)
                Text(NightSchedule.label(w)).fontSize(10).fontColor(AppColors.faint)
              }.alignItems(HorizontalAlign.Start).layoutWeight(1)
                .onClick(() => {
                  if (this.nightCustomOpen === w.id) {
                    this.nightCustomOpen = '';
                  } else {
                    this.nightCustomOpen = w.id;
                    this.nightCustomNameDraft = w.name;
                  }
                })
              Text(this.nightCustomOpen === w.id ? '⌃' : '⌄').fontSize(14).fontColor(AppColors.faint)
            }.width('100%').alignItems(VerticalAlign.Center)
            if (this.nightConflictNames().includes(w.name)) {
              Text(`⚠ ${w.name} 和其他睡眠时段重叠，重叠时会按并集生效`)
                .fontSize(10).fontColor('#B54708').width('100%').lineHeight(15)
            }
            if (this.nightCustomOpen === w.id) {
              TextInput({ text: w.name })
                .height(34).fontSize(12).fontColor(AppColors.text)
                .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(8)
                .onChange((v: string) => {
                  this.nightCustomNameDraft = v;
                })
                .onBlur(() => {
                  const name: string = this.nightCustomNameDraft.trim();
                  this.renameNightCustom(w.id, name === '' ? w.name : name);
                  this.saveNightCustom(this.nightCustom);
                })
              Text('开始').fontSize(10).fontColor(AppColors.sub).width('100%')
              Scroll(this.customStartScroller) {
                Row({ space: 5 }) {
                  ForEach(this.halfHours(), (m: number) => {
                    Button(NightSchedule.clock(m))
                      .height(26).fontSize(10).padding({ left: 8, right: 8 })
                      .backgroundColor(m === w.startMinute ? AppColors.primary : AppColors.card)
                      .fontColor(m === w.startMinute ? AppColors.onAccent : AppColors.sub)
                      .borderRadius(13)
                      .onClick(() => {
                        this.setNightCustomTime(w.id, true, m);
                      })
                  }, (m: number) => `${w.id}_s_${m}`)
                }
              }.scrollable(ScrollDirection.Horizontal).scrollBar(BarState.Off).width('100%')
                .onAppear(() => {
                  this.customStartScroller.scrollTo({
                    xOffset: Math.max(0, Math.floor(w.startMinute / 30) * 47 - 60), yOffset: 0, animation: false,
                  });
                })
              Text('最晚记到').fontSize(10).fontColor(AppColors.sub).width('100%')
              Scroll(this.customEndScroller) {
                Row({ space: 5 }) {
                  ForEach(this.halfHours(), (m: number) => {
                    Button(NightSchedule.clock(m))
                      .height(26).fontSize(10).padding({ left: 8, right: 8 })
                      .backgroundColor(m === w.endMinute ? AppColors.primary : AppColors.card)
                      .fontColor(m === w.endMinute ? AppColors.onAccent : AppColors.sub)
                      .borderRadius(13)
                      .onClick(() => {
                        this.setNightCustomTime(w.id, false, m);
                      })
                  }, (m: number) => `${w.id}_e_${m}`)
                }
              }.scrollable(ScrollDirection.Horizontal).scrollBar(BarState.Off).width('100%')
                .onAppear(() => {
                  this.customEndScroller.scrollTo({
                    xOffset: Math.max(0, Math.floor(w.endMinute / 30) * 47 - 60), yOffset: 0, animation: false,
                  });
                })
              Text('起床后会自动结束，起得早不用改').fontSize(9).fontColor(AppColors.faint).width('100%')
              Row({ space: 8 }) {
                Blank()
                Button('删掉这一段').height(28).fontSize(11).padding({ left: 10, right: 10 })
                  .backgroundColor(AppColors.card).fontColor(AppColors.danger).borderRadius(14)
                  .onClick(() => {
                    this.removeNightCustom(w.id);
                  })
              }.width('100%')
            }
          }
          .width('100%').padding(10).borderRadius(10)
          .backgroundColor(AppColors.cardSoft)
          .border({ width: 1, color: AppColors.line })
        }, (w: NightCustomWindow) => `${w.id}_${w.enabled}_${w.startMinute}_${w.endMinute}_${this.nightCustomOpen === w.id}_${this.nightCustomRev}`)
        if (this.nightCustom.length < NightSchedule.MAX_CUSTOM) {
          Button('＋ 再加一段（夜班、白天补觉）')
            .width('100%').height(34).fontSize(11)
            .backgroundColor(AppColors.cardSoft).fontColor(AppColors.primary)
            .borderRadius(17)
            .border({ width: 1, color: AppColors.line })
            .onClick(() => {
              this.addNightCustom();
            })
        }
      }.width('100%').alignItems(HorizontalAlign.Start)
      Divider().color(AppColors.line)
      Row({ space: 10 }) {
        this.settingLabel('同屋有人', '鼾声、咳嗽分不出是谁的，打开后写成“卧室里的鼾声”')
        Toggle({ type: ToggleType.Switch, isOn: this.nightSharedRoom })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            this.nightSharedRoom = on;
            const ctx = getContext() as common.UIAbilityContext;
            Settings.saveNightSharedRoom(ctx, on);
            this.msg = on ? '已开启同屋有人：报告文案写成“卧室里的鼾声”' : '已关闭同屋有人';
          })
      }.width('100%')
      Divider().color(AppColors.line)
      Row({ space: 10 }) {
        this.settingLabel('睡前电量提醒', '没充电且电量低于 30% 时提醒一次')
        Toggle({ type: ToggleType.Switch, isOn: this.nightLowBattery })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            this.nightLowBattery = on;
            const ctx = getContext() as common.UIAbilityContext;
            Settings.saveNightLowBattery(ctx, on);
            this.msg = on ? '已开启睡前电量提醒（低于 30% 且没充电时提醒一次）' : '已关闭睡前电量提醒';
          })
      }.width('100%')
      Divider().color(AppColors.line)
      Text('早上').fontSize(11).fontColor(AppColors.faint).width('100%')
      Row({ space: 10 }) {
        this.settingLabel('问我记梦', '起床后问一句“要记一下梦吗？”')
        Toggle({ type: ToggleType.Switch, isOn: this.nightDreamPrompt })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            this.nightDreamPrompt = on;
            const ctx = getContext() as common.UIAbilityContext;
            Settings.saveNightDreamPrompt(ctx, on);
            this.msg = on ? '已开启问我记梦' : '已关闭问我记梦';
          })
      }.width('100%')
      Divider().color(AppColors.line)
      Row({ space: 10 }) {
        this.settingLabel('个人判断', '用你点的“是 / 不是”学会分辨你卧室里的声音，攒够了才启用')
        Toggle({ type: ToggleType.Switch, isOn: this.nightPersonalModel })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            this.nightPersonalModel = on;
            const ctx = getContext() as common.UIAbilityContext;
            Settings.saveNightPersonalModel(ctx, on);
            this.refreshNightPersonalUi();
            this.msg = on ? '已开启个人判断' : '已关闭个人判断';
          })
      }.width('100%')
      Text(this.nightPersonalStatus)
        .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(16)
      Text(this.nightPersonalModel
        ? `咳嗽：暂用默认规则（鸿蒙当前只做鼾声阈值校准：是 ${AppFlags.nightSnoreYes}/20 · 不是 ${AppFlags.nightSnoreNo}/10）`
        : '咳嗽：暂用默认规则')
        .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(16)
      if (this.nightPersonalModel) {
        Row({ space: 8 }) {
          Text('攒够 20 条“是”和 10 条“不是”后，按你的反馈校准鼾声门槛')
            .fontSize(9).fontColor(AppColors.faint).layoutWeight(1).lineHeight(14)
          Button('清空重学').height(26).fontSize(10).padding({ left: 10, right: 10 })
            .backgroundColor(AppColors.cardSoft).fontColor(AppColors.danger).borderRadius(13)
            .onClick(() => {
              this.resetNightPersonalConfirm();
            })
        }.width('100%').alignItems(VerticalAlign.Center)
      }
      Divider().color(AppColors.line)
      Row({ space: 10 }) {
        this.settingLabel('鼾声中断提醒', '最近几晚鼾声中断比较多时，提示一次可以找医生看看')
        Toggle({ type: ToggleType.Switch, isOn: this.breakReminder })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            this.breakReminder = on;
            const ctx = getContext() as common.UIAbilityContext;
            Settings.saveBreakReminder(ctx, on);
            this.msg = on ? '已开启：近 7 夜 ≥3 夜中断偏多时提示一次' : '已关闭鼾声中断提醒（统计照旧）';
          })
      }.width('100%')
      Divider().color(AppColors.line)
      Text('推送').fontSize(11).fontColor(AppColors.faint).width('100%')
      Row({ space: 10 }) {
        this.settingLabel('推送里包含夜里', '一天的线索开头写“昨晚”，只推文字，录音不上传')
        Toggle({ type: ToggleType.Switch, isOn: this.nightIncludeInPush })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            this.nightIncludeInPush = on;
            const ctx = getContext() as common.UIAbilityContext;
            Settings.saveNightIncludePush(ctx, on);
            this.msg = on ? '已开启：推送里包含夜里' : '已关闭：推送里不包含夜里';
          })
      }.width('100%')
      Divider().color(AppColors.line)
      Row({ space: 10 }) {
        this.settingLabel('周报', '每周一早上汇总上周作息、一个发现、一个可以试试的办法')
        Toggle({ type: ToggleType.Switch, isOn: this.nightWeeklyReport })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            this.nightWeeklyReport = on;
            const ctx = getContext() as common.UIAbilityContext;
            Settings.saveNightWeeklyReport(ctx, on);
            this.msg = on ? '已开启睡眠周报' : '已关闭睡眠周报';
          })
      }.width('100%')
      Divider().color(AppColors.line)
      Row({ space: 10 }) {
        this.settingLabel('夜间并行记录', '实验性：进夜间后日常转写不停，与睡眠监测同时采集；默认关，异常可关回')
        Toggle({ type: ToggleType.Switch, isOn: this.nightParallel })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            const ctx = getContext() as common.UIAbilityContext;
            this.toggleNightParallel(ctx, on);
          })
      }.width('100%')
      Divider().color(AppColors.line)
      Row({ space: 8 }) {
        this.settingLabel('打开睡眠报告', '趋势、周报、声音地图与给医生的一页')
        Blank()
        Text('›').fontSize(16).fontColor(AppColors.faint)
      }.width('100%')
        .onClick(() => {
          router.pushUrl({ url: 'pages/SleepPage' }).catch((e: Error) => {
            this.msg = `打开睡眠报告失败：${e.message}`;
          });
        })
      Text('夜里的录音只存在手机里，推送只带文字。没确认的录音 7 天后删除，确认过的留 90 天，统计一直保留。结果由手机自动统计，仅供参考，不是医疗检查。')
        .fontSize(9).fontColor(AppColors.faint).width('100%').lineHeight(14)
    }
  }

  @Builder
  backupPage() {
    SectionCard({ title: '自动备份', hint: '每天一次＝滚动保留；云端同步删旧包' }) {
      Row({ space: 10 }) {
        this.settingLabel('每天自动备份', `每天 ${this.autoBackupAt} 备份一次；当天没备份过就补，不会一天备好几次`)
        Toggle({ type: ToggleType.Switch, isOn: this.autoBackup })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            this.autoBackup = on;
            const ctx = getContext() as common.UIAbilityContext;
            Settings.saveAutoBackup(ctx, on);
            this.msg = on ? `已开启：每天 ${this.autoBackupAt} 自动备份` : '已关闭自动备份';
          })
      }.width('100%')
      Row({ space: 8 }) {
        Text('备份时间').fontSize(12).fontColor(AppColors.sub).width(104)
        TextInput({ placeholder: '23:00', text: this.autoBackupAt })
          .height(36).layoutWeight(1).fontSize(13)
          .fontColor(AppColors.text).placeholderColor(AppColors.faint)
          .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
          .onChange((v: string) => {
            const ctx = getContext() as common.UIAbilityContext;
            Settings.saveAutoBackupAt(ctx, v);
            this.autoBackupAt = AppFlags.autoBackupAt;
          })
      }.width('100%').opacity(this.autoBackup ? 1 : 0.45)
      Row({ space: 6 }) {
        Text('历史版本保留').fontSize(12).fontColor(AppColors.sub).width(92)
        ForEach([3, 7, 30], (n: number) => {
          Text(`${n} 份`).fontSize(12).textAlign(TextAlign.Center).layoutWeight(1)
            .fontColor(this.backupKeep === n ? AppColors.onAccent : AppColors.sub)
            .backgroundColor(this.backupKeep === n ? AppColors.primary : AppColors.cardSoft)
            .padding({ top: 7, bottom: 7 }).borderRadius(14)
            .onClick(() => {
              this.setBackupKeep(n);
            })
        }, (n: number) => `${n}`)
      }.width('100%')
      Text('每天一次＝滚动保留；多出的旧版本在下次备份成功后自动清理，云端同步删旧包。')
        .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(15)
    }

    SectionCard({ title: '历史版本', hint: `${this.backupHistory.length} 份` }) {
      if (this.backupHistory.length === 0) {
        Text('完成一次备份后，会在这里按时间保留可恢复的版本。').fontSize(11).fontColor(AppColors.faint).width('100%')
      } else {
        Text(`历史版本 · ${this.backupHistory.length} 份 ${this.backupHistoryOpen ? '▾' : '▸'}`)
          .fontSize(13).fontColor(AppColors.text).width('100%').padding({ top: 2, bottom: 2 })
          .onClick(() => {
            this.backupHistoryOpen = !this.backupHistoryOpen;
          })
        if (this.backupHistoryOpen) {
          ForEach(this.backupHistory.slice(0, 12), (e: BackupEntry) => {
            Row({ space: 8 }) {
              Column({ space: 2 }) {
                Text(e.at > 0 ? backupWhen(e.at) : e.name).fontSize(12).fontColor(AppColors.text)
                Text(`${BackupHistory.human(e.bytes)} · ${e.name.endsWith('.zip.enc') ? '已加密' : '未加密'} · ${e.name.startsWith('resound-inc-') ? '增量包' : '完整包'}`)
                  .fontSize(10).fontColor(AppColors.faint)
              }.alignItems(HorizontalAlign.Start).layoutWeight(1)
              Text('恢复').fontSize(12).fontColor(AppColors.primary)
                .padding({ left: 10, right: 10, top: 5, bottom: 5 })
                .backgroundColor(AppColors.primarySoft).borderRadius(12)
                .onClick(() => {
                  this.pickBackupRestore(e);
                })
            }.width('100%').padding({ top: 5, bottom: 5 })
          }, (e: BackupEntry) => `${e.name}_${e.at}`)
          if (this.backupHistory.length > 12) {
            Text(`仅列最近 12 份，共 ${this.backupHistory.length} 份；更完整的加密/导出/删除可去「数据与存储」。`)
              .fontSize(10).fontColor(AppColors.faint).width('100%')
          }
        }
        if (this.backupRestoreName !== '') {
          Column({ space: 8 }) {
            Text(`从 ${this.backupRestoreAt > 0 ? backupWhen(this.backupRestoreAt) : this.backupRestoreName} 的版本恢复？`)
              .fontSize(13).fontColor(AppColors.text).width('100%')
            Text('会先自动备份当前数据，再用这份历史版本覆盖记忆库、整理结果与位置信息；音频不备份也不删除。恢复后需重启 App 生效。')
              .fontSize(10).fontColor(AppColors.sub).width('100%').lineHeight(15)
            if (this.backupRestoreEnc) {
              TextInput({ placeholder: '输入这份备份的加密口令', text: this.backupRestorePass })
                .height(36).width('100%').fontSize(13).type(InputType.Password)
                .fontColor(AppColors.text).placeholderColor(AppColors.faint)
                .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
                .onChange((v: string) => {
                  this.backupRestorePass = v;
                })
            }
            Row({ space: 8 }) {
              Button('取消').height(32).fontSize(12).layoutWeight(1)
                .backgroundColor(AppColors.card).fontColor(AppColors.sub).borderRadius(16)
                .enabled(!this.backupRestoreBusy)
                .onClick(() => {
                  this.cancelBackupRestore();
                })
              Button(this.backupRestoreBusy ? '恢复中…' : '确认恢复').height(32).fontSize(12).layoutWeight(1)
                .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(16)
                .enabled(!this.backupRestoreBusy)
                .onClick(() => {
                  this.doBackupRestore();
                })
            }.width('100%')
            if (this.backupRestoreMsg !== '') {
              Text(this.backupRestoreMsg).fontSize(11).fontColor(AppColors.sub).width('100%').lineHeight(16)
            }
          }.width('100%').padding(10).backgroundColor(AppColors.cardSoft).borderRadius(12)
        }
      }
    }

    SectionCard({ title: '坚果云 / WebDAV', hint: '备份与每日文档的云端目录' }) {
      Text(this.nutSummary).fontSize(12).fontColor(AppColors.sub).width('100%').lineHeight(18)
      Divider().color(AppColors.line)
      Text('本机凭据（只存本机，不随安装包、备份或设置导出携带）').fontSize(10).fontColor(AppColors.faint).width('100%')
      TextInput({ placeholder: 'WebDAV 地址', text: this.nutUrlInput })
        .height(36).width('100%').fontSize(13)
        .fontColor(AppColors.text).placeholderColor(AppColors.faint)
        .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
        .onChange((v: string) => {
          this.nutUrlInput = v;
        })
      TextInput({ placeholder: '坚果云账号（邮箱）', text: this.nutAccountInput })
        .height(36).width('100%').fontSize(13).type(InputType.Email)
        .fontColor(AppColors.text).placeholderColor(AppColors.faint)
        .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
        .onChange((v: string) => {
          this.nutAccountInput = v;
        })
      TextInput({ placeholder: '应用密码（已保存可留空沿用）', text: this.nutPasswordInput })
        .height(36).width('100%').fontSize(13).type(InputType.Password)
        .fontColor(AppColors.text).placeholderColor(AppColors.faint)
        .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
        .onChange((v: string) => {
          this.nutPasswordInput = v;
        })
      Button('保存坚果云凭据').height(34).fontSize(12).width('100%')
        .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(17)
        .onClick(() => {
          this.saveNutSecret();
        })
      Text('目录固定为 Resound-Memory / Resound-Backup，与涛声原版一致。')
        .fontSize(9).fontColor(AppColors.faint).width('100%').lineHeight(14)
      Button('数据与存储（备份历史 / 加密 / 恢复）').height(34).fontSize(12).width('100%')
        .backgroundColor(AppColors.blueSoft).fontColor(AppColors.blue).borderRadius(17)
        .onClick(() => {
          router.pushUrl({ url: 'pages/DataPage' });
        })
    }
  }

  private advPreviewEvents(): WatchdogEvent[] {
    return this.advEvents.length > 8 ? this.advEvents.slice(0, 8) : this.advEvents;
  }

@Builder
  advPromptLink() {
    Row({ space: 8 }) {
      Text('整理要求').fontSize(15).fontColor(AppColors.text).maxLines(1).flexShrink(0)
      Text('整理时给模型的指令').fontSize(13).fontColor(AppColors.faint).maxLines(1)
        .textOverflow({ overflow: TextOverflow.Ellipsis }).textAlign(TextAlign.End)
        .layoutWeight(1).padding({ left: 12 })
      Text('›').fontSize(16).fontColor(AppColors.faint)
    }
    .width('100%')
    .padding({ left: 18, right: 18, top: 15, bottom: 15 })
    .alignItems(VerticalAlign.Center)
    .backgroundColor(AppColors.card)
    .borderRadius(AppMetrics.cardRadius)
    .shadow({ radius: 10, color: AppColors.shadow, offsetX: 0, offsetY: 0 })
    .border({ width: this.isDark ? 0.5 : 0, color: AppColors.line })
    .onClick(() => {
      this.openDigestPrompt();
    })
  }

  @Builder
  advSectionTitle(title: string) {
    Text(title)
      .fontSize(13)
      .fontWeight(FontWeight.Medium)
      .letterSpacing(0.4)
      .lineHeight(18)
      .fontColor(AppColors.sub)
      .width('100%')
      .padding({ left: 4, right: 4 })
  }

  @Builder
  advDayPill(label: string, offset: number) {
    Text(label)
      .fontSize(13)
      .lineHeight(18)
      .fontWeight(this.advDayOffset === offset ? 500 : 400)
      .fontColor(this.advDayOffset === offset ? AppColors.text : AppColors.sub)
      .backgroundColor(this.advDayOffset === offset ? AppColors.trackThumb : Color.Transparent)
      .borderRadius(999)
      .padding({ left: 18, right: 18, top: 7, bottom: 7 })
      .onClick(() => {
        this.selectAdvDay(offset);
      })
  }

  @Builder
  advDaySwitcher() {
    Row() {
      this.advDayPill('今天', 0)
      this.advDayPill('昨天', 1)
      this.advDayPill('前天', 2)
    }
    .padding(3)
    .backgroundColor(AppColors.track)
    .borderRadius(999)
  }

  @Builder
  advStatTile(label: string, value: string, dot: ResourceColor | null) {
    Column() {
      Row({ space: 6 }) {
        if (dot !== null) {
          Row().width(6).height(6).borderRadius(3).backgroundColor(dot).flexShrink(0)
        }
        Text(label).fontSize(12).lineHeight(16).fontColor(AppColors.sub)
      }.alignItems(VerticalAlign.Center)
      Text(value)
        .fontSize(26).lineHeight(30).fontWeight(600).fontColor(AppColors.text)
        .maxLines(1).minFontSize(14).maxFontSize(26)
        .heightAdaptivePolicy(TextHeightAdaptivePolicy.MIN_FONT_SIZE_FIRST)
        .margin({ top: 6 })
    }
    .layoutWeight(1)
    .padding(16)
    .alignItems(HorizontalAlign.Start)
    .backgroundColor(AppColors.card)
    .borderRadius(AppMetrics.cardRadius)
    .shadow({ radius: 10, color: AppColors.shadow, offsetX: 0, offsetY: 0 })
    .border({ width: this.isDark ? 0.5 : 0, color: AppColors.line })
  }

  private advKilledDot(): ResourceColor | null {
    if (!this.advReady()) {
      return null;
    }
    if (this.advStats.killedCount > this.advStats.recoveredCount) {
      return AppColors.danger;
    }
    if (this.advStats.killedCount > 0) {
      return AppColors.amber;
    }
    return AppColors.success;
  }

  private advGapDot(): ResourceColor | null {
    return this.advReady() && this.advStats.gapMillis > 0 ? AppColors.amber : null;
  }

  @Builder
  advStatsRows(ready: boolean) {
    Row({ space: 10 }) {
      this.advStatTile('人声时长',
        ready ? CaptureStats.formatDuration(this.advStats.speechMillis) : '—', null)
      this.advStatTile('录音片段',
        ready ? `${this.advStats.segmentCount} 段` : '—', null)
    }.width('100%')
    Row({ space: 10 }) {
      this.advStatTile('服务在跑',
        ready ? CaptureStats.formatDuration(this.advStats.runningMillis) : '—', null)
      this.advStatTile('被关掉 / 已恢复',
        ready ? `${this.advStats.killedCount} / ${this.advStats.recoveredCount}` : '—',
        ready ? this.advKilledDot() : null)
    }.width('100%')
    Row({ space: 10 }) {
      this.advStatTile('漏录时长',
        ready ? CaptureStats.formatDuration(this.advStats.gapMillis) : '—',
        ready ? this.advGapDot() : null)
      this.advStatTile('涛声自身耗电（估算）',
        ready ? this.advPowerText() : '—', null)
    }.width('100%')
  }

  @Builder
  advStatsGrid() {
    Column({ space: 10 }) {
      // @Builder 按值传参不会因参数变化刷新；按 ready 分支重建整组卡片，切日/加载完必刷新。
      if (this.advReady()) {
        this.advStatsRows(true)
      } else {
        this.advStatsRows(false)
      }
      Text(`录音占用 ${this.advReady() ? CaptureStats.formatBytes(this.advStats.storageBytes) : '—'}。` +
        `自身耗电估算鸿蒙版暂未接入（显示“数据不足”）；同期整机耗电 ` +
        `${this.advReady() ? this.advDischargeText() : '—'}（含你用手机的全部消耗）。`)
        .fontSize(12).lineHeight(16).fontColor(AppColors.faint).width('100%').padding({ left: 6, right: 6 })
    }
    .width('100%')
  }

  private advEventColor(type: string): Resource {
    if (type === 'ServiceStarted' || type === 'Recovered' || type === 'Resumed' || type === 'MicReleased') {
      return AppColors.success;
    }
    if (type === 'Killed') {
      return AppColors.danger;
    }
    if (type === 'Paused' || type === 'MicBusy' || type === 'BootRestart') {
      return AppColors.amber;
    }
    if (type === 'InputSwitched') {
      return AppColors.primary;
    }
    return AppColors.faint;
  }

  @Builder
  advEventRow(e: WatchdogEvent, isLast: boolean) {
    Column() {
      Row() {
        Text(CaptureStats.formatClock(e.at)).fontSize(13).lineHeight(18).fontColor(AppColors.sub)
          .width(48).flexShrink(0)
        Row().width(8).height(8).borderRadius(4).backgroundColor(this.advEventColor(e.type))
          .margin({ top: 5, right: 12 }).flexShrink(0)
        Column() {
          Text(CaptureStats.eventTitle(e.type, e.detail)).fontSize(15).lineHeight(21)
            .fontColor(AppColors.text).width('100%')
          if (CaptureStats.humanDetail(e.detail) !== '') {
            Text(CaptureStats.humanDetail(e.detail)).fontSize(12).lineHeight(16).fontColor(AppColors.sub)
              .width('100%')
          }
        }.layoutWeight(1).alignItems(HorizontalAlign.Start)
        if (e.batteryPercent >= 0) {
          Text(`${e.batteryPercent}%${e.charging ? ' ⚡' : ''}`).fontSize(12).lineHeight(18)
            .fontColor(AppColors.faint).flexShrink(0)
        }
      }
      .width('100%')
      .alignItems(VerticalAlign.Top)
      .padding({ top: 10, bottom: 10 })
      if (!isLast) {
        Divider().color(AppColors.line).margin({ left: 68 })
      }
    }
    .width('100%')
  }

  @Builder
  advWatchdogSection() {
    Column({ space: 10 }) {
      this.advSectionTitle('守护记录')
      Column() {
        if (!this.advReady()) {
          Text(this.advLoading ? '正在读取…' : '这一天还没有记录')
            .fontSize(13).lineHeight(18).fontColor(AppColors.faint).width('100%').textAlign(TextAlign.Center)
            .padding({ top: 18, bottom: 18 })
        } else if (this.advEvents.length === 0) {
          Text('这一天还没有记录')
            .fontSize(13).lineHeight(18).fontColor(AppColors.faint).width('100%').textAlign(TextAlign.Center)
            .padding({ top: 18, bottom: 18 })
        } else {
          ForEach(this.advPreviewEvents(), (e: WatchdogEvent, i: number) => {
            this.advEventRow(e, i === this.advPreviewEvents().length - 1 && this.advEvents.length <= 8)
          }, (e: WatchdogEvent, i: number) => `${e.at}_${e.type}_${e.detail}_${i}`)
          if (this.advEvents.length > 8) {
            Text(`查看全部 ${this.advEvents.length} 条`)
              .fontSize(13).lineHeight(18).fontColor(AppColors.primary).textAlign(TextAlign.Center)
              .width('100%').padding({ top: 12, bottom: 12 })
              .onClick(() => {
                this.advAllOpen = true;
              })
          }
        }
      }
      .width('100%')
      .padding({ left: 18, right: 18, top: 8, bottom: 8 })
      .alignItems(HorizontalAlign.Start)
      .backgroundColor(AppColors.card)
      .borderRadius(AppMetrics.cardRadius)
      .shadow({ radius: 10, color: AppColors.shadow, offsetX: 0, offsetY: 0 })
      .border({ width: this.isDark ? 0.5 : 0, color: AppColors.line })
    }
    .width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder
  advOptionalSection() {
    Column({ space: 10 }) {
      this.advSectionTitle('可选设置')
      Column() {
        Row() {
          Text('!').fontSize(13).lineHeight(18).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
            .width(26).height(26).textAlign(TextAlign.Center).backgroundColor(AppColors.primarySoft)
            .borderRadius(8)
          Column({ space: 2 }) {
            Text('看出谁占了麦克风').fontSize(15).lineHeight(21).fontColor(AppColors.text).width('100%')
            Text('鸿蒙版无法读取其他应用的前台占用；麦克风被其他应用占用时，可下拉控制中心看绿色麦克风指示。')
              .fontSize(12).lineHeight(16).fontColor(AppColors.sub).width('100%')
          }.layoutWeight(1).margin({ left: 12, right: 8 }).alignItems(HorizontalAlign.Start)
          Text('鸿蒙限制').fontSize(12).lineHeight(16).fontColor(AppColors.faint).flexShrink(0)
        }
        .width('100%')
        .alignItems(VerticalAlign.Center)
        .padding({ top: 12, bottom: 12 })
      }
      .width('100%')
      .padding({ left: 18, right: 18, top: 6, bottom: 6 })
      .backgroundColor(AppColors.card)
      .borderRadius(AppMetrics.cardRadius)
      .shadow({ radius: 10, color: AppColors.shadow, offsetX: 0, offsetY: 0 })
      .border({ width: this.isDark ? 0.5 : 0, color: AppColors.line })
    }
    .width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder
  advExportSection() {
    Column({ space: 8 }) {
      Row() {
        Text(this.advExportBusy ? '正在导出…' : '导出问题记录')
          .fontSize(13).lineHeight(18)
          .fontColor(AppColors.primary)
          .padding({ left: 16, right: 16, top: 9, bottom: 9 })
          .backgroundColor(AppColors.primarySoft)
          .borderRadius(999)
          .onClick(() => {
            this.exportAdvReport();
          })
      }.width('100%').justifyContent(FlexAlign.Center)
      Text('遇到闪退或功能不对，导出发给开发。只含运行情况和出错位置，不含原话、待办和密钥。')
        .fontSize(12).lineHeight(16).fontColor(AppColors.faint).width('100%')
        .textAlign(TextAlign.Center).padding({ left: 4, right: 4 })
    }
    .width('100%')
  }

  @Builder
  advAllSheet() {
    Column() {
      Text(`守护记录 · ${this.advEvents.length} 条`)
        .fontSize(16).lineHeight(22).fontWeight(600).fontColor(AppColors.text).width('100%')
        .padding({ left: 24, right: 24, bottom: 12 })
      Column() {
        List() {
          ForEach(this.advEvents, (e: WatchdogEvent, i: number) => {
            ListItem() {
              this.advEventRow(e, i === this.advEvents.length - 1)
            }
          }, (e: WatchdogEvent, i: number) => `${e.at}_${e.type}_${e.detail}_${i}`)
        }
        .width('100%')
        .height('100%')
        .padding({ left: 18, right: 18, top: 6, bottom: 6 })
        .scrollBar(BarState.Off)
        .edgeEffect(EdgeEffect.Spring)
      }
      .width('100%')
      .layoutWeight(1)
      .backgroundColor(AppColors.card)
      .borderRadius(AppMetrics.cardRadius)
      .border({ width: this.isDark ? 0.5 : 0, color: AppColors.line })
      .clip(true)
      .margin({ left: 16, right: 16 })
      Row().width('100%').height(28)
    }
    .width('100%')
    .height('100%')
    .padding({ top: 2 })
    .backgroundColor(AppColors.bg)
  }

  @Builder
  advancedPage() {
    Column({ space: 10 }) {
      this.advPromptLink()

      Column({ space: 10 }) {
        this.advSectionTitle('每日统计')
        Column({ space: 12 }) {
          this.advDaySwitcher()
          this.advStatsGrid()
        }.width('100%').alignItems(HorizontalAlign.Start)
      }.width('100%').alignItems(HorizontalAlign.Start)

      this.advWatchdogSection()

      this.advOptionalSection()

      this.advExportSection()

      SectionCard({ title: '本地维护', hint: `提取 ${this.itemCount} 条 · 未完成 ${this.activeCount} 条` }) {
        Button('重建待办归档').height(34).fontSize(12).width('100%')
          .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(17)
          .onClick(() => {
            this.rebuildItems();
          })
        Text('从每天的整理结果重新汇总待办条目，不改动原话与事件。').fontSize(10).fontColor(AppColors.faint).width('100%')
      }

      SectionCard({ title: '隐私 · 这段别记', hint: '原话、录音、事件、条目一起删，删了无法恢复' }) {
        Text('删除最近一段（对齐原版：点一下先看会删多少，再确认）。已确认寻物记录、回顾和问问历史保留；' +
          '已推到坚果云或邮箱的旧文档、旧备份不自动删，需要的话自己去删。')
          .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(15)
        Row({ space: 8 }) {
          ForEach([5, 15], (m: number) => {
            Button(`最近 ${m} 分钟`).height(32).fontSize(11).layoutWeight(1)
              .backgroundColor(AppColors.dangerSoft).fontColor(AppColors.danger).borderRadius(16)
              .onClick(() => {
                this.confirmDeleteRecent(m);
              })
          }, (m: number) => `${m}`)
        }.width('100%')
        Row({ space: 8 }) {
          ForEach([30, 60], (m: number) => {
            Button(`最近 ${m} 分钟`).height(32).fontSize(11).layoutWeight(1)
              .backgroundColor(AppColors.dangerSoft).fontColor(AppColors.danger).borderRadius(16)
              .onClick(() => {
                this.confirmDeleteRecent(m);
              })
          }, (m: number) => `${m}`)
        }.width('100%')
        if (this.privacyMsg !== '') {
          Text(this.privacyMsg).fontSize(10).fontColor(AppColors.primary).width('100%').lineHeight(15)
        }
      }
    }
    .width('100%').alignItems(HorizontalAlign.Start)
  }

  build() {
    Column() {
      // 原版 SubPageBar：二级页固定顶栏「‹ 设置」+ 居中页名；首页大标题放在滚动内容里随列表滚动。
      if (this.page !== 'home') {
        this.subPageBar()
      }
      Stack({ alignContent: Alignment.TopStart }) {
        // 首页常驻：进二级页时仅 Hidden 不销毁，Scroll 偏移由框架保留，返回不回顶部。
        Scroll(this.homeScroller) {
          Column() {
            // 原版 SettingsScreen 首页头：32sp 大标题（无副标题）+ 可见搜索框，作为滚动内容第一项。
            Column() {
              Text('设置')
                .fontSize(32).lineHeight(38).fontWeight(FontWeight.Bold)
                .fontColor(AppColors.text).letterSpacing(0.2)
                .padding({ left: 4, right: 4, top: 8, bottom: 8 })
                .width('100%')
              this.searchBar()
            }
            .width('100%').alignItems(HorizontalAlign.Start).margin({ bottom: 18 })

            if (this.query.trim() !== '') {
              this.searchResults()
            } else {
              this.homePage()
            }
            if (this.msg !== '') {
              Text(this.msg).fontSize(12).fontColor(AppColors.primary).width('100%')
                .padding({ left: 4, top: 4 })
            }
          }
          .width('100%')
          // #226 对齐原版 SettingsHome：底部留白放进滚动内容末尾，Scroll 自身占满整屏、内容可穿过 Dock 胶囊。
          .padding({ left: 16, right: 16, top: 12, bottom: 24 + this.bottomPad })
        }
        .width('100%')
        .height('100%')
        .align(Alignment.TopStart)
        .scrollBar(BarState.Off)
        .opacity(this.homeA)
        .translate({ x: this.homeX })
        .visibility(this.page === 'home' ? Visibility.Visible : Visibility.Hidden)

        // 二级页按需创建，返回即销毁；其表单值都在页面级 @State，重建不丢。
        if (this.page !== 'home') {
          Scroll(this.subScroller) {
            Column({ space: 12 }) {
              if (this.page === 'capture') {
                this.capturePage()
              } else if (this.page === 'playback') {
                this.playbackPage()
              } else if (this.page === 'env') {
                this.envPage()
              } else if (this.page === 'transcript') {
                this.transcriptPage()
              } else if (this.page === 'model') {
                this.modelPage()
              } else if (this.page === 'rules') {
                this.rulesPage()
              } else if (this.page === 'skills') {
                this.skillsPage()
              } else if (this.page === 'todo') {
                this.todoPage()
              } else if (this.page === 'review') {
                this.reviewPage()
              } else if (this.page === 'push') {
                this.pushPage()
              } else if (this.page === 'location') {
                this.locationPage()
              } else if (this.page === 'night') {
                this.nightPage()
              } else if (this.page === 'backup') {
                this.backupPage()
              } else if (this.page === 'advanced') {
                this.advancedPage()
              }

              if (this.msg !== '') {
                Text(this.msg).fontSize(12).fontColor(AppColors.primary).width('100%').padding({ left: 4 })
              }
            }
            .width('100%')
            .padding({ left: 16, right: 16, top: 10, bottom: 24 + this.bottomPad })
          }
          .width('100%')
          .height('100%')
          .align(Alignment.TopStart)
          .scrollBar(BarState.Off)
          // #235 对齐原版 SettingsScreen AnimatedContent：进二级页从右侧滑入 + 淡入。
          .transition(TransitionEffect.OPACITY.combine(TransitionEffect.translate({ x: 125 }))
            .animation({ duration: AppMotion.PAGE_MS, curve: Curve.FastOutSlowIn }))
          .bindSheet($$this.advAllOpen, this.advAllSheet(), {
            height: SheetSize.LARGE,
            dragBar: true,
            showClose: false,
            backgroundColor: AppColors.bg,
          })
        }
      }
      .layoutWeight(1)
      .width('100%')
    }
    // #226 对齐原版：页面占满整屏，底部留白在各 Scroll 内容末尾（见上），不再垫在根容器上。
    .width('100%')
    .height('100%')
    .backgroundColor(AppColors.bg)
  }
}

/** 旧路由兼容页（#194 方案 B）：pages/SettingsPage 已并入主壳，旧地址打开时转回主壳「设置」页签。 */
@Entry
@Component
struct SettingsPage {
  aboutToAppear(): void {
    Runtime.shellTab = 4;
    router.replaceUrl({ url: 'pages/MainShell' }).catch((e: Error) => {
      // 转主壳失败时保持空页（正常入口已直接载主壳，不依赖这里）。
    });
  }

  build() {
    Stack() {
    }
    .width('100%')
    .height('100%')
    .backgroundColor(AppColors.bg)
  }
}
