/**
 * R4 长音频导出：把一天里的人声段按时间拼成一条音轨，可整段、也可只导一个时间区间。
 *
 * 口径照原版 LocalAudioExporter：
 * - 只导人声段（媒体音不进），段间留 0.5 秒空白（紧凑模式）；
 * - 段文件读不出来就跳过并在结果里如实报数，不伪造成功；
 * - 导出前先给预估（段数 / 时长 / 体积），预估与实际用同一套规划函数，避免"说一套做一套"。
 *
 * 两种容器（第 13 组补）：
 * - WAV：无损、直接能对采样，但 16k 单声道一小时 115MB，够不着发微信；
 * - M4A：先拼 WAV 再交给 native AAC 转码（32kbps，一小时约 14MB）。
 *   转码失败一律保留 WAV 并在结果里说清楚，绝不返回一个打不开的 m4a。
 *
 * 与「区间」结合时的两个模式：
 * - Compact（紧凑，默认）：忽略段间真实间隔，只留 0.5 秒，适合把几件事拼成一条给别人听；
 * - Timeline（保留时间轴）：按真实时刻填静音，适合复核某个区间到底安静了多久。
 *   整天用 Timeline 会得到近 1GB 的文件，所以页面只在区间较短时允许。
 */
import { common } from '@kit.AbilityKit';
import { Want } from '@kit.AbilityKit';
import { fileIo, fileUri } from '@kit.CoreFileKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { SegmentStore, TranscriptRow } from './SegmentStore';
import { Wav } from './Wav';
import { AacTranscoder, AacResult, AAC_BITRATE } from './AacTranscoder';
import { Export, ExportTextPart, ExportTextFormat, ExportEventLine, ExportTodoLine, ExportRenderOut,
  ExportFiles } from './Export';
import { MediaGuard, MediaRange } from './MediaGuard';
import { MemoryStore, TodoItem } from './MemoryStore';

const TAG: string = 'AudioExport';
/** 段间空白：原版 LocalAudioExporter 的 0.5 秒。 */
export const EXPORT_GAP_MS: number = 500;
/** Timeline 模式建议上限：超过就不建议用（体积 = 32KB/秒）。 */
export const TIMELINE_SOFT_MAX_MS: number = 30 * 60 * 1000;
/** 保留时间轴的硬上限：超过这个长度不允许多导出。
 *  整段时间轴 = 从当天 0 点填静音到最后一句话，一天能有 20 多小时、2GB 以上空音轨，
 *  实测会直接把写盘写崩（writeSync 的 offset 越界）。要复核安静多久，请指定区间。 */
export const TIMELINE_HARD_MAX_MS: number = 30 * 60 * 1000;
/** 崩溃残留清理线：超过这个体积的导出音频直接删（正常产物不可能这么大）。 */
export const STALE_MAX_BYTES: number = 200 * 1024 * 1024;
/** 导出目录保留时长：1 天（原版 cleanup 口径）。 */
export const EXPORT_KEEP_MS: number = 24 * 60 * 60 * 1000;

export enum ExportMode {
  Compact = 0,
  Timeline = 1,
}

/** 容器：WAV 无损但大；M4A 是发得出去的那个。 */
export enum AudioFormat {
  Wav = 0,
  M4a = 1,
}

export interface ExportTitleEvent {
  start: number;
  end: number;
  title: string;
}

export interface AudioExportReq {
  day: string;
  /** 绝对毫秒（与 TranscriptRow.startMs 同一时间基准）。 */
  fromMs: number;
  toMs: number;
  mode: ExportMode;
  /** 整天导出：文件名写「全天」，不然会变成 00-00-00-00-00-00。 */
  whole: boolean;
  /** 容器；缺省按 WAV（老调用点不用改）。 */
  format?: AudioFormat;
  /** 文字里放哪几节（ExportTextPart）；空数组 = 不出文字。 */
  parts?: number[];
  /** 文字格式；缺省 TXT（原版默认也是 TXT）。 */
  textFormat?: ExportTextFormat;
  /** 附字幕 .srt（时间轴对齐合成后的音频）。 */
  withSrt?: boolean;
  /** 跳过落在媒体区间里的段（电视、视频的声音不导出）。 */
  skipMedia?: boolean;
  /** 文件名（对齐原版 ExportSheet 的 title）：有值时优先用它（安全化后截 60 字），空则按日期区间起名。 */
  title?: string;
}

