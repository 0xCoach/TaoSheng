/**
 * 豆包大模型语音识别（火山方舟 wss）通道。
 *
 * 协议逐字节对齐原版 TaoSheng（transcribe/DoubaoProtocol + net/NetDoubao）：
 *  - 握手：wss + X-Api-Key / X-Api-Resource-Id / X-Api-Connect-Id 三个请求头；
 *  - 二进制帧：8 字节大端帧头，kind1=配置(JSON)，kind2=音频(raw pcm)，flags 位 2=结束包；
 *  - 回包：kind9=结果，kind15=错误；utterances 带起止毫秒与 speaker_id。
 *
 * 鉴权复用 ark（火山方舟 Agent Plan）的 Key：本机私有密钥 `files/local_secrets.json` 的 `ark.apiKey`，不单独存一份。
 * Agent Plan 走套餐专属地址（路径多一段 plan/），请求头、资源编号与收发协议不变。
 *
 * 音频：本机段是 16k / 16bit / 单声道 WAV，这里剥掉 WAV 头取 PCM 裸字节上传。
 */
import { webSocket } from '@kit.NetworkKit';
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { common } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Hotwords } from './Hotwords';
import { AppFlags } from './Settings';
import { AsrResult, AsrSegment } from './CloudAsr';
import { LocalSecrets, ProviderLocal, HeaderPair } from './LocalSecrets';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

/** 普通地址；Agent Plan 把 /api/v3/sauc/ 换成 /api/v3/plan/sauc/。 */
const DOUBAO_URL: string = 'wss://openspeech.bytedance.com/api/v3/sauc/bigmodel_nostream';
const DOUBAO_RESOURCE: string = 'volc.seedasr.sauc.duration';

/** 帧头位定义（对齐原版 DoubaoProtocol.frame / parse）。 */
const KIND_CONFIG: number = 1;
const KIND_AUDIO: number = 2;
const KIND_RESULT: number = 9;
const KIND_ERROR: number = 15;
const FLAG_FINAL: number = 2;
const SERIAL_JSON: number = 1;

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

/** 一段识别结果，时间单位毫秒（对齐 CloudAsr.AsrSegment：秒）。 */
interface Utterance {
  text: string;
  startMs: number;
  endMs: number;
  speaker: string;
}

interface DoubaoHotword { word: string; }
interface DoubaoHotwordBody { hotwords: DoubaoHotword[]; }
interface DoubaoAudioCfg { format: string; codec: string; rate: number; bits: number; channel: number; }
interface DoubaoRequestCfg {
  model_name: string;
  enable_itn: boolean;
  enable_punc: boolean;
  enable_speaker_info: boolean;
  show_utterances: boolean;
  ssd_version: string;
  result_type: string;
  corpus?: Record<string, string>;
}
interface DoubaoUserCfg { uid: string; }
interface DoubaoConfigCfg {
  user: DoubaoUserCfg;
  audio: DoubaoAudioCfg;
  request: DoubaoRequestCfg;
}

function readFileBytes(path: string): Uint8Array {
  const st: fileIo.Stat = fileIo.statSync(path);
  const buf: ArrayBuffer = new ArrayBuffer(st.size);
  const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
  const n: number = fileIo.readSync(f.fd, buf);
  fileIo.closeSync(f);
  return new Uint8Array(buf.slice(0, n));
}

/** 从 WAV 字节里取 PCM 裸字节：定位 data chunk；找不到回落 44 字节头。 */
function extractPcm(wav: Uint8Array): Uint8Array {
  if (wav.length < 12 || wav[0] !== 0x52 || wav[1] !== 0x49 || wav[2] !== 0x46 || wav[3] !== 0x46) {
    // 非 WAV（已是裸 PCM 或其它）：原样返回，交给服务端按格式处理。
    return wav;
  }
  let off: number = 12;
  while (off + 8 <= wav.length) {
    const id: string = String.fromCharCode(wav[off], wav[off + 1], wav[off + 2], wav[off + 3]);
    const size: number = (wav[off + 4] << 24) | (wav[off + 5] << 16) | (wav[off + 6] << 8) | wav[off + 7];
    const dataStart: number = off + 8;
    if (id === 'data') {
      const end: number = Math.min(wav.length, dataStart + size);
      return wav.slice(dataStart, end);
    }
    off = dataStart + size + (size % 2); // WAV chunk 按偶数字节对齐
  }
  // 回落：44 字节标准头。
  return wav.slice(Math.min(44, wav.length));
}

/** 大端写入 4 字节长度。 */
function putU32(buf: Uint8Array, at: number, value: number): void {
  buf[at] = (value >>> 24) & 0xff;
  buf[at + 1] = (value >>> 16) & 0xff;
  buf[at + 2] = (value >>> 8) & 0xff;
  buf[at + 3] = value & 0xff;
}

