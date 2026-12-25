/**
 * N7 夜间分享（对齐原版 NightShare 的两条出口）。
 *
 * 原版做两件事：
 * 1. `NightShare.export(nightId)`：在这一夜里挑“最响的一段鼾声”，截 15 秒转 m4a 分享给医生；
 * 2. `NightShare.exportClip(clipId,name)`：把任意一段录音整段导出，文件名用可读的中文。
 *
 * 差异（有意保留）：原版为了体积转 AAC，鸿蒙侧要接 AVCodec 编码器 + 时长校验，
 * 为一个 15 秒片段引入整套编码链路不划算。这里直接输出 16k/16bit 单声道 WAV
 * （15 秒约 470KB），任何设备/微信/邮件都能直接播，医生端不会遇到解码问题。
 *
 * 内存约定（第一性原理）：事件片段长度由检测逻辑决定，最长的一段有二十多分钟，
 * 若先把 WAV 整个读进 ArrayBuffer，几十 MB 的 native 分配会直接把进程打崩。
 * 因此这里所有操作都是“按区间流式读写”：扫描能量 1MB 一块、导出 1MB 一块，
 * 峰值常驻内存与文件大小无关。
 */
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { SleepEvent, SleepSession, SleepStore } from './SleepStore';
import { Deliver } from './Deliver';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';
const RATE: number = 16000;
/** 分享给医生的鼾声片段长度：15 秒够听到典型呼吸周期，又不至于文件太大。 */
const SHARE_SEC: number = 15;
/** 保留一天，和原版 NightShare.cleanup 一致。 */
const KEEP_MS: number = 24 * 3600000;
/** 能量块 0.5 秒：比呼吸周期短，能定位到具体哪口气最响。 */
const BLOCK: number = RATE / 2;
/** 一次读 64 个块（约 1MB），减少 readSync 次数又不放大内存。 */
const BLOCKS_PER_CHUNK: number = 64;
/** 只有时长 ≥1 小时的会话才算“一夜”；白天的试录片段不配当医生的样本。 */
const NIGHT_MIN_MS: number = 3600000;

interface WavHead {
  dataOff: number;
  dataBytes: number;
}

interface LoudPick {
  at: number;
  level: number;
}

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

/** 文件名里只留中文、字母、数字和少量安全符号；冒号斜杠在多数系统里会被拒。 */
function safeName(text: string): string {
  let out: string = '';
  for (let i = 0; i < text.length; i++) {
    const c: string = text.charAt(i);
    if (/[\u4e00-\u9fa5A-Za-z0-9 _-]/.test(c)) {
      out += c;
    } else if (c === ':' || c === '/' || c === '\\') {
      out += '点';
    }
  }
  out = out.trim();
  return out.length === 0 ? '夜里的声音' : out.substring(0, 40);
}

/** 写 44 字节 WAV 头；数据部分由调用方分块追加。 */
function writeHead(fd: number, dataBytes: number): void {
  const buf: ArrayBuffer = new ArrayBuffer(44);
  const dv: DataView = new DataView(buf);
  const put = (off: number, s: string): void => {
    for (let i = 0; i < s.length; i++) {
      dv.setUint8(off + i, s.charCodeAt(i));
    }
  };
  put(0, 'RIFF');
  dv.setUint32(4, 36 + dataBytes, true);
  put(8, 'WAVE');
  put(12, 'fmt ');
  dv.setUint32(16, 16, true);
  dv.setUint16(20, 1, true);
  dv.setUint16(22, 1, true);
  dv.setUint32(24, RATE, true);
  dv.setUint32(28, RATE * 2, true);
  dv.setUint16(32, 2, true);
  dv.setUint16(34, 16, true);
  put(36, 'data');
  dv.setUint32(40, dataBytes, true);
  fileIo.writeSync(fd, buf, { offset: 0, length: 44 });
}

