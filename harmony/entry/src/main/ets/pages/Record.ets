/**
 * 阶段 1 录音页：开始/停止录音、实时分段、双档切换、麦克风回环自测。
 * 纪律：hilog 统一 [TAOSHENG] key=value，便于 hdc 抓取验收。
 */
import worker, { MessageEvents } from '@ohos.worker';
import { router, promptAction, window } from '@kit.ArkUI';
import { BusinessError, batteryInfo, power } from '@kit.BasicServicesKit';
import { fileIo } from '@kit.CoreFileKit';
import { Permissions, common, wantAgent, WantAgent } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { backgroundTaskManager } from '@kit.BackgroundTasksKit';
import { sensor } from '@kit.SensorServiceKit';
import { allAllowed, requestPermissions } from './Permission';
import { Recorder, PcmSink, SAMPLE_RATE_HZ } from '../core/Recorder';
import { SessionStore } from '../core/SessionStore';
import { SegmentStore, PendingJob, SegFile, TranscriptRow } from '../core/SegmentStore';
import { ShortLines } from '../core/ShortLines';
import { AsrResult, AsrSegment } from '../core/CloudAsr';
import { AsrRouter } from '../core/AsrRouter';
import { cannScale, cannRealAlign, cannDyn1 } from 'libtaoaac.so';
import { LocalAsr, LocalAsrOptions } from '../core/LocalAsr';
import { AsrSchedule, ASR_GATE_OK, ASR_GATE_WAIT } from '../core/AsrSchedule';
import { AsrUsage } from '../core/AsrUsage';
import { AsrQueue, FailedRow } from '../core/AsrQueue';
import { Digest, DigestEvent, DigestItem, DigestResult } from '../core/Digest';
import { DigestRun } from '../core/DigestRun';
import { DigestReadiness } from '../core/DigestReadiness';
import { SkillEngine } from '../core/SkillEngine';
import { Providers, ProviderRec } from '../core/Providers';
import { Rhythm, DayRhythm } from '../core/Rhythm';
import { Stars, StarRec } from '../core/Stars';
import { TabNav } from '../common/BottomDock';
import { HomeWave } from '../common/HomeWave';
import { AppMotion } from '../common/AppMotion';
import { ShellNav } from '../common/ShellNav';
import { EventSheetStore } from '../common/EventSheetStore';
import { SwipeRow } from '../common/SwipeRow';
import { Nutstore } from '../core/Nutstore';
import { PushDaily, PushResult } from '../core/PushDaily';
import { Backup, BackupResult } from '../core/Backup';
import { Voiceprint, VpBest } from '../core/Voiceprint';
import { Diarize, DiarTurn, DiarLayout, DiarGroup, SentenceTag } from '../core/Diarize';
import { Reminders } from '../core/Reminders';
import { DueEngine } from '../core/DueEngine';
import { MemoryStore, TodoItem } from '../core/MemoryStore';
import { Things, ThingPending } from '../core/Things';
import { Topic, TopicRec, TopicTick, kindTitle, ST_RUNNING, ST_PAUSED } from '../core/Topic';
import { TopicDigest } from '../core/TopicDigest';
import { ThingsWatch } from '../core/ThingsWatch';
import { AudioExport } from '../core/AudioExport';
import { Runtime } from '../core/Runtime';
import { Settings, AppFlags } from '../core/Settings';
import { NightWindow, SleepWindow } from '../core/NightWindow';
import { NightAuto } from '../core/NightAuto';
import { NightSchedule } from '../core/NightSchedule';
import { SleepTracker } from '../core/SleepTracker';
import { MotionStill, MotionReport } from '../core/MotionStill';
import { SleepSession, SleepStore } from '../core/SleepStore';
import { NightTrend, NightPoint, NightHomeSpan, NightHomeHour } from '../core/NightTrend';
import { SleepAsr } from '../core/SleepAsr';
import { CrashLog, CrashEntry } from '../core/CrashLog';
import { Diagnostics } from '../core/Diagnostics';
import { LocationStore, LocationTracker } from '../core/LocationStore';
import { PlaybackStore } from '../core/PlaybackStore';
import { EnvSound, EnvHourSound, EnvSpan } from '../core/EnvSound';
import { EnvSoundRules } from '../core/EnvSoundRules';
import { EnvIconPainter } from '../common/EnvIcons';
import { EnvFlaggedStore } from '../common/EnvFlaggedSheet';
import { Player } from '../core/Player';
import { Quiet, QuietWindow } from '../core/Quiet';
import { Pause, PausePlan } from '../core/Pause';
import { Widget, WidgetInput, TodoSnap, CAP_ACTIVE, CAP_PAUSED, CAP_STOPPED, DEFAULT_PAUSE_MIN,
  ACT_MARK, ACT_TOPIC_PAUSE, ACT_TOPIC_RESUME, ACT_PAUSE, ACT_RESUME, ACT_START } from '../core/Widget';
import { WidgetStat, SpeechPart } from '../core/WidgetStat';
import { QuietResume } from '../core/QuietResume';
import { AudioPrep, SegStats } from '../core/AudioPrep';
import { Marks, MarkRec, MARK_SRC_RECORDING } from '../core/Marks';
import { DEFAULT_TIER, TIER_SENSE_VOICE, TIER_SMALL_ZH, tierMeta } from '../core/ModelTier';
import { AppColors, AppMetrics, EmptyState, StatusPill } from '../common/AppUi';
import { ThemeManager } from '../common/AppTheme';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

/** 自动睡眠：时间窗默认按原版 SleepWindows 学习最近两周作息（记满 7 晚前 20:00–次日 12:00，
 *  可在设置里切到“自己设”）。
 *  亮屏充电时先准备，锁屏后暂定；鼾声/咳嗽确认。
 *  窗口仅决定“何时允许自动开始 / 暂定期出窗撤销”，绝不硬停已确认的整夜会话：
 *  后者由 WakeRules 证据/超长保护收口（#189）；窗口学习本身见 NightAuto/SleepWindows（#190）。 */
const AUTO_QUIET_MS: number = 600000;
const AUTO_CONFIRM_MS: number = 1200000;
const AUTO_SCREEN_ON_CANCEL_MS: number = 120000;
/** 暂定期连续亮屏多久才算“真的不是要睡”，整夜才撤销。2 分钟太短，睡前刷会儿手机就会丢整夜。 */
const AUTO_TENTATIVE_SCREEN_CANCEL_MS: number = 30 * 60 * 1000;
/** 早晨多次亮屏按 10 分钟聚类，对齐原版 WakeRules 的 CLUSTER。 */
const AUTO_SCREEN_CLUSTER_MS: number = 600000;
// 早上亮屏后，拔电或拿起手机就是明确醒来信号，不再等满 2 分钟。
const AUTO_WAKE_FAST_MS: number = 30000;
// 拔电/拿起只在刚发生后 5 分钟内有效，避免整夜没充电时旧信号误停。
const AUTO_WAKE_FRESH_MS: number = 5 * 60 * 1000;
const AUTO_WAKE_MIN: number = 5 * 60;
/** 手动开启的整夜记录，至少记满 30 分钟才允许“早上亮屏”自动收口，避免白天刚点就被停。 */
const MANUAL_WAKE_MIN_MS: number = 30 * 60 * 1000;
const AUTO_TICK_MS: number = 10000;
const AUTO_LIGHT_MAX: number = 8;
const AUTO_ARM_TIMEOUT_MS: number = 6 * 3600000;
/** 刚入睡的 30 分钟内亮屏才允许取消；之后整夜记录不再因看时间被删。 */
const AUTO_EARLY_CANCEL_MS: number = 1800000;
/** 本人夜间说话累计满这么久，记一段“醒来”，但先不结束整夜（接电话后还要接着睡）。 */
const AUTO_SELF_TALK_AWAKE_MS: number = 120000;
/** 醒来后连续这么久既没重新打鼾、也没重新安静，才算真的起床、结束整夜。 */
const AUTO_AWAKE_FINISH_MS: number = 30 * 60 * 1000;
/** 自动睡眠被“醒了/亮屏”取消后，多久允许重新评估（不锁死整夜）。 */
const AUTO_RETRY_AFTER_CANCEL_MS: number = 30 * 60 * 1000;
/** 确认后正常结束（起床/出窗口）后，多久内不再自动开始。 */
const AUTO_SUPPRESS_AFTER_DONE_MS: number = 6 * 3600 * 1000;
/** 已确认整夜记录的超长保护上限（对齐原版 SleepWindows 时长钳制 1080 分钟 = 18 小时）。
 *  这只是失控兜底，不是起床判定：正常起床由 WakeRules 证据（亮屏簇/拔电/拿起/醒满 30 分）收口，
 *  不再到点硬切——12-19 夜就是 6:00 窗口边界把已睡会话杀掉，误判成起床。 */
const MAX_NIGHT_MS: number = 18 * 3600 * 1000;

/** "22:30" -> 1350；非法值返回 -1。 */
function clockMinute(s: string): number {
  const p: string[] = s.trim().split(':');
  if (p.length !== 2) {
    return -1;
  }
  const h: number = Number.parseInt(p[0], 10);
  const m: number = Number.parseInt(p[1], 10);
  if (Number.isNaN(h) || Number.isNaN(m) || h < 0 || h > 23 || m < 0 || m > 59) {
    return -1;
  }
  return h * 60 + m;
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

/** 每日整理时间点，支持英文/中文逗号分隔；无效项忽略，按时间升序。 */
function parseDigestTimes(s: string): number[] {  const out: number[] = [];
  const arr: string[] = s.replace(/[，;；]/g, ',').split(',');
  for (let i = 0; i < arr.length; i++) {
    const t: string = arr[i].trim();
    if (t === '') {
      continue;
    }
    const m: number = clockMinute(t);
    if (m >= 0 && !out.includes(m)) {
      out.push(m);
    }
  }
  out.sort((a: number, b: number) => a - b);
  return out;
}

/** 原文签名：段数 + 最后一段起始时间 + 落盘时间；用来判断“有没有新内容”。 */
function transcriptSig(rows: TranscriptRow[]): string {
  if (rows.length === 0) {
    return '0';
  }
  const last: TranscriptRow = rows[rows.length - 1];
  return `${rows.length}:${last.startMs}:${last.at}`;
}

/** 两个 YYYY-MM-DD 相差天数；last 为空返回 999，未来日期返回负数。 */
function dayDiff(last: string, today: string): number {
  if (last === '') {
    return 999;
  }
  const a: number = new Date(`${last}T00:00:00`).getTime();
  const b: number = new Date(`${today}T00:00:00`).getTime();
  return Math.round((b - a) / 86400000);
}

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

interface InitMsg {
  msgType: string;
  context: common.UIAbilityContext;
  tier: number;
  numThreads: number;
  arenaOff: boolean;
  vadOnly: boolean;
}

interface AudioMsg {
  msgType: string;
  samples: Float32Array;
  seq: number;
}

interface CtrlMsg {
  msgType: string;
}

/** 送去 SpeakerWorker 的一段音频：只传时间范围，wav 由 worker 自己读。 */
interface SpeakerInitMsg {
  msgType: string;
  context: common.UIAbilityContext;
}

interface SpeakerJobMsg {
  msgType: string;
  seq: number;
  path: string;
  day: string;
  starts: number[];
  ends: number[];
}

/** SpeakerWorker 回来的逐句判人结论（长度与 sentences 对齐）。 */
interface SpeakerResult {
  ok: boolean;
  seq: number;
  ms: number;
  diarMs: number;
  turns: number;
  speakers: number;
  hasTurns: boolean;
  tag: string[];
  overlap: boolean[];
  who: string[];
  score: number[];
  multi: boolean[];
  profile: string[];
  err: string;
}

interface ReadyMsg {
  msgType: string;
  ok: boolean;
  tier: number;
  loadMs: number;
  modelFile: string;
  provider: string;
  windowSize: number;
  err: string;
}

interface SegmentMsg {
  msgType: string;
  index: number;
  text: string;
  startSec: number;
  endSec: number;
  decodeMs: number;
  rtf: number;
  lang: string;
}

interface SegmentAudioMsg {
  msgType: string;
  index: number;
  startSec: number;
  endSec: number;
  samples: Float32Array;
}

interface StoppedMsg {
  msgType: string;
  segments: number;
  audioSec: number;
  decodeMs: number;
}

interface ErrorMsg {
  msgType: string;
  where: string;
  message: string;
}

class SegItem {
  i: number = 0;
  s: number = 0;
  e: number = 0;
  t: string = '';
}

class CloudLine {
  key: string = '';
  time: string = '';
  text: string = '';
  spk: number = 0;
  who: string = '';
}

/** 首页时间线筛选胶囊（对齐原版 TimelineFilter.kt）。 */
interface HomeFilterOpt {
  key: string;
  label: string;
  count: number;
}

/** 时间线按时段分组：凌晨 / 上午 / 下午 / 晚上。 */
interface HomeTimelineGroup {
  part: string;
  events: DigestEvent[];
}

/** 原话视图一段对话（相邻原话间隔 ≤5 分钟合并，对齐原版 SegmentDigestRules.spans）。 */
interface HomeRawSpan {
  key: string;
  part: string;
  startMs: number;
  endMs: number;
  rows: TranscriptRow[];
  /** 尚未整理成事件的句数。 */
  waiting: number;
  /** 已整理成的第一件事标题与起始行号（0=没有）。 */
  eventTitle: string;
  eventFrom: number;
  /** 首件事的结束行号：原话卡页脚点开也走全局事件详情抽屉（EventSheetStore）。 */
  eventTo: number;
  eventCount: number;
}

/** 原话视图列表项：时段标题（凌晨 · N 段）或一段对话卡。 */
interface HomeRawItem {
  key: string;
  isHeader: boolean;
  part: string;
  count: number;
  span: HomeRawSpan | null;
}

/** 事件上挂的提取条目分类计数（标题后最多两个 TitleChip）。 */
interface HomeCatCount {
  category: string;
  count: number;
}

/** 待确认横滑卡的混排行（待办 / 寻物按时间倒序）。 */
interface HomePendingRow {
  key: string;
  at: number;
  isThing: boolean;
  todo?: TodoItem;
  thing?: ThingPending;
}

/** 首页事件行预计算结果：换日 / 筛选重建时一次算完，避免 rebuild 时每行重复扫提取条目与环境音。 */
interface HomeEventView {
  key: string;
  e: DigestEvent;
  clock: string;
  summary: string;
  envLine: string;
  starred: boolean;
  cats: HomeCatCount[];
}

/** 首页扁平懒加载行：主卡/节奏/待确认/时间线标题 + 原话或事件（每件事独立一项）+ 底部留白。 */
interface HomeLazyRow {
  kind: string;
  key: string;
  day: string;
  part: string;
  partCount: number;
  ev: DigestEvent | null;
  clock: string;
  summary: string;
  envLine: string;
  starred: boolean;
  cats: HomeCatCount[];
  rawItem: HomeRawItem | null;
  first: boolean;
  last: boolean;
}

function newHomeLazyRow(kind: string, key: string, day: string): HomeLazyRow {
  return {
    kind: kind, key: key, day: day, part: '', partCount: 0, ev: null, clock: '', summary: '',
    envLine: '', starred: false, cats: [], rawItem: null, first: false, last: false
  };
}

/** 首页 LazyForEach 数据源：换日 / 切模式 / 切筛选时整表 reload，只创建屏内可见行。 */
class HomeRowSource implements IDataSource {
  private rows: HomeLazyRow[] = [];
  private listeners: DataChangeListener[] = [];

  totalCount(): number {
    return this.rows.length;
  }

  getData(index: number): HomeLazyRow {
    return this.rows[index];
  }

  registerDataChangeListener(listener: DataChangeListener): void {
    if (this.listeners.indexOf(listener) < 0) {
      this.listeners.push(listener);
    }
  }

  unregisterDataChangeListener(listener: DataChangeListener): void {
    const i: number = this.listeners.indexOf(listener);
    if (i >= 0) {
      this.listeners.splice(i, 1);
    }
  }

  setRows(rows: HomeLazyRow[]): void {
    this.rows = rows;
    for (let i = 0; i < this.listeners.length; i++) {
      this.listeners[i].onDataReloaded();
    }
  }
}

/** 原版 partOfDay：0–5 凌晨、6–11 上午、12–17 下午、18–23 晚上。 */
function homePartOfDay(ms: number): string {
  if (ms <= 0) {
    return '未标时间';
  }
  return homePartForHour(new Date(ms).getHours());
}

/** 只按小时取时段（节奏小时柱点击跳转用：原版 h:30 落在同一分界）。 */
function homePartForHour(h: number): string {
  if (h < 6) {
    return '凌晨';
  }
  if (h < 12) {
    return '上午';
  }
  if (h < 18) {
    return '下午';
  }
  return '晚上';
}

/** 原版 categoryColor（Theme.kt + TodayScreen.kt）。 */
function homeCatColor(cat: string): string {
  if (cat === '约定') {
    return '#2E9C93';
  }
  if (cat === '备忘') {
    return '#4F86C6';
  }
  if (cat === '灵感') {
    return '#7E68C2';
  }
  if (cat === '关键信息') {
    return '#CC5E82';
  }
  if (cat === '决定') {
    return '#34A853';
  }
  if (cat === '待办') {
    return '#F07B2E';
  }
  if (cat === '寻物') {
    return '#3A8FB7';
  }
  return '#A9803C';
}

/** 分类 Chip 浅底：主色 14% 透明度（#24RRGGBB，对齐原版 copy(alpha = 0.14f)）。 */
function homeCatBg(cat: string): string {
  if (cat === '约定') {
    return '#242E9C93';
  }
  if (cat === '备忘') {
    return '#244F86C6';
  }
  if (cat === '灵感') {
    return '#247E68C2';
  }
  if (cat === '关键信息') {
    return '#24CC5E82';
  }
  if (cat === '决定') {
    return '#2434A853';
  }
  if (cat === '待办') {
    return '#24F07B2E';
  }
  if (cat === '寻物') {
    return '#243A8FB7';
  }
  return '#24A9803C';
}

interface RecordingState {
  session: string;
  startedAt: number;
  mode: string;
}

interface HeartbeatRow {
  at: number;
  seq: number;
  running: boolean;
  session: string;
  samples: number;
  reads: number;
  buffered: number;
  overrun: number;
  soc: number;
  charging: number;
  mode: string;
  watchdog: number;
  bg: boolean;
  screen: number;
  pmode: number;
}

class PageSink implements PcmSink {
  private host: RecordView;

  constructor(host: RecordView) {
    this.host = host;
  }

  onPcm(samples: Float32Array, seq: number): void {
    this.host.handlePcm(samples, seq);
  }
}

function fmtSec(sec: number): string {
  const m: number = Math.floor(sec / 60);
  const s: number = Math.floor(sec % 60);
  return `${m < 10 ? '0' : ''}${m}:${s < 10 ? '0' : ''}${s}`;
}

function fmtClock(ms: number): string {
  const d: Date = new Date(ms);
  const h: number = d.getHours();
  const m: number = d.getMinutes();
  const s: number = d.getSeconds();
  return `${h < 10 ? '0' : ''}${h}:${m < 10 ? '0' : ''}${m}:${s < 10 ? '0' : ''}${s}`;
}

/** 只要时:分，给状态提示用（提示里带秒太吵）。 */
function fmtHm(ms: number): string {
  const d: Date = new Date(ms);
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

/** #250 调试钩子结果（--ps localtest）：真机本地识别样音/落盘链路证据，写 files/local_test_result.json。 */
interface LocalTestResult {
  caseName: string;
  raw: string;
  tier: number;
  language: string;
  ok: boolean;
  elapsedMs: number;
  durMs: number;
  textLen: number;
  text: string;
  err: string;
  pipe: boolean;
  pipeRows: number;
  pipeModel: string;
  pipeText: string;
  e2ePending: number;
  e2eRows: number;
  e2eModels: string;
  e2eText: string;
  ts: number;
}

function putAscii(dv: DataView, off: number, s: string): void {
  for (let i = 0; i < s.length; i++) {
    dv.setUint8(off + i, s.charCodeAt(i));
  }
}

function writeSilenceWavFile(path: string, dataLen: number): void {
  const sbuf: ArrayBuffer = new ArrayBuffer(44 + dataLen);
  const dv: DataView = new DataView(sbuf);
  putAscii(dv, 0, 'RIFF');
  dv.setUint32(4, 36 + dataLen, true);
  putAscii(dv, 8, 'WAVE');
  putAscii(dv, 12, 'fmt ');
  dv.setUint32(16, 16, true);
  dv.setUint16(20, 1, true);
  dv.setUint16(22, 1, true);
  dv.setUint32(24, 16000, true);
  dv.setUint32(28, 32000, true);
  dv.setUint16(32, 2, true);
  dv.setUint16(34, 16, true);
  putAscii(dv, 36, 'data');
  dv.setUint32(40, dataLen, true);
  const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE);
  fileIo.truncateSync(f.fd, 0);
  fileIo.writeSync(f.fd, sbuf);
  fileIo.closeSync(f);
}

@Component
export struct RecordView {
  /** #194 方案 B：作为 MainShell「今天」页签常驻嵌入。active=当前是否显示；bottomPad=底部悬浮胶囊预留。 */
  @Prop embedded: boolean = false;
  @Prop @Watch('onActiveChange') active: boolean = true;
  @Prop bottomPad: number = 0;
  /** 页面级 onPageShow/onPageHide 由 MainShell 通过序号广播进来（子组件没有页面生命周期回调）。 */
  @Prop @Watch('onShellShow') showSeq: number = 0;
  @Prop @Watch('onShellHide') hideSeq: number = 0;
  /** 再点当前底栏页签：回到首页顶部（对齐原版 reselect）。 */
  @StorageProp('shellReselectSeq') @Watch('onReselect') reselectSeq: number = 0;
  @StorageProp('shellReselectTab') reselectTab: number = 0;
  @State ready: boolean = false;
  @State recording: boolean = false;
  @State tier: number = DEFAULT_TIER;
  @State status: string = '初始化中…';
  /** 手动暂停的到点时刻（0 = 没暂停）。暂停期间状态行只认它，不被「已停止 / 整理中」等消息盖掉。 */
  @State pauseUntilUi: number = 0;
  @State segments: SegItem[] = [];
  @State cloudLines: CloudLine[] = [];
  @State pendingCount: number = 0;
  @State asrStatus: string = '';
  @State pushStatus: string = '';
  @State todayLine: string = '';
  /** 首页待确认（对齐原版：3 天内的待确认放首页，接受后才进未完成列表）。 */
  @State pendingTodoList: TodoItem[] = [];
  /** 寻物待确认：3 天内的全部放进待确认横滑，不再首页截断（对齐原版 PendingCarousel）。 */
  @State thingPend: ThingPending[] = [];
  @State thingPendAll: number = 0;
  /** 今日已整理事件总数与首页完整时间线（对齐原版 TodayScreen：全量、按开始时间倒序，无时间沉底）。 */
  @State todayEventCount: number = 0;
  @State todayEvents: DigestEvent[] = [];
  /** 首页时间线数据版本：事件被改名/关闭原话标记/重新整理后刷新 ForEach 键，避免沿用旧行。 */
  @State timelineRev: number = 0;
  /** 今日已落盘转写行 / 提取条目 / 标星键：时间线筛选与今日节奏共用（refreshToday 一次读盘）。 */
  @State todayRows: TranscriptRow[] = [];
  @State todayItems: DigestItem[] = [];
  @State starKeys: string[] = [];
  /** 首页时间线三秒撤销条（标重点/取消重点、删除事件；对齐原版 UndoBar）。 */
  @State undoMsg: string = '';
  private undoKind: string = '';
  private undoEvent: DigestEvent | null = null;
  private undoPrevEvents: DigestEvent[] = [];
  private undoTimer: number = -1;
  /** 时间线筛选（原版 TimelineFilter）：all / star / items / idea / meeting / media / p:人名。 */
  @State timelineFilter: string = 'all';
  /** 首页当前查看日期偏移（原版 TodayScreen.dayOffset：0 今天 / 1 昨天 / 2 前天）。 */
  @State dayOffset: number = 0;
  /** 时间线事件/原话双模式（原版 rawMode）；换天重置为事件。 */
  @State rawMode: boolean = false;
  /** 原话模式展开的对话卡 key（长原话默认收起 3 句）。 */
  @State rawExpandedKey: string = '';
  /** 首页 List 当前首个可见项索引（切换事件/原话时停在同一个时段）；只是记录位置，不参与渲染，
   * 不能用 @State，否则每滚过一项都会触发首页整页重绘造成卡顿。 */
  private homeFirstIndex: number = 0;
  /** 外观主题（首页主题胶囊与设置外观行共用；颜色本身走资源色自动跟随）。 */
  @StorageProp('appThemeMode') themeMode: string = 'System';
  @StorageProp('appThemeTick') @Watch('onThemeTick') themeTick: number = 0;
  /** 今日节奏（对齐原版 RhythmCard）：说话分钟 + 四列统计 + 24 小时分布。 */
  @State rhythmMinutes: number = 0;
  @State rhythmPeople: number = 0;
  @State rhythmIdeas: number = 0;
  @State rhythmTodos: number = 0;
  @State rhythmMeetings: number = 0;
  @State rhythmEvents: number = 0;
  @State rhythmPeakHour: number = 0;
  @State rhythmSpeechSec: number[] = [];
  @State rhythmMediaSec: number[] = [];
  @State rhythmCollapsed: boolean = false;
  /** #240 节奏卡环境层（原版 rememberHourSounds / envSpans）：每小时环境与够门槛的连续时段；未开启/不显示时为空。 */
  @State rhythmEnvHours: EnvHourSound[] = [];
  @State rhythmEnvSpans: EnvSpan[] = [];
  /** 长按环境图标时高亮的那一段下标（-1 未按住）。 */
  @State rhythmEnvLit: number = -1;
  private envCtx: CanvasRenderingContext2D = new CanvasRenderingContext2D(new RenderingContextSettings(true));
  private envCanvasW: number = 0;
  /** 今日节奏卡中的昨夜睡眠；没有完整睡眠点时为 null，不拿监控起止时间冒充睡眠。 */
  @State nightPoint: NightPoint | null = null;
  /** 与 nightPoint 对应的 24 小时睡眠/鼾声聚合，供柱图按原版强度绘制。 */
  @State nightHours: NightHomeHour[] = [];
  /** 首页模型胶囊切换后强制重绘；Providers/Digest 是静态服务，不是可观察状态。 */
  @State modelTick: number = 0;
  /** 首页「现在整理」是否在跑（防重复点）。 */
  @State digestBusy: boolean = false;
  /** 今日保留人声段总时长（毫秒，#200）；60s 周期 + 回首页立即刷新。 */
  @State speechMs: number = 0;
  /** 待确认横滑卡宽度：容器宽度变化时按一屏两张计算（对齐原版 PendingCarousel）。 */
  @State homeCardW: number = 168;
  /** 设置页「夜间睡眠」发来的命令序号（睡眠监测控制迁到设置，不再占首页）。 */
  @StorageProp('sleepCmdSeq') @Watch('onSleepCmd') sleepCmdSeq: number = 0;
  /** 设置页「录音管理」状态卡命令序号（暂停 1 小时 / 现在恢复 / 开始聆听 / 停止）。 */
  @StorageProp('captureCmdSeq') @Watch('onCaptureCmd') captureCmdSeq: number = 0;
  /** 全局事件详情抽屉保存/删除后广播：首页重读当天整理结果与标星。 */
  @StorageProp('eventDataSeq') @Watch('onEventDataSeq') eventDataSeq: number = 0;
  /** #239 环境声音：找回/纠错后唤醒转写泵；数据变化重绘首页环境行与节奏图标。 */
  @StorageProp('envRestoreSeq') @Watch('onEnvRestore') envRestoreSeq: number = 0;
  @StorageProp('envDataSeq') @Watch('onEnvData') envDataSeq: number = 0;
  /** 位置足迹开关/定位采集状态变化：把已在跑的长时任务在“录音”与“录音+定位”间同步。 */
  @StorageProp('locationSeq') @Watch('onLocationSeq') locationSeq: number = 0;
  // 专题（首页条）：进行中的那一场；id=0 表示没有
  @State topicId: number = 0;
  @State topicKind: string = '';
  @State topicName: string = '';
  @State topicSt: string = '';
  @State topicRecMs: number = 0;
  @State topicMarks: number = 0;
  @State topicPlanned: number = 0;
  /** 这一场的绝对结束时刻（0 = 我来结束）。首页条上的「还剩」按它算。 */
  @State topicEndAt: number = 0;
  /** 这一场最早开始的那一刻：卡片标题「会议专题 · 23 分」按墙钟算，别用录音时长凑。 */
  private topicStartAt: number = 0;
  @State topicMsg: string = '';
  @State topicBusy: boolean = false;
  @State topicDue: boolean = false;
  /** 主卡专题态「结束」二段确认：第一次点进入待确认，4 秒内再点才真结束（对齐原版）。 */
  @State topicEndArm: boolean = false;
  /** 首页主卡真实转写/整理状态（由 syncHeroProgress 从 DigestRun/上传队列派生，不直接展示运维 status）。 */
  @State heroHasKey: boolean = false;
  @State heroDigestStatus: string = '';
  @State heroDigestDetail: string = '';
  @State heroDigestAction: string = '现在整理';
  @State heroDigestBusy: boolean = false;
  @State heroDigestRetry: boolean = false;
  @State heroDigestCompletion: string = '';
  /** #261 整理中实际出力的模型名（备用顶上时胶囊要换成它）；空=主模型。 */
  @State heroDigestProvider: string = '';
  @State heroStatusLink: boolean = false;
  @State heroPendingLines: number = 0;
  @State heroNextDigest: string = '';
  @State asrLastErr: string = '';
  /** 没有进行中的专题时，最近一条预约的一句话。 */
  @State nextSched: string = '';
  @State backupStatus: string = '';
  @State lastText: string = '';
  @State sessionMsg: string = '';
  @State loadMs: number = 0;
  /** 本轮被段级门限丢弃的静音/噪声段数，自测时用它确认门限没误伤。 */
  quietDrop: number = 0;
  /** 云端幻觉句（纯标点 / The.）被丢弃的条数。 */
  junkDrop: number = 0;
  @State sleeping: boolean = false;
  @State sleepStatus: string = '';
  @State autoSleepOn: boolean = true;
  /** 当前生效的自动入睡窗口文案（自动学习 / 手动档，由 NightAuto 解析）。 */
  @State nightWindowLabel: string = '20:00 – 次日 12:00';
  @State autoState: string = '';

  private workerInstance: worker.ThreadWorker | undefined = undefined;
  /** 说话人分析线程：分人 + 声纹全部在独立线程跑，UI 线程不做 DSP。 */
  private spkWorker: worker.ThreadWorker | undefined = undefined;
  private spkSeq: number = 0;
  private spkWait: Map<number, (r: SpeakerResult) => void> = new Map<number, (r: SpeakerResult) => void>();
  private recorder: Recorder = new Recorder();
  private keeperRecorder: Recorder = new Recorder();
  private keeperOn: boolean = false;
  /** 常驻采集启动的单飞锁：两条启动路径（aboutToAppear 定时器 / 开始录音）必须共用一次 init+start。 */
  private keeperStarting: Promise<void> | undefined = undefined;
  private sleepTracker: SleepTracker = new SleepTracker();
  private remTimer: number = -1;
  /** 到点引擎的强提醒横幅：非空就说明有一条"该做了"正等着处理。 */
  @State dueBanner: string = '';
  private dueBannerId: string = '';
  /** 上次意外退出的提示条（P9）：有崩溃记录且没读过就出现，读完自动收掉。 */
  @State crashBanner: string = '';
  private crashBusy: boolean = false;
  private dueTimer: number = -1;
  /** 首页主列表滚动器：底栏重复点「今天」时回顶。 */
  private homeScroller: Scroller = new Scroller();
  /** #286 首页扁平懒加载数据源 + 预计算事件视图 + 筛选选项/结果缓存（换日/切模式/切筛选时重建）。 */
  private homeRowSource: HomeRowSource = new HomeRowSource();
  private homeRowsCache: HomeLazyRow[] = [];
  private eventViews: HomeEventView[] = [];
  private homeFilterOptsCache: HomeFilterOpt[] = [];
  private homeFilteredEventsCache: DigestEvent[] = [];
  private homeFilterCacheValid: boolean = false;
  /** 今日转写行号表（row.id → 1-based 行号），时间线筛选/分类计数用（#218）。 */
  private rowNoById: Map<string, number> = new Map<string, number>();
  private thingTimer: number = -1;
  private topicTimer: number = -1;
  /** 补整理巡检的上次时刻（5 分钟一扫，别跟着 8 秒的专题条一起读转写）。 */
  private lastLateCheck: number = 0;
  /** 补整理串行执行中（一次只跑一场，避免同时打几个模型请求）。 */
  private lateBusy: boolean = false;
  /** 这一轮要补整理的专题 id 队列（先进先出）。 */
  private lateQueue: number[] = [];
  /** 最近一句原话的结束时刻：专题「15 分钟没人说话」用它判，落盘转写不重复读。 */
  private lastVoiceMs: number = 0;
  private sleepAuto: boolean = false;
  private autoConfirmed: boolean = false;
  private autoTimer: number = -1;
  private digestTimer: number = -1;
  private digestTickBusy: boolean = false;
  private autoTickBusy: boolean = false;
  /** 当前生效的停录段（空 = 不在时段内）；只用来判"刚进入/刚离开"，别每 10 秒重打日志 */
  private quietKey: string = '';
  /** 桌面小组件（卡 167）：2 秒一轮消费卡片点下来的动作并同步卡面。 */
  private widgetTimer: number = -1;
  /** 待办方卡上一次算卡面的时刻：待办不是秒级数据，60 秒算一次就够（省电优先）。 */
  private todoPubAt: number = 0;
  /** 卡面第二行冷启动回填：上次读盘时刻与最近三条缓冲（60 秒一次，避免 2 秒 tick 读整天文件）。 */
  private recentBootAt: number = 0;
  private recentBuf: string[] = ['', '', ''];
  /** 与 recentBuf 一一对应的段开始时间（毫秒），用来按时间插序 */
  private recentAtBuf: number[] = [0, 0, 0];
  /** 卡面底部数据胶囊：同样 60 秒算一次（今日时长/段数要扫当天转写，不能跟 2 秒 tick 走）。 */
  private statAt: number = 0;
  private stat1: string = '';
  private stat2: string = '';
  private stat3: string = '';
  private stat4: string = '';
  @State quietText: string = '';
  /** 本段停录的结束时刻（毫秒）；恢复时用它算"晚了多少秒"，App 被冻结点通知回来时要如实记账 */
  private quietEndsAt: number = 0;
  /** 专题让停录时段让位时记的那一段（只用来判"刚进入/刚离开"，别刷日志）。 */
  private quietTopicKey: string = '';
  private autoScreenOffSince: number = 0;
  private autoScreenOnSince: number = 0;
  private autoLastScreenOn: number = 0;
  /** 早晨（≥05:00）亮屏累计毫秒：按 10 分钟间隔聚簇累加，亮 30 秒灭一会儿再看也能累计到 2 分钟。 */
  private morningScreenMs: number = 0;
  private morningScreenFrom: number = 0;
  private morningScreenEnd: number = 0;
  /** 最后一次用户交互（亮屏、点按、手动开始录音）。用它把「安静 10 分钟」重新计时。 */
  private autoLastUserAt: number = Date.now();
  /** App 本次启动时刻：装完/重启后至少安静 10 分钟才允许自动进入睡眠。 */
  private autoAppStartAt: number = Date.now();
  private autoUnplugAt: number = 0;
  private autoLastCharging: boolean = false;
  private motion: MotionStill = new MotionStill();
  private autoMotionAvailable: boolean = false;
  private autoMotionTriedAt: number = 0;
  private autoMotionStartedAt: number = 0;
  private autoMotionSeenAt: number = 0;
  private autoMotion: string = 'unknown';
  private autoStillSince: number = 0;
  private autoPickupAt: number = 0;
  private autoStartedAt: number = 0;
  private autoTentativeAt: number = 0;
  private autoAwakeStart: number = 0;
  private autoAwakeOpen: boolean = false;
  private autoArmed: boolean = false;
  private autoArmAt: number = 0;
  private autoSuppressUntil: number = 0;
  private autoTalkSeen: number = 0;
  private autoStarting: boolean = false;
  /** 本人夜间说话累计与最后一次说话时间：判断“本人起床/接电话”的唯一证据。 */
  private selfTalkMs: number = 0;
  private selfTalkWindowAt: number = 0;
  /** 夜里“本人醒着”的起点与最近一次鼾声：用来区分接电话后接着睡和真的起床。 */
  private selfAwakeAt: number = 0;
  private lastSnoreAt: number = 0;
  /**
   * 早上第一次“人已经醒了”的证据时刻（亮屏 / 拿起 / 拔电）。
   * 两个用途：① 卡片上立刻显示“检测到你已起床，正在收尾”，别让用户干等一两分钟；
   * ② 收尾时把它当作真实起床时刻写进 meta，报告里的“起床 09:20”才对得上。
   */
  private morningWakeAt: number = 0;
  private batteryWarnAt: number = 0;
  /** 上一次被哪道门挡住：只在原因变化时落一条，避免 10 秒一次刷屏淹掉真事件。 */
  private autoGateLast: string = '';
  private autoBusy: boolean = false;
  private autoLogSeq: number = 0;
  private lastVoiceAt: number = 0;
  /** ASR worker 的 Silero VAD 当前是否处于人声段；只用于首页实时声波取电平。 */
  private vadSpeech: boolean = false;
  private stoppedSeen: boolean = false;
  private store: SessionStore = new SessionStore();
  private startMs: number = 0;
  private longTaskOn: boolean = false;
  /** 当前长时任务实际携带的模式（逗号分隔），与 desiredLongTaskModes() 比较后做热更新。 */
  private longTaskModes: string = '';
  private longTaskBusy: boolean = false;
  private pendingSelftest: boolean = false;
  private pendingAutoStart: boolean = false;
  private rmsAcc: number = 0;
  private rmsN: number = 0;
  private peakAbs: number = 0;
  /** 首页声波电平推送节流（PCM 回调约每 20–60ms 一次）。 */
  private lastWavePushAt: number = 0;
  private hbTimer: number = -1;
  private wdTimer: number = -1;
  private lastPcmAt: number = 0;
  private currentSink: PcmSink | undefined = undefined;
  private recordingShared: boolean = false;
  private statePath: string = '';
  private mode: string = 'day';
  private watchdogCount: number = 0;
  @State keepAlive: string = '';
  private hbSeq: number = 0;
  private lastHbAt: number = 0;
  private pending: PendingJob[] = [];
  /** 当前是否在转写（pumpUploads 生命周期），供首页主卡显示真实「正在转写录音…」。 */
  @State uploading: boolean = false;
  private pumpTimer: number = -1;
  /** 今日节奏折叠钮（原版 FoldButton：24vp 淡橙圆 + 10vp 细箭头，Canvas 绘制）。 */
  private foldCtx: CanvasRenderingContext2D = new CanvasRenderingContext2D(new RenderingContextSettings(true));
  /** 主卡状态胶囊右侧 12vp 箭头（原版 Chevron：无专题向下，专题中向右）。 */
  private heroChevCtx: CanvasRenderingContext2D = new CanvasRenderingContext2D(new RenderingContextSettings(true));
  /** 首页 Header 搜索圆钮的放大镜 Canvas（原版 SearchButton 18vp 图标）。 */
  private searchCtx: CanvasRenderingContext2D = new CanvasRenderingContext2D(new RenderingContextSettings(true));

  aboutToAppear(): void {
    // #194：标记采集首页存活，底部 Dock 回“今天”时据此决定 back 还是重建，绝不在 tab 切换中销毁本页。
    TabNav.markRecordAlive(true);
    // #202 新页面实例先清空录音/睡眠态，等 startRecording/startSleep 真正起来再置真，避免旧值残留骗过体检卡。
    TabNav.markRecording(false);
    TabNav.markSleeping(false);
    const ctx = getContext() as common.UIAbilityContext;
    Settings.load(ctx);
    // #190：按最近两周可信作息刷新自动睡眠窗口（手动档则直接用 AppFlags 手动值）。
    NightAuto.refresh(ctx);
    this.nightWindowLabel = NightAuto.currentLabel();
    // 停录时段规则也在设置之后读：自动睡眠与录音启停都要先知道现在是否在时段内。
    Quiet.load(ctx);
    // 手动暂停（卡片「暂停」）也要在自动启停之前读：否则冷启动后第一轮 tick 可能把录音拉起来。
    Pause.load(ctx);
    this.syncPauseUi();
    // 设置读完之后再把播放器接上，否则玩家态还在默认 1 倍（inable 里那次读不到偏好）。
    Player.install(ctx);
    // 首次安装引导（P8）已由 EntryAbility 在加载主壳前分流到 OnboardingPage；
    // MainShell 之下不再需要 replaceUrl，避免误把壳页替换掉。
    PlaybackStore.start(ctx);
    // #239 环境声音：读设置与已判定记录；已开启则后台确认模型就绪（随包模型注入沙箱，不联网）。
    EnvSound.warmup(ctx);
    // 每次启动顺手收掉上次导出崩在半路的超大空音轨（>200MB），别让它长期占着手机空间。
    AudioExport.sweep(`${ctx.filesDir}/export`);
    if (AppFlags.locationOn) {
      LocationTracker.start(ctx).catch((e: Error) => {
        log('location_app_start_error', e.message);
      });
    }
    this.autoSleepOn = AppFlags.autoSleep;
    this.rhythmCollapsed = AppFlags.rhythmCollapsed;
    if (Runtime.tierForce > 0) {
      Runtime.tier = Runtime.tierForce;
      Settings.saveTier(ctx, Runtime.tier);
      log('settings_forced_tier', Runtime.tier);
    }
    this.tier = Runtime.tier;
    this.pendingSelftest = Runtime.selftest;
    this.pendingAutoStart = Runtime.autoStartForce || AppFlags.autoStart;
    this.statePath = `${ctx.filesDir}/recording_state.json`;
    if (fileIo.accessSync(this.statePath)) {
      log('resume_pending', 1);
    }
    this.mode = this.currentMode();
    log('capture_mode', this.mode);
    const cfgOk: boolean = AsrRouter.ready(ctx);
    log('cloud_asr_cfg', cfgOk ? 1 : 0);
    log('digest_cfg', Digest.load(ctx) ? 1 : 0);
    log('nutstore_cfg', Nutstore.load(ctx) ? 1 : 0);
    log('voiceprint_cfg', Voiceprint.load(ctx) ? 1 : 0);
    // 夜间人声落盘时就判人：只统计“本人在说话”的累计时长，
    // 用来区分“我真的起床了/在打电话”和“应两句又接着睡”。
    this.sleepTracker.onSelfTalk = (d: number): void => {
      const now: number = Date.now();
      if (this.selfTalkWindowAt === 0 || now - this.selfTalkWindowAt > 15 * 60 * 1000) {
        this.selfTalkMs = 0;
      }
      this.selfTalkWindowAt = now;
      this.selfTalkMs += d;
      log('sleep_self_talk', `${this.selfTalkMs}:${d}`);
    };
    this.sleepTracker.onSnore = (at: number): void => {
      // 重新打鼾 = 又睡着了：把“醒来”状态撤掉，这一夜继续。
      this.lastSnoreAt = at;
      if (this.selfAwakeAt > 0 && at > this.selfAwakeAt) {
        this.selfAwakeAt = 0;
        this.selfTalkMs = 0;
      }
    };
    this.pending = SegmentStore.loadPending(ctx);
    this.pendingCount = this.pending.length;
    if (this.pending.length > 0) {
      setTimeout(() => {
        this.pumpUploads();
      }, 3000);
    }
    this.pumpTimer = setInterval(() => {
      this.pumpUploads();
    }, 15000);
    // #247 设置页/首页通过同一条真实队列触发：现在转写 / 重试失败 / 忽略 / 导入后重载。
    Runtime.asrHook = (action: string) => {
      this.handleAsrHook(action);
    };
    Runtime.asrRunning = false;
    Runtime.asrStatusText = this.asrStatus;
    this.autoTimer = setInterval(() => {
      this.tickAutoSleep();
    }, AUTO_TICK_MS);
    this.digestTimer = setInterval(() => {
      this.tickAutoDigest();
      // #242 技能定时调度：每分钟看一次，到点/当天错过的 Daily 技能补跑到现在。
      SkillEngine.runDue(ctx).catch((e: Error) => {
        log('skill_due_error', e.message);
      });
      // #243 技能推送队列：每分钟看一次 pending 卡片，到开窗点合并成一条通知；同时兜底 15 分钟恢复。
      SkillEngine.dispatchPhone(ctx).catch((e: Error) => {
        log('skill_push_dispatch_error', e.message);
      });
    }, 60000);
    setTimeout(() => {
      SkillEngine.runDue(ctx).catch((e: Error) => {
        log('skill_due_error', e.message);
      });
      SkillEngine.dispatchPhone(ctx).catch((e: Error) => {
        log('skill_push_dispatch_error', e.message);
      });
    }, 15000);
    // 系统代理提醒有配额：只排最近一窗，15 分钟推一次窗口，保证后面的提醒接得上。
    // 到点引擎：App 常驻，30 秒扫一次，普通提醒发通知、强提醒弹首页横幅+震动。
    this.dueTimer = setInterval(() => {
      DueEngine.tick(ctx).then((b: string) => {
        if (b !== '') {
          this.dueBanner = b;
          this.dueBannerId = DueEngine.bannerId;
          log('due_banner', b);
        }
      }).catch((e: Error) => {
        log('due_tick_error', e.message);
      });
    }, 30 * 1000);
    setTimeout(() => {
      DueEngine.tick(ctx).then((b: string) => {
        if (b !== '') {
          this.dueBanner = b;
          this.dueBannerId = DueEngine.bannerId;
        }
      });
    }, 4000);
    this.remTimer = setInterval(() => {
      Reminders.sync(ctx).then((n: number) => {
        if (n > 0) {
          log('reminder_tick_add', n);
        }
      }).catch((e: Error) => {
        log('reminder_tick_error', e.message);
      });
    }, 15 * 60 * 1000);
    // 寻物自动检测：这里只负责「叫醒」，30 秒防抖与失败退避都在 ThingsWatch 里。
    this.thingTimer = setInterval(() => {
      ThingsWatch.tick(ctx).then((n: number) => {
        if (n > 0) {
          this.refreshToday();
        }
      }).catch((e: Error) => {
        log('thing_watch_tick_error', e.message);
      });
    }, 30 * 1000);
    setTimeout(() => {
      ThingsWatch.tick(ctx).then((n: number) => {
        if (n > 0) {
          this.refreshToday();
        }
      }).catch((e: Error) => {
        log('thing_watch_tick_error', e.message);
      });
    }, 12000);
    setTimeout(() => {
      this.tickAutoSleep();
    }, 2000);
    // 专题：进行中的那场要随时看得到「已多久、记了几处重点、到点没有」
    this.refreshTopic();
    this.topicTimer = setInterval(() => {
      this.refreshTopic();
    }, 8 * 1000);
    // 桌面小组件：先把卡面发布一次（冷启动后卡片要立刻反映真实状态），再 2 秒一轮。
    Widget.flushDrops(ctx);
    this.publishWidget(true);
    this.widgetTimer = setInterval(() => {
      this.tickWidget();
      // 首页主卡真实状态（转写/整理进度、已用时间、完成提示）跟着 1 秒表走；
      // 只在今天页可见或整理/转写在跑时更新，后台页签不空转重绘。
      if (this.active || DigestRun.running || this.uploading) {
        this.syncHeroProgress();
      }
      // 卡片上的暂停/记一下靠这一轮去消费命令文件；间隔从 2 秒压到 1 秒，
      // 点完按钮到卡面真值回头最多 1 秒，肉眼不再像"没反应"。
    }, 1000);
    setTimeout(() => {
      this.tickAutoDigest();
    }, 3000);
    if (Runtime.digestOnce) {
      setTimeout(() => {
        this.digestAndPush();
      }, 2000);
    }
    if (Runtime.backupOnce) {
      setTimeout(() => {
        this.backupNow();
      }, 4000);
    }
    if (Runtime.diarFile !== '') {
      setTimeout(() => {
        this.debugDiarFile(ctx);
      }, 3000);
    }
    if (Runtime.localTest !== '') {
      setTimeout(() => {
        this.debugLocalAsr(ctx);
      }, 3000);
    }
    // #256：本地 NPU 档在首帧与采集起来之后预热转写 worker（内部预加载 7 段 OM，约 3.5–4.5s），首句即用；
    // 非本地来源或 CPU 档内部直接返回，不留常驻。
    setTimeout(() => {
      // #256c 缩放探针启动时不预热生产 NPU，避免两份 7 段 OM 同时常驻
      if (Runtime.localTest === '') {
        AsrRouter.warmLocal(ctx);
      }
    }, 2500);
    this.createWorker();
    this.refreshToday();
    setTimeout(() => {
      this.refreshHomeModels();
      this.loadNightRhythm();
    }, 1200);
    // 崩溃提示放在首帧之后读盘：文件 IO 不和首页渲染抢主线程（12-14 卡顿的教训）。
    setTimeout(() => {
      this.checkCrashNotice();
    }, 900);
    setTimeout(() => {
      this.startKeeper();
    }, 1500);
    // P9 自检：--ps crashprobe 1 时故意抛一次未捕获异常，验证崩溃落盘→首页提示条→诊断包 整条链路。
    // 只在显式带参数启动时触发，正常用户路径永远走不到。
    if (Runtime.crashProbe) {
      setTimeout(() => {
        throw new Error('crash_probe: 自检用，验证崩溃落盘链路');
      }, 4000);
    }
    if (Runtime.sleepTestSec > 0) {
      const sleepTestSec: number = Runtime.sleepTestSec;
      Runtime.sleepTestSec = 0;
      setTimeout(() => {
        this.runSleepLeakTest(sleepTestSec);
      }, 12000);
    }
  }

  /**
   * 页面级 onPageShow 迁移（#194 方案 B）：MainShell 用 showSeq 广播 onPageShow；
   * 只有当前页签正是「今天」时才刷新（其它页签在前台时由各自视图刷新）。
   */
  onShellShow(): void {
    if (!this.active) {
      return;
    }
    this.handleShellShow();
  }

  /** 从别的页签切回「今天」也等价于原路由模式下的“回到首页”，刷新口径一致。 */
  onActiveChange(): void {
    if (!this.active) {
      return;
    }
    // #232 性能：切回首页先完成页签切换绘制，再把数据刷新放到下一帧，避免点 Dock 时同步读盘卡住切页。
    setTimeout(() => {
      if (this.active) {
        this.handleShellShow();
      }
    }, 0);
  }

  /** 底栏重复点「今天」：主列表回顶。 */
  onReselect(): void {
    if (this.active && this.reselectTab === 0) {
      this.homeScroller.scrollEdge(Edge.Top);
    }
  }

  private handleShellShow(): void {
    const ctx: common.UIAbilityContext = getContext() as common.UIAbilityContext;
    // #190：从设置页改完自动/手动档，或过夜后新样本落盘，回前台立即重算生效窗口。
    NightAuto.refresh(ctx);
    this.nightWindowLabel = NightAuto.currentLabel();
    Digest.load(ctx);
    this.refreshToday();
    // #200 从子页/Dock 返回时不等 60s 节流，立即重算一次人声时长（段文件有缓存，开销小）。
    this.statAt = 0;
    this.widgetStat(Date.now());
    this.tickAutoSleep();
    this.tickAutoDigest();
    this.claimQuietResume();
    // 卡片点进来（胶囊跳转 / 主按钮暂停恢复）：回前台这一下就执行，不等 tick 那一秒
    this.adoptWidgetPage();
    this.adoptWidgetAct();
    this.refreshHomeModels();
    setTimeout(() => {
      this.loadNightRhythm();
    }, 300);
  }

  /**
   * 停录段结束后第一次打开/回前台：把缺口如实认领下来。
   * 本机没有「提醒」能力（reminder_capability 未授权，publishReminder 一律 1700002），
   * 进程被冻结时没法自己醒，打开 App 是唯一必然发生的动作——所以在这里记账，
   * 让运行日志里能看到"这一夜晚了 N 秒恢复"，而不是悄悄当没事。
   */
  private async claimQuietResume(): Promise<void> {
    const ctx = getContext() as common.UIAbilityContext;
    const late: number = await QuietResume.onOpen(ctx, Quiet.active(Date.now()), Date.now());
    if (late > 0) {
      this.autoLog('quiet_resume_on_open', late);
      log('quiet_resume_open_late', late);
    }
  }

  /** 页面级 onPageHide 迁移：MainShell 进入后台或被推入子页时通过 hideSeq 广播。 */
  onShellHide(): void {
    if (!this.active) {
      return;
    }
    // 常驻采集时麦克风会话已经在跑，熄屏后不会再初始化；这里只触发一次“是否该自动进入”。
    log('sleep_auto_hide', `${power.isActive() ? 1 : 0}:${this.sleeping ? 1 : 0}:${this.recording ? 1 : 0}:${this.keeperOn ? 1 : 0}`);
    if (!this.autoSleepOn || this.sleeping || this.recording) {
      return;
    }
    setTimeout(() => {
      if (!this.sleeping && !this.recording) {
        this.tryAutoStart(true);
      }
    }, 500);
  }

  /** 有没读过的崩溃就亮提示条（P9）。 */
  private checkCrashNotice(): void {
    try {
      const ctx = getContext() as common.UIAbilityContext;
      const unread: CrashEntry | null = CrashLog.unread(ctx);
      if (unread === null) {
        this.crashBanner = '';
        return;
      }
      const d: Date = new Date(unread.at);
      const hh: string = d.getHours() < 10 ? `0${d.getHours()}` : `${d.getHours()}`;
      const mm: string = d.getMinutes() < 10 ? `0${d.getMinutes()}` : `${d.getMinutes()}`;
      this.crashBanner = `涛声上次意外退出了（${hh}:${mm}）`;
      log('crash_notice', unread.at);
    } catch (e) {
      log('crash_notice_error', `${e}`);
    }
  }

  private async exportCrashDiag(): Promise<void> {
    if (this.crashBusy) {
      return;
    }
    this.crashBusy = true;
    const ctx = getContext() as common.UIAbilityContext;
    const msg: string = await Diagnostics.export(ctx);
    this.crashBusy = false;
    this.crashBanner = '';
    promptAction.showToast({ message: msg });
    log('crash_diag_export', msg);
  }

  // ---- 桌面小组件（卡 167）-------------------------------------------------

  /** 现在该给卡片显示什么：暂停（手动/停录时段）优先，其次正在录音，否则没在听。 */
  private widgetInput(now: number): WidgetInput {
    this.widgetStat(now);
    const recent: string[] = this.widgetRecent3();
    const q: QuietWindow | null = Quiet.active(now);
    const plan: PausePlan | null = Pause.plan(now, Pause.until(), q !== null ? q.endsAt : 0,
      q !== null ? q.rule.name : '');
    let capture: string = CAP_STOPPED;
    let resumeAt: string = '';
    let quietName: string = '';
    if (plan !== null) {
      capture = CAP_PAUSED;
      // 副标题的「几点恢复」用合并后的时刻：手动暂停比停录时段早，就该显示手动暂停那个点
      resumeAt = Widget.resumeText(plan.until);
      quietName = plan.quietName;
    } else if (this.recording) {
      capture = CAP_ACTIVE;
    }
    let topicTitle: string = '';
    let topicPaused: boolean = false;
    if (this.topicId > 0 && this.topicStartAt > 0) {
      const mins: number = Math.floor((now - this.topicStartAt) / 60000);
      topicTitle = Widget.cardTitle(this.topicName, this.topicKind, this.topicSt === ST_PAUSED,
        mins, this.topicPlanned);
      topicPaused = this.topicSt === ST_PAUSED;
    }
    const input: WidgetInput = {
      capture: capture, topicTitle: topicTitle, topicPaused: topicPaused,
      resumeAt: resumeAt, quietName: quietName, recent: recent[0],
      r1: recent[0], r2: recent[1], r3: recent[2],
      st1: this.stat1, st2: this.stat2, st3: this.stat3, st4: this.stat4
    };
    return input;
  }

  /**
   * 卡面底部四颗数据胶囊：今日录音时长 / 段数 / 未完待办 / 待确认。
   * 60 秒算一次（要扫当天转写和待办文件，不能跟着 2 秒 tick 读盘）。
   * 真正的计算在 core/WidgetStat：卡片进程定时醒来时也用同一份口径。
   */
  private widgetStat(now: number): void {
    if (now - this.statAt < 60000) {
      return;
    }
    this.statAt = now;
    try {
      const ctx = getContext() as common.UIAbilityContext;
      const s: string[] = WidgetStat.st(ctx);
      this.stat1 = s[0];
      this.stat2 = s[1];
      this.stat3 = s[2];
      this.stat4 = s[3];
      // #200 首页大号“人声”与桌面胶囊同一口径（扫当天人声段文件）。
      this.speechMs = WidgetStat.speechMsToday(ctx);
    } catch (e) {
      log('widget_stat_error', `${e}`);
    }
  }

  /**
   * 卡面「最近几句」：三条（最新在前）。
   * 有实时句子就由 pushRecent 直接塞进缓冲；刚冷启动、还没人说话时，
   * 从这里回填今天落盘的最后三条，别让卡片那三行一直空着。
   * 回填最多 60 秒一次（只是兜底，不跟着 2 秒 tick 读文件）。
   */
  private widgetRecent3(): string[] {
    if (this.recentBuf[0] !== '') {
      return this.recentBuf;
    }
    const now: number = Date.now();
    if (now - this.recentBootAt < 60000) {
      return this.recentBuf;
    }
    this.recentBootAt = now;
    try {
      const ctx = getContext() as common.UIAbilityContext;
      const r: string[] = WidgetStat.recent3(ctx);
      const m: number[] = WidgetStat.recent3Ms(ctx);
      this.recentBuf = [r[0], r[1], r[2]];
      this.recentAtBuf = [m[0], m[1], m[2]];
    } catch (e) {
      log('widget_recent_boot_error', `${e}`);
    }
    return this.recentBuf;
  }

  /** 收到一句新话：按「段开始时间」插到正确位置，最多留三条；同一句重复不再塞一遍。 */
  private pushRecent(text: string, at: number): void {
    const t: string = text.replace(/\s+/g, ' ').trim();
    if (t === '') {
      return;
    }
    const cut: string = t.length > 26 ? `${t.substring(0, 26)}…` : t;
    const line: string = `${fmtHm(at)} ${cut}`;
    const texts: string[] = this.recentBuf;
    const ats: number[] = this.recentAtBuf;
    // 同一句不重复塞（ASR 偶发重复回调）
    for (let i = 0; i < texts.length; i++) {
      if (texts[i] === line) {
        return;
      }
    }
    // 按时间插序：转写结果有可能比上一句先到（段结束时间早晚不一），
    // 一律插到头部会让卡片三行顺序乱掉，用户看到"上面一句比下面一句还早"。
    let pos: number = 0;
    while (pos < texts.length && (pos < ats.length ? ats[pos] : 0) > at) {
      pos++;
    }
    texts.splice(pos, 0, line);
    ats.splice(pos, 0, at);
    this.recentBuf = [texts[0], texts.length > 1 ? texts[1] : '', texts.length > 2 ? texts[2] : ''];
    this.recentAtBuf = [ats[0], ats.length > 1 ? ats[1] : 0, ats.length > 2 ? ats[2] : 0];
  }

  /** 待办方卡：每 60 秒算一次（待办不是秒级数据，别跟着 2 秒 tick 去读 items.json）。 */
  private publishTodo(force: boolean): void {
    const now: number = Date.now();
    if (!force && now - this.todoPubAt < 60000) {
      return;
    }
    this.todoPubAt = now;
    try {
      const ctx = getContext() as common.UIAbilityContext;
      // 卡面口径只有一份实现（core/WidgetStat）：卡片进程定时醒来时算出来的和这里一模一样
      const snap: TodoSnap = WidgetStat.todoSnap(ctx);
      if (force) {
        Widget.todoForceSync(ctx, snap);
      } else {
        Widget.todoSync(ctx, snap);
      }
    } catch (e) {
      log('widget_todo_publish_error', `${e}`);
    }
  }

  /** 把当前卡面推给桌面卡片；没有卡片时 Widget.sync 内部直接返回，不写盘不拉起 form 框架。 */
  private publishWidget(force: boolean): void {
    try {
      const ctx = getContext() as common.UIAbilityContext;
      const input: WidgetInput = this.widgetInput(Date.now());
      if (force) {
        Widget.forceSync(ctx, input);
        // 强制同步一定伴随「状态真的变了」或「刚从别的页面回来」，待办方卡顺手一起刷
        this.publishTodo(true);
      } else {
        Widget.sync(ctx, input);
      }
    } catch (e) {
      log('widget_publish_error', `${e}`);
    }
  }

  /**
   * 2 秒一轮：先执行卡片点下来的动作，再处理到点自动恢复，最后才把卡面同步出去。
   * 顺序很关键：暂停到点那一轮如果先同步，会先把「没在聆听」推到桌面上、下一轮才推「正在聆听」，
   * 卡片会闪一下；先 expirePause 再 publish，桌面只会看到最终状态。
   */
  private tickWidget(): void {
    try {
      const ctx = getContext() as common.UIAbilityContext;
      Widget.flushDrops(ctx);
      this.takeWidgetCmd(ctx);
      this.expirePause(ctx);
      this.syncPauseUi();
      this.publishWidget(false);
      this.publishTodo(false);
      this.adoptWidgetPage();
      this.adoptWidgetAct();
    } catch (e) {
      log('widget_tick_error', `${e}`);
    }
  }

  /** 首页状态行跟着暂停走：暂停中显示到点时刻，恢复后自动落回普通状态文案。 */
  private syncPauseUi(): void {
    const u: number = Pause.until();
    if (u !== this.pauseUntilUi) {
      this.pauseUntilUi = u;
    }
  }

  /** 卡片动作执行：每一条都对应原版卡 167 上的一个按钮。 */
  private takeWidgetCmd(ctx: common.UIAbilityContext): void {
    const acts: string[] = Widget.takeCmds(ctx);
    for (let i = 0; i < acts.length; i++) {
      const act: string = acts[i];
      log('widget_act', act);
      if (act === ACT_PAUSE) {
        this.widgetPause(ctx);
      } else if (act === ACT_RESUME) {
        Pause.clear(ctx);
        this.widgetStart(ctx);
      } else if (act === ACT_START) {
        Pause.clear(ctx);
        this.widgetStart(ctx);
      } else if (act === ACT_MARK) {
        this.topicMark();
      } else if (act === ACT_TOPIC_PAUSE || act === ACT_TOPIC_RESUME) {
        this.topicPauseResume();
      }
    }
    if (acts.length > 0) {
      this.publishWidget(true);
    }
  }

  /** 卡片「暂停」：记到点时刻并停采集（原版 CaptureService PAUSE；时长取设置，默认 30 分钟）。 */
  private widgetPause(ctx: common.UIAbilityContext): void {
    const wasRec: boolean = this.recording;
    const pauseMin: number = AppFlags.pauseMin > 0 ? AppFlags.pauseMin : DEFAULT_PAUSE_MIN;
    const until: number = Pause.set(ctx, pauseMin, wasRec);
    this.syncPauseUi();
    this.autoLog('widget_pause', `${pauseMin}:${fmtHm(until)}`);
    log('widget_pause', `${wasRec ? 1 : 0}:${until}`);
    if (this.recording) {
      // 状态行由 pauseUntilUi 派生（「已暂停，H:MM 恢复」），这里不再写 status：
      // 否则停止消息回来时会被「已停止：N 段…」盖掉，首页看起来像没在等恢复。
      this.stopRecording().then(() => {
        this.publishWidget(true);
      }).catch((e: Error) => {
        log('widget_pause_stop_error', e.message);
      });
    }
  }

  /** 卡片「恢复 / 开始」：清暂停并开录（用户亲手触发 = 可以越过停录时段，同原版）。 */
  private widgetStart(ctx: common.UIAbilityContext): void {
    if (this.recording) {
      return;
    }
    this.startRecording(true).catch((e: Error) => {
      log('widget_start_error', e.message);
    });
  }

  /** 手动暂停到点：清掉暂停，暂停前在录的才自动拉起来（原版 pause-timer → reconcile）。 */
  private expirePause(ctx: common.UIAbilityContext): void {
    const until: number = Pause.until();
    if (until === 0 || until > Date.now()) {
      return;
    }
    const wasRec: boolean = Pause.wasRecording();
    Pause.clear(ctx);
    log('pause_expired', wasRec ? 1 : 0);
    this.autoLog('pause_expired', wasRec ? 1 : 0);
    if (wasRec && !this.recording) {
      this.startRecording(false).catch((e: Error) => {
        log('pause_resume_error', e.message);
      });
    }
    this.publishWidget(true);
  }

  /** 桌面快捷方式「加待办」拉起 App 时带的页面标记（App 已在前台时也能收到）。 */
  private adoptWidgetPage(): void {
    const page: string = Runtime.widgetPage;
    if (page === '') {
      return;
    }
    Runtime.widgetPage = '';
    if (page === 'memory' || page === 'memoryAdd' || page === 'todo' || page === 'pending') {
      ShellNav.requestMemory({ goTab: 1, quickTodo: page === 'memoryAdd' ? 'true' : 'false' });
    } else if (page === 'transcript') {
      // 横条卡上「今日 N 分 / N 段」两颗胶囊点进来就是原文页
      ShellNav.requestMemory({ goTab: 2 });
    }
  }

  /**
   * 卡片主按钮（暂停 / 恢复 / 开始 / ★ / 专题暂停继续）点了会带 widgetAct 把 App 拉到前台。
   * 为什么不走 message：App 退后台几十秒后页面 timer 被系统冻结，widget_cmd.json 里堆的命令
   * 没人取，卡面就永远停在旧图标（2026-12-17 用户现场：点暂停后一直显示 ▶）。
   * 走 router 由系统真的把 App 拉起来，这里执行完再把窗口收回后台——用户点的是卡片，不该被弹进 App。
   */
  private adoptWidgetAct(): void {
    const act: string = Runtime.widgetAct;
    if (act === '') {
      return;
    }
    Runtime.widgetAct = '';
    const ctx = getContext() as common.UIAbilityContext;
    log('widget_act_card', act);
    this.autoLog('widget_act_card', act);
    if (act === ACT_PAUSE) {
      this.widgetPause(ctx);
    } else if (act === ACT_RESUME || act === ACT_START) {
      Pause.clear(ctx);
      this.widgetStart(ctx);
    } else if (act === ACT_MARK) {
      this.topicMark();
    } else if (act === ACT_TOPIC_PAUSE || act === ACT_TOPIC_RESUME) {
      this.topicPauseResume();
    } else {
      // 认不出的动作不动窗口，免得把人莫名其妙弹回桌面
      log('widget_act_card_unknown', act);
      return;
    }
    this.publishWidget(true);
    this.publishTodo(true);
    this.backToLauncherSoon();
  }

  /** 卡片点完把 App 收回后台（延迟一点，让这次真值先推到卡片上再走）。 */
  private backToLauncherSoon(): void {
    setTimeout(() => {
      try {
        const ctx = getContext(this) as common.UIAbilityContext;
        window.getLastWindow(ctx).then((w: window.Window) => {
          w.minimize().catch((e: BusinessError) => {
            log('widget_act_minimize_error', `${e.code}`);
          });
        }).catch((e: BusinessError) => {
          log('widget_act_window_error', `${e.code}`);
        });
      } catch (e) {
        log('widget_act_minimize_throw', `${e}`);
      }
    }, 900);
  }

  private onEventDataSeq(): void {
    if (this.active) {
      this.refreshToday();
    }
  }

  private onEnvRestore(): void {
    if (this.active && this.pending.length > 0) {
      this.pumpUploads();
    }
  }

  private onEnvData(): void {
    if (this.active) {
      this.refreshToday();
    }
  }

  /** 时间线卡片环境行（对齐原版 rememberEventEnv）：关掉识别/显示或无标签时为空串。 */
  private envLineFor(e: DigestEvent, cached?: TranscriptRow[]): string {
    try {
      const ctx = getContext() as common.UIAbilityContext;
      const line: string = EnvSound.eventLine(ctx, this.homeDay(), { from: e.from, to: e.to }, cached);
      return line;
    } catch (err) {
      return '';
    }
  }

  /** 原话每行旁的环境小标（音乐或环境音 / 疑似影视外放）；显示关闭或判断错了为空。 */
  private envBadgeFor(r: TranscriptRow): string {
    try {
      const ctx = getContext() as common.UIAbilityContext;
      return EnvSound.transcriptBadge(ctx, r.id);
    } catch (err) {
      return '';
    }
  }

  /** 原话页日期下状态行文案（对齐 EnvFlaggedRow 计数口径）。 */
  private envFlaggedText(day: string): string {
    try {
      const ctx = getContext() as common.UIAbilityContext;
      const list = EnvSound.flagged(ctx, day);
      if (list.length === 0) {
        return '';
      }
      let skipped: number = 0;
      let skippable: number = 0;
      let media: number = 0;
      for (let i = 0; i < list.length; i++) {
        const r = list[i].row;
        if (r.skipped && !r.restored && !r.reportedWrong) {
          skipped++;
        }
        if (r.verdict === 'Skippable') {
          skippable++;
        }
        if (r.verdict === 'Media') {
          media++;
        }
      }
      const parts: string[] = [];
      if (skipped > 0) {
        parts.push(`已跳过 ${skipped} 段`);
      }
      if (skippable > 0) {
        parts.push(`音乐或环境音 ${skippable} 段`);
      }
      if (media > 0) {
        parts.push(`疑似影视 ${media} 段`);
      }
      if (parts.length === 0) {
        parts.push(`环境音 ${list.length} 段`);
      }
      return parts.join(' · ');
    } catch (err) {
      return '';
    }
  }

  private refreshToday(): void {
    try {
      const t0: number = Date.now();
      this.homeFilterCacheValid = false;
      const ctx = getContext() as common.UIAbilityContext;
      const day: string = this.homeDay();
      const dg = MemoryStore.loadDay(ctx, day);
      const todos: TodoItem[] = MemoryStore.listTodos(ctx, false);
      // 事件数已上移到 OverviewCard 统计行；这行只留提取/待办，避免同一数字出现两次。
      this.todayLine = `${dg.items.length} 条提取 · ${todos.length} 条未完成待办`;
      this.todayEventCount = dg.events.length;
      const rows: TranscriptRow[] = MemoryStore.transcripts(ctx, day);
      this.rowNoById.clear();
      for (let i = 0; i < rows.length; i++) {
        this.rowNoById.set(rows[i].id, i + 1);
      }
      // 旧事件没有 startMs 的用所在转写行时间兜底（只补在内存对象上，不改落盘文件）。
      for (let i = 0; i < dg.events.length; i++) {
        const e: DigestEvent = dg.events[i];
        const hasAt: boolean = e.startMs !== undefined && e.startMs > 0;
        if (!hasAt && e.from >= 1 && e.from <= rows.length) {
          const r: TranscriptRow = rows[e.from - 1];
          if (r.startMs > 0) {
            e.startMs = r.startMs;
            if (!(e.endMs !== undefined && e.endMs > 0)) {
              e.endMs = r.startMs + Math.max(0, r.durMs);
            }
          }
        }
      }
      // 首页时间线：全量事件，按真实开始时间倒序；没有时间的沉底保持落盘顺序（对齐原版 TodayScreen）。
      const timed: DigestEvent[] = dg.events.filter((e: DigestEvent): boolean => e.startMs !== undefined && e.startMs > 0)
        .sort((a: DigestEvent, b: DigestEvent): number => (b.startMs as number) - (a.startMs as number));
      const untimed: DigestEvent[] = dg.events.filter((e: DigestEvent): boolean => !(e.startMs !== undefined && e.startMs > 0));
      this.todayEvents = timed.concat(untimed);
      this.timelineRev++;
      this.todayRows = rows;
      this.todayItems = dg.items;
      const t1: number = Date.now();
      const stars: StarRec[] = Stars.listOf(Stars.load(ctx), day);
      const keys: string[] = [];
      for (let i = 0; i < stars.length; i++) {
        keys.push(Stars.key(day, stars[i].from, stars[i].to));
      }
      this.starKeys = keys;
      const t1a: number = Date.now();
      // 今日节奏（对齐原版 RhythmCard）：说话时长、四列统计、24 小时分布。
      const rh: DayRhythm = Rhythm.ofDay(day, rows, dg.events, dg.items);
      const t1b: number = Date.now();
      this.rhythmMinutes = rh.speechMinutes;
      this.rhythmPeople = rh.people;
      this.rhythmIdeas = rh.ideas;
      this.rhythmTodos = rh.todos;
      this.rhythmMeetings = rh.meetings;
      this.rhythmEvents = rh.events;
      this.rhythmPeakHour = rh.peakHour;
      this.rhythmSpeechSec = rh.speechSec;
      this.rhythmMediaSec = rh.mediaSec;
      const t1c: number = Date.now();
      this.loadRhythmEnv(ctx, day, rh.speechSec);
      const t2: number = Date.now();
      // 待确认（对齐原版 PendingCarousel）：待办与寻物按时间倒序混排，不再截断。
      this.pendingTodoList = MemoryStore.pendingTodos(ctx, 3);
      const tp: ThingPending[] = Things.recentPending(ctx);
      this.thingPendAll = tp.length;
      this.thingPend = tp;
      // 换日后筛选指向的项已不存在（比如人物不见了）就回到「全部」。
      const opts: HomeFilterOpt[] = this.timelineFilterOpts();
      let keep: boolean = false;
      for (let i = 0; i < opts.length; i++) {
        if (opts[i].key === this.timelineFilter) {
          keep = true;
        }
      }
      if (!keep) {
        this.timelineFilter = 'all';
      }
      if (this.rawLineCount() === 0 && this.rawMode) {
        this.rawMode = false;
        this.rawExpandedKey = '';
      }
      const t3: number = Date.now();
      // 主卡真实整理状态（模型是否就绪 / 上次整理 / 待整理原话 / 下次定时 / 本轮进度）。
      this.initHeroDigest(ctx);
      const t4: number = Date.now();
      this.rebuildHomeRows();
      log('home_refresh', `${day}:data=${t1 - t0}ms:stars=${t1a - t1}ms:rhythmCalc=${t1b - t1a}ms:env=${t2 - t1c}ms:rhythm=${t2 - t1}ms:pending=${t3 - t2}ms:hero=${t4 - t3}ms:rows=${Date.now() - t4}ms:total=${Date.now() - t0}ms`);
    } catch (e) {
      log('today_line_error', `${e}`);
    }
  }

  /**
   * 主卡整理状态的数据底座：
   *  - DigestRun 持久化的上次整理结果（首次升级从 digest/<day>.json 的 mtime 迁移）；
   *  - hasKey 以真实模型配置为准（Digest.load + Providers.ordered）；
   *  - 待整理原话数用「今天未归专题的原话数 - 上次成功整理覆盖的原话数」；
   *  - 下次整理只在按时间点定时且开启时给。
   */
  private initHeroDigest(ctx: common.UIAbilityContext): void {
    try {
      DigestRun.load(ctx);
      const today: string = MemoryStore.today();
      // 主卡永远反映“今天”的整理状态：看昨天/前天时不能拿历史日期原话数冒充今日。
      let rowsToday: TranscriptRow[] = this.todayRows;
      if (this.dayOffset !== 0) {
        rowsToday = MemoryStore.transcripts(ctx, today);
      }
      let outside: number = rowsToday.length;
      try {
        outside = Topic.outside(ctx, rowsToday).length;
      } catch (e) {
        log('hero_outside_error', `${e}`);
      }
      DigestRun.seedFromDigestFile(ctx, today, outside);
      this.heroHasKey = Digest.load(ctx) && Providers.ordered().length > 0;
      this.heroPendingLines = DigestRun.pendingLines(today, outside);
      this.heroNextDigest = this.nextDigestLabel(Date.now());
    } catch (e) {
      log('hero_digest_init_error', `${e}`);
    }
    this.syncHeroProgress();
  }

  private nextDigestLabel(nowMs: number): string {
    if (!AppFlags.autoDigestTimer || AppFlags.autoDigestMode !== 'time') {
      return '';
    }
    const times: number[] = parseDigestTimes(AppFlags.autoDigestTimes);
    if (times.length === 0) {
      return '未设整理时间点';
    }
    const d: Date = new Date(nowMs);
    const nowMin: number = d.getHours() * 60 + d.getMinutes();
    let pick: number = -1;
    let tomorrow: boolean = false;
    for (let i = 0; i < times.length; i++) {
      if (times[i] > nowMin) {
        pick = times[i];
        break;
      }
    }
    if (pick < 0) {
      pick = times[0];
      tomorrow = true;
    }
    return `下次整理 ${tomorrow ? '明天 ' : ''}${pad2(Math.floor(pick / 60))}:${pad2(pick % 60)}`;
  }

  private digestStatusLine(now: number, running: boolean, err: string): string {
    if (!this.heroHasKey) {
      return '填好大模型密钥后，转写出的原话会自动整理成一件件事';
    }
    if (running) {
      return '正在把原话整理成事件…';
    }
    if (err !== '') {
      return err;
    }
    let out: string = '';
    if (DigestRun.lastRunAt > 0) {
      const mins: number = Math.floor((now - DigestRun.lastRunAt) / 60000);
      out = mins < 1 ? '刚整理过' : (mins < 60 ? `${mins} 分钟前整理过` : `上次整理 ${fmtHm(DigestRun.lastRunAt)}`);
    }
    if (this.heroNextDigest !== '') {
      if (out !== '') {
        out += ' · ';
      }
      out += this.heroNextDigest;
    } else if (this.heroPendingLines > 0) {
      if (out !== '') {
        out += ' · ';
      }
      out += '刚说的稍后整理';
    }
    return out === '' ? '还没整理过' : out;
  }

  /**
   * 主卡状态行/按钮/进度统一派生（对齐原版 TodayScreen.statusText + digestLine + OverviewCard 按钮）：
   *  1. 转写卡住（有未转写且非运行中且有错误）→ 待转写 + 原因 + 去语音转写测试；
   *  2. 整理运行中 → 按已保存的原话计数；
   *  3. 正在转写录音…；
   *  4. N 段录音待转写；
   *  5. 上次整理时间 + 下次整理/刚说的稍后整理 / 没配密钥 / 错误。
   * 每秒由 widgetTimer 调用刷新已用时间与相对时间，不读盘。
   */
  private syncHeroProgress(): void {
    const now: number = Date.now();
    const running: boolean = DigestRun.running;
    const transcribing: boolean = this.uploading;
    const toTranscribe: number = this.pendingCount;
    const lastAsrErr: string = this.asrLastErr;
    const digestErr: string = DigestRun.lastError;
    const retry: boolean = digestErr !== '' && !running;
    const stuck: boolean = toTranscribe > 0 && !transcribing && !running && lastAsrErr !== '';
    let status: string = '';
    let detail: string = '';
    if (running) {
      // #261 整理中：第一行给“模型思考中 · 已收到 N 字”这条实时进度（主卡行宽有限，它最要紧），
      // “主模型额度用完，已切备用”退到第二行小字；备用是谁由模型胶囊显示。
      status = DigestRun.detail(now);
      detail = DigestRun.note;
    } else {
      if (stuck) {
        status = `${toTranscribe} 段待转写 · ${lastAsrErr} · 去语音转写测试 ›`;
      } else if (transcribing) {
        status = '正在转写录音…';
      } else if (toTranscribe > 0) {
        status = `${toTranscribe} 段录音待转写${lastAsrErr !== '' ? ' · ' + lastAsrErr : ''}`;
      } else {
        status = this.digestStatusLine(now, running, digestErr);
      }
      if (DigestRun.completion !== '' && digestErr === '') {
        detail = DigestRun.completion;
      }
    }
    let action: string = '现在整理';
    if (retry) {
      action = '重试整理';
    } else if (running) {
      action = DigestRun.label();
    } else if (transcribing) {
      action = '转写中';
    }
    const busy: boolean = running || transcribing;
    if (this.heroDigestStatus !== status) {
      this.heroDigestStatus = status;
    }
    if (this.heroDigestDetail !== detail) {
      this.heroDigestDetail = detail;
    }
    if (this.heroDigestAction !== action) {
      this.heroDigestAction = action;
    }
    if (this.heroDigestBusy !== busy) {
      this.heroDigestBusy = busy;
    }
    if (this.heroDigestRetry !== retry) {
      this.heroDigestRetry = retry;
    }
    if (this.heroDigestCompletion !== DigestRun.completion) {
      this.heroDigestCompletion = DigestRun.completion;
    }
    const serving: string = running ? DigestRun.provider : '';
    if (this.heroDigestProvider !== serving) {
      this.heroDigestProvider = serving;
    }
    if (this.heroStatusLink !== stuck) {
      this.heroStatusLink = stuck;
    }
  }

  /** 从设置页改完模型/语音来源回到首页时，刷新静态服务摘要。 */
  private refreshHomeModels(): void {
    try {
      const ctx: common.UIAbilityContext = getContext() as common.UIAbilityContext;
      Settings.load(ctx);
      Providers.load(ctx);
      Digest.refreshProviders(ctx);
      this.modelTick++;
    } catch (e) {
      log('home_model_refresh_error', `${e}`);
    }
  }

  /**
   * 首页模型胶囊文案对齐 HomeRules.modelButton：
   * 无完整可用服务商时提示“设置模型”；有名字时最多 8 个字符，不把模型 ID 堆在首页。
   */
  private llmPillLabel(): string {
    // #261 整理进行中胶囊显示“现在是谁在算”（备用顶上时主模型名字会误导），点进去仍是模型设置。
    // 读 @State 而不是 DigestRun 静态值：胶囊 Text 只在依赖的 @State 变化时才重算。
    if (this.heroDigestBusy && this.heroDigestProvider !== '') {
      return this.heroDigestProvider;
    }
    const tick: number = this.modelTick;
    let name: string = '';
    for (let i = 0; i < Providers.items.length; i++) {
      if (Providers.items[i].id === Providers.primary) {
        name = Providers.items[i].name;
        break;
      }
    }
    if (name.trim() === '') {
      const ordered: ProviderRec[] = Providers.ordered();
      if (ordered.length > 0) {
        name = ordered[0].name;
      }
    }
    name = name.trim();
    if (name === '') {
      return '设置模型';
    }
    if (name.length > 8) {
      return `${name.substring(0, 7)}…`;
    }
    return name;
  }

  /**
   * 首页节奏卡的睡眠层单独读：NightTrend 要归并多段睡眠、套手动修正和醒来规则，
   * 不能用 SleepSession 的监控起止时间现算。回首页/停睡眠后延迟读，避免与首帧和转写抢 IO。
   */
  private loadNightRhythm(): void {
    try {
      const ctx = getContext() as common.UIAbilityContext;
      const day: string = MemoryStore.today();
      const points: NightPoint[] = NightTrend.load(ctx);
      const p: NightPoint | undefined = NightTrend.homePoint(points, day);
      this.nightPoint = p === undefined ? null : p;
      this.nightHours = p === undefined ? [] : NightTrend.homeHours(p);
    } catch (e) {
      this.nightPoint = null;
      this.nightHours = [];
      log('night_home_error', `${e}`);
    }
  }

  // ===================== #218 首页：待确认 / 今日节奏 / 时间线（对齐原版 TodayScreen） =====================

  private rowNoOf(rowId: string): number {
    const n: number | undefined = this.rowNoById.get(rowId);
    return n === undefined ? -1 : n;
  }

  private eventHasCats(e: DigestEvent, cats: string[]): boolean {
    for (let i = 0; i < this.todayItems.length; i++) {
      const it: DigestItem = this.todayItems[i];
      if (cats.indexOf(it.category) < 0) {
        continue;
      }
      const row: string = it.rowId !== undefined ? it.rowId : '';
      if (row === '') {
        continue;
      }
      const n: number = this.rowNoOf(row);
      if (n >= e.from && n <= e.to) {
        return true;
      }
    }
    return false;
  }

  private isStarEvent(e: DigestEvent): boolean {
    const day: string = this.homeDay();
    const k: string = Stars.key(day, e.from, e.to);
    return this.starKeys.indexOf(k) >= 0;
  }

  private eventClock(e: DigestEvent): string {
    if (e.startMs !== undefined && e.startMs > 0) {
      return fmtHm(e.startMs);
    }
    return '--:--';
  }

  private eventSummary(e: DigestEvent): string {
    if (e.summary !== undefined && e.summary.trim() !== '') {
      return e.summary.trim();
    }
    if (e.points !== undefined && e.points.length > 0) {
      return e.points.join('；');
    }
    return '';
  }

  /** 事件上挂的分类计数（原版 TitleChip：category 或 category N，最多两个）。 */
  private eventCats(e: DigestEvent): HomeCatCount[] {
    const out: HomeCatCount[] = [];
    for (let i = 0; i < this.todayItems.length; i++) {
      const it: DigestItem = this.todayItems[i];
      const row: string = it.rowId !== undefined ? it.rowId : '';
      if (row === '') {
        continue;
      }
      const n: number = this.rowNoOf(row);
      if (n < e.from || n > e.to) {
        continue;
      }
      const cat: string = it.category !== '' ? it.category : '其他';
      let hit: number = -1;
      for (let k = 0; k < out.length; k++) {
        if (out[k].category === cat) {
          hit = k;
        }
      }
      if (hit >= 0) {
        out[hit].count++;
      } else {
        out.push({ category: cat, count: 1 });
      }
    }
    return out.slice(0, 2);
  }

  /**
   * 时间线筛选胶囊（原版 TimelineFilter.kt）：只显示数量 > 0 的项；
   * 灵感 / 会议 / 人物三项排除媒体声（过滤媒体事件本身是为了看生活，别把电视当会议/灵感）。
   */
  private timelineFilterOpts(): HomeFilterOpt[] {
    if (this.homeFilterCacheValid) {
      return this.homeFilterOptsCache;
    }
    return this.computeFilterOpts();
  }

  private computeFilterOpts(): HomeFilterOpt[] {
    const out: HomeFilterOpt[] = [];
    const all: DigestEvent[] = this.todayEvents;
    out.push({ key: 'all', label: '全部', count: all.length });
    let starN: number = 0;
    let itemsN: number = 0;
    let ideaN: number = 0;
    let meetN: number = 0;
    let mediaN: number = 0;
    const people: Map<string, number> = new Map<string, number>();
    for (let i = 0; i < all.length; i++) {
      const e: DigestEvent = all[i];
      const media: boolean = e.scene === '媒体';
      if (this.isStarEvent(e)) {
        starN++;
      }
      if (this.eventHasCats(e, ['待办', '约定', '备忘'])) {
        itemsN++;
      }
      if (media) {
        mediaN++;
        continue;
      }
      if (this.eventHasCats(e, ['灵感'])) {
        ideaN++;
      }
      if (e.scene === '会议') {
        meetN++;
      }
      for (let p = 0; p < e.people.length; p++) {
        const nm: string = e.people[p].trim();
        if (nm === '' || nm === '我') {
          continue;
        }
        const old: number | undefined = people.get(nm);
        people.set(nm, old === undefined ? 1 : old + 1);
      }
    }
    if (starN > 0) {
      out.push({ key: 'star', label: '重点', count: starN });
    }
    if (itemsN > 0) {
      out.push({ key: 'items', label: '有待办', count: itemsN });
    }
    if (ideaN > 0) {
      out.push({ key: 'idea', label: '灵感', count: ideaN });
    }
    if (meetN > 0) {
      out.push({ key: 'meeting', label: '会议', count: meetN });
    }
    if (mediaN > 0) {
      out.push({ key: 'media', label: '媒体', count: mediaN });
    }
    const names: string[] = [];
    people.forEach((v: number, k: string) => {
      names.push(k);
    });
    names.sort((a: string, b: string): number => {
      const ca: number | undefined = people.get(a);
      const cb: number | undefined = people.get(b);
      return (cb === undefined ? 0 : cb) - (ca === undefined ? 0 : ca);
    });
    for (let i = 0; i < names.length && i < 5; i++) {
      const c: number | undefined = people.get(names[i]);
      out.push({ key: `p:${names[i]}`, label: names[i], count: c === undefined ? 0 : c });
    }
    // 原版 TimelineFilter.Env：从节奏卡环境图标点进来的筛选放最后，选中状态看得见。
    if (this.timelineFilter.startsWith('env:')) {
      const parts: string[] = this.timelineFilter.split(':');
      if (parts.length >= 4) {
        const from: number = parseInt(parts[1], 10);
        const to: number = parseInt(parts[2], 10);
        const tag: string = parts[3];
        const range: number[] = this.envFilterRange(from, to);
        let cnt: number = 0;
        for (let i = 0; i < all.length; i++) {
          if (this.envFilterMatch(all[i], range[0], range[1])) {
            cnt++;
          }
        }
        out.push({ key: this.timelineFilter, label: `${EnvSoundRules.tagTitle(tag)} ${from}–${to + 1} 点`, count: cnt });
      }
    }
    return out;
  }

  private filteredTodayEvents(): DigestEvent[] {
    if (this.homeFilterCacheValid) {
      return this.homeFilteredEventsCache;
    }
    return this.computeFilteredEvents();
  }

  private computeFilteredEvents(): DigestEvent[] {
    const f: string = this.timelineFilter;
    if (f === 'all') {
      return this.todayEvents;
    }
    const out: DigestEvent[] = [];
    for (let i = 0; i < this.todayEvents.length; i++) {
      const e: DigestEvent = this.todayEvents[i];
      const media: boolean = e.scene === '媒体';
      let keep: boolean = false;
      if (f === 'star') {
        keep = this.isStarEvent(e);
      } else if (f === 'items') {
        keep = this.eventHasCats(e, ['待办', '约定', '备忘']);
      } else if (f === 'idea') {
        keep = !media && this.eventHasCats(e, ['灵感']);
      } else if (f === 'meeting') {
        keep = !media && e.scene === '会议';
      } else if (f === 'media') {
        keep = media;
      } else if (f.startsWith('p:')) {
        keep = !media && e.people.indexOf(f.substring(2)) >= 0;
      } else if (f.startsWith('env:')) {
        const parts: string[] = f.split(':');
        if (parts.length >= 4) {
          const from: number = parseInt(parts[1], 10);
          const to: number = parseInt(parts[2], 10);
          const range: number[] = this.envFilterRange(from, to);
          keep = this.envFilterMatch(e, range[0], range[1]);
        }
      }
      if (keep) {
        out.push(e);
      }
    }
    return out;
  }

  /** 按 partOfDay 分组：保持列表顺序（最新在前），同一时段放同一张白卡。 */
  private timelineGroups(): HomeTimelineGroup[] {
    const list: DigestEvent[] = this.filteredTodayEvents();
    const groups: HomeTimelineGroup[] = [];
    for (let i = 0; i < list.length; i++) {
      const e: DigestEvent = list[i];
      const at: number = e.startMs !== undefined ? e.startMs : 0;
      const part: string = homePartOfDay(at);
      let hit: number = -1;
      for (let g = 0; g < groups.length; g++) {
        if (groups[g].part === part) {
          hit = g;
        }
      }
      if (hit >= 0) {
        groups[hit].events.push(e);
      } else {
        groups.push({ part: part, events: [e] });
      }
    }
    return groups;
  }

  /** #286 预计算当天每件事的展示字段：环境音传缓存转写行，只算一次。 */
  private buildEventViews(): void {
    const views: HomeEventView[] = [];
    for (let i = 0; i < this.todayEvents.length; i++) {
      const e: DigestEvent = this.todayEvents[i];
      views.push({
        key: `${e.from}-${e.to}`,
        e: e,
        clock: this.eventClock(e),
        summary: this.eventSummary(e),
        envLine: this.envLineFor(e, this.todayRows),
        starred: this.isStarEvent(e),
        cats: this.eventCats(e)
      });
    }
    this.eventViews = views;
  }

  /** #286 重建首页扁平懒加载行：只预计算一次；List + LazyForEach 只创建可见行。 */
  private rebuildHomeRows(): void {
    const t0: number = Date.now();
    const day: string = this.homeDay();
    this.buildEventViews();
    this.homeFilterOptsCache = this.computeFilterOpts();
    this.homeFilteredEventsCache = this.computeFilteredEvents();
    this.homeFilterCacheValid = true;
    const rows: HomeLazyRow[] = [];
    rows.push(newHomeLazyRow('hero', `hero_${day}`, day));
    if (this.homeRhythmShown()) {
      rows.push(newHomeLazyRow('rhythm', `rhythm_${day}`, day));
    }
    if (this.homePendingShown()) {
      rows.push(newHomeLazyRow('pending', `pending_${day}`, day));
    }
    rows.push(newHomeLazyRow('tlhead', `tlhead_${day}`, day));
    if (this.rawMode) {
      const raw: HomeRawItem[] = this.rawItems();
      for (let i = 0; i < raw.length; i++) {
        const it: HomeRawItem = raw[i];
        const kind: string = it.isHeader ? 'rawHead' : 'rawSpan';
        const r: HomeLazyRow = newHomeLazyRow(kind,
          `${kind}_${day}_${this.timelineRev}_${it.key}_${this.rawExpandedKey === it.key ? 1 : 0}`, day);
        r.part = it.part;
        r.rawItem = it;
        rows.push(r);
      }
    } else {
      const keep: Map<string, boolean> = new Map<string, boolean>();
      for (let i = 0; i < this.homeFilteredEventsCache.length; i++) {
        const e: DigestEvent = this.homeFilteredEventsCache[i];
        keep.set(`${e.from}-${e.to}`, true);
      }
      const fviews: HomeEventView[] = [];
      for (let i = 0; i < this.eventViews.length; i++) {
        if (keep.get(this.eventViews[i].key) === true) {
          fviews.push(this.eventViews[i]);
        }
      }
      if (fviews.length === 0) {
        rows.push(newHomeLazyRow('empty', `empty_${day}_${this.timelineRev}`, day));
      } else {
        const order: string[] = [];
        const bucket: Map<string, HomeEventView[]> = new Map<string, HomeEventView[]>();
        for (let i = 0; i < fviews.length; i++) {
          const v: HomeEventView = fviews[i];
          const at: number = v.e.startMs !== undefined ? v.e.startMs : 0;
          const part: string = homePartOfDay(at);
          let list: HomeEventView[] = [];
          const found: HomeEventView[] | undefined = bucket.get(part);
          if (found === undefined) {
            bucket.set(part, list);
            order.push(part);
          } else {
            list = found;
          }
          list.push(v);
        }
        for (let g = 0; g < order.length; g++) {
          const part: string = order[g];
          const list: HomeEventView[] = bucket.get(part) as HomeEventView[];
          const head: HomeLazyRow = newHomeLazyRow('partHead',
            `part_${day}_${this.timelineRev}_${this.timelineFilter}_${g}_${part}`, day);
          head.part = part;
          head.partCount = list.length;
          rows.push(head);
          for (let j = 0; j < list.length; j++) {
            const v: HomeEventView = list[j];
            const r: HomeLazyRow = newHomeLazyRow('event',
              `ev_${day}_${this.timelineRev}_${this.timelineFilter}_${g}_${j}_${v.key}`, day);
            r.part = part;
            r.ev = v.e;
            r.clock = v.clock;
            r.summary = v.summary;
            r.envLine = v.envLine;
            r.starred = v.starred;
            r.cats = v.cats;
            r.first = j === 0;
            r.last = j === list.length - 1;
            rows.push(r);
          }
        }
      }
    }
    rows.push(newHomeLazyRow('tail', `tail_${day}`, day));
    this.homeRowsCache = rows;
    this.homeRowSource.setRows(rows);
    log('home_rows', `${day}:rows=${rows.length}:events=${this.todayEvents.length}:filtered=${this.homeFilteredEventsCache.length}:raw=${this.rawMode ? 1 : 0}:${Date.now() - t0}ms`);
  }

  /** 在当前扁平行里找某个时段的目标行（事件模式找时段标题，原话模式找第一张原话卡）。 */
  private homeRowIndexForPart(part: string, raw: boolean): number {
    for (let i = 0; i < this.homeRowsCache.length; i++) {
      const r: HomeLazyRow = this.homeRowsCache[i];
      if (r.part !== part) {
        continue;
      }
      if (raw && r.kind === 'rawSpan') {
        return i;
      }
      if (!raw && r.kind === 'partHead') {
        return i;
      }
    }
    return -1;
  }

  private pickTimelineFilter(key: string): void {
    // 原版：再点一次已选中的胶囊回到「全部」。
    this.timelineFilter = this.timelineFilter === key ? 'all' : key;
    this.rebuildHomeRows();
    // 原版 onFilter：筛完回到时间线标题，避免停在列表下方看不到筛选结果。
    this.scrollToTimelineHeader();
  }

  // ===================== 首页换日（对齐原版 DaySwitcher / TodayScreen.dayOffset） =====================

  /** 以今天为基准回退 offset 天的本地日期（12:00 取整避开夏令时/午夜边界）。 */
  private homeDateOf(offset: number): Date {
    const d: Date = new Date();
    d.setHours(12, 0, 0, 0);
    d.setDate(d.getDate() - offset);
    return d;
  }

  private dayKeyAt(offset: number): string {
    const d: Date = this.homeDateOf(offset);
    return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
  }

  /** 当前首页查看的日期 YYYY-MM-DD。 */
  private homeDay(): string {
    return this.dayKeyAt(this.dayOffset);
  }

  /** 原版 DaySwitcher 切换：换天重置筛选/原话模式并重新读这一天的整理与原话。 */
  private selectHomeDay(offset: number): void {
    if (offset === this.dayOffset) {
      return;
    }
    this.dayOffset = offset;
    this.timelineFilter = 'all';
    this.rawMode = false;
    this.rawExpandedKey = '';
    this.homeFirstIndex = 0;
    const t0: number = Date.now();
    this.refreshToday();
    log('home_day_switch', `${offset}:${this.homeDay()}:${Date.now() - t0}ms`);
  }

  // ===================== 事件 / 原话双模式（对齐原版 TimelineModeSwitch + RawTimeline） =====================

  /** 原话行数（只数有文字的行，对齐原版 rawLineCount）。 */
  private rawLineCount(): number {
    let n: number = 0;
    for (let i = 0; i < this.todayRows.length; i++) {
      if (this.todayRows[i].text.trim() !== '') {
        n++;
      }
    }
    return n;
  }

  /** 时间线前导卡片数（节奏/待确认按是否显示计数，滚动定位用）。 */
  private homeRhythmShown(): boolean {
    return this.todayRows.length > 0 || this.todayEventCount > 0 ||
      (this.dayOffset === 0 && this.nightPoint !== null);
  }

  private homePendingShown(): boolean {
    return this.pendingTodoList.length > 0 || this.thingPendAll > 0;
  }

  /** 时间线标题在首页 List 中的索引（前面是主卡/节奏/待确认）。 */
  private homeTimelineIndex(): number {
    return 1 + (this.homeRhythmShown() ? 1 : 0) + (this.homePendingShown() ? 1 : 0);
  }

  private scrollToTimelineHeader(): void {
    const idx: number = this.homeTimelineIndex();
    setTimeout(() => {
      try {
        this.homeScroller.scrollToIndex(idx, true);
      } catch (e) {
      }
    }, 30);
  }

  private rowEventOf(rowId: string): DigestEvent | null {
    const no: number | undefined = this.rowNoById.get(rowId);
    if (no === undefined || no <= 0) {
      return null;
    }
    for (let i = 0; i < this.todayEvents.length; i++) {
      const e: DigestEvent = this.todayEvents[i];
      if (no >= e.from && no <= e.to) {
        return e;
      }
    }
    return null;
  }

  private makeRawSpan(rows: TranscriptRow[], startMs: number, endMs: number): HomeRawSpan {
    let waiting: number = 0;
    let firstEvent: DigestEvent | null = null;
    const eventFroms: number[] = [];
    for (let i = 0; i < rows.length; i++) {
      const ev: DigestEvent | null = this.rowEventOf(rows[i].id);
      if (ev === null) {
        waiting++;
      } else {
        if (firstEvent === null) {
          firstEvent = ev;
        }
        if (eventFroms.indexOf(ev.from) < 0) {
          eventFroms.push(ev.from);
        }
      }
    }
    const firstMs: number = startMs > 0 ? startMs : (rows.length > 0 ? rows[0].startMs : 0);
    return {
      key: `raw_${rows.length > 0 ? rows[0].id : firstMs}`,
      part: homePartOfDay(firstMs),
      startMs: startMs,
      endMs: endMs,
      rows: rows,
      waiting: waiting,
      eventTitle: firstEvent === null ? '' : firstEvent.title,
      eventFrom: firstEvent === null ? 0 : firstEvent.from,
      eventTo: firstEvent === null ? 0 : firstEvent.to,
      eventCount: eventFroms.length
    };
  }

  /** 原版 SegmentDigestRules.spans：按时间升序，前后相隔 ≤5 分钟的原话并成一段对话。 */
  private rawSpans(): HomeRawSpan[] {
    const rows: TranscriptRow[] = this.todayRows.slice().sort((a: TranscriptRow, b: TranscriptRow): number => a.startMs - b.startMs);
    const spans: HomeRawSpan[] = [];
    let cur: TranscriptRow[] = [];
    let curStart: number = 0;
    let curEnd: number = 0;
    for (let i = 0; i < rows.length; i++) {
      const r: TranscriptRow = rows[i];
      if (r.text.trim() === '') {
        continue;
      }
      const st: number = r.startMs > 0 ? r.startMs : 0;
      const en: number = st + Math.max(0, r.durMs > 0 ? r.durMs : 0);
      if (cur.length > 0 && st > 0 && curEnd > 0 && st - curEnd <= 5 * 60 * 1000) {
        cur.push(r);
        if (en > curEnd) {
          curEnd = en;
        }
      } else {
        if (cur.length > 0) {
          spans.push(this.makeRawSpan(cur, curStart, curEnd));
        }
        cur = [r];
        curStart = st;
        curEnd = en;
      }
    }
    if (cur.length > 0) {
      spans.push(this.makeRawSpan(cur, curStart, curEnd));
    }
    return spans;
  }

  /** 原版 rawItems(day, newestFirst=true)：新对话在前，按时段分组，每组先出一个「时段 · N 段」标题。 */
  private rawItems(): HomeRawItem[] {
    const spans: HomeRawSpan[] = this.rawSpans().reverse();
    const parts: string[] = [];
    const groups: HomeRawSpan[][] = [];
    for (let i = 0; i < spans.length; i++) {
      const sp: HomeRawSpan = spans[i];
      let gi: number = -1;
      for (let g = 0; g < parts.length; g++) {
        if (parts[g] === sp.part) {
          gi = g;
          break;
        }
      }
      if (gi < 0) {
        parts.push(sp.part);
        groups.push([sp]);
      } else {
        groups[gi].push(sp);
      }
    }
    const out: HomeRawItem[] = [];
    for (let g = 0; g < parts.length; g++) {
      out.push({ key: `raw_h_${parts[g]}`, isHeader: true, part: parts[g], count: groups[g].length, span: null });
      for (let s = 0; s < groups[g].length; s++) {
        const sp: HomeRawSpan = groups[g][s];
        out.push({ key: sp.key, isHeader: false, part: sp.part, count: 0, span: sp });
      }
    }
    return out;
  }

  private rawSpanClock(sp: HomeRawSpan): string {
    const s: number = sp.startMs;
    const e: number = sp.endMs > sp.startMs ? sp.endMs : sp.startMs;
    if (s <= 0) {
      return '原话';
    }
    const ds: Date = new Date(s);
    const de: Date = new Date(e);
    const a: string = `${pad2(ds.getHours())}:${pad2(ds.getMinutes())}`;
    const b: string = `${pad2(de.getHours())}:${pad2(de.getMinutes())}`;
    return a === b ? a : `${a}–${b}`;
  }

  private rawSpeaker(r: TranscriptRow): string {
    const nm: string = r.spkName !== undefined && r.spkName !== null ? r.spkName.trim() : '';
    return nm !== '' ? nm : `说话人${r.speaker}`;
  }

  private rawVisibleRows(sp: HomeRawSpan): TranscriptRow[] {
    if (this.rawExpandedKey === sp.key || sp.rows.length <= 3) {
      return sp.rows;
    }
    return sp.rows.slice(0, 3);
  }

  private rawExpanded(sp: HomeRawSpan): boolean {
    return this.rawExpandedKey === sp.key;
  }

  private toggleRawExpand(key: string): void {
    this.rawExpandedKey = this.rawExpandedKey === key ? '' : key;
    this.rebuildHomeRows();
  }

  private openRawRow(r: TranscriptRow): void {
    ShellNav.requestMemory({ day: this.homeDay(), goRowId: r.id });
  }

  private openRawEvent(sp: HomeRawSpan): void {
    if (sp.eventFrom > 0) {
      // 对齐原版：点原话卡页脚“已整理成”直接弹事件详情抽屉，不离开首页
      EventSheetStore.open(this.homeDay(), sp.eventFrom, sp.eventTo);
    }
  }

  /** 原版 switchTimeline：切换事件/原话时尽量停在当前看到的时段（看到标题上方时切完仍回到时间线顶）。 */
  private switchTimeline(raw: boolean): void {
    if (raw === this.rawMode) {
      return;
    }
    const headerIdx: number = this.homeTimelineIndex();
    const first: number = this.homeFirstIndex;
    let part: string = '';
    if (first > headerIdx && first < this.homeRowsCache.length) {
      part = this.homeRowsCache[first].part;
    }
    this.rawMode = raw;
    this.rawExpandedKey = '';
    this.rebuildHomeRows();
    if (part === '') {
      this.scrollToTimelineHeader();
      return;
    }
    const target: number = this.homeRowIndexForPart(part, raw);
    const finalIdx: number = target >= 0 ? target : headerIdx + 1;
    setTimeout(() => {
      try {
        this.homeScroller.scrollToIndex(finalIdx, true);
      } catch (e) {
      }
    }, 30);
  }

  private timelineTitle(): string {
    if (this.timelineFilter === 'all') {
      if (this.todayEventCount > 0) {
        return `时间线 · ${this.todayEventCount} 件事`;
      }
      return '时间线';
    }
    return `时间线 · ${this.filteredTodayEvents().length}/${this.todayEventCount} 件`;
  }

  /** 首页“现在整理”：手动触发今天的整理（对齐原版 OverviewCard 主胶囊）。 */
  private async runDigestNow(): Promise<void> {
    if (this.digestBusy || DigestRun.running) {
      promptAction.showToast({ message: '正在后台处理，请稍等' });
      return;
    }
    this.digestBusy = true;
    const ctx = getContext() as common.UIAbilityContext;
    this.status = '正在整理今天…';
    try {
      const job: Promise<DigestResult> = MemoryStore.runDigest(ctx, MemoryStore.today());
      // MemoryStore.runDigest 在第一个 await 前已进入 DigestRun.running，立刻反映到主卡。
      this.syncHeroProgress();
      const r = await job;
      this.status = `整理完成：${r.events.length} 件事 / ${r.items.length} 条提取`;
      Rhythm.invalidate();
      SkillEngine.runAfterDigest(ctx, false).catch((e: Error) => {
        log('skill_after_digest_error', e.message);
      });
      log('home_digest_now_ok', `${r.events.length}:${r.items.length}`);
    } catch (e) {
      this.status = `整理失败：${(e as Error).message}`;
      log('home_digest_now_error', `${e}`);
    }
    this.digestBusy = false;
    this.refreshToday();
  }

  /** 设置页睡眠命令：夜间睡眠控制搬到设置后，用 AppStorage 命令通道通知常驻的 RecordView。 */
  private onSleepCmd(): void {
    const cmd: string = AppStorage.get<string>('sleepCmd') !== undefined
      ? AppStorage.get<string>('sleepCmd') as string : '';
    if (cmd === 'start') {
      if (!this.sleeping) {
        this.startSleep();
      }
    } else if (cmd === 'stop') {
      if (this.sleeping) {
        this.stopSleep();
      }
    } else if (cmd === 'autoOn') {
      this.applyAutoSleep(true);
    } else if (cmd === 'autoOff') {
      this.applyAutoSleep(false);
    }
    log('sleep_cmd', cmd);
  }

  /** 设置页「录音管理」状态卡命令（对齐原版 VerifyScreen.StatusCard 的暂停 1 小时 / 现在恢复 / 开始聆听 / 停止）。 */
  private onCaptureCmd(): void {
    const cmd: string = AppStorage.get<string>('captureCmd') !== undefined
      ? AppStorage.get<string>('captureCmd') as string : '';
    const ctx = getContext() as common.UIAbilityContext;
    if (cmd === 'pause60') {
      const wasRec: boolean = this.recording;
      Pause.set(ctx, 60, wasRec);
      this.syncPauseUi();
      this.autoLog('capture_pause60', `${wasRec ? 1 : 0}`);
      if (this.recording) {
        this.stopRecording().catch((e: Error) => {
          log('capture_pause_stop_error', e.message);
        });
      }
    } else if (cmd === 'resume' || cmd === 'start') {
      Pause.clear(ctx);
      this.widgetStart(ctx);
    } else if (cmd === 'stop') {
      Pause.clear(ctx);
      this.syncPauseUi();
      if (this.recording) {
        this.stopRecording().catch((e: Error) => {
          log('capture_stop_error', e.message);
        });
      }
    } else if (cmd === 'stopSleep') {
      if (this.sleeping) {
        this.stopSleep(false, '录音管理里停止');
      }
    }
    log('capture_cmd', cmd);
  }

  private applyAutoSleep(on: boolean): void {
    const ctx = getContext() as common.UIAbilityContext;
    this.autoSleepOn = on;
    Settings.saveAutoSleep(ctx, on);
    this.autoState = on ? `自动睡眠已开启；${this.nightWindowLabel} 熄屏静置后自动开始` : '';
    log('sleep_auto_toggle', on ? 1 : 0);
    if (on) {
      this.startKeeper();
    } else {
      this.stopKeeper();
      if (!this.recording && !this.sleeping) {
        this.stopLongTask();
      }
    }
  }

  /**
   * 专题巡检：把进行中的那一场同步到首页主卡（#227 起专题控制收进主卡状态行，
   * 点状态胶囊进专题页，不再有底部专题入口卡）。
   * 每 8 秒对一次表；没有进行中的专题时记录最近一条预约供其它入口使用。
   */
  private refreshTopic(): void {
    try {
      const ctx = getContext() as common.UIAbilityContext;
      const now: number = Date.now();
      // 第 39 组：先看有没有「Done 的专题又冒出迟到的原话」，有就补一次纪要。
      // 放在 tick 之前：tick 可能把预约开起来，补整理只碰已经完成的专题，互不影响。
      this.checkLateTopics(ctx, now);
      // 第 38 组：这一处巡检同时管四件事——预约到点自动开始、重复滚动排下一次、
      // 到点自动结束（转整理中，下面立刻出纪要）、结束前 5 分钟与「15 分钟没人说话」提醒。
      const tk: TopicTick = Topic.tick(ctx, now, this.lastVoiceMs);
      if (tk.started.length > 0) {
        log('topic_auto_start', tk.started.join(','));
        this.topicMsg = '预约的专题开始了';
        // 预约到点即使用户没在录，也要把录音拉起来（原版：预约的专题开始了，录音没开 = 提示 + 一键打开）。
        if (!this.recording && this.ready && !this.sleeping) {
          this.startRecording().catch((e: Error) => {
            log('topic_auto_start_rec_error', e.message);
          });
        }
      }
      if (tk.ending.length > 0) {
        this.topicMsg = '还有 5 分钟结束，可以延长';
      }
      if (tk.quiet.length > 0) {
        this.topicMsg = '15 分钟没人说话，要结束专题吗？';
      }
      if (tk.ended.length > 0) {
        this.topicMsg = '专题到点已结束，正在写纪要…';
        for (let i = 0; i < tk.ended.length; i++) {
          const id: number = tk.ended[i];
          log('topic_auto_end', id);
          TopicDigest.run(ctx, id).catch((e: Error) => {
            log('topic_auto_digest_error', `${id}:${e.message}`);
          });
        }
      }
      const t: TopicRec | null = Topic.current(ctx);
      if (t === null) {
        this.topicId = 0;
        this.topicDue = false;
        this.topicStartAt = 0;
        // 没有进行中：把最近一条预约摆出来，别让人忘了自己约过
        const sch: TopicRec[] = Topic.scheduled(ctx);
        this.nextSched = sch.length > 0 ? this.schedLine(sch[0], now) : '';
        return;
      }
      this.nextSched = '';
      this.topicId = t.id;
      this.topicKind = kindTitle(t.kind);
      this.topicName = t.name;
      this.topicSt = t.status;
      this.topicRecMs = Topic.recordedMs(t);
      this.topicStartAt = Topic.spanFrom(t);
      this.topicMarks = t.marks.length;
      this.topicPlanned = t.plannedMinutes;
      this.topicEndAt = t.plannedEndAt > 0 ? t.plannedEndAt : Topic.deadline(t);
      // 到点前 5 分钟提示（原版 Ending），条上直接给「延长 30 分钟 / 结束」
      this.topicDue = this.topicEndAt > 0 && now >= this.topicEndAt - 5 * 60000;
    } catch (e) {
      log('topic_bar_error', `${e}`);
    }
  }

  /**
   * 补整理（原版 TopicMaintenance.late() → TopicEngine.run 那条路）：
   * 已完成的专题如果之后又读到更多原话（离线补转写、跨午夜后才落盘），纪要是旧的，
   * 这里主动重跑一次，用户不用自己进专题页点「重新整理」。
   * 5 分钟一扫、一次最多两场、串行跑；跑失败的场 10 分钟内不再试（Topic.LATE_RETRY_MS）。
   */
  private checkLateTopics(ctx: common.UIAbilityContext, now: number): void {
    if (this.lateBusy || this.topicBusy) {
      return;
    }
    if (now - this.lastLateCheck < 5 * 60000) {
      return;
    }
    this.lastLateCheck = now;
    try {
      const ids: number[] = TopicDigest.lateIds(ctx, now, 2);
      if (ids.length === 0) {
        return;
      }
      // 先认领再跑：状态转「整理中」+ 记下尝试时刻，App 半路被杀也不会每次从头再来
      const claimed: number[] = [];
      for (let i = 0; i < ids.length; i++) {
        if (Topic.lateClaim(ctx, ids[i], now)) {
          claimed.push(ids[i]);
        }
      }
      if (claimed.length === 0) {
        return;
      }
      log('topic_late_run', claimed.join(','));
      this.lateBusy = true;
      this.lateQueue = claimed;
      this.topicMsg = '这场又有新原话，正在补整理…';
      this.refreshTopic();
      this.runLateNext(ctx);
    } catch (e) {
      this.lateBusy = false;
      log('topic_late_check_error', `${e}`);
    }
  }

  /** 串行跑补整理队列：一场跑完再下一场（同时打几个模型请求只会一起超时）。 */
  private runLateNext(ctx: common.UIAbilityContext): void {
    if (this.lateQueue.length === 0) {
      this.lateBusy = false;
      this.topicMsg = '';
      this.refreshTopic();
      this.refreshToday();
      return;
    }
    const id: number = this.lateQueue[0];
    this.lateQueue = this.lateQueue.slice(1);
    TopicDigest.run(ctx, id).then((r: TopicRec | null) => {
      log('topic_late_done', `${id}:${r === null ? 'null' : r.status}`);
      this.runLateNext(ctx);
    }).catch((e: Error) => {
      log('topic_late_error', `${id}:${e.message}`);
      this.runLateNext(ctx);
    });
  }

  /** 预约那句话（首页条用）：今天/明天 + 时刻 + 多久以后开始。 */
  private schedLine(t: TopicRec, now: number): string {
    const start: number = t.plannedStartAt;
    const end: number = t.plannedEndAt > 0 ? t.plannedEndAt : start + 3600000;
    const left: number = start - now;
    const mins: number = Math.max(0, Math.round(left / 60000));
    const tail: string = mins > 0 ? ` · ${mins} 分钟后开始` : '';
    return `已约 ${kindTitle(t.kind)}${t.name !== '' ? ` · ${t.name}` : ''} · ${fmtHm(start)}${tail}`;
  }

  private topicMark(): void {
    const ctx = getContext() as common.UIAbilityContext;
    if (this.topicId <= 0) {
      // 原版 QuickActionActivityAndroid 的 QuickCommand.MarkTopic 分支：没有专题时
      // 落到 Marks.recording() 打一个「此刻」的录音标记，不能把这次点击静默丢掉。
      log('widget_mark_recording', Date.now());
      this.markNow();
      return;
    }
    Topic.mark(ctx, this.topicId);
    this.refreshTopic();
    this.topicMsg = `已记下 ${this.topicMarks} 处重点`;
  }

  private topicPauseResume(): void {
    const ctx = getContext() as common.UIAbilityContext;
    if (this.topicId <= 0) {
      return;
    }
    if (this.topicSt === ST_RUNNING) {
      Topic.pause(ctx, this.topicId);
      this.topicMsg = '已暂停 · 暂停期间说的话不算进专题';
    } else {
      Topic.resume(ctx, this.topicId);
      this.topicMsg = '';
    }
    this.refreshTopic();
  }

  private topicExtend(): void {
    const ctx = getContext() as common.UIAbilityContext;
    if (this.topicId <= 0) {
      return;
    }
    const t: TopicRec | null = Topic.byId(ctx, this.topicId);
    if (t === null) {
      return;
    }
    // 原版 extend：按 deadline 往后加 30 分钟，并把 plannedMinutes 同步成「从开始到现在总共多久」，
    // 否则界面上的「还剩」会和真实 deadline 对不上。
    const base: number = Topic.deadline(t);
    t.plannedEndAt = base + 30 * 60000;
    t.plannedMinutes = Math.max(1, Math.round((t.plannedEndAt - Topic.spanFrom(t)) / 60000));
    t.endingNotifiedAt = 0;
    Topic.update(ctx, t);
    this.topicDue = false;
    this.topicMsg = `已延长 30 分钟，${fmtHm(t.plannedEndAt)} 结束`;
    this.refreshTopic();
  }

  /** 结束这场：转「整理中」→ 出纪要（会议纪要 / 笔记 / 通话记录 / 两版稿子 / 一件事）。 */
  private topicFinish(): void {
    const ctx = getContext() as common.UIAbilityContext;
    if (this.topicId <= 0 || this.topicBusy) {
      return;
    }
    const id: number = this.topicId;
    Topic.finish(ctx, id);
    this.topicBusy = true;
    this.topicMsg = '专题已结束，正在合成这件事并写纪要…';
    this.refreshTopic();
    TopicDigest.run(ctx, id).then((r: TopicRec | null) => {
      this.topicBusy = false;
      this.refreshTopic();
      if (r !== null && r.status === 'Failed') {
        this.topicMsg = r.error !== '' ? r.error : '专题生成失败，请重试';
      } else {
        this.topicMsg = '纪要好了，去「专题」看这场 ›';
      }
      this.refreshToday();
    });
  }

  /** 强提醒横幅点“完成了”：待办收尾、撤掉横幅、重排提醒。 */
  private finishBanner(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const id: string = this.dueBannerId;
    this.dueBanner = '';
    this.dueBannerId = '';
    DueEngine.banner = '';
    if (id === '') {
      return;
    }
    MemoryStore.setDone(ctx, id, true);
    Reminders.sync(ctx).catch((e: Error) => {
      log('banner_sync_error', e.message);
    });
    promptAction.showToast({ message: '已标完成' });
  }

  aboutToDisappear(): void {
    TabNav.markRecordAlive(false);
    TabNav.markRecording(false);
    TabNav.markSleeping(false);
    if (this.widgetTimer !== -1) {
      clearInterval(this.widgetTimer);
      this.widgetTimer = -1;
    }
    if (this.dueTimer !== -1) {
      clearInterval(this.dueTimer);
      this.dueTimer = -1;
    }
    if (this.thingTimer !== -1) {
      clearInterval(this.thingTimer);
      this.thingTimer = -1;
    }
    if (this.topicTimer !== -1) {
      clearInterval(this.topicTimer);
      this.topicTimer = -1;
    }
    if (this.remTimer !== -1) {
      clearInterval(this.remTimer);
      this.remTimer = -1;
    }
    if (this.pumpTimer !== -1) {
      clearInterval(this.pumpTimer);
      this.pumpTimer = -1;
    }
    if (this.autoTimer !== -1) {
      clearInterval(this.autoTimer);
      this.autoTimer = -1;
    }
    if (this.digestTimer !== -1) {
      clearInterval(this.digestTimer);
      this.digestTimer = -1;
    }
    if (!this.sleeping && !this.recording && this.longTaskOn && !this.keeperOn) {
      this.stopLongTask();
    }
    if (!this.sleeping && !this.recording && !this.keeperOn) {
      LocationTracker.stop();
    }
    PlaybackStore.stop();
    this.stopMotionSensor();
    this.workerInstance?.terminate();
    this.workerInstance = undefined;
    this.spkWorker?.terminate();
    this.spkWorker = undefined;
  }

  private createWorker(): void {
    this.ready = false;
    this.status = '加载模型中…';
    this.workerInstance = new worker.ThreadWorker('entry/ets/workers/AsrWorker.ets', {
      name: 'taosheng-asr',
    });
    this.workerInstance.onmessage = (e: MessageEvents) => {
      const type: string = (e.data as Record<string, string>).msgType;
      if (type === 'ready') {
        const m: ReadyMsg = e.data as ReadyMsg;
        this.ready = m.ok;
        this.loadMs = m.loadMs;
        this.status = m.ok ? `模型就绪（${tierMeta(m.tier).key}，${m.loadMs}ms）` : `模型加载失败：${m.err}`;
        log('ui_ready', m.ok ? 1 : 0);
        if (m.ok && this.pendingSelftest) {
          this.pendingSelftest = false;
          setTimeout(() => {
            this.runSelftest();
          }, 500);
        } else if (m.ok && Runtime.pipeTest) {
          setTimeout(() => {
            this.startRecording().then(() => {
              this.runPipeTest();
            });
          }, 800);
        } else if (m.ok && this.pendingAutoStart) {
          this.pendingAutoStart = false;
          setTimeout(() => {
            this.startRecording();
          }, 800);
        }
      } else if (type === 'segaudio') {
        const m: SegmentAudioMsg = e.data as SegmentAudioMsg;
        this.onSegmentAudio(m);
      } else if (type === 'segment') {
        const m: SegmentMsg = e.data as SegmentMsg;
        const item: SegItem = new SegItem();
        item.i = m.index;
        item.s = m.startSec;
        item.e = m.endSec;
        item.t = m.text;
        this.segments.push(item);
        this.lastText = m.text;
        // 用段开始时间（与落盘 transcripts 的 startMs 同一口径），卡片三行才能排得对
        this.pushRecent(m.text, this.startMs + Math.round(m.startSec * 1000));
        if (m.text.trim() !== '') {
          this.lastVoiceAt = Date.now();
        }
        this.store.appendSegment(m.index, m.startSec, m.endSec, m.text, m.decodeMs, m.rtf);
      } else if (type === 'vadstate') {
        const vadMsg = e.data as Record<string, boolean>;
        this.vadSpeech = vadMsg.active === true;
        AppStorage.setOrCreate<boolean>('homeVadActive', this.vadSpeech);
      } else if (type === 'stopped') {
        const m: StoppedMsg = e.data as StoppedMsg;
        this.stoppedSeen = true;
        this.store.close();
        this.status = `已停止：${m.segments} 段 / 音频 ${m.audioSec.toFixed(1)}s / 解码 ${m.decodeMs}ms`;
        this.sessionMsg = `会话：${this.store.dir}`;
        log('session_stopped', m.segments);
        this.autoAfterStop();
      } else if (type === 'error') {
        const m: ErrorMsg = e.data as ErrorMsg;
        this.status = `错误(${m.where})：${m.message}`;
        log('ui_error', m.message);
      }
    };
    const ctx = getContext() as common.UIAbilityContext;
    const msg: InitMsg = {
      msgType: 'init',
      context: ctx,
      tier: this.tier,
      numThreads: Runtime.numThreads,
      arenaOff: Runtime.arenaOff,
      vadOnly: Runtime.vadOnly,
    };
    this.workerInstance.postMessage(msg);
    this.createSpeakerWorker();
  }

  /** 起说话人分析线程，并把识别结论回填给等待中的 writeSegmentResult。 */
  private createSpeakerWorker(): void {
    try {
      this.spkWorker?.terminate();
    } catch (e) {
      const err = e as BusinessError;
      log('spk_terminate_skip', `${err.code}`);
    }
    this.spkWorker = undefined;
    this.spkWait.clear();
    this.spkWorker = new worker.ThreadWorker('entry/ets/workers/SpeakerWorker.ets', {
      name: 'taosheng-speaker',
    });
    this.spkWorker.onmessage = (e: MessageEvents) => {
      const type: string = (e.data as Record<string, string>).msgType;
      if (type === 'ready') {
        const m = e.data as Record<string, Object>;
        log('speaker_ready', `${m.ok === true ? 1 : 0}:${m.ms}`);
        return;
      }
      if (type === 'done') {
        const r: SpeakerResult = e.data as SpeakerResult;
        const cb: ((r: SpeakerResult) => void) | undefined = this.spkWait.get(r.seq);
        if (cb !== undefined) {
          this.spkWait.delete(r.seq);
          cb(r);
        }
      }
    };
    const ctx = getContext() as common.UIAbilityContext;
    const im: SpeakerInitMsg = { msgType: 'init', context: ctx };
    this.spkWorker.postMessage(im);
  }

  handlePcm(samples: Float32Array, seq: number): void {
    this.lastPcmAt = Date.now();
    this.store.appendPcm(samples);
    let sum: number = 0;
    for (let i = 0; i < samples.length; i++) {
      const v: number = samples[i];
      sum += v * v;
      const a: number = v < 0 ? -v : v;
      if (a > this.peakAbs) {
        this.peakAbs = a;
      }
    }
    this.rmsAcc += sum;
    this.rmsN += samples.length;
    const waveNow: number = Date.now();
    // 对齐原版 BreathingWave：录音中持续推原始电平，波形才会跟着声音起伏。
    // 以前只在 VAD 判定人声时才推，VAD 没触发（说话声小/离得远）波形就是一条死线。
    if (waveNow - this.lastWavePushAt >= 60 && samples.length > 0) {
      const waveRms: number = Math.sqrt(sum / samples.length);
      AppStorage.setOrCreate<number>('homeMicLevel', waveRms);
      this.lastWavePushAt = waveNow;
    }
    if (seq % 300 === 0 && this.rmsN > 0) {
      const rms: number = Math.sqrt(this.rmsAcc / this.rmsN);
      log('pcm_dbfs', (20 * Math.log10(rms + 1e-9)).toFixed(1));
      log('pcm_peak', this.peakAbs.toFixed(3));
      this.rmsAcc = 0;
      this.rmsN = 0;
      this.peakAbs = 0;
    }
    if (this.workerInstance) {
      const msg: AudioMsg = { msgType: 'audio', samples: samples, seq: seq };
      this.workerInstance.postMessage(msg);
    }
  }

  /** 把主线程还给 UI/录音回调：0ms 定时器即下一轮事件循环。 */
  private yieldUi(): Promise<void> {
    return new Promise<void>((resolve: () => void) => {
      setTimeout(() => {
        resolve();
      }, 0);
    });
  }

  private onSegmentAudio(m: SegmentAudioMsg): void {
    const ctx = getContext() as common.UIAbilityContext;
    const epoch: number = this.startMs + Math.round(m.startSec * 1000);
    try {
      // 上传前先判「这段到底有没有人说话」。纯静音/路噪段上传只会换回幻觉文本，
      // 还占着云端串行队列，把真正的人声往后压。
      const st: SegStats = AudioPrep.stats(m.samples);
      if (!AudioPrep.worthAsr(st)) {
        this.quietDrop += 1;
        log('seg_skip_quiet', `${m.index}:${st.rms.toFixed(4)}:${st.speechRatio.toFixed(2)}:${this.quietDrop}`);
        return;
      }
      const durSec: number = m.samples.length / SAMPLE_RATE_HZ;
      // 并行态 sleeping 态：夜间走更严的收紧门，鼾声/喘息等短促低占比段不上传，避免幻觉短句；
      // 白天链路不走此门，转写准确度不受影响。
      if (this.sleeping && AppFlags.nightParallel && !AudioPrep.worthAsrNight(st, durSec)) {
        this.quietDrop += 1;
        log('seg_skip_night', `${m.index}:${st.rms.toFixed(4)}:${st.speechRatio.toFixed(2)}:${durSec.toFixed(1)}:${this.quietDrop}`);
        return;
      }
      // 只把电平拉齐，不改频谱；远场/车内人声电平低是识别退化的直接原因。
      const boosted: Float32Array = AudioPrep.normalize(m.samples);
      // 2026-12-12 复盘：这里原来对整段提一次声纹 + 一次多人统计，转写完又按分组再提一次，
      // 同一段音频算两遍嵌入，全部压在 UI 线程上。判人只需要最终那份分组结果，
      // 所以这里不再预判，spkName 留空，由 writeSegmentResult 的分组/整段判人一次性给出。
      const who: string = '';
      log('seg_who', `pending:0:${durSec.toFixed(1)}s`);
      const f: SegFile = SegmentStore.save(ctx, boosted, epoch, m.index);
      const job: PendingJob = {
        id: f.id, path: f.path, day: f.day, startMs: f.startMs, attempts: 0, spkName: who,
        spkScore: 0, overlap: false, peakDb: f.peakDb,
      };
      this.pending.push(job);
      this.pendingCount = this.pending.length;
      SegmentStore.savePending(ctx, this.pending);
      this.pumpUploads();
    } catch (e) {
      const err = e as BusinessError;
      log('seg_save_error', `${err.code}:${err.message}`);
    }
  }

  /** 内存泄漏回归：--ps sleeptest <秒>。跑一段夜间监测后丢弃测试场并恢复常驻录音。 */
  private async runSleepLeakTest(sec: number): Promise<void> {
    try {
      log('selftest_sleepleak_begin', `${sec}:${this.recording ? 1 : 0}:${this.keeperOn ? 1 : 0}`);
      if (this.recording && !(this.keeperOn && this.keeperRecorder.isRunning())) {
        await this.stopRecording();
      }
      const ok: boolean = await this.startSleep(false);
      const sid: string = this.sleepTracker.current()?.id ?? '';
      log('selftest_sleepleak_started', `${ok ? 1 : 0}:${this.recording ? 1 : 0}:${sid}`);
      if (!ok) {
        if (!this.recording) {
          await this.startRecording();
        }
        return;
      }
      setTimeout(async () => {
        await this.stopSleep(true, '内存泄漏自测结束');
        log('selftest_sleepleak_stopped', sid);
        try {
          if (!this.recording) {
            await this.startRecording();
          }
          log('selftest_sleepleak_restore', `${this.recording ? 1 : 0}:${this.keeperOn ? 1 : 0}`);
        } catch (e) {
          log('selftest_sleepleak_restore_error', `${e}`);
        }
      }, sec * 1000);
    } catch (e) {
      log('selftest_sleepleak_error', `${e}`);
    }
  }

  private async selfTestSleepSwitch(): Promise<void> {
    try {
      log('selftest_switch_begin', `${this.recording ? 1 : 0}:${this.keeperOn ? 1 : 0}:` +
        `${this.recordingShared ? 1 : 0}:${this.keeperRecorder.isRunning() ? 1 : 0}`);
      const ok: boolean = await this.enterSleepFromRecording('selftest');
      const cur: SleepSession | undefined = this.sleepTracker.current();
      log('selftest_switch_result', `${ok ? 1 : 0}:${this.sleeping ? 1 : 0}:` +
        `${this.keeperRecorder.sinkCount()}:${cur !== undefined ? cur.id : ''}:` +
        `rec=${this.recording ? 1 : 0}:state=${fileIo.accessSync(this.statePath) ? 1 : 0}`);
      this.autoLog('selftest_switch', `${ok ? 1 : 0}:${this.sleeping ? 1 : 0}:` +
        `${this.keeperRecorder.sinkCount()}`);
      if (ok) {
        // 立即收尾，别把测试睡眠当真睡眠留到第二天。
        await this.stopSleep(false, '自检结束');
        log('selftest_switch_stopped', `${this.recording ? 1 : 0}:${this.keeperRecorder.isRunning() ? 1 : 0}`);
      }
    } catch (e) {
      log('selftest_switch_error', `${e}`);
    }
  }

  private isNetError(err: string): boolean {
    const e: string = err === undefined || err === null ? '' : err.toLowerCase();
    return e.indexOf('2300006') >= 0 || e.indexOf('2300007') >= 0 || e.indexOf('2300028') >= 0 ||
      e.indexOf('resolve the host') >= 0 || e.indexOf('timeout') >= 0 || e.indexOf('network') >= 0 ||
      e.indexOf('unreachable') >= 0 || e.indexOf('offline') >= 0;
  }

  /** #247 转写队列手动动作：设置页状态卡按钮与首页快捷入口都走这里（与自动链路同一队列）。 */
  private handleAsrHook(action: string): void {
    const ctx = getContext() as common.UIAbilityContext;
    if (action === 'ignore') {
      AsrQueue.clearFailed(ctx);
      this.asrLastErr = '';
      Runtime.asrLastErr = '';
      this.asrStatus = '已忽略没转成功的录音';
      Runtime.asrStatusText = this.asrStatus;
      return;
    }
    if (action === 'retry') {
      const jobs: PendingJob[] = AsrQueue.takeFailedAsJobs(ctx);
      if (jobs.length > 0) {
        const merged: PendingJob[] = jobs.concat(this.pending);
        this.pending = merged;
        this.pendingCount = this.pending.length;
        SegmentStore.savePending(ctx, this.pending);
        this.asrLastErr = '';
        Runtime.asrLastErr = '';
      }
      Runtime.asrForceRunOnce = true;
      Settings.saveAsrNextFlush(ctx, 0);
      this.pumpUploads();
      return;
    }
    if (action === 'reload') {
      this.pending = SegmentStore.loadPending(ctx);
      this.pendingCount = this.pending.length;
      Runtime.asrForceRunOnce = true;
      Settings.saveAsrNextFlush(ctx, 0);
      this.pumpUploads();
      return;
    }
    // now：立刻转写（清掉非实时排期，一次性跳过定时/WiFi 门控）。
    Runtime.asrForceRunOnce = true;
    Settings.saveAsrNextFlush(ctx, 0);
    this.pumpUploads();
  }

  private async pumpUploads(): Promise<void> {
    const ctx = getContext() as common.UIAbilityContext;
    if (this.uploading || this.pending.length === 0) {
      Runtime.asrRunning = false;
      Runtime.asrStatusText = this.asrStatus;
      return;
    }
    this.uploading = true;
    this.asrLastErr = '';
    Runtime.asrRunning = true;
    Runtime.asrLastErr = '';
    Runtime.asrRunDone = 0;
    Runtime.asrRunTotal = this.pending.length;
    // #239 环境声音：转写前逐段判定（不影响正常说话；只有开关打开且模型就绪才分析）。
    // 疑似影视且设为「不转写」→ 保留录音、移出转写队列并落 EnvSound 记录；其余照常转写。
    while (this.pending.length > 0) {
      const pre = await EnvSound.beforeTranscribe(ctx, this.pending[0]);
      if (pre.skip) {
        const skippedJob: PendingJob = this.pending.shift() as PendingJob;
        this.asrLastErr = '';
        this.asrStatus = `已跳过转写：${pre.reason !== '' ? pre.reason : '疑似影视'}`;
        log('env_skip_transcribe', `${skippedJob.id}:${pre.verdict}:${pre.reason}:${pre.tags.join('+')}`);
        this.pendingCount = this.pending.length;
        SegmentStore.savePending(ctx, this.pending);
        this.syncHeroProgress();
        continue;
      }
      break;
    }
    if (this.pending.length === 0) {
      this.uploading = false;
      this.asrStatus = `已跳过转写：${this.asrStatus.replace('已跳过转写：', '')}`;
      Runtime.asrRunning = false;
      Runtime.asrStatusText = this.asrStatus;
      this.syncHeroProgress();
      return;
    }
    if (!AsrRouter.ready(ctx)) {
      this.uploading = false;
      Runtime.asrRunning = false;
      Runtime.asrStatusText = this.asrStatus;
      return;
    }
    // #244 P1「什么时候转」：只在 WiFi 下转写 / 非实时按间隔成批转写。暂停时录音段留在 pending 队列。
    const gate: string = AsrSchedule.gate(Date.now());
    if (gate !== ASR_GATE_OK) {
      this.uploading = false;
      if (gate === ASR_GATE_WAIT) {
        this.asrStatus = `还没到转写时间（每 ${AppFlags.asrIntervalMin} 分钟一次）`;
        const left: number = Math.max(1000, AppFlags.asrNextFlushAt - Date.now());
        setTimeout(() => {
          this.pumpUploads();
        }, Math.min(left, 60 * 1000));
      } else {
        this.asrStatus = '只在 WiFi 下转写：等连上 WiFi 后自动补转（音频已保存）';
        setTimeout(() => {
          this.pumpUploads();
        }, 30 * 1000);
      }
      log('asr_gate_hold', `${gate}:${this.pending.length}`);
      Runtime.asrRunning = false;
      Runtime.asrStatusText = this.asrStatus;
      this.syncHeroProgress();
      return;
    }
    const job: PendingJob = this.pending[0];
    this.asrStatus = `转写中：${job.id}`;
    log('asr_upload_start', job.id);
    const res: AsrResult = await AsrRouter.transcribe(ctx, job.path, undefined, job.startMs);
    log('asr_done_src', `${job.id}:${res.source}:${res.ok ? 1 : 0}:${res.elapsedMs}ms:${res.segments.length}seg`);
    if (res.ok) {
      this.asrLastErr = '';
      Runtime.asrLastErr = '';
      await this.writeSegmentResult(ctx, job, res, true);
      this.pending.shift();
      const audioSec: number = res.durationMs / 1000;
      const speed: number = audioSec > 0 && res.elapsedMs > 0 ? audioSec / (res.elapsedMs / 1000) : 0;
      this.asrStatus = `已转写 ${res.segments.length} 句 / ${res.elapsedMs}ms` +
        (speed > 0 ? ` · ${speed.toFixed(1)}x 音频/耗时` : '');
      Runtime.asrRunDone += 1;
      Runtime.asrLastDoneAt = Date.now();
      // #247 只记云端成功转写（本地离线不花钱，不计入）；千问等带 token 一并落盘。
      const usedSource: string = res.source !== undefined ? res.source : AsrRouter.current();
      if (AsrRouter.isCloud(usedSource)) {
        const usedMs: number = res.durationMs > 0 ? res.durationMs : Math.round(audioSec * 1000);
        AsrUsage.record(ctx, {
          at: Date.now(), ms: usedMs, day: job.day !== undefined && job.day !== '' ? job.day : SegmentStore.dayOf(Date.now()),
          source: usedSource, model: AsrRouter.modelLabel(res),
          inputTokens: res.inputTokens, outputTokens: res.outputTokens,
        });
      }
      log('asr_upload_ok', `${job.id}:${res.segments.length}:${res.elapsedMs}:${speed.toFixed(2)}`);
    } else {
      job.attempts += 1;
      Runtime.asrLastErr = res.err.length > 60 ? res.err.substring(0, 60) : res.err;
      log('asr_upload_fail', `${job.id}:${job.attempts}:${res.err}`);
      if (this.isNetError(res.err)) {
        // 没网（飞行模式/断网/DNS 失败）不是“这段坏了”：音频已经落盘，段留在队列首位
        // 退避重试，等网络回来按顺序补转。以前这种错误累计 5 次就写进 asr_failed 丢弃，
        // 整夜开飞行模式等于整夜转写全丢。
        this.asrStatus = '当前离线：转写排队稍后补（音频已保存）';
        this.asrLastErr = '当前离线';
        Runtime.asrLastErr = '当前离线';
        this.pendingCount = this.pending.length;
        SegmentStore.savePending(ctx, this.pending);
        this.uploading = false;
        Runtime.asrRunning = false;
        Runtime.asrStatusText = this.asrStatus;
        this.syncHeroProgress();
        setTimeout(() => {
          this.pumpUploads();
        }, 60 * 1000);
        return;
      }
      this.asrStatus = `转写失败(${job.attempts})：${res.err.substring(0, 60)}`;
      this.asrLastErr = res.err.length > 40 ? res.err.substring(0, 40) : res.err;
      if (job.attempts >= 5) {
        SegmentStore.appendFailed(ctx, job, res.err);
        this.pending.shift();
        this.asrStatus = '该段转写失败已跳过（可手动重试）';
      }
    }
    this.pendingCount = this.pending.length;
    SegmentStore.savePending(ctx, this.pending);
    this.uploading = false;
    this.syncHeroProgress();
    if (this.pending.length > 0) {
      setTimeout(() => {
        this.pumpUploads();
      }, 1000);
    } else {
      // 非实时模式：这一批转完，排下一批（保持原版 15/30/自定义分钟节奏）。
      AsrSchedule.markBatchDone(ctx, Date.now());
      Runtime.asrRunning = false;
      Runtime.asrRunDone = 0;
      Runtime.asrRunTotal = 0;
      Runtime.asrStatusText = this.asrStatus;
    }
  }

  /**
   * 原版涛声的做法：先用本机 pyannote 分出「谁在什么时间说」，
   * 再把云端句子按时间落到说话人上；同一人的多句合成一组提声纹。
   * 不重转写、不改文字，避免伤转写准确度。
   * persist=false 只算不落盘（供 diarfile 自测）。
   */
  /**
   * 说话人分析全部交给 SpeakerWorker（独立线程）：读 wav、分人、逐句判人。
   * 2026-12-12 复盘：这些同步原生调用以前压在 UI 线程，26.78s 的段上分人 6.0s、
   * 分组声纹 1.3s，直接导致 THREAD_BLOCK_6S 被杀、标注页“卡死重启”，
   * 以及同一时段音频回调进不来造成的采样丢失（说话密集分钟只有 79% 音频）。
   * 主线程现在只做「拿结论写一行」。persist=false 只算不落盘（供 diarfile 自测）。
   */
  private async writeSegmentResult(ctx: common.UIAbilityContext, job: PendingJob, res: AsrResult,
    persist: boolean): Promise<void> {
    const n: number = res.segments.length;
    if (n === 0) {
      // #250 本地识别纯静音/环境声会成功返回空文字：直接结束，不启动说话人分析也不落空行。
      log('asr_empty_ok', `${job.id}:${res.elapsedMs}ms`);
      return;
    }
    const starts: number[] = [];
    const ends: number[] = [];
    for (let i = 0; i < n; i++) {
      starts.push(res.segments[i].start);
      ends.push(res.segments[i].end);
    }
    const t0: number = Date.now();
    let sr: SpeakerResult;
    if (!AsrRouter.separateAt(ctx, job.startMs)) {
      // #247 关闭「区分说话人与认人」或课堂模式/临时不区分期间：不做本机分人（更快更省电），原话不标说话人。
      sr = {
        ok: false, seq: -1, ms: 0, diarMs: 0, turns: 0, speakers: 0, hasTurns: false,
        tag: [], overlap: [], who: [], score: [], multi: [], profile: [], err: '',
      };
    } else {
      sr = await this.analyzeSpeakers(job.path, job.day, starts, ends);
      log('diar_wait', `${job.id}:${Date.now() - t0}ms:${sr.ok ? 1 : 0}`);
      if (!sr.ok) {
        // 分人线程不可用时也不能丢文字：整段写一行，说话人留空，事后可重判。
        log('speaker_fail', `${job.id}:${sr.err}`);
      }
    }
    const whos: string[] = [];
    const rows: TranscriptRow[] = [];
    for (let i = 0; i < n; i++) {
      const s: AsrSegment = res.segments[i];
      const single: boolean = n === 1;
      const text: string = single ? res.text : s.text;
      if (this.textLen(text) === 0 || AudioPrep.junkText(text)) {
        this.junkDrop += 1;
        log('asr_junk_drop', `${job.id}:${i}:chars=${text.length}`);
        continue;
      }
      const tag: string = sr.ok && i < sr.tag.length ? sr.tag[i] : '';
      const who: string = sr.ok && i < sr.who.length ? sr.who[i] : '';
      const score: number = sr.ok && i < sr.score.length ? sr.score[i] : 0;
      const overlap: boolean = sr.ok && i < sr.overlap.length ? sr.overlap[i] : false;
      const prof: string = sr.ok && i < sr.profile.length ? sr.profile[i] : '';
      const spkRaw: number = tag !== '' ? Number(tag.substring(1)) : (sr.hasTurns ? 0 : s.speaker);
      const spk: number = Number.isNaN(spkRaw) ? 0 : spkRaw;
      whos.push(who);
      const row: TranscriptRow = {
        id: single ? job.id : `${job.id}#${i + 1}`,
        day: job.day,
        startMs: single ? job.startMs : job.startMs + Math.round(s.start * 1000),
        durMs: single ? res.durationMs : Math.round((s.end - s.start) * 1000),
        text: text,
        speaker: spk,
        spkName: who,
        spkScore: score,
        spkTag: tag,
        spkProfile: prof,
        at: Date.now(),
        model: AsrRouter.modelLabel(res),
        segments: JSON.stringify(single ? res.segments : [s]),
        overlap: overlap,
        peakDb: job.peakDb !== undefined ? job.peakDb : 0,
      };
      log('diar_row', `${row.id}:${row.spkTag}:${row.spkName === '' ? '未知' : row.spkName}:` +
        `${row.spkScore}:${row.overlap === true ? 1 : 0}:${row.text.substring(0, 16)}`);
      rows.push(row);
    }
    // 卡 228：同人相邻短句出口兜底并回（对齐原版 ShortLines），再落盘。
    const joined: TranscriptRow[] = ShortLines.merge(rows);
    if (persist) {
      for (let i = 0; i < joined.length; i++) {
        SegmentStore.appendTranscript(ctx, joined[i]);
      }
      this.pushCloudLines(job.startMs, res.segments, whos);
    }
    log('asr_diar_ok', `${job.id}:${n}:${sr.speakers}:${sr.hasTurns ? 1 : 0}:${sr.ms}ms`);
  }

  /** 把一段音频的说话人分析丢给 SpeakerWorker，返回每句的判人结论。 */
  private analyzeSpeakers(path: string, day: string, starts: number[],
    ends: number[]): Promise<SpeakerResult> {
    return new Promise<SpeakerResult>((resolve: (r: SpeakerResult) => void) => {
      const w: worker.ThreadWorker | undefined = this.spkWorker;
      if (w === undefined) {
        const bad: SpeakerResult = {
          ok: false, seq: -1, ms: 0, diarMs: 0, turns: 0, speakers: 0, hasTurns: false,
          tag: [], overlap: [], who: [], score: [], multi: [], profile: [], err: 'no_worker',
        };
        resolve(bad);
        return;
      }
      this.spkSeq += 1;
      const seq: number = this.spkSeq;
      this.spkWait.set(seq, resolve);
      const msg: SpeakerJobMsg = {
        msgType: 'job', seq: seq, path: path, day: day, starts: starts, ends: ends,
      };
      w.postMessage(msg);
    });
  }

  private textLen(s: string): number {
    let n: number = 0;
    for (let i = 0; i < s.length; i++) {
      const c: string = s.charAt(i);
      if ('，。！？、,.!? \n\r\t'.indexOf(c) < 0) {
        n++;
      }
    }
    return n;
  }

  /**
   * 原版涛声的做法：按本机分段把长段切成一个个 turn，按时间顺序逐段转写，
   * 每段带自己的说话人；拼起来仍是原来的对话顺序。
   * 只有「云端只回一句 + 本机确认多人」才走这里，平时不额外花云调用。
   */
  private async splitTurnAsr(ctx: common.UIAbilityContext, job: PendingJob, res: AsrResult,
    pcm: Float32Array, turns: DiarTurn[], persist: boolean): Promise<boolean> {
    const merged: DiarTurn[] = [];
    for (let i = 0; i < turns.length; i++) {
      const t: DiarTurn = turns[i];
      if (t.end <= t.start) {
        continue;
      }
      const last: DiarTurn | null = merged.length > 0 ? merged[merged.length - 1] : null;
      if (last !== null && last.speaker === t.speaker && t.start - last.end < SAMPLE_RATE_HZ * 0.15) {
        last.end = t.end;
      } else {
        merged.push({ start: t.start, end: t.end, speaker: t.speaker });
      }
    }
    const use: DiarTurn[] = merged.filter((t: DiarTurn) => t.end - t.start >= SAMPLE_RATE_HZ * 0.35);
    if (use.length < 3) {
      log('diar_turn_skip', `${job.id}:${use.length}`);
      return false;
    }
    // 防「单人被过拆」：两个说话人都要有实打实的时长，且不能一边倒。
    const bySpk: Map<number, number> = new Map<number, number>();
    for (let i = 0; i < use.length; i++) {
      const d: number = use[i].end - use[i].start;
      bySpk.set(use[i].speaker, (bySpk.get(use[i].speaker) ?? 0) + d);
    }
    const durs: number[] = [];
    bySpk.forEach((v: number) => {
      durs.push(v);
    });
    durs.sort((a: number, b: number) => b - a);
    if (durs.length < 2 || durs[1] < SAMPLE_RATE_HZ * 1.2 || durs[1] < durs[0] * 0.3) {
      log('diar_turn_skip', `${job.id}:imb:${durs.length > 1 ? Math.round(durs[1] / SAMPLE_RATE_HZ) : 0}s`);
      return false;
    }
    const t0: number = Date.now();
    // 每个说话人把自己所有 turn 的区间并起来提一次声纹（原版整组提声纹）。
    const nameBySpk: Map<number, string> = new Map<number, string>();
    const scoreBySpk: Map<number, number> = new Map<number, number>();
    bySpk.forEach((v: number, sid: number) => {
      const ranges: number[][] = [];
      for (let i = 0; i < use.length; i++) {
        if (use[i].speaker === sid) {
          ranges.push([use[i].start, use[i].end]);
        }
      }
      const idr: VpBest = Voiceprint.identifyRanges(pcm, ranges);
      nameBySpk.set(sid, idr.name);
      scoreBySpk.set(sid, Math.round(idr.score * 1000) / 1000);
      log('diar_turn_group', `${job.id}:S${sid}:${(v / SAMPLE_RATE_HZ).toFixed(1)}s:${idr.name === '' ? '未知' : idr.name}:${idr.score.toFixed(3)}`);
    });
    const parts: string[] = [];
    const segs: AsrSegment[] = [];
    const whos: string[] = [];
    const rows: TranscriptRow[] = [];
    for (let i = 0; i < use.length; i++) {
      const t: DiarTurn = use[i];
      const a: number = Math.max(0, Math.round(t.start));
      const b: number = Math.min(pcm.length, Math.round(t.end));
      const tmp: string = SegmentStore.writeTempWav(ctx,
        `${job.id}_t${i}`.replace(/[^0-9A-Za-z_]/g, '_'), pcm.slice(a, b));
      let txt: string = '';
      let rowModel: string = AsrRouter.modelLabel({ source: AsrRouter.current() } as AsrResult);
      try {
        const r: AsrResult = await AsrRouter.transcribe(ctx, tmp);
        if (r.ok) {
          txt = r.text;
          rowModel = AsrRouter.modelLabel(r);
        } else {
          log('diar_turn_asr_fail', `${job.id}:${i}:${r.err}`);
        }
      } catch (e) {
        log('diar_turn_asr_err', `${job.id}:${i}:${(e as BusinessError).message}`);
      }
      try {
        fileIo.unlinkSync(tmp);
      } catch (e) {
      }
      parts.push(txt);
      if (this.textLen(txt) === 0) {
        continue;
      }
      const tag: string = `S${t.speaker}`;
      const who: string = nameBySpk.get(t.speaker) ?? '';
      const score: number = scoreBySpk.get(t.speaker) ?? 0;
      const seg: AsrSegment = {
        start: t.start / SAMPLE_RATE_HZ,
        end: t.end / SAMPLE_RATE_HZ,
        text: txt,
        speaker: t.speaker,
      };
      segs.push(seg);
      whos.push(who);
      rows.push({
        id: `${job.id}#t${i + 1}`,
        day: job.day,
        startMs: job.startMs + Math.round(t.start * 1000 / SAMPLE_RATE_HZ),
        durMs: Math.round((t.end - t.start) * 1000 / SAMPLE_RATE_HZ),
        text: txt,
        speaker: t.speaker,
        spkName: who,
        spkScore: score,
        spkTag: tag,
        at: Date.now(),
        model: rowModel,
        segments: JSON.stringify([seg]),
        overlap: false,
        peakDb: job.peakDb !== undefined ? job.peakDb : 0,
      });
    }
    const nonEmpty: number = parts.filter((p: string) => this.textLen(p) > 0).length;
    const origN: number = this.textLen(res.text);
    const joinN: number = this.textLen(parts.join(''));
    if (nonEmpty < 2 || origN === 0 || joinN < origN * 0.6 || joinN > origN * 1.5) {
      log('diar_turn_reject', `${job.id}:${nonEmpty}:${origN}:${joinN}`);
      return false;
    }
    const joined: TranscriptRow[] = ShortLines.merge(rows);
    for (let i = 0; i < joined.length; i++) {
      if (this.textLen(joined[i].text) === 0) {
        continue;
      }
      log('diar_turn_row', `${joined[i].id}:${joined[i].spkTag}:${joined[i].spkName === '' ? '未知' : joined[i].spkName}:${joined[i].spkScore}:chars=${joined[i].text.length}`);
      if (persist) {
        SegmentStore.appendTranscript(ctx, joined[i]);
      }
    }
    if (persist) {
      this.pushCloudLines(job.startMs, segs, whos);
    }
    log('diar_turn_ok', `${job.id}:${use.length}:${joinN}/${origN}:${Date.now() - t0}ms`);
    return true;
  }

  /** #250 调试：`--ps localtest <case> [localtier 14|15] [locallang auto|zh|...]` 真机跑随包样音，验证本地模型真实出字与落盘契约。 */
  private async debugLocalAsr(ctx: common.UIAbilityContext): Promise<void> {
    const c: string = Runtime.localTest;
    if (c === 'prepom') {
      // #256c/#259 预建 OM/测试 WAV 目标文件占位（app 沙箱目录 shell 不能新建，只能覆盖已有 0666 文件）
      const d: string = `${ctx.filesDir}/svscale/om_T64`;
      const wd: string = `${ctx.filesDir}/svscale/wavs`;
      const dd: string = `${ctx.filesDir}/svscale/om_dyn`;
      try {
        fileIo.mkdirSync(d, true);
        fileIo.mkdirSync(wd, true);
        fileIo.mkdirSync(dd, true);
      } catch (e) {
      }
      let made: number = 0;
      for (let i = 0; i < 7; i++) {
        try {
          const f: fileIo.File = fileIo.openSync(`${d}/sv_chunk${i}.om`,
            fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE);
          fileIo.closeSync(f);
          made++;
        } catch (e) {
        }
        try {
          const f: fileIo.File = fileIo.openSync(`${dd}/sv_chunk${i}.om`,
            fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE);
          fileIo.closeSync(f);
          made++;
        } catch (e) {
        }
      }
      for (let i = 0; i < 8; i++) {
        try {
          const f: fileIo.File = fileIo.openSync(`${wd}/w${i}.wav`,
            fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE);
          fileIo.closeSync(f);
          made++;
        } catch (e) {
        }
      }
      try {
        const f: fileIo.File = fileIo.openSync(`${wd}/tokens.txt`,
          fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE);
        fileIo.closeSync(f);
        made++;
      } catch (e) {
      }
      log('prepom_ok', `${d}:${wd}:${made}`);
      return;
    }
    if (c === 'dyn1') {
      // #260 动态形状 OM 探针：先 prepom 占位并 hdc 覆盖 om_dyn/sv_chunk1.om
      const dynDir: string = `${ctx.filesDir}/svscale/om_dyn`;
      const dir128: string = `${ctx.filesDir}/om128`;
      const dir404: string = `${ctx.filesDir}/om`;
      log('dyn1_start', `${dynDir}|${dir128}|${dir404}`);
      let res: string = '';
      try {
        res = await cannDyn1(dynDir, dir128, dir404, 'nocompat');
      } catch (e) {
        res = 'EX ' + (e as Error).message;
      }
      log('dyn1_result', res);
      try {
        const sp: string = `${ctx.filesDir}/dyn_result.txt`;
        const sf: fileIo.File = fileIo.openSync(sp, fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE);
        fileIo.truncateSync(sf.fd, 0);
        fileIo.writeSync(sf.fd, res);
        fileIo.closeSync(sf);
      } catch (e2) {
      }
      return;
    }
    if (c === 'align64') {
      // #259 短帧模型真实短句对齐探针（先 prepom + hdc 覆盖 OM/WAV/tokens，再跑）
      const wavDir: string = `${ctx.filesDir}/svscale/wavs`;
      const dir404: string = `${ctx.filesDir}/om`;
      const dir64: string = `${ctx.filesDir}/svscale/om_T64`;
      log('align_start', `${wavDir}|${dir404}|${dir64}`);
      let res: string = '';
      try {
        res = await cannRealAlign(wavDir, dir404, dir64, 'nocompat,par');
      } catch (e) {
        res = 'EX ' + (e as Error).message;
      }
      const lines: string[] = res.split('\n');
      for (let i = 0; i < lines.length; i++) {
        if (lines[i] !== '') {
          log('align_result', lines[i]);
        }
      }
      try {
        const sp: string = `${ctx.filesDir}/align_result.txt`;
        const sf: fileIo.File = fileIo.openSync(sp, fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE);
        fileIo.truncateSync(sf.fd, 0);
        fileIo.writeSync(sf.fd, res);
        fileIo.closeSync(sf);
      } catch (e2) {
      }
      return;
    }
    if (c === 'bucket') {
      // #259 生产桶路由自测：先起 worker 等 404 就绪 + 后台 T128 加载完成，再转写一段真实短句 w0.wav（valid=68）。
      const p: string = `${ctx.filesDir}/svscale/wavs/w0.wav`;
      let outLine: string = '';
      try {
        await LocalAsr.ensure(ctx, 15, 'auto');
        await new Promise<void>((resolve: () => void) => {
          setTimeout(() => {
            resolve();
          }, 15000);
        });
        const r: AsrResult = await LocalAsr.transcribe(ctx, p, { tier: 15, language: 'auto' });
        outLine = `ok=${r.ok} ms=${r.elapsedMs} text=${r.text} err=${r.err}`;
      } catch (e) {
        outLine = 'EX ' + (e as Error).message;
      }
      log('bucket_result', outLine);
      try {
        const sp: string = `${ctx.filesDir}/bucket_result.txt`;
        const sf: fileIo.File = fileIo.openSync(sp, fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE);
        fileIo.truncateSync(sf.fd, 0);
        fileIo.writeSync(sf.fd, outLine);
        fileIo.closeSync(sf);
      } catch (e2) {
      }
      return;
    }
    if (c === 'scale64' || c === 'scale128') {
      // #256c 帧数缩放探针：真机跑短帧 OM 链，逐段计时（不影响生产链路）
      const dir: string = c === 'scale64' ? `${ctx.filesDir}/svscale/om_T64` : `${ctx.filesDir}/svscale/om_T128`;
      log('scale_start', dir);
      let res: string = '';
      try {
        res = await cannScale(dir, 'nocompat,par');
      } catch (e) {
        res = 'EX ' + (e as Error).message;
      }
      log('scale_result', res);
      try {
        const sp: string = `${ctx.filesDir}/scale_result_${c}.txt`;
        const sf: fileIo.File = fileIo.openSync(sp, fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE);
        fileIo.truncateSync(sf.fd, 0);
        fileIo.writeSync(sf.fd, res);
        fileIo.closeSync(sf);
      } catch (e2) {
      }
      return;
    }
    if (c === 'e2e_seed' || c === 'e2e_check') {
      await this.debugE2eLocal(ctx, c);
      return;
    }
    if (c === 'silence15') {
      await this.debugSilence15(ctx);
      return;
    }
    let rawName: string = 'b5-a1.wav';
    if (c === 'solo_clean' || c === 'dialogue' || c === 'noisy' || c === 'b5-a1' || c === 'selftest_zh' ||
      c === 'b5-a2' || c === 'b5-a3' || c === 'test' || c === 'npulong' ||
      c === 'zh' || c === 'en' || c === 'ja' || c === 'ko' || c === 'yue') {
      rawName = `${c}.wav`;
    } else if (c === 'pipe') {
      rawName = 'b5-a1.wav';
    }
    const tier: number = Runtime.localTier > 0 ? Runtime.localTier : Runtime.tier;
    const lang: string = Runtime.localLang !== '' ? Runtime.localLang : AppFlags.localLang;
    const path: string = `${ctx.cacheDir}/local_test_${c}_${Date.now()}.wav`;
    const out: LocalTestResult = {
      caseName: c, raw: rawName, tier: tier, language: lang, ok: false, elapsedMs: 0, durMs: 0,
      textLen: 0, text: '', err: '', pipe: c === 'pipe', pipeRows: 0, pipeModel: '', pipeText: '',
      e2ePending: -1, e2eRows: 0, e2eModels: '', e2eText: '', ts: Date.now(),
    };
    try {
      const bytes: Uint8Array = ctx.resourceManager.getRawFileContentSync(rawName);
      const raw: ArrayBuffer = bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength);
      const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE);
      fileIo.writeSync(f.fd, raw);
      fileIo.closeSync(f);
      const opts: LocalAsrOptions = { tier: tier, language: lang };
      const res: AsrResult = await LocalAsr.transcribe(ctx, path, opts);
      out.ok = res.ok;
      out.elapsedMs = res.elapsedMs;
      out.durMs = res.durationMs;
      out.text = res.text;
      out.textLen = res.text.length;
      out.err = res.err;
      if (c === 'pipe') {
        const day: string = '2000-01-01';
        const trPath: string = `${ctx.filesDir}/transcripts/${day}.jsonl`;
        try {
          if (fileIo.accessSync(trPath)) {
            fileIo.unlinkSync(trPath);
          }
        } catch (e0) {
        }
        const job: PendingJob = {
          id: `local_pipe_${Date.now()}`, path: path, day: day, startMs: Date.UTC(2000, 0, 1),
          attempts: 0, spkName: '', spkScore: 0, overlap: false, peakDb: 0,
        };
        await this.writeSegmentResult(ctx, job, res, true);
        const rows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, day);
        out.pipeRows = rows.length;
        if (rows.length > 0) {
          out.pipeModel = rows[0].model;
          out.pipeText = rows[0].text;
        }
        try {
          if (fileIo.accessSync(trPath)) {
            fileIo.unlinkSync(trPath);
          }
        } catch (e1) {
        }
        // 再读一次让缓存看到文件已删，清掉测试日用缓存。
        SegmentStore.loadTranscripts(ctx, day);
      }
    } catch (e) {
      out.err = (e as Error).message;
    }
    try {
      if (fileIo.accessSync(path)) {
        fileIo.unlinkSync(path);
      }
    } catch (e2) {
    }
    out.ts = Date.now();
    try {
      const outPath: string = `${ctx.filesDir}/local_test_result.json`;
      const of: fileIo.File = fileIo.openSync(outPath, fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE);
      fileIo.truncateSync(of.fd, 0);
      fileIo.writeSync(of.fd, JSON.stringify(out));
      fileIo.closeSync(of);
    } catch (e3) {
      log('local_test_write_err', (e3 as Error).message);
    }
    log('local_test_done', `${c}:tier=${tier}:lang=${lang}:ok=${out.ok ? 1 : 0}:${out.elapsedMs}ms:${out.textLen}chars:pipe=${out.pipeRows}`);
  }

  /** #250 真机队列端到端：e2e_seed 写入测试日两段（真实语音+2s静音）到 pending 并触发真实 pumpUploads；e2e_check 读回落盘并清理测试日文件。 */
  private async debugE2eLocal(ctx: common.UIAbilityContext, mode: string): Promise<void> {
    const out: LocalTestResult = {
      caseName: mode, raw: 'b5-a1.wav', tier: Runtime.tier, language: AppFlags.localLang, ok: false,
      elapsedMs: 0, durMs: 0, textLen: 0, text: '', err: '', pipe: true, pipeRows: 0, pipeModel: '', pipeText: '',
      e2ePending: -1, e2eRows: 0, e2eModels: '', e2eText: '', ts: Date.now(),
    };
    const day: string = '2000-01-01';
    const trPath: string = `${ctx.filesDir}/transcripts/${day}.jsonl`;
    const speechPath: string = `${ctx.filesDir}/e2e_speech.wav`;
    const silencePath: string = `${ctx.filesDir}/e2e_silence.wav`;
    try {
      if (mode === 'e2e_seed') {
        const existing: PendingJob[] = SegmentStore.loadPending(ctx);
        if (existing.length > 0) {
          out.err = `pending_not_empty:${existing.length}`;
        } else {
          // 清理上一次测试日残留
          try {
            if (fileIo.accessSync(trPath)) {
              fileIo.unlinkSync(trPath);
            }
          } catch (e0) {
          }
          const bytes: Uint8Array = ctx.resourceManager.getRawFileContentSync('b5-a1.wav');
          const raw: ArrayBuffer = bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength);
          const sf: fileIo.File = fileIo.openSync(speechPath, fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE);
          fileIo.truncateSync(sf.fd, 0);
          fileIo.writeSync(sf.fd, raw);
          fileIo.closeSync(sf);
          // 2s 16k mono PCM16 静音 WAV
          const dataLen: number = 64000;
          const sbuf: ArrayBuffer = new ArrayBuffer(44 + dataLen);
          const dv: DataView = new DataView(sbuf);
          putAscii(dv, 0, 'RIFF');
          dv.setUint32(4, 36 + dataLen, true);
          putAscii(dv, 8, 'WAVE');
          putAscii(dv, 12, 'fmt ');
          dv.setUint32(16, 16, true);
          dv.setUint16(20, 1, true);
          dv.setUint16(22, 1, true);
          dv.setUint32(24, 16000, true);
          dv.setUint32(28, 32000, true);
          dv.setUint16(32, 2, true);
          dv.setUint16(34, 16, true);
          putAscii(dv, 36, 'data');
          dv.setUint32(40, dataLen, true);
          const lf: fileIo.File = fileIo.openSync(silencePath, fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE);
          fileIo.truncateSync(lf.fd, 0);
          fileIo.writeSync(lf.fd, sbuf);
          fileIo.closeSync(lf);
          const jobs: PendingJob[] = [
            {
              id: 'e2e_local_speech', path: speechPath, day: day, startMs: 946684800000, attempts: 0,
              spkName: '', spkScore: 0, overlap: false, peakDb: -20,
            },
            {
              id: 'e2e_local_silence', path: silencePath, day: day, startMs: 946684820000, attempts: 0,
              spkName: '', spkScore: 0, overlap: false, peakDb: -90,
            },
          ];
          SegmentStore.savePending(ctx, jobs);
          this.pending = jobs;
          this.pendingCount = jobs.length;
          Runtime.asrForceRunOnce = true;
          Settings.saveAsrNextFlush(ctx, 0);
          this.pumpUploads();
          out.ok = true;
          out.e2ePending = jobs.length;
          out.e2eText = 'seeded';
          log('e2e_seed', `pending=${jobs.length}:src=${AppFlags.asrSource}:tier=${Runtime.tier}`);
        }
      } else {
        const pending: PendingJob[] = SegmentStore.loadPending(ctx);
        out.e2ePending = pending.length;
        const rows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, day);
        out.e2eRows = rows.length;
        const models: string[] = [];
        const texts: string[] = [];
        for (let i = 0; i < rows.length; i++) {
          models.push(rows[i].model);
          texts.push(rows[i].text);
        }
        out.e2eModels = models.join(',');
        out.e2eText = texts.join('|');
        out.pipeRows = rows.length;
        out.pipeModel = models.length > 0 ? models[0] : '';
        out.pipeText = out.e2eText;
        out.textLen = out.e2eText.length;
        out.ok = pending.length === 0 && rows.length >= 1;
        log('e2e_check', `pending=${pending.length}:rows=${rows.length}:models=${out.e2eModels}`);
        if (pending.length === 0) {
          // 清理测试日所有临时文件，避免污染正式数据。
          try {
            if (fileIo.accessSync(trPath)) {
              fileIo.unlinkSync(trPath);
            }
          } catch (e1) {
          }
          try {
            if (fileIo.accessSync(speechPath)) {
              fileIo.unlinkSync(speechPath);
            }
          } catch (e2) {
          }
          try {
            if (fileIo.accessSync(silencePath)) {
              fileIo.unlinkSync(silencePath);
            }
          } catch (e3) {
          }
          SegmentStore.loadTranscripts(ctx, day);
        }
      }
    } catch (e) {
      out.err = (e as Error).message;
    }
    out.ts = Date.now();
    try {
      const outPath: string = `${ctx.filesDir}/local_test_result.json`;
      const of: fileIo.File = fileIo.openSync(outPath, fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE);
      fileIo.truncateSync(of.fd, 0);
      fileIo.writeSync(of.fd, JSON.stringify(out));
      fileIo.closeSync(of);
    } catch (e4) {
      log('local_test_write_err', (e4 as Error).message);
    }
    log('e2e_done', `${mode}:ok=${out.ok ? 1 : 0}:pending=${out.e2ePending}:rows=${out.e2eRows}:err=${out.err}`);
  }

  /** #250 空结果链路：SenseVoice 识别 2s 纯静音应为 ok+空文本，writeSegmentResult 必须跳过不落空行。 */
  private async debugSilence15(ctx: common.UIAbilityContext): Promise<void> {
    const out: LocalTestResult = {
      caseName: 'silence15', raw: 'silence.wav', tier: 15, language: 'auto', ok: false,
      elapsedMs: 0, durMs: 0, textLen: 0, text: '', err: '', pipe: false, pipeRows: 0, pipeModel: '', pipeText: '',
      e2ePending: -1, e2eRows: 0, e2eModels: '', e2eText: '', ts: Date.now(),
    };
    const day: string = '2000-01-01';
    const trPath: string = `${ctx.filesDir}/transcripts/${day}.jsonl`;
    const path: string = `${ctx.cacheDir}/local_test_silence15_${Date.now()}.wav`;
    try {
      try {
        if (fileIo.accessSync(trPath)) {
          fileIo.unlinkSync(trPath);
        }
      } catch (e0) {
      }
      SegmentStore.loadTranscripts(ctx, day);
      // 真实静音探针：20ms / 100ms / 500ms / 2s，找模型真实返回“成功+0 段”的输入。
      const probes: number[] = [320, 1600, 8000, 32000];
      let emptyRes: AsrResult | null = null;
      for (let i = 0; i < probes.length; i++) {
        writeSilenceWavFile(path, probes[i] * 2);
        const r: AsrResult = await LocalAsr.transcribe(ctx, path, { tier: 15, language: 'auto' });
        log('silence15_probe', `${i}:${Math.round(probes[i] / 16)}ms:ok=${r.ok ? 1 : 0}:segs=${r.segments.length}:chars=${r.text.length}:err=${r.err}`);
        out.elapsedMs += r.elapsedMs;
        out.durMs = Math.round(probes[i] * 1000 / 16000);
        if (emptyRes === null && r.ok && r.segments.length === 0) {
          emptyRes = r;
        }
      }
      let target: AsrResult;
      if (emptyRes !== null) {
        target = emptyRes;
        out.e2eText = 'real_empty';
      } else {
        // 模型对纯静音仍可能吐幻听字（见 probe 日志）；这里合成空结果单独验证落盘契约。
        target = {
          ok: true, text: '', segments: [], durationMs: 100, httpCode: 0, err: '', elapsedMs: 0, source: 'local',
        };
        out.e2eText = 'synthetic_empty';
      }
      out.text = target.text;
      out.textLen = target.text.length;
      const job: PendingJob = {
        id: 'e2e_empty_sv', path: path, day: day, startMs: 946684840000, attempts: 0,
        spkName: '', spkScore: 0, overlap: false, peakDb: -90,
      };
      await this.writeSegmentResult(ctx, job, target, true);
      const rows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, day);
      out.e2eRows = rows.length;
      out.ok = target.ok && target.segments.length === 0 && rows.length === 0;
    } catch (e) {
      out.err = (e as Error).message;
    }
    try {
      if (fileIo.accessSync(path)) {
        fileIo.unlinkSync(path);
      }
    } catch (e2) {
    }
    try {
      if (fileIo.accessSync(trPath)) {
        fileIo.unlinkSync(trPath);
      }
    } catch (e3) {
    }
    SegmentStore.loadTranscripts(ctx, day);
    out.ts = Date.now();
    try {
      const outPath: string = `${ctx.filesDir}/local_test_result.json`;
      const of: fileIo.File = fileIo.openSync(outPath, fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE);
      fileIo.truncateSync(of.fd, 0);
      fileIo.writeSync(of.fd, JSON.stringify(out));
      fileIo.closeSync(of);
    } catch (e4) {
      log('local_test_write_err', (e4 as Error).message);
    }
    log('local_test_done', `silence15:ok=${out.ok ? 1 : 0}:rows=${out.e2eRows}:err=${out.err}`);
  }

  /** 调试：--ps diarfile <绝对路径> 用真实云端结果跑一遍归属，只打日志不落盘。 */
  private async debugDiarFile(ctx: common.UIAbilityContext): Promise<void> {
    const path: string = Runtime.diarFile;
    if (path === '' || !fileIo.accessSync(path)) {
      log('diar_file_missing', path);
      return;
    }
    AsrRouter.ready(ctx);
    Voiceprint.load(ctx);
    const res: AsrResult = await AsrRouter.transcribe(ctx, path);
    log('diar_file_asr', `${res.ok ? 1 : 0}:${res.segments.length}:${res.err}`);
    if (!res.ok) {
      return;
    }
    const job: PendingJob = {
      id: `debug_${Date.now()}`, path: path, day: Voiceprint.today(), startMs: Date.now(),
      attempts: 0, spkName: '', spkScore: 0,
    };
    await this.writeSegmentResult(ctx, job, res, false);
  }

  private pushCloudLines(baseMs: number, segs: AsrSegment[], whos: string[]): void {
    for (let i = 0; i < segs.length; i++) {
      const s: AsrSegment = segs[i];
      const line: CloudLine = new CloudLine();
      line.key = `${baseMs}_${i}`;
      line.time = fmtClock(baseMs + Math.round(s.start * 1000));
      line.text = s.text;
      line.spk = s.speaker;
      line.who = i < whos.length ? whos[i] : (whos.length > 0 ? whos[whos.length - 1] : '');
      this.cloudLines.push(line);
    }
    if (segs.length > 0) {
      const tail: AsrSegment = segs[segs.length - 1];
      const at: number = baseMs + Math.round(tail.end * 1000);
      if (at > this.lastVoiceMs && at <= Date.now()) {
        this.lastVoiceMs = at;
      }
    }
    this.lastText = segs.length > 0 ? segs[segs.length - 1].text : this.lastText;
    if (segs.length > 0 && this.lastVoiceMs > 0) {
      // 同样用段开始时间，不用"最近一次人声结束时间"（后者会把后到的早段排到前面）
      this.pushRecent(segs[segs.length - 1].text,
        baseMs + Math.round(segs[segs.length - 1].start * 1000));
    }
  }

  private previewPush(): void {
    const ctx = getContext() as common.UIAbilityContext;
    if (!Digest.load(ctx) || !Nutstore.load(ctx)) {
      this.pushStatus = '整理或坚果云未配置';
      return;
    }
    const day: string = MemoryStore.today();
    const rows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, day);
    if (rows.length === 0) {
      this.pushStatus = '今天还没有转写内容';
      return;
    }
    const dg = MemoryStore.loadDay(ctx, day);
    const todos: TodoItem[] = MemoryStore.listTodos(ctx, false);
    const msg: string =
      `日期：${day}\n` +
      `原文：${rows.length} 行\n` +
      `整理快照：${dg.events.length} 个事件 / ${dg.items.length} 条提取\n` +
      `未完成待办：${todos.length} 条\n\n` +
      `点「推送」会先重新整理（约 20-60 秒），再覆盖坚果云当天的 daily 和 transcript。`;
    promptAction.showDialog({
      title: '推送前预览',
      message: msg,
      buttons: [
        { text: '取消', color: '#666666' },
        { text: '推送', color: '#2e7d32' },
      ],
    }).then((r: promptAction.ShowDialogSuccessResponse) => {
      if (r.index === 1) {
        this.digestAndPush();
      }
    });
  }

  private async digestAndPush(): Promise<void> {
    const ctx = getContext() as common.UIAbilityContext;
    log('push_daily_enter', 1);
    if (!Digest.load(ctx) || !Nutstore.load(ctx)) {
      this.pushStatus = '整理或坚果云未配置';
      return;
    }
    const day: string = MemoryStore.today();
    const rows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, day);
    log('push_daily_rows', `${day}:${rows.length}`);
    if (rows.length === 0) {
      this.pushStatus = '今天还没有转写内容';
      return;
    }
    this.pushStatus = `整理并推送中：${rows.length} 段…`;
    // 手动推送属于 force 语义：整理当天全部原话，不受自动整理的 gap/maxWait 限制。
    const r: PushResult = await PushDaily.run(ctx, day, true, undefined, true);
    this.pushStatus = r.ok
      ? `推送完成：${r.record.events} 事件 / ${r.record.items} 项 · daily ${r.record.dailyCode} · transcript ${r.record.transcriptCode}`
      : `推送失败：${r.err}`;
    this.refreshToday();
  }

  /** 停止录音后的自动收尾：只整理、只备份，不自动外推，避免用户不知情覆盖云端。 */
  private async autoAfterStop(): Promise<void> {
    if (this.autoBusy) {
      return;
    }
    this.autoBusy = true;
    const ctx = getContext() as common.UIAbilityContext;
    const day: string = MemoryStore.today();
    try {
      if (AppFlags.autoDigest) {
        const rows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, day);
        if (rows.length > 0) {
          // #246 自动整理按 gap/maxWait 筛选已说稳的原话；未说稳就等下一次自动入口，不整段打断。
          const readyIds: string[] = MemoryStore.autoReadyIds(ctx, day, Date.now());
          if (readyIds.length === 0) {
            this.status = `还有内容没说稳，已保留 ${rows.length} 行原话等待下次自动整理`;
            log('auto_digest_skip', `not_settled:${rows.length}`);
          } else {
            this.status = `自动整理中…（${readyIds.length}/${rows.length} 行）`;
            const r = await MemoryStore.runDigest(ctx, day, readyIds);
            this.status = `自动整理完成：${r.events.length} 事件 / ${r.items.length} 项`;
            this.refreshToday();
            SkillEngine.runAfterDigest(ctx, false).catch((e: Error) => {
              log('skill_after_digest_error', e.message);
            });
            log('auto_digest', `${r.events.length}:${r.items.length}`);
          }
        }
      }
      // 备份不再挂在停录上：改成每天到点备份一次（设置里可改时间、保留 7 份滚动），
      // 否则一天停录几次就滚掉几份，"保留 7 份"根本不是 7 天。
    } catch (e) {
      log('auto_after_stop_error', `${e}`);
    }
    this.autoBusy = false;
  }

  private async backupNow(): Promise<void> {
    const ctx = getContext() as common.UIAbilityContext;
    this.backupStatus = '备份中…';
    const r: BackupResult = await Backup.run(ctx);
    this.backupStatus = !r.ok
      ? `备份失败：${r.err}`
      : (r.unchanged ? '数据跟上次备份一样，没有变化'
        : `备份完成：${(r.bytes / 1024).toFixed(0)}KB · ${r.files} 文件 · 已上传坚果云`);
    log('backup_result', `${r.ok ? 1 : 0}:${r.bytes}:${r.code}`);
  }

  private async ensureMic(): Promise<boolean> {
    const permissions: Permissions[] = ['ohos.permission.MICROPHONE'];
    let ok: boolean = await allAllowed(permissions);
    if (!ok) {
      ok = await requestPermissions(permissions);
    }
    log('mic_perm', ok ? 'granted' : 'denied');
    return ok;
  }

  /** 长时任务应带模式：只有“记录全天位置”已开且已有定位权限时才附带 location。 */
  private desiredLongTaskModes(): string[] {
    const wantLoc: boolean = AppFlags.locationOn && LocationStore.hasPermission();
    return wantLoc ? ['audioRecording', 'location'] : ['audioRecording'];
  }

  private resetLongTaskState(): void {
    this.longTaskOn = false;
    this.longTaskModes = '';
  }

  private async startLongTask(): Promise<void> {
    try {
      const ctx = getContext() as common.UIAbilityContext;
      const info: wantAgent.WantAgentInfo = {
        wants: [{ bundleName: ctx.abilityInfo.bundleName, abilityName: ctx.abilityInfo.name }],
        actionType: wantAgent.OperationType.START_ABILITY,
        requestCode: 1007,
        actionFlags: [wantAgent.WantAgentFlags.UPDATE_PRESENT_FLAG],
      };
      const agent: WantAgent = await wantAgent.getWantAgent(info);
      const modes: string[] = this.desiredLongTaskModes();
      let applied: string[] = modes;
      let started: boolean = false;
      try {
        await backgroundTaskManager.startBackgroundRunning(ctx, modes, agent);
        started = true;
        log('bg_modes', modes.join(','));
      } catch (e) {
        const err = e as BusinessError;
        log('bg_start_error', `${err.code}:${err.message}`);
        // 位置长时任务失败时退回纯录音保活，不能因为定位拖掉录音。
        if (modes.length > 1) {
          try {
            await backgroundTaskManager.startBackgroundRunning(ctx, ['audioRecording'], agent);
            applied = ['audioRecording'];
            started = true;
            log('bg_modes', 'audioRecording');
          } catch (e2) {
            const err2 = e2 as BusinessError;
            log('bg_start_error', `${err2.code}:${err2.message}`);
          }
        }
      }
      if (started) {
        this.longTaskOn = true;
        this.longTaskModes = applied.join(',');
        log('bg_start', 'ok');
      } else {
        this.resetLongTaskState();
      }
    } catch (e) {
      const err = e as BusinessError;
      log('bg_start_error', `${err.code}:${err.message}`);
      this.resetLongTaskState();
    }
  }

  private async requestLongTask(): Promise<void> {
    if (this.longTaskOn || this.longTaskBusy) {
      return;
    }
    this.longTaskBusy = true;
    try {
      await this.startLongTask();
    } finally {
      this.longTaskBusy = false;
    }
  }

  /**
   * 已在运行的长时任务按最新位置设置热更新模式：
   * updateBackgroundRunning 原地更新（不打断录音）；系统不支持/失败时再停掉重建，
   * 重建仍失败则看门狗下一轮继续重试。这样“先开录音、后开全天位置”也能在锁屏后继续拿到定位。
   */
  private async syncLongTaskModes(): Promise<void> {
    if (!this.longTaskOn || this.longTaskBusy) {
      return;
    }
    const want: string[] = this.desiredLongTaskModes();
    const wantKey: string = want.join(',');
    if (wantKey === this.longTaskModes) {
      return;
    }
    this.longTaskBusy = true;
    try {
      const ctx = getContext() as common.UIAbilityContext;
      try {
        await backgroundTaskManager.updateBackgroundRunning(ctx, want);
        this.longTaskModes = wantKey;
        log('bg_update', 'ok');
        log('bg_modes', wantKey);
        return;
      } catch (e) {
        const err = e as BusinessError;
        log('bg_update_error', `${err.code}:${err.message}`);
      }
      try {
        await backgroundTaskManager.stopBackgroundRunning(ctx);
      } catch (e2) {
        const err2 = e2 as BusinessError;
        log('bg_stop_error', `${err2.code}:${err2.message}`);
      }
      this.resetLongTaskState();
      log('bg_mode_rebuild', wantKey);
      await this.startLongTask();
    } finally {
      this.longTaskBusy = false;
    }
  }

  private onLocationSeq(): void {
    this.syncLongTaskModes().catch((e: Error) => {
      log('bg_sync_error', e.message);
    });
  }

  private async stopLongTask(): Promise<void> {
    if (!this.longTaskOn) {
      return;
    }
    try {
      const ctx = getContext() as common.UIAbilityContext;
      await backgroundTaskManager.stopBackgroundRunning(ctx);
      log('bg_stop', 'ok');
    } catch (e) {
      const err = e as BusinessError;
      log('bg_stop_error', `${err.code}:${err.message}`);
    }
    this.resetLongTaskState();
  }

  /**
   * 常驻采集：一次授权后保持一路 16k PCM 的 AudioCapturer 会话，
   * 夜间只把 sink 切给 SleepTracker，不再在锁屏后新建麦克风。
   */
  /**
   * 常驻采集是麦克风的唯一 owner：普通录音和夜间监测都是挂在它上面的消费者。
   * 单飞（in-flight Promise）+ 以 capturer 真实状态为准，避免两条启动路径并发
   * init/start 同一个 capturer 触发 6800301 illegal state，也不能因为一半失败
   * 就把已经在跑的采集标记成未运行。
   */
  private async startKeeper(): Promise<void> {
    if (Quiet.active(Date.now()) !== null) {
      // 停录时段内常驻采集也不该起来：否则“不录音”只停了一半，麦克风仍在占着。
      log('quiet_keeper_skip', 1);
      return;
    }
    if (this.sleeping || !this.autoSleepOn) {
      return;
    }
    if (this.keeperRecorder.isRunning()) {
      if (!this.keeperOn) {
        this.keeperOn = true;
        log('sleep_keeper_recover', 1);
        this.autoLog('keeper_recover', 1);
      }
      return;
    }
    const inflight: Promise<void> | undefined = this.keeperStarting;
    if (inflight !== undefined) {
      await inflight;
      return;
    }
    this.keeperStarting = this.openKeeper();
    try {
      await this.keeperStarting;
    } finally {
      this.keeperStarting = undefined;
    }
  }

  private async openKeeper(): Promise<void> {
    const ctx = getContext() as common.UIAbilityContext;
    const granted: boolean = await this.ensureMic();
    if (!granted) {
      log('sleep_keeper_denied', 1);
      return;
    }
    await this.requestLongTask();
    try {
      if (!this.keeperRecorder.isRunning()) {
        await this.keeperRecorder.init();
        await this.keeperRecorder.start();
      }
      this.keeperOn = true;
      log('sleep_keeper_start', 1);
      this.autoLog('keeper_start', 1);
      LocationTracker.start(ctx).catch((e: Error) => {
        log('location_keeper_start_error', e.message);
      });
    } catch (e) {
      if (this.keeperRecorder.isRunning()) {
        // 另一条路径已经把它拉起来了：以现实为准，不当失败处理。
        this.keeperOn = true;
        log('sleep_keeper_recover', `${e}`);
        this.autoLog('keeper_recover', `${e}`);
        return;
      }
      log('sleep_keeper_error', `${e}`);
      this.autoLog('keeper_error', `${e}`);
      this.keeperOn = false;
      await this.stopLongTask();
    }
  }

  private async stopKeeper(): Promise<void> {
    if (!this.keeperOn) {
      return;
    }
    // 普通录音或睡眠检测还在用这一路采集时不能拔掉，否则它们会一起断。
    if (this.recording || this.sleeping) {
      log('sleep_keeper_busy', `${this.recording ? 1 : 0}:${this.sleeping ? 1 : 0}`);
      return;
    }
    this.keeperOn = false;
    try {
      await this.keeperRecorder.release();
    } catch (e) {
      log('sleep_keeper_stop_error', `${e}`);
    }
    log('sleep_keeper_stop', 1);
    this.autoLog('keeper_stop', 1);
    if (!this.recording && !this.sleeping) {
      LocationTracker.stop();
    }
  }

  /** 交付自检：把内置中文样音按 20ms 节奏灌进 handlePcm，走与麦克风完全相同的分段/落盘/上传链路。 */
  private runPipeTest(): void {
    try {
      const ctx = getContext() as common.UIAbilityContext;
      const buf: Uint8Array = ctx.resourceManager.getRawFileContentSync('selftest_zh.wav');
      let off: number = -1;
      let len: number = 0;
      for (let i = 0; i + 8 < buf.length; i++) {
        if (buf[i] === 100 && buf[i + 1] === 97 && buf[i + 2] === 116 && buf[i + 3] === 97) {
          len = buf[i + 4] | (buf[i + 5] << 8) | (buf[i + 6] << 16) | (buf[i + 7] << 24);
          off = i + 8;
          break;
        }
      }
      if (off < 0 || len <= 0) {
        log('pipetest_bad_wav', len);
        return;
      }
      const n: number = Math.floor(len / 2);
      const f: Float32Array = new Float32Array(n);
      for (let i = 0; i < n; i++) {
        let v: number = buf[off + i * 2] | (buf[off + i * 2 + 1] << 8);
        if (v > 32767) {
          v -= 65536;
        }
        f[i] = v / 32768;
      }
      log('pipetest_start', n);
      let pos: number = 0;
      let seq: number = 0;
      const chunk: number = 1024;
      const timer: number = setInterval(() => {
        if (!this.recording) {
          clearInterval(timer);
          return;
        }
        if (pos >= n) {
          clearInterval(timer);
          log('pipetest_feed_end', seq);
          setTimeout(() => {
            log('pipetest_segments', this.segments.length);
          }, 9000);
          return;
        }
        const end: number = Math.min(pos + chunk, n);
        const part: Float32Array = f.slice(pos, end);
        pos = end;
        seq++;
        this.handlePcm(part, seq);
      }, 20);
    } catch (e) {
      log('pipetest_error', `${e}`);
    }
  }

  async startRecording(userInitiated: boolean = false): Promise<void> {
    if (this.recording) {
      return;
    }
    // 手动暂停（卡片「暂停」）期间只有用户亲手点开始才算恢复，自动路径（到点恢复、预约专题、
    // 启动即录）一律不拉起来——否则暂停刚记住，其他自动逻辑下一轮又把录音打开。
    if (Pause.active()) {
      if (!userInitiated) {
        log('pause_auto_skip_start', Pause.until());
        return;
      }
      Pause.clear(getContext() as common.UIAbilityContext);
      this.syncPauseUi();
      log('pause_manual_resume', 1);
      this.autoLog('pause_manual_resume', 1);
    }
    const quietNow: QuietWindow | null = Quiet.active(Date.now());
    if (quietNow !== null) {
      // 停录时段内：**只有用户亲手点开始**才算「现在恢复」（同原版），只跳过本段，
      // 本段结束后照旧停录。自动路径（启动即录 / 到点恢复 / 自测）一律不启动，
      // 否则「停录」刚把录音停掉，启动即录又把录音拉起来，还会互相把 override 洗掉。
      if (!userInitiated) {
        log('quiet_auto_skip_start', `${quietNow.rule.id}:${quietNow.endsAt}`);
        return;
      }
      Quiet.skipCurrent(getContext() as common.UIAbilityContext, Date.now());
      this.quietKey = '';
      this.quietText = '';
      this.quietEndsAt = 0;
      // 用户亲手"现在恢复"= 本段不再需要到点提醒，撤掉免得刚录上又弹一条
      QuietResume.clear(getContext() as common.UIAbilityContext);
      log('quiet_manual_resume', `${quietNow.rule.id}:${quietNow.endsAt}`);
      this.autoLog('quiet_manual_resume', `${quietNow.rule.id}:${quietNow.endsAt}`);
    }
    if (this.sleeping) {
      // 不能再让“开始录音”只弹一句提示：夜间监测占用同一路麦克风时，
      // 用户点开始必须能结束夜间监测、回到普通录音。保存已录的睡眠段，不丢数据。
      await this.stopSleep(false, '切换到普通录音');
    }
    if (!this.ready) {
      this.status = '模型未就绪，请稍后';
      return;
    }
    const granted: boolean = await this.ensureMic();
    if (!granted) {
      this.status = '麦克风权限被拒绝';
      return;
    }
    try {
      const ctx = getContext() as common.UIAbilityContext;
      // 原版只有一路常驻麦克风：普通录音和夜间监测是同一批 PCM 的两个消费者。
      // 顺序固定为“先起唯一 owner（常驻采集），再让录音挂上去”，避免两条启动路径
      // 各自 new Recorder 抢同一支麦克风，抢输的一路报 illegal state 后整夜不可切换。
      if (this.autoSleepOn) {
        await this.startKeeper();
      }
      this.stoppedSeen = false;
      this.segments = [];
      this.cloudLines = [];
      this.lastText = '';
      this.sessionMsg = '';
      SessionStore.fullAudio = Runtime.fullAudio;
      this.store.open(ctx, this.tier, Runtime.numThreads);
      const sharedRecorder: boolean = this.keeperRecorder.isRunning();
      if (sharedRecorder) {
        this.recorder = this.keeperRecorder;
        this.recordingShared = true;
      } else {
        this.keeperOn = false;
        this.recorder = new Recorder();
        this.recordingShared = false;
        await this.recorder.init();
        if (this.autoSleepOn) {
          // 常驻采集没起来时仍然让普通录音可用，但要如实告知：本轮的录音挂在私有
          // 采集上，夜间自动切换不可能成功（同一支麦克风已被占用），不要静默。
          log('record_keeper_unavailable', 1);
          this.autoLog('record_keeper_unavailable', 1);
          this.autoState = '夜间自动切换不可用：常驻采集未就绪（本轮录音独立采集）';
        }
      }
      const sink: PcmSink = new PageSink(this);
      this.currentSink = sink;
      if (this.recordingShared) {
        this.recorder.addSink(sink);
      } else {
        await this.recorder.start(sink);
      }
      await this.requestLongTask();
      this.startMs = Date.now();
      this.lastPcmAt = this.startMs;
      this.lastVoiceAt = this.startMs;
      this.vadSpeech = false;
      AppStorage.setOrCreate<boolean>('homeVadActive', false);
      AppStorage.setOrCreate<number>('homeMicLevel', 0);
      this.recording = true;
      TabNav.markRecording(true);
      this.status = '录音中…';
      LocationTracker.start(ctx).catch((e: Error) => {
        log('location_record_start_error', e.message);
      });
      this.autoState = this.autoSleepOn
        ? '普通录音中：熄屏静音 10 分钟后自动转入夜间监测' : '';
      if (Runtime.sleepSwitchTest) {
        // 夜间链自检：不等熄屏/时间窗，直接验证“录音在跑时能否用同一路 PCM 起睡眠”。
        setTimeout(() => {
          this.selfTestSleepSwitch();
        }, 8000);
      }
      this.mode = this.currentMode();
      this.writeState(ctx);
      this.startVitals(ctx);
      log('record_start', this.store.dir);
      this.autoLog('record_start', this.store.dir);
      log('record_capture_shared', this.recordingShared ? 1 : 0);
      // 桌面卡片立刻从「没在听」变「正在聆听」，别等下一轮 2 秒 tick
      this.publishWidget(true);
    } catch (e) {
      const err = e as BusinessError;
      this.status = `启动失败：${err.message}`;
      log('record_start_error', `${err.code}:${err.message}`);
      this.autoLog('record_start_error', `${err.code}:${err.message}`);
    }
  }

  /** 自动睡眠原版思路：时间窗 + 熄屏 + 充电/安静 10 分钟；20 分钟无操作确认，确认前用手机就取消。 */
  private inAutoWindow(minute: number): boolean {
    // 窗口只用于「允许自动进入 / 暂定期出窗撤销」，不结束已确认睡眠（见 NightWindow 与 #189）。
    // #190：自动档用最近两周作息学习出的 SleepWindow，手动档用设置值。
    const w: SleepWindow = NightAuto.currentWindow();
    if (NightWindow.contains(minute, w.startMinute, w.endMinute)) {
      return true;
    }
    // #241 对齐原版 SleepWindows：午睡时段（默认关，12:00–15:00）也允许自动进入。
    if (AppFlags.nightNap && NightWindow.contains(minute, AppFlags.nightNapStartMin, AppFlags.nightNapEndMin)) {
      return true;
    }
    // #245 多睡眠时段：夜班/白天补觉（最多 3 条，各自可开关）。
    return NightSchedule.contains(AppFlags.nightCustomWindows, minute);
  }

  /** #241 睡前电量提醒（对齐原版 NightCapture Confirm）：没充电且低于 30% 时提醒一次。 */
  private maybeLowBatteryReminder(charging: boolean): void {
    if (!AppFlags.nightLowBattery || charging) {
      return;
    }
    try {
      const soc: number = batteryInfo.batterySOC;
      if (soc >= 0 && soc < 30) {
        promptAction.showToast({ message: `电量 ${soc}%，建议充电，夜里记录更完整` });
        log('night_low_battery_reminder', soc);
      }
    } catch (e) {
      log('night_low_battery_reminder_error', `${e}`);
    }
  }

  private autoClock(): string {
    const d: Date = new Date();
    const h: number = d.getHours();
    const m: number = d.getMinutes();
    const hh: string = h < 10 ? `0${h}` : `${h}`;
    const mm: string = m < 10 ? `0${m}` : `${m}`;
    return `${hh}:${mm}`;
  }

  /** 早晨累计亮屏毫秒（含当前还没灭的一段）。 */
  private morningScreenTotal(): number {
    return this.morningScreenMs + (this.morningScreenFrom > 0 ? Date.now() - this.morningScreenFrom : 0);
  }

  /** 不充电时用环境光兜底：房间还亮着不进入自动睡眠，减少“手机放桌上”误判。 */
  private readAmbientLight(done: (lux: number) => void): void {
    let answered: boolean = false;
    const finish = (lux: number): void => {
      if (answered) {
        return;
      }
      answered = true;
      done(lux);
    };
    try {
      sensor.once(sensor.SensorId.AMBIENT_LIGHT, (data: sensor.LightResponse) => {
        log('sleep_auto_light', data.intensity);
        finish(data.intensity);
      });
      setTimeout(() => {
        finish(-1);
      }, 1200);
    } catch (e) {
      log('sleep_auto_light_error', `${e}`);
      finish(-1);
    }
  }

  private isCharging(): boolean {
    return batteryInfo.chargingStatus === 1 || batteryInfo.chargingStatus === 3;
  }

  /**
   * 低电量提醒：对齐原版夜间规则。低于 10% 明确劝阻进入整夜；
   * 低于 20% 提醒一次即可，不打断记录。半小时内不重复弹。
   */
  private warnLowBattery(soc: number, blocking: boolean): void {
    if (this.batteryWarnAt > 0 && Date.now() - this.batteryWarnAt < 30 * 60 * 1000) {
      return;
    }
    this.batteryWarnAt = Date.now();
    const msg: string = blocking
      ? `电量 ${soc}%，整夜睡眠监测已跳过，请先充电`
      : `电量 ${soc}%，建议插上充电器再过夜`;
    log('sleep_battery_warn', `${soc}:${blocking ? 1 : 0}`);
    try {
      promptAction.showToast({ message: msg, duration: 4000 });
    } catch (err) {
      log('sleep_battery_toast_error', `${err}`);
    }
  }

  /** 加速度计只在熄屏后的待机/睡眠阶段采集；原版用它判断 still / pickup。 */
  private ensureMotionSensor(): void {
    if (this.autoMotionAvailable) {
      return;
    }
    const now: number = Date.now();
    if (this.autoMotionTriedAt > 0 && now - this.autoMotionTriedAt < 60000) {
      return;
    }
    this.autoMotionTriedAt = now;
    this.autoMotionStartedAt = now;
    this.autoMotionSeenAt = 0;
    this.autoMotionAvailable = this.motion.start((r: MotionReport) => {
      this.autoMotion = r.kind;
      this.autoStillSince = r.stillSince;
      this.autoMotionSeenAt = r.at;
      if (r.kind === 'pickup') {
        this.autoPickupAt = r.at;
        // 拿起手机是原版定“起床时间”的第一类证据，必须落盘；
        // 传感器连续帧报 pickup 由 markSignal 自己去重（5 秒内只记一次）。
        if (this.sleeping && this.sleepAuto) {
          try {
            this.sleepTracker.markSignal(getContext() as common.UIAbilityContext, 'pickup', r.at, r.at + 3000);
          } catch (e) {
            log('sleep_auto_pickup_error', `${e}`);
          }
        }
      }
      log('sleep_auto_motion', `${r.kind}:${Math.round(r.angle)}:${r.variance.toFixed(3)}:${r.stillSince > 0 ? Math.round((r.at - r.stillSince) / 1000) : 0}`);
      // 翻身次数给医生报告用（报告里“翻身 N 次”）。只计数不落事件，见 SleepTracker.markTurn。
      if (r.kind === 'turn' && this.sleeping && this.sleepAuto) {
        this.sleepTracker.markTurn();
      }
    });
    this.autoLog('motion_start', `${this.autoMotionAvailable ? 1 : 0}:${this.motion.error}`);
    if (!this.autoMotionAvailable) {
      this.autoStillSince = 0;
    }
  }

  private stopMotionSensor(): void {
    if (!this.autoMotionAvailable) {
      return;
    }
    this.motion.stop();
    this.autoMotionAvailable = false;
    this.autoStillSince = 0;
    this.autoMotionSeenAt = 0;
    this.autoMotion = 'unknown';
    this.autoLog('motion_stop', 1);
  }

  private autoLog(key: string, value: string | number): void {
    try {
      SleepStore.autoDebug(getContext() as common.UIAbilityContext, key, value);
    } catch (e) {
      log('sleep_auto_debug_error', `${e}`);
    }
  }

  private autoGateLog(code: string, detail: string): void {
    if (code === this.autoGateLast) {
      return;
    }
    this.autoGateLast = code;
    this.autoLog(code === '' ? 'gate_pass' : 'gate', detail !== '' ? detail : code);
  }

  /**
   * 自动睡眠的唯一入口判定。
   * 原版 NightRules.transition 的 Enter 条件是：在时间段内 + 已熄屏 +
   * （充电 或 静止 ≥10 分钟）+ 最近 10 分钟无人声。之前这里有两份各写一半的判定
   * （待机路径一份、录音中并行一份），条件已经漂移，一改就会再错一次——
   * 现在统一成这一处，两条路径都只调它，日志里也只认这一个原因码。
   *
   * 在原版基础上补两条我们架构特有的：
   *   - 熄屏本身也要满 10 分钟：熄屏那一刻往往还在听歌/看剧，人不一定上床；
   *   - 本机正在放音不算安静：外放会同时污染转写和睡眠识别（PlaybackStore 已在用）。
   *
   * 返回 '' 表示可以进入；否则是卡住的原因码，同时写好首页文案。
   */
  private sleepGate(now: number, charging: boolean): string {
    const d: Date = new Date();
    const minute: number = d.getHours() * 60 + d.getMinutes();
    if (!this.inAutoWindow(minute)) {
      this.autoState = '';
      return 'window';
    }
    if (power.isActive()) {
      this.autoState = '自动睡眠待机：亮屏用机中，熄屏后开始计时';
      return 'screen';
    }
    if (PlaybackStore.localPlaying()) {
      // 熄屏听歌/看剧很常见，这段既会把外放录进转写，也会被当成鼾声。
      this.autoState = '自动睡眠待机：本机正在放音，停了再计时';
      return 'playback';
    }
    // 原版 NightRules.mode：电量 <10% 不进整夜；<20% 提醒充电，但不阻止记录。
    const soc: number = batteryInfo.batterySOC;
    if (soc >= 0 && soc < 10) {
      this.autoState = `自动睡眠未开始：电量 ${soc}%，先插上充电器`;
      this.warnLowBattery(soc, true);
      return 'battery_low';
    }
    if (soc >= 0 && soc < 20 && !charging) {
      this.warnLowBattery(soc, false);
    }
    const screenOffAt: number = this.autoScreenOffSince > 0 ? this.autoScreenOffSince : now;
    const voiceAt: number = this.lastVoiceAt > 0 ? this.lastVoiceAt : 0;
    const userAt: number = Math.max(this.autoLastUserAt, this.autoAppStartAt);
    const quietMs: number = now - Math.max(Math.max(screenOffAt, voiceAt), userAt);
    if (quietMs < AUTO_QUIET_MS) {
      const left: number = Math.max(1, Math.ceil((AUTO_QUIET_MS - quietMs) / 60000));
      this.autoState = this.recording
        ? `熄屏静音 ${Math.floor(quietMs / 60000)} 分钟，约 ${left} 分钟后自动加入睡眠监测`
        : `自动睡眠待机：${charging ? '充电中，' : ''}还需安静 ${left} 分钟`;
      return 'quiet';
    }
    // 未充电时再要一个独立证据：加速度计确认静止满 10 分钟。
    // 传感器刚注册、还没回第一帧时给它 30 秒；超过仍无数据按“无传感器”走静音兜底。
    if (!charging) {
      const motionUsable: boolean = this.autoMotionAvailable && this.autoMotionSeenAt > 0;
      if (this.autoMotionAvailable && this.autoMotionSeenAt === 0 &&
        now - this.autoMotionStartedAt < 30000) {
        this.autoState = '自动睡眠待机：等待加速度计';
        return 'motion_wait';
      }
      if (motionUsable &&
        (this.autoStillSince === 0 || now - this.autoStillSince < AUTO_QUIET_MS)) {
        const stillMin: number = this.autoStillSince > 0 ? Math.floor((now - this.autoStillSince) / 60000) : 0;
        this.autoState = `自动睡眠待机：静止 ${stillMin}/10 分钟（${this.autoMotion}）`;
        return 'still';
      }
    }
    return '';
  }

  private async tryAutoStart(allowLight: boolean = true): Promise<void> {
    if (this.autoStarting || this.sleeping || this.recording) {
      return;
    }
    const screenOn: boolean = power.isActive();
    // 常驻采集已持有 AudioCapturer 会话时，熄屏后直接挂夜间分析即可；
    // 没有常驻会话才需要亮屏准备（旧路径，仅作为保底）。
    if (screenOn) {
      if (this.keeperOn) {
        this.autoState = '自动睡眠待机：熄屏后自动进入';
        return;
      }
      if (!allowLight) {
        return;
      }
    } else if (!this.keeperOn) {
      this.autoState = '自动睡眠待机：请点亮屏幕完成准备';
      return;
    }
    if (!screenOn) {
      this.ensureMotionSensor();
    }
    // 进入判定只走 sleepGate 一处。之前待机路径和“录音中并行”路径各写一份，
    // 改一边忘一边就会再错一次（2026-12-11 的教训）。
    const charging: boolean = this.isCharging();
    const blocked: string = this.sleepGate(Date.now(), charging);
    if (blocked !== '') {
      this.autoGateLog(blocked, `${blocked}:screen=${screenOn ? 1 : 0}:keeper=${this.keeperOn ? 1 : 0}:` +
        `charging=${charging ? 1 : 0}`);
      return;
    }
    this.autoGateLog('', '');
    this.autoStarting = true;
    this.autoLog('start_try', `screen=${screenOn ? 1 : 0}:keeper=${this.keeperOn ? 1 : 0}:` +
      `charging=${charging ? 1 : 0}`);
    const ok: boolean = await this.startSleep(true);
    if (ok) {
      this.autoLog('start_ok', `${this.sleepTracker.current()?.id ?? ''}:screen=${screenOn ? 1 : 0}`);
      if (screenOn) {
        // 旧路径：亮屏启动只是“准备”，真正开始确认计时要等熄屏。
        this.autoStartedAt = 0;
        this.autoArmed = true;
        this.autoArmAt = Date.now();
        this.autoState = this.isCharging()
          ? '自动睡眠已准备：锁屏后开始确认'
          : '自动睡眠已准备（未充电）：锁屏后开始确认';
        this.sleepStatus = '自动睡眠已准备：锁屏后识别鼾声 / 咳嗽 / 梦话';
      } else {
        // 常驻采集：熄屏下已经真正开始整夜记录，不需要用户再点亮屏幕。
        this.autoStartedAt = Date.now();
        this.autoTentativeAt = Date.now();
        this.autoArmed = false;
        this.autoState = `自动睡眠暂定：${this.autoClock()} 已自动开始`;
        this.sleepStatus = '自动睡眠已开始：识别鼾声 / 咳嗽 / 梦话';
      }
      log('sleep_auto_arm', `${this.isCharging() ? 'charging' : 'battery'}:${screenOn ? 1 : 0}:${this.keeperOn ? 1 : 0}:${this.sleepTracker.current()?.id ?? ''}`);
    } else {
      this.autoStarting = false;
      this.autoState = '自动睡眠准备失败';
      this.autoLog('start_fail', `${this.sleepTracker.current()?.id ?? ''}`);
    }
  }

  /**
   * 定时整理：按间隔（15～720 分钟）或每天时间点（可多个）二选一。
   * App 存活/常驻任务运行时由 60 秒 tick 触发；没有新原文时只推进上次检查时间，不重复花钱。
   */
  private async tickAutoDigest(): Promise<void> {
    if (!AppFlags.autoDigestTimer || this.digestTickBusy) {
      return;
    }
    // 手动「现在整理」或其它入口正在跑时不要并发起第二轮：保留到点状态，等下一分钟再判断；
    // MemoryStore.runDigest 内部也有在途锁兜底其它后台入口。
    if (this.digestBusy || DigestRun.running) {
      return;
    }
    if (this.sleeping) {
      // 夜间睡眠监测优先，避免整夜按间隔跑大模型；白天普通录音可以和整理并行。
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const now: Date = new Date();
    const nowMs: number = now.getTime();
    let due: boolean = false;
    let dueLabel: string = '';
    if (AppFlags.autoDigestMode === 'interval') {
      if (AppFlags.autoDigestLastAt <= 0) {
        // 从旧版本升上来没有时间戳：从现在起算一个间隔，避免一装包就立刻整理历史原文。
        Settings.saveAutoDigestLastAt(ctx, nowMs);
        log('auto_digest_timer_init', 'interval_from_now');
        return;
      }
      const intervalMin: number = Settings.clampInterval(AppFlags.autoDigestIntervalMin);
      const intervalMs: number = intervalMin * 60000;
      due = AppFlags.autoDigestLastAt <= 0 || nowMs - AppFlags.autoDigestLastAt >= intervalMs;
      dueLabel = `每${intervalMin}分钟`;
    } else {
      const times: number[] = parseDigestTimes(AppFlags.autoDigestTimes);
      if (times.length === 0) {
        return;
      }
      const nowMin: number = now.getHours() * 60 + now.getMinutes();
      let dueMin: number = -1;
      for (let i = 0; i < times.length; i++) {
        if (times[i] <= nowMin) {
          dueMin = times[i];
        }
      }
      if (dueMin < 0) {
        return;
      }
      const dueMs: number = new Date(now.getFullYear(), now.getMonth(), now.getDate(),
        Math.floor(dueMin / 60), dueMin % 60, 0, 0).getTime();
      // 按原版“到点整理、错过不补”：只给 2 分钟宽限吸收 60 秒 tick 的抖动，晚到更久就等下一个点。
      const graceMs: number = 2 * 60000;
      due = AppFlags.autoDigestLastAt < dueMs && nowMs - dueMs <= graceMs;
      dueLabel = `${pad2(Math.floor(dueMin / 60))}:${pad2(dueMin % 60)}`;
    }
    if (!due) {
      return;
    }
    const today: string = MemoryStore.today();
    const rows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, today);
    if (rows.length === 0) {
      // 这个时间点没有内容可整理：记下已检查，避免每分钟重复判断。
      Settings.saveAutoDigestLastAt(ctx, nowMs);
      log('auto_digest_timer_skip', `no_rows:${dueLabel}`);
      return;
    }
    // #241 对齐原版 DigestWindows：按「停多久算说完了 / 一直在说最多等多久」选已说稳的原话；
    // 还没说稳就先等，不推进 lastAt，让下一分钟继续判断。
    const readyRows: TranscriptRow[] = DigestReadiness.readyRows(
      rows, AppFlags.digestPauseMin, AppFlags.digestMaxWaitMin, nowMs);
    if (readyRows.length === 0) {
      log('auto_digest_timer_skip', `not_settled:${dueLabel}:${rows.length}:${AppFlags.digestPauseMin}:${AppFlags.digestMaxWaitMin}`);
      return;
    }
    const sig: string = transcriptSig(readyRows);
    if (sig === AppFlags.autoDigestLastSig) {
      Settings.saveAutoDigestLastAt(ctx, nowMs);
      log('auto_digest_timer_skip', `no_new:${dueLabel}:${sig}`);
      return;
    }
    const readyIds: string[] = [];
    for (let i = 0; i < readyRows.length; i++) {
      readyIds.push(readyRows[i].id);
    }
    this.digestTickBusy = true;
    this.status = `定时整理中…（${dueLabel} / ${readyRows.length} 行）`;
    log('auto_digest_timer_start', `${dueLabel}:${today}:${readyRows.length}/${rows.length}:${sig}`);
    try {
      const r = await MemoryStore.runDigest(ctx, today, readyIds);
      Settings.saveAutoDigestLast(ctx, today);
      Settings.saveAutoDigestLastAt(ctx, Date.now());
      Settings.saveAutoDigestLastSig(ctx, sig);
      this.status = `定时整理完成：${r.events.length} 事件 / ${r.items.length} 项`;
      this.refreshToday();
      log('auto_digest_timer_done', `${dueLabel}:${r.events.length}:${r.items.length}`);
      // #242 整理后技能（会议速记/课堂笔记）：不阻塞整理状态，自动串行跑，每技能自带最小间隔。
      SkillEngine.runAfterDigest(ctx, false).catch((e: Error) => {
        log('skill_after_digest_error', e.message);
      });
    } catch (e) {
      this.status = `定时整理失败：${(e as Error).message}`;
      // 失败也必须推进“上次检查时间”。否则下一次启动又判到点，会把上千行原文重新送一遍：
      // 既重复花大模型的钱，又在开机那几秒和前台抢主线程（表现为点卡片要卡一下）。
      Settings.saveAutoDigestLastAt(ctx, Date.now());
      log('auto_digest_timer_error', `${dueLabel}:${e}`);
    }
    this.digestTickBusy = false;
  }

  /**
   * 停录时段（对齐原版 QuietRules）：时段内不录音，到点自动恢复。
   * 用户在时段内手动点开始录音 = 只跳过本段，语义同原版「现在恢复」。
   * 返回 true 表示"现在在时段内"，调用方必须停止后续自动判定。
   */
  private async tickQuiet(now: number): Promise<boolean> {
    const ctx = getContext() as common.UIAbilityContext;
    const w: QuietWindow | null = Quiet.active(now);
    if (w !== null) {
      // 专题进行中：这段录音是用户明确要的，停录时段让位（原版 TopicPolicy.overridesQuiet）。
      // 只认「正在录」的那一段，暂停中的专题不算，否则用户故意停下的也会被拉起来。
      const liveTopic: TopicRec | null = Topic.current(ctx);
      if (Topic.overridesQuiet(liveTopic, now)) {
        const key: string = `topic:${w.rule.id}:${w.endsAt}`;
        if (this.quietTopicKey !== key) {
          this.quietTopicKey = key;
          log('quiet_topic_override', key);
          this.autoLog('quiet_topic_override', key);
        }
        this.quietText = '';
        return false;
      }
      const key: string = `${w.rule.id}:${w.endsAt}`;
      this.quietText = `安静时段 · ${w.rule.name}`;
      this.quietEndsAt = w.endsAt;
      if (this.quietKey !== key) {
        this.quietKey = key;
        log('quiet_hold', key);
        this.autoLog('quiet_hold', key);
      }
      if (this.sleeping) {
        await this.stopSleep(false, '进入安静时段');
      }
      if (this.recording) {
        await this.stopRecording();
      }
      if (this.keeperOn) {
        await this.stopKeeper();
      }
      // stopSleep / stopRecording 收尾时会把常驻采集重新拉起来（它们各自有 1 秒后的
      // startKeeper），所以停完必须再看一眼：只停一次 = 停录了却还在占麦克风。
      if (this.keeperOn) {
        await this.stopKeeper();
        log('quiet_keeper_restop', 1);
      }
      this.status = `${this.quietText} · ${Quiet.clock(w.endsAt)} 结束`;
      this.autoState = `安静时段 · ${w.rule.name} · ${Quiet.clock(w.endsAt)} 结束，打开即续录`;
      // 到点恢复必须靠系统：app 被冻结后 JS 定时器不再跑（2026-12-15 真机实测），
      // 所以每段都排一条代理提醒到 endsAt；进程活着时定时器静默恢复并把它撤掉。
      await QuietResume.arm(ctx, w, now);
      return true;
    }
    if (this.quietKey !== '') {
      const inWindow: boolean = Quiet.inWindow(now);
      this.quietKey = '';
      this.quietText = '';
      if (inWindow) {
        // 时段还在，只是本段被用户「现在恢复」跳过了：只清状态，绝不能顺手把录音拉起来，
        // 否则用户手动停录后又被自动拉起，override 等于白设。
        log('quiet_override_keep', now);
        await QuietResume.clear(ctx);
        return false;
      }
      log('quiet_resume', now);
      this.autoLog('quiet_resume', now);
      await QuietResume.clear(ctx);
      // 晚于本段结束才恢复（多半是 App 被冻结、用户点了到点提醒）：如实记账，不假装准点
      const lateSec: number = Math.max(0, Math.round((now - (this.quietEndsAt > 0 ? this.quietEndsAt : now)) / 1000));
      if (lateSec > 5) {
        log('quiet_resume_late', lateSec);
        this.autoLog('quiet_resume_late', lateSec);
      }
      this.quietEndsAt = 0;
      if (!this.recording) {
        if (this.ready) {
          await this.startRecording();
        } else if (this.autoSleepOn) {
          // 模型还没就绪也要把常驻采集恢复上，别让"到点恢复"停在半路
          await this.startKeeper();
        }
      }
      return false;
    }
    return false;
  }

  private async tickAutoSleep(): Promise<void> {
    if (this.autoTickBusy) {
      return;
    }
    this.autoTickBusy = true;
    try {
      const now: number = Date.now();
      // #190：跨午夜后按新的一天重算自动窗口；同一天只读内存缓存，不读盘。
      NightAuto.refreshIfNeeded(getContext() as common.UIAbilityContext, now);
      const curWinLabel: string = NightAuto.currentLabel();
      if (curWinLabel !== this.nightWindowLabel) {
        this.nightWindowLabel = curWinLabel;
      }
      // 停录时段优先于一切自动判定：时段内既不录音也不进睡眠监测，到点自动恢复。
      if (await this.tickQuiet(now)) {
        return;
      }
      // 专题进行中不自动切睡眠监测：正在开一场会/上一节课，熄屏安静不等于该睡了。
      // （停机条件只看「还没在睡眠里」，避免夜里已经睡着时被专题逻辑打断。）
      if (this.topicId > 0 && !this.sleeping) {
        return;
      }
      if (!this.autoSleepOn || !AppFlags.autoSleep) {
        this.stopMotionSensor();
        this.autoState = '';
        return;
      }
      const screenOn: boolean = power.isActive();
      const charging: boolean = this.isCharging();
      const d: Date = new Date();
      const minute: number = d.getHours() * 60 + d.getMinutes();
      log('sleep_auto_tick', `${screenOn ? 1 : 0}:${charging ? 1 : 0}:${minute}:${this.sleeping ? 1 : 0}`);
      this.autoLogSeq += 1;
      if (this.autoLogSeq % 6 === 0) {
        this.autoLog('tick', `screen=${screenOn ? 1 : 0}:charging=${charging ? 1 : 0}:minute=${minute}:` +
          `sleeping=${this.sleeping ? 1 : 0}:keeper=${this.keeperOn ? 1 : 0}:recording=${this.recording ? 1 : 0}:` +
          `confirmed=${this.autoConfirmed ? 1 : 0}:suppress=${this.autoSuppressUntil}`);
      }
      if (screenOn) {
        this.autoScreenOffSince = 0;
        // 亮屏 = 人还在用；哪怕只是看一眼时间，也把「安静 10 分钟」重新计时。
        if (this.autoScreenOnSince === 0) {
          this.autoLastUserAt = now;
        }
        this.autoLastScreenOn = now;
        if (this.autoScreenOnSince === 0) {
          this.autoScreenOnSince = now;
        }
        if (this.sleeping && minute >= AUTO_WAKE_MIN) {
          // 早晨亮屏按“簇”累计，对齐原版 WakeRules 的 CLUSTER=10 分钟：
          // 两段亮屏隔太久算另一次起床事件，重新计数。
          if (this.morningScreenEnd > 0 && now - this.morningScreenEnd > AUTO_SCREEN_CLUSTER_MS) {
            this.morningScreenMs = 0;
            this.morningScreenEnd = 0;
          }
          if (this.morningScreenFrom === 0) {
            this.morningScreenFrom = now;
          }
        }
      } else {
        if (this.autoScreenOffSince === 0) {
          this.autoScreenOffSince = now;
        }
        this.autoScreenOnSince = 0;
        if (this.morningScreenFrom > 0) {
          this.morningScreenMs += now - this.morningScreenFrom;
          this.morningScreenFrom = 0;
          this.morningScreenEnd = now;
        }
      }
      // 正常作息：夜里充电，早上拔电。充电 true→false 才是醒来信号；
      // 不把“刚插上电”当醒来，也不要求用户早上先插电。
      if (this.autoLastCharging && !charging && this.sleeping) {
        this.autoUnplugAt = now;
        log('sleep_auto_unplug', `${now}:${this.sleepTracker.current()?.id ?? ''}`);
        if (this.sleepAuto) {
          try {
            this.sleepTracker.markSignal(getContext() as common.UIAbilityContext, 'unplug', now, now + 2000);
          } catch (e) {
            log('sleep_auto_unplug_error', `${e}`);
          }
        }
      }
      this.autoLastCharging = charging;
      // 只有熄屏待机/睡眠阶段才开加速度计，亮屏玩游戏时不占传感器。
      if (!screenOn || this.sleeping) {
        this.ensureMotionSensor();
      } else {
        this.stopMotionSensor();
      }

      // 亮屏区间也是“醒来证据”：原版 WakeRules 用亮屏 ≥30 秒判起床，
      // 短亮屏（看一眼时间）落盘后在结算时按 30 秒门槛过滤，不会误判。
      if (this.sleeping && this.autoConfirmed) {
        const ctxS = getContext() as common.UIAbilityContext;
        if (screenOn) {
          this.sleepTracker.markScreen(ctxS, now);
        } else {
          this.sleepTracker.closeScreen(ctxS, now);
        }
      }

      // 只有“已确认”的整夜记录才把亮屏记成醒来段；暂定期不记，
      // 因为暂定期亮屏 2 分钟会直接撤销这一夜（见下面 tentative 分支）。
      if (this.sleeping && this.autoConfirmed) {
        if (screenOn && this.autoScreenOnSince > 0 &&
          now - this.autoScreenOnSince >= AUTO_SCREEN_ON_CANCEL_MS && !this.autoAwakeOpen) {
          // 夜里亮屏用机：先记“醒来”，不删整夜；熄屏后再结束这段 awake。
          this.autoAwakeStart = this.autoScreenOnSince;
          this.autoAwakeOpen = true;
          this.autoState = '亮屏用机中：整夜记录继续（未确认）';
          log('sleep_auto_awake_start', this.autoAwakeStart);
        }
        if (!screenOn && this.autoAwakeOpen) {
          const ctxA = getContext() as common.UIAbilityContext;
          this.sleepTracker.markAwake(ctxA, this.autoAwakeStart, now);
          this.autoAwakeOpen = false;
          this.autoAwakeStart = 0;
        }
      }

      if (this.sleeping) {
        if (!this.sleepAuto) {
          // 手动开启的整夜记录同样要能在早上自动收口。12-14 早上就卡在这里：
          // 睡前没进自动睡眠（屏幕亮着在刷视频），手动点了开始，早上起床系统一直不停，
          // 因为下面所有判定都被 sleepAuto 挡住了。
          // 手动夜只收“早上醒来 / 本人已起床”两种确定性证据，不做暂定期撤销和到点结束，
          // 保证白天手动开的小睡仍由人自己停。
          const curM: SleepSession | undefined = this.sleepTracker.current();
          const durM: number = curM !== undefined ? Math.max(0, now - curM.startMs) : 0;
          if (screenOn && minute >= AUTO_WAKE_MIN &&
            this.morningScreenTotal() >= AUTO_SCREEN_ON_CANCEL_MS &&
            durM >= MANUAL_WAKE_MIN_MS) {
            log('sleep_manual_wake', `${durM}:${this.morningScreenTotal()}`);
            await this.stopSleep(false, '早上醒来');
            return;
          }
          if (this.selfAwakeAt > 0 && now - this.selfAwakeAt >= AUTO_AWAKE_FINISH_MS &&
            now - Math.max(this.lastSnoreAt, this.selfAwakeAt) >= AUTO_AWAKE_FINISH_MS) {
            await this.stopSleep(false, '本人已起床');
            return;
          }
          return;
        }
        if (!this.autoConfirmed) {
          if (this.autoArmed && screenOn && this.autoArmAt > 0 &&
            now - this.autoArmAt >= AUTO_ARM_TIMEOUT_MS) {
            await this.stopSleep(false, '准备超时');
            this.autoSuppressUntil = now + 10 * 60 * 1000;
            return;
          }
          if (this.autoArmed) {
            if (screenOn) {
              this.autoStartedAt = 0;
              this.autoState = '自动睡眠已准备：锁屏后开始确认';
              return;
            }
            this.autoArmed = false;
            this.autoStartedAt = now;
            this.autoTentativeAt = now;
            let armedTalks: number = 0;
            const armed: SleepSession | undefined = this.sleepTracker.current();
            if (armed !== undefined && armed.events !== undefined) {
              for (let i: number = 0; i < armed.events.length; i++) {
                if (armed.events[i].kind === 'talk') {
                  armedTalks += 1;
                }
              }
            }
            // 亮屏准备期间的人声不算“睡着后的人声”，只从熄屏时刻之后计。
            this.autoTalkSeen = armedTalks;
            this.autoState = `自动睡眠暂定：${this.autoClock()} 熄屏，等待睡眠声音确认`;
            this.sleepStatus = '自动睡眠暂定：等待鼾声 / 咳嗽确认';
            log('sleep_auto_tentative', this.sleepTracker.current()?.id ?? '');
          }
          if (this.autoStartedAt === 0) {
            return;
          }
          const cur: SleepSession | undefined = this.sleepTracker.current();
          if (cur !== undefined && cur.events !== undefined) {
            let talks: number = 0;
            let snore: boolean = false;
            let cough: boolean = false;
            for (let i: number = 0; i < cur.events.length; i++) {
              const e = cur.events[i];
              if (e.kind === 'talk') {
                talks += 1;
              } else if (e.kind === 'snore' && e.score !== undefined && e.score >= 0.7) {
                snore = true;
              } else if (e.kind === 'cough') {
                cough = true;
              }
            }
            if (snore) {
              const ctxS = getContext() as common.UIAbilityContext;
              if (this.sleepTracker.markConfirmed(ctxS)) {
                this.autoConfirmed = true;
                this.maybeLowBatteryReminder(charging);
                this.autoState = '检测到鼾声，自动睡眠已确认';
                this.sleepStatus = '自动睡眠已确认：识别鼾声 / 咳嗽 / 梦话';
                log('sleep_auto_confirmed_snore', cur.id);
                return;
              }
            }
            if (cough && !snore) {
              // 咳嗽单独不能证明睡着：感冒醒着也会一直咳。只提示“弱证据”，继续观察。
              log('sleep_auto_cough_weak', cur.id);
            }
            if (talks > this.autoTalkSeen) {
              // 暂定期检测到人声：说明还没睡，确认计时重新开始。
              this.autoTalkSeen = talks;
              this.autoStartedAt = now;
              this.autoState = `自动睡眠暂定：${this.autoClock()} 检测到人声，重新计时`;
            }
          }
          // 暂定期亮屏：不再“满 2 分钟就丢弃整夜”。
          // 12-13 那晚 23:53 自动暂定，00:05 亮屏刷视频两分钟就 Cancel 了整夜，
          // 00:26 只能手动重开，前面半小时数据直接没进记录。
          // 新口径：先降级成“用机中，继续记录”，连续亮屏满 30 分钟才判定是误入并撤销；
          // 亮屏本身会作为醒来证据落盘（上面的 markScreen），入睡点仍按人声/亮屏算，
          // 睡眠时长不会被这段玩手机的时间拉长。
          if (!this.inAutoWindow(minute)) {
            await this.stopSleep(false, '到点自动结束');
            return;
          }
          if (screenOn) {
            this.autoStartedAt = now;
            const screenFor: number = this.autoScreenOnSince > 0 ? now - this.autoScreenOnSince : 0;
            // 早上亮屏且暂定已超半小时：按“早上醒来”收口，不能一直录到中午。
            if (minute >= AUTO_WAKE_MIN && this.autoTentativeAt > 0 &&
              now - this.autoTentativeAt >= AUTO_EARLY_CANCEL_MS) {
              await this.stopSleep(false, '早上醒来');
              return;
            }
            if (screenFor >= AUTO_TENTATIVE_SCREEN_CANCEL_MS) {
              this.autoSuppressUntil = now + AUTO_RETRY_AFTER_CANCEL_MS;
              this.autoStarting = false;
              await this.stopSleep(true, '暂定期连续亮屏用机');
              return;
            }
            if (screenFor >= AUTO_SCREEN_ON_CANCEL_MS) {
              this.autoState = '暂定期用机中：整夜记录继续，熄屏安静后自动确认';
              this.sleepStatus = '自动睡眠暂定：亮屏用机中，仍在记录';
            } else {
              this.autoState = '暂定期亮屏：连续亮满 30 分钟才撤销';
            }
            return;
          }
          if (now - this.autoStartedAt >= AUTO_CONFIRM_MS) {
            // 关键：手机放桌上很久没动，不等于人睡着了。没有鼾声证据时
            // 只保持“自动暂定”，不硬判为已睡；采集和事件记录照常继续。
            this.autoState = '自动暂定：已安静 20 分钟，等待鼾声确认';
            log('sleep_auto_wait_evidence', this.sleepTracker.current()?.id ?? '');
          }
          return;
        }
        // 已确认整夜：不再按“自动进入窗口”的边界到点硬切（那是 12-19 6:00 假起床的根因）。
        // 起床只认 WakeRules 证据（下面亮屏簇/拔电/拿起/本人醒满 30 分）；这里只留超长保护兜底，
        // 防止会话失控无限延长。
        const curNight: SleepSession | undefined = this.sleepTracker.current();
        const nightDurMs: number = curNight !== undefined ? Math.max(0, now - curNight.startMs) : 0;
        if (nightDurMs >= MAX_NIGHT_MS) {
          await this.stopSleep(false, '超长保护结束');
          return;
        }
        // 本人夜里说话只可能是三种：梦话、对方在说话、本人醒了或接电话。
        // 前两种不结束这一夜（对方起身说话时本人还在睡）；本人累计说满 2 分钟先记“醒来”，
        // 之后 30 分钟内重新打鼾就继续这一夜，一直醒着才算起床收尾。
        if (this.selfAwakeAt === 0 && this.selfTalkMs >= AUTO_SELF_TALK_AWAKE_MS) {
          this.selfAwakeAt = now;
          log('sleep_self_awake', `${this.selfTalkMs}:${now}`);
        }
        if (this.selfAwakeAt > 0 &&
          now - this.selfAwakeAt >= AUTO_AWAKE_FINISH_MS &&
          now - Math.max(this.lastSnoreAt, this.selfAwakeAt) >= AUTO_AWAKE_FINISH_MS) {
          await this.stopSleep(false, '本人已起床');
          return;
        }
        // 原版有“拿起手机”取消；加速度计识别到 pickup 后，早上亮屏满 30 秒即停止。
        // 不管走哪条判据结束，只要早上出现“人醒了”的证据就先把真实起床时刻记下来。
        if (screenOn && minute >= AUTO_WAKE_MIN && this.morningWakeAt === 0) {
          this.morningWakeAt = now;
          log('sleep_morning_evidence', `${now}`);
        }
        const pickedUp: boolean = this.autoPickupAt > 0 && now - this.autoPickupAt <= 5 * 60 * 1000;
        if (screenOn && minute >= AUTO_WAKE_MIN && pickedUp &&
          this.autoScreenOnSince > 0 && now - this.autoScreenOnSince >= AUTO_WAKE_FAST_MS) {
          await this.stopSleep(false, '早上醒来');
          return;
        }
        // 拿起手机，或夜里充电后早上拔电，都是醒来证据；亮屏满 30 秒即停止。
        const unplugged: boolean = this.autoUnplugAt > 0 && now - this.autoUnplugAt <= AUTO_WAKE_FRESH_MS;
        if (screenOn && minute >= AUTO_WAKE_MIN && (pickedUp || unplugged) &&
          this.autoScreenOnSince > 0 && now - this.autoScreenOnSince >= AUTO_WAKE_FAST_MS) {
          await this.stopSleep(false, '早上醒来');
          return;
        }
        if (screenOn && minute >= AUTO_WAKE_MIN &&
          this.morningScreenTotal() >= AUTO_SCREEN_ON_CANCEL_MS) {
          await this.stopSleep(false, '早上醒来');
          return;
        }
        this.autoState = this.morningWakeAt > 0
          ? `检测到你已起床，正在收尾（${fmtHm(this.morningWakeAt)}）`
          : '自动睡眠：整夜记录中';
        return;
      }

      if (this.recording) {
        await this.maybeAutoSwitchRecordingToSleep(now, screenOn, charging, minute);
        return;
      }
      if (now < this.autoSuppressUntil) {
        this.autoState = '自动睡眠暂不启动（刚结束）';
        return;
      }
      if (!this.inAutoWindow(minute)) {
        this.autoState = '';
        return;
      }
      if (screenOn || this.keeperOn) {
        this.autoState = this.keeperOn ? '自动睡眠待机：常驻麦克风已就绪，熄屏后自动进入…' : '自动睡眠待机：正在准备…';
        // 亮屏时不尝试进入（判定会直接挡在 screen 这道门），也不打 enter 日志——
        // 那条日志以前每 10 秒刷一次，看着像“又进了一次睡眠”，把真事件淹了。
        if (!screenOn) {
          log('sleep_auto_enter', `${charging ? 'charging' : 'battery'}:0:${this.keeperOn ? 1 : 0}`);
          this.tryAutoStart();
        }
        return;
      }
      this.autoState = '自动睡眠待机：需先亮屏完成准备';
      return;
    } catch (e) {
      log('sleep_auto_error', `${e}`);
    } finally {
      this.autoTickBusy = false;
    }
  }

  /** 普通录音期间：熄屏后连续 10 分钟无人声，转入夜间监测（互斥态收尾日常，并行态保留日常）。 */
  private async maybeAutoSwitchRecordingToSleep(now: number, screenOn: boolean,
    charging: boolean, minute: number): Promise<void> {
    if (!this.recording) {
      return;
    }
    if (!this.autoSleepOn || !this.inAutoWindow(minute)) {
      this.autoState = '';
      return;
    }
    if (screenOn) {
      // 也走一遍 gate，让日志里能看到“由 quiet 变成 screen”这个转折，否则夜间复盘会断片。
      this.autoGateLog('screen', 'screen:recording=1');
      this.autoState = '普通录音中：熄屏静音后自动转入夜间监测';
      return;
    }
    if (now < this.autoSuppressUntil) {
      this.autoState = '自动睡眠暂不启动（刚结束）';
      return;
    }
    // 和待机路径共用同一套判定：熄屏 10 分钟 + 无人声 10 分钟 + 未充电时静止 10 分钟 + 本机不放音。
    const blocked: string = this.sleepGate(now, charging);
    if (blocked !== '') {
      this.autoGateLog(blocked, `${blocked}:recording=1:charging=${charging ? 1 : 0}`);
      return;
    }
    this.autoGateLog('', '');
    if (this.autoStarting) {
      return;
    }
    this.autoStarting = true;
    this.status = AppFlags.nightParallel
      ? '已静音 10 分钟：正在并行转入夜间监测（日常转写继续）…'
      : '已静音 10 分钟：正在收尾普通录音并转入夜间监测…';
    this.autoLog('switch_try', `charging=${charging ? 1 : 0}:` +
      `motion=${this.autoMotion}:still=${this.autoStillSince > 0 ? Math.floor((now - this.autoStillSince) / 1000) : 0}`);
    // 夜间监测期间：互斥态先收尾日常录音（旧兜底，防 build59 那种「Yeah.」垃圾段与
    // 录音中卡死）；并行态（nightParallel）日常转写保留、与睡眠消费者并行挂同一路采集，
    // 夜间出字走 worthAsrNight 收紧门挡鼾声/喘息等短促低占比段。
    const parallel: boolean = AppFlags.nightParallel;
    const ok: boolean = await this.enterSleepFromRecording('auto');
    if (ok) {
      this.autoStartedAt = Date.now();
      this.autoTentativeAt = Date.now();
      this.autoArmed = false;
      this.autoState = parallel
        ? `自动睡眠暂定：${this.autoClock()} 日常转写并行中`
        : `自动睡眠暂定：${this.autoClock()} 已接管录音`;
      this.sleepStatus = parallel
        ? '自动睡眠已开始：识别鼾声 / 咳嗽 / 梦话；日常转写并行记录'
        : '自动睡眠已开始：识别鼾声 / 咳嗽 / 梦话；普通录音已收尾';
      this.autoLog('switch_ok', this.sleepTracker.current()?.id ?? '');
      log('sleep_auto_switch_ok', this.sleepTracker.current()?.id ?? '');
    } else {
      this.autoSuppressUntil = Date.now() + 60 * 1000;
      this.autoState = '自动开启睡眠失败，1 分钟后重试';
      this.autoLog('switch_fail', 1);
      log('sleep_auto_switch_fail', 1);
    }
    this.autoStarting = false;
  }

  /**
   * 从「普通录音中」转进夜间监测的唯一入口。互斥态：先收尾日常（片段落盘、清状态、
   * 心跳交给睡眠那一路）再起睡眠；并行态（nightParallel）：日常消费者保留，只挂睡眠消费者。
   * 手动并行（用户在录音中点睡眠）不走这里，由 startSleep 自己处理。
   */
  private async enterSleepFromRecording(tag: string): Promise<boolean> {
    // 并行态（nightParallel）：日常转写消费者与睡眠消费者挂同一路采集，进夜间不摘日常、
    // 不卸 worker；互斥态（旧行为兜底）：先停日常再开睡眠监测。
    const parallel: boolean = AppFlags.nightParallel;
    if (this.recording && !parallel) {
      await this.stopRecording();
    }
    const ok: boolean = await this.startSleep(true);
    const enterInfo: string = `${tag}:${ok ? 1 : 0}:${this.recording ? 1 : 0}:` +
      `${this.sleeping ? 1 : 0}:${fileIo.accessSync(this.statePath) ? 1 : 0}:parallel=${parallel ? 1 : 0}`;
    log('sleep_enter_from_record', enterInfo);
    // NightCheck 只读 auto.log（hilog 会滚掉）：进入拓扑必须落持久盘，否则自检永远判不出
    // 这次是并行进入还是互斥进入（build 后真机接线断言见 d209_parallel_contract_sim.py）。
    this.autoLog('enter_from_record', enterInfo);
    return ok;
  }

  /** 夜间监测：优先复用常驻采集，避免和日常录音抢麦克风。 */
  async startSleep(auto: boolean = false): Promise<boolean> {
    if (this.sleeping) {
      return true;
    }
    const quietNow: QuietWindow | null = Quiet.active(Date.now());
    if (quietNow !== null) {
      // 停录时段内不录音，夜间监测自然也不该起：不能一边说“时段内不录音”一边整夜采着。
      // 但用户亲手点「开始睡眠监测」等同于原版「现在恢复」：只跳过本段，本段结束后照旧停录。
      if (auto) {
        this.status = `安静时段 · ${quietNow.rule.name} · ${Quiet.clock(quietNow.endsAt)} 结束`;
        log('quiet_sleep_skip', `${quietNow.rule.id}:${quietNow.endsAt}`);
        return false;
      }
      Quiet.skipCurrent(getContext() as common.UIAbilityContext, Date.now());
      this.quietKey = '';
      this.quietText = '';
      this.quietEndsAt = 0;
      // 用户亲手"现在恢复"= 本段不再需要到点提醒，撤掉免得刚录上又弹一条
      QuietResume.clear(getContext() as common.UIAbilityContext);
      log('quiet_manual_resume', `${quietNow.rule.id}:${quietNow.endsAt}`);
      this.autoLog('quiet_manual_resume', `${quietNow.rule.id}:${quietNow.endsAt}`);
    }
    if (!auto) {
      // 用户手动开始夜间监测：算一次交互，别让「安静计时」把刚点的操作当成已入睡。
      this.autoLastUserAt = Date.now();
    }
    if (this.keeperOn && !this.keeperRecorder.isRunning()) {
      this.keeperOn = false;
    }
    const shared: Recorder | undefined = (this.keeperOn && this.keeperRecorder.isRunning())
      ? this.keeperRecorder : undefined;
    if (this.recording && shared === undefined) {
      this.status = '普通录音未走常驻采集，先停止再开睡眠监测';
      return false;
    }
    const granted: boolean = await this.ensureMic();
    if (!granted) {
      this.status = '麦克风权限被拒绝';
      return false;
    }
    const ctx = getContext() as common.UIAbilityContext;
    SleepStore.root(ctx);
    this.autoLog('sleep_start', `auto=${auto ? 1 : 0}:keeper=${this.keeperOn ? 1 : 0}:` +
      `screen=${power.isActive() ? 1 : 0}:charging=${this.isCharging() ? 1 : 0}:recording=${this.recording ? 1 : 0}`);
    await this.requestLongTask();
    // 没有普通录音时，夜间检测只需要 VAD + 音频分类，先卸掉白天 ASR 省内存；
    // 手动并行（用户在录音中直接点睡眠）时不能卸，否则会破坏那一路的实时转写。
    if (!this.recording) {
      this.workerInstance?.terminate();
      this.workerInstance = undefined;
      // 说话人线程也要一起收，且必须置空：留着一个已 terminate 的句柄，
      // 收尾时 createWorker → createSpeakerWorker 再 terminate 一次就抛
      // "worker is nullptr when Terminate"（build18 自检实测）。
      this.spkWorker?.terminate();
      this.spkWorker = undefined;
      this.ready = false;
    }
    this.sleepStatus = auto ? '自动睡眠：正在启动夜间监测…' : '启动夜间监测…';
    const ok: boolean = await this.sleepTracker.start(ctx, (s: string) => {
      this.sleepStatus = s;
    }, auto, shared);
    if (!ok) {
      this.sleepStatus = auto ? '自动睡眠启动失败' : '夜间监测启动失败';
      if (shared === undefined) {
        await this.stopLongTask();
      } else {
        shared.removeSink(this.sleepTracker);
      }
      if (!this.recording) {
        this.createWorker();
      }
      return false;
    }
    this.sleeping = true;
    TabNav.markSleeping(true);
    AppStorage.setOrCreate<boolean>('recordSleeping', true);
    // 心跳以前是靠「日常录音并行」顺带跑的；现在夜间单独一路，必须自己起功耗心跳 +
    // 看门狗，否则整夜没有 running/bg/battery 记录，保活出问题也查不出来。
    // 并行态（日常录音还在跑）时 vitals 已由 startRecording 起好，不能二次 startVitals：
    // 它会清零 hbSeq/watchdogCount 并重建定时器，整夜心跳序号和看门狗计数会被重置。
    if (!this.recording) {
      this.startVitals(ctx);
    }
    this.sleepAuto = auto;
    this.autoConfirmed = !auto;
    this.autoArmed = false;
    this.autoStartedAt = Date.now();
    this.autoTentativeAt = 0;
    this.autoAwakeOpen = false;
    this.autoAwakeStart = 0;
    this.morningScreenMs = 0;
    this.morningScreenFrom = 0;
    this.morningScreenEnd = 0;
    this.autoTalkSeen = 0;
    this.selfTalkMs = 0;
    this.selfTalkWindowAt = 0;
    this.selfAwakeAt = 0;
    this.lastSnoreAt = 0;
    this.morningWakeAt = 0;
    this.autoState = auto ? '自动睡眠暂定：20 分钟内别亮屏 / 拿起手机' : '';
    this.sleepStatus = auto ? '自动睡眠暂定：识别鼾声 / 咳嗽 / 梦话，20 分钟后确认' :
      '夜间监测中：识别鼾声 / 咳嗽 / 梦话，锁屏继续';
    this.status = auto ? '自动睡眠暂定中…' : '夜间睡眠监测中…';
    log('sleep_ui_start', auto ? 2 : 1);
    log('sleep_ui_parallel', this.recording ? 1 : 0);
    this.autoLog('sleep_ui_parallel', this.recording ? 1 : 0);
    return true;
  }

  async stopSleep(discard: boolean = false, reason: string = ''): Promise<void> {
    if (!this.sleeping) {
      return;
    }
    const wasAuto: boolean = this.sleepAuto;
    if (this.autoAwakeOpen) {
      const ctxW = getContext() as common.UIAbilityContext;
      this.sleepTracker.markAwake(ctxW, this.autoAwakeStart, Date.now());
      this.autoAwakeOpen = false;
      this.autoAwakeStart = 0;
    }
    this.sleeping = false;
    TabNav.markSleeping(false);
    AppStorage.setOrCreate<boolean>('recordSleeping', false);
    // 兜底：旧行为里夜间会和日常录音并行，收尾后日常录音仍挂着，首页卡在
    // 「录音中 624:03」且状态文件不清（build59 实测）。自动睡眠收尾时先正常收掉它。
    // 手动「录音中开睡眠」属于用户当场并行，不动他的录音。
    // 并行态（nightParallel）日常本就该继续，这里不收；互斥态维持旧兜底。
    if (this.recording && wasAuto && !AppFlags.nightParallel) {
      log('sleep_stop_record_cleanup', 1);
      this.autoLog('sleep_stop_record_cleanup', 1);
      await this.stopRecording();
    }
    const ctx = getContext() as common.UIAbilityContext;
    const sharedKeeper: boolean = this.keeperOn && this.keeperRecorder.isRunning();
    const s: SleepSession | undefined = await this.sleepTracker.stop(ctx,
      wasAuto ? this.morningWakeAt : 0);
    this.autoLog('stop', `discard=${discard ? 1 : 0}:reason=${reason}:id=${s?.id ?? ''}:` +
      `events=${s?.events?.length ?? 0}:bytes=${s?.bytes ?? 0}`);
    if (sharedKeeper) {
      // SleepTracker.stop() 已从共享采集上摘掉自己；常驻采集和普通录音继续。
      log('sleep_capture_shared_detach', 1);
    } else if (!this.recording) {
      await this.stopLongTask();
    }
    if (discard) {
      if (s !== undefined) {
        SleepStore.remove(ctx, s);
      }
      // 原来这里静默 6 小时：只要“暂定期被误取消”一次，整夜就再也不会自动开始，
      // 等于用一次误判换一整晚的数据缺失。改成 30 分钟后再评估，
      // 条件（熄屏安静 10 分钟）本身已经足够挡住“还在用手机”。
      this.autoSuppressUntil = Date.now() + AUTO_RETRY_AFTER_CANCEL_MS;
      this.autoGateLast = '';
      this.autoState = '';
      this.sleepStatus = reason !== '' ? `自动睡眠已取消：${reason}` : '自动睡眠已取消';
      this.status = this.sleepStatus;
      log('sleep_auto_cancel', reason);
    } else if (s !== undefined && s.summary !== undefined) {
      const sm: number = Math.floor(s.summary.snoreMs / 60000);
      const ss: number = Math.round((s.summary.snoreMs % 60000) / 1000);
      const st: string = sm > 0 ? `${sm}分${ss}秒` : `${ss}秒`;
      this.sleepStatus = `夜间监测已停：鼾声 ${st} / 咳嗽 ${s.summary.coughCount} 次 / 夜间人声 ${s.summary.talkCount} 段`;
      if (reason !== '') {
        this.sleepStatus = `${this.sleepStatus}（${reason}）`;
      }
    } else {
      this.sleepStatus = s !== undefined
        ? `夜间监测已停：${s.events?.length ?? 0} 个事件 / ${(s.bytes / 1024 / 1024).toFixed(1)}MB`
        : '夜间监测已停';
    }
    if (!discard) {
      this.status = this.recording ? '普通录音继续中…' : this.sleepStatus;
      this.refreshToday();
      setTimeout(() => {
        this.loadNightRhythm();
      }, 1000);
      // SleepAsr 会回写待确认标签；8 秒后再读一次，让首页“N 段声音等确认”尽量与落盘一致。
      setTimeout(() => {
        this.loadNightRhythm();
      }, 8000);
      log('sleep_ui_stop', s !== undefined ? (s.events?.length ?? 0) : 0);
      if (wasAuto) {
        this.autoSuppressUntil = Date.now() + AUTO_SUPPRESS_AFTER_DONE_MS;
        this.autoGateLast = '';
      }
      // 备份交给每日到点任务（Sched.daily），停睡眠不再单独备一份。
      // 收口后就把这一夜的人声转成文字，用户早上打开报告应当直接读到内容，
      // 而不是先看到一个「转写」按钮。串行跑、失败只试一次，不阻塞录音与界面。
      if (s !== undefined && (s.events?.length ?? 0) > 0) {
        const nightId: string = s.id;
        setTimeout(() => {
          SleepAsr.pump(ctx, [s as SleepSession], 1).then((n: number) => {
            log('sleep_asr_after_stop', `${nightId}:${n}`);
          }).catch((e: Error) => {
            log('sleep_asr_after_stop_error', `${nightId}:${e.message}`);
          });
        }, 1500);
      }
    } else if (this.recording) {
      this.status = '普通录音继续中…';
    }
    this.sleepAuto = false;
    this.autoConfirmed = false;
    this.autoArmed = false;
    this.autoTentativeAt = 0;
    this.autoArmAt = 0;
    this.autoUnplugAt = 0;
    this.morningWakeAt = 0;
    this.autoStarting = false;
    this.autoState = this.recording ? '普通录音中：睡眠监测已停' : '';
    // #190：新结束的一夜立即成为作息学习样本（原版 Flow 在 Ready 后重算自动窗口）。
    NightAuto.refresh(ctx);
    this.nightWindowLabel = NightAuto.currentLabel();
    if (this.autoSleepOn && !this.keeperOn) {
      setTimeout(() => {
        this.startKeeper();
      }, 1000);
    } else if (!this.autoSleepOn && this.keeperOn && !this.recording) {
      await this.stopKeeper();
      await this.stopLongTask();
    }
    if (!this.recording) {
      this.createWorker();
      this.stopVitals();
    }
    if (!this.recording && !this.sleeping) {
      this.stopMotionSensor();
    }
    // 自动睡眠正常收口（早上起床结束）后，按「启动即录」口径把日常录音自动带回来：
    // 以前这里只兜底常驻采集，日常 ASR 消费者不挂，首页停在待机，要手动点开始。
    // 置 pendingAutoStart，worker ready 后由现有回调链路 startRecording；暂停/停录时段
    // 内不自动起（startRecording 内部二次拦截）。手动并行（wasAuto=false）不动用户录音。
    const resumeBlockedPause: boolean = Pause.active();
    const resumeBlockedQuiet: boolean = Quiet.active(Date.now()) !== null;
    if (wasAuto && this.autoSleepOn && !this.recording &&
      !resumeBlockedPause && !resumeBlockedQuiet) {
      this.pendingAutoStart = true;
    }
    if (wasAuto) {
      // 晨起自检要能区分“没恢复”是被暂停/停录时段拦住，还是恢复链路本身没触发。
      this.autoLog('resume_eval', `autoSleep=${this.autoSleepOn ? 1 : 0}:rec=${this.recording ? 1 : 0}:` +
        `pause=${resumeBlockedPause ? 1 : 0}:quiet=${resumeBlockedQuiet ? 1 : 0}:` +
        `pending=${this.pendingAutoStart ? 1 : 0}`);
    }
  }

  async stopRecording(): Promise<void> {
    if (!this.recording) {
      return;
    }
    this.recording = false;
    TabNav.markRecording(false);
    this.vadSpeech = false;
    AppStorage.setOrCreate<boolean>('homeVadActive', false);
    AppStorage.setOrCreate<number>('homeMicLevel', 0);
    this.stopVitals();
    this.clearState();
    const stopped: Recorder = this.recorder;
    const sink: PcmSink | undefined = this.currentSink;
    if (this.recordingShared) {
      // 只摘普通录音这个消费者；常驻采集和睡眠检测继续跑。
      stopped.removeSink(sink);
      log('record_capture_shared_detach', 1);
    } else {
      stopped.removeSink(sink);
      await stopped.release();
    }
    this.currentSink = undefined;
    this.recordingShared = false;
    if (this.workerInstance) {
      const msg: CtrlMsg = { msgType: 'stop' };
      this.workerInstance.postMessage(msg);
    }
    if (!this.keeperOn && !this.sleeping) {
      await this.stopLongTask();
    }
    if (this.autoSleepOn && !this.keeperOn) {
      setTimeout(() => {
        this.startKeeper();
      }, 1000);
    } else if (!this.autoSleepOn && this.keeperOn && !this.sleeping) {
      await this.stopKeeper();
      await this.stopLongTask();
    }
    const samples: number = stopped.totalSamples();
    if (!this.stoppedSeen) {
      this.status = `收尾中…（采集 ${(samples / SAMPLE_RATE_HZ).toFixed(1)}s）`;
    }
    if (!this.sleeping) {
      this.autoState = this.autoSleepOn ? '自动睡眠待机：熄屏后自动进入' : '';
      this.stopMotionSensor();
    }
    log('record_stop_samples', samples);
    this.publishWidget(true);
  }

  private writeState(ctx: common.UIAbilityContext): void {
    try {
      const f: fileIo.File = fileIo.openSync(this.statePath,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      const body: string = JSON.stringify({
        session: this.store.dir,
        startedAt: this.startMs,
        mode: this.mode,
      } as RecordingState);
      fileIo.writeSync(f.fd, body);
      fileIo.closeSync(f);
      log('state_written', this.mode);
    } catch (e) {
      const err = e as BusinessError;
      log('state_write_error', `${err.code}:${err.message}`);
    }
  }

  private clearState(): void {
    try {
      if (fileIo.accessSync(this.statePath)) {
        fileIo.unlinkSync(this.statePath);
      }
      log('state_cleared', 1);
    } catch (e) {
      const err = e as BusinessError;
      log('state_clear_error', `${err.code}:${err.message}`);
    }
  }

  private startVitals(ctx: common.UIAbilityContext): void {
    this.stopVitals();
    this.hbSeq = 0;
    this.lastHbAt = 0;
    this.watchdogCount = 0;
    this.hbTimer = setInterval(() => {
      this.heartbeat(ctx);
    }, 60000);
    this.wdTimer = setInterval(() => {
      this.watchdogTick();
    }, 10000);
    log('vitals_start', 1);
  }

  private stopVitals(): void {
    if (this.hbTimer !== -1) {
      clearInterval(this.hbTimer);
      this.hbTimer = -1;
    }
    if (this.wdTimer !== -1) {
      clearInterval(this.wdTimer);
      this.wdTimer = -1;
    }
  }

  private heartbeat(ctx: common.UIAbilityContext): void {
    if (!this.recording) {
      return;
    }
    const hbNow: number = Date.now();
    if (this.lastHbAt > 0 && hbNow - this.lastHbAt > 180000) {
      // #248：进程被系统冻结后回来时，把断档时长留进 auto.log（昨晚 7.6 小时事件此前只能靠外部对比才发现）。
      const gap: number = hbNow - this.lastHbAt;
      log('hb_gap_ms', gap);
      this.autoLog('hb_gap_ms', gap);
    }
    this.lastHbAt = hbNow;
    this.hbSeq += 1;
    let soc: number = -1;
    let charging: number = -1;
    let screenOn: number = -1;
    let pmode: number = -1;
    try {
      soc = batteryInfo.batterySOC;
      charging = batteryInfo.chargingStatus;
    } catch (e) {
      // 电量取不到不阻塞心跳
    }
    try {
      screenOn = power.isActive() ? 1 : 0;
      pmode = power.getPowerMode();
    } catch (e) {
      // 电源状态取不到不阻塞心跳
    }
    this.mode = this.currentMode();
    const row: string = JSON.stringify({
      at: Date.now(),
      seq: this.hbSeq,
      running: this.recording,
      session: this.store.dir,
      samples: this.recorder.totalSamples(),
      reads: this.recorder.readCalls(),
      buffered: this.recorder.bufferedSamples(),
      overrun: this.recorder.overrunCount(),
      soc: soc,
      charging: charging,
      mode: this.mode,
      watchdog: this.watchdogCount,
      bg: this.longTaskOn,
      screen: screenOn,
      pmode: pmode,
    } as HeartbeatRow);
    try {
      const path: string = `${ctx.filesDir}/heartbeats.jsonl`;
      const f: fileIo.File = fileIo.openSync(path,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.APPEND);
      fileIo.writeSync(f.fd, `${row}\n`);
      fileIo.closeSync(f);
      log('hb_seq', this.hbSeq);
      this.keepAlive = `充电${charging === 1 ? '中' : '否'} · 屏幕${screenOn === 1 ? '亮' : '灭'} · 后台任务${this.longTaskOn ? '在' : '缺'} · 看门狗${this.watchdogCount}`;
      log('hb_samples', this.recorder.totalSamples());
      log('hb_bg', this.longTaskOn ? 1 : 0);
    } catch (e) {
      const err = e as BusinessError;
      log('hb_error', `${err.code}:${err.message}`);
    }
  }

  private watchdogTick(): void {
    if (!this.recording) {
      return;
    }
    const idleMs: number = Date.now() - this.lastPcmAt;
    if (Runtime.bgTaskLost) {
      Runtime.bgTaskLost = false;
      this.resetLongTaskState();
      log('watchdog_bg_lost', 1);
      this.autoLog('watchdog_bg_lost', 1);
    }
    if (!this.longTaskOn) {
      log('watchdog_bg_missing', 1);
      this.requestLongTask();
    } else if (this.longTaskModes !== this.desiredLongTaskModes().join(',')) {
      // 兜底：位置开关/系统授权变化没有触发 AppStorage 通知时，也在下一轮看门狗同步模式。
      log('watchdog_bg_mode_sync', `${this.longTaskModes}->${this.desiredLongTaskModes().join(',')}`);
      this.syncLongTaskModes().catch((e: Error) => {
        log('bg_sync_error', e.message);
      });
    }
    if (idleMs > 12000) {
      this.watchdogCount += 1;
      log('watchdog_mic_stall_ms', idleMs);
      if (this.recordingShared) {
        // 共享采集上还挂着睡眠检测，不能像独占录音那样 release/rebuild；
        // 由常驻采集自身的重连策略处理，避免把夜间会话一起打断。
        log('watchdog_mic_shared_stall', this.watchdogCount);
        return;
      }
      const sink: PcmSink | undefined = this.currentSink;
      if (sink) {
        this.recorder.release().then(() => {
          return this.recorder.init();
        }).then(() => {
          return this.recorder.start(sink);
        }).then(() => {
          this.lastPcmAt = Date.now();
          log('watchdog_mic_restarted', this.watchdogCount);
        }).catch((e: BusinessError) => {
          log('watchdog_mic_restart_error', `${e.code}:${e.message}`);
        });
      }
    }
  }

  private switchTier(): void {
    if (this.recording) {
      return;
    }
    this.tier = this.tier === TIER_SMALL_ZH ? TIER_SENSE_VOICE : TIER_SMALL_ZH;
    Runtime.tier = this.tier;
    const ctx = getContext() as common.UIAbilityContext;
    Settings.saveTier(ctx, this.tier);
    this.segments = [];
    this.lastText = '';
    this.workerInstance?.terminate();
    this.workerInstance = undefined;
    this.spkWorker?.terminate();
    this.spkWorker = undefined;
    this.createWorker();
    log('ui_switch_tier', this.tier);
  }

  private async runSelftest(): Promise<void> {
    this.status = '自测：播放样例并录音…';
    await this.startRecording();
    if (!this.recording) {
      return;
    }
    try {
      // 连播 N 遍、间隔 1.5s：N=2 验证「录音中实时出段」；N 大用于长会话压测
      const loops: number = Runtime.selftestLoop;
      for (let i = 0; i < loops; i++) {
        if (i > 0) {
          await new Promise<void>((resolve) => {
            setTimeout(() => {
              resolve();
            }, 1500);
          });
        }
        await this.playOnce();
      }
    } catch (e) {
      const err = e as BusinessError;
      log('selftest_error', `${err.code}:${err.message}`);
    }
    await this.stopRecording();
  }

  private playOnce(): Promise<void> {
    return new Promise<void>((resolve) => {
      const ctx = getContext() as common.UIAbilityContext;
      // 走统一播放器：自测回放也不能自建 AVPlayer，否则"任何时刻只有一个在响"守不住。
      Player.playRawFile(ctx, 'b5-a1.wav', () => {
        resolve();
      }).then((ok: boolean) => {
        if (!ok) {
          log('selftest_player_error', 'raw open failed');
          resolve();
        }
      }).catch((e: BusinessError) => {
        log('selftest_error', `${e.code}:${e.message}`);
        resolve();
      });
    });
  }

  /**
   * 录音中打个点（对齐原版 source=Recording）。
   * 点什么就记当前时刻，前后各留 2 分钟 / 1 分钟；整理时这段原话写得更细。
   */
  private markNow(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const at: number = Date.now();
    const rec: MarkRec | undefined = Marks.add(ctx, at, '', MARK_SRC_RECORDING);
    if (rec === undefined) {
      promptAction.showToast({ message: '没记上：标记文件写不进去' });
      return;
    }
    const n: number = Marks.ofDay(Marks.load(ctx), Marks.dayOf(at)).length;
    promptAction.showToast({ message: `已打点 ${fmtClock(at)}，今天第 ${n} 个` });
    log('mark_now', `${at}:${n}`);
  }

  /** 当前时段（只供状态落盘/心跳记录，不参与首页状态文案）。 */
  private currentMode(): string {
    const h: number = new Date().getHours();
    return (h >= 23 || h < 7) ? 'night' : 'day';
  }

  /** 首页状态胶囊文案（对齐原版 OverviewCard 的 HeadRow：专题优先，其次暂停/聆听/停止）。 */
  private heroStateText(): string {
    if (this.topicId > 0) {
      return this.topicHomeTitleUi();
    }
    if (this.pauseUntilUi > 0) {
      return `已暂停，${fmtHm(this.pauseUntilUi)} 恢复`;
    }
    return (this.recording || this.sleeping) ? '正在聆听' : '没在聆听';
  }

  /** 原版 topicHomeTitle：会议专题 · 23/60 分；暂停中带「已暂停」。 */
  private topicHomeTitleUi(): string {
    const now: number = Date.now();
    const start: number = this.topicStartAt > 0 ? this.topicStartAt : now;
    const m: number = Math.max(0, Math.floor((now - start) / 60000));
    const name: string = this.topicName.trim() !== '' ? this.topicName : `${this.topicKind}专题`;
    let planned: number = 0;
    if (this.topicPlanned > 0) {
      planned = this.topicPlanned;
    } else if (this.topicEndAt > start) {
      planned = Math.max(1, Math.floor((this.topicEndAt - start) / 60000));
    }
    const time: string = planned > 0 ? `${m}/${planned} 分`
      : (m < 60 ? `${m} 分` : `${Math.floor(m / 60)} 小时 ${m % 60} 分`);
    let out: string = `${name} · ${this.topicSt === ST_PAUSED ? '已暂停 · ' : ''}${time}`;
    if (this.topicBusy) {
      out += ' · 整理中';
    }
    return out;
  }

  private toggleRhythm(): void {
    // #235 对齐原版 RhythmCard：animateContentSize(spring(MediumLow)) + 箭头 spring 旋转。
    this.getUIContext().animateTo({ duration: 220, curve: Curve.FastOutSlowIn }, () => {
      this.rhythmCollapsed = !this.rhythmCollapsed;
    });
    Settings.saveRhythmCollapsed(getContext() as common.UIAbilityContext, this.rhythmCollapsed);
  }

  /** 主题切换后重画吃字符串颜色的 Canvas（规则箭头/搜索放大镜）。 */
  onThemeTick(): void {
    try {
      this.drawRhythmFold();
    } catch (e) {
    }
    try {
      this.drawSearchIcon();
    } catch (e) {
    }
  }

  /** 原版 SearchButton 的放大镜图标：18vp 圆 + 圆头斜柄，颜色取当前主题强调色。 */
  private drawSearchIcon(): void {
    const c: CanvasRenderingContext2D = this.searchCtx;
    c.clearRect(0, 0, 18, 18);
    c.strokeStyle = ThemeManager.hex('primary');
    c.lineWidth = 2.2;
    c.lineCap = 'round';
    c.beginPath();
    c.arc(7.4, 7.4, 4.6, 0, Math.PI * 2);
    c.stroke();
    c.beginPath();
    c.moveTo(11.0, 11.0);
    c.lineTo(15.4, 15.4);
    c.stroke();
  }

  /** 状态胶囊里的细箭头：画成向下，专题中通过 rotate(-90) 转成向右。 */
  private drawHeroChev(): void {
    const c: CanvasRenderingContext2D = this.heroChevCtx;
    c.clearRect(0, 0, 12, 12);
    c.strokeStyle = '#D9FFFFFF';
    c.lineWidth = 1.6;
    c.lineCap = 'round';
    c.lineJoin = 'round';
    c.beginPath();
    c.moveTo(3.2, 4.4);
    c.lineTo(6, 7.2);
    c.lineTo(8.8, 4.4);
    c.stroke();
  }

  /** 原版 FoldButton 的箭头：Canvas 12vp（约原版 10vp 视觉），细箭头、圆头圆角、描边 1.8vp、主色。 */
  private drawRhythmFold(): void {
    const c: CanvasRenderingContext2D = this.foldCtx;
    c.clearRect(0, 0, 12, 12);
    c.strokeStyle = ThemeManager.hex('primary');
    c.lineWidth = 1.8;
    c.lineCap = 'round';
    c.lineJoin = 'round';
    c.beginPath();
    c.moveTo(1.8, 4.2);
    c.lineTo(6, 8.4);
    c.lineTo(10.2, 4.2);
    c.stroke();
  }

  /** 主卡专题态「结束」两段确认：4 秒未再点自动收回（对齐原版 4 秒回退）。 */
  private heroTopicEndClick(): void {
    if (this.topicBusy) {
      return;
    }
    if (this.topicEndArm) {
      this.topicEndArm = false;
      this.topicFinish();
      return;
    }
    this.topicEndArm = true;
    setTimeout(() => {
      if (this.topicEndArm) {
        this.topicEndArm = false;
      }
    }, 4000);
  }

  /**
   * 今日总览（对齐原版 OverviewCard.kt）：
   * 状态胶囊 + 右侧圆钮（暂停/播放/开始聆听）+ 统计行 + 分隔线 + 整理状态行（现在整理）+ 模型胶囊。
   * 原版没有大号计时器和长条停止按钮；本应用保留「打点」（原版在通知栏/桌面卡片）。
   */
  @Builder
  recordHero() {
    Column() {
      // ---------- 状态行：左状态胶囊（点击进专题页），无专题时中间声波，右边控制；专题中右边换成 ★/暂停/结束 ----------
      Row({ space: 4 }) {
        Row({ space: 6 }) {
          Row()
            .width(8).height(8).borderRadius(4).backgroundColor('#FFFFFF')
            .opacity(this.active || this.topicId > 0 ? 1 : 0.45)
          Text(this.heroStateText())
            .fontSize(16).fontWeight(FontWeight.Medium).fontColor('#FFFFFF')
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
            .constraintSize({ maxWidth: this.topicId > 0 ? 142 : 150 })
          Canvas(this.heroChevCtx)
            .width(12).height(12)
            .rotate({ angle: this.topicId > 0 ? -90 : 0 })
            .onReady(() => {
              this.drawHeroChev();
            })
        }
        .height(34)
        .padding({ left: 12, right: 9, top: 4, bottom: 4 })
        .borderRadius(17)
        .backgroundColor('#26FFFFFF')
        .border({ width: 0.8, color: '#80FFFFFF' })
        .alignItems(VerticalAlign.Center)
        .clickEffect(AppMotion.press())
        .onClick(() => {
          // 按用户要求：点状态胶囊直接进专题页；原版无专题时是开聆听面板，这里不做。
          ShellNav.requestMemory({ goTab: 5 });
        })

        if (this.topicId <= 0) {
          Row() {
            HomeWave({ visible: this.active })
          }
          .layoutWeight(1)
          .height(22)
          .margin({ left: 4, right: 4 })
          .hitTestBehavior(HitTestMode.Transparent)
          if (this.recording && !this.sleeping) {
            Button('打点')
              .height(36).fontSize(12).fontWeight(FontWeight.Medium)
              .padding({ left: 12, right: 12 })
              .backgroundColor('#26FFFFFF').fontColor('#FFFFFF').borderRadius(18)
              .border({ width: 0.8, color: '#66FFFFFF' })
              .onClick(() => {
                this.markNow();
              })
          }
          if (this.pauseUntilUi > 0) {
            Button('▶')
              .width(36).height(36).fontSize(14).fontWeight(FontWeight.Bold).padding(0)
              .backgroundColor('#FFFFFF').fontColor('#D2511F').borderRadius(18)
              .onClick(() => {
                const ctx = getContext() as common.UIAbilityContext;
                Pause.clear(ctx);
                this.syncPauseUi();
                this.widgetStart(ctx);
              })
          } else if (this.recording) {
            Button('❚❚')
              .width(36).height(36).fontSize(11).fontWeight(FontWeight.Bold).padding(0)
              .backgroundColor('#33FFFFFF').fontColor('#FFFFFF').borderRadius(18)
              .onClick(() => {
                this.widgetPause(getContext() as common.UIAbilityContext);
              })
          } else {
            Button('开始聆听')
              .height(36).fontSize(12).fontWeight(FontWeight.Medium)
              .padding({ left: 12, right: 12 })
              .backgroundColor('#FFFFFF').fontColor('#D2511F').borderRadius(18)
              .onClick(() => {
                this.startRecording(true);
              })
          }
        } else {
          Blank()
          // 专题进行中：★ 记一下（带重点数角标）、暂停/继续、结束（二段确认 4 秒回退）
          Stack({ alignContent: Alignment.TopEnd }) {
            Row() {
              Text('★').fontSize(15).fontColor('#FFFFFF')
            }
            .width(36).height(36).justifyContent(FlexAlign.Center)
            .backgroundColor('#33FFFFFF').borderRadius(18)
            .border({ width: 0.8, color: '#66FFFFFF' })
            if (this.topicMarks > 0) {
              Text(this.topicMarks > 99 ? '99+' : `${this.topicMarks}`)
                .fontSize(9).fontColor('#FFFFFF').fontWeight(FontWeight.Bold)
                .constraintSize({ minWidth: 15 }).height(15)
                .padding({ left: 3, right: 3 })
                .textAlign(TextAlign.Center)
                .backgroundColor('#D9482A').borderRadius(8)
                .offset({ x: 3, y: -3 })
            }
          }
          .clickEffect(AppMotion.press())
          .onClick(() => {
            if (!this.topicBusy) {
              this.topicMark();
            }
          })
          Row() {
            Text(this.topicSt === ST_PAUSED ? '▶' : '❚❚')
              .fontSize(this.topicSt === ST_PAUSED ? 13 : 11)
              .fontWeight(FontWeight.Bold).fontColor('#FFFFFF')
          }
          .width(36).height(36).justifyContent(FlexAlign.Center)
          .backgroundColor('#33FFFFFF').borderRadius(18)
          .border({ width: 0.8, color: '#66FFFFFF' })
          .opacity(this.topicBusy ? 0.5 : 1)
          .clickEffect(AppMotion.press())
          .onClick(() => {
            if (!this.topicBusy) {
              this.topicPauseResume();
            }
          })
          Text(this.topicEndArm ? '确定结束？' : '结束')
            .fontSize(12).fontWeight(FontWeight.Medium).fontColor('#FFFFFF')
            .maxLines(1).padding({ left: 12, right: 12, top: 8, bottom: 8 })
            .backgroundColor(this.topicEndArm ? '#CC3A22' : '#33FFFFFF')
            .borderRadius(18)
            .animation(AppMotion.colorParam())
            .opacity(this.topicBusy ? 0.5 : 1)
            .clickEffect(AppMotion.press())
            .onClick(() => {
              this.heroTopicEndClick();
            })
        }
      }
      .width('100%')
      .constraintSize({ minHeight: 36 })
      .alignItems(VerticalAlign.Center)

      if (this.topicId > 0 && this.topicDue && !this.topicBusy) {
        Row({ space: 8 }) {
          Text('还有 5 分钟结束').fontSize(11).fontColor('#E6FFFFFF')
          Text('延长 30 分钟')
            .fontSize(11).fontWeight(FontWeight.Medium).fontColor('#D2511F')
            .padding({ left: 10, right: 10, top: 4, bottom: 4 })
            .backgroundColor('#F2FFFFFF').borderRadius(12)
            .onClick(() => {
              this.topicExtend();
            })
        }
        .width('100%')
        .margin({ top: 8 })
        .alignItems(VerticalAlign.Center)
      }
      if (this.topicId > 0 && this.topicMsg !== '') {
        Text(this.topicMsg)
          .fontSize(11).fontColor('#E6FFFFFF').maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .width('100%').margin({ top: 6 })
      }

      Row().height(10)
      this.todayStatRow()

      Row().height(10)
      Divider().color('#4DFFFFFF').strokeWidth(0.5)
      Row().height(8)

      // ---------- 整理行（原版 DigestRow）：真实状态/进度 + 「现在整理」+ 模型胶囊 ----------
      Row({ space: 6 }) {
        Column({ space: 2 }) {
          Text(this.heroDigestStatus)
            .fontSize(12).fontColor('#D9FFFFFF')
            .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
            .width('100%')
          if (this.heroDigestDetail !== '') {
            Text(this.heroDigestDetail)
              .fontSize(11).fontColor('#CFFFFFFF')
              .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
              .width('100%')
          }
        }
        .layoutWeight(1)
        .alignItems(HorizontalAlign.Start)
        .onClick(() => {
          if (this.heroStatusLink) {
            ShellNav.requestSettingsPage('transcript');
          }
        })

        if (this.heroHasKey) {
          Row({ space: 4 }) {
            if (this.heroDigestBusy) {
              LoadingProgress().width(12).height(12).color('#D2511F')
            }
            Text(this.heroDigestAction)
              .fontSize(12).fontWeight(FontWeight.Medium).fontColor('#D2511F').maxLines(1)
          }
          .height(32)
          .padding({ left: 12, right: 12 })
          .backgroundColor('#FFFFFF').borderRadius(16)
          .alignItems(VerticalAlign.Center)
          .clickEffect(AppMotion.press())
          .onClick(() => {
            this.runDigestNow();
          })
        }

        Text(`${this.llmPillLabel()} ›`)
          .height(32).fontSize(11)
          .fontWeight(this.heroHasKey ? FontWeight.Medium : FontWeight.Bold)
          .fontColor(this.heroHasKey ? '#FFFFFF' : '#D2511F')
          .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
          .constraintSize({ maxWidth: 104 })
          .padding({ left: 12, right: 12 })
          .backgroundColor(this.heroHasKey ? '#26FFFFFF' : '#FFFFFF')
          .borderRadius(16)
          .textAlign(TextAlign.Center)
          .clickEffect(AppMotion.press())
          .onClick(() => {
            ShellNav.requestSettingsPage('model');
          })
      }
      .width('100%')
      .alignItems(VerticalAlign.Center)

      if (this.heroDigestRetry && this.heroHasKey) {
        Row() {
          Text(this.heroDigestStatus.indexOf('余额') >= 0 || this.heroDigestStatus.indexOf('额度') >= 0
            ? '去模型设置看看 ›' : '检查整理模型的密钥 ›')
            .fontSize(11).fontWeight(FontWeight.Medium).fontColor('#FFFFFF')
            .padding({ left: 12, right: 12, top: 5, bottom: 5 })
            .backgroundColor('#26FFFFFF').borderRadius(14)
            .clickEffect(AppMotion.press())
            .onClick(() => {
              ShellNav.requestSettingsPage('model');
            })
        }
        .width('100%').margin({ top: 8 })
      }
    }
    .width('100%')
    .padding({ left: 18, right: 18, top: 14, bottom: 12 })
    .borderRadius(26)
    .linearGradient({ angle: 135, colors: [['#F59048', 0.0], ['#E5672C', 0.58], ['#CF4A1E', 1.0]] })
    .border({ width: 1, color: '#33FFFFFF' })
    .shadow({ radius: 18, color: '#26E2632A', offsetX: 0, offsetY: 10 })
    .alignItems(HorizontalAlign.Start)
  }

  /**
   * 首页统计行（对齐原版 OverviewCard.StatRow）：人声 · 事件。
   * 屏幕时间在鸿蒙没有等价系统能力，按原版 screenMinutes=null 只出两项，
   * 绝不拿本应用自身前台时长冒充屏幕时间。人声口径见 WidgetStat.speechMsToday。
   */
  @Builder
  todayStatRow() {
    Row({ space: 36 }) {
      Column({ space: 3 }) {
        Row({ space: 3 }) {
          ForEach(WidgetStat.speechParts(this.speechMs), (p: SpeechPart) => {
            Text(p.text)
              .fontSize(p.unit ? 12 : 24)
              .fontWeight(p.unit ? FontWeight.Regular : FontWeight.Bold)
              .fontColor('#FFFFFF')
          }, (p: SpeechPart, idx: number) => `${idx}_${p.text}`)
        }.alignItems(VerticalAlign.Bottom)
        Text('人声').fontSize(11).fontColor('#CFFFFFFF')
      }.alignItems(HorizontalAlign.Start)

      Column({ space: 3 }) {
        Row({ space: 3 }) {
          Text(`${this.todayEventCount}`)
            .fontSize(24).fontWeight(FontWeight.Bold).fontColor('#FFFFFF')
          Text('件').fontSize(12).fontColor('#DFFFFFFF')
        }.alignItems(VerticalAlign.Bottom)
        Text('事件').fontSize(11).fontColor('#CFFFFFFF')
      }.alignItems(HorizontalAlign.Start)
    }.width('100%')
  }

  /** 原版 Section("待确认", trailing = Text("N 条"))：右侧只给条数，不放批量按钮。 */
  @Builder
  confirmHeader() {
    Row({ space: 8 }) {
      Text('待确认').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
      Blank()
      Text(`${this.pendingTodoList.length + this.thingPendAll} 条`)
        .fontSize(12).fontColor(AppColors.sub)
    }.width('100%').padding({ left: 4, right: 4 }).alignItems(VerticalAlign.Center)
  }

  /** 待确认横滑卡：待办与寻物按时间倒序混排，一屏两张横滑（对齐原版 PendingCarousel）。 */
  @Builder
  pendingRail() {
    Column({ space: 8 }) {
      this.confirmHeader()
      Scroll() {
        Row({ space: 12 }) {
          ForEach(this.pendingRows(), (row: HomePendingRow) => {
            if (row.isThing && row.thing !== undefined) {
              this.thingRailCard(row.thing);
            } else if (row.todo !== undefined) {
              this.todoRailCard(row.todo);
            }
          }, (row: HomePendingRow) => row.key)
        }
        .padding({ left: 2, right: 2, top: 2, bottom: 4 })
      }
      .scrollable(ScrollDirection.Horizontal)
      .scrollBar(BarState.Off)
      .width('100%')
      .align(Alignment.Start)
      .onAreaChange((_oldArea: Area, newArea: Area) => {
        const w: number = newArea.width as number;
        if (w > 0) {
          const next: number = Math.max(150, (w - 12) / 2);
          if (Math.abs(next - this.homeCardW) > 0.5) {
            this.homeCardW = next;
          }
        }
      })
    }
    .width('100%')
    .alignItems(HorizontalAlign.Start)
  }

  /** 原版 PendingCard：浅橙底 + 顶行分类 Chip / 右上到期 + 固定两行正文 + 底部等宽胶囊。 */
  @Builder
  todoRailCard(it: TodoItem) {
    Column() {
      Column({ space: 8 }) {
        Row({ space: 6 }) {
          Text(it.category === '待办'
            ? (it.kind !== '' ? `待办 · ${it.kind}` : '待办')
            : (it.category !== '' ? it.category : '待办'))
            .fontSize(11).fontWeight(FontWeight.Medium)
            .fontColor(homeCatColor(it.category !== '' ? it.category : '待办'))
            .backgroundColor(homeCatBg(it.category !== '' ? it.category : '待办'))
            .padding({ left: 8, right: 8, top: 3, bottom: 3 }).borderRadius(12)
            .maxLines(1)
          Blank()
          if (it.due !== '') {
            Text(it.due).fontSize(10).fontColor(AppColors.primary)
              .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
              .constraintSize({ maxWidth: 82 })
          }
        }.width('100%').alignItems(VerticalAlign.Center)
        Text(it.content)
          .fontSize(14).fontColor(AppColors.text).lineHeight(19)
          .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
          .constraintSize({ minHeight: 38 }).width('100%')
      }.width('100%').alignItems(HorizontalAlign.Start)
      .onClick(() => {
        this.editTodoHome(it);
      })

      Row({ space: 8 }) {
        Button('忽略')
          .layoutWeight(1).height(30).fontSize(12).padding(0)
          .backgroundColor(AppColors.card).fontColor(AppColors.primary).borderRadius(15)
          .onClick(() => {
            this.ignoreHome(it);
          })
        Button(it.category === '约定' ? '记下' : '接受')
          .layoutWeight(1).height(30).fontSize(12).fontWeight(FontWeight.Medium).padding(0)
          .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(15)
          .onClick(() => {
            this.acceptHome(it);
          })
      }.width('100%').margin({ top: 10 })
    }
    .width(this.homeCardW).constraintSize({ minHeight: 152 })
    .justifyContent(FlexAlign.SpaceBetween)
    .padding({ left: 14, right: 14, top: 12, bottom: 12 })
    .backgroundColor(AppColors.primarySoft)
    .borderRadius(18)
    .alignItems(HorizontalAlign.Start)
  }

  /** 原版 ThingPendingCard：浅橙底 + 寻物 Chip / 右上时间 + 正文 + 忽略·记下（或 新的一样·是）。 */
  @Builder
  thingRailCard(p: ThingPending) {
    Column() {
      Column({ space: 8 }) {
        Row({ space: 6 }) {
          Text('寻物')
            .fontSize(11).fontWeight(FontWeight.Medium).fontColor(homeCatColor('寻物'))
            .backgroundColor(homeCatBg('寻物'))
            .padding({ left: 8, right: 8, top: 3, bottom: 3 }).borderRadius(12)
          Blank()
          Text(Things.stamp(p.rec.at)).fontSize(10).fontColor(AppColors.primary).maxLines(1)
        }.width('100%').alignItems(VerticalAlign.Center)
        Column({ space: 2 }) {
          Text(Things.cardLine(p.rec))
            .fontSize(14).fontColor(AppColors.text).lineHeight(19)
            .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
            .constraintSize({ minHeight: 38 }).width('100%')
          if (p.sameAsName !== '') {
            Text(`是之前的「${p.sameAsName}」吗？`)
              .fontSize(12).fontColor(AppColors.sub).maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis }).width('100%')
          }
        }.width('100%').alignItems(HorizontalAlign.Start)
      }.width('100%').alignItems(HorizontalAlign.Start)
      .onClick(() => {
        ShellNav.requestMemory({ goTab: 4 });
      })

      Row({ space: 8 }) {
        if (p.sameAsName !== '') {
          Button('新的一样')
            .layoutWeight(1).height(30).fontSize(12).padding(0)
            .backgroundColor(AppColors.card).fontColor(AppColors.primary).borderRadius(15)
            .onClick(() => {
              Things.accept(getContext() as common.UIAbilityContext, p.rec.id, undefined, true);
              this.refreshToday();
            })
          Button('是')
            .layoutWeight(1).height(30).fontSize(12).fontWeight(FontWeight.Medium).padding(0)
            .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(15)
            .onClick(() => {
              Things.accept(getContext() as common.UIAbilityContext, p.rec.id, undefined, false);
              this.refreshToday();
            })
        } else {
          Button('忽略')
            .layoutWeight(1).height(30).fontSize(12).padding(0)
            .backgroundColor(AppColors.card).fontColor(AppColors.primary).borderRadius(15)
            .onClick(() => {
              Things.ignore(getContext() as common.UIAbilityContext, p.rec.id);
              this.refreshToday();
            })
          Button('记下')
            .layoutWeight(1).height(30).fontSize(12).fontWeight(FontWeight.Medium).padding(0)
            .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(15)
            .onClick(() => {
              Things.accept(getContext() as common.UIAbilityContext, p.rec.id, undefined, false);
              this.refreshToday();
            })
        }
      }.width('100%').margin({ top: 10 })
    }
    .width(this.homeCardW).constraintSize({ minHeight: 152 })
    .justifyContent(FlexAlign.SpaceBetween)
    .padding({ left: 14, right: 14, top: 12, bottom: 12 })
    .backgroundColor(AppColors.primarySoft)
    .borderRadius(18)
    .alignItems(HorizontalAlign.Start)
  }

  /** 待办与寻物混排（按时间倒序，对齐原版 combinePending 按 at 倒序）。 */
  private pendingRows(): HomePendingRow[] {
    const out: HomePendingRow[] = [];
    for (let i = 0; i < this.pendingTodoList.length; i++) {
      const it: TodoItem = this.pendingTodoList[i];
      const at: number = it.createdAt > 0 ? it.createdAt : 0;
      out.push({
        key: `t_${it.id}_${it.content}_${it.due}`,
        at: at,
        isThing: false,
        todo: it
      });
    }
    for (let i = 0; i < this.thingPend.length; i++) {
      const p: ThingPending = this.thingPend[i];
      out.push({
        key: `p_${p.rec.id}_${p.rec.at}_${p.sameAsName}`,
        at: p.rec.at,
        isThing: true,
        thing: p
      });
    }
    out.sort((a: HomePendingRow, b: HomePendingRow): number => b.at - a.at);
    return out;
  }

  // ===================== 今日节奏（对齐原版 RhythmViews.RhythmCard） =====================

  // ===================== #240 今日节奏环境层（对齐原版 RhythmViews.HourBars / EnvIcons / envHint） =====================

  /** 原版 rememberHourSounds：总开关开且「在卡片和回顾里显示」开时才取当天每小时环境并算连续时段。 */
  private loadRhythmEnv(ctx: common.UIAbilityContext, day: string, speechSec: number[]): void {
    try {
      const st = EnvSound.getSettings(ctx);
      if (!st.enabled || !st.showInSummaries) {
        this.rhythmEnvHours = [];
        this.rhythmEnvSpans = [];
        this.rhythmEnvLit = -1;
        return;
      }
      const hours: EnvHourSound[] = EnvSound.hourly(ctx, day);
      const spans: EnvSpan[] = EnvSound.envSpans(speechSec, hours);
      this.rhythmEnvHours = hours;
      this.rhythmEnvSpans = spans;
      log('rhythm_env_load', `${day}:hours=${hours.length}:spans=${spans.length}${spans.length > 0 ? `:first=${spans[0].tag}:${spans[0].from}-${spans[0].to}:${spans[0].ms}ms` : ''}`);
      if (this.rhythmEnvLit >= spans.length) {
        this.rhythmEnvLit = -1;
      }
      setTimeout(() => {
        this.drawRhythmEnvIcons();
      }, 40);
    } catch (e) {
      this.rhythmEnvHours = [];
      this.rhythmEnvSpans = [];
      this.rhythmEnvLit = -1;
    }
  }

  private rhythmEnvHour(h: number): EnvHourSound | undefined {
    for (let i = 0; i < this.rhythmEnvHours.length; i++) {
      if (this.rhythmEnvHours[i].hour === h) {
        return this.rhythmEnvHours[i];
      }
    }
    return undefined;
  }

  private hourEnvSounds(h: number): string[] {
    const e: EnvHourSound | undefined = this.rhythmEnvHour(h);
    return e === undefined ? [] : e.sounds;
  }

  /** 有特别声音时柱子整体让出顶上 6vp 放 4vp 小圆点（原版 head）。 */
  private rhythmEnvHead(): number {
    for (let i = 0; i < this.rhythmEnvHours.length; i++) {
      if (this.rhythmEnvHours[i].sounds.length > 0) {
        return 6;
      }
    }
    return 0;
  }

  private rhythmBarArea(): number {
    return 44 - this.rhythmEnvHead();
  }

  private hourIndexes(): number[] {
    const a: number[] = [];
    for (let i = 0; i < 24; i++) {
      a.push(i);
    }
    return a;
  }

  private hourSpeech(h: number): number {
    return h >= 0 && h < this.rhythmSpeechSec.length ? this.rhythmSpeechSec[h] : 0;
  }

  private hourMedia(h: number): number {
    return h >= 0 && h < this.rhythmMediaSec.length ? this.rhythmMediaSec[h] : 0;
  }

  private hourTotal(h: number): number {
    return this.hourSpeech(h) + this.hourMedia(h);
  }

  private hourPeakTotal(): number {
    let m: number = 1;
    for (let h = 0; h < 24; h++) {
      const t: number = this.hourTotal(h);
      if (t > m) {
        m = t;
      }
    }
    return m;
  }

  private hourBarH(h: number): number {
    const area: number = this.rhythmBarArea();
    const t: number = this.hourTotal(h);
    if (t <= 0) {
      return Math.round(area * 0.06 * 10) / 10;
    }
    const r: number = t / this.hourPeakTotal();
    const c: number = r < 0.12 ? 0.12 : (r > 1 ? 1 : r);
    return Math.round(area * c * 10) / 10;
  }

  private miniBarH(h: number): number {
    const t: number = this.hourTotal(h);
    if (t <= 0) {
      return 1;
    }
    const r: number = t / this.hourPeakTotal();
    const c: number = r < 0.12 ? 0.12 : (r > 1 ? 1 : r);
    const v: number = Math.round(16 * c);
    return v < 2 ? 2 : v;
  }

  private nowHour(): number {
    return new Date().getHours();
  }

  private nightDurationText(ms: number): string {
    const total: number = Math.floor(Math.max(0, ms) / 60000);
    const h: number = Math.floor(total / 60);
    const m: number = total % 60;
    if (h <= 0) {
      return `${m}分`;
    }
    return m === 0 ? `${h}小时` : `${h}小时${m}分`;
  }

  /** 只在看“今天”时把昨晚睡眠挂到节奏里；看昨天/前天不拿昨晚睡眠冒充当天。 */
  private activeNight(): NightPoint | null {
    return this.dayOffset === 0 ? this.nightPoint : null;
  }

  private nightChipLabel(): string {
    const n: NightPoint | null = this.activeNight();
    if (n === null) {
      return '';
    }
    return n.sleepMs > 0 ? `🌙 昨晚 ${this.nightDurationText(n.sleepMs)}` : '🌙 昨晚';
  }

  private nightSpans(): NightHomeSpan[] {
    const n: NightPoint | null = this.activeNight();
    return n === null ? [] : NightTrend.homeSpans(n);
  }

  private nightPendingCount(): number {
    const n: NightPoint | null = this.activeNight();
    return n === null ? 0 : n.pending;
  }

  private nightSpanLeft(sp: NightHomeSpan): string {
    const n: NightPoint | null = this.activeNight();
    if (n === null) {
      return '0%';
    }
    const pct: number = (sp.startMs - n.dayMs) / 86400000 * 100;
    return `${Math.max(0, Math.min(100, pct)).toFixed(2)}%`;
  }

  private nightSpanWidth(sp: NightHomeSpan): string {
    const n: NightPoint | null = this.activeNight();
    if (n === null) {
      return '0%';
    }
    const pct: number = (sp.endMs - sp.startMs) / 86400000 * 100;
    return `${Math.max(0.15, Math.min(100, pct)).toFixed(2)}%`;
  }

  /** 某个自然小时的夜间聚合；不足原版 30 分钟睡眠门槛时不画睡眠柱。 */
  private nightHourAt(h: number): NightHomeHour | null {
    if (this.activeNight() === null || h < 0 || h >= this.nightHours.length) {
      return null;
    }
    const item: NightHomeHour = this.nightHours[h];
    return item.sleepMin >= 30 ? item : null;
  }

  /** 原版 HourBars：该小时有睡眠记录（哪怕不足 30 分钟门槛）点柱子进夜间详情。 */
  private hasNightSleepHour(h: number): boolean {
    if (this.activeNight() === null || h < 0 || h >= this.nightHours.length) {
      return false;
    }
    return this.nightHours[h].sleepMin > 0;
  }

  /** 原版 HourBars 普通点击：重设筛选为全部，滚到该小时所在时段组（凌晨/上午/下午/晚上）。 */
  private onRhythmHour(h: number): void {
    if (this.hasNightSleepHour(h)) {
      this.openSleepPage();
      return;
    }
    if (this.hourTotal(h) <= 0) {
      return;
    }
    this.timelineFilter = 'all';
    if (this.rawMode) {
      this.rawMode = false;
      this.rawExpandedKey = '';
    }
    const part: string = homePartForHour(h);
    this.rebuildHomeRows();
    const gs: HomeTimelineGroup[] = this.timelineGroups();
    let gi: number = -1;
    for (let i = 0; i < gs.length; i++) {
      if (gs[i].part === part) {
        gi = i;
        break;
      }
    }
    let target: number = this.homeRowIndexForPart(part, false);
    if (target < 0) {
      target = this.homeTimelineIndex() + 1;
    }
    setTimeout(() => {
      try {
        this.homeScroller.scrollToIndex(target, true);
      } catch (e) {
      }
    }, 30);
    log('rhythm_hour_jump', `${h}:${part}:${gi}`);
  }

  /** 原版 envHint：够画图标的时段说「雨约 N 分钟」，特别声音照说「有敲门」；单种声音只取当前小时段。 */
  private rhythmEnvHint(h: number): string[] {
    const out: string[] = [];
    for (let i = 0; i < this.rhythmEnvSpans.length; i++) {
      const s: EnvSpan = this.rhythmEnvSpans[i];
      if (h >= s.from && h <= s.to) {
        const eh: EnvHourSound | undefined = this.rhythmEnvHour(h);
        const ms: number = eh !== undefined && eh.tagMs[s.tag] !== undefined ? eh.tagMs[s.tag] : 0;
        out.push(`${EnvSoundRules.tagTitle(s.tag)}约 ${Math.floor((ms + 59999) / 60000)} 分钟`);
        break;
      }
    }
    const sounds: string[] = this.hourEnvSounds(h);
    for (let i = 0; i < sounds.length; i++) {
      out.push(`有${EnvSoundRules.soundTitle(sounds[i])}`);
    }
    return out;
  }

  /** 原版长按柱子胶囊：夜间说睡着/鼾声/梦话，否则说话/没有说话，再拼媒体、环境、特别声音。 */
  private showHourTip(h: number): void {
    const talk: number = Math.ceil(this.hourSpeech(h) / 60);
    const media: number = Math.ceil(this.hourMedia(h) / 60);
    let msg: string = `${h} 点 · `;
    const sleepMin: number = this.nightSleepMinutesAt(h);
    if (sleepMin > 0) {
      msg += `睡着 ${sleepMin} 分钟`;
      const snore: number = this.nightSnoreMinutesAt(h);
      if (snore > 0) {
        msg += ` · 鼾声 ${snore} 分钟`;
      }
      if (this.nightHasTalkAt(h)) {
        msg += ' · 有梦话';
      }
      if (talk > 0) {
        msg += ` · 说话 ${talk} 分钟`;
      }
    } else if (talk > 0) {
      msg += `说话 ${talk} 分钟`;
    } else {
      msg += '没有说话';
    }
    if (media > 0) {
      msg += ` · 媒体 ${media} 分钟`;
    }
    const envHints: string[] = this.rhythmEnvHint(h);
    for (let i = 0; i < envHints.length; i++) {
      msg += ` · ${envHints[i]}`;
    }
    promptAction.showToast({ message: msg });
  }

  /** 原版 EnvIcons.spanAt：点到图标旁边一格也算；优先完全落在段内的那一段。 */
  private rhythmEnvSpanAtX(x: number): number {
    const w: number = this.envCanvasW > 0 ? this.envCanvasW : 300;
    let h: number = Math.floor((x / w) * 24);
    if (h < 0) {
      h = 0;
    }
    if (h > 23) {
      h = 23;
    }
    let loose: number = -1;
    for (let i = 0; i < this.rhythmEnvSpans.length; i++) {
      const s: EnvSpan = this.rhythmEnvSpans[i];
      if (h >= s.from && h <= s.to) {
        return i;
      }
      if (h >= s.from - 1 && h <= s.to + 1 && loose < 0) {
        loose = i;
      }
    }
    return loose;
  }

  /** 原版 onEnv：点环境图标筛出这段时间里的事，筛选胶囊写「音乐 9–11 点」。 */
  private pickRhythmEnvSpan(idx: number): void {
    if (idx < 0 || idx >= this.rhythmEnvSpans.length) {
      return;
    }
    const s: EnvSpan = this.rhythmEnvSpans[idx];
    this.rhythmEnvLit = -1;
    this.rawMode = false;
    this.rawExpandedKey = '';
    this.timelineFilter = `env:${s.from}:${s.to}:${s.tag}`;
    this.rebuildHomeRows();
    this.drawRhythmEnvIcons();
    this.scrollToTimelineHeader();
    log('rhythm_env_pick', `${s.tag}:${s.from}-${s.to}:${s.ms}`);
  }

  private litRhythmEnvSpan(x: number): void {
    const idx: number = this.rhythmEnvSpanAtX(x);
    if (idx >= 0 && idx !== this.rhythmEnvLit) {
      this.rhythmEnvLit = idx;
      log('rhythm_env_lit', `${this.rhythmEnvSpans[idx].tag}:${this.rhythmEnvSpans[idx].from}-${this.rhythmEnvSpans[idx].to}`);
      setTimeout(() => {
        this.drawRhythmEnvIcons();
      }, 0);
    }
  }

  private clearRhythmEnvLit(): void {
    if (this.rhythmEnvLit !== -1) {
      this.rhythmEnvLit = -1;
      this.drawRhythmEnvIcons();
    }
  }

  /** 按住环境图标时浮在柱子上方的文字胶囊内容（原版 lit 提示）。 */
  private rhythmEnvLitText(): string {
    if (this.rhythmEnvLit < 0 || this.rhythmEnvLit >= this.rhythmEnvSpans.length) {
      return '';
    }
    const s: EnvSpan = this.rhythmEnvSpans[this.rhythmEnvLit];
    return `${EnvSoundRules.tagTitle(s.tag)} · ${s.from}–${s.to + 1} 点 · 约 ${Math.floor((s.ms + 59999) / 60000)} 分钟`;
  }

  /** 原版 EnvIcons Canvas：24 格排法（格间 2vp），每段在起始柱下画 11vp 细线图标，跨小时向右拖淡线。 */
  private drawRhythmEnvIcons(): void {
    try {
      const c: CanvasRenderingContext2D = this.envCtx;
      let width: number = this.envCanvasW;
      if (width <= 0 && c.width > 0) {
        width = c.width;
        this.envCanvasW = width;
      }
      if (width <= 0) {
        return;
      }
      const height: number = 13;
      c.clearRect(0, 0, width, height);
      const gap: number = 2;
      const bw: number = (width - gap * 23) / 24;
      const side: number = 11;
      const y: number = height / 2;
      const normal: string = ThemeManager.hex('faint');
      const accent: string = ThemeManager.hex('primary');
      for (let i = 0; i < this.rhythmEnvSpans.length; i++) {
        const s: EnvSpan = this.rhythmEnvSpans[i];
        const lit: boolean = this.rhythmEnvLit === i;
        const color: string = lit ? accent : normal;
        const cxFrom: number = s.from * (bw + gap) + bw / 2;
        const cxTo: number = s.to * (bw + gap) + bw / 2;
        let x: number = cxFrom;
        if (x < side / 2) {
          x = side / 2;
        }
        if (x > width - side / 2) {
          x = width - side / 2;
        }
        if (s.to > s.from) {
          c.save();
          c.globalAlpha = lit ? 0.8 : 0.35;
          c.strokeStyle = color;
          c.lineWidth = 1.5;
          c.lineCap = 'round';
          c.beginPath();
          c.moveTo(x + side / 2 + 2, y);
          c.lineTo(cxTo + bw / 2, y);
          c.stroke();
          c.restore();
        }
        EnvIconPainter.draw(c, s.tag, color, x, y, side);
      }
    } catch (e) {
    }
  }

  /** 原版 filteredTodayEvents 环境段：非媒体事件，时间与 [from:00, to+1:00) 有重叠。 */
  private envFilterMatch(e: DigestEvent, startMs: number, endMs: number): boolean {
    if (e.scene === '媒体') {
      return false;
    }
    const es: number = e.startMs !== undefined ? e.startMs : 0;
    let ee: number = e.endMs !== undefined && e.endMs > es ? e.endMs : es + 60000;
    if (ee <= es) {
      ee = es + 60000;
    }
    return es < endMs && ee > startMs;
  }

  private envFilterRange(from: number, to: number): number[] {
    const d: Date = this.homeDateOf(this.dayOffset);
    d.setHours(0, 0, 0, 0);
    const base: number = d.getTime();
    return [base + from * 3600000, base + (to + 1) * 3600000];
  }

  private nightSleepMinutesAt(h: number): number {
    const item: NightHomeHour | null = this.nightHourAt(h);
    return item === null ? 0 : item.sleepMin;
  }

  private nightSnoreMinutesAt(h: number): number {
    const item: NightHomeHour | null = this.nightHourAt(h);
    return item === null ? 0 : item.snoreMin;
  }

  private nightHasTalkAt(h: number): boolean {
    const item: NightHomeHour | null = this.nightHourAt(h);
    return item !== null && item.talk;
  }

  /** 原版 NightDays：snore=鼾声分钟/60，柱高在 18%–100% 柱区间内变化。 */
  private nightBarHeight(h: number): number {
    if (this.nightSleepMinutesAt(h) <= 0) {
      return 0;
    }
    const snoreRatio: number = Math.max(0, Math.min(1, this.nightSnoreMinutesAt(h) / 60));
    return Math.round(this.rhythmBarArea() * (0.18 + 0.82 * snoreRatio) * 10) / 10;
  }

  /** 原版颜色：前 30 分钟鼾声从浅紫 SleepColor 线性压到深紫 SnoreColor，柱体 85% 不透明。 */
  private nightBarColor(h: number): string {
    const ratio: number = Math.max(0, Math.min(1, this.nightSnoreMinutesAt(h) / 30));
    const r1: number = 0xC3;
    const g1: number = 0xA8;
    const b1: number = 0xEE;
    const r2: number = 0x7E;
    const g2: number = 0x4F;
    const b2: number = 0xC6;
    const r: number = Math.round(r1 + (r2 - r1) * ratio);
    const g: number = Math.round(g1 + (g2 - g1) * ratio);
    const b: number = Math.round(b1 + (b2 - b1) * ratio);
    const hex = (v: number): string => v < 16 ? `0${v.toString(16)}` : v.toString(16);
    return `#D9${hex(r)}${hex(g)}${hex(b)}`;
  }

  private openSleepPage(): void {
    router.pushUrl({ url: 'pages/SleepPage' }).catch((e: Error) => {
      log('home_open_sleep_error', e.message);
    });
  }

  /** 原版 NightChip：标题右侧紫色胶囊，点击进入睡眠报告。 */
  @Builder
  nightChip() {
    Text(`${this.nightChipLabel()} ›`)
      .fontSize(11)
      .fontWeight(FontWeight.Medium)
      .fontColor('#7E4FC6')
      .maxLines(1)
      .padding({ left: 10, right: 10, top: 4, bottom: 4 })
      .backgroundColor('#2EC3A8EE')
      .borderRadius(12)
      .onClick(() => {
        this.openSleepPage();
      })
  }

  /** 原版 NightPhoneBand 的首页简化版：紫色为睡眠，灰蓝为夜间清醒段。 */
  @Builder
  nightBand() {
    Stack({ alignContent: Alignment.Start }) {
      Row()
        .width('100%')
        .height(6)
        .borderRadius(3)
        .backgroundColor('#147E4FC6')
      ForEach(this.nightSpans(), (sp: NightHomeSpan, idx: number) => {
        Row()
          .height(6)
          .borderRadius(3)
          .width(this.nightSpanWidth(sp))
          .position({ x: this.nightSpanLeft(sp), y: 0 })
          .backgroundColor(sp.awake ? '#8FA8DA' : '#C3A8EE')
      }, (sp: NightHomeSpan, idx: number) => `night_span_${idx}_${sp.startMs}_${sp.endMs}_${sp.awake}`)
    }
    .width('100%')
    .height(14)
    .margin({ top: 2 })
    .onClick(() => {
      this.openSleepPage();
    })
  }

  /** 原版 NightPendingLine：只在 NightTrend 算出有待确认声音时出现。 */
  @Builder
  nightPendingLine() {
    Row({ space: 8 }) {
      Row()
        .width(7)
        .height(7)
        .borderRadius(4)
        .backgroundColor('#7E4FC6')
      Text(`昨晚有 ${this.nightPendingCount()} 段声音等你确认 ›`)
        .fontSize(13)
        .fontColor(AppColors.text)
        .maxLines(1)
        .textOverflow({ overflow: TextOverflow.Ellipsis })
        .layoutWeight(1)
    }
    .width('100%')
    .padding({ top: 6, bottom: 6 })
    .onClick(() => {
      this.openSleepPage();
    })
  }

  private rhythmSummaryLine(): string {
    return `提到 ${this.rhythmPeople} 人 · 灵感 ${this.rhythmIdeas} · 待办 ${this.rhythmTodos} · 会议 ${this.rhythmMeetings}`;
  }

  /** 原版 Stat：数字大、单位小灰，底部对齐；为 0 时数字变浅灰，位置不变。点数字筛时间线。 */
  @Builder
  rhythmStatCell(label: string, value: number, unit: string) {
    Column({ space: 1 }) {
      Row({ space: 2 }) {
        Text(`${value}`).fontSize(20).fontWeight(FontWeight.Bold)
          .fontColor(value === 0 ? '#99A39C94' : AppColors.text)
        Text(unit).fontSize(11).fontColor(AppColors.sub)
      }.alignItems(VerticalAlign.Bottom).height(28)
      Text(label).fontSize(11).fontColor(AppColors.sub)
    }.layoutWeight(1).alignItems(HorizontalAlign.Center)
    .clickEffect(AppMotion.press())
    .onClick(() => {
      if (label === '灵感' && this.rhythmIdeas > 0) {
        this.pickTimelineFilter('idea');
      } else if (label === '待办' && this.rhythmTodos > 0) {
        this.pickTimelineFilter('items');
      } else if (label === '会议' && this.rhythmMeetings > 0) {
        this.pickTimelineFilter('meeting');
      }
    })
  }

  /** 收起时的迷你分布（原版 MiniBars：64×16）。 */
  @Builder
  rhythmMiniBars() {
    Row({ space: 1 }) {
      ForEach(this.hourIndexes(), (h: number) => {
        Row()
          .layoutWeight(1)
          .height(this.miniBarH(h))
          .backgroundColor(this.hourTotal(h) === 0 ? AppColors.line
            : (h === this.rhythmPeakHour ? AppColors.primary : '#66F07B2E'))
          .borderRadius(1)
      }, (h: number) => `mb_${h}_${this.hourSpeech(h)}_${this.hourMedia(h)}_${this.rhythmPeakHour}`)
    }.width(64).height(16).alignItems(VerticalAlign.Bottom)
  }

  /** #240 原版 EnvIcons 按住某段：该段柱子保持原样，其余小时降到 0.3 变淡。 */
  private rhythmEnvFaded(h: number): boolean {
    if (this.rhythmEnvLit < 0 || this.rhythmEnvLit >= this.rhythmEnvSpans.length) {
      return false;
    }
    const s: EnvSpan = this.rhythmEnvSpans[this.rhythmEnvLit];
    return h < s.from || h > s.to;
  }

  /**
   * 24 小时分布条（对齐原版 RhythmViews.HourBars / EnvIcons）：
   * 高 44（有特别声音时让出顶上 6 放 4vp 圆点）、柱间 2、无数据矮条 6%、说话橙/媒体灰、现在细竖线；
   * 开环境音识别时柱子下面画 9 种环境细线图标：点图标按该时段筛时间线，按住高亮该段并显示时长胶囊。
   */
  @Builder
  rhythmBars() {
    Stack({ alignContent: Alignment.TopStart }) {
      Column({ space: 0 }) {
        Row({ space: 0 }) {
          ForEach(this.hourIndexes(), (h: number) => {
            Stack({ alignContent: Alignment.Bottom }) {
              Column() {
                if (this.nightSleepMinutesAt(h) <= 0 && this.hourEnvSounds(h).length > 0) {
                  Circle({ width: 4, height: 4 }).fill(ThemeManager.hex('primary'))
                    .margin({ bottom: 2 })
                }
                if (this.nightSleepMinutesAt(h) > 0) {
                  Column({ space: 2 }) {
                    if (this.nightHasTalkAt(h)) {
                      Circle({ width: 4, height: 4 }).fill('#67C28A')
                    }
                    Row()
                      .width('100%')
                      .height(this.nightBarHeight(h))
                      .backgroundColor(this.nightBarColor(h))
                      .borderRadius(2)
                  }
                  .width('100%')
                  .justifyContent(FlexAlign.End)
                  .alignItems(HorizontalAlign.Center)
                } else if (this.hourTotal(h) === 0) {
                  Row().width('100%').height(this.hourBarH(h)).backgroundColor(AppColors.line).borderRadius(2)
                } else {
                  Column() {
                    if (this.hourMedia(h) > 0) {
                      Row().width('100%').layoutWeight(this.hourMedia(h)).backgroundColor('#737D7770')
                    }
                    if (this.hourSpeech(h) > 0) {
                      Row().width('100%').layoutWeight(this.hourSpeech(h))
                        .backgroundColor(h === this.rhythmPeakHour || this.rhythmEnvLit >= 0 ? AppColors.primary : '#59F07B2E')
                    }
                  }
                  .width('100%').height(this.hourBarH(h))
                  .justifyContent(FlexAlign.End)
                  .borderRadius(2)
                  .clip(true)
                }
              }
              .width('100%').height(44)
              .justifyContent(FlexAlign.End)
              .alignItems(HorizontalAlign.Center)

              if (h === this.nowHour()) {
                Row().width(1.5).height(44).backgroundColor('#99F07B2E')
              }
            }
            .layoutWeight(1).height(44)
            .margin({ left: h === 0 ? 0 : 1, right: h === 23 ? 0 : 1 })
            .opacity(this.rhythmEnvFaded(h) ? 0.3 : 1)
            .onClick(() => {
              this.onRhythmHour(h);
            })
            .gesture(LongPressGesture({ repeat: false }).onAction(() => {
              this.showHourTip(h);
            }))
          }, (h: number) => `hb_${h}_${this.hourSpeech(h)}_${this.hourMedia(h)}_${this.nightSleepMinutesAt(h)}_${this.nightSnoreMinutesAt(h)}_${this.nightHasTalkAt(h)}_${this.rhythmPeakHour}_${this.hourEnvSounds(h).length}_${this.rhythmEnvLit}`)
        }.width('100%').height(44).alignItems(VerticalAlign.Bottom)

        // 环境声细线图标条（原版 EnvIcons：padding top 3、高 13、宽全行）
        if (this.rhythmEnvSpans.length > 0) {
          Canvas(this.envCtx)
            .width('100%')
            .height(13)
            .margin({ top: 3 })
            .onAreaChange((_old: Area, now: Area) => {
              const nw: number = Number(now.width);
              if (nw > 0) {
                this.envCanvasW = nw;
              }
              this.drawRhythmEnvIcons();
            })
            .onReady(() => {
              if (this.envCanvasW <= 0 && this.envCtx.width > 0) {
                this.envCanvasW = this.envCtx.width;
              }
              this.drawRhythmEnvIcons();
            })
            .onClick((ev: ClickEvent) => {
              this.pickRhythmEnvSpan(this.rhythmEnvSpanAtX(ev.x));
            })
            .gesture(LongPressGesture({ repeat: false })
              .onAction((ev: GestureEvent) => {
                let lx: number = -1;
                if (ev.fingerList !== undefined && ev.fingerList.length > 0) {
                  lx = ev.fingerList[0].localX;
                }
                if (lx >= 0) {
                  this.litRhythmEnvSpan(lx);
                }
              })
              .onActionEnd(() => {
                this.clearRhythmEnvLit();
              })
              .onActionCancel(() => {
                this.clearRhythmEnvLit();
              }))
        }

        // 3·9·15·21 淡竖线刻度
        Row({ space: 0 }) {
          ForEach(this.hourIndexes(), (h: number) => {
            Row() {
              if (h === 3 || h === 9 || h === 15 || h === 21) {
                Row().width(1).height(4).backgroundColor(AppColors.line)
              }
            }.layoutWeight(1).height(4).justifyContent(FlexAlign.Center)
          }, (h: number) => `tk_${h}`)
        }.width('100%').height(4)

        // 0·6·12·18·24 刻度字
        Row() {
          Text('0').fontSize(10).fontColor(AppColors.faint)
          Blank()
          Text('6').fontSize(10).fontColor(AppColors.faint)
          Blank()
          Text('12').fontSize(10).fontColor(AppColors.faint)
          Blank()
          Text('18').fontSize(10).fontColor(AppColors.faint)
          Blank()
          Text('24').fontSize(10).fontColor(AppColors.faint)
        }.width('100%').height(16).alignItems(VerticalAlign.Top)
      }.width('100%')

      // 按住环境图标：段名 + 起止 + 合计时长的胶囊，浮在柱子组上方
      if (this.rhythmEnvLit >= 0 && this.rhythmEnvLitText() !== '') {
        Row() {
          Text(this.rhythmEnvLitText())
            .fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.onAccent)
            .backgroundColor(AppColors.primary)
            .padding({ left: 12, right: 12, top: 5, bottom: 5 })
            .borderRadius(13).maxLines(1)
        }
        .width('100%')
        .justifyContent(FlexAlign.Center)
        .hitTestBehavior(HitTestMode.None)
      }
    }.width('100%')
  }

  /**
   * 今日节奏卡（对齐原版 RhythmViews.RhythmCard）：
   * 整行标题可点折叠并持久化；收起时标题行带概要 + 迷你分布；右侧 24vp 淡橙圆钮细箭头（收起向下、展开向上）。
   * 说话 <5 分钟只显示一行；≥5 分钟四列统计 + 24 小时分布。
   */
  @Builder
  rhythmCard() {
    Column({ space: 6 }) {
      Row({ space: 0 }) {
        Text('今日节奏').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
        if (this.rhythmCollapsed && this.rhythmMinutes >= 5) {
          Text(`  ${this.rhythmSummaryLine()}`).fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis }).layoutWeight(1)
          Row() {
            this.rhythmMiniBars()
          }.margin({ right: 8 })
        } else {
          Blank()
        }
        if (this.activeNight() !== null) {
          this.nightChip()
        }
        if (this.rhythmMinutes >= 5) {
          Row() {
            Canvas(this.foldCtx)
              .width(12).height(12)
              .rotate({ angle: this.rhythmCollapsed ? 0 : 180 })
              .animation({ duration: 220, curve: Curve.FastOutSlowIn })
              .onReady(() => {
                this.drawRhythmFold();
              })
          }
          .width(24).height(24)
          .justifyContent(FlexAlign.Center)
          .backgroundColor(AppColors.primarySoft)
          .borderRadius(12)
          .margin({ left: 6 })
          .clickEffect(AppMotion.press())
        }
      }
      .width('100%')
      .height(28)
      .alignItems(VerticalAlign.Center)
      .onClick(() => {
        this.toggleRhythm();
      })

      if (!this.rhythmCollapsed || this.rhythmMinutes < 5) {
        Column({ space: 6 }) {
          if (this.rhythmMinutes < 5) {
            Text(`今天说话 ${this.rhythmMinutes} 分钟 · ${this.rhythmEvents} 件事`)
              .fontSize(13).fontColor(AppColors.text).width('100%')
              .padding({ top: 2, bottom: 2 })
            if (this.activeNight() !== null) {
              this.rhythmBars()
            }
          } else {
            Row({ space: 0 }) {
              this.rhythmStatCell('提到', this.rhythmPeople, '人')
              this.rhythmStatCell('灵感', this.rhythmIdeas, '条')
              this.rhythmStatCell('待办', this.rhythmTodos, '个')
              this.rhythmStatCell('会议', this.rhythmMeetings, '场')
            }.width('100%').padding({ right: 4 }).margin({ top: 2 })
            this.rhythmBars()
          }
          if (this.activeNight() !== null) {
            this.nightBand()
            if (this.nightPendingCount() > 0) {
              this.nightPendingLine()
            }
          }
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)
        .transition(TransitionEffect.OPACITY.combine(TransitionEffect.translate({ y: -6 }))
          .animation({ duration: 180, curve: Curve.FastOutSlowIn }))
      }
    }
    .width('100%').padding({ left: 16, right: 10, top: 10, bottom: 6 })
    .backgroundColor(AppColors.card).borderRadius(18)
    .alignItems(HorizontalAlign.Start)
  }

  // ===================== 时间线（对齐原版 TodayScreen.TimelineSection + TimelineFilter） =====================

  /** 原版 DaySwitcher（compact）：今天/昨天/前天三段，轨道 track + 选中白/深灰滑块。 */
  @Builder
  daySwitcher() {
    Row({ space: 0 }) {
      ForEach(['今天', '昨天', '前天'], (label: string, i: number) => {
        Text(label)
          .fontSize(12)
          .fontWeight(i === this.dayOffset ? FontWeight.Medium : FontWeight.Regular)
          .fontColor(i === this.dayOffset ? AppColors.text : AppColors.sub)
          .padding({ left: 12, right: 12, top: 4, bottom: 4 })
          .backgroundColor(i === this.dayOffset ? AppColors.trackThumb : Color.Transparent)
          .borderRadius(13)
          .animation(AppMotion.colorParam())
          .clickEffect(AppMotion.press())
          .onClick(() => {
            this.selectHomeDay(i);
          })
      }, (label: string, i: number) => `ds_${label}`)
    }
    .padding(3)
    .backgroundColor(AppColors.track)
    .borderRadius(16)
    .clip(true)
  }

  /** 原版 TimelineModeSwitch：「事件 N · 原话 M」，选中深色加粗，另一个浅灰；标题即切换。 */
  @Builder
  timelineModeSwitch() {
    Row({ space: 0 }) {
      Text(this.filteredTodayEvents().length > 0 ? `事件 ${this.filteredTodayEvents().length}` : '事件')
        .fontSize(13)
        .fontWeight(!this.rawMode ? FontWeight.Medium : FontWeight.Regular)
        .fontColor(!this.rawMode ? AppColors.text : AppColors.faint)
        .padding({ left: 4, right: 4, top: 2, bottom: 2 })
        .animation(AppMotion.colorParam())
        .clickEffect(AppMotion.press())
        .onClick(() => {
          this.switchTimeline(false);
        })
      Text('·').fontSize(13).fontColor(AppColors.faint).padding({ left: 2, right: 2 })
      Text(this.rawLineCount() > 0 ? `原话 ${this.rawLineCount()}` : '原话')
        .fontSize(13)
        .fontWeight(this.rawMode ? FontWeight.Medium : FontWeight.Regular)
        .fontColor(this.rawMode ? AppColors.text : AppColors.faint)
        .padding({ left: 4, right: 4, top: 2, bottom: 2 })
        .animation(AppMotion.colorParam())
        .clickEffect(AppMotion.press())
        .onClick(() => {
          this.switchTimeline(true);
        })
    }
    .alignItems(VerticalAlign.Center)
  }

  /** 原话视图时段标题：凌晨 · N 段（caption medium textTertiary，左缩进 4）。 */
  @Builder
  rawHeader(it: HomeRawItem) {
    Text(`${it.part} · ${it.count} 段`)
      .fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.faint)
      .width('100%').padding({ left: 4, top: 2, bottom: 2 })
  }

  /** 原话视图一段对话卡：时间起止 + 原话（默认 3 句，可展开）+ 整理状态页脚；点卡片进记忆原话定位。 */
  @Builder
  rawSpanCard(sp: HomeRawSpan) {
    Column({ space: 6 }) {
      Row({ space: 8 }) {
        Text(this.rawSpanClock(sp))
          .fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
        if (!this.rawExpanded(sp) && sp.rows.length > 3) {
          Text(`${sp.rows.length} 句`).fontSize(11).fontColor(AppColors.faint)
        }
        Blank()
        if (sp.rows.length > 3) {
          Text(this.rawExpanded(sp) ? '收起 ▴' : `展开全部 ${sp.rows.length} 句 ▾`)
            .fontSize(11).fontColor(AppColors.primary)
            .padding({ left: 6, right: 2, top: 2, bottom: 2 })
            .onClick(() => {
              this.toggleRawExpand(sp.key);
            })
        }
      }.width('100%').alignItems(VerticalAlign.Center)

      ForEach(this.rawVisibleRows(sp), (r: TranscriptRow, idx: number) => {
        Row({ space: 6 }) {
          Text(this.rawSpeaker(r))
            .fontSize(11).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
            .width(46).maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
          Column({ space: 2 }) {
            Text(r.text)
              .fontSize(13).fontColor(AppColors.text).lineHeight(20)
              .maxLines(this.rawExpanded(sp) ? 8 : 2)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
              .width('100%')
            if (this.envBadgeFor(r) !== '') {
              Text(this.envBadgeFor(r))
                .fontSize(10).fontColor(AppColors.faint)
                .backgroundColor(AppColors.cardSoft)
                .padding({ left: 6, right: 6, top: 1, bottom: 1 }).borderRadius(8)
            }
          }.layoutWeight(1).alignItems(HorizontalAlign.Start)
        }
        .width('100%')
        .alignItems(VerticalAlign.Top)
      }, (r: TranscriptRow, idx: number) => `${sp.key}_${idx}_${r.id}_${this.rawExpanded(sp) ? 1 : 0}`)

      if (sp.waiting > 0) {
        Row({ space: 6 }) {
          Row().width(6).height(6).borderRadius(3).backgroundColor(AppColors.amber)
          Text(`${sp.waiting} 句等着整理`).fontSize(11).fontColor(AppColors.faint)
        }.width('100%').alignItems(VerticalAlign.Center)
      } else if (sp.eventCount > 0) {
        Text(`已整理成「${sp.eventTitle}」${sp.eventCount > 1 ? ` 等 ${sp.eventCount} 件事` : ''} ›`)
          .fontSize(11).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
          .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
          .width('100%').padding({ top: 1, bottom: 1 })
          .onClick(() => {
            this.openRawEvent(sp);
          })
      }
    }
    .width('100%')
    .padding({ left: 14, right: 14, top: 11, bottom: 10 })
    .backgroundColor(AppColors.card).borderRadius(18)
    .alignItems(HorizontalAlign.Start)
    .clickEffect(AppMotion.press())
    .onClick(() => {
      if (sp.rows.length > 0) {
        this.openRawRow(sp.rows[0]);
      }
    })
  }

  /** 时间线标题行（左模式切换/标题 + 右 DaySwitcher）+ 筛选胶囊；原话模式换成转写中提示。 */
  @Builder
  timelineHeader() {
    Column({ space: 8 }) {
      Row({ space: 8 }) {
        if (this.rawLineCount() > 0) {
          this.timelineModeSwitch()
        } else {
          Text(this.timelineTitle())
            .fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
        }
        Blank()
        this.daySwitcher()
      }.width('100%').padding({ left: 4, right: 0 }).alignItems(VerticalAlign.Center)

      if (this.rawMode) {
        if (this.pendingCount > 0) {
          Text(`另有 ${this.pendingCount} 段录音还在转写`)
            .fontSize(11).fontColor(AppColors.faint)
            .width('100%').padding({ left: 4 })
        }
        if (this.envFlaggedText(this.homeDay()) !== '') {
          Row() {
            Text(this.envFlaggedText(this.homeDay()))
              .fontSize(12).fontColor(AppColors.sub).layoutWeight(1).maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
            Text('查看 ›').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
          }
          .width('100%').padding({ left: 14, right: 14, top: 10, bottom: 10 })
          .backgroundColor(AppColors.card).borderRadius(16)
          .alignItems(VerticalAlign.Center)
          .clickEffect(AppMotion.press())
          .onClick(() => {
            EnvFlaggedStore.open(this.homeDay());
          })
        }
      } else if (this.timelineFilterOpts().length > 1) {
        Scroll() {
          Row({ space: 8 }) {
            ForEach(this.timelineFilterOpts(), (o: HomeFilterOpt) => {
              Text(o.key === 'all' ? o.label : `${o.label} ${o.count}`)
                .fontSize(12)
                .fontWeight(this.timelineFilter === o.key ? FontWeight.Medium : FontWeight.Regular)
                .fontColor(this.timelineFilter === o.key ? AppColors.onAccent : AppColors.sub)
                .backgroundColor(this.timelineFilter === o.key ? AppColors.primary : AppColors.card)
                .padding({ left: 12, right: 12, top: 7, bottom: 7 })
                .borderRadius(16)
                .animation(AppMotion.colorParam())
                .clickEffect(AppMotion.press())
                .onClick(() => {
                  this.pickTimelineFilter(o.key);
                })
            }, (o: HomeFilterOpt) => `${o.key}_${o.count}`)
          }
          .padding({ left: 2, right: 2, top: 1, bottom: 1 })
        }
        .scrollable(ScrollDirection.Horizontal)
        .scrollBar(BarState.Off)
        .width('100%')
        .align(Alignment.Start)
      }
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder
  timelineEmpty() {
    Text(this.todayEventCount === 0 ? '这一天还没有整理结果；说点什么，或点上方「现在整理」' : '没有符合这个筛选的事')
      .fontSize(12).fontColor(AppColors.faint)
      .width('100%').textAlign(TextAlign.Center)
      .padding({ top: 18, bottom: 12 })
  }

  /** 首页时间线左滑第一段：标重点 / 取消重点（对齐原版 SwipeEvent，3 秒内可撤销）。 */
  private swipeStar(e: DigestEvent): void {
    const ctx = getContext() as common.UIAbilityContext;
    const day: string = this.homeDay();
    const on: boolean = Stars.toggle(ctx, day, e.from, e.to, e.title);
    const keys: string[] = [];
    for (let i = 0; i < this.starKeys.length; i++) {
      if (this.starKeys[i] !== Stars.key(day, e.from, e.to)) {
        keys.push(this.starKeys[i]);
      }
    }
    if (on) {
      keys.push(Stars.key(day, e.from, e.to));
    }
    this.starKeys = keys;
    this.rebuildHomeRows();
    log('home_swipe_star', `${day}:${e.from}-${e.to}:${on ? 1 : 0}`);
    this.undoKind = 'star';
    this.undoEvent = e;
    this.showUndo(on ? '已标重点' : '已取消重点');
  }

  /** 首页时间线左滑第二段：存待办（对齐原版 SaveEventAsTodo，直接打开事件抽屉的「存待办」面板）。 */
  private swipeSaveTodo(e: DigestEvent): void {
    log('home_swipe_todo', `${this.homeDay()}:${e.from}-${e.to}`);
    EventSheetStore.open(this.homeDay(), e.from, e.to, 'todo');
  }

  /** 首页时间线右滑两次删除事件（对齐原版 SwipeRow 二段确认；3 秒内可撤销）。 */
  private swipeDelete(e: DigestEvent): void {
    const ctx = getContext() as common.UIAbilityContext;
    const day: string = this.homeDay();
    this.undoPrevEvents = this.todayEvents.slice();
    const kept: DigestEvent[] = [];
    for (let i = 0; i < this.todayEvents.length; i++) {
      const x: DigestEvent = this.todayEvents[i];
      if (!(x.from === e.from && x.to === e.to && x.title === e.title)) {
        kept.push(x);
      }
    }
    MemoryStore.saveEvents(ctx, day, kept);
    Stars.drop(ctx, day, e.from, e.to);
    log('home_swipe_delete', `${day}:${e.from}-${e.to}`);
    this.refreshToday();
    this.undoKind = 'delete';
    this.undoEvent = e;
    this.showUndo('已删除这件事');
  }

  private showUndo(msg: string): void {
    if (this.undoTimer >= 0) {
      clearTimeout(this.undoTimer);
      this.undoTimer = -1;
    }
    this.undoMsg = msg;
    this.undoTimer = setTimeout(() => {
      this.undoMsg = '';
      this.undoKind = '';
      this.undoEvent = null;
      this.undoTimer = -1;
    }, 3000);
  }

  private doUndo(): void {
    if (this.undoTimer >= 0) {
      clearTimeout(this.undoTimer);
      this.undoTimer = -1;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const day: string = this.homeDay();
    const ev: DigestEvent | null = this.undoEvent;
    if (this.undoKind === 'star' && ev !== null) {
      Stars.toggle(ctx, day, ev.from, ev.to, ev.title);
      const keys: string[] = [];
      for (let i = 0; i < this.starKeys.length; i++) {
        if (this.starKeys[i] !== Stars.key(day, ev.from, ev.to)) {
          keys.push(this.starKeys[i]);
        }
      }
      if (Stars.has(Stars.load(ctx), day, ev.from, ev.to)) {
        keys.push(Stars.key(day, ev.from, ev.to));
      }
      this.starKeys = keys;
      this.rebuildHomeRows();
      log('home_swipe_undo', 'star');
    } else if (this.undoKind === 'delete') {
      MemoryStore.saveEvents(ctx, day, this.undoPrevEvents);
      if (ev !== null && Stars.has(Stars.load(ctx), day, ev.from, ev.to)) {
        const keys: string[] = [];
        for (let i = 0; i < this.starKeys.length; i++) {
          keys.push(this.starKeys[i]);
        }
        const k: string = Stars.key(day, ev.from, ev.to);
        if (keys.indexOf(k) < 0) {
          keys.push(k);
        }
        this.starKeys = keys;
      }
      this.refreshToday();
      log('home_swipe_undo', 'delete');
    }
    this.undoMsg = '';
    this.undoKind = '';
    this.undoEvent = null;
  }

  @Builder
  undoBar() {
    if (this.undoMsg !== '') {
      Row({ space: 10 }) {
        Text(this.undoMsg).fontSize(13).fontColor('#FFFFFF').layoutWeight(1)
          .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
        Text('撤销').fontSize(13).fontWeight(FontWeight.Medium).fontColor('#FFD1A6')
          .padding({ left: 8, right: 8, top: 4, bottom: 4 })
          .onClick(() => {
            this.doUndo();
          })
      }
      .width('92%').padding({ left: 16, right: 12, top: 11, bottom: 11 })
      .backgroundColor('#E6202020').borderRadius(22)
      .margin({ bottom: this.bottomPad + 14 })
    }
  }

  /** #286 首页扁平懒加载行分发：换日/筛选后只创建屏内可见项。 */
  @Builder
  homeLazyItem(row: HomeLazyRow) {
    if (row.kind === 'hero') {
      Column() {
        this.recordHero()
      }.width('100%').margin({ bottom: 16 })
    } else if (row.kind === 'rhythm') {
      Column() {
        this.rhythmCard()
      }.width('100%').margin({ bottom: 16 })
    } else if (row.kind === 'pending') {
      Column() {
        this.pendingRail()
      }.width('100%').margin({ bottom: 16 })
    } else if (row.kind === 'tlhead') {
      Column() {
        this.timelineHeader()
      }.width('100%').margin({ bottom: 16 })
    } else if (row.kind === 'rawHead') {
      if (row.rawItem !== null) {
        Column() {
          this.rawHeader(row.rawItem as HomeRawItem)
        }.width('100%').margin({ bottom: 16 })
      }
    } else if (row.kind === 'rawSpan') {
      if (row.rawItem !== null && row.rawItem.span !== null) {
        Column() {
          this.rawSpanCard(row.rawItem.span as HomeRawSpan)
        }.width('100%').margin({ bottom: 16 })
      }
    } else if (row.kind === 'empty') {
      Column() {
        this.timelineEmpty()
      }.width('100%').margin({ bottom: 16 })
    } else if (row.kind === 'partHead') {
      Text(`${row.part} · ${row.partCount} 件`)
        .fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
        .width('100%').padding({ left: 4 }).margin({ bottom: 8 })
    } else if (row.kind === 'event') {
      if (row.ev !== null) {
        this.homeEventItem(row)
      }
    } else if (row.kind === 'tail') {
      // #226 对齐原版 TodayScreen：列表满屏滚到胶囊后面，底部留白放内容末尾（bottomPadding + 24）。
      Row().height(24 + this.bottomPad)
    }
  }

  /** #286 单事件卡行：首行上圆角+顶部 4、末行下圆角+底部 4 与组后 16 间距，视觉等价旧整组白卡。 */
  @Builder
  homeEventItem(row: HomeLazyRow) {
    Column() {
      SwipeRow({
        leftLabel: row.starred ? '取消重点' : '★ 标重点',
        secondLabel: '存待办',
        leftEnabled: true,
        secondEnabled: true,
        rightEnabled: true,
        surface: 'card',
        radiusTop: 0,
        radiusBottom: 0,
        onLeft: () => {
          if (row.ev !== null) {
            this.swipeStar(row.ev as DigestEvent);
          }
        },
        onSecond: () => {
          if (row.ev !== null) {
            this.swipeSaveTodo(row.ev as DigestEvent);
          }
        },
        onRightSecond: () => {
          if (row.ev !== null) {
            this.swipeDelete(row.ev as DigestEvent);
          }
        }
      }) {
        this.timelineRowView(row)
      }
      if (!row.last) {
        Divider().color(AppColors.line).strokeWidth(0.5)
          .margin({ left: 76, right: 18 })
      }
    }
    .width('100%')
    .padding({ top: row.first ? 4 : 0, bottom: row.last ? 4 : 0 })
    .backgroundColor(AppColors.card)
    .borderRadius({
      topLeft: row.first ? 18 : 0,
      topRight: row.first ? 18 : 0,
      bottomLeft: row.last ? 18 : 0,
      bottomRight: row.last ? 18 : 0
    })
    .clip(true)
    .margin({ bottom: row.last ? 16 : 0 })
  }

  /** #286 事件行渲染：全部用 rebuildHomeRows 预计算字段，不再在 build 中扫分类/环境音。 */
  @Builder
  timelineRowView(row: HomeLazyRow) {
    Row({ space: 0 }) {
      Text(row.clock)
        .fontSize(13).fontWeight(FontWeight.Medium)
        .fontColor((row.ev as DigestEvent).scene === '媒体' ? AppColors.faint
          : (row.starred ? AppColors.primary : AppColors.sub))
        .width(58).padding({ top: 1 })
      Column({ space: 3 }) {
        Row({ space: 4 }) {
          Text((row.ev as DigestEvent).title)
            .fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
            .layoutWeight(1)
          // 原话被手改过的标记（对齐原版 TodayScreen 时间线）
          if ((row.ev as DigestEvent).transcriptEditedAt !== undefined &&
            ((row.ev as DigestEvent).transcriptEditedAt as number) > 0) {
            Text('原话已改').fontSize(11).fontColor(AppColors.primary).maxLines(1)
          }
          if (row.starred) {
            Text('★').fontSize(11).fontColor(AppColors.primary)
          }
          ForEach(row.cats, (c: HomeCatCount) => {
            Text(c.count > 1 ? `${c.category} ${c.count}` : c.category)
              .fontSize(10).fontWeight(FontWeight.Medium).fontColor(homeCatColor(c.category))
              .backgroundColor(homeCatBg(c.category))
              .padding({ left: 6, right: 6, top: 1, bottom: 1 }).borderRadius(9)
              .maxLines(1)
          }, (c: HomeCatCount) => `${c.category}_${c.count}`)
        }.width('100%').alignItems(VerticalAlign.Center)
        if (row.summary !== '') {
          Text(row.summary)
            .fontSize(12).fontColor(AppColors.sub).lineHeight(18)
            .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis }).width('100%')
        }
        if (row.envLine !== '') {
          Text(row.envLine)
            .fontSize(11).fontColor(AppColors.faint).lineHeight(16)
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis }).width('100%')
        }
      }.layoutWeight(1).alignItems(HorizontalAlign.Start)
    }
    .width('100%').padding({ left: 18, right: 18, top: 12, bottom: 12 })
    .alignItems(VerticalAlign.Top)
    .opacity((row.ev as DigestEvent).scene === '媒体' ? 0.55 : 1)
    .onClick(() => {
      // 对齐原版 TodayScreen：点事件卡弹底部事件详情抽屉（ModalBottomSheet），不跳转记忆页
      const e: DigestEvent = row.ev as DigestEvent;
      EventSheetStore.open(this.homeDay(), e.from, e.to);
    })
  }

  /** 时段分组：`{part} · {count} 件` + 一张白色 RsCard，事件间 0.5dp 分隔线（inset 76/18）。 */
  @Builder
  timelineGroup(g: HomeTimelineGroup) {
    Column({ space: 8 }) {
      Text(`${g.part} · ${g.events.length} 件`)
        .fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
        .padding({ left: 4 })
      Column() {
        ForEach(g.events, (e: DigestEvent, idx: number) => {
          SwipeRow({
            leftLabel: this.isStarEvent(e) ? '取消重点' : '★ 标重点',
            secondLabel: '存待办',
            leftEnabled: true,
            secondEnabled: true,
            rightEnabled: true,
            surface: 'card',
            radiusTop: 0,
            radiusBottom: 0,
            onLeft: () => {
              this.swipeStar(e);
            },
            onSecond: () => {
              this.swipeSaveTodo(e);
            },
            onRightSecond: () => {
              this.swipeDelete(e);
            }
          }) {
            this.timelineRow(e)
          }
          if (idx < g.events.length - 1) {
            Divider().color(AppColors.line).strokeWidth(0.5)
              .margin({ left: 76, right: 18 })
          }
        }, (e: DigestEvent, idx: number) => `${this.timelineRev}_${idx}_${e.from}_${e.to}_${e.title}_${this.isStarEvent(e) ? 1 : 0}`)
      }
      .width('100%').padding({ top: 4, bottom: 4 })
      .backgroundColor(AppColors.card).borderRadius(18).clip(true)
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  /** 原版 TimelineLine：左 58vp 时间列 + 标题（★ / 分类 TitleChip）+ 2 行摘要；媒体行整行 0.55 淡化。 */
  @Builder
  timelineRow(e: DigestEvent) {
    Row({ space: 0 }) {
      Text(this.eventClock(e))
        .fontSize(13).fontWeight(FontWeight.Medium)
        .fontColor(e.scene === '媒体' ? AppColors.faint
          : (this.isStarEvent(e) ? AppColors.primary : AppColors.sub))
        .width(58).padding({ top: 1 })
      Column({ space: 3 }) {
        Row({ space: 4 }) {
          Text(e.title)
            .fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
            .layoutWeight(1)
          // 原话被手改过的标记（对齐原版 TodayScreen 时间线）
          if (e.transcriptEditedAt !== undefined && e.transcriptEditedAt > 0) {
            Text('原话已改').fontSize(11).fontColor(AppColors.primary).maxLines(1)
          }
          if (this.isStarEvent(e)) {
            Text('★').fontSize(11).fontColor(AppColors.primary)
          }
          ForEach(this.eventCats(e), (c: HomeCatCount) => {
            Text(c.count > 1 ? `${c.category} ${c.count}` : c.category)
              .fontSize(10).fontWeight(FontWeight.Medium).fontColor(homeCatColor(c.category))
              .backgroundColor(homeCatBg(c.category))
              .padding({ left: 6, right: 6, top: 1, bottom: 1 }).borderRadius(9)
              .maxLines(1)
          }, (c: HomeCatCount) => `${c.category}_${c.count}`)
        }.width('100%').alignItems(VerticalAlign.Center)
        if (this.eventSummary(e) !== '') {
          Text(this.eventSummary(e))
            .fontSize(12).fontColor(AppColors.sub).lineHeight(18)
            .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis }).width('100%')
        }
        if (this.envLineFor(e) !== '') {
          Text(this.envLineFor(e))
            .fontSize(11).fontColor(AppColors.faint).lineHeight(16)
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis }).width('100%')
        }
      }.layoutWeight(1).alignItems(HorizontalAlign.Start)
    }
    .width('100%').padding({ left: 18, right: 18, top: 12, bottom: 12 })
    .alignItems(VerticalAlign.Top)
    .opacity(e.scene === '媒体' ? 0.55 : 1)
    .onClick(() => {
      // 对齐原版 TodayScreen：点事件卡弹底部事件详情抽屉（ModalBottomSheet），不跳转记忆页
      EventSheetStore.open(this.homeDay(), e.from, e.to);
    })
  }

  /** 首页点“改”：去待办页就地编辑这一条，保存即接受（对齐原版“确认时可以改”）。 */
  private editTodoHome(it: TodoItem): void {
    log('home_todo_edit', it.id);
    ShellNav.requestMemory({ editTodo: it.id });
  }

  private acceptHome(it: TodoItem): void {
    const ctx = getContext() as common.UIAbilityContext;
    MemoryStore.acceptTodo(ctx, it.id);
    log('home_todo_accept', it.id);
    this.refreshToday();
    Reminders.sync(ctx).catch((e: Error) => log('home_reminder_sync_error', e.message));
  }

  private ignoreHome(it: TodoItem): void {
    const ctx = getContext() as common.UIAbilityContext;
    MemoryStore.ignoreTodo(ctx, it.id);
    log('home_todo_ignore', it.id);
    this.refreshToday();
    Reminders.sync(ctx).catch((e: Error) => log('home_reminder_sync_error', e.message));
  }

  private acceptAllHome(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const n: number = MemoryStore.acceptAllPending(ctx);
    log('home_todo_accept_all', `${n}`);
    this.refreshToday();
    Reminders.sync(ctx).catch((e: Error) => log('home_reminder_sync_error', e.message));
    promptAction.showToast({ message: n > 0 ? `已接受 ${n} 条` : '没有待确认' });
  }

  private weekLabel(): string {
    const weeks: string[] = ['星期日', '星期一', '星期二', '星期三', '星期四', '星期五', '星期六'];
    return weeks[this.homeDateOf(this.dayOffset).getDay()];
  }

  private dayPrefix(): string {
    if (this.dayOffset === 0) {
      return '今天';
    }
    if (this.dayOffset === 1) {
      return '昨天';
    }
    if (this.dayOffset === 2) {
      return '前天';
    }
    return '';
  }

  private headerLine(): string {
    const p: string = this.dayPrefix();
    return p === '' ? this.weekLabel() : `${p} · ${this.weekLabel()}`;
  }

  private monthDayLabel(): string {
    const d: Date = this.homeDateOf(this.dayOffset);
    return `${d.getMonth() + 1}月${d.getDate()}日`;
  }

  /** 原版 SearchButton：40vp 淡橙圆 + 18vp 放大镜（与主题胶囊同款）。 */
  @Builder
  searchButton() {
    Stack({ alignContent: Alignment.Center }) {
      Canvas(this.searchCtx)
        .width(18).height(18)
        .onReady(() => {
          this.drawSearchIcon();
        })
    }
    .width(40).height(40)
    .backgroundColor(AppColors.primarySoft)
    .borderRadius(20)
    .onClick(() => {
      router.pushUrl({ url: 'pages/SearchPage' });
    })
  }

  /** 原版 ThemeIcon Light：太阳（圆心 + 8 道圆头光芒）。 */
  @Builder
  themeIconSun() {
    Stack({ alignContent: Alignment.Center }) {
      ForEach([0, 45, 90, 135, 180, 225, 270, 315], (ang: number) => {
        Stack() {
          Row()
            .width(2.4).height(4.2).borderRadius(1.2)
            .backgroundColor(AppColors.primary)
            .position({ x: 8.8, y: 0 })
        }
        .width(20).height(20)
        .rotate({ angle: ang })
      }, (ang: number) => `sun_ray_${ang}`)
      Circle({ width: 8.4, height: 8.4 }).fill(AppColors.primary)
    }.width(20).height(20)
  }

  /** 原版 ThemeIcon Dark：月亮（实心圆被底色圆咬掉一块）。 */
  @Builder
  themeIconMoon() {
    Stack({ alignContent: Alignment.TopStart }) {
      Circle({ width: 17, height: 17 }).fill(AppColors.primary).position({ x: 1.5, y: 1.5 })
      Circle({ width: 14.4, height: 14.4 }).fill(AppColors.primarySoft).position({ x: 7, y: -0.4 })
    }.width(20).height(20).clip(true)
  }

  /** 原版 ThemeIcon System：左半实心、右半描边。 */
  @Builder
  themeIconSystem() {
    Stack({ alignContent: Alignment.TopStart }) {
      Row()
        .width(7.8).height(15.6)
        .backgroundColor(AppColors.primary)
        .borderRadius({ topLeft: 8, bottomLeft: 8 })
        .position({ x: 2.2, y: 2.2 })
      Circle({ width: 15.6, height: 15.6 })
        .fill(Color.Transparent)
        .stroke(AppColors.primary)
        .strokeWidth(1.6)
        .position({ x: 2.2, y: 2.2 })
    }.width(20).height(20)
  }

  /** 原版 ThemeModePill：40vp 圆，点击循环 跟随系统→浅色→深色→跟随系统。 */
  @Builder
  themeModePill() {
    Stack({ alignContent: Alignment.Center }) {
      if (this.themeMode === 'Light') {
        this.themeIconSun()
      } else if (this.themeMode === 'Dark') {
        this.themeIconMoon()
      } else {
        this.themeIconSystem()
      }
    }
    .width(40).height(40)
    .backgroundColor(AppColors.primarySoft)
    .borderRadius(20)
    .clip(true)
    .onClick(() => {
      ThemeManager.cycle(getContext() as common.UIAbilityContext);
    })
  }

  /** 原版 TodayScreen Header：上方「今天/昨天/前天 · 星期X」，下方大日期；右侧搜索圆钮 + 主题胶囊。 */
  @Builder
  homeHeader() {
    Row({ space: 8 }) {
      Column({ space: 3 }) {
        Text(this.headerLine())
          .fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
        Text(this.monthDayLabel())
          .fontSize(30).fontWeight(FontWeight.Bold).fontColor(AppColors.text)
      }
      .alignItems(HorizontalAlign.Start)
      .layoutWeight(1)
      .onClick(() => {
        // 首页日期点进 Memory：沿用 Memory 的按天选日/月历回看（优化项，原版 Header 不可点）。
        ShellNav.requestMemory({ day: this.homeDay(), byDay: 'true' });
      })

      this.searchButton()
      this.themeModePill()
    }
    .width('100%')
    .padding({ left: 4, right: 4 })
    .alignItems(VerticalAlign.Bottom)
  }

  private dateLabel(): string {
    const d: Date = this.homeDateOf(this.dayOffset);
    const weeks: string[] = ['星期日', '星期一', '星期二', '星期三', '星期四', '星期五', '星期六'];
    return `${d.getMonth() + 1}月${d.getDate()}日 ${weeks[d.getDay()]}`;
  }

  build() {
    Stack({ alignContent: Alignment.Bottom }) {
    Column({ space: 12 }) {
      this.homeHeader()
      if (this.dueBanner !== '') {
        Row({ space: 8 }) {
          Column({ space: 2 }) {
            Text('该做了').fontSize(10).fontColor(AppColors.amber)
            Text(this.dueBanner).fontSize(13).fontColor(AppColors.text)
              .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
          }.layoutWeight(1).alignItems(HorizontalAlign.Start)
          Button('完成了').height(30).fontSize(11).padding({ left: 10, right: 10 })
            .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent)
            .onClick(() => {
              this.finishBanner();
            })
          Button('知道了').height(30).fontSize(11).padding({ left: 10, right: 10 })
            .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub)
            .onClick(() => {
              this.dueBanner = '';
              this.dueBannerId = '';
            })
        }
        .width('100%').padding(10).borderRadius(12)
        .backgroundColor(AppColors.amberSoft)
        .border({ width: 1, color: AppColors.amber })
      }
      if (this.crashBanner !== '') {
        Row({ space: 8 }) {
          Column({ space: 2 }) {
            Text(this.crashBanner).fontSize(12).fontColor(AppColors.text).maxLines(2)
            Text('导出诊断包发给开发，方便查原因').fontSize(10).fontColor(AppColors.sub)
          }.layoutWeight(1).alignItems(HorizontalAlign.Start)
          Button(this.crashBusy ? '生成中…' : '导出')
            .height(30).fontSize(11).padding({ left: 10, right: 10 })
            .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent)
            .onClick(() => {
              this.exportCrashDiag();
            })
          Button('知道了').height(30).fontSize(11).padding({ left: 10, right: 10 })
            .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub)
            .onClick(() => {
              const ctx = getContext() as common.UIAbilityContext;
              CrashLog.markSeen(ctx);
              this.crashBanner = '';
            })
        }
        .width('100%').padding(10).borderRadius(12)
        .backgroundColor(AppColors.dangerSoft)
        .border({ width: 1, color: AppColors.danger })
      }
List({ space: 0, scroller: this.homeScroller }) {
        LazyForEach(this.homeRowSource, (row: HomeLazyRow) => {
          ListItem() {
            this.homeLazyItem(row)
          }
        }, (row: HomeLazyRow) => row.key)
      }
      .layoutWeight(1)
      .width('100%')
      // 用户要求：首页隐藏滚动条（对齐原版无滚动条观感）。
      .scrollBar(BarState.Off)
      .cachedCount(3)
      .onScrollIndex((start: number, end: number) => {
        this.homeFirstIndex = start;
      })
    }
    // #226 对齐原版：bottomPad 不再垫在页面根容器上（那样会缩出 92vp 灰底区、把列表截在胶囊上方），
    // 页面占满整屏，胶囊由 MainShell 叠在上面，滚动内容穿过胶囊并在末尾留出 bottomPad + 24。
    .padding({
      left: AppMetrics.pagePadding,
      right: AppMetrics.pagePadding,
      top: AppMetrics.pagePadding
    })
    .width('100%')
    .height('100%')
    .backgroundColor(AppColors.bg)
    .alignItems(HorizontalAlign.Start)
    this.undoBar()
    }
    .width('100%')
    .height('100%')
  }
}

/**
 * 旧路由兼容页（#194 方案 B）：pages/Record 不再是默认入口（EntryAbility 默认载 MainShell），
 * 若外部/旧深链仍按这个地址打开，就转回主壳的「今天」页签，避免出现没有 Dock 的孤页。
 */
@Entry
@Component
struct RecordPage {
  aboutToAppear(): void {
    Runtime.shellTab = 0;
    router.replaceUrl({ url: 'pages/MainShell' }).catch((e: Error) => {
      log('record_host_redirect_error', e.message);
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