/** 组一帧：8 字节头 + payload。 */
function frame(kind: number, flags: number, payload: Uint8Array, json: boolean): Uint8Array {
  const out: Uint8Array = new Uint8Array(8 + payload.length);
  out[0] = 0x11;
  out[1] = ((kind << 4) | flags) & 0xff;
  out[2] = ((json ? SERIAL_JSON : 0) << 4) & 0xff;
  out[3] = 0;
  putU32(out, 4, payload.length);
  out.set(payload, 8);
  return out;
}

function configFrame(hotwords: string[]): Uint8Array {
  const req: DoubaoRequestCfg = {
    model_name: 'bigmodel',
    enable_itn: true,
    enable_punc: true,
    enable_speaker_info: true,
    show_utterances: true,
    ssd_version: '200',
    result_type: 'single',
  };
  if (hotwords.length > 0) {
    const words: DoubaoHotword[] = hotwords.map((w: string): DoubaoHotword => ({ word: w }));
    const body: DoubaoHotwordBody = { hotwords: words };
    const corpus: Record<string, string> = {};
    corpus.context = JSON.stringify(body);
    req.corpus = corpus;
  }
  const user: DoubaoUserCfg = { uid: 'resound' };
  // 本机段是 16k/16bit/单声道；已剥 WAV 头发裸 PCM，故 format=pcm、codec=raw（对齐原版 NetDoubaoProtocol）。
  const audio: DoubaoAudioCfg = { format: 'pcm', codec: 'raw', rate: 16000, bits: 16, channel: 1 };
  const cfg: DoubaoConfigCfg = { user: user, audio: audio, request: req };
  const text: string = JSON.stringify(cfg);
  const enc: util.TextEncoder = util.TextEncoder.create('utf-8');
  return frame(KIND_CONFIG, 0, enc.encodeInto(text), true);
}

function randomConnectId(): string {
  const hex: string[] = [];
  for (let i = 0; i < 16; i++) {
    hex.push(Math.floor(Math.random() * 16).toString(16));
  }
  return hex.join('');
}

export class DoubaoAsr {
  static apiKey: string = '';
  static loaded: boolean = false;
  /** #247 豆包通道自定义请求头（只存内存副本，值不打印）。 */
  static extraHeaders: HeaderPair[] = [];

  /** 从本机私有密钥读 ark（Agent Plan）Key；不再从随包 rawfile 读。 */
  static load(ctx: common.Context): boolean {
    if (DoubaoAsr.loaded) {
      return true;
    }
    try {
      const cfg: ProviderLocal = LocalSecrets.load(ctx).ark;
      if (cfg.apiKey !== '') {
        DoubaoAsr.apiKey = cfg.apiKey;
        const sec = LocalSecrets.load(ctx);
        DoubaoAsr.extraHeaders = [];
        if (sec.doubaoHeaders !== undefined) {
          for (let i = 0; i < sec.doubaoHeaders.length; i++) {
            DoubaoAsr.extraHeaders.push({ name: sec.doubaoHeaders[i].name, value: sec.doubaoHeaders[i].value });
          }
        }
        DoubaoAsr.loaded = true;
        log('doubao_cfg_loaded', 1);
        return true;
      }
      log('doubao_cfg_missing', 1);
    } catch (e) {
      const err = e as BusinessError;
      log('doubao_cfg_error', `${err.code}`);
    }
    return false;
  }

  /** 设置页保存豆包 Key 后立即重载。 */
  static reload(ctx: common.Context): boolean {
    DoubaoAsr.loaded = false;
    DoubaoAsr.apiKey = '';
    DoubaoAsr.extraHeaders = [];
    return DoubaoAsr.load(ctx);
  }

  /** #247 仅保存请求头后重载 header 副本。 */
  static reloadHeaders(ctx: common.Context): void {
    const sec = LocalSecrets.load(ctx, true);
    DoubaoAsr.extraHeaders = [];
    if (sec.doubaoHeaders !== undefined) {
      for (let i = 0; i < sec.doubaoHeaders.length; i++) {
        DoubaoAsr.extraHeaders.push({ name: sec.doubaoHeaders[i].name, value: sec.doubaoHeaders[i].value });
      }
    }
  }

  static ready(): boolean {
    return DoubaoAsr.apiKey !== '';
  }

  private static url(): string {
    if (AppFlags.doubaoPlan) {
      return DOUBAO_URL.replace('/api/v3/sauc/', '/api/v3/plan/sauc/');
    }
    return DOUBAO_URL;
  }

