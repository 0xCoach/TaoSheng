/**
 * 重做（对齐原版 redo/RedoContract + RedoEngine）。
 *
 * 原版四档范围，鸿蒙一一对应：
 *  - DigestOnly「只重新整理」：原话不动，用当前模型把这段重新整理成事件；
 *  - TranscribeAndDigest「重新转写并整理」：先把这几段的录音重新转成文字，再重新整理；
 *  - TranscribeOnly「只重新转写」：只换原话，事件不动（转好后可以再来整理）；
 *  - Merge 合并：鸿蒙第 11/12 组已做（MemoryPage + Merge.ets，够 30 分钟判据 + 撤销），本模块不重复。
 *
 * 与原有「重新整理」（MemoryStore.runDigest，整天覆盖）的区别：
 *  - 这里只动选中的这几件事所在的时间段，当天其它事件原样保留；
 *  - 重点（stars）、已确认/已完成/改过/删过的条目按原版 commitReplace 的规则保留；
 *  - 留一份「重做前」快照，一天内、最近一次可以撤销（原版卡 219 口径）。
 *
 * 鸿蒙差异（写进文档）：
 *  - 原版事件靠数据库外键，鸿蒙事件 from/to 是当天行号：重新转写会改变行数，
 *    所以转写完必须把当天所有事件与重点按「旧行 → 新行号」重映射（remap）；
 *  - 原版 undo 恢复整张表；鸿蒙按行号账本恢复 digest + 原话，并把被清掉的条目状态逐条还原；
 *  - 原版选「录音段」按段删；鸿蒙一条原话一行、拆句共用一段 wav，按 base id（去掉 #n）分组处理。
 */
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Digest, DigestEvent, DigestItem, DigestResult, DigestTodo, DigestIgnored } from './Digest';
import { MemoryStore, TodoState, StoredItem } from './MemoryStore';
import { SegmentStore, TranscriptRow } from './SegmentStore';
import { Stars, StarRec } from './Stars';
import { Topic } from './Topic';
import { AsrResult, AsrSegment } from './CloudAsr';
import { AsrRouter } from './AsrRouter';
import { AppFlags } from './Settings';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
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
    fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
  fileIo.writeSync(f.fd, text);
  fileIo.closeSync(f);
}

/** 原版 RedoScope 的三档（Merge 已由 Merge.ets 承担）。 */
export const REDO_DIGEST: string = 'digest';
export const REDO_TRANS_DIGEST: string = 'transcribeAndDigest';
export const REDO_TRANS: string = 'transcribe';

/** 原版 undo 的时效：一天内最近一次。 */
export const REDO_MAX_AGE_MS: number = 86400000;

export interface RedoSpan {
  startMs: number;
  endMs: number;
}

/** 重做前的估算（对齐原版 RedoEstimate 里鸿蒙能算的几项）。 */
export interface RedoEstimate {
  events: number;
  lines: number;
  parts: number;
  audioMs: number;
  /** 原声已清、只能改文字的段数（原版 expiredSegments）。 */
  expiredParts: number;
  /** 原声已清、只能重新整理的事件数（原版 expiredEvents）。 */
  expiredEvents: number;
  /** 要重转写的录音里，人工改过几句（重转会覆盖，原版 editedLines）。 */
  editedLines: number;
  /** 手动改过的事件数（重做会覆盖，原版 editedEvents）。 */
  editedEvents: number;
  etaMs: number;
}

export interface RedoOutcome {
  ok: boolean;
  /** 新产出的事件数（撤销时是被还原的事件数）。 */
  events: number;
  lines: number;
  parts: number;
  items: number;
  expired: number;
  error: string;
}

/** 单次重做的可选覆盖：重做最重要的价值是换一种转写方式/模型再识别，以提高准确度。 */
export interface RedoOpts {
  /** 单次重做指定转写来源：custom/doubao；缺省=全局当前来源。 */
  asrSource?: string;
  /** 单次重做指定整理模型 id（Providers.ProviderRec.id）；缺省=主备默认。 */
  llmProviderId?: string;
}

export interface RedoUndoInfo {
  day: string;
  at: number;
  scope: string;
  title: string;
  events: number;
}

/** 快照里逐条还原的条目状态（只碰被这次重做清掉的那几条）。 */
export interface RedoStateBack {
  id: string;
  done: boolean;
  hidden: boolean;
  accepted: boolean;
  ignored: boolean;
  edited: boolean;
  strong: boolean;
  order: boolean;
  doneAt: string;
  doneHint: string;
}

interface SnapBody {
  events: DigestEvent[];
  items: DigestItem[];
  rows?: TranscriptRow[];
  stateBack?: RedoStateBack[];
}

interface SnapFile {
  day: string;
  at: number;
  scope: string;
  title: string;
  before: SnapBody;
  after: SnapBody;
}

interface DigestFile {
  events?: DigestEvent[];
  items?: DigestItem[];
  promptVer?: Object;
}

export interface RedoPart {
  base: string;
  startMs: number;
  rows: TranscriptRow[];
}

interface CommitStat {
  events: number;
  items: number;
  stars: number;
}

function emptyEstimate(): RedoEstimate {
  return { events: 0, lines: 0, parts: 0, audioMs: 0, expiredParts: 0, expiredEvents: 0,
    editedLines: 0, editedEvents: 0, etaMs: 0 };
}

function fail(msg: string): RedoOutcome {
  return { ok: false, events: 0, lines: 0, parts: 0, items: 0, expired: 0, error: msg };
}