export interface AudioExportPlan {
  /** 区间内有音频、会进文件的段数。 */
  segments: number;
  /** 区间内但文件缺失/读不出的段数。 */
  missing: number;
  /** 完全落在区间外的段数（仅用于说明，不影响导出）。 */
  outside: number;
  /** 因「跳过媒体片段」被排除的段数（原版 ExportEstimate.mediaSkipped）。 */
  mediaSkipped: number;
  /** 输出采样数与时长。 */
  samples: number;
  durationMs: number;
  bytes: number;
  /** 选了「保留时间轴」且时长超过硬上限：不允许导出（会产生几小时的空音轨并写崩）。 */
  tooBig: boolean;
}

export interface AudioExportResult {
  ok: boolean;
  path: string;
  name: string;
  segments: number;
  missing: number;
  durationMs: number;
  bytes: number;
  reason: string;
  /** 同时导出的文字文件（.txt / .md）；没要求就是空。 */
  textPath?: string;
  textName?: string;
  /** 同时导出的字幕（.srt）；没要求或没音频就是空。 */
  srtPath?: string;
  srtName?: string;
  /** 实际落盘的容器：请求 M4A 但转码失败时会是 Wav。 */
  format?: AudioFormat;
}

/**
 * 一个音频段在输出里的落点。
 * 同一段 WAV 可能被拆成多行原话（R1 拆句），音频只能拼一次，所以按段归并。
 */
interface SegOut {
  path: string;
  /** 该段首行的时间（同段多行取最早），算行内偏移用。 */
  headMs: number;
  /** 段文件里的起始采样。 */
  at: number;
  /** 取多少采样。 */
  count: number;
  /** 该段在区间里的真实起点（相对区间起点，毫秒）。 */
  relMs: number;
  /** 在输出音频里的起点（毫秒）：紧凑模式累加，时间轴按真实位置。 */
  outMs: number;
}

interface BuiltWav {
  samples: number;
  written: number;
}

interface RowAt {
  row: TranscriptRow;
  /** 这一行所属的段文件（同段多行会指向同一个）。 */
  path: string;
}

