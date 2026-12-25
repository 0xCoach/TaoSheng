/**
 * 记录搜索内核：对齐原版 `search/RecordSearch.kt` + `ExpandedSearch.kt` 的可见口径。
 *
 * 原版是 Room + FTS 索引，SQL 里逐词 LIKE/MATCH、按类别配额、游标翻页；
 * 鸿蒙这边数据是每天一个 JSON，没有索引。所以策略是**一次扫盘建内存语料**，
 * 之后打字只在内存里筛——否则每敲一个字就要重读三十来个文件，输入框会卡。
 *
 * 与原版的对应关系：
 * - 类别：原版 对话/事件/待办/记忆/其他 五类。原版「其他」是六种 source 的合集
 *   （寻物 Thing、东西记录 ThingRecord、专题 Topic、每日回顾 Review、问问两种 Ask*）。
 *   鸿蒙有等价数据的都挂上了：每日回顾（`core/Diary.ets`）、寻物两源（`core/Things.ets`）、
 *   专题（`core/Topic.ets`，第 39 组接上）。问问两源仍是**功能级缺口**（鸿蒙没有 Ask 模块），
 *   不是搜索缺一类，等这块模块定了再往这里加 source。
 * - 多词：原版 `RecordSearchRules.words` 空白切分、去重、最多 8 个；命中要求**每个词都出现**。
 * - 摘要：原版 `snippet` 半径 36，两头加省略号；这里照抄同一口径，保证同一句话在两端显示一致。
 * - 计数：每类最多报 101（101 显示成 100+），翻页靠 offset。
 */
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { MemoryStore, StoredItem, TodoState } from './MemoryStore';
import { DigestEvent, DigestResult } from './Digest';
import { TranscriptRow } from './SegmentStore';
import { Diary, ReviewDoc, ReviewSection } from './Diary';
import { Things, ThingsFile, ThingRec, ThingView, STATUS_PENDING, STATUS_ACCEPTED } from './Things';
import { Topic, TopicRec } from './Topic';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

/** 类别标识。原版是 SearchKind 枚举，这里用字符串——要落参数、要打日志，字符串比数字好读。 */
export const KIND_ALL: string = '';
export const KIND_LINE: string = 'line';
export const KIND_EVENT: string = 'event';
export const KIND_TODO: string = 'todo';
export const KIND_MEMORY: string = 'memory';
/** 原版第五类：「其他」（多 source 合集）：每日回顾 + 寻物两源 + 专题。 */
export const KIND_OTHER: string = 'other';

/** 命中的来源（对齐原版 SearchSource）。同一类里要按 source 区分，才能决定跳哪里、标签写什么。 */
export const SRC_LINE: string = 'line';
export const SRC_EVENT: string = 'event';
export const SRC_TODO: string = 'todo';
export const SRC_MEMORY: string = 'memory';
export const SRC_REVIEW: string = 'review';
/** 「其他」里的寻物两源（对齐原版 SearchSource.Thing / ThingRecord）。 */
export const SRC_THING: string = 'thing';
export const SRC_THING_REC: string = 'thingRec';
/** 「其他」里的专题源（对齐原版 SearchSource.Topic）。 */
export const SRC_TOPIC: string = 'topic';

/** 下拉胶囊上的名字与顺序（对齐原版 KIND_LABELS，含「其他」）。 */
export interface KindLabel {
  kind: string;
  label: string;
}

export const KINDS: KindLabel[] = [
  { kind: KIND_LINE, label: '对话' },
  { kind: KIND_EVENT, label: '事件' },
  { kind: KIND_TODO, label: '待办' },
  { kind: KIND_MEMORY, label: '记忆' },
  { kind: KIND_OTHER, label: '其他' },
];