function overlapLen(a: number, b: number, c: number, d: number): number {
  return Math.max(0, Math.min(b, d) - Math.max(a, c));
}

function endOf(r: TranscriptRow): number {
  return r.startMs + (r.durMs > 0 ? r.durMs : 1000);
}

export class Redo {
  static scopeLabel(scope: string): string {
    if (scope === REDO_TRANS) {
      return '重新转写';
    }
    if (scope === REDO_TRANS_DIGEST) {
      return '重新转写并整理';
    }
    return '重新整理';
  }

  /** 拆句共用一个 wav：`<base>#3` 的 base 是前面那段。 */
  static baseOf(id: string): string {
    const i: number = id.indexOf('#');
    return i > 0 ? id.substring(0, i) : id;
  }

  /** 一件事的真实起止。优先用事件自带的毫秒（整理时就写好了），老数据用行号换算。 */
  static spanOf(rows: TranscriptRow[], ev: DigestEvent): RedoSpan {
    const s: number = ev.startMs !== undefined ? ev.startMs : 0;
    const e: number = ev.endMs !== undefined ? ev.endMs : 0;
    if (s > 0 && e > s) {
      return { startMs: s, endMs: e };
    }
    if (rows.length === 0 || ev.from <= 0) {
      return { startMs: 0, endMs: 0 };
    }
    const ai: number = Math.max(0, Math.min(rows.length - 1, ev.from - 1));
    const bi: number = Math.max(0, Math.min(rows.length - 1, ev.to > 0 ? ev.to - 1 : ev.from - 1));
    return { startMs: rows[ai].startMs, endMs: endOf(rows[bi]) };
  }

  static rowNoOf(rows: TranscriptRow[], id: string): number {
    for (let i = 0; i < rows.length; i++) {
      if (rows[i].id === id) {
        return i + 1;
      }
    }
    return 0;
  }

  /** 行与任一段区间相交（原版 `startAt < end AND endAt > start`）。 */
  static rowHit(r: TranscriptRow, spans: RedoSpan[]): boolean {
    const a: number = r.startMs;
    const b: number = endOf(r);
    for (let i = 0; i < spans.length; i++) {
      if (a < spans[i].endMs && spans[i].startMs < b) {
        return true;
      }
    }
    return false;
  }

  static rowsIn(rows: TranscriptRow[], spans: RedoSpan[]): TranscriptRow[] {
    const out: TranscriptRow[] = [];
    for (let i = 0; i < rows.length; i++) {
      if (Redo.rowHit(rows[i], spans)) {
        out.push(rows[i]);
      }
    }
    return out;
  }

  /**
   * 一段毫秒区间落在当天的哪几行：`[首行, 末行]`，找不到给 `[0, 0]`。
   *
   * 重做只把「选中的那几行」交进去整理，模型回的行号是相对这一小撮的；真实文档里要的是
   * 当天行号，靠「相对号 + 起点偏移」在批内混排（有的批起点不为 0、有的模型直接给绝对号）时
   * 会算错（真机踩过：21:55 的事被写成第 1059 行，卡片时间变 `--:--`）。
   * 整理结果本来就带真实起止毫秒，直接用毫秒在当天原话里定位最稳。
   */
  static spanRows(rows: TranscriptRow[], sMs: number, eMs: number): number[] {
    let first: number = 0;
    let last: number = 0;
    for (let i = 0; i < rows.length; i++) {
      const s: number = rows[i].startMs;
      const e: number = endOf(rows[i]);
      if (s < eMs && sMs < e) {
        if (first === 0) {
          first = i + 1;
        }
        last = i + 1;
      }
    }
    return [first, last];
  }

  /**
   * 选中的几件事 → 要重做的区间。
   * 原版 joinNearby：相邻两件挨得近（间隔不超过整理停顿）、中间也没有没选的事，就并成一段一起整理，
   * 这样碎事才有机会合成一件；否则各整各的，碎的还是碎的。
   */
  static spansOf(rows: TranscriptRow[], picked: DigestEvent[], allEvents: DigestEvent[],
    gapMs: number): RedoSpan[] {
    const raw: RedoSpan[] = [];
    for (let i = 0; i < picked.length; i++) {
      const sp: RedoSpan = Redo.spanOf(rows, picked[i]);
      if (sp.endMs > sp.startMs && sp.startMs > 0) {
        raw.push(sp);
      }
    }
    raw.sort((x: RedoSpan, y: RedoSpan): number => x.startMs - y.startMs);
    // 先合并自身的重叠
    const merged: RedoSpan[] = [];
    for (let i = 0; i < raw.length; i++) {
      const last: RedoSpan | undefined = merged.length > 0 ? merged[merged.length - 1] : undefined;
      if (last !== undefined && raw[i].startMs <= last.endMs) {
        if (raw[i].endMs > last.endMs) {
          last.endMs = raw[i].endMs;
        }
      } else {
        merged.push({ startMs: raw[i].startMs, endMs: raw[i].endMs });
      }
    }
    if (gapMs <= 0) {
      return merged;
    }
    const pickedKeys: string[] = [];
    for (let i = 0; i < picked.length; i++) {
      pickedKeys.push(`${picked[i].from}_${picked[i].to}`);
    }
    const out: RedoSpan[] = [];
    for (let i = 0; i < merged.length; i++) {
      const last: RedoSpan | undefined = out.length > 0 ? out[out.length - 1] : undefined;
      if (last !== undefined && merged[i].startMs - last.endMs <= gapMs &&
        Redo.middleAllPicked(allEvents, last.endMs, merged[i].startMs, pickedKeys)) {
        last.endMs = Math.max(last.endMs, merged[i].endMs);
      } else {
        out.push({ startMs: merged[i].startMs, endMs: merged[i].endMs });
      }
    }
    return out;
  }