function log(k: string, v: string | number): void {
  hilog.info(0x0001, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

/** 让出一次事件循环：长音频搬运时界面不被按住。 */
function tick(): Promise<void> {
  return new Promise<void>((resolve: (v: void) => void): void => {
    setTimeout((): void => {
      resolve();
    }, 0);
  });
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

/** 文件名里的时刻，如 07-12-30。 */
function clock(ms: number): string {
  const d: Date = new Date(ms);
  return `${pad2(d.getHours())}-${pad2(d.getMinutes())}-${pad2(d.getSeconds())}`;
}

export class AudioExport {
  /**
   * 规划：把区间内可用的段挑出来，算出每段要取哪一截、在输出里落在哪。
   * 预估与真正导出都走这里，保证两边数字一致。
   *
   * 按「段文件」归并，不按行：R1 拆句后同一条 WAV 会对应多行，
   * 按行取会把同一段音频拼两遍（听感上就是同一句重复说了一遍）。
   */
  static plan(ctx: common.Context, req: AudioExportReq): SegOut[] {
    const rows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, req.day);
    const media: MediaRange[] = req.skipMedia === true ? MediaGuard.ranges(rows) : [];
    const head: Record<string, TranscriptRow> = {};
    const order: string[] = [];
    for (let i = 0; i < rows.length; i++) {
      const r: TranscriptRow = rows[i];
      if (req.skipMedia === true && MediaGuard.isMedia(r.startMs, media)) {
        continue;
      }
      const path: string = SegmentStore.findSegment(ctx, r);
      if (path === '' || !fileIo.accessSync(path)) {
        continue;
      }
      const prev: TranscriptRow | undefined = head[path];
      if (prev === undefined) {
        head[path] = r;
        order.push(path);
      } else if (r.startMs < prev.startMs) {
        head[path] = r;
      }
    }
    const out: SegOut[] = [];
    for (let i = 0; i < order.length; i++) {
      const path: string = order[i];
      const r: TranscriptRow = head[path];
      const total: number = Wav.totalSamples(path);
      if (total < 1) {
        continue;
      }
      const rowFrom: number = r.startMs;
      const rowTo: number = r.startMs + Math.floor(total * 1000 / 16000);
      if (rowTo <= req.fromMs || rowFrom >= req.toMs) {
        continue;
      }
      const a: number = Math.max(rowFrom, req.fromMs);
      const b: number = Math.min(rowTo, req.toMs);
      const at: number = Math.max(0, Math.floor((a - rowFrom) * 16000 / 1000));
      const end: number = Math.min(total, Math.ceil((b - rowFrom) * 16000 / 1000));
      const count: number = end - at;
      if (count < 1) {
        continue;
      }
      out.push({ path: path, headMs: rowFrom, at: at, count: count, relMs: a - req.fromMs, outMs: 0 });
    }
    out.sort((x: SegOut, y: SegOut): number => x.relMs - y.relMs);
    // 输出位置：紧凑模式按采样累加（含段间 0.5 秒），时间轴按真实偏移。
    const gap: number = Wav.msToSamples(EXPORT_GAP_MS);
    let cursor: number = 0;
    for (let i = 0; i < out.length; i++) {
      if (req.mode === ExportMode.Timeline) {
        out[i].outMs = out[i].relMs;
        continue;
      }
      if (i > 0) {
        cursor += gap;
      }
      out[i].outMs = Math.round(cursor * 1000 / 16000);
      cursor += out[i].count;
    }
    return out;
  }

  /**
   * 预估值。missing/outside 按「段」统计（同段多行只算一次，否则拆句后段数会虚高）：
   * 段在区间内但文件不在 → missing；段与区间不相交 → outside。
   */
  static estimate(ctx: common.Context, req: AudioExportReq): AudioExportPlan {
    const slices: SegOut[] = AudioExport.plan(ctx, req);
    const rows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, req.day);
    const media: MediaRange[] = req.skipMedia === true ? MediaGuard.ranges(rows) : [];
    const seenIn: Record<string, boolean> = {};
    const seenOut: Record<string, boolean> = {};
    const seenMedia: Record<string, boolean> = {};
    let inside: number = 0;
    let missing: number = 0;
    let outside: number = 0;
    let mediaSkipped: number = 0;
    for (let i = 0; i < rows.length; i++) {
      const r: TranscriptRow = rows[i];
      const path: string = SegmentStore.findSegment(ctx, r);
      const key: string = path === '' ? `?${r.id}` : path;
      if (req.skipMedia === true && MediaGuard.isMedia(r.startMs, media)) {
        if (seenMedia[key] !== true) {
          seenMedia[key] = true;
          mediaSkipped++;
        }
        continue;
      }
      const rowEnd: number = r.startMs + Math.max(1, r.durMs);
      if (rowEnd <= req.fromMs || r.startMs >= req.toMs) {
        if (seenOut[key] !== true) {
          seenOut[key] = true;
          outside++;
        }
        continue;
      }
      if (seenIn[key] === true) {
        continue;
      }
      seenIn[key] = true;
      inside++;
      if (path === '' || !fileIo.accessSync(path)) {
        missing++;
      }
    }
    let samples: number = 0;
    if (req.mode === ExportMode.Timeline) {
      if (slices.length > 0) {
        const last: SegOut = slices[slices.length - 1];
        samples = Wav.msToSamples(last.relMs) + last.count;
      }
    } else {
      const gap: number = Wav.msToSamples(EXPORT_GAP_MS);
      for (let i = 0; i < slices.length; i++) {
        samples += slices[i].count;
        if (i > 0) {
          samples += gap;
        }
      }
    }
    const durMs: number = Math.round(samples * 1000 / 16000);
    const plan: AudioExportPlan = {
      segments: slices.length,
      missing: missing,
      outside: outside,
      mediaSkipped: mediaSkipped,
      samples: samples,
      durationMs: durMs,
      bytes: AudioExport.bytesFor(samples, req.format, `${ctx.filesDir}/export`),
      tooBig: req.mode === ExportMode.Timeline && durMs > TIMELINE_HARD_MAX_MS,
    };
    log('export_estimate', `${req.day}:${slices.length}/${inside}:${plan.durationMs}ms:${plan.bytes}B:media=${mediaSkipped}`);
    return plan;
  }

  /**
   * 体积预估：WAV 是 32 字节/秒（16k×16bit）；M4A 按「编码器实际码率」算，加一点容器开销。
   * 这里必须用 AacTranscoder.bitrate()，不能用我们想要的 32k —— 本机编码器下限 96k，
   * 用 32k 算出来的预估只有实际的三分之一，等于骗人。
   */
  static bytesFor(samples: number, format?: AudioFormat, dir: string = ''): number {
    if (format === AudioFormat.M4a) {
      const seconds: number = samples / 16000;
      return Math.round(seconds * AacTranscoder.bitrate(dir) / 8) + 1024;
    }
    return Wav.bytes(samples);
  }

  /** 文件名安全化（对齐原版 safeName）：去掉路径/保留字符、压空格、截 60 字。 */
  static safeName(name: string): string {
    const cleaned: string = name.replace(/[\/\\:*?"<>|\n\r\t]/g, ' ').replace(/ +/g, ' ').trim();
    return cleaned.length > 60 ? cleaned.substring(0, 60).trim() : cleaned;
  }

  /** 原版 exportTitle 规则：按与区间重叠最多的事件起名；单件事不带「等 N 件事」，无事件兜底「录音」。 */
  static exportTitle(events: ExportTitleEvent[], startAt: number, endAt: number): string {
    const dayStr = (at: number): string => {
      const d: Date = new Date(at);
      const mm: string = d.getMonth() + 1 < 10 ? `0${d.getMonth() + 1}` : `${d.getMonth() + 1}`;
      const dd: string = d.getDate() < 10 ? `0${d.getDate()}` : `${d.getDate()}`;
      return `${d.getFullYear()}-${mm}-${dd}`;
    };
    const hm = (at: number): string => {
      const d: Date = new Date(at);
      const hh: string = d.getHours() < 10 ? `0${d.getHours()}` : `${d.getHours()}`;
      const mi: string = d.getMinutes() < 10 ? `0${d.getMinutes()}` : `${d.getMinutes()}`;
      return `${hh}.${mi}`;
    };
    let hit: number = 0;
    let main: ExportTitleEvent | undefined = undefined;
    let best: number = -1;
    for (let i = 0; i < events.length; i++) {
      const e: ExportTitleEvent = events[i];
      if (e.start < endAt && e.end > startAt) {
        hit++;
        const len: number = Math.min(e.end, endAt) - Math.max(e.start, startAt);
        if (len > best) {
          best = len;
          main = e;
        }
      }
    }
    let raw: string = '';
    if (main === undefined) {
      raw = `${dayStr(startAt)} ${hm(startAt)}-${hm(endAt)} 录音`;
    } else if (hit === 1) {
      raw = `${dayStr(main.start)} ${hm(main.start)} ${main.title}`;
    } else {
      raw = `${dayStr(main.start)} ${hm(main.start)} ${main.title} 等 ${hit} 件事`;
    }
    return AudioExport.safeName(raw);
  }

  /** 不带扩展名的名字：有 title 按原版标题；否则沿用 `2026-12-14_全天_紧凑` / 区间名。 */
  static baseName(req: AudioExportReq): string {
    if (req.title !== undefined && req.title !== null && req.title.trim() !== '') {
      const safe: string = AudioExport.safeName(req.title);
      if (safe !== '') {
        return safe;
      }
    }
    const tag: string = req.mode === ExportMode.Timeline ? '时间轴' : '紧凑';
    if (req.whole) {
      return `${req.day}_全天_${tag}`;
    }
    return `${req.day}_${clock(req.fromMs)}-${clock(req.toMs)}_${tag}`;
  }

  static fileName(req: AudioExportReq): string {
    const ext: string = req.format === AudioFormat.M4a ? 'm4a' : 'wav';
    return `${AudioExport.baseName(req)}.${ext}`;
  }

  /**
   * 只做「拼 WAV」这一步：逐段搬运，每段让出一次事件循环。
   * 返回实际写入的采样数与成功段数；打不开/写不进去就抛异常，由 run() 统一收口。
   */
  private static async buildWav(path: string, slices: SegOut[], req: AudioExportReq,
    onProgress?: (done: number, total: number) => void): Promise<BuiltWav> {
    const gapSamples: number = Wav.msToSamples(EXPORT_GAP_MS);
    let fd: number = -1;
    let cursor: number = 0;
    let written: number = 0;
    try {
      fd = Wav.openWrite(path);
      Wav.writeHead(fd, 0);
      for (let i = 0; i < slices.length; i++) {
        const s: SegOut = slices[i];
        if (req.mode === ExportMode.Timeline) {
          const target: number = Wav.msToSamples(s.relMs);
          if (target > cursor) {
            cursor += Wav.appendSilence(fd, 44 + cursor * 2, target - cursor);
          }
        } else if (i > 0) {
          cursor += Wav.appendSilence(fd, 44 + cursor * 2, gapSamples);
        }
        const got: number = Wav.appendRange(fd, 44 + cursor * 2, s.path, s.at, s.count);
        if (got < s.count) {
          log('export_short', `${s.path}:${got}/${s.count}`);
        }
        if (got > 0) {
          cursor += got;
          written++;
        }
        if (onProgress !== undefined) {
          onProgress(i + 1, slices.length);
        }
        // 让出事件循环：长音频也不会把 UI 按住。
        await tick();
      }
      // 头里的长度必须按实际写入量重算，否则播放器读到的是 0 长度。
      Wav.writeHead(fd, cursor * 2);
      return { samples: cursor, written: written };
    } finally {
      Wav.close(fd);
    }
  }

  /**
   * 真正导出。先拼 WAV（它也是 M4A 的中间产物），再按需转码、按需附文字。
   *
   * 转码失败不抛错：WAV 已经在盘上，退回 WAV 并说明原因，比给用户一个空结果强。
   */
  static async run(ctx: common.Context, req: AudioExportReq,
    onProgress?: (done: number, total: number) => void,
    onPhase?: (phase: string) => void): Promise<AudioExportResult> {
    const wantM4a: boolean = req.format === AudioFormat.M4a;
    const slices: SegOut[] = AudioExport.plan(ctx, req);
    const dir: string = `${ctx.filesDir}/export`;
    try {
      if (!fileIo.accessSync(dir)) {
        fileIo.mkdirSync(dir, true);
      }
    } catch (e) {
      log('mkdir_error', `${e}`);
    }
    // 导出前先清掉上一天的临时产物（原版也在这里调 cleanup），顺带收掉上次崩在半路的超大残留。
    AudioExport.cleanup(dir);
    AudioExport.sweep(dir);
    const base: string = AudioExport.baseName(req);
    const wavName: string = `${base}.wav`;
    const wavPath: string = `${dir}/${wavName}`;
    if (slices.length === 0) {
      log('export_empty', `${req.day}`);
      return {
        ok: false, path: '', name: wavName, segments: 0, missing: 0,
        durationMs: 0, bytes: 0, reason: '这段时间里没有可导出的人声段',
      };
    }
    // 保留时间轴 = 按真实时刻填静音。整天用它会造出 20 多小时的空音轨，
    // 实测在写盘那步直接把进程写崩，还会留下 2GB 垃圾。超限一律不导。
    if (req.mode === ExportMode.Timeline) {
      const last: SegOut = slices[slices.length - 1];
      const durMs: number = Math.round((Wav.msToSamples(last.relMs) + last.count) * 1000 / 16000);
      if (durMs > TIMELINE_HARD_MAX_MS) {
        log('export_timeline_blocked', `${req.day}:${durMs}ms:${slices.length}`);
        return {
          ok: false, path: '', name: wavName, segments: slices.length, missing: 0,
          durationMs: durMs, bytes: 0,
          reason: `保留时间轴最远只能导 ${AudioExport.humanDuration(TIMELINE_HARD_MAX_MS)}（这段有 ${AudioExport.humanDuration(durMs)}）。整天请用「紧凑拼接」，要复核某段时间就指定区间。`,
        };
      }
    }

    let built: BuiltWav;
    try {
      built = await AudioExport.buildWav(wavPath, slices, req, onProgress);
    } catch (e) {
      log('export_error', `${e}`);
      Wav.remove(wavPath);
      return {
        ok: false, path: '', name: wavName, segments: 0, missing: slices.length,
        durationMs: 0, bytes: 0, reason: `导出失败：${e}`,
      };
    }
    if (built.written === 0) {
      Wav.remove(wavPath);
      return {
        ok: false, path: '', name: wavName, segments: 0, missing: slices.length,
        durationMs: 0, bytes: 0, reason: '所选段都读不出来',
      };
    }

    const durationMs: number = Math.round(built.samples * 1000 / 16000);
    let name: string = wavName;
    let path: string = wavPath;
    let bytes: number = Wav.bytes(built.samples);
    let fmt: AudioFormat = AudioFormat.Wav;
    let note: string = '';

    if (wantM4a) {
      const m4aName: string = `${base}.m4a`;
      const m4aPath: string = `${dir}/${m4aName}`;
      // 转码没有逐帧进度可报，至少要让人知道「还在干活，不是卡死」。
      if (onPhase !== undefined) {
        onPhase('m4a');
      }
      const tr: AacResult = await AacTranscoder.encode(wavPath, m4aPath, AAC_BITRATE);
      if (tr.ok && tr.bytes > 0) {
        // 中间 WAV 不留：一天两份加起来能占几个 GB。
        Wav.remove(wavPath);
        name = m4aName;
        path = m4aPath;
        bytes = tr.bytes;
        fmt = AudioFormat.M4a;
        log('m4a_done', `${m4aName}:${tr.bytes}B:${Wav.bytes(built.samples)}B`);
      } else {
        note = `压缩成 M4A 失败（错误码 ${tr.code}），已保留 WAV`;
        log('m4a_fail', `${m4aName}:${tr.code}`);
      }
    }

    let textPath: string = '';
    let textName: string = '';
    let srtPath: string = '';
    let srtName: string = '';
    const parts: number[] = req.parts === undefined ? [] : req.parts;
    if (parts.length > 0 || req.withSrt === true) {
      try {
        if (onPhase !== undefined) {
          onPhase('text');
        }
        const rows: RowAt[] = AudioExport.rangeRows(ctx, req);
        const files: ExportFiles = AudioExport.writeSide(ctx, dir, base, req, slices, rows,
          slices.length - built.written, durationMs);
        textPath = files.textPath;
        textName = files.textName;
        srtPath = files.srtPath;
        srtName = files.srtName;
      } catch (e) {
        log('text_error', `${e}`);
        textPath = '';
        textName = '';
        srtPath = '';
        srtName = '';
      }
    }

    log('export_done', `${name}:${built.written}/${slices.length}:${durationMs}ms:${bytes}B`);
    return {
      ok: true, path: path, name: name, segments: built.written,
      missing: slices.length - built.written, durationMs: durationMs, bytes: bytes,
      reason: note, format: fmt, textPath: textPath, textName: textName,
      srtPath: srtPath, srtName: srtName,
    };
  }

  /** 区间内要进文字/SRT 的行：与音频同一套过滤（区间相交 + 跳过媒体），并记住各自属于哪个段文件。 */
  private static rangeRows(ctx: common.Context, req: AudioExportReq): RowAt[] {
    const rows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, req.day);
    const media: MediaRange[] = req.skipMedia === true ? MediaGuard.ranges(rows) : [];
    const inside: RowAt[] = [];
    for (let i = 0; i < rows.length; i++) {
      const r: TranscriptRow = rows[i];
      if (req.skipMedia === true && MediaGuard.isMedia(r.startMs, media)) {
        continue;
      }
      const rowEnd: number = r.startMs + Math.max(1, r.durMs);
      if (rowEnd <= req.fromMs || r.startMs >= req.toMs) {
        continue;
      }
      inside.push({ row: r, path: SegmentStore.findSegment(ctx, r) });
    }
    inside.sort((a: RowAt, b: RowAt): number => a.row.startMs - b.row.startMs);
    return inside;
  }

  /**
   * 每行在合成音频里的起点（毫秒）。
   * 基准是「这段在输出里真正开始的那一刻」而不是段原始起点：区间裁剪会切掉段头，
   * 用原始起点算偏移，字幕就会整体晚一段被裁掉的长度。
   * 同段多行（R1 拆句）按各自相对段首的偏移递推，并夹在段长之内。
   */
  private static positions(slices: SegOut[], rows: RowAt[]): Record<string, number> {
    const byPath: Record<string, SegOut> = {};
    for (let i = 0; i < slices.length; i++) {
      byPath[slices[i].path] = slices[i];
    }
    const out: Record<string, number> = {};
    for (let i = 0; i < rows.length; i++) {
      const seg: SegOut | undefined = byPath[rows[i].path];
      if (seg === undefined) {
        continue;
      }
      const segMs: number = Math.round(seg.count * 1000 / 16000);
      const segFromMs: number = seg.headMs + Math.round(seg.at * 1000 / 16000);
      const off: number = Math.max(0, Math.min(segMs, rows[i].row.startMs - segFromMs));
      out[rows[i].row.id] = seg.outMs + off;
    }
    return out;
  }

  /** 事件里的行号（1 起）→ 该行的开始时刻；越界时退回 fallback。 */
  private static rowTime(rows: TranscriptRow[], rowNo: number, fallback: number): number {
    const i: number = rowNo - 1;
    if (i >= 0 && i < rows.length) {
      return rows[i].startMs;
    }
    return fallback;
  }

  /** 出文字和字幕；parts 空且没要字幕就什么都不写。 */
  private static writeSide(ctx: common.Context, dir: string, base: string, req: AudioExportReq,
    slices: SegOut[], rows: RowAt[], failed: number, durationMs: number): ExportFiles {
    const empty: ExportFiles = { textPath: '', textName: '', srtPath: '', srtName: '' };
    const parts: number[] = req.parts === undefined ? [] : req.parts;
    if (parts.length === 0 && req.withSrt !== true) {
      return empty;
    }
    const positions: Record<string, number> = AudioExport.positions(slices, rows);
    const list: TranscriptRow[] = [];
    const people: string[] = [];
    for (let i = 0; i < rows.length; i++) {
      list.push(rows[i].row);
      const who: string = Export.who(rows[i].row);
      if (people.indexOf(who) < 0) {
        people.push(who);
      }
    }
    const events: ExportEventLine[] = [];
    if (parts.indexOf(ExportTextPart.Summary) >= 0) {
      // 事件的 from/to 是「当天原文第几行」（1 起），不是时间戳，必须换回该行的真实时刻，
      // 否则拿行号和毫秒比，永远比不中，摘要就成了「无摘要」。
      const dg = MemoryStore.loadDay(ctx, req.day);
      const dayRows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, req.day);
      for (let i = 0; i < dg.events.length; i++) {
        const e = dg.events[i];
        const at: number = AudioExport.rowTime(dayRows, e.from, req.fromMs);
        const end: number = AudioExport.rowTime(dayRows, e.to, at);
        if (end < req.fromMs || at >= req.toMs) {
          continue;
        }
        events.push({ at: at, title: e.title, summary: e.summary });
      }
      events.sort((a: ExportEventLine, b: ExportEventLine): number => a.at - b.at);
    }
    const todos: ExportTodoLine[] = [];
    if (parts.indexOf(ExportTextPart.Todos) >= 0) {
      const all: TodoItem[] = MemoryStore.listTodos(ctx, true);
      const mine: TodoItem[] = [];
      for (let i = 0; i < all.length; i++) {
        if (all[i].day === req.day) {
          mine.push(all[i]);
        }
      }
      mine.sort((a: TodoItem, b: TodoItem): number => a.createdAt - b.createdAt);
      for (let i = 0; i < mine.length; i++) {
        todos.push({
          done: mine[i].done, category: mine[i].category,
          content: mine[i].content, due: mine[i].due,
        });
      }
    }
    const fmt: ExportTextFormat = req.textFormat === undefined ? ExportTextFormat.Txt : req.textFormat;
    const out: ExportRenderOut = Export.render({
      title: base, day: req.day, parts: parts, format: fmt,
      includeAudio: true, durationMs: durationMs, failed: failed,
      people: people, events: events, todos: todos, rows: list, positions: positions,
    });
    // 只要字幕、不要文字时，别留一个只有文件头的 txt。
    if (parts.length === 0) {
      out.text = '';
    }
    const files: ExportFiles = Export.writeRender(dir, base, out, fmt === ExportTextFormat.Markdown);
    log('side_done', `${files.textName}:${files.srtName}:${list.length}`);
    return files;
  }

  /** 导出目录保留 1 天：原版 LocalAudioExporter.cleanup 的口径。
   *  只清导出产物本身（文件名以 MM-DD_ 开头那批），诊断包、睡眠 PDF、share 目录都不碰。
   */
  static cleanup(dir: string, now: number = 0): number {
    const t: number = now > 0 ? now : Date.now();
    let n: number = 0;
    let names: string[] = [];
    try {
      names = fileIo.listFileSync(dir);
    } catch (e) {
      return 0;
    }
    for (let i = 0; i < names.length; i++) {
      const name: string = names[i];
      // 只认导出产物：日期开头 + 音频/文字/字幕扩展名。诊断包、PDF、share 一概不碰。
      if (!/^(\d{2}-\d{2}_|\d{4}-\d{2}-\d{2} ).+\.(wav|m4a|txt|md|srt)$/i.test(name)) {
        continue;
      }
      const full: string = `${dir}/${name}`;
      try {
        const st = fileIo.statSync(full);
        if (t - st.mtime * 1000 > EXPORT_KEEP_MS) {
          fileIo.unlinkSync(full);
          n++;
        }
      } catch (e) {
        log('cleanup_item_error', `${name}:${e}`);
      }
    }
    if (n > 0) {
      log('cleanup', `${dir}:${n}`);
    }
    return n;
  }

  /**
   * 收掉崩溃/中断留下的超大音频：正常产物最大也就几十 MB（30 分钟 WAV ≈ 57MB），
   * 超过 200MB 的只可能是半路写崩的空音轨，留着白占手机空间。
   * 只在启动和每次导出前跑，不碰文字/字幕，也不碰 share 与诊断包。
   */
  static sweep(dir: string): number {
    let n: number = 0;
    let names: string[] = [];
    try {
      names = fileIo.listFileSync(dir);
    } catch (e) {
      return 0;
    }
    for (let i = 0; i < names.length; i++) {
      const name: string = names[i];
      if (!/^(\d{2}-\d{2}_|\d{4}-\d{2}-\d{2} ).+\.(wav|m4a)$/i.test(name)) {
        continue;
      }
      const full: string = `${dir}/${name}`;
      try {
        const st = fileIo.statSync(full);
        if (st.size > STALE_MAX_BYTES) {
          fileIo.unlinkSync(full);
          n++;
          log('sweep_stale', `${name}:${st.size}B`);
        }
      } catch (e) {
        log('sweep_error', `${name}:${e}`);
      }
    }
    return n;
  }

  /** 走系统分享；失败给可读原因（文件已在 export 目录里，不会丢）。 */
  static async share(ctx: common.UIAbilityContext, path: string, name: string): Promise<string> {
    let uri: string = '';
    try {
      uri = fileUri.getUriFromPath(path);
    } catch (e) {
      uri = '';
    }
    if (uri !== '') {
      // m4a 给错的 mime，接收方会当纯音频流处理不了；按扩展名分开。
      const mime: string = path.endsWith('.m4a') ? 'audio/mp4' : 'audio/wav';
      const want: Want = {
        action: 'ohos.want.action.sendData',
        type: mime,
        parameters: { 'ability.params.stream': [uri] },
      };
      try {
        await ctx.startAbility(want);
        return `已导出 ${name}`;
      } catch (e) {
        log('share_error', `${e}`);
      }
    }
    return `已导出 ${name}（在数据页的导出目录里）`;
  }

  static humanDuration(ms: number): string {
    const sec: number = Math.round(ms / 1000);
    const h: number = Math.floor(sec / 3600);
    const m: number = Math.floor((sec % 3600) / 60);
    const s: number = sec % 60;
    if (h > 0) {
      return m > 0 ? `${h} 小时 ${m} 分` : `${h} 小时`;
    }
    if (m > 0) {
      return s > 0 ? `${m} 分 ${s} 秒` : `${m} 分`;
    }
    return `${s} 秒`;
  }

  static humanSize(bytes: number): string {
    if (bytes >= 1024 * 1024 * 1024) {
      return `${(bytes / 1024 / 1024 / 1024).toFixed(1)} GB`;
    }
    if (bytes >= 1024 * 1024) {
      return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
    }
    return `${Math.max(1, Math.round(bytes / 1024))} KB`;
  }
}
