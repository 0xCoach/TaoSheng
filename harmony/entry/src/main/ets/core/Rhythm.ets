/**
 * D2 今日节奏：对齐原版 RhythmViews/RoomRhythmStats 的口径。
 * - 每小时说话秒数、外放媒体秒数（按 A 层逐句归属：机器声算外放，屋里人说话算说话）
 * - 当天事件数、提到的人（不含“我”）、灵感、待办、会议
 * - 与最近 7 个有记录的日子取中位数对比（原版就是 median，不是平均）
 * 只用已落盘的转写和整理结果，不额外采集。
 */
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { TranscriptRow } from './SegmentStore';
import { MediaGuard, MediaRange } from './MediaGuard';
import { Attribution, AttrDay } from './Attribution';
import { DigestEvent, DigestItem } from './Digest';
import { MemoryStore } from './MemoryStore';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

export interface DayRhythm {
  day: string;
  speechSec: number[];
  mediaSec: number[];
  speechMinutes: number;
  rows: number;
  events: number;
  people: number;
  ideas: number;
  todos: number;
  meetings: number;
  peakHour: number;
}

export interface RhythmBaseline {
  days: number;
  speechMinutes: number;
  events: number;
}

/** 7 天基线的落盘缓存：sig 覆盖前 7 天原文与整理结果的文件签名，变了就重算。 */
interface RhythmBaseDiskRec {
  sig: string;
  days: number;
  speechMinutes: number;
  events: number;
}

interface DayRhythmCacheRec {
  sig: string;
  value: DayRhythm;
}

function zero24(): number[] {
  const a: number[] = [];
  for (let i = 0; i < 24; i++) {
    a.push(0);
  }
  return a;
}

function hourOf(ms: number): number {
  const h: number = new Date(ms).getHours();
  return h < 0 || h > 23 ? 0 : h;
}

function median(v: number[]): number {
  if (v.length === 0) {
    return 0;
  }
  const s: number[] = v.slice().sort((a: number, b: number) => a - b);
  const mid: number = Math.floor(s.length / 2);
  if (s.length % 2 === 1) {
    return s[mid];
  }
  return Math.round((s[mid - 1] + s[mid]) / 2);
}

/** 日界线跟转写落盘用的自然日一致：这一天 00:00 起，到下一天 00:00。 */
function isDayRow(ms: number, day: string): boolean {
  const d: Date = new Date(ms);
  const y: number = d.getFullYear();
  const mo: number = d.getMonth() + 1;
  const da: number = d.getDate();
  const s: string = `${y}-${mo < 10 ? '0' : ''}${mo}-${da < 10 ? '0' : ''}${da}`;
  return s === day;
}

export class Rhythm {
  private static baseCache: Map<string, RhythmBaseline | undefined> =
    new Map<string, RhythmBaseline | undefined>();
  // #232 性能：首次算 7 天基线要逐日读原文 + 逐行归属，实测 1.8 秒。
  // 结果按「day + 前 7 天文件签名」落盘，重启后也不用再卡一次；数据变了签名变自动重算。
  private static baseDisk: Record<string, RhythmBaseDiskRec> | undefined = undefined;
  // #286 性能：切回看过的日期时 Rhythm.ofDay 的 Attribution/MediaGuard 全量扫描结果完全可复用。
  // 按 day + 当天输入内容签名缓存（原文/整理/条目任一变化签名即变），切日直接命中，不再重扫。
  private static dayCache: Map<string, DayRhythmCacheRec> = new Map<string, DayRhythmCacheRec>();