  /** 两个区间之间有没有「没被选中」的事件（有就不能并段）。 */
  private static middleAllPicked(all: DigestEvent[], from: number, until: number,
    pickedKeys: string[]): boolean {
    for (let i = 0; i < all.length; i++) {
      const ev: DigestEvent = all[i];
      const sms: number | undefined = ev.startMs;
      const s: number = sms !== undefined ? sms : 0;
      if (s < from || s >= until) {
        continue;
      }
      if (pickedKeys.indexOf(`${ev.from}_${ev.to}`) < 0) {
        return false;
      }
    }
    return true;
  }

  /** 按录音段（base id）分组：一段 wav 可能被拆成好几行原话。 */
  static partsOf(rows: TranscriptRow[]): RedoPart[] {
    const out: RedoPart[] = [];
    const idx: Map<string, number> = new Map<string, number>();
    for (let i = 0; i < rows.length; i++) {
      const base: string = Redo.baseOf(rows[i].id);
      const at: number | undefined = idx.get(base);
      if (at === undefined) {
        idx.set(base, out.length);
        out.push({ base: base, startMs: rows[i].startMs, rows: [rows[i]] });
      } else {
        out[at].rows.push(rows[i]);
        if (rows[i].startMs < out[at].startMs) {
          out[at].startMs = rows[i].startMs;
        }
      }
    }
    return out;
  }

