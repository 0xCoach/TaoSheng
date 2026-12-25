/**
 * 记忆/待办数据层：读 digest/<day>.json，合并所有天的 items，
 * 把「完成 / 隐藏 / 手动新增」落到 todos_state.json。
 * 页面只读这里，不直接改 digest 文件；重新整理不会丢完成状态（按 day|content 认）。
 */
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Digest, DigestEvent, DigestItem, DigestResult, DigestTodo, DigestIgnored,
  DigestDoneHint } from './Digest';
import { SegmentStore, TranscriptRow } from './SegmentStore';
import { Topic } from './Topic';
import { DigestRun } from './DigestRun';
import { EnvSound } from './EnvSound';
import { DigestReadiness } from './DigestReadiness';
import { AppFlags } from './Settings';
import { ManualTodoDraft } from './ManualTodo';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function dayOf(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

function readText(path: string): string {
  const st: fileIo.Stat = fileIo.statSync(path);
  const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
  const buf: ArrayBuffer = new ArrayBuffer(st.size);
  fileIo.readSync(f.fd, buf);
  fileIo.closeSync(f);
  return util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
}

export interface TodoItem {
  id: string;
  day: string;
  category: string;
  kind: string;
  content: string;
  due: string;
  who: string;
  done: boolean;
  manual: boolean;
  /** 还在「待确认」里，没进未完成列表。 */
  pending: boolean;
  /** 强提醒：到点响铃震动，直到回应（交给系统代理提醒）。 */
  strong: boolean;
  createdAt: number;
  /** 完成日期（YYYY-MM-DD），没完成或老数据为空。 */
  doneDay: string;
  /** 判定完成的依据原话；手动勾选、老数据为空。 */
  doneHint: string;
  /** 合并进来的条数，0 表示没合并过。 */
  mergedCount: number;
  /** 原话出处行 id（当天转写行）；空=老数据，由 Origin.locate 按文字兜底。 */
  srcRowId: string;
}

/** ItemSheet「还说过 N 次」用：被合并隐藏的条目明细。 */
export interface MergedEntry {
  id: string;
  content: string;
  day: string;
  due: string;
  who: string;
}

/** 一次合并的留痕：保留项原来的内容与并入的条目 id，用于拆回。 */
interface MergedRecord {
  ids: string[];
  content: string;
  due: string;
  who: string;
  at: number;
}

interface ManualTodo {
  id: string;
  day: string;
  category: string;
  kind: string;
  content: string;
  due: string;
  who: string;
  createdAt: number;
  /** 手动新增来源：typed 点按打字 / voice 按住说话（对齐原版 origin）。 */
  origin?: string;
  /** 手动新增时的原话，确认页与后续追溯用（对齐原版 sourceText）。 */
  sourceText?: string;
}

/**
 * 待办三态（对齐原版：待确认 → 进行中 → 已完成）。
 * 整理刚产出的待办一律落在「待确认」，要人逐条接受才进未完成列表；
 * 手动新增的待办按原版直接进进行中。
 * seeded 只用于老数据迁移：第一次加载本版本时，把此前已有的条目全部视为已接受，
 * 否则历史待办会一股脑涌进待确认。
 */
export interface TodoState {
  done: string[];
  hidden: string[];
  manual: ManualTodo[];
  accepted: string[];
  ignored: string[];
  /**
   * 被改过原文的旧 id。原版说“改过的内容以后重新整理也不会被覆盖”，
   * 我们的 id 由「日期|内容」拼成，改了内容旧 id 就空了，下一次整理会把原句再提一遍。
   * 这里留墓碑：合并新提取项时看见旧 id 直接跳过。
   */
  edited: string[];
  /** 开了强提醒的待办 id。 */
  strong: string[];
  /** 待办 id → 完成日期（YYYY-MM-DD）。老数据没有这张表，按空处理。 */
  doneAt: Record<string, string>;
  /** 待办 id → 判定完成的依据原话。 */
  doneHints: Record<string, string>;
  /** 保留项 id → 合并留痕。 */
  merged: Record<string, MergedRecord>;
  /**
   * 没定日子的待办（「随时做」）的手动顺序：id 数组，先出现的排前面。
   * 只存这一类 id——有到期的永远按到期时间排，用户拖动顺序只对手头这些随时做的事有意义。
   */
  order: string[];
  seeded: boolean;
}

/** 条目（digest item + 手动待办合并后的统一视图）；搜索内核按它分流待办/记忆。 */
export interface StoredItem {
  id: string;
  day: string;
  category: string;
  kind: string;
  content: string;
  due: string;
  who: string;
  createdAt: number;
  /** 原话出处（当天转写行 id）；老数据没有，界面用 Origin.locate 兜底。 */
  rowId?: string;
}

function emptyState(): TodoState {
  return { done: [], hidden: [], manual: [], accepted: [], ignored: [], edited: [], strong: [],
    doneAt: {}, doneHints: {}, merged: {}, order: [], seeded: false };
}

/** 近义待办合并：只做保守的本地归一化，不调模型，避免把不同的事误合。 */
function normTodo(s: string): string {
  let t: string = s.trim();
  const prefixes: string[] = ['记得', '提醒我', '别忘了', '帮我', '麻烦', '请', '需要', '要'];
  let changed: boolean = true;
  while (changed) {
    changed = false;
    for (let i = 0; i < prefixes.length; i++) {
      if (t.startsWith(prefixes[i])) {
        t = t.substring(prefixes[i].length).trim();
        changed = true;
      }
    }
  }
  const punct: string[] = ['，', '。', '！', '？', '、', ',', '.', '!', '?', ';', '；', ':', '：',
    ' ', '\n', '\t', '（', '）', '(', ')', '“', '”', '"', '《', '》'];
  for (let i = 0; i < punct.length; i++) {
    t = t.split(punct[i]).join('');
  }
  t = t.split('缴').join('交');
  t = t.split('致电').join('打电话');
  t = t.split('购买').join('买');
  t = t.split('采购').join('买');
  if (t.endsWith('一下')) {
    t = t.substring(0, t.length - 2);
  }
  return t;
}

function bigrams(s: string): string[] {
  const out: string[] = [];
  for (let i = 0; i + 1 < s.length; i++) {
    out.push(s.substring(i, i + 2));
  }
  return out;
}

function diceGrams(x: string[], y: string[]): number {
  if (x.length === 0 || y.length === 0) {
    return 0;
  }
  let hit: number = 0;
  const used: boolean[] = [];
  for (let i = 0; i < y.length; i++) {
    used.push(false);
  }
  for (let i = 0; i < x.length; i++) {
    for (let j = 0; j < y.length; j++) {
      if (!used[j] && x[i] === y[j]) {
        used[j] = true;
        hit++;
        break;
      }
    }
  }
  return (2 * hit) / (x.length + y.length);
}

/** 相似待办比较的预计算键：原文归一化和二元组只算一次，避免 O(N²) 组对里反复 split。 */
interface TodoSimKey {
  due: string;
  norm: string;
  grams: string[];
}

function todoSimKey(t: TodoItem): TodoSimKey {
  const norm: string = normTodo(t.content);
  return { due: t.due, norm: norm, grams: bigrams(norm) };
}

function similarKey(a: TodoSimKey, b: TodoSimKey): boolean {
  if (!dueCompatible(a.due, b.due)) {
    return false;
  }
  const x: string = a.norm;
  const y: string = b.norm;
  if (x === '' || y === '') {
    return false;
  }
  if (x === y) {
    return true;
  }
  if (x.length >= 4 && y.length >= 4 && (x.includes(y) || y.includes(x))) {
    return true;
  }
  if (x.length < 4 || y.length < 4) {
    return false;
  }
  return diceGrams(a.grams, b.grams) >= 0.72;
}

function diceSimilar(a: string, b: string): number {
  const x: string[] = bigrams(a);
  const y: string[] = bigrams(b);
  if (x.length === 0 || y.length === 0) {
    return a === b ? 1 : 0;
  }
  return diceGrams(x, y);
}

function dueDay(s: string): string {
  const t: string = s.trim();
  if (t.length >= 10 && t.charAt(4) === '-' && t.charAt(7) === '-') {
    return t.substring(0, 10);
  }
  return '';
}

function dueCompatible(a: string, b: string): boolean {
  const da: string = dueDay(a);
  const db: string = dueDay(b);
  return da === '' || db === '' || da === db;
}

function similarTodo(a: TodoItem, b: TodoItem): boolean {
  if (!dueCompatible(a.due, b.due)) {
    return false;
  }
  const x: string = normTodo(a.content);
  const y: string = normTodo(b.content);
  if (x === '' || y === '') {
    return false;
  }
  if (x === y) {
    return true;
  }
  if (x.length >= 4 && y.length >= 4 && (x.includes(y) || y.includes(x))) {
    return true;
  }
  if (x.length < 4 || y.length < 4) {
    return false;
  }
  return diceSimilar(x, y) >= 0.72;
}

export interface TodoMergeGroup {
  keep: TodoItem;
  drop: TodoItem[];
}

export class MemoryStore {
  /** 同一时刻只允许一条日常整理在跑：同一 date 的后来调用共享同一个 Promise，不同 date 串行等待。 */
  private static digestInflight: Promise<DigestResult> | null = null;
  private static digestInflightDay: string = '';

  static today(): string {
    return dayOf(Date.now());
  }

  static digestDays(ctx: common.Context): string[] {
    const out: string[] = [];
    const dir: string = `${ctx.filesDir}/digest`;
    if (!fileIo.accessSync(dir)) {
      return out;
    }
    try {
      const names: string[] = fileIo.listFileSync(dir);
      for (let i = 0; i < names.length; i++) {
        const n: string = names[i];
        if (n.length === 15 && n.charAt(4) === '-' && n.charAt(7) === '-' && n.endsWith('.json')) {
          out.push(n.substring(0, 10));
        }
      }
    } catch (e) {
      log('memory_days_error', `${e}`);
    }
    out.sort();
    out.reverse();
    return out;
  }

  static transcriptDays(ctx: common.Context): string[] {
    const out: string[] = [];
    const dir: string = `${ctx.filesDir}/transcripts`;
    if (!fileIo.accessSync(dir)) {
      return out;
    }
    try {
      const names: string[] = fileIo.listFileSync(dir);
      for (let i = 0; i < names.length; i++) {
        const n: string = names[i];
        if (n.length === 16 && n.charAt(4) === '-' && n.charAt(7) === '-' && n.endsWith('.jsonl')) {
          out.push(n.substring(0, 10));
        }
      }
    } catch (e) {
      log('memory_tdays_error', `${e}`);
    }
    out.sort();
    out.reverse();
    return out;
  }

  static allDays(ctx: common.Context): string[] {
    const seen: string[] = [];
    const a: string[] = MemoryStore.digestDays(ctx);
    const b: string[] = MemoryStore.transcriptDays(ctx);
    for (let i = 0; i < a.length; i++) {
      if (!seen.includes(a[i])) {
        seen.push(a[i]);
      }
    }
    for (let i = 0; i < b.length; i++) {
      if (!seen.includes(b[i])) {
        seen.push(b[i]);
      }
    }
    seen.sort();
    seen.reverse();
    return seen;
  }

  static loadDay(ctx: common.Context, day: string): DigestResult {
    const empty: DigestResult = { events: [], items: [], doneIds: [] };
    const path: string = `${ctx.filesDir}/digest/${day}.json`;
    if (!fileIo.accessSync(path)) {
      return empty;
    }
    try {
      const raw: string = readText(path);
      const rd: DigestResult = JSON.parse(raw) as DigestResult;
      const out: DigestResult = { events: [], items: [], doneIds: [] };
      if (rd.events) {
        for (let i = 0; i < rd.events.length; i++) {
          const e: DigestEvent = rd.events[i];
          out.events.push({
            from: e.from ? e.from : 0,
            to: e.to ? e.to : 0,
            scene: e.scene ? e.scene : '其他',
            title: e.title ? e.title : '',
            summary: e.summary ? e.summary : '',
            points: e.points ? e.points : [],
            people: e.people ? e.people : [],
            place: e.place ? e.place : '',
            // 起止毫秒与「手动改过」必须带回来：重做要按真实时间算区间、
            // 并据 editedAt 提醒「这件你改过，重做会覆盖」。topicId 不带：
            // 带回来会被 Digest.save 再 append 一次，专题事件变两条。
            startMs: e.startMs ? e.startMs : 0,
            endMs: e.endMs ? e.endMs : 0,
            editedAt: e.editedAt ? e.editedAt : 0,
            origTitle: e.origTitle,
            origSummary: e.origSummary,
            origPoints: e.origPoints,
            transcriptEditedAt: e.transcriptEditedAt ? e.transcriptEditedAt : 0,
            peopleEdits: MemoryStore.cleanChanges(e.peopleEdits),
          });
        }
      }
      if (rd.items) {
        for (let i = 0; i < rd.items.length; i++) {
          const it: DigestItem = rd.items[i];
          if (it.content && it.content !== '') {
            out.items.push({
              category: it.category ? it.category : '关键信息',
              kind: it.kind ? it.kind : '',
              content: it.content,
              due: it.due ? it.due : '',
              who: it.who ? it.who : '',
              // 读盘也要带出处：整理页靠它直接定位到原声，不用再走文字兜底。
              rowId: it.rowId,
            });
          }
        }
      }
      return out;
    } catch (e) {
      log('memory_day_error', `${day}:${e}`);
      return empty;
    }
  }

  static transcripts(ctx: common.Context, day: string): TranscriptRow[] {
    return SegmentStore.loadTranscripts(ctx, day);
  }

  // ---------- 原话已改标记 + 人名修改（对齐原版 transcriptEditedAt / peopleEditsJson / ResultEdits） ----------

  private static cleanChanges(src?: Record<string, string>): Record<string, string> | undefined {
    if (src === undefined || src === null) {
      return undefined;
    }
    const out: Record<string, string> = {};
    const ks: string[] = Object.keys(src);
    let any: boolean = false;
    for (let i = 0; i < ks.length; i++) {
      const k: string = ks[i];
      const v: string = src[k];
      if (k !== '' && v !== undefined && v !== null && v.trim() !== '') {
        out[k] = v;
        any = true;
      }
    }
    return any ? out : undefined;
  }

  /** 一条事件身上累计的人名改法（旧名→新名），对齐原版 nameChanges()。 */
  static nameChanges(e: DigestEvent): Record<string, string> {
    const out: Record<string, string> = {};
    const src: Record<string, string> | undefined = MemoryStore.cleanChanges(e.peopleEdits);
    if (src === undefined) {
      return out;
    }
    const ks: string[] = Object.keys(src);
    for (let i = 0; i < ks.length; i++) {
      out[ks[i]] = src[ks[i]];
    }
    return out;
  }

  /** 补齐所有可选字段地拷贝事件，避免详情编辑/改名把标记和改法弄丢。 */
  static copyEventPeople(e: DigestEvent, people: string[], changes?: Record<string, string>): DigestEvent {
    const out: DigestEvent = {
      from: e.from, to: e.to, scene: e.scene, title: e.title, summary: e.summary, points: e.points,
      people: people, place: e.place, topicId: e.topicId, startMs: e.startMs, endMs: e.endMs,
      editedAt: e.editedAt, origTitle: e.origTitle, origSummary: e.origSummary, origPoints: e.origPoints,
      transcriptEditedAt: e.transcriptEditedAt, peopleEdits: changes,
    };
    return out;
  }

  /** 把旧事件身上的人名改法继承到新整理出的事件（对齐原版 withPeopleEdits）。 */
  static applyPeopleEdits(e: DigestEvent, sources: DigestEvent[]): DigestEvent {
    const changes: Record<string, string> = {};
    let any: boolean = false;
    for (let i = 0; i < sources.length; i++) {
      const c: Record<string, string> | undefined = MemoryStore.cleanChanges(sources[i].peopleEdits);
      if (c === undefined) {
        continue;
      }
      const ks: string[] = Object.keys(c);
      for (let k = 0; k < ks.length; k++) {
        changes[ks[k]] = c[ks[k]];
        any = true;
      }
    }
    if (!any) {
      return e;
    }
    const people: string[] = [];
    const srcPeople: string[] = e.people !== undefined ? e.people : [];
    for (let i = 0; i < srcPeople.length; i++) {
      const nm: string = srcPeople[i];
      const mapped: string = changes[nm] !== undefined ? changes[nm] : nm;
      if (mapped !== '' && people.indexOf(mapped) < 0) {
        people.push(mapped);
      }
    }
    const ks: string[] = Object.keys(changes);
    for (let i = 0; i < ks.length; i++) {
      const v: string = changes[ks[i]];
      if (v !== '' && people.indexOf(v) < 0) {
        people.push(v);
      }
    }
    return MemoryStore.copyEventPeople(e, people, changes);
  }

  static correctWho(who: string, changes?: Record<string, string>): string {
    if (who === undefined || who === null || who === '' || changes === undefined || changes === null) {
      return who;
    }
    const v: string | undefined = changes[who];
    return v !== undefined && v !== '' ? v : who;
  }

  private static rowIndex(rows: TranscriptRow[], rowId?: string): number {
    if (rowId === undefined || rowId === null || rowId === '') {
      return 0;
    }
    for (let i = 0; i < rows.length; i++) {
      if (rows[i].id === rowId) {
        return i + 1;
      }
    }
    return 0;
  }

  private static eventStart(rows: TranscriptRow[], e: DigestEvent): number {
    if (e.startMs !== undefined && e.startMs > 0) {
      return e.startMs;
    }
    if (e.from > 0 && e.from <= rows.length) {
      return rows[e.from - 1].startMs;
    }
    return 0;
  }

  private static eventEnd(rows: TranscriptRow[], e: DigestEvent): number {
    const st: number = MemoryStore.eventStart(rows, e);
    let en: number = e.endMs !== undefined && e.endMs > 0 ? e.endMs : 0;
    if (en <= 0 && e.to > 0 && e.to <= rows.length) {
      const r: TranscriptRow = rows[e.to - 1];
      en = r.startMs + (r.durMs > 0 ? r.durMs : 0);
    }
    return en > st ? en : st + 1;
  }

  private static rowInRanges(rows: TranscriptRow[], ranges: DigestEvent[], rowId?: string): boolean {
    const idx: number = MemoryStore.rowIndex(rows, rowId);
    if (idx <= 0) {
      return false;
    }
    for (let i = 0; i < ranges.length; i++) {
      if (idx >= ranges[i].from && idx <= ranges[i].to) {
        return true;
      }
    }
    return false;
  }

  /** 原话被手改：给受影响的当天事件打 transcriptEditedAt 标记（对齐原版 TranscribeDao.markTranscriptEdited）。 */
  static markTranscriptEdited(ctx: common.Context, day: string, rowIds: string[],
    rowsBefore: TranscriptRow[], at: number): number {
    if (rowIds.length === 0 || rowsBefore.length === 0) {
      return 0;
    }
    const idxs: number[] = [];
    for (let i = 0; i < rowsBefore.length; i++) {
      if (rowIds.indexOf(rowsBefore[i].id) >= 0) {
        idxs.push(i + 1);
      }
    }
    if (idxs.length === 0) {
      return 0;
    }
    const dg: DigestResult = MemoryStore.loadDay(ctx, day);
    let marked: number = 0;
    for (let i = 0; i < dg.events.length; i++) {
      const e: DigestEvent = dg.events[i];
      if (e.from <= 0 || e.to < e.from) {
        continue;
      }
      let hit: boolean = false;
      for (let k = 0; k < idxs.length; k++) {
        if (idxs[k] >= e.from && idxs[k] <= e.to) {
          hit = true;
          break;
        }
      }
      if (hit) {
        e.transcriptEditedAt = at;
        marked++;
      }
    }
    if (marked > 0) {
      MemoryStore.saveEvents(ctx, day, dg.events);
    }
    log('transcript_edit_mark', `${day}:${marked}e`);
    return marked;
  }

  /** 关闭「原话已改」标记：只有 revision 仍匹配才清，避免把新一次修改误清（对齐原版 dismissTranscriptEdit）。 */
  static dismissTranscriptEdit(ctx: common.Context, day: string, from: number, to: number,
    revision: number): boolean {
    const dg: DigestResult = MemoryStore.loadDay(ctx, day);
    let hit: boolean = false;
    for (let i = 0; i < dg.events.length; i++) {
      const e: DigestEvent = dg.events[i];
      if (e.from === from && e.to === to) {
        const cur: number = e.transcriptEditedAt !== undefined ? e.transcriptEditedAt : 0;
        if (cur > 0 && cur === revision) {
          e.transcriptEditedAt = 0;
          hit = true;
        }
        break;
      }
    }
    if (hit) {
      MemoryStore.saveEvents(ctx, day, dg.events);
      log('transcript_edit_dismiss', `${day}:${from}-${to}`);
    }
    return hit;
  }

  /**
   * 修改人名（对齐原版 ResultEdits.rename）：
   * - 只改这一件事（wholeDay=false）只动当前事件；
   * - 当天所有事件（wholeDay=true）改当天所有「和谁」里含旧名的事件；
   * - 同步更新同名提取项的 who，并记下 peopleEdits（旧名→新名），之后重新整理仍继承。
   * 返回改动的事件数。
   */
  static renamePerson(ctx: common.Context, day: string, anchorFrom: number, anchorTo: number,
    oldName: string, newName: string, wholeDay: boolean): number {
    const old: string = oldName.trim();
    const name: string = newName.trim();
    if (old === '' || name === '' || name === old) {
      return 0;
    }
    const dg: DigestResult = MemoryStore.loadDay(ctx, day);
    const events: DigestEvent[] = dg.events;
    let anchor: number = -1;
    for (let i = 0; i < events.length; i++) {
      if (events[i].from === anchorFrom && events[i].to === anchorTo) {
        anchor = i;
        break;
      }
    }
    if (anchor < 0) {
      return 0;
    }
    const changedRanges: DigestEvent[] = [];
    const nextEvents: DigestEvent[] = [];
    for (let i = 0; i < events.length; i++) {
      const e: DigestEvent = events[i];
      const ppl: string[] = e.people !== undefined ? e.people : [];
      if ((wholeDay || i === anchor) && ppl.indexOf(old) >= 0) {
        const mapped: string[] = [];
        for (let k = 0; k < ppl.length; k++) {
          const nm: string = ppl[k] === old ? name : ppl[k];
          if (nm !== '' && mapped.indexOf(nm) < 0) {
            mapped.push(nm);
          }
        }
        const changes: Record<string, string> = {};
        const oldChanges: Record<string, string> = MemoryStore.nameChanges(e);
        const ks: string[] = Object.keys(oldChanges);
        for (let k = 0; k < ks.length; k++) {
          const v: string = oldChanges[ks[k]];
          changes[ks[k]] = v === old ? name : v;
        }
        changes[old] = name;
        const ne: DigestEvent = MemoryStore.copyEventPeople(e, mapped, MemoryStore.cleanChanges(changes));
        changedRanges.push(ne);
        nextEvents.push(ne);
      } else {
        nextEvents.push(e);
      }
    }
    if (changedRanges.length === 0) {
      return 0;
    }
    const rows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, day);
    // 同日 digest 里的提取项：只改落在被改事件行范围内的同名 who
    const items: DigestItem[] = dg.items;
    for (let i = 0; i < items.length; i++) {
      const it: DigestItem = items[i];
      if (it.who === old && MemoryStore.rowInRanges(rows, changedRanges, it.rowId)) {
        it.who = name;
      }
    }
    Digest.save(ctx, day, { events: nextEvents, items: items, doneIds: [] });
    // 全局归档 items.json 同样同步，否则待办/整理条目里仍是旧名
    const stored: StoredItem[] = MemoryStore.loadItems(ctx);
    let storedChanged: number = 0;
    for (let i = 0; i < stored.length; i++) {
      const it: StoredItem = stored[i];
      if (it.day === day && it.who === old && MemoryStore.rowInRanges(rows, changedRanges, it.rowId)) {
        it.who = name;
        storedChanged++;
      }
    }
    if (storedChanged > 0) {
      MemoryStore.saveItems(ctx, stored);
    }
    log('memory_rename_person', `${day}:${old}->${name}:${changedRanges.length}e/${storedChanged}items`);
    return changedRanges.length;
  }

  /**
   * 新整理结果继承人名改法（对齐原版 saveDigest 的 withPeopleEdits + correctWho）：
   * 与旧事件时间重叠的新事件套用旧事件的 peopleEdits，新条目 who 跟着改。
   * fresh 原地替换元素，items 原地改 who。
   */
  static applyPeopleEditsToBatch(rows: TranscriptRow[], prevEvents: DigestEvent[],
    fresh: DigestEvent[], items: DigestItem[]): void {
    for (let i = 0; i < fresh.length; i++) {
      const fe: DigestEvent = fresh[i];
      const fs: number = MemoryStore.eventStart(rows, fe);
      const fen: number = MemoryStore.eventEnd(rows, fe);
      const sources: DigestEvent[] = [];
      for (let k = 0; k < prevEvents.length; k++) {
        const p: DigestEvent = prevEvents[k];
        if (MemoryStore.cleanChanges(p.peopleEdits) === undefined) {
          continue;
        }
        const ps: number = MemoryStore.eventStart(rows, p);
        const pen: number = MemoryStore.eventEnd(rows, p);
        if (Math.min(fen, pen) - Math.max(fs, ps) > 0) {
          sources.push(p);
        }
      }
      if (sources.length > 0) {
        fresh[i] = MemoryStore.applyPeopleEdits(fe, sources);
      }
    }
    for (let i = 0; i < items.length; i++) {
      const it: DigestItem = items[i];
      if (it.who === undefined || it.who === null || it.who === '') {
        continue;
      }
      const idx: number = MemoryStore.rowIndex(rows, it.rowId);
      if (idx <= 0) {
        continue;
      }
      for (let k = 0; k < fresh.length; k++) {
        const fe: DigestEvent = fresh[k];
        if (fe.from > 0 && idx >= fe.from && idx <= fe.to && fe.peopleEdits !== undefined) {
          const nv: string = MemoryStore.correctWho(it.who, fe.peopleEdits);
          if (nv !== it.who) {
            it.who = nv;
          }
          break;
        }
      }
    }
  }

  /**
   * 跨天检索原文；返回按日期倒序、单日按时间顺序，最多 300 条。
   * 多词口径对齐原版 `RecordSearchRules`：空白切分、去重、最多 8 个，**每个词都要出现**；
   * 说话人名一起参与匹配（原版这栏只搜正文，鸿蒙原先就搜人名，保留——按人名找人在这里最常用）。
   */
  static searchAll(ctx: common.Context, query: string): TranscriptRow[] {
    const out: TranscriptRow[] = [];
    const raw: string[] = query.trim().split(/\s+/);
    const words: string[] = [];
    for (let i = 0; i < raw.length; i++) {
      const w: string = raw[i].trim().toLowerCase();
      if (w !== '' && !words.includes(w)) {
        words.push(w);
      }
      if (words.length >= 8) {
        break;
      }
    }
    if (words.length === 0) {
      return out;
    }
    const days: string[] = MemoryStore.allDays(ctx);
    for (let d = 0; d < days.length && out.length < 300; d++) {
      const rows: TranscriptRow[] = MemoryStore.transcripts(ctx, days[d]);
      for (let i = 0; i < rows.length && out.length < 300; i++) {
        const r: TranscriptRow = rows[i];
        const text: string = (r.text ? r.text : '').toLowerCase();
        const who: string = (r.spkName ? r.spkName : `说话人${r.speaker}`).toLowerCase();
        let hitText: boolean = true;
        let hitWho: boolean = true;
        for (let k = 0; k < words.length; k++) {
          if (!text.includes(words[k])) {
            hitText = false;
          }
          if (!who.includes(words[k])) {
            hitWho = false;
          }
        }
        if (hitText || hitWho) {
          out.push(r);
        }
      }
    }
    return out;
  }

  private static statePath(ctx: common.Context): string {
    return `${ctx.filesDir}/todos_state.json`;
  }

  // #232 性能：items.json（数百 KB）和 todos_state.json（数十 KB）每次进页都 JSON.parse 会卡顿。
  // 这里缓存解析结果，并用 文件修改时间+大小 校验；本类所有写盘入口同步更新缓存，外部改动也能被签名发现。
  private static stateCache: TodoState | undefined = undefined;
  private static stateCachePath: string = '';
  private static stateCacheSig: string = '';
  private static itemsCache: StoredItem[] | undefined = undefined;
  private static itemsCachePath: string = '';
  private static itemsCacheSig: string = '';

  private static fileSig(path: string): string {
    const st: fileIo.Stat = fileIo.statSync(path);
    return `${st.mtime}:${st.size}`;
  }

  static loadState(ctx: common.Context): TodoState {
    const path: string = MemoryStore.statePath(ctx);
    if (!fileIo.accessSync(path)) {
      const fresh: TodoState = emptyState();
      MemoryStore.seedAccept(ctx, fresh);
      return fresh;
    }
    try {
      const sig: string = MemoryStore.fileSig(path);
      if (MemoryStore.stateCache !== undefined && MemoryStore.stateCachePath === path &&
        MemoryStore.stateCacheSig === sig) {
        return MemoryStore.stateCache;
      }
      const st: TodoState = JSON.parse(readText(path)) as TodoState;
      const out: TodoState = {
        done: st.done ? st.done : [],
        hidden: st.hidden ? st.hidden : [],
        manual: st.manual ? st.manual : [],
        accepted: st.accepted ? st.accepted : [],
        ignored: st.ignored ? st.ignored : [],
        edited: st.edited ? st.edited : [],
        strong: st.strong ? st.strong : [],
        doneAt: st.doneAt ? st.doneAt : {},
        doneHints: st.doneHints ? st.doneHints : {},
        merged: st.merged ? st.merged : {},
        order: st.order ? st.order : [],
        seeded: st.seeded === true,
      };
      if (!out.seeded) {
        MemoryStore.seedAccept(ctx, out);
      }
      // 老数据没有完成日期：按「今天完成」补一次，避免历史已完成项被 7 天窗口直接吞掉。
      let filled: number = 0;
      for (let i = 0; i < out.done.length; i++) {
        const id: string = out.done[i];
        if (out.doneAt[id] === undefined) {
          out.doneAt[id] = MemoryStore.today();
          filled++;
        }
      }
      if (filled > 0) {
        MemoryStore.saveState(ctx, out);
        log('todo_doneat_migrate', filled);
      }
      MemoryStore.stateCache = out;
      MemoryStore.stateCachePath = path;
      MemoryStore.stateCacheSig = MemoryStore.fileSig(path);
      return out;
    } catch (e) {
      log('memory_state_error', `${e}`);
      return emptyState();
    }
  }

  /** 老数据迁移：此版本之前的条目不进待确认，直接从进行中开始。 */
  private static seedAccept(ctx: common.Context, st: TodoState): void {
    const ids: string[] = [];
    const items: StoredItem[] = MemoryStore.loadItems(ctx);
    for (let i = 0; i < items.length; i++) {
      ids.push(items[i].id);
    }
    for (let i = 0; i < st.manual.length; i++) {
      ids.push(st.manual[i].id);
    }
    for (let i = 0; i < ids.length; i++) {
      if (!st.accepted.includes(ids[i])) {
        st.accepted.push(ids[i]);
      }
    }
    st.seeded = true;
    MemoryStore.saveState(ctx, st);
    log('memory_seed_accept', `${ids.length}`);
  }

  /** 落盘待办三态。重做撤销要逐条还状态（Redo.restoreState），所以这里不能再 private。 */
  static saveState(ctx: common.Context, st: TodoState): void {
    const path: string = MemoryStore.statePath(ctx);
    try {
      const f: fileIo.File = fileIo.openSync(path,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(st));
      fileIo.closeSync(f);
      MemoryStore.stateCache = st;
      MemoryStore.stateCachePath = path;
      MemoryStore.stateCacheSig = MemoryStore.fileSig(path);
    } catch (e) {
      MemoryStore.stateCache = undefined;
      log('memory_state_save_error', `${e}`);
    }
  }

  private static itemsPath(ctx: common.Context): string {
    return `${ctx.filesDir}/items.json`;
  }

  /** 所有整理出的提取项永久归档；重新整理只增不减，避免旧待办被覆盖丢。 */
  static loadItems(ctx: common.Context): StoredItem[] {
    const path: string = MemoryStore.itemsPath(ctx);
    if (fileIo.accessSync(path)) {
      try {
        const sig: string = MemoryStore.fileSig(path);
        if (MemoryStore.itemsCache !== undefined && MemoryStore.itemsCachePath === path &&
          MemoryStore.itemsCacheSig === sig) {
          // 返回浅拷贝，防止调用方排序/追加时直接改到缓存本体。
          return MemoryStore.itemsCache.slice();
        }
        const parsed: Object = JSON.parse(readText(path)) as Object;
        // 原生格式是顶层 StoredItem[]；同时兼容旧版原版导入器写出的 {items:[...]} 包装，避免整表读不出。
        let out: StoredItem[] = [];
        if (Array.isArray(parsed)) {
          out = parsed as StoredItem[];
        } else if (parsed !== null && parsed !== undefined) {
          const inner: Object | undefined = (parsed as Record<string, Object>)['items'];
          if (Array.isArray(inner)) {
            out = inner as StoredItem[];
          }
        }
        MemoryStore.itemsCache = out.slice();
        MemoryStore.itemsCachePath = path;
        MemoryStore.itemsCacheSig = sig;
        return out;
      } catch (e) {
        log('memory_items_error', `${e}`);
        return [];
      }
    }
    const out: StoredItem[] = [];
    const days: string[] = MemoryStore.digestDays(ctx);
    for (let d = 0; d < days.length; d++) {
      const dg: DigestResult = MemoryStore.loadDay(ctx, days[d]);
      for (let i = 0; i < dg.items.length; i++) {
        const it: DigestItem = dg.items[i];
        out.push({
          id: MemoryStore.todoId(days[d], it.content),
          day: days[d],
          category: it.category,
          kind: it.kind,
          content: it.content,
          due: it.due,
          who: it.who,
          createdAt: 0,
          rowId: it.rowId !== undefined ? it.rowId : '',
        });
      }
    }
    MemoryStore.saveItems(ctx, out);
    log('memory_items_migrated', `${out.length}`);
    return out;
  }

  private static saveItems(ctx: common.Context, items: StoredItem[]): void {
    const path: string = MemoryStore.itemsPath(ctx);
    try {
      const f: fileIo.File = fileIo.openSync(path,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(items));
      fileIo.closeSync(f);
      MemoryStore.itemsCache = items.slice();
      MemoryStore.itemsCachePath = path;
      MemoryStore.itemsCacheSig = MemoryStore.fileSig(path);
    } catch (e) {
      MemoryStore.itemsCache = undefined;
      log('memory_items_save_error', `${e}`);
    }
  }

  static mergeItems(ctx: common.Context, day: string, items: DigestItem[]): void {
    const all: StoredItem[] = MemoryStore.loadItems(ctx);
    const st: TodoState = MemoryStore.loadState(ctx);
    let added: number = 0;
    let skipped: number = 0;
    let rowDup: number = 0;
    for (let i = 0; i < items.length; i++) {
      const it: DigestItem = items[i];
      const id: string = MemoryStore.todoId(day, it.content);
      // 这句被用户改过：旧原文的 id 已进墓碑，整理再提一遍也不再生成新待办。
      if (st.edited.includes(id)) {
        skipped++;
        continue;
      }
      let found: number = -1;
      for (let j = 0; j < all.length; j++) {
        if (all[j].id === id) {
          found = j;
          break;
        }
      }
      /**
       * 同一段原文再整理一次，模型措辞会漂一点（「明天继续挖 walk bud」→「明天继续开发Walk Bud项目」），
       * 内容不同就换了 id，于是同一件事能堆出六七条待确认（12-15/12-16 实测）。
       * id 是「日期|内容」，挡不住措辞漂移；rowId 才是原文的稳定身份，先按它认同一条。
       */
      if (found < 0 && it.rowId !== undefined && it.rowId !== '') {
        for (let j = 0; j < all.length; j++) {
          if (all[j].day === day && all[j].rowId === it.rowId) {
            found = j;
            rowDup++;
            break;
          }
        }
      }
      if (found >= 0) {
        if (it.due !== '') {
          all[found].due = it.due;
        }
        if (it.who !== '') {
          all[found].who = it.who;
        }
      } else {
        all.push({
          id: id, day: day, category: it.category, kind: it.kind,
          content: it.content, due: it.due, who: it.who, createdAt: Date.now(),
          rowId: it.rowId !== undefined ? it.rowId : '',
        });
        added++;
      }
    }
    if (added > 0) {
      MemoryStore.saveItems(ctx, all);
    }
    log('memory_items_merge', `${added}/${items.length}/skip${skipped}/row${rowDup}`);
  }

  /**
   * 清理「同一段原文堆出多条待办」的历史数据（措辞漂移留下的）。
   * 只动状态不动归档：同一天同一 rowId 的一组里留一条主条（优先已接受、其次已完成、其次有到期、最后最早那条），
   * 其余进 ignored（等于替用户忽略掉重复项，可以再放回来），返回「合并了几组 / 压掉几条」。
   * 幂等：已 ignored 的条目不再参与分组，第二次跑就是 0。
   */
  static dedupByRow(ctx: common.Context): string {
    const st: TodoState = MemoryStore.loadState(ctx);
    const all: StoredItem[] = MemoryStore.loadItems(ctx);
    const keys: string[] = [];
    const groups: number[][] = [];
    for (let i = 0; i < all.length; i++) {
      const it: StoredItem = all[i];
      if (it.category !== '待办' && it.category !== '约定' && it.category !== '备忘' && it.kind !== '我要做') {
        continue;
      }
      const row: string = it.rowId !== undefined ? it.rowId : '';
      if (row === '') {
        continue;
      }
      if (st.ignored.includes(it.id) || st.hidden.includes(it.id)) {
        continue;
      }
      const key: string = `${it.day}#${row}`;
      const at: number = keys.indexOf(key);
      if (at >= 0) {
        groups[at].push(i);
      } else {
        keys.push(key);
        groups.push([i]);
      }
    }
    let mergedGroups: number = 0;
    let suppressed: number = 0;
    for (let g = 0; g < groups.length; g++) {
      const idx: number[] = groups[g];
      if (idx.length < 2) {
        continue;
      }
      mergedGroups++;
      let main: number = idx[0];
      let best: number = MemoryStore.dedupScore(st, all[main]);
      for (let k = 1; k < idx.length; k++) {
        const s: number = MemoryStore.dedupScore(st, all[idx[k]]);
        if (s > best) {
          best = s;
          main = idx[k];
        }
      }
      for (let k = 0; k < idx.length; k++) {
        if (idx[k] === main) {
          continue;
        }
        const id: string = all[idx[k]].id;
        if (!st.ignored.includes(id)) {
          st.ignored.push(id);
          suppressed++;
        }
      }
    }
    if (suppressed > 0) {
      MemoryStore.saveState(ctx, st);
    }
    const note: string = `${mergedGroups}:${suppressed}`;
    log('todo_dedup_row', note);
    return note;
  }

  /** 主条优先级：已接受且已完成 > 已接受 > 已完成 > 有到期时间；同分保留更早入库的那条。 */
  private static dedupScore(st: TodoState, it: StoredItem): number {
    let s: number = 0;
    const acc: boolean = st.accepted.includes(it.id);
    const done: boolean = st.done.includes(it.id);
    if (acc && done) {
      s += 1000;
    } else if (acc) {
      s += 500;
    } else if (done) {
      s += 300;
    }
    if (it.due !== '') {
      s += 50;
    }
    return s;
  }

  /**
   * 编辑一条待办：内容 / 谁 / 到期 / 类别。
   * 对齐原版“确认时可以改”——整理出的表述常有一两个字的偏差，让用户在确认那一步就改掉，
   * 而不是先接受再进列表找编辑。改内容会让 id（日期|内容）变化，所有状态跟着迁移，
   * 旧 id 进墓碑，避免下一次整理把原句又提成一条新的。
   */
  static editTodo(ctx: common.Context, item: TodoItem, content: string, due: string, who: string,
    category: string): TodoItem {
    const next: string = content.trim();
    const st: TodoState = MemoryStore.loadState(ctx);
    if (item.manual) {
      for (let i = 0; i < st.manual.length; i++) {
        if (st.manual[i].id === item.id) {
          st.manual[i].content = next !== '' ? next : st.manual[i].content;
          st.manual[i].due = due;
          st.manual[i].who = who;
          st.manual[i].category = category;
          break;
        }
      }
      MemoryStore.saveState(ctx, st);
      log('memory_todo_edit', `${item.id}:manual`);
      return { id: item.id, day: item.day, category: category, kind: item.kind,
        content: next !== '' ? next : item.content, due: due, who: who, done: item.done,
        manual: true, pending: false, strong: item.strong, createdAt: item.createdAt,
        doneDay: item.doneDay, doneHint: item.doneHint, mergedCount: item.mergedCount,
        srcRowId: item.srcRowId };
    }
    const newId: string = MemoryStore.todoId(item.day, next !== '' ? next : item.content);
    const all: StoredItem[] = MemoryStore.loadItems(ctx);
    for (let i = 0; i < all.length; i++) {
      if (all[i].id !== item.id) {
        continue;
      }
      all[i].content = next !== '' ? next : all[i].content;
      all[i].due = due;
      all[i].who = who;
      all[i].category = category;
      all[i].id = newId;
      break;
    }
    MemoryStore.saveItems(ctx, all);
    if (newId !== item.id) {
      MemoryStore.moveId(st, item.id, newId);
      if (!st.edited.includes(item.id)) {
        st.edited.push(item.id);
      }
      // 墓碑只要留旧原文，超过 300 条的按最早淘汰，避免状态文件无限长。
      if (st.edited.length > 300) {
        st.edited = st.edited.slice(st.edited.length - 300);
      }
    }
    MemoryStore.saveState(ctx, st);
    log('memory_todo_edit', `${item.id}->${newId}`);
    return { id: newId, day: item.day, category: category, kind: item.kind,
      content: next !== '' ? next : item.content, due: due, who: who, done: item.done,
      manual: false, pending: item.pending, strong: item.strong, createdAt: item.createdAt,
      doneDay: item.doneDay, doneHint: item.doneHint, mergedCount: item.mergedCount,
      srcRowId: item.srcRowId };
  }

  private static putHint(st: TodoState, id: string, hint: string): void {
    const next: Record<string, string> = {};
    const ks: string[] = Object.keys(st.doneHints);
    for (let i = 0; i < ks.length; i++) {
      next[ks[i]] = st.doneHints[ks[i]];
    }
    next[id] = hint;
    st.doneHints = next;
  }

  private static dropMap(st: TodoState, id: string): void {
    const nextH: Record<string, string> = {};
    const hks: string[] = Object.keys(st.doneHints);
    for (let i = 0; i < hks.length; i++) {
      if (hks[i] !== id) {
        nextH[hks[i]] = st.doneHints[hks[i]];
      }
    }
    st.doneHints = nextH;
    const nextM: Record<string, MergedRecord> = {};
    const mks: string[] = Object.keys(st.merged);
    for (let i = 0; i < mks.length; i++) {
      if (mks[i] !== id) {
        nextM[mks[i]] = st.merged[mks[i]];
      }
    }
    st.merged = nextM;
  }

  private static putMerged(st: TodoState, id: string, rec: MergedRecord): void {
    const next: Record<string, MergedRecord> = {};
    const ks: string[] = Object.keys(st.merged);
    for (let i = 0; i < ks.length; i++) {
      next[ks[i]] = st.merged[ks[i]];
    }
    next[id] = rec;
    st.merged = next;
  }

  /** 拆回：把并进来的条目放出隐藏，保留项恢复合并前的内容/到期/负责人。 */
  /** ItemSheet「还说过 N 次」：返回被并进这条待办的原话条目（不含保留项本身）。 */
  static mergedEntries(ctx: common.Context, id: string): MergedEntry[] {
    const st: TodoState = MemoryStore.loadState(ctx);
    const rec: MergedRecord = st.merged[id];
    if (rec === undefined) {
      return [];
    }
    const all: StoredItem[] = MemoryStore.loadItems(ctx);
    const out: MergedEntry[] = [];
    for (let i = 0; i < rec.ids.length; i++) {
      const rid: string = rec.ids[i];
      if (rid === id) {
        continue;
      }
      let found: boolean = false;
      for (let j = 0; j < all.length; j++) {
        if (all[j].id === rid) {
          out.push({ id: rid, content: all[j].content, day: all[j].day, due: all[j].due, who: all[j].who });
          found = true;
          break;
        }
      }
      if (found) {
        continue;
      }
      for (let j = 0; j < st.manual.length; j++) {
        if (st.manual[j].id === rid) {
          out.push({ id: rid, content: st.manual[j].content, day: st.manual[j].day,
            due: st.manual[j].due, who: st.manual[j].who });
          break;
        }
      }
    }
    return out;
  }

  static unmergeTodo(ctx: common.Context, id: string): number {
    const st: TodoState = MemoryStore.loadState(ctx);
    const rec: MergedRecord = st.merged[id];
    if (rec === undefined) {
      return 0;
    }
    for (let i = 0; i < rec.ids.length; i++) {
      const h: number = st.hidden.indexOf(rec.ids[i]);
      if (h >= 0) {
        st.hidden.splice(h, 1);
      }
    }
    const all: StoredItem[] = MemoryStore.loadItems(ctx);
    for (let i = 0; i < all.length; i++) {
      if (all[i].id === id) {
        all[i].content = rec.content;
        all[i].due = rec.due;
        all[i].who = rec.who;
        break;
      }
    }
    for (let i = 0; i < st.manual.length; i++) {
      if (st.manual[i].id === id) {
        st.manual[i].content = rec.content;
        st.manual[i].due = rec.due;
        st.manual[i].who = rec.who;
        break;
      }
    }
    MemoryStore.saveItems(ctx, all);
    MemoryStore.dropMerged(st, id);
    MemoryStore.saveState(ctx, st);
    log('memory_todo_unmerge', `${id}:${rec.ids.length}`);
    return rec.ids.length;
  }

  private static dropMerged(st: TodoState, id: string): void {
    const next: Record<string, MergedRecord> = {};
    const ks: string[] = Object.keys(st.merged);
    for (let i = 0; i < ks.length; i++) {
      if (ks[i] !== id) {
        next[ks[i]] = st.merged[ks[i]];
      }
    }
    st.merged = next;
  }

  /** 把一条待办的状态（接受/忽略/完成/隐藏）从旧 id 搬到新 id。 */
  private static moveId(st: TodoState, from: string, to: string): void {
    if (st.doneAt[from] !== undefined) {
      st.doneAt[to] = st.doneAt[from];
      const nextAt: Record<string, string> = {};
      const ks: string[] = Object.keys(st.doneAt);
      for (let k = 0; k < ks.length; k++) {
        if (ks[k] !== from) {
          nextAt[ks[k]] = st.doneAt[ks[k]];
        }
      }
      st.doneAt = nextAt;
    }
    if (st.doneHints[from] !== undefined) {
      const hint: string = st.doneHints[from];
      MemoryStore.putHint(st, to, hint);
      MemoryStore.dropHintKey(st, from);
    }
    if (st.merged[from] !== undefined) {
      const rec: MergedRecord = st.merged[from];
      MemoryStore.putMerged(st, to, rec);
      MemoryStore.dropOldMerged(st, from);
      for (let i = 0; i < rec.ids.length; i++) {
        if (!st.hidden.includes(rec.ids[i])) {
          st.hidden.push(rec.ids[i]);
        }
      }
    }
    const lists: string[][] = [st.accepted, st.ignored, st.done, st.hidden];
    for (let k = 0; k < lists.length; k++) {
      const l: string[] = lists[k];
      const i: number = l.indexOf(from);
      if (i >= 0) {
        l.splice(i, 1);
        if (!l.includes(to)) {
          l.push(to);
        }
      }
    }
  }

  private static dropHintKey(st: TodoState, id: string): void {
    const next: Record<string, string> = {};
    const ks: string[] = Object.keys(st.doneHints);
    for (let i = 0; i < ks.length; i++) {
      if (ks[i] !== id) {
        next[ks[i]] = st.doneHints[ks[i]];
      }
    }
    st.doneHints = next;
  }

  private static dropOldMerged(st: TodoState, id: string): void {
    const next: Record<string, MergedRecord> = {};
    const ks: string[] = Object.keys(st.merged);
    for (let i = 0; i < ks.length; i++) {
      if (ks[i] !== id) {
        next[ks[i]] = st.merged[ks[i]];
      }
    }
    st.merged = next;
  }

  static todoId(day: string, content: string): string {
    return `${day}|${content}`;
  }

  static listTodos(ctx: common.Context, includeDone: boolean): TodoItem[] {
    return MemoryStore.todosFromState(MemoryStore.loadState(ctx), MemoryStore.loadItems(ctx), includeDone);
  }

  /** #232 性能：用已读好的 state/items 直接算待办，避免页面一次加载反复读盘解析。 */
  static todosFromState(st: TodoState, items: StoredItem[], includeDone: boolean): TodoItem[] {
    // #232 性能：状态数组是 string[]，逐条 includes 在 items 上千条时是 O(N×M)（真机实测独占 50ms+）。
    // 每轮先建 Set，查询降为 O(1)。
    const hiddenSet: Set<string> = new Set<string>(st.hidden);
    const acceptedSet: Set<string> = new Set<string>(st.accepted);
    const ignoredSet: Set<string> = new Set<string>(st.ignored);
    const doneSet: Set<string> = new Set<string>(st.done);
    const strongSet: Set<string> = new Set<string>(st.strong);
    const out: TodoItem[] = [];
    for (let i = 0; i < items.length; i++) {
      const it: StoredItem = items[i];
      if (it.category !== '待办' && it.category !== '约定' && it.category !== '备忘' && it.kind !== '我要做') {
        continue;
      }
      if (hiddenSet.has(it.id)) {
        continue;
      }
      if (!acceptedSet.has(it.id) || ignoredSet.has(it.id)) {
        continue;
      }
      const done: boolean = doneSet.has(it.id);
      if (!includeDone && done) {
        continue;
      }
      out.push({
        id: it.id, day: it.day, category: it.category, kind: it.kind, content: it.content,
        due: it.due, who: it.who, done: done, manual: false, pending: false,
        doneDay: st.doneAt[it.id] !== undefined ? st.doneAt[it.id] : '',
        doneHint: st.doneHints[it.id] !== undefined ? st.doneHints[it.id] : '',
        mergedCount: st.merged[it.id] !== undefined ? st.merged[it.id].ids.length : 0,
        strong: strongSet.has(it.id), createdAt: it.createdAt,
        srcRowId: it.rowId !== undefined ? it.rowId : '',
      });
    }
    for (let i = 0; i < st.manual.length; i++) {
      const m: ManualTodo = st.manual[i];
      if (hiddenSet.has(m.id)) {
        continue;
      }
      const done: boolean = doneSet.has(m.id);
      if (!includeDone && done) {
        continue;
      }
      out.push({
        id: m.id, day: m.day, category: m.category, kind: m.kind, content: m.content,
        due: m.due, who: m.who, done: done, manual: true, pending: false,
        doneDay: st.doneAt[m.id] !== undefined ? st.doneAt[m.id] : '',
        doneHint: st.doneHints[m.id] !== undefined ? st.doneHints[m.id] : '',
        mergedCount: st.merged[m.id] !== undefined ? st.merged[m.id].ids.length : 0,
        strong: strongSet.has(m.id), createdAt: m.createdAt,
        srcRowId: '',
      });
    }
    out.sort((a: TodoItem, b: TodoItem) => {
      if (a.done !== b.done) {
        return a.done ? 1 : -1;
      }
      if (a.due !== b.due) {
        if (a.due === '') {
          return 1;
        }
        if (b.due === '') {
          return -1;
        }
        return a.due < b.due ? -1 : 1;
      }
      if (a.day !== b.day) {
        return a.day > b.day ? -1 : 1;
      }
      return a.createdAt - b.createdAt;
    });
    return out;
  }

  /**
   * 待确认列表（对齐原版）：整理产出、还没被接受、也没被忽略的待办/约定。
   * maxDays>0 只给最近几天（原版首页只放 3 天内，更早的进待办页收起）。
   */
  static freeOrder(ctx: common.Context): string[] {
    return MemoryStore.loadState(ctx).order;
  }

  /** 保存「随时做」的手动顺序（原版 memory.reorder(order.map{it.id}) 的等价实现）。 */
  static reorderFree(ctx: common.Context, ids: string[]): void {
    const st: TodoState = MemoryStore.loadState(ctx);
    st.order = ids;
    MemoryStore.saveState(ctx, st);
    log('memory_todo_reorder', `${ids.length}`);
  }

  static pendingTodos(ctx: common.Context, maxDays: number): TodoItem[] {
    return MemoryStore.pendingFromState(MemoryStore.loadState(ctx), MemoryStore.loadItems(ctx), maxDays);
  }

  /** #232 性能：用已读好的 state/items 计算待确认列表。 */
  static pendingFromState(st: TodoState, items: StoredItem[], maxDays: number): TodoItem[] {
    const floor: string = maxDays > 0 ? MemoryStore.dayBefore(maxDays) : '';
    const out: TodoItem[] = [];
    // #232 性能：同 todosFromState，状态数组先转 Set，避免上千条 items × 上百条状态的线性 includes。
    const hiddenSet: Set<string> = new Set<string>(st.hidden);
    const acceptedSet: Set<string> = new Set<string>(st.accepted);
    const ignoredSet: Set<string> = new Set<string>(st.ignored);
    const doneSet: Set<string> = new Set<string>(st.done);
    const strongSet: Set<string> = new Set<string>(st.strong);
    for (let i = 0; i < items.length; i++) {
      const it: StoredItem = items[i];
      if (it.category !== '待办' && it.category !== '约定' && it.category !== '备忘' && it.kind !== '我要做') {
        continue;
      }
      if (hiddenSet.has(it.id) || acceptedSet.has(it.id) || ignoredSet.has(it.id)) {
        continue;
      }
      if (doneSet.has(it.id)) {
        continue;
      }
      if (floor !== '' && it.day < floor) {
        continue;
      }
      out.push({
        id: it.id, day: it.day, category: it.category, kind: it.kind, content: it.content,
        due: it.due, who: it.who, done: false, manual: false, pending: true, doneDay: '',
        doneHint: '', mergedCount: 0,
        strong: strongSet.has(it.id), createdAt: it.createdAt,
        srcRowId: it.rowId !== undefined ? it.rowId : '',
      });
    }
    out.sort((a: TodoItem, b: TodoItem) => {
      if (a.day !== b.day) {
        return a.day < b.day ? -1 : 1;
      }
      return a.createdAt - b.createdAt;
    });
    return out;
  }

  static pendingCount(ctx: common.Context): number {
    return MemoryStore.pendingTodos(ctx, 0).length;
  }

  static dayBefore(days: number): string {
    const d: Date = new Date(Date.now() - days * 86400000);
    return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
  }

  /** 找出未完成待办里的近义组；只给页面提示，不自动改数据。 */
  static similarGroups(ctx: common.Context, includeDone: boolean): TodoMergeGroup[] {
    return MemoryStore.similarGroupsOf(MemoryStore.listTodos(ctx, includeDone));
  }

  /** #232 性能：用页面已加载的待办列表算近义组，不重复读盘。 */
  static similarGroupsOf(todos: TodoItem[]): TodoMergeGroup[] {
    const used: boolean[] = [];
    const keys: TodoSimKey[] = [];
    for (let i = 0; i < todos.length; i++) {
      used.push(false);
      keys.push(todoSimKey(todos[i]));
    }
    const groups: TodoMergeGroup[] = [];
    for (let i = 0; i < todos.length; i++) {
      if (used[i]) {
        continue;
      }
      const group: TodoItem[] = [todos[i]];
      for (let j = i + 1; j < todos.length; j++) {
        if (!used[j] && similarKey(keys[i], keys[j])) {
          group.push(todos[j]);
        }
      }
      if (group.length > 1) {
        const drop: TodoItem[] = [];
        for (let k = 0; k < group.length; k++) {
          used[todos.indexOf(group[k])] = true;
          if (k > 0) {
            drop.push(group[k]);
          }
        }
        groups.push({ keep: group[0], drop: drop });
      } else {
        used[i] = true;
      }
    }
    return groups;
  }

  /** 合并近义待办：保留每组第一条，其余加入 hidden，完成态/到期/负责人向保留项归并。 */
  static mergeSimilarTodos(ctx: common.Context): number {
    const groups: TodoMergeGroup[] = MemoryStore.similarGroups(ctx, false);
    if (groups.length === 0) {
      return 0;
    }
    const st: TodoState = MemoryStore.loadState(ctx);
    const all: StoredItem[] = MemoryStore.loadItems(ctx);
    let hiddenCount: number = 0;
    for (let g = 0; g < groups.length; g++) {
      const keep: TodoItem = groups[g].keep;
      const rec: MergedRecord = { ids: [], content: keep.content, due: keep.due, who: keep.who, at: Date.now() };
      let keepDone: boolean = keep.done;
      for (let d = 0; d < groups[g].drop.length; d++) {
        const drop: TodoItem = groups[g].drop[d];
        if (!st.hidden.includes(drop.id)) {
          st.hidden.push(drop.id);
          hiddenCount++;
        }
        if (drop.done) {
          keepDone = true;
        }
        rec.ids.push(drop.id);
        for (let i = 0; i < all.length; i++) {
          if (all[i].id === keep.id) {
            if (all[i].due === '' && drop.due !== '') {
              all[i].due = drop.due;
            }
            if (all[i].who === '' && drop.who !== '') {
              all[i].who = drop.who;
            }
          }
        }
        for (let i = 0; i < st.manual.length; i++) {
          if (st.manual[i].id === keep.id) {
            if (st.manual[i].due === '' && drop.due !== '') {
              st.manual[i].due = drop.due;
            }
            if (st.manual[i].who === '' && drop.who !== '') {
              st.manual[i].who = drop.who;
            }
          }
        }
      }
      if (rec.ids.length > 0) {
        MemoryStore.putMerged(st, keep.id, rec);
      }
      if (keepDone && !st.done.includes(keep.id)) {
        st.done.push(keep.id);
      }
    }
    MemoryStore.saveItems(ctx, all);
    MemoryStore.saveState(ctx, st);
    log('memory_todo_merge', `${groups.length}:${hiddenCount}`);
    return groups.length;
  }

  /** 手动多选合并：保留列表最靠前的一条，其余隐藏；不重复的内容并入保留项，空到期/负责人补齐。 */
  static mergeSelectedTodos(ctx: common.Context, ids: string[]): number {
    if (ids.length < 2) {
      return 0;
    }
    const st: TodoState = MemoryStore.loadState(ctx);
    const all: StoredItem[] = MemoryStore.loadItems(ctx);
    const todos: TodoItem[] = MemoryStore.listTodos(ctx, true);
    const picked: TodoItem[] = [];
    for (let i = 0; i < todos.length; i++) {
      if (ids.includes(todos[i].id)) {
        picked.push(todos[i]);
      }
    }
    if (picked.length < 2) {
      return 0;
    }
    const keep: TodoItem = picked[0];
    const rec: MergedRecord = { ids: [], content: keep.content, due: keep.due, who: keep.who, at: Date.now() };
    let content: string = keep.content;
    let due: string = keep.due;
    let who: string = keep.who;
    let allDone: boolean = keep.done;
    let hiddenCount: number = 0;
    for (let k = 1; k < picked.length; k++) {
      const drop: TodoItem = picked[k];
      if (!st.hidden.includes(drop.id)) {
        st.hidden.push(drop.id);
        hiddenCount++;
      }
      allDone = allDone && drop.done;
      rec.ids.push(drop.id);
      if (drop.due !== '' && (due === '' || drop.due < due)) {
        due = drop.due;
      }
      if (who === '' && drop.who !== '') {
        who = drop.who;
      }
      const dc: string = drop.content.trim();
      if (dc !== '' && !content.includes(dc) &&
        diceSimilar(normTodo(content), normTodo(dc)) < 0.72) {
        content = `${content}；${dc}`;
      }
    }
    for (let i = 0; i < all.length; i++) {
      if (all[i].id === keep.id) {
        all[i].content = content;
        all[i].due = due;
        all[i].who = who;
      }
    }
    for (let i = 0; i < st.manual.length; i++) {
      if (st.manual[i].id === keep.id) {
        st.manual[i].content = content;
        st.manual[i].due = due;
        st.manual[i].who = who;
      }
    }
    if (rec.ids.length > 0) {
      MemoryStore.putMerged(st, keep.id, rec);
    }
    const di: number = st.done.indexOf(keep.id);
    if (allDone && di < 0) {
      st.done.push(keep.id);
    } else if (!allDone && di >= 0) {
      st.done.splice(di, 1);
    }
    MemoryStore.saveItems(ctx, all);
    MemoryStore.saveState(ctx, st);
    log('memory_todo_batch_merge', `${picked.length}:${hiddenCount}`);
    return picked.length;
  }

  static setDone(ctx: common.Context, id: string, done: boolean, hint: string = ''): void {
    const st: TodoState = MemoryStore.loadState(ctx);
    const i: number = st.done.indexOf(id);
    if (done && i < 0) {
      st.done.push(id);
      st.doneAt[id] = MemoryStore.today();
    } else if (!done && i >= 0) {
      st.done.splice(i, 1);
      if (st.doneAt[id] !== undefined) {
        const nextAt: Record<string, string> = {};
        const ks: string[] = Object.keys(st.doneAt);
        for (let k = 0; k < ks.length; k++) {
          if (ks[k] !== id) {
            nextAt[ks[k]] = st.doneAt[ks[k]];
          }
        }
        st.doneAt = nextAt;
      }
      // 取消完成，依据一并撤掉，避免下次完成时顶着旧原话。
      if (st.doneHints[id] !== undefined) {
        MemoryStore.dropMap(st, id);
      }
    }
    if (done && hint.trim() !== '') {
      MemoryStore.putHint(st, id, hint.trim());
    }
    MemoryStore.saveState(ctx, st);
    log('memory_todo_done', `${id}:${done ? 1 : 0}:${done && hint !== '' ? 1 : 0}`);
  }

  static addManual(ctx: common.Context, content: string, due: string, who: string): string {
    const st: TodoState = MemoryStore.loadState(ctx);
    const m: ManualTodo = {
      id: `m_${Date.now()}`,
      day: MemoryStore.today(),
      category: '待办',
      kind: '我要做',
      content: content,
      due: due,
      who: who,
      createdAt: Date.now(),
    };
    st.manual.push(m);
    st.accepted.push(m.id);
    MemoryStore.saveState(ctx, st);
    log('memory_todo_add', m.id);
    return m.id;
  }

  /**
   * 确认页一次加入 1~5 张手动待办卡（对齐原版 RoomManualTodos.add）：
   * 全部直接进「进行中」，类别/类型按卡片落盘，说了具体时刻且开着强提醒的顺带排提醒。
   */
  static addManualBatch(ctx: common.Context, drafts: ManualTodoDraft[], origin: string,
    sourceText: string, defaultDay: string = ''): string[] {
    if (drafts.length === 0 || drafts.length > 5) {
      return [];
    }
    const st: TodoState = MemoryStore.loadState(ctx);
    const base: number = Date.now();
    const today: string = MemoryStore.today();
    const ids: string[] = [];
    const cats: string[] = ['待办', '约定', '备忘'];
    const kinds: string[] = ['我要做', '我答应别人', '别人答应我'];
    for (let i = 0; i < drafts.length; i++) {
      const d: ManualTodoDraft = drafts[i];
      const content: string = d.content.trim();
      if (content === '') {
        continue;
      }
      const category: string = cats.includes(d.category) ? d.category : '待办';
      let kind: string = '';
      if (category === '待办') {
        kind = kinds.includes(d.kind) ? d.kind : '我要做';
      }
      let due: string = d.due.trim();
      if (due === '' && defaultDay !== '') {
        due = defaultDay;
      }
      const m: ManualTodo = {
        id: `m_${base}_${i}`,
        day: today,
        category: category,
        kind: kind,
        content: content,
        due: due,
        who: d.who.trim(),
        createdAt: base + i,
        origin: origin === 'voice' ? 'voice' : 'typed',
        sourceText: sourceText,
      };
      st.manual.push(m);
      if (!st.accepted.includes(m.id)) {
        st.accepted.push(m.id);
      }
      if (d.strong && due.length > 10 && !st.strong.includes(m.id)) {
        st.strong.push(m.id);
      }
      ids.push(m.id);
      log('memory_todo_add', m.id);
    }
    if (ids.length > 0) {
      MemoryStore.saveState(ctx, st);
      log('memory_todo_add_batch', `${ids.length}:${origin}`);
    }
    return ids;
  }

  /** 开/关一条待办的强提醒（到点响铃震动，交给系统代理提醒）。 */
  static setStrong(ctx: common.Context, id: string, on: boolean): void {
    const st: TodoState = MemoryStore.loadState(ctx);
    const i: number = st.strong.indexOf(id);
    if (on && i < 0) {
      st.strong.push(id);
    } else if (!on && i >= 0) {
      st.strong.splice(i, 1);
    }
    // 强提醒意味着这条要留：待确认的顺手接受（只有接受的才排提醒）。
    if (on && !st.accepted.includes(id)) {
      st.accepted.push(id);
    }
    MemoryStore.saveState(ctx, st);
    log('memory_todo_strong', `${id}:${on ? 1 : 0}`);
  }

  /** 接受一条待确认：进入未完成列表。 */
  static acceptTodo(ctx: common.Context, id: string): void {
    const st: TodoState = MemoryStore.loadState(ctx);
    const gi: number = st.ignored.indexOf(id);
    if (gi >= 0) {
      st.ignored.splice(gi, 1);
    }
    if (!st.accepted.includes(id)) {
      st.accepted.push(id);
    }
    MemoryStore.saveState(ctx, st);
    log('memory_todo_accept', id);
  }

  /** 忽略一条待确认：不进待办列表，也不删提取项本身。 */
  static ignoreTodo(ctx: common.Context, id: string): void {
    const st: TodoState = MemoryStore.loadState(ctx);
    const ai: number = st.accepted.indexOf(id);
    if (ai >= 0) {
      st.accepted.splice(ai, 1);
    }
    if (!st.ignored.includes(id)) {
      st.ignored.push(id);
    }
    MemoryStore.saveState(ctx, st);
    log('memory_todo_ignore', id);
  }

  /** 一键接受全部待确认。 */
  static acceptAllPending(ctx: common.Context): number {
    const list: TodoItem[] = MemoryStore.pendingTodos(ctx, 0);
    const st: TodoState = MemoryStore.loadState(ctx);
    for (let i = 0; i < list.length; i++) {
      if (!st.accepted.includes(list[i].id)) {
        st.accepted.push(list[i].id);
      }
    }
    MemoryStore.saveState(ctx, st);
    log('memory_todo_accept_all', list.length);
    return list.length;
  }

  /** 一键忽略全部待确认（对齐原版「全部忽略」）：不进待办列表，也不删提取项本身。 */
  static ignoreAllPending(ctx: common.Context): number {
    const list: TodoItem[] = MemoryStore.pendingTodos(ctx, 0);
    const st: TodoState = MemoryStore.loadState(ctx);
    for (let i = 0; i < list.length; i++) {
      const ai: number = st.accepted.indexOf(list[i].id);
      if (ai >= 0) {
        st.accepted.splice(ai, 1);
      }
      if (!st.ignored.includes(list[i].id)) {
        st.ignored.push(list[i].id);
      }
    }
    MemoryStore.saveState(ctx, st);
    log('memory_todo_ignore_all', list.length);
    return list.length;
  }

  static remove(ctx: common.Context, id: string): void {
    const st: TodoState = MemoryStore.loadState(ctx);
    let removed: boolean = false;
    for (let i = 0; i < st.manual.length; i++) {
      if (st.manual[i].id === id) {
        st.manual.splice(i, 1);
        removed = true;
        break;
      }
    }
    if (!removed && !st.hidden.includes(id)) {
      st.hidden.push(id);
    }
    const di: number = st.done.indexOf(id);
    if (di >= 0) {
      st.done.splice(di, 1);
    }
    const si: number = st.strong.indexOf(id);
    if (si >= 0) {
      st.strong.splice(si, 1);
    }
    MemoryStore.saveState(ctx, st);
    log('memory_todo_remove', id);
  }

  /** 编辑当天的一条提取项：归档和日 digest 同步改，完成/隐藏状态跟着旧 id 迁移。 */
  static updateItem(ctx: common.Context, day: string, oldContent: string, next: DigestItem): void {
    const oldId: string = MemoryStore.todoId(day, oldContent);
    const newId: string = MemoryStore.todoId(day, next.content);
    const all: StoredItem[] = MemoryStore.loadItems(ctx);
    for (let i = 0; i < all.length; i++) {
      if (all[i].id !== oldId) {
        continue;
      }
      all[i].category = next.category;
      all[i].kind = next.kind;
      all[i].content = next.content;
      all[i].due = next.due;
      all[i].who = next.who;
      all[i].id = newId;
      break;
    }
    MemoryStore.saveItems(ctx, all);
    if (oldId !== newId) {
      const st: TodoState = MemoryStore.loadState(ctx);
      MemoryStore.moveId(st, oldId, newId);
      // 与待办编辑同一条规则：改过的原文不许被下一次整理重新提出来。
      if (!st.edited.includes(oldId)) {
        st.edited.push(oldId);
      }
      MemoryStore.saveState(ctx, st);
    }
    const dg: DigestResult = MemoryStore.loadDay(ctx, day);
    const items: DigestItem[] = [];
    let found: boolean = false;
    for (let i = 0; i < dg.items.length; i++) {
      const same: boolean = dg.items[i].content === oldContent || dg.items[i].content === next.content;
      if (same) {
        if (!found) {
          // 编辑只改文字/去向，不改出处：调用方通常不带 rowId，这里从旧条目继承。
          if (next.rowId === undefined || next.rowId === '') {
            next.rowId = dg.items[i].rowId;
          }
          items.push(next);
          found = true;
        }
      } else {
        items.push(dg.items[i]);
      }
    }
    if (!found) {
      items.push(next);
    }
    Digest.save(ctx, day, { events: dg.events, items: items, doneIds: [] });
    log('memory_item_update', `${oldId}>${newId}`);
  }

  /** 保存当天事件编辑结果；提取项保持归档现状，不被旧 digest 覆盖。 */
  static saveEvents(ctx: common.Context, day: string, events: DigestEvent[]): void {
    const dg: DigestResult = MemoryStore.loadDay(ctx, day);
    Digest.save(ctx, day, { events: events, items: dg.items, doneIds: [] });
    log('memory_event_save', `${day}:${events.length}`);
  }

  /** 删除当天的一条提取项；归档和日 digest 都移除，完成/隐藏记录一并清掉。 */
  static deleteItem(ctx: common.Context, day: string, content: string): void {
    const id: string = MemoryStore.todoId(day, content);
    const all: StoredItem[] = MemoryStore.loadItems(ctx);
    const kept: StoredItem[] = [];
    for (let i = 0; i < all.length; i++) {
      if (all[i].id !== id) {
        kept.push(all[i]);
      }
    }
    MemoryStore.saveItems(ctx, kept);
    const st: TodoState = MemoryStore.loadState(ctx);
    const done: string[] = [];
    const hidden: string[] = [];
    for (let i = 0; i < st.done.length; i++) {
      if (st.done[i] !== id) {
        done.push(st.done[i]);
      }
    }
    for (let i = 0; i < st.hidden.length; i++) {
      if (st.hidden[i] !== id) {
        hidden.push(st.hidden[i]);
      }
    }
    st.done = done;
    st.hidden = hidden;
    MemoryStore.saveState(ctx, st);
    const dg: DigestResult = MemoryStore.loadDay(ctx, day);
    const items: DigestItem[] = [];
    for (let i = 0; i < dg.items.length; i++) {
      if (dg.items[i].content !== content) {
        items.push(dg.items[i]);
      }
    }
    Digest.save(ctx, day, { events: dg.events, items: items, doneIds: [] });
    log('memory_item_delete', id);
  }

  /**
   * 隐私删除用：把当天被删原话带出的条目从归档（items.json）和待办状态里一并清掉。
   * 只清归档与状态，digest 由 Privacy 自己按原始文件改（保住专题事件的时间字段）。
   * 手动待办（manual）是用户自己加的、没有原话出处，不跟着删。
   */
  static purgeItems(ctx: common.Context, day: string, contents: string[]): number {
    if (contents.length === 0) {
      return 0;
    }
    const ids: string[] = [];
    for (let i = 0; i < contents.length; i++) {
      ids.push(MemoryStore.todoId(day, contents[i]));
    }
    const all: StoredItem[] = MemoryStore.loadItems(ctx);
    const kept: StoredItem[] = [];
    let gone: number = 0;
    for (let i = 0; i < all.length; i++) {
      if (ids.indexOf(all[i].id) >= 0) {
        gone++;
      } else {
        kept.push(all[i]);
      }
    }
    if (gone > 0) {
      MemoryStore.saveItems(ctx, kept);
    }
    const dropIds = (src: string[]): string[] => {
      const out: string[] = [];
      for (let i = 0; i < src.length; i++) {
        if (ids.indexOf(src[i]) < 0) {
          out.push(src[i]);
        }
      }
      return out;
    };
    const st: TodoState = MemoryStore.loadState(ctx);
    st.done = dropIds(st.done);
    st.hidden = dropIds(st.hidden);
    st.accepted = dropIds(st.accepted);
    st.ignored = dropIds(st.ignored);
    st.edited = dropIds(st.edited);
    st.strong = dropIds(st.strong);
    st.order = dropIds(st.order);
    const nextAt: Record<string, string> = {};
    const atKeys: string[] = Object.keys(st.doneAt);
    for (let i = 0; i < atKeys.length; i++) {
      if (ids.indexOf(atKeys[i]) < 0) {
        nextAt[atKeys[i]] = st.doneAt[atKeys[i]];
      }
    }
    st.doneAt = nextAt;
    const nextHints: Record<string, string> = {};
    const hintKeys: string[] = Object.keys(st.doneHints);
    for (let i = 0; i < hintKeys.length; i++) {
      if (ids.indexOf(hintKeys[i]) < 0) {
        nextHints[hintKeys[i]] = st.doneHints[hintKeys[i]];
      }
    }
    st.doneHints = nextHints;
    const nextMerged: Record<string, MergedRecord> = {};
    const mergedKeys: string[] = Object.keys(st.merged);
    for (let i = 0; i < mergedKeys.length; i++) {
      if (ids.indexOf(mergedKeys[i]) < 0) {
        nextMerged[mergedKeys[i]] = st.merged[mergedKeys[i]];
      }
    }
    st.merged = nextMerged;
    MemoryStore.saveState(ctx, st);
    log('memory_items_purge', `${day}:${gone}/${ids.length}`);
    return gone;
  }

  static itemsOfDay(ctx: common.Context, day: string): DigestItem[] {
    return MemoryStore.itemsOfDayFrom(MemoryStore.loadItems(ctx), day);
  }

  /** #232 性能：用已加载的全量条目筛出当天提取项。 */
  static itemsOfDayFrom(all: StoredItem[], day: string): DigestItem[] {
    const out: DigestItem[] = [];
    for (let i = 0; i < all.length; i++) {
      if (all[i].day !== day) {
        continue;
      }
      out.push({
        category: all[i].category, kind: all[i].kind, content: all[i].content,
        due: all[i].due, who: all[i].who,
        // 回写 digest 文件时必须带上出处，否则整理页的「依据原话 / 听原声」会在下一次保存后集体失效。
        rowId: all[i].rowId,
      });
    }
    return out;
  }

  /** 喂给整理模型的「已有待办」：给模型认“这条是不是已经记过了”。 */
  static digestTodos(ctx: common.Context): DigestTodo[] {
    const todos: TodoItem[] = MemoryStore.listTodos(ctx, false);
    const out: DigestTodo[] = [];
    for (let i = 0; i < todos.length; i++) {
      out.push({
        id: i + 1,
        category: todos[i].category,
        content: todos[i].content,
        who: todos[i].who,
        due: todos[i].due,
      });
    }
    return out;
  }

  /** 喂给整理模型的「已忽略条目」：防止把删过的内容又提取回来。 */
  static digestIgnored(ctx: common.Context): DigestIgnored[] {
    const out: DigestIgnored[] = [];
    const st: TodoState = MemoryStore.loadState(ctx);
    const archived: StoredItem[] = MemoryStore.loadItems(ctx);
    for (let i = 0; i < st.hidden.length; i++) {
      for (let j = 0; j < archived.length; j++) {
        if (archived[j].id === st.hidden[i]) {
          out.push({ category: archived[j].category, content: archived[j].content });
          break;
        }
      }
    }
    return out;
  }

  /** #246 自动整理统一筛选：按设置里的「停多久算说完了 / 最多等多久」返回已说稳原话 id。 */
  static autoReadyIds(ctx: common.Context, day: string, nowMs: number): string[] {
    const all: TranscriptRow[] = MemoryStore.transcripts(ctx, day);
    const out: string[] = [];
    if (all.length === 0) {
      return out;
    }
    const ready: TranscriptRow[] = DigestReadiness.readyRows(all, AppFlags.digestPauseMin,
      AppFlags.digestMaxWaitMin, nowMs);
    for (let i = 0; i < ready.length; i++) {
      out.push(ready[i].id);
    }
    log('digest_auto_ready', `${day}:${out.length}/${all.length}:${AppFlags.digestPauseMin}:${AppFlags.digestMaxWaitMin}`);
    return out;
  }

  /**
   * 所有日常整理入口（首页手动、定时、推送/计划任务、整理页）统一走这里。
   * 根因：原来并发调用会二次进入 DigestRun.begin，把正在跑的那轮进度清零、重复打模型请求
   * （#227 真机复现：手动整理等备用模型时，定时整理又起一轮，主卡被重置回 0/93）。
   * 现在同一天共享同一个在途 Promise，不同日期在前一轮 settled 后串行执行。
   */
  static runDigest(ctx: common.Context, day: string, readyRowIds?: string[]): Promise<DigestResult> {
    if (MemoryStore.digestInflight !== null) {
      const busy: Promise<DigestResult> = MemoryStore.digestInflight;
      if (MemoryStore.digestInflightDay === day) {
        return busy;
      }
      return busy.then((): Promise<DigestResult> => MemoryStore.runDigest(ctx, day, readyRowIds),
        (): Promise<DigestResult> => MemoryStore.runDigest(ctx, day, readyRowIds));
    }
    const p: Promise<DigestResult> = MemoryStore.runDigestInner(ctx, day, readyRowIds);
    MemoryStore.digestInflight = p;
    MemoryStore.digestInflightDay = day;
    p.then((): void => {
      if (MemoryStore.digestInflight === p) {
        MemoryStore.digestInflight = null;
        MemoryStore.digestInflightDay = '';
      }
    }, (): void => {
      if (MemoryStore.digestInflight === p) {
        MemoryStore.digestInflight = null;
        MemoryStore.digestInflightDay = '';
      }
    });
    return p;
  }

  private static async runDigestInner(ctx: common.Context, day: string, readyRowIds?: string[]): Promise<DigestResult> {
    const all: TranscriptRow[] = MemoryStore.transcripts(ctx, day);
    // 已经归进专题的原话不再按平常整理（原版 OUTSIDE_TOPICS），
    // 否则同一段话会在「整理」里出现两次，专题那场的纪要也失去边界。
    const outside: TranscriptRow[] = Topic.outside(ctx, all);
    // #239 环境声音：环境音/音乐/影视设为「不整理」以及按「不转写」跳过的段不进事件和回顾（判断错了的已放行）。
    let rows: TranscriptRow[] = EnvSound.filterForDigest(ctx, outside);
    if (rows.length === 0) {
      return { events: [], items: [], doneIds: [] };
    }
    // #241 自动整理只把「已说稳」的原话（按停顿时长切会话 / 最长等待前缀）送去模型；
    // 手动「现在整理」不传 readyRowIds，仍整理当天全部原话。
    if (readyRowIds !== undefined) {
      const picked: TranscriptRow[] = [];
      for (let i = 0; i < rows.length; i++) {
        if (readyRowIds.indexOf(rows[i].id) >= 0) {
          picked.push(rows[i]);
        }
      }
      if (picked.length === 0) {
        return { events: [], items: [], doneIds: [] };
      }
      log('digest_ready_rows', `${picked.length}/${rows.length}`);
      rows = picked;
    }
    // 没配好模型时和原来一样直接返回空，不把这次当“整理过”。
    if (!Digest.load(ctx)) {
      return { events: [], items: [], doneIds: [] };
    }
    // 首页主卡的真实整理状态由这里统一维护（手动/定时/自动/其它入口都走 MemoryStore.runDigest）。
    DigestRun.begin(day);
    try {
      const todos: TodoItem[] = MemoryStore.listTodos(ctx, false);
      const context: DigestTodo[] = MemoryStore.digestTodos(ctx);
      const ignored: DigestIgnored[] = MemoryStore.digestIgnored(ctx);
      // 重新整理前先记住旧事件里的人名改法（peopleEdits）：新结果继承，不能因为重整理把用户改过的名字改回去。
      let prevEvents: DigestEvent[] = [];
      try {
        prevEvents = MemoryStore.loadDay(ctx, day).events;
      } catch (e) {
        prevEvents = [];
      }
      const res: DigestResult = await Digest.run(ctx, rows, day, context, ignored, undefined, undefined, undefined, true);
      if (!Digest.loaded) {
        DigestRun.finish(ctx, day, rows.length, false, '还没填写大模型密钥');
        return { events: [], items: [], doneIds: [] };
      }
      MemoryStore.applyPeopleEditsToBatch(rows, prevEvents, res.events, res.items);
      MemoryStore.mergeItems(ctx, day, res.items);
      const hints: DigestDoneHint[] = res.hints ? res.hints as DigestDoneHint[] : [];
      const hintOf: Map<number, string> = new Map<number, string>();
      for (let i = 0; i < hints.length; i++) {
        hintOf.set(hints[i].itemId, hints[i].text);
      }
      let withHint: number = 0;
      for (let i = 0; i < res.doneIds.length; i++) {
        const idx: number = res.doneIds[i] - 1;
        if (idx >= 0 && idx < todos.length) {
          const h: string | undefined = hintOf.get(res.doneIds[i]);
          if (h !== undefined && h !== '') {
            withHint++;
          }
          MemoryStore.setDone(ctx, todos[idx].id, true, h !== undefined ? h : '');
        }
      }
      log('digest_done_hints', `${res.doneIds.length}:${withHint}`);
      // 模型只返回“新增项”，日文档与整理页要展示当天全部条目，避免重跑后旧条目消失。
      const full: DigestResult = {
        events: res.events,
        items: MemoryStore.itemsOfDay(ctx, day),
        doneIds: res.doneIds,
      };
      Digest.save(ctx, day, full);
      DigestRun.finish(ctx, day, rows.length, true, '');
      return full;
    } catch (e) {
      const err: Error = e as Error;
      const msg: string = err !== undefined && err !== null && err.message !== undefined ? err.message : `${e}`;
      DigestRun.finish(ctx, day, rows.length, false, msg);
      throw new Error(msg);
    }
  }
}

