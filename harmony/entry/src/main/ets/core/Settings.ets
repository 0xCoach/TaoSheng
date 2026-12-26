/**
 * 设置持久化：档位 / 线程数 / arena 开关。
 * 存储：preferences('taosheng_settings')，启动时读入 Runtime，改档时写回。
 */
import { preferences } from '@kit.ArkData';
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Runtime } from './Runtime';
import { NightSchedule, NightCustomWindow } from './NightSchedule';
import { DEFAULT_TIER, TIER_SMALL_ZH, TIER_SENSE_VOICE } from './ModelTier';

/** backups/index.jsonl 单行里自愈只需读取的字段。 */
interface BackupIndexAt {
  at?: number;
}

/** 跨模块共享的自动开录开关（设置页写入，录音页读取）。 */
export class AppFlags {
  /** 启动即录：新装默认打开（打开 App 就进入聆听，不必再手动点开始）。 */
  static autoStart: boolean = true;
  static autoDigest: boolean = false;
  /** 每天到点自动备份一次（默认开，对齐原版「每晚自动备份」）。 */
  static autoBackup: boolean = true;
  /** 自动备份时间点 HH:mm，默认 23:00。 */
  static autoBackupAt: string = '23:00';
  /** 上次自动备份成功的时间戳；到点判断「今天还没备过」。 */
  static lastBackupAt: number = 0;
  /** 本地留多少个备份包（滚动天数）：默认 7，原版按保留份数滚动。 */
  static backupKeep: number = 7;
  /** 备份包口令（留空=明文备份，对齐原版默认）。MVP 存偏好，HUKS 包裹加固为遗留项。 */
  static backupPassphrase: string = '';
  /** 每日回顾（日记）每天自动出一次。 */
  static autoDiary: boolean = true;
  static autoDiaryAt: string = '23:00';
  /** 每晚自动备份成功后把日记（不含原话）同步到坚果云，对齐原版「每晚同步到坚果云」，默认关。 */
  static diaryCloudSync: boolean = false;
  /** 每日文档到点自动推。 */
  static autoPush: boolean = true;
  static autoPushAt: string = '23:00';
  /** 推送渠道只选一个：'nutstore' | 'mail'（对齐原版：渠道是选其一，不是全渠道都推）。 */
  static pushChannel: string = 'nutstore';
  /** 自动睡眠：夜间时间窗 + 熄屏 + 充电/安静 10 分钟，20 分钟无操作后确认。 */
  static autoSleep: boolean = true;
  /** P1 定时整理：与“停录自动整理”互相独立；按间隔或按每日时间点二选一。 */
  static autoDigestTimer: boolean = false;
  /** 'interval'=每隔 N 分钟；'time'=每天到点（可多个）。 */
  static autoDigestMode: string = 'interval';
  static autoDigestIntervalMin: number = 30;
  static autoDigestTimes: string = '22:30';
  /** 兼容旧字段：旧版只有一个每日时间。 */
  static autoDigestAt: string = '22:30';
  static autoDigestEveryDays: number = 1;
  static autoDigestLast: string = '';
  /** 上次成功整理的时间戳和原文签名；用于分钟级间隔与“没有新原文不重复花钱”。 */
  static autoDigestLastAt: number = 0;
  static autoDigestLastSig: string = '';
  /** 整理前先思考：对 MiniMax 放宽 reasoning_effort，对方舟打开 thinking；按原版新装默认打开。 */
  static digestDeepThinking: boolean = true;
  /** #246 对齐原版 LlmFailover：当前模型出错时自动按顺序换用备用模型，默认开。 */
  static digestFailover: boolean = true;
  /** #241 对齐原版 DigestPreferenceStore：两句话停顿多久算说完（默认 10 分钟，范围 3..60）。 */
  static digestPauseMin: number = 10;
  /** #241 一直在说时最多等多久先整理前半截（默认 30 分钟，范围 15..240）。 */
  static digestMaxWaitMin: number = 30;
  /** 热词文本级纠正：只处理长度≥3、仅 1 字差异的词，默认关闭，避免误改原话。 */
  static hotwordFix: boolean = true;
  /** 位置足迹：默认关；打开并授权后随常驻录音链路采集。 */
  static locationOn: boolean = false;
  /** 是否查询地名；默认开。关掉只留坐标，整理不带地名。 */
  static locationLookup: boolean = true;
  /** 整理时把“当时在”情境行交给模型；默认开，地点缺失时自然不加。 */
  static includeSituation: boolean = true;
  /** 夜间鼾声互斥门槛：报告里用户确认“这是鼾声”越多，门槛越低；确认“是人声”越多，门槛越高。 */
  static nightSnoreVeto: number = 0.35;
  /** 鼾声中断提醒（原版 breakReminder，默认开）：近 7 夜里 ≥3 夜每小时中断 ≥5 次时提示一次。 */
  static breakReminder: boolean = true;
  static nightSnoreYes: number = 0;
  static nightSnoreNo: number = 0;
  /** 待办开始前提前几分钟提醒；0=不提醒（原版：不提醒/15/30/60/120）。 */
  static todoLeadMin: number = 15;
  /** 头一天晚上提醒：明天有时间的待办，前一晚先说一声。 */
  static todoEveningBefore: boolean = true;
  static todoEveningHour: number = 21;
  /** 首次三步引导是否走完（跳过也算走完，不再反复弹）。 */
  static onboarded: boolean = false;
  /** 首启引导里记下的进度，重进应用从上次那一步继续。 */
  static onboardStep: number = 0;
  /** 原声播放的倍速（0.75/1/1.25/1.5/2），全 App 共用。 */
  static playerSpeed: number = 1;
  /** 转写来源：'local'=随包本地模型（新装默认，NPU 优先）；'custom'=自建服务；'doubao'=豆包。 */
  static asrSource: string = 'local';
  /** 豆包走火山方舟 Agent Plan（套餐专属地址，路径多一段 plan/）；请求头/资源编号不变。 */
  static doubaoPlan: boolean = true;
  /** #244 P1 对齐原版转写设置：只在 WiFi 下转写（默认关）。 */
  static asrWifiOnly: boolean = false;
  /** 实时转写（录完一段就转）；关掉后按 asrIntervalMin 分钟一批转写。 */
  static asrRealtime: boolean = true;
  /** 非实时转写间隔（15..720 分钟），对齐原版「15 / 30 / 自定义」。 */
  static asrIntervalMin: number = 15;
  /** 非实时模式下一次转写批次的开始时间（preferences 持久化）。 */
  static asrNextFlushAt: number = 0;
  /** #247 自定义转写接口格式：openai=OpenAI 兼容 multipart；qwen=阿里云百炼千问录音识别 JSON。 */
  static asrApi: string = 'openai';
  /** #247 自定义转写地址模式：auto=自动匹配 /v1；full=完整地址。Qwen 固定完整地址。 */
  static asrUrlMode: string = 'auto';
  /** #247 说话人模式：auto=按服务默认；diarized=要求 diarized_json（模型不支持时提示改回自动）。 */
  static asrSpeakerMode: string = 'auto';
  /** #247 区分说话人与认人（原版 separateSpeakers，默认开）。 */
  static separateSpeakers: boolean = true;
  /** #247 附带热词开关（自定义完整地址/千问/豆包时是否把热词表发给服务）。 */
  static asrSendHotwords: boolean = true;
  /** #247 临时不区分说话人 / 课堂模式截止：0=关，-1=不限时，>0=截止时间戳。 */
  static classModeUntil: number = 0;
  /** #247 豆包没听出字时用自定义服务补（原版 doubaoFallback，默认关）。 */
  static doubaoFallback: boolean = false;
  /** #247 本地离线来源语言选择（auto/zh/en/ja/ko/yue；SenseVoice 用，本期仅持久化与展示）。 */
  static localLang: string = 'auto';
  /** #247 用量估算单价（留空=不估算；字符串便于原样回显）。 */
  static pricePrompt: string = '';
  static priceCompletion: string = '';
  static priceAsrHour: string = '';
  /**
   * 夜间并行（对齐原版）：日常转写消费者与睡眠监测消费者并行挂同一路采集；
   * false=接管式互斥（旧行为兜底，进夜间先摘日常）。首版默认关，待夜间真机验证
   * 垃圾段/后台存活/耗电后再放开为默认。
   */
  static nightParallel: boolean = false;
  /**
   * 允许自动进入睡眠的时间窗（开始/结束，本地分钟；end<=start 跨午夜）。
   * 只作用于「能否自动开始 / 暂定期出窗撤销」，不硬停已确认睡眠（#189/#190 边界）。
   * nightAuto=true（默认）时按原版 SleepWindows 学习最近两周作息；false 时用下面的手动档。
   * 手动档默认 20:00–12:00（与 SleepWindows.fallback 一致；原版手动入口也会带出当前生效值）。
   */
  static nightAuto: boolean = true;
  static nightStartMin: number = 20 * 60;
  static nightEndMin: number = 12 * 60;
  /** #241 对齐原版 NightSettings 的开关（保留现有 autoSleep 作为「夜里记录/自动睡眠」兼容，不翻转线上配置）。 */
  static nightFullNight: boolean = true;
  static nightSharedRoom: boolean = false;
  static nightLowBattery: boolean = true;
  static nightDreamPrompt: boolean = true;
  static nightPersonalModel: boolean = true;
  /** #245 个人判断模型是否已按反馈训练好；清空重学后为 false，等新反馈重新学。 */
  static nightPersonalReady: boolean = false;
  static nightIncludeInPush: boolean = true;
  static nightWeeklyReport: boolean = true;
  /** 午睡时段默认关；默认 12:00–15:00（原版 SleepWindows.legacy nap）。 */
  static nightNap: boolean = false;
  static nightNapStartMin: number = 12 * 60;
  static nightNapEndMin: number = 15 * 60;
  /** #245 自定义睡眠时段（夜班/白天补觉，最多 3 条；主夜与午睡仍走原字段）。 */
  static nightCustomWindows: NightCustomWindow[] = [];
  /** 桌面卡片/快捷入口一键暂停的时长（分钟），对齐原版 QuickRules 15/30/60/120。 */
  static pauseMin: number = 30;
  /** 首页今日节奏折叠态（原版 SharedPreferences "ui"/"rhythmCollapsed"，重启记住）。 */
  static rhythmCollapsed: boolean = false;
  /** 外观主题（对齐原版 prefs("ui").theme）：System=自动 / Light=浅色 / Dark=深色。 */
  static themeMode: string = 'System';
}

