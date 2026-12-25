/**
 * P5 按天自动清理「原声」：只删音频段，文字一个字都不动。
 *
 * 原版口径（reference/.../transcribe/OriginalAudioContract.kt）：
 *   - 保留时长 1 / 3 / 7 / 30 天，默认 3 天，也可 1–365 自定义；
 *   - 改短之前先 preview“会删多少段、多少体积”，确认后才生效；
 *   - 标了重点的事的原声一直保留；还在等转写/声纹的段一律不删；
 *   - 原话文字不动，删的只是能再听的那份音频。
 *
 * 鸿蒙版这轮只做“段级原声”（files/segments/<day>/*.wav）。sessions 里的整段录音
 * 是会话语义的回放源，不在这条策略里，仍然只在“存储占用”页手动清。
 *
 * 三条安全闸（删之前必须全过，任一不过就跳过那一天）：
 *   1. 不是今天（今天还在录）；
 *   2. transcripts/<day>.jsonl 存在（文字已经落盘，删了不会丢内容）；
 *   3. 没有等转写的段（asr_pending.json 里没有这一天的）。
 *
 * 第四道闸是段级的（不整跳到天）：标了重点（core/Stars）事件覆盖到的那几段
 * 永远不删，和原版 originalKeepStarred 默认开一致；关掉开关才一起清。
 *
 * 到点执行复用 core/Sched（每天一次），不另起一套定时。
 */
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { SegmentStore, PendingJob, TranscriptRow } from './SegmentStore';
import { Stars, StarRec, StarSpan } from './Stars';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';
const DAY_MS: number = 86400000;

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

/** 常用档位，和原版 RETENTION_DAY_OPTIONS 一致；0 表示关闭自动清理。 */
export const RETAIN_OPTIONS: number[] = [0, 1, 3, 7, 30];
export const RETAIN_MAX: number = 365;

export interface RetainPolicy {
  /** 保留天数：0 关；1..365 生效。 */
  days: number;
  /** 上次自动清理的时间，用来保证一天只跑一次。 */
  lastMs: number;
  /** 标了重点的原声一直留着，对齐原版 originalKeepStarred（默认开）。 */
  keepStarred: boolean;
  /** 上次清理的结果摘要（机器口径，进 sched.json 与日志）。 */
  lastNote: string;
  /** 同样一件事的人话版本，只给页面展示用。 */
  lastText: string;
  /** lastText 对应的时间点，用来显示“今天/昨天 11:19”。 */
  lastAt: number;
}

export interface TrimDay {
  day: string;
  segs: number;
  bytes: number;
}

export interface TrimPlan {
  days: TrimDay[];
  segs: number;
  bytes: number;
  /** 被“标了重点”保下来的段数与字节，用于“保留了 N 段重点原声”。 */
  starSegs: number;
  starBytes: number;
  /** 到期的天里被拦下来的原因计数，例如 "待转写 2 天、没有文字 1 天"。 */
  kept: string;
}

/** 单天判定结果：ok=可删；due=已经过了保留期（没到期的拦截不算“被拦”）。 */
interface Verdict {
  ok: boolean;
  due: boolean;
  why: string;
}

export class Retention {
  private static path(ctx: common.Context): string {
    return `${ctx.filesDir}/retention.json`;
  }

  static load(ctx: common.Context): RetainPolicy {
    try {
      if (fileIo.accessSync(Retention.path(ctx))) {
        const p: RetainPolicy = JSON.parse(fileIo.readTextSync(Retention.path(ctx))) as RetainPolicy;
        if (p === null || p === undefined) {
          return { days: 0, lastMs: 0, keepStarred: true, lastNote: '', lastText: '', lastAt: 0 };
        }
        if (p.days === undefined || p.days < 0) {
          p.days = 0;
        }
        if (p.lastMs === undefined) {
          p.lastMs = 0;
        }
        if (p.keepStarred === undefined) {
          p.keepStarred = true;
        }
        if (p.lastNote === undefined) {
          p.lastNote = '';
        }
        if (p.lastText === undefined) {
          p.lastText = '';
        }
        if (p.lastAt === undefined) {
          p.lastAt = 0;
        }
        return p;
      }
    } catch (e) {
      log('retention_load_error', `${e}`);
    }
    return { days: 0, lastMs: 0, keepStarred: true, lastNote: '', lastText: '', lastAt: 0 };
  }