  /** 把回包 payload 解成 utterances；兼容整段 text 兜底。 */
  private static parseResult(body: Record<string, Object>, durationMs: number): Utterance[] {
    const out: Utterance[] = [];
    const result: Record<string, Object> | undefined = body['result'] as Record<string, Object>;
    const arr: Object[] | undefined = result !== undefined ? result['utterances'] as Object[] : undefined;
    if (arr !== undefined) {
      for (let i = 0; i < arr.length; i++) {
        const u: Record<string, Object> = arr[i] as Record<string, Object>;
        const text: string = `${u['text'] !== undefined ? u['text'] : ''}`.trim();
        if (text === '') {
          continue;
        }
        const startMs: number = Number(u['start_time'] !== undefined ? u['start_time'] : 0);
        const endMs: number = Number(u['end_time'] !== undefined ? u['end_time'] : startMs);
        const additions: Record<string, Object> | undefined = u['additions'] as Record<string, Object>;
        const speaker: string = additions !== undefined && additions['speaker_id'] !== undefined
          ? `${additions['speaker_id']}` : '';
        out.push({ text: text, startMs: startMs, endMs: endMs, speaker: speaker });
      }
    }
    if (out.length === 0) {
      const whole: string = result !== undefined && result['text'] !== undefined ? `${result['text']}`.trim() : '';
      if (whole !== '') {
        out.push({ text: whole, startMs: 0, endMs: durationMs, speaker: '' });
      }
    }
    return out;
  }

  /** 解码帧头，返回 kind；payload 起点由调用方按 header 长度取。 */
  private static readKind(data: Uint8Array): number {
    return (data[1] & 0xff) >>> 4;
  }

  private static readHeaderLen(data: Uint8Array): number {
    return (data[0] & 15) * 4;
  }

  /**
   * 转写一段录音。契约与 CloudAsr.transcribe 一致，返回 AsrResult。
   * @param path 段 WAV 路径
   */
  static async transcribe(ctx: common.Context, path: string): Promise<AsrResult> {
    const t0: number = Date.now();
    const out: AsrResult = {
      ok: false, text: '', segments: [], durationMs: 0, httpCode: 0, err: '', elapsedMs: 0,
      source: 'doubao',
    };
    if (!DoubaoAsr.load(ctx)) {
      out.err = '豆包转写未配置（缺 ark Key）';
      return out;
    }
    let pcm: Uint8Array;
    let wav: Uint8Array;
    try {
      wav = readFileBytes(path);
      pcm = extractPcm(wav);
    } catch (e) {
      const err = e as BusinessError;
      out.err = `read:${err.message}`;
      return out;
    }
    if (pcm.length === 0) {
      out.err = '空音频';
      return out;
    }
    // 估算时长：16k 16bit 单声道，每秒 32000 字节。
    const durationMs: number = Math.round(pcm.length / 32000 * 1000);
    out.durationMs = durationMs;

    const ws: webSocket.WebSocket = webSocket.createWebSocket();
    const headers: Record<string, string> = {
      'X-Api-Key': DoubaoAsr.apiKey,
      'X-Api-Resource-Id': DOUBAO_RESOURCE,
      'X-Api-Connect-Id': randomConnectId(),
    };
    for (let i = 0; i < DoubaoAsr.extraHeaders.length; i++) {
      const h: HeaderPair = DoubaoAsr.extraHeaders[i];
      if (h.name.trim() !== '') {
        headers[h.name.trim()] = h.value;
      }
    }

    let settle: (r: AsrResult) => void = () => {};
    const done: Promise<AsrResult> = new Promise<AsrResult>((resolve: (r: AsrResult) => void) => {
      settle = resolve;
    });
    let opened: boolean = false;
    let rejected: boolean = false;

    const fail = (msg: string): void => {
      if (rejected) {
        return;
      }
      rejected = true;
      out.err = msg;
      out.elapsedMs = Date.now() - t0;
      settle(out);
    };

    ws.on('error', (err: BusinessError) => {
      fail(`net:${err.code}:${err.message}`);
    });
    ws.on('close', () => {
      if (!rejected && opened) {
        fail('连接被关闭');
      }
    });
    ws.on('message', (err: BusinessError, data: string | ArrayBuffer) => {
      if (err) {
        fail(`net:${err.code}:${err.message}`);
        return;
      }
      let bytes: Uint8Array;
      if (typeof data === 'string') {
        bytes = util.TextEncoder.create('utf-8').encodeInto(data);
      } else {
        bytes = new Uint8Array(data as ArrayBuffer);
      }
      try {
        DoubaoAsr.onMessage(bytes, durationMs, (u: Utterance[]) => {
          const segs: AsrSegment[] = [];
          let text: string = '';
          for (let i = 0; i < u.length; i++) {
            const s: Utterance = u[i];
            const speakerNum: number = DoubaoAsr.speakerToNum(s.speaker);
            segs.push({
              start: Math.round(s.startMs / 10) / 100,
              end: Math.round(s.endMs / 10) / 100,
              text: s.text,
              speaker: speakerNum,
            });
            text += s.text;
          }
          out.text = text;
          out.segments = segs;
          out.ok = segs.length > 0;
          out.elapsedMs = Date.now() - t0;
          settle(out);
        }, (msg: string) => {
          fail(msg);
        });
      } catch (e) {
        const err = e as BusinessError;
        fail(`parse:${err.message}`);
      }
    });

    const connected: Promise<void> = new Promise<void>((resolve: () => void, reject: (e: Error) => void) => {
      ws.on('open', () => {
        opened = true;
        resolve();
      });
      ws.on('error', (err: BusinessError) => {
        reject(err as Error);
      });
    });

    try {
      await ws.connect(DoubaoAsr.url(), { header: headers });
      await connected;
      // 发配置帧。
      const cfgFrame: Uint8Array = configFrame(Hotwords.all().slice(0, 500));
      await ws.send(cfgFrame.buffer as ArrayBuffer);
      // PCM 分块上传：一块 3200 字节 ≈ 100ms。
      const chunkSize: number = 3200;
      const total: number = pcm.length;
      let off: number = 0;
      while (off < total) {
        const end: number = Math.min(total, off + chunkSize);
        const last: boolean = end >= total;
        const block: Uint8Array = pcm.slice(off, end);
        const audioFrame: Uint8Array = frame(KIND_AUDIO, last ? FLAG_FINAL : 0, block, false);
        await ws.send(audioFrame.buffer as ArrayBuffer);
        off = end;
      }
      log('doubao_upload', `${total}B`);
    } catch (e) {
      const err = e as BusinessError;
      fail(`connect:${err.code}:${err.message}`);
    }

    // 总超时兜底：按音频时长放大，最长 120s。
    const timeoutMs: number = Math.min(120000, Math.max(15000, durationMs * 2));
    const timer: number = setTimeout(() => {
      fail('超时：服务端未返回结果');
    }, timeoutMs);
    const result: AsrResult = await done;
    clearTimeout(timer);
    try {
      await ws.close();
    } catch (_) {
      // 关闭异常不覆盖结果。
    }
    return result;
  }

