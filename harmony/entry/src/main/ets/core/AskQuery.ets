/**
 * 问问 Tools 一支的查询内核（对齐原版 ask/core/AskToolsCore.kt 的四个查询工具口径）。
 *
 * 原版是 SQLite + FTS：模型给关键词/时间/说话人，`query()` 拼一条 SQL 去查，
 * 分 `search_lines` / `search_events` / `list_items` / `get_day` 四种投影。
 * 鸿蒙没有 SQL 引擎（数据是 jsonl / json 文件），所以这里按同样**参数形状**自己扫：
 *
 *   search_lines   keywords[] from to speaker        → 原话，最多 40 句
 *   search_events  keywords[] from to starred_only   → 整理事件，最多 40 件
 *   list_items     keywords[] category status from to→ 条目（待办/备忘/…），最多 40 条
 *   get_day        date                              → 某天全部事件
 *
 * 关键口径照抄原版：
 *   1. 多个关键词之间是 **OR**（原版 `alternatives.joinToString(" OR ")`）；
 *   2. 时间区间两端都包含，`to` 给到的那天整天算进来（原版 `AskTime.timestamp(to, true, zone)`）；
 *   3. 没有 from/to = 不限时间，按时间倒序、最近的在前；
 *   4. 结果超 40 条就截断并置 `truncated`，让模型自己收紧条件（原版 LIMIT 41 → take(40)）。
 *
 * 鸿蒙差异（写进开发日志）：没有 FTS 与向量，关键词用子串包含；「不限时间」不能真扫全部历史
 * （一天上千行原话），原话只扫最近 3 天、事件最近 7 天，并把实际扫了哪些天写进返回的 scope，
 * 让模型能如实说「只翻了最近几天」——原版省略时间是查全部历史，这一条做不到，不能装作做到。
 */
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { SegmentStore, TranscriptRow } from './SegmentStore';
import { DigestEvent, DigestResult } from './Digest';
import { MemoryStore, StoredItem, TodoState } from './MemoryStore';
import { Stars, StarRec } from './Stars';
import { AskTime, AskWin } from './AskTime';
import { SleepStore, SleepSession, SleepSummary } from './SleepStore';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function dayOf(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

function clock(ms: number): string {
  const d: Date = new Date(ms);
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

function dayLabel(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getMonth() + 1}月${d.getDate()}日`;
}

function dayStart(day: string): number {
  const p: string[] = day.split('-');
  return new Date(parseInt(p[0], 10), parseInt(p[1], 10) - 1, parseInt(p[2], 10), 0, 0, 0, 0).getTime();
}

/** 一行结果。kind 与本机出处口径一致（line / event / item），id 是各模块主键。 */
export interface AskRow {
  kind: string;
  id: string;
  at: number;
  title: string;
  quote: string;
}

export interface AskQResult {
  rows: AskRow[];
  truncated: boolean;
  /** 实际扫了什么范围，写进返回 JSON 让模型如实交代。 */
  scope: string;
}

export class AskQuery {
  /** 一次最多给多少行（原版 LIMIT 41 → take(40)，第 41 条只用来判断截断）。 */
  static readonly MAX_ROWS: number = 40;
  /** 不限时间时原话最多扫几天（和 Prefetch 一支一致）。 */
  static readonly LINE_DAYS: number = 3;
  /** 不限时间时事件最多扫几天。 */
  static readonly EVENT_DAYS: number = 7;
  /** 显式时间窗最多覆盖几天（免得「上个月」把整月原文读一遍）。 */
  static readonly WIN_MAX_DAYS: number = 31;

  /** 关键词清理：去空、去重、截 80 字、最多 8 个（原版 require(length<=8)）。 */
  static terms(words: string[] | undefined): string[] {
    const out: string[] = [];
    if (words === undefined || words === null) {
      return out;
    }
    for (let i = 0; i < words.length && out.length < 8; i++) {
      const w: string = `${words[i]}`.trim();
      if (w === '' || w.length > 80) {
        continue;
      }
      if (out.indexOf(w) < 0) {
        out.push(w);
      }
    }
    return out;
  }

  /**
   * `YYYY-MM-DD` 或 `YYYY-MM-DD HH:mm` → 毫秒；`end=true` 时把「只给到日」的补成当天 23:59:59.999。
   * 认不出来返回 -1（调用方当作没给这个边界）。
   */
  static ts(s: string | undefined, end: boolean): number {
    if (s === undefined || s === null) {
      return -1;
    }
    const t: string = `${s}`.trim();
    if (t.length < 10) {
      return -1;
    }
    const d: string[] = t.substring(0, 10).split('-');
    if (d.length !== 3) {
      return -1;
    }
    const y: number = parseInt(d[0], 10);
    const m: number = parseInt(d[1], 10);
    const dd: number = parseInt(d[2], 10);
    if (Number.isNaN(y) || Number.isNaN(m) || Number.isNaN(dd)) {
      return -1;
    }
    let hh: number = 0;
    let mm: number = 0;
    if (t.length >= 16) {
      const hm: string[] = t.substring(11, 16).split(':');
      if (hm.length === 2) {
        hh = parseInt(hm[0], 10);
        mm = parseInt(hm[1], 10);
      }
    } else if (end) {
      hh = 23;
      mm = 59;
    }
    const base: number = new Date(y, m - 1, dd, hh, mm, 0, 0).getTime();
    // 「to」只给到日时补到当天最后一毫秒，否则 10:15 那条会漏在区间外。
    return end && t.length < 16 ? base + 59999 : base;
  }

  /** 时间窗 → 要扫的自然日（有窗按窗，没窗给最近 n 天）。 */
  private static daysFor(ctx: common.Context, all: string[], fromMs: number, toMs: number,
    recent: number): string[] {
    const out: string[] = [];
    if (fromMs >= 0 || toMs >= 0) {
      const f: number = fromMs >= 0 ? fromMs : 0;
      const t: number = toMs >= 0 ? toMs : Date.now();
      const win: AskWin = { from: f, to: t, days: 0 };
      const want: string[] = AskTime.daysOf([win], AskQuery.WIN_MAX_DAYS);
      for (let i = 0; i < want.length; i++) {
        if (all.indexOf(want[i]) >= 0) {
          out.push(want[i]);
        }
      }
      return out;
    }
    for (let i = 0; i < all.length && out.length < recent; i++) {
      out.push(all[i]);
    }
    return out;
  }

  private static windowText(fromMs: number, toMs: number, days: string[]): string {
    if (fromMs >= 0 || toMs >= 0) {
      const a: string = fromMs >= 0 ? `${dayOf(fromMs)} ${clock(fromMs)}` : '最早';
      const b: string = toMs >= 0 ? `${dayOf(toMs)} ${clock(toMs)}` : '现在';
      return `${a} 至 ${b}`;
    }
    if (days.length === 0) {
      return '没有可查的记录';
    }
    return `最近 ${days.length} 天（${days[days.length - 1]} 至 ${days[0]}）`;
  }

  private static anyWord(text: string, words: string[]): boolean {
    if (words.length === 0) {
      return true;
    }
    const low: string = text.toLowerCase();
    for (let i = 0; i < words.length; i++) {
      if (low.indexOf(words[i].toLowerCase()) >= 0) {
        return true;
      }
    }
    return false;
  }

  /** 原话。`speaker` 命中说话人名或标签（原版 speaker 参数）。 */
  static lines(ctx: common.Context, words: string[], fromMs: number, toMs: number,
    speaker: string): AskQResult {
    const rows: AskRow[] = [];
    const all: string[] = MemoryStore.transcriptDays(ctx);
    const days: string[] = AskQuery.daysFor(ctx, all, fromMs, toMs, AskQuery.LINE_DAYS);
    let truncated: boolean = false;
    for (let i = 0; i < days.length && !truncated; i++) {
      const day: string = days[i];
      let list: TranscriptRow[] = [];
      try {
        list = SegmentStore.loadTranscripts(ctx, day);
      } catch (e) {
        log('ask_q_line_error', `${day}:${e}`);
        continue;
      }
      for (let k = 0; k < list.length; k++) {
        const r: TranscriptRow = list[k];
        const end: number = r.startMs + (r.durMs > 0 ? r.durMs : 60000);
        if (fromMs >= 0 && end < fromMs) {
          continue;
        }
        if (toMs >= 0 && r.startMs > toMs) {
          continue;
        }
        if (speaker !== '') {
          const who: string = r.spkName !== '' ? r.spkName : '';
          if (who.toLowerCase().indexOf(speaker.toLowerCase()) < 0) {
            continue;
          }
        }
        if (!AskQuery.anyWord(r.text, words)) {
          continue;
        }
        if (rows.length >= AskQuery.MAX_ROWS) {
          truncated = true;
          break;
        }
        const who2: string = r.spkName !== '' ? r.spkName : '未知';
        rows.push({
          kind: 'line', id: r.id, at: r.startMs,
          title: who2, quote: r.text,
        });
      }
    }
    // 时间倒序、最近的在前（原版 ORDER BY startAt DESC）。
    rows.sort((a: AskRow, b: AskRow): number => b.at - a.at);
    log('ask_q_lines', `${words.length}:${days.length}:${rows.length}:${truncated ? 1 : 0}`);
    return { rows: rows, truncated: truncated, scope: AskQuery.windowText(fromMs, toMs, days) };
  }

  /** 整理事件。`starOnly` 只留标了重点的（原版 starred_only，键是 day#from）。 */
  static events(ctx: common.Context, words: string[], fromMs: number, toMs: number,
    starOnly: boolean): AskQResult {
    const rows: AskRow[] = [];
    const all: string[] = MemoryStore.digestDays(ctx);
    const days: string[] = AskQuery.daysFor(ctx, all, fromMs, toMs, AskQuery.EVENT_DAYS);
    const starRecs: StarRec[] = Stars.load(ctx);
    const starKeys: string[] = [];
    for (let i = 0; i < starRecs.length; i++) {
      starKeys.push(`${starRecs[i].day}#${starRecs[i].from}`);
    }
    let truncated: boolean = false;
    for (let i = 0; i < days.length && !truncated; i++) {
      const day: string = days[i];
      let rd: DigestResult;
      try {
        rd = MemoryStore.loadDay(ctx, day);
      } catch (e) {
        log('ask_q_event_error', `${day}:${e}`);
        continue;
      }
      for (let k = 0; k < rd.events.length; k++) {
        const ev: DigestEvent = rd.events[k];
        const at: number = ev.startMs !== undefined && ev.startMs > 0 ? ev.startMs : dayStart(day);
        const end: number = ev.endMs !== undefined && ev.endMs > at ? ev.endMs : at + 60000;
        if (fromMs >= 0 && end < fromMs) {
          continue;
        }
        if (toMs >= 0 && at > toMs) {
          continue;
        }
        if (starOnly && starKeys.indexOf(`${day}#${ev.from}`) < 0) {
          continue;
        }
        const title: string = ev.title !== '' ? ev.title : `${ev.scene}`;
        const body: string = `${ev.summary} ${ev.points.join(' ')}`;
        if (!AskQuery.anyWord(`${title} ${body}`, words)) {
          continue;
        }
        if (rows.length >= AskQuery.MAX_ROWS) {
          truncated = true;
          break;
        }
        // id 用「日期#起始行号」：MemoryPage 的 goEvent 与星标键都认这个。
        rows.push({ kind: 'event', id: `${day}#${ev.from}`, at: at, title: title, quote: body });
      }
    }
    rows.sort((a: AskRow, b: AskRow): number => b.at - a.at);
    log('ask_q_events', `${words.length}:${days.length}:${rows.length}:${starOnly ? 1 : 0}`);
    return { rows: rows, truncated: truncated, scope: AskQuery.windowText(fromMs, toMs, days) };
  }

  /**
   * 条目（原版 list_items）：待办 / 约定 / 备忘 / 灵感 / 关键信息 / 决定 / 知识。
   * status 四值与原版 ItemStatus 一致；鸿蒙的「待确认」对应 Pending。
   */
  static items(ctx: common.Context, words: string[], category: string, status: string,
    fromMs: number, toMs: number): AskQResult {
    const rows: AskRow[] = [];
    let all: StoredItem[] = [];
    try {
      all = MemoryStore.loadItems(ctx);
    } catch (e) {
      log('ask_q_items_error', `${e}`);
      return { rows: rows, truncated: false, scope: '读条目失败' };
    }
    const st: TodoState = MemoryStore.loadState(ctx);
    let truncated: boolean = false;
    for (let i = 0; i < all.length; i++) {
      const it: StoredItem = all[i];
      if (category !== '' && it.category !== category) {
        continue;
      }
      const state: string = AskQuery.statusOf(it.id, st);
      if (status !== '' && state !== status) {
        continue;
      }
      const at: number = it.createdAt > 0 ? it.createdAt : dayStart(it.day);
      if (fromMs >= 0 && at < fromMs) {
        continue;
      }
      if (toMs >= 0 && at > toMs) {
        continue;
      }
      if (!AskQuery.anyWord(`${it.content} ${it.who} ${it.kind}`, words)) {
        continue;
      }
      if (rows.length >= AskQuery.MAX_ROWS) {
        truncated = true;
        break;
      }
      const bits: string[] = [it.category, state];
      if (it.due !== '') {
        bits.push(`到期 ${it.due}`);
      }
      if (it.who !== '') {
        bits.push(it.who);
      }
      rows.push({
        kind: 'item', id: it.id, at: at,
        title: it.content, quote: bits.join(' · '),
      });
    }
    rows.sort((a: AskRow, b: AskRow): number => b.at - a.at);
    log('ask_q_items', `${category}:${status}:${rows.length}`);
    return {
      rows: rows, truncated: truncated,
      scope: AskQuery.windowText(fromMs, toMs, []),
    };
  }

  /** 某一天的全部事件（原版 get_day）：不按关键词，就是那天的概要。 */
  static day(ctx: common.Context, date: string): AskQResult {
    const rows: AskRow[] = [];
    const day: string = date.trim().substring(0, 10);
    if (day.length !== 10) {
      return { rows: rows, truncated: false, scope: '日期不对' };
    }
    let rd: DigestResult;
    try {
      rd = MemoryStore.loadDay(ctx, day);
    } catch (e) {
      log('ask_q_day_error', `${day}:${e}`);
      return { rows: rows, truncated: false, scope: `${day} 读不到` };
    }
    let truncated: boolean = false;
    // 这一天的睡眠先放进来（原版 get_day 是「某天概要」，睡眠属于这一天；模型问
    // 「昨晚睡得怎么样」只会想到调 get_day，原版 Tools 一支里没有睡眠工具，
    // 不在这里带上，睡眠问题就永远答不出来——真机踩过）。
    truncated = AskQuery.nightRows(ctx, day, rows);
    for (let k = 0; k < rd.events.length; k++) {
      const ev: DigestEvent = rd.events[k];
      const at: number = ev.startMs !== undefined && ev.startMs > 0 ? ev.startMs : dayStart(day);
      if (rows.length >= AskQuery.MAX_ROWS) {
        truncated = true;
        break;
      }
      rows.push({
        kind: 'event', id: `${day}#${ev.from}`, at: at,
        title: ev.title !== '' ? ev.title : `${ev.scene}`,
        quote: `${ev.summary} ${ev.points.join(' ')}`,
      });
    }
    rows.sort((a: AskRow, b: AskRow): number => a.at - b.at);
    log('ask_q_day', `${day}:${rows.length}`);
    return { rows: rows, truncated: truncated, scope: day };
  }

  /**
   * 某一天的睡眠：这一天晚上的那场 + 这一天早上结束的那场（原版整夜口径，
   * 过了零点才睡的算前一晚）。取数口径与 Prefetch 一支的 sleep 来源一致。
   * 返回是否因 40 条封顶被截断。
   */
  private static nightRows(ctx: common.Context, day: string, rows: AskRow[]): boolean {
    let truncated: boolean = false;
    try {
      const prev: string = dayOf(dayStart(day) - 24 * 3600 * 1000);
      const list: SleepSession[] = SleepStore.list(ctx);
      for (let i = 0; i < list.length; i++) {
        const s: SleepSession = list[i];
        const sm: SleepSummary | undefined = s.summary;
        if (sm === undefined) {
          continue;
        }
        const night: string = AskTime.nightOf(s.startMs);
        if (night !== day && night !== prev) {
          continue;
        }
        if (rows.length >= AskQuery.MAX_ROWS) {
          truncated = true;
          break;
        }
        const mins: number = Math.round((s.endMs - s.startMs) / 60000);
        const parts: string[] = [`${night} 晚`, `入睡 ${clock(s.startMs)}`, `起床 ${clock(s.endMs)}`,
          `睡眠 ${mins} 分钟`];
        if (sm.talkCount > 0) {
          parts.push(`梦话 ${sm.talkCount} 段`);
        }
        if (sm.snoreMs > 0) {
          parts.push(`鼾声 ${Math.round(sm.snoreMs / 60000)} 分钟`);
        }
        if (sm.coughCount > 0) {
          parts.push(`咳嗽 ${sm.coughCount} 次`);
        }
        if (sm.loudCount > 0) {
          parts.push(`巨响 ${sm.loudCount} 次`);
        }
        if (sm.snoreBreaks !== undefined && sm.snoreBreaks > 0) {
          parts.push(`鼾声中断 ${sm.snoreBreaks} 次`);
        }
        rows.push({
          kind: 'sleep', id: s.id, at: s.startMs,
          title: `${night} 晚 · 睡眠`, quote: parts.join('，').substring(0, 900),
        });
      }
      log('ask_q_nights', `${day}:${rows.length}`);
    } catch (e) {
      log('ask_q_night_error', `${day}:${e}`);
    }
    return truncated;
  }

  private static statusOf(id: string, st: TodoState): string {
    if (st.done.indexOf(id) >= 0) {
      return 'Done';
    }
    if (st.ignored.indexOf(id) >= 0) {
      return 'Ignored';
    }
    if (st.accepted.indexOf(id) >= 0) {
      return 'Accepted';
    }
    return 'Pending';
  }
}