  private static save(ctx: common.Context, p: RetainPolicy): void {
    try {
      const f: fileIo.File = fileIo.openSync(Retention.path(ctx),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(p));
      fileIo.closeSync(f);
    } catch (e) {
      log('retention_save_error', `${e}`);
    }
  }

  /** 改保留时长。只写策略，不在这里删东西——删要用户看过预估再确认。 */
  static setDays(ctx: common.Context, days: number): void {
    const d: number = days < 0 ? 0 : (days > RETAIN_MAX ? RETAIN_MAX : Math.floor(days));
    const p: RetainPolicy = Retention.load(ctx);
    p.days = d;
    // 改小之后要能立刻生效，不被“今天已清理过”挡住。
    p.lastMs = 0;
    Retention.save(ctx, p);
    log('retention_set', d);
  }

  static label(days: number): string {
    return days <= 0 ? '关' : `${days} 天`;
  }

  /** 关掉“重点原声一直留着”之后，重点段也会按天清；对齐原版 setKeepStarred。 */
  static setKeepStarred(ctx: common.Context, keep: boolean): void {
    const p: RetainPolicy = Retention.load(ctx);
    p.keepStarred = keep;
    // 关掉之后要能立刻把重点原声也纳入清理，不被“今天已清理过”挡住。
    p.lastMs = 0;
    Retention.save(ctx, p);
    log('retention_keep_starred', keep ? 1 : 0);
  }

  /** 段文件名 <HH-mm-ss-SSS>_<epochMs>_<idx>.wav 里的开始毫秒。 */
  private static startOf(name: string): number {
    const parts: string[] = name.split('_');
    if (parts.length < 2) {
      return 0;
    }
    const v: number = Number(parts[1]);
    return v === v ? v : 0;
  }

  /** 本机段是 16k 单声道 16bit WAV（44 字节头）：数据字节 / 32 = 毫秒。 */
  private static durOf(size: number): number {
    const data: number = size > 44 ? size - 44 : 0;
    const ms: number = Math.round(data / 32);
    return ms > 0 ? ms : 1;
  }

  /** 某天的重点保护区间。hasStar=true 却映射不出来时要保守跳过整天，不能当没重点删掉。 */
  private static starSpans(ctx: common.Context, day: string, recs: StarRec[]): StarSpan[] {
    if (Stars.listOf(recs, day).length === 0) {
      return [];
    }
    let rows: TranscriptRow[] = [];
    try {
      rows = SegmentStore.loadTranscripts(ctx, day);
    } catch (e) {
      log('retention_star_rows_error', `${day}`);
      return [];
    }
    return Stars.spansOf(day, recs, rows);
  }

  /** 这一天该不该删。没到期与“到期但被拦”必须分开：前者不算异常，后者要写进 kept。 */
  private static blocker(ctx: common.Context, day: string, days: number, now: number,
    pendingDays: Map<string, boolean>): Verdict {
    if (day === SegmentStore.dayOf(now)) {
      return { ok: false, due: false, why: '今天' };
    }
    const parts: string[] = day.split('-');
    if (parts.length !== 3) {
      return { ok: false, due: false, why: '日期无法识别' };
    }
    const endOfDay: number = new Date(Number(parts[0]), Number(parts[1]) - 1, Number(parts[2]),
      23, 59, 59, 999).getTime();
    if (now - endOfDay < days * DAY_MS) {
      return { ok: false, due: false, why: '' };
    }
    // 文字还没落盘就删音频，等于把这一天变成不可恢复。
    if (!fileIo.accessSync(`${ctx.filesDir}/transcripts/${day}.jsonl`)) {
      return { ok: false, due: true, why: '没有文字' };
    }
    if (pendingDays.get(day) === true) {
      return { ok: false, due: true, why: '待转写' };
    }
    return { ok: true, due: true, why: '' };
  }

