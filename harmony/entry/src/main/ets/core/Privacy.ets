/**
 * 隐私删除（对齐原版「这段别记」/ PrivacyContract）：
 * 按时间范围、最近 N 分钟、或一件事，把录音段、原话、由它们整理出的事件和条目一起彻底删掉。
 *
 * 原版口径（PrivacyRules / RoomPrivacyActions）：
 *  - 时间段内（起点落在 [from, until]，两端都含）：录音段、原话、整件落在区间里的事件、依据被删原话的条目一起删；
 *  - 跨区间的事件保留，只删属于区间的原话，剩下的事件按新行号重新编号（鸿蒙版事件 from/to 是当天行号）；
 *  - 手动标记（marks）按时间删；标重点命中整件删，剩下的跟着重新编号；
 *  - 已确认寻物记录、每日回顾、问问历史保留；
 *  - 夜间记录（睡眠、鼾声、咳嗽）不随时间线删除（原版只有「全部清除」才清夜里，鸿蒙没有全部清除入口）；
 *  - 正在转写、还没落成原话的那一段，起点在区间里也一并丢掉（wav + 待识别表），并留墓碑挡住慢半拍写回；
 *  - 已推到坚果云 / 邮箱的旧文档、旧备份在远端，涛声不删远端文件，要用户自己去删（原版卡 214 同口径）；
 *    本地备份是整包重打的，下一次备份自然不再包含被删内容。
 */
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { DigestEvent, DigestItem } from './Digest';
import { MemoryStore } from './MemoryStore';
import { SegmentStore, TranscriptRow, PendingJob } from './SegmentStore';
import { Stars, StarRec } from './Stars';
import { Marks, MarkRec } from './Marks';
import { StarWatch } from './StarWatch';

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

/** 预览：这一段里会删掉多少（原版 ForgetPreview 的段数 + 时长，鸿蒙另给事件/条目数方便确认）。 */
export interface PrivacyPreview {
  lines: number;
  audioMs: number;
  events: number;
  items: number;
}

/** 删除结果（同构原版 ForgetResult）：parts=删掉的录音段文件数，lines=原话条数，events=整件删掉的事件，items=删掉的条目，marks/stars=删掉的手动标记与重点。 */
export interface PrivacyResult {
  parts: number;
  lines: number;
  events: number;
  items: number;
  marks: number;
  stars: number;
}

interface DigestFile {
  events?: DigestEvent[];
  items?: DigestItem[];
  promptVer?: Object;
}

function emptyResult(): PrivacyResult {
  return { parts: 0, lines: 0, events: 0, items: 0, marks: 0, stars: 0 };
}

function emptyPreview(): PrivacyPreview {
  return { lines: 0, audioMs: 0, events: 0, items: 0 };
}

export class Privacy {
  /** 原版 PrivacyRules.recentStart：最近 N 分钟从哪一刻算起。 */
  static recentStart(minutes: number, until: number): number {
    return until - minutes * 60000;
  }

  /** 原版 PrivacyDao.recent 的命中口径：行起点落在 [from, until]（两端都含）。 */
  static hit(row: TranscriptRow, from: number, until: number): boolean {
    return row.startMs >= from && row.startMs <= until;
  }