/** 快捷暂停可选档位（原版 QuickRules.pauses）。 */
export const PAUSE_MIN_OPTIONS: number[] = [15, 30, 60, 120];

export const STORE_NAME: string = 'taosheng_settings';
const KEY_TIER: string = 'tier';
const KEY_THREADS: string = 'numThreads';
const KEY_ARENA_OFF: string = 'arenaOff';
const KEY_AUTOSTART: string = 'autoStart';
const KEY_AUTODIGEST: string = 'autoDigest';
const KEY_AUTOBACKUP: string = 'autoBackupV2';
const KEY_AUTOBACKUP_AT: string = 'autoBackupAt';
const KEY_LASTBACKUP_AT: string = 'lastBackupAt';
const KEY_BACKUP_KEEP: string = 'backupKeep';
const KEY_BACKUP_PASS: string = 'backupPassphrase';
const KEY_AUTODIARY: string = 'autoDiary';
const KEY_AUTODIARY_AT: string = 'autoDiaryAt';
const KEY_DIARY_CLOUD: string = 'diaryCloudSync';
const KEY_AUTOPUSH: string = 'autoPush';
const KEY_AUTOPUSH_AT: string = 'autoPushAt';
const KEY_PUSH_CHANNEL: string = 'pushChannel';
const KEY_AUTOSLEEP: string = 'autoSleep';
const KEY_AUTODIGEST_TIMER: string = 'autoDigestTimer';
const KEY_AUTODIGEST_MODE: string = 'autoDigestMode';
const KEY_AUTODIGEST_INTERVAL: string = 'autoDigestIntervalMin';
const KEY_AUTODIGEST_TIMES: string = 'autoDigestTimes';
const KEY_AUTODIGEST_AT: string = 'autoDigestAt';
const KEY_AUTODIGEST_EVERY: string = 'autoDigestEveryDays';
const KEY_AUTODIGEST_LAST: string = 'autoDigestLast';
const KEY_AUTODIGEST_LAST_AT: string = 'autoDigestLastAt';
const KEY_AUTODIGEST_LAST_SIG: string = 'autoDigestLastSig';
const KEY_DIGEST_DEEP_THINKING: string = 'digestDeepThinking';
const KEY_DIGEST_FAILOVER: string = 'digestFailover';
const KEY_DIGEST_PAUSE: string = 'digestPauseMin';
const KEY_DIGEST_MAX_WAIT: string = 'digestMaxWaitMin';
const KEY_NIGHT_FULL_NIGHT: string = 'nightFullNight';
const KEY_NIGHT_SHARED_ROOM: string = 'nightSharedRoom';
const KEY_NIGHT_LOW_BATTERY: string = 'nightLowBatteryReminder';
const KEY_NIGHT_DREAM_PROMPT: string = 'nightDreamPrompt';
const KEY_NIGHT_PERSONAL_MODEL: string = 'nightPersonalModel';
const KEY_NIGHT_PERSONAL_READY: string = 'nightPersonalReady';
const KEY_NIGHT_INCLUDE_PUSH: string = 'nightIncludeInPush';
const KEY_NIGHT_WEEKLY_REPORT: string = 'nightWeeklyReport';
const KEY_NIGHT_NAP: string = 'nightNap';
const KEY_NIGHT_NAP_START: string = 'nightNapStartMin';
const KEY_NIGHT_NAP_END: string = 'nightNapEndMin';
const KEY_NIGHT_CUSTOM_WINDOWS: string = 'nightCustomWindows';
// 读音级同音纠正对齐原版：原版没有开关、转写后一律纠正，所以这里默认开。
// key 换成 v2：早期版本用字符级替换（会把读音不同的词改坏），当时把默认值写成了关，
// 旧值 false 无法与"用户主动关"区分，直接换 key 让老配置继承新默认。
const KEY_HOTWORD_FIX: string = 'hotwordFixV2';
const KEY_LOCATION_ON: string = 'locationOn';
const KEY_LOCATION_LOOKUP: string = 'locationLookup';
const KEY_INCLUDE_SITUATION: string = 'includeSituation';
const KEY_NIGHT_SNORE_VETO: string = 'nightSnoreVeto';
const KEY_BREAK_REMINDER: string = 'breakReminder';
const KEY_NIGHT_SNORE_YES: string = 'nightSnoreYes';
const KEY_NIGHT_SNORE_NO: string = 'nightSnoreNo';
const KEY_TODO_LEAD: string = 'todoLeadMin';
const KEY_TODO_EVENING: string = 'todoEveningBefore';
const KEY_TODO_EVENING_HOUR: string = 'todoEveningHour';
const KEY_ONBOARDED: string = 'onboarded';
const KEY_ONBOARD_STEP: string = 'onboardStep';
const KEY_PLAYER_SPEED: string = 'playerSpeed';
const KEY_ASR_SOURCE: string = 'asrSource';
const KEY_DOUBAO_PLAN: string = 'doubaoPlan';
const KEY_ASR_WIFI_ONLY: string = 'asrWifiOnly';
const KEY_ASR_REALTIME: string = 'asrRealtime';
const KEY_ASR_INTERVAL: string = 'asrIntervalMin';
const KEY_ASR_NEXT_FLUSH: string = 'asrNextFlushAt';
const KEY_ASR_API: string = 'asrApi';
const KEY_ASR_URL_MODE: string = 'asrUrlMode';
const KEY_ASR_SPEAKER_MODE: string = 'asrSpeakerMode';
const KEY_SEPARATE_SPEAKERS: string = 'separateSpeakers';
const KEY_ASR_SEND_HOTWORDS: string = 'asrSendHotwords';
const KEY_CLASS_MODE_UNTIL: string = 'classModeUntil';
const KEY_DOUBAO_FALLBACK: string = 'doubaoFallback';
const KEY_LOCAL_LANG: string = 'localLang';
const KEY_PRICE_PROMPT: string = 'usagePricePrompt';
const KEY_PRICE_COMPLETION: string = 'usagePriceCompletion';
const KEY_PRICE_ASR_HOUR: string = 'usagePriceAsrHour';
const KEY_NIGHT_PARALLEL: string = 'nightParallel';
const KEY_NIGHT_AUTO: string = 'nightAuto';
const KEY_NIGHT_START: string = 'nightStartMin';
const KEY_NIGHT_END: string = 'nightEndMin';
const KEY_PAUSE_MIN: string = 'pauseMin';
const KEY_RHYTHM_COLLAPSED: string = 'rhythmCollapsed';
const KEY_THEME: string = 'theme';

