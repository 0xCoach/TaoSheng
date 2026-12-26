/**
 * 标重点（star）：对齐原版 memory_events.starred / starredAt 的用法。
 *
 * 原版口径（reference/.../transcribe/OriginalRetention.kt + OriginalAudioIndex.kt）：
 *   - 重点打在“整理出来的事件”上，事件带 starred / starredAt 时间戳；
 *   - 一个录音段算“带重点”，当它时间上和某个【未删除且已标星】的事件相交；
 *   - originalKeepStarred 默认 true → 这些段永远不进自动清理候选；
 *     关掉开关才连重点原声一起按天清；
 *   - 标星可取消，取消不丢事件本身；重点三天没进展会在推送里提醒。
 *
 * 鸿蒙版事件的稳定身份是 (day, from, to) 行号区间（DigestEvent 没有 id），
 * 所以重点单独存一份 files/stars.json，不塞回 digest/<day>.json——
 * 重新整理覆盖 digest 时重点不跟着没了。
 */
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { TranscriptRow } from './SegmentStore';
import { DigestEvent } from './Digest';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

export interface StarRec {
  day: string;
  from: number;
  to: number;
  title: string;
  /** 标重点的时间，对齐原版 starredAt。 */
  at: number;
}

/** 时间区间，毫秒。 */
export interface StarSpan {
  a: number;
  b: number;
}

/** 参与“重点进展”计算的一条待办/约定（不引 MemoryStore，数据层不反向依赖页面层）。 */
export interface StarTodo {
  content: string;
  done: boolean;
  doneDay: string;
}

/**
 * 重点的进展，对齐原版 MemoryFolder.progress() 的两句话：
 * “相关条目 ……；标星后已有完成 / 尚无完成”。
 * total=相关条目数，done=其中已完成，after=标重点之后才完成的（原版 doneAt > starredAt）。
 */
export interface StarProgress {
  total: number;
  done: number;
  after: number;
  lines: string[];
}

export class Stars {
  private static path(ctx: common.Context): string {
    return `${ctx.filesDir}/stars.json`;
  }

  static key(day: string, from: number, to: number): string {
    return `${day}|${from}|${to}`;
  }

  static load(ctx: common.Context): StarRec[] {
    const out: StarRec[] = [];
    try {
      const p: string = Stars.path(ctx);
      if (!fileIo.accessSync(p)) {
        return out;
      }
      const rd = JSON.parse(fileIo.readTextSync(p)) as StarRec[];
      if (rd === null || rd === undefined) {
        return out;
      }
      for (let i = 0; i < rd.length; i++) {
        const r: StarRec = rd[i];
        if (r === null || r === undefined || !r.day) {
          continue;
        }
        out.push({
          day: r.day,
          from: r.from ? r.from : 0,
          to: r.to ? r.to : 0,
          title: r.title ? r.title : '',
          at: r.at ? r.at : 0,
        });
      }
    } catch (e) {
      log('stars_load_error', `${e}`);
    }
    return out;
  }

  private static save(ctx: common.Context, list: StarRec[]): void {
    try {
      const f: fileIo.File = fileIo.openSync(Stars.path(ctx),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(list));
      fileIo.closeSync(f);
    } catch (e) {
      log('stars_save_error', `${e}`);
    }
  }

  /** 归档用：整表覆盖写。 */
  static saveAll(ctx: common.Context, list: StarRec[]): void {
    Stars.save(ctx, list);
  }

  static has(list: StarRec[], day: string, from: number, to: number): boolean {
    for (let i = 0; i < list.length; i++) {
      const r: StarRec = list[i];
      if (r.day === day && r.from === from && r.to === to) {
        return true;
      }
    }
    return false;
  }

  static atOf(list: StarRec[], day: string, from: number, to: number): number {
    for (let i = 0; i < list.length; i++) {
      const r: StarRec = list[i];
      if (r.day === day && r.from === from && r.to === to) {
        return r.at;
      }
    }
    return 0;
  }