export class NightShare {
  /**
   * 读 WAV 头找 data 区间。按 chunk 遍历而不是写死 44 字节：
   * 系统或别的工具转出来的 WAV 常带 LIST/fact 块，头长度不固定。
   */
  private static head(fd: number, size: number): WavHead {
    const out: WavHead = { dataOff: -1, dataBytes: 0 };
    const head: ArrayBuffer = new ArrayBuffer(12);
    if (fileIo.readSync(fd, head, { offset: 0, length: 12 }) < 12) {
      return out;
    }
    const hv: DataView = new DataView(head);
    if (hv.getUint8(0) !== 0x52 || hv.getUint8(8) !== 0x57) {
      // 不是 RIFF/WAVE：按裸 PCM 处理，从 0 开始。
      out.dataOff = 0;
      out.dataBytes = size;
      return out;
    }
    let off: number = 12;
    const cb: ArrayBuffer = new ArrayBuffer(8);
    const cv: DataView = new DataView(cb);
    while (off + 8 <= size) {
      if (fileIo.readSync(fd, cb, { offset: off, length: 8 }) < 8) {
        break;
      }
      const id: string = String.fromCharCode(cv.getUint8(0), cv.getUint8(1),
        cv.getUint8(2), cv.getUint8(3));
      const len: number = cv.getUint32(4, true);
      if (id === 'data') {
        out.dataOff = off + 8;
        const rest: number = size - out.dataOff;
        out.dataBytes = (len > 0 && len <= rest) ? len : rest;
        return out;
      }
      off += 8 + len + (len % 2);
    }
    return out;
  }