  /**
   * 只算不删：把“如果按 days 天保留，会删掉哪些天、多少段、多少 MB”算出来。
   * 改短保留时长之前必须先跑这个给用户看。
   */
  static plan(ctx: common.Context, days: number, now: number = Date.now(),
    keepStarred: boolean = true): TrimPlan {
    const out: TrimPlan = { days: [], segs: 0, bytes: 0, starSegs: 0, starBytes: 0, kept: '' };
    if (days <= 0) {
      return out;
    }
    const pendingDays: Map<string, boolean> = new Map<string, boolean>();
    const jobs: PendingJob[] = SegmentStore.loadPending(ctx);
    for (let i = 0; i < jobs.length; i++) {
      pendingDays.set(jobs[i].day, true);
    }
    const starRecs: StarRec[] = keepStarred ? Stars.load(ctx) : [];
    const root: string = `${ctx.filesDir}/segments`;
    let names: string[] = [];
    try {
      if (!fileIo.accessSync(root)) {
        return out;
      }
      names = fileIo.listFileSync(root);
    } catch (e) {
      log('retention_list_error', `${e}`);
      return out;
    }
    const counts: Map<string, number> = new Map<string, number>();
    for (let i = 0; i < names.length; i++) {
      const day: string = names[i];
      const dir: string = `${root}/${day}`;
      const v: Verdict = Retention.blocker(ctx, day, days, now, pendingDays);
      if (!v.ok) {
        if (v.due && v.why !== '') {
          counts.set(v.why, (counts.get(v.why) ?? 0) + 1);
        }
        continue;
      }
      const spans: StarSpan[] = Retention.starSpans(ctx, day, starRecs);
      if (keepStarred && Stars.listOf(starRecs, day).length > 0 && spans.length === 0) {
        // 有重点但换算不出时间（原文缺失）：整天不动，重点原声不能冒这个险。
        counts.set('重点', (counts.get('重点') ?? 0) + 1);
        continue;
      }
      let segs: number = 0;
      let bytes: number = 0;
      let files: string[] = [];
      try {
        files = fileIo.listFileSync(dir);
      } catch (e) {
        continue;
      }
      for (let j = 0; j < files.length; j++) {
        if (!files[j].endsWith('.wav')) {
          continue;
        }
        const p: string = `${dir}/${files[j]}`;
        try {
          const size: number = fileIo.statSync(p).size;
          const start: number = Retention.startOf(files[j]);
          if (Stars.covers(spans, start, start + Retention.durOf(size))) {
            out.starSegs++;
            out.starBytes += size;
            continue;
          }
          bytes += size;
          segs++;
        } catch (e) {
        }
      }
      if (segs === 0) {
        continue;
      }
      out.days.push({ day: day, segs: segs, bytes: bytes });
      out.segs += segs;
      out.bytes += bytes;
    }
    const bits: string[] = [];
    counts.forEach((n: number, why: string) => {
      bits.push(`${why} ${n} 天`);
    });
    out.kept = bits.join('、');
    return out;
  }

  /**
   * 真删：只删计划里的 .wav，文字、目录、别的文件都不碰。返回实际释放字节。
   * 删之前按当前 stars.json 再算一遍重点区间：plan 到 trim 之间标了新重点，
   * 那一段也照样留下（宁可这次少删，绝不误删重点原声）。
   */
  static trim(ctx: common.Context, plan: TrimPlan, keepStarred: boolean = true): number {
    let freed: number = 0;
    let segs: number = 0;
    let guarded: number = 0;
    const starRecs: StarRec[] = keepStarred ? Stars.load(ctx) : [];
    for (let i = 0; i < plan.days.length; i++) {
      const d: TrimDay = plan.days[i];
      const dir: string = `${ctx.filesDir}/segments/${d.day}`;
      const spans: StarSpan[] = Retention.starSpans(ctx, d.day, starRecs);
      if (keepStarred && Stars.listOf(starRecs, d.day).length > 0 && spans.length === 0) {
        // 有重点却算不出区间：这天整体不动，等原文/重点能对上再说。
        log('retention_trim_star_guard', d.day);
        continue;
      }
      let files: string[] = [];
      try {
        files = fileIo.listFileSync(dir);
      } catch (e) {
        continue;
      }
      for (let j = 0; j < files.length; j++) {
        if (!files[j].endsWith('.wav')) {
          continue;
        }
        const p: string = `${dir}/${files[j]}`;
        try {
          const size: number = fileIo.statSync(p).size;
          const start: number = Retention.startOf(files[j]);
          if (Stars.covers(spans, start, start + Retention.durOf(size))) {
            guarded++;
            continue;
          }
          fileIo.unlinkSync(p);
          freed += size;
          segs++;
        } catch (e) {
          const err = e as BusinessError;
          log('retention_unlink_error', `${d.day}:${err.code}`);
        }
      }
      log('retention_trim_day', `${d.day}:${d.segs}:${d.bytes}`);
    }
    if (guarded > 0) {
      log('retention_trim_star', guarded);
    }
    log('retention_trim', `${segs}:${freed}`);
    return freed;
  }

