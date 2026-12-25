/**
 * 会话落盘：<filesDir>/sessions/<yyyyMMdd-HHmmss>/{audio.wav, segments.jsonl, meta.json}
 * WAV 先占位 44 字节头，边录边追加 PCM，停止时回填头。
 */
import { fileIo } from '@kit.CoreFileKit';
import { Context } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

const SAMPLE_RATE: number = 16000;

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function stamp(ms: number): string {
  const d: Date = new Date(ms);
  const day: string = `${d.getFullYear()}${pad2(d.getMonth() + 1)}${pad2(d.getDate())}`;
  const time: string = `${pad2(d.getHours())}${pad2(d.getMinutes())}${pad2(d.getSeconds())}`;
  return `${day}-${time}`;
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

export class SessionStore {
  /** 是否把整段 PCM 写成 audio.wav（默认关：只存人声段，省空间；调试可开）。 */
  static fullAudio: boolean = false;
  dir: string = '';
  wavPath: string = '';
  private file: fileIo.File | undefined = undefined;
  private sampleCount: number = 0;
  private startedAt: number = 0;
  private tier: number = 0;
  private threads: number = 1;
  private closed: boolean = false;

  open(context: Context, tier: number, threads: number): void {
    this.startedAt = Date.now();
    this.tier = tier;
    this.threads = threads;
    const root: string = `${context.filesDir}/sessions`;
    if (!fileIo.accessSync(root)) {
      fileIo.mkdirSync(root);
    }
    this.dir = `${root}/${stamp(this.startedAt)}`;
    if (!fileIo.accessSync(this.dir)) {
      fileIo.mkdirSync(this.dir);
    }
    this.wavPath = `${this.dir}/audio.wav`;
    if (SessionStore.fullAudio) {
      this.file = fileIo.openSync(this.wavPath, fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE);
      // 顺序写：先占位 44 字节头，filePointer 停在 44
      fileIo.writeSync(this.file.fd, wavHeader(0));
    }
    this.sampleCount = 0;
    this.closed = false;
    log('session_full_audio', SessionStore.fullAudio ? 1 : 0);
  }

  appendPcm(samples: Float32Array): void {
    if (!this.file || this.closed) {
      return;
    }
    const i16: Int16Array = new Int16Array(samples.length);
    for (let i = 0; i < samples.length; i++) {
      let s: number = samples[i];
      s = s > 1 ? 1 : (s < -1 ? -1 : s);
      i16[i] = Math.round(s * 32767);
    }
    // 顺序追加：不带 offset，filePointer 自增
    fileIo.writeSync(this.file.fd, i16.buffer);
    this.sampleCount += samples.length;
  }

  appendSegment(index: number, startSec: number, endSec: number, text: string, decodeMs: number, rtf: number): void {
    if (this.dir === '') {
      return;
    }
    const line: string = JSON.stringify({
      i: index,
      s: startSec,
      e: endSec,
      t: text,
      ms: decodeMs,
      rtf: rtf,
    });
    const path: string = `${this.dir}/segments.jsonl`;
    const segFile: fileIo.File = fileIo.openSync(path,
      fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.APPEND);
    fileIo.writeSync(segFile.fd, `${line}\n`);
    fileIo.closeSync(segFile);
  }

  close(): void {
    if (this.closed) {
      return;
    }
    const dataBytes: number = this.sampleCount * 2;
    if (this.file) {
      fileIo.lseek(this.file.fd, 0, fileIo.WhenceType.SEEK_SET);
      fileIo.writeSync(this.file.fd, wavHeader(dataBytes));
      fileIo.closeSync(this.file);
      this.file = undefined;
    }
    this.closed = true;
    const meta: string = JSON.stringify({
      startedAt: this.startedAt,
      endedAt: Date.now(),
      samples: this.sampleCount,
      sampleRate: SAMPLE_RATE,
      seconds: this.sampleCount / SAMPLE_RATE,
      dataBytes: dataBytes,
      fullAudio: SessionStore.fullAudio,
      tier: this.tier,
      threads: this.threads,
      arenaOff: true,
    });
    const metaPath: string = `${this.dir}/meta.json`;
    const metaFile: fileIo.File = fileIo.openSync(metaPath, fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE);
    fileIo.writeSync(metaFile.fd, meta);
    fileIo.closeSync(metaFile);

    log('session_dir', this.dir);
    log('session_samples', this.sampleCount);
    log('session_seconds', (this.sampleCount / SAMPLE_RATE).toFixed(3));
    log('session_wav_bytes', fileIo.accessSync(this.wavPath) ? fileIo.statSync(this.wavPath).size : 0);
    log('session_expect_wav_bytes', 44 + dataBytes);
    const segPath: string = `${this.dir}/segments.jsonl`;
    if (fileIo.accessSync(segPath)) {
      log('session_jsonl_bytes', fileIo.statSync(segPath).size);
    } else {
      log('session_jsonl_bytes', -1);
    }
  }

  seconds(): number {
    return this.sampleCount / SAMPLE_RATE;
  }
}

