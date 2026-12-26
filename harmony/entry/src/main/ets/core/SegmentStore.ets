/**
 * 人声段落盘与转写结果落盘。
 * 目录：files/segments/<YYYY-MM-DD>/<HH-mm-ss-SSS>_<epochMs>_<idx>.wav
 * 转写：files/transcripts/<YYYY-MM-DD>.jsonl（一行一段，含分句）
 * 队列：files/asr_pending.json（待上传段列表，重启续传）
 */
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { PlaybackStore } from './PlaybackStore';

const SAMPLE_RATE: number = 16000;

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

export interface SegFile {
  id: string;
  path: string;
  day: string;
  startMs: number;
  durMs: number;
  /** 段内峰值电平（dBFS，0 为满刻度）。贴脸说话约 -20，手机/音箱外放常在 -6 以上。 */
  peakDb: number;
}

export interface PendingJob {
  id: string;
  path: string;
  day: string;
  startMs: number;
  attempts: number;
  spkName: string;
  /** 声纹 top1 分数（0=未判定），供阈值标定。 */
  spkScore: number;
  /** 段内检测到多人/重叠：不硬判人，也不许入声纹库。 */
  overlap?: boolean;
  /** 峰值电平（dBFS），用于“大音量单句=音箱/闹钟播报”的归属判定。 */
  peakDb?: number;
}

export interface TranscriptRow {
  id: string;
  day: string;
  startMs: number;
  durMs: number;
  text: string;
  speaker: number;
  spkName: string;
  /** 声纹 top1 分数（0=未判定）。 */
  spkScore: number;
  /** 本机分段给的段内说话人编号（S0/S1）；空=未分。 */
  spkTag?: string;
  /** 当天说话人档案 id（P1/P2…）。档案攒够样本后会被命名，标注页按档案名回显。 */
  spkProfile?: string;
  at: number;
  model: string;
  segments: string;
  /** 段内检测到多人/重叠。 */
  overlap?: boolean;
  /** 用户手动标注过说话人（标注即入库的 ground truth），重算时原样保留。 */
  spkManual?: boolean;
  /** 峰值电平（dBFS）。老数据没有这个字段，缺省按 0 处理（不判大音量）。 */
  peakDb?: number;
  /** 用户手动改过（改写/拆分/合并都算），文档与整理按新原文重算。 */
  textManual?: boolean;
  textEditedAt?: number;
  /** 这条是从几条原文并出来的（1=用户拆出来的句子，>1=合并过）。 */
  manualFrom?: number;
  /** 拆出来的句子指向原行 id，排查与撤销时能追回去。 */
  splitOf?: string;
  /** 转写出口由 ShortLines 自动并回的来源行数（2 起）；区别于用户手动合并 manualFrom。 */
  autoJoin?: number;
}