  static estimate(ctx: common.Context, day: string, picked: DigestEvent[], scope: string): RedoEstimate {
    const out: RedoEstimate = emptyEstimate();
    out.events = picked.length;
    if (picked.length === 0) {
      return out;
    }
    const rows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, day);
    const dg: DigestFile | undefined = Redo.readDigest(ctx, day);
    const all: DigestEvent[] = dg !== undefined && dg.events !== undefined ? dg.events : [];
    const spans: RedoSpan[] = Redo.spansOf(rows, picked, all, 0);
    if (spans.length === 0) {
      return out;
    }
    const sel: TranscriptRow[] = Redo.rowsIn(rows, spans);
    out.lines = sel.length;
    for (let i = 0; i < sel.length; i++) {
      out.audioMs += sel[i].durMs > 0 ? sel[i].durMs : 0;
      if (sel[i].textManual === true) {
        out.editedLines++;
      }
    }
    for (let i = 0; i < picked.length; i++) {
      const ea: number = picked[i].editedAt !== undefined ? picked[i].editedAt as number : 0;
      if (ea > 0) {
        out.editedEvents++;
      }
    }
    const parts: RedoPart[] = Redo.partsOf(sel);
    out.parts = parts.length;
    let alive: number = 0;
    let aliveMs: number = 0;
    for (let i = 0; i < parts.length; i++) {
      const path: string = SegmentStore.findSegment(ctx, parts[i].rows[0]);
      if (path === '') {
        out.expiredParts++;
      } else {
        alive++;
        for (let k = 0; k < parts[i].rows.length; k++) {
          aliveMs += parts[i].rows[k].durMs > 0 ? parts[i].rows[k].durMs : 0;
        }
      }
    }
    // 事件级过期：这件事覆盖的段一个都还在才算能重转写
    for (let i = 0; i < picked.length; i++) {
      const sp: RedoSpan = Redo.spanOf(rows, picked[i]);
      let has: boolean = false;
      for (let k = 0; k < parts.length; k++) {
        if (SegmentStore.findSegment(ctx, parts[k].rows[0]) === '') {
          continue;
        }
        for (let m = 0; m < parts[k].rows.length; m++) {
          const r: TranscriptRow = parts[k].rows[m];
          if (overlapLen(sp.startMs, sp.endMs, r.startMs, endOf(r)) > 0) {
            has = true;
            break;
          }
        }
        if (has) {
          break;
        }
      }
      if (!has) {
        out.expiredEvents++;
      }
    }
    // 估算：转写按本机经验 0.5 倍音频耗时（云端串行），整理每段 15 秒（原版 15_000 * ranges）
    if (scope !== REDO_DIGEST) {
      out.etaMs += Math.round(aliveMs * 0.5);
    }
    if (scope !== REDO_TRANS) {
      out.etaMs += 15000 * spans.length;
    }
    if (alive === 0 && scope !== REDO_DIGEST) {
      out.etaMs = 15000 * spans.length;
    }
    return out;
  }

  /**
   * 执行重做。onStage 只用来刷界面文案（「重新转写 2/5 段」「重新整理」）。
   * 失败时把快照清掉：没改成任何东西就不该留一个“可撤销”。
   */
  static async run(ctx: common.Context, day: string, picked: DigestEvent[], scope: string,
    onStage: (stage: string) => void, opts?: RedoOpts): Promise<RedoOutcome> {
    const asrSource: string = opts !== undefined && opts.asrSource !== undefined ? opts.asrSource : '';
    const llmProviderId: string = opts !== undefined && opts.llmProviderId !== undefined ? opts.llmProviderId : '';
    const rows0: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, day);
    if (rows0.length === 0) {
      return fail('这一天还没有原话');
    }
    if (picked.length === 0) {
      return fail('先选要重做的事');
    }
    const dg0: DigestFile | undefined = Redo.readDigest(ctx, day);
    const all: DigestEvent[] = dg0 !== undefined && dg0.events !== undefined ? dg0.events : [];
    const gapMs: number = AppFlags.autoDigestIntervalMin * 60000;
    const spans: RedoSpan[] = Redo.spansOf(rows0, picked, all, gapMs);
    if (spans.length === 0) {
      return fail('这几件事在原文里找不到位置');
    }
    const sel0: TranscriptRow[] = Redo.rowsIn(rows0, spans);
    if (sel0.length === 0) {
      return fail('这段时间没有原话');
    }
    const before: SnapBody = {
      events: all,
      items: dg0 !== undefined && dg0.items !== undefined ? dg0.items : [],
      rows: scope !== REDO_DIGEST ? sel0 : [],
    };
    const snap: SnapFile = {
      day: day, at: Date.now(), scope: scope,
      title: `重做 ${picked.length} 件事`,
      before: before,
      after: { events: all, items: before.items },
    };
    Redo.writeSnap(ctx, snap);
    log('redo_start', `${day}:${scope}:${picked.length}件/${sel0.length}行/${spans.length}段`);
    onStage(scope === REDO_DIGEST ? '重新整理' : '重新转写');

    let parts: number = 0;
    let expired: number = 0;
    if (scope !== REDO_DIGEST) {
      if (!AsrRouter.ready(ctx, asrSource)) {
        Redo.dropSnap(ctx);
        return fail('云转写没配置，只能选「只重新整理」');
      }
      const groups: RedoPart[] = Redo.partsOf(sel0);
      for (let i = 0; i < groups.length; i++) {
        onStage(`重新转写 ${i + 1}/${groups.length} 段`);
        const g: RedoPart = groups[i];
        const path: string = SegmentStore.findSegment(ctx, g.rows[0]);
        if (path === '') {
          expired++;
          log('redo_part_expired', g.base);
          continue;
        }
        const res: AsrResult = await AsrRouter.transcribe(ctx, path, asrSource);
        if (!res.ok) {
          log('redo_part_fail', `${g.base}:${res.err.substring(0, 40)}`);
          Redo.dropSnap(ctx);
          return fail(`第 ${i + 1} 段转写失败：${res.err.substring(0, 60)}`);
        }
        const fresh: TranscriptRow[] = Redo.buildRows(day, g.base, g.startMs, g.rows, res);
        if (fresh.length === 0) {
          log('redo_part_empty', g.base);
          expired++;
          continue;
        }
        const del: string[] = [];
        for (let k = 0; k < g.rows.length; k++) {
          del.push(g.rows[k].id);
        }
        SegmentStore.spliceRows(ctx, day, del, fresh);
        parts++;
        log('redo_part_ok', `${g.base}:${g.rows.length}->${fresh.length}`);
      }
      if (parts === 0) {
        Redo.dropSnap(ctx);
        return fail('这些录音的原声都没了，只能选「只重新整理」');
      }
      // 行数变了：当天所有事件与重点必须按「旧行 → 新行号」重排，否则后面全部指错行
      const rows1: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, day);
      const moved: number = Redo.remap(ctx, day, rows0, rows1);
      log('redo_remap', `${rows0.length}->${rows1.length}:${moved}`);
    }

    let events: number = 0;
    let items: number = 0;
    if (scope !== REDO_TRANS) {
      onStage('重新整理');
      if (!Digest.load(ctx)) {
        Redo.dropSnap(ctx);
        return fail('整理模型没配好，去设置里填密钥');
      }
      const rows2: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, day);
      let sel: TranscriptRow[] = Redo.rowsIn(rows2, spans);
      sel = Topic.outside(ctx, sel);
      if (sel.length === 0) {
        Redo.dropSnap(ctx);
        return fail('这些时间段没有可整理的原话');
      }
      const offset: number = Redo.rowNoOf(rows2, sel[0].id) - 1;
      const todos: DigestTodo[] = MemoryStore.digestTodos(ctx);
      const ignored: DigestIgnored[] = MemoryStore.digestIgnored(ctx);
      const res: DigestResult = await Digest.run(ctx, sel, day, todos, ignored, undefined, false, llmProviderId);
      const freshEvents: DigestEvent[] = [];
      for (let i = 0; i < res.events.length; i++) {
        const e: DigestEvent = res.events[i];
        const sMs: number = e.startMs !== undefined ? e.startMs : 0;
        const eMs: number = e.endMs !== undefined ? e.endMs : 0;
        // 行号以整理结果自带的真实毫秒为准；毫秒缺失的老结果才退回「相对号 + 偏移」
        let f: number = e.from > 0 ? e.from + offset : 0;
        let t: number = e.to > 0 ? e.to + offset : 0;
        if (sMs > 0 && eMs > sMs) {
          const hit: number[] = Redo.spanRows(rows2, sMs, eMs);
          if (hit[0] > 0 && hit[1] >= hit[0]) {
            f = hit[0];
            t = hit[1];
          }
        }
        freshEvents.push({
          from: f,
          to: t,
          scene: e.scene,
          title: e.title,
          summary: e.summary,
          points: e.points,
          people: e.people,
          place: e.place !== undefined ? e.place : '',
          startMs: sMs,
          endMs: eMs,
        });
      }
      // 继承旧事件的人名改法（对齐原版 withPeopleEdits / correctWho）：重新整理不能把用户改过的名字改回去
      MemoryStore.applyPeopleEditsToBatch(rows2, picked, freshEvents, res.items);
      let lineMap: string = '';
      for (let i = 0; i < freshEvents.length; i++) {
        lineMap += (i > 0 ? ',' : '') + `${freshEvents[i].from}-${freshEvents[i].to}`;
      }
      log('redo_fresh', `${day}:sel=${sel.length}/${rows2.length} off=${offset} 行=${lineMap}`);
      if (freshEvents.length === 0) {
        Redo.dropSnap(ctx);
        const why: string = res.note === 'broadcast'
          ? '这段时间录到的基本是外放声音，没有能整理成事的对话'
          : '模型这次没整理出事件，原样保留';
        return fail(why);
      }
      const st: CommitStat = Redo.commit(ctx, day, rows2, spans, freshEvents, res.items, picked, snap);
      events = st.events;
      items = st.items;
      log('redo_commit', `${st.events}e/${st.items}i/${st.stars}s`);
    }

    const now: number = Date.now();
    const dgAfter: DigestFile | undefined = Redo.readDigest(ctx, day);
    snap.after = {
      events: dgAfter !== undefined && dgAfter.events !== undefined ? dgAfter.events : [],
      items: dgAfter !== undefined && dgAfter.items !== undefined ? dgAfter.items : [],
    };
    snap.at = now;
    Redo.writeSnap(ctx, snap);
    log('redo_done', `${day}:${scope}:${events}e/${items}i/${parts}p/${expired}expired`);
    onStage('');
    return { ok: true, events: events, lines: sel0.length, parts: parts, items: items,
      expired: expired, error: '' };
  }

  /**
   * 重新转写一段后生成新的原话行。分句沿用录制链路的规矩：一段一句就用 base id，
   * 多句用 `base#n`。说话人/峰值电平按时间重叠从旧行继承（重转写不该把「谁说的」弄丢）。
   */
  private static buildRows(day: string, base: string, partStart: number, oldRows: TranscriptRow[],
    res: AsrResult): TranscriptRow[] {
    const out: TranscriptRow[] = [];
    const n: number = res.segments.length;
    for (let i = 0; i < n; i++) {
      const s: AsrSegment = res.segments[i];
      const raw: string = n === 1 ? res.text : s.text;
      const text: string = raw !== undefined && raw !== null ? `${raw}`.trim() : '';
      if (text === '') {
        continue;
      }
      const startMs: number = n === 1 ? partStart : partStart + Math.round(s.start * 1000);
      const durMs: number = n === 1 ? res.durationMs : Math.round((s.end - s.start) * 1000);
      const endMs: number = startMs + (durMs > 0 ? durMs : 1000);
      let speaker: number = s.speaker;
      let spkName: string = '';
      let spkScore: number = 0;
      let spkTag: string = '';
      let spkProfile: string = '';
      let overlap: boolean = false;
      let peakDb: number = 0;
      let best: TranscriptRow | undefined = undefined;
      let bestLen: number = 0;
      for (let k = 0; k < oldRows.length; k++) {
        const len: number = overlapLen(startMs, endMs, oldRows[k].startMs, endOf(oldRows[k]));
        if (len > bestLen) {
          bestLen = len;
          best = oldRows[k];
        }
      }
      if (best !== undefined) {
        speaker = best.speaker;
        spkName = best.spkName;
        spkScore = best.spkScore;
        spkTag = best.spkTag !== undefined ? best.spkTag : '';
        spkProfile = best.spkProfile !== undefined ? best.spkProfile : '';
        overlap = best.overlap === true;
        peakDb = best.peakDb !== undefined ? best.peakDb as number : 0;
      }
      const id: string = n === 1 ? base : `${base}#${out.length + 1}`;
      out.push({
        id: id,
        day: day,
        startMs: startMs,
        durMs: durMs,
        text: text,
        speaker: speaker,
        spkName: spkName,
        spkScore: spkScore,
        spkTag: spkTag,
        spkProfile: spkProfile,
        at: Date.now(),
        model: AsrRouter.modelLabel(res),
        segments: JSON.stringify(n === 1 ? res.segments : [s]),
        overlap: overlap,
        peakDb: peakDb,
      });
    }
    return out;
  }

  /**
   * 行号重排：重转写会把一段拆成 1..n 行，后面所有事件的 from/to 都会错位。
   * 被替换掉的旧行没有新位置，就落到同一段的第一行新行号上（这件仍指向这段录音）。
   */
  private static remap(ctx: common.Context, day: string, rowsOld: TranscriptRow[],
    rowsNew: TranscriptRow[]): number {
    const pos: Map<string, number> = new Map<string, number>();
    const baseFirst: Map<string, number> = new Map<string, number>();
    for (let i = 0; i < rowsNew.length; i++) {
      pos.set(rowsNew[i].id, i + 1);
      const b: string = Redo.baseOf(rowsNew[i].id);
      if (!baseFirst.has(b)) {
        baseFirst.set(b, i + 1);
      }
    }
    const dg: DigestFile | undefined = Redo.readDigest(ctx, day);
    if (dg === undefined || dg.events === undefined) {
      return 0;
    }
    let moved: number = 0;
    for (let i = 0; i < dg.events.length; i++) {
      const e: DigestEvent = dg.events[i];
      const tid: number = e.topicId !== undefined ? e.topicId as number : 0;
      if (tid > 0 || e.from <= 0) {
        continue;
      }
      const f: number = Redo.posOf(rowsOld, pos, baseFirst, e.from);
      const t: number = Redo.posOf(rowsOld, pos, baseFirst, e.to);
      const nf: number = f > 0 ? f : e.from;
      const nt: number = t > 0 ? (t >= nf ? t : nf) : (nf > 0 ? nf : e.to);
      if (nf !== e.from || nt !== e.to) {
        e.from = nf;
        e.to = nt;
        moved++;
      }
    }
    Redo.writeDigest(ctx, day, dg);
    // 重点按同一本行号账
    const recs: StarRec[] = Stars.load(ctx);
    let starMoved: boolean = false;
    for (let i = 0; i < recs.length; i++) {
      if (recs[i].day !== day) {
        continue;
      }
      const f: number = Redo.posOf(rowsOld, pos, baseFirst, recs[i].from);
      const t: number = Redo.posOf(rowsOld, pos, baseFirst, recs[i].to);
      if (f <= 0) {
        continue;
      }
      const nf: number = f;
      const nt: number = t >= nf ? t : nf;
      if (nf !== recs[i].from || nt !== recs[i].to) {
        recs[i].from = nf;
        recs[i].to = nt;
        starMoved = true;
      }
    }
    if (starMoved) {
      Stars.saveAll(ctx, recs);
    }
    return moved;
  }

  private static posOf(rowsOld: TranscriptRow[], pos: Map<string, number>,
    baseFirst: Map<string, number>, n: number): number {
    if (n <= 0 || n > rowsOld.length) {
      return 0;
    }
    const id: string = rowsOld[n - 1].id;
    const v: number | undefined = pos.get(id);
    if (v !== undefined) {
      return v;
    }
    const bf: number | undefined = baseFirst.get(Redo.baseOf(id));
    return bf !== undefined ? bf : 0;
  }

  /** 事件与区间是否相交（优先用事件自带毫秒，老数据用行号换算）。 */
  private static evHit(rows: TranscriptRow[], e: DigestEvent, spans: RedoSpan[]): boolean {
    const tid: number = e.topicId !== undefined ? e.topicId as number : 0;
    if (tid > 0 || e.from <= 0) {
      return false;
    }
    const sp: RedoSpan = Redo.spanOf(rows, e);
    for (let i = 0; i < spans.length; i++) {
      if (overlapLen(sp.startMs, sp.endMs, spans[i].startMs, spans[i].endMs) > 0) {
        return true;
      }
    }
    return false;
  }

  /**
   * 用新整理出来的事件替换这一段里的旧事件（原版 commitReplace 的鸿蒙版）：
   * 旧事件删、重点按重叠继承、条目优先保留「已确认/已完成/改过/删过」的，其余按段清掉。
   */
  private static commit(ctx: common.Context, day: string, rows: TranscriptRow[], spans: RedoSpan[],
    fresh: DigestEvent[], newItems: DigestItem[], picked: DigestEvent[], snap: SnapFile): CommitStat {
    const dg: DigestFile | undefined = Redo.readDigest(ctx, day);
    const oldEvents: DigestEvent[] = dg !== undefined && dg.events !== undefined ? dg.events : [];
    const oldItems: DigestItem[] = dg !== undefined && dg.items !== undefined ? dg.items : [];
    const kept: DigestEvent[] = [];
    const hit: DigestEvent[] = [];
    for (let i = 0; i < oldEvents.length; i++) {
      if (Redo.evHit(rows, oldEvents[i], spans)) {
        hit.push(oldEvents[i]);
      } else {
        kept.push(oldEvents[i]);
      }
    }
    // 重点：旧事件里标了重点的，转给新事件中与它重叠最多的那件（原版按索引继承）
    const starsBefore: StarRec[] = Stars.load(ctx);
    const keepStar: number[] = [];
    for (let i = 0; i < hit.length; i++) {
      if (Stars.has(starsBefore, day, hit[i].from, hit[i].to)) {
        const sp: RedoSpan = Redo.spanOf(rows, hit[i]);
        let best: number = -1;
        let bestLen: number = 0;
        for (let k = 0; k < fresh.length; k++) {
          const fsp: RedoSpan = Redo.spanOf(rows, fresh[k]);
          const len: number = overlapLen(sp.startMs, sp.endMs, fsp.startMs, fsp.endMs);
          if (len > bestLen) {
            bestLen = len;
            best = k;
          }
        }
        if (best >= 0) {
          keepStar.push(best);
        }
      }
    }
    for (let i = 0; i < hit.length; i++) {
      Stars.drop(ctx, day, hit[i].from, hit[i].to);
    }
    for (let i = 0; i < keepStar.length; i++) {
      const e: DigestEvent = fresh[keepStar[i]];
      Stars.add(ctx, day, e.from, e.to, e.title, Date.now());
    }
    // 条目：用户处理过的不动；其余属于这段的旧条目清掉，新条目按「类别+内容」去重后补进来
    const prot: Set<string> = Redo.protectedIds(ctx);
    const purge: string[] = [];
    const keptItems: DigestItem[] = [];
    for (let i = 0; i < oldItems.length; i++) {
      const it: DigestItem = oldItems[i];
      if (!Redo.itemHit(rows, it, spans)) {
        keptItems.push(it);
        continue;
      }
      if (prot.has(`${day}|${it.content}`)) {
        keptItems.push(it);
      } else {
        purge.push(it.content);
      }
    }
    const seen: Set<string> = new Set<string>();
    for (let i = 0; i < keptItems.length; i++) {
      seen.add(`${keptItems[i].category}|${keptItems[i].content}`);
    }
    let added: number = 0;
    for (let i = 0; i < newItems.length; i++) {
      const k: string = `${newItems[i].category}|${newItems[i].content}`;
      if (seen.has(k)) {
        continue;
      }
      seen.add(k);
      keptItems.push(newItems[i]);
      added++;
    }
    const events: DigestEvent[] = kept.concat(fresh);
    events.sort((a: DigestEvent, b: DigestEvent): number => {
      const sa: number = a.startMs !== undefined ? a.startMs as number : 0;
      const sb: number = b.startMs !== undefined ? b.startMs as number : 0;
      if (sa !== sb) {
        return sa - sb;
      }
      return a.from - b.from;
    });
    const out: DigestFile = {
      events: events,
      items: keptItems,
      promptVer: dg !== undefined && dg.promptVer !== undefined ? dg.promptVer : undefined,
    };
    Redo.writeDigest(ctx, day, out);
    // 快照里记下被清掉的条目状态，撤销时逐条还回去
    if (purge.length > 0) {
      const back: RedoStateBack[] = Redo.captureState(ctx, day, purge);
      if (back.length > 0) {
        snap.before.stateBack = back;
      }
      MemoryStore.purgeItems(ctx, day, purge);
    }
    snap.before.events = oldEvents;
    log('redo_commit_items', `${purge.length}purge/${added}add/${keptItems.length}left`);
    return { events: fresh.length, items: added, stars: keepStar.length };
  }

  /** 条目出处行是否落在区间里；老数据没有 rowId，按「不删」处理（删不准不如不删）。 */
  private static itemHit(rows: TranscriptRow[], it: DigestItem, spans: RedoSpan[]): boolean {
    const id: string = it.rowId !== undefined ? it.rowId : '';
    if (id === '') {
      return false;
    }
    for (let i = 0; i < rows.length; i++) {
      if (rows[i].id === id) {
        return Redo.rowHit(rows[i], spans);
      }
    }
    return false;
  }

  /** 用户处理过的条目标记集合（id = day|content），这些重做不覆盖。 */
  private static protectedIds(ctx: common.Context): Set<string> {
    const st: TodoState = MemoryStore.loadState(ctx);
    const out: Set<string> = new Set<string>();
    for (let i = 0; i < st.done.length; i++) {
      out.add(st.done[i]);
    }
    for (let i = 0; i < st.hidden.length; i++) {
      out.add(st.hidden[i]);
    }
    for (let i = 0; i < st.accepted.length; i++) {
      out.add(st.accepted[i]);
    }
    for (let i = 0; i < st.ignored.length; i++) {
      out.add(st.ignored[i]);
    }
    for (let i = 0; i < st.edited.length; i++) {
      out.add(st.edited[i]);
    }
    for (let i = 0; i < st.strong.length; i++) {
      out.add(st.strong[i]);
    }
    return out;
  }

  /** 记下这几条条目被清之前的状态，撤销时还原。 */
  private static captureState(ctx: common.Context, day: string, contents: string[]): RedoStateBack[] {
    const st: TodoState = MemoryStore.loadState(ctx);
    const out: RedoStateBack[] = [];
    for (let i = 0; i < contents.length; i++) {
      const id: string = `${day}|${contents[i]}`;
      const rec: RedoStateBack = {
        id: id,
        done: st.done.indexOf(id) >= 0,
        hidden: st.hidden.indexOf(id) >= 0,
        accepted: st.accepted.indexOf(id) >= 0,
        ignored: st.ignored.indexOf(id) >= 0,
        edited: st.edited.indexOf(id) >= 0,
        strong: st.strong.indexOf(id) >= 0,
        order: st.order.indexOf(id) >= 0,
        doneAt: st.doneAt[id] !== undefined ? st.doneAt[id] : '',
        doneHint: st.doneHints[id] !== undefined ? st.doneHints[id] : '',
      };
      if (rec.done || rec.hidden || rec.accepted || rec.ignored || rec.edited || rec.strong || rec.order) {
        out.push(rec);
      }
    }
    return out;
  }

  private static restoreState(ctx: common.Context, backs: RedoStateBack[]): void {
    const st: TodoState = MemoryStore.loadState(ctx);
    for (let i = 0; i < backs.length; i++) {
      const b: RedoStateBack = backs[i];
      if (b.done && st.done.indexOf(b.id) < 0) {
        st.done.push(b.id);
      }
      if (b.hidden && st.hidden.indexOf(b.id) < 0) {
        st.hidden.push(b.id);
      }
      if (b.accepted && st.accepted.indexOf(b.id) < 0) {
        st.accepted.push(b.id);
      }
      if (b.ignored && st.ignored.indexOf(b.id) < 0) {
        st.ignored.push(b.id);
      }
      if (b.edited && st.edited.indexOf(b.id) < 0) {
        st.edited.push(b.id);
      }
      if (b.strong && st.strong.indexOf(b.id) < 0) {
        st.strong.push(b.id);
      }
      if (b.order && st.order.indexOf(b.id) < 0) {
        st.order.push(b.id);
      }
      if (b.doneAt !== '') {
        st.doneAt[b.id] = b.doneAt;
      }
      if (b.doneHint !== '') {
        st.doneHints[b.id] = b.doneHint;
      }
    }
    MemoryStore.saveState(ctx, st);
  }

  /** 还能撤销的最近一次重做；超过一天就清掉（原版卡 219）。 */
  static undoInfo(ctx: common.Context): RedoUndoInfo | undefined {
    const snap: SnapFile | undefined = Redo.readSnap(ctx);
    if (snap === undefined) {
      return undefined;
    }
    if (Date.now() - snap.at > REDO_MAX_AGE_MS) {
      Redo.dropSnap(ctx);
      return undefined;
    }
    return { day: snap.day, at: snap.at, scope: snap.scope, title: snap.title,
      events: snap.after.events !== undefined ? snap.after.events.length : 0 };
  }

  /** 撤销到重做前（只保留最近一次；重做后又有改动就拒绝，别把人后来的手改一起吞掉）。 */
  static undo(ctx: common.Context): RedoOutcome {
    const snap: SnapFile | undefined = Redo.readSnap(ctx);
    if (snap === undefined) {
      return fail('没有可撤销的重做');
    }
    if (Date.now() - snap.at > REDO_MAX_AGE_MS) {
      Redo.dropSnap(ctx);
      return fail('只能撤销一天内最近一次重做');
    }
    const cur: DigestFile | undefined = Redo.readDigest(ctx, snap.day);
    const curEvents: DigestEvent[] = cur !== undefined && cur.events !== undefined ? cur.events : [];
    if (!Redo.sameEvents(curEvents, snap.after.events)) {
      log('redo_undo_reject', `${snap.day}:changed`);
      // 这一天已经被改过，快照永久作废：不删的话卡片会一直挂着，点一次拒一次
      Redo.dropSnap(ctx);
      return fail('这一天在重做后又有变化，无法安全撤销');
    }
    let parts: number = 0;
    const backRows: TranscriptRow[] = snap.before.rows !== undefined ? snap.before.rows : [];
    if (backRows.length > 0) {
      const groups: RedoPart[] = Redo.partsOf(backRows);
      for (let i = 0; i < groups.length; i++) {
        const nowRows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, snap.day);
        const del: string[] = [];
        for (let k = 0; k < nowRows.length; k++) {
          if (Redo.baseOf(nowRows[k].id) === groups[i].base) {
            del.push(nowRows[k].id);
          }
        }
        if (del.length === 0) {
          continue;
        }
        SegmentStore.spliceRows(ctx, snap.day, del, groups[i].rows);
        parts++;
      }
    }
    const restored: DigestFile = {
      events: snap.before.events,
      items: snap.before.items,
      promptVer: cur !== undefined && cur.promptVer !== undefined ? cur.promptVer : undefined,
    };
    Redo.writeDigest(ctx, snap.day, restored);
    // 条目回来：先并回当天清单，再还状态
    MemoryStore.mergeItems(ctx, snap.day, snap.before.items);
    const backs: RedoStateBack[] = snap.before.stateBack !== undefined ? snap.before.stateBack : [];
    if (backs.length > 0) {
      Redo.restoreState(ctx, backs);
    }
    Redo.dropSnap(ctx);
    log('redo_undo', `${snap.day}:${parts}p/${snap.before.events.length}e`);
    return { ok: true, events: snap.before.events.length, lines: 0, parts: parts,
      items: snap.before.items.length, expired: 0, error: '' };
  }

  static dropUndo(ctx: common.Context): void {
    Redo.dropSnap(ctx);
  }

  private static sameEvents(a: DigestEvent[], b: DigestEvent[]): boolean {
    if (a.length !== b.length) {
      return false;
    }
    for (let i = 0; i < a.length; i++) {
      if (a[i].from !== b[i].from || a[i].to !== b[i].to || a[i].title !== b[i].title) {
        return false;
      }
    }
    return true;
  }

  private static snapPath(ctx: common.Context): string {
    return `${ctx.filesDir}/redo_snapshot.json`;
  }

  private static readSnap(ctx: common.Context): SnapFile | undefined {
    const path: string = Redo.snapPath(ctx);
    if (!fileIo.accessSync(path)) {
      return undefined;
    }
    try {
      const rd: SnapFile = JSON.parse(readText(path)) as SnapFile;
      if (rd === null || rd === undefined || rd.day === undefined) {
        return undefined;
      }
      return rd;
    } catch (e) {
      log('redo_snap_read_error', `${e}`);
      return undefined;
    }
  }

  private static writeSnap(ctx: common.Context, snap: SnapFile): void {
    try {
      writeText(Redo.snapPath(ctx), JSON.stringify(snap));
    } catch (e) {
      log('redo_snap_write_error', `${e}`);
    }
  }

  private static dropSnap(ctx: common.Context): void {
    try {
      const path: string = Redo.snapPath(ctx);
      if (fileIo.accessSync(path)) {
        fileIo.unlinkSync(path);
      }
    } catch (e) {
      log('redo_snap_drop_error', `${e}`);
    }
  }

  private static readDigest(ctx: common.Context, day: string): DigestFile | undefined {
    const path: string = `${ctx.filesDir}/digest/${day}.json`;
    if (!fileIo.accessSync(path)) {
      return undefined;
    }
    try {
      return JSON.parse(readText(path)) as DigestFile;
    } catch (e) {
      log('redo_digest_read_error', `${day}:${e}`);
      return undefined;
    }
  }

  private static writeDigest(ctx: common.Context, day: string, dg: DigestFile): void {
    const dir: string = `${ctx.filesDir}/digest`;
    if (!fileIo.accessSync(dir)) {
      fileIo.mkdirSync(dir, true);
    }
    try {
      writeText(`${dir}/${day}.json`, JSON.stringify(dg));
    } catch (e) {
      log('redo_digest_write_error', `${day}:${e}`);
    }
  }
}
