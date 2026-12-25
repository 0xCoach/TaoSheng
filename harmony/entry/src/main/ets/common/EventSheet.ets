/**
 * 全局事件详情抽屉：对齐原版 TodayScreen.EventSheet（ModalBottomSheet）。
 *
 * 打开方式：EventSheetStore.open(day, from, to)，由 MainShell 在 Dock 上方挂载本组件。
 * 内容/操作对齐原版：
 *  - 顶部：日期时间 · 场景行 + 存待办 + 编辑；标题、人物、已编辑/查看原样/恢复原样、摘要、地点；
 *  - 要点、提取出的内容、原话（逐句 + 播放这件事）；
 *  - 底部：★ 重点 / 复制（仅要点·要点+原话·仅原话）/ 问问 / 删除（二次确认连原话录音一起删）；
 *  - 编辑这件事：标题、摘要、要点逐条改/删/加，第一次保存保留原样可恢复；
 *  - 存待办：内容默认标题可改，可选时间。
 */
import { promptAction, router } from '@kit.ArkUI';
import { common } from '@kit.AbilityKit';
import { pasteboard } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { AppColors } from './AppUi';
import { AppMotion } from './AppMotion';
import { EventSheetStore } from './EventSheetStore';
import { ItemSheetStore } from './ItemSheetStore';
import { ShellNav, SHELL_TAB_ASK } from './ShellNav';
import { DigestEvent, DigestItem, DigestResult } from '../core/Digest';
import { MemoryStore, TodoState } from '../core/MemoryStore';
import { SegmentStore, TranscriptRow } from '../core/SegmentStore';
import { Labels } from '../core/Labels';
import { Origin } from '../core/Origin';
import { SpeakerProfile } from '../core/SpeakerProfile';
import { LocationStore } from '../core/LocationStore';
import { Stars, StarRec } from '../core/Stars';
import { StarWatch } from '../core/StarWatch';
import { Privacy, PrivacyResult } from '../core/Privacy';
import { Player } from '../core/Player';
import { Reminders } from '../core/Reminders';
import { Runtime } from '../core/Runtime';
import { EnvSound } from '../core/EnvSound';
import { EnvSoundRules } from '../core/EnvSoundRules';
import { Redo, RedoEstimate, RedoOutcome, REDO_DIGEST, REDO_TRANS_DIGEST } from '../core/Redo';
import { AudioExport, ExportTitleEvent } from '../core/AudioExport';

interface CopyOpt {
  k: string;
  l: string;
}

const COPY_OPTS: CopyOpt[] = [
  { k: 'points', l: '仅要点' },
  { k: 'both', l: '要点 + 原话' },
  { k: 'lines', l: '仅原话' }
];

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function clock(ms: number): string {
  const d: Date = new Date(ms);
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

function clockSec(ms: number): string {
  const d: Date = new Date(ms);
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}:${pad2(d.getSeconds())}`;
}

function mmss(ms: number): string {
  const sec: number = Math.max(0, Math.floor(ms / 1000));
  return `${Math.floor(sec / 60)}:${pad2(sec % 60)}`;
}

function fullDate(ms: number): string {
  const d: Date = new Date(ms);
  const wk: string[] = ['周日', '周一', '周二', '周三', '周四', '周五', '周六'];
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())} ${wk[d.getDay()]}`;
}