  private static daySig(day: string, rows: TranscriptRow[], events: DigestEvent[],
    items: DigestItem[]): string {
    let h: number = 17;
    const mod: number = 1000000007;
    h = (h * 31 + rows.length) % mod;
    for (let i = 0; i < rows.length; i++) {
      const r: TranscriptRow = rows[i];
      h = (h * 31 + (r.startMs % mod)) % mod;
      h = (h * 31 + (r.durMs % mod)) % mod;
      const t: string = r.text === undefined ? '' : r.text;
      h = (h * 31 + t.length) % mod;
      for (let k = 0; k < t.length; k++) {
        h = (h * 31 + t.charCodeAt(k)) % mod;
      }
      h = (h * 31 + (r.spkName === '外放' ? 1 : (r.spkName !== '' ? 2 : 0))) % mod;
      if (r.peakDb !== undefined) {
        h = (h * 31 + Math.round(r.peakDb * 10)) % mod;
      }
    }
    h = (h * 31 + events.length) % mod;
    for (let i = 0; i < events.length; i++) {
      const e: DigestEvent = events[i];
      h = (h * 31 + e.from) % mod;
      h = (h * 31 + e.to) % mod;
      const sc: string = e.scene;
      for (let k = 0; k < sc.length; k++) {
        h = (h * 31 + sc.charCodeAt(k)) % mod;
      }
      h = (h * 31 + e.people.length) % mod;
      for (let p = 0; p < e.people.length; p++) {
        const nm: string = e.people[p];
        for (let k = 0; k < nm.length; k++) {
          h = (h * 31 + nm.charCodeAt(k)) % mod;
        }
      }
    }
    h = (h * 31 + items.length) % mod;
    for (let i = 0; i < items.length; i++) {
      const it: DigestItem = items[i];
      const parts: string[] = [it.category, it.kind, it.rowId === undefined ? '' : it.rowId];
      for (let q = 0; q < parts.length; q++) {
        const s: string = parts[q];
        for (let k = 0; k < s.length; k++) {
          h = (h * 31 + s.charCodeAt(k)) % mod;
        }
        h = (h * 31 + 1) % mod;
      }
    }
    return `${day}:${rows.length}:${events.length}:${items.length}:${h}`;
  }

  private static copyDayRhythm(v: DayRhythm): DayRhythm {
    return {
      day: v.day,
      speechSec: v.speechSec.slice(),
      mediaSec: v.mediaSec.slice(),
      speechMinutes: v.speechMinutes,
      rows: v.rows,
      events: v.events,
      people: v.people,
      ideas: v.ideas,
      todos: v.todos,
      meetings: v.meetings,
      peakHour: v.peakHour,
    };
  }

  private static statSig(path: string): string {
    try {
      if (!fileIo.accessSync(path)) {
        return '-';
      }
      const st = fileIo.statSync(path);
      return `${st.mtime}:${st.size}`;
    } catch (e) {
      return '-';
    }
  }

  private static loadBaseDisk(ctx: common.Context): Record<string, RhythmBaseDiskRec> {
    if (Rhythm.baseDisk !== undefined) {
      return Rhythm.baseDisk;
    }
    const out: Record<string, RhythmBaseDiskRec> = {};
    try {
      const path: string = `${ctx.filesDir}/rhythm_base_cache.json`;
      if (fileIo.accessSync(path)) {
        const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
        const st = fileIo.statSync(path);
        const buf: ArrayBuffer = new ArrayBuffer(st.size);
        fileIo.readSync(f.fd, buf);
        fileIo.closeSync(f);
        const raw: string = util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
        const rd: Record<string, RhythmBaseDiskRec> = JSON.parse(raw) as Record<string, RhythmBaseDiskRec>;
        const keys: string[] = Object.keys(rd);
        for (let i = 0; i < keys.length; i++) {
          const r: RhythmBaseDiskRec = rd[keys[i]];
          if (r && typeof r.sig === 'string' && typeof r.days === 'number') {
            out[keys[i]] = r;
          }
        }
      }
    } catch (e) {
      log('rhythm_base_disk_read_error', `${e}`);
    }
    Rhythm.baseDisk = out;
    return out;
  }

  private static saveBaseDisk(ctx: common.Context): void {
    try {
      const path: string = `${ctx.filesDir}/rhythm_base_cache.json`;
      const f: fileIo.File = fileIo.openSync(path,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(Rhythm.baseDisk === undefined ? {} : Rhythm.baseDisk));
      fileIo.closeSync(f);
    } catch (e) {
      log('rhythm_base_disk_write_error', `${e}`);
    }
  }