export const DIGEST_INTERVAL_MIN: number = 15;
export const DIGEST_INTERVAL_MAX: number = 720;

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function open(ctx: common.Context): preferences.Preferences {
  return preferences.getPreferencesSync(ctx, { name: STORE_NAME });
}

export class Settings {
  /** 启动时调用：把持久化值灌进 Runtime（坏值回落默认）。 */
  static load(ctx: common.Context): void {
    try {
      const p: preferences.Preferences = open(ctx);
      const tier: number = p.getSync(KEY_TIER, DEFAULT_TIER) as number;
      Runtime.tier = tier === TIER_SENSE_VOICE ? TIER_SENSE_VOICE : TIER_SMALL_ZH;
      Runtime.numThreads = p.getSync(KEY_THREADS, 1) as number;
      Runtime.arenaOff = p.getSync(KEY_ARENA_OFF, true) as boolean;
      AppFlags.autoStart = p.getSync(KEY_AUTOSTART, true) as boolean;
      AppFlags.autoDigest = p.getSync(KEY_AUTODIGEST, false) as boolean;
      AppFlags.autoBackup = p.getSync(KEY_AUTOBACKUP, true) as boolean;
      AppFlags.autoBackupAt = Settings.cleanClock(p.getSync(KEY_AUTOBACKUP_AT, '23:00') as string, '23:00');
      let lb: number = p.getSync(KEY_LASTBACKUP_AT, 0) as number;
      if (Number.isNaN(lb) || lb < 0) {
        lb = 0;
      }
      // 自愈：历史版本恢复时把 lastBackupAt 归零，但本机备份索引里仍有成功备份记录。
      // 0 不代表“从未备份成功”，从索引补回最近一次成功时间，避免体检卡永久误报“备份没成功”。
      if (lb === 0) {
        const healed: number = Settings.latestBackupAtFromIndex(ctx);
        if (healed > 0) {
          lb = healed;
          p.putSync(KEY_LASTBACKUP_AT, healed);
          p.flush();
          log('backup_at_healed', healed);
        }
      }
      AppFlags.lastBackupAt = lb;
      AppFlags.backupKeep = Settings.cleanKeep(p.getSync(KEY_BACKUP_KEEP, 7) as number);
      AppFlags.backupPassphrase = p.getSync(KEY_BACKUP_PASS, '') as string;
      AppFlags.autoDiary = p.getSync(KEY_AUTODIARY, true) as boolean;
      AppFlags.autoDiaryAt = Settings.cleanClock(p.getSync(KEY_AUTODIARY_AT, '23:00') as string, '23:00');
      AppFlags.diaryCloudSync = p.getSync(KEY_DIARY_CLOUD, false) as boolean;
      AppFlags.autoPush = p.getSync(KEY_AUTOPUSH, true) as boolean;
      AppFlags.autoPushAt = Settings.cleanClock(p.getSync(KEY_AUTOPUSH_AT, '23:00') as string, '23:00');
      AppFlags.pushChannel = (p.getSync(KEY_PUSH_CHANNEL, 'nutstore') as string) === 'mail' ? 'mail' : 'nutstore';
      AppFlags.autoSleep = p.getSync(KEY_AUTOSLEEP, true) as boolean;
      AppFlags.autoDigestTimer = p.getSync(KEY_AUTODIGEST_TIMER, false) as boolean;
      const mode: string = p.getSync(KEY_AUTODIGEST_MODE, 'interval') as string;
      AppFlags.autoDigestMode = mode === 'time' ? 'time' : 'interval';
      const interval: number = p.getSync(KEY_AUTODIGEST_INTERVAL, 30) as number;
      AppFlags.autoDigestIntervalMin = Settings.clampInterval(interval);
      AppFlags.autoDigestTimes = p.getSync(KEY_AUTODIGEST_TIMES,
        p.getSync(KEY_AUTODIGEST_AT, '22:30') as string) as string;
      AppFlags.autoDigestAt = p.getSync(KEY_AUTODIGEST_AT, '22:30') as string;
      AppFlags.autoDigestEveryDays = p.getSync(KEY_AUTODIGEST_EVERY, 1) as number;
      AppFlags.autoDigestLast = p.getSync(KEY_AUTODIGEST_LAST, '') as string;
      const lastAt: number = p.getSync(KEY_AUTODIGEST_LAST_AT, 0) as number;
      AppFlags.autoDigestLastAt = Number.isNaN(lastAt) ? 0 : lastAt;
      AppFlags.autoDigestLastSig = p.getSync(KEY_AUTODIGEST_LAST_SIG, '') as string;
      AppFlags.digestDeepThinking = p.getSync(KEY_DIGEST_DEEP_THINKING, true) as boolean;
      AppFlags.digestFailover = p.getSync(KEY_DIGEST_FAILOVER, true) as boolean;
      AppFlags.digestPauseMin = Settings.cleanDigestPause(p.getSync(KEY_DIGEST_PAUSE, 10) as number);
      AppFlags.digestMaxWaitMin = Settings.cleanDigestMaxWait(p.getSync(KEY_DIGEST_MAX_WAIT, 30) as number);
      AppFlags.hotwordFix = p.getSync(KEY_HOTWORD_FIX, true) as boolean;
      AppFlags.locationOn = p.getSync(KEY_LOCATION_ON, false) as boolean;
      AppFlags.locationLookup = p.getSync(KEY_LOCATION_LOOKUP, true) as boolean;
      AppFlags.includeSituation = p.getSync(KEY_INCLUDE_SITUATION, true) as boolean;
      const nv: number = p.getSync(KEY_NIGHT_SNORE_VETO, 0.35) as number;
      AppFlags.nightSnoreVeto = Number.isNaN(nv) ? 0.35 : Math.max(0.15, Math.min(0.6, nv));
      AppFlags.nightSnoreYes = p.getSync(KEY_NIGHT_SNORE_YES, 0) as number;
      AppFlags.nightSnoreNo = p.getSync(KEY_NIGHT_SNORE_NO, 0) as number;
      AppFlags.breakReminder = p.getSync(KEY_BREAK_REMINDER, true) as boolean;
      const lead: number = p.getSync(KEY_TODO_LEAD, 15) as number;
      AppFlags.todoLeadMin = Number.isNaN(lead) ? 15 : Math.max(0, Math.min(120, lead));
      AppFlags.todoEveningBefore = p.getSync(KEY_TODO_EVENING, true) as boolean;
      const eh: number = p.getSync(KEY_TODO_EVENING_HOUR, 21) as number;
      AppFlags.todoEveningHour = eh >= 18 && eh <= 23 ? eh : 21;
      AppFlags.onboarded = p.getSync(KEY_ONBOARDED, false) as boolean;
      const obStep: number = p.getSync(KEY_ONBOARD_STEP, 0) as number;
      AppFlags.onboardStep = obStep >= 0 && obStep <= 2 ? Math.floor(obStep) : 0;
      AppFlags.playerSpeed = Settings.cleanSpeed(p.getSync(KEY_PLAYER_SPEED, 1) as number);
      const src: string = p.getSync(KEY_ASR_SOURCE, 'local') as string;
      AppFlags.asrSource = src === 'doubao' ? 'doubao' : (src === 'custom' ? 'custom' : 'local');
      AppFlags.doubaoPlan = p.getSync(KEY_DOUBAO_PLAN, true) as boolean;
      AppFlags.asrWifiOnly = p.getSync(KEY_ASR_WIFI_ONLY, false) as boolean;
      AppFlags.asrRealtime = p.getSync(KEY_ASR_REALTIME, true) as boolean;
      AppFlags.asrIntervalMin = Settings.cleanAsrInterval(p.getSync(KEY_ASR_INTERVAL, 15) as number);
      const nf: number = p.getSync(KEY_ASR_NEXT_FLUSH, 0) as number;
      AppFlags.asrNextFlushAt = Number.isNaN(nf) ? 0 : nf;
      AppFlags.asrApi = (p.getSync(KEY_ASR_API, 'openai') as string) === 'qwen' ? 'qwen' : 'openai';
      AppFlags.asrUrlMode = (p.getSync(KEY_ASR_URL_MODE, 'auto') as string) === 'full' ? 'full' : 'auto';
      AppFlags.asrSpeakerMode = (p.getSync(KEY_ASR_SPEAKER_MODE, 'auto') as string) === 'diarized' ? 'diarized' : 'auto';
      AppFlags.separateSpeakers = p.getSync(KEY_SEPARATE_SPEAKERS, true) as boolean;
      AppFlags.asrSendHotwords = p.getSync(KEY_ASR_SEND_HOTWORDS, true) as boolean;
      const cm: number = p.getSync(KEY_CLASS_MODE_UNTIL, 0) as number;
      AppFlags.classModeUntil = Number.isNaN(cm) ? 0 : cm;
      AppFlags.doubaoFallback = p.getSync(KEY_DOUBAO_FALLBACK, false) as boolean;
      const ll: string = p.getSync(KEY_LOCAL_LANG, 'auto') as string;
      AppFlags.localLang = (ll === 'zh' || ll === 'en' || ll === 'ja' || ll === 'ko' || ll === 'yue') ? ll : 'auto';
      AppFlags.pricePrompt = p.getSync(KEY_PRICE_PROMPT, '') as string;
      AppFlags.priceCompletion = p.getSync(KEY_PRICE_COMPLETION, '') as string;
      AppFlags.priceAsrHour = p.getSync(KEY_PRICE_ASR_HOUR, '') as string;
      log('settings_loaded_p1', `asrWifiOnly=${AppFlags.asrWifiOnly},asrRealtime=${AppFlags.asrRealtime},asrInterval=${AppFlags.asrIntervalMin},` +
        `asrSource=${AppFlags.asrSource},asrApi=${AppFlags.asrApi},asrUrlMode=${AppFlags.asrUrlMode},` +
        `speakerMode=${AppFlags.asrSpeakerMode},separate=${AppFlags.separateSpeakers},classUntil=${AppFlags.classModeUntil},` +
        `doubaoFallback=${AppFlags.doubaoFallback}`);
      AppFlags.rhythmCollapsed = p.getSync(KEY_RHYTHM_COLLAPSED, false) as boolean;
      AppFlags.themeMode = Settings.cleanTheme(p.getSync(KEY_THEME, 'System') as string);
      AppFlags.nightParallel = p.getSync(KEY_NIGHT_PARALLEL, false) as boolean;
      AppFlags.nightAuto = p.getSync(KEY_NIGHT_AUTO, true) as boolean;
      AppFlags.nightStartMin = Settings.cleanMinute(
        p.getSync(KEY_NIGHT_START, 20 * 60) as number, 20 * 60);
      AppFlags.nightEndMin = Settings.cleanMinute(
        p.getSync(KEY_NIGHT_END, 12 * 60) as number, 12 * 60);
      AppFlags.nightFullNight = p.getSync(KEY_NIGHT_FULL_NIGHT, true) as boolean;
      AppFlags.nightSharedRoom = p.getSync(KEY_NIGHT_SHARED_ROOM, false) as boolean;
      AppFlags.nightLowBattery = p.getSync(KEY_NIGHT_LOW_BATTERY, true) as boolean;
      AppFlags.nightDreamPrompt = p.getSync(KEY_NIGHT_DREAM_PROMPT, true) as boolean;
      AppFlags.nightPersonalModel = p.getSync(KEY_NIGHT_PERSONAL_MODEL, true) as boolean;
      AppFlags.nightPersonalReady = p.getSync(KEY_NIGHT_PERSONAL_READY, false) as boolean;
      AppFlags.nightIncludeInPush = p.getSync(KEY_NIGHT_INCLUDE_PUSH, true) as boolean;
      AppFlags.nightWeeklyReport = p.getSync(KEY_NIGHT_WEEKLY_REPORT, true) as boolean;
      AppFlags.nightNap = p.getSync(KEY_NIGHT_NAP, false) as boolean;
      AppFlags.nightNapStartMin = Settings.cleanMinute(
        p.getSync(KEY_NIGHT_NAP_START, 12 * 60) as number, 12 * 60);
      AppFlags.nightNapEndMin = Settings.cleanMinute(
        p.getSync(KEY_NIGHT_NAP_END, 15 * 60) as number, 15 * 60);
      AppFlags.nightCustomWindows = NightSchedule.parse(
        p.getSync(KEY_NIGHT_CUSTOM_WINDOWS, '[]') as string);
      AppFlags.pauseMin = Settings.cleanPause(p.getSync(KEY_PAUSE_MIN, 30) as number);
      if (AppFlags.autoDigestEveryDays < 1) {
        AppFlags.autoDigestEveryDays = 1;
      }
      if (AppFlags.autoDigestTimes.trim() === '') {
        AppFlags.autoDigestTimes = AppFlags.autoDigestAt;
      }
      log('settings_loaded', `tier=${Runtime.tier},threads=${Runtime.numThreads},arenaOff=${Runtime.arenaOff},autoStart=${AppFlags.autoStart},autoDigest=${AppFlags.autoDigest},autoBackup=${AppFlags.autoBackup},autoSleep=${AppFlags.autoSleep},autoDigestTimer=${AppFlags.autoDigestTimer},autoDigestMode=${AppFlags.autoDigestMode},autoDigestInterval=${AppFlags.autoDigestIntervalMin},autoDigestTimes=${AppFlags.autoDigestTimes},autoDigestLastAt=${AppFlags.autoDigestLastAt},deepThinking=${AppFlags.digestDeepThinking},hotwordFix=${AppFlags.hotwordFix}`);
      log('settings_loaded_p0', `digestPause=${AppFlags.digestPauseMin},digestMaxWait=${AppFlags.digestMaxWaitMin},digestFailover=${AppFlags.digestFailover},` +
        `nightFull=${AppFlags.nightFullNight},nightNap=${AppFlags.nightNap},nightNapWin=${AppFlags.nightNapStartMin}-${AppFlags.nightNapEndMin},` +
        `nightShared=${AppFlags.nightSharedRoom},nightLowBattery=${AppFlags.nightLowBattery},nightDream=${AppFlags.nightDreamPrompt},` +
        `nightPersonal=${AppFlags.nightPersonalModel},nightInPush=${AppFlags.nightIncludeInPush},nightWeekly=${AppFlags.nightWeeklyReport},` +
        `nightCustom=${AppFlags.nightCustomWindows.length},snoreYes=${AppFlags.nightSnoreYes},snoreNo=${AppFlags.nightSnoreNo},` +
        `personalActive=${Settings.nightPersonalActive()},effectiveVeto=${Settings.effectiveSnoreVeto()}`);
    } catch (e) {
      const err = e as BusinessError;
      log('settings_load_error', `${err.code}:${err.message}`);
    }
  }