  /** 机器口径：进日志和 sched.json，一行看完这一轮干了什么。 */
  static noteOf(days: number, plan: TrimPlan, freed: number): string {
    let note: string = `retain=${days}d:${plan.days.length}天/${plan.segs}段`;
    if (freed > 0) {
      note += `:${Math.round(freed / 1048576)}MB`;
    }
    if (plan.starSegs > 0) {
      note += `:star${plan.starSegs}`;
    }
    if (plan.kept !== '') {
      note += `:keep(${plan.kept})`;
    }
    return note;
  }

  /** 人话口径：只在“数据与存储”里给用户看。 */
  static textOf(plan: TrimPlan, freed: number): string {
    let s: string = '';
    if (plan.days.length === 0) {
      s = plan.starSegs > 0 ? '到期的只剩重点原声，这次一段没删' : '没有东西到期，这次没删';
    } else {
      s = `删掉 ${plan.days.length} 天原声 · ${plan.segs} 段 · ${Retention.human(freed)}`;
    }
    if (plan.starSegs > 0) {
      s += `（重点原声留了 ${plan.starSegs} 段 · ${Retention.human(plan.starBytes)}）`;
    }
    if (plan.kept !== '') {
      s += `（保留：${plan.kept}）`;
    }
    return s;
  }

  /** 时间点显示：今天 11:19 / 昨天 09:02 / 12-12 08:30。 */
  static whenOf(ms: number, now: number = Date.now()): string {
    if (ms <= 0) {
      return '';
    }
    const d: Date = new Date(ms);
    if (SegmentStore.dayOf(ms) === SegmentStore.dayOf(now)) {
      return `今天 ${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
    }
    if (SegmentStore.dayOf(ms) === SegmentStore.dayOf(now - DAY_MS)) {
      return `昨天 ${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
    }
    return `${d.getMonth() + 1}-${d.getDate()} ${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
  }

  /**
   * Sched 每天调一次：按当前策略算一遍、删一遍、记一笔。
   * 返回非空字符串表示这一轮做了什么（会进日志与 sched.json）。关着就直接返回空。
   */
  static sweep(ctx: common.Context, now: number = Date.now()): string {
    const p: RetainPolicy = Retention.load(ctx);
    if (p.days <= 0) {
      return '';
    }
    if (now - p.lastMs < DAY_MS) {
      return '';
    }
    const plan: TrimPlan = Retention.plan(ctx, p.days, now, p.keepStarred);
    const freed: number = plan.days.length > 0 ? Retention.trim(ctx, plan, p.keepStarred) : 0;
    p.lastMs = now;
    p.lastNote = Retention.noteOf(p.days, plan, freed);
    p.lastText = Retention.textOf(plan, freed);
    p.lastAt = now;
    Retention.save(ctx, p);
    return p.lastNote;
  }

  /** 用户手动点“现在就清理”：不受一天一次限制。 */
  static sweepNow(ctx: common.Context, now: number = Date.now()): string {
    const p: RetainPolicy = Retention.load(ctx);
    if (p.days <= 0) {
      return '自动清理已关闭';
    }
    const plan: TrimPlan = Retention.plan(ctx, p.days, now, p.keepStarred);
    const freed: number = plan.days.length > 0 ? Retention.trim(ctx, plan, p.keepStarred) : 0;
    p.lastMs = now;
    p.lastNote = Retention.noteOf(p.days, plan, freed);
    p.lastText = Retention.textOf(plan, freed);
    p.lastAt = now;
    Retention.save(ctx, p);
    return p.lastNote;
  }

  static human(bytes: number): string {
    if (bytes < 1024) {
      return `${bytes} B`;
    }
    if (bytes < 1024 * 1024) {
      return `${(bytes / 1024).toFixed(1)} KB`;
    }
    if (bytes < 1024 * 1024 * 1024) {
      return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
    }
    return `${(bytes / 1024 / 1024 / 1024).toFixed(2)} GB`;
  }
}