  /** 预览：这段区间里会被删掉多少条原话、多长时间、几件事、几条提取。 */
  static previewRange(ctx: common.Context, from: number, until: number): PrivacyPreview {
    let a: number = from;
    let b: number = until;
    if (a > b) {
      const t: number = a;
      a = b;
      b = t;
    }
    const out: PrivacyPreview = emptyPreview();
    const days: string[] = MemoryStore.allDays(ctx);
    for (let d = 0; d < days.length; d++) {
      const day: string = days[d];
      const rows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, day);
      if (rows.length === 0) {
        continue;
      }
      const del: boolean[] = [];
      const delIds: string[] = [];
      let any: boolean = false;
      for (let i = 0; i < rows.length; i++) {
        const h: boolean = Privacy.hit(rows[i], a, b);
        del.push(h);
        if (h) {
          any = true;
          out.lines++;
          out.audioMs += rows[i].durMs > 0 ? rows[i].durMs : 0;
          delIds.push(rows[i].id);
        }
      }
      if (!any) {
        continue;
      }
      const dg: DigestFile | undefined = Privacy.readDigest(ctx, day);
      if (dg === undefined) {
        continue;
      }
      const evs: DigestEvent[] = dg.events !== undefined ? dg.events : [];
      for (let i = 0; i < evs.length; i++) {
        const e: DigestEvent = evs[i];
        if (!(e.from > 0 && e.to >= e.from)) {
          continue;
        }
        const ea: number = e.from - 1;
        const eb: number = Math.min(e.to - 1, rows.length - 1);
        let surv: number = 0;
        for (let k = ea; k <= eb; k++) {
          if (!del[k]) {
            surv++;
          }
        }
        if (surv === 0) {
          out.events++;
        }
      }
      const its: DigestItem[] = dg.items !== undefined ? dg.items : [];
      for (let i = 0; i < its.length; i++) {
        const rid: string = its[i].rowId !== undefined ? its[i].rowId as string : '';
        if (rid !== '' && delIds.indexOf(rid) >= 0) {
          out.items++;
        }
      }
    }
    return out;
  }

  /** 按时间范围彻底删（两端都含）。返回删了什么，方便界面报数。 */
  static deleteRange(ctx: common.Context, from: number, until: number): PrivacyResult {
    let a: number = from;
    let b: number = until;
    if (a > b) {
      const t: number = a;
      a = b;
      b = t;
    }
    const total: PrivacyResult = emptyResult();
    const days: string[] = MemoryStore.allDays(ctx);
    for (let d = 0; d < days.length; d++) {
      const day: string = days[d];
      const rows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, day);
      if (rows.length === 0) {
        continue;
      }
      const del: boolean[] = [];
      let any: boolean = false;
      for (let i = 0; i < rows.length; i++) {
        const h: boolean = Privacy.hit(rows[i], a, b);
        del.push(h);
        if (h) {
          any = true;
        }
      }
      if (!any) {
        continue;
      }
      Privacy.addInto(total, Privacy.eraseRows(ctx, day, rows, del, -1, a, b));
    }
    total.parts += Privacy.dropPending(ctx, a, b);
    log('privacy_delete_range', `${a}~${b}:${total.parts}p/${total.lines}l/${total.events}e/${total.items}i/${total.marks}m/${total.stars}s`);
    return total;
  }

  /** 删最近 N 分钟：到「现在」为止。 */
  static deleteRecent(ctx: common.Context, minutes: number, now: number = Date.now()): PrivacyResult {
    let m: number = Math.round(minutes);
    if (m < 1) {
      m = 1;
    }
    return Privacy.deleteRange(ctx, Privacy.recentStart(m, now), now);
  }

  /** 删一件事（原版 forgetEvent）：这件事的原话、录音段、事件本身、依据原话的条目一起删。 */
  static forgetEvent(ctx: common.Context, day: string, eventIdx: number): PrivacyResult {
    const dg: DigestFile | undefined = Privacy.readDigest(ctx, day);
    const evs: DigestEvent[] = dg !== undefined && dg.events !== undefined ? dg.events : [];
    if (eventIdx < 0 || eventIdx >= evs.length) {
      log('privacy_forget_event_miss', `${day}:${eventIdx}/${evs.length}`);
      return emptyResult();
    }
    const e: DigestEvent = evs[eventIdx];
    const rows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, day);
    const del: boolean[] = [];
    if (e.from > 0 && e.to >= e.from) {
      const ra: number = e.from - 1;
      const rb: number = Math.min(e.to - 1, rows.length - 1);
      for (let i = 0; i < rows.length; i++) {
        del.push(i >= ra && i <= rb);
      }
    } else {
      for (let i = 0; i < rows.length; i++) {
        del.push(false);
      }
    }
    // 手动标记按这件事的时间段清（原版 forgetEvent 也把事件区间一起清掉）
    let markFrom: number = e.startMs !== undefined && e.startMs > 0 ? e.startMs as number : 0;
    let markUntil: number = e.endMs !== undefined && e.endMs > 0 ? e.endMs as number : 0;
    if (markFrom <= 0 || markUntil <= 0) {
      for (let i = 0; i < rows.length; i++) {
        if (!del[i]) {
          continue;
        }
        if (markFrom <= 0 || rows[i].startMs < markFrom) {
          markFrom = rows[i].startMs;
        }
        const end: number = rows[i].startMs + (rows[i].durMs > 0 ? rows[i].durMs : 0);
        if (end > markUntil) {
          markUntil = end;
        }
      }
    }
    const r: PrivacyResult = Privacy.eraseRows(ctx, day, rows, del, eventIdx, markFrom, markUntil);
    log('privacy_forget_event', `${day}:${eventIdx}:${r.parts}p/${r.lines}l/${r.events}e/${r.items}i/${r.marks}m/${r.stars}s`);
    return r;
  }

  /**
   * 真删一天：录音段文件、原话行、整理文件（整件命中删、跨区间重新编号）、归档条目、标记、重点。
   * dropEventIdx >= 0 时那件事强制整件删掉（forgetEvent）；del[i] 为 true 的第 i 行被删。
   */
  private static eraseRows(ctx: common.Context, day: string, rows: TranscriptRow[], del: boolean[],
    dropEventIdx: number, markFrom: number, markUntil: number): PrivacyResult {
    const out: PrivacyResult = emptyResult();
    const delIds: string[] = [];
    const delBase: string[] = [];
    for (let i = 0; i < rows.length; i++) {
      if (del[i]) {
        delIds.push(rows[i].id);
        delBase.push(Privacy.baseId(rows[i].id));
        out.lines++;
      }
    }
    // 1) 录音段文件：拆句带 # 后缀的行共用一个段 wav；只要还有没删的行用它，文件就不能删
    const keptPaths: Set<string> = new Set<string>();
    for (let i = 0; i < rows.length; i++) {
      if (del[i]) {
        continue;
      }
      const p: string = SegmentStore.findSegment(ctx, rows[i]);
      if (p !== '') {
        keptPaths.add(p);
      }
    }
    const delPaths: Set<string> = new Set<string>();
    for (let i = 0; i < rows.length; i++) {
      if (!del[i]) {
        continue;
      }
      const p: string = SegmentStore.findSegment(ctx, rows[i]);
      if (p !== '' && !keptPaths.has(p)) {
        delPaths.add(p);
      }
    }
    delPaths.forEach((p: string) => {
      try {
        if (fileIo.accessSync(p)) {
          fileIo.unlinkSync(p);
          out.parts++;
        }
      } catch (e) {
        log('privacy_unlink_error', `${p}:${e}`);
      }
    });
    // 2) 原话行：删行 + 墓碑（转写线程可能慢半拍才把同一段的结果写回来）
    if (delIds.length > 0) {
      SegmentStore.spliceRows(ctx, day, delIds, []);
      SegmentStore.markPrivacyDeleted(ctx, delBase);
    }
    // 3) 当天整理文件：事件整件命中删；跨区间的保留并按新行号重新编号；条目按 rowId 删
    const dg: DigestFile | undefined = Privacy.readDigest(ctx, day);
    if (dg !== undefined) {
      const evs: DigestEvent[] = dg.events !== undefined ? dg.events : [];
      const keptEvs: DigestEvent[] = [];
      for (let i = 0; i < evs.length; i++) {
        const e: DigestEvent = evs[i];
        if (i === dropEventIdx) {
          out.events++;
          continue;
        }
        if (!(e.from > 0 && e.to >= e.from)) {
          keptEvs.push(e);
          continue;
        }
        const ea: number = e.from - 1;
        const eb: number = Math.min(e.to - 1, rows.length - 1);
        if (eb < ea) {
          out.events++;
          continue;
        }
        let surv: number = 0;
        for (let k = ea; k <= eb; k++) {
          if (!del[k]) {
            surv++;
          }
        }
        if (surv === 0) {
          out.events++;
          continue;
        }
        e.from = Privacy.keptBefore(del, ea) + 1;
        e.to = Privacy.keptBefore(del, eb + 1);
        keptEvs.push(e);
      }
      const its: DigestItem[] = dg.items !== undefined ? dg.items : [];
      const keptIts: DigestItem[] = [];
      const purge: string[] = [];
      for (let i = 0; i < its.length; i++) {
        const rid: string = its[i].rowId !== undefined ? its[i].rowId as string : '';
        if (rid !== '' && delIds.indexOf(rid) >= 0) {
          out.items++;
          purge.push(its[i].content);
        } else {
          keptIts.push(its[i]);
        }
      }
      dg.events = keptEvs;
      dg.items = keptIts;
      Privacy.writeDigest(ctx, day, dg);
      if (purge.length > 0) {
        MemoryStore.purgeItems(ctx, day, purge);
      }
    }
    // 4) 重点（stars.json，按当天行号记账）：命中整件删，剩下的重新编号
    const allStars: StarRec[] = Stars.load(ctx);
    const nextStars: StarRec[] = [];
    let starChanged: boolean = false;
    for (let i = 0; i < allStars.length; i++) {
      const s: StarRec = allStars[i];
      if (s.day !== day) {
        nextStars.push(s);
        continue;
      }
      if (s.from > 0 && s.to >= s.from && s.to <= rows.length) {
        const sa: number = s.from - 1;
        const sb: number = s.to - 1;
        let surv: number = 0;
        for (let k = sa; k <= sb; k++) {
          if (!del[k]) {
            surv++;
          }
        }
        if (surv === 0) {
          out.stars++;
          starChanged = true;
          StarWatch.forget(ctx, day, s.from, s.to);
          continue;
        }
        const nf: number = Privacy.keptBefore(del, sa) + 1;
        const nt: number = Privacy.keptBefore(del, sb + 1);
        if (nf !== s.from || nt !== s.to) {
          StarWatch.forget(ctx, day, s.from, s.to);
          s.from = nf;
          s.to = nt;
          starChanged = true;
        }
        nextStars.push(s);
      } else {
        nextStars.push(s);
      }
    }
    if (starChanged) {
      Stars.saveAll(ctx, nextStars);
    }
    // 5) 手动标记：跟这段时间相交的一起删（原版 marks.deleteRange）
    if (markFrom > 0 && markUntil > 0 && markUntil >= markFrom) {
      const list: MarkRec[] = Marks.load(ctx);
      for (let i = 0; i < list.length; i++) {
        const m: MarkRec = list[i];
        if (Marks.overlaps(Marks.startOf(m), Marks.endOf(m), markFrom, markUntil)) {
          if (Marks.remove(ctx, m.id)) {
            out.marks++;
          }
        }
      }
    }
    return out;
  }

  /** 还没转写完、挂在 asr_pending 里的段：起点落在区间里就连 wav 一起丢掉，并留墓碑免得又冒出来。 */
  private static dropPending(ctx: common.Context, from: number, until: number): number {
    const jobs: PendingJob[] = SegmentStore.loadPending(ctx);
    if (jobs.length === 0) {
      return 0;
    }
    const kept: PendingJob[] = [];
    const tomb: string[] = [];
    let gone: number = 0;
    for (let i = 0; i < jobs.length; i++) {
      const j: PendingJob = jobs[i];
      if (j.startMs >= from && j.startMs <= until) {
        gone++;
        tomb.push(Privacy.baseId(j.id));
        try {
          if (fileIo.accessSync(j.path)) {
            fileIo.unlinkSync(j.path);
          }
        } catch (e) {
          log('privacy_pending_unlink_error', `${j.path}:${e}`);
        }
      } else {
        kept.push(j);
      }
    }
    if (gone > 0) {
      SegmentStore.markPrivacyDeleted(ctx, tomb);
      SegmentStore.savePending(ctx, kept);
    }
    return gone;
  }

  /** 旧行号 idx 之前还剩几行（行号重排用）。 */
  private static keptBefore(del: boolean[], idx: number): number {
    let n: number = 0;
    const end: number = idx < del.length ? idx : del.length;
    for (let k = 0; k < end; k++) {
      if (!del[k]) {
        n++;
      }
    }
    return n;
  }

  private static baseId(id: string): string {
    const h: number = id.indexOf('#');
    return h >= 0 ? id.substring(0, h) : id;
  }

  private static addInto(total: PrivacyResult, one: PrivacyResult): void {
    total.parts += one.parts;
    total.lines += one.lines;
    total.events += one.events;
    total.items += one.items;
    total.marks += one.marks;
    total.stars += one.stars;
  }

  private static readDigest(ctx: common.Context, day: string): DigestFile | undefined {
    const path: string = `${ctx.filesDir}/digest/${day}.json`;
    if (!fileIo.accessSync(path)) {
      return undefined;
    }
    try {
      return JSON.parse(readText(path)) as DigestFile;
    } catch (e) {
      log('privacy_digest_read_error', `${day}:${e}`);
      return undefined;
    }
  }

  private static writeDigest(ctx: common.Context, day: string, dg: DigestFile): void {
    const path: string = `${ctx.filesDir}/digest/${day}.json`;
    try {
      writeText(path, JSON.stringify(dg));
    } catch (e) {
      log('privacy_digest_write_error', `${day}:${e}`);
    }
  }
}