  static saveTier(ctx: common.Context, tier: number): void {
    Settings.put(ctx, KEY_TIER, tier);
  }

  /** 主题只认 System / Light / Dark，脏值回落跟随系统。 */
  static cleanTheme(v: string): string {
    return v === 'Light' || v === 'Dark' ? v : 'System';
  }

  static saveTheme(ctx: common.Context, mode: string): void {
    AppFlags.themeMode = Settings.cleanTheme(mode);
    Settings.put(ctx, KEY_THEME, AppFlags.themeMode);
  }

  /** 倍速只认 0.75 / 1 / 1.25 / 1.5 / 2 五档，其余一律回 1 倍（防脏值把播放搞成怪速度）。 */
  static cleanSpeed(v: number): number {
    if (!Number.isFinite(v)) {
      return 1;
    }
    const steps: number[] = [0.75, 1, 1.25, 1.5, 2];
    for (let i = 0; i < steps.length; i++) {
      if (Math.abs(steps[i] - v) < 0.01) {
        return steps[i];
      }
    }
    return 1;
  }

  static savePlayerSpeed(ctx: common.Context, speed: number): void {
    const v: number = Settings.cleanSpeed(speed);
    AppFlags.playerSpeed = v;
    Settings.put(ctx, KEY_PLAYER_SPEED, v);
  }

