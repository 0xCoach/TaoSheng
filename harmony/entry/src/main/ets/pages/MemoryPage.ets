/**
 * 记忆页：把已经落盘的整理结果真正显示出来。
 * 四个页签：整理（事件 + 提取项）/ 待办（完成、撤回、新增、删除）/ 原文（跨天搜索与逐行回放）/ 文档（预览与重推）。
 * 事件读 digest，提取项读 items.json 永久归档；待办状态单独存 todos_state.json。
 */
import { promptAction, router } from '@kit.ArkUI';
import { common } from '@kit.AbilityKit';
import { notificationManager } from '@kit.NotificationKit';
import { fileIo } from '@kit.CoreFileKit';
import { BusinessError, pasteboard } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Player } from '../core/Player';
import { DigestEvent, DigestItem, DigestResult } from '../core/Digest';
import { MemoryStore, StoredItem, TodoItem, TodoState, TodoMergeGroup } from '../core/MemoryStore';
import { TodoAgenda, Agenda, AgendaDay, AgendaLater, CalMark, agendaDueDay, agendaMd, agendaWeekday } from '../core/TodoAgenda';
import { SegmentStore, TranscriptRow } from '../core/SegmentStore';
import { Origin } from '../core/Origin';
import { Stars, StarRec, StarProgress } from '../core/Stars';
import { Marks, MarkRec, MARK_SRC_PLAYBACK } from '../core/Marks';
import { Highlights } from '../core/Highlights';
import { StarWatch } from '../core/StarWatch';
import { Export, ExportFormat } from '../core/Export';
import { PushDaily, PushRecord } from '../core/PushDaily';
import { DailyDocBuilder, DailyDoc } from '../core/DailyDoc';
import { TodoReminder } from '../core/TodoReminder';
import { QuickVoice } from '../core/QuickVoice';
import { ManualTodo, ManualTodoDraft, ManualTodoDrafts } from '../core/ManualTodo';
import { Reminders, hasClock } from '../core/Reminders';
import { PhoneCalendar, StrongCalendarSync } from '../core/PhoneCalendar';
import { Rhythm, DayRhythm, RhythmBaseline } from '../core/Rhythm';
import { checkMerge, mergeEvents, undoHint, MERGE_MAX_GAP_MS, MergeSpan } from '../core/Merge';
import { Situation, SituationLine } from '../core/Situation';
import { Diary, ReviewDoc, ReviewSection, ReviewLine } from '../core/Diary';
import { DayDiary, DayDiaryGroups, DIARY_NOTE_CATS } from '../core/DayDiary';
import { Settings, AppFlags } from '../core/Settings';
import { AppColors, AppHeader, AppMetrics, EmptyState, StatusPill } from '../common/AppUi';
import { AppMotion } from '../common/AppMotion';
import { ThemeManager } from '../common/AppTheme';
import { ShellNav, ShellParams, SHELL_TAB_MEMORY } from '../common/ShellNav';
import { EventSheetStore } from '../common/EventSheetStore';
import { ItemSheetStore } from '../common/ItemSheetStore';
import { SwipeRow } from '../common/SwipeRow';
import { Nav } from '../common/Nav';
import { Runtime } from '../core/Runtime';
import { ThingsTab } from './ThingsView';
import { TopicTab } from './TopicView';
import { Privacy, PrivacyResult } from '../core/Privacy';
import { Redo, RedoEstimate, RedoOutcome, RedoUndoInfo, REDO_DIGEST, REDO_TRANS, REDO_TRANS_DIGEST,
  REDO_MAX_AGE_MS } from '../core/Redo';
import { Providers, ProviderRec } from '../core/Providers';
import { AsrRouter, ASR_CUSTOM, ASR_DOUBAO } from '../core/AsrRouter';
import { EnvSound } from '../core/EnvSound';
import { EnvFlaggedStore } from '../common/EnvFlaggedSheet';
import { Skills, SkillCard, SkillValue, SkillFieldDef, CardQuote, SkillDef } from '../core/Skills';
import { SkillEngine } from '../core/SkillEngine';
import { SkillIcon, SkillTints } from '../common/SkillIcon';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

/** 已完成按完成日期分组（待办页「已完成」栏，对齐原版 Grouping.Done）。 */
interface CardDayGroup {
  day: string;
  cards: SkillCard[];
}

interface DoneGroup {
  day: string;
  items: TodoItem[];
}

/** 待确认按来源日分组（对齐原版 groupedItems Grouping.Mentioned）。 */
interface PendingDayGroup {
  day: string;
  items: TodoItem[];
}

interface ReminderLeadOpt {
  min: number;
  label: string;
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function clock(ms: number): string {
  const d: Date = new Date(ms);
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

function dayShort(day: string): string {
  if (day.length === 10) {
    return `${day.substring(5, 7)}-${day.substring(8, 10)}`;
  }
  return day;
}

/** #232 性能：ForEach 分组 key 只反映这一组待办自身是否变化，不再拼全局 listRev，
 * 这样切换页签/勾选一条时，未变化的行可以复用，不必整页重建。 */
function todoFp(items: TodoItem[]): string {
  let s: string = '';
  for (let i = 0; i < items.length; i++) {
    const t: TodoItem = items[i];
    s += `${t.id}:${t.done ? 1 : 0}:${t.due}:${t.content}~`;
  }
  return s;
}


function dateAdd(day: string, n: number): string {
  const d: Date = new Date(`${day}T00:00:00`);
  d.setDate(d.getDate() + n);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

function two(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

interface DiaryFilterOpt {
  key: string;
  label: string;
  count: number;
}

interface DiaryEventGroup {
  part: string;
  events: DigestEvent[];
}

/**
 * #285 记忆页按天列表的扁平行（对齐原版 DayDiary.kt 的 LazyColumn：一件事 / 一句原话各占一个 item）。
 * 展示字段在 rebuildDiaryRows() 里一次算好，item 构建时不再逐行扫提取项 / 环境音 / 星标。
 */
class DiaryLazyRow {
  kind: string;
  key: string;
  day: string = '';
  part: string = '';
  count: number = 0;
  label: string = '';
  text: string = '';
  first: boolean = false;
  last: boolean = false;
  event: DigestEvent | undefined = undefined;
  line: TranscriptRow | undefined = undefined;
  stored: StoredItem | undefined = undefined;
  from: number = 0;
  to: number = 0;
  category: string = '';
  who: string = '';
  clockStr: string = '';
  title: string = '';
  media: boolean = false;
  starred: boolean = false;
  edited: boolean = false;
  summary: string = '';
  envLine: string = '';
  envDone: boolean = false;
  cats: DiaryCatCount[] = [];
  lineTime: string = '';
  lineWho: string = '';

  constructor(kind: string, key: string, day: string = '') {
    this.kind = kind;
    this.key = key;
    this.day = day;
  }
}

/** LazyForEach 数据源：切日 / 切筛选 / 展开原话时整表 reload，只创建当前屏可见的 item。 */
class DiaryRowSource implements IDataSource {
  private rows: DiaryLazyRow[] = [];
  private listeners: DataChangeListener[] = [];

  totalCount(): number {
    return this.rows.length;
  }

  getData(index: number): DiaryLazyRow {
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

  setRows(rows: DiaryLazyRow[]): void {
    this.rows = rows;
    for (let i = 0; i < this.listeners.length; i++) {
      this.listeners[i].onDataReloaded();
    }
  }
}

interface DiaryCatCount {
  category: string;
  count: number;
}

function memCatColor(cat: string): string {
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

function memCatBg(cat: string): string {
  return `#24${memCatColor(cat).substring(1)}`;
}

function memPartOfDay(ms: number): string {
  if (ms <= 0) {
    return '未标时间';
  }
  const h: number = new Date(ms).getHours();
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

function memDayLabel(day: string): string {
  const today: string = MemoryStore.today();
  if (day === today) {
    return '今天';
  }
  if (day === dateAdd(today, -1)) {
    return '昨天';
  }
  if (day === dateAdd(today, -2)) {
    return '前天';
  }
  if (day.length === 10) {
    return `${parseInt(day.substring(5, 7), 10)}月${parseInt(day.substring(8, 10), 10)}日`;
  }
  return day;
}

/** 原版 friendlyDue：今天/明天/后天/周X/已过 M月d日/M月d日，有具体时刻再带 HH:mm。 */
function memFriendlyDue(due: string): string {
  const s: string = due.trim();
  if (s.length < 10) {
    return s;
  }
  const y: number = parseInt(s.substring(0, 4), 10);
  const m: number = parseInt(s.substring(5, 7), 10);
  const d: number = parseInt(s.substring(8, 10), 10);
  if (isNaN(y) || isNaN(m) || isNaN(d)) {
    return s;
  }
  const dt: Date = new Date(y, m - 1, d);
  const now: Date = new Date();
  const today: Date = new Date(now.getFullYear(), now.getMonth(), now.getDate());
  const days: number = Math.round((dt.getTime() - today.getTime()) / 86400000);
  const weekCn: string[] = ['周日', '周一', '周二', '周三', '周四', '周五', '周六'];
  let out: string = '';
  if (days === 0) {
    out = '今天';
  } else if (days === 1) {
    out = '明天';
  } else if (days === 2) {
    out = '后天';
  } else if (days >= 3 && days <= 6) {
    out = weekCn[dt.getDay()];
  } else if (days < 0) {
    out = `已过 ${m}月${d}日`;
  } else {
    out = `${m}月${d}日`;
  }
  return hasClock(s) ? `${out} ${s.substring(11, 16)}` : out;
}

/** 到期字符串转本地毫秒；只有日期时落到当天 00:00。解析失败返回 0。 */
function memDueMs(due: string): number {
  const s: string = due.trim();
  if (s.length < 10) {
    return 0;
  }
  const y: number = parseInt(s.substring(0, 4), 10);
  const m: number = parseInt(s.substring(5, 7), 10);
  const d: number = parseInt(s.substring(8, 10), 10);
  if (isNaN(y) || isNaN(m) || isNaN(d)) {
    return 0;
  }
  const dt: Date = new Date(y, m - 1, d);
  if (hasClock(s)) {
    const hh: number = parseInt(s.substring(11, 13), 10);
    const mm: number = parseInt(s.substring(14, 16), 10);
    if (!isNaN(hh) && !isNaN(mm)) {
      dt.setHours(hh, mm, 0, 0);
    }
  }
  return dt.getTime();
}

/** 原版 formatStamp：今天/昨天/前天/今年 M月d日/跨年 yyyy年M月d日 + HH:mm。 */
function memStamp(ms: number): string {
  const dt: Date = new Date(ms);
  const now: Date = new Date();
  const d: Date = new Date(dt.getFullYear(), dt.getMonth(), dt.getDate());
  const t: Date = new Date(now.getFullYear(), now.getMonth(), now.getDate());
  const days: number = Math.round((t.getTime() - d.getTime()) / 86400000);
  let day: string = '';
  if (days === 0) {
    day = '今天';
  } else if (days === 1) {
    day = '昨天';
  } else if (days === 2) {
    day = '前天';
  } else if (dt.getFullYear() === now.getFullYear()) {
    day = `${dt.getMonth() + 1}月${dt.getDate()}日`;
  } else {
    day = `${dt.getFullYear()}年${dt.getMonth() + 1}月${dt.getDate()}日`;
  }
  return `${day} ${two(dt.getHours())}:${two(dt.getMinutes())}`;
}

@Component
export struct MemoryView {
  /**
   * #194 方案 B：作为 MainShell 常驻页签嵌入。
   * - startMode='memory'（记忆页签）：按天/按类完整功能；
   * - startMode='todo'（待办页签）：同一套内核直接落在待办（cat=8），隐藏按天按类条与类别胶囊，标题为“待办”。
   * 两个实例各自保存状态与数据，互不干扰。
   */
  @Prop embedded: boolean = false;
  @Prop startMode: string = 'memory';
  @Prop @Watch('onActiveChange') active: boolean = true;
  @Prop bottomPad: number = 0;
  /** 记忆 / 待办两条 ShellNav 请求通道序号（只在各自实例里响应）。 */
  @StorageProp('shellMemReqSeq') @Watch('onMemReq') memReqSeq: number = 0;
  @StorageProp('shellTodoReqSeq') @Watch('onTodoReq') todoReqSeq: number = 0;
  /** 再点当前底栏页签：记忆页回默认「今天」并回顶（对齐原版重新进入的默认态）。 */
  @StorageProp('shellReselectSeq') @Watch('onReselect') reselectSeq: number = 0;
  @StorageProp('shellReselectTab') reselectTab: number = 0;
  /** 全局事件详情抽屉改/删/标重点后广播：按天数据与重点清单重读。 */
  @StorageProp('eventDataSeq') @Watch('onEventDataSeq') eventDataSeq: number = 0;
  /** #240 环境声音记录/开关变化广播：当前在记忆页就重读这天（时间线/卡片环境行与疑似影视标记自动刷新）。 */
  @StorageProp('envDataSeq') @Watch('onEnvDataSeq') envDataSeq: number = 0;
  /** 按天回顾导语的“重新生成”二次确认、完整回顾浮层、按类“更多”旧工具菜单。 */
  @State reviewConfirm: boolean = false;
  @State @Watch('onOverlayChange') reviewSheetOpen: boolean = false;
  @State @Watch('onOverlayChange') moreOpen: boolean = false;
  /** 主壳返回键/隐藏 Dock 的协作通道：记忆内底部浮层打开时盖住 Dock，返回键先关浮层。 */
  @StorageProp('memoryOverlayCloseSeq') @Watch('onOverlayCloseReq') overlayCloseSeq: number = 0;
  private reviewConfirmTimer: number = -1;
  /** #235 记忆页底部浮层统一动效（对齐原版 ModalBottomSheet）：遮罩淡入淡出 + 面板自下滑入滑出。 */
  @State overlayY: number = 900;
  @State overlayA: number = 0;
  private overlayWasOpen: boolean = false;
  private overlayTimer: number = -1;
  private searchCtx: CanvasRenderingContext2D = new CanvasRenderingContext2D(new RenderingContextSettings(true));
  /** 最近一次消费 ShellNav 请求的时刻：切页签触发的常规刷新避免紧跟着重复载入。 */
  private lastPendingAt: number = 0;
  @State days: string[] = [];
  @State day: string = MemoryStore.today();
  @State tab: number = 0;
  /** P5 对齐原版：记忆页分「按天 / 按类」两种看法，默认按天。 */
  @State byDay: boolean = true;
  /** 按类页签：0 重点 / 1 寻物 / 2 灵感 / 3 关键信息 / 4 决定 / 5 知识 / 6 卡片 / 7 整理 / 8 待办 / 9 原文 / 10 文档 / 11 专题。 */
  @State cat: number = 0;
  /** 按天：日期条（周视图 / 展开月历）。 */
  @State stripMonthOpen: boolean = false;
  @State stripMonth: string = MemoryStore.today().substring(0, 7);
  /** 按天：时间线筛选与顺序。 */
  @State dayFilter: string = 'all';
  @State newestFirst: boolean = false;
  @State linesOpen: boolean = false;
  /** 按天：当天待办三组 + 笔记 + 分类页签用的全量条目/重点。 */
  @State dayMentioned: TodoItem[] = [];
  @State dayDue: TodoItem[] = [];
  @State dayDone: TodoItem[] = [];
  @State dayNotes: StoredItem[] = [];
  @State catItems: StoredItem[] = [];
  @State starList: StarRec[] = [];
  /** 导出日记面板。 */
  @State @Watch('onOverlayChange') exportOpen: boolean = false;
  @State exportRange: number = 0;
  @State exportWithLines: boolean = false;
  @State exportBusy: boolean = false;
  @State exportFrom: string = MemoryStore.today();
  @State exportTo: string = MemoryStore.today();
  @State diaryCloudSync: boolean = false;
  @State diarySyncMsg: string = '';
  /** 行 id → 1 起行号，按天事件筛「有待办/灵感」用。 */
  private rowNoById: Map<string, number> = new Map<string, number>();
  /** #242 技能卡：当天卡片区 / 按类卡片 / 全局串行打开同一详情浮层。 */
  @State cards: SkillCard[] = [];
  @State allCards: SkillCard[] = [];
  @State @Watch('onOverlayChange') cardOpen: boolean = false;
  @State cardSel: SkillCard | undefined = undefined;
  // #243 卡片矢量图标与主题底色（对齐原版 SkillVisuals.TINTS）
  @StorageProp('appThemeDark') isDark: boolean = false;
  private cardEditing: boolean = false;
  private cardVals: SkillValue[] = [];
  private cardEditDay: string = '';
  @State cardEditOpen: boolean = false;
  @State cardEditVals: SkillValue[] = [];
  @State cardBusy: boolean = false;
  @State cardMsg: string = '';
  @State @Watch('onOverlayChange') makeOpen: boolean = false;
  @State makeBusy: boolean = false;
  @State makeMsg: string = '';
  @State makeDefs: SkillDef[] = [];
  @State cardEditTexts: string[] = [];
  @State skillTick: number = 0;
  @StorageProp('skillDataSeq') @Watch('onSkillDataBump') skillDataSeq: number = 0;
  @State events: DigestEvent[] = [];
  @State viewEvents: DigestEvent[] = [];
  /** 当天已标重点的事件键（day|from|to）；重点真身存在 files/stars.json。 */
  @State starKeys: string[] = [];
  /** 全部重点条数，给“留了 N 处重点原声”这类文案用。 */
  @State starTotal: number = 0;
  /** 每件重点的进展行（与 starKeys 同下标），对齐原版“标星与进展”。 */
  @State starProgKeys: string[] = [];
  @State starProgNotes: string[] = [];
  @State items: DigestItem[] = [];
  @State rows: TranscriptRow[] = [];
  /** 当天的手动标记（打点），对齐原版 marks 表：时刻 + 前后窗口 + 备注。 */
  @State marks: MarkRec[] = [];
  /** 标记卡默认折叠：不打点的日子不占一屏。 */
  @State markOpen: boolean = false;
  @State docText: string = '';
  /** “我的重点”全文（跨天累计，与推送坚果云的同一份），默认折叠。 */
  @State highlightText: string = '';
  @State hlOpen: boolean = false;
  @State todos: TodoItem[] = [];
  @State pendingTodos: TodoItem[] = [];
  /** 0=未完成 1=已完成 2=待确认（对齐原版三栏：待确认 N / 未完成 N / 已完成）。 */
  @State todoMode: number = 0;
  /** 进待办页只自动选一次初始栏（待确认→未完成→已完成，取第一个有内容的）。 */
  @State todoTabInited: boolean = false;
  /** 已完成栏「最近 N 天」，点「查看更早」每次 +30 天。 */
  @State doneWindow: number = 7;
  private ignoreArmTimer: number = -1;
    @State selecting: boolean = false;
  @State selectedIds: string[] = [];
  @State includeDone: boolean = false;
  /** 已完成只显示近 7 天，更早的点开才看。 */
  @State doneFold: boolean = false;
  /** 待确认只显示近 3 天，更早的点开才看。 */
  @State pendingFold: boolean = false;
  @State pendingOlderOpen: boolean = false;
  /** 「全部忽略」是否已按过一次（两次确认，对齐原版 ignoreArmed）。 */
  @State pendingIgnoreArm: boolean = false;
  /** 约定提醒浮层（对齐原版 ReminderSheet）。 */
  @State @Watch('onOverlayChange') reminderOpen: boolean = false;
  @State reminderEvening: boolean = true;
  @State reminderHour: number = 21;
  @State reminderLead: number = 15;
  /** 日历条上选中的那天（原版 selectedDay）：只影响高亮与回看，不过滤列表。 */
  @State selDay: string = MemoryStore.today();
  @State calOpen: boolean = false;
  @State calMonth: string = MemoryStore.today().substring(0, 7);
  /** 已过期卡：收起时只给三条预览。 */
  @State overdueOpen: boolean = false;
  /** 「下周 / 本月晚些时候 / N 月」哪几组是展开的。 */
  @State laterOpen: string[] = [];
  /** 按天 agenda，loadDay() 之后算一次（逾期 / 7 天 / 之后 / 随时做）。 */
  @State agOverdue: TodoItem[] = [];
  @State agDays: AgendaDay[] = [];
  @State agLater: AgendaLater[] = [];
  @State agFree: TodoItem[] = [];
  /** day -> 日历格上的点，跟 agenda 一起刷新。 */
  private calMarks: Map<string, CalMark> = new Map<string, CalMark>();
  /** 换筛选/点日历某天后把列表拉回顶部，别让用户停在原来的位置看不见内容。 */
  private listScroller: Scroller = new Scroller();
  /** 原文页签自己的滚动器：搜索结果点进来要能滚到那一行。 */
  private txScroller: Scroller = new Scroller();
  /** 整理页签的滚动器 + 每个事件卡的纵向偏移：搜索结果点事件要能滚到那张卡。 */
  private evScroller: Scroller = new Scroller();
  private evOffsets: Map<number, number> = new Map<number, number>();
  /** 待确认列表的滚动器 + 每条待办展开编辑后的纵向偏移：搜索点待办要能滚到那个编辑器。 */
  private pdScroller: Scroller = new Scroller();
  private pdOffsets: Map<string, number> = new Map<string, number>();
  /** #285 按天列表：扁平化行数据源 + 自己的滚动器；切日只重建屏内可见行。 */
  private diaryDs: DiaryRowSource = new DiaryRowSource();
  private diaryScroller: Scroller = new Scroller();
  private diaryFilterOpts: DiaryFilterOpt[] = [];
  private diaryFilteredN: number = 0;
  /** #285 按类：重点 / 分类笔记的扁平行数据源；把整月几十上百条从 Scroll+Column 改成懒加载列表。 */
  private catDs: DiaryRowSource = new DiaryRowSource();
  /** 整理页签（节奏 / 每日回顾 / 我的重点）的滚动器 + 回顾卡的纵向偏移：搜索点回顾要能滚到那张卡。 */
  private docScroller: Scroller = new Scroller();
  @State reviewY: number = -1;
  @State focusReview: boolean = false;
  /** 从搜索页点过来的定位：某一行的 id，或某个事件的起始行号。 */
  @State focusRowId: string = '';
  @State focusEvent: number = 0;
  @State search: string = '';
  @State @Watch('onOverlayChange') adding: boolean = false;
  /** 新增浮层步骤：type 自然语言输入 / review 确认待办卡。 */
  @State addStep: string = 'type';
  @State newContent: string = '';
  /** 确认页的来源原话、来源方式（typed/voice）、是否模型拆卡成功。 */
  @State draftSource: string = '';
  @State draftOrigin: string = 'typed';
  @State draftParsed: boolean = true;
  /** 确认页每张可编辑卡（与 draftContents 等数组按下标对应）；对齐原版 DraftSheet。 */
  @State draftContents: string[] = [];
  @State draftCats: string[] = [];
  @State draftKinds: string[] = [];
  @State draftDues: string[] = [];
  @State draftWhos: string[] = [];
  @State draftStrongs: boolean[] = [];
  @State draftDefaultDay: string = '';
  @State draftToCalendar: boolean = false;
  /** 正在展开时间编辑的卡片下标（-1 没有）。 */
  @State draftPick: number = -1;
  /** 时间编辑里是否带具体时刻（false=全天）。 */
  @State pickWithTime: boolean = false;
  /** 模型正在拆卡（点按/语音共用）；期间加号不可重复触发。 */
  @State draftWorking: boolean = false;
  /** 按住说话：0 空闲 1 收音中 2 识别中。 */
  @State quickStage: number = 0;
  @State quickMsg: string = '';
  @State quickCancelArmed: boolean = false;
  private fabTimer: number = -1;
  private fabDownAt: number = 0;
  private fabStartY: number = 0;
  private fabHolding: boolean = false;
  private fabSeq: number = 0;
  private fabBeginP: Promise<void> | null = null;
  /** 每次拆卡请求的编号：面板被关掉/重新打开后，旧请求回来不再覆盖界面。 */
  private draftSeq: number = 0;
  /** 「随时做（无到期）」的手动顺序，拖动后立即回写。 */
  @State orderIds: string[] = [];
  @State msg: string = '';
  @State digestMsg: string = '';
  @State busy: boolean = false;
  @State playingId: string = '';
  /** day -> 这天还有没有原声。按天缓存，最多几天，不逐行 stat。 */
  private audioDayCache: Map<string, boolean> = new Map<string, boolean>();
  /** 正在改的原文行 id，空=没在改。 */
  @State editRowId: string = '';
  @State editRowText: string = '';
  /** 本次编辑要并进来的行 id（点「与上一行合并」攒下的）。 */
  @State editMergeIds: string[] = [];
  /**
   * 上一次原文合并/拆分的撤销快照：被删掉的原始行整条留着，撤销时原样写回。
   * 只留最近一次（原版 D3 合并也是单步撤销），切天/刷新即失效，避免拿旧快照覆盖新原文。
   */
  private spliceUndoDay: string = '';
  private spliceUndoRows: TranscriptRow[] = [];
  /** 事件卡情境行缓存（天_起_止_行数 → 行），避免每帧重算全天媒体段。 */
  private sitCache: Map<string, SituationLine[]> = new Map();
  private spliceUndoAdded: string[] = [];
  @State spliceNote: string = '';
  @State exportMsg: string = '';
  @State pushLog: PushRecord[] = [];
  @State pushMsg: string = '';
  @State pushing: boolean = false;
  @State editIdx: number = -1;
  @State editContent: string = '';
  @State editDue: string = '';
  @State editWho: string = '';
  @State eventEditIdx: number = -1;
  /** D3 合并：选择态 / 已选 key（`from_to`，事件没有 id，用时间范围当身份）/ 撤销快照 */
  @State mergeMode: boolean = false;
  @State mergeSel: string[] = [];
  @State mergeUndo: DigestEvent[] = [];
  /** 合并前的重点快照：撤销合并时原样还原，别把重点挂在已经不存在的区间上。 */
  private mergeStarSnap: StarRec[] = [];
  @State mergeNote: string = '';
  /** 选择模式用来干什么：'' 没进 'merge' 合并 / 'redo' 重做。两件事共用一套勾选 UI。 */
  @State pickFor: string = '';
  /** 重做面板：范围三档 + 估算 + 进行中的阶段文案。 */
  @State redoSheet: boolean = false;
  @State redoScope: string = REDO_DIGEST;
  @State redoEst: RedoEstimate | undefined = undefined;
  @State redoMsg: string = '';
  @State redoBusy: boolean = false;
  /** 重做时选的转写来源：''=跟随全局当前；custom/doubao 覆盖。 */
  @State redoAsrSource: string = '';
  /** 重做时选的整理模型 id：''=主备默认。 */
  @State redoLlmProviderId: string = '';
  /** 还能撤销的重做（一天内最近一次）：0 = 没有。 */
  @State undoAt: number = 0;
  @State undoTitle: string = '';
  @State undoScope: string = '';
  /** 提取项默认只显示这么多条，其余折叠（避免整页无限变长）。 */
  @State itemsShown: number = 20;
  /** 正在就地编辑的待办 id（'' 表示没有）。 */
  @State editingTodoId: string = '';
  @State etContent: string = '';
  @State etDue: string = '';
  @State etWho: string = '';
  @State etCategory: string = '待办';
  @State etStrong: boolean = false;
  /** 已加进手机日历的日程 id（0 = 没加）。 */
  @State etEventId: number = 0;
  /** 到期滚轮：展开时显示日期+时间两个滚轮。 */
  @State pickDue: boolean = false;
  @State pickDate: Date = new Date();
  @State pickHour: number = 9;
  @State pickMin: number = 0;
  /** 从首页点某条待确认带过来的 id，进页面后自动展开编辑。 */
  @State openTodoId: string = '';
  /** 从搜索点专题命中的 id：切到专题页签并直接打开这一场（原版 TopicUi.openTopic）。 */
  @State openTopicId: number = 0;
  /** 进页面时刻，只在第一次 reloadDays 后打一条首屏耗时。 */
  private tEnter: number = 0;
  /** 待办详情里的原话出处（依据原话 + 听原声）。 */
  @State originText: string = '';
  @State originRow: TranscriptRow | undefined = undefined;
  @State originLoading: boolean = false;
  @State eventTitle: string = '';
  @State eventSummary: string = '';
  @State eventPoints: string = '';
  @State listRev: number = 0;
  @State rhythm: DayRhythm | undefined = undefined;
  @State rhythmBase: RhythmBaseline | undefined = undefined;
  @State review: ReviewDoc | undefined = undefined;
  @State reviewMsg: string = '';
  @State reviewBusy: boolean = false;
  private rhythmCtx: CanvasRenderingContext2D = new CanvasRenderingContext2D(new RenderingContextSettings(true));
  private rhythmW: number = 0;
  // #232 性能：文档页重活（7 天基线 + 文档拼装）与按类列表改到下一帧做，点按/抽屉收起先出画面。
  @State extrasLoading: boolean = false;
  private extrasSeq: number = 0;
  private catListSeq: number = 0;

  aboutToAppear(): void {
    // 首帧埋点：进页面到数据上屏的耗时，用来对着“点记忆与待办卡”这条反馈做量化。
    this.tEnter = Date.now();
    // 首帧不等磁盘：日期列表、当天 items、转写、待办一次读全，几百毫秒全压在跳转那一下，
    // 点「记忆与待办」就先卡住再进页面。放到下一帧做，页面先画出来。
    // 顺带把顺序修正为“先读跳转参数，再 reloadDays”——reloadDays 里要用 openTodoId。
    setTimeout(() => {
      if (this.embedded) {
        // 待办实例初始就落在待办（cat=8）；记忆实例保持默认按天。
        if (this.startMode === 'todo') {
          this.byDay = false;
          this.cat = 8;
          this.tab = 1;
        }
        // 首帧前已经排队的跳转请求（如冷启动后马上点小组件/搜索）：创建即消费。
        const p: ShellParams | null = this.takePendingParams();
        if (p !== null) {
          this.applyNavParams(p);
          this.lastPendingAt = Date.now();
        }
      } else {
        // 旧独立页模式（host/自测直开）：沿用 router 参数。
        this.openTodoId = this.readTodoParam();
        this.readNavParams();
      }
      this.diaryCloudSync = AppFlags.diaryCloudSync;
      this.reloadDays();
      if (this.tEnter > 0) {
        log('memory_page_ready', `${Date.now() - this.tEnter}ms`);
        this.tEnter = 0;
      }
      this.syncReminders();
      const ctx = getContext() as common.UIAbilityContext;
      TodoReminder.check(ctx).then((n: number) => {
        if (n > 0) {
          this.msg = `已提醒 ${n} 条到期待办`;
        }
      }).catch((e: Error) => {
        log('todo_reminder_page_error', e.message);
      });
    }, 0);
  }

  /** 首页点“改”带过来的 todo id；没有就返回空串。 */
  private readTodoParam(): string {
    try {
      const p: Record<string, Object> | undefined =
        this.getUIContext().getRouter().getParams() as Record<string, Object> | undefined;
      if (p === undefined || p === null) {
        return '';
      }
      const v: Object | undefined = p.editTodo;
      return v === undefined || v === null ? '' : `${v}`;
    } catch (e) {
      log('memory_param_error', `${e}`);
      return '';
    }
  }

  aboutToDisappear(): void {
    this.stopPlay();
    this.reviewConfirm = false;
    this.reviewSheetOpen = false;
    this.exportOpen = false;
    this.moreOpen = false;
    this.reminderOpen = false;
    this.adding = false;
    if (this.fabTimer >= 0) {
      clearTimeout(this.fabTimer);
      this.fabTimer = -1;
    }
    if (QuickVoice.recording()) {
      QuickVoice.cancel();
    }
    AppStorage.setOrCreate<boolean>('memoryOverlayOpen', false);
    if (this.reviewConfirmTimer >= 0) {
      clearTimeout(this.reviewConfirmTimer);
      this.reviewConfirmTimer = -1;
    }
  }

  /** 记忆内底部浮层（回顾/导出/更多/待办新增）开关同步给 MainShell：隐藏 Dock + 返回键优先关闭。 */
  onSkillDataBump(): void {
    if (!this.active) {
      return;
    }
    this.skillTick++;
    this.loadDay();
  }

  onOverlayChange(): void {
    const open: boolean = this.reviewSheetOpen || this.exportOpen || this.moreOpen || this.reminderOpen || this.adding
      || this.cardOpen || this.makeOpen;
    AppStorage.setOrCreate<boolean>('memoryOverlayOpen', open);
    if (open && !this.overlayWasOpen) {
      // #235 首次打开：复位到屏幕下方 + 透明遮罩，下一帧滑入淡入。
      this.overlayWasOpen = true;
      if (this.overlayTimer >= 0) {
        clearTimeout(this.overlayTimer);
        this.overlayTimer = -1;
      }
      this.overlayY = 900;
      this.overlayA = 0;
      this.overlayTimer = setTimeout(() => {
        this.overlayTimer = -1;
        if (!this.overlayIsOpen()) {
          return;
        }
        this.getUIContext().animateTo(AppMotion.sheetInParam(), () => {
          this.overlayY = 0;
          this.overlayA = 1;
        });
      }, 16);
    } else if (!open) {
      if (this.overlayTimer >= 0) {
        clearTimeout(this.overlayTimer);
        this.overlayTimer = -1;
      }
      this.overlayWasOpen = false;
      this.overlayY = 900;
      this.overlayA = 0;
    }
  }

  private overlayIsOpen(): boolean {
    return this.reviewSheetOpen || this.exportOpen || this.moreOpen || this.reminderOpen || this.adding
      || this.cardOpen || this.makeOpen;
  }

  private currentOverlay(): string {
    if (this.cardOpen) {
      return 'card';
    }
    if (this.makeOpen) {
      return 'make';
    }
    if (this.reviewSheetOpen) {
      return 'review';
    }
    if (this.exportOpen) {
      return 'export';
    }
    if (this.moreOpen) {
      return 'more';
    }
    if (this.reminderOpen) {
      return 'reminder';
    }
    if (this.adding) {
      return 'add';
    }
    return '';
  }

  /** 带动效关闭某个记忆页浮层：下滑淡出后再真正关掉。 */
  private closeOverlayAnimated(which: string): void {
    if (!this.overlayIsOpen()) {
      return;
    }
    if (which === 'add') {
      // 关新增面板先作废进行中的拆卡请求，别让慢响应在滑出动画里又把确认页翻出来。
      this.draftSeq++;
      this.draftWorking = false;
    }
    if (this.overlayTimer >= 0) {
      clearTimeout(this.overlayTimer);
      this.overlayTimer = -1;
    }
    this.getUIContext().animateTo(AppMotion.sheetOutParam(), () => {
      this.overlayY = 900;
      this.overlayA = 0;
    });
    this.overlayTimer = setTimeout(() => {
      this.overlayTimer = -1;
      this.overlayWasOpen = false;
      if (which === 'review') {
        this.reviewSheetOpen = false;
      } else if (which === 'export') {
        this.exportOpen = false;
      } else if (which === 'more') {
        this.moreOpen = false;
      } else if (which === 'reminder') {
        this.reminderOpen = false;
      } else if (which === 'add') {
        this.closeAddPanel();
      } else if (which === 'card') {
        this.cardOpen = false;
      } else if (which === 'make') {
        this.makeOpen = false;
      }
      this.overlayY = 900;
      this.overlayA = 0;
      AppStorage.setOrCreate<boolean>('memoryOverlayOpen', this.overlayIsOpen());
    }, AppMotion.SHEET_OUT_MS + 10);
  }

  onOverlayCloseReq(): void {
    // 返回键关闭浮层也走下滑淡出动效（对齐原版 ModalBottomSheet 返回键）。
    const which: string = this.currentOverlay();
    if (which === '') {
      this.closeAllOverlaysNow();
      return;
    }
    this.reviewConfirm = false;
    if (this.reviewConfirmTimer >= 0) {
      clearTimeout(this.reviewConfirmTimer);
      this.reviewConfirmTimer = -1;
    }
    this.closeOverlayAnimated(which);
  }

  /** 离开记忆页签时立即收起全部浮层（不做退场动画，避免定时器落在非当前页）。 */
  private closeAllOverlaysNow(): void {
    if (this.overlayTimer >= 0) {
      clearTimeout(this.overlayTimer);
      this.overlayTimer = -1;
    }
    this.overlayWasOpen = false;
    this.overlayY = 900;
    this.overlayA = 0;
    this.reviewSheetOpen = false;
    this.exportOpen = false;
    this.moreOpen = false;
    this.reminderOpen = false;
    this.cardOpen = false;
    this.makeOpen = false;
    this.cardEditOpen = false;
    this.reviewConfirm = false;
    this.closeAddPanel();
    if (this.reviewConfirmTimer >= 0) {
      clearTimeout(this.reviewConfirmTimer);
      this.reviewConfirmTimer = -1;
    }
    AppStorage.setOrCreate<boolean>('memoryOverlayOpen', false);
  }

  private beginEditRow(r: TranscriptRow): void {
    this.editRowId = r.id;
    this.editRowText = r.text;
    this.editMergeIds = [];
    log('transcript_edit_open', r.id);
  }

  private cancelEditRow(): void {
    this.editRowId = '';
    this.editRowText = '';
    this.editMergeIds = [];
  }

  /** 屏幕上这一行的上一条＝时间更晚的那句（列表最新在前）。搜到别天的行不给并。 */
  private aboveRow(r: TranscriptRow): TranscriptRow | undefined {
    for (let i = 0; i < this.rows.length; i++) {
      if (this.rows[i].id === r.id) {
        return i + 1 < this.rows.length ? this.rows[i + 1] : undefined;
      }
    }
    return undefined;
  }

  /** 这一行归谁：优先显示名，没有名字就用 A/B 编号。合并时拿它判「是不是同一个人」。 */
  private rowSpk(r: TranscriptRow): string {
    const nm: string = r.spkName ? r.spkName.trim() : '';
    return nm !== '' ? nm : `说话人${r.speaker}`;
  }

  /**
   * 与上一行合并：只把上方那句的文字按时间顺序接进编辑框，真落盘等点保存。
   * 用户还能在合并结果里继续回车断句，合并与拆分是同一套动作。
   *
   * 跨说话人不让合：原版每句只归一个人（`TranscriptLine.speaker`），把两个人的话并成一条，
   * 后一句的说话人就没地方放了（用户实测反馈过），声纹统计和整理里的人也会跟着错。
   */
  private mergeAbove(r: TranscriptRow): void {
    const up: TranscriptRow | undefined = this.aboveRow(r);
    if (up === undefined) {
      promptAction.showToast({ message: '上面没有可并的一句了' });
      return;
    }
    if (this.editMergeIds.indexOf(up.id) >= 0) {
      return;
    }
    const mySpk: string = this.rowSpk(r);
    const upSpk: string = this.rowSpk(up);
    if (mySpk !== upSpk) {
      log('transcript_merge_block', `${r.id}+${up.id}:spk=${r.speaker}/${up.speaker}`);
      promptAction.showToast({
        message: `这两句不是同一个人说的（上面是「${upSpk}」，这句是「${mySpk}」），不能并成一句；要合请先把说话人改成同一个`,
        duration: 4000
      });
      return;
    }
    const mine: string = this.editRowText.trim();
    const theirs: string = up.text ? up.text.trim() : '';
    this.editMergeIds.push(up.id);
    this.editRowText = mine === '' ? theirs : `${mine}\n${theirs}`;
    log('transcript_merge_pick', `${r.id}+${up.id}`);
  }

  /**
   * 编辑框内容 → 1..N 条原文。换行即句子边界；时长按字数分摊，总和守住原时间跨度
   * （跨度小于每段 200ms 时给最小 200ms，避免拆完所有句 startMs 相同、排序乱）。
   */
  private buildEditRows(r: TranscriptRow, parts: string[], mergeIds: string[]): TranscriptRow[] {
    const involved: TranscriptRow[] = [r];
    for (let i = 0; i < mergeIds.length; i++) {
      for (let k = 0; k < this.rows.length; k++) {
        if (this.rows[k].id === mergeIds[i]) {
          involved.push(this.rows[k]);
          break;
        }
      }
    }
    involved.sort((a: TranscriptRow, b: TranscriptRow) => a.startMs - b.startMs);
    const head: TranscriptRow = involved[0];
    let endMs: number = head.startMs + head.durMs;
    let peak: number = 0;
    let overlap: boolean = false;
    for (let i = 0; i < involved.length; i++) {
      const e: number = involved[i].startMs + involved[i].durMs;
      if (e > endMs) {
        endMs = e;
      }
      const p: number = involved[i].peakDb === undefined ? 0 : involved[i].peakDb as number;
      if (p > peak) {
        peak = p;
      }
      if (involved[i].overlap === true) {
        overlap = true;
      }
    }
    let span: number = endMs - head.startMs;
    if (span < 0) {
      span = 0;
    }
    const floor: number = 200 * parts.length;
    if (span < floor) {
      span = floor;
    }
    let total: number = 0;
    for (let i = 0; i < parts.length; i++) {
      total = total + parts[i].length;
    }
    const out: TranscriptRow[] = [];
    let cursor: number = head.startMs;
    for (let i = 0; i < parts.length; i++) {
      let dur: number = 0;
      if (i === parts.length - 1) {
        dur = head.startMs + span - cursor;
      } else {
        dur = total === 0 ? Math.round(span / parts.length) : Math.round(span * parts[i].length / total);
      }
      if (dur < 0) {
        dur = 0;
      }
      const row: TranscriptRow = {
        id: i === 0 ? head.id : `${head.id}#p${i + 1}`,
        day: head.day,
        startMs: cursor,
        durMs: dur,
        text: parts[i],
        speaker: head.speaker,
        spkName: head.spkName,
        spkScore: head.spkScore,
        spkProfile: head.spkProfile,
        at: head.at,
        model: head.model,
        segments: head.segments,
        peakDb: peak > 0 ? peak : head.peakDb,
        overlap: overlap,
        textManual: true,
        textEditedAt: Date.now(),
        manualFrom: involved.length,
        splitOf: parts.length > 1 ? head.id : ''
      };
      out.push(row);
      cursor = cursor + dur;
    }
    return out;
  }

  private saveEditRow(r: TranscriptRow): void {
    const parts: string[] = [];
    const raw: string[] = this.editRowText.split('\n');
    for (let i = 0; i < raw.length; i++) {
      const s: string = raw[i].trim();
      if (s !== '') {
        parts.push(s);
      }
    }
    if (parts.length === 0) {
      promptAction.showToast({ message: '内容不能为空' });
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    // 并了 N 行、文本又正好是 N+1 段：这些换行就是原来的行边界，用户没额外断句 → 合成一条。
    // 再多出来的换行才是用户自己划的句子边界，按拆句走。
    if (this.editMergeIds.length > 0 && parts.length === 1 + this.editMergeIds.length) {
      parts.splice(0, parts.length, parts.join(' '));
    }
    // 没并别的行、也没回车断句：走原来的原地改写，其它字段一个字都不动。
    if (parts.length === 1 && this.editMergeIds.length === 0) {
      if (parts[0] === r.text.trim()) {
        this.cancelEditRow();
        return;
      }
      const rowsBefore: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, r.day);
      const ok: boolean = SegmentStore.setText(ctx, r.day, r.id, parts[0]);
      log('transcript_edit_save', `${r.id}:${ok ? 1 : 0}`);
      if (ok) {
        const marked: number = MemoryStore.markTranscriptEdited(ctx, r.day, [r.id], rowsBefore, Date.now());
        this.cancelEditRow();
        this.loadDay();
        // 对齐原版 TranscriptScreen.editLine 的提示：被事件引用时可直接去事件详情重新整理
        promptAction.showToast({
          message: marked > 0 ? '已保存，可在事件详情重新整理' : '原话已修改，之后整理会用新的文字'
        });
      } else {
        promptAction.showToast({ message: '没写进去：这条原文可能已不在当天文件里' });
      }
      return;
    }
    const rows: TranscriptRow[] = this.buildEditRows(r, parts, this.editMergeIds);
    const removeIds: string[] = [r.id];
    for (let i = 0; i < this.editMergeIds.length; i++) {
      removeIds.push(this.editMergeIds[i]);
    }
    // 落盘前把被删的原始行整条拍下来（撤销要原样写回，不能只记 id）
    const snap: TranscriptRow[] = [];
    for (let i = 0; i < removeIds.length; i++) {
      for (let k = 0; k < this.rows.length; k++) {
        if (this.rows[k].id === removeIds[i]) {
          snap.push(this.rows[k]);
          break;
        }
      }
    }
    const rowsBefore: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, r.day);
    const ok: boolean = SegmentStore.spliceRows(ctx, r.day, removeIds, rows);
    log('transcript_splice_save', `${removeIds.length}->${rows.length}:${ok ? 1 : 0}`);
    if (ok) {
      // 并/拆句也改了原话：被删行落在哪些事件里，就给那些事件打「原话已改」标记
      const marked: number = MemoryStore.markTranscriptEdited(ctx, r.day, removeIds, rowsBefore, Date.now());
      const merged: number = removeIds.length;
      const split: number = rows.length;
      let note: string = '';
      if (merged > 1 && split > 1) {
        note = `已并 ${merged} 行、拆成 ${split} 句`;
      } else if (merged > 1) {
        note = `已合并 ${merged} 行`;
      } else {
        note = `已拆成 ${split} 句`;
      }
      this.cancelEditRow();
      if (snap.length > 0) {
        this.spliceUndoDay = r.day;
        this.spliceUndoRows = snap;
        this.spliceUndoAdded = [];
        for (let i = 0; i < rows.length; i++) {
          this.spliceUndoAdded.push(rows[i].id);
        }
        this.spliceNote = `${note} · 可撤销`;
      } else {
        this.spliceNote = '';
      }
      this.loadDay();
      promptAction.showToast({ message: marked > 0 ? `${note}，可在事件详情重新整理` : note });
    } else {
      promptAction.showToast({ message: '没写进去：这条原文可能已不在当天文件里' });
    }
  }

  /**
   * 撤销上一次原文合并/拆分：把新行删掉、把原始行整条写回原位。
   * `spliceRows` 的插入点就是第一次被删行的位置，原始行本来就是挨着的，写回去顺序不变。
   * 只对同一天有效，撤销成功后快照清空，避免重复撤销。
   */
  private undoSplice(): void {
    if (this.spliceUndoDay !== this.day || this.spliceUndoRows.length === 0) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const back: TranscriptRow[] = this.spliceUndoRows;
    const ok: boolean = SegmentStore.spliceRows(ctx, this.day, this.spliceUndoAdded, back);
    log('transcript_undo_splice', `${this.spliceUndoAdded.length}->${back.length}:${ok ? 1 : 0}`);
    if (!ok) {
      promptAction.showToast({ message: '没撤销成：这段原文可能已被别处改过，先刷新看看' });
      return;
    }
    this.spliceUndoRows = [];
    this.spliceUndoAdded = [];
    this.spliceNote = '';
    this.loadDay();
    promptAction.showToast({ message: `已回到改动前的 ${back.length} 行` });
  }

  private async exportDay(fmt: ExportFormat): Promise<void> {
    const ctx = getContext() as common.UIAbilityContext;
    this.exportMsg = '导出中…';
    const r = await Export.shareOrCopy(ctx, this.day, fmt);
    this.exportMsg = r;
    promptAction.showToast({ message: r.length > 26 ? r.substring(0, 26) : r });
    log('export_day', `${this.day}:${fmt}:${r}`);
  }

  /** 这一句上有没有标记（打点窗口覆盖到它就显示“已标”）。 */
  private markOfRow(r: TranscriptRow): MarkRec | undefined {
    const hits: MarkRec[] = Marks.covering(this.marks, r.startMs, r.durMs);
    return hits.length > 0 ? hits[hits.length - 1] : undefined;
  }

  /**
   * 在这一句上打点（对齐原版 Playback 来源：时刻取这一句的开始，不取“现在几点”）。
   * 已经标过的再点就是撤销，避免同一句上叠出一串重复标记。
   */
  private toggleMarkRow(r: TranscriptRow): void {
    const ctx = getContext() as common.UIAbilityContext;
    const hit: MarkRec | undefined = this.markOfRow(r);
    if (hit !== undefined) {
      Marks.remove(ctx, hit.id);
      this.marks = Marks.ofDay(Marks.load(ctx), this.day);
      promptAction.showToast({ message: '已撤销这句的标记' });
      return;
    }
    const rec: MarkRec | undefined = Marks.add(ctx, r.startMs, '', MARK_SRC_PLAYBACK);
    this.marks = Marks.ofDay(Marks.load(ctx), this.day);
    if (rec === undefined) {
      promptAction.showToast({ message: '没记上：标记文件写不进去' });
      return;
    }
    promptAction.showToast({ message: `已标记 ${clock(r.startMs)} 这一句，整理时这段会写得更细` });
  }

  /** 撤销标记卡里的一条。 */
  private dropMark(m: MarkRec): void {
    const ctx = getContext() as common.UIAbilityContext;
    if (Marks.remove(ctx, m.id)) {
      this.marks = Marks.ofDay(Marks.load(ctx), this.day);
      promptAction.showToast({ message: '已撤销这条标记' });
    }
  }

  /** 标记覆盖的原文：给标记卡显示“这段里说了什么”，最多两句。 */
  private markQuotes(m: MarkRec): string {
    const list: TranscriptRow[] = [];
    for (let i = 0; i < this.rows.length; i++) {
      const r: TranscriptRow = this.rows[i];
      const e: number = r.startMs + (r.durMs > 0 ? r.durMs : 1000);
      if (Marks.overlaps(Marks.startOf(m), Marks.endOf(m), r.startMs, e)) {
        list.push(r);
      }
    }
    if (list.length === 0) {
      return '这段里没有认出原话';
    }
    let s: string = '';
    for (let i = 0; i < list.length && i < 2; i++) {
      const t: string = list[i].text ? list[i].text.trim() : '';
      if (t !== '') {
        s += `${s === '' ? '' : ' / '}${t.length > 26 ? t.substring(0, 26) + '…' : t}`;
      }
    }
    return s === '' ? '这段里没有认出原话' : s;
  }

  /** 这一天的原声还在不在：按天判一次，避免 1400 行逐行查盘。 */
  private hasDayAudio(day: string): boolean {
    const hit: boolean | undefined = this.audioDayCache.get(day);
    if (hit !== undefined) {
      return hit;
    }
    const ctx = getContext() as common.UIAbilityContext;
    let ok: boolean = false;
    try {
      const dir: string = `${ctx.filesDir}/segments/${day}`;
      if (fileIo.accessSync(dir)) {
        const names: string[] = fileIo.listFileSync(dir);
        for (let i = 0; i < names.length; i++) {
          if (names[i].endsWith('.wav')) {
            ok = true;
            break;
          }
        }
      }
    } catch (e) {
      // 读不到目录就当原声还在：宁可点了提示一次，也不要把能播的按钮灰掉。
      ok = true;
    }
    this.audioDayCache.set(day, ok);
    return ok;
  }

  private async playRow(row: TranscriptRow): Promise<void> {
    if (this.playingId === row.id) {
      await this.stopPlay();
      return;
    }
    await this.stopPlay();
    const ctx = getContext() as common.UIAbilityContext;
    const path: string = SegmentStore.findSegment(ctx, row);
    if (path === '') {
      this.audioDayCache.set(row.day, false);
      promptAction.showToast({ message: '这天的原声已按保留时长清掉，文字还在' });
      return;
    }
    this.playingId = row.id;
    const ok: boolean = await Player.play({
      path: path,
      onEnded: () => {
        this.playingId = '';
      },
      onNotice: (text: string) => {
        this.playingId = '';
        promptAction.showToast({ message: text });
      },
    });
    if (!ok) {
      this.playingId = '';
      promptAction.showToast({ message: '播放失败，这段原声可能已清理' });
    }
    log('memory_play', row.id);
  }

  private async stopPlay(): Promise<void> {
    this.playingId = '';
    await Player.stop();
  }

  private reloadDays(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const ds: string[] = MemoryStore.allDays(ctx);
    const today: string = MemoryStore.today();
    // 对齐原版：默认停在今天；今天还没整理出数据也要留在今天（空日记），不能掉到昨天。
    const list: string[] = ds.includes(today) ? ds : [today].concat(ds);
    this.days = list;
    if (!list.includes(this.day)) {
      this.day = today;
    }
    this.loadDay();
    if (this.openTodoId !== '') {
      this.openTodoFromHome(this.openTodoId);
    }
    this.locateFocus();
  }

  /**
   * 搜索页点进来的定位参数：`day` 定到哪一天，`goTab` 切页签（0 整理 1 待办 2 原文），
   * `goRowId` 是原话那行，`goEvent` 是事件起始行号。都拿不到就按原样进页面。
   */
  private catOfTab(tab: number): number {
    if (tab === 0) {
      return 7;
    }
    if (tab === 1) {
      return 8;
    }
    if (tab === 2) {
      return 9;
    }
    if (tab === 3) {
      return 10;
    }
    if (tab === 4) {
      return 1;
    }
    if (tab === 5) {
      return 11;
    }
    return 0;
  }

  private tabOfCat(cat: number): number {
    if (cat === 1) {
      return 4;
    }
    if (cat === 7) {
      return 0;
    }
    if (cat === 8) {
      return 1;
    }
    if (cat === 9) {
      return 2;
    }
    if (cat === 10) {
      return 3;
    }
    if (cat === 11) {
      return 5;
    }
    return -1;
  }

  private selectDay(d: string): void {
    const prevDay: string = this.day;
    this.day = d;
    this.dayFilter = 'all';
    this.linesOpen = false;
    this.reviewConfirm = false;
    if (this.reviewSheetOpen) {
      this.closeOverlayAnimated('review');
    }
    this.stripMonthOpen = false;
    this.stripMonth = d.length >= 7 ? d.substring(0, 7) : this.stripMonth;
    this.digestMsg = '';
    this.mergeMode = false;
    this.mergeSel = [];
    this.mergeUndo = [];
    this.mergeNote = '';
    this.itemsShown = 20;
    this.exportFrom = d;
    this.exportTo = d;
    this.loadDay();
    // 原版换日后把时间线拉回顶部（LaunchedEffect(epochDay) scrollToItem(0)）。
    // 按天列表复用同一个 LazyForEach，不主动归零会停在上一页的滚动偏移。
    if (prevDay !== d && this.byDay && !this.isTodoMode()) {
      setTimeout(() => {
        try {
          this.diaryScroller.scrollToIndex(0);
        } catch (err) {
        }
      }, 0);
    }
  }

  private selectCat(n: number): void {
    this.byDay = false;
    this.cat = n;
    if (this.moreOpen) {
      this.closeOverlayAnimated('more');
    }
    if (this.reviewSheetOpen) {
      this.closeOverlayAnimated('review');
    }
    const t: number = this.tabOfCat(n);
    if (t >= 0) {
      this.tab = t;
    }
    if (n === 10) {
      this.scheduleExtras();
    }
    if (n === 0 || (n >= 2 && n <= 5)) {
      this.catDs.setRows([]);
      this.scheduleCatLists(n);
    }
    log('memory_cat', n);
  }

  /** 延后一帧再算文档页重活，让 chip 高亮/浮层收起先上屏；期间显示加载态。 */
  private scheduleExtras(): void {
    const seq: number = ++this.extrasSeq;
    if (this.byDay || this.cat !== 10) {
      this.extrasLoading = false;
      return;
    }
    this.extrasLoading = true;
    setTimeout(() => {
      if (seq !== this.extrasSeq || this.byDay || this.cat !== 10) {
        return;
      }
      this.buildExtras();
      this.extrasLoading = false;
    }, 30);
  }

  /** 按类列表（重点/分类笔记）延后一帧读盘并排序，避免切换 chip 时卡住点击反馈。 */
  private scheduleCatLists(n: number): void {
    const seq: number = ++this.catListSeq;
    if (this.byDay || this.cat !== n) {
      return;
    }
    setTimeout(() => {
      if (seq !== this.catListSeq || this.byDay || this.cat !== n) {
        return;
      }
      this.loadCatLists();
    }, 0);
  }

  private loadCatLists(): void {
    const ctx = getContext() as common.UIAbilityContext;
    this.starList = Stars.load(ctx);
    const want: string = this.cat >= 2 && this.cat <= 5 ? DIARY_NOTE_CATS[this.cat - 2] : '';
    if (want === '') {
      this.catItems = [];
      this.rebuildCatRows();
      return;
    }
    const all: StoredItem[] = MemoryStore.loadItems(ctx);
    const out: StoredItem[] = [];
    for (let i = 0; i < all.length; i++) {
      if (all[i].category === want && all[i].content.trim() !== '') {
        out.push(all[i]);
      }
    }
    out.sort((a: StoredItem, b: StoredItem): number => a.day < b.day ? 1 : (a.day > b.day ? -1 : 0));
    this.catItems = out;
    this.rebuildCatRows();
  }

  /**
   * #285 按类列表扁平行（对齐原版重点页 / 分类笔记页的分天卡片）：
   * 先按天倒序分组，每天一个标题行 + 每条笔记/重点一个 item；配合 List+LazyForEach 只建屏内行。
   */
  private rebuildCatRows(): void {
    const rows: DiaryLazyRow[] = [];
    if (this.cat === 0) {
      if (this.starList.length === 0) {
        const empty = new DiaryLazyRow('starEmpty', 'star_empty');
        rows.push(empty);
      } else {
        const days: string[] = this.starDays();
        for (let di = 0; di < days.length; di++) {
          const d: string = days[di];
          const list: StarRec[] = this.starsOfDay(d);
          const head = new DiaryLazyRow('starHead', `star_head_${d}_${list.length}`, d);
          head.count = list.length;
          rows.push(head);
          for (let i = 0; i < list.length; i++) {
            const s: StarRec = list[i];
            const r = new DiaryLazyRow('starItem', `star_item_${s.day}_${s.from}_${s.to}_${i}`, s.day);
            r.title = s.title;
            r.from = s.from;
            r.to = s.to;
            r.first = i === 0;
            r.last = i === list.length - 1;
            rows.push(r);
          }
        }
      }
    } else if (this.cat >= 2 && this.cat <= 5) {
      if (this.catItems.length === 0) {
        rows.push(new DiaryLazyRow('noteEmpty', 'note_empty'));
      } else {
        const days: string[] = this.noteDays();
        for (let di = 0; di < days.length; di++) {
          const d: string = days[di];
          const list: StoredItem[] = this.noteDayItems(d);
          const head = new DiaryLazyRow('noteHead', `note_head_${d}_${list.length}`, d);
          head.count = list.length;
          rows.push(head);
          for (let i = 0; i < list.length; i++) {
            const it: StoredItem = list[i];
            const r = new DiaryLazyRow('noteItem', `note_item_${it.id}_${i}`, d);
            r.stored = it;
            r.text = it.content;
            r.category = it.category;
            r.who = it.who !== undefined ? it.who.trim() : '';
            r.first = i === 0;
            r.last = i === list.length - 1;
            rows.push(r);
          }
        }
      }
    }
    rows.push(new DiaryLazyRow('catTail', `cat_tail_${this.bottomPad}`));
    this.catDs.setRows(rows);
    log('memory_cat_rows', `${this.cat}:${rows.length}`);
  }

  private readNavParams(): void {
    try {
      const r: Record<string, Object> | undefined =
        this.getUIContext().getRouter().getParams() as Record<string, Object> | undefined;
      if (r === undefined || r === null) {
        return;
      }
      // 路由参数是弱类型 Record，先收窄成 ShellParams，再和 ShellNav 的请求走同一套 applyNavParams。
      const p: ShellParams = {};
      const day: Object | undefined = r.day;
      if (day !== undefined && day !== null) {
        p.day = `${day}`;
      }
      const tab: Object | undefined = r.goTab;
      if (tab !== undefined && tab !== null) {
        p.goTab = parseInt(`${tab}`, 10);
      }
      const row: Object | undefined = r.goRowId;
      if (row !== undefined && row !== null) {
        p.goRowId = `${row}`;
      }
      const ev: Object | undefined = r.goEvent;
      if (ev !== undefined && ev !== null) {
        p.goEvent = parseInt(`${ev}`, 10);
      }
      const et: Object | undefined = r.editTodo;
      if (et !== undefined && et !== null) {
        p.editTodo = `${et}`;
      }
      const qt: Object | undefined = r.quickTodo;
      if (qt !== undefined && qt !== null) {
        p.quickTodo = `${qt}`;
      }
      const rv: Object | undefined = r.goReview;
      if (rv !== undefined && rv !== null) {
        p.goReview = `${rv}`;
      }
      const ot: Object | undefined = r.openTopicId;
      if (ot !== undefined && ot !== null) {
        p.openTopicId = parseInt(`${ot}`, 10);
      }
      const bd: Object | undefined = r.byDay;
      if (bd !== undefined && bd !== null) {
        p.byDay = `${bd}`;
      }
      this.applyNavParams(p);
    } catch (err) {
      log('memory_nav_param_error', `${err}`);
    }
  }

  /** 是否是 MainShell 的「待办」页签实例。 */
  private isTodoMode(): boolean {
    return this.embedded && this.startMode === 'todo';
  }

  /** 取出本实例名下排队的 ShellNav 请求（待办实例只取 todo 通道，记忆实例只取 mem 通道）。 */
  private takePendingParams(): ShellParams | null {
    return this.startMode === 'todo' ? ShellNav.takeTodo() : ShellNav.takeMem();
  }

  /** 记住跳转请求消费时间，用于切页签刷新时避免紧跟重复 reload。 */
  onMemReq(): void {
    if (this.embedded && this.startMode !== 'todo') {
      this.handlePendingReq();
    }
  }

  onTodoReq(): void {
    if (this.embedded && this.startMode === 'todo') {
      this.handlePendingReq();
    }
  }

  /** 事件详情抽屉保存/删除/切重点后：当前在记忆页就重读这天与清单。 */
  onEventDataSeq(): void {
    if (!this.active) {
      return;
    }
    this.loadDay();
    if (!this.byDay && (this.cat === 0 || (this.cat >= 2 && this.cat <= 5))) {
      this.scheduleCatLists(this.cat);
    }
  }

  /** #240 环境记录变化（转写/整理/找回/判断错了）：当前在记忆页就重读这天环境行与标记。 */
  onEnvDataSeq(): void {
    if (!this.active) {
      return;
    }
    this.loadDay();
  }

  /** #239 事件卡/时间线环境行（受「在卡片和回顾里显示」开关控制）。 */
  private memEnvLine(e: DigestEvent): string {
    try {
      const ctx = getContext() as common.UIAbilityContext;
      return EnvSound.eventLine(ctx, this.day, { from: e.from, to: e.to });
    } catch (err) {
      return '';
    }
  }

  /** 原话页环境行小标。 */
  private memEnvBadge(r: TranscriptRow): string {
    try {
      const ctx = getContext() as common.UIAbilityContext;
      return EnvSound.transcriptBadge(ctx, r.id);
    } catch (err) {
      return '';
    }
  }

  /** 原话页日期下状态行（对齐原版 EnvFlaggedRow）；无标出段时为空。 */
  private memEnvFlaggedText(): string {
    try {
      const ctx = getContext() as common.UIAbilityContext;
      const list = EnvSound.flagged(ctx, this.day);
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

  /** 实例已存在时来了新请求：应用参数后重新载入并定位（等价原路由模式新建页面读参）。 */
  private handlePendingReq(): void {
    if (!this.embedded) {
      return;
    }
    const p: ShellParams | null = this.takePendingParams();
    if (p === null) {
      return;
    }
    this.applyNavParams(p);
    this.lastPendingAt = Date.now();
    this.reloadDays();
    log('memory_shell_nav', `mode=${this.startMode},byDay=${this.byDay},cat=${this.cat},tab=${this.tab},` +
      `day=${this.day},todo=${this.openTodoId},add=${this.adding}`);
  }

  /** 回到记忆页默认态：按天、今天；清掉上次搜索/定位留下的焦点与筛选，并滚回顶部。 */
  private resetMemoryToToday(): void {
    const td: string = MemoryStore.today();
    this.day = td;
    this.byDay = true;
    this.dayFilter = 'all';
    this.linesOpen = false;
    this.reviewConfirm = false;
    this.stripMonthOpen = false;
    this.stripMonth = td.substring(0, 7);
    this.digestMsg = '';
    this.mergeMode = false;
    this.mergeSel = [];
    this.mergeUndo = [];
    this.mergeNote = '';
    this.itemsShown = 20;
    this.exportFrom = td;
    this.exportTo = td;
    this.focusRowId = '';
    this.focusEvent = 0;
    this.focusReview = false;
    this.openTodoId = '';
    if (this.reviewSheetOpen) {
      this.closeOverlayAnimated('review');
    }
    this.reloadDays();
    setTimeout(() => {
      if (!this.active || !this.byDay) {
        return;
      }
      try {
        this.diaryScroller.scrollToIndex(0);
      } catch (err) {
      }
    }, 0);
  }

  /** 再点底栏「记忆」（当前页签 reselect）：回今天默认态并回顶。 */
  onReselect(): void {
    if (!this.active || this.isTodoMode() || this.reselectTab !== SHELL_TAB_MEMORY) {
      return;
    }
    setTimeout(() => {
      if (this.active && !this.isTodoMode()) {
        this.resetMemoryToToday();
      }
    }, 0);
  }

  /** 从别的页签切回本页签：消费可能已排队的请求；否则并回今天默认态（对齐原版重新进入）。 */
  onActiveChange(): void {
    if (!this.active) {
      this.closeAllOverlaysNow();
      return;
    }
    if (!this.embedded) {
      return;
    }
    const p: ShellParams | null = this.takePendingParams();
    if (p !== null) {
      this.applyNavParams(p);
      this.lastPendingAt = Date.now();
      this.reloadDays();
      return;
    }
    if (Date.now() - this.lastPendingAt < 800) {
      return;
    }
    // #232 性能：切页先上屏，再刷新磁盘数据（已有数据先展示，避免切页同步阻塞）。
    // 记忆实例并回「今天」默认态；待办实例保持自己的筛选与展开状态。
    setTimeout(() => {
      if (this.active) {
        if (this.isTodoMode()) {
          this.reloadDays();
        } else {
          this.resetMemoryToToday();
        }
      }
    }, 0);
  }

  /** 搜索/问问/首页/设置/小组件共用：把跳转参数应用到当前页面状态（原 readNavParams 主体）。 */
  private applyNavParams(p: ShellParams | undefined): void {
    try {
      if (p === undefined || p === null) {
        return;
      }
      const d: string | undefined = p.day;
      if (d !== undefined && d.length === 10) {
        this.day = d;
      }
      let goTab: number = -1;
      const t: number | undefined = p.goTab;
      if (t !== undefined) {
        const n: number = t;
        if (n >= 0 && n <= 5) {
          goTab = n;
          this.tab = n;
        }
      }
      let detail: boolean = false;
      const r: string | undefined = p.goRowId;
      if (r !== undefined && r !== '') {
        this.focusRowId = r;
        detail = true;
        if (goTab < 0) {
          this.tab = 2;
        }
      }
      const e: number | undefined = p.goEvent;
      if (e !== undefined) {
        this.focusEvent = e;
        detail = true;
        if (goTab < 0) {
          this.tab = 0;
        }
      }
      // 搜索页点待办条目：直接进待办页签并把那条展开成编辑态。
      const td: string | undefined = p.editTodo;
      if (td !== undefined && td !== '') {
        this.openTodoId = td;
        detail = true;
        if (goTab < 0) {
          this.tab = 1;
        }
      }
      // 桌面小组件「加待办」：直接进待办页签并展开新增表单（原版 QuickTodoActivity 的对应物）。
      const qt: string | undefined = p.quickTodo;
      if (qt !== undefined && qt === 'true') {
        this.tab = 1;
        this.adding = true;
        detail = true;
      }
      // 搜索页点「每日回顾」：切到「文档」页签并滚到回顾卡（回顾卡只长在文档页里）。
      const rv: string | undefined = p.goReview;
      if (rv !== undefined && rv === 'true') {
        this.focusReview = true;
        this.tab = 3;
        detail = true;
      }
      // 搜索页点专题命中：切到专题页签并打开这一场（页签编号 5，见下面的页签按钮）。
      const ot: number | undefined = p.openTopicId;
      if (ot !== undefined && ot > 0) {
        this.openTopicId = ot;
        this.tab = 5;
        detail = true;
      }
      // 对齐原版：Dock「记忆」不带参数默认按天；带 goTab 或定位参数（搜索/工具/待办）才进按类对应页。
      if (detail || goTab >= 0) {
        this.byDay = false;
        this.cat = this.catOfTab(this.tab);
      }
      // 首页 Header 日期（换日/回看）与“更多待确认”入口：显式要求回到按天视图。
      const bd: string | undefined = p.byDay;
      if (bd !== undefined && bd === 'true') {
        this.byDay = true;
      }
      log('memory_nav_params', `day=${this.day},byDay=${this.byDay},cat=${this.cat},tab=${this.tab},` +
        `row=${this.focusRowId},ev=${this.focusEvent},todo=${this.openTodoId},review=${this.focusReview}`);
    } catch (err) {
      log('memory_nav_param_error', `${err}`);
    }
  }

  /** 到点了把那条行/那个事件滚到眼前：只滚、不弹窗，用户自己看上下文。 */
  private locateFocus(): void {
    if (this.focusRowId === '' && this.focusEvent <= 0 && !this.focusReview) {
      return;
    }
    if (this.tab === 3 && this.focusReview) {
      // 回顾卡在文档页签里，位置同样靠 onAreaChange 量，首帧量不到就退避重试。
      this.scrollToReview(200);
    }
    if (this.tab === 2 && this.focusRowId !== '') {
      const list: TranscriptRow[] = this.visibleRows();
      let idx: number = -1;
      for (let i = 0; i < list.length; i++) {
        if (list[i].id === this.focusRowId) {
          idx = i;
          break;
        }
      }
      if (idx >= 0) {
        setTimeout(() => {
          try {
            this.txScroller.scrollToIndex(idx);
          } catch (e) {
            // 列表还没挂上，忽略
          }
        }, 80);
      }
    }
    if (this.tab === 0 && this.focusEvent > 0) {
      // focusEvent 是事件的起始行号（搜索页就按行号记的），先换成事件在数组里的下标再滚；
      // 事件卡是普通 Column 铺开的，位置要靠 onAreaChange 量出来，首帧可能还没量到，量不到就再等一轮。
      let idx: number = -1;
      for (let i = 0; i < this.events.length; i++) {
        if (this.events[i].from === this.focusEvent) {
          idx = i;
          break;
        }
      }
      if (idx >= 0) {
        this.scrollToEvent(idx, 200);
      }
    }
  }

  /** 滚到「每日回顾」卡：位置靠 onAreaChange 量，量不到就退避重试（和事件卡同一套）。 */
  private scrollToReview(delay: number): void {
    setTimeout(() => {
      if (this.reviewY < 0) {
        if (delay < 3200) {
          this.scrollToReview(delay * 2);
        } else {
          log('memory_scroll_review_miss', `${this.reviewY}`);
        }
        return;
      }
      try {
        this.docScroller.scrollTo({ xOffset: 0, yOffset: this.reviewY > 10 ? this.reviewY - 10 : 0 });
        log('memory_scroll_review', Math.round(this.reviewY));
      } catch (e) {
        log('memory_scroll_review_error', `${e}`);
      }
    }, delay);
  }

  private scrollToEvent(idx: number, delay: number): void {
    setTimeout(() => {
      const y: number | undefined = this.evOffsets.get(idx);
      if (y === undefined) {
        if (delay < 3200) {
          this.scrollToEvent(idx, delay * 2);
        } else {
          log('memory_scroll_event_miss', `${idx}:${this.evOffsets.size}`);
        }
        return;
      }
      try {
        this.evScroller.scrollTo({ xOffset: 0, yOffset: y > 10 ? y - 10 : 0 });
        log('memory_scroll_event', `${idx}:${y}`);
      } catch (e) {
        log('memory_scroll_event_error', `${e}`);
      }
    }, delay);
  }

  /** 滚到待确认列表里刚展开的那条编辑器：位置靠 onAreaChange 量，量不到就退避重试。 */
  private scrollToTodo(id: string, delay: number): void {
    setTimeout(() => {
      const y: number | undefined = this.pdOffsets.get(id);
      if (y === undefined) {
        if (delay < 3200) {
          this.scrollToTodo(id, delay * 2);
        } else {
          log('memory_scroll_todo_miss', `${id}:${this.pdOffsets.size}`);
        }
        return;
      }
      try {
        this.pdScroller.scrollTo({ xOffset: 0, yOffset: y > 10 ? y - 10 : 0 });
        log('memory_scroll_todo', `${id}:${y}`);
      } catch (e) {
        log('memory_scroll_todo_error', `${e}`);
      }
    }, delay);
  }

  /** 首页点某条待确认的“改”：直接切到待办页并展开这条的编辑，保存即接受。 */
  private openTodoFromHome(id: string): void {
    this.tab = 1;
    const inPending: TodoItem | undefined = this.pendingTodos.find((x: TodoItem) => x.id === id);
    log('memory_open_todo', `${id}:p${this.pendingTodos.length}/t${this.todos.length}:` +
      `${inPending !== undefined ? 'pending' : 'miss'}`);
    if (inPending !== undefined) {
      this.todoMode = 2;
      this.includeDone = false;
      // #230 对齐原版：点条目进 ItemSheet 详情抽屉。
      ItemSheetStore.open(inPending.day !== '' ? inPending.day : this.day, inPending.content, inPending.id);
      this.openTodoId = '';
      return;
    }
    // 已经被接受过（比如刚刚接受完又点进来）：同样打开 ItemSheet。
    this.todoMode = 0;
    this.includeDone = false;
    const want: string = id.indexOf('|') >= 0 ? id.substring(id.indexOf('|') + 1) : id;
    let inList: TodoItem | undefined = this.todos.find((x: TodoItem) => x.id === id);
    if (inList === undefined) {
      inList = this.todos.find((x: TodoItem) => x.content === want);
    }
    log('memory_open_todo_list', `${inList !== undefined ? 'hit' : 'none'}:${want}`);
    if (inList !== undefined) {
      ItemSheetStore.open(inList.day !== '' ? inList.day : this.day, inList.content, inList.id);
    }
    this.openTodoId = '';
  }

  // ---------------- D3 事件合并 / 拆分（撤销即拆回） ----------------

  /** 事件没有 id：用「开始_结束」当身份，同一件在同一天里不会重样。 */
  private evKey(e: DigestEvent): string {
    return `${e.from}_${e.to}`;
  }

  private isPicked(e: DigestEvent): boolean {
    return this.mergeSel.indexOf(this.evKey(e)) >= 0;
  }

  private toggleMergePick(e: DigestEvent): void {
    const k: string = this.evKey(e);
    const next: string[] = this.mergeSel.slice();
    const at: number = next.indexOf(k);
    if (at >= 0) {
      next.splice(at, 1);
    } else {
      next.push(k);
    }
    this.mergeSel = next;
  }

  private pickedEvents(): DigestEvent[] {
    const out: DigestEvent[] = [];
    for (let i = 0; i < this.events.length; i++) {
      if (this.mergeSel.indexOf(this.evKey(this.events[i])) >= 0) {
        out.push(this.events[i]);
      }
    }
    return out;
  }

  private beginMerge(): void {
    if (this.events.length < 2) {
      promptAction.showToast({ message: '至少两件事才能合并' });
      return;
    }
    this.mergeMode = true;
    this.pickFor = 'merge';
    this.mergeSel = [];
    this.eventEditIdx = -1;
    this.mergeNote = '';
    this.redoSheet = false;
    log('event_merge_mode', `${this.day}:${this.events.length}`);
  }

  private cancelMerge(): void {
    this.mergeMode = false;
    this.mergeSel = [];
    this.pickFor = '';
    this.redoSheet = false;
    this.redoMsg = '';
  }

  // ---------------- 重做（对齐原版 redo/RedoContract）：只动选中的这几件事 ----------------

  /** 进重做选择模式。和合并共用一套勾选 UI（原版首页多选底部条也是「合并 / 重做」并排）。 */
  private beginRedo(): void {
    if (this.events.length === 0) {
      promptAction.showToast({ message: '这天还没有整理出事件' });
      return;
    }
    this.mergeMode = true;
    this.pickFor = 'redo';
    this.mergeSel = [];
    this.eventEditIdx = -1;
    this.mergeNote = '';
    this.redoSheet = false;
    this.redoMsg = '';
    log('redo_pick_mode', `${this.day}:${this.events.length}`);
  }

  private openRedoSheet(): void {
    const picked: DigestEvent[] = this.pickedEvents();
    if (picked.length === 0) {
      promptAction.showToast({ message: '先勾选要重做的事' });
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    Providers.load(ctx);
    this.redoSheet = true;
    // 默认「只重新整理」：不动原话，最安全（原版 Sheet 默认也是这一档）
    this.redoScope = REDO_DIGEST;
    this.redoAsrSource = '';
    this.redoLlmProviderId = '';
    this.refreshRedoEst();
  }

  private refreshRedoEst(): void {
    if (!this.redoSheet) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    this.redoEst = Redo.estimate(ctx, this.day, this.pickedEvents(), this.redoScope);
  }

  private setRedoScope(scope: string): void {
    if (this.redoBusy) {
      return;
    }
    this.redoScope = scope;
    this.refreshRedoEst();
  }

  private durOf(ms: number): string {
    const sec: number = Math.round(ms / 1000);
    if (sec < 60) {
      return `${sec > 0 ? sec : 1} 秒`;
    }
    const m: number = Math.floor(sec / 60);
    const s: number = sec % 60;
    return s > 0 ? `${m} 分 ${s} 秒` : `${m} 分钟`;
  }

  /** 面板里的估算与提醒（对齐原版 RedoViews 的 estimate 文案）。 */
  private redoEstLine(): string {
    const e: RedoEstimate | undefined = this.redoEst;
    if (e === undefined) {
      return '';
    }
    const parts: string[] = [];
    parts.push(`共 ${e.events} 件事 · ${e.lines} 行原话`);
    if (this.redoScope !== REDO_DIGEST && e.audioMs > 0) {
      parts.push(`录音 ${this.durOf(e.audioMs)}`);
    }
    if (e.etaMs > 0) {
      parts.push(`预计约 ${this.durOf(e.etaMs)}`);
    }
    let line: string = parts.join(' · ');
    if (this.redoScope !== REDO_DIGEST && e.expiredParts > 0) {
      line += `\n其中 ${e.expiredParts} 段原声已清，只能保留原来的文字`;
    }
    if (this.redoScope !== REDO_DIGEST && e.editedLines > 0) {
      line += `\n其中 ${e.editedLines} 句原话你手动改过，重新转写会换回机器识别的结果`;
    }
    if (this.redoScope !== REDO_TRANS && e.editedEvents > 0) {
      line += `\n${e.editedEvents} 件事你手动改过，重做会覆盖你的修改`;
    }
    return line;
  }

  private async doRedo(): Promise<void> {
    if (this.redoBusy) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const picked: DigestEvent[] = this.pickedEvents();
    if (picked.length === 0) {
      return;
    }
    this.redoBusy = true;
    this.redoMsg = '准备中…';
    try {
      const out: RedoOutcome = await Redo.run(ctx, this.day, picked, this.redoScope,
        (stage: string) => {
          this.redoMsg = stage;
        },
        { asrSource: this.redoAsrSource, llmProviderId: this.redoLlmProviderId });
      this.redoBusy = false;
      if (!out.ok) {
        this.redoMsg = out.error;
        log('redo_fail', `${this.day}:${out.error}`);
        promptAction.showToast({ message: out.error });
        return;
      }
      this.redoSheet = false;
      this.mergeMode = false;
      this.mergeSel = [];
      this.pickFor = '';
      this.redoMsg = '';
      this.digestMsg = this.redoDoneText(out.events, out.parts, out.expired, out.items, this.redoScope);
      this.loadDay();
      promptAction.showToast({ message: `已重做 ${picked.length} 件事` });
    } catch (e) {
      this.redoBusy = false;
      this.redoMsg = (e as Error).message;
      log('redo_error', `${this.day}:${e}`);
    }
  }

  /** 完成提示。只重转写那档事件不动，不能笼统写「N 个事件」（真机显示过「0 个事件」）。 */
  private redoDoneText(events: number, parts: number, expired: number, items: number,
    scope: string): string {
    const tail: string = (expired > 0 ? ` · ${expired} 段原声已清只保留文字` : '') +
      (items > 0 ? ` · 新增 ${items} 条提取` : '');
    if (scope === REDO_TRANS) {
      return `重做完成：重转写 ${parts} 段，事件没动` + tail;
    }
    return `重做完成：${events} 个事件` + (parts > 0 ? ` · 重转写 ${parts} 段` : '') + tail;
  }

  private undoRedo(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const out: RedoOutcome = Redo.undo(ctx);
    if (!out.ok) {
      // 撤销窗口只有一次机会：时间过了或这一天又被改过，这张卡再怎么点也不会成功，
      // 留着只会让人反复去点（真机踩过：卡一直挂着，点了必然被拒）。
      this.undoAt = 0;
      this.undoTitle = '';
      this.undoScope = '';
      this.digestMsg = out.error;
      log('redo_undo_fail', out.error);
      promptAction.showToast({ message: out.error });
      this.loadDay();
      return;
    }
    this.undoAt = 0;
    this.undoTitle = '';
    this.undoScope = '';
    this.digestMsg = `已撤销重做，回到 ${out.events} 个事件`;
    this.loadDay();
    promptAction.showToast({ message: '已恢复到重做前' });
  }

  /**
   * 事件的真实时间区间。`from/to` 是当天转写行号（1 起），必须换成毫秒再算间隙，
   * 否则「相隔 30 分钟」的判据永远不成立（真机踩过：107 分钟的两件被合并）。
   * 行数据缺失时给 0，宁可放过也不误拦。
   */
  private spanOf(e: DigestEvent): MergeSpan {
    const rows: TranscriptRow[] = this.rows;
    if (rows.length === 0) {
      return { startMs: 0, endMs: 0 };
    }
    const ai: number = Math.max(0, Math.min(rows.length - 1, e.from - 1));
    const bi: number = Math.max(0, Math.min(rows.length - 1, e.to - 1));
    const a: TranscriptRow = rows[ai];
    const b: TranscriptRow = rows[bi];
    return { startMs: a.startMs, endMs: b.startMs + b.durMs };
  }

  /**
   * 合并成一件并写回当天 digest。判据走 `checkMerge`（相邻间隙 < 30 分钟，照原版）；
   * 原事件数组留一份快照，「撤销」就是把这一件拆回原来的几件。
   */
  private doMerge(): void {
    const picked: DigestEvent[] = this.pickedEvents();
    const spans: MergeSpan[] = [];
    for (let i = 0; i < picked.length; i++) {
      spans.push(this.spanOf(picked[i]));
    }
    const chk = checkMerge(spans);
    if (!chk.ok) {
      log('event_merge_reject', `${this.day}:${picked.length}:gapmin=${Math.round(chk.gapMs / 60000)}`);
      promptAction.showToast({ message: chk.reason });
      return;
    }
    const merged: DigestEvent | undefined = mergeEvents(picked);
    if (merged === undefined) {
      promptAction.showToast({ message: '这几件事没有可合并的内容' });
      return;
    }
    const snapshot: DigestEvent[] = this.events.slice();
    const kept: DigestEvent[] = [];
    for (let i = 0; i < this.events.length; i++) {
      if (picked.indexOf(this.events[i]) < 0) {
        kept.push(this.events[i]);
      }
    }
    kept.push(merged);
    kept.sort((a: DigestEvent, b: DigestEvent): number => (a.from - b.from) || (a.to - b.to));
    const ctx = getContext() as common.UIAbilityContext;
    this.mergeStarSnap = Stars.listOf(Stars.load(ctx), this.day);
    // 被合并的几件里只要有一件是重点，合并后这条继续算重点（对齐原版按索引继承）。
    const inherited: boolean = Stars.inherit(ctx, this.day, picked, merged);
    MemoryStore.saveEvents(ctx, this.day, kept);
    this.mergeUndo = snapshot;
    this.mergeNote = undoHint(picked.length) + (inherited ? ' · 重点已跟着合并保留' : '');
    this.mergeMode = false;
    this.mergeSel = [];
    this.pickFor = '';
    this.loadDay();
    log('event_merge_done', `${this.day}:${picked.length}:${merged.from}-${merged.to}:gapmin=${Math.round(chk.gapMs / 60000)}`);
    promptAction.showToast({ message: `已合并 ${picked.length} 件` });
  }

  /** 撤销合并 = 拆回原来的几件（原版「撤销合并」同义）。 */
  private undoMerge(): void {
    if (this.mergeUndo.length === 0) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    MemoryStore.saveEvents(ctx, this.day, this.mergeUndo);
    Stars.replaceDay(ctx, this.day, this.mergeStarSnap);
    const back: number = this.mergeUndo.length;
    this.mergeUndo = [];
    this.mergeNote = '';
    this.loadDay();
    log('event_merge_undo', `${this.day}:${back}`);
    promptAction.showToast({ message: `已拆回原来的 ${back} 件` });
  }

  private loadDay(): void {
    const t0: number = Date.now();
    this.editIdx = -1;
    this.eventEditIdx = -1;
    this.listRev++;
    // 撤销快照只对产生它的那天有效，切天就别再挂着（否则会把另一天的原文写回去）
    if (this.spliceUndoDay !== '' && this.spliceUndoDay !== this.day) {
      this.spliceUndoDay = '';
      this.spliceUndoRows = [];
      this.spliceUndoAdded = [];
      this.spliceNote = '';
    }
    // 原声可能刚被“自动清理”动过，切天/刷新时重新判一次。
    this.audioDayCache.clear();
    const ctx = getContext() as common.UIAbilityContext;
    this.cards = Skills.cardsOfDay(ctx, this.day).slice();
    this.allCards = Skills.allCards(ctx).filter((c: SkillCard) => c.deletedAt === 0)
      .sort((a: SkillCard, b: SkillCard) => (b.generatedAt - a.generatedAt) || (b.at - a.at));
    const dg = MemoryStore.loadDay(ctx, this.day);
    const t1: number = Date.now();
    // this.events 保持时间正序：文档编号、from/to 行号换算都依赖原顺序。
    // viewEvents 只用于“整理”页展示，最新事件排最上面。
    this.events = dg.events;
    // 人物筛选键 p:旧名 在改名/重新整理后可能已不存在：自动回到「全部」，
    // 否则会出现“这一天没有 p:旧名 的事”的清空假象（选项标签已换新名）。
    if (this.dayFilter.startsWith('p:')) {
      const nm: string = this.dayFilter.substring(2);
      let still: boolean = false;
      for (let i = 0; i < this.events.length; i++) {
        if (this.events[i].people.indexOf(nm) >= 0) {
          still = true;
          break;
        }
      }
      if (!still) {
        this.dayFilter = 'all';
      }
    }
    this.viewEvents = dg.events.slice().sort((a: DigestEvent, b: DigestEvent) =>
      (b.to - a.to) || (b.from - a.from));
    // 提取项以永久归档为准：模型只回新增项、配额失败时都不会把当天旧条目弄丢。
    // #232 性能：state/items 只读一次，后续提取项、待办、待确认、按天分组都从同一份内存数据派生。
    const st: TodoState = MemoryStore.loadState(ctx);
    const allItems: StoredItem[] = MemoryStore.loadItems(ctx);
    this.items = MemoryStore.itemsOfDayFrom(allItems, this.day);
    this.rows = MemoryStore.transcripts(ctx, this.day);
    // 原文换了（切天/新转写/合并拆分），情境行的媒体段与地点都得重算。
    this.sitCache.clear();
    this.marks = Marks.ofDay(Marks.load(ctx), this.day);
    const t2: number = Date.now();
    // 重点单独存 stars.json（不跟着 digest 被重写覆盖），只把当天的键摊平给模板用。
    const tStar0: number = Date.now();
    const allStars: StarRec[] = Stars.load(ctx);
    const stars: StarRec[] = Stars.listOf(allStars, this.day);
    const keys: string[] = [];
    for (let i = 0; i < stars.length; i++) {
      keys.push(Stars.key(stars[i].day, stars[i].from, stars[i].to));
    }
    this.starKeys = keys;
    this.starTotal = allStars.length;
    // 转写可能刚追加过：出处查找的缓存清掉，重新按盘上最新一批定位。
    Origin.invalidate(this.day);
    // 重点的进展：这件事下面有哪些待办、后来完成了没（对齐原版“标星与进展”）。
    // 必须在 invalidate 之后算，否则会拿着上一批原文的行号。
    const todosAll: TodoItem[] = MemoryStore.todosFromState(st, allItems, true);
    this.refreshStarProgress(ctx, allStars, todosAll, this.rows);
    const todosUndone: TodoItem[] = todosAll.filter((x: TodoItem) => !x.done);
    this.todos = this.todoMode === 1 ? todosAll.slice() : todosUndone.slice();
    this.orderIds = st.order;
    this.pendingTodos = MemoryStore.pendingFromState(st, allItems, 0);
    // 原版进待办页默认停在第一个有内容的栏：待确认 → 未完成 → 已完成（全空停未完成）。
    if (this.isTodoMode() && !this.todoTabInited) {
      this.todoTabInited = true;
      const und: number = todosUndone.length;
      if (this.pendingTodos.length > 0) {
        this.todoMode = 2;
        this.includeDone = false;
      } else if (und > 0) {
        this.todoMode = 0;
        this.includeDone = false;
      } else if (todosAll.length - und > 0) {
        this.todoMode = 1;
        this.includeDone = true;
        this.todos = todosAll.slice();
      } else {
        this.todoMode = 0;
        this.includeDone = false;
      }
    }
    const tStar1: number = Date.now();
    // 按天日记：回顾、三组待办（当天提到/到期/完成）、分类笔记；直接用上面已加载的数据分组，不重复读盘。
    this.review = Diary.load(ctx, this.day);
    const tDiary0: number = Date.now();
    const g: DayDiaryGroups = DayDiary.groups(this.day, todosAll, st, allItems);
    const tDiary1: number = Date.now();
    this.dayMentioned = g.mentioned;
    this.dayDue = g.due;
    this.dayDone = g.done;
    this.dayNotes = g.notes;
    this.rowNoById.clear();
    for (let i = 0; i < this.rows.length; i++) {
      this.rowNoById.set(this.rows[i].id, i + 1);
    }
    // 重绘后待确认列表的位置全部重算，旧偏移作废。
    this.pdOffsets.clear();
    // #232 性能：相似待办只在点“合并”时才算（similarGroupsOf 是 O(N²) 比较，真机实测 46ms），
    // 进页面/切页完全不需要。
    const tMerge1: number = Date.now();
    // 重做的撤销入口：以盘上的快照为准，关掉页面再进来也还在（原版卡 219）。
    // 快照只对产生它的那天有效，切到别的天就不显示（撤销会把那天的原文写回去）。
    const undo: RedoUndoInfo | undefined = Redo.undoInfo(ctx);
    const sameDay: boolean = undo !== undefined && undo.day === this.day;
    this.undoAt = sameDay && undo !== undefined ? undo.at : 0;
    this.undoTitle = sameDay && undo !== undefined ? undo.title : '';
    this.undoScope = sameDay && undo !== undefined ? undo.scope : '';
    const tUndo1: number = Date.now();
    this.refreshAgenda();
    const t3: number = Date.now();
    log('memory_todo_detail', `starIncl=${tStar1 - tStar0} diary=${tDiary0 - tStar1} group=${tDiary1 - tDiary0}` +
      ` merge=${tMerge1 - tDiary1} undo=${tUndo1 - tMerge1} agenda=${t3 - tUndo1}`);
    // 节律图、7 天基线、昨日回顾都只出现在「文档」页；基线还要读前 7 天的原文再逐行归属，
    // 实测这一步占 1.8 秒，进页面就算等于白等。改成切到「文档」页时才算（buildExtras）。
    if (!this.byDay && this.cat === 10) {
      this.scheduleExtras();
    }
    const t4: number = Date.now();
    // #285 按天列表：loadDay 的状态全部落定后，一次性把当天拆成懒加载行，避免 build 里反复扫数据。
    this.rebuildDiaryRows();
    this.msg = `${this.day} · ${this.events.length} 个事件 · ${this.items.length} 条提取 · ${this.rows.length} 行原文`;
    log('memory_page', `${this.day}:${this.events.length}:${this.items.length}:${this.rows.length}:` +
      `${Date.now() - t0}ms load=${t1 - t0} read=${t2 - t1} todo=${t3 - t2} extras=${t4 - t3}`);
  }

  /** 文档页才需要的那一批重活：当日节律、7 天基线、昨日回顾、文档正文。 */
  private buildExtras(): void {
    const t0: number = Date.now();
    const ctx = getContext() as common.UIAbilityContext;
    this.rhythm = Rhythm.ofDay(this.day, this.rows, this.events, this.items);
    const t1: number = Date.now();
    this.rhythmBase = Rhythm.baseline(ctx, this.day);
    const t2: number = Date.now();
    this.review = Diary.load(ctx, this.day);
    // 推送记录只在文档页展示，跟着文档一起按需加载（#232）。
    this.pushLog = PushDaily.history(ctx);
    // 我的重点：跨天一份，和推坚果云的那份同源；只在需要时拼，默认折叠不占屏。
    this.highlightText = Highlights.build(ctx);
    this.buildDoc();
    log('memory_extras', `${this.day}:${t1 - t0}/${t2 - t1}/${Date.now() - t2}ms`);
  }

  /** 每日文档预览（与推送坚果云的内容同源）：只在需要看文档时拼。 */
  private buildDoc(): void {
    const dgr: DigestResult = { events: this.events, items: this.items, doneIds: [] };
    if (this.rows.length > 0) {
      const rv: ReviewDoc | undefined = this.review;
      const ctx = getContext() as common.UIAbilityContext;
      const doc: DailyDoc = DailyDocBuilder.build(this.rows, dgr, '', {
        ctx: ctx,
        day: this.day,
        reviewDoc: rv && rv.ok ? rv : undefined,
        includeReview: true,
        includeTimeline: true,
        includeItems: true,
        includeTranscriptLink: true,
      });
      this.docText = doc.dailyMd;
    } else {
      this.docText = '这一天还没有转写，无法生成每日文档。';
    }
  }

  private async runDigest(): Promise<void> {
    if (this.busy) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    this.busy = true;
    this.digestMsg = `整理 ${this.day} 中…`;
    try {
      const r = await MemoryStore.runDigest(ctx, this.day);
      this.digestMsg = `整理完成：${r.events.length} 个事件 / ${r.items.length} 条提取` +
        (r.doneIds.length > 0 ? ` · 自动完成 ${r.doneIds.length} 条待办` : '');
      Rhythm.invalidate();
      this.loadDay();
      SkillEngine.runAfterDigest(ctx, false).catch((e: Error) => {
        log('skill_after_digest_error', e.message);
      });
    } catch (e) {
      this.digestMsg = (e as Error).message;
    }
    this.busy = false;
  }

  private repush(): void {
    const day: string = this.day;
    const msg: string = `日期：${day}\n原文：${this.rows.length} 行\n` +
      `当前快照：${this.events.length} 个事件 / ${this.items.length} 条提取\n\n` +
      `点「推送」会重新整理并覆盖坚果云当天 daily 和 transcript。`;
    promptAction.showDialog({
      title: '推送前预览',
      message: msg,
      buttons: [
        { text: '取消', color: '#666666' },
        { text: '推送', color: '#2e7d32' },
      ],
    }).then((r: promptAction.ShowDialogSuccessResponse) => {
      if (r.index === 1) {
        this.doRepush();
      }
    });
  }

  private async doRepush(): Promise<void> {
    if (this.pushing) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    this.pushing = true;
    this.pushMsg = `重推 ${this.day} 中…`;
    const r = await PushDaily.run(ctx, this.day, false);
    this.pushMsg = r.ok
      ? `重推成功：${r.record.events} 事件 / ${r.record.items} 项`
      : `重推失败：${r.err}`;
    this.pushLog = PushDaily.history(ctx);
    this.pushing = false;
  }

  private toggleDone(it: TodoItem): void {
    const ctx = getContext() as common.UIAbilityContext;
    MemoryStore.setDone(ctx, it.id, !it.done);
    this.loadDay();
    this.syncReminders();
  }

  /** 清空确认页/输入页的临时内容，不动已保存的待办。 */
  private resetAddDraft(): void {
    this.addStep = 'type';
    this.newContent = '';
    this.draftSource = '';
    this.draftOrigin = 'typed';
    this.draftParsed = true;
    this.draftContents = [];
    this.draftCats = [];
    this.draftKinds = [];
    this.draftDues = [];
    this.draftWhos = [];
    this.draftStrongs = [];
    this.draftDefaultDay = '';
    this.draftToCalendar = false;
    this.draftPick = -1;
    this.pickWithTime = false;
    this.draftWorking = false;
    this.quickCancelArmed = false;
  }

  /** 点按加号：打开自然语言输入页；从空日行进来时记住那天，模型没识别出日子就默认归到那天。 */
  private openTypeSheet(day: string = ''): void {
    this.draftSeq++;
    this.resetAddDraft();
    this.draftDefaultDay = day;
    this.adding = true;
  }

  /** 有结果：切到确认待办卡页（单卡/多卡、模型拆成功/原话兜底）。 */
  private openReview(drafts: ManualTodoDrafts, source: string, origin: string): void {
    const contents: string[] = [];
    const cats: string[] = [];
    const kinds: string[] = [];
    const dues: string[] = [];
    const whos: string[] = [];
    const strongs: boolean[] = [];
    for (let i = 0; i < drafts.items.length; i++) {
      const d: ManualTodoDraft = drafts.items[i];
      let due: string = d.due.trim();
      if (due === '' && this.draftDefaultDay !== '') {
        due = this.draftDefaultDay;
      }
      contents.push(d.content);
      cats.push(d.category);
      kinds.push(d.category === '待办' ? (d.kind !== '' ? d.kind : '我要做') : '');
      dues.push(due);
      whos.push(d.who);
      strongs.push(d.strong && ManualTodo.hasClock(due));
    }
    this.draftContents = contents;
    this.draftCats = cats;
    this.draftKinds = kinds;
    this.draftDues = dues;
    this.draftWhos = whos;
    this.draftStrongs = strongs;
    this.draftSource = source;
    this.draftOrigin = origin;
    this.draftParsed = drafts.parsed;
    this.draftToCalendar = false;
    this.draftPick = -1;
    this.draftWorking = false;
    this.addStep = 'review';
    if (!this.adding) {
      this.adding = true;
    }
  }

  /** 点按「生成待办卡」。 */
  private submitTypeDraft(): void {
    if (this.draftWorking) {
      return;
    }
    const text: string = this.newContent.trim();
    if (text === '') {
      promptAction.showToast({ message: '先写要做的事' });
      return;
    }
    if (text.length > 500) {
      promptAction.showToast({ message: '最多 500 字' });
      return;
    }
    this.draftManual(text, 'typed');
  }

  /** 打字或语音拿到原话后，交给整理模型拆卡（限时 20 秒，失败自动按原话兜底）。 */
  private async draftManual(text: string, origin: string): Promise<void> {
    const source: string = text.trim();
    if (source === '') {
      return;
    }
    const seq: number = ++this.draftSeq;
    this.draftWorking = true;
    this.quickMsg = '';
    const ctx = getContext() as common.UIAbilityContext;
    const res: ManualTodoDrafts = await ManualTodo.draft(ctx, source);
    if (seq !== this.draftSeq) {
      return;
    }
    if (res.items.length === 0) {
      this.draftWorking = false;
      promptAction.showToast({ message: '没能生成待办，请再试一次' });
      return;
    }
    log('manual_todo_ready', `${origin}:${res.parsed ? 1 : 0}:${res.items.length}`);
    this.openReview(res, source, origin);
  }

  /** 加号按住/点按手势：<500ms 点按打字，按住 500ms 说话，上滑 72vp 取消。 */
  private onAddFabTouch(e: TouchEvent): void {
    if (e.type === TouchType.Down) {
      if (this.draftWorking || this.quickStage !== 0) {
        promptAction.showToast({ message: this.draftWorking ? '正在生成待办，请稍等' : '正在处理语音，请稍等' });
        return;
      }
      this.fabDownAt = Date.now();
      this.fabHolding = false;
      this.quickCancelArmed = false;
      this.fabStartY = e.touches.length > 0 ? e.touches[0].y : 0;
      this.fabSeq++;
      const seq: number = this.fabSeq;
      if (this.fabTimer >= 0) {
        clearTimeout(this.fabTimer);
      }
      this.fabTimer = setTimeout(() => {
        this.fabTimer = -1;
        if (this.fabSeq === seq && !this.fabHolding) {
          this.fabHolding = true;
          this.fabHoldBegin();
        }
      }, 500);
    } else if (e.type === TouchType.Move) {
      if (this.fabHolding && e.touches.length > 0) {
        const dy: number = this.fabStartY - e.touches[0].y;
        const armed: boolean = dy > 72;
        if (armed !== this.quickCancelArmed) {
          this.quickCancelArmed = armed;
        }
      }
    } else if (e.type === TouchType.Up || e.type === TouchType.Cancel) {
      if (this.fabTimer >= 0) {
        clearTimeout(this.fabTimer);
        this.fabTimer = -1;
      }
      const wasHolding: boolean = this.fabHolding;
      this.fabHolding = false;
      this.fabSeq++;
      if (wasHolding) {
        const cancel: boolean = this.quickCancelArmed || e.type === TouchType.Cancel;
        if (this.quickStage === 1) {
          if (cancel) {
            this.fabCancelHold();
          } else {
            this.fabHoldFinish();
          }
        }
        return;
      }
      if (e.type === TouchType.Up && Date.now() - this.fabDownAt < 500 && this.quickStage === 0
        && !this.draftWorking) {
        this.openTypeSheet();
      }
    }
  }

  private fabHoldBegin(): void {
    if (this.quickStage !== 0 || this.draftWorking) {
      this.fabHolding = false;
      return;
    }
    this.quickStage = 1;
    this.quickCancelArmed = false;
    this.quickMsg = '';
    const ctx = getContext() as common.UIAbilityContext;
    const p: Promise<void> = QuickVoice.begin(ctx).then((ok: boolean) => {
      if (!ok && (this.quickStage === 1 || this.quickStage === 2)) {
        this.quickStage = 0;
        this.quickMsg = '麦克风起不来';
        promptAction.showToast({ message: '麦克风暂时用不了，请稍后再试' });
      }
    });
    this.fabBeginP = p;
  }

  private async fabCancelHold(): Promise<void> {
    const p: Promise<void> | null = this.fabBeginP;
    this.fabBeginP = null;
    this.quickStage = 0;
    this.quickCancelArmed = false;
    this.quickMsg = '';
    if (p !== null) {
      await p;
    }
    await QuickVoice.cancel();
    log('todo_voice_cancel', 1);
  }

  private async fabHoldFinish(): Promise<void> {
    const ctx = getContext() as common.UIAbilityContext;
    const p: Promise<void> | null = this.fabBeginP;
    this.fabBeginP = null;
    this.quickStage = 2;
    this.quickCancelArmed = false;
    if (p !== null) {
      await p;
    }
    if (this.quickStage !== 2) {
      return;
    }
    const text: string = await QuickVoice.endRaw(ctx);
    if (text === '') {
      this.quickStage = 0;
      promptAction.showToast({ message: '没听清，再说一次' });
      return;
    }
    this.quickStage = 0;
    log('todo_quick_voice', text.length);
    await this.draftManual(text, 'voice');
  }

  /** 确认页单卡时间摘要（未定 / YYYY-MM-DD 全天 / YYYY-MM-DD HH:mm）。 */
  private draftDueLabel(i: number): string {
    const due: string = i < this.draftDues.length ? this.draftDues[i] : '';
    if (due === '') {
      return '时间未定';
    }
    const d: string = due.substring(0, 10);
    return ManualTodo.hasClock(due) ? `${d} ${due.substring(11, 16)}` : `${d} 全天`;
  }

  private draftSetContent(i: number, v: string): void {
    const a: string[] = this.draftContents.slice();
    a[i] = v;
    this.draftContents = a;
  }

  private draftSetDue(i: number, due: string): void {
    const a: string[] = this.draftDues.slice();
    a[i] = due;
    this.draftDues = a;
    if (!ManualTodo.hasClock(due)) {
      const s: boolean[] = this.draftStrongs.slice();
      s[i] = false;
      this.draftStrongs = s;
      if (due === '') {
        this.draftToCalendar = false;
      }
    }
  }

  /** 展开/收起某张卡的时间编辑；默认带入模型识别到的时间。 */
  private openDraftPicker(i: number): void {
    if (this.draftPick === i) {
      this.draftPick = -1;
      return;
    }
    this.syncPickFromDue(this.draftDues[i] !== undefined ? this.draftDues[i] : '');
    this.pickWithTime = ManualTodo.hasClock(this.draftDues[i] !== undefined ? this.draftDues[i] : '');
    this.draftPick = i;
  }

  private pickDueText(withTime: boolean): string {
    const base: string = `${this.pickDate.getFullYear()}-${two(this.pickDate.getMonth() + 1)}-` +
      `${two(this.pickDate.getDate())}`;
    return withTime ? `${base} ${two(this.pickHour)}:${two(this.pickMin)}` : base;
  }

  private draftQuickLabel(k: number): string {
    if (k < 0) {
      return '不设';
    }
    return k === 0 ? '今天' : (k === 1 ? '明天' : '后天');
  }

  private draftPickQuick(i: number, dayOffset: number): void {
    if (dayOffset < 0) {
      this.draftSetDue(i, '');
      this.draftPick = -1;
      return;
    }
    const d: Date = new Date(Date.now() + dayOffset * 86400000);
    const base: string = `${d.getFullYear()}-${two(d.getMonth() + 1)}-${two(d.getDate())}`;
    this.draftSetDue(i, this.pickWithTime ? `${base} ${two(this.pickHour)}:${two(this.pickMin)}` : base);
    this.draftPick = -1;
  }

  private draftSetType(i: number, label: string, category: string): void {
    const c: string[] = this.draftCats.slice();
    c[i] = category;
    this.draftCats = c;
    const k: string[] = this.draftKinds.slice();
    k[i] = category === '待办' ? label : '';
    this.draftKinds = k;
  }

  private draftTypeOn(i: number, label: string, category: string): boolean {
    const cat: string = this.draftCats[i] !== undefined ? this.draftCats[i] : '待办';
    if (category !== '待办') {
      return cat === category;
    }
    const kind: string = this.draftKinds[i] !== undefined && this.draftKinds[i] !== '' ? this.draftKinds[i] : '我要做';
    return cat === '待办' && kind === label;
  }

  /** 强提醒默认跟着「有具体时刻」走；拨开时没时间就补今天 09:00（对齐原版）。 */
  private draftToggleStrong(i: number, on: boolean): void {
    let due: string = i < this.draftDues.length ? this.draftDues[i] : '';
    if (on && !ManualTodo.hasClock(due)) {
      const day: string = due !== '' ? due.substring(0, 10) : MemoryStore.today();
      due = `${day} 09:00`;
      this.draftSetDue(i, due);
    }
    const s: boolean[] = this.draftStrongs.slice();
    s[i] = on && ManualTodo.hasClock(due);
    this.draftStrongs = s;
    if (on) {
      this.checkStrongReady();
    }
  }

  private removeDraft(i: number): void {
    if (this.draftContents.length <= 1) {
      return;
    }
    const cut = (arr: string[]): string[] => {
      const a: string[] = arr.slice();
      a.splice(i, 1);
      return a;
    };
    this.draftContents = cut(this.draftContents);
    this.draftCats = cut(this.draftCats);
    this.draftKinds = cut(this.draftKinds);
    this.draftDues = cut(this.draftDues);
    this.draftWhos = cut(this.draftWhos);
    const s: boolean[] = this.draftStrongs.slice();
    s.splice(i, 1);
    this.draftStrongs = s;
    if (this.draftPick === i) {
      this.draftPick = -1;
    } else if (this.draftPick > i) {
      this.draftPick--;
    }
  }

  private collectDrafts(): ManualTodoDraft[] {
    const out: ManualTodoDraft[] = [];
    for (let i = 0; i < this.draftContents.length; i++) {
      const cat: string = this.draftCats[i] !== undefined ? this.draftCats[i] : '待办';
      const due: string = this.draftDues[i] !== undefined ? this.draftDues[i].trim() : '';
      const kind: string = cat === '待办'
        ? (this.draftKinds[i] !== undefined && this.draftKinds[i] !== '' ? this.draftKinds[i] : '我要做') : '';
      const strong: boolean = i < this.draftStrongs.length && this.draftStrongs[i] && ManualTodo.hasClock(due);
      out.push({
        category: cat,
        kind: kind,
        content: this.draftContents[i].trim(),
        due: due,
        who: this.draftWhos[i] !== undefined ? this.draftWhos[i].trim() : '',
        strong: strong,
      });
    }
    return out;
  }

  private draftValid(): boolean {
    if (this.draftContents.length === 0) {
      return false;
    }
    for (let i = 0; i < this.draftContents.length; i++) {
      if (this.draftContents[i].trim() === '') {
        return false;
      }
      const due: string = this.draftDues[i] !== undefined ? this.draftDues[i] : '';
      if (i < this.draftStrongs.length && this.draftStrongs[i] && !ManualTodo.hasClock(due)) {
        return false;
      }
    }
    if (this.draftToCalendar && this.draftContents.length !== 1) {
      return false;
    }
    return true;
  }

  /** 确认页点「添加 / 添加 N 条」：全部直接进进行中，强提醒/手机日历按卡片选择同步。 */
  private confirmDrafts(): void {
    if (!this.draftValid()) {
      promptAction.showToast({ message: '先把内容补全' });
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const cards: ManualTodoDraft[] = this.collectDrafts();
    const ids: string[] = MemoryStore.addManualBatch(ctx, cards, this.draftOrigin, this.draftSource,
      this.draftDefaultDay);
    if (ids.length === 0) {
      promptAction.showToast({ message: '没能添加，请再试一次' });
      return;
    }
    let anyStrong: boolean = false;
    for (let i = 0; i < cards.length; i++) {
      if (cards[i].strong && ManualTodo.hasClock(cards[i].due)) {
        anyStrong = true;
      }
    }
    const wantCal: boolean = this.draftToCalendar && cards.length === 1 && ids.length === 1 && cards[0].due !== '';
    const calContent: string = cards[0].content;
    const calDue: string = cards[0].due;
    const calWho: string = cards[0].who;
    this.closeOverlayAnimated('add');
    this.loadDay();
    promptAction.showToast({ message: `已添加 ${ids.length} 条到进行中` });
    if (wantCal && anyStrong) {
      // #282：同时加手机日历 + 强提醒时，两者共用一次日历权限申请；都完成后给一条汇总结果，
      // 不让强提醒自检 toast 在几十毫秒内把“已同时加到手机日历”顶掉，也不把内部术语“代理提醒”抛给用户。
      const cooling: boolean = Reminders.cooling(ctx);
      const calTask: Promise<number> = PhoneCalendar.add(ctx, ids[0], calContent, calDue, calWho);
      const strongTask: Promise<StrongCalendarSync | undefined> = this.syncReminders(true);
      calTask.then((eid: number) => {
        strongTask.then((res: StrongCalendarSync | undefined) => {
          if (eid > 0 && cooling && res !== undefined && res.permission && res.wanted > 0 &&
            res.linked >= res.wanted) {
            promptAction.showToast({ message: '已同时加到手机日历，强提醒由系统日历到点提醒' });
          } else if (eid <= 0 && cooling && res !== undefined && !res.permission) {
            promptAction.showToast({ message: '没加进手机日历，强提醒也需要允许日历权限' });
          } else {
            promptAction.showToast({ message: eid > 0 ? '已同时加到手机日历' : '没加进手机日历，请检查日历权限' });
            if (cooling) {
              this.checkStrongReady(res);
            }
          }
        });
      });
    } else if (wantCal) {
      PhoneCalendar.add(ctx, ids[0], calContent, calDue, calWho).then((eid: number) => {
        if (eid > 0) {
          promptAction.showToast({ message: '已同时加到手机日历' });
        } else {
          promptAction.showToast({ message: '没加进手机日历，请检查日历权限' });
        }
      });
    } else if (anyStrong) {
      this.syncReminders(true).then((res: StrongCalendarSync | undefined) => {
        this.checkStrongReady(res);
      });
    } else {
      this.syncReminders();
    }
  }

  private isSelected(id: string): boolean {
    return this.selectedIds.includes(id);
  }

  private toggleSelect(id: string): void {
    const i: number = this.selectedIds.indexOf(id);
    if (i >= 0) {
      this.selectedIds.splice(i, 1);
    } else {
      this.selectedIds.push(id);
    }
  }

  private toggleSelectAll(): void {
    const all: TodoItem[] = this.visibleTodos();
    if (this.selectedIds.length === all.length) {
      this.selectedIds = [];
      return;
    }
    const ids: string[] = [];
    for (let i = 0; i < all.length; i++) {
      ids.push(all[i].id);
    }
    this.selectedIds = ids;
  }

  private confirmBatchMerge(): void {
    if (this.selectedIds.length < 2) {
      promptAction.showToast({ message: '至少选 2 条才能合并' });
      return;
    }
    promptAction.showDialog({
      title: '合并待办',
      message: `合并选中的 ${this.selectedIds.length} 条？保留列表最靠前的一条，内容不重复的并入，其余隐藏。`,
      buttons: [
        { text: '取消', color: '#666666' },
        { text: '合并', color: '#6a1b9a' },
      ],
    }).then((res: promptAction.ShowDialogSuccessResponse) => {
      if (res.index === 1) {
        const ctx = getContext() as common.UIAbilityContext;
        const n: number = MemoryStore.mergeSelectedTodos(ctx, this.selectedIds);
        this.selectedIds = [];
        this.selecting = false;
        this.loadDay();
        this.syncReminders();
        promptAction.showToast({ message: n > 0 ? `已合并 ${n} 条` : '没有可合并的待办' });
      }
    });
  }

  private confirmBatchDelete(): void {
    if (this.selectedIds.length === 0) {
      return;
    }
    promptAction.showDialog({
      title: '批量删除待办',
      message: `删除选中的 ${this.selectedIds.length} 条？删除后不再出现在待办列表。`,
      buttons: [
        { text: '取消', color: '#666666' },
        { text: '删除', color: '#c62828' },
      ],
    }).then((res: promptAction.ShowDialogSuccessResponse) => {
      if (res.index === 1) {
        const ctx = getContext() as common.UIAbilityContext;
        for (let i = 0; i < this.selectedIds.length; i++) {
          MemoryStore.remove(ctx, this.selectedIds[i]);
        }
        const n: number = this.selectedIds.length;
        this.selectedIds = [];
        this.selecting = false;
        this.loadDay();
        this.syncReminders();
        promptAction.showToast({ message: `已删除 ${n} 条` });
      }
    });
  }

  private cancelSelect(): void {
    this.selecting = false;
    this.selectedIds = [];
  }

  private confirmMergeTodos(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const groups: TodoMergeGroup[] = MemoryStore.similarGroupsOf(MemoryStore.listTodos(ctx, false));
    if (groups.length <= 0) {
      return;
    }
    promptAction.showDialog({
      title: '合并近义待办',
      message: `发现 ${groups.length} 组相似待办。每组保留一条，其余隐藏；完成状态和到期会归并。`,
      buttons: [
        { text: '取消', color: '#666666' },
        { text: '合并', color: '#6a1b9a' },
      ],
    }).then((res: promptAction.ShowDialogSuccessResponse) => {
      if (res.index === 1) {
        const ctx = getContext() as common.UIAbilityContext;
        const n: number = MemoryStore.mergeSimilarTodos(ctx);
        this.loadDay();
        this.syncReminders();
        promptAction.showToast({ message: `已合并 ${n} 组` });
      }
    });
  }

  private confirmRemove(it: TodoItem): void {
    promptAction.showDialog({
      title: '删除待办',
      message: it.content,
      buttons: [
        { text: '取消', color: '#666666' },
        { text: '删除', color: '#c62828' },
      ],
    }).then((res: promptAction.ShowDialogSuccessResponse) => {
      if (res.index === 1) {
        const ctx = getContext() as common.UIAbilityContext;
        MemoryStore.remove(ctx, it.id);
        this.loadDay();
        this.syncReminders();
      }
    });
  }

  private beginEdit(it: DigestItem, i: number): void {
    this.editIdx = i;
    this.editContent = it.content;
    this.editDue = it.due;
    this.editWho = it.who;
  }

  private saveEdit(it: DigestItem, i: number): void {
    const content: string = this.editContent.trim();
    if (content === '') {
      promptAction.showToast({ message: '内容不能为空' });
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const next: DigestItem = {
      category: it.category, kind: it.kind, content: content,
      due: this.editDue.trim(), who: this.editWho.trim(),
    };
    MemoryStore.updateItem(ctx, this.day, it.content, next);
    this.editIdx = -1;
    this.loadDay();
    promptAction.showToast({ message: '已保存' });
  }

  private originalEventIndex(e: DigestEvent): number {
    for (let i = 0; i < this.events.length; i++) {
      if (this.events[i] === e) {
        return i;
      }
    }
    return -1;
  }

  private beginEditEvent(e: DigestEvent, i: number): void {
    this.eventEditIdx = i;
    this.eventTitle = e.title;
    this.eventSummary = e.summary;
    this.eventPoints = e.points.join('\n');
  }

  private saveEvent(e: DigestEvent, i: number): void {
    const title: string = this.eventTitle.trim();
    if (title === '') {
      promptAction.showToast({ message: '事件标题不能为空' });
      return;
    }
    const points: string[] = [];
    const lines: string[] = this.eventPoints.split('\n');
    for (let k = 0; k < lines.length; k++) {
      const t: string = lines[k].trim();
      if (t !== '') {
        points.push(t);
      }
    }
    const next: DigestEvent = {
      from: e.from, to: e.to, scene: e.scene, title: title,
      summary: this.eventSummary.trim(), points: points, people: e.people,
      place: e.place ? e.place : '',
      // 手动改过的痕迹：重做时面板要提醒「N 件事你手动改过，重做会覆盖你的修改」，撤销后也要还原
      startMs: e.startMs, endMs: e.endMs, editedAt: Date.now(),
      // 第一次编辑保留整理原样，之后继续编辑不覆盖原样（对齐原版 EventSheet/EditEventSheet 恢复原样）
      origTitle: e.origTitle !== undefined ? e.origTitle : e.title,
      origSummary: e.origSummary !== undefined ? e.origSummary : e.summary,
      origPoints: e.origPoints !== undefined ? e.origPoints : e.points.slice(),
      // 手动改标题不能顺带把「原话已改」标记或人名改法弄丢
      transcriptEditedAt: e.transcriptEditedAt,
      peopleEdits: e.peopleEdits,
    };
    const all: DigestEvent[] = [];
    for (let k = 0; k < this.events.length; k++) {
      all.push(k === i ? next : this.events[k]);
    }
    const ctx = getContext() as common.UIAbilityContext;
    MemoryStore.saveEvents(ctx, this.day, all);
    this.eventEditIdx = -1;
    this.loadDay();
    promptAction.showToast({ message: '事件已保存' });
  }

  /** 这条事件是不是标了重点。 */
  private isStar(e: DigestEvent): boolean {
    return this.starKeys.indexOf(Stars.key(this.day, e.from, e.to)) >= 0;
  }

  /** 一件重点的进展短句（卡片里只给结论，完整清单在“我的重点”文档里）。 */
  private progNote(p: StarProgress): string {
    if (p.total === 0) {
      return '进展：这件事下面还没有待办条目。';
    }
    if (p.after > 0) {
      return `进展：相关 ${p.total} 条，已完成 ${p.done} 条（标重点后完成 ${p.after} 条）。`;
    }
    if (p.done > 0) {
      return `进展：相关 ${p.total} 条，已完成 ${p.done} 条。`;
    }
    return `进展：相关 ${p.total} 条，都还没完成。`;
  }

  private refreshStarProgress(ctx: common.Context, recs?: StarRec[], todos?: TodoItem[],
    rows?: TranscriptRow[]): void {
    const map: Map<string, StarProgress> = Highlights.progressOn(ctx, this.day, recs, todos, rows);
    const ks: string[] = [];
    const ns: string[] = [];
    map.forEach((v: StarProgress, k: string) => {
      ks.push(k);
      ns.push(this.progNote(v));
    });
    this.starProgKeys = ks;
    this.starProgNotes = ns;
  }

  /** 模板里取进展行；没算出来就返回空串（不显示半句）。 */
  private progText(e: DigestEvent): string {
    const at: number = this.starProgKeys.indexOf(Stars.key(this.day, e.from, e.to));
    return at >= 0 ? this.starProgNotes[at] : '';
  }

  /**
   * 标 / 取消重点。对齐原版：重点打在事件上，重点覆盖的那几段原声永不自动清；
   * 周报、提醒都要能看出这是重点。
   */
  private toggleStar(e: DigestEvent): void {
    const ctx = getContext() as common.UIAbilityContext;
    const on: boolean = Stars.toggle(ctx, this.day, e.from, e.to, e.title);
    const stars: StarRec[] = Stars.listOf(Stars.load(ctx), this.day);
    const keys: string[] = [];
    for (let i = 0; i < stars.length; i++) {
      keys.push(Stars.key(stars[i].day, stars[i].from, stars[i].to));
    }
    this.starKeys = keys;
    this.starTotal = Stars.load(ctx).length;
    if (!on) {
      // 取消重点后，“三天没进展”的提醒记录也一并作废：重标一次应该能重新提醒。
      StarWatch.forget(ctx, this.day, e.from, e.to);
    }
    this.refreshStarProgress(ctx);
    this.msg = on ?
      `已标重点：${e.title}（这段的原声以后不会被自动清掉）` :
      `已取消重点：${e.title}`;
    log('star_toggle', `${this.day}:${e.from}-${e.to}:${on ? 1 : 0}`);
  }

  private confirmDeleteItem(it: DigestItem): void {
    promptAction.showDialog({
      title: '删除这条提取',
      message: it.content,
      buttons: [
        { text: '取消', color: '#666666' },
        { text: '删除', color: '#c62828' },
      ],
    }).then((res: promptAction.ShowDialogSuccessResponse) => {
      if (res.index === 1) {
        const ctx = getContext() as common.UIAbilityContext;
        MemoryStore.deleteItem(ctx, this.day, it.content);
        this.loadDay();
      }
    });
  }

  /**
   * 删掉一件事（对齐原版「有隐私接口时删除会连录音和原话一起删」）。
   * 文案照原版 TodayScreen：删掉事件、原话和录音；已确认寻物记录、回顾和问问历史保留。
   * 已推出去的远端文件涛声不删（原版卡 214 同口径），弹窗里先讲清楚。两道门，删了不能恢复。
   */
  private confirmForgetEvent(e: DigestEvent): void {
    promptAction.showDialog({
      title: '删掉这件事？',
      message: `「${e.title}」\n删除事件、原话和录音；已确认寻物记录、回顾和问问历史保留。删除后无法恢复。\n` +
        '已推到坚果云或邮箱的旧文档、旧备份不自动删，需要的话自己去删。',
      buttons: [
        { text: '取消', color: '#666666' },
        { text: '彻底删除', color: '#c62828' },
      ],
    }).then((res: promptAction.ShowDialogSuccessResponse) => {
      if (res.index === 1) {
        this.forgetEvent(e);
      }
    });
  }

  private forgetEvent(e: DigestEvent): void {
    const ctx = getContext() as common.UIAbilityContext;
    const idx: number = this.originalEventIndex(e);
    if (idx < 0) {
      return;
    }
    const r: PrivacyResult = Privacy.forgetEvent(ctx, this.day, idx);
    log('forget_event', `${this.day}:${idx}:${r.parts}p/${r.lines}l/${r.events}e/${r.items}i/${r.marks}m/${r.stars}s`);
    this.loadDay();
    this.msg = `已删掉这件事 · 原话 ${r.lines} 条 · 录音 ${r.parts} 段 · 提取 ${r.items} 条` +
      (r.stars > 0 ? ' · 重点 1 处' : '') + (r.marks > 0 ? ` · 标记 ${r.marks} 个` : '');
    promptAction.showToast({ message: this.msg });
  }

  private rowClock(n: number): string {
    if (n <= 0 || n > this.rows.length) {
      return '--:--';
    }
    return clock(this.rows[n - 1].startMs);
  }

  /**
   * 事件卡的情境行：事件行号 → 真实起止时刻，再交给 `Situation` 取真数据。
   * 按「天 + 事件首行 + 行数」缓存：翻页/改字时不该重复算全天媒体段。
   */
  private sitLines(e: DigestEvent): SituationLine[] {
    const key: string = `${this.day}_${e.from}_${e.to}_${this.rows.length}`;
    const hit: SituationLine[] | undefined = this.sitCache.get(key);
    if (hit !== undefined) {
      return hit;
    }
    let out: SituationLine[] = [];
    if (e.from > 0 && e.to >= e.from && e.to <= this.rows.length) {
      const first: TranscriptRow = this.rows[e.from - 1];
      const last: TranscriptRow = this.rows[e.to - 1];
      const start: number = first.startMs;
      const end: number = last.startMs + (last.durMs > 0 ? last.durMs : 1000);
      try {
        out = Situation.lines(getContext() as common.UIAbilityContext, start, end, this.rows, this.day);
      } catch (err) {
        out = [];
      }
    }
    this.sitCache.set(key, out);
    return out;
  }

  private visibleRows(): TranscriptRow[] {
    const q: string = this.search.trim();
    if (q === '') {
      // 原文也按最新在前显示；this.rows 本身保持时间正序，供事件行号换算使用。
      return this.rows.slice().reverse();
    }
    const ctx = getContext() as common.UIAbilityContext;
    const found: TranscriptRow[] = MemoryStore.searchAll(ctx, q);
    // 跨天结果统一按绝对时间倒序，最新的一句在最上面。
    found.sort((a: TranscriptRow, b: TranscriptRow) => b.startMs - a.startMs);
    return found;
  }

  @Builder
  eventCard(e: DigestEvent, i: number) {
    Column({ space: 6 }) {
      Row({ space: 8 }) {
        if (this.mergeMode) {
          Text(this.isPicked(e) ? '✓' : '')
            .width(22).height(22).borderRadius(11).fontSize(13).textAlign(TextAlign.Center)
            .fontColor(AppColors.onAccent)
            .backgroundColor(this.isPicked(e) ? AppColors.primary : Color.Transparent)
            .border({ width: 1, color: this.isPicked(e) ? AppColors.primary : AppColors.line })
            .onClick(() => {
              this.toggleMergePick(e);
            })
        }
        Text(`E${i + 1}`).fontSize(11).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
        Text(`${this.rowClock(e.from)}–${this.rowClock(e.to)}`).fontSize(10).fontColor(AppColors.sub)
        StatusPill({ label: e.scene, tone: 'neutral' })
        Blank()
        if (e.people.length > 0) {
          Text(e.people.join('、')).fontSize(10).fontColor(AppColors.faint)
        }
        if (this.mergeMode) {
          // 选择热区只放在这里和左边的勾选圈：整卡挂 onClick 会让列表的下滑手势失灵（真机复现）
          Button(this.isPicked(e) ? '已选' : '选择')
            .height(26).fontSize(10).padding({ left: 9, right: 9 })
            .backgroundColor(this.isPicked(e) ? AppColors.primary : AppColors.primarySoft)
            .fontColor(this.isPicked(e) ? AppColors.onAccent : AppColors.primary)
            .borderRadius(13)
            .onClick(() => {
              this.toggleMergePick(e);
            })
        } else {
          Text(this.isStar(e) ? '★' : '☆')
            .width(26).height(26).fontSize(14).textAlign(TextAlign.Center)
            .fontColor(this.isStar(e) ? AppColors.amber : AppColors.faint)
            .backgroundColor(this.isStar(e) ? AppColors.amberSoft : AppColors.cardSoft)
            .borderRadius(13)
            .onClick(() => {
              this.toggleStar(e);
            })
          Button('编辑').height(26).fontSize(10).padding({ left: 9, right: 9 })
            .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary)
            .borderRadius(13)
            .onClick(() => {
              this.beginEditEvent(e, i);
            })
          Button('删').height(26).fontSize(10).padding({ left: 9, right: 9 })
            .backgroundColor(AppColors.dangerSoft).fontColor(AppColors.danger)
            .borderRadius(13)
            .onClick(() => {
              this.confirmForgetEvent(e);
            })
        }
      }.width('100%')
      if (this.isStar(e)) {
        Row({ space: 4 }) {
          Text('★ 重点').fontSize(10).fontWeight(FontWeight.Medium).fontColor(AppColors.amber)
          Text('这一段的原声不会被自动清掉').fontSize(10).fontColor(AppColors.faint)
        }.width('100%')
        if (this.progText(e) !== '') {
          Text(this.progText(e)).fontSize(10).fontColor(AppColors.sub)
            .width('100%').lineHeight(15)
        }
      }
      if (this.eventEditIdx === i) {
        Column({ space: 6 }) {
          TextInput({ text: $$this.eventTitle, placeholder: '事件标题' }).fontSize(13).height(36).width('100%')
            .fontColor(AppColors.text).placeholderColor(AppColors.faint)
            .backgroundColor(AppColors.cardSoft).borderRadius(10).border({ width: 1, color: AppColors.line })
          TextArea({ text: $$this.eventSummary, placeholder: '摘要' }).fontSize(12).height(72).width('100%')
            .fontColor(AppColors.text).placeholderColor(AppColors.faint)
            .backgroundColor(AppColors.cardSoft).borderRadius(10).border({ width: 1, color: AppColors.line })
          TextArea({ text: $$this.eventPoints, placeholder: '要点，一行一条' }).fontSize(12).height(92).width('100%')
            .fontColor(AppColors.text).placeholderColor(AppColors.faint)
            .backgroundColor(AppColors.cardSoft).borderRadius(10).border({ width: 1, color: AppColors.line })
          Row({ space: 8 }) {
            Blank()
            Button('取消').height(30).fontSize(11)
              .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub)
              .onClick(() => {
                this.eventEditIdx = -1;
              })
            Button('保存').height(30).fontSize(11)
              .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent)
              .onClick(() => {
                this.saveEvent(e, i);
              })
          }.width('100%')
        }.width('100%')
      } else {
        Text(e.title).fontSize(16).fontWeight(FontWeight.Medium).fontColor(AppColors.text).width('100%')
        Text(e.summary).fontSize(13).fontColor(AppColors.sub).width('100%').lineHeight(19)
        if (this.memEnvLine(e) !== '') {
          Text(this.memEnvLine(e)).fontSize(11).fontColor(AppColors.faint).width('100%').lineHeight(16)
        }
        // 情境行（对齐原版 TodayScreen）：📍 在家/在X · 🔊 含疑似影视外放 · 🎧 本机试听；没真数据就不出
        ForEach(this.sitLines(e), (l: SituationLine, si: number) => {
          Row({ space: 4 }) {
            Text(l.icon).fontSize(10)
            Text(l.text).fontSize(10).fontColor(AppColors.faint).layoutWeight(1).maxLines(1)
          }.width('100%')
        }, (l: SituationLine, si: number) => `${i}_sit_${si}_${l.text}`)
        ForEach(e.points, (p: string, pi: number) => {
          Text(`· ${p}`).fontSize(12).fontColor(AppColors.sub).width('100%').lineHeight(18)
        }, (p: string, pi: number) => `${i}_${pi}`)
      }
    }
    .padding(13)
    .width('100%')
    .borderRadius(AppMetrics.cardRadius)
    .backgroundColor(AppColors.card)
    .border({ width: e.from === this.focusEvent ? 2 : 1,
      color: this.isPicked(e) ? AppColors.primary : (e.from === this.focusEvent ? AppColors.amber : AppColors.line) })
    .alignItems(HorizontalAlign.Start)
    // 布局完把这张卡在滚动内容里的纵向位置记下来：搜索结果点事件时靠它 scrollTo。
    .onAreaChange((_old: Area, now: Area) => {
      const y: number = Number(now.position.y);
      if (!isNaN(y)) {
        const k: number = this.originalEventIndex(e);
        if (!this.evOffsets.has(k)) {
          log('ev_area', `${k}:${Math.round(y)}`);
        }
        this.evOffsets.set(k, y);
      }
    })
  }

  @Builder
  itemRow(it: DigestItem, i: number) {
    if (this.editIdx === i) {
      Column({ space: 6 }) {
        TextInput({ text: $$this.editContent }).fontSize(12).height(34).width('100%')
          .fontColor(AppColors.text).backgroundColor(AppColors.cardSoft).borderRadius(10).border({ width: 1, color: AppColors.line })
        Row({ space: 6 }) {
          TextInput({ text: $$this.editDue, placeholder: '到期' }).fontSize(11).height(30).layoutWeight(1)
            .fontColor(AppColors.text).placeholderColor(AppColors.faint)
            .backgroundColor(AppColors.cardSoft).borderRadius(10).border({ width: 1, color: AppColors.line })
          TextInput({ text: $$this.editWho, placeholder: '谁' }).fontSize(11).height(30).width(90)
            .fontColor(AppColors.text).placeholderColor(AppColors.faint)
            .backgroundColor(AppColors.cardSoft).borderRadius(10).border({ width: 1, color: AppColors.line })
        }.width('100%')
        Row({ space: 8 }) {
          Blank()
          Button('取消').height(30).fontSize(11)
            .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub)
            .onClick(() => {
              this.editIdx = -1;
            })
          Button('保存').height(30).fontSize(11)
            .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent)
            .onClick(() => {
              this.saveEdit(it, i);
            })
        }.width('100%')
      }
      .padding(11).width('100%').borderRadius(12).backgroundColor(AppColors.amberSoft)
    } else {
      Row({ space: 8 }) {
        Text(it.category).fontSize(10).fontColor('#FFFFFF').backgroundColor(AppColors.primary)
          .padding({ left: 7, right: 7, top: 3, bottom: 3 }).borderRadius(8)
        Column({ space: 3 }) {
          Text(it.content).fontSize(13).fontColor(AppColors.text).width('100%')
          if (it.due !== '' || it.who !== '') {
            Text(`${it.due !== '' ? `到期 ${it.due}` : ''}${it.who !== '' ? ` · ${it.who}` : ''}`)
              .fontSize(10).fontColor(AppColors.faint).width('100%')
          }
        }.layoutWeight(1).alignItems(HorizontalAlign.Start)
        Button('改').height(28).width(38).fontSize(10).padding(0)
          .backgroundColor(AppColors.blueSoft).fontColor(AppColors.blue).borderRadius(14)
          .onClick(() => {
            this.beginEdit(it, i);
          })
        Button('删').height(28).width(38).fontSize(10).padding(0)
          .backgroundColor(AppColors.dangerSoft).fontColor(AppColors.danger).borderRadius(14)
          .onClick(() => {
            this.confirmDeleteItem(it);
          })
      }
      .padding({ left: 11, right: 11, top: 9, bottom: 9 })
      .width('100%')
      .borderRadius(12)
      .backgroundColor(AppColors.cardSoft)
    }
  }

  private beginEditTodo(it: TodoItem): void {
    this.editingTodoId = it.id;
    this.etContent = it.content;
    this.etDue = it.due;
    this.etWho = it.who;
    this.etCategory = it.category;
    this.etStrong = it.strong;
    this.etEventId = PhoneCalendar.eventOf(getContext() as common.UIAbilityContext, it.id);
    this.pickDue = false;
    this.syncPickFromDue(it.due);
    this.loadOrigin(it);
  }

  /**
   * 找这条待办的原话出处：先按整理时记下的行 id 精确取，老数据按文字兜底。
   * 找不到就留空——宁可不给原声，也不放一段不相干的话。
   */
  private loadOrigin(it: TodoItem): void {
    this.originText = '';
    this.originRow = undefined;
    this.originLoading = true;
    if (it.manual || it.day === '') {
      this.originLoading = false;
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const r: TranscriptRow | undefined = Origin.resolve(ctx, it.day, it.srcRowId, it.content);
    if (r !== undefined) {
      let t: string = r.text ? r.text.trim() : '';
      if (t.length > 90) {
        t = t.substring(0, 90) + '…';
      }
      this.originText = t;
      this.originRow = r;
    }
    this.originLoading = false;
  }

  /** 播这条待办的原话。 */
  private async playOrigin(): Promise<void> {
    const r: TranscriptRow | undefined = this.originRow;
    if (r === undefined) {
      promptAction.showToast({ message: '没找到这句原话的原声' });
      return;
    }
    await this.playRow(r);
  }

  /** 到期字符串 → 滚轮初始值；空的就落到今天 09:00。 */
  private syncPickFromDue(due: string): void {
    const t: string = due.trim();
    this.pickDate = new Date();
    this.pickHour = 9;
    this.pickMin = 0;
    if (t.length >= 10) {
      const hm: string = t.length >= 16 ? t.substring(11, 16) : '09:00';
      const d: Date = new Date(`${t.substring(0, 10)}T${hm}:00`);
      if (!Number.isNaN(d.getTime())) {
        this.pickDate = d;
        this.pickHour = d.getHours();
        this.pickMin = d.getMinutes();
      }
    }
  }

  private dueText(): string {
    return `${this.pickDate.getFullYear()}-${two(this.pickDate.getMonth() + 1)}-` +
      `${two(this.pickDate.getDate())} ${two(this.pickHour)}:${two(this.pickMin)}`;
  }

  /** 拆回：合并留痕里的条目全部放回未完成，保留项恢复合并前内容。 */
  private unmerge(it: TodoItem): void {
    const ctx = getContext() as common.UIAbilityContext;
    const n: number = MemoryStore.unmergeTodo(ctx, it.id);
    log('ui_todo_unmerge', `${it.id}:${n}`);
    this.loadDay();
    this.syncReminders();
    promptAction.showToast({ message: n > 0 ? `已拆回 ${n} 条` : '没有可拆的记录' });
  }

  /** 加到手机日历 / 撤销。已加过再点就是撤销（只删涛声自己加的那条）。 */
  private async toggleCalendar(it: TodoItem): Promise<void> {
    const ctx = getContext() as common.UIAbilityContext;
    if (this.etEventId > 0) {
      await PhoneCalendar.remove(ctx, it.id);
      this.etEventId = 0;
      log('ui_todo_calendar_undo', it.id);
      promptAction.showToast({ message: '已从日历撤销' });
      return;
    }
    if (it.due === '') {
      promptAction.showToast({ message: '先补上到期时间，日历里才有时间点' });
      return;
    }
    const id: number = await PhoneCalendar.add(ctx, it.id, it.content, it.due, it.who);
    if (id > 0) {
      this.etEventId = id;
      log('ui_todo_calendar_add', `${it.id}:${id}`);
      promptAction.showToast({ message: '已加到手机日历' });
    } else {
      promptAction.showToast({ message: '没加成功：检查日历权限，或手机上没有可写日历' });
    }
  }

  private cancelTodoEdit(): void {
    this.editingTodoId = '';
    this.pickDue = false;
  }

  /** 待办变了就重排系统提醒：多排一次没成本，少排一次就是漏提醒。 */
  private syncReminders(askCalendarPerm: boolean = false): Promise<StrongCalendarSync | undefined> {
    const ctx = getContext() as common.UIAbilityContext;
    return Reminders.sync(ctx).then((n: number) => {
      if (n > 0) {
        log('ui_reminder_synced', n);
      }
      // 代理提醒被系统拒（1700002/reminder_capability 未放行）时，用独立系统日历兜底。
      return PhoneCalendar.syncStrong(ctx, MemoryStore.listTodos(ctx, false), askCalendarPerm,
        Reminders.cooling(ctx)).then((res: StrongCalendarSync) => {
        if (res.wanted > 0 || res.added > 0 || res.removed > 0 || res.error !== '') {
          log('ui_strong_calendar_sync',
            `active=${res.active ? 1 : 0}:wanted=${res.wanted}:linked=${res.linked}:perm=${res.permission ? 1 : 0}` +
              `:add=${res.added}:del=${res.removed}:err=${res.error}`);
        }
        return res;
      });
    }).catch((e: Error) => {
      log('ui_reminder_sync_error', e.message);
      return undefined;
    });
  }

  private toggleStrong(it: TodoItem): void {
    const ctx = getContext() as common.UIAbilityContext;
    if (!it.strong && !hasClock(it.due)) {
      promptAction.showToast({ message: '强提醒要具体到几点，先点“改”补上时间' });
      return;
    }
    const turnOn: boolean = !it.strong;
    MemoryStore.setStrong(ctx, it.id, turnOn);
    log('ui_todo_strong', `${it.id}:${turnOn ? 1 : 0}`);
    this.loadDay();
    promptAction.showToast({ message: turnOn ? '强提醒已开，正在排系统提醒…' : '已关掉强提醒' });
    this.syncReminders(turnOn).then((res: StrongCalendarSync | undefined) => {
      if (turnOn) {
        this.checkStrongReady(res);
      }
    });
  }

  /** 强提醒开启后的自检：通知权限是否开、代理提醒是否在冷却、日历兜底是否排上；缺了就说清楚，不装作已就绪。 */
  private checkStrongReady(cal?: StrongCalendarSync): void {
    const ctx = getContext() as common.UIAbilityContext;
    notificationManager.isNotificationEnabled().then((enabled: boolean) => {
      log('ui_strong_check', `enabled=${enabled ? 1 : 0}:cooling=${Reminders.cooling(ctx) ? 1 : 0}`);
      if (enabled) {
        this.finishStrongReady(ctx, cal);
        return;
      }
      notificationManager.requestEnableNotification(ctx).then(() => {
        notificationManager.isNotificationEnabled().then((again: boolean) => {
          log('ui_strong_check_after_req', `${again ? 1 : 0}:cooling=${Reminders.cooling(ctx) ? 1 : 0}`);
          if (!again) {
            promptAction.showToast({ message: '通知权限没开，强提醒可能不响；去系统设置打开“涛声”通知' });
          } else {
            this.finishStrongReady(ctx, cal);
          }
        }).catch((e: Error) => {
          log('ui_strong_perm_check_error', e.message);
        });
      }).catch((e: Error) => {
        log('ui_strong_perm_req_error', e.message);
        promptAction.showToast({ message: '通知权限没开，强提醒可能不响；去系统设置打开“涛声”通知' });
      });
    }).catch((e: Error) => {
      log('ui_strong_perm_error', e.message);
    });
  }

  private finishStrongReady(ctx: common.UIAbilityContext, cal?: StrongCalendarSync): void {
    if (!Reminders.cooling(ctx)) {
      if (cal !== undefined && cal.wanted > 0) {
        promptAction.showToast({ message: '强提醒已就绪：到点由系统提醒响铃震动' });
      }
      return;
    }
    if (cal !== undefined) {
      if (cal.permission && cal.wanted > 0 && cal.linked >= cal.wanted) {
        promptAction.showToast({ message: '强提醒已改用系统日历提醒：到点日历会响' });
      } else if (!cal.permission) {
        promptAction.showToast({ message: '强提醒还没排上：允许日历权限后才能用系统日历提醒' });
      } else if (cal.error !== '') {
        promptAction.showToast({ message: '系统日历提醒没排上，稍后再试' });
      } else if (cal.wanted === 0) {
        promptAction.showToast({ message: '强提醒要晚于 1 分钟后才会排系统提醒' });
      } else {
        promptAction.showToast({ message: '强提醒正在改用系统日历提醒…' });
      }
      return;
    }
    // 新增表单里刚拨开开关、还没保存：此时还没有具体的待办可排。
    promptAction.showToast({ message: '保存后会排强提醒；到点没响时会改用系统日历提醒' });
  }

  /** 保存编辑；待确认的顺带接受（原版“确认时可以改”，改完就是接受）。 */
  private saveTodoEdit(it: TodoItem): void {
    const ctx = getContext() as common.UIAbilityContext;
    const content: string = this.etContent.trim();
    if (content === '') {
      promptAction.showToast({ message: '内容不能空着' });
      return;
    }
    const saved: TodoItem = MemoryStore.editTodo(ctx, it, content, this.etDue.trim(), this.etWho.trim(),
      this.etCategory);
    if (this.etStrong !== it.strong) {
      if (this.etStrong && !hasClock(this.etDue)) {
        promptAction.showToast({ message: '强提醒需要具体到几点，时间先补全' });
        this.etStrong = false;
      } else {
        MemoryStore.setStrong(ctx, saved.id, this.etStrong);
        saved.strong = this.etStrong;
      }
    }
    if (it.pending) {
      MemoryStore.acceptTodo(ctx, saved.id);
    }
    log('ui_todo_edit', `${it.id}>${saved.id}:${it.pending ? 'accept' : 'save'}`);
    this.editingTodoId = '';
    this.loadDay();
    const turnedOnStrong: boolean = this.etStrong && !it.strong;
    const strongOn: boolean = this.etStrong;
    const needHint: boolean = strongOn && (turnedOnStrong || !PhoneCalendar.hasPerm());
    promptAction.showToast({ message: it.pending ? '已改好，加入未完成' : '已保存' });
    this.syncReminders(needHint).then((res: StrongCalendarSync | undefined) => {
      if (needHint) {
        this.checkStrongReady(res);
      }
    });
  }

  @Builder
  duePicker() {
    Column({ space: 4 }) {
      Row({ space: 6 }) {
        ForEach(['今天', '明天', '后天'], (l: string, i: number) => {
          Text(l).fontSize(11).fontColor(AppColors.sub).backgroundColor(AppColors.card)
            .padding({ left: 10, right: 10, top: 4, bottom: 4 }).borderRadius(10)
            .onClick(() => {
              this.pickDate = new Date(Date.now() + i * 86400000);
            })
        }, (l: string, i: number) => `pd_${l}`)
        Blank()
        Text('清空到期').fontSize(10).fontColor(AppColors.danger)
          .padding({ left: 8, right: 8, top: 4, bottom: 4 })
          .onClick(() => {
            this.etDue = '';
            this.pickDue = false;
          })
      }.width('100%')
      DatePicker({ start: new Date(2020, 0, 1), end: new Date(2035, 11, 31), selected: this.pickDate })
        .height(132).width('100%')
        .onChange((v: DatePickerResult) => {
          // 结果的年月日是可选的，缺就沿用当前值，避免把已选日期清掉。
          const y: number = v.year !== undefined ? v.year as number : this.pickDate.getFullYear();
          const mo: number = v.month !== undefined ? v.month as number : this.pickDate.getMonth();
          const da: number = v.day !== undefined ? v.day as number : this.pickDate.getDate();
          this.pickDate = new Date(y, mo, da);
        })
      Row({ space: 8 }) {
        Text('时间').fontSize(11).fontColor(AppColors.sub)
        TimePicker({ selected: new Date(2000, 0, 1, this.pickHour, this.pickMin) })
          .height(96).layoutWeight(1)
          .onChange((v: TimePickerResult) => {
            this.pickHour = v.hour;
            this.pickMin = v.minute;
          })
      }.width('100%')
      Row({ space: 6 }) {
        Text(`将写入 ${this.dueText()}`).fontSize(10).fontColor(AppColors.faint).layoutWeight(1)
        Button('确定').height(28).fontSize(11).padding({ left: 12, right: 12 })
          .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(14)
          .onClick(() => {
            this.etDue = this.dueText();
            this.pickDue = false;
          })
      }.width('100%')
    }
    .padding(8).width('100%').borderRadius(10)
    .backgroundColor(AppColors.card)
    .alignItems(HorizontalAlign.Start)
  }
  @Builder
  todoEditor(it: TodoItem) {
    Column({ space: 8 }) {
      TextArea({ text: $$this.etContent, placeholder: '待办内容' })
        .fontSize(13).height(66).width('100%')
        .fontColor(AppColors.text).placeholderColor(AppColors.faint)
        .backgroundColor(AppColors.cardSoft).borderRadius(10).border({ width: 1, color: AppColors.line })
      Row({ space: 6 }) {
        TextInput({ text: $$this.etDue, placeholder: '到期，如 2026-12-13 09:00（可空）' })
          .fontSize(11).height(34).layoutWeight(1)
          .fontColor(AppColors.text).placeholderColor(AppColors.faint)
          .backgroundColor(AppColors.cardSoft).borderRadius(10).border({ width: 1, color: AppColors.line })
        Button(this.pickDue ? '收起' : '选').height(34).width(42).fontSize(11).padding(0)
          .backgroundColor(AppColors.cardSoft).fontColor(AppColors.blue).borderRadius(12)
          .onClick(() => {
            if (!this.pickDue) {
              this.syncPickFromDue(this.etDue);
            }
            this.pickDue = !this.pickDue;
          })
        TextInput({ text: $$this.etWho, placeholder: '谁' })
          .fontSize(11).height(34).width(74)
          .fontColor(AppColors.text).placeholderColor(AppColors.faint)
          .backgroundColor(AppColors.cardSoft).borderRadius(10).border({ width: 1, color: AppColors.line })
      }.width('100%')
      if (this.pickDue) {
        this.duePicker()
      }
      Row({ space: 8 }) {
        Column({ space: 1 }) {
          Text('强提醒').fontSize(12).fontColor(AppColors.text)
          Text(this.etStrong ? '到点弹出、响铃、震动，直到你回应' : '到点只发普通通知')
            .fontSize(9).fontColor(AppColors.faint)
        }.layoutWeight(1).alignItems(HorizontalAlign.Start)
        Toggle({ type: ToggleType.Switch, isOn: this.etStrong })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            this.etStrong = on;
          })
      }.width('100%')
      Row({ space: 6 }) {
        Button(this.etEventId > 0 ? '已在日历 · 撤销' : '📅 加到手机日历')
          .height(30).fontSize(11).padding({ left: 10, right: 10 })
          .backgroundColor(this.etEventId > 0 ? AppColors.dangerSoft : AppColors.cardSoft)
          .fontColor(this.etEventId > 0 ? AppColors.danger : AppColors.sub)
          .onClick(() => {
            this.toggleCalendar(it);
          })
        Blank()
        if (this.etEventId > 0 && it.due !== '') {
          Text('日程时间：' + it.due).fontSize(9).fontColor(AppColors.faint)
        }
      }.width('100%')

      Row({ space: 6 }) {
        ForEach(['待办', '约定', '备忘'], (c: string) => {
          Text(c).fontSize(11)
            .fontColor(this.etCategory === c ? AppColors.onAccent : AppColors.sub)
            .backgroundColor(this.etCategory === c ? AppColors.primary : AppColors.cardSoft)
            .padding({ left: 10, right: 10, top: 5, bottom: 5 }).borderRadius(12)
            .onClick(() => {
              this.etCategory = c;
            })
        }, (c: string) => `et_${c}`)
        Blank()
        Button('取消').height(30).fontSize(11)
          .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub)
          .onClick(() => {
            this.cancelTodoEdit();
          })
        Button(it.pending ? '保存并接受' : '保存').height(30).fontSize(11)
          .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent)
          .onClick(() => {
            this.saveTodoEdit(it);
          })
      }.width('100%')
      if (it.day !== '') {
        if (it.manual) {
          Text('依据：手动添加').fontSize(9).fontColor(AppColors.faint).width('100%')
        } else if (this.originLoading) {
          Text('正在找这条的原话…').fontSize(9).fontColor(AppColors.faint).width('100%')
        } else if (this.originRow !== undefined) {
          Row({ space: 6 }) {
            Column({ space: 1 }) {
              Text('依据原话').fontSize(9).fontColor(AppColors.faint)
              Text(`“${this.originText}”`).fontSize(11).fontColor(AppColors.sub)
                .maxLines(3).textOverflow({ overflow: TextOverflow.Ellipsis }).width('100%')
            }.layoutWeight(1).alignItems(HorizontalAlign.Start)
            Button(this.originRow !== undefined && this.playingId === (this.originRow as TranscriptRow).id ? '停止' : '▶ 听')
              .height(28).fontSize(11).padding({ left: 8, right: 8 })
              .backgroundColor(AppColors.card).fontColor(AppColors.blue).borderRadius(10)
              .onClick(() => {
                this.playOrigin();
              })
          }.width('100%').padding(8).borderRadius(10).backgroundColor(AppColors.card)
        } else {
          Text(`依据：${it.day} 的整理结果（原话没定位到）`).fontSize(9).fontColor(AppColors.faint).width('100%')
        }
      }
    }
    .padding(11).width('100%').borderRadius(12)
    .backgroundColor(AppColors.amberSoft)
    .alignItems(HorizontalAlign.Start)
    .onAreaChange((_old: Area, now: Area) => {
      // 量出这条编辑器在待确认列表里的位置，搜索点进来时好滚过去（同整理页的事件卡做法）。
      const y: number = Number(now.position.y);
      if (!isNaN(y)) {
        this.pdOffsets.set(it.id, y);
      }
    })
  }

  @Builder
  pendingRow(it: TodoItem) {
    // 原版 PendingAgendaRow：日期卡里的待确认条目，点开 ItemSheet；右边竖排「确认 / 不要」。
    Row({ space: 8 }) {
      Column({ space: 4 }) {
        Text(it.content).fontSize(15).lineHeight(21).fontColor(AppColors.text).width('100%')
          .maxLines(3).textOverflow({ overflow: TextOverflow.Ellipsis })
        Text(this.rowMeta(it, true))
          .fontSize(11).fontColor(AppColors.sub).width('100%').maxLines(2)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
      }.layoutWeight(1).alignItems(HorizontalAlign.Start)
        .onClick(() => {
          ItemSheetStore.open(it.day !== '' ? it.day : this.day, it.content, it.id);
        })
      Column({ space: 6 }) {
        Text('确认').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.onAccent)
          .padding({ left: 12, right: 12, top: 5, bottom: 5 })
          .backgroundColor(AppColors.primary).borderRadius(14)
          .onClick(() => {
            this.acceptOne(it);
          })
        Text('不要').fontSize(12).fontColor(AppColors.sub)
          .padding({ left: 12, right: 12, top: 5, bottom: 5 })
          .backgroundColor(AppColors.cardSoft).borderRadius(14)
          .onClick(() => {
            this.ignoreOne(it);
          })
      }.alignItems(HorizontalAlign.End)
    }
    .padding({ left: 14, right: 10, top: 10, bottom: 10 })
    .width('100%')
    .borderRadius(16)
    .borderWidth(1.3)
    .borderStyle(BorderStyle.Dashed)
    .borderColor(AppColors.primary)
    .backgroundColor(AppColors.card)
  }

  /** 待确认栏普通行（原版 ItemRow checkable=false）：无完成圈，左滑接受 / 右滑两次删除。 */
  @Builder
  pendingPlainRow(it: TodoItem) {
    Column({ space: 4 }) {
      Text(it.content).fontSize(15).lineHeight(21).fontColor(AppColors.text).width('100%')
        .maxLines(3).textOverflow({ overflow: TextOverflow.Ellipsis })
      Text(this.rowMeta(it, true)).fontSize(11).fontColor(AppColors.sub).width('100%').maxLines(2)
        .textOverflow({ overflow: TextOverflow.Ellipsis })
    }
    .width('100%').alignItems(HorizontalAlign.Start)
    .padding({ left: 16, right: 16, top: 13, bottom: 13 })
    .onClick(() => {
      ItemSheetStore.open(it.day !== '' ? it.day : this.day, it.content, it.id);
    })
  }

  /** 待确认按来源日分组：组标题「今天 · N 条」＋一张白卡；组内条目共用一张卡。 */
  @Builder
  pendingGroupBlock(g: PendingDayGroup) {
    Column({ space: 0 }) {
      Text(`${memDayLabel(g.day)} · ${g.items.length} 条`)
        .fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.faint)
        .width('100%').padding({ left: 4, bottom: 8 })
      Column({ space: 0 }) {
        ForEach(g.items, (it: TodoItem, idx: number) => {
          Column() {
            SwipeRow({
              leftLabel: '接受',
              leftKind: 'primary',
              secondEnabled: false,
              rightEnabled: true,
              surface: 'card',
              radiusTop: 0,
              radiusBottom: 0,
              onLeft: () => {
                this.acceptOne(it);
              },
              onRightSecond: () => {
                const ctx = getContext() as common.UIAbilityContext;
                MemoryStore.remove(ctx, it.id);
                this.loadDay();
                this.syncReminders();
                promptAction.showToast({ message: '已删除待确认条目' });
              }
            }) {
              this.pendingPlainRow(it)
            }
            if (idx < g.items.length - 1) {
              Divider().color(AppColors.line).strokeWidth(0.5).margin({ left: 16, right: 16 })
            }
          }.width('100%')
        }, (it: TodoItem) => `pg_${g.day}_${it.id}|${it.due}|${it.done ? 1 : 0}|${it.content}`)
      }
      .width('100%').backgroundColor(AppColors.card).borderRadius(16).clip(true)
    }.width('100%').alignItems(HorizontalAlign.Start).padding({ bottom: 16 })
  }

  private acceptOne(it: TodoItem): void {
    const ctx = getContext() as common.UIAbilityContext;
    MemoryStore.acceptTodo(ctx, it.id);
    log('ui_todo_accept', it.id);
    this.loadDay();
    this.syncReminders();
    promptAction.showToast({ message: '已加入未完成' });
  }

  private ignoreOne(it: TodoItem): void {
    const ctx = getContext() as common.UIAbilityContext;
    MemoryStore.ignoreTodo(ctx, it.id);
    log('ui_todo_ignore', it.id);
    this.loadDay();
    this.syncReminders();
  }

  private acceptAllPending(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const n: number = MemoryStore.acceptAllPending(ctx);
    this.todoMode = 0;
    this.includeDone = false;
    this.pendingIgnoreArm = false;
    this.loadDay();
    this.syncReminders();
    promptAction.showToast({ message: n > 0 ? `已接受 ${n} 条` : '没有待确认' });
  }

  /** 一键忽略全部待确认（对齐原版「全部忽略」）：只从待办里拿掉，提取项还在。 */
  private ignoreAllPending(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const n: number = MemoryStore.ignoreAllPending(ctx);
    this.pendingIgnoreArm = false;
    this.loadDay();
    this.syncReminders();
    if (this.pendingTodos.length === 0 && this.visibleTodos().length === 0) {
      this.setTodoMode(1);
    }
    promptAction.showToast({ message: n > 0 ? `已忽略 ${n} 条（提取项还在）` : '没有待确认' });
  }

  @Builder
  doneHeadRow() {
    Row({ space: 6 }) {
      Text('最近 7 天完成').fontSize(14).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
      Text(`${this.doneTodos(true).length} 件`).fontSize(12).fontColor(AppColors.faint)
      Blank()
      Text('近 7 天').fontSize(10).fontColor(AppColors.faint)
    }.width('100%').padding({ top: 10, bottom: 3, left: 2 })
  }

  @Builder
  doneOlderRow() {
    Row({ space: 6 }) {
      Text(`更早完成 ${this.doneTodos(false).length} 条`).fontSize(11).fontColor(AppColors.faint)
      Blank()
      Button(this.doneFold ? '收起' : '展开').height(24).fontSize(10).padding({ left: 8, right: 8 })
        .backgroundColor(AppColors.card).fontColor(AppColors.sub).borderRadius(12)
        .onClick(() => {
          this.doneFold = !this.doneFold;
        })
    }.width('100%').padding({ top: 6 })
  }
  /**
   * 左滑第一段：完成 / 取消完成（对齐原版「左滑一段办事」）。
   * 原版还有第二段「存待办」，这里那件事已经是待办了，不再重复。
   */
  @Builder
  swipeDone(it: TodoItem) {
    Column({ space: 2 }) {
      Text(it.done ? '↺' : '✓').fontSize(18).fontColor('#FFFFFF')
      Text(it.done ? '撤回完成' : '完成').fontSize(10).fontColor('#FFFFFF')
    }
    .width(80).height('100%').justifyContent(FlexAlign.Center)
    .backgroundColor(it.done ? AppColors.faint : AppColors.success)
    .onClick(() => {
      this.toggleDone(it);
    })
  }

  /** 右滑删除：滑出来点一下还要过确认弹窗，等效原版「滑两次才删」的两道门。 */
  @Builder
  swipeDelete(it: TodoItem) {
    Column({ space: 2 }) {
      Text('删除').fontSize(12).fontColor('#FFFFFF')
      Text('需确认').fontSize(9).fontColor('#FFFFFF')
    }
    .width(80).height('100%').justifyContent(FlexAlign.Center)
    .backgroundColor(AppColors.danger)
    .onClick(() => {
      this.confirmRemove(it);
    })
  }

  @Builder
  todoRow(it: TodoItem, compact: boolean, first: boolean = false, last: boolean = true, painted: boolean = true) {
    if (this.editingTodoId === it.id) {
      this.todoEditor(it)
    } else {
      Column() {
        Row({ space: 12 }) {
          if (this.selecting) {
            Stack({ alignContent: Alignment.Center }) {
              if (this.isSelected(it.id)) {
                Text('✓').fontSize(15).fontColor('#ffffff')
              }
            }
            .width(24).height(24).borderRadius(12)
            .backgroundColor(this.isSelected(it.id) ? AppColors.primary : Color.Transparent)
            .borderWidth(1.5).borderColor(this.isSelected(it.id) ? AppColors.primary : AppColors.faint)
            .onClick(() => {
              this.toggleSelect(it.id);
            })
          } else {
            Stack({ alignContent: Alignment.Center }) {
              if (it.done) {
                Text('✓').fontSize(14).fontWeight(FontWeight.Bold).fontColor('#FFFFFF')
              }
            }
            .width(24).height(24).borderRadius(12)
            .backgroundColor(it.done ? AppColors.success : Color.Transparent)
            .borderWidth(it.done ? 0 : 1.5).borderColor(AppColors.faint)
            .onClick(() => {
              this.toggleDone(it);
            })
          }
          Column({ space: 5 }) {
            Text(it.content).fontSize(15).lineHeight(21).width('100%')
              .maxLines(3).textOverflow({ overflow: TextOverflow.Ellipsis })
              .fontColor(it.done ? AppColors.faint : AppColors.text)
              .decoration({ type: it.done ? TextDecorationType.LineThrough : TextDecorationType.None })
            Text(this.rowMeta(it, compact))
              .fontSize(11).fontColor(AppColors.sub).width('100%').maxLines(2)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
            if (it.done && it.doneHint !== '') {
              Text(`可能做完了 · ${it.doneHint}`).fontSize(10).fontColor(AppColors.success)
                .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis }).width('100%')
            }
            if (it.mergedCount > 0) {
              Row({ space: 6 }) {
                Text(`合并自 ${it.mergedCount} 条`).fontSize(10).fontColor(AppColors.faint)
                Text('拆回').fontSize(10).fontColor(AppColors.blue)
                  .padding({ left: 6, right: 6, top: 2, bottom: 2 })
                  .backgroundColor(AppColors.blueSoft).borderRadius(8)
                  .onClick(() => {
                    this.unmerge(it);
                  })
              }.width('100%')
            }
          }.layoutWeight(1).alignItems(HorizontalAlign.Start)
            .onClick(() => {
              if (this.selecting) {
                this.toggleSelect(it.id);
              } else {
                ItemSheetStore.open(it.day !== '' ? it.day : this.day, it.content, it.id);
              }
            })
            .gesture(
              LongPressGesture({ repeat: false, duration: 450 })
                .onAction(() => {
                  if (!this.selecting) {
                    this.selecting = true;
                    this.selectedIds = [it.id];
                  }
                })
            )
          if (!this.selecting && !it.done && it.due.length >= 16 &&
            (it.category === '待办' || it.category === '约定')) {
            Button(it.strong ? '🔔' : '🔕').width(32).height(32).fontSize(13).padding(0)
              .backgroundColor(it.strong ? AppColors.amberSoft : AppColors.cardSoft)
              .fontColor(it.strong ? AppColors.amber : AppColors.faint).borderRadius(16)
              .onClick(() => {
                this.toggleStrong(it);
              })
          }
          if (it.manual) {
            StatusPill({ label: '手动', tone: 'warn' })
          }
        }
        .width('100%')
        .padding({ left: 14, right: 12, top: 12, bottom: 12 })
        .alignItems(VerticalAlign.Top)

        if (compact && !last) {
          Divider().color(AppColors.line).strokeWidth(0.5).margin({ left: 50, right: 14 })
        }
      }
      .width('100%')
      .backgroundColor(painted ? (it.done ? AppColors.cardSoft : AppColors.card) : Color.Transparent)
      .borderRadius({
        topLeft: first ? 18 : 0,
        topRight: first ? 18 : 0,
        bottomLeft: last ? 18 : 0,
        bottomRight: last ? 18 : 0
      })
      .clip(true)
    }
  }

  /** 待办行 + 左滑完成/撤回、右滑两次删除（对齐原版 RowSwipe / SwipeRow 二段确认）。 */
  @Builder
  todoSwipeItem(it: TodoItem, first: boolean = false, last: boolean = true) {
    ListItem() {
      SwipeRow({
        leftLabel: it.done ? '撤回完成' : '完成',
        leftKind: it.done ? 'primary' : 'success',
        secondEnabled: false,
        rightEnabled: true,
        surface: it.done ? 'soft' : 'card',
        radiusTop: first ? 18 : 0,
        radiusBottom: last ? 18 : 0,
        onLeft: () => {
          this.toggleDone(it);
        },
        onRightSecond: () => {
          const ctx = getContext() as common.UIAbilityContext;
          MemoryStore.remove(ctx, it.id);
          this.loadDay();
          this.syncReminders();
          promptAction.showToast({ message: '已删除待办，再右滑已确认' });
        }
      }) {
        this.todoRow(it, true, first, last, false)
      }
    }
  }
  /** 重做面板里的撤销剩余时长（原版 24 小时窗口）。 */
  private undoLeft(): string {
    const left: number = REDO_MAX_AGE_MS - (Date.now() - this.undoAt);
    if (left <= 0) {
      return '快到期了';
    }
    const h: number = Math.floor(left / 3600000);
    if (h >= 1) {
      return `还剩约 ${h} 小时`;
    }
    return `还剩约 ${Math.max(1, Math.floor(left / 60000))} 分钟`;
  }

  private undoWhen(): string {
    const d: Date = new Date(this.undoAt);
    const hh: string = (d.getHours() < 10 ? '0' : '') + d.getHours();
    const mm: string = (d.getMinutes() < 10 ? '0' : '') + d.getMinutes();
    return `${d.getMonth() + 1}月${d.getDate()}日 ${hh}:${mm}`;
  }

  @Builder
  redoScopeChip(label: string, scope: string) {
    Text(label).fontSize(11)
      .fontColor(this.redoScope === scope ? AppColors.onAccent : AppColors.sub)
      .backgroundColor(this.redoScope === scope ? AppColors.primary : AppColors.cardSoft)
      .padding({ left: 10, right: 10, top: 5, bottom: 5 }).borderRadius(12)
      .onClick(() => {
        this.setRedoScope(scope);
      })
  }

  @Builder
  redoAsrChip(label: string, value: string) {
    Text(label).fontSize(10)
      .fontColor(this.redoAsrSource === value ? AppColors.onAccent : AppColors.sub)
      .backgroundColor(this.redoAsrSource === value ? AppColors.primary : AppColors.cardSoft)
      .padding({ left: 10, right: 10, top: 5, bottom: 5 }).borderRadius(12)
      .onClick(() => {
        this.redoAsrSource = value;
      })
  }

  @Builder
  redoLlmChip(label: string, value: string) {
    Text(label).fontSize(10)
      .fontColor(this.redoLlmProviderId === value ? AppColors.onAccent : AppColors.sub)
      .backgroundColor(this.redoLlmProviderId === value ? AppColors.primary : AppColors.cardSoft)
      .padding({ left: 10, right: 10, top: 5, bottom: 5 }).borderRadius(12)
      .onClick(() => {
        this.redoLlmProviderId = value;
      })
  }

  @Builder
  redoPanel() {
    Column({ space: 8 }) {
      Row({ space: 6 }) {
        Text(`重做 ${this.mergeSel.length} 件事`).fontSize(13).fontColor(AppColors.text)
        Blank()
        if (!this.redoBusy) {
          Text('收起').fontSize(11).fontColor(AppColors.sub).padding(4)
            .onClick(() => {
              this.redoSheet = false;
            })
        }
      }.width('100%')
      if (this.redoBusy) {
        Text(this.redoMsg !== '' ? this.redoMsg : '正在重做…').fontSize(11).fontColor(AppColors.blue)
          .width('100%')
        Text('可以先去别的地方，做完这里会出结果').fontSize(10).fontColor(AppColors.faint).width('100%')
      } else {
        Row({ space: 6 }) {
          this.redoScopeChip('只重新整理', REDO_DIGEST)
          this.redoScopeChip('重新转写并整理', REDO_TRANS_DIGEST)
        }.width('100%')
        Row({ space: 6 }) {
          this.redoScopeChip('只重新转写', REDO_TRANS)
          Text(this.redoScope === REDO_TRANS ? '只换原话，事件不动；转好后可以再去重新整理'
            : (this.redoScope === REDO_TRANS_DIGEST ? '先按选的方式把录音重新转成文字，再重新整理'
              : '原话不动，把这段时间重新整理成事件'))
            .fontSize(10).fontColor(AppColors.faint).layoutWeight(1)
        }.width('100%').alignItems(VerticalAlign.Center)
        if (this.redoEst !== undefined) {
          Text(this.redoEstLine()).fontSize(10).fontColor(AppColors.sub).width('100%').lineHeight(16)
        }
        if (this.redoScope !== REDO_DIGEST) {
          Column({ space: 4 }) {
            Text('转写方式（换一种识别再试，提高准确度）').fontSize(10).fontColor(AppColors.faint)
            Row({ space: 6 }) {
              this.redoAsrChip('默认（跟随）', '')
              this.redoAsrChip('自建服务', ASR_CUSTOM)
              this.redoAsrChip('豆包', ASR_DOUBAO)
            }.width('100%')
          }.width('100%').alignItems(HorizontalAlign.Start)
        }
        if (this.redoScope !== REDO_TRANS) {
          Column({ space: 4 }) {
            Text('整理模型').fontSize(10).fontColor(AppColors.faint)
            Row({ space: 6 }) {
              this.redoLlmChip('默认（主备）', '')
              ForEach(Providers.ordered(), (p: ProviderRec) => {
                this.redoLlmChip(`${p.name} · ${p.model}`, p.id)
              }, (p: ProviderRec) => p.id)
            }.width('100%')
          }.width('100%').alignItems(HorizontalAlign.Start)
        }
        Row({ space: 8 }) {
          Text('重点和已确认、已完成的待办会保留；做完可以撤销')
            .fontSize(10).fontColor(AppColors.faint).layoutWeight(1)
          Button('取消').height(30).fontSize(11).padding({ left: 10, right: 10 })
            .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(15)
            .onClick(() => {
              this.redoSheet = false;
            })
          Button('开始').height(30).fontSize(11).padding({ left: 14, right: 14 })
            .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(15)
            .onClick(() => {
              this.doRedo();
            })
        }.width('100%')
      }
    }
    .padding(10).width('100%').borderRadius(10)
    .backgroundColor(AppColors.card)
    .border({ width: 1, color: AppColors.line })
    .alignItems(HorizontalAlign.Start)
  }

  /** 做完重做后的撤销卡（原版卡 219：一天内最近一次，关掉页面也还在）。 */
  @Builder
  redoUndoCard() {
    Row({ space: 8 }) {
      Column({ space: 2 }) {
        Text(`「${this.undoTitle}」${this.undoScope === REDO_TRANS ? '重新转写' : '重做'}还能撤销`)
          .fontSize(12).fontColor(AppColors.text).maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
        Text(`${this.undoWhen()} 做的 · ${this.undoLeft()}`).fontSize(10).fontColor(AppColors.faint)
      }.alignItems(HorizontalAlign.Start).layoutWeight(1)
      Button(this.undoScope === REDO_TRANS ? '撤销转写' : '撤销重做')
        .height(28).fontSize(11).padding({ left: 10, right: 10 })
        .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(14)
        .onClick(() => {
          this.undoRedo();
        })
    }
    .width('100%').padding({ left: 12, right: 8, top: 8, bottom: 8 })
    .backgroundColor(AppColors.card).borderRadius(AppMetrics.cardRadius)
    .border({ width: 1, color: AppColors.line })
  }

  @Builder
  memoryTab() {
    Column({ space: 10 }) {
      Row({ space: 8 }) {
        Column({ space: 2 }) {
          Text(`${this.events.length} 个事件`).fontSize(13).fontColor(AppColors.text)
          Text(`${this.day} · ${this.items.length} 条提取`).fontSize(10).fontColor(AppColors.faint)
        }.alignItems(HorizontalAlign.Start).layoutWeight(1)
        if (!this.mergeMode && this.events.length >= 2) {
          Button('合并').height(34).fontSize(12)
            .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(17)
            .onClick(() => {
              this.beginMerge();
            })
        }
        if (!this.mergeMode && this.events.length > 0) {
          Button('重做').height(34).fontSize(12).padding({ left: 10, right: 10 })
            .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(17)
            .onClick(() => {
              this.beginRedo();
            })
        }
        if (this.mergeMode) {
          Button('取消').height(34).fontSize(12)
            .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(17)
            .onClick(() => {
              this.cancelMerge();
            })
        } else {
          Button(this.busy ? '整理中…' : '重新整理').height(34).fontSize(12)
            .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(17)
            .enabled(!this.busy)
            .onClick(() => {
              this.runDigest();
            })
        }
      }.width('100%')
      if (this.mergeMode) {
        Text(this.pickFor === 'redo'
          ? '勾选要重做的事 · 只重做勾选的这几件，别的都不动'
          : `勾选要合成一件的几件事 · 相隔不超过 ${MERGE_MAX_GAP_MS / 60000} 分钟才能合`)
          .fontSize(10).fontColor(AppColors.blue).width('100%')
      }
      if (this.redoSheet) {
        this.redoPanel()
      }
      if (this.digestMsg !== '') {
        Text(this.digestMsg).fontSize(10).fontColor(AppColors.blue).width('100%')
      }
      if (this.events.length === 0 && this.items.length === 0) {
        EmptyState({
          title: '这一天还没有整理结果',
          hint: '点「重新整理」让模型读当天的转写；也可以先去录音页整理并推送。'
        })
      }
      // 用 Scroll+Column 而不是 List：List 在事件卡片区滚到中途后「往回滑」失效（真机复现多轮），
// 改成整块滚动彻底避开 lazy 布局的偏移问题。事件一般几十条，一次布局可接受；
// 提取项默认只放 20 条，剩下的折叠，页面不无限变长。
      Scroll(this.evScroller) {
        Column({ space: 8 }) {
          ForEach(this.viewEvents, (e: DigestEvent) => {
            this.eventCard(e, this.originalEventIndex(e))
          }, (e: DigestEvent) => `${this.day}_e${this.originalEventIndex(e)}|${e.from}-${e.to}|${e.title}|${e.summary.length}`)
          if (this.items.length > 0) {
            Text('提取项').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
              .width('100%').padding({ top: 8, bottom: 2 })
          }
          ForEach(this.items.slice(0, this.itemsShown), (it: DigestItem, i: number) => {
            this.itemRow(it, i)
          }, (it: DigestItem, i: number) => `${this.day}_i${i}|${it.category}|${it.content}`)
          if (this.items.length > this.itemsShown) {
            Button(`查看更早的 ${this.items.length - this.itemsShown} 条`)
              .width('100%').height(36).fontSize(12)
              .backgroundColor(AppColors.card).fontColor(AppColors.primary).borderRadius(12)
              .border({ width: 1, color: AppColors.line })
              .onClick(() => {
                this.itemsShown = this.items.length;
              })
          }
        }
        .width('100%')
        // #226 滚动内容末尾留白：列表满屏滚到 Dock 胶囊后面（对齐原版 bottomPadding + 24）。
        .padding({ bottom: 24 + this.bottomPad })
      }
      .layoutWeight(1)
      .width('100%')
      .scrollBar(BarState.Off)
      if (this.mergeMode) {
        Row({ space: 8 }) {
          Text(`已选 ${this.mergeSel.length} 件`).fontSize(12).fontColor(AppColors.text)
          Blank()
          if (this.pickFor === 'redo') {
            Button('重做').height(34).fontSize(12).padding({ left: 16, right: 16 })
              .backgroundColor(this.mergeSel.length >= 1 ? AppColors.primary : AppColors.cardSoft)
              .fontColor(this.mergeSel.length >= 1 ? AppColors.onAccent : AppColors.faint)
              .borderRadius(17)
              .enabled(this.mergeSel.length >= 1)
              .onClick(() => {
                this.openRedoSheet();
              })
          } else {
            Button('合并成一件').height(34).fontSize(12)
              .backgroundColor(this.mergeSel.length >= 2 ? AppColors.primary : AppColors.cardSoft)
              .fontColor(this.mergeSel.length >= 2 ? AppColors.onAccent : AppColors.faint)
              .borderRadius(17)
              .enabled(this.mergeSel.length >= 2)
              .onClick(() => {
                this.doMerge();
              })
          }
        }
        .width('100%').padding({ left: 12, right: 8, top: 6, bottom: 6 })
        .backgroundColor(AppColors.card).borderRadius(AppMetrics.cardRadius)
        .border({ width: 1, color: AppColors.line })
      } else if (this.mergeNote !== '' || this.undoAt > 0) {
        Column({ space: 6 }) {
          if (this.undoAt > 0) {
            this.redoUndoCard()
          }
          if (this.mergeNote !== '') {
            Row({ space: 8 }) {
              Text(this.mergeNote).fontSize(11).fontColor(AppColors.sub)
              Blank()
              Button('撤销').height(26).fontSize(11).padding({ left: 10, right: 10 })
                .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(13)
                .onClick(() => {
                  this.undoMerge();
                })
            }
            .width('100%').padding({ left: 12, right: 8, top: 6, bottom: 6 })
            .backgroundColor(AppColors.card).borderRadius(AppMetrics.cardRadius)
            .border({ width: 1, color: AppColors.line })
          }
        }.width('100%')
      }
    }
    .layoutWeight(1)
    .width('100%')
  }

  /** 近 N 天的起点（含今天）。 */
  private daysBack(n: number): string {
    return dateAdd(MemoryStore.today(), -n);
  }

  /** 已完成的待办，按完成日期倒序；没有完成日期的是老数据，归到「更早」。 */
  private doneTodos(recentOnly: boolean): TodoItem[] {
    const edge: string = this.daysBack(6);
    const all: TodoItem[] = this.todos.filter((it: TodoItem) => it.done);
    const pick: TodoItem[] = all.filter((it: TodoItem) => {
      const d: string = it.doneDay;
      const recent: boolean = d !== '' && d >= edge;
      return recentOnly ? recent : !recent;
    });
    pick.sort((a: TodoItem, b: TodoItem) => {
      const ka: string = a.doneDay !== '' ? a.doneDay : '0000-00-00';
      const kb: string = b.doneDay !== '' ? b.doneDay : '0000-00-00';
      return kb.localeCompare(ka);
    });
    return pick;
  }

  /** 待确认按来源日期分「近 3 天」和「更早」。 */
  private pendingSplit(recentOnly: boolean): TodoItem[] {
    const edge: string = this.daysBack(2);
    return this.pendingTodos.filter((it: TodoItem) => {
      const recent: boolean = it.day >= edge;
      return recentOnly ? recent : !recent;
    });
  }

  private pendingDayGroups(recentOnly: boolean): PendingDayGroup[] {
    const src: TodoItem[] = this.pendingSplit(recentOnly);
    const out: PendingDayGroup[] = [];
    for (let i = 0; i < src.length; i++) {
      const d: string = src[i].day !== '' ? src[i].day : this.day;
      let g: PendingDayGroup | undefined = undefined;
      for (let j = 0; j < out.length; j++) {
        if (out[j].day === d) {
          g = out[j];
          break;
        }
      }
      if (g === undefined) {
        g = { day: d, items: [] };
        out.push(g);
      }
      g.items.push(src[i]);
    }
    return out;
  }

  /** 把一组逾期待办整体改到今天，原本有时刻的保留时刻。 */
  private shiftToToday(items: TodoItem[]): void {
    if (items.length === 0) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const today: string = MemoryStore.today();
    let n: number = 0;
    for (let i = 0; i < items.length; i++) {
      const it: TodoItem = items[i];
      const raw: string = it.due.trim();
      const clockPart: string = raw.length >= 16 ? raw.substring(10) : '';
      const due: string = clockPart !== '' ? `${today}${clockPart}` : today;
      MemoryStore.editTodo(ctx, it, it.content, due, it.who, it.category);
      n++;
    }
    this.loadDay();
    this.syncReminders();
    log('todo_shift_today', n);
    promptAction.showToast({ message: `已把 ${n} 条改到今天` });
  }

  /** 行里的元信息：完整版给老位置用，紧凑版给逐天卡（日期头已经写了哪天，别再重复一遍）。 */
  private rowMeta(it: TodoItem, compact: boolean): string {
    const cat: string = `${it.category}${it.kind !== '' ? `/${it.kind}` : ''}`;
    if (!compact) {
      return `${it.day} · ${cat}${it.due !== '' ? ` · 到期 ${it.due}` : ''}${it.who !== '' ? ` · ${it.who}` : ''}`;
    }
    const bits: string[] = [];
    if (it.due !== '') {
      bits.push(`到期 ${this.dueShort(it.due)}`);
    }
    bits.push(cat);
    if (it.who !== '') {
      bits.push(it.who);
    }
    return bits.join(' · ');
  }

  /** `2026-12-16 09:00` -> `12-16 09:00`；只有日子就 `12-16`。 */
  private dueShort(due: string): string {
    const s: string = due.trim();
    if (s.length >= 16) {
      return `${s.substring(5, 7)}-${s.substring(8, 10)} ${s.substring(11, 16)}`;
    }
    if (s.length >= 10) {
      return `${s.substring(5, 7)}-${s.substring(8, 10)}`;
    }
    return s;
  }

  private dueDay(it: TodoItem): string {
    return agendaDueDay(it.due);
  }

  /** 未完成的待办：批量选择、计数、agenda 都以它为准。 */
  private visibleTodos(): TodoItem[] {
    return this.todos.filter((it: TodoItem) => !it.done);
  }

  /**
   * agenda 只在 loadDay() 之后算一次，放进状态里；渲染直接读，不在 build 里反复重算。
   * 口径与原版 TodoAgendaRules.build 一致：逾期 → 今天起 7 天逐天 → 下周/本月/按月 → 随时做。
   */
  private refreshAgenda(): void {
    const today: string = MemoryStore.today();
    const ag: Agenda = TodoAgenda.build(this.todos, this.pendingTodos, today);
    const free: TodoItem[] = ag.anytime.slice();
    // 「随时做」按用户拖出来的顺序；没进过顺序表的（新提取的）按落库时间接在后面。
    free.sort((a: TodoItem, b: TodoItem) => this.orderRank(a.id) - this.orderRank(b.id));
    this.agOverdue = ag.overdue;
    this.agDays = ag.days;
    this.agLater = ag.later;
    this.agFree = free;
    this.calMarks = TodoAgenda.marks(this.todos, this.pendingTodos, today);
  }

  /** 顺序表里的位置；不在表里给一个大数，靠 createdAt 排新旧。 */
  private orderRank(id: string): number {
    const i: number = this.orderIds.indexOf(id);
    return i >= 0 ? i : 100000;
  }

  /** 拖动「随时做」的一条：只重排这一组，其它组按到期排，不受影响。 */
  private moveFree(from: number, to: number): void {
    if (from < 0 || from >= this.agFree.length || to < 0 || to >= this.agFree.length || from === to) {
      return;
    }
    const ids: string[] = [];
    for (let i = 0; i < this.agFree.length; i++) {
      ids.push(this.agFree[i].id);
    }
    const moved: string = ids[from];
    ids.splice(from, 1);
    ids.splice(to, 0, moved);
    const ctx = getContext() as common.UIAbilityContext;
    MemoryStore.reorderFree(ctx, ids);
    this.orderIds = ids;
    this.refreshAgenda();
    // 外层分组 key 里带了 listRev，靠这一下把整组重建出来；否则条数没变，
    // ArkUI 按 key 认为子树无变化，内层顺序不会跟着改。
    this.listRev++;
  }

  /** 周条标题：选中那天所在周的月份（原版只写「2026年12月」）。 */
  private weekLabel(): string {
    const s: string = TodoAgenda.weekStart(this.selDay);
    return `${s.substring(0, 4)}年${parseInt(s.substring(5, 7), 10)}月`;
  }

  private weekDays(): string[] {
    const s: string = TodoAgenda.weekStart(this.selDay);
    const out: string[] = [];
    for (let i = 0; i < 7; i++) {
      out.push(TodoAgenda.addDays(s, i));
    }
    return out;
  }

  /** ‹ › 翻周：选中日跟着整周挪，月份面板也跟着对齐。 */
  private weekShift(delta: number): void {
    this.selDay = TodoAgenda.addDays(this.selDay, delta * 7);
    this.calMonth = this.selDay.substring(0, 7);
  }

  /** 日历格上的点：几件（最多 3 个）＋ 空心圈=待确认，颜色分过期。 */
  private markDots(day: string): string {
    const m: CalMark | undefined = this.calMarks.get(day);
    if (m === undefined) {
      return '';
    }
    const n: number = m.count > 3 ? 3 : m.count;
    let s: string = '';
    for (let i = 0; i < n; i++) {
      s += '●';
    }
    if (m.pending) {
      s += '○';
    }
    return s;
  }

  private markColor(day: string): ResourceColor {
    const m: CalMark | undefined = this.calMarks.get(day);
    if (m !== undefined && m.overdue) {
      return AppColors.danger;
    }
    return AppColors.primary;
  }

  /** 点某天：只改「选中」，不过滤列表——原版就是这个语义，列表始终是完整 agenda。 */
  private pickDay(day: string): void {
    this.selDay = day;
    this.calOpen = false;
    this.scrollToDay(day);
  }

  /** 选中日落在 7 天窗里就把它滚到眼前，别让人以为点了没反应。 */
  private scrollToDay(day: string): void {
    let idx: number = -1;
    for (let i = 0; i < this.agDays.length; i++) {
      if (this.agDays[i].date === day) {
        idx = i;
        break;
      }
    }
    if (idx < 0) {
      return;
    }
    const base: number = (this.agOverdue.length > 0 ? 1 : 0) + (this.selDay < MemoryStore.today() ? 1 : 0);
    setTimeout(() => {
      try {
        this.listScroller.scrollToIndex(base + idx);
      } catch (e) {
        // 列表还没挂上（空态），不用滚
      }
    }, 30);
  }

  private calMonthLabel(): string {
    return `${this.calMonth.substring(0, 4)}年${parseInt(this.calMonth.substring(5, 7), 10)}月`;
  }

  private calShift(delta: number): void {
    const y: number = parseInt(this.calMonth.substring(0, 4), 10);
    const m: number = parseInt(this.calMonth.substring(5, 7), 10);
    const d: Date = new Date(y, m - 1 + delta, 1);
    this.calMonth = `${d.getFullYear()}-${pad2(d.getMonth() + 1)}`;
  }

  private calDay(day: number): string {
    return `${this.calMonth}-${pad2(day)}`;
  }

  private calCells(): number[] {
    const y: number = parseInt(this.calMonth.substring(0, 4), 10);
    const m: number = parseInt(this.calMonth.substring(5, 7), 10);
    // 原版周一起头；这里跟着周条走，也让「选中日」在网格里位置稳定。
    const first: number = new Date(y, m - 1, 1).getDay();
    const lead: number = first === 0 ? 6 : first - 1;
    const days: number = new Date(y, m, 0).getDate();
    const cells: number[] = [];
    for (let i = 0; i < lead; i++) {
      cells.push(0);
    }
    for (let d = 1; d <= days; d++) {
      cells.push(d);
    }
    while (cells.length < 42) {
      cells.push(0);
    }
    return cells;
  }

  /** 选中过去某天时，把那一天完成了什么摊出来（原版「回看」）。 */
  private doneOn(day: string): TodoItem[] {
    return this.todos.filter((it: TodoItem) => it.done && it.doneDay === day)
      .sort((a: TodoItem, b: TodoItem) => b.createdAt - a.createdAt);
  }

  /** 一条日程都没排时的空态判断。 */
  private emptyAgenda(): boolean {
    if (this.agOverdue.length > 0 || this.agFree.length > 0 || this.agLater.length > 0) {
      return false;
    }
    for (let i = 0; i < this.agDays.length; i++) {
      if (this.agDays[i].items.length > 0 || this.agDays[i].pending.length > 0) {
        return false;
      }
    }
    return true;
  }

  /** 待办页切换三栏：待确认 N / 未完成 N / 已完成。 */
  private setTodoMode(m: number): void {
    if (this.todoMode === m && this.includeDone === (m === 1)) {
      return;
    }
    this.todoMode = m;
    this.includeDone = m === 1;
    this.selecting = false;
    this.selectedIds = [];
    this.loadDay();
    try {
      this.listScroller.scrollEdge(Edge.Top);
    } catch (e) {
    }
  }

  /** 「全部忽略」两次确认（对齐原版 ignoreArmed）：3 秒内不点第二次自动复位。 */
  private tryIgnoreAllPending(): void {
    if (this.pendingIgnoreArm) {
      if (this.ignoreArmTimer >= 0) {
        clearTimeout(this.ignoreArmTimer);
        this.ignoreArmTimer = -1;
      }
      this.ignoreAllPending();
      return;
    }
    this.pendingIgnoreArm = true;
    if (this.ignoreArmTimer >= 0) {
      clearTimeout(this.ignoreArmTimer);
    }
    this.ignoreArmTimer = setTimeout(() => {
      this.pendingIgnoreArm = false;
      this.ignoreArmTimer = -1;
    }, 3000);
    promptAction.showToast({ message: '再点一次就全部忽略（提取项本身不会删）' });
  }

  /** 对齐原版 ReminderSheet：打开时回读当前约定提醒设置。 */
  private openReminderSheet(): void {
    this.reminderEvening = AppFlags.todoEveningBefore;
    this.reminderHour = AppFlags.todoEveningHour;
    this.reminderLead = AppFlags.todoLeadMin;
    this.reminderOpen = true;
  }

  private syncAfterReminderChange(): void {
    const ctx = getContext() as common.UIAbilityContext;
    Reminders.sync(ctx).catch((e: Error) => {
      log('todo_reminder_sync_err', e.message);
    });
  }

  private setReminderEvening(on: boolean): void {
    const ctx = getContext() as common.UIAbilityContext;
    this.reminderEvening = on;
    Settings.saveTodoEvening(ctx, on);
    this.syncAfterReminderChange();
  }

  private setReminderHour(h: number): void {
    const ctx = getContext() as common.UIAbilityContext;
    this.reminderHour = h;
    Settings.saveTodoEveningHour(ctx, h);
    this.syncAfterReminderChange();
  }

  private setReminderLead(min: number): void {
    const ctx = getContext() as common.UIAbilityContext;
    this.reminderLead = min;
    Settings.saveTodoLead(ctx, min);
    this.syncAfterReminderChange();
  }

  /** 多选后「加入日历」：选中条目里有日期的排进手机日历（已排过跳过）。 */
  private async addSelectedToCalendar(): Promise<void> {
    if (this.selectedIds.length === 0) {
      promptAction.showToast({ message: '先勾选要排进日历的待办' });
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const all: TodoItem[] = this.visibleTodos();
    let ok: number = 0;
    let skip: number = 0;
    for (let i = 0; i < all.length; i++) {
      const it: TodoItem = all[i];
      if (this.selectedIds.indexOf(it.id) < 0) {
        continue;
      }
      if (it.due.trim() === '') {
        skip++;
        continue;
      }
      if (PhoneCalendar.eventOf(ctx, it.id) !== 0) {
        skip++;
        continue;
      }
      const id: number = await PhoneCalendar.add(ctx, it.id, it.content, it.due, it.who);
      if (id !== 0) {
        ok++;
      } else {
        skip++;
      }
    }
    log('todo_calendar_selected', `${ok}:${skip}`);
    promptAction.showToast({
      message: ok > 0 ? `已排进日历 ${ok} 条${skip > 0 ? `，${skip} 条跳过（没日期或已排过）` : ''}` :
        '选中的条目没有可排进日历的（要有日期，且没排过）'
    });
  }

  /** 已完成栏：最近 doneWindow 天完成的，按完成日期分组。 */
  private doneWindowTodos(): TodoItem[] {
    const cutoff: string = dateAdd(MemoryStore.today(), -(this.doneWindow - 1));
    const pick: TodoItem[] = this.todos.filter((it: TodoItem) =>
      it.done && it.doneDay !== '' && it.doneDay >= cutoff);
    pick.sort((a: TodoItem, b: TodoItem) => {
      const ka: string = a.doneDay !== '' ? a.doneDay : '0000-00-00';
      const kb: string = b.doneDay !== '' ? b.doneDay : '0000-00-00';
      if (kb !== ka) {
        return kb.localeCompare(ka);
      }
      return b.createdAt - a.createdAt;
    });
    return pick;
  }

  private doneGroups(): DoneGroup[] {
    const items: TodoItem[] = this.doneWindowTodos();
    const out: DoneGroup[] = [];
    for (let i = 0; i < items.length; i++) {
      const it: TodoItem = items[i];
      if (out.length === 0 || out[out.length - 1].day !== it.doneDay) {
        out.push({ day: it.doneDay, items: [it] });
      } else {
        out[out.length - 1].items.push(it);
      }
    }
    return out;
  }

  /** 已完成栏每天标题：今天/昨天大字，其余月日；副标题：日期 周几。 */
  private doneDayTitle(day: string): string {
    if (day === MemoryStore.today()) {
      return '今天';
    }
    if (day === dateAdd(MemoryStore.today(), -1)) {
      return '昨天';
    }
    return agendaMd(day);
  }

  private addForDay(day: string): void {
    this.todoMode = 0;
    this.openTypeSheet(day);
  }

  /** 把这一周（或选中那周）有日子的待办排进手机日历，已排过的跳过（原版「排进日历」）。 */
  private async pushWeekToCalendar(): Promise<void> {
    const ctx = getContext() as common.UIAbilityContext;
    const start: string = TodoAgenda.weekStart(this.selDay);
    const end: string = TodoAgenda.addDays(start, 7);
    let ok: number = 0;
    let skip: number = 0;
    const all: TodoItem[] = this.visibleTodos();
    for (let i = 0; i < all.length; i++) {
      const d: string = this.dueDay(all[i]);
      if (d === '' || d < start || d >= end) {
        continue;
      }
      if (PhoneCalendar.eventOf(ctx, all[i].id) !== 0) {
        skip++;
        continue;
      }
      const id: number = await PhoneCalendar.add(ctx, all[i].id, all[i].content, all[i].due, all[i].who);
      if (id !== 0) {
        ok++;
      }
    }
    log('todo_calendar_week', `${start}:${ok}:${skip}`);
    promptAction.showToast({
      message: ok > 0 ? `已排进日历 ${ok} 条${skip > 0 ? `，${skip} 条之前排过` : ''}` :
        (skip > 0 ? `这周的 ${skip} 条都已经排过了` : '这周没有定了日子的待办')
    });
  }

@Builder
  todoHeader() {
    Row({ space: 8 }) {
      Text('待办').fontSize(32).fontWeight(FontWeight.Bold).fontColor(AppColors.text)
        .padding({ left: 4, right: 4, top: 8, bottom: 8 }).layoutWeight(1)
      this.searchCircle()
    }.width('100%').alignItems(VerticalAlign.Center)
  }

  /** 多选时替换页头（原版 SelectionHeader）：已选 N；加入日历 / 合并 / 删除 / 取消。 */
  @Builder
  todoSelectionHeader() {
    Row({ space: 6 }) {
      Text(`已选 ${this.selectedIds.length} 条`).fontSize(17).fontWeight(FontWeight.Bold).fontColor(AppColors.text)
        .layoutWeight(1)
      Text('加入日历').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
        .padding({ left: 9, right: 9, top: 7, bottom: 7 })
        .backgroundColor(AppColors.primarySoft).borderRadius(14)
        .onClick(() => {
          this.addSelectedToCalendar();
        })
      Text(this.selectedIds.length >= 2 ? `合并 ${this.selectedIds.length}` : '合并')
        .fontSize(12).fontWeight(FontWeight.Medium)
        .fontColor(this.selectedIds.length >= 2 ? AppColors.violet : AppColors.faint)
        .padding({ left: 9, right: 9, top: 7, bottom: 7 })
        .backgroundColor(this.selectedIds.length >= 2 ? AppColors.violetSoft : AppColors.cardSoft).borderRadius(14)
        .onClick(() => {
          this.confirmBatchMerge();
        })
      Text(this.selectedIds.length > 0 ? `删除 ${this.selectedIds.length}` : '删除')
        .fontSize(12).fontWeight(FontWeight.Medium)
        .fontColor(this.selectedIds.length > 0 ? AppColors.danger : AppColors.faint)
        .padding({ left: 9, right: 9, top: 7, bottom: 7 })
        .backgroundColor(this.selectedIds.length > 0 ? AppColors.dangerSoft : AppColors.cardSoft).borderRadius(14)
        .onClick(() => {
          this.confirmBatchDelete();
        })
      Text('取消').fontSize(12).fontColor(AppColors.sub)
        .padding({ left: 9, right: 9, top: 7, bottom: 7 })
        .backgroundColor(AppColors.cardSoft).borderRadius(14)
        .onClick(() => {
          this.cancelSelect();
        })
    }.width('100%').padding({ top: 10, bottom: 10 }).alignItems(VerticalAlign.Center)
  }

  /** 原版三栏胶囊：待确认 / 进行中 / 已完成（有数量才带数字）。 */
  @Builder
  todoTabs() {
    Row({ space: 8 }) {
      Text(this.pendingTodos.length > 0 ? `待确认 ${this.pendingTodos.length}` : '待确认')
        .fontSize(14).fontWeight(FontWeight.Medium)
        .fontColor(this.todoMode === 2 ? AppColors.onSelected : AppColors.sub)
        .backgroundColor(this.todoMode === 2 ? AppColors.selected : AppColors.card)
        .textAlign(TextAlign.Center).height(36).layoutWeight(1).borderRadius(18)
        .animation(AppMotion.colorParam())
        .clickEffect(AppMotion.press())
        .onClick(() => {
          this.setTodoMode(2);
        })
      Text(this.visibleTodos().length > 0 ? `进行中 ${this.visibleTodos().length}` : '进行中')
        .fontSize(14).fontWeight(FontWeight.Medium)
        .fontColor(this.todoMode === 0 ? AppColors.onSelected : AppColors.sub)
        .backgroundColor(this.todoMode === 0 ? AppColors.selected : AppColors.card)
        .textAlign(TextAlign.Center).height(36).layoutWeight(1).borderRadius(18)
        .animation(AppMotion.colorParam())
        .clickEffect(AppMotion.press())
        .onClick(() => {
          this.setTodoMode(0);
        })
      Text('已完成').fontSize(14).fontWeight(FontWeight.Medium)
        .fontColor(this.todoMode === 1 ? AppColors.onSelected : AppColors.sub)
        .backgroundColor(this.todoMode === 1 ? AppColors.selected : AppColors.card)
        .textAlign(TextAlign.Center).height(36).layoutWeight(1).borderRadius(18)
        .animation(AppMotion.colorParam())
        .clickEffect(AppMotion.press())
        .onClick(() => {
          this.setTodoMode(1);
        })
    }.width('100%').padding({ top: 4, bottom: 14 })
  }

  /** 待确认栏：全部接受 N 条 / 全部忽略（两次确认）+ 最近按天分组 + 更早折叠（对齐原版 TodoScreen）。 */
  @Builder
  pendingPane() {
    if (this.pendingTodos.length === 0) {
      Column() {
        EmptyState({ title: '没有待确认的待办', hint: '整理出的新待办会先落到这里，接受后才进未完成列表。' })
      }.layoutWeight(1).width('100%')
    } else {
      Scroll() {
        Column({ space: 0 }) {
          if (this.pendingTodos.length > 1) {
            Row({ space: 8 }) {
              Text(`全部接受 ${this.pendingTodos.length} 条`).fontSize(13).fontWeight(FontWeight.Medium)
                .fontColor(AppColors.onAccent)
                .padding({ left: 16, right: 16, top: 8, bottom: 8 })
                .backgroundColor(AppColors.primary).borderRadius(17)
                .onClick(() => {
                  this.acceptAllPending();
                })
              Text(this.pendingIgnoreArm ? '再点一次全部忽略' : '全部忽略').fontSize(13).fontWeight(FontWeight.Medium)
                .fontColor(this.pendingIgnoreArm ? AppColors.onAccent : AppColors.sub)
                .padding({ left: 16, right: 16, top: 8, bottom: 8 })
                .backgroundColor(this.pendingIgnoreArm ? AppColors.danger : AppColors.card).borderRadius(17)
                .onClick(() => {
                  this.tryIgnoreAllPending();
                })
            }.width('100%').alignItems(VerticalAlign.Center).padding({ bottom: 14 })
          }
          ForEach(this.pendingDayGroups(true), (g: PendingDayGroup) => {
            this.pendingGroupBlock(g)
          }, (g: PendingDayGroup) => `pgr_${g.day}|${todoFp(g.items)}`)
          if (this.pendingSplit(false).length > 0) {
            Row({ space: 8 }) {
              Text(`更早没确认的 · ${this.pendingSplit(false).length} 条`).fontSize(13)
                .fontWeight(FontWeight.Medium).fontColor(AppColors.sub).layoutWeight(1)
              Text(this.pendingOlderOpen ? '收起 ⌃' : '展开 ⌄').fontSize(12).fontWeight(FontWeight.Medium)
                .fontColor(AppColors.primary)
            }.width('100%').padding({ left: 4, right: 4, top: 4, bottom: 12 })
              .onClick(() => {
                this.pendingOlderOpen = !this.pendingOlderOpen;
              })
            if (this.pendingOlderOpen) {
              ForEach(this.pendingDayGroups(false), (g: PendingDayGroup) => {
                this.pendingGroupBlock(g)
              }, (g: PendingDayGroup) => `pgo_${g.day}|${todoFp(g.items)}`)
            }
          }
          Row().height(24 + this.bottomPad)
        }.width('100%').alignItems(HorizontalAlign.Start)
      }
      .layoutWeight(1).width('100%').align(Alignment.Top).scrollBar(BarState.Off)
    }
  }

  /** 未完成栏：按日子看 + 周条 + 逾期/逐天/以后/随时做（已完成独立成栏，不再挂在底部）。 */
  @Builder
  unfinishedPane() {
    Column({ space: 8 }) {
      Row({ space: 8 }) {
        Text('按日子看').fontSize(14).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
          .padding({ left: 4 }).layoutWeight(1)
        if (!this.selecting) {
          Text('排进日历').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
            .padding({ left: 12, right: 12, top: 7, bottom: 7 })
            .backgroundColor(AppColors.primarySoft).borderRadius(14)
            .onClick(() => {
              this.pushWeekToCalendar();
            })
          Text('提醒').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
            .padding({ left: 12, right: 12, top: 7, bottom: 7 })
            .backgroundColor(AppColors.primarySoft).borderRadius(14)
            .onClick(() => {
              this.openReminderSheet();
            })
        } else {
          Text('全选').fontSize(12).fontColor(AppColors.sub)
            .padding({ left: 12, right: 12, top: 7, bottom: 7 })
            .backgroundColor(AppColors.card).borderRadius(14)
            .onClick(() => {
              this.toggleSelectAll();
            })
        }
      }.width('100%').alignItems(VerticalAlign.Center)
      this.weekStrip()
      if (this.emptyAgenda()) {
        Column() {
          EmptyState({
            title: this.todos.length === 0 ? '没有待办' : '这一周还没有安排',
            hint: this.todos.length === 0 ? '整理后会自动提取；也可以点右下角「＋」新增。' : '点某一天的「＋ 加一条」，直接安排在那天。'
          })
        }.layoutWeight(1).width('100%')
      } else {
        List({ space: 0, scroller: this.listScroller }) {
          if (this.selDay < MemoryStore.today()) {
            ListItem() {
              this.pastDayCard()
            }
          }
          if (this.agOverdue.length > 0) {
            this.overdueBlock()
          }
          ForEach(this.agDays, (d: AgendaDay) => {
            this.agendaDayBlock(d)
          }, (d: AgendaDay) => `day_${d.date}|${todoFp(d.items)}#${todoFp(d.pending)}`)
          ForEach(this.agLater, (g: AgendaLater) => {
            this.laterBlock(g)
          }, (g: AgendaLater) => `later_${g.key}|${todoFp(g.items)}#${todoFp(g.pending)}`)
          if (this.agFree.length > 0) {
            ListItem() {
              Row({ space: 6 }) {
                Text('随时做 · 没定日子').fontSize(11).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
                Text(`${this.agFree.length}`).fontSize(10).fontColor(AppColors.faint)
                if (this.agFree.length > 1) {
                  Text('长按拖动排序').fontSize(9).fontColor(AppColors.faint)
                }
                Blank()
              }.width('100%').padding({ top: 10, bottom: 2, left: 2 })
            }
          }
          ForEach(this.agFree, (it: TodoItem, index: number) => {
            this.todoSwipeItem(it, index === 0, index === this.agFree.length - 1)
          }, (it: TodoItem) => `free_${it.id}|${it.done ? 1 : 0}|${it.due}|${it.content}`)
            .onMove((from: number, to: number) => {
              this.moveFree(from, to);
            })
          ListItem() {
            Row().height(24 + this.bottomPad)
          }
        }
        .layoutWeight(1)
        .width('100%')
        .scrollBar(BarState.Off)
      }
    }.layoutWeight(1).width('100%')
  }

  /** 已完成栏：按完成日期分组的卡片 + 底部「查看更早」（每次 +30 天）。 */
  @Builder
  doneGroupBlock(g: DoneGroup) {
    ListItem() {
      Row({ space: 8 }) {
        Text(this.doneDayTitle(g.day)).fontSize(19).fontWeight(FontWeight.Bold)
          .fontColor(g.day === MemoryStore.today() ? AppColors.primary : AppColors.text)
        Text(`${agendaMd(g.day)} ${agendaWeekday(g.day)} · ${g.items.length} 件`).fontSize(12)
          .fontColor(AppColors.sub).layoutWeight(1)
      }.width('100%').padding({ left: 4, right: 4, top: 12, bottom: 8 })
    }
    ForEach(g.items, (it: TodoItem, idx: number) => {
      this.todoSwipeItem(it, idx === 0, idx === g.items.length - 1)
    }, (it: TodoItem) => `dg_${g.day}_${it.id}|${it.done ? 1 : 0}|${it.due}|${it.content}`)
  }

  @Builder
  donePane() {
    Column({ space: 0 }) {
      if (this.doneWindowTodos().length === 0) {
        Column() {
          EmptyState({ title: '最近还没有完成的待办', hint: '勾选完成或左滑待办后，会按完成日期归到这里。' })
        }.layoutWeight(1).width('100%')
        Row() {
          Text('查看更早').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
            .padding({ left: 20, right: 20, top: 9, bottom: 9 })
            .backgroundColor(AppColors.primarySoft).borderRadius(19)
            .onClick(() => {
              this.doneWindow += 30;
            })
        }.width('100%').justifyContent(FlexAlign.Center).padding({ top: 8, bottom: 24 + this.bottomPad })
      } else {
        List({ space: 0, scroller: this.listScroller }) {
          ListItem() {
            Row({ space: 6 }) {
              Text(`最近 ${this.doneWindow} 天完成 ${this.doneWindowTodos().length} 件`)
                .fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
              Blank()
            }.width('100%').padding({ left: 4, right: 4, top: 2, bottom: 2 })
          }
          ForEach(this.doneGroups(), (g: DoneGroup) => {
            this.doneGroupBlock(g)
          }, (g: DoneGroup) => `dgrp_${g.day}|${todoFp(g.items)}`)
          ListItem() {
            Row() {
              Text('查看更早').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
                .padding({ left: 20, right: 20, top: 9, bottom: 9 })
                .backgroundColor(AppColors.primarySoft).borderRadius(19)
                .onClick(() => {
                  this.doneWindow += 30;
                })
            }.width('100%').justifyContent(FlexAlign.Center).padding({ top: 14, bottom: 14 })
          }
          ListItem() {
            Row().height(24 + this.bottomPad)
          }
        }
        .layoutWeight(1)
        .width('100%')
        .scrollBar(BarState.Off)
      }
    }.layoutWeight(1).width('100%')
  }

  /** 关闭右下角新增面板（不改任何数据）；正在拆卡的旧结果随编号作废。 */
  private closeAddPanel(): void {
    this.draftSeq++;
    this.adding = false;
    this.quickMsg = '';
    this.resetAddDraft();
  }

  /** 加号按住时的状态卡：正在听 / 正在识别 / 正在生成待办。 */
  @Builder
  addVoiceStatus() {
    Column({ space: 2 }) {
      Text(this.quickStage === 1
        ? (this.quickCancelArmed ? '松开取消' : '正在听，松开生成待办')
        : (this.quickStage === 2 ? '正在识别…' : '正在生成待办…'))
        .fontSize(13).fontWeight(FontWeight.Medium)
        .fontColor(this.quickCancelArmed ? AppColors.danger : AppColors.text)
      if (this.quickStage === 1) {
        Text(this.quickCancelArmed ? '已上滑，松开就取消' : '上滑取消')
          .fontSize(11).fontColor(this.quickCancelArmed ? AppColors.danger : AppColors.faint)
      }
    }
    .padding({ left: 14, right: 14, top: 9, bottom: 9 })
    .backgroundColor(AppColors.card).borderRadius(16)
    .shadow({ radius: 12, color: '#30000000', offsetX: 0, offsetY: 3 })
    .alignItems(HorizontalAlign.Center)
  }

  /** 点按加号：自然语言输入页（对齐原版 TypeSheet）。 */
  @Builder
  addTypeSheet() {
    Row({ space: 8 }) {
      Text('添加待办').fontSize(18).fontWeight(FontWeight.Bold).fontColor(AppColors.text).layoutWeight(1)
      Text('取消').fontSize(13).fontColor(AppColors.sub)
        .padding({ left: 10, right: 4, top: 4, bottom: 4 })
        .onClick(() => {
          if (!this.draftWorking) {
            this.closeOverlayAnimated('add');
          }
        })
    }.width('100%').alignItems(VerticalAlign.Center)
    Text('像平时说话一样写，几件事写在一起也行。').fontSize(13).fontColor(AppColors.sub).width('100%')
    TextArea({ text: this.newContent, placeholder: '例如：明天下午三点给张总回电话，周五前把报销单交了' })
      .fontSize(15).fontColor(AppColors.text).placeholderColor(AppColors.faint)
      .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line })
      .borderRadius(14).height(118).width('100%').maxLength(500)
      .onChange((v: string) => {
        this.newContent = v;
      })
    Row({ space: 8 }) {
      Text(`${this.newContent.trim().length}/500`).fontSize(10).fontColor(AppColors.faint).layoutWeight(1)
      Text(this.draftWorking ? '正在生成…' : '生成待办卡').fontSize(14).fontWeight(FontWeight.Medium)
        .fontColor(this.newContent.trim() !== '' && !this.draftWorking ? AppColors.onAccent : AppColors.faint)
        .textAlign(TextAlign.Center).height(42).width(150)
        .backgroundColor(this.newContent.trim() !== '' && !this.draftWorking ? AppColors.primary : AppColors.card)
        .borderRadius(21)
        .onClick(() => {
          this.submitTypeDraft();
        })
    }.width('100%').alignItems(VerticalAlign.Center).padding({ top: 4 })
  }

  /** 确认页里的一个类型胶囊。 */
  @Builder
  draftTypeChip(i: number, label: string, category: string) {
    Text(label).fontSize(11)
      .fontWeight(this.draftTypeOn(i, label, category) ? FontWeight.Medium : FontWeight.Normal)
      .fontColor(this.draftTypeOn(i, label, category) ? AppColors.primary : AppColors.sub)
      .backgroundColor(this.draftTypeOn(i, label, category) ? AppColors.primarySoft : AppColors.cardSoft)
      .padding({ left: 10, right: 10, top: 5, bottom: 5 }).borderRadius(12)
      .onClick(() => {
        this.draftSetType(i, label, category);
      })
  }

  /** 确认页单卡内联时间编辑（默认不展开，不要求用户先选时间）。 */
  @Builder
  draftDuePicker(i: number) {
    Column({ space: 4 }) {
      Row({ space: 6 }) {
        ForEach([-1, 0, 1, 2], (k: number) => {
          Text(this.draftQuickLabel(k)).fontSize(11).fontColor(AppColors.sub).backgroundColor(AppColors.card)
            .padding({ left: 10, right: 10, top: 4, bottom: 4 }).borderRadius(10)
            .onClick(() => {
              this.draftPickQuick(i, k);
            })
        }, (k: number) => `dq_${i}_${k}`)
        Blank()
      }.width('100%')
      DatePicker({ start: new Date(2020, 0, 1), end: new Date(2035, 11, 31), selected: this.pickDate })
        .height(132).width('100%')
        .onChange((v: DatePickerResult) => {
          const y: number = v.year !== undefined ? v.year as number : this.pickDate.getFullYear();
          const mo: number = v.month !== undefined ? v.month as number : this.pickDate.getMonth();
          const da: number = v.day !== undefined ? v.day as number : this.pickDate.getDate();
          this.pickDate = new Date(y, mo, da);
        })
      Row({ space: 8 }) {
        Text('全天').fontSize(11).fontWeight(FontWeight.Medium)
          .fontColor(!this.pickWithTime ? AppColors.primary : AppColors.sub)
          .padding({ left: 10, right: 10, top: 4, bottom: 4 }).borderRadius(10)
          .backgroundColor(!this.pickWithTime ? AppColors.primarySoft : AppColors.card)
          .onClick(() => {
            this.pickWithTime = false;
          })
        Text(this.pickWithTime ? `时刻 ${two(this.pickHour)}:${two(this.pickMin)}` : '加具体时刻')
          .fontSize(11).fontColor(this.pickWithTime ? AppColors.primary : AppColors.sub)
          .padding({ left: 10, right: 10, top: 4, bottom: 4 }).borderRadius(10)
          .backgroundColor(this.pickWithTime ? AppColors.primarySoft : AppColors.card)
          .onClick(() => {
            this.pickWithTime = true;
          })
        Blank()
      }.width('100%')
      if (this.pickWithTime) {
        TimePicker({ selected: new Date(2000, 0, 1, this.pickHour, this.pickMin) })
          .height(96).width('100%')
          .onChange((v: TimePickerResult) => {
            this.pickHour = v.hour;
            this.pickMin = v.minute;
          })
      }
      Row({ space: 6 }) {
        Text(`将写入 ${this.pickDueText(this.pickWithTime)}`).fontSize(10).fontColor(AppColors.faint).layoutWeight(1)
        Button('确定').height(28).fontSize(11).padding({ left: 12, right: 12 })
          .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(14)
          .onClick(() => {
            this.draftSetDue(i, this.pickDueText(this.pickWithTime));
            this.draftPick = -1;
          })
      }.width('100%')
    }
    .padding(8).width('100%').borderRadius(12)
    .backgroundColor(AppColors.bg).border({ width: 1, color: AppColors.line })
    .alignItems(HorizontalAlign.Start)
  }

  /** 确认页的一张待办卡：内容可改、多卡可删、强提醒/类型/时间对齐原版 DraftSheet。 */
  @Builder
  draftCardBlock(i: number) {
    Column({ space: 10 }) {
      Row({ space: 6 }) {
        Text(this.draftContents.length > 1 ? `第 ${i + 1} 条` : '内容')
          .fontSize(12).fontColor(AppColors.sub).layoutWeight(1)
        if (this.draftContents.length > 1) {
          Text('删掉').fontSize(12).fontColor(AppColors.danger)
            .padding({ left: 8, right: 8, top: 4, bottom: 4 })
            .onClick(() => {
              this.removeDraft(i);
            })
        }
      }.width('100%').alignItems(VerticalAlign.Center)
      TextArea({ text: this.draftContents[i] !== undefined ? this.draftContents[i] : '', placeholder: '要做的事' })
        .fontSize(15).fontColor(AppColors.text).placeholderColor(AppColors.faint)
        .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line })
        .borderRadius(12).height(64).width('100%')
        .onChange((v: string) => {
          this.draftSetContent(i, v);
        })
      Row({ space: 8 }) {
        Column({ space: 1 }) {
          Text('强提醒').fontSize(13).fontColor(AppColors.text)
          Text('到点响铃震动，需要具体到几点').fontSize(10).fontColor(AppColors.faint)
        }.layoutWeight(1).alignItems(HorizontalAlign.Start)
        Toggle({ type: ToggleType.Switch, isOn: i < this.draftStrongs.length && this.draftStrongs[i] })
          .selectedColor(AppColors.primary).width(50).height(30)
          .onChange((on: boolean) => {
            this.draftToggleStrong(i, on);
          })
      }.width('100%').alignItems(VerticalAlign.Center)
      Row({ space: 6 }) {
        ForEach(['我要做', '我答应别人', '别人答应我'], (l: string) => {
          this.draftTypeChip(i, l, '待办')
        }, (l: string) => `dt1_${i}_${l}`)
      }.width('100%')
      Row({ space: 6 }) {
        ForEach(['约定', '备忘'], (l: string) => {
          this.draftTypeChip(i, l, l)
        }, (l: string) => `dt2_${i}_${l}`)
      }.width('100%')
      Row({ space: 8 }) {
        Text(`📅 ${this.draftDueLabel(i)}`).fontSize(12)
          .fontColor(this.draftPick === i ? AppColors.primary : AppColors.sub)
          .backgroundColor(this.draftPick === i ? AppColors.primarySoft : AppColors.cardSoft)
          .padding({ left: 10, right: 10, top: 6, bottom: 6 }).borderRadius(12)
          .onClick(() => {
            this.openDraftPicker(i);
          })
        if (i < this.draftWhos.length && this.draftWhos[i] !== '') {
          Text(`👤 ${this.draftWhos[i]}`).fontSize(12).fontColor(AppColors.sub)
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis }).layoutWeight(1)
        } else {
          Blank()
        }
      }.width('100%').alignItems(VerticalAlign.Center)
      if (this.draftPick === i) {
        this.draftDuePicker(i)
      }
    }
    .width('100%').padding(14).backgroundColor(AppColors.card).borderRadius(18)
    .alignItems(HorizontalAlign.Start)
  }

  /** 确认待办卡页（对齐原版 DraftSheet）：内容/类型/时间/强提醒可改，确认后直接进进行中。 */
  @Builder
  addDraftSheet() {
    Row({ space: 8 }) {
      Text(this.draftContents.length > 1 ? `生成了 ${this.draftContents.length} 条待办` : '确认待办')
        .fontSize(18).fontWeight(FontWeight.Bold).fontColor(AppColors.text).layoutWeight(1)
      Text('取消').fontSize(13).fontColor(AppColors.sub)
        .padding({ left: 10, right: 4, top: 4, bottom: 4 })
        .onClick(() => {
          this.closeOverlayAnimated('add');
        })
    }.width('100%').alignItems(VerticalAlign.Center)
    Text(this.draftParsed ? '改好后点添加，直接放进“进行中”。' : '没能自动识别，已按原话生成，改好后点添加。')
      .fontSize(13).fontColor(AppColors.sub).width('100%')
    Text(`“${this.draftSource}”`).fontSize(12).fontColor(AppColors.faint).width('100%')
      .maxLines(3).textOverflow({ overflow: TextOverflow.Ellipsis })
    Scroll() {
      Column({ space: 10 }) {
        ForEach(this.draftContents, (c: string, i: number) => {
          this.draftCardBlock(i)
        }, (c: string, i: number) => `draft_${i}_${this.draftContents.length}`)
        if (this.draftContents.length === 1 && this.draftDues.length > 0 && this.draftDues[0] !== '') {
          Row({ space: 8 }) {
            Text('📅 同时加到手机日历').fontSize(13)
              .fontColor(this.draftToCalendar ? AppColors.primary : AppColors.sub).layoutWeight(1)
            Toggle({ type: ToggleType.Switch, isOn: this.draftToCalendar })
              .selectedColor(AppColors.primary).width(50).height(30)
              .onChange((on: boolean) => {
                this.draftToCalendar = on;
              })
          }.width('100%').alignItems(VerticalAlign.Center).padding({ left: 4, right: 4 })
        }
        Row({ space: 10 }) {
          Text('取消').fontSize(14).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
            .textAlign(TextAlign.Center).height(42).layoutWeight(1)
            .backgroundColor(AppColors.card).borderRadius(21)
            .onClick(() => {
              this.closeOverlayAnimated('add');
            })
          Text(this.draftContents.length > 1 ? `添加 ${this.draftContents.length} 条` : '添加')
            .fontSize(14).fontWeight(FontWeight.Medium)
            .fontColor(this.draftValid() ? AppColors.onAccent : AppColors.faint)
            .textAlign(TextAlign.Center).height(42).layoutWeight(1)
            .backgroundColor(this.draftValid() ? AppColors.primary : AppColors.card).borderRadius(21)
            .onClick(() => {
              this.confirmDrafts();
            })
        }.width('100%').padding({ top: 4 })
      }.width('100%').alignItems(HorizontalAlign.Start)
    }.constraintSize({ maxHeight: 560 }).width('100%').scrollBar(BarState.Off).align(Alignment.Top)
  }

  /** 右下角「＋」展开的新增面板（对齐原版 AddTodoHost：点按打字、按住说话、自然语言拆成待办卡）。 */
  @Builder
  addTodoOverlay() {
    Stack({ alignContent: Alignment.Bottom }) {
      Column()
        .width('100%').height('100%').backgroundColor('#99000000')
        .opacity(this.overlayA)
        .onClick(() => {
          if (!this.draftWorking) {
            this.closeOverlayAnimated('add');
          }
        })
      Column({ space: 10 }) {
        if (this.addStep === 'review') {
          this.addDraftSheet()
        } else {
          this.addTypeSheet()
        }
      }
      .width('100%').padding({ left: 18, right: 18, top: 16, bottom: 34 })
      .backgroundColor(AppColors.bg)
      .borderRadius({ topLeft: 24, topRight: 24 })
      .translate({ y: this.overlayY })
      .onClick(() => {
      })
    }.width('100%').height('100%')
  }

  @Builder
  todoTab() {
    Stack({ alignContent: Alignment.BottomEnd }) {
      Column({ space: 0 }) {
        if (this.selecting) {
          this.todoSelectionHeader()
        } else {
          this.todoHeader()
        }
        this.todoTabs()
        if (this.todoMode === 2) {
          this.pendingPane()
        } else if (this.todoMode === 0) {
          this.unfinishedPane()
        } else {
          this.donePane()
        }
      }.width('100%').height('100%').alignItems(HorizontalAlign.Start)

      if (!this.adding && (this.quickStage !== 0 || this.draftWorking)) {
        Column() {
          this.addVoiceStatus()
        }.margin({ right: 14, bottom: this.bottomPad + 92 })
      }

      if (!this.adding) {
        Stack({ alignContent: Alignment.Center }) {
          Text(this.quickStage === 1 ? '●' : '＋').fontSize(28).fontColor(AppColors.onAccent)
        }
        .width(60).height(60).borderRadius(30)
        .backgroundColor(this.quickStage === 1 ? AppColors.danger : AppColors.primary)
        .shadow({ radius: 12, color: '#40000000', offsetX: 0, offsetY: 4 })
        .margin({ right: 4, bottom: this.bottomPad + 20 })
        .onTouch((e: TouchEvent) => {
          this.onAddFabTouch(e);
        })
      }

      if (this.adding) {
        this.addTodoOverlay()
      }
    }.layoutWeight(1).width('100%')
  }
  /** 一条待办都没有的日子：一行，别画空卡；右边「＋ 加一条」直接把日期填好（对齐原版 EmptyDayRow，无底色）。 */
  @Builder
  emptyDayRow(day: string) {
    Row({ space: 6 }) {
      Text(TodoAgenda.dayTitle(day, MemoryStore.today()).length > 2 ?
        agendaMd(day) : TodoAgenda.dayTitle(day, MemoryStore.today()))
        .fontSize(13).fontWeight(FontWeight.Medium)
        .fontColor(day === MemoryStore.today() ? AppColors.primary : AppColors.sub)
      Text(`${agendaWeekday(day)} · 没有安排`).fontSize(13).fontColor(AppColors.faint).layoutWeight(1)
      Text('＋ 加一条').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
        .padding({ left: 10, right: 10, top: 6, bottom: 6 })
        .onClick(() => {
          this.addForDay(day);
        })
    }.width('100%').padding({ left: 4, right: 0, bottom: 6 })
  }

  /** 日期标题：大字「今天 / 明天 / 19」＋ 小字「12月15日 周一 · 3 件」（对齐原版 AgendaDayHeader）。 */
  @Builder
  agendaDayHeader(day: string, n: number) {
    Row({ space: 8 }) {
      Text(TodoAgenda.dayTitle(day, MemoryStore.today()))
        .fontSize(20).fontWeight(FontWeight.Bold)
        .fontColor(day === MemoryStore.today() ? AppColors.primary : AppColors.text)
      Text(`${TodoAgenda.dayCaption(day, MemoryStore.today())}${n > 0 ? ` · ${n} 件` : ''}`)
        .fontSize(13).fontColor(AppColors.sub).layoutWeight(1).padding({ bottom: 2 })
    }.width('100%').padding({ left: 4, right: 4, top: 6, bottom: 8 })
      .alignItems(VerticalAlign.Bottom)
  }

  @Builder
  agendaDayBlock(d: AgendaDay) {
    if (d.items.length === 0 && d.pending.length === 0) {
      ListItem() {
        this.emptyDayRow(d.date)
      }
      ListItem() {
        Row().height(4)
      }
    } else {
      ListItem() {
        this.agendaDayHeader(d.date, d.items.length + d.pending.length)
      }
      ForEach(d.items, (it: TodoItem, index: number) => {
        this.todoSwipeItem(it, index === 0, index === d.items.length - 1)
      }, (it: TodoItem) => `di_${it.id}|${it.done ? 1 : 0}|${it.due}|${it.content}`)
      ForEach(d.pending, (it: TodoItem) => {
        ListItem() {
          this.pendingRow(it)
        }
      }, (it: TodoItem) => `dp_${it.id}|${it.due}|${it.content}`)
      ListItem() {
        Row().height(14)
      }
    }
  }
  /** 已过期：一张浅红小卡，左边红点；先给预览，点开才列全部，右边「全部改到今天」（对齐原版 OverdueCard）。 */
  @Builder
  overdueBlock() {
    ListItem() {
      Column() {
        Row({ space: 0 }) {
          Row() {
            Row().width(8).height(8).borderRadius(4).backgroundColor(AppColors.danger)
              .margin({ right: 10 })
            Column({ space: 2 }) {
              Text(this.overdueOpen ? `已过期 ${this.agOverdue.length} 件` : `已过期 ${this.agOverdue.length} 件 ›`)
                .fontSize(16).fontWeight(FontWeight.Bold).fontColor(AppColors.danger)
              if (!this.overdueOpen) {
                Text(this.agOverdue.slice(0, 3).map((it: TodoItem) => it.content).join(' · '))
                  .fontSize(12).fontColor(AppColors.sub).maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
                  .width('100%')
              }
            }.layoutWeight(1).alignItems(HorizontalAlign.Start)
          }.layoutWeight(1).alignItems(VerticalAlign.Center)
            .onClick(() => {
              this.overdueOpen = !this.overdueOpen;
            })
          Text('全部改到今天').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.danger)
            .padding({ left: 14, right: 14, top: 8, bottom: 8 })
            .backgroundColor(AppColors.card).borderRadius(17)
            .onClick(() => {
              this.shiftToToday(this.agOverdue);
            })
        }.width('100%').padding({ left: 14, right: 14, top: 12, bottom: 12 })
          .backgroundColor(AppColors.dangerSoft).borderRadius(18)
          .alignItems(VerticalAlign.Center)
      }.width('100%').padding({ bottom: this.overdueOpen ? 8 : 14 })
    }
    if (this.overdueOpen) {
      ForEach(this.agOverdue, (it: TodoItem, index: number) => {
        this.todoSwipeItem(it, index === 0, index === this.agOverdue.length - 1)
      }, (it: TodoItem) => `ov_${it.id}|${it.done ? 1 : 0}|${it.due}|${it.content}`)
      ListItem() {
        Row().height(14)
      }
    }
  }
  /** 一周以后：先一行「下周 · 12月22日—12月28日 · 4 件」，点开才列。 */
  @Builder
  laterBlock(g: AgendaLater) {
    ListItem() {
      Row({ space: 8 }) {
        Text(g.title).fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
        Text([g.range, `${g.items.length + g.pending.length} 件`].filter((s: string) => s !== '').join(' · '))
          .fontSize(11).fontColor(AppColors.sub).layoutWeight(1)
        Text(this.laterOpen.includes(g.key) ? '⌃' : '⌄').fontSize(13).fontColor(AppColors.faint)
      }.width('100%').padding({ left: 16, right: 14, top: 14, bottom: 14 })
        .backgroundColor(AppColors.card).borderRadius(18)
        .onClick(() => {
          const i: number = this.laterOpen.indexOf(g.key);
          if (i >= 0) {
            this.laterOpen.splice(i, 1);
          } else {
            this.laterOpen.push(g.key);
          }
          this.listRev++;
        })
    }
    if (this.laterOpen.includes(g.key)) {
      ForEach(g.items, (it: TodoItem, index: number) => {
        this.todoSwipeItem(it, index === 0, index === g.items.length - 1)
      }, (it: TodoItem) => `li_${it.id}|${it.done ? 1 : 0}|${it.due}|${it.content}`)
      ForEach(g.pending, (it: TodoItem) => {
        ListItem() {
          this.pendingRow(it)
        }
      }, (it: TodoItem) => `lp_${it.id}|${it.due}|${it.content}`)
    }
  }
  /** 已完成：近 7 天展开列出，更早可折叠；每条同样支持左滑撤回完成。 */
  @Builder
  doneBlock() {
    if (this.includeDone) {
      ListItem() {
        this.doneHeadRow()
      }
      ForEach(this.doneTodos(true), (it: TodoItem, index: number) => {
        this.todoSwipeItem(it, index === 0, index === this.doneTodos(true).length - 1)
      }, (it: TodoItem) => `d_${it.id}|${it.doneDay}|${it.done}`)
      if (this.doneTodos(false).length > 0) {
        ListItem() {
          this.doneOlderRow()
        }
        if (this.doneFold) {
          ForEach(this.doneTodos(false), (it: TodoItem, index: number) => {
            this.todoSwipeItem(it, index === 0, index === this.doneTodos(false).length - 1)
          }, (it: TodoItem) => `dd_${it.id}|${it.doneDay}|${it.done}`)
        }
      }
    }
  }
  /** 选中过去某天：那天完成了什么（原版「回看」）。 */
  @Builder
  pastDayCard() {
    Column({ space: 6 }) {
      Row({ space: 8 }) {
        Text(`${agendaMd(this.selDay)} ${agendaWeekday(this.selDay)}`)
          .fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
        Text('回看').fontSize(10).fontColor(AppColors.faint)
        Blank()
        Text('回到今天').fontSize(11).fontColor(AppColors.primary)
          .onClick(() => {
            this.pickDay(MemoryStore.today());
          })
      }.width('100%')
      if (this.doneOn(this.selDay).length === 0) {
        Text('那天没有完成的事').fontSize(11).fontColor(AppColors.faint).width('100%')
      } else {
        Text(`那天完成 ${this.doneOn(this.selDay).length} 件`).fontSize(10).fontColor(AppColors.faint).width('100%')
        ForEach(this.doneOn(this.selDay), (it: TodoItem) => {
          this.todoRow(it, true)
        }, (it: TodoItem) => `pd_${it.id}|${it.doneDay}|${it.done ? 1 : 0}|${it.content}`)
      }
    }.width('100%').padding({ left: 14, right: 14, top: 12, bottom: 12 })
    .backgroundColor(AppColors.card).borderRadius(18)
  }

  /** 一周七天：选中日是实心胶囊，今天是彩色数字；点月份展开整月。 */
  @Builder
  weekStrip() {
    Column({ space: 6 }) {
      Row({ space: 6 }) {
        Text(this.weekLabel()).fontSize(15).fontWeight(FontWeight.Bold).fontColor(AppColors.text)
          .onClick(() => {
            this.calOpen = !this.calOpen;
            if (this.calOpen) {
              this.calMonth = this.selDay.substring(0, 7);
            }
          })
        Text(this.calOpen ? '⌃' : '⌄').fontSize(12).fontColor(AppColors.faint)
          .onClick(() => {
            this.calOpen = !this.calOpen;
            if (this.calOpen) {
              this.calMonth = this.selDay.substring(0, 7);
            }
          })
        Blank()
        if (this.selDay !== MemoryStore.today()) {
          Text('回到今天').fontSize(11).fontColor(AppColors.primary)
            .padding({ left: 8, right: 8, top: 4, bottom: 4 })
            .onClick(() => {
              this.pickDay(MemoryStore.today());
            })
        }
        Button('‹').width(34).height(26).fontSize(16).padding(0)
          .backgroundColor(AppColors.card).fontColor(AppColors.sub)
          .onClick(() => {
            this.weekShift(-1);
          })
        Button('›').width(34).height(26).fontSize(16).padding(0)
          .backgroundColor(AppColors.card).fontColor(AppColors.sub)
          .onClick(() => {
            this.weekShift(1);
          })
      }.width('100%')
      if (!this.calOpen) {
        Row() {
          ForEach(this.weekDays(), (d: string, i: number) => {
            this.dayCell(d, ['一', '二', '三', '四', '五', '六', '日'][i])
          }, (d: string) => `wd_${d}`)
        }.width('100%')
      } else {
        Row() {
          ForEach(['一', '二', '三', '四', '五', '六', '日'], (w: string) => {
            Text(w).fontSize(9).fontColor(AppColors.faint).layoutWeight(1).textAlign(TextAlign.Center)
          })
        }.width('100%')
        Row({ space: 6 }) {
          Button('‹').width(32).height(24).fontSize(16).padding(0)
            .backgroundColor(AppColors.card).fontColor(AppColors.sub)
            .onClick(() => {
              this.calShift(-1);
            })
          Text(this.calMonthLabel()).fontSize(12).fontColor(AppColors.text).layoutWeight(1).textAlign(TextAlign.Center)
          Button('›').width(32).height(24).fontSize(16).padding(0)
            .backgroundColor(AppColors.card).fontColor(AppColors.sub)
            .onClick(() => {
              this.calShift(1);
            })
        }.width('100%')
        Grid() {
          ForEach(this.calCells(), (n: number, i: number) => {
            GridItem() {
              if (n === 0) {
                Text('').layoutWeight(1)
              } else {
                Column({ space: 1 }) {
                  Text(`${n}`).fontSize(13)
                    .fontColor(this.selDay === this.calDay(n) ? AppColors.onAccent :
                      (this.calDay(n) === MemoryStore.today() ? AppColors.primary : AppColors.text))
                  Text(this.markDots(this.calDay(n))).fontSize(7)
                    .fontColor(this.selDay === this.calDay(n) ? AppColors.onAccent : this.markColor(this.calDay(n)))
                }
                .width('100%').height(34).justifyContent(FlexAlign.Center)
                .backgroundColor(this.selDay === this.calDay(n) ? AppColors.primary : AppColors.card)
                .borderRadius(9)
                .onClick(() => {
                  this.pickDay(this.calDay(n));
                })
              }
            }
          }, (n: number, i: number) => `cg_${i}_${n}`)
        }
        .columnsTemplate('1fr 1fr 1fr 1fr 1fr 1fr 1fr')
        .rowsGap(2).columnsGap(2)
        .height(212)
        .width('100%')
        Row({ space: 12 }) {
          Text('● 有安排').fontSize(9).fontColor(AppColors.primary)
          Text('● 有过期').fontSize(9).fontColor(AppColors.danger)
          Text('○ 待确认').fontSize(9).fontColor(AppColors.primary)
        }.width('100%').justifyContent(FlexAlign.Center)
      }
    }.width('100%').padding({ left: 10, right: 10, top: 12, bottom: 12 })
    .backgroundColor(AppColors.card).borderRadius(18)
  }

  @Builder
  dayCell(d: string, w: string) {
    Column({ space: 2 }) {
      Text(w).fontSize(10).fontColor(this.selDay === d ? AppColors.onAccent : AppColors.faint)
      Text(`${parseInt(d.substring(8, 10), 10)}`).fontSize(16)
        .fontColor(this.selDay === d ? AppColors.onAccent :
          (d === MemoryStore.today() ? AppColors.primary : AppColors.text))
        .fontWeight(this.selDay === d || d === MemoryStore.today() ? FontWeight.Bold : FontWeight.Medium)
      Text(this.markDots(d)).fontSize(8)
        .fontColor(this.selDay === d ? AppColors.onAccent : this.markColor(d))
    }
    .layoutWeight(1).height(58).justifyContent(FlexAlign.Center)
    .backgroundColor(this.selDay === d ? AppColors.primary : Color.Transparent)
    .borderRadius(16)
    .onClick(() => {
      this.pickDay(d);
    })
  }

  @Builder
    markCard() {
    Column({ space: 6 }) {
      Row({ space: 6 }) {
        Text('标记').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
        Text(this.marks.length > 0 ? `${this.marks.length} 处 · 整理时这几段写得更细` : '在下面任意一句点「标」')
          .fontSize(10).fontColor(AppColors.faint).layoutWeight(1)
        if (this.marks.length > 0) {
          Button(this.markOpen ? '收起' : '展开').height(24).fontSize(10).padding({ left: 10, right: 10 })
            .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(12)
            .onClick(() => {
              this.markOpen = !this.markOpen;
            })
        }
      }.width('100%')
      if (this.markOpen) {
        ForEach(this.marks, (m: MarkRec) => {
          Row({ space: 6 }) {
            Text(Marks.describe(m)).fontSize(11).fontColor(AppColors.violet).width(96)
            Text(this.markQuotes(m)).fontSize(10).fontColor(AppColors.sub).layoutWeight(1).maxLines(1)
            Button('撤销').height(24).fontSize(10).padding({ left: 8, right: 8 })
              .backgroundColor(AppColors.dangerSoft).fontColor(AppColors.danger).borderRadius(12)
              .onClick(() => {
                this.dropMark(m);
              })
          }.width('100%').alignItems(VerticalAlign.Center)
        }, (m: MarkRec) => `mk_${m.id}_${m.at}`)
      }
    }
    .padding(10).width('100%').borderRadius(12)
    .backgroundColor(AppColors.card)
    .border({ width: 1, color: AppColors.line })
    .alignItems(HorizontalAlign.Start)
  }

  @Builder
  transcriptTab() {
    Column({ space: 8 }) {
      TextInput({ placeholder: '跨天搜原话或人名', text: this.search })
        .onChange((v: string) => {
          this.search = v;
        }).height(40).width('100%').fontSize(13)
        .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(20)
      this.markCard()
      Row({ space: 6 }) {
        Text('导出当天').fontSize(10).fontColor(AppColors.faint)
        Button('MD').height(26).fontSize(10).padding({ left: 10, right: 10 })
          .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(13)
          .onClick(() => {
            this.exportDay(ExportFormat.Md);
          })
        Button('JSON').height(26).fontSize(10).padding({ left: 10, right: 10 })
          .backgroundColor(AppColors.blueSoft).fontColor(AppColors.blue).borderRadius(13)
          .onClick(() => {
            this.exportDay(ExportFormat.Json);
          })
        Button('CSV').height(26).fontSize(10).padding({ left: 10, right: 10 })
          .backgroundColor(AppColors.violetSoft).fontColor(AppColors.violet).borderRadius(13)
          .onClick(() => {
            this.exportDay(ExportFormat.Csv);
          })
        Button('音频').height(26).fontSize(10).padding({ left: 10, right: 10 })
          .backgroundColor(AppColors.amberSoft).fontColor(AppColors.amber).borderRadius(13)
          .onClick(() => {
            router.pushUrl({
              url: 'pages/AudioExportPage',
              params: { day: this.day },
            });
          })
        Blank()
        if (this.exportMsg !== '') {
          Text(this.exportMsg).fontSize(9).fontColor(AppColors.faint).maxLines(1)
            .layoutWeight(1).textAlign(TextAlign.End)
        }
      }.width('100%')
      Text(this.search.trim() === ''
        ? `${this.visibleRows().length} 行 · 当前 ${dayShort(this.day)}`
        : `全库找到 ${this.visibleRows().length} 行（最多 300）`)
        .fontSize(10).fontColor(AppColors.faint).width('100%')
      if (this.search.trim() === '' && this.memEnvFlaggedText() !== '') {
        Row() {
          Row().width(8).height(8).borderRadius(4).backgroundColor(AppColors.faint)
          Text(this.memEnvFlaggedText()).fontSize(12).fontColor(AppColors.sub).layoutWeight(1).margin({ left: 10 })
          Text('查看 ›').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
        }
        .width('100%').padding({ left: 14, right: 14, top: 11, bottom: 11 })
        .backgroundColor(AppColors.card).borderRadius(16)
        .alignItems(VerticalAlign.Center)
        .clickEffect(AppMotion.press())
        .onClick(() => {
          EnvFlaggedStore.open(this.day);
        })
      }
      if (this.spliceNote !== '' && this.spliceUndoDay === this.day) {
        Row({ space: 8 }) {
          Text(this.spliceNote).fontSize(10).fontColor(AppColors.sub).layoutWeight(1)
          Button('撤销').height(26).fontSize(10).padding({ left: 12, right: 12 })
            .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(13)
            .onClick(() => {
              this.undoSplice();
            })
        }
        .width('100%').padding({ left: 10, right: 8, top: 6, bottom: 6 })
        .backgroundColor(AppColors.card).borderRadius(12)
        .border({ width: 1, color: AppColors.line })
      }
      List({ space: 6, scroller: this.txScroller }) {
        ForEach(this.visibleRows(), (r: TranscriptRow, i: number) => {
          ListItem() {
            Column({ space: 4 }) {
              Row({ space: 6 }) {
                if (this.search.trim() !== '' && r.day !== this.day) {
                  StatusPill({ label: dayShort(r.day), tone: 'primary' })
                }
                Text(clock(r.startMs)).fontSize(10).fontColor(AppColors.primary)
                Text(r.spkName ? r.spkName : `说话人${r.speaker}`).fontSize(10).fontColor(AppColors.sub)
                if (r.overlap === true) {
                  StatusPill({ label: '多人', tone: 'danger' })
                }
                Blank()
                Button(this.markOfRow(r) !== undefined ? '已标' : '标')
                  .height(26).width(42).fontSize(10).padding(0)
                  .backgroundColor(this.markOfRow(r) !== undefined ? AppColors.violetSoft : AppColors.cardSoft)
                  .fontColor(this.markOfRow(r) !== undefined ? AppColors.violet : AppColors.sub)
                  .borderRadius(13)
                  .onClick(() => {
                    this.toggleMarkRow(r);
                  })
                Button('改').height(26).width(40).fontSize(10).padding(0)
                  .backgroundColor(AppColors.blueSoft).fontColor(AppColors.blue).borderRadius(13)
                  .onClick(() => {
                    this.beginEditRow(r);
                  })
                if (this.hasDayAudio(r.day)) {
                  Button(this.playingId === r.id ? '停止' : '播放')
                    .height(26).width(50).fontSize(10).padding(0)
                    .backgroundColor(this.playingId === r.id ? AppColors.amberSoft : AppColors.primarySoft)
                    .fontColor(this.playingId === r.id ? AppColors.amber : AppColors.primary)
                    .borderRadius(13)
                    .onClick(() => {
                      this.playRow(r);
                    })
                } else {
                  Text('原声已清')
                    .height(26).width(50).fontSize(9).textAlign(TextAlign.Center)
                    .fontColor(AppColors.faint).backgroundColor(AppColors.cardSoft).borderRadius(13)
                    .onClick(() => {
                      promptAction.showToast({ message: '这天的原声已按保留时长清掉，文字还在' });
                    })
                }
              }.width('100%')
              .padding(this.focusRowId === r.id ? 8 : 0)
              .backgroundColor(this.focusRowId === r.id ? AppColors.amberSoft : Color.Transparent)
              .borderRadius(this.focusRowId === r.id ? 10 : 0)
              if (this.editRowId === r.id) {
                TextArea({ text: $$this.editRowText })
                  .height(78).width('100%').fontSize(13)
                  .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
                Text(this.editMergeIds.length > 0
                  ? `回车断句；已并入上面 ${this.editMergeIds.length} 行，保存后才生效`
                  : '回车可以断句，保存时自动拆成多条')
                  .fontSize(9).fontColor(AppColors.faint).width('100%')
                Row({ space: 6 }) {
                  Button('与上一行合并').height(26).fontSize(10).padding({ left: 10, right: 10 })
                    .backgroundColor(this.aboveRow(r) === undefined ? AppColors.card : AppColors.violetSoft)
                    .fontColor(this.aboveRow(r) === undefined ? AppColors.faint : AppColors.violet)
                    .borderRadius(13)
                    .enabled(this.aboveRow(r) !== undefined && this.editMergeIds.length === 0)
                    .onClick(() => {
                      this.mergeAbove(r);
                    })
                  Blank()
                  Button('取消').height(26).fontSize(10).padding({ left: 10, right: 10 })
                    .backgroundColor(AppColors.card).fontColor(AppColors.sub).borderRadius(13)
                    .onClick(() => {
                      this.cancelEditRow();
                    })
                  Button('保存').height(26).fontSize(10).padding({ left: 12, right: 12 })
                    .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(13)
                    .onClick(() => {
                      this.saveEditRow(r);
                    })
                }.width('100%')
              } else {
                Text(r.text ? r.text : '').fontSize(13).fontColor(AppColors.text).width('100%').lineHeight(19)
                if (this.memEnvBadge(r) !== '') {
                  Text(this.memEnvBadge(r)).fontSize(10).fontColor(AppColors.faint)
                    .backgroundColor(AppColors.cardSoft)
                    .padding({ left: 6, right: 6, top: 1, bottom: 1 }).borderRadius(8)
                }
              }
            }
            .padding(11).width('100%').borderRadius(12).backgroundColor(AppColors.card)
            .border({ width: 1, color: AppColors.line })
            .alignItems(HorizontalAlign.Start)
          }
        }, (r: TranscriptRow, i: number) => `${r.id}|${i}|${r.startMs}|${r.text ? r.text.length : 0}|${r.speaker}|${r.spkName}`)
        ListItem() {
          // #226 列表满屏滚到 Dock 胶囊后面，末尾留白（bottomPad + 24）。
          Row().height(24 + this.bottomPad)
        }
      }
      .layoutWeight(1)
      .width('100%')
    }
    .layoutWeight(1)
    .width('100%')
  }

  @Builder
  rhythmCard() {
    Column({ space: 6 }) {
      Row({ space: 6 }) {
        Text('今日节奏').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
        Text('每小时说话').fontSize(10).fontColor(AppColors.faint)
        Blank()
        if (this.rhythm !== undefined) {
          Text(`${this.rhythm.speechMinutes} 分钟 · ${this.rhythm.events} 件事`)
            .fontSize(11).fontColor(AppColors.sub)
        }
      }.width('100%')
      if (this.rhythm !== undefined) {
        Text(this.rhythmLine(this.rhythm))
          .fontSize(10).fontColor(AppColors.faint).width('100%').maxLines(2)
        Stack({ alignContent: Alignment.TopStart }) {
          Canvas(this.rhythmCtx)
            .width('100%')
            .height(52)
            .onAreaChange((_old: Area, area: Area) => {
              this.rhythmW = Number(area.width);
              this.drawRhythm();
            })
            .onReady(() => {
              this.drawRhythm();
            })
        }
        .width('100%')
        .height(52)
        Row() {
          Text('0').fontSize(9).fontColor(AppColors.faint).layoutWeight(1).textAlign(TextAlign.Start)
          Text('6').fontSize(9).fontColor(AppColors.faint).layoutWeight(1).textAlign(TextAlign.Center)
          Text('12').fontSize(9).fontColor(AppColors.faint).layoutWeight(1).textAlign(TextAlign.Center)
          Text('18').fontSize(9).fontColor(AppColors.faint).layoutWeight(1).textAlign(TextAlign.Center)
          Text('24').fontSize(9).fontColor(AppColors.faint).layoutWeight(1).textAlign(TextAlign.End)
        }.width('100%')
        Row({ space: 10 }) {
          Row({ space: 4 }) {
            Text('').width(8).height(8).borderRadius(2).backgroundColor(AppColors.primary)
            Text('屋里说话').fontSize(9).fontColor(AppColors.faint)
          }
          Row({ space: 4 }) {
            Text('').width(8).height(8).borderRadius(2).backgroundColor('#C7CFCB')
            Text('外放媒体').fontSize(9).fontColor(AppColors.faint)
          }
        }.width('100%')
      } else {
        Text('这一天还没有转写，画不出节奏。').fontSize(10).fontColor(AppColors.faint).width('100%')
      }
    }
    .width('100%')
    .padding(12)
    .backgroundColor(AppColors.card)
    .borderRadius(12)
    .border({ width: 1, color: AppColors.line })
    .alignItems(HorizontalAlign.Start)
  }

  /** 原版的口径：跟最近 7 个有记录的日子比中位数，差 20% 才给箭头。 */
  private rhythmLine(r: DayRhythm): string {
    let s: string = `说话 ${r.speechMinutes} 分钟 · ${r.events} 件事 · 提到 ${r.people} 人` +
      ` · 灵感 ${r.ideas} · 待办 ${r.todos} · 会议 ${r.meetings}`;
    const b: RhythmBaseline | undefined = this.rhythmBase;
    if (b !== undefined) {
      const up: string = Rhythm.arrow(r.speechMinutes, b.speechMinutes);
      const ue: string = Rhythm.arrow(r.events, b.events);
      s += `\n平时（近 ${b.days} 天中位）说话 ${b.speechMinutes} 分钟${up !== '' ? ` ${up}` : ''}` +
        ` · ${b.events} 件事${ue !== '' ? ` ${ue}` : ''}`;
    } else {
      s += '\n近 7 天记录不足 3 天，暂不比较';
    }
    return s;
  }

  private drawRhythm(): void {
    const r: DayRhythm | undefined = this.rhythm;
    const w: number = this.rhythmW;
    if (r === undefined || w <= 0) {
      return;
    }
    const h: number = 52;
    this.rhythmCtx.clearRect(0, 0, w, h);
    const gap: number = 2;
    const bw: number = Math.max(2, (w - gap * 23) / 24);
    let peak: number = 1;
    for (let i = 0; i < 24; i++) {
      const t: number = r.speechSec[i] + r.mediaSec[i];
      if (t > peak) {
        peak = t;
      }
    }
    for (let i = 0; i < 24; i++) {
      const x: number = i * (bw + gap);
      const media: number = r.mediaSec[i];
      const speech: number = r.speechSec[i];
      if (media > 0) {
        const mh: number = Math.max(1, (media / peak) * (h - 4));
        this.rhythmCtx.fillStyle = ThemeManager.hex('faint');
        this.rhythmCtx.fillRect(x, h - mh, bw, mh);
      }
      if (speech > 0) {
        const sh: number = Math.max(1, (speech / peak) * (h - 4));
        this.rhythmCtx.fillStyle = ThemeManager.hex('primary');
        this.rhythmCtx.fillRect(x, h - sh - (media > 0 ? 1 : 0), bw, sh);
      }
      if (speech === 0 && media === 0) {
        this.rhythmCtx.fillStyle = ThemeManager.hex('line');
        this.rhythmCtx.fillRect(x, h - 2, bw, 2);
      }
    }
  }

  /**
   * 我的重点：跨天的重点与进展合成一份（与推坚果云同一份），默认折叠——
   * 文档页已经够长了，不能因为它再长一屏。
   */
  @Builder
  highlightCard() {
    Column({ space: 6 }) {
      Row({ space: 6 }) {
        Text('我的重点').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
        Text(`标星与进展 · ${this.starTotal} 件`).fontSize(10).fontColor(AppColors.faint)
        Blank()
        if (this.starTotal > 0) {
          Button(this.hlOpen ? '收起' : '展开')
            .height(26).fontSize(10).padding({ left: 9, right: 9 })
            .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(13)
            .onClick(() => {
              this.hlOpen = !this.hlOpen;
            })
        }
      }.width('100%')
      if (this.starTotal === 0) {
        Text('还没有标重点的事。在「整理」里点事件右上角的 ☆ 就能标。')
          .fontSize(11).fontColor(AppColors.faint).width('100%')
      } else if (this.hlOpen) {
        Text(this.highlightText).fontSize(12).fontColor(AppColors.text).width('100%').lineHeight(20)
      } else {
        Text('标了重点的事都收在这一份里，每件都带“后来有没有进展”；展开看全文。')
          .fontSize(11).fontColor(AppColors.sub).width('100%').lineHeight(18)
      }
    }.width('100%').padding(12).backgroundColor(AppColors.card).borderRadius(14)
    .alignItems(HorizontalAlign.Start)
  }

  @Builder
  reviewCard() {
    Column({ space: 6 }) {
      Row({ space: 6 }) {
        Text('每日回顾').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
        if (this.review !== undefined && this.review.ok) {
          Text(`${clock(this.review.at)} 生成 · 提示词 ${this.review.promptStamp}` +
            (this.review.model !== undefined && this.review.model !== '' ? ` · ${this.review.model}` : ''))
            .fontSize(9).fontColor(AppColors.faint)
        }
        Blank()
        Button(this.reviewBusy ? '生成中…' : (this.review !== undefined && this.review.ok ? '重新生成' : '生成回顾'))
          .height(28).fontSize(11)
          .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(14)
          .enabled(!this.reviewBusy)
          .onClick(() => {
            this.genReview();
          })
      }.width('100%')
      if (this.reviewMsg !== '') {
        Text(this.reviewMsg).fontSize(10)
          .fontColor(this.reviewMsg.includes('失败') || this.reviewMsg.includes('没有') ? AppColors.danger : AppColors.success)
          .width('100%')
      }
      if (this.review === undefined) {
        Text('还没生成。回顾只用已整理的事件和提取项，不给模型看原话，也不替你做判断。')
          .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(16)
      } else if (!this.review.ok) {
        Text(this.review.err !== '' ? this.review.err : '上一次没生成成功').fontSize(10)
          .fontColor(AppColors.danger).width('100%')
      } else {
        if (this.review.brief !== '') {
          Text(this.review.brief).fontSize(12).fontColor(AppColors.text)
            .width('100%').lineHeight(19).padding(10)
            .backgroundColor(AppColors.cardSoft).borderRadius(10)
        }
        ForEach(this.review.sections, (sec: ReviewSection) => {
          Column({ space: 3 }) {
            Text(sec.title).fontSize(11).fontWeight(FontWeight.Medium).fontColor(AppColors.sub).width('100%')
            ForEach(sec.lines, (ln: ReviewLine, i: number) => {
              Row({ space: 4 }) {
                Text('·').fontSize(12).fontColor(AppColors.faint)
                Text(ln.text).fontSize(12).fontColor(AppColors.text).layoutWeight(1).lineHeight(19)
                if (ln.eventId > 0) {
                  Text(`E${ln.eventId}`).fontSize(9).fontColor(AppColors.primary)
                    .padding({ left: 5, right: 5, top: 1, bottom: 1 })
                    .backgroundColor(AppColors.primarySoft).borderRadius(6)
                }
              }.width('100%').alignItems(VerticalAlign.Top)
            }, (ln: ReviewLine, i: number) => `${sec.title}|${i}|${ln.text}`)
          }.width('100%').alignItems(HorizontalAlign.Start)
        }, (sec: ReviewSection) => `${sec.title}|${sec.lines.length}`)
      }
    }
    .width('100%')
    .padding(12)
    .backgroundColor(AppColors.card)
    .borderRadius(12)
    .border({ width: 1, color: AppColors.line })
    .alignItems(HorizontalAlign.Start)
  }

  private async genReview(): Promise<void> {
    if (this.reviewBusy) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    this.reviewBusy = true;
    this.reviewMsg = `正在生成 ${this.day} 的回顾…`;
    try {
      const d: ReviewDoc = await Diary.generate(ctx, this.day);
      this.review = d;
      this.reviewMsg = d.ok ? `回顾已生成：${d.sections.length} 栏` : `生成失败：${d.err}`;
      this.loadDay();
      this.review = d;
    } catch (e) {
      this.reviewMsg = `生成失败：${(e as Error).message}`;
    }
    this.reviewBusy = false;
  }

  @Builder
  docTab() {
    // 节奏和回顾都是可变高度的卡，整页一起滚；原来只有文档预览一个内层 Scroll，装不下。
    Scroll(this.docScroller) {
      Column({ space: 8 }) {
        if (this.extrasLoading) {
          Column({ space: 10 }) {
            LoadingProgress().width(26).height(26).color(AppColors.primary)
            Text('正在汇总节奏与文档…').fontSize(12).fontColor(AppColors.sub)
          }
          .width('100%').padding({ top: 80, bottom: 80 })
          .alignItems(HorizontalAlign.Center)
        } else {
        this.rhythmCard()
        // 包一层只为了量出回顾卡的纵向位置：搜索点「每日回顾」要滚到这里。
        Column() {
          this.reviewCard()
        }
        .width('100%')
        .onAreaChange((_old: Area, now: Area) => {
          const y: number = Number(now.position.y);
          if (!isNaN(y)) {
            this.reviewY = y;
          }
        })
        this.highlightCard()
        Row({ space: 8 }) {
        Text('最近推送').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
        Blank()
        Button(this.pushing ? '重推中…' : '重推当天')
          .height(30).fontSize(11)
          .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(15)
          .enabled(!this.pushing)
          .onClick(() => {
            this.repush();
          })
      }.width('100%')
      if (this.pushMsg !== '') {
        Text(this.pushMsg).fontSize(10).fontColor(this.pushMsg.includes('失败') ? AppColors.danger : AppColors.success)
          .width('100%')
      }
      ForEach(this.pushLog.slice(0, 3), (rec: PushRecord) => {
        Column({ space: 2 }) {
          Text(`${rec.day} ${clock(rec.at)} · ${rec.ok ? '成功' : '失败'} · ${rec.events} 事件/${rec.items} 项`)
            .fontSize(10).fontColor(rec.ok ? AppColors.success : AppColors.danger).width('100%')
          if (!rec.ok && rec.err !== '') {
            Text(rec.err.substring(0, 80)).fontSize(9).fontColor(AppColors.faint).width('100%')
          }
        }.width('100%').padding(8).backgroundColor(AppColors.card).borderRadius(10)
      }, (rec: PushRecord) => `${rec.day}|${rec.at}`)
      Divider().color(AppColors.line)
        Text('每日文档预览（与推送坚果云的内容同源）').fontSize(10).fontColor(AppColors.faint).width('100%')
        Column() {
          Text(this.docText).fontSize(12).fontColor(AppColors.text).width('100%').lineHeight(20)
        }
        .width('100%')
        .padding(12)
        .backgroundColor(AppColors.card)
        .borderRadius(12)
        .alignItems(HorizontalAlign.Start)
        }
      }
      .width('100%')
      .alignItems(HorizontalAlign.Start)
      // #226 滚动内容末尾留白（对齐原版 bottomPadding + 24）。
      .padding({ bottom: 24 + this.bottomPad })
    }
    .layoutWeight(1)
    .width('100%')
    .align(Alignment.Top)
    .scrollBar(BarState.Off)
  }

  onBackPress(): boolean {
    Nav.backOrHome();
    return true;
  }

  // ===================== P5 按天 / 按类 · 日记 =====================

  private catLabels(): string[] {
    return ['重点', '寻物', '灵感', '关键信息', '决定', '知识', '卡片', '整理', '待办', '原文', '文档', '专题'];
  }

  private setByDay(on: boolean): void {
    this.byDay = on;
    if (on) {
      this.extrasSeq++;
      this.catListSeq++;
      this.extrasLoading = false;
      return;
    }
    if (this.cat === 0 || (this.cat >= 2 && this.cat <= 5)) {
      this.scheduleCatLists(this.cat);
    } else if (this.cat === 10) {
      this.scheduleExtras();
    }
  }

  private dayNum(d: string): string {
    return d.length === 10 ? `${parseInt(d.substring(8, 10), 10)}` : d;
  }

  private weekdayLabel(d: string): string {
    const dt: Date = new Date(`${d}T00:00:00`);
    return ['日', '一', '二', '三', '四', '五', '六'][dt.getDay()];
  }

  private dateCn(d: string): string {
    if (d.length !== 10) {
      return d;
    }
    return `${parseInt(d.substring(5, 7), 10)}月${parseInt(d.substring(8, 10), 10)}日 周${this.weekdayLabel(d)}`;
  }

  private diaryWeekDays(): string[] {
    const start: string = DayDiary.weekStart(this.day);
    const out: string[] = [];
    for (let i = 0; i < 7; i++) {
      out.push(dateAdd(start, i));
    }
    return out;
  }

  private weekRangeLabel(): string {
    const start: string = DayDiary.weekStart(this.day);
    const end: string = dateAdd(start, 6);
    return `${parseInt(start.substring(5, 7), 10)}月${parseInt(start.substring(8, 10), 10)}日 – ` +
      `${parseInt(end.substring(5, 7), 10)}月${parseInt(end.substring(8, 10), 10)}日`;
  }

  private monthLabel(): string {
    return `${this.stripMonth.substring(0, 4)}年${parseInt(this.stripMonth.substring(5, 7), 10)}月`;
  }

  private dayMonthLabel(): string {
    return `${this.day.substring(0, 4)}年${parseInt(this.day.substring(5, 7), 10)}月`;
  }

  private isTodayDay(d: string): boolean {
    return d === MemoryStore.today();
  }

  private isFutureDay(d: string): boolean {
    return d > MemoryStore.today();
  }

  /** 重点页按天分组（日期倒序）。 */
  private starDays(): string[] {
    const out: string[] = [];
    for (let i = 0; i < this.starList.length; i++) {
      const d: string = this.starList[i].day;
      if (out.indexOf(d) < 0) {
        out.push(d);
      }
    }
    out.sort((a: string, b: string): number => a < b ? 1 : (a > b ? -1 : 0));
    return out;
  }

  private starsOfDay(d: string): StarRec[] {
    const out: StarRec[] = [];
    for (let i = 0; i < this.starList.length; i++) {
      if (this.starList[i].day === d) {
        out.push(this.starList[i]);
      }
    }
    return out;
  }

  /** 按类笔记页按天分组（catItems 已按日期倒序）。 */
  private noteDays(): string[] {
    const out: string[] = [];
    for (let i = 0; i < this.catItems.length; i++) {
      const d: string = this.catItems[i].day;
      if (out.indexOf(d) < 0) {
        out.push(d);
      }
    }
    out.sort((a: string, b: string): number => a < b ? 1 : (a > b ? -1 : 0));
    return out;
  }

  private noteDayItems(d: string): StoredItem[] {
    const out: StoredItem[] = [];
    for (let i = 0; i < this.catItems.length; i++) {
      if (this.catItems[i].day === d) {
        out.push(this.catItems[i]);
      }
    }
    return out;
  }

  private monthCells(): string[] {
    const y: number = parseInt(this.stripMonth.substring(0, 4), 10);
    const m: number = parseInt(this.stripMonth.substring(5, 7), 10);
    const first: Date = new Date(y, m - 1, 1);
    const offset: number = (first.getDay() + 6) % 7;
    const last: number = new Date(y, m, 0).getDate();
    const cells: string[] = [];
    for (let i = 0; i < offset; i++) {
      cells.push('');
    }
    for (let d = 1; d <= last; d++) {
      cells.push(`${y}-${pad2(m)}-${pad2(d)}`);
    }
    while (cells.length % 7 !== 0) {
      cells.push('');
    }
    return cells;
  }

  private monthIndex(ym: string): number {
    return parseInt(ym.substring(0, 4), 10) * 12 + parseInt(ym.substring(5, 7), 10) - 1;
  }

  private ymFromIndex(idx: number): string {
    const y: number = Math.floor(idx / 12);
    const m: number = idx % 12 + 1;
    return `${y}-${pad2(m)}`;
  }

  private stripPrev(): void {
    if (this.stripMonthOpen) {
      this.stripMonth = this.ymFromIndex(this.monthIndex(this.stripMonth) - 1);
    } else {
      this.selectDay(dateAdd(this.day, -7));
    }
  }

  private canStripNext(): boolean {
    const today: string = MemoryStore.today();
    if (this.stripMonthOpen) {
      return this.monthIndex(this.stripMonth) < this.monthIndex(today.substring(0, 7));
    }
    return dateAdd(DayDiary.weekStart(this.day), 7) <= today;
  }

  private stripNext(): void {
    if (!this.canStripNext()) {
      return;
    }
    if (this.stripMonthOpen) {
      this.stripMonth = this.ymFromIndex(this.monthIndex(this.stripMonth) + 1);
    } else {
      // 对齐原版：周视图向后翻不超过今天（minOf(date.plusWeeks(1), today)）
      const today: string = MemoryStore.today();
      const candidate: string = dateAdd(this.day, 7);
      this.selectDay(candidate > today ? today : candidate);
    }
  }

  private toggleStrip(): void {
    this.stripMonthOpen = !this.stripMonthOpen;
    this.stripMonth = this.day.substring(0, 7);
  }

  private isActiveDay(d: string): boolean {
    return this.days.indexOf(d) >= 0;
  }

  private rowNoOf(rowId: string): number {
    const n: number | undefined = this.rowNoById.get(rowId);
    return n === undefined ? -1 : n;
  }

  private eventHasCats(e: DigestEvent, cats: string[]): boolean {
    for (let i = 0; i < this.items.length; i++) {
      const it: DigestItem = this.items[i];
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

  private dayFilterOptions(): DiaryFilterOpt[] {
    const out: DiaryFilterOpt[] = [];
    out.push({ key: 'all', label: '全部', count: this.events.length });
    let starN: number = 0;
    let itemsN: number = 0;
    let ideaN: number = 0;
    let meetN: number = 0;
    let mediaN: number = 0;
    const people: Map<string, number> = new Map<string, number>();
    for (let i = 0; i < this.events.length; i++) {
      const e: DigestEvent = this.events[i];
      if (this.isStar(e)) {
        starN++;
      }
      if (this.eventHasCats(e, ['待办', '约定', '备忘'])) {
        itemsN++;
      }
      if (this.eventHasCats(e, ['灵感'])) {
        ideaN++;
      }
      if (e.scene === '会议') {
        meetN++;
      }
      if (e.scene === '媒体') {
        mediaN++;
      }
      if (e.scene !== '媒体') {
        for (let p = 0; p < e.people.length; p++) {
          const nm: string = e.people[p].trim();
          if (nm === '' || nm === '我') {
            continue;
          }
          const old: number | undefined = people.get(nm);
          people.set(nm, old === undefined ? 1 : old + 1);
        }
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
    // 人物最多给 4 个，按出现次数多的优先。
    const names: string[] = [];
    people.forEach((v: number, k: string) => {
      names.push(k);
    });
    names.sort((a: string, b: string): number => {
      const ca: number | undefined = people.get(a);
      const cb: number | undefined = people.get(b);
      return (cb === undefined ? 0 : cb) - (ca === undefined ? 0 : ca);
    });
    for (let i = 0; i < names.length && i < 4; i++) {
      const c: number | undefined = people.get(names[i]);
      out.push({ key: `p:${names[i]}`, label: names[i], count: c === undefined ? 0 : c });
    }
    return out;
  }

  private filteredDayEvents(): DigestEvent[] {
    const out: DigestEvent[] = [];
    for (let i = 0; i < this.events.length; i++) {
      const e: DigestEvent = this.events[i];
      let keep: boolean = true;
      if (this.dayFilter === 'star') {
        keep = this.isStar(e);
      } else if (this.dayFilter === 'items') {
        keep = this.eventHasCats(e, ['待办', '约定', '备忘']);
      } else if (this.dayFilter === 'idea') {
        keep = this.eventHasCats(e, ['灵感']);
      } else if (this.dayFilter === 'meeting') {
        keep = e.scene === '会议';
      } else if (this.dayFilter === 'media') {
        keep = e.scene === '媒体';
      } else if (this.dayFilter.startsWith('p:')) {
        keep = e.people.indexOf(this.dayFilter.substring(2)) >= 0;
      }
      if (keep) {
        out.push(e);
      }
    }
    out.sort((a: DigestEvent, b: DigestEvent): number => a.from - b.from);
    if (this.newestFirst) {
      out.reverse();
    }
    return out;
  }

  private dayLinesAsc(): TranscriptRow[] {
    return this.rows.slice().sort((a: TranscriptRow, b: TranscriptRow): number => a.startMs - b.startMs);
  }

  private notesOf(cat: string): StoredItem[] {
    const out: StoredItem[] = [];
    for (let i = 0; i < this.dayNotes.length; i++) {
      if (this.dayNotes[i].category === cat) {
        out.push(this.dayNotes[i]);
      }
    }
    return out;
  }

  private dateObj(day: string): Date {
    return new Date(`${day}T00:00:00`);
  }

  private exportBounds(): string[] {
    const today: string = MemoryStore.today();
    let from: string = this.day;
    let to: string = this.day;
    if (this.exportRange === 1) {
      from = DayDiary.weekStart(this.day);
      const wEnd: string = dateAdd(from, 6);
      to = wEnd > today ? today : wEnd;
    } else if (this.exportRange === 2) {
      const ym: string = this.day.substring(0, 7);
      from = `${ym}-01`;
      const y: number = parseInt(ym.substring(0, 4), 10);
      const m: number = parseInt(ym.substring(5, 7), 10);
      const last: number = new Date(y, m, 0).getDate();
      to = `${ym}-${pad2(last)}`;
      if (ym === today.substring(0, 7)) {
        to = today;
      }
    } else if (this.exportRange === 3) {
      from = this.exportFrom;
      to = this.exportTo;
      if (to < from) {
        const tmp: string = from;
        from = to;
        to = tmp;
      }
    }
    return [from, to];
  }

  private exportRangeLabel(): string {
    const b: string[] = this.exportBounds();
    return b[0] === b[1] ? this.dateCn(b[0]) : `${this.dateCn(b[0])} – ${this.dateCn(b[1])}`;
  }

  private toggleExportRange(i: number): void {
    this.exportRange = i;
    this.exportMsg = '';
    if (i === 3) {
      this.pickRangeStart();
    }
  }

  /** 原版自选范围用 RangePickerSheet：先选开始，再选结束（这里用系统日期选择器顺序两下）。 */
  private pickRangeStart(): void {
    const self = this;
    DatePickerDialog.show({
      start: new Date(2020, 0, 1),
      end: new Date(2035, 11, 31),
      selected: self.dateObj(self.exportFrom),
      onAccept: (v: DatePickerResult) => {
        const y: number = v.year !== undefined ? v.year : 2026;
        const mo: number = v.month !== undefined ? v.month : 0;
        const da: number = v.day !== undefined ? v.day : 1;
        self.exportFrom = `${y}-${pad2(mo + 1)}-${pad2(da)}`;
        self.pickRangeEnd();
      }
    });
  }

  private pickRangeEnd(): void {
    const self = this;
    DatePickerDialog.show({
      start: new Date(2020, 0, 1),
      end: new Date(2035, 11, 31),
      selected: self.dateObj(self.exportTo),
      onAccept: (v: DatePickerResult) => {
        const y: number = v.year !== undefined ? v.year : 2026;
        const mo: number = v.month !== undefined ? v.month : 0;
        const da: number = v.day !== undefined ? v.day : 1;
        self.exportTo = `${y}-${pad2(mo + 1)}-${pad2(da)}`;
        if (self.exportTo < self.exportFrom) {
          const tmp: string = self.exportFrom;
          self.exportFrom = self.exportTo;
          self.exportTo = tmp;
        }
      }
    });
  }

  private async doExportShare(): Promise<void> {
    if (this.exportBusy) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const b: string[] = this.exportBounds();
    const from: string = b[0];
    const to: string = b[1];
    this.exportBusy = true;
    this.exportMsg = '正在生成…';
    try {
      if (!this.exportWithLines && DayDiary.buildMarkdown(ctx, from, to, false).trim() === '') {
        this.exportMsg = '这段时间没有内容';
      } else {
        const msg: string = await DayDiary.shareOrCopy(ctx, from, to, this.exportWithLines);
        this.exportMsg = msg;
        log('diary_export_ui', `${from}~${to}:${this.exportWithLines ? 1 : 0}:${msg}`);
      }
    } catch (e) {
      this.exportMsg = `导出失败：${e}`;
      log('diary_export_ui_error', `${e}`);
    }
    this.exportBusy = false;
  }

  private onDiarySyncToggle(on: boolean): void {
    const ctx = getContext() as common.UIAbilityContext;
    this.diaryCloudSync = on;
    Settings.saveDiaryCloudSync(ctx, on);
    this.diarySyncMsg = on
      ? '已开启：每晚自动备份成功后上传昨天和今天的日记到坚果云 Resound-Diary（一天一个文件，不含原话）'
      : '已关闭：日记只在本机，需要时手动导出';
    log('diary_sync_toggle', on ? 1 : 0);
  }

  private jumpToDay(d: string): void {
    this.byDay = true;
    this.selectDay(d);
  }

  // ---------- 对齐原版 DayDiary / ItemsScreens 的按天辅助 ----------

  private eventStartMs(e: DigestEvent): number {
    if (e.startMs !== undefined && e.startMs > 0) {
      return e.startMs;
    }
    if (e.from > 0 && e.from <= this.rows.length) {
      return this.rows[e.from - 1].startMs;
    }
    return 0;
  }

  private eventEndMs(e: DigestEvent): number {
    if (e.endMs !== undefined && e.endMs > (e.startMs !== undefined ? e.startMs : 0)) {
      return e.endMs;
    }
    if (e.to > 0 && e.to <= this.rows.length) {
      const r: TranscriptRow = this.rows[e.to - 1];
      return r.startMs + (r.durMs > 0 ? r.durMs : 0);
    }
    return this.eventStartMs(e);
  }

  private eventClockStr(e: DigestEvent): string {
    const ms: number = this.eventStartMs(e);
    return ms > 0 ? clock(ms) : '--:--';
  }

  private eventSummaryStr(e: DigestEvent): string {
    if (e.summary !== undefined && e.summary.trim() !== '') {
      return e.summary.trim();
    }
    if (e.points !== undefined && e.points.length > 0) {
      return e.points.join('；');
    }
    return '';
  }

  private eventCatsOf(e: DigestEvent): DiaryCatCount[] {
    const out: DiaryCatCount[] = [];
    for (let i = 0; i < this.items.length; i++) {
      const it: DigestItem = this.items[i];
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
    return out;
  }

  /** 按天时间线分组：时段内按事件开始时间排序（可倒序），同首页/原版 DayDiary。 */
  private dayEventGroups(): DiaryEventGroup[] {
    const list: DigestEvent[] = this.filteredDayEvents().slice();
    list.sort((a: DigestEvent, b: DigestEvent): number => this.eventStartMs(a) - this.eventStartMs(b));
    if (this.newestFirst) {
      list.reverse();
    }
    const out: DiaryEventGroup[] = [];
    for (let i = 0; i < list.length; i++) {
      const e: DigestEvent = list[i];
      const part: string = memPartOfDay(this.eventStartMs(e));
      let hit: number = -1;
      for (let g = 0; g < out.length; g++) {
        if (out[g].part === part) {
          hit = g;
          break;
        }
      }
      if (hit >= 0) {
        out[hit].events.push(e);
      } else {
        out.push({ part: part, events: [e] });
      }
    }
    return out;
  }

  private dayFilterLabel(): string {
    const opts: DiaryFilterOpt[] = this.dayFilterOptions();
    for (let i = 0; i < opts.length; i++) {
      if (opts[i].key === this.dayFilter) {
        return opts[i].label;
      }
    }
    return this.dayFilter;
  }

  private dayHasTodo(): boolean {
    return this.dayMentioned.length > 0 || this.dayDue.length > 0 || this.dayDone.length > 0;
  }

  private dayIsEmpty(): boolean {
    return this.events.length === 0 && !this.dayHasTodo() && this.dayNotes.length === 0 &&
      this.rows.length === 0 && !(this.review !== undefined && this.review.ok);
  }

  private reviewLead(): string {
    const rv: ReviewDoc | undefined = this.review;
    if (rv === undefined || !rv.ok) {
      return '';
    }
    for (let i = 0; i < rv.sections.length; i++) {
      const sec: ReviewSection = rv.sections[i];
      if (sec.title === '一句话' && sec.lines.length > 0) {
        for (let k = 0; k < sec.lines.length; k++) {
          if (sec.lines[k].text.trim() !== '') {
            return sec.lines[k].text.trim();
          }
        }
      }
    }
    return rv.brief.trim();
  }

  private tapReviewRegen(): void {
    if (this.reviewBusy) {
      return;
    }
    if (this.reviewConfirm) {
      this.reviewConfirm = false;
      if (this.reviewConfirmTimer >= 0) {
        clearTimeout(this.reviewConfirmTimer);
        this.reviewConfirmTimer = -1;
      }
      this.genReview();
      return;
    }
    this.reviewConfirm = true;
    this.reviewConfirmTimer = setTimeout(() => {
      this.reviewConfirm = false;
      this.reviewConfirmTimer = -1;
    }, 3000);
  }

  private reviewDayTitle(): string {
    const today: string = MemoryStore.today();
    const rel: string = this.day === today ? '今天' : (this.day === dateAdd(today, -1) ? '昨天' : (this.day === dateAdd(today, -2) ? '前天' : ''));
    const base: string = `${parseInt(this.day.substring(5, 7), 10)}月${parseInt(this.day.substring(8, 10), 10)}日 星期${this.weekdayLabel(this.day)}`;
    return rel !== '' ? `${rel} · ${base}` : base;
  }

  private reviewCopyText(): string {
    const rv: ReviewDoc | undefined = this.review;
    if (rv === undefined || !rv.ok) {
      return '';
    }
    const blocks: string[] = [];
    for (let i = 0; i < rv.sections.length; i++) {
      const sec: ReviewSection = rv.sections[i];
      const texts: string[] = [];
      for (let k = 0; k < sec.lines.length; k++) {
        if (sec.lines[k].text.trim() !== '') {
          texts.push(sec.lines[k].text.trim());
        }
      }
      if (texts.length === 0) {
        continue;
      }
      if (sec.title === '一句话') {
        blocks.push(texts.join('\n'));
      } else {
        blocks.push(`${sec.title}\n${texts.map((t: string): string => `· ${t}`).join('\n')}`);
      }
    }
    return blocks.length > 0 ? blocks.join('\n\n') : rv.brief.trim();
  }

  private async copyReviewText(): Promise<void> {
    const body: string = this.reviewCopyText();
    if (body === '') {
      return;
    }
    try {
      const data: pasteboard.PasteData = pasteboard.createData(pasteboard.MIMETYPE_TEXT_PLAIN, body);
      await pasteboard.getSystemPasteboard().setData(data);
      promptAction.showToast({ message: '回顾全文已复制' });
    } catch (e) {
      promptAction.showToast({ message: '复制失败' });
    }
  }

  private openNoteItem(it: StoredItem): void {
    // #230 对齐原版 ItemSheet：记忆笔记/提取项点开统一走条目详情抽屉。
    ItemSheetStore.open(it.day, it.content, it.id);
  }

  /** 原版 SearchButton 放大镜（18vp 圆 + 圆头斜柄，主题强调色）。 */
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

  private setByDayFromHeader(on: boolean): void {
    this.reviewSheetOpen = false;
    this.moreOpen = false;
    this.setByDay(on);
  }

  /** 原版 SearchButton：40vp 淡橙圆 + 18vp 放大镜。 */
  @Builder
  searchCircle() {
    Stack({ alignContent: Alignment.Center }) {
      Canvas(this.searchCtx)
        .width(18).height(18)
        .onReady(() => {
          this.drawSearchIcon();
        })
    }
    .width(40).height(40).backgroundColor(AppColors.primarySoft).borderRadius(20)
    .onClick(() => {
      router.pushUrl({ url: 'pages/SearchPage' }).catch((e: Error) => {
        log('memory_search_open_err', e.message);
      });
    })
  }

  /**
   * 原版记忆页 Header（ItemsScreens.kt）：大标题「记忆」 + 搜索圆钮 + 导出胶囊（按天时） + 按天/按类分段。
   * 去掉了旧副标题与「刷新」按钮（原版没有，切回/换日自动刷新）。
   */
  @Builder
  memoryHeader() {
    Row({ space: 8 }) {
      Text('记忆').fontSize(32).fontWeight(FontWeight.Bold).fontColor(AppColors.text)
        .padding({ left: 4, right: 4, top: 8, bottom: 8 }).layoutWeight(1)
      this.searchCircle()
      if (this.byDay) {
        Text('导出').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
          .backgroundColor(AppColors.primarySoft)
          .padding({ left: 14, right: 14, top: 7, bottom: 7 }).borderRadius(18)
          .onClick(() => {
            this.exportOpen = true;
            this.exportMsg = '';
          })
      }
      Row({ space: 0 }) {
        Text('按天').fontSize(13).fontWeight(FontWeight.Medium)
          .fontColor(this.byDay ? AppColors.primary : AppColors.sub)
          .backgroundColor(this.byDay ? AppColors.primarySoft : Color.Transparent)
          .padding({ left: 12, right: 12, top: 6, bottom: 6 }).borderRadius(15)
          .onClick(() => {
            this.setByDayFromHeader(true);
          })
        Text('按类').fontSize(13).fontWeight(FontWeight.Medium)
          .fontColor(!this.byDay ? AppColors.primary : AppColors.sub)
          .backgroundColor(!this.byDay ? AppColors.primarySoft : Color.Transparent)
          .padding({ left: 12, right: 12, top: 6, bottom: 6 }).borderRadius(15)
          .onClick(() => {
            this.setByDayFromHeader(false);
          })
      }
      .padding(3).backgroundColor(AppColors.card).borderRadius(18)
      .alignItems(VerticalAlign.Center)
    }
    .width('100%').alignItems(VerticalAlign.Center)
  }

  /** 原版 DatePickerStrip DayCell：周视图（带星期）/ 月历（无星期）共用。 */
  @Builder
  diaryDayCell(d: string, weekday: string) {
    Column() {
      if (weekday !== '') {
        Text(weekday).fontSize(12)
          .fontColor(this.isTodayDay(d) && this.day !== d ? AppColors.primary : AppColors.faint)
        Row().height(4)
      }
      Stack({ alignContent: Alignment.Center }) {
        Text(this.dayNum(d)).fontSize(15)
          .fontWeight(this.day === d || this.isTodayDay(d) ? 600 : FontWeight.Normal)
          .fontColor(this.day === d ? AppColors.onSelected
            : (this.isFutureDay(d) ? AppColors.faint : (this.isTodayDay(d) ? AppColors.primary : AppColors.text)))
      }
      .width(36).height(36).borderRadius(18)
      .backgroundColor(this.day === d ? AppColors.selected : Color.Transparent)
      Row().height(3)
      Row().width(4).height(4).borderRadius(2)
        .backgroundColor(this.isActiveDay(d) && this.day !== d ? AppColors.primary : Color.Transparent)
        .opacity(this.isActiveDay(d) && this.day !== d ? 0.7 : 1)
    }
    .width('14.28%').padding({ top: 3, bottom: 3 })
    .opacity(this.isFutureDay(d) ? 0.6 : 1)
    .onClick(() => {
      if (!this.isFutureDay(d)) {
        this.selectDay(d);
      }
    })
  }

  /** 原版 DatePickerStrip：月份标题点开月历；回到今天；‹ › 翻周/月，不超过今天；周一开始七天。 */
  @Builder
  dateStrip() {
    Column() {
      Row() {
        Row({ space: 4 }) {
          Text(this.stripMonthOpen ? this.monthLabel() : this.dayMonthLabel())
            .fontSize(16).fontWeight(600).fontColor(AppColors.text)
          Text('⌄').fontSize(16).fontColor(AppColors.faint)
            .rotate({ angle: this.stripMonthOpen ? 180 : 0 })
            .padding({ bottom: 4 })
        }
        .alignItems(VerticalAlign.Center)
        .onClick(() => {
          this.toggleStrip();
        })
        Blank()
        if (this.day !== MemoryStore.today()) {
          Text('回到今天').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
            .padding({ left: 8, right: 8, top: 4, bottom: 4 })
            .onClick(() => {
              this.stripMonthOpen = false;
              this.selectDay(MemoryStore.today());
            })
        }
        Text('‹').fontSize(20).fontColor(AppColors.sub).width(34).height(34)
          .textAlign(TextAlign.Center)
          .onClick(() => {
            this.stripPrev();
          })
        Text('›').fontSize(20).fontColor(this.canStripNext() ? AppColors.sub : AppColors.faint)
          .width(34).height(34).textAlign(TextAlign.Center)
          .onClick(() => {
            this.stripNext();
          })
      }
      .width('100%').padding({ left: 6, right: 6 }).alignItems(VerticalAlign.Center)
      Row().height(8)
      if (this.stripMonthOpen) {
        Row() {
          ForEach(['一', '二', '三', '四', '五', '六', '日'], (w: string) => {
            Text(w).fontSize(12).fontColor(AppColors.faint).textAlign(TextAlign.Center).layoutWeight(1)
          }, (w: string, i: number) => `mw_${i}_${w}`)
        }.width('100%')
        Row().height(4)
        Flex({ wrap: FlexWrap.Wrap }) {
          ForEach(this.monthCells(), (d: string, i: number) => {
            if (d === '') {
              Column().width('14.28%').height(55)
            } else {
              this.diaryDayCell(d, '')
            }
          }, (d: string, i: number) => `mc_${this.stripMonth}_${i}_${d}`)
        }.width('100%')
      } else {
        Row() {
          ForEach(this.diaryWeekDays(), (d: string, i: number) => {
            // 原版 WEEKDAYS 固定周一..周日
            this.diaryDayCell(d, ['一', '二', '三', '四', '五', '六', '日'][i]);
          }, (d: string, i: number) => `wd_${d}`)
        }.width('100%')
      }
    }
    .width('100%').padding({ left: 10, right: 10, top: 12, bottom: 12 })
    .backgroundColor(AppColors.card).borderRadius(22)
    .alignItems(HorizontalAlign.Start)
  }

  /** 原版 SectionTitle：headline（16 SemiBold）+ 可选计数 caption + 可点右侧小胶囊。 */
  @Builder
  memSectionTitle(title: string, tail: string) {
    Row({ space: 6 }) {
      Text(title).fontSize(16).fontWeight(600).fontColor(AppColors.text)
      if (tail !== '') {
        Text(tail).fontSize(12).fontColor(AppColors.faint)
      }
      Blank()
    }.width('100%').padding({ left: 4, right: 4, bottom: 8 }).alignItems(VerticalAlign.Center)
  }

  /** 原版 TimelineLine：左 58 时间、标题 + ★ + 分类 chip、两行摘要；点开全局事件详情抽屉。 */
  @Builder
  dayTimelineRow(e: DigestEvent) {
    Row({ space: 0 }) {
      Text(this.eventClockStr(e))
        .fontSize(13).fontWeight(FontWeight.Medium)
        .fontColor(e.scene === '媒体' ? AppColors.faint
          : (this.starKeys.indexOf(Stars.key(this.day, e.from, e.to)) >= 0 ? AppColors.primary : AppColors.sub))
        .width(58).padding({ top: 1 })
      Column({ space: 3 }) {
        Row({ space: 4 }) {
          Text(e.title).fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis }).layoutWeight(1)
          // 原话被手改过的标记（对齐原版 TodayScreen 时间线）
          if (e.transcriptEditedAt !== undefined && e.transcriptEditedAt > 0) {
            Text('原话已改').fontSize(11).fontColor(AppColors.primary).maxLines(1)
          }
          if (this.starKeys.indexOf(Stars.key(this.day, e.from, e.to)) >= 0) {
            Text('★').fontSize(11).fontColor(AppColors.primary)
          }
          ForEach(this.eventCatsOf(e), (c: DiaryCatCount) => {
            Text(c.count > 1 ? `${c.category} ${c.count}` : c.category)
              .fontSize(10).fontWeight(FontWeight.Medium).fontColor(memCatColor(c.category))
              .backgroundColor(memCatBg(c.category))
              .padding({ left: 6, right: 6, top: 1, bottom: 1 }).borderRadius(9).maxLines(1)
          }, (c: DiaryCatCount) => `${c.category}_${c.count}`)
        }.width('100%').alignItems(VerticalAlign.Center)
        if (this.eventSummaryStr(e) !== '') {
          Text(this.eventSummaryStr(e)).fontSize(12).fontColor(AppColors.sub).lineHeight(18)
            .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis }).width('100%')
        }
        if (this.memEnvLine(e) !== '') {
          Text(this.memEnvLine(e)).fontSize(11).fontColor(AppColors.faint).width('100%').lineHeight(16)
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
        }
      }.layoutWeight(1).alignItems(HorizontalAlign.Start)
    }
    .width('100%').padding({ left: 18, right: 18, top: 12, bottom: 12 })
    .alignItems(VerticalAlign.Top).opacity(e.scene === '媒体' ? 0.55 : 1)
    .onClick(() => {
      EventSheetStore.open(this.day, e.from, e.to);
    })
  }

  /**
   * 原版 DayDiary 时间线：标题 + OrderToggle 胶囊 + FilterChips + 按 partOfDay 分组；
   * 每组是一张 RsCard（首 22 上圆角、末 22 下圆角，行间 inset 左 76 右 18 的 0.5 分隔线）。
   */
  @Builder
  dayTimeline() {
    Column() {
      if (this.events.length > 0) {
        Row({ space: 6 }) {
          Text('时间线').fontSize(16).fontWeight(600).fontColor(AppColors.text)
          Text(this.filteredDayEvents().length === this.events.length
            ? `${this.events.length} 件事`
            : `${this.filteredDayEvents().length}/${this.events.length} 件`)
            .fontSize(12).fontColor(AppColors.faint)
          Blank()
          Row({ space: 4 }) {
            Text('↓').fontSize(13).fontWeight(600).fontColor(AppColors.primary)
              .rotate({ angle: this.newestFirst ? 180 : 0 })
            Text(this.newestFirst ? '新的在上' : '早的在上')
              .fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
          }
          .padding({ left: 12, right: 12, top: 6, bottom: 6 })
          .backgroundColor(AppColors.card).borderRadius(15)
          .alignItems(VerticalAlign.Center)
          .onClick(() => {
            this.newestFirst = !this.newestFirst;
          })
        }.width('100%').padding({ left: 4, right: 4, bottom: 8 }).alignItems(VerticalAlign.Center)
        Scroll() {
          Row({ space: 8 }) {
            ForEach(this.dayFilterOptions(), (o: DiaryFilterOpt) => {
              Text(`${o.label} ${o.count}`).fontSize(12).fontWeight(FontWeight.Medium)
                .fontColor(this.dayFilter === o.key ? AppColors.onSelected : AppColors.sub)
                .backgroundColor(this.dayFilter === o.key ? AppColors.selected : AppColors.card)
                .padding({ left: 12, right: 12, top: 6, bottom: 6 }).borderRadius(16)
                .onClick(() => {
                  this.dayFilter = o.key;
                })
            }, (o: DiaryFilterOpt) => `df_${o.key}_${o.label}_${o.count}_${this.dayFilter === o.key ? 1 : 0}`)
          }
        }
        .scrollable(ScrollDirection.Horizontal).scrollBar(BarState.Off).align(Alignment.Start).width('100%')
        .margin({ bottom: 10 })
      }
      if (this.events.length > 0 && this.filteredDayEvents().length === 0) {
        Text(`这一天没有“${this.dayFilterLabel()}”的事`)
          .fontSize(13).fontColor(AppColors.faint).width('100%').padding({ left: 4, top: 4, bottom: 12 })
      } else {
        ForEach(this.dayEventGroups(), (g: DiaryEventGroup) => {
          Column() {
            Text(`${g.part} · ${g.events.length} 件`)
              .fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
              .width('100%').padding({ left: 4, top: 4, bottom: 8 })
            Column() {
              ForEach(g.events, (e: DigestEvent, idx: number) => {
                Column() {
                  this.dayTimelineRow(e)
                  if (idx < g.events.length - 1) {
                    Divider().color(AppColors.line).strokeWidth(0.5)
                      .margin({ left: 76, right: 18 })
                  }
                }
                .width('100%').backgroundColor(AppColors.card)
                .borderRadius({
                  topLeft: idx === 0 ? 22 : 0, topRight: idx === 0 ? 22 : 0,
                  bottomLeft: idx === g.events.length - 1 ? 22 : 0,
                  bottomRight: idx === g.events.length - 1 ? 22 : 0
                })
                .padding({ top: idx === 0 ? 4 : 0, bottom: idx === g.events.length - 1 ? 4 : 0 })
              }, (e: DigestEvent, idx: number) =>
                `tl_${this.day}_${this.listRev}_${idx}_${e.from}_${e.to}_${this.newestFirst ? 1 : 0}_${this.dayFilter}_${e.title}_${e.transcriptEditedAt !== undefined ? e.transcriptEditedAt : 0}`)
            }.width('100%')
          }
          .width('100%').padding({ bottom: 16 }).alignItems(HorizontalAlign.Start)
        }, (g: DiaryEventGroup) => `dg_${this.day}_${this.listRev}_${g.part}_${g.events.length}_${this.newestFirst ? 1 : 0}_${this.dayFilter}`)
      }
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  /** 原版 ItemRow 的 meta：到期友好时间 · 对方（不含「我」）· 何时提到。 */
  private dayTaskMeta(t: TodoItem): string {
    const bits: string[] = [];
    if (t.due !== '') {
      bits.push(memFriendlyDue(t.due));
    }
    if (t.who !== '' && t.who !== '我') {
      bits.push(t.who);
    }
    if (t.createdAt > 0) {
      bits.push(`${memStamp(t.createdAt)} 提到`);
    }
    return bits.join(' · ');
  }

  /** 原版 meta 着色：完成/无到期 faint，过期 danger，24 小时内 amber，更远 primary。 */
  private dayTaskMetaColor(t: TodoItem): Resource {
    if (t.done || t.due === '') {
      return AppColors.faint;
    }
    const dueMs: number = memDueMs(t.due);
    if (dueMs <= 0) {
      return AppColors.faint;
    }
    const left: number = dueMs + (hasClock(t.due) ? 0 : 86400000) - Date.now();
    if (left < 0) {
      return AppColors.danger;
    }
    if (left < 86400000) {
      return AppColors.amber;
    }
    return AppColors.primary;
  }

  /** 按天待办行：对齐原版 DayDiary → ItemRow（点整行查看/编辑；勾选圈自己开关，互不误触）。 */
  @Builder
  dayTaskRow(t: TodoItem) {
    Row({ space: 14 }) {
      if (t.category !== '约定' || t.done) {
        Stack({ alignContent: Alignment.Center }) {
          if (t.done) {
            Text('✓').fontSize(13).fontWeight(FontWeight.Bold).fontColor(Color.White)
          }
        }
        .width(22).height(22).borderRadius(11).margin({ top: 1 })
        .backgroundColor(t.done ? AppColors.success : Color.Transparent)
        .borderWidth(t.done ? 0 : 1.5).borderColor(AppColors.faint)
        .onClick(() => {
          this.toggleDone(t);
        })
      }
      Column({ space: 6 }) {
        Text(t.content).fontSize(15).lineHeight(21).width('100%')
          .maxLines(3).textOverflow({ overflow: TextOverflow.Ellipsis })
          .fontColor(t.done ? AppColors.faint : AppColors.text)
          .decoration({ type: t.done ? TextDecorationType.LineThrough : TextDecorationType.None })
        Row() {
          Text(t.category === '待办' && t.kind !== '' ? `待办 · ${t.kind}` : t.category)
            .fontSize(12).lineHeight(16).fontWeight(FontWeight.Medium)
            .fontColor(memCatColor(t.category)).backgroundColor(memCatBg(t.category))
            .padding({ left: 9, right: 9, top: 3, bottom: 3 }).borderRadius(11).maxLines(1)
          if (!t.done && t.doneHint !== '') {
            Text('可能做完了').fontSize(12).lineHeight(16).fontWeight(FontWeight.Medium)
              .fontColor(AppColors.success).backgroundColor(AppColors.successSoft)
              .padding({ left: 8, right: 8, top: 2, bottom: 2 }).borderRadius(10)
              .margin({ left: 6 }).maxLines(1)
          }
          if (this.dayTaskMeta(t) !== '') {
            Text(this.dayTaskMeta(t)).fontSize(12).lineHeight(16)
              .fontColor(this.dayTaskMetaColor(t)).maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
              .layoutWeight(1).margin({ left: 8 })
          }
        }
        .width('100%').alignItems(VerticalAlign.Center)
      }
      .layoutWeight(1).alignItems(HorizontalAlign.Start)
      .onClick(() => {
        ItemSheetStore.open(t.day !== '' ? t.day : this.day, t.content, t.id);
      })
    }
    .width('100%').padding({ left: 16, right: 16, top: 13, bottom: 13 })
    .alignItems(VerticalAlign.Top)
  }

  /** 待办组：组标题 `$name · $n`；卡片内可勾选、点行查看编辑，行间 inset 左 52 分隔线。 */
  @Builder
  dayTaskGroup(title: string, list: TodoItem[]) {
    if (list.length > 0) {
      Text(`${title} · ${list.length}`)
        .fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.faint)
        .width('100%').padding({ left: 16, right: 16, top: 12, bottom: 2 })
      ForEach(list, (t: TodoItem, idx: number) => {
        Column() {
          if (idx > 0) {
            Divider().color(AppColors.line).strokeWidth(0.5).margin({ left: 52, right: 16 })
          }
          this.dayTaskRow(t)
        }.width('100%')
      }, (t: TodoItem, idx: number) =>
        `dt_${title}_${t.id}_${t.done ? 1 : 0}_${t.due}_${t.who}_${t.kind}_${t.content}_${t.doneHint}`)
    }
  }

  @Builder
  dayTaskSection() {
    if (this.dayHasTodo()) {
      Column() {
        this.memSectionTitle('待办', '')
        Column() {
          if (this.dayMentioned.length > 0) {
            this.dayTaskGroup('当天提到', this.dayMentioned)
          }
          if (this.dayDue.length > 0) {
            if (this.dayMentioned.length > 0) {
              Divider().width('100%').color(AppColors.line).strokeWidth(0.5)
            }
            this.dayTaskGroup('当天到期', this.dayDue)
          }
          if (this.dayDone.length > 0) {
            if (this.dayMentioned.length > 0 || this.dayDue.length > 0) {
              Divider().width('100%').color(AppColors.line).strokeWidth(0.5)
            }
            this.dayTaskGroup('当天完成', this.dayDone)
          }
        }
        .width('100%').padding({ top: 2, bottom: 2 })
        .backgroundColor(AppColors.card).borderRadius(22)
      }
      .width('100%').padding({ bottom: 16 }).alignItems(HorizontalAlign.Start)
    }
  }

  /** 原版按笔记分类：每类 SectionTitle（分类 + N 条）+ 一张 RsCard，ItemRow 不可勾选、行间 inset 18。 */
  @Builder
  dayNoteSection() {
    if (this.dayNotes.length > 0) {
      Column() {
        ForEach(DIARY_NOTE_CATS, (cat: string) => {
          if (this.notesOf(cat).length > 0) {
            Column() {
              this.memSectionTitle(cat, `${this.notesOf(cat).length} 条`)
              Column() {
                ForEach(this.notesOf(cat), (it: StoredItem, idx: number) => {
                  Column() {
                    if (idx > 0) {
                      Divider().color(AppColors.line).strokeWidth(0.5).margin({ left: 18, right: 18 })
                    }
                    Column({ space: 6 }) {
                      Text(it.content).fontSize(15).fontColor(AppColors.text).width('100%').lineHeight(21)
                      Row({ space: 6 }) {
                        Text(it.category).fontSize(10).fontWeight(FontWeight.Medium)
                          .fontColor(memCatColor(it.category)).backgroundColor(memCatBg(it.category))
                          .padding({ left: 7, right: 7, top: 2, bottom: 2 }).borderRadius(9).maxLines(1)
                        if (it.who !== undefined && it.who.trim() !== '') {
                          Text(it.who.trim()).fontSize(12).fontColor(AppColors.faint).maxLines(1)
                        }
                        Blank()
                      }.width('100%').alignItems(VerticalAlign.Center)
                    }
                    .width('100%').padding({ left: 16, right: 16, top: 12, bottom: 12 })
                    .alignItems(HorizontalAlign.Start)
                    .onClick(() => {
                      this.openNoteItem(it);
                    })
                  }.width('100%')
                }, (it: StoredItem, idx: number) => `dn_${cat}_${it.id}_${idx}`)
              }
              .width('100%').padding({ top: 2, bottom: 6 }).backgroundColor(AppColors.card).borderRadius(22)
            }
            .width('100%').padding({ bottom: 16 }).alignItems(HorizontalAlign.Start)
          }
        }, (cat: string) => `dnc_${cat}_${this.notesOf(cat).length}`)
      }.width('100%').alignItems(HorizontalAlign.Start)
    }
  }

  /**
   * 原版 LinesHeader + LineRow：白卡「原话」+ N 句 + 去原话页胶囊 + ›（展开 rotate 90）；
   * 展开后每句左 44 时间列 + 说话人（我 accent / 其他 sub）+ 正文，行距底部 12。
   */
  @Builder
  dayLinesSection() {
    if (this.rows.length > 0) {
      Column() {
        Row({ space: 8 }) {
          Text('原话').fontSize(15).fontWeight(600).fontColor(AppColors.text)
          Text(`${this.rows.length} 句`).fontSize(13).fontColor(AppColors.faint)
          Blank()
          Text('去原话页').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
            .backgroundColor(AppColors.primarySoft)
            .padding({ left: 10, right: 10, top: 4, bottom: 4 }).borderRadius(14)
            .onClick(() => {
              this.selectCat(9);
            })
          Text('›').fontSize(20).fontColor(AppColors.faint)
            .rotate({ angle: this.linesOpen ? 90 : 0 })
        }
        .width('100%').padding({ left: 18, right: 18, top: 14, bottom: 14 })
        .backgroundColor(AppColors.card).borderRadius(22)
        .alignItems(VerticalAlign.Center)
        .onClick(() => {
          this.linesOpen = !this.linesOpen;
        })
        if (this.linesOpen) {
          Column() {
            ForEach(this.dayLinesAsc(), (r: TranscriptRow) => {
              Row({ space: 4 }) {
                Text(clock(r.startMs)).fontSize(12).fontColor(AppColors.faint).width(44).padding({ top: 2 })
                Column({ space: 1 }) {
                  Text(this.rowSpk(r)).fontSize(12).fontWeight(FontWeight.Medium)
                    .fontColor(this.rowSpk(r) === '我' ? AppColors.primary : AppColors.sub)
                    .width('100%')
                  Text(r.text).fontSize(15).fontColor(AppColors.text).lineHeight(21).width('100%')
                }.layoutWeight(1).alignItems(HorizontalAlign.Start)
              }
              .width('100%').padding({ bottom: 12 }).alignItems(VerticalAlign.Top)
            }, (r: TranscriptRow) => `dl_${r.id}`)
          }
          .width('100%').padding({ left: 8, right: 8, top: 14 })
        }
      }.width('100%').padding({ bottom: 16 }).alignItems(HorizontalAlign.Start)
    }
  }

  @Builder
  exportPanel() {
    Column({ space: 0 }) {
      // 原版 DayDiary.kt ExportSheet：大标题 + 副标题
      Text('导出日记').fontSize(20).fontWeight(FontWeight.Bold).fontColor(AppColors.text).width('100%')
      Text('生成 Markdown 文件，可以发到微信、存进笔记软件').fontSize(12).fontColor(AppColors.faint)
        .width('100%').padding({ top: 4, bottom: 14 })
      // RsCard：范围 / 范围值 / 分隔线 / 附上原话 / 分享
      Column({ space: 0 }) {
        Text('范围').fontSize(11).fontWeight(FontWeight.Medium).fontColor(AppColors.faint).width('100%')
        Row({ space: 8 }) {
          ForEach(['这一天', '这一周', '这个月', '自选'], (l: string, i: number) => {
            Text(l).fontSize(12).fontWeight(FontWeight.Medium)
              .fontColor(this.exportRange === i ? AppColors.onSelected : AppColors.sub)
              .backgroundColor(this.exportRange === i ? AppColors.selected : AppColors.cardSoft)
              .textAlign(TextAlign.Center).height(34).layoutWeight(1).borderRadius(17)
              .onClick(() => {
                this.toggleExportRange(i);
              })
          }, (l: string, i: number) => `er_${i}_${l}`)
        }.width('100%').padding({ top: 8 })
        Text(this.exportRangeLabel()).fontSize(14).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
          .width('100%').padding({ top: 12 })
          .onClick(() => {
            if (this.exportRange === 3) {
              this.pickRangeStart();
            }
          })
        if (this.exportRange === 3) {
          Text('点日期可重新选择起止').fontSize(10).fontColor(AppColors.primary).width('100%').padding({ top: 3 })
        }
        Divider().color(AppColors.line).strokeWidth(0.5).margin({ top: 14, bottom: 12 })
        Row({ space: 10 }) {
          Column({ space: 2 }) {
            Text('附上原话').fontSize(14).fontColor(AppColors.text)
            Text('每天末尾附当天全部原话，文件会长很多').fontSize(10).fontColor(AppColors.faint).lineHeight(14)
          }.layoutWeight(1).alignItems(HorizontalAlign.Start)
          Toggle({ type: ToggleType.Switch, isOn: this.exportWithLines })
            .selectedColor(AppColors.primary)
            .width(50).height(30)
            .onChange((on: boolean) => {
              this.exportWithLines = on;
            })
        }.width('100%').alignItems(VerticalAlign.Center)
        Button(this.exportBusy ? '正在生成…' : '分享').width('100%').height(44).fontSize(15).fontWeight(FontWeight.Medium)
          .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(22).margin({ top: 16 })
          .enabled(!this.exportBusy)
          .onClick(() => {
            this.doExportShare();
          })
        if (this.exportMsg !== '') {
          Text(this.exportMsg).fontSize(11)
            .fontColor(this.exportMsg.includes('没有') || this.exportMsg.includes('失败') ? AppColors.danger : AppColors.success)
            .width('100%').padding({ top: 8 })
        }
      }
      .width('100%').padding({ left: 18, right: 18, top: 16, bottom: 18 })
      .backgroundColor(AppColors.card).borderRadius(18).alignItems(HorizontalAlign.Start)

      // 云端同步（保留原有能力）：单独一张卡，不挤进导出参数卡
      Column({ space: 8 }) {
        Row({ space: 8 }) {
          Column({ space: 1 }) {
            Text('每晚同步到坚果云').fontSize(14).fontColor(AppColors.text)
            Text('自动备份成功后上传日记到 Resound-Diary，一天一个文件，不含原话（默认关）')
              .fontSize(10).fontColor(AppColors.faint).lineHeight(14)
          }.layoutWeight(1).alignItems(HorizontalAlign.Start)
          Toggle({ type: ToggleType.Switch, isOn: this.diaryCloudSync })
            .selectedColor(AppColors.primary)
            .width(50).height(30)
            .onChange((on: boolean) => {
              this.onDiarySyncToggle(on);
            })
        }.width('100%').alignItems(VerticalAlign.Top)
        if (this.diarySyncMsg !== '') {
          Text(this.diarySyncMsg).fontSize(10).fontColor(AppColors.sub).width('100%').lineHeight(15)
        }
      }
      .width('100%').padding({ left: 18, right: 18, top: 16, bottom: 16 }).margin({ top: 22 })
      .backgroundColor(AppColors.card).borderRadius(18).alignItems(HorizontalAlign.Start)
    }
    .width('100%').alignItems(HorizontalAlign.Start)
  }

  /** 原版 ReviewLead：淡橙卡，展示当天回顾一句话/首条 + 查看完整回顾 + 3 秒防误触重新生成。 */
  @Builder
  reviewLeadCard() {
    Column({ space: 0 }) {
      Row({ space: 4 }) {
        Text('当天回顾').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
        if (this.review !== undefined && this.review.ok) {
          Text(`· ${clock(this.review.at)} 生成`).fontSize(12).fontColor(AppColors.faint)
        }
        Blank()
      }.width('100%').alignItems(VerticalAlign.Center)
      Row().height(6)
      Text(this.reviewLead() !== '' ? this.reviewLead() : '这一天有你留下的事，点开看完整回顾。')
        .fontSize(16).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
        .width('100%').lineHeight(22)
      Row().height(10)
      Row({ space: 0 }) {
        Text('查看完整回顾 ›').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
          .layoutWeight(1)
          .onClick(() => {
            this.reviewSheetOpen = true;
          })
        Text(this.reviewBusy ? '正在生成…' : (this.reviewConfirm ? '再点确认重生成' : '重新生成'))
          .fontSize(12).fontWeight(FontWeight.Medium)
          .fontColor(this.reviewConfirm ? AppColors.danger : AppColors.primary)
          .backgroundColor(AppColors.card)
          .padding({ left: 12, right: 12, top: 6, bottom: 6 }).borderRadius(15)
          .onClick(() => {
            this.tapReviewRegen();
          })
      }.width('100%').alignItems(VerticalAlign.Center)
      if (this.reviewMsg !== '') {
        Row().height(8)
        Text(this.reviewMsg).fontSize(12)
          .fontColor(this.reviewMsg.includes('失败') || this.reviewMsg.includes('没有') ? AppColors.danger : AppColors.sub)
          .width('100%').lineHeight(16)
      }
    }
    .width('100%').padding({ left: 18, right: 18, top: 16, bottom: 16 })
    .backgroundColor(AppColors.primarySoft).borderRadius(22)
    .alignItems(HorizontalAlign.Start)
  }

  /** 原版 MakeReview：有事件但还没有可用回顾时，提供“现在先生成一版”。 */
  @Builder
  makeReviewCard() {
    Row({ space: 10 }) {
      Column({ space: 3 }) {
        Text('这天还没有回顾').fontSize(15).fontWeight(600).fontColor(AppColors.text)
        Text(this.reviewMsg !== '' ? this.reviewMsg
          : (this.isTodayDay(this.day) ? '每晚会自动生成，也可以现在先生成一版' : '可以现在补生成'))
          .fontSize(12).fontColor(AppColors.sub).lineHeight(16)
      }.layoutWeight(1).alignItems(HorizontalAlign.Start)
      Text(this.reviewBusy ? '正在生成…' : '生成回顾')
        .fontSize(13).fontWeight(FontWeight.Medium)
        .fontColor(this.reviewBusy ? AppColors.primary : AppColors.onAccent)
        .backgroundColor(this.reviewBusy ? AppColors.card : AppColors.primary)
        .padding({ left: 14, right: 14, top: 8, bottom: 8 }).borderRadius(18)
        .onClick(() => {
          if (!this.reviewBusy) {
            this.genReview();
          }
        })
    }
    .width('100%').padding({ left: 18, right: 18, top: 16, bottom: 16 })
    .backgroundColor(AppColors.primarySoft).borderRadius(22)
    .alignItems(VerticalAlign.Center)
  }

  // ===================== #285 按天 LazyForEach（对齐原版 DayDiary.kt 的 LazyColumn） =====================
  /** 事件的环境音行延迟到 item 真正可见时再算，并缓存在行上；切日不再为屏外几十条事件扫环境音。 */
  private diaryEnvOf(row: DiaryLazyRow): string {
    if (!row.envDone) {
      row.envDone = true;
      if (row.event !== undefined) {
        row.envLine = this.memEnvLine(row.event);
      }
    }
    return row.envLine;
  }

  /**
   * 把当天的日记拆成扁平懒加载行：回顾 / 卡片各一项，时间线标题一项、每个时段标题一项、
   * 每件事一项、待办一项、每个笔记分类一项、原话头一项、每句原话一项。
   * 对齐原版 LazyListScope.dayDiary：日期切换只重建当前屏内可见的几项，不再把几十件事、
   * 上千句原话一次性塞进一个 Scroll+Column。
   */
  private rebuildDiaryRows(): void {
    const t0: number = Date.now();
    const rows: DiaryLazyRow[] = [];
    const day: string = this.day;
    if (this.isTodoMode()) {
      this.diaryDs.setRows(rows);
      return;
    }
    if (this.dayIsEmpty()) {
      rows.push(new DiaryLazyRow('empty', `de_${day}`, day));
    }
    rows.push(new DiaryLazyRow('strip', 'dstrip', day));
    if (this.review !== undefined && this.review.ok) {
      rows.push(new DiaryLazyRow('review', `dreview_${day}`, day));
    } else if (this.events.length > 0) {
      rows.push(new DiaryLazyRow('makeReview', `dmake_${day}`, day));
    }
    rows.push(new DiaryLazyRow('cards', `dcards_${day}`, day));
    const opts: DiaryFilterOpt[] = this.dayFilterOptions();
    this.diaryFilterOpts = opts;
    const shown: DigestEvent[] = this.filteredDayEvents();
    this.diaryFilteredN = shown.length;
    if (this.events.length > 0) {
      rows.push(new DiaryLazyRow('tlHead', `dhead_${day}_${this.dayFilter}_${this.newestFirst ? 1 : 0}`, day));
      if (shown.length === 0) {
        const emptyRow = new DiaryLazyRow('tlEmpty', `dempty_${day}_${this.dayFilter}`, day);
        emptyRow.label = this.dayFilterLabel();
        rows.push(emptyRow);
      } else {
        const groups: DiaryEventGroup[] = this.dayEventGroups();
        for (let gi = 0; gi < groups.length; gi++) {
          const g: DiaryEventGroup = groups[gi];
          const gh = new DiaryLazyRow('tlGroup', `dgrp_${day}_${this.dayFilter}_${gi}_${g.part}`, day);
          gh.part = g.part;
          gh.count = g.events.length;
          rows.push(gh);
          for (let ei = 0; ei < g.events.length; ei++) {
            const e: DigestEvent = g.events[ei];
            const r = new DiaryLazyRow('tlEvent',
              `devt_${day}_${this.dayFilter}_${this.newestFirst ? 1 : 0}_${gi}_${ei}_${e.from}_${e.to}`, day);
            r.event = e;
            r.first = ei === 0;
            r.last = ei === g.events.length - 1;
            r.clockStr = this.eventClockStr(e);
            r.title = e.title;
            r.media = e.scene === '媒体';
            r.starred = this.starKeys.indexOf(Stars.key(day, e.from, e.to)) >= 0;
            r.edited = e.transcriptEditedAt !== undefined && e.transcriptEditedAt > 0;
            r.summary = this.eventSummaryStr(e);
            r.cats = this.eventCatsOf(e);
            rows.push(r);
          }
        }
      }
    }
    if (this.dayMentioned.length > 0 || this.dayDue.length > 0 || this.dayDone.length > 0) {
      rows.push(new DiaryLazyRow('todo', `dtodo_${day}`, day));
    }
    if (this.dayNotes.length > 0) {
      rows.push(new DiaryLazyRow('notes', `dnotes_${day}`, day));
    }
    if (this.rows.length > 0) {
      const head = new DiaryLazyRow('linesHead', `dlhead_${day}_${this.linesOpen ? 1 : 0}`, day);
      head.first = this.linesOpen;
      head.count = this.rows.length;
      rows.push(head);
      if (this.linesOpen) {
        const asc: TranscriptRow[] = this.dayLinesAsc();
        for (let i = 0; i < asc.length; i++) {
          const lr = new DiaryLazyRow('line', `dline_${day}_${asc[i].id}`, day);
          lr.line = asc[i];
          lr.first = i === 0;
          lr.last = i === asc.length - 1;
          lr.lineTime = clock(asc[i].startMs);
          lr.lineWho = this.rowSpk(asc[i]);
          lr.text = asc[i].text;
          rows.push(lr);
        }
      }
    }
    rows.push(new DiaryLazyRow('tail', `dtail_${day}`, day));
    this.diaryDs.setRows(rows);
    log('memory_day_rows', `${day}:rows=${rows.length}:filtered=${shown.length}:${Date.now() - t0}ms`);
  }

  @Builder
  dayTimelineHead() {
    Column() {
      if (this.events.length > 0) {
        Row({ space: 6 }) {
          Text('时间线').fontSize(16).fontWeight(600).fontColor(AppColors.text)
          Text(this.diaryFilteredN === this.events.length
            ? `${this.events.length} 件事`
            : `${this.diaryFilteredN}/${this.events.length} 件`)
            .fontSize(12).fontColor(AppColors.faint)
          Blank()
          Row({ space: 4 }) {
            Text('↓').fontSize(13).fontWeight(600).fontColor(AppColors.primary)
              .rotate({ angle: this.newestFirst ? 180 : 0 })
            Text(this.newestFirst ? '新的在上' : '早的在上')
              .fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
          }
          .padding({ left: 12, right: 12, top: 6, bottom: 6 })
          .backgroundColor(AppColors.card).borderRadius(15)
          .alignItems(VerticalAlign.Center)
          .onClick(() => {
            this.newestFirst = !this.newestFirst;
            this.rebuildDiaryRows();
          })
        }.width('100%').padding({ left: 4, right: 4, bottom: 8 }).alignItems(VerticalAlign.Center)
        Scroll() {
          Row({ space: 8 }) {
            ForEach(this.diaryFilterOpts, (o: DiaryFilterOpt) => {
              Text(`${o.label} ${o.count}`).fontSize(12).fontWeight(FontWeight.Medium)
                .fontColor(this.dayFilter === o.key ? AppColors.onSelected : AppColors.sub)
                .backgroundColor(this.dayFilter === o.key ? AppColors.selected : AppColors.card)
                .padding({ left: 12, right: 12, top: 6, bottom: 6 }).borderRadius(16)
                .onClick(() => {
                  this.dayFilter = o.key;
                  this.rebuildDiaryRows();
                })
            }, (o: DiaryFilterOpt) => `df_${o.key}_${o.label}_${o.count}_${this.dayFilter === o.key ? 1 : 0}`)
          }
        }
        .scrollable(ScrollDirection.Horizontal).scrollBar(BarState.Off).align(Alignment.Start).width('100%')
        .margin({ bottom: 10 })
      }
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder
  dayLazyEventRow(row: DiaryLazyRow) {
    Column() {
      Row({ space: 0 }) {
        Text(row.clockStr)
          .fontSize(13).fontWeight(FontWeight.Medium)
          .fontColor(row.media ? AppColors.faint : (row.starred ? AppColors.primary : AppColors.sub))
          .width(58).padding({ top: 1 })
        Column({ space: 3 }) {
          Row({ space: 4 }) {
            Text(row.title).fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
              .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis }).layoutWeight(1)
            if (row.edited) {
              Text('原话已改').fontSize(11).fontColor(AppColors.primary).maxLines(1)
            }
            if (row.starred) {
              Text('★').fontSize(11).fontColor(AppColors.primary)
            }
            ForEach(row.cats, (c: DiaryCatCount) => {
              Text(c.count > 1 ? `${c.category} ${c.count}` : c.category)
                .fontSize(10).fontWeight(FontWeight.Medium).fontColor(memCatColor(c.category))
                .backgroundColor(memCatBg(c.category))
                .padding({ left: 6, right: 6, top: 1, bottom: 1 }).borderRadius(9).maxLines(1)
            }, (c: DiaryCatCount) => `${c.category}_${c.count}`)
          }.width('100%').alignItems(VerticalAlign.Center)
          if (row.summary !== '') {
            Text(row.summary).fontSize(12).fontColor(AppColors.sub).lineHeight(18)
              .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis }).width('100%')
          }
          if (this.diaryEnvOf(row) !== '') {
            Text(this.diaryEnvOf(row)).fontSize(11).fontColor(AppColors.faint).width('100%').lineHeight(16)
              .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
          }
        }.layoutWeight(1).alignItems(HorizontalAlign.Start)
      }
      .width('100%').padding({ left: 18, right: 18, top: 12, bottom: 12 })
      .alignItems(VerticalAlign.Top).opacity(row.media ? 0.55 : 1)
      .onClick(() => {
        const e = row.event;
        if (e !== undefined) {
          EventSheetStore.open(row.day, e.from, e.to);
        }
      })
      if (!row.last) {
        Divider().color(AppColors.line).strokeWidth(0.5).margin({ left: 76, right: 18 })
      }
    }
    .width('100%').backgroundColor(AppColors.card)
    .borderRadius({
      topLeft: row.first ? 22 : 0, topRight: row.first ? 22 : 0,
      bottomLeft: row.last ? 22 : 0, bottomRight: row.last ? 22 : 0
    })
    .padding({ top: row.first ? 4 : 0, bottom: row.last ? 4 : 0 })
    .margin({ bottom: row.last ? 16 : 0 })
  }

  @Builder
  dayLazyLinesHead(row: DiaryLazyRow) {
    Column() {
      Row({ space: 8 }) {
        Text('原话').fontSize(15).fontWeight(600).fontColor(AppColors.text)
        Text(`${row.count} 句`).fontSize(13).fontColor(AppColors.faint)
        Blank()
        Text('去原话页').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
          .backgroundColor(AppColors.primarySoft)
          .padding({ left: 10, right: 10, top: 4, bottom: 4 }).borderRadius(14)
          .onClick(() => {
            this.selectCat(9);
          })
        Text('›').fontSize(20).fontColor(AppColors.faint)
          .rotate({ angle: row.first ? 90 : 0 })
      }
      .width('100%').padding({ left: 18, right: 18, top: 14, bottom: 14 })
      .backgroundColor(AppColors.card).borderRadius(22)
      .alignItems(VerticalAlign.Center)
      .onClick(() => {
        this.linesOpen = !this.linesOpen;
        this.rebuildDiaryRows();
      })
    }.width('100%').padding({ bottom: row.first ? 0 : 16 }).alignItems(HorizontalAlign.Start)
  }

  @Builder
  dayLazyLineRow(row: DiaryLazyRow) {
    Column() {
      Row({ space: 4 }) {
        Text(row.lineTime).fontSize(12).fontColor(AppColors.faint).width(44).padding({ top: 2 })
        Column({ space: 1 }) {
          Text(row.lineWho).fontSize(12).fontWeight(FontWeight.Medium)
            .fontColor(row.lineWho === '我' ? AppColors.primary : AppColors.sub)
            .width('100%')
          Text(row.text).fontSize(15).fontColor(AppColors.text).lineHeight(21).width('100%')
        }.layoutWeight(1).alignItems(HorizontalAlign.Start)
      }
      .width('100%').padding({ bottom: 12 }).alignItems(VerticalAlign.Top)
    }
    .width('100%').padding({ left: 8, right: 8, top: row.first ? 14 : 0, bottom: row.last ? 16 : 0 })
  }

  @Builder
  dayLazyItem(row: DiaryLazyRow) {
    ListItem() {
      if (row.kind === 'empty') {
        Column({ space: 6 }) {
          Text(this.isTodayDay(row.day) ? '今天还没有整理出内容' : '这天没有记录')
            .fontSize(13).fontColor(AppColors.faint)
          Text(this.isTodayDay(row.day) ? '聊过的事会在整理后出现在这里' : '换一天看看，或回到今天')
            .fontSize(12).fontColor(AppColors.faint)
        }
        .width('100%').padding({ top: 60, bottom: 30 }).justifyContent(FlexAlign.Center)
        .alignItems(HorizontalAlign.Center)
      } else if (row.kind === 'strip') {
        Column() {
          this.dateStrip()
        }.width('100%').padding({ bottom: 16 })
      } else if (row.kind === 'review') {
        Column() {
          this.reviewLeadCard()
        }.width('100%').padding({ bottom: 16 })
      } else if (row.kind === 'makeReview') {
        Column() {
          this.makeReviewCard()
        }.width('100%').padding({ bottom: 16 })
      } else if (row.kind === 'cards') {
        this.dayCardsSection()
      } else if (row.kind === 'tlHead') {
        this.dayTimelineHead()
      } else if (row.kind === 'tlEmpty') {
        Text(`这一天没有“${row.label}”的事`)
          .fontSize(13).fontColor(AppColors.faint).width('100%').padding({ left: 4, top: 4, bottom: 12 })
      } else if (row.kind === 'tlGroup') {
        Text(`${row.part} · ${row.count} 件`)
          .fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
          .width('100%').padding({ left: 4, top: 4, bottom: 8 })
      } else if (row.kind === 'tlEvent') {
        this.dayLazyEventRow(row)
      } else if (row.kind === 'todo') {
        this.dayTaskSection()
      } else if (row.kind === 'notes') {
        this.dayNoteSection()
      } else if (row.kind === 'linesHead') {
        this.dayLazyLinesHead(row)
      } else if (row.kind === 'line') {
        this.dayLazyLineRow(row)
      } else if (row.kind === 'tail') {
        Row().height(24 + this.bottomPad)
      }
    }.width('100%')
  }

  @Builder
  dayDiaryView() {
    List({ space: 0, scroller: this.diaryScroller }) {
      LazyForEach(this.diaryDs, (row: DiaryLazyRow) => {
        this.dayLazyItem(row);
      }, (row: DiaryLazyRow) => row.key)
    }
    .layoutWeight(1).width('100%').scrollBar(BarState.Off)
    .cachedCount(3)
  }

  /** 原版 ReviewSheet：底部抽屉里的完整当天回顾（一句话 + 全部栏目 + 复制全文）。 */
  @Builder
  reviewOverlay() {
    Stack({ alignContent: Alignment.Bottom }) {
      Column()
        .width('100%').height('100%').backgroundColor('#99000000')
        .opacity(this.overlayA)
        .onClick(() => {
          this.closeOverlayAnimated('review');
        })
      Column() {
        Row() {
          Row().width(36).height(5).borderRadius(3).backgroundColor(AppColors.line)
        }.width('100%').justifyContent(FlexAlign.Center).padding({ top: 10, bottom: 8 })
        Row({ space: 8 }) {
          Text(`${this.reviewDayTitle()} · 当天回顾`).fontSize(12).fontWeight(FontWeight.Medium)
            .fontColor(AppColors.primary).layoutWeight(1)
          Text('收起').fontSize(13).fontColor(AppColors.sub)
            .padding({ left: 8, right: 8, top: 2, bottom: 2 })
            .clickEffect(AppMotion.press())
            .onClick(() => {
              this.closeOverlayAnimated('review');
            })
        }.width('100%').padding({ left: 20, right: 20, bottom: 10 }).alignItems(VerticalAlign.Center)
        Scroll() {
          Column() {
            if (this.review !== undefined && this.review.ok) {
              if (this.review.brief !== '') {
                Text(this.review.brief).fontSize(20).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
                  .width('100%').lineHeight(27).padding(14)
                  .backgroundColor(AppColors.primarySoft).borderRadius(22)
              }
              ForEach(this.review.sections, (sec: ReviewSection) => {
                if (sec.lines.length > 0 && sec.title !== '一句话') {
                  Column() {
                    Text(sec.title).fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
                      .width('100%').padding({ left: 4, bottom: 8 })
                    Column({ space: 10 }) {
                      ForEach(sec.lines, (ln: ReviewLine, i: number) => {
                        Row({ space: 10 }) {
                          Row().width(5).height(5).borderRadius(3)
                            .backgroundColor(sec.title === '要紧的' ? AppColors.primary : AppColors.faint)
                            .margin({ top: 8 })
                          Text(ln.text).fontSize(15).fontColor(AppColors.text).layoutWeight(1).lineHeight(21)
                        }.width('100%').alignItems(VerticalAlign.Top)
                      }, (ln: ReviewLine, i: number) => `rs_${sec.title}_${i}_${ln.text}`)
                    }
                    .width('100%').padding({ left: 16, right: 16, top: 12, bottom: 12 })
                    .backgroundColor(AppColors.card).borderRadius(22)
                  }.width('100%').padding({ top: 22 }).alignItems(HorizontalAlign.Start)
                }
              }, (sec: ReviewSection) => `rsec_${sec.title}_${sec.lines.length}`)
              Text(`生成于 ${clock(this.review.at)}`).fontSize(12).fontColor(AppColors.faint)
                .width('100%').padding({ top: 18, bottom: 10 })
            } else {
              Text(this.reviewMsg !== '' ? this.reviewMsg : '这一天还没有可查看的回顾。')
                .fontSize(14).fontColor(AppColors.faint).width('100%').padding({ top: 30, bottom: 30 })
              Text(this.reviewBusy ? '正在生成…' : '生成回顾')
                .fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
                .backgroundColor(AppColors.primarySoft)
                .padding({ left: 14, right: 14, top: 8, bottom: 8 }).borderRadius(18)
                .onClick(() => {
                  if (!this.reviewBusy) {
                    this.genReview();
                  }
                })
            }
            Row({ space: 10 }) {
              if (this.review !== undefined && this.review.ok) {
                Text('复制全文').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
                  .backgroundColor(AppColors.primarySoft)
                  .padding({ left: 14, right: 14, top: 8, bottom: 8 }).borderRadius(18)
                  .onClick(() => {
                    this.copyReviewText();
                  })
                Text('重新生成').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
                  .backgroundColor(AppColors.card)
                  .padding({ left: 14, right: 14, top: 8, bottom: 8 }).borderRadius(18)
                  .onClick(() => {
                    this.tapReviewRegen();
                  })
              }
              Blank()
            }.width('100%').padding({ top: 10, bottom: 30 })
          }.width('100%').padding({ left: 20, right: 20 }).alignItems(HorizontalAlign.Start)
        }
        .layoutWeight(1).width('100%').scrollBar(BarState.Off).align(Alignment.Top)
      }
      .width('100%').height('86%').backgroundColor(AppColors.bg)
      .borderRadius({ topLeft: 26, topRight: 26 })
      .translate({ y: this.overlayY })
      .onClick(() => {
      })
    }.width('100%').height('100%')
  }

  /** 原版导出为底部抽屉：不再内联挤压页面，保留原有四档范围/附原话/云同步逻辑。 */
  /** 原版 ReminderSheet：约定提醒（头一天晚上 + 开始前多久），和到期提醒走同一个通知通道。 */
  @Builder
  reminderOverlay() {
    Stack({ alignContent: Alignment.Bottom }) {
      Column()
        .width('100%').height('100%').backgroundColor('#99000000')
        .opacity(this.overlayA)
        .onClick(() => {
          this.closeOverlayAnimated('reminder');
        })
      Column() {
        Row() {
          Row().width(36).height(5).borderRadius(3).backgroundColor(AppColors.line)
        }.width('100%').justifyContent(FlexAlign.Center).padding({ top: 10, bottom: 8 })
        Scroll() {
          Column({ space: 10 }) {
            Text('约定提醒').fontSize(20).fontWeight(FontWeight.Bold).fontColor(AppColors.text).width('100%')
            Text('有时间的约定和待办会提前提醒你，和到期提醒走同一个地方（手机通知和推送通道）。')
              .fontSize(13).fontColor(AppColors.sub).lineHeight(20).width('100%')
            Row({ space: 8 }) {
              Column({ space: 3 }) {
                Text('头一天晚上提醒').fontSize(15).fontColor(AppColors.text).width('100%')
                Text('第二天有什么安排，前一晚先说一声').fontSize(12).fontColor(AppColors.faint).width('100%')
              }.layoutWeight(1).alignItems(HorizontalAlign.Start)
              Toggle({ type: ToggleType.Switch, isOn: this.reminderEvening })
                .selectedColor(AppColors.primary)
                .width(50).height(30)
                .onChange((on: boolean) => {
                  if (on !== this.reminderEvening) {
                    this.setReminderEvening(on);
                  }
                })
            }.width('100%').padding({ top: 6, bottom: 2 }).alignItems(VerticalAlign.Center)
            if (this.reminderEvening) {
              Row({ space: 8 }) {
                ForEach([20, 21, 22], (h: number) => {
                  Text(`${h}:00`).fontSize(13).fontWeight(FontWeight.Medium)
                    .fontColor(this.reminderHour === h ? AppColors.onSelected : AppColors.sub)
                    .backgroundColor(this.reminderHour === h ? AppColors.selected : AppColors.card)
                    .padding({ left: 14, right: 14, top: 7, bottom: 7 }).borderRadius(15)
                    .onClick(() => {
                      this.setReminderHour(h);
                    })
                }, (h: number) => `rh_${h}_${this.reminderHour}`)
              }.width('100%')
            }
            Text('开始前').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub).width('100%')
              .padding({ top: 4 })
            Flex({ wrap: FlexWrap.Wrap }) {
              ForEach([{ min: 0, label: '不提醒' }, { min: 15, label: '15 分钟' }, { min: 30, label: '30 分钟' },
                { min: 60, label: '1 小时' }, { min: 120, label: '2 小时' }], (o: ReminderLeadOpt) => {
                  Text(o.label).fontSize(13).fontWeight(FontWeight.Medium)
                    .fontColor(this.reminderLead === o.min ? AppColors.onSelected : AppColors.sub)
                    .backgroundColor(this.reminderLead === o.min ? AppColors.selected : AppColors.card)
                    .padding({ left: 14, right: 14, top: 7, bottom: 7 }).borderRadius(15)
                    .margin({ right: 8, bottom: 8 })
                    .onClick(() => {
                      this.setReminderLead(o.min);
                    })
                }, (o: ReminderLeadOpt) => `rl_${o.min}_${this.reminderLead}`)
            }.width('100%')
            Text('只定了哪天、没定几点的，只在头一天晚上提醒。').fontSize(12).fontColor(AppColors.faint).width('100%')
            Text('完成').fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.onAccent)
              .textAlign(TextAlign.Center).height(44).width('100%')
              .backgroundColor(AppColors.primary).borderRadius(22)
              .margin({ top: 8, bottom: 24 })
              .clickEffect(AppMotion.press())
              .onClick(() => {
                this.closeOverlayAnimated('reminder');
              })
          }.width('100%').padding({ left: 20, right: 20, top: 4 }).alignItems(HorizontalAlign.Start)
        }
        .layoutWeight(1).width('100%').scrollBar(BarState.Off).align(Alignment.Top)
      }
      .width('100%').height('62%').backgroundColor(AppColors.bg)
      .borderRadius({ topLeft: 26, topRight: 26 })
      .translate({ y: this.overlayY })
      .onClick(() => {
      })
    }.width('100%').height('100%')
  }

  @Builder
  exportOverlay() {
    Stack({ alignContent: Alignment.Bottom }) {
      Column()
        .width('100%').height('100%').backgroundColor('#99000000')
        .opacity(this.overlayA)
        .onClick(() => {
          this.closeOverlayAnimated('export');
        })
      Column() {
        Row() {
          Row().width(36).height(5).borderRadius(3).backgroundColor(AppColors.line)
        }.width('100%').justifyContent(FlexAlign.Center).padding({ top: 10, bottom: 8 })
        Scroll() {
          Column() {
            this.exportPanel()
          }.width('100%').padding({ left: 20, right: 20, top: 4, bottom: 34 })
        }
        .layoutWeight(1).width('100%').scrollBar(BarState.Off).align(Alignment.Top)
      }
      .width('100%').height('86%').backgroundColor(AppColors.bg)
      .borderRadius({ topLeft: 26, topRight: 26 })
      .translate({ y: this.overlayY })
      .onClick(() => {
      })
    }.width('100%').height('100%')
  }

  /** 原版 Capsules：按类前 7 个原版分类；旧工具（整理/待办/原文/文档/专题）收进「更多」不动原路由映射。 */
  @Builder
  catCaps() {
    Scroll() {
      Row({ space: 8 }) {
        ForEach(this.catLabels().slice(0, 7), (l: string, i: number) => {
          Text(l).fontSize(13).fontWeight(FontWeight.Medium)
            .fontColor(this.cat === i ? AppColors.onSelected : AppColors.sub)
            .backgroundColor(this.cat === i ? AppColors.selected : AppColors.card)
            .padding({ left: 16, right: 16, top: 8, bottom: 8 }).borderRadius(19)
            .animation(AppMotion.colorParam())
            .clickEffect(AppMotion.press())
            .onClick(() => {
              this.selectCat(i);
            })
        }, (l: string, i: number) => `cat_${i}_${l}`)
        Text(this.cat >= 7 ? `${this.catLabels()[this.cat]} ▾` : '更多 ▾')
          .fontSize(13).fontWeight(FontWeight.Medium)
          .fontColor(this.cat >= 7 ? AppColors.onSelected : AppColors.sub)
          .backgroundColor(this.cat >= 7 ? AppColors.selected : AppColors.card)
          .padding({ left: 16, right: 16, top: 8, bottom: 8 }).borderRadius(19)
          .animation(AppMotion.colorParam())
          .clickEffect(AppMotion.press())
          .onClick(() => {
            if (this.moreOpen) {
              this.closeOverlayAnimated('more');
            } else {
              this.moreOpen = true;
            }
          })
      }
    }
    .scrollable(ScrollDirection.Horizontal).scrollBar(BarState.Off).align(Alignment.Start).width('100%')
  }

  /** 旧工具入口抽屉：保持 goTab 映射（0→整理、1→待办、2→原文、3→文档、4→寻物、5→专题）。 */
  @Builder
  moreOverlay() {
    Stack({ alignContent: Alignment.Bottom }) {
      Column()
        .width('100%').height('100%').backgroundColor('#99000000')
        .opacity(this.overlayA)
        .onClick(() => {
          this.closeOverlayAnimated('more');
        })
      Column() {
        Row() {
          Row().width(36).height(5).borderRadius(3).backgroundColor(AppColors.line)
        }.width('100%').justifyContent(FlexAlign.Center).padding({ top: 10, bottom: 8 })
        Text('更多').fontSize(16).fontWeight(600).fontColor(AppColors.text)
          .width('100%').padding({ left: 20, right: 20, bottom: 6 })
        ForEach(['整理', '待办', '原文', '文档', '专题'], (l: string, i: number) => {
          Row() {
            Text(l).fontSize(15).fontColor(this.cat === 7 + i ? AppColors.primary : AppColors.text)
              .layoutWeight(1)
            if (this.cat === 7 + i) {
              Text('当前').fontSize(12).fontColor(AppColors.faint)
            }
            Text('›').fontSize(20).fontColor(AppColors.faint)
          }
          .width('100%').padding({ left: 20, right: 20, top: 14, bottom: 14 })
          .alignItems(VerticalAlign.Center)
          .clickEffect(AppMotion.press())
          .onClick(() => {
            this.selectCat(7 + i);
          })
        }, (l: string, i: number) => `more_${i}_${l}`)
        Row().height(26)
      }
      .width('100%').backgroundColor(AppColors.card)
      .borderRadius({ topLeft: 26, topRight: 26 })
      .translate({ y: this.overlayY })
      .onClick(() => {
      })
    }.width('100%').height('100%')
  }

  /** #285 按类列表懒加载 item：重点页 / 分类笔记页共用，对齐原版按天分组的卡片样式。 */
  @Builder
  catLazyItem(row: DiaryLazyRow) {
    ListItem() {
      if (row.kind === 'starEmpty') {
        Column({ space: 8 }) {
          Text('还没有标重点的事').fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
          Text('在时间线上把一件事往左滑，就能标成重点。标过的事会集中放在这里，问问能查，每日和每周回顾也会跟进。')
            .fontSize(13).fontColor(AppColors.faint).lineHeight(19).textAlign(TextAlign.Center)
        }.width('100%').padding({ left: 24, right: 24, top: 70 }).alignItems(HorizontalAlign.Center)
      } else if (row.kind === 'noteEmpty') {
        Column({ space: 8 }) {
          Text('这一类还没有条目').fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
          Text('整理时从对话里提出来的分类笔记会永久收在这里。')
            .fontSize(13).fontColor(AppColors.faint).lineHeight(19).textAlign(TextAlign.Center)
        }.width('100%').padding({ left: 24, right: 24, top: 70 }).alignItems(HorizontalAlign.Center)
      } else if (row.kind === 'starHead') {
        Text(`${memDayLabel(row.day)} · ${row.count} 件`)
          .fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
          .width('100%').padding({ left: 4, bottom: 8 })
      } else if (row.kind === 'noteHead') {
        Text(`${memDayLabel(row.day)} · ${row.count} 条`)
          .fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
          .width('100%').padding({ left: 4, bottom: 8 })
      } else if (row.kind === 'starItem') {
        Column() {
          if (!row.first) {
            Divider().color(AppColors.line).strokeWidth(0.5).margin({ left: 18, right: 18 })
          }
          Row({ space: 8 }) {
            Text('★').fontSize(11).fontColor(AppColors.primary)
            Text(row.title).fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
              .layoutWeight(1).maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
            Text('›').fontSize(18).fontColor(AppColors.faint)
          }
          .width('100%').padding({ left: 18, right: 18, top: 13, bottom: 13 })
          .alignItems(VerticalAlign.Center)
          .onClick(() => {
            EventSheetStore.open(row.day, row.from, row.to);
          })
        }
        .width('100%').backgroundColor(AppColors.card)
        .borderRadius({
          topLeft: row.first ? 22 : 0, topRight: row.first ? 22 : 0,
          bottomLeft: row.last ? 22 : 0, bottomRight: row.last ? 22 : 0
        })
        .padding({ top: row.first ? 4 : 0, bottom: row.last ? 4 : 0 })
        .margin({ bottom: row.last ? 16 : 0 })
      } else if (row.kind === 'noteItem') {
        Column() {
          if (!row.first) {
            Divider().color(AppColors.line).strokeWidth(0.5).margin({ left: 18, right: 18 })
          }
          Column({ space: 6 }) {
            Text(row.text).fontSize(15).fontColor(AppColors.text).width('100%').lineHeight(21)
            Row({ space: 6 }) {
              Text(row.category).fontSize(10).fontWeight(FontWeight.Medium)
                .fontColor(memCatColor(row.category)).backgroundColor(memCatBg(row.category))
                .padding({ left: 7, right: 7, top: 2, bottom: 2 }).borderRadius(9).maxLines(1)
              if (row.who !== '') {
                Text(row.who).fontSize(12).fontColor(AppColors.faint).maxLines(1)
              }
              Blank()
            }.width('100%').alignItems(VerticalAlign.Center)
          }
          .width('100%').padding({ left: 16, right: 16, top: 12, bottom: 12 })
          .alignItems(HorizontalAlign.Start)
          .onClick(() => {
            const it = row.stored;
            if (it !== undefined) {
              this.openNoteItem(it);
            }
          })
        }
        .width('100%').backgroundColor(AppColors.card)
        .borderRadius({
          topLeft: row.first ? 22 : 0, topRight: row.first ? 22 : 0,
          bottomLeft: row.last ? 22 : 0, bottomRight: row.last ? 22 : 0
        })
        .padding({ top: row.first ? 4 : 0, bottom: row.last ? 4 : 0 })
        .margin({ bottom: row.last ? 16 : 0 })
      } else if (row.kind === 'catTail') {
        Row().height(24 + this.bottomPad)
      }
    }.width('100%')
  }

  /** 原版重点页 ItemsScreens 641–660：按事件发生日分组（RsCard 内同款事件行）。 */
  @Builder
  importantPane() {
    List({ space: 0 }) {
      LazyForEach(this.catDs, (row: DiaryLazyRow) => {
        this.catLazyItem(row);
      }, (row: DiaryLazyRow) => row.key)
    }
    .layoutWeight(1).width('100%').scrollBar(BarState.Off).cachedCount(3)
  }

  /** 原版分类笔记页：按天分组（memDayLabel · N 条）+ RsCard 内 ItemRow（内容 + 分类 chip + 对方）。 */
  @Builder
  noteCatPane() {
    List({ space: 0 }) {
      LazyForEach(this.catDs, (row: DiaryLazyRow) => {
        this.catLazyItem(row);
      }, (row: DiaryLazyRow) => row.key)
    }
    .layoutWeight(1).width('100%').scrollBar(BarState.Off).cachedCount(3)
  }

  // ===================== #242 技能卡：按天卡片区 / 按类卡片 / 卡片详情浮层 =====================
  private fieldValText(v: SkillValue | undefined): string {
    if (v === undefined || v === null) {
      return '';
    }
    if (v.text !== undefined && v.text !== '') {
      return v.text;
    }
    if (v.items !== undefined && v.items !== null) {
      return v.items.join('\n');
    }
    if (v.sections !== undefined && v.sections !== null) {
      return v.sections.join('\n');
    }
    if (v.quotes !== undefined && v.quotes !== null) {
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

  private cardValOf(c: SkillCard, key: string): SkillValue | undefined {
    const v: SkillValue | undefined = c.values[key];
    return v;
  }

  private valToEdit(f: SkillFieldDef, v: SkillValue | undefined): string {
    if (v === undefined || v === null) {
      return '';
    }
    if (f.type === 'Bullets' || f.type === 'Tags' || f.type === 'Sections') {
      if (f.type === 'Sections' && v.sections !== undefined && v.sections !== null) {
        return v.sections.join('\n');
      }
      if (v.items !== undefined && v.items !== null) {
        return v.items.join('\n');
      }
      return v.text !== undefined ? v.text : '';
    }
    if (f.type === 'Checklist') {
      if (v.items === undefined || v.items === null) {
        return '';
      }
      const out: string[] = [];
      for (let i = 0; i < v.items.length; i++) {
        const ck: boolean = v.checked !== undefined && i < v.checked.length ? v.checked[i] : false;
        out.push(`${ck ? '[x] ' : '[ ] '}${v.items[i]}`);
      }
      return out.join('\n');
    }
    if (f.type === 'Number') {
      return v.number !== undefined ? `${v.number}${v.unit !== undefined ? v.unit : ''}` : '';
    }
    if (f.type === 'Rating') {
      return v.rating !== undefined ? `${v.rating}` : '';
    }
    return v.text !== undefined ? v.text : '';
  }

  private editToVal(f: SkillFieldDef, text: string, old: SkillValue | undefined): SkillValue {
    const raw: string = text.trim();
    if (f.type === 'Bullets' || f.type === 'Tags') {
      const arr: string[] = [];
      const ls: string[] = raw.split('\n');
      for (let i = 0; i < ls.length; i++) {
        const x: string = ls[i].trim();
        if (x !== '') {
          arr.push(f.type === 'Tags' ? x.replace(/^[•·、,\s]+/, '') : x);
        }
      }
      return { items: arr };
    }
    if (f.type === 'Sections') {
      const arr: string[] = [];
      const ls: string[] = raw.split('\n');
      for (let i = 0; i < ls.length; i++) {
        if (ls[i].trim() !== '') {
          arr.push(ls[i].trim());
        }
      }
      return { sections: arr };
    }
    if (f.type === 'Checklist') {
      const items: string[] = [];
      const checked: boolean[] = [];
      const ls: string[] = raw.split('\n');
      for (let i = 0; i < ls.length; i++) {
        let x: string = ls[i].trim();
        if (x === '') {
          continue;
        }
        let ck: boolean = false;
        if (x.startsWith('[x]') || x.startsWith('[X]') || x.startsWith('✓')) {
          ck = true;
          x = x.replace(/^\[[xX]\]\s*|^✓\s*/, '');
        } else if (x.startsWith('[ ]')) {
          x = x.replace(/^\[ \]\s*/, '');
        }
        items.push(x.trim());
        checked.push(ck);
      }
      return { items: items, checked: checked };
    }
    if (f.type === 'Number') {
      const m: RegExpMatchArray | null = raw.match(/-?\d+(\.\d+)?/);
      const num: number = m !== null ? Number.parseFloat(m[0]) : 0;
      let unit: string = old !== undefined && old.unit !== undefined ? old.unit : '';
      if (m !== null) {
        unit = raw.substring((m.index !== undefined ? m.index : 0) + m[0].length).trim();
      }
      return { number: num, unit: unit };
    }
    if (f.type === 'Rating') {
      let r: number = Number.parseInt(raw, 10);
      if (Number.isNaN(r)) {
        r = 0;
      }
      r = Math.max(1, Math.min(5, r));
      return { rating: r };
    }
    return { text: raw };
  }

  private openCard(c: SkillCard): void {
    this.cardSel = c;
    this.cardEditOpen = false;
    this.cardEditVals = [];
    this.cardMsg = '';
    this.cardEditing = false;
    this.cardOpen = true;
  }

  private openMakeSheet(): void {
    const ctx = getContext() as common.UIAbilityContext;
    this.makeDefs = Skills.list(ctx);
    this.makeMsg = '';
    this.makeBusy = false;
    this.makeOpen = true;
  }

  private startCardEdit(): void {
    const c: SkillCard | undefined = this.cardSel;
    if (c === undefined) {
      return;
    }
    const texts: string[] = [];
    for (let i = 0; i < c.fields.length; i++) {
      texts.push(this.valToEdit(c.fields[i], this.cardValOf(c, c.fields[i].key)));
    }
    this.cardEditTexts = texts;
    this.cardEditOpen = true;
    this.cardMsg = '';
  }

  private saveCardEdit(): void {
    const c: SkillCard | undefined = this.cardSel;
    if (c === undefined) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const vals = JSON.parse(JSON.stringify(c.values)) as Record<string, SkillValue>;
    for (let i = 0; i < c.fields.length; i++) {
      const f: SkillFieldDef = c.fields[i];
      if (f.type === 'Quotes') {
        continue;
      }
      const old: SkillValue | undefined = c.values[f.key];
      vals[f.key] = this.editToVal(f, i < this.cardEditTexts.length ? this.cardEditTexts[i] : '', old);
    }
    const ok: boolean = Skills.editCard(ctx, c.id, c.title, c.summary, vals);
    this.cardEditOpen = false;
    this.cardMsg = ok ? '已保存你的修改' : '保存失败';
    this.loadDay();
    for (let i = 0; i < this.cards.length; i++) {
      if (this.cards[i].id === c.id) {
        this.cardSel = this.cards[i];
      }
    }
  }

  private restoreCardEdit(): void {
    const c: SkillCard | undefined = this.cardSel;
    if (c === undefined) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const ok: boolean = Skills.restoreCard(ctx, c.id);
    this.cardEditOpen = false;
    this.cardMsg = ok ? '已恢复原样' : '这张卡没有可恢复的修改';
    this.loadDay();
    for (let i = 0; i < this.cards.length; i++) {
      if (this.cards[i].id === c.id) {
        this.cardSel = this.cards[i];
      }
    }
  }

  private copyCardText(): void {
    const c: SkillCard | undefined = this.cardSel;
    if (c === undefined) {
      return;
    }
    const out: string[] = [`【${c.skillName}】${c.title}`];
    if (c.summary !== '') {
      out.push(c.summary);
    }
    for (let i = 0; i < c.fields.length; i++) {
      const f: SkillFieldDef = c.fields[i];
      const v: SkillValue | undefined = this.cardValOf(c, f.key);
      const t: string = this.fieldValText(v);
      if (t !== '') {
        out.push(`${f.label}\n${t}`);
      }
    }
    try {
      const data: pasteboard.PasteData = pasteboard.createData(pasteboard.MIMETYPE_TEXT_PLAIN, out.join('\n\n'));
      pasteboard.getSystemPasteboard().setDataSync(data);
      this.cardMsg = '已复制卡片全文';
    } catch (e) {
      this.cardMsg = '复制失败';
    }
  }

  private async regenCard(): Promise<void> {
    const c: SkillCard | undefined = this.cardSel;
    if (c === undefined || this.cardBusy) {
      return;
    }
    this.cardBusy = true;
    this.cardMsg = '正在重新生成…';
    const ctx = getContext() as common.UIAbilityContext;
    try {
      const r = await SkillEngine.run(ctx, c.skillId, c.date, 'manual', false);
      if (r.kind === 'failed') {
        this.cardMsg = `重新生成失败：${r.reason}`;
      } else if (r.kind === 'nothing') {
        this.cardMsg = r.reason !== '' ? r.reason : '没有可生成的新内容';
      } else {
        this.cardMsg = `已重新生成 ${r.cards.length} 张卡片`;
        if (r.cards.length > 0) {
          this.cardSel = r.cards[0];
        }
      }
      this.loadDay();
    } catch (e) {
      this.cardMsg = `重新生成失败：${(e as Error).message}`;
    }
    this.cardBusy = false;
  }

  private confirmDeleteCard(): void {
    const c: SkillCard | undefined = this.cardSel;
    if (c === undefined) {
      return;
    }
    promptAction.showDialog({
      title: '删除这张卡片？',
      message: `「${c.title}」删除后不再出现在记忆里。`,
      buttons: [
        { text: '取消', color: '#666666' },
        { text: '删除', color: '#c0392b' },
      ],
    }).then((res: promptAction.ShowDialogSuccessResponse) => {
      if (res.index !== 1) {
        return;
      }
      const ctx = getContext() as common.UIAbilityContext;
      Skills.deleteCard(ctx, c.id);
      this.cardSel = undefined;
      this.closeOverlayAnimated('card');
      this.loadDay();
    });
  }

  private async makeCardFor(skillId: string): Promise<void> {
    if (this.makeBusy) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    this.makeBusy = true;
    this.makeMsg = '正在生成…';
    try {
      const r = await SkillEngine.run(ctx, skillId, this.day, 'manual', false);
      if (r.kind === 'failed') {
        this.makeMsg = `生成失败：${r.reason}`;
      } else if (r.kind === 'nothing') {
        this.makeMsg = r.reason !== '' ? r.reason : '没有可生成的内容';
      } else {
        this.makeMsg = `已生成 ${r.cards.length} 张卡片，已放进 ${this.day} 的卡片里`;
        this.loadDay();
      }
    } catch (e) {
      this.makeMsg = `生成失败：${(e as Error).message}`;
    }
    this.makeBusy = false;
  }

  /** #243 按天分组全部卡片（“按类”页签：同一天多张同在一张 RsCard）。 */
  private allCardGroups(): CardDayGroup[] {
    const out: CardDayGroup[] = [];
    for (let i = 0; i < this.allCards.length; i++) {
      const c: SkillCard = this.allCards[i];
      if (out.length > 0 && out[out.length - 1].day === c.date) {
        out[out.length - 1].cards.push(c);
      } else {
        out.push({ day: c.date, cards: [c] });
      }
    }
    return out;
  }

  private cardTimeRange(c: SkillCard): string {
    const hm = (t: number): string => {
      const d: Date = new Date(t);
      const hh: number = d.getHours();
      const mm: number = d.getMinutes();
      return `${hh < 10 ? '0' : ''}${hh}:${mm < 10 ? '0' : ''}${mm}`;
    };
    return c.endAt > 0 ? `${hm(c.at)}–${hm(c.endAt)}` : hm(c.at);
  }

  private skillTint(icon: string): string {
    if (icon === 'meeting') {
      return '#2E3A48';
    }
    if (icon === 'sunset') {
      return '#4A3426';
    }
    if (icon === 'calendar_week') {
      return '#36314A';
    }
    if (icon === 'heart') {
      return '#4A2B34';
    }
    if (icon === 'bulb') {
      return '#243F35';
    }
    return '#473C22';
  }

  private skillInk(icon: string): string {
    if (icon === 'meeting') {
      return '#ADC0D7';
    }
    if (icon === 'sunset') {
      return '#D09D7D';
    }
    if (icon === 'calendar_week') {
      return '#C1B8E6';
    }
    if (icon === 'heart') {
      return '#DEA8B8';
    }
    if (icon === 'bulb') {
      return '#95C9B3';
    }
    return '#D8C288';
  }

  private cardFieldHasValue(f: SkillFieldDef): boolean {
    if (this.cardSel === undefined) {
      return false;
    }
    const v: SkillValue | undefined = this.cardValOf(this.cardSel as SkillCard, f.key);
    if (f.type === 'Quotes') {
      return v !== undefined && v.quotes !== undefined && v.quotes.length > 0;
    }
    if (f.type === 'Number') {
      return v !== undefined && v.number !== undefined;
    }
    if (f.type === 'Rating') {
      return v !== undefined && v.rating !== undefined && v.rating > 0;
    }
    return this.fieldValText(v).trim() !== '';
  }

  @Builder
  cardTile(c: SkillCard) {
    Row({ space: 12 }) {
      SkillIcon({ icon: c.icon, sizeVp: 36 })
      Column({ space: 4 }) {
        Row() {
          Text(c.skillName).fontSize(12).fontWeight(FontWeight.Medium).fontColor(SkillTints.ink(c.icon, this.isDark))
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
          Text(` · ${this.cardTimeRange(c)}`).fontSize(12)
            .fontColor(c.icon === 'calendar_week' ? AppColors.sub : AppColors.faint).maxLines(1)
        }.width('100%')
        Text(c.title).fontSize(15).fontWeight(600).fontColor(AppColors.text)
          .width('100%').maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
        if (c.summary !== '') {
          Text(c.summary).fontSize(15).fontColor(AppColors.sub).width('100%').maxLines(2)
            .textOverflow({ overflow: TextOverflow.Ellipsis }).lineHeight(21)
        }
      }.layoutWeight(1).alignItems(HorizontalAlign.Start)
    }
    .width('100%').padding({ left: 16, right: 16, top: 14, bottom: 14 })
    .backgroundColor(c.icon === 'calendar_week' ? SkillTints.weeklyBg(this.isDark) : '#00000000')
    .alignItems(VerticalAlign.Center)
    .onClick(() => {
      this.openCard(c);
    })
  }

  @Builder
  dayCardsSection() {
    Column() {
      Row({ space: 8 }) {
        Text('卡片').fontSize(16).fontWeight(600).fontColor(AppColors.text)
        Text(this.cards.length > 0 ? `${this.cards.length} 张` : '').fontSize(12).fontColor(AppColors.faint).layoutWeight(1)
        Text('＋ 生成').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
          .padding({ left: 12, right: 12, top: 5, bottom: 5 })
          .backgroundColor(AppColors.primarySoft).borderRadius(20)
          .clickEffect(AppMotion.press())
          .onClick(() => {
            this.openMakeSheet();
          })
      }.width('100%').padding({ left: 4, bottom: 8 }).alignItems(VerticalAlign.Center)
      if (this.cards.length === 0) {
        Text('会议、收工打卡这些技能卡会出现在这里，也可以点“＋ 生成”手动给这天做一张。')
          .fontSize(12).fontColor(AppColors.faint).width('100%').lineHeight(18)
          .padding({ left: 4, right: 4, bottom: 4 })
      } else {
        Column() {
          ForEach(this.cards, (c: SkillCard, idx: number) => {
            if (idx > 0) {
              Divider().strokeWidth(0.5).color(AppColors.line).margin({ left: 64 })
            }
            this.cardTile(c)
          }, (c: SkillCard) => `dc_${c.id}_${c.edited ? 1 : 0}_${c.generatedAt}_${this.skillTick}`)
        }.width('100%').backgroundColor(AppColors.card).borderRadius(18).clip(true)
      }
    }.width('100%').padding({ top: 16, bottom: 16 }).alignItems(HorizontalAlign.Start)
  }

  @Builder
  cardsPane() {
    if (this.allCards.length === 0) {
      Column({ space: 8 }) {
        EmptyState({
          title: '还没有技能卡',
          hint: '到某一日的记忆里点「＋ 生成」，或在设置里开启整理技能。'
        })
      }.width('100%').layoutWeight(1).justifyContent(FlexAlign.Center)
    } else {
      Scroll() {
        Column({ space: 14 }) {
          ForEach(this.allCardGroups(), (g: CardDayGroup) => {
            Column({ space: 4 }) {
              Text(g.day).fontSize(12).fontColor(AppColors.faint).width('100%').padding({ left: 4 })
              Column() {
                ForEach(g.cards, (c: SkillCard, idx: number) => {
                  if (idx > 0) {
                    Divider().strokeWidth(0.5).color(AppColors.line).margin({ left: 64 })
                  }
                  this.cardTile(c)
                }, (c: SkillCard) => `cp_${c.id}_${c.edited ? 1 : 0}_${c.generatedAt}_${this.skillTick}`)
              }.width('100%').backgroundColor(AppColors.card).borderRadius(18).clip(true)
            }.width('100%').alignItems(HorizontalAlign.Start)
          }, (g: CardDayGroup) => `cg_${g.day}_${g.cards.map((c: SkillCard) => `${c.id}_${c.edited ? 1 : 0}_${c.generatedAt}`).join(',')}_${this.skillTick}`)
        }.width('100%').padding({ bottom: 24 + this.bottomPad })
      }.layoutWeight(1).width('100%').scrollBar(BarState.Off).align(Alignment.Top)
    }
  }

  @Builder
  cardOverlay() {
    Stack({ alignContent: Alignment.Bottom }) {
      Column()
        .width('100%').height('100%').backgroundColor('#99000000')
        .opacity(this.overlayA)
        .onClick(() => {
          this.closeOverlayAnimated('card');
        })
      Column() {
        Row() {
          Row().width(36).height(5).borderRadius(3).backgroundColor(AppColors.line)
        }.width('100%').justifyContent(FlexAlign.Center).padding({ top: 10, bottom: 8 })
        if (this.cardSel !== undefined) {
          Scroll() {
            Column({ space: 12 }) {
              // #243 对齐原版 SkillCardSheet：标题 = 卡片标题，副标题 = 技能名 · 时间
              Row({ space: 10 }) {
                Column({ space: 4 }) {
                  Text(this.cardSel.title).fontSize(21).fontWeight(FontWeight.Bold).fontColor(AppColors.text)
                    .width('100%').lineHeight(28)
                  Text(`${this.cardSel.skillName} · ${this.cardTimeRange(this.cardSel)}`).fontSize(13)
                    .fontColor(AppColors.faint).width('100%')
                }.layoutWeight(1).alignItems(HorizontalAlign.Start)
                Text(this.cardEditOpen ? '取消' : '收起').fontSize(13).fontColor(AppColors.sub)
                  .padding({ left: 8, right: 8, top: 2, bottom: 2 })
                  .onClick(() => {
                    if (this.cardEditOpen) {
                      this.cardEditOpen = false;
                    } else {
                      this.closeOverlayAnimated('card');
                    }
                  })
              }.width('100%').alignItems(VerticalAlign.Top)
              if (!this.cardEditOpen) {
                if (this.cardSel.summary !== '') {
                  Text(this.cardSel.summary).fontSize(15).fontColor(AppColors.text).width('100%').lineHeight(22)
                    .padding(14)
                    .backgroundColor((this.cardSel as SkillCard).icon === 'calendar_week' ? SkillTints.weeklyBg(this.isDark)
                      : SkillTints.inkSoftBg((this.cardSel as SkillCard).icon, this.isDark))
                    .borderRadius(14)
                }
                ForEach(this.cardSel.fields, (f: SkillFieldDef) => {
                  if (this.cardFieldHasValue(f)) {
                  Column({ space: 8 }) {
                    if (f.type === 'Quotes') {
                      // 原话：左侧竖条 + 说话人 · 时间 + 引号原话
                      ForEach(this.cardValOf(this.cardSel as SkillCard, f.key)?.quotes !== undefined
                        ? (this.cardValOf(this.cardSel as SkillCard, f.key)?.quotes as CardQuote[]) : [],
                        (q: CardQuote) => {
                          Row({ space: 10 }) {
                            Row().width(3).height(40).borderRadius(2)
                              .backgroundColor(SkillTints.ink((this.cardSel as SkillCard).icon, this.isDark)).opacity(0.6)
                            Column({ space: 3 }) {
                              Text(`${q.speaker !== '' ? q.speaker + ' · ' : ''}${this.cardTimeRange({ at: q.at } as SkillCard)}`)
                                .fontSize(12).fontColor(AppColors.sub).width('100%')
                              Text(`“${q.text}”`).fontSize(15).fontColor(AppColors.text).width('100%').lineHeight(21)
                            }.layoutWeight(1).alignItems(HorizontalAlign.Start)
                          }.width('100%').padding(12).backgroundColor(AppColors.cardSoft).borderRadius(12)
                            .alignItems(VerticalAlign.Top)
                        }, (q: CardQuote, i: number) => `cq_${f.key}_${i}_${q.text}`)
                    } else if (f.type === 'Bullets' || f.type === 'Sections') {
                      ForEach(this.fieldValText(this.cardValOf(this.cardSel as SkillCard, f.key)).split('\n'),
                        (ln: string, i: number) => {
                          if (ln !== '') {
                            Row({ space: 10 }) {
                              Text('•').fontSize(15).fontColor(SkillTints.ink((this.cardSel as SkillCard).icon, this.isDark))
                              Text(ln).fontSize(15).fontColor(AppColors.text).layoutWeight(1).lineHeight(22)
                            }.width('100%').alignItems(VerticalAlign.Top)
                          }
                        }, (ln: string, i: number) => `cv_${f.key}_${i}_${ln}`)
                    } else if (f.type === 'Checklist') {
                      ForEach(this.fieldValText(this.cardValOf(this.cardSel as SkillCard, f.key)).split('\n'),
                        (ln: string, i: number) => {
                          if (ln !== '') {
                            Row({ space: 10 }) {
                              Stack() {
                                Row().width(16).height(16).borderRadius(5)
                                  .backgroundColor(ln.startsWith('[x]') || ln.startsWith('[X]') ? SkillTints.ink((this.cardSel as SkillCard).icon, this.isDark)
                                    : '#00000000')
                                  .border({ width: 1, color: ln.startsWith('[x]') || ln.startsWith('[X]') ? SkillTints.ink((this.cardSel as SkillCard).icon, this.isDark) : AppColors.line })
                                if (ln.startsWith('[x]') || ln.startsWith('[X]')) {
                                  Text('✓').fontSize(11).fontColor(this.isDark ? '#1C1C1E' : '#FFFFFF').fontWeight(FontWeight.Bold)
                                }
                              }.width(16).height(16)
                              Text(ln.replace(/^\[[xX ]\]\s*/, '')).fontSize(15)
                                .fontColor(ln.startsWith('[x]') || ln.startsWith('[X]') ? AppColors.faint : AppColors.text)
                                .layoutWeight(1).lineHeight(22)
                            }.width('100%').alignItems(VerticalAlign.Center)
                          }
                        }, (ln: string, i: number) => `ck_${f.key}_${i}_${ln}`)
                    } else if (f.type === 'Tags') {
                      Flex({ wrap: FlexWrap.Wrap }) {
                        ForEach(this.fieldValText(this.cardValOf(this.cardSel as SkillCard, f.key)).split('\n'),
                          (ln: string, i: number) => {
                            if (ln !== '') {
                              Text(ln).fontSize(13).fontColor(SkillTints.ink((this.cardSel as SkillCard).icon, this.isDark))
                                .backgroundColor(SkillTints.inkSoftBg((this.cardSel as SkillCard).icon, this.isDark))
                                .padding({ left: 10, right: 10, top: 4, bottom: 4 }).borderRadius(12)
                                .margin({ right: 6, bottom: 6 })
                            }
                          }, (ln: string, i: number) => `ct_${f.key}_${i}_${ln}`)
                      }.width('100%')
                    } else if (f.type === 'Number') {
                      Row({ space: 4 }) {
                        Text(this.cardValOf(this.cardSel as SkillCard, f.key)?.number !== undefined
                          ? `${this.cardValOf(this.cardSel as SkillCard, f.key)?.number}` : '')
                          .fontSize(28).fontWeight(FontWeight.Bold).fontColor(SkillTints.ink((this.cardSel as SkillCard).icon, this.isDark))
                        Text(this.cardValOf(this.cardSel as SkillCard, f.key)?.unit !== undefined
                          ? `${this.cardValOf(this.cardSel as SkillCard, f.key)?.unit}` : '')
                          .fontSize(14).fontColor(AppColors.sub)
                      }.width('100%').alignItems(VerticalAlign.Bottom)
                    } else if (f.type === 'Rating') {
                      Row({ space: 4 }) {
                        ForEach([1, 2, 3, 4, 5], (n: number) => {
                          Row().width(22).height(6).borderRadius(3)
                            .backgroundColor(n <= ((this.cardValOf(this.cardSel as SkillCard, f.key)?.rating ?? 0) as number)
                              ? SkillTints.ink((this.cardSel as SkillCard).icon, this.isDark) : AppColors.line)
                        }, (n: number) => `cr_${f.key}_${n}_${this.cardValOf(this.cardSel as SkillCard, f.key)?.rating ?? 0}`)
                      }.width('100%')
                    } else if (f.type === 'Text') {
                      Text(this.fieldValText(this.cardValOf(this.cardSel as SkillCard, f.key)))
                        .fontSize(18).fontColor(AppColors.text).width('100%').lineHeight(26)
                    } else {
                      Text(this.fieldValText(this.cardValOf(this.cardSel as SkillCard, f.key)))
                        .fontSize(15).fontColor(AppColors.text).width('100%').lineHeight(22)
                    }
                  }.width('100%').alignItems(HorizontalAlign.Start)
                  }
                }, (f: SkillFieldDef) => `cf_${f.key}_${this.cardSel !== undefined ? this.cardSel.id : ''}_${this.isDark ? 1 : 0}`)
              } else {
                Text(this.cardSel.title).fontSize(16).fontWeight(FontWeight.Medium).fontColor(AppColors.text).width('100%')
                ForEach(this.cardSel.fields, (f: SkillFieldDef, i: number) => {
                  Column({ space: 5 }) {
                    Text(f.label + (f.type === 'Quotes' ? '（原话不可修改）' : '')).fontSize(12)
                      .fontWeight(FontWeight.Medium).fontColor(AppColors.sub).width('100%')
                    if (f.type === 'Quotes') {
                      Text(this.fieldValText(this.cardValOf(this.cardSel as SkillCard, f.key)))
                        .fontSize(13).fontColor(AppColors.sub).width('100%').lineHeight(20)
                    } else {
                      TextArea({ text: this.cardEditTexts[i] !== undefined ? this.cardEditTexts[i] : '',
                        placeholder: f.hint })
                        .width('100%').fontSize(14).fontColor(AppColors.text)
                        .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(12)
                        .onChange((val: string) => {
                          const arr: string[] = this.cardEditTexts.slice();
                          arr[i] = val;
                          this.cardEditTexts = arr;
                        })
                    }
                  }.width('100%').alignItems(HorizontalAlign.Start)
                }, (f: SkillFieldDef, i: number) => `ce_${f.key}_${i}`)
                Row({ space: 10 }) {
                  Text('恢复原样').fontSize(13).fontColor(AppColors.sub)
                    .padding({ left: 14, right: 14, top: 8, bottom: 8 }).borderRadius(18)
                    .backgroundColor(AppColors.card)
                    .onClick(() => {
                      this.restoreCardEdit();
                    })
                  Blank()
                  Text('保存修改').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.onAccent)
                    .padding({ left: 16, right: 16, top: 8, bottom: 8 }).borderRadius(18)
                    .backgroundColor(AppColors.primary)
                    .onClick(() => {
                      this.saveCardEdit();
                    })
                }.width('100%')
              }
              if (this.cardMsg !== '') {
                Text(this.cardMsg).fontSize(12).fontColor(AppColors.primary).width('100%')
              }
              if (!this.cardEditOpen) {
                Row({ space: 8 }) {
                  Text(this.cardBusy ? '生成中…' : '重新生成').fontSize(13).fontWeight(FontWeight.Medium)
                    .fontColor(AppColors.primary).padding({ left: 12, right: 12, top: 8, bottom: 8 })
                    .backgroundColor(AppColors.primarySoft).borderRadius(18)
                    .onClick(() => {
                      this.regenCard();
                    })
                  Text('编辑').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
                    .padding({ left: 12, right: 12, top: 8, bottom: 8 })
                    .backgroundColor(AppColors.primarySoft).borderRadius(18)
                    .onClick(() => {
                      this.startCardEdit();
                    })
                  Text('复制').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
                    .padding({ left: 12, right: 12, top: 8, bottom: 8 })
                    .backgroundColor(AppColors.primarySoft).borderRadius(18)
                    .onClick(() => {
                      this.copyCardText();
                    })
                  Blank()
                  Text('删除').fontSize(13).fontColor('#c0392b').padding({ left: 8, right: 8, top: 8, bottom: 8 })
                    .onClick(() => {
                      this.confirmDeleteCard();
                    })
                }.width('100%').padding({ top: 4 })
              }
            }.width('100%').padding({ left: 20, right: 20, bottom: 28 }).alignItems(HorizontalAlign.Start)
          }
          .width('100%').scrollBar(BarState.Off).align(Alignment.Top)
          .constraintSize({ maxHeight: '78%' })
        }
      }
      .width('100%').backgroundColor(AppColors.bg)
      .borderRadius({ topLeft: 26, topRight: 26 })
      .translate({ y: this.overlayY })
      .onClick(() => {
      })
    }.width('100%').height('100%')
  }

  @Builder
  makeOverlay() {
    Stack({ alignContent: Alignment.Bottom }) {
      Column()
        .width('100%').height('100%').backgroundColor('#99000000')
        .opacity(this.overlayA)
        .onClick(() => {
          this.closeOverlayAnimated('make');
        })
      Column() {
        Row() {
          Row().width(36).height(5).borderRadius(3).backgroundColor(AppColors.line)
        }.width('100%').justifyContent(FlexAlign.Center).padding({ top: 10, bottom: 8 })
        Scroll() {
          Column({ space: 10 }) {
            Row() {
              Text(`给 ${this.day} 生成卡片`).fontSize(18).fontWeight(FontWeight.Bold).fontColor(AppColors.text)
              Blank()
              Text('收起').fontSize(13).fontColor(AppColors.sub)
                .padding({ left: 8, right: 8, top: 2, bottom: 2 })
                .onClick(() => {
                  this.closeOverlayAnimated('make');
                })
            }.width('100%').alignItems(VerticalAlign.Center)
            Text('选一个技能，用这天的记录手动生成卡片。手动生成不受开关和门槛限制。')
              .fontSize(12).fontColor(AppColors.faint).width('100%').lineHeight(18)
            ForEach(this.makeDefs, (d: SkillDef) => {
              Row({ space: 10 }) {
                Column({ space: 3 }) {
                  Text(d.name).fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
                  Text(d.summary).fontSize(12).fontColor(AppColors.sub).width('100%').lineHeight(17)
                }.layoutWeight(1).alignItems(HorizontalAlign.Start)
                Text(this.makeBusy ? '生成中…' : '生成').fontSize(12).fontWeight(FontWeight.Medium)
                  .fontColor(AppColors.primary).padding({ left: 12, right: 12, top: 7, bottom: 7 })
                  .backgroundColor(AppColors.primarySoft).borderRadius(15)
                  .onClick(() => {
                    this.makeCardFor(d.id);
                  })
              }.width('100%').padding(12).backgroundColor(AppColors.card).borderRadius(16)
                .alignItems(VerticalAlign.Center)
            }, (d: SkillDef) => `mk_${d.id}`)
            if (this.makeMsg !== '') {
              Text(this.makeMsg).fontSize(12).fontColor(AppColors.primary).width('100%').lineHeight(18)
            }
            Row().height(24)
          }.width('100%').padding({ left: 20, right: 20 }).alignItems(HorizontalAlign.Start)
        }
        .width('100%').constraintSize({ maxHeight: '70%' })
        .scrollBar(BarState.Off).align(Alignment.Top)
      }
      .width('100%').backgroundColor(AppColors.bg)
      .borderRadius({ topLeft: 26, topRight: 26 })
      .translate({ y: this.overlayY })
      .onClick(() => {
      })
    }.width('100%').height('100%')
  }

  /** 按类内容区（重点/寻物/笔记分类/卡片/旧工具）。 */
  @Builder
  catContent() {
    if (this.cat === 0) {
      this.importantPane()
    } else if (this.cat === 1) {
      ThingsTab({ bottomPad: this.bottomPad })
        .layoutWeight(1)
    } else if (this.cat >= 2 && this.cat <= 5) {
      this.noteCatPane()
    } else if (this.cat === 6) {
      this.cardsPane()
    } else if (this.cat === 7) {
      this.memoryTab()
    } else if (this.cat === 8) {
      this.todoTab()
    } else if (this.cat === 9) {
      this.transcriptTab()
    } else if (this.cat === 11) {
      TopicTab({ openTopicId: this.openTopicId, bottomPad: this.bottomPad })
        .layoutWeight(1)
    } else {
      this.docTab()
    }
  }

  build() {
    Stack() {
      Column() {
        if (!this.isTodoMode()) {
          this.memoryHeader()
          Row().height(12)
        }

        if (this.byDay && !this.isTodoMode()) {
          this.dayDiaryView()
        } else {
          if (!this.isTodoMode() && (this.cat === 7 || this.cat === 8 || this.cat === 9 || this.cat === 10 || this.cat === 11)) {
            Scroll() {
              Row({ space: 6 }) {
                ForEach(this.days, (d: string) => {
                  Text(dayShort(d)).fontSize(12)
                    .fontColor(this.day === d ? AppColors.onSelected : AppColors.sub)
                    .backgroundColor(this.day === d ? AppColors.selected : AppColors.card)
                    .padding({ left: 12, right: 12, top: 6, bottom: 6 }).borderRadius(16)
                    .onClick(() => {
                      this.selectDay(d);
                    })
                }, (d: string) => `day_${d}`)
              }
            }
            .scrollable(ScrollDirection.Horizontal)
            .scrollBar(BarState.Off)
            .align(Alignment.Start)
            .width('100%')
            .margin({ bottom: 8 })
          }

          if (!this.isTodoMode()) {
            this.catCaps()
            Row().height(10)
          }

          this.catContent()
        }
      }
      // #226 对齐原版：页面占满整屏，底部留白放在各滚动内容末尾（bottomPad + 24），内容可穿过 Dock 胶囊。
      .padding({
      left: AppMetrics.pagePadding,
      right: AppMetrics.pagePadding,
      top: AppMetrics.pagePadding
    })
    .width('100%')
    .height('100%')
    .backgroundColor(AppColors.bg)
    .alignItems(HorizontalAlign.Start)

      if (this.reviewSheetOpen) {
        this.reviewOverlay()
      }
      if (this.exportOpen && !this.isTodoMode()) {
        this.exportOverlay()
      }
      if (this.moreOpen && !this.isTodoMode()) {
        this.moreOverlay()
      }
      if (this.reminderOpen && this.isTodoMode()) {
        this.reminderOverlay()
      }
      if (this.cardOpen && !this.isTodoMode()) {
        this.cardOverlay()
      }
      if (this.makeOpen && !this.isTodoMode()) {
        this.makeOverlay()
      }
    }
    .width('100%').height('100%')
  }
}

/** 旧路由兼容页（#194 方案 B）：pages/MemoryPage 已并入主壳，旧地址打开时转回主壳「记忆」页签。 */
@Entry
@Component
struct MemoryPage {
  aboutToAppear(): void {
    Runtime.shellTab = 2;
    router.replaceUrl({ url: 'pages/MainShell' }).catch((e: Error) => {
      log('memory_host_redirect_error', e.message);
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