  /**
   * 流式扫描，找这段录音里最响的 15 秒（对齐原版 NightExports.loudestStart）。
   * 0.5 秒块能量 + 30 块滑动求和；内存只占一个 1MB 读缓冲。
   */
  static loudestAt(path: string): LoudPick {
    const out: LoudPick = { at: 0, level: 0 };
    let fd: number = -1;
    try {
      const size: number = fileIo.statSync(path).size;
      if (size < 100) {
        return out;
      }
      fd = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY).fd;
      const h: WavHead = NightShare.head(fd, size);
      if (h.dataOff < 0 || h.dataBytes < 2) {
        return out;
      }
      const total: number = Math.floor(h.dataBytes / 2);
      const win: number = SHARE_SEC * RATE;
      const per: number = Math.floor(win / BLOCK);
      const nBlocks: number = Math.floor(total / BLOCK);
      if (nBlocks < 1) {
        return out;
      }
      const blockBytes: number = BLOCK * 2;
      const ring: number[] = new Array<number>(per).fill(0);
      let sum: number = 0;
      let bestSum: number = -1;
      let bestBlock: number = 0;
      for (let b0 = 0; b0 < nBlocks; b0 += BLOCKS_PER_CHUNK) {
        const cnt: number = Math.min(BLOCKS_PER_CHUNK, nBlocks - b0);
        const bytes: number = cnt * blockBytes;
        const buf: ArrayBuffer = new ArrayBuffer(bytes);
        const got: number = fileIo.readSync(fd, buf,
          { offset: h.dataOff + b0 * blockBytes, length: bytes });
        const avail: number = Math.min(cnt, Math.floor(got / blockBytes));
        const pcm: Int16Array = new Int16Array(buf, 0, avail * BLOCK);
        for (let j = 0; j < avail; j++) {
          let e: number = 0;
          const base: number = j * BLOCK;
          for (let k = 0; k < BLOCK; k++) {
            const v: number = pcm[base + k];
            e += v * v;
          }
          e = e / BLOCK;
          const idx: number = (b0 + j) % per;
          sum += e - ring[idx];
          ring[idx] = e;
          if (b0 + j >= per - 1 && sum > bestSum) {
            bestSum = sum;
            bestBlock = b0 + j - per + 1;
          }
        }
      }
      if (bestSum < 0) {
        // 整段不足 15 秒：全段就是最响的一段。
        out.at = 0;
        out.level = sum / Math.max(1, nBlocks);
      } else {
        out.at = bestBlock * BLOCK;
        out.level = bestSum / per;
      }
    } catch (e) {
      log('night_share_scan_error', `${path}:${e}`);
    }
    NightShare.close(fd);
    return out;
  }

  private static close(fd: number): void {
    if (fd < 0) {
      return;
    }
    try {
      fileIo.closeSync(fd);
    } catch (e) {
      log('night_share_close_error', `${e}`);
    }
  }

  /** 只读指定区间，不碰文件其余部分。 */
  static readSlice(path: string, atSample: number, samples: number): Int16Array {
    let fd: number = -1;
    try {
      const size: number = fileIo.statSync(path).size;
      fd = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY).fd;
      const h: WavHead = NightShare.head(fd, size);
      if (h.dataOff < 0 || h.dataBytes < 2) {
        return new Int16Array(0);
      }
      const total: number = Math.floor(h.dataBytes / 2);
      const from: number = Math.max(0, Math.min(atSample, total));
      const cnt: number = Math.min(samples, total - from);
      if (cnt < 1) {
        return new Int16Array(0);
      }
      const bytes: number = cnt * 2;
      const buf: ArrayBuffer = new ArrayBuffer(bytes);
      const got: number = fileIo.readSync(fd, buf,
        { offset: h.dataOff + from * 2, length: bytes });
      return new Int16Array(buf, 0, Math.floor(got / 2));
    } catch (e) {
      log('night_share_read_error', `${path}:${e}`);
      return new Int16Array(0);
    } finally {
      NightShare.close(fd);
    }
  }

  /** 把一段区间直接写成新的 WAV；1MB 一块搬运，长片段也不会撑爆内存。 */
  static copyRange(src: string, atSample: number, samples: number, dst: string): boolean {
    let inFd: number = -1;
    let outFd: number = -1;
    try {
      const size: number = fileIo.statSync(src).size;
      inFd = fileIo.openSync(src, fileIo.OpenMode.READ_ONLY).fd;
      const h: WavHead = NightShare.head(inFd, size);
      if (h.dataOff < 0 || h.dataBytes < 2) {
        return false;
      }
      const total: number = Math.floor(h.dataBytes / 2);
      const from: number = Math.max(0, Math.min(atSample, total));
      const cnt: number = Math.min(samples, total - from);
      if (cnt < 1) {
        return false;
      }
      outFd = fileIo.openSync(dst,
        fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC).fd;
      writeHead(outFd, cnt * 2);
      const stepBytes: number = 1 << 20;
      let done: number = 0;
      const totalBytes: number = cnt * 2;
      while (done < totalBytes) {
        const bytes: number = Math.min(stepBytes, totalBytes - done);
        const buf: ArrayBuffer = new ArrayBuffer(bytes);
        const got: number = fileIo.readSync(inFd, buf,
          { offset: h.dataOff + from * 2 + done, length: bytes });
        if (got <= 0) {
          break;
        }
        fileIo.writeSync(outFd, buf, { offset: 44 + done, length: got });
        done += got;
      }
      return done === totalBytes;
    } catch (e) {
      log('night_share_copy_error', `${src}:${e}`);
      return false;
    } finally {
      NightShare.close(inFd);
      NightShare.close(outFd);
    }
  }

  /** 写整段 PCM（只用于 15 秒切片这种小数据）。 */
  static writePcm(path: string, pcm: Int16Array): boolean {
    let fd: number = -1;
    try {
      fd = fileIo.openSync(path,
        fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC).fd;
      writeHead(fd, pcm.length * 2);
      const buf: ArrayBuffer = new ArrayBuffer(pcm.length * 2);
      const dv: DataView = new DataView(buf);
      for (let i = 0; i < pcm.length; i++) {
        dv.setInt16(i * 2, pcm[i], true);
      }
      fileIo.writeSync(fd, buf, { offset: 44, length: pcm.length * 2 });
      return true;
    } catch (e) {
      log('night_share_write_error', `${e}`);
      return false;
    } finally {
      NightShare.close(fd);
    }
  }

  private static ensureDir(ctx: common.Context): string {
    const dir: string = `${ctx.filesDir}/export/share`;
    try {
      if (!fileIo.accessSync(dir)) {
        fileIo.mkdirSync(dir, true);
      }
    } catch (e) {
      log('night_share_dir_error', `${e}`);
    }
    return dir;
  }

  /** 清掉一天前的分享副本，避免 files 目录越积越大。 */
  static cleanup(ctx: common.Context): void {
    const dir: string = `${ctx.filesDir}/export/share`;
    try {
      if (!fileIo.accessSync(dir)) {
        return;
      }
      const names: string[] = fileIo.listFileSync(dir);
      const now: number = Date.now();
      for (let i = 0; i < names.length; i++) {
        const p: string = `${dir}/${names[i]}`;
        try {
          const st: fileIo.Stat = fileIo.statSync(p);
          if (st.isFile() && now - st.mtime * 1000 > KEEP_MS) {
            fileIo.unlinkSync(p);
          }
        } catch (e) {
          log('night_share_clean_error', `${e}`);
        }
      }
    } catch (e) {
      log('night_share_clean_dir_error', `${e}`);
    }
  }

  /**
   * 交付一个文件：分享面板 → 数据发送 → 另存为 → 路径进剪贴板。
   * 具体实现统一在 core/Deliver，诊断包走同一套，不再各写一份分享代码。
   */
  static async deliver(ctx: common.UIAbilityContext, path: string, title: string): Promise<string> {
    const name: string = path.substring(path.lastIndexOf('/') + 1);
    const msg: string = await Deliver.shareFile(ctx, path, {
      title: `${title}.wav`,
      utd: 'general.file',
      mimes: ['audio/wav', 'audio/*'],
      saveName: name === '' ? `${title}.wav` : name,
      verb: '已导出',
    });
    log('night_share_deliver', msg);
    return msg;
  }

  /**
   * 分享“最响的一段鼾声”（原版 NightShare.export）。
   *
   * 候选池只收“整夜会话（≥1 小时）里被判成鼾声、且不是疑似媒体”的事件：
   * 白天几分钟的试录也带 snore 事件，但那是测试噪声，给医生听没有意义。
   */
  static async loudestSnore(ctx: common.UIAbilityContext, sessions: SleepSession[]): Promise<string> {
    const t0: number = Date.now();
    let bestPath: string = '';
    let bestAt: number = 0;
    let bestLevel: number = -1;
    let bestEventMs: number = 0;
    let scanned: number = 0;
    for (let i = 0; i < sessions.length; i++) {
      const s: SleepSession = sessions[i];
      if (s.endMs - s.startMs < NIGHT_MIN_MS) {
        continue;
      }
      const events: SleepEvent[] = s.events ?? [];
      for (let k = 0; k < events.length; k++) {
        const e: SleepEvent = events[k];
        if (e.kind !== 'snore' || e.clip === '' || e.label === 'media') {
          continue;
        }
        const p: string = SleepStore.clipAbs(ctx, s, e.clip);
        const pick: LoudPick = NightShare.loudestAt(p);
        scanned++;
        if (pick.level > bestLevel) {
          bestLevel = pick.level;
          bestPath = p;
          bestAt = pick.at;
          bestEventMs = e.startMs;
        }
      }
    }
    log('night_share_scan', `${scanned}seg:${Date.now() - t0}ms`);
    if (bestPath === '') {
      return '这几天没有可分享的鼾声片段';
    }
    const pcm: Int16Array = NightShare.readSlice(bestPath, bestAt, SHARE_SEC * RATE);
    if (pcm.length < RATE) {
      return '这段录音读不出来，可能已经被清理';
    }
    NightShare.cleanup(ctx);
    const d: Date = new Date(bestEventMs);
    const name: string = safeName(`鼾声 ${d.getMonth() + 1}月${d.getDate()}日 ` +
      `${pad2(d.getHours())}点${pad2(d.getMinutes())}分`);
    const path: string = `${NightShare.ensureDir(ctx)}/${name}.wav`;
    if (!NightShare.writePcm(path, pcm)) {
      return '导出失败：检查存储空间';
    }
    const msg: string = await NightShare.deliver(ctx, path, name);
    log('night_share_snore', `${name}:${pcm.length}:${msg}`);
    return msg;
  }

  /** 整段导出某条事件（原版 NightShare.exportClip）；流式复制，多长都不怕。 */
  static async clip(ctx: common.UIAbilityContext, s: SleepSession, e: SleepEvent, label: string): Promise<string> {
    const src: string = SleepStore.clipAbs(ctx, s, e.clip);
    const d: Date = new Date(e.startMs);
    const name: string = safeName(`${label} ${d.getMonth() + 1}月${d.getDate()}日 ` +
      `${pad2(d.getHours())}点${pad2(d.getMinutes())}分`);
    NightShare.cleanup(ctx);
    const path: string = `${NightShare.ensureDir(ctx)}/${name}.wav`;
    const ms: number = Math.max(1000, e.endMs - e.startMs);
    const ok: boolean = NightShare.copyRange(src, 0, Math.ceil(ms * RATE / 1000), path);
    if (!ok) {
      return '这段录音已经不在本地了';
    }
    const msg: string = await NightShare.deliver(ctx, path, name);
    log('night_share_clip', `${name}:${ms}:${msg}`);
    return msg;
  }
}