  /** 转写来源：custom / doubao；坏值回落自建。 */
  static saveAsrSource(ctx: common.Context, source: string): void {
    AppFlags.asrSource = source === 'doubao' ? 'doubao' : (source === 'local' ? 'local' : 'custom');
    Settings.put(ctx, KEY_ASR_SOURCE, AppFlags.asrSource);
  }

  /** #247 自定义接口格式：openai / qwen。 */
  static saveAsrApi(ctx: common.Context, api: string): void {
    AppFlags.asrApi = api === 'qwen' ? 'qwen' : 'openai';
    Settings.put(ctx, KEY_ASR_API, AppFlags.asrApi);
  }

  /** #247 自定义地址模式：auto / full。 */
  static saveAsrUrlMode(ctx: common.Context, mode: string): void {
    AppFlags.asrUrlMode = mode === 'full' ? 'full' : 'auto';
    Settings.put(ctx, KEY_ASR_URL_MODE, AppFlags.asrUrlMode);
  }

  /** #247 说话人模式：auto / diarized。 */
  static saveAsrSpeakerMode(ctx: common.Context, mode: string): void {
    AppFlags.asrSpeakerMode = mode === 'diarized' ? 'diarized' : 'auto';
    Settings.put(ctx, KEY_ASR_SPEAKER_MODE, AppFlags.asrSpeakerMode);
  }

  static saveSeparateSpeakers(ctx: common.Context, on: boolean): void {
    AppFlags.separateSpeakers = on;
    Settings.put(ctx, KEY_SEPARATE_SPEAKERS, on);
  }

  static saveAsrSendHotwords(ctx: common.Context, on: boolean): void {
    AppFlags.asrSendHotwords = on;
    Settings.put(ctx, KEY_ASR_SEND_HOTWORDS, on);
  }

  /** #247 课堂模式截止：0=关，-1=不限时，>0=截止时间戳。 */
  static saveClassModeUntil(ctx: common.Context, until: number): void {
    AppFlags.classModeUntil = Number.isNaN(until) || until < 0 ? 0 : Math.floor(until);
    Settings.put(ctx, KEY_CLASS_MODE_UNTIL, AppFlags.classModeUntil);
  }

  static saveDoubaoFallback(ctx: common.Context, on: boolean): void {
    AppFlags.doubaoFallback = on;
    Settings.put(ctx, KEY_DOUBAO_FALLBACK, on);
  }

  static saveLocalLang(ctx: common.Context, lang: string): void {
    AppFlags.localLang = (lang === 'zh' || lang === 'en' || lang === 'ja' || lang === 'ko' || lang === 'yue') ? lang : 'auto';
    Settings.put(ctx, KEY_LOCAL_LANG, AppFlags.localLang);
  }

  static saveUsagePrice(ctx: common.Context, prompt: string, completion: string, asrPerHour: string): void {
    AppFlags.pricePrompt = prompt.trim();
    AppFlags.priceCompletion = completion.trim();
    AppFlags.priceAsrHour = asrPerHour.trim();
    Settings.put(ctx, KEY_PRICE_PROMPT, AppFlags.pricePrompt);
    Settings.put(ctx, KEY_PRICE_COMPLETION, AppFlags.priceCompletion);
    Settings.put(ctx, KEY_PRICE_ASR_HOUR, AppFlags.priceAsrHour);
  }

  /** 课堂模式是否生效（不限时或未到截止时间；过期自动视为关）。 */
  static classModeActive(now: number = Date.now()): boolean {
    const u: number = AppFlags.classModeUntil;
    if (u < 0) {
      return true;
    }
    return u > 0 && now < u;
  }

  static saveDoubaoPlan(ctx: common.Context, on: boolean): void {
    AppFlags.doubaoPlan = on;
    Settings.put(ctx, KEY_DOUBAO_PLAN, on);
  }

  /** #244 转写间隔 15..720 分钟（对齐原版 MIN_INTERVAL..MAX_INTERVAL）。 */
  static cleanAsrInterval(n: number): number {
    if (Number.isNaN(n) || !Number.isFinite(n) || n < 15) {
      return 15;
    }
    return n > 720 ? 720 : Math.floor(n);
  }

  static saveAsrWifiOnly(ctx: common.Context, on: boolean): void {
    AppFlags.asrWifiOnly = on;
    Settings.put(ctx, KEY_ASR_WIFI_ONLY, on);
  }

