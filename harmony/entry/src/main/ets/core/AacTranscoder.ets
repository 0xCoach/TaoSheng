/**
 * M4A 转码的主线程封装：只负责把 native 编码丢到任务池、等结果、超时兜底，
 * 以及量出「这台机器实际会用多少码率」。
 *
 * 为什么用 TaskPool 而不是自建 ThreadWorker：
 * 系统对每个进程的 EAWorker 线程数有硬上限（本机实测 3 个），
 * App 里 ASR / 睡眠检测 / 声纹已经各占一个常驻 worker，
 * 再 new 一个必然抛 "Cannot attach current thread, reached the limit of EAWorkers"，
 * worker 的 abc 都读不出来，编码一次都不会执行。TaskPool 是任务池，排队而不抢死配额。
 *
 * 为什么要探测码率：AAC 编码器会忽略 OH_MD_KEY_BITRATE，按自己的默认值编（本机实测 96kbps）。
 * 如果 UI 还用「我们想要的 32k」估体积，就会预估 11MB、导出 35MB —— 这就是假压缩。
 * 所以先拿 10 秒噪声编一遍量出真实码率，UI 预估和导出走同一个数。
 *
 * 转码本身见 cpp/aac_export.cpp。失败一律退回 WAV，不产出半成品。
 */
import { taskpool } from '@kit.ArkTS';
import { fileIo as fs } from '@kit.CoreFileKit';
import { encodeWavToM4a, aacBitrate } from 'libtaoaac.so';
import { hilog } from '@kit.PerformanceAnalysisKit';

const TAG: string = 'AacTranscoder';
/** 我们「想要」的码率：语音够用。编码器不认时以 probe 量到的真实值为准。 */
export const AAC_BITRATE: number = 32000;
/** 兜底：一小时音频在真机约十几秒，10 分钟还没回来就认定卡死。 */
const HARD_TIMEOUT_MS: number = 10 * 60 * 1000;
/** 探测用的时长：10 秒噪声，够长到容器的 1KB 头可以忽略。 */
const PROBE_SECONDS: number = 10;

export interface AacResult {
  ok: boolean;
  bytes: number;
  /** native 返回码：>=0 成功（即字节数），<0 见 cpp 里的错误码表。 */
  code: number;
}

/**
 * 并发函数：在任务池线程里跑 native 编码。
 * 只能用它自己的参数，不能碰页面状态——这是 TaskPool 的硬约束，也正合适：编码就是纯计算。
 */
@Concurrent
function encodeJob(inPath: string, outPath: string, bitrate: number): number {
  return encodeWavToM4a(inPath, outPath, bitrate);
}

function log(k: string, v: string | number): void {
  hilog.info(0x0001, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

/** 写一个 10 秒噪声 WAV：噪声能让编码器真按目标码率干活，静音会被 VBR 压成接近 0。 */
function writeProbeWav(path: string): boolean {
  const samples: number = 16000 * PROBE_SECONDS;
  const dataBytes: number = samples * 2;
  const total: number = 44 + dataBytes;
  const buf: ArrayBuffer = new ArrayBuffer(total);
  const u8: Uint8Array = new Uint8Array(buf);
  const dv: DataView = new DataView(buf);
  const put = (off: number, s: string): void => {
    for (let i = 0; i < s.length; i++) {
      u8[off + i] = s.charCodeAt(i);
    }
  };
  put(0, 'RIFF');
  dv.setUint32(4, total - 8, true);
  put(8, 'WAVE');
  put(12, 'fmt ');
  dv.setUint32(16, 16, true);
  dv.setUint16(20, 1, true);
  dv.setUint16(22, 1, true);
  dv.setUint32(24, 16000, true);
  dv.setUint32(28, 32000, true);
  dv.setUint16(32, 2, true);
  dv.setUint16(34, 16, true);
  put(36, 'data');
  dv.setUint32(40, dataBytes, true);
  const pcm: Int16Array = new Int16Array(buf, 44);
  let seed: number = 12345;
  for (let i = 0; i < samples; i++) {
    seed = (seed * 1103515245 + 12345) & 0x7FFFFFFF;
    pcm[i] = ((seed >> 9) % 6000) - 3000;   // ±3000 ≈ -20dBFS，接近正常说话
  }
  let file: fs.File | null = null;
  try {
    file = fs.openSync(path, fs.OpenMode.CREATE | fs.OpenMode.READ_WRITE | fs.OpenMode.TRUNC);
    fs.writeSync(file.fd, buf);
  } catch (e) {
    log('probe_write_fail', `${e}`);
    return false;
  } finally {
    if (file !== null) {
      try {
        fs.closeSync(file);
      } catch (e) {
        log('probe_close_fail', `${e}`);
      }
    }
  }
  return true;
}

export class AacTranscoder {
  private static measured: number = 0;

  /**
   * 编码器真实码率（bps）。
   * 第一次调用会做一次 10 秒噪声试编，之后走缓存；失败就退回 32k（会让预估偏大，绝不偏小）。
   */
  static bitrate(dir: string = ''): number {
    if (AacTranscoder.measured > 0) {
      return AacTranscoder.measured;
    }
    // 先问能力区间，把明显不可能的期望值夹一下（有些机型下限就比 32k 高）。
    let want: number = AAC_BITRATE;
    try {
      const capped: number = Number(aacBitrate(AAC_BITRATE));
      if (capped > 0) {
        want = capped;
      }
    } catch (e) {
      log('bitrate_query_throw', `${e}`);
    }
    if (dir === '') {
      return want;
    }
    const wav: string = `${dir}/.probe_10s.wav`;
    const m4a: string = `${dir}/.probe_10s.m4a`;
    try {
      if (!writeProbeWav(wav)) {
        return want;
      }
      const bytes: number = Number(encodeWavToM4a(wav, m4a, want));
      if (bytes > 0) {
        // 10 秒产物 → 字节×8/10 就是实际码率；扣掉约 1KB 容器头，避免把壳算进码率。
        AacTranscoder.measured = Math.max(8000, Math.round((bytes - 1024) * 8 / PROBE_SECONDS));
        log('probe_bitrate', `${AacTranscoder.measured}:want=${want}:bytes=${bytes}`);
        return AacTranscoder.measured;
      }
      log('probe_encode_code', bytes);
    } catch (e) {
      log('probe_throw', `${e}`);
    } finally {
      try {
        fs.unlinkSync(wav);
      } catch (e) {
        log('probe_clean_wav', `${e}`);
      }
      try {
        fs.unlinkSync(m4a);
      } catch (e) {
        log('probe_clean_m4a', `${e}`);
      }
    }
    return want;
  }

  static async encode(inPath: string, outPath: string, bitrate: number = AAC_BITRATE): Promise<AacResult> {
    try {
      const t: taskpool.Task = new taskpool.Task(encodeJob, inPath, outPath, bitrate);
      // execute(task, configs)：优先级与超时都走 Configs，第二参绝不能塞裸毫秒（会被判参数错误）。
      const cfg: taskpool.Configs = { priority: taskpool.Priority.MEDIUM, timeout: HARD_TIMEOUT_MS };
      const raw: Object = await taskpool.execute(t, cfg);
      const code: number = Number(raw);
      const r: AacResult = { ok: code >= 0, bytes: code > 0 ? code : 0, code: code };
      log('encode_result', `${r.ok}:${r.bytes}:${r.code}`);
      return r;
    } catch (e) {
      // 超时（BusinessError 4060113）与 native 抛异常都落这里，让上层保留 WAV。
      log('encode_throw', `${e}`);
      return { ok: false, bytes: 0, code: -96 };
    }
  }
}