/** 行内小标签的口径（原版 `label()` 一一对应）：其他类按 source 写字，不写「其他」。 */
export function srcLabel(src: string): string {
  if (src === SRC_REVIEW) {
    return '每日回顾';
  }
  if (src === SRC_THING) {
    return '寻物';
  }
  if (src === SRC_THING_REC) {
    return '位置';
  }
  if (src === SRC_TOPIC) {
    return '专题';
  }
  if (src === SRC_TODO) {
    return '待办';
  }
  if (src === SRC_MEMORY) {
    return '记忆';
  }
  return src === SRC_EVENT ? '事件' : '';
}

/** 一行里的高亮片段：`hit=true` 的段用主题色加粗。 */
export interface HighlightPart {
  text: string;
  hit: boolean;
}

/** 一条命中。`at` 只用于排序与时间戳，跨类比较也靠它。 */
export interface SearchHit {
  kind: string;
  /** 来源（`SRC_*`）：同一类别里决定标签与跳转。 */
  src: string;
  /** 唯一键：`kind:id`，列表 key 用它，避免行 id 与待办 id 撞。 */
  key: string;
  day: string;
  at: number;
  title: string;
  /** 已按关键词裁过的摘要（原版 snippet 口径）。 */
  text: string;
  /** 对话的说话人名；其它类为空。 */
  speaker: string;
  /** 行内小标签：对话=说话人，其余=类别名。 */
  tag: string;
  completed: boolean;
  /** 点开要用的定位信息。 */
  rowId: string;
  eventFrom: number;
  todoId: string;
  /** 寻物命中要打开的那样东西；'' = 没有（例如还在待确认、没归到东西上的记录）。 */
  thingId: string;
  /** 专题命中的专题 id；0 = 不是专题。点开跳专题详情（原版 SearchSource.Topic → TopicUi.openTopic）。 */
  topicId: number;
}

/** 一类的结果页。`nextOffset=-1` 表示到底（原版是 nextOffset=null）。 */
export interface SearchPage {
  kind: string;
  hits: SearchHit[];
  /** 整个时间窗内的命中数，最多 101（101=100+）。 */
  count: number;
  nextOffset: number;
}

/** 时间窗：`[fromMs, toMs)`；0 表示这一端不限。 */
export interface SearchWindow {
  fromMs: number;
  toMs: number;
}

export function windowAll(): SearchWindow {
  return { fromMs: 0, toMs: 0 };
}

/** 最近 N 天（含今天）：原版 `minusDays(days-1).atStartOfDay()` 起、上不封顶。 */
export function windowRecent(days: number, nowMs: number): SearchWindow {
  const d: Date = new Date(nowMs);
  d.setHours(0, 0, 0, 0);
  const start: number = d.getTime() - (days - 1) * 86400000;
  return { fromMs: start, toMs: 0 };
}

/** 自选区间：起始日 0 点 到 结束日次日 0 点（含结束那天）。 */
export function windowCustom(fromDay: string, toDay: string): SearchWindow {
  const f: number = dayStart(fromDay);
  const t: number = dayStart(toDay);
  return { fromMs: f, toMs: t + 86400000 };
}

function dayStart(day: string): number {
  const y: number = parseInt(day.substring(0, 4), 10);
  const m: number = parseInt(day.substring(5, 7), 10);
  const d: number = parseInt(day.substring(8, 10), 10);
  return new Date(y, m - 1, d, 0, 0, 0, 0).getTime();
}

/** 文字规则：与原版 `RecordSearchRules` 一一对应，单独抽出来是为了自测能直接打。 */
export class SearchRules {
  /** 空白切分、去空、去重、最多 8 个（原版 `.distinct().take(8)`）。 */
  static words(query: string): string[] {
    const raw: string[] = query.split(/\s+/);
    const out: string[] = [];
    for (let i = 0; i < raw.length; i++) {
      const w: string = raw[i].trim();
      if (w === '' || out.includes(w)) {
        continue;
      }
      out.push(w);
      if (out.length >= 8) {
        break;
      }
    }
    return out;
  }