  static saveAsrRealtime(ctx: common.Context, on: boolean): void {
    AppFlags.asrRealtime = on;
    // 切到实时清掉排期；切到按间隔则从现在起算下一批（对齐原版：选 15/30 分钟后按该间隔成批转）。
    const next: number = on ? 0 : Date.now() + AppFlags.asrIntervalMin * 60 * 1000;
    AppFlags.asrNextFlushAt = next;
    Settings.put(ctx, KEY_ASR_REALTIME, on);
    Settings.put(ctx, KEY_ASR_NEXT_FLUSH, next);
  }

  static saveAsrInterval(ctx: common.Context, n: number): void {
    AppFlags.asrIntervalMin = Settings.cleanAsrInterval(n);
    Settings.put(ctx, KEY_ASR_INTERVAL, AppFlags.asrIntervalMin);
    // 已经处于按间隔模式时，改档位即从此刻重新排下一批，避免拿旧排期立刻/过晚触发。
    if (!AppFlags.asrRealtime) {
      AppFlags.asrNextFlushAt = Date.now() + AppFlags.asrIntervalMin * 60 * 1000;
      Settings.put(ctx, KEY_ASR_NEXT_FLUSH, AppFlags.asrNextFlushAt);
    }
  }

  static saveAsrNextFlush(ctx: common.Context, at: number): void {
    AppFlags.asrNextFlushAt = at;
    Settings.put(ctx, KEY_ASR_NEXT_FLUSH, at);
  }

  static saveNightParallel(ctx: common.Context, on: boolean): void {
    AppFlags.nightParallel = on;
    Settings.put(ctx, KEY_NIGHT_PARALLEL, on);
  }

  /** 分钟必须是 0..1439 的有限数，否则回落 dft。 */
  static cleanMinute(v: number, dft: number): number {
    if (Number.isNaN(v) || !Number.isFinite(v) || v < 0 || v > 1439) {
      return dft;
    }
    return Math.floor(v);
  }

  /** 暂停时长只认 15/30/60/120 四档（就近吸附），脏值回落 30。 */
  static cleanPause(v: number): number {
    if (Number.isNaN(v) || !Number.isFinite(v) || v <= 0) {
      return 30;
    }
    let best: number = PAUSE_MIN_OPTIONS[1];
    let bestDiff: number = Infinity;
    for (let i = 0; i < PAUSE_MIN_OPTIONS.length; i++) {
      const diff: number = Math.abs(PAUSE_MIN_OPTIONS[i] - v);
      if (diff < bestDiff) {
        bestDiff = diff;
        best = PAUSE_MIN_OPTIONS[i];
      }
    }
    return best;
  }

  /** 睡眠窗口模式：自动学习（原版默认）/ 自己设。 */
  static saveNightAuto(ctx: common.Context, on: boolean): void {
    AppFlags.nightAuto = on;
    Settings.put(ctx, KEY_NIGHT_AUTO, on);
  }

  /** 自动入睡时间窗（分钟）；只作用于进入/暂定期，不硬停已确认睡眠。写入手动档并关闭自动。 */
  static saveNightWindow(ctx: common.Context, startMin: number, endMin: number): void {
    AppFlags.nightAuto = false;
    AppFlags.nightStartMin = Settings.cleanMinute(startMin, 20 * 60);
    AppFlags.nightEndMin = Settings.cleanMinute(endMin, 12 * 60);
    Settings.put(ctx, KEY_NIGHT_AUTO, false);
    Settings.put(ctx, KEY_NIGHT_START, AppFlags.nightStartMin);
    Settings.put(ctx, KEY_NIGHT_END, AppFlags.nightEndMin);
  }

  static savePauseMin(ctx: common.Context, min: number): void {
    AppFlags.pauseMin = Settings.cleanPause(min);
    Settings.put(ctx, KEY_PAUSE_MIN, AppFlags.pauseMin);
  }

  static saveThreads(ctx: common.Context, threads: number): void {
    Settings.put(ctx, KEY_THREADS, threads);
  }

  static saveArenaOff(ctx: common.Context, off: boolean): void {
    Settings.put(ctx, KEY_ARENA_OFF, off);
  }

  static saveAutoStart(ctx: common.Context, on: boolean): void {
    AppFlags.autoStart = on;
    Settings.put(ctx, KEY_AUTOSTART, on);
  }

  static saveAutoDigest(ctx: common.Context, on: boolean): void {
    AppFlags.autoDigest = on;
    Settings.put(ctx, KEY_AUTODIGEST, on);
  }

  static saveRhythmCollapsed(ctx: common.Context, collapsed: boolean): void {
    AppFlags.rhythmCollapsed = collapsed;
    Settings.put(ctx, KEY_RHYTHM_COLLAPSED, collapsed);
  }

  static saveAutoDigestTimer(ctx: common.Context, on: boolean): void {
    AppFlags.autoDigestTimer = on;
    if (on) {
      // 开启后从现在开始算间隔，避免一打开就因为旧时间戳立即整理。
      AppFlags.autoDigestLastAt = Date.now();
      Settings.put(ctx, KEY_AUTODIGEST_LAST_AT, AppFlags.autoDigestLastAt);
    }
    Settings.put(ctx, KEY_AUTODIGEST_TIMER, on);
  }

  static saveAutoDigestMode(ctx: common.Context, mode: string): void {
    AppFlags.autoDigestMode = mode === 'time' ? 'time' : 'interval';
    Settings.put(ctx, KEY_AUTODIGEST_MODE, AppFlags.autoDigestMode);
  }

  static saveAutoDigestInterval(ctx: common.Context, minutes: number): void {
    AppFlags.autoDigestIntervalMin = Settings.clampInterval(minutes);
    Settings.put(ctx, KEY_AUTODIGEST_INTERVAL, AppFlags.autoDigestIntervalMin);
  }

  static saveAutoDigestTimes(ctx: common.Context, times: string): void {
    AppFlags.autoDigestTimes = times;
    Settings.put(ctx, KEY_AUTODIGEST_TIMES, times);
  }

  static saveAutoDigestLastAt(ctx: common.Context, at: number): void {
    AppFlags.autoDigestLastAt = at;
    Settings.put(ctx, KEY_AUTODIGEST_LAST_AT, at);
  }

  static saveAutoDigestLastSig(ctx: common.Context, sig: string): void {
    AppFlags.autoDigestLastSig = sig;
    Settings.put(ctx, KEY_AUTODIGEST_LAST_SIG, sig);
  }

  static saveDigestDeepThinking(ctx: common.Context, on: boolean): void {
    AppFlags.digestDeepThinking = on;
    Settings.put(ctx, KEY_DIGEST_DEEP_THINKING, on);
  }

  static saveDigestFailover(ctx: common.Context, on: boolean): void {
    AppFlags.digestFailover = on;
    Settings.put(ctx, KEY_DIGEST_FAILOVER, on);
  }

  /** 停多久算说完了：原版范围 3..60 分钟，默认 10。 */
  static cleanDigestPause(v: number): number {
    if (Number.isNaN(v) || !Number.isFinite(v)) {
      return 10;
    }
    return Math.max(3, Math.min(60, Math.floor(v)));
  }

  /** 一直在说时最多等多久：原版范围 15..240 分钟，默认 30。 */
  static cleanDigestMaxWait(v: number): number {
    if (Number.isNaN(v) || !Number.isFinite(v)) {
      return 30;
    }
    return Math.max(15, Math.min(240, Math.floor(v)));
  }