  static listOf(list: StarRec[], day: string): StarRec[] {
    const out: StarRec[] = [];
    for (let i = 0; i < list.length; i++) {
      if (list[i].day === day) {
        out.push(list[i]);
      }
    }
    return out;
  }

  /** 标 / 取消标。返回新状态（true=已标重点）。 */
  static toggle(ctx: common.Context, day: string, from: number, to: number, title: string,
    now: number = Date.now()): boolean {
    const list: StarRec[] = Stars.load(ctx);
    let hit: number = -1;
    for (let i = 0; i < list.length; i++) {
      if (list[i].day === day && list[i].from === from && list[i].to === to) {
        hit = i;
        break;
      }
    }
    if (hit >= 0) {
      list.splice(hit, 1);
      Stars.save(ctx, list);
      log('star_off', Stars.key(day, from, to));
      return false;
    }
    list.push({ day: day, from: from, to: to, title: title, at: now });
    Stars.save(ctx, list);
    log('star_on', Stars.key(day, from, to));
    return true;
  }

  /**
   * 幂等加一条重点（不翻转）：专题出纪要时把继承来的重点落到事件上，
   * 对齐原版 `starred = row.starred` / `starredAt = now()`。
   */
  static add(ctx: common.Context, day: string, from: number, to: number, title: string,
    at: number = Date.now()): boolean {
    const list: StarRec[] = Stars.load(ctx);
    if (Stars.has(list, day, from, to)) {
      return false;
    }
    list.push({ day: day, from: from, to: to, title: title, at: at });
    Stars.save(ctx, list);
    log('star_add', Stars.key(day, from, to));
    return true;
  }

  /** 事件被删/被合并掉时顺手撤掉它的重点，别留下指不到事件的孤儿记录。 */
  static drop(ctx: common.Context, day: string, from: number, to: number): void {
    const list: StarRec[] = Stars.load(ctx);
    let changed: boolean = false;
    for (let i = list.length - 1; i >= 0; i--) {
      if (list[i].day === day && list[i].from === from && list[i].to === to) {
        list.splice(i, 1);
        changed = true;
      }
    }
    if (changed) {
      Stars.save(ctx, list);
    }
  }

  /** 合并后的新事件继承：原区间里有任何一条被标重点，新事件继续是重点。 */
  static inherit(ctx: common.Context, day: string, picked: DigestEvent[], merged: DigestEvent,
    now: number = Date.now()): boolean {
    const list: StarRec[] = Stars.load(ctx);
    let starredAt: number = 0;
    for (let i = 0; i < picked.length; i++) {
      const at: number = Stars.atOf(list, day, picked[i].from, picked[i].to);
      if (at > 0 && (starredAt === 0 || at < starredAt)) {
        starredAt = at;
      }
    }
    for (let i = 0; i < picked.length; i++) {
      Stars.drop(ctx, day, picked[i].from, picked[i].to);
    }
    if (starredAt > 0) {
      const left: StarRec[] = Stars.load(ctx);
      left.push({ day: day, from: merged.from, to: merged.to, title: merged.title, at: starredAt });
      Stars.save(ctx, left);
      return true;
    }
    return false;
  }

  /** 撤销合并时把当天的重点整组还原（撤了合并，重点也该回到原来那几件上）。 */
  static replaceDay(ctx: common.Context, day: string, recs: StarRec[]): void {
    const all: StarRec[] = Stars.load(ctx);
    const kept: StarRec[] = [];
    for (let i = 0; i < all.length; i++) {
      if (all[i].day !== day) {
        kept.push(all[i]);
      }
    }
    for (let i = 0; i < recs.length; i++) {
      kept.push(recs[i]);
    }
    Stars.save(ctx, kept);
  }

