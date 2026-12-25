/**
 * 通用 WAV 读写：解析头、按采样区间搬运、写头、写静音。
 *
 * 为什么要单独一个模块：段文件是 16k/单声道/16bit PCM，导出、切片、拼接都要用同一套搬运逻辑。
 * 头按 chunk 遍历而不是写死 44 字节——系统或别的工具转出来的 WAV 常带 LIST/fact 块。
 */
import { fileIo } from '@kit.CoreFileKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

const TAG: string = 'Wav';

/** 段文件统一采样率（Recorder.SAMPLE_RATE）。 */
export const WAV_RATE: number = 16000;

export interface WavHead {
  /** data 块第一个字节在文件中的偏移；-1 表示读不出。 */
  dataOff: number;
  dataBytes: number;
}

function log(k: string, v: string | number): void {
  hilog.info(0x0001, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

export class Wav {
  /** 读 WAV 头找 data 区间。不是 RIFF/WAVE 就按裸 PCM 处理（从 0 开始）。 */
  static head(fd: number, size: number): WavHead {
    const out: WavHead = { dataOff: -1, dataBytes: 0 };
    if (size < 12) {
      return out;
    }
    const head: ArrayBuffer = new ArrayBuffer(12);
    if (fileIo.readSync(fd, head, { offset: 0, length: 12 }) < 12) {
      return out;
    }
    const hv: DataView = new DataView(head);
    if (hv.getUint8(0) !== 0x52 || hv.getUint8(8) !== 0x57) {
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

  /** 打开文件读头，返回 data 区间与总采样数。失败给 -1/0。 */
  static inspect(path: string): WavHead {
    let fd: number = -1;
    try {
      const size: number = fileIo.statSync(path).size;
      fd = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY).fd;
      return Wav.head(fd, size);
    } catch (e) {
      log('inspect_error', `${path}:${e}`);
      return { dataOff: -1, dataBytes: 0 };
    } finally {
      Wav.close(fd);
    }
  }

  /** 总采样数（16bit 单声道）。 */
  static totalSamples(path: string): number {
    const h: WavHead = Wav.inspect(path);
    return h.dataOff < 0 ? 0 : Math.floor(h.dataBytes / 2);
  }

  /** 写 44 字节标准头；数据部分由调用方按 offset=44 起追加。 */
  static writeHead(fd: number, dataBytes: number): void {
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
    dv.setUint32(24, WAV_RATE, true);
    dv.setUint32(28, WAV_RATE * 2, true);
    dv.setUint16(32, 2, true);
    dv.setUint16(34, 16, true);
    put(36, 'data');
    dv.setUint32(40, dataBytes, true);
    fileIo.writeSync(fd, buf, { offset: 0, length: 44 });
  }

  /**
   * 把 src 的第 atSample 起 samples 个采样追加到已打开的 dst（从 dstOffset 字节处写）。
   * 1MB 一块搬运，长音频也不会撑爆内存。返回实际写入的采样数。
   */
  static appendRange(dstFd: number, dstOffset: number, src: string,
    atSample: number, samples: number): number {
    let inFd: number = -1;
    try {
      const size: number = fileIo.statSync(src).size;
      inFd = fileIo.openSync(src, fileIo.OpenMode.READ_ONLY).fd;
      const h: WavHead = Wav.head(inFd, size);
      if (h.dataOff < 0 || h.dataBytes < 2) {
        return 0;
      }
      const total: number = Math.floor(h.dataBytes / 2);
      const from: number = Math.max(0, Math.min(atSample, total));
      const cnt: number = Math.min(samples, total - from);
      if (cnt < 1) {
        return 0;
      }
      const stepBytes: number = 1 << 20;
      const totalBytes: number = cnt * 2;
      let done: number = 0;
      while (done < totalBytes) {
        const bytes: number = Math.min(stepBytes, totalBytes - done);
        const buf: ArrayBuffer = new ArrayBuffer(bytes);
        const got: number = fileIo.readSync(inFd, buf,
          { offset: h.dataOff + from * 2 + done, length: bytes });
        if (got <= 0) {
          break;
        }
        fileIo.writeSync(dstFd, buf, { offset: dstOffset + done, length: got });
        done += got;
      }
      return Math.floor(done / 2);
    } catch (e) {
      log('append_error', `${src}:${e}`);
      return 0;
    } finally {
      Wav.close(inFd);
    }
  }

  /** 往 dst 写 n 个 0 采样（静音）。返回写入的采样数。 */
  static appendSilence(dstFd: number, dstOffset: number, samples: number): number {
    if (samples < 1) {
      return 0;
    }
    const step: number = 1 << 16;
    let done: number = 0;
    while (done < samples) {
      const n: number = Math.min(step, samples - done);
      const buf: ArrayBuffer = new ArrayBuffer(n * 2);
      fileIo.writeSync(dstFd, buf, { offset: dstOffset + done * 2, length: n * 2 });
      done += n;
    }
    return samples;
  }

  static openWrite(path: string): number {
    return fileIo.openSync(path,
      fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC).fd;
  }

  static close(fd: number): void {
    if (fd < 0) {
      return;
    }
    try {
      fileIo.closeSync(fd);
    } catch (e) {
      log('close_error', `${e}`);
    }
  }

  static remove(path: string): void {
    try {
      if (fileIo.accessSync(path)) {
        fileIo.unlinkSync(path);
      }
    } catch (e) {
      log('remove_error', `${path}:${e}`);
    }
  }

  static bytes(samples: number): number {
    return 44 + samples * 2;
  }

  static msToSamples(ms: number): number {
    return Math.round(ms * WAV_RATE / 1000);
  }
}