  static saveDigestPause(ctx: common.Context, min: number): void {
    AppFlags.digestPauseMin = Settings.cleanDigestPause(min);
    Settings.put(ctx, KEY_DIGEST_PAUSE, AppFlags.digestPauseMin);
  }

  static saveDigestMaxWait(ctx: common.Context, min: number): void {
    AppFlags.digestMaxWaitMin = Settings.cleanDigestMaxWait(min);
    Settings.put(ctx, KEY_DIGEST_MAX_WAIT, AppFlags.digestMaxWaitMin);
  }

  static saveNightFullNight(ctx: common.Context, on: boolean): void {
    AppFlags.nightFullNight = on;
    Settings.put(ctx, KEY_NIGHT_FULL_NIGHT, on);
  }

  static saveNightSharedRoom(ctx: common.Context, on: boolean): void {
    AppFlags.nightSharedRoom = on;
    Settings.put(ctx, KEY_NIGHT_SHARED_ROOM, on);
  }

  static saveNightLowBattery(ctx: common.Context, on: boolean): void {
    AppFlags.nightLowBattery = on;
    Settings.put(ctx, KEY_NIGHT_LOW_BATTERY, on);
  }

  static saveNightDreamPrompt(ctx: common.Context, on: boolean): void {
    AppFlags.nightDreamPrompt = on;
    Settings.put(ctx, KEY_NIGHT_DREAM_PROMPT, on);
  }

  static saveNightPersonalModel(ctx: common.Context, on: boolean): void {
    AppFlags.nightPersonalModel = on;
    Settings.put(ctx, KEY_NIGHT_PERSONAL_MODEL, on);
  }

  static saveNightIncludePush(ctx: common.Context, on: boolean): void {
    AppFlags.nightIncludeInPush = on;
    Settings.put(ctx, KEY_NIGHT_INCLUDE_PUSH, on);
  }

  static saveNightWeeklyReport(ctx: common.Context, on: boolean): void {
    AppFlags.nightWeeklyReport = on;
    Settings.put(ctx, KEY_NIGHT_WEEKLY_REPORT, on);
  }

  static saveNightNap(ctx: common.Context, on: boolean): void {
    AppFlags.nightNap = on;
    Settings.put(ctx, KEY_NIGHT_NAP, on);
  }

  static saveNightNapWindow(ctx: common.Context, startMin: number, endMin: number): void {
    AppFlags.nightNapStartMin = Settings.cleanMinute(startMin, 12 * 60);
    AppFlags.nightNapEndMin = Settings.cleanMinute(endMin, 15 * 60);
    Settings.put(ctx, KEY_NIGHT_NAP_START, AppFlags.nightNapStartMin);
    Settings.put(ctx, KEY_NIGHT_NAP_END, AppFlags.nightNapEndMin);
  }

  static saveNightCustomWindows(ctx: common.Context, list: NightCustomWindow[]): void {
    AppFlags.nightCustomWindows = NightSchedule.sanitize(list);
    Settings.put(ctx, KEY_NIGHT_CUSTOM_WINDOWS, NightSchedule.toJson(AppFlags.nightCustomWindows));
  }

  static clampInterval(minutes: number): number {
    if (Number.isNaN(minutes) || minutes < DIGEST_INTERVAL_MIN) {
      return DIGEST_INTERVAL_MIN;
    }
    if (minutes > DIGEST_INTERVAL_MAX) {
      return DIGEST_INTERVAL_MAX;
    }
    return Math.floor(minutes);
  }

  static saveAutoDigestAt(ctx: common.Context, at: string): void {
    AppFlags.autoDigestAt = at;
    Settings.put(ctx, KEY_AUTODIGEST_AT, at);
  }

  static saveAutoDigestEvery(ctx: common.Context, days: number): void {
    AppFlags.autoDigestEveryDays = days < 1 ? 1 : days;
    Settings.put(ctx, KEY_AUTODIGEST_EVERY, AppFlags.autoDigestEveryDays);
  }

  static saveAutoDigestLast(ctx: common.Context, day: string): void {
    AppFlags.autoDigestLast = day;
    Settings.put(ctx, KEY_AUTODIGEST_LAST, day);
  }

  static saveHotwordFix(ctx: common.Context, on: boolean): void {
    AppFlags.hotwordFix = on;
    Settings.put(ctx, KEY_HOTWORD_FIX, on);
  }

  static saveLocationOn(ctx: common.Context, on: boolean): void {
    AppFlags.locationOn = on;
    Settings.put(ctx, KEY_LOCATION_ON, on);
  }

  static saveLocationLookup(ctx: common.Context, on: boolean): void {
    AppFlags.locationLookup = on;
    Settings.put(ctx, KEY_LOCATION_LOOKUP, on);
  }

  static saveIncludeSituation(ctx: common.Context, on: boolean): void {
    AppFlags.includeSituation = on;
    Settings.put(ctx, KEY_INCLUDE_SITUATION, on);
  }

  /** 个人判断（鼾声）是否已攒够样本启用：是 ≥20 且 不是 ≥10，且总开关打开。 */
  static nightPersonalActive(): boolean {
    return AppFlags.nightPersonalModel && AppFlags.nightPersonalReady &&
      AppFlags.nightSnoreYes >= 20 && AppFlags.nightSnoreNo >= 10;
  }

  /** 实际下发给夜间检测的鼾声互斥门槛：个人判断未启用/关闭时始终用默认 0.35。 */
  static effectiveSnoreVeto(): number {
    return Settings.nightPersonalActive() ? AppFlags.nightSnoreVeto : 0.35;
  }

  /**
   * 用户确认一段“是鼾声/是人声”后：累计“是/不是”样本；够 20/10 才启用个人门槛，
   * 门槛按 (不是 - 是) 微调，越确认是鼾声越宽松、越否定越严格（0.15..0.60）。
   * 鸿蒙当前个人判断为鼾声阈值校准；咳嗽类样本与逻辑回归权重待后续补齐。
   */
  static saveNightFeedback(ctx: common.Context, isSnore: boolean): void {
    if (isSnore) {
      AppFlags.nightSnoreYes += 1;
      Settings.put(ctx, KEY_NIGHT_SNORE_YES, AppFlags.nightSnoreYes);
    } else {
      AppFlags.nightSnoreNo += 1;
      Settings.put(ctx, KEY_NIGHT_SNORE_NO, AppFlags.nightSnoreNo);
    }
    if (AppFlags.nightSnoreYes >= 20 && AppFlags.nightSnoreNo >= 10) {
      const delta: number = (AppFlags.nightSnoreNo - AppFlags.nightSnoreYes) * 0.01;
      AppFlags.nightSnoreVeto = Math.max(0.15, Math.min(0.6, 0.35 + delta));
      AppFlags.nightPersonalReady = true;
    } else {
      AppFlags.nightSnoreVeto = 0.35;
      AppFlags.nightPersonalReady = false;
    }
    Settings.put(ctx, KEY_NIGHT_SNORE_VETO, AppFlags.nightSnoreVeto);
    Settings.put(ctx, KEY_NIGHT_PERSONAL_READY, AppFlags.nightPersonalReady);
  }

  /**
   * 设置里“清空重学”：忘掉已学到的门槛，等下一次新反馈再从头学；
   * 保留用户已经点过的“是/不是”计数、事件反馈和录音（对齐原版确认文案）。
   */
  static resetNightPersonal(ctx: common.Context): void {
    AppFlags.nightSnoreVeto = 0.35;
    AppFlags.nightPersonalReady = false;
    Settings.put(ctx, KEY_NIGHT_SNORE_VETO, 0.35);
    Settings.put(ctx, KEY_NIGHT_PERSONAL_READY, false);
    log('night_personal_reset', 'ok');
  }