  private static speakerToNum(speaker: string): number {
    if (speaker === '') {
      return 0;
    }
    const n: number = Number(speaker);
    return Number.isNaN(n) ? 0 : n;
  }

  /** 处理一帧回包：成功包走 onResult，错误包走 onError。 */
  private static onMessage(bytes: Uint8Array, durationMs: number,
    onResult: (u: Utterance[]) => void, onError: (msg: string) => void): void {
    if (bytes.length < 8) {
      onError('回包过短');
      return;
    }
    const kind: number = DoubaoAsr.readKind(bytes);
    const flags: number = bytes[1] & 15;
    const headerLen: number = DoubaoAsr.readHeaderLen(bytes);
    // 帧体顺序对齐原版 NetDoubaoProtocol.parse：sequence(flags 位1) → code(错误包) → 长度 → payload。
    let off: number = headerLen;
    if ((flags & 1) !== 0) {
      off += 4; // sequence
    }
    if (kind === KIND_ERROR) {
      off += 4; // code
    }
    if (off + 4 > bytes.length) {
      onError('帧头越界');
      return;
    }
    const payloadSize: number = (bytes[off] << 24) | (bytes[off + 1] << 16) |
      (bytes[off + 2] << 8) | bytes[off + 3];
    const payloadStart: number = off + 4;
    const payload: Uint8Array = bytes.slice(payloadStart, Math.min(bytes.length, payloadStart + payloadSize));
    const compression: number = bytes[2] & 15;
    if (compression === 1) {
      onError('回包 gzip 暂不支持');
      return;
    }
    if (kind === KIND_ERROR) {
      const code: number = payloadSize > 0 ? DoubaoAsr.tryCode(payload) : 0;
      onError(`识别错误：${code}`);
      return;
    }
    if (kind !== KIND_RESULT) {
      return;
    }
    // 非流式整段转写：等结束包（flags 位2）再回最终结果，中间增量帧不提前结算。
    if ((flags & 2) === 0) {
      return;
    }
    const text: string = util.TextDecoder.create('utf-8').decodeToString(payload);
    if (text.trim() === '') {
      return;
    }
    const body: Record<string, Object> = JSON.parse(text) as Record<string, Object>;
    const code: number = body['code'] !== undefined ? Number(body['code']) : 20000000;
    if (code !== 0 && code !== 20000000) {
      onError(`识别错误：${code}`);
      return;
    }
    onResult(DoubaoAsr.parseResult(body, durationMs));
  }

  private static tryCode(payload: Uint8Array): number {
    try {
      const text: string = util.TextDecoder.create('utf-8').decodeToString(payload);
      const body: Record<string, Object> = JSON.parse(text) as Record<string, Object>;
      return body['code'] !== undefined ? Number(body['code']) : 0;
    } catch (_) {
      return 0;
    }
  }
}