  /**
   * 纯函数：把某天已标重点的事件区间换算成时间区间（取区间首行开始、末行结束）。
   * 行号是 1 起，rows 顺序即行号；行号越界就夹到有效范围，绝不抛错。
   */
  static spansOf(day: string, recs: StarRec[], rows: TranscriptRow[]): StarSpan[] {
    const out: StarSpan[] = [];
    if (rows.length === 0) {
      return out;
    }
    const mine: StarRec[] = Stars.listOf(recs, day);
    for (let i = 0; i < mine.length; i++) {
      const r: StarRec = mine[i];
      let a: number = r.from - 1;
      let b: number = r.to - 1;
      if (a < 0) {
        a = 0;
      }
      if (b < a) {
        b = a;
      }
      if (a >= rows.length) {
        continue;
      }
      if (b >= rows.length) {
        b = rows.length - 1;
      }
      const s: TranscriptRow = rows[a];
      const e: TranscriptRow = rows[b];
      const start: number = s.startMs;
      let end: number = e.startMs + (e.durMs > 0 ? e.durMs : 0);
      if (end <= start) {
        end = start + 1;
      }
      out.push({ a: start, b: end });
    }
    out.sort((x: StarSpan, y: StarSpan): number => x.a - y.a);
    // 合并重叠，段数少的时候判断更快，也更不容易漏。
    const merged: StarSpan[] = [];
    for (let i = 0; i < out.length; i++) {
      const cur: StarSpan = out[i];
      if (merged.length === 0) {
        merged.push({ a: cur.a, b: cur.b });
        continue;
      }
      const last: StarSpan = merged[merged.length - 1];
      if (cur.a <= last.b) {
        if (cur.b > last.b) {
          last.b = cur.b;
        }
      } else {
        merged.push({ a: cur.a, b: cur.b });
      }
    }
    return merged;
  }

  /** 标重点那天的日期（YYYY-MM-DD），用于判断“标星后有没有完成”。 */
  static dayOfMs(ms: number): string {
    const d: Date = new Date(ms > 0 ? ms : Date.now());
    const mo: number = d.getMonth() + 1;
    const dd: number = d.getDate();
    return `${d.getFullYear()}-${mo < 10 ? '0' : ''}${mo}-${dd < 10 ? '0' : ''}${dd}`;
  }

  /**
   * 重点的进展（纯函数，可单测）：对齐原版 MemoryFolder.progress()。
   * todos 与 rowNos 一一对应，rowNos[i] 是第 i 条待办在当天原文里的行号（1 起，0=定位不到）。
   * 只有行号落在事件区间 [from,to] 里的待办，才算“这件事的相关条目”。
   */
  static progressOf(rec: StarRec, todos: StarTodo[], rowNos: number[]): StarProgress {
    const out: StarProgress = { total: 0, done: 0, after: 0, lines: [] };
    const from: number = rec.from > 0 ? rec.from : 1;
    const to: number = rec.to >= from ? rec.to : from;
    const starDay: string = Stars.dayOfMs(rec.at > 0 ? rec.at : 0);
    const n: number = todos.length < rowNos.length ? todos.length : rowNos.length;
    for (let i = 0; i < n; i++) {
      const no: number = rowNos[i];
      if (no < from || no > to) {
        continue;
      }
      const t: StarTodo = todos[i];
      out.total++;
      let note: string = '未完成';
      if (t.done) {
        out.done++;
        // 老数据没有完成日期：算已完成但不声称“标星后才完成”，宁可不提醒也不误报。
        const later: boolean = t.doneDay === '' || t.doneDay >= starDay;
        if (later) {
          out.after++;
        }
        note = t.doneDay !== '' ? `已完成 ${t.doneDay}` : '已完成';
      }
      out.lines.push(`${t.content}（${note}）`);
    }
    return out;
  }

  /** 某段录音是否落在重点区间里。 */
  static covers(spans: StarSpan[], startMs: number, endMs: number): boolean {
    for (let i = 0; i < spans.length; i++) {
      const s: StarSpan = spans[i];
      if (startMs < s.b && endMs > s.a) {
        return true;
      }
    }
    return false;
  }
}