  static ofDay(day: string, rows: TranscriptRow[], events: DigestEvent[],
    items: DigestItem[]): DayRhythm {
    const sig: string = Rhythm.daySig(day, rows, events, items);
    const hit: DayRhythmCacheRec | undefined = Rhythm.dayCache.get(day);
    if (hit !== undefined && hit.sig === sig) {
      log('rhythm_day_cache', `${day}:${rows.length}句`);
      return Rhythm.copyDayRhythm(hit.value);
    }
    const speech: number[] = zero24();
    const media: number[] = zero24();
    // 说话秒按 A 层归属算：屋里人说的（含电视开着时聊的那几句）算说话，
    // 机器声算外放。原来用“整段媒体”一刀切，混合场景里说话分钟会被算成 0。
    const attr: AttrDay = Attribution.ofDay(rows);
    const filed: Set<string> = new Set<string>();
    for (let i = 0; i < attr.lines.length; i++) {
      if (attr.lines[i].label === 'people') {
        filed.add(attr.lines[i].rowId);
      }
    }
    let speechSec: number = 0;
    let kept: number = 0;
    for (let i = 0; i < rows.length; i++) {
      const r: TranscriptRow = rows[i];
      const sec: number = Math.max(0, Math.round(r.durMs / 1000));
      const h: number = hourOf(r.startMs);
      if (!filed.has(r.id)) {
        media[h] += sec;
        continue;
      }
      speech[h] += sec;
      speechSec += sec;
      kept++;
    }
    // 对齐原版 dayRhythm：节奏只算生活事件（媒体不算事、不贡献人/会议/灵感/待办）；
    // 灵感按「生活事件里灵感条目数」计；待办按「含待办/约定/备忘条目的生活事件数」计（withItems）。
    const rowNo: Map<string, number> = new Map<string, number>();
    for (let i = 0; i < rows.length; i++) {
      rowNo.set(rows[i].id, i + 1);
    }
    const inEvent = (e: DigestEvent, it: DigestItem): boolean => {
      const row: string = it.rowId !== undefined ? it.rowId : '';
      if (row === '') {
        return false;
      }
      const n: number | undefined = rowNo.get(row);
      return n !== undefined && n >= e.from && n <= e.to;
    };
    const people: string[] = [];
    let meetings: number = 0;
    let ideas: number = 0;
    let todos: number = 0;
    let lifeEvents: number = 0;
    for (let i = 0; i < events.length; i++) {
      const e: DigestEvent = events[i];
      if (e.scene === '媒体') {
        continue;
      }
      lifeEvents++;
      if (e.scene === '会议') {
        meetings++;
      }
      for (let p = 0; p < e.people.length; p++) {
        const n: string = e.people[p].trim();
        if (n !== '' && n !== '我' && !people.includes(n)) {
          people.push(n);
        }
      }
      let hasTodoItem: boolean = false;
      for (let k = 0; k < items.length; k++) {
        const it: DigestItem = items[k];
        if (!inEvent(e, it)) {
          continue;
        }
        const c: string = it.category;
        if (c === '灵感' || it.kind === '灵感') {
          ideas++;
        } else if (c === '待办' || c === '约定' || c === '备忘') {
          hasTodoItem = true;
        }
      }
      if (hasTodoItem) {
        todos++;
      }
    }
    let peak: number = 0;
    for (let h = 1; h < 24; h++) {
      if (speech[h] > speech[peak]) {
        peak = h;
      }
    }
    const out: DayRhythm = {
      day: day,
      speechSec: speech,
      mediaSec: media,
      speechMinutes: Math.ceil(speechSec / 60),
      rows: kept,
      events: lifeEvents,
      people: people.length,
      ideas: ideas,
      todos: todos,
      meetings: meetings,
      peakHour: peak,
    };
    log('rhythm_day', `${day}:${out.speechMinutes}min/${out.rows}句/${out.events}事/${mediaTotal(media)}s媒体`);
    if (Rhythm.dayCache.size >= 16) {
      Rhythm.dayCache.clear();
    }
    Rhythm.dayCache.set(day, { sig: sig, value: out });
    return Rhythm.copyDayRhythm(out);
  }