  /** 原文里逐词都出现才算命中（不分大小写）。 */
  static contains(text: string, words: string[]): boolean {
    if (words.length === 0) {
      return false;
    }
    const low: string = text.toLowerCase();
    for (let i = 0; i < words.length; i++) {
      if (!low.includes(words[i].toLowerCase())) {
        return false;
      }
    }
    return true;
  }

  /** 取第一个关键词前后一段：前 36、后 72，掐头去尾加省略号（原版半径 36）。 */
  static snippet(text: string, words: string[], radius: number = 36): string {
    const clean: string = text.replace(/\s+/g, ' ').trim();
    const low: string = clean.toLowerCase();
    let at: number = -1;
    for (let i = 0; i < words.length; i++) {
      const idx: number = low.indexOf(words[i].toLowerCase());
      if (idx >= 0 && (at < 0 || idx < at)) {
        at = idx;
      }
    }
    if (at < 0) {
      at = 0;
    }
    const start: number = Math.max(0, at - radius);
    const end: number = Math.min(clean.length, at + radius * 2);
    const head: string = start > 0 ? '…' : '';
    const tail: string = end < clean.length ? '…' : '';
    return head + clean.substring(start, end) + tail;
  }

  /**
   * 把文本切成「命中 / 不命中」的片段，页面用 `Span` 逐段上色。
   * 相邻的命中段会并起来，避免一句话里出现十几个 Text。
   */
  static parts(text: string, words: string[]): HighlightPart[] {
    const out: HighlightPart[] = [];
    if (text === '') {
      return out;
    }
    const low: string = text.toLowerCase();
    const marks: boolean[] = [];
    for (let i = 0; i < text.length; i++) {
      marks.push(false);
    }
    for (let w = 0; w < words.length; w++) {
      const word: string = words[w].toLowerCase();
      if (word === '') {
        continue;
      }
      let from: number = 0;
      while (from <= low.length - word.length) {
        const at: number = low.indexOf(word, from);
        if (at < 0) {
          break;
        }
        for (let k = at; k < at + word.length; k++) {
          marks[k] = true;
        }
        from = at + word.length;
      }
    }
    let start: number = 0;
    for (let i = 1; i <= text.length; i++) {
      const same: boolean = i < text.length && marks[i] === marks[start];
      if (same) {
        continue;
      }
      out.push({ text: text.substring(start, i), hit: marks[start] });
      start = i;
    }
    return out;
  }

  /** 时间戳：全部视图跨天要带日期（今天=HH:mm，当年=M/d，跨年=yy/M/d）；单类按天分组只给 HH:mm。 */
  static stamp(at: number, showDay: boolean, nowMs: number): string {
    const d: Date = new Date(at);
    const hh: string = d.getHours() < 10 ? `0${d.getHours()}` : `${d.getHours()}`;
    const mm: string = d.getMinutes() < 10 ? `0${d.getMinutes()}` : `${d.getMinutes()}`;
    if (!showDay) {
      return `${hh}:${mm}`;
    }
    const n: Date = new Date(nowMs);
    if (d.getFullYear() === n.getFullYear() && d.getMonth() === n.getMonth() && d.getDate() === n.getDate()) {
      return `${hh}:${mm}`;
    }
    const m: number = d.getMonth() + 1;
    if (d.getFullYear() === n.getFullYear()) {
      return `${m}/${d.getDate()}`;
    }
    return `${d.getFullYear() % 100}/${m}/${d.getDate()}`;
  }
}

/** 语料候选：带原文全量，命中时才裁成 snippet。 */
interface Cand {
  kind: string;
  src: string;
  id: string;
  day: string;
  at: number;
  title: string;
  raw: string;
  speaker: string;
  tag: string;
  completed: boolean;
  rowId: string;
  eventFrom: number;
  todoId: string;
  thingId: string;
  topicId: number;
}

const TASK_CATEGORIES: string[] = ['待办', '约定', '备忘'];