  static saveAutoBackup(ctx: common.Context, on: boolean): void {
    AppFlags.autoBackup = on;
    Settings.put(ctx, KEY_AUTOBACKUP, on);
  }

  /** 「23:00」→ 1380；非法返回 -1。定时任务只认这个口径。 */
  static clockMin(s: string): number {
    const t: string = s === undefined || s === null ? '' : `${s}`.trim();
    const parts: string[] = t.split(':');
    if (parts.length !== 2) {
      return -1;
    }
    const h: number = Number(parts[0]);
    const m: number = Number(parts[1]);
    if (Number.isNaN(h) || Number.isNaN(m) || h < 0 || h > 23 || m < 0 || m > 59) {
      return -1;
    }
    return Math.floor(h) * 60 + Math.floor(m);
  }

  static cleanClock(s: string, dft: string): string {
    const n: number = Settings.clockMin(s);
    if (n < 0) {
      return dft;
    }
    const h: number = Math.floor(n / 60);
    const m: number = n % 60;
    return `${h < 10 ? '0' : ''}${h}:${m < 10 ? '0' : ''}${m}`;
  }

  /** 保留份数：1～30，默认 7。 */
  static cleanKeep(n: number): number {
    if (Number.isNaN(n) || n < 1) {
      return 7;
    }
    return n > 30 ? 30 : Math.floor(n);
  }

  static saveAutoBackupAt(ctx: common.Context, at: string): void {
    AppFlags.autoBackupAt = Settings.cleanClock(at, '23:00');
    Settings.put(ctx, KEY_AUTOBACKUP_AT, AppFlags.autoBackupAt);
  }

  static saveLastBackupAt(ctx: common.Context, at: number): void {
    AppFlags.lastBackupAt = at;
    Settings.put(ctx, KEY_LASTBACKUP_AT, at);
  }

  /**
   * 从本机备份索引 backups/index.jsonl 取最近一次成功备份时间（毫秒）。
   * 只接受 >0 且不晚于当前时间的时间戳，坏行/未来时间忽略；索引不存在返回 0。
   */
  private static latestBackupAtFromIndex(ctx: common.Context): number {
    const path: string = `${ctx.filesDir}/backups/index.jsonl`;
    try {
      if (!fileIo.accessSync(path)) {
        return 0;
      }
      const text: string = fileIo.readTextSync(path);
      const lines: string[] = text.split('\n');
      const now: number = Date.now();
      let best: number = 0;
      for (let i = 0; i < lines.length; i++) {
        const s: string = lines[i].trim();
        if (s === '') {
          continue;
        }
        try {
          const rec: BackupIndexAt = JSON.parse(s) as BackupIndexAt;
          const at: number = rec.at === undefined ? 0 : (rec.at as number);
          if (at > best && at > 0 && at <= now) {
            best = at;
          }
        } catch (e) {
          // 坏行跳过，不影响其余记录
        }
      }
      return best;
    } catch (e) {
      return 0;
    }
  }

  static saveBackupKeep(ctx: common.Context, keep: number): void {
    AppFlags.backupKeep = Settings.cleanKeep(keep);
    Settings.put(ctx, KEY_BACKUP_KEEP, AppFlags.backupKeep);
  }

  /** 备份口令：留空即明文；存储为偏好，HUKS 包裹加固待后续。 */
  static saveBackupPassphrase(ctx: common.Context, pass: string): void {
    AppFlags.backupPassphrase = pass === undefined || pass === null ? '' : `${pass}`.trim();
    Settings.put(ctx, KEY_BACKUP_PASS, AppFlags.backupPassphrase);
  }

  static saveAutoDiary(ctx: common.Context, on: boolean): void {
    AppFlags.autoDiary = on;
    Settings.put(ctx, KEY_AUTODIARY, on);
  }

  static saveDiaryCloudSync(ctx: common.Context, on: boolean): void {
    AppFlags.diaryCloudSync = on;
    Settings.put(ctx, KEY_DIARY_CLOUD, on);
  }

  static saveAutoDiaryAt(ctx: common.Context, at: string): void {
    AppFlags.autoDiaryAt = Settings.cleanClock(at, '23:00');
    Settings.put(ctx, KEY_AUTODIARY_AT, AppFlags.autoDiaryAt);
  }

  static saveAutoPush(ctx: common.Context, on: boolean): void {
    AppFlags.autoPush = on;
    Settings.put(ctx, KEY_AUTOPUSH, on);
  }

  static saveAutoPushAt(ctx: common.Context, at: string): void {
    AppFlags.autoPushAt = Settings.cleanClock(at, '23:00');
    Settings.put(ctx, KEY_AUTOPUSH_AT, AppFlags.autoPushAt);
  }

  static savePushChannel(ctx: common.Context, ch: string): void {
    AppFlags.pushChannel = ch === 'mail' ? 'mail' : 'nutstore';
    Settings.put(ctx, KEY_PUSH_CHANNEL, AppFlags.pushChannel);
  }

  /** 鼾声中断提醒开关（原版 breakReminder）。关掉只是不再提示，报告里的中断统计照旧。 */
  static saveBreakReminder(ctx: common.Context, on: boolean): void {
    AppFlags.breakReminder = on;
    Settings.put(ctx, KEY_BREAK_REMINDER, on);
  }

  static saveAutoSleep(ctx: common.Context, on: boolean): void {
    AppFlags.autoSleep = on;
    Settings.put(ctx, KEY_AUTOSLEEP, on);
  }

  /** 开始前提前几分钟；0=不提醒。 */
  static saveTodoLead(ctx: common.Context, min: number): void {
    AppFlags.todoLeadMin = Math.max(0, Math.min(120, min));
    Settings.put(ctx, KEY_TODO_LEAD, AppFlags.todoLeadMin);
  }

  static saveTodoEvening(ctx: common.Context, on: boolean): void {
    AppFlags.todoEveningBefore = on;
    Settings.put(ctx, KEY_TODO_EVENING, on);
  }

  static saveTodoEveningHour(ctx: common.Context, hour: number): void {
    AppFlags.todoEveningHour = hour >= 18 && hour <= 23 ? hour : 21;
    Settings.put(ctx, KEY_TODO_EVENING_HOUR, AppFlags.todoEveningHour);
  }

  /** 三步引导走完（含“跳过”）：之后不再自动进入。 */
  static saveOnboarded(ctx: common.Context, on: boolean): void {
    AppFlags.onboarded = on;
    Settings.put(ctx, KEY_ONBOARDED, on);
  }

  /** 记下当前走到第几步，被系统收掉后回来还能接上。 */
  static saveOnboardStep(ctx: common.Context, step: number): void {
    const v: number = step < 0 ? 0 : (step > 2 ? 2 : Math.floor(step));
    AppFlags.onboardStep = v;
    Settings.put(ctx, KEY_ONBOARD_STEP, v);
  }

  private static put(ctx: common.Context, key: string, value: preferences.ValueType): void {
    try {
      const p: preferences.Preferences = open(ctx);
      p.putSync(key, value);
      p.flush((err: BusinessError) => {
        if (err) {
          log('settings_flush_error', `${err.code}:${err.message}`);
        }
      });
    } catch (e) {
      const err = e as BusinessError;
      log('settings_save_error', `${err.code}:${err.message}`);
    }
  }
}