function mdDate(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getMonth() + 1}月${d.getDate()}日`;
}

/** 相对日期：今天/昨天/前天，否则 M月d日 周X（跨年带年份）。 */
function relativeDate(ms: number): string {
  const d: Date = new Date(ms);
  const now: Date = new Date();
  const a: number = new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
  const b: number = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
  const diff: number = Math.round((b - a) / 86400000);
  if (diff === 0) {
    return '今天';
  }
  if (diff === 1) {
    return '昨天';
  }
  if (diff === 2) {
    return '前天';
  }
  const wk: string[] = ['周日', '周一', '周二', '周三', '周四', '周五', '周六'];
  return `${d.getFullYear() !== now.getFullYear() ? `${d.getFullYear()}年` : ''}${mdDate(ms)} ${wk[d.getDay()]}`;
}

/** 类别小标签配色走主题语义色（浅色/夜间自动切换，对齐原版 categoryColor 的深浅两套）。 */
function catColor(cat: string): Resource {
  if (cat === '待办') {
    return AppColors.primary;
  }
  if (cat === '约定' || cat === '决定') {
    return AppColors.success;
  }
  if (cat === '备忘') {
    return AppColors.blue;
  }
  if (cat === '灵感') {
    return AppColors.violet;
  }
  if (cat === '关键信息') {
    return AppColors.danger;
  }
  if (cat === '寻物') {
    return AppColors.blue;
  }
  return AppColors.amber;
}

function catBg(cat: string): Resource {
  if (cat === '待办') {
    return AppColors.primarySoft;
  }
  if (cat === '约定' || cat === '决定') {
    return AppColors.successSoft;
  }
  if (cat === '备忘') {
    return AppColors.blueSoft;
  }
  if (cat === '灵感') {
    return AppColors.violetSoft;
  }
  if (cat === '关键信息') {
    return AppColors.dangerSoft;
  }
  if (cat === '寻物') {
    return AppColors.blueSoft;
  }
  return AppColors.amberSoft;
}

function baseIdOf(id: string): string {
  const h: number = id.indexOf('#');
  return h >= 0 ? id.substring(0, h) : id;
}

/** 轮写 id（day_epoch_idx，可带 #拆句后缀）→ 段文件索引键 epoch_idx。 */
function segKeyOf(id: string): string {
  const parts: string[] = baseIdOf(id).split('_');
  if (parts.length < 3) {
    return baseIdOf(id);
  }
  return `${parts[parts.length - 2]}_${parts[parts.length - 1]}`;
}

/** 轮写 id 里的段起点毫秒（就是 WAV 文件里的 epoch）。 */
function segEpochOf(id: string): number {
  const parts: string[] = baseIdOf(id).split('_');
  if (parts.length < 3) {
    return 0;
  }
  const n: number = Number(parts[parts.length - 2]);
  return Number.isNaN(n) ? 0 : n;
}

function clamp01(v: number): number {
  return v < 0 ? 0 : (v > 1 ? 1 : v);
}

/** 同一录音段、同一说话人的连续句子并成一组（对齐原版 SpeakerLines）。 */
interface LineGroup {
  key: string;
  segKey: string;
  speakerKey: string;
  label: string;
  initial: string;
  colorKey: string;
  hasAudio: boolean;
  rows: TranscriptRow[];
}

/** 一个还要游的录音段在本次播放时间线里的跨度。 */
interface EvSpan {
  key: string;
  path: string;
  epochMs: number;
  startMs: number;
  endMs: number;
  lineStart: number;
  lineEnd: number;
}

interface EvLoc {
  span: number;
  absMs: number;
  lineIdx: number;
}

/** 详情底部等宽胶囊：@Component + @Prop，父状态（重点/已复制/确认删除）变化时才会刷新。 */
@Component
struct ActionChip {
  @Prop label: string = '';
  @Prop bg: ResourceColor = Color.Transparent;
  @Prop fg: ResourceColor = Color.Black;
  onTap: () => void = () => {};

  build() {
    Text(this.label)
      .fontSize(13).fontWeight(FontWeight.Medium).fontColor(this.fg)
      .textAlign(TextAlign.Center)
      .backgroundColor(this.bg)
      .padding({ left: 6, right: 6, top: 10, bottom: 10 })
      .borderRadius(19)
      .maxLines(1)
      .width('100%')
      .onClick(() => {
        this.onTap();
      })
  }
}

@Component
export struct EventSheetHost {
  @StorageProp('eventDataSeq') @Watch('onExternalRefresh') eventDataSeq: number = 0;
  /** 返回键关闭请求：由 MainShell 递增，触发下滑淡出后再卸载（对齐原版 ModalBottomSheet）。 */
  @StorageProp('eventSheetCloseSeq') @Watch('onCloseReq') sheetCloseSeq: number = 0;
  /** 夜间模式：RsCard 无阴影、补 0.5vp 细边。 */
  @StorageProp('appThemeDark') isDark: boolean = false;
  @Prop @Watch('onReq') reqSeq: number = 0;
  @Prop day: string = '';
  @Prop from: number = 0;
  @Prop to: number = 0;
  onClose: () => void = () => {};

  @State hasEv: boolean = false;
  @State ev: DigestEvent = {
    from: 0, to: 0, scene: '', title: '', summary: '', points: [], people: [], place: '', startMs: 0, endMs: 0
  };
  @State evIdx: number = -1;
  @State rows: TranscriptRow[] = [];
  @State allRows: TranscriptRow[] = [];
  @State dayItems: DigestItem[] = [];
  @State evItems: DigestItem[] = [];
  @State evItemStatus: string[] = [];
  @State groups: LineGroup[] = [];
  @State placeLabel: string = '';
  @State starred: boolean = false;
  @State panel: string = '';
  @State showOriginal: boolean = false;
  @State deleteArmed: boolean = false;
  @State copied: boolean = false;
  /** #240 环境（原版 EventEnvDetail）：标题「环境」+ 圆角胶囊；总开关/显示开关关掉或无数据时为空。 */
  @State envTags: string[] = [];
  @State envSounds: string[] = [];
  @State envMedia: boolean = false;

  // ---------- 原话播放（对齐原版 LinePlayer + InlinePlayer） ----------
  /** 详情里正在播（或暂停）的事件会话；false 时不显示内嵌播放器。 */
  @State playActive: boolean = false;
  @State playPlaying: boolean = false;
  /** 当前播放句 id（兼容拆句/跨段，高亮按 id 不按行号）。 */
  @State playingRowId: string = '';
  @State playLineIdx: number = 0;
  @State playSpanIdx: number = 0;
  @State playSegCount: number = 0;
  @State playPosMs: number = 0;
  @State playElapsedMs: number = 0;
  @State playTotalMs: number = 0;
  @State playSpeed: number = 1;
  @State playDragging: boolean = false;
  @State playDragFrac: number = 0;
  @State dragLineIdx: number = 0;
  @State dragSpanIdx: number = 0;
  @State dragElapsedMs: number = 0;
  private playRows: TranscriptRow[] = [];
  private playSpans: EvSpan[] = [];
  private playTimer: number = -1;
  private playToken: number = 0;
  private segPaths: Map<string, string> = new Map<string, string>();
  private rowOrder: Map<string, number> = new Map<string, number>();

  @State editTitle: string = '';
  @State editSummary: string = '';
  @State editPoints: string[] = [];
  @State todoContent: string = '';
  @State todoDue: string = '';
  @State copyMode: string = 'points';
  @State copyBusy: boolean = false;

  // ---------- 原版对齐：点击人物改名（RenamePersonSheet） ----------
  @State renameOld: string = '';
  @State renameName: string = '';
  @State renameWholeDay: boolean = true; // 默认「当天所有事件」，可选「只改这一件事」

  // ---------- 原版对齐：原话已改 → 重新整理（RedoSheet，只针对当前这件事） ----------
  @State redoScope: string = REDO_DIGEST;
  @State redoEst: RedoEstimate | undefined = undefined;
  @State redoBusy: boolean = false;
  @State redoStage: string = '';
  @State redoDone: boolean = false;
  @State redoUndone: boolean = false;
  @State redoErr: string = '';
  @State redoSummary: string = '';

  private deleteTimer: number = -1;
  /** #235 抽屉动效（对齐原版 ModalBottomSheet）：遮罩淡入淡出 + 面板自下滑入滑出。 */
  @State sheetA: number = 0;
  @State sheetY: number = 900;
  private sheetTimer: number = -1;
  private sheetClosing: boolean = false;
  /** #236 子面板切换后回到顶部（对齐原版独立 EditEventSheet/CopySheet 每次从顶部打开）。 */
  private sheetScroller: Scroller = new Scroller();

  aboutToAppear(): void {
    this.loadData();
    this.sheetA = 0;
    this.sheetY = 900;
    this.sheetTimer = setTimeout(() => {
      this.sheetTimer = -1;
      if (this.sheetClosing) {
        return;
      }
      this.getUIContext().animateTo(AppMotion.sheetInParam(), () => {
        this.sheetA = 1;
        this.sheetY = 0;
      });
    }, 16);
  }

  aboutToDisappear(): void {
    if (this.sheetTimer >= 0) {
      clearTimeout(this.sheetTimer);
      this.sheetTimer = -1;
    }
    if (this.deleteTimer >= 0) {
      clearTimeout(this.deleteTimer);
      this.deleteTimer = -1;
    }
    this.stopPlayback();
  }

  /** 子面板统一入口：同步到 store，返回键才知道先退哪一层；切换后回到面板顶部。 */
  private setPanel(p: string): void {
    this.panel = p;
    EventSheetStore.setPanel(p);
    if (p !== '') {
      try {
        this.sheetScroller.scrollEdge(Edge.Top);
      } catch (e) {
      }
    }
  }

  /** 上层 ItemSheet 编辑/删除后广播 eventDataSeq：只重读数据，不动当前子面板。 */
  onExternalRefresh(): void {
    if (this.reqSeq > 0) {
      this.stopPlayback();
      this.loadData();
    }
  }

  onReq(): void {
    this.stopPlayback();
    this.panel = '';
    this.showOriginal = false;
    this.copied = false;
    this.deleteArmed = false;
    this.loadData();
    const req = EventSheetStore.peek();
    const want: string = req !== null ? req.panel : '';
    if (want === 'edit') {
      this.editTitle = this.ev.title;
      this.editSummary = this.ev.summary;
      this.editPoints = this.ev.points !== undefined ? this.ev.points.slice() : [];
      this.panel = 'edit';
    } else if (want === 'todo') {
      this.todoContent = this.ev.title;
      this.todoDue = '';
      this.panel = 'todo';
    } else if (want === 'copy') {
      this.panel = 'copy';
    }
  }

  private loadData(): void {
    const ctx: common.UIAbilityContext = getContext(this) as common.UIAbilityContext;
    let dg: DigestResult = { events: [], items: [], doneIds: [] };
    let rows: TranscriptRow[] = [];
    try {
      SpeakerProfile.load(ctx);
      dg = MemoryStore.loadDay(ctx, this.day);
      rows = SegmentStore.loadTranscripts(ctx, this.day);
      // 段路径一次列目录建索引：点击原话/换段直接查表，不再每行 listFileSync 整目录（卡顿根因）。
      this.segPaths = Labels.segIndex(ctx, this.day);
    } catch (e) {
      log('event_sheet_load_error', `${e}`);
    }
    this.allRows = rows;
    this.dayItems = dg.items;
    this.rowOrder = new Map<string, number>();
    for (let i = 0; i < rows.length; i++) {
      this.rowOrder.set(rows[i].id, i);
    }
    let idx: number = -1;
    for (let i = 0; i < dg.events.length; i++) {
      const e: DigestEvent = dg.events[i];
      if (e.from === this.from && e.to === this.to) {
        idx = i;
        break;
      }
    }
    if (idx < 0) {
      // 兜底：同区间被改过行号时按起点匹配
      for (let i = 0; i < dg.events.length; i++) {
        if (dg.events[i].from === this.from) {
          idx = i;
          break;
        }
      }
    }
    if (idx < 0) {
      this.hasEv = false;
      this.evIdx = -1;
      this.rows = [];
      this.groups = [];
      this.evItems = [];
      this.evItemStatus = [];
      this.placeLabel = '';
      this.starred = false;
      this.envTags = [];
      this.envSounds = [];
      this.envMedia = false;
      return;
    }
    const e: DigestEvent = dg.events[idx];
    this.evIdx = idx;
    this.ev = e;
    this.hasEv = true;
    this.starred = Stars.has(Stars.load(ctx), this.day, e.from, e.to);
    this.rows = this.collectRows(e, rows);
    this.groups = this.buildGroups();
    this.evItems = this.eventItems();
    this.evItemStatus = this.statusesOf(ctx, this.evItems);
    // 地点：优先位置足迹停留点（原版 EventPlaceLine：📍 在家 / 在X），没有足迹再看整理时留下的 place。
    this.placeLabel = '';
    try {
      const st: number = this.startMsOf(e);
      const en: number = Math.max(this.endMsOf(e), st + 1000);
      let pl: string = LocationStore.placeLabelDuring(ctx, st, en);
      if (pl === '' && e.place !== undefined && e.place.trim() !== '') {
        const raw: string = e.place.trim();
        pl = raw.startsWith('在') ? raw : `在${raw}`;
      }
      this.placeLabel = pl;
    } catch (err) {
      this.placeLabel = '';
    }
    this.envTags = [];
    this.envSounds = [];
    this.envMedia = false;
    try {
      const s = EnvSound.getSettings(ctx);
      if (s.enabled && s.showInSummaries) {
        const es = EnvSound.eventSounds(ctx, this.day, { from: e.from, to: e.to });
        if (es !== undefined && (es.tags.length > 0 || es.sounds.length > 0 || es.media)) {
          const tags: string[] = [];
          for (let i = 0; i < es.tags.length; i++) {
            tags.push(EnvSoundRules.tagTitle(es.tags[i]));
          }
          const sounds: string[] = [];
          for (let i = 0; i < es.sounds.length; i++) {
            sounds.push(`有${EnvSoundRules.soundTitle(es.sounds[i])}`);
          }
          this.envTags = tags;
          this.envSounds = sounds;
          this.envMedia = es.media;
        }
      }
    } catch (err) {
      this.envTags = [];
      this.envSounds = [];
      this.envMedia = false;
    }
  }

  private pathForRow(r: TranscriptRow): string {
    const p: string | undefined = this.segPaths.get(segKeyOf(r.id));
    return p !== undefined ? p : '';
  }

  private speakerNameOf(r: TranscriptRow): string {
    const nm: string = r.spkName !== undefined && r.spkName !== null ? r.spkName.trim() : '';
    if (nm !== '') {
      return nm;
    }
    if (r.spkProfile !== undefined && r.spkProfile !== '') {
      return SpeakerProfile.profileName(r.day, r.spkProfile);
    }
    return '';
  }

  private speakerKeyOf(r: TranscriptRow): string {
    const nm: string = this.speakerNameOf(r);
    if (nm !== '') {
      return `n:${nm}`;
    }
    return `s:${r.speaker}`;
  }

  private speakerLabelOf(r: TranscriptRow): string {
    const nm: string = this.speakerNameOf(r);
    if (nm !== '') {
      return nm;
    }
    return `说话人${r.speaker + 1}`;
  }

  private speakerInitialOf(r: TranscriptRow): string {
    const nm: string = this.speakerNameOf(r);
    if (nm !== '') {
      return nm.substring(0, 1);
    }
    return `${r.speaker + 1}`;
  }

  /** 说话人配色：命名的人固定 我=主色 / 老婆=紫 / 其他=蓝；未命名按编号走五色轮（对齐原版 speakerColor）。 */
  private speakerColorOf(r: TranscriptRow): Resource {
    const nm: string = this.speakerNameOf(r);
    if (nm === '我') {
      return AppColors.primary;
    }
    if (nm === '老婆') {
      return AppColors.violet;
    }
    if (nm !== '') {
      return AppColors.blue;
    }
    const n: number = Math.abs(r.speaker) % 5;
    if (n === 0) {
      return AppColors.primary;
    }
    if (n === 1) {
      return AppColors.success;
    }
    if (n === 2) {
      return AppColors.violet;
    }
    if (n === 3) {
      return AppColors.blue;
    }
    return AppColors.amber;
  }

  private buildGroups(): LineGroup[] {
    const out: LineGroup[] = [];
    for (let i = 0; i < this.rows.length; i++) {
      const r: TranscriptRow = this.rows[i];
      const sk: string = this.speakerKeyOf(r);
      const key: string = `${segKeyOf(r.id)}|${sk}`;
      const has: boolean = this.pathForRow(r) !== '';
      if (out.length > 0 && out[out.length - 1].key === key) {
        out[out.length - 1].rows.push(r);
        if (has) {
          out[out.length - 1].hasAudio = true;
        }
        continue;
      }
      out.push({
        key: key, segKey: segKeyOf(r.id), speakerKey: sk, label: this.speakerLabelOf(r),
        initial: this.speakerInitialOf(r), colorKey: sk, hasAudio: has, rows: [r]
      });
    }
    return out;
  }

  /** 提取项状态（待办/待确认/完成/忽略）在加载时算一次，避免每次重绘/每帧刷新都全量扫待办。 */
  private statusesOf(ctx: common.UIAbilityContext, items: DigestItem[]): string[] {
    const out: string[] = [];
    let st: TodoState | undefined = undefined;
    try {
      st = MemoryStore.loadState(ctx);
    } catch (e) {
      st = undefined;
    }
    for (let i = 0; i < items.length; i++) {
      let label: string = '';
      if (st !== undefined) {
        const id: string = MemoryStore.todoId(this.day, items[i].content);
        if (st.done.indexOf(id) >= 0) {
          label = '已完成';
        } else if (st.ignored.indexOf(id) >= 0) {
          label = '已忽略';
        } else if (st.accepted.indexOf(id) >= 0) {
          label = '已接受';
        }
      }
      out.push(label);
    }
    return out;
  }

  private collectRows(e: DigestEvent, rows: TranscriptRow[]): TranscriptRow[] {
    if (e.from > 0 && e.to >= e.from && e.to <= rows.length) {
      const out: TranscriptRow[] = [];
      for (let i = e.from - 1; i < e.to; i++) {
        out.push(rows[i]);
      }
      return out;
    }
    const st: number = this.startMsOf(e);
    const en: number = this.endMsOf(e);
    const out: TranscriptRow[] = [];
    for (let i = 0; i < rows.length; i++) {
      if (rows[i].startMs >= st - 30000 && rows[i].startMs <= en + 30000) {
        out.push(rows[i]);
      }
    }
    return out;
  }

  private startMsOf(e: DigestEvent): number {
    if (e.startMs !== undefined && e.startMs > 0) {
      return e.startMs;
    }
    if (e.from > 0 && e.from <= this.allRows.length) {
      return this.allRows[e.from - 1].startMs;
    }
    return 0;
  }

  private endMsOf(e: DigestEvent): number {
    if (e.endMs !== undefined && e.endMs > (e.startMs !== undefined ? e.startMs : 0)) {
      return e.endMs;
    }
    if (e.to > 0 && e.to <= this.allRows.length) {
      const r: TranscriptRow = this.allRows[e.to - 1];
      return r.startMs + (r.durMs !== undefined && r.durMs > 0 ? r.durMs : 0);
    }
    return this.startMsOf(e);
  }

  private startMs(): number {
    return this.startMsOf(this.ev);
  }

  private endMs(): number {
    return this.endMsOf(this.ev);
  }

  /** 对齐原版 sceneLine：场景 + 分钟（地点单独一行 EventPlaceLine，不拼进来）。 */
  private sceneLine(): string {
    let s: string = this.ev.scene !== '' ? this.ev.scene : '其他';
    const dur: number = this.endMs() - this.startMs();
    if (dur >= 60000) {
      const mins: number = Math.round(dur / 60000);
      s += ` · ${mins} 分钟`;
    }
    return s;
  }

  private speakerColor(r: TranscriptRow): Resource {
    return this.speakerColorOf(r);
  }

  /** 属于这件事的提取项：按 rowId 落在事件行区间；老数据无 rowId 时用 Origin 兜底。 */
  private eventItems(): DigestItem[] {
    const out: DigestItem[] = [];
    const e: DigestEvent = this.ev;
    for (let i = 0; i < this.dayItems.length; i++) {
      const it: DigestItem = this.dayItems[i];
      const rowId: string = it.rowId !== undefined ? it.rowId : '';
      if (rowId !== '') {
        const at: number | undefined = this.rowOrder.get(rowId);
        const n: number = at !== undefined ? at + 1 : -1;
        if (n >= e.from && n <= e.to) {
          out.push(it);
        }
        continue;
      }
      // 老数据兜底：在事件原话里找最像的一句，命中就归到这件事
      const probe: string = it.content.trim();
      if (probe.length >= 4) {
        let hit: boolean = false;
        for (let k = 0; k < this.rows.length; k++) {
          const tx: string = this.rows[k].text ? this.rows[k].text : '';
          if (tx.indexOf(probe.substring(0, Math.min(6, probe.length))) >= 0) {
            hit = true;
            break;
          }
        }
        if (hit) {
          out.push(it);
        }
      }
    }
    return out;
  }

  /** 返回键关抽屉：走下滑淡出后再卸载（子面板返回仍由 MainShell 直接回主视图）。 */
  onCloseReq(): void {
    this.closeSheet();
  }

  private closeSheet(): void {
    if (this.sheetClosing) {
      return;
    }
    this.sheetClosing = true;
    this.stopPlayback();
    if (this.sheetTimer >= 0) {
      clearTimeout(this.sheetTimer);
      this.sheetTimer = -1;
    }
    this.getUIContext().animateTo(AppMotion.sheetOutParam(), () => {
      this.sheetA = 0;
      this.sheetY = 900;
    });
    this.sheetTimer = setTimeout(() => {
      this.sheetTimer = -1;
      this.onClose();
    }, AppMotion.SHEET_OUT_MS + 10);
  }

  // ---------- 操作 ----------

  private toggleStar(): void {
    const ctx: common.UIAbilityContext = getContext(this) as common.UIAbilityContext;
    const on: boolean = Stars.toggle(ctx, this.day, this.ev.from, this.ev.to, this.ev.title);
    this.starred = on;
    if (!on) {
      StarWatch.forget(ctx, this.day, this.ev.from, this.ev.to);
    }
    promptAction.showToast({ message: on ? '已标重点' : '已取消重点' });
  }

  private beginEdit(): void {
    this.editTitle = this.ev.title;
    this.editSummary = this.ev.summary;
    this.editPoints = this.ev.points !== undefined ? this.ev.points.slice() : [];
    this.setPanel('edit');
  }

  private setEditPoint(i: number, v: string): void {
    const next: string[] = this.editPoints.slice();
    next[i] = v;
    this.editPoints = next;
  }

  private addEditPoint(): void {
    if (this.editPoints.length >= 10) {
      return;
    }
    const next: string[] = this.editPoints.slice();
    next.push('');
    this.editPoints = next;
  }

  private removeEditPoint(i: number): void {
    const next: string[] = this.editPoints.slice();
    next.splice(i, 1);
    this.editPoints = next;
  }

  private saveEdit(): void {
    const title: string = this.editTitle.trim();
    const summary: string = this.editSummary.trim();
    if (title === '') {
      promptAction.showToast({ message: '标题不能为空' });
      return;
    }
    if (summary === '') {
      promptAction.showToast({ message: '摘要不能为空' });
      return;
    }
    const pts: string[] = [];
    for (let i = 0; i < this.editPoints.length; i++) {
      const p: string = this.editPoints[i].trim();
      if (p !== '') {
        pts.push(p);
      }
    }
    const ctx: common.UIAbilityContext = getContext(this) as common.UIAbilityContext;
    const old: DigestEvent = this.ev;
    const next: DigestEvent = {
      from: old.from, to: old.to, scene: old.scene, title: title, summary: summary, points: pts,
      people: old.people, place: old.place ? old.place : '',
      topicId: old.topicId, startMs: old.startMs, endMs: old.endMs, editedAt: Date.now(),
      origTitle: old.origTitle !== undefined ? old.origTitle : old.title,
      origSummary: old.origSummary !== undefined ? old.origSummary : old.summary,
      origPoints: old.origPoints !== undefined ? old.origPoints : old.points.slice(),
      // 改标题/摘要不动「原话已改」标记和人名改法
      transcriptEditedAt: old.transcriptEditedAt,
      peopleEdits: old.peopleEdits,
    };
    const dg: DigestResult = MemoryStore.loadDay(ctx, this.day);
    if (this.evIdx < 0 || this.evIdx >= dg.events.length) {
      promptAction.showToast({ message: '这件事已经不在了' });
      return;
    }
    const all: DigestEvent[] = dg.events.slice();
    all[this.evIdx] = next;
    MemoryStore.saveEvents(ctx, this.day, all);
    this.ev = next;
    this.setPanel('');
    this.showOriginal = false;
    promptAction.showToast({ message: '事件已保存' });
    log('event_sheet_edit', `${this.day}:${old.from}-${old.to}`);
  }

  private restoreOriginal(): void {
    const old: DigestEvent = this.ev;
    if (old.origTitle === undefined) {
      return;
    }
    const ctx: common.UIAbilityContext = getContext(this) as common.UIAbilityContext;
    const next: DigestEvent = {
      from: old.from, to: old.to, scene: old.scene, title: old.origTitle,
      summary: old.origSummary !== undefined ? old.origSummary : '',
      points: old.origPoints !== undefined ? old.origPoints.slice() : [],
      people: old.people, place: old.place ? old.place : '',
      topicId: old.topicId, startMs: old.startMs, endMs: old.endMs, editedAt: 0,
      transcriptEditedAt: old.transcriptEditedAt,
      peopleEdits: old.peopleEdits,
    };
    const dg: DigestResult = MemoryStore.loadDay(ctx, this.day);
    if (this.evIdx < 0 || this.evIdx >= dg.events.length) {
      return;
    }
    const all: DigestEvent[] = dg.events.slice();
    all[this.evIdx] = next;
    MemoryStore.saveEvents(ctx, this.day, all);
    this.ev = next;
    this.showOriginal = false;
    promptAction.showToast({ message: '已恢复整理原样' });
  }

  private beginCopy(): void {
    this.copied = false;
    this.setPanel('copy');
  }

  private copyText(): string {
    const e: DigestEvent = this.ev;
    const rows: TranscriptRow[] = this.rows;
    const lines: string[] = [];
    lines.push(e.title);
    const a: number = this.startMs();
    const b: number = this.endMs();
    const sameDay: boolean = fullDate(a) === fullDate(b);
    lines.push(`${fullDate(a)} ${clock(a)}–${sameDay ? '' : `${fullDate(b)} `}${clock(b)} · ${e.scene}`);
    if (this.copyMode !== 'lines') {
      if (e.summary.trim() !== '') {
        lines.push('');
        lines.push(e.summary.trim());
      }
      if (e.points.length > 0) {
        lines.push('');
        for (let i = 0; i < e.points.length; i++) {
          if (e.points[i].trim() !== '') {
            lines.push(`· ${e.points[i].trim()}`);
          }
        }
      }
      const items: DigestItem[] = this.eventItems();
      if (items.length > 0) {
        lines.push('');
        for (let i = 0; i < items.length; i++) {
          lines.push(`【${items[i].category}】${items[i].content}`);
        }
      }
    }
    if (this.copyMode !== 'points' && rows.length > 0) {
      lines.push('');
      lines.push('原话：');
      let lastDay: string = fullDate(rows[0].startMs);
      for (let i = 0; i < rows.length; i++) {
        const d: string = fullDate(rows[i].startMs);
        if (d !== lastDay) {
          lines.push(`—— ${d} ——`);
          lastDay = d;
        }
        lines.push(`${clock(rows[i].startMs)} ${this.speakerLabelOf(rows[i])}：${rows[i].text}`);
      }
    }
    return lines.join('\n');
  }

  private async doCopy(): Promise<void> {
    if (this.copyBusy) {
      return;
    }
    this.copyBusy = true;
    const text: string = this.copyText();
    let ok: boolean = false;
    try {
      const data: pasteboard.PasteData = pasteboard.createData(pasteboard.MIMETYPE_TEXT_PLAIN, text);
      await pasteboard.getSystemPasteboard().setData(data);
      ok = true;
    } catch (e) {
      log('event_sheet_copy_error', `${e}`);
    }
    this.copyBusy = false;
    if (ok) {
      this.setPanel('');
      this.copied = true;
      promptAction.showToast({ message: '已复制' });
    } else {
      promptAction.showToast({ message: '复制失败' });
    }
  }

  private beginTodo(): void {
    this.todoContent = this.ev.title;
    this.todoDue = '';
    this.setPanel('todo');
  }

  private saveTodo(): void {
    const content: string = this.todoContent.trim();
    if (content === '') {
      promptAction.showToast({ message: '待办内容不能为空' });
      return;
    }
    const ctx: common.UIAbilityContext = getContext(this) as common.UIAbilityContext;
    MemoryStore.addManual(ctx, content, this.todoDue.trim(), '');
    Reminders.sync(ctx).catch((e: Error) => {
      log('event_sheet_todo_sync_error', e.message);
    });
    this.setPanel('');
    promptAction.showToast({ message: '已存为待办' });
    log('event_sheet_save_todo', this.day);
  }

  private askAbout(): void {
    const q: string = `关于“${this.ev.title}”，还有哪些细节？`;
    Runtime.askPrefill = q;
    EventSheetStore.close();
    ShellNav.go(SHELL_TAB_ASK);
  }

  private armDelete(): void {
    if (this.deleteArmed) {
      this.doDelete();
      return;
    }
    this.deleteArmed = true;
    this.deleteTimer = setTimeout(() => {
      this.deleteArmed = false;
      this.deleteTimer = -1;
    }, 3000);
  }

  private doDelete(): void {
    const ctx: common.UIAbilityContext = getContext(this) as common.UIAbilityContext;
    const idx: number = this.evIdx;
    if (idx < 0) {
      return;
    }
    const title: string = this.ev.title;
    const r: PrivacyResult = Privacy.forgetEvent(ctx, this.day, idx);
    log('event_sheet_delete', `${this.day}:${idx}:${r.parts}p/${r.lines}l/${r.events}e/${r.items}i/${r.marks}m/${r.stars}s`);
    promptAction.showToast({
      message: `已删掉「${title}」· 原话 ${r.lines} 条 · 录音 ${r.parts} 段` + (r.items > 0 ? ` · 提取 ${r.items} 条` : '')
    });
    this.deleteArmed = false;
    this.closeSheet();
  }

  // ---------- 原话播放（对齐原版 LinePlayer / PlayTimeline / InlinePlayer） ----------

private spanDur(sp: EvSpan): number {
    return Math.max(1, sp.endMs - sp.startMs);
  }

  private prefixMs(spanIdx: number): number {
    let acc: number = 0;
    for (let i = 0; i < spanIdx && i < this.playSpans.length; i++) {
      acc += this.spanDur(this.playSpans[i]);
    }
    return acc;
  }

  private elapsedOf(spanIdx: number, absMs: number): number {
    if (spanIdx < 0 || spanIdx >= this.playSpans.length) {
      return 0;
    }
    const sp: EvSpan = this.playSpans[spanIdx];
    let inside: number = absMs - sp.startMs;
    if (inside < 0) {
      inside = 0;
    }
    const d: number = this.spanDur(sp);
    if (inside > d) {
      inside = d;
    }
    return this.prefixMs(spanIdx) + inside;
  }

  private lineAt(sp: EvSpan, absMs: number): number {
    let idx: number = sp.lineStart;
    for (let i = sp.lineStart; i <= sp.lineEnd && i < this.playRows.length; i++) {
      if (this.playRows[i].startMs <= absMs + 120) {
        idx = i;
      } else {
        break;
      }
    }
    return idx;
  }

  private locateElapsed(ms: number): EvLoc {
    const total: number = Math.max(1, this.playTotalMs);
    let e: number = ms;
    if (e < 0) {
      e = 0;
    }
    if (e > total) {
      e = total;
    }
    let acc: number = 0;
    for (let i = 0; i < this.playSpans.length; i++) {
      const sp: EvSpan = this.playSpans[i];
      const d: number = this.spanDur(sp);
      if (e <= acc + d || i === this.playSpans.length - 1) {
        let inside: number = e - acc;
        if (inside < 0) {
          inside = 0;
        }
        if (inside > d) {
          inside = d;
        }
        const abs: number = sp.startMs + inside;
        return { span: i, absMs: abs, lineIdx: this.lineAt(sp, abs) };
      }
      acc += d;
    }
    return { span: 0, absMs: 0, lineIdx: 0 };
  }

  /** 从第 startIdx 句开始按剩余原话重建播放队列（对齐原版 queue=lines.drop(index)）。 */
  private buildPlayQueue(startIdx: number): boolean {
    const q: TranscriptRow[] = [];
    for (let i = startIdx; i < this.rows.length; i++) {
      if (this.pathForRow(this.rows[i]) !== '') {
        q.push(this.rows[i]);
      }
    }
    if (q.length === 0) {
      return false;
    }
    const spans: EvSpan[] = [];
    let li: number = 0;
    while (li < q.length) {
      const key: string = segKeyOf(q[li].id);
      const path: string = this.pathForRow(q[li]);
      let epoch: number = segEpochOf(q[li].id);
      if (epoch <= 0) {
        epoch = q[li].startMs;
      }
      let end: number = li;
      let minS: number = q[li].startMs;
      let maxE: number = q[li].startMs + (q[li].durMs !== undefined && q[li].durMs > 0 ? q[li].durMs : 1);
      while (end + 1 < q.length && segKeyOf(q[end + 1].id) === key) {
        end++;
        const r: TranscriptRow = q[end];
        if (r.startMs < minS) {
          minS = r.startMs;
        }
        const re: number = r.startMs + (r.durMs !== undefined && r.durMs > 0 ? r.durMs : 1);
        if (re > maxE) {
          maxE = re;
        }
      }
      spans.push({
        key: key, path: path, epochMs: epoch, startMs: minS, endMs: Math.max(maxE, minS + 1),
        lineStart: li, lineEnd: end
      });
      li = end + 1;
    }
    this.playRows = q;
    this.playSpans = spans;
    this.playSegCount = spans.length;
    let total: number = 0;
    for (let i = 0; i < spans.length; i++) {
      total += this.spanDur(spans[i]);
    }
    this.playTotalMs = total;
    return true;
  }

  private initPlaySpeed(): void {
    const sp: number = Player.speed;
    this.playSpeed = (sp === 1.5 || sp === 2) ? sp : 1;
  }

  private async startFromIndex(startIdx: number): Promise<void> {
    if (!this.buildPlayQueue(startIdx)) {
      promptAction.showToast({ message: '这件事的原声已按保留时长清掉，文字还在' });
      return;
    }
    if (this.playSpeed !== 1 && this.playSpeed !== 1.5 && this.playSpeed !== 2) {
      this.playSpeed = 1;
    }
    const first: TranscriptRow = this.playRows[0];
    this.playActive = true;
    this.playPlaying = true;
    this.playDragging = false;
    this.playPosMs = first.startMs;
    this.playElapsedMs = this.elapsedOf(0, first.startMs);
    this.playLineIdx = 0;
    this.playSpanIdx = 0;
    this.playingRowId = first.id;
    this.ensureTicker();
    await this.startSpanAt(0, 0, first.startMs);
  }

  /**
   * 开播某一段的某一句。
   * 同一段文件且旧播放器还活着时直接 seek 复用（不重建 AVPlayer、不重新 open fd），
   * 这是点击原话不卡的关键；只有换到另一段录音才新建播放器。
   */
  private async startSpanAt(spanIdx: number, lineIdx: number, absMs: number): Promise<void> {
    if (spanIdx < 0 || spanIdx >= this.playSpans.length) {
      this.stopPlayback();
      return;
    }
    const token: number = ++this.playToken;
    const sp: EvSpan = this.playSpans[spanIdx];
    let li: number = lineIdx;
    if (li < sp.lineStart) {
      li = sp.lineStart;
    }
    if (li > sp.lineEnd) {
      li = sp.lineEnd;
    }
    this.playSpanIdx = spanIdx;
    this.playLineIdx = li;
    this.playingRowId = this.playRows[li].id;
    this.playPosMs = absMs;
    this.playElapsedMs = this.elapsedOf(spanIdx, absMs);
    this.playActive = true;
    this.playPlaying = true;
    let offset: number = absMs - sp.epochMs;
    if (offset < 0) {
      offset = 0;
    }
    if (Player.canReuse(sp.path)) {
      Player.setCallbacks(() => {
        this.handlePlayEnded();
      }, (text: string) => {
        this.onPlayNotice(text);
      });
      Player.setActiveSpeed(this.playSpeed);
      Player.seekTo(offset);
      if (!Player.playing) {
        Player.resume();
      }
      log('event_play_reuse', `${sp.key}:${Math.round(offset)}ms`);
      return;
    }
    const ok: boolean = await Player.play({
      path: sp.path,
      startSec: offset / 1000,
      speed: this.playSpeed,
      onEnded: () => {
        this.handlePlayEnded();
      },
      onNotice: (text: string) => {
        this.onPlayNotice(text);
      },
    });
    if (token !== this.playToken) {
      return;
    }
    if (!ok) {
      if (spanIdx + 1 < this.playSpans.length) {
        const nx: number = spanIdx + 1;
        const nsp: EvSpan = this.playSpans[nx];
        this.startSpanAt(nx, nsp.lineStart, nsp.startMs);
      } else {
        this.stopPlayback();
        promptAction.showToast({ message: '这些原声已清理或打不开，文字还在' });
      }
      return;
    }
    log('event_play_start', `${sp.key}:${Math.round(offset)}ms:${this.playSpeed}x`);
  }

  private handlePlayEnded(): void {
    if (!this.playActive || this.playSpans.length === 0) {
      return;
    }
    this.goNextSpan(this.playSpanIdx);
  }

  private onPlayNotice(text: string): void {
    this.playPlaying = false;
    promptAction.showToast({ message: text });
  }

  private goNextSpan(from: number): void {
    if (!this.playActive || from !== this.playSpanIdx) {
      return;
    }
    const nx: number = from + 1;
    if (nx < this.playSpans.length) {
      const sp: EvSpan = this.playSpans[nx];
      this.startSpanAt(nx, sp.lineStart, sp.startMs);
    } else {
      this.stopPlayback();
    }
  }

  private goPrevSpan(): void {
    if (!this.playActive || this.playSpans.length === 0 || this.playSpanIdx <= 0) {
      return;
    }
    const nx: number = this.playSpanIdx - 1;
    const sp: EvSpan = this.playSpans[nx];
    this.startSpanAt(nx, sp.lineStart, sp.startMs);
  }

  private goNextSpanTap(): void {
    if (!this.playActive || this.playSpans.length === 0 || this.playSpanIdx >= this.playSpans.length - 1) {
      return;
    }
    this.goNextSpan(this.playSpanIdx);
  }

  private togglePlayPause(): void {
    if (!this.playActive || !this.playingRowId) {
      return;
    }
    if (this.playPlaying) {
      Player.pauseUser();
      this.playPlaying = false;
    } else {
      Player.resume();
      this.playPlaying = true;
    }
    log('event_play_toggle', this.playPlaying ? 'play' : 'pause');
  }

  private onPlayRow(r: TranscriptRow): void {
    if (this.pathForRow(r) === '') {
      promptAction.showToast({ message: '这句的原声已按保留时长清掉，文字还在' });
      return;
    }
    if (this.playActive && this.playingRowId === r.id) {
      this.togglePlayPause();
      return;
    }
    let ri: number = -1;
    for (let i = 0; i < this.rows.length; i++) {
      if (this.rows[i].id === r.id) {
        ri = i;
        break;
      }
    }
    if (ri < 0) {
      return;
    }
    this.startFromIndex(ri);
  }

  private playEvent(): void {
    if (this.rows.length === 0) {
      return;
    }
    if (this.playSpeed !== 1 && this.playSpeed !== 1.5 && this.playSpeed !== 2) {
      this.playSpeed = 1;
    }
    this.startFromIndex(0);
  }

  private cycleSpeed(): void {
    if (this.playSpeed === 1) {
      this.playSpeed = 1.5;
    } else if (this.playSpeed === 1.5) {
      this.playSpeed = 2;
    } else {
      this.playSpeed = 1;
    }
    Player.setActiveSpeed(this.playSpeed);
    log('event_play_speed', this.playSpeed);
  }

  private seekFraction(frac: number): void {
    if (!this.playActive || this.playSpans.length === 0 || this.playTotalMs <= 0) {
      return;
    }
    const f: number = clamp01(frac);
    const target: EvLoc = this.locateElapsed(f * this.playTotalMs);
    const sp: EvSpan = this.playSpans[target.span];
    const lineId: string = this.playRows[target.lineIdx].id;
    if (target.span === this.playSpanIdx && Player.canReuse(sp.path)) {
      let offset: number = target.absMs - sp.epochMs;
      if (offset < 0) {
        offset = 0;
      }
      Player.seekTo(offset);
      this.playPosMs = target.absMs;
      this.playLineIdx = target.lineIdx;
      this.playingRowId = lineId;
      this.playElapsedMs = this.elapsedOf(target.span, target.absMs);
      log('event_play_seek', `${Math.round(f * 1000)}‰`);
      return;
    }
    this.startSpanAt(target.span, target.lineIdx, target.absMs);
  }

  private skipBy(deltaMs: number): void {
    if (!this.playActive || this.playTotalMs <= 0) {
      return;
    }
    const cur: number = this.playElapsedMs + deltaMs;
    this.seekFraction(clamp01(cur / this.playTotalMs));
  }

  private onSeekChange(value: number, mode: SliderChangeMode): void {
    if (!this.playActive || this.playTotalMs <= 0) {
      return;
    }
    const f: number = clamp01(value);
    if (mode === SliderChangeMode.Begin || mode === SliderChangeMode.Moving) {
      this.playDragging = true;
      this.playDragFrac = f;
      const loc: EvLoc = this.locateElapsed(f * this.playTotalMs);
      this.dragSpanIdx = loc.span;
      this.dragLineIdx = loc.lineIdx;
      this.dragElapsedMs = Math.round(f * this.playTotalMs);
    } else if (mode === SliderChangeMode.End) {
      this.playDragging = false;
      this.seekFraction(f);
    } else {
      this.seekFraction(f);
    }
  }

  private ensureTicker(): void {
    if (this.playTimer >= 0) {
      return;
    }
    this.playTimer = setInterval(() => {
      this.onPlayTick();
    }, 150);
  }

  private onPlayTick(): void {
    if (!this.playActive || this.playSpans.length === 0) {
      return;
    }
    const sp: EvSpan = this.playSpans[this.playSpanIdx];
    if (!Player.canReuse(sp.path)) {
      return;
    }
    if (Player.playing !== this.playPlaying) {
      this.playPlaying = Player.playing;
    }
    if (this.playDragging) {
      return;
    }
    const abs: number = sp.epochMs + Player.currentMs();
    this.playPosMs = abs;
    const li: number = this.lineAt(sp, abs);
    if (li !== this.playLineIdx) {
      this.playLineIdx = li;
      this.playingRowId = this.playRows[li].id;
    }
    this.playElapsedMs = this.elapsedOf(this.playSpanIdx, abs);
  }

  private stopPlayback(): void {
    this.playToken++;
    if (this.playTimer >= 0) {
      clearInterval(this.playTimer);
      this.playTimer = -1;
    }
    const had: boolean = this.playActive || this.playingRowId !== '';
    this.playActive = false;
    this.playPlaying = false;
    this.playingRowId = '';
    this.playLineIdx = 0;
    this.playSpanIdx = 0;
    this.playSegCount = 0;
    this.playPosMs = 0;
    this.playElapsedMs = 0;
    this.playTotalMs = 0;
    this.playDragging = false;
    this.playDragFrac = 0;
    this.playRows = [];
    this.playSpans = [];
    if (had) {
      Player.stop();
    }
  }

  private exportEvent(): void {
    if (this.rows.length === 0) {
      return;
    }
    this.stopPlayback();
    const from: number = this.startMs();
    let to: number = Math.max(this.endMs(), from + 1000);
    // 事件最后一句的结束也包进来，避免截掉尾音。
    const last: TranscriptRow = this.rows[this.rows.length - 1];
    if (last.startMs + (last.durMs !== undefined ? last.durMs : 0) > to) {
      to = last.startMs + last.durMs;
    }
    const titleEv: ExportTitleEvent = { start: from, end: to, title: this.ev.title };
    const suggested: string = AudioExport.exportTitle([titleEv], from, to);
    router.pushUrl({
      url: 'pages/AudioExportPage',
      params: {
        day: this.day, fromMs: from, toMs: to, eventTitle: this.ev.title, suggestedTitle: suggested
      }
    });
    log('event_export', `${this.day}:${from}:${to}`);
  }

  // ---------- 人物改名（对齐原版 ResultEdits.rename + RenamePersonSheet） ----------

  private beginRename(old: string): void {
    this.stopPlayback();
    this.renameOld = old;
    this.renameName = old;
    this.renameWholeDay = true;
    this.setPanel('rename');
    log('event_rename_open', `${this.day}:${old}`);
  }

  private canSaveRename(): boolean {
    const nm: string = this.renameName.trim();
    return nm !== '' && nm !== this.renameOld;
  }

  private saveRename(): void {
    if (!this.canSaveRename()) {
      return;
    }
    const ctx: common.UIAbilityContext = getContext(this) as common.UIAbilityContext;
    const name: string = this.renameName.trim();
    const n: number = MemoryStore.renamePerson(ctx, this.day, this.ev.from, this.ev.to,
      this.renameOld, name, this.renameWholeDay);
    log('event_rename_save', `${this.renameOld}->${name}:${this.renameWholeDay ? 'day' : 'single'}:${n}e`);
    if (n <= 0) {
      promptAction.showToast({ message: '没改成：这件里没有这个人物' });
      return;
    }
    this.setPanel('');
    this.loadData();
    promptAction.showToast({
      message: this.renameWholeDay ? `已把当天同名的人都改为「${name}」` : `已改为「${name}」`
    });
  }

  // ---------- 原话已改 → 重新整理 / 关闭标记（对齐原版 transcriptEditedAt 流程） ----------

  private dismissEditMark(): void {
    const rev: number = this.ev.transcriptEditedAt !== undefined ? this.ev.transcriptEditedAt : 0;
    if (rev <= 0) {
      return;
    }
    const ctx: common.UIAbilityContext = getContext(this) as common.UIAbilityContext;
    const ok: boolean = MemoryStore.dismissTranscriptEdit(ctx, this.day, this.ev.from, this.ev.to, rev);
    log('event_edit_mark_dismiss', `${this.day}:${this.ev.from}-${this.ev.to}:${ok ? 1 : 0}`);
    this.loadData();
    promptAction.showToast({ message: ok ? '已关闭标记' : '标记已经变了，请再点一次' });
  }

  private beginRedo(): void {
    this.stopPlayback();
    this.redoScope = REDO_DIGEST;
    this.redoBusy = false;
    this.redoStage = '';
    this.redoDone = false;
    this.redoUndone = false;
    this.redoErr = '';
    this.redoSummary = '';
    this.setPanel('redo');
    this.refreshRedoEst();
    log('event_redo_open', `${this.day}:${this.ev.from}-${this.ev.to}`);
  }

  private refreshRedoEst(): void {
    if (!this.hasEv) {
      this.redoEst = undefined;
      return;
    }
    const ctx: common.UIAbilityContext = getContext(this) as common.UIAbilityContext;
    try {
      this.redoEst = Redo.estimate(ctx, this.day, [this.ev], this.redoScope);
    } catch (e) {
      this.redoEst = undefined;
    }
  }

  private setRedoScope(scope: string): void {
    if (this.redoBusy || this.redoScope === scope) {
      return;
    }
    this.redoScope = scope;
    this.redoErr = '';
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
    if (e.editedEvents > 0) {
      // 重新整理会覆盖事件标题/摘要/要点的手改；对齐原版提醒
      line += `\n${e.editedEvents} 件事你手动改过，重做会覆盖你的修改`;
    }
    return line;
  }

  private async doEventRedo(): Promise<void> {
    if (this.redoBusy || !this.hasEv) {
      return;
    }
    const ctx: common.UIAbilityContext = getContext(this) as common.UIAbilityContext;
    this.redoBusy = true;
    this.redoStage = '准备中…';
    this.redoErr = '';
    this.redoDone = false;
    this.redoUndone = false;
    this.redoSummary = '';
    log('event_redo_start', `${this.day}:${this.redoScope}`);
    try {
      const out: RedoOutcome = await Redo.run(ctx, this.day, [this.ev], this.redoScope,
        (stage: string) => {
          if (stage !== '') {
            this.redoStage = stage;
          }
        }, {});
      this.redoBusy = false;
      if (!out.ok) {
        this.redoErr = out.error;
        this.redoStage = '';
        log('event_redo_fail', `${this.day}:${out.error}`);
        return;
      }
      this.redoDone = true;
      this.redoStage = '';
      this.redoSummary = this.redoScope === REDO_DIGEST
        ? `已重新整理：整理出 ${out.events} 件事${out.items > 0 ? `、${out.items} 条内容` : ''}，原话没动`
        : `已重新转写并整理：${out.parts} 段录音，整理出 ${out.events} 件事`;
      log('event_redo_ok', `${this.day}:${out.events}e/${out.items}i/${out.parts}p`);
      // 事件可能已被新结果替换：只重读数据，完成卡片仍留在当前面板里
      this.loadData();
    } catch (e) {
      this.redoBusy = false;
      this.redoStage = '';
      this.redoErr = (e as Error).message;
      log('event_redo_error', `${this.day}:${e}`);
    }
  }

  private undoEventRedo(): void {
    if (this.redoBusy) {
      return;
    }
    const ctx: common.UIAbilityContext = getContext(this) as common.UIAbilityContext;
    const out: RedoOutcome = Redo.undo(ctx);
    log('event_redo_undo', `${this.day}:${out.ok ? 1 : 0}`);
    if (!out.ok) {
      this.redoErr = out.error;
      return;
    }
    this.redoDone = false;
    this.redoUndone = true;
    this.redoErr = '';
    this.redoSummary = `已恢复到重做前：${out.events} 件事`;
    this.loadData();
  }

  /** 当前/拖动预览对应的展示值（字幕三行、段号、进度、时间都跟手指走，松手才 seek）。 */
  private viewLineIdx(): number {
    return this.playDragging ? this.dragLineIdx : this.playLineIdx;
  }

  private viewSpanIdx(): number {
    return this.playDragging ? this.dragSpanIdx : this.playSpanIdx;
  }

  private viewElapsedMs(): number {
    return this.playDragging ? this.dragElapsedMs : this.playElapsedMs;
  }

  private playFraction(): number {
    if (this.playDragging) {
      return this.playDragFrac;
    }
    if (this.playTotalMs <= 0) {
      return 0;
    }
    return clamp01(this.playElapsedMs / this.playTotalMs);
  }

  private subtitleText(offsetFromMain: number): string {
    const cur: number = this.viewLineIdx();
    const idx: number = cur + offsetFromMain;
    if (idx < 0 || idx >= this.playRows.length) {
      return '';
    }
    return this.playRows[idx].text !== undefined ? this.playRows[idx].text : '';
  }

  private isRowPlaying(id: string): boolean {
    return this.playActive && this.playingRowId === id;
  }

  // ---------- UI ----------

  @Builder
  dragHandle() {
    Row().width(36).height(5).borderRadius(3).backgroundColor(AppColors.line)
      .margin({ top: 10, bottom: 8 })
  }

  @Builder
  sectionLabel(title: string) {
    Text(title)
      .fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
      .width('100%').padding({ top: 22, bottom: 10 })
  }

  @Builder
  mainView() {
    Column() {
      // 顶部：时间·场景 + 存待办 + 编辑
      Row({ space: 2 }) {
        Text(`${relativeDate(this.startMs())} ${clock(this.startMs())} – ${clock(this.endMs())} · ${this.sceneLine()}`)
          .fontSize(12).fontColor(AppColors.sub).lineHeight(17)
          .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
          .layoutWeight(1)
        Text('存待办').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
          .padding({ left: 10, right: 10, top: 4, bottom: 4 })
          .onClick(() => {
            this.beginTodo();
          })
        Text('编辑').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
          .padding({ left: 10, right: 6, top: 4, bottom: 4 })
          .onClick(() => {
            this.beginEdit();
          })
      }.width('100%').alignItems(VerticalAlign.Top)

      Text(this.ev.title)
        .fontSize(20).fontWeight(FontWeight.Bold).fontColor(AppColors.text).lineHeight(27)
        .width('100%').padding({ top: 4 })

      if (this.ev.people !== undefined && this.ev.people.length > 0) {
        Flex({ wrap: FlexWrap.Wrap }) {
          ForEach(this.ev.people, (nm: string) => {
            Text(nm).fontSize(13).fontColor(AppColors.primary)
              .padding({ left: 6, right: 6, top: 5, bottom: 5 })
              .onClick(() => {
                this.beginRename(nm);
              })
          }, (nm: string, i: number) => `ppl_${i}_${nm}`)
        }.width('100%')
      }

      // 原话被手改后的事件：对齐原版 EventSheet「原话已改」行（重新整理 / 关闭标记）
      if (this.ev.transcriptEditedAt !== undefined && this.ev.transcriptEditedAt > 0) {
        Row({ space: 6 }) {
          Text('原话已改').fontSize(12).fontColor(AppColors.sub).layoutWeight(1)
          Text('重新整理')
            .fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
            .backgroundColor(AppColors.primarySoft)
            .height(32).constraintSize({ minWidth: 76 }).textAlign(TextAlign.Center)
            .padding({ left: 12, right: 12 }).borderRadius(16)
            .onClick(() => {
              this.beginRedo();
            })
          Text('关闭标记')
            .fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
            .backgroundColor(AppColors.card)
            .height(32).constraintSize({ minWidth: 76 }).textAlign(TextAlign.Center)
            .padding({ left: 12, right: 12 }).borderRadius(16)
            .onClick(() => {
              this.dismissEditMark();
            })
        }.width('100%').alignItems(VerticalAlign.Center).padding({ top: 6 })
      }

      if (this.ev.editedAt !== undefined && this.ev.editedAt > 0) {
        if (this.ev.origTitle !== undefined) {
          Text(this.showOriginal ? '已编辑 · 收起原样' : '已编辑 · 查看原样')
            .fontSize(12).fontColor(AppColors.faint)
            .width('100%').padding({ top: 4, bottom: 2 })
            .onClick(() => {
              this.showOriginal = !this.showOriginal;
            })
          if (this.showOriginal) {
            Column({ space: 4 }) {
              Text('整理时原来写的').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.faint)
              Text(this.ev.origTitle !== undefined ? this.ev.origTitle : '')
                .fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub).width('100%')
              if (this.ev.origSummary !== undefined && this.ev.origSummary !== '') {
                Text(this.ev.origSummary).fontSize(12).fontColor(AppColors.sub).width('100%').lineHeight(18)
              }
              if (this.ev.origPoints !== undefined) {
                ForEach(this.ev.origPoints, (p: string, i: number) => {
                  Text(`· ${p}`).fontSize(12).fontColor(AppColors.sub).width('100%')
                }, (p: string, i: number) => `op_${i}`)
              }
              Text('恢复原样').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
                .padding({ top: 4, bottom: 2 })
                .onClick(() => {
                  this.restoreOriginal();
                })
            }
            .width('100%').padding(14).margin({ top: 6 }).backgroundColor(AppColors.cardSoft).borderRadius(16)
            .alignItems(HorizontalAlign.Start)
          }
        } else {
          Text('已编辑').fontSize(12).fontColor(AppColors.faint).width('100%').padding({ top: 4 })
        }
      }

      if (this.ev.summary !== undefined && this.ev.summary.trim() !== '') {
        Text(this.ev.summary).fontSize(15).fontColor(AppColors.text).lineHeight(22)
          .width('100%').padding({ top: 12 })
      }

      if (this.placeLabel !== '') {
        Text(`📍 ${this.placeLabel}`).fontSize(12).fontColor(AppColors.faint)
          .width('100%').padding({ top: 14 })
      }

      if (this.envTags.length > 0 || this.envSounds.length > 0 || this.envMedia) {
        Column() {
          Text('环境').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.faint)
            .width('100%')
          Flex({ wrap: FlexWrap.Wrap }) {
            ForEach(this.envTags, (t: string) => {
              Text(t).fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
                .backgroundColor(AppColors.cardSoft)
                .padding({ left: 10, right: 10, top: 4, bottom: 4 }).borderRadius(12)
                .margin({ right: 6, bottom: 6 })
            }, (t: string, i: number) => `envtag_${i}_${t}`)
            ForEach(this.envSounds, (t: string) => {
              Text(t).fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
                .backgroundColor(AppColors.primarySoft)
                .padding({ left: 10, right: 10, top: 4, bottom: 4 }).borderRadius(12)
                .margin({ right: 6, bottom: 6 })
            }, (t: string, i: number) => `envsnd_${i}_${t}`)
            if (this.envMedia) {
              Text('含疑似影视外放').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.faint)
                .backgroundColor(AppColors.cardSoft)
                .padding({ left: 10, right: 10, top: 4, bottom: 4 }).borderRadius(12)
                .margin({ right: 6, bottom: 6 })
            }
          }.width('100%').margin({ top: 6 })
        }
        .width('100%').padding({ top: 12 }).alignItems(HorizontalAlign.Start)
      }

      if (this.ev.points !== undefined && this.ev.points.length > 0) {
        this.sectionLabel('要点')
        ForEach(this.ev.points, (p: string, i: number) => {
          Row({ space: 10 }) {
            Row().width(5).height(5).borderRadius(2.5).backgroundColor(AppColors.primary)
              .margin({ top: 8 })
            Text(p).fontSize(15).fontColor(AppColors.text).lineHeight(22).layoutWeight(1)
          }.width('100%').alignItems(VerticalAlign.Top).padding({ top: 3, bottom: 3 })
        }, (p: string, i: number) => `pt_${i}_${p}`)
      }

      if (this.evItems.length > 0) {
        this.sectionLabel('提取出的内容')
        Column({ space: 8 }) {
          ForEach(this.evItems, (it: DigestItem, i: number) => {
            Column({ space: 6 }) {
              Row({ space: 6 }) {
                Text(it.category === '待办' && it.kind !== undefined && it.kind !== '' ? `待办 · ${it.kind}` : it.category)
                  .fontSize(12).fontWeight(FontWeight.Medium)
                  .fontColor(catColor(it.category)).backgroundColor(catBg(it.category))
                  .padding({ left: 9, right: 9, top: 3, bottom: 3 }).borderRadius(12).maxLines(1)
                  .textOverflow({ overflow: TextOverflow.Ellipsis })
                if (it.due !== undefined && it.due !== '') {
                  Blank()
                  Text(it.due).fontSize(12).fontColor(AppColors.primary).maxLines(1)
                    .textAlign(TextAlign.End)
                } else {
                  Blank()
                }
              }.width('100%').alignItems(VerticalAlign.Center)
              Text(it.content).fontSize(15).fontColor(AppColors.text).lineHeight(21).width('100%')
              if (i < this.evItemStatus.length && this.evItemStatus[i] !== '') {
                Text(this.evItemStatus[i]).fontSize(12).fontColor(AppColors.faint).width('100%')
              }
            }
            .width('100%').padding(14).backgroundColor(AppColors.card).borderRadius(22)
            .border({ width: 0.5, color: this.isDark ? AppColors.line : Color.Transparent })
            .shadow({
              radius: this.isDark ? 0 : 10,
              color: this.isDark ? Color.Transparent : AppColors.shadow,
              offsetX: 0, offsetY: 3
            })
            .alignItems(HorizontalAlign.Start)
            .onClick(() => {
              ItemSheetStore.open(this.day, it.content);
            })
          }, (it: DigestItem, i: number) => `ei_${i}_${it.content}`)
        }.width('100%')
      }

      // 原话（标题行：▶ 播放这件事 + 导出，与标题并排；正在播时下方内嵌播放器）
      Row({ space: 8 }) {
        Text('原话').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub).layoutWeight(1)
        if (this.rows.length > 0) {
          Text('▸ 播放这件事')
            .fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
            .backgroundColor(AppColors.primarySoft)
            .padding({ left: 12, right: 12, top: 6, bottom: 6 }).borderRadius(16)
            .onClick(() => {
              this.playEvent();
            })
          Text('导出')
            .fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
            .backgroundColor(AppColors.primarySoft)
            .padding({ left: 12, right: 12, top: 6, bottom: 6 }).borderRadius(16)
            .onClick(() => {
              this.exportEvent();
            })
        }
      }.width('100%').alignItems(VerticalAlign.Center).padding({ top: 22 })

      if (this.playActive) {
        Column() {
          this.inlinePlayer()
        }.width('100%').padding({ top: 10 })
      }

      Column({ space: 12 }) {
        if (this.rows.length === 0) {
          Text('原话加载中…').fontSize(13).fontColor(AppColors.faint).width('100%')
        } else {
          ForEach(this.groups, (g: LineGroup, i: number) => {
            this.speakerGroup(g)
          }, (g: LineGroup, i: number) => `grp_${g.key}_${i}`)
        }
      }
      .width('100%').padding(16).margin({ top: 10 })
      .backgroundColor(AppColors.card).borderRadius(22)
      .border({ width: 0.5, color: this.isDark ? AppColors.line : Color.Transparent })
      .shadow({
        radius: this.isDark ? 0 : 10,
        color: this.isDark ? Color.Transparent : AppColors.shadow,
        offsetX: 0, offsetY: 3
      })
      .alignItems(HorizontalAlign.Start)

      // 底部四等分操作（ActionChip 是 @Component @Prop，重点/已复制/确认删除状态变化会刷新）
      Row({ space: 8 }) {
        Row() {
          ActionChip({
            label: this.starred ? '取消重点' : '★ 重点',
            bg: this.starred ? AppColors.primary : AppColors.primarySoft,
            fg: this.starred ? AppColors.onAccent : AppColors.primary,
            onTap: () => {
              this.toggleStar();
            }
          })
        }.layoutWeight(1)

        Row() {
          ActionChip({
            label: this.copied ? '已复制' : '复制',
            bg: AppColors.card,
            fg: AppColors.text,
            onTap: () => {
              this.beginCopy();
            }
          })
        }.layoutWeight(1)

        Row() {
          ActionChip({
            label: '问问',
            bg: AppColors.card,
            fg: AppColors.text,
            onTap: () => {
              this.askAbout();
            }
          })
        }.layoutWeight(1)

        Row() {
          ActionChip({
            label: this.deleteArmed ? '确认删除' : '删除',
            bg: this.deleteArmed ? AppColors.danger : AppColors.dangerSoft,
            fg: this.deleteArmed ? Color.White : AppColors.danger,
            onTap: () => {
              this.armDelete();
            }
          })
        }.layoutWeight(1)
      }.width('100%').padding({ top: 22 }).alignItems(VerticalAlign.Center)

      if (this.deleteArmed) {
        Text('删除事件、原话和录音；已确认寻物记录、回顾和问问历史保留。无法恢复。')
          .fontSize(12).fontColor(AppColors.danger).lineHeight(17)
          .width('100%').padding({ top: 6, left: 4 })
      }
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  private groupColor(key: string): Resource {
    if (key === 'n:我') {
      return AppColors.primary;
    }
    if (key === 'n:老婆') {
      return AppColors.violet;
    }
    if (key.startsWith('n:')) {
      return AppColors.blue;
    }
    let n: number = 0;
    if (key.startsWith('s:')) {
      const v: number = Number(key.substring(2));
      if (!Number.isNaN(v)) {
        n = Math.abs(v) % 5;
      }
    }
    if (n === 0) {
      return AppColors.primary;
    }
    if (n === 1) {
      return AppColors.success;
    }
    if (n === 2) {
      return AppColors.violet;
    }
    if (n === 3) {
      return AppColors.blue;
    }
    return AppColors.amber;
  }

  /** 一段同说话人连续句（对齐原版 SpeakerLines）：26vp 头像圆 + 姓名/首句秒级时间/▶ + 逐句高亮。 */
  @Builder
  speakerGroup(g: LineGroup) {
    Row({ space: 10 }) {
      Stack({ alignContent: Alignment.Center }) {
        Row().width(26).height(26).borderRadius(13)
          .backgroundColor(this.groupColor(g.speakerKey)).opacity(0.14)
        Text(g.initial).fontSize(12).fontWeight(FontWeight.Medium)
          .fontColor(this.groupColor(g.speakerKey))
      }.width(26).height(26).margin({ top: 1 })

      Column({ space: 1 }) {
        Row({ space: 6 }) {
          Text(g.label).fontSize(12).fontWeight(FontWeight.Medium)
            .fontColor(this.groupColor(g.speakerKey)).maxLines(1)
          Text(clockSec(g.rows[0].startMs)).fontSize(12).fontColor(AppColors.faint).maxLines(1)
          if (g.hasAudio) {
            Text('▸').fontSize(12).fontColor(AppColors.primary)
          }
        }.width('100%').alignItems(VerticalAlign.Center).padding({ top: 3, bottom: 1 })

        ForEach(g.rows, (r: TranscriptRow, i: number) => {
          Text(r.text).fontSize(15).lineHeight(21)
            .fontColor(this.isRowPlaying(r.id) ? AppColors.primary : AppColors.text)
            .backgroundColor(this.isRowPlaying(r.id) ? AppColors.primarySoft : Color.Transparent)
            .padding({
              left: this.isRowPlaying(r.id) ? 6 : 0,
              right: this.isRowPlaying(r.id) ? 6 : 0,
              top: 2, bottom: 2
            })
            .borderRadius(8)
            .constraintSize({ maxWidth: '100%' })
            .copyOption(CopyOptions.LocalDevice)
            .onClick(() => {
              this.onPlayRow(r);
            })
        }, (r: TranscriptRow, i: number) => `line_${i}_${r.id}`)
      }.layoutWeight(1).alignItems(HorizontalAlign.Start)
    }.width('100%').alignItems(VerticalAlign.Top)
  }

  /** 内嵌播放器（对齐原版 PlayerBar.InlinePlayer）：标题/倍速/关闭 + 三行字幕 + 进度条 + 时间 + 控制行。 */
  @Builder
  inlinePlayer() {
    Column() {
      Row({ space: 8 }) {
        Text(this.playSegCount > 1
          ? `第 ${this.viewSpanIdx() + 1}/${this.playSegCount} 段录音`
          : '正在播放原声')
          .fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.faint)
          .layoutWeight(1).maxLines(1)
        Text(Player.label(this.playSpeed))
          .fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
          .backgroundColor(AppColors.primarySoft)
          .height(32).padding({ left: 11, right: 11 }).borderRadius(16)
          .textAlign(TextAlign.Center)
          .onClick(() => {
            this.cycleSpeed();
          })
        Text('✕').fontSize(14).fontColor(AppColors.faint)
          .width(32).height(32).textAlign(TextAlign.Center)
          .backgroundColor(AppColors.cardSoft).borderRadius(16)
          .onClick(() => {
            this.stopPlayback();
          })
      }.width('100%').alignItems(VerticalAlign.Center)

      Column({ space: 2 }) {
        Text(this.subtitleText(-1)).fontSize(12).fontColor(AppColors.faint).maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .width('100%').textAlign(TextAlign.Center).height(18)
        Text(this.subtitleText(0)).fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
          .lineHeight(20).maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
          .width('100%').textAlign(TextAlign.Center)
        Text(this.subtitleText(1)).fontSize(12).fontColor(AppColors.faint).maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .width('100%').textAlign(TextAlign.Center).height(18)
      }.width('100%').height(92).justifyContent(FlexAlign.Center)

      Slider({
        value: this.playFraction() * 1000,
        min: 0,
        max: 1000,
        step: 1,
        style: SliderStyle.OutSet
      })
        .trackColor(AppColors.primarySoft)
        .selectedColor(AppColors.primary)
        .blockColor(AppColors.primary)
        .trackThickness(4)
        .blockSize({ width: 14, height: 14 })
        .width('100%')
        .height(24)
        .onChange((value: number, mode: SliderChangeMode) => {
          this.onSeekChange(value / 1000, mode);
        })

      Row() {
        Text(mmss(this.viewElapsedMs())).fontSize(12).fontColor(AppColors.faint)
        Blank()
        Text(mmss(this.playTotalMs)).fontSize(12).fontColor(AppColors.faint)
      }.width('100%').padding({ top: 2, bottom: 6 })

      Stack({ alignContent: Alignment.Center }) {
        if (this.playSegCount > 1) {
          Row() {
            Text('‹ 上一段')
              .fontSize(12).fontWeight(FontWeight.Medium)
              .fontColor(this.viewSpanIdx() > 0 ? AppColors.primary : AppColors.faint)
              .backgroundColor(this.viewSpanIdx() > 0 ? AppColors.primarySoft : AppColors.cardSoft)
              .height(30).padding({ left: 5, right: 10 }).borderRadius(15)
              .onClick(() => {
                this.goPrevSpan();
              })
            Blank()
            Text('下一段 ›')
              .fontSize(12).fontWeight(FontWeight.Medium)
              .fontColor(this.viewSpanIdx() < this.playSegCount - 1 ? AppColors.primary : AppColors.faint)
              .backgroundColor(this.viewSpanIdx() < this.playSegCount - 1 ? AppColors.primarySoft : AppColors.cardSoft)
              .height(30).padding({ left: 10, right: 5 }).borderRadius(15)
              .onClick(() => {
                this.goNextSpanTap();
              })
          }.width('100%').alignItems(VerticalAlign.Center)
        }
        Row({ space: 14 }) {
          Text('−15').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
            .width(40).height(40).textAlign(TextAlign.Center)
            .backgroundColor(AppColors.primarySoft).borderRadius(20)
            .onClick(() => {
              this.skipBy(-15000);
            })
          Text(this.playPlaying ? 'Ⅱ' : '▸')
            .fontSize(15).fontWeight(FontWeight.Bold).fontColor(AppColors.onAccent)
            .width(46).height(46).textAlign(TextAlign.Center)
            .backgroundColor(AppColors.primary).borderRadius(23)
            .onClick(() => {
              this.togglePlayPause();
            })
          Text('+15').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
            .width(40).height(40).textAlign(TextAlign.Center)
            .backgroundColor(AppColors.primarySoft).borderRadius(20)
            .onClick(() => {
              this.skipBy(15000);
            })
        }.alignItems(VerticalAlign.Center)
      }.width('100%').height(52)
    }
    .width('100%').padding({ left: 16, right: 12, top: 10, bottom: 8 })
    .backgroundColor(AppColors.card).borderRadius(24)
    .border({ width: 0.5, color: this.isDark ? AppColors.line : Color.Transparent })
    .shadow({
      radius: this.isDark ? 0 : 22,
      color: this.isDark ? Color.Transparent : AppColors.shadow,
      offsetX: 0, offsetY: 4
    })
  }

  @Builder
  panelHeader(title: string, hint: string) {
    Row({ space: 8 }) {
      Text(title).fontSize(20).fontWeight(FontWeight.Bold).fontColor(AppColors.text).layoutWeight(1)
      Text('取消').fontSize(13).fontColor(AppColors.sub)
        .padding({ left: 10, right: 4, top: 4, bottom: 4 })
        .onClick(() => {
          this.setPanel('');
        })
    }.width('100%').alignItems(VerticalAlign.Center)
    if (hint !== '') {
      Text(hint).fontSize(12).fontColor(AppColors.faint).width('100%').padding({ top: 4, bottom: 8 })
    }
  }

  @Builder
  inputLabel(title: string) {
    Text(title).fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
      .width('100%').padding({ top: 10, bottom: 5 })
  }

  @Builder
  editView() {
    Column() {
      this.panelHeader('编辑这件事', '原话不会改；整理时的原样会保留，可以恢复')
      this.inputLabel('标题')
      TextInput({ text: this.editTitle, placeholder: '一句话说清这件事' })
        .fontSize(15).fontColor(AppColors.text).placeholderColor(AppColors.faint)
        .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(14).height(46).width('100%')
        .onChange((v: string) => {
          this.editTitle = v.substring(0, 40);
        })
      this.inputLabel('摘要')
      TextArea({ text: this.editSummary, placeholder: '发生了什么' })
        .fontSize(15).fontColor(AppColors.text).placeholderColor(AppColors.faint)
        .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(14).height(88).width('100%')
        .onChange((v: string) => {
          this.editSummary = v.substring(0, 400);
        })
      this.inputLabel('要点')
      ForEach(this.editPoints, (p: string, i: number) => {
        Row({ space: 4 }) {
          TextArea({ text: p, placeholder: '一条要点' })
            .fontSize(14).fontColor(AppColors.text).placeholderColor(AppColors.faint)
            .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(12).height(52).layoutWeight(1)
            .onChange((v: string) => {
              this.setEditPoint(i, v.substring(0, 120));
            })
          Text('✕').fontSize(16).fontColor(AppColors.faint)
            .padding({ left: 10, right: 10, top: 8, bottom: 8 })
            .onClick(() => {
              this.removeEditPoint(i);
            })
        }.width('100%').alignItems(VerticalAlign.Center)
      }, (p: string, i: number) => `edit_pt_${i}`)
      if (this.editPoints.length < 10) {
        Text('＋ 加一条').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
          .padding({ top: 8, bottom: 8 })
          .onClick(() => {
            this.addEditPoint();
          })
      }
      Button('保存').width('100%').height(44).fontSize(15).fontWeight(FontWeight.Medium)
        .backgroundColor(this.editTitle.trim() !== '' && this.editSummary.trim() !== '' ? AppColors.primary : AppColors.cardSoft)
        .fontColor(this.editTitle.trim() !== '' && this.editSummary.trim() !== '' ? AppColors.onAccent : AppColors.faint)
        .borderRadius(22).margin({ top: 16 })
        .onClick(() => {
          this.saveEdit();
        })
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder
  copyView() {
    Column() {
      this.panelHeader('复制这件事', '选择要复制的内容')
      Row({ space: 8 }) {
        ForEach(COPY_OPTS, (o: CopyOpt) => {
          Text(o.l).fontSize(13).fontWeight(FontWeight.Medium)
            .fontColor(this.copyMode === o.k ? AppColors.onAccent : AppColors.sub)
            .backgroundColor(this.copyMode === o.k ? AppColors.primary : AppColors.card)
            .padding({ left: 12, right: 12, top: 8, bottom: 8 }).borderRadius(17)
            .onClick(() => {
              this.copyMode = o.k;
            })
        }, (o: CopyOpt) => `cm_${o.k}`)
      }.width('100%').padding({ top: 4, bottom: 10 })
      Button(this.copyBusy ? '正在准备…' : '复制').width('100%').height(44).fontSize(15).fontWeight(FontWeight.Medium)
        .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(22)
        .enabled(!this.copyBusy)
        .onClick(() => {
          this.doCopy();
        })
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder
  todoView() {
    Column() {
      this.panelHeader('存为待办', '把这件事存成待办，内容可以改，也可以选个时间')
      this.inputLabel('内容')
      TextInput({ text: this.todoContent, placeholder: '要做什么' })
        .fontSize(15).fontColor(AppColors.text).placeholderColor(AppColors.faint)
        .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(14).height(46).width('100%')
        .onChange((v: string) => {
          this.todoContent = v;
        })
      this.inputLabel('时间（可空）')
      TextInput({ text: this.todoDue, placeholder: '例如 2026-12-21 10:00' })
        .fontSize(15).fontColor(AppColors.text).placeholderColor(AppColors.faint)
        .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(14).height(46).width('100%')
        .onChange((v: string) => {
          this.todoDue = v;
        })
      Button('存为待办').width('100%').height(44).fontSize(15).fontWeight(FontWeight.Medium)
        .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(22)
        .margin({ top: 16 })
        .onClick(() => {
          this.saveTodo();
        })
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder
  renameView() {
    Column() {
      this.panelHeader('修改人名', '同步修改所选事件中同名的“和谁”。')
      this.inputLabel('姓名')
      TextInput({ text: this.renameName, placeholder: '姓名' })
        .fontSize(15).fontColor(AppColors.text).placeholderColor(AppColors.faint)
        .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(14).height(46).width('100%')
        .onChange((v: string) => {
          this.renameName = v.substring(0, 20);
        })
      Row({ space: 8 }) {
        Text('当天所有事件')
          .fontSize(13).fontWeight(FontWeight.Medium)
          .fontColor(this.renameWholeDay ? AppColors.onAccent : AppColors.sub)
          .backgroundColor(this.renameWholeDay ? AppColors.primary : AppColors.card)
          .padding({ left: 12, right: 12, top: 8, bottom: 8 }).borderRadius(17)
          .onClick(() => {
            this.renameWholeDay = true;
          })
        Text('只改这一件事')
          .fontSize(13).fontWeight(FontWeight.Medium)
          .fontColor(!this.renameWholeDay ? AppColors.onAccent : AppColors.sub)
          .backgroundColor(!this.renameWholeDay ? AppColors.primary : AppColors.card)
          .padding({ left: 12, right: 12, top: 8, bottom: 8 }).borderRadius(17)
          .onClick(() => {
            this.renameWholeDay = false;
          })
      }.width('100%').padding({ top: 12, bottom: 10 })
      Button('保存').width('100%').height(44).fontSize(15).fontWeight(FontWeight.Medium)
        .backgroundColor(this.canSaveRename() ? AppColors.primary : AppColors.cardSoft)
        .fontColor(this.canSaveRename() ? AppColors.onAccent : AppColors.faint)
        .borderRadius(22).margin({ top: 6 })
        .enabled(this.canSaveRename())
        .onClick(() => {
          this.saveRename();
        })
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder
  redoView() {
    Column() {
      Row({ space: 8 }) {
        Text('重做 1 件事').fontSize(20).fontWeight(FontWeight.Bold).fontColor(AppColors.text).layoutWeight(1)
        if (!this.redoBusy) {
          Text('取消').fontSize(13).fontColor(AppColors.sub)
            .padding({ left: 10, right: 4, top: 4, bottom: 4 })
            .onClick(() => {
              if (this.redoDone || this.redoUndone) {
                this.closeSheet();
              } else {
                this.setPanel('');
              }
            })
        }
      }.width('100%').alignItems(VerticalAlign.Center)

      if (this.redoBusy) {
        Text(this.redoStage !== '' ? this.redoStage : '正在处理…')
          .fontSize(15).fontColor(AppColors.text).width('100%').padding({ top: 18 })
        Text('正在按新的原话重新整理，请稍候，不要退出应用。')
          .fontSize(12).fontColor(AppColors.faint).width('100%').padding({ top: 6 })
      } else if (this.redoDone || this.redoUndone) {
        Text(this.redoUndone ? '已撤销' : '做好了')
          .fontSize(17).fontWeight(FontWeight.Bold).fontColor(AppColors.text).width('100%').padding({ top: 16 })
        if (this.redoSummary !== '') {
          Text(this.redoSummary).fontSize(14).fontColor(AppColors.sub).lineHeight(20)
            .width('100%').padding({ top: 6 })
        }
        if (this.redoErr !== '') {
          Text(this.redoErr).fontSize(13).fontColor(AppColors.danger).lineHeight(19)
            .width('100%').padding({ top: 6 })
        }
        Row({ space: 8 }) {
          if (this.redoDone) {
            Button('撤销重做').height(44).fontSize(14).fontWeight(FontWeight.Medium)
              .backgroundColor(AppColors.card).fontColor(AppColors.text).borderRadius(22).layoutWeight(1)
              .onClick(() => {
                this.undoEventRedo();
              })
          }
          Button('好').height(44).fontSize(15).fontWeight(FontWeight.Medium)
            .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(22).layoutWeight(1)
            .onClick(() => {
              this.closeSheet();
            })
        }.width('100%').padding({ top: 16 })
      } else if (this.redoErr !== '') {
        Text('没做成').fontSize(17).fontWeight(FontWeight.Bold).fontColor(AppColors.text)
          .width('100%').padding({ top: 16 })
        Text(this.redoErr).fontSize(14).fontColor(AppColors.danger).lineHeight(20)
          .width('100%').padding({ top: 6 })
        Text('原来的事件和原话都没动。').fontSize(12).fontColor(AppColors.faint)
          .width('100%').padding({ top: 4 })
        Button('知道了').width('100%').height(44).fontSize(15).fontWeight(FontWeight.Medium)
          .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(22).margin({ top: 16 })
          .onClick(() => {
            this.redoErr = '';
            this.refreshRedoEst();
          })
      } else {
        Text('选择重做范围').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
          .width('100%').padding({ top: 14, bottom: 6 })
        Row({ space: 8 }) {
          Text('只重新整理')
            .fontSize(13).fontWeight(FontWeight.Medium)
            .fontColor(this.redoScope === REDO_DIGEST ? AppColors.onAccent : AppColors.sub)
            .backgroundColor(this.redoScope === REDO_DIGEST ? AppColors.primary : AppColors.card)
            .padding({ left: 12, right: 12, top: 8, bottom: 8 }).borderRadius(17)
            .onClick(() => {
              this.setRedoScope(REDO_DIGEST);
            })
          Text('重新转写并整理')
            .fontSize(13).fontWeight(FontWeight.Medium)
            .fontColor(this.redoScope === REDO_TRANS_DIGEST ? AppColors.onAccent : AppColors.sub)
            .backgroundColor(this.redoScope === REDO_TRANS_DIGEST ? AppColors.primary : AppColors.card)
            .padding({ left: 12, right: 12, top: 8, bottom: 8 }).borderRadius(17)
            .onClick(() => {
              this.setRedoScope(REDO_TRANS_DIGEST);
            })
        }.width('100%').alignItems(VerticalAlign.Center)

        Text(this.redoScope === REDO_DIGEST
          ? '只重新整理：原话和录音都不动，只把这件事重新整理一遍。'
          : '重新转写并整理：先用当前转写方式重转这段录音，再重新整理成事件。')
          .fontSize(13).fontColor(AppColors.sub).lineHeight(19).width('100%').padding({ top: 12 })
        if (this.redoEstLine() !== '') {
          Text(this.redoEstLine()).fontSize(12).fontColor(AppColors.sub).lineHeight(18)
            .width('100%').padding(14).margin({ top: 12 })
            .backgroundColor(AppColors.card).borderRadius(16)
        }
        Button('开始').width('100%').height(44).fontSize(15).fontWeight(FontWeight.Medium)
          .backgroundColor(this.redoEst !== undefined && this.redoEst.lines > 0 ? AppColors.primary : AppColors.cardSoft)
          .fontColor(this.redoEst !== undefined && this.redoEst.lines > 0 ? AppColors.onAccent : AppColors.faint)
          .borderRadius(22).margin({ top: 16 })
          .enabled(this.redoEst !== undefined && this.redoEst.lines > 0)
          .onClick(() => {
            this.doEventRedo();
          })
      }
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  build() {
    Stack({ alignContent: Alignment.Bottom }) {
      Column()
        .width('100%').height('100%')
        .backgroundColor('#99000000')
        .opacity(this.sheetA)
        .onClick(() => {
          this.closeSheet();
        })
      Column() {
        this.dragHandle()
        Scroll(this.sheetScroller) {
          Stack({ alignContent: Alignment.TopStart }) {
            if (this.panel === 'redo') {
              // 重做面板独立于事件是否存在：重做成功后旧事件可能已被新结果替换，完成卡片仍要能显示/撤销
              Column() { this.redoView() }
                .width('100%').alignItems(HorizontalAlign.Start).transition(AppMotion.panelEffect())
            } else if (!this.hasEv) {
              Column() {
                Text('这件事已经不在了').fontSize(15).fontColor(AppColors.sub)
                  .width('100%').textAlign(TextAlign.Center).padding({ top: 40, bottom: 20 })
                Button('关闭').height(40).fontSize(14)
                  .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(20)
                  .onClick(() => {
                    this.closeSheet();
                  })
              }.width('100%').alignItems(HorizontalAlign.Start).transition(AppMotion.panelEffect())
            } else if (this.panel === 'edit') {
              Column() { this.editView() }
                .width('100%').alignItems(HorizontalAlign.Start).transition(AppMotion.panelEffect())
            } else if (this.panel === 'copy') {
              Column() { this.copyView() }
                .width('100%').alignItems(HorizontalAlign.Start).transition(AppMotion.panelEffect())
            } else if (this.panel === 'todo') {
              Column() { this.todoView() }
                .width('100%').alignItems(HorizontalAlign.Start).transition(AppMotion.panelEffect())
            } else if (this.panel === 'rename') {
              Column() { this.renameView() }
                .width('100%').alignItems(HorizontalAlign.Start).transition(AppMotion.panelEffect())
            } else {
              Column() { this.mainView() }
                .width('100%').alignItems(HorizontalAlign.Start).transition(AppMotion.panelEffect())
            }
          }
          .width('100%')
          .padding({ left: 20, right: 20, bottom: 36 })
        }
        .scrollBar(BarState.Off)
        .align(Alignment.Top)
        .width('100%')
        .layoutWeight(1)
      }
      .width('100%')
      .height('88%')
      .backgroundColor(AppColors.bg)
      .borderRadius({ topLeft: 26, topRight: 26 })
      .clip(true)
      .translate({ y: this.sheetY })
      .onClick(() => {
        // 吞掉面板内部点击，避免误触背景关闭
      })
    }
    .width('100%').height('100%')
    .zIndex(30)
  }
}