  /**
   * 前 7 天中位数。原版要求至少 3 天有记录才算“平时”，不足就返回 undefined，
   * 免得拿一天的数据冒充基线。
   */
  static baseline(ctx: common.Context, day: string): RhythmBaseline | undefined {
    // 7 天基线要读前 7 天的原文、每天再跑一遍逐行归属，实测 1.8 秒。
    // #232：先看落盘缓存（签名覆盖前 7 天原文 + 整理文件），命中直接返回；同一天里再按内存缓存。
    if (Rhythm.baseCache.has(day)) {
      return Rhythm.baseCache.get(day);
    }
    const base: Date = new Date(`${day}T12:00:00`);
    if (Number.isNaN(base.getTime())) {
      return undefined;
    }
    const dayList: string[] = [];
    const sigParts: string[] = [];
    for (let back = 1; back <= 7; back++) {
      const d: Date = new Date(base.getTime() - back * 86400000);
      const y: number = d.getFullYear();
      const mo: number = d.getMonth() + 1;
      const da: number = d.getDate();
      const ds: string = `${y}-${mo < 10 ? '0' : ''}${mo}-${da < 10 ? '0' : ''}${da}`;
      dayList.push(ds);
      const trSig: string = Rhythm.statSig(`${ctx.filesDir}/transcripts/${ds}.jsonl`);
      const dgSig: string = Rhythm.statSig(`${ctx.filesDir}/digest/${ds}.json`);
      sigParts.push(`${ds}:${trSig}:${dgSig}`);
    }
    const sig: string = sigParts.join('|');
    const disk: Record<string, RhythmBaseDiskRec> = Rhythm.loadBaseDisk(ctx);
    const hit: RhythmBaseDiskRec | undefined = disk[day];
    if (hit !== undefined && hit.sig === sig && hit.days >= 3) {
      const cached: RhythmBaseline = {
        days: hit.days,
        speechMinutes: hit.speechMinutes,
        events: hit.events,
      };
      Rhythm.baseCache.set(day, cached);
      return cached;
    }
    const mins: number[] = [];
    const evs: number[] = [];
    for (let i = 0; i < dayList.length; i++) {
      const ds: string = dayList[i];
      let rows: TranscriptRow[] = [];
      try {
        rows = MemoryStore.transcripts(ctx, ds);
      } catch (e) {
        log('rhythm_base_rows_error', ds);
        continue;
      }
      if (rows.length === 0) {
        continue;
      }
      const attr: AttrDay = Attribution.ofDay(rows);
      const filed: Set<string> = new Set<string>();
      for (let q = 0; q < attr.lines.length; q++) {
        if (attr.lines[q].label === 'people') {
          filed.add(attr.lines[q].rowId);
        }
      }
      let sec: number = 0;
      for (let i = 0; i < rows.length; i++) {
        if (filed.has(rows[i].id)) {
          sec += Math.max(0, Math.round(rows[i].durMs / 1000));
        }
      }
      mins.push(Math.round(sec / 60));
      let ev: number = 0;
      try {
        ev = MemoryStore.loadDay(ctx, ds).events.length;
      } catch (e) {
        log('rhythm_base_digest_error', ds);
      }
      evs.push(ev);
    }
    if (mins.length < 3) {
      Rhythm.baseCache.set(day, undefined);
      return undefined;
    }
    const out: RhythmBaseline = {
      days: mins.length,
      speechMinutes: median(mins),
      events: median(evs),
    };
    Rhythm.baseCache.set(day, out);
    const rec: RhythmBaseDiskRec = {
      sig: sig,
      days: out.days,
      speechMinutes: out.speechMinutes,
      events: out.events,
    };
    disk[day] = rec;
    Rhythm.baseDisk = disk;
    Rhythm.saveBaseDisk(ctx);
    return out;
  }

  /** 当天有新转写/新整理后调用，丢掉旧的 7 天基线缓存。 */
  static invalidate(): void {
    Rhythm.baseCache.clear();
    Rhythm.dayCache.clear();
  }

  /** 与原版 compare() 同口径：差 20% 以上才给箭头，噪声不显示。 */
  static arrow(today: number, usual: number): string {
    if (usual <= 0) {
      return '';
    }
    const diff: number = (today - usual) / usual;
    if (diff >= 0.2) {
      return '↑';
    }
    if (diff <= -0.2) {
      return '↓';
    }
    return '';
  }

  static dayOfRow(ms: number, day: string): boolean {
    return isDayRow(ms, day);
  }
}

function mediaTotal(media: number[]): number {
  let t: number = 0;
  for (let i = 0; i < 24; i++) {
    t += media[i];
  }
  return t;
}