function isTask(category: string, kind: string): boolean {
  // 与 MemoryStore.listTodos 完全同口径：分类是待办/约定/备忘，或模型标了「我要做」。
  // 两处口径必须一致，否则「搜索里算待办、待办页里没有」这种错位最难解释。
  return TASK_CATEGORIES.includes(category) || kind === '我要做';
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function dayOf(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

function speakerOf(r: TranscriptRow): string {
  const nm: string = r.spkName ? r.spkName.trim() : '';
  return nm !== '' ? nm : `说话人${r.speaker}`;
}

/** 回顾的正文：栏目标题 + 每行文字（对齐原版 `ExpandedSearchRules.reviewText`）。 */
function reviewText(doc: ReviewDoc): string {
  const parts: string[] = [];
  for (let i = 0; i < doc.sections.length; i++) {
    const sec: ReviewSection = doc.sections[i];
    if (sec.lines.length === 0) {
      continue;
    }
    const one: string[] = [];
    if (sec.title !== '') {
      one.push(sec.title);
    }
    for (let j = 0; j < sec.lines.length; j++) {
      one.push(sec.lines[j].text);
    }
    parts.push(one.join(' '));
  }
  return parts.join(' ');
}

export class RecordSearch {
  private static cache: Cand[] = [];

  /** 语料变了（新整理、改原文、待办状态动过）就调一次；页面退出也调，别把几十兆留在内存。 */
  static invalidate(): void {
    RecordSearch.cache = [];
  }

  static cached(): number {
    return RecordSearch.cache.length;
  }

  /** 一次扫盘：每天的转写行 + 事件，加上全量条目与待办状态。 */
  private static corpus(ctx: common.Context): Cand[] {
    if (RecordSearch.cache.length > 0) {
      return RecordSearch.cache;
    }
    const out: Cand[] = [];
    const days: string[] = MemoryStore.allDays(ctx);
    for (let i = 0; i < days.length; i++) {
      const day: string = days[i];
      const rows: TranscriptRow[] = MemoryStore.transcripts(ctx, day);
      for (let j = 0; j < rows.length; j++) {
        const r: TranscriptRow = rows[j];
        const who: string = speakerOf(r);
        out.push({
          kind: KIND_LINE, src: SRC_LINE, id: r.id, day: day, at: r.startMs,
          title: '', raw: r.text ? r.text : '', speaker: who, tag: who,
          completed: false, rowId: r.id, eventFrom: j + 1, todoId: '', thingId: '', topicId: 0,
        });
      }
      let dr: DigestResult | undefined = undefined;
      try {
        dr = MemoryStore.loadDay(ctx, day);
      } catch (e) {
        dr = undefined;
      }
      if (dr !== undefined) {
        const events: DigestEvent[] = dr.events;
        for (let k = 0; k < events.length; k++) {
          const e: DigestEvent = events[k];
          const from: number = e.from;
          let at: number = dayStart(day);
          if (from > 0 && from <= rows.length) {
            at = rows[from - 1].startMs;
          }
          const points: string = e.points.length > 0 ? e.points.join(' ') : '';
          out.push({
            kind: KIND_EVENT, src: SRC_EVENT, id: `${day}#${from}`, day: day, at: at,
            title: e.title ? e.title : '',
            raw: `${e.title} ${e.summary} ${points}`.trim(),
            speaker: '', tag: '事件', completed: false,
            rowId: from > 0 && from <= rows.length ? rows[from - 1].id : '',
            eventFrom: from, todoId: '', thingId: '', topicId: 0,
          });
        }
      }
      // 「其他」目前唯一 source：每日回顾（原版 SearchSource.Review，body=brief、json=sections）。
      // 只读已经生成好的回顾，这里绝不触发生成——搜索一下就会烧一次模型调用是不能接受的。
      const rv: ReviewDoc | undefined = Diary.load(ctx, day);
      if (rv !== undefined && rv.ok && (rv.brief !== '' || rv.sections.length > 0)) {
        const revText: string = reviewText(rv);
        out.push({
          kind: KIND_OTHER, src: SRC_REVIEW, id: day, day: day,
          at: rv.at > 0 ? rv.at : dayStart(day),
          title: '', raw: `${rv.brief} ${revText}`.trim(),
          speaker: '', tag: '每日回顾', completed: false,
          rowId: '', eventFrom: 0, todoId: '', thingId: '', topicId: 0,
        });
      }
    }
    // 条目：待办与记忆同源（digest items + 手动新增），按分类分流。
    const state: TodoState = MemoryStore.loadState(ctx);
    const items: StoredItem[] = MemoryStore.loadItems(ctx);
    for (let i = 0; i < items.length; i++) {
      const it: StoredItem = items[i];
      if (state.hidden.includes(it.id) || state.ignored.includes(it.id)) {
        continue;
      }
      const task: boolean = isTask(it.category, it.kind);
      const extra: string = `${it.who} ${it.due}`.trim();
      out.push({
        kind: task ? KIND_TODO : KIND_MEMORY, src: task ? SRC_TODO : SRC_MEMORY,
        id: it.id, day: it.day, at: it.createdAt,
        title: it.content, raw: `${it.content} ${extra}`.trim(),
        speaker: '', tag: it.category !== '' ? it.category : (task ? '待办' : '记忆'),
        completed: state.done.includes(it.id),
        rowId: it.rowId !== undefined ? it.rowId : '',
        eventFrom: 0, todoId: it.id, thingId: '', topicId: 0,
      });
    }
    // 寻物两源（对齐原版 SearchSource.Thing / ThingRecord，都归「其他」）：
    // Thing 只有「有已确认记录、没删」的才可见；ThingRecord 待确认的也可见（还没归到东西上也能搜到原话）。
    const tf: ThingsFile = Things.load(ctx);
    const tviews: ThingView[] = Things.catalog(tf);
    const alive: string[] = [];
    for (let i = 0; i < tviews.length; i++) {
      const v: ThingView = tviews[i];
      alive.push(v.id);
      const alias: string = v.aliases.length > 0 ? v.aliases.join(' ') : '';
      // raw 里同一段只留一次：最新位置与「最后放在」常是同一个地方，直拼会显示成
      // 「护照 书柜第二层 书柜第二层」。
      let raw: string = v.name;
      const extra: string[] = [alias, v.latest.place, v.lastPlace, v.latest.who];
      for (let j = 0; j < extra.length; j++) {
        const s: string = extra[j];
        if (s !== '' && !raw.includes(s)) {
          raw = `${raw} ${s}`;
        }
      }
      out.push({
        kind: KIND_OTHER, src: SRC_THING, id: v.id, day: dayOf(v.latest.at), at: v.latest.at,
        title: v.name,
        raw: raw,
        speaker: '', tag: '寻物', completed: false, rowId: '', eventFrom: 0, todoId: '',
        thingId: v.id, topicId: 0,
      });
    }
    for (let i = 0; i < tf.records.length; i++) {
      const r: ThingRec = tf.records[i];
      const show: boolean = r.status === STATUS_PENDING ||
        (r.status === STATUS_ACCEPTED && alive.includes(r.thingId));
      if (!show) {
        continue;
      }
      let tid: string = r.thingId;
      if (tid === '' && r.sameAsId !== '') {
        tid = r.sameAsId;
      }
      // 有原话就以原话打头（手工记的没有原话才用名字/位置补），避免「护照 书柜第二层 护照放…」这种重复。
      let raw2: string = r.sourceText;
      const ex2: string[] = [r.name, r.place, r.who];
      for (let j = 0; j < ex2.length; j++) {
        const s2: string = ex2[j];
        if (s2 !== '' && !raw2.includes(s2)) {
          raw2 = raw2 === '' ? s2 : `${raw2} ${s2}`;
        }
      }
      out.push({
        kind: KIND_OTHER, src: SRC_THING_REC, id: r.id, day: dayOf(r.at), at: r.at,
        title: r.name,
        raw: raw2,
        speaker: '', tag: r.status === STATUS_PENDING ? '位置·待确认' : '位置',
        completed: false, rowId: '', eventFrom: 0, todoId: '', thingId: tid, topicId: 0,
      });
    }
    // 专题源（对齐原版 SearchSource.Topic）：原版 SQL 里 body 与 json 都是空的，
    // 只剩 `title = coalesce(name,'')` —— 也就是说**只按专题名字匹配**，不搜纪要、不搜原话。
    // 名字没填的专题（界面上显示类型名）在原版同样搜不到，这里保持一致，不擅自扩成搜类型名。
    const topics: TopicRec[] = Topic.load(ctx);
    for (let i = 0; i < topics.length; i++) {
      const t: TopicRec = topics[i];
      const nm: string = t.name ? t.name.trim() : '';
      if (nm === '') {
        continue;
      }
      out.push({
        kind: KIND_OTHER, src: SRC_TOPIC, id: `t${t.id}`, day: dayOf(t.createdAt), at: t.createdAt,
        title: nm, raw: nm,
        speaker: '', tag: '专题', completed: false, rowId: '', eventFrom: 0, todoId: '',
        thingId: '', topicId: t.id,
      });
    }
    out.sort((a: Cand, b: Cand) => {
      if (a.at !== b.at) {
        return b.at - a.at;
      }
      if (a.kind !== b.kind) {
        return a.kind < b.kind ? -1 : 1;
      }
      return a.id < b.id ? 1 : (a.id > b.id ? -1 : 0);
    });
    RecordSearch.cache = out;
    log('search_corpus', `${out.length}:${days.length}d`);
    return out;
  }

  /**
   * 查所有类别（原版 `ExpandedSearchRequest(kind=null)` 的等价物）。
   * `offsets` 是各已加载条数，换关键词/时间窗时必须清零——否则会从旧位置接着切。
   */
  static searchAll(ctx: common.Context, query: string, win: SearchWindow,
    pageSize: number, offsets: Map<string, number>): SearchPage[] {
    const words: string[] = SearchRules.words(query);
    const pages: SearchPage[] = [];
    for (let i = 0; i < KINDS.length; i++) {
      pages.push(RecordSearch.pageOf(KINDS[i].kind, [], 0, -1));
    }
    // 卡 333：空词只有在选了时间窗时才查（列出该时段记录）；
    // 空词且时间无界（全部时间）仍返回空，由页面显示搜索引导，避免整库列出。
    const bounded: boolean = win.fromMs > 0 || win.toMs > 0;
    if (words.length === 0 && !bounded) {
      return pages;
    }
    const all: Cand[] = RecordSearch.corpus(ctx);
    const buckets: Map<string, SearchHit[]> = new Map<string, SearchHit[]>();
    for (let i = 0; i < KINDS.length; i++) {
      buckets.set(KINDS[i].kind, []);
    }
    for (let i = 0; i < all.length; i++) {
      const c: Cand = all[i];
      if (win.fromMs > 0 && c.at < win.fromMs) {
        continue;
      }
      if (win.toMs > 0 && c.at >= win.toMs) {
        continue;
      }
      // 有关键词才做全文匹配；空词时间浏览时只按上面的时间窗过滤。
      if (words.length > 0 && !SearchRules.contains(c.raw, words)) {
        continue;
      }
      const list: SearchHit[] | undefined = buckets.get(c.kind);
      if (list === undefined) {
        continue;
      }
      list.push({
        kind: c.kind, src: c.src, key: `${c.kind}:${c.id}`, day: c.day, at: c.at,
        title: c.title, text: SearchRules.snippet(c.raw, words),
        speaker: c.speaker, tag: c.tag, completed: c.completed,
        rowId: c.rowId, eventFrom: c.eventFrom, todoId: c.todoId, thingId: c.thingId,
        topicId: c.topicId,
      });
    }
    const out: SearchPage[] = [];
    for (let i = 0; i < KINDS.length; i++) {
      const kind: string = KINDS[i].kind;
      const list: SearchHit[] | undefined = buckets.get(kind);
      const hits: SearchHit[] = list === undefined ? [] : list;
      const offset: number = offsets.get(kind) !== undefined ? (offsets.get(kind) as number) : 0;
      out.push(RecordSearch.pageOf(kind, hits, offset, pageSize));
    }
    return out;
  }

  private static pageOf(kind: string, all: SearchHit[], offset: number, pageSize: number): SearchPage {
    const count: number = Math.min(all.length, 101);
    if (all.length === 0) {
      return { kind: kind, hits: [], count: 0, nextOffset: -1 };
    }
    const from: number = offset < 0 ? 0 : offset;
    const to: number = pageSize <= 0 ? from : Math.min(all.length, from + pageSize);
    const hits: SearchHit[] = all.slice(from, to);
    return { kind: kind, hits: hits, count: count, nextOffset: to < all.length ? to : -1 };
  }

  /** 命中总数（给「全部」视图判断要不要显示空态）。 */
  static total(pages: SearchPage[]): number {
    let n: number = 0;
    for (let i = 0; i < pages.length; i++) {
      n += pages[i].count;
    }
    return n;
  }

  static dayOf(ms: number): string {
    return dayOf(ms);
  }
}

function readText(path: string): string {
  const st: fileIo.Stat = fileIo.statSync(path);
  const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
  const buf: ArrayBuffer = new ArrayBuffer(st.size);
  fileIo.readSync(f.fd, buf);
  fileIo.closeSync(f);
  return util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
}

function writeText(path: string, text: string): void {
  const f: fileIo.File = fileIo.openSync(path,
    fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC);
  fileIo.writeSync(f.fd, text);
  fileIo.closeSync(f);
}

/**
 * 最近搜索（对齐原版卡 #55）：最多 10 条、最新在前。
 * 原版只在「打字停住 1.5 秒且有结果」或「点开了某条结果」时才记一条，
 * 不记半截词——这条策略在页面里做，这里只管存取。
 */
export class SearchHistory {
  static readonly MAX: number = 10;

  private static path(ctx: common.Context): string {
    return `${ctx.filesDir}/search_history.json`;
  }

  static load(ctx: common.Context): string[] {
    const p: string = SearchHistory.path(ctx);
    if (!fileIo.accessSync(p)) {
      return [];
    }
    try {
      const raw: string = readText(p);
      const arr: string[] = JSON.parse(raw) as string[];
      const out: string[] = [];
      for (let i = 0; i < arr.length && out.length < SearchHistory.MAX; i++) {
        const q: string = `${arr[i]}`.trim();
        if (q !== '' && !out.includes(q)) {
          out.push(q);
        }
      }
      return out;
    } catch (e) {
      log('search_history_read_error', `${e}`);
      return [];
    }
  }

  /** 加一条：已存在就提到最前，超出 10 条从尾部丢。 */
  static add(ctx: common.Context, query: string): string[] {
    const q: string = query.trim();
    let list: string[] = SearchHistory.load(ctx);
    if (q === '') {
      return list;
    }
    const out: string[] = [q];
    for (let i = 0; i < list.length && out.length < SearchHistory.MAX; i++) {
      if (list[i] !== q) {
        out.push(list[i]);
      }
    }
    SearchHistory.save(ctx, out);
    return out;
  }

  static remove(ctx: common.Context, query: string): string[] {
    const list: string[] = SearchHistory.load(ctx);
    const out: string[] = [];
    for (let i = 0; i < list.length; i++) {
      if (list[i] !== query) {
        out.push(list[i]);
      }
    }
    SearchHistory.save(ctx, out);
    return out;
  }

  static clear(ctx: common.Context): void {
    SearchHistory.save(ctx, []);
  }

  private static save(ctx: common.Context, list: string[]): void {
    try {
      writeText(SearchHistory.path(ctx), JSON.stringify(list));
    } catch (e) {
      log('search_history_write_error', `${e}`);
    }
  }
}