/** 原文按天缓存项：mtime:size 签名 + 解析后的行（调用方拿浅拷贝）。 */
interface TrCacheEntry {
  sig: string;
  rows: TranscriptRow[];
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function dayKey(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

function timeKey(ms: number): string {
  const d: Date = new Date(ms);
  return `${pad2(d.getHours())}-${pad2(d.getMinutes())}-${pad2(d.getSeconds())}-${pad2(d.getMilliseconds())}`.replace('-', '-');
}

function writeAscii(v: DataView, offset: number, s: string): void {
  for (let i = 0; i < s.length; i++) {
    v.setUint8(offset + i, s.charCodeAt(i));
  }
}

function wavHeader(dataBytes: number): ArrayBuffer {
  const buf: ArrayBuffer = new ArrayBuffer(44);
  const v: DataView = new DataView(buf);
  writeAscii(v, 0, 'RIFF');
  v.setUint32(4, 36 + dataBytes, true);
  writeAscii(v, 8, 'WAVE');
  writeAscii(v, 12, 'fmt ');
  v.setUint32(16, 16, true);
  v.setUint16(20, 1, true);
  v.setUint16(22, 1, true);
  v.setUint32(24, SAMPLE_RATE, true);
  v.setUint32(28, SAMPLE_RATE * 2, true);
  v.setUint16(32, 2, true);
  v.setUint16(34, 16, true);
  writeAscii(v, 36, 'data');
  v.setUint32(40, dataBytes, true);
  return buf;
}

interface FailedRecord {
  id: string;
  attempts: number;
  err: string;
  at: number;
  path: string;
  day: string;
  startMs: number;
  spkName: string;
  spkScore: number;
  overlap: boolean;
  peakDb: number;
}

export class SegmentStore {
  static save(ctx: common.Context, samples: Float32Array, startMs: number, index: number): SegFile {
    const day: string = dayKey(startMs);
    const dir: string = `${ctx.filesDir}/segments/${day}`;
    if (!fileIo.accessSync(dir)) {
      fileIo.mkdirSync(dir, true);
    }
    const id: string = `${day}_${startMs}_${index}`;
    const path: string = `${dir}/${timeKey(startMs)}_${startMs}_${index}.wav`;
    const i16: Int16Array = new Int16Array(samples.length);
    let peak: number = 0;
    for (let i = 0; i < samples.length; i++) {
      let s: number = samples[i];
      s = s > 1 ? 1 : (s < -1 ? -1 : s);
      const a: number = s < 0 ? -s : s;
      if (a > peak) {
        peak = a;
      }
      i16[i] = Math.round(s * 32767);
    }
    const peakDb: number = peak > 0 ? Math.round(20 * Math.log10(peak) * 10) / 10 : -99;
    const file: fileIo.File = fileIo.openSync(path,
      fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
    fileIo.writeSync(file.fd, wavHeader(i16.length * 2));
    fileIo.writeSync(file.fd, i16.buffer);
    fileIo.closeSync(file);
    const out: SegFile = {
      id: id,
      path: path,
      day: day,
      startMs: startMs,
      durMs: Math.round(samples.length * 1000 / SAMPLE_RATE),
      peakDb: peakDb,
    };
    log('seg_saved', `${id}:${out.durMs}ms:${peakDb}dB`);
    return out;
  }

  /** 任意路径落一段 WAV：给「按住说话」这类一次性识别用，不进 segments 时间轴。 */
  static saveAt(path: string, samples: Float32Array): number {
    const i16: Int16Array = new Int16Array(samples.length);
    for (let i = 0; i < samples.length; i++) {
      let s: number = samples[i];
      s = s > 1 ? 1 : (s < -1 ? -1 : s);
      i16[i] = Math.round(s * 32767);
    }
    try {
      const file: fileIo.File = fileIo.openSync(path,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(file.fd, wavHeader(i16.length * 2));
      fileIo.writeSync(file.fd, i16.buffer);
      fileIo.closeSync(file);
    } catch (e) {
      log('seg_saveat_error', `${e}`);
      return 0;
    }
    return Math.round(samples.length * 1000 / SAMPLE_RATE);
  }

  /** 按转写行找对应的段 WAV；老数据被清理时返回空串。 */
  static findSegment(ctx: common.Context, row: TranscriptRow): string {
    const dir: string = `${ctx.filesDir}/segments/${row.day}`;
    if (!fileIo.accessSync(dir)) {
      return '';
    }
    // 分句/分 turn 的 id 形如 <baseId>#1、<baseId>#t2，音频仍是 base 段 WAV。
    const hash: number = row.id.indexOf('#');
    const baseId: string = hash >= 0 ? row.id.substring(0, hash) : row.id;
    const parts: string[] = baseId.split('_');
    if (parts.length < 3) {
      return '';
    }
    const suffix: string = `_${parts[parts.length - 2]}_${parts[parts.length - 1]}.wav`;
    try {
      const names: string[] = fileIo.listFileSync(dir);
      for (let i = 0; i < names.length; i++) {
        if (names[i].endsWith(suffix)) {
          return `${dir}/${names[i]}`;
        }
      }
    } catch (e) {
      log('seg_find_error', `${e}`);
    }
    return '';
  }

  /**
   * 当天“保留的人声段”总毫秒（对齐原版 CaptureStats.speechMillis：VAD 保留片段时长，
   * 含切片前后滚/尾静音）。
   *
   * 为什么以 segments/<day>/*.wav 为准，而不是 Σ转写句 durMs：
   * 转写是下游消费者——离线排队、ASR 失败、本机回放被丢弃的段都不会进 transcripts，
   * 但它们作为人声段已经落盘。直接统计段文件，段关闭即可计入、重启不丢、不依赖转写结果；
   * 隐私删除/保留清理删掉 wav 后，目录列举自然不再计入，无需维护易漂移的累加器。
   *
   * 归属日按段开始时间所在目录（与落盘/转写一致）；跨午夜的段整段归开始日。
   * VAD 段通常不足 1 分钟，不做原版 SQL 那种 [0点,24点) overlap 拆分，边界差异可忽略。
   *
   * 段文件只写一次、写完不可变，按 path 缓存解析出的时长；跨天清空缓存。
   * 被删文件的缓存键会残留到跨天，量仅一天数百条路径，可接受。
   */
  private static speechCacheDay: string = '';
  private static speechCache: Map<string, number> = new Map<string, number>();

  static speechMillisOfDay(ctx: common.Context, day: string): number {
    const dir: string = `${ctx.filesDir}/segments/${day}`;
    let names: string[] = [];
    try {
      if (!fileIo.accessSync(dir)) {
        return 0;
      }
      names = fileIo.listFileSync(dir);
    } catch (e) {
      log('speech_list_error', `${day}:${e}`);
      return 0;
    }
    if (SegmentStore.speechCacheDay !== day) {
      SegmentStore.speechCacheDay = day;
      SegmentStore.speechCache.clear();
    }
    let total: number = 0;
    let counted: number = 0;
    for (let i = 0; i < names.length; i++) {
      const name: string = names[i];
      if (!name.endsWith('.wav')) {
        continue;
      }
      const path: string = `${dir}/${name}`;
      let dur: number | undefined = SegmentStore.speechCache.get(path);
      if (dur === undefined) {
        dur = SegmentStore.readWavDurationMs(path);
        if (dur > 0) {
          SegmentStore.speechCache.set(path, dur);
        }
      }
      if (dur > 0) {
        total += dur;
        counted++;
      }
    }
    log('speech_day', `${day}:${counted}seg:${total}ms`);
    return total;
  }

  /** 读 WAV 头算时长：优先 dataSize/byteRate；头不可读时按本应用固定 PCM16 单声道 16k 用文件大小兜底。 */
  private static readWavDurationMs(path: string): number {
    let fd: number = -1;
    try {
      const st = fileIo.statSync(path);
      if (st.size <= 44) {
        return 0;
      }
      fd = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY).fd;
      const headLen: number = 44;
      const buf: ArrayBuffer = new ArrayBuffer(headLen);
      const read: number = fileIo.readSync(fd, buf);
      fileIo.closeSync(fd);
      fd = -1;
      if (read >= 44) {
        const v: DataView = new DataView(buf);
        // 本应用写出的是标准 44 字节 PCM 头：28=byteRate，40=data chunk 字节数（小端）。
        const byteRate: number = v.getUint32(28, true);
        const dataSize: number = v.getUint32(40, true);
        if (byteRate > 0 && dataSize > 0) {
          return Math.round(dataSize * 1000 / byteRate);
        }
      }
      return Math.round((st.size - 44) * 1000 / (SAMPLE_RATE * 2));
    } catch (e) {
      if (fd >= 0) {
        try {
          fileIo.closeSync(fd);
        } catch (e2) {
        }
      }
      return 0;
    }
  }

  /** 临时 WAV（按 turn 切片重转用），落在 files/tmp_diar/ 下，用完即删。 */
  static writeTempWav(ctx: common.Context, name: string, samples: Float32Array): string {
    const dir: string = `${ctx.filesDir}/tmp_diar`;
    if (!fileIo.accessSync(dir)) {
      fileIo.mkdirSync(dir, true);
    }
    const path: string = `${dir}/${name}.wav`;
    const i16: Int16Array = new Int16Array(samples.length);
    for (let i = 0; i < samples.length; i++) {
      let s: number = samples[i];
      s = s > 1 ? 1 : (s < -1 ? -1 : s);
      i16[i] = Math.round(s * 32767);
    }
    const file: fileIo.File = fileIo.openSync(path,
      fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
    fileIo.writeSync(file.fd, wavHeader(i16.length * 2));
    fileIo.writeSync(file.fd, i16.buffer);
    fileIo.closeSync(file);
    return path;
  }

  static loadPending(ctx: common.Context): PendingJob[] {
    const path: string = `${ctx.filesDir}/asr_pending.json`;
    try {
      if (!fileIo.accessSync(path)) {
        return [];
      }
      const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
      const st = fileIo.statSync(path);
      const buf: ArrayBuffer = new ArrayBuffer(st.size);
      fileIo.readSync(f.fd, buf);
      fileIo.closeSync(f);
      const text: string = util.TextDecoder.create('utf-8')
        .decodeToString(new Uint8Array(buf));
      const list: PendingJob[] = JSON.parse(text) as PendingJob[];
      const alive: PendingJob[] = [];
      for (let i = 0; i < list.length; i++) {
        if (fileIo.accessSync(list[i].path)) {
          alive.push(list[i]);
        }
      }
      log('asr_pending_loaded', alive.length);
      return alive;
    } catch (e) {
      log('asr_pending_load_error', `${e}`);
      return [];
    }
  }

  static savePending(ctx: common.Context, jobs: PendingJob[]): void {
    const path: string = `${ctx.filesDir}/asr_pending.json`;
    try {
      const f: fileIo.File = fileIo.openSync(path,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(jobs));
      fileIo.closeSync(f);
    } catch (e) {
      log('asr_pending_save_error', `${e}`);
    }
  }

  private static looksAssistant(text: string): boolean {
    const t: string = text.replace(/\s/g, '');
    if (t.length < 2 || t.length > 80) {
      return false;
    }
    return /^(我在|在呢|有事叫我|好的[，,。.!！]|嗯[，,]你说|你说吧|(?:好的|收到)[，,]|这个点该|那煮个|我忙完了|手上没活了|我在听)/.test(t);
  }

  /**
   * 隐私删除留的墓碑：删掉的段 id（拆句统一记 base id）记在这里，
   * 转写线程慢半拍把同一段的结果写回来时，appendTranscript 看见墓碑直接丢掉，不能复活。
   * 文件：files/privacy_tombstones.json，只留最近 600 个，够挡住“删除后几秒内写回”即可。
   */
  private static tombPath(ctx: common.Context): string {
    return `${ctx.filesDir}/privacy_tombstones.json`;
  }

  static loadTombstones(ctx: common.Context): string[] {
    const path: string = SegmentStore.tombPath(ctx);
    if (!fileIo.accessSync(path)) {
      return [];
    }
    try {
      const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
      const st = fileIo.statSync(path);
      const buf: ArrayBuffer = new ArrayBuffer(st.size);
      fileIo.readSync(f.fd, buf);
      fileIo.closeSync(f);
      const raw: string = util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
      const arr: string[] = JSON.parse(raw) as string[];
      return arr ? arr : [];
    } catch (e) {
      log('privacy_tomb_load_error', `${e}`);
      return [];
    }
  }

  static markPrivacyDeleted(ctx: common.Context, baseIds: string[]): void {
    if (baseIds.length === 0) {
      return;
    }
    const list: string[] = SegmentStore.loadTombstones(ctx);
    for (let i = 0; i < baseIds.length; i++) {
      if (baseIds[i] !== '' && list.indexOf(baseIds[i]) < 0) {
        list.push(baseIds[i]);
      }
    }
    while (list.length > 600) {
      list.shift();
    }
    try {
      const f: fileIo.File = fileIo.openSync(SegmentStore.tombPath(ctx),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(list));
      fileIo.closeSync(f);
    } catch (e) {
      log('privacy_tomb_save_error', `${e}`);
    }
  }

  static appendTranscript(ctx: common.Context, row: TranscriptRow): void {
    // 这段刚被隐私删除（转写慢半拍才写回）：直接丢，绝不能删完又冒出来。
    const hashAt: number = row.id.indexOf('#');
    const baseId: string = hashAt >= 0 ? row.id.substring(0, hashAt) : row.id;
    if (SegmentStore.loadTombstones(ctx).indexOf(baseId) >= 0) {
      log('transcript_drop_privacy', `${row.id}:${row.text.length}`);
      return;
    }
    // 涛声自己扬声器在放试听/会话回放：麦克风把同一段声音又录了一遍。
    // 这种行直接不入原文，避免用户看到重复转写；不是简单改标“外放”。
    const playbackKind: string = PlaybackStore.kindAt(row.startMs, row.durMs);
    if (playbackKind === 'local') {
      log('transcript_drop_self_playback', `${row.id}:${row.text.length}`);
      return;
    }
    // 手机自己在放语音助手/音乐时，麦克风听到的是外放，不是屋里的人。
    if (row.spkName !== '' && playbackKind !== '') {
      log('transcript_external', `${row.id}:playback:${row.spkName}:${row.spkScore}`);
      row.spkName = '外放';
      row.spkScore = 0;
      row.overlap = true;
    } else if (row.spkName !== '' && row.spkName !== '我' && row.spkScore < 0.68 &&
      SegmentStore.looksAssistant(row.text)) {
      // 外放监测偶尔抓不到（例如助手走通话/私有通道）时，用助手固定应答兜底；
      // 只拦低置信度且句式高度像助手的话，避免误伤正常说话。
      log('transcript_external', `${row.id}:phrase:${row.spkName}:${row.spkScore}`);
      row.spkName = '外放';
      row.spkScore = 0;
      row.overlap = true;
    }
    const dir: string = `${ctx.filesDir}/transcripts`;
    if (!fileIo.accessSync(dir)) {
      fileIo.mkdirSync(dir, true);
    }
    const path: string = `${dir}/${row.day}.jsonl`;
    const f: fileIo.File = fileIo.openSync(path,
      fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.APPEND);
    fileIo.writeSync(f.fd, `${JSON.stringify(row)}\n`);
    fileIo.closeSync(f);
    SegmentStore.dropTranscriptCache(row.day);
    log('transcript_row', `${row.id}:${row.text.length}`);
  }

  // #232/#235 性能：原文 jsonl 按天缓存（mtime:size 签名）。
  // 单槽缓存在 #235 排查中发现会被「寻物看昨天+今天」交替顶掉，导致每 30 秒把 1800+ 行原文
  // 重新 decode + JSON.parse；改成按天多槽（最多 4 天），启动/切页/后台定时器都直接命中。
  // 任何本类写入后主动失效；外部改写（声纹标注/重判）会改变 mtime，签名不匹配自动重读。
  private static trCache: Map<string, TrCacheEntry> = new Map<string, TrCacheEntry>();
  private static trCacheDays: string[] = [];
  private static readonly TR_CACHE_MAX: number = 4;

  static loadTranscripts(ctx: common.Context, day: string): TranscriptRow[] {
    const path: string = `${ctx.filesDir}/transcripts/${day}.jsonl`;
    const rows: TranscriptRow[] = [];
    if (!fileIo.accessSync(path)) {
      SegmentStore.dropTranscriptCache(day);
      return rows;
    }
    try {
      const st = fileIo.statSync(path);
      const sig: string = `${st.mtime}:${st.size}`;
      const hit: TrCacheEntry | undefined = SegmentStore.trCache.get(day);
      if (hit !== undefined && hit.sig === sig) {
        return hit.rows.slice();
      }
      const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
      const buf: ArrayBuffer = new ArrayBuffer(st.size);
      fileIo.readSync(f.fd, buf);
      fileIo.closeSync(f);
      const text: string = util.TextDecoder.create('utf-8')
        .decodeToString(new Uint8Array(buf));
      const lines: string[] = text.split('\n');
      for (let i = 0; i < lines.length; i++) {
        const s: string = lines[i].trim();
        if (s !== '') {
          const o: TranscriptRow = JSON.parse(s) as TranscriptRow;
          if (!o.text) {
            o.text = '';
          }
          if (!o.spkName) {
            o.spkName = '';
          }
          if (!o.speaker) {
            o.speaker = 0;
          }
          rows.push(o);
        }
      }
      SegmentStore.trCache.set(day, { sig: sig, rows: rows.slice() });
      const oldIdx: number = SegmentStore.trCacheDays.indexOf(day);
      if (oldIdx >= 0) {
        SegmentStore.trCacheDays.splice(oldIdx, 1);
      }
      SegmentStore.trCacheDays.push(day);
      while (SegmentStore.trCacheDays.length > SegmentStore.TR_CACHE_MAX) {
        const evict: string | undefined = SegmentStore.trCacheDays.shift();
        if (evict !== undefined) {
          SegmentStore.trCache.delete(evict);
        }
      }
    } catch (e) {
      log('transcript_load_error', `${e}`);
    }
    log('transcript_rows_loaded', rows.length);
    return rows;
  }

  /** 原文文件被本类改写后丢掉缓存（外部写入靠 mtime:size 签名自动失效）。 */
  private static dropTranscriptCache(day: string): void {
    SegmentStore.trCache.delete(day);
    const at: number = SegmentStore.trCacheDays.indexOf(day);
    if (at >= 0) {
      SegmentStore.trCacheDays.splice(at, 1);
    }
  }

  /**
   * 改一句原文：原地改写 transcripts/<day>.jsonl，标 textManual，保留其它字段与说话人标注。
   * 返回是否命中。原文是整条链路的源头，改完文档/整理都从同一份数据重新生成。
   */
  static setText(ctx: common.Context, day: string, id: string, text: string): boolean {
    const path: string = `${ctx.filesDir}/transcripts/${day}.jsonl`;
    if (!fileIo.accessSync(path)) {
      return false;
    }
    try {
      const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
      const st = fileIo.statSync(path);
      const buf: ArrayBuffer = new ArrayBuffer(st.size);
      fileIo.readSync(f.fd, buf);
      fileIo.closeSync(f);
      const raw: string = util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
      const lines: string[] = raw.split('\n');
      const out: string[] = [];
      let hit: boolean = false;
      for (let i = 0; i < lines.length; i++) {
        const s: string = lines[i].trim();
        if (s === '') {
          continue;
        }
        const obj: Record<string, Object> = JSON.parse(s) as Record<string, Object>;
        if (`${obj.id}` === id) {
          obj.text = text;
          obj.textManual = true;
          obj.textEditedAt = Date.now();
          hit = true;
        }
        out.push(JSON.stringify(obj));
      }
      if (!hit) {
        return false;
      }
      const w: fileIo.File = fileIo.openSync(path,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(w.fd, `${out.join('\n')}\n`);
      fileIo.closeSync(w);
      SegmentStore.dropTranscriptCache(day);
      return true;
    } catch (e) {
      log('transcript_edit_error', `${e}`);
      return false;
    }
  }

  /**
   * 原文行手术：删掉 removeIds，把 insertRows 插到它们原本最靠前的位置。
   * 合并（N 行并 1 行）和拆分（1 行拆 N 行）都走这一条，只有一套写盘逻辑，
   * 行序仍是文件里的时间顺序，不靠 UI 列表顺序。
   */
  static spliceRows(ctx: common.Context, day: string, removeIds: string[],
    insertRows: TranscriptRow[]): boolean {
    const path: string = `${ctx.filesDir}/transcripts/${day}.jsonl`;
    if (!fileIo.accessSync(path)) {
      return false;
    }
    try {
      const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
      const st = fileIo.statSync(path);
      const buf: ArrayBuffer = new ArrayBuffer(st.size);
      fileIo.readSync(f.fd, buf);
      fileIo.closeSync(f);
      const raw: string = util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
      const lines: string[] = raw.split('\n');
      const kept: Record<string, Object>[] = [];
      let at: number = -1;
      let hit: boolean = false;
      for (let i = 0; i < lines.length; i++) {
        const s: string = lines[i].trim();
        if (s === '') {
          continue;
        }
        const obj: Record<string, Object> = JSON.parse(s) as Record<string, Object>;
        if (removeIds.indexOf(`${obj.id}`) >= 0) {
          if (at < 0) {
            at = kept.length;
          }
          hit = true;
          continue;
        }
        kept.push(obj);
      }
      if (!hit) {
        return false;
      }
      const put: number = at < 0 ? kept.length : at;
      const out: string[] = [];
      for (let i = 0; i <= kept.length; i++) {
        if (i === put) {
          for (let k = 0; k < insertRows.length; k++) {
            out.push(JSON.stringify(insertRows[k]));
          }
        }
        if (i < kept.length) {
          out.push(JSON.stringify(kept[i]));
        }
      }
      const w: fileIo.File = fileIo.openSync(path,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(w.fd, `${out.join('\n')}\n`);
      fileIo.closeSync(w);
      SegmentStore.dropTranscriptCache(day);
      return true;
    } catch (e) {
      log('transcript_splice_error', `${e}`);
      return false;
    }
  }

  static appendFailed(ctx: common.Context, job: PendingJob, err: string): void {
    const path: string = `${ctx.filesDir}/asr_failed.jsonl`;
    const f: fileIo.File = fileIo.openSync(path,
      fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.APPEND);
    // #247 写全任务字段，失败重试才能找回原音频；旧行只有 id/attempts/err/at，读取方自动忽略无 path 的。
    const rec: FailedRecord = {
      id: job.id, attempts: job.attempts, err: err, at: Date.now(),
      path: job.path, day: job.day, startMs: job.startMs, spkName: job.spkName,
      spkScore: job.spkScore, overlap: job.overlap === true, peakDb: job.peakDb !== undefined ? job.peakDb : 0,
    };
    fileIo.writeSync(f.fd, `${JSON.stringify(rec)}\n`);
    fileIo.closeSync(f);
  }

  static dayOf(ms: number): string {
    return dayKey(ms);
  }
}

