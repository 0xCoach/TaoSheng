/**
 * 云端 ASR 客户端（#247 对齐原版 CustomAsrProvider / OpenAiEndpoint / NetQwenAsr / HeadersEditor）。
 *
 * 支持三种自定义远端形态：
 *  - OpenAI 兼容 multipart（默认）：可自动匹配 /v1 地址或完整地址；自动模式依次尝试候选地址；
 *  - OpenAI 分说话人（diarized_json）：热词放 definition 字段（服务不认自动去掉重发）；模型不支持时提示改回自动；
 *  - 阿里百炼千问录音识别（JSON base64，speaker_diarization_enabled，vocabulary 热词，返回 input/output token）。
 * 自定义请求头只存在本机私有密钥文件，不打印值；填了 Authorization 就不再自动加密钥（对齐原版）。
 * 结果契约 AsrResult 保持与 DoubaoAsr / LocalAsr 一致。
 */
import { http } from '@kit.NetworkKit';
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { common } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Hotwords } from './Hotwords';
import { Homophone } from './Homophone';
import { AppFlags, Settings } from './Settings';
import { LocalSecrets, AsrLocal, HeaderPair } from './LocalSecrets';
import { QWEN_ENDPOINT, transcriptionUrls } from './AsrEndpoint';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

interface QwenParams {
  format: string;
  speaker_diarization_enabled: boolean;
  vocabulary?: Record<string, number>;
}

interface QwenInputAudio {
  data: string;
}

interface QwenContentItem {
  type: string;
  input_audio: QwenInputAudio;
}

interface QwenMessage {
  role: string;
  content: QwenContentItem[];
}

interface QwenInput {
  messages: QwenMessage[];
}

interface QwenPayload {
  model: string;
  input: QwenInput;
  parameters: QwenParams;
}

interface QwenPhraseList {
  phrases: string[];
}

interface QwenDefinition {
  phraseList: QwenPhraseList;
}

export interface AsrSegment {
  start: number;
  end: number;
  text: string;
  speaker: number;
}

export interface AsrResult {
  ok: boolean;
  text: string;
  segments: AsrSegment[];
  durationMs: number;
  httpCode: number;
  err: string;
  elapsedMs: number;
  source?: string;
  /** #250 本地档位对应模型标签（结果落库时不受后续设置切换影响）。 */
  modelTag?: string;
  /** #247 千问等按 token 计费服务返回的用量（自建 OpenAI 兼容服务通常无）。 */
  inputTokens?: number;
  outputTokens?: number;
}

interface RawSeg {
  start?: number;
  end?: number;
  text?: string;
  speaker?: number | string;
}

interface RawUsage {
  input_tokens?: number;
  output_tokens?: number;
  prompt_tokens?: number;
  completion_tokens?: number;
}

interface RawResp {
  text?: string;
  duration?: number;
  segments?: RawSeg[];
  error?: string;
  detail?: string;
  usage?: RawUsage;
}

interface QwenWord {
  begin_time?: number;
  end_time?: number;
  text?: string;
  punctuation?: string;
}

interface QwenSentence {
  begin_time?: number;
  end_time?: number;
  text?: string;
  speaker_id?: string | number;
  words?: QwenWord[];
}

interface QwenOutput {
  output?: QwenOutput;
  sentences?: QwenSentence[];
  sentence?: QwenSentence;
  text?: string;
  usage?: RawUsage;
}

interface QwenResp {
  output?: QwenOutput;
  code?: string;
  message?: string;
  usage?: RawUsage;
}

interface WireHeaders {
  headers: Record<string, string>;
  hasAuth: boolean;
}

function readFileBytes(path: string): Uint8Array {
  const st: fileIo.Stat = fileIo.statSync(path);
  const buf: ArrayBuffer = new ArrayBuffer(st.size);
  const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
  let read: number = fileIo.readSync(f.fd, buf);
  if (read < st.size) {
    const rest: ArrayBuffer = new ArrayBuffer(st.size - read);
    const n: number = fileIo.readSync(f.fd, rest);
    new Uint8Array(buf).set(new Uint8Array(rest, 0, n), read);
    read += n;
  }
  fileIo.closeSync(f);
  return new Uint8Array(buf.slice(0, read));
}

function fileMime(path: string): string {
  const lower: string = path.toLowerCase();
  if (lower.endsWith('.m4a') || lower.endsWith('.mp4')) {
    return 'audio/mp4';
  }
  if (lower.endsWith('.ogg')) {
    return 'audio/ogg';
  }
  if (lower.endsWith('.mp3')) {
    return 'audio/mpeg';
  }
  return 'audio/wav';
}

function wavDurationMs(bytes: Uint8Array): number {
  if (bytes.length < 44) {
    return 0;
  }
  const dv: DataView = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  let off: number = 12;
  let byteRate: number = 0;
  let dataLen: number = 0;
  while (off + 8 <= bytes.length) {
    const id: string = String.fromCharCode(dv.getUint8(off), dv.getUint8(off + 1), dv.getUint8(off + 2), dv.getUint8(off + 3));
    const size: number = dv.getUint32(off + 4, true);
    if (id === 'fmt ' && off + 16 <= bytes.length) {
      byteRate = dv.getUint32(off + 16, true);
    } else if (id === 'data') {
      dataLen = Math.min(size, bytes.length - off - 8);
      break;
    }
    off += 8 + size + (size % 2);
  }
  if (byteRate > 0 && dataLen > 0) {
    return Math.round(dataLen * 1000 / byteRate);
  }
  // 16k 16bit 单声道兜底。
  return Math.round(Math.max(0, bytes.length - 44) / 32);
}

function parseNum(v: number | undefined): number {
  return v !== undefined && !isNaN(v) && isFinite(v) && v >= 0 ? Math.round(v) : 0;
}

export class CloudAsr {
  static endpoint: string = '';
  static apiKey: string = '';
  static model: string = 'sensevoice-small';
  static appTag: string = 'harmony';
  static loaded: boolean = false;
  /** #247 自定义请求头副本（load/reload 时从本机私有密钥文件读，只在内存用，不打印值）。 */
  static customHeaders: HeaderPair[] = [];

  /** 从本机私有密钥（files/local_secrets.json）读配置；不再从随包 rawfile 读。 */
  static load(ctx: common.Context): boolean {
    if (CloudAsr.loaded) {
      return true;
    }
    try {
      const cfg: AsrLocal = LocalSecrets.load(ctx).asr;
      const keyOk: boolean = cfg.apiKey !== '' || AppFlags.asrApi === 'openai';
      if (cfg.endpoint !== '' && keyOk) {
        CloudAsr.endpoint = cfg.endpoint;
        CloudAsr.apiKey = cfg.apiKey;
        CloudAsr.model = cfg.model !== '' ? cfg.model : (AppFlags.asrApi === 'qwen' ? 'qwen-audio-3.1-asr-flash' : 'sensevoice-small');
        CloudAsr.appTag = cfg.appTag !== '' ? cfg.appTag : 'harmony';
        CloudAsr.customHeaders = [];
        if (cfg.headers !== undefined) {
          for (let i = 0; i < cfg.headers.length; i++) {
            CloudAsr.customHeaders.push({ name: cfg.headers[i].name, value: cfg.headers[i].value });
          }
        }
        CloudAsr.loaded = true;
        Hotwords.load(ctx);
        // 同音纠正的词表：绑 context，首屏之后再预热解析，别拖慢启动。
        Homophone.bind(ctx);
        setTimeout(() => {
          Homophone.warmup();
        }, 1500);
        log('asr_cfg_loaded', 1);
        return true;
      }
      log('asr_cfg_missing', 1);
    } catch (e) {
      const err = e as BusinessError;
      log('asr_cfg_error', `${err.code}`);
    }
    return false;
  }

  /** 设置页保存密钥后立即重载（未配置时清空运行时字段，避免继续用旧 key）。 */
  static reload(ctx: common.Context): boolean {
    CloudAsr.loaded = false;
    CloudAsr.endpoint = '';
    CloudAsr.apiKey = '';
    CloudAsr.customHeaders = [];
    return CloudAsr.load(ctx);
  }

  /** 仅保存了请求头时重载 header 副本，不重新读模型/热词。 */
  static reloadHeaders(ctx: common.Context): void {
    const cfg: AsrLocal = LocalSecrets.load(ctx, true).asr;
    CloudAsr.customHeaders = [];
    if (cfg.headers !== undefined) {
      for (let i = 0; i < cfg.headers.length; i++) {
        CloudAsr.customHeaders.push({ name: cfg.headers[i].name, value: cfg.headers[i].value });
      }
    }
  }

  static async health(): Promise<boolean> {
    const req = http.createHttp();
    try {
      const wire: WireHeaders = CloudAsr.wireHeaders();
      const resp = await req.request(CloudAsr.healthUrl(), {
        method: http.RequestMethod.GET,
        header: wire.headers,
        connectTimeout: 10000,
        readTimeout: 20000,
      });
      log('asr_health', resp.responseCode);
      return resp.responseCode === 200;
    } catch (e) {
      const err = e as BusinessError;
      log('asr_health_error', `${err.code}:${err.message}`);
      return false;
    } finally {
      req.destroy();
    }
  }

  private static healthUrl(): string {
    const i: number = CloudAsr.endpoint.indexOf('/v1/');
    return i > 0 ? `${CloudAsr.endpoint.substring(0, i)}/health` : CloudAsr.endpoint;
  }

  private static wireHeaders(): WireHeaders {
    const headers: Record<string, string> = {};
    let hasAuth: boolean = false;
    let hasContentType: boolean = false;
    for (let i = 0; i < CloudAsr.customHeaders.length; i++) {
      const h: HeaderPair = CloudAsr.customHeaders[i];
      const name: string = h.name.trim();
      if (name === '') {
        continue;
      }
      headers[name] = h.value;
      const low: string = name.toLowerCase();
      if (low === 'authorization') {
        hasAuth = true;
      }
      if (low === 'content-type') {
        hasContentType = true;
      }
    }
    if (!hasAuth && CloudAsr.apiKey !== '') {
      headers['Authorization'] = `Bearer ${CloudAsr.apiKey}`;
    }
    if (!hasContentType) {
      headers['Content-Type'] = 'application/json';
    }
    return { headers: headers, hasAuth: hasAuth || CloudAsr.apiKey !== '' };
  }

  /** 供设置页测试连接/拉取模型获取请求头（不含密钥展示）。 */
  static headersForRequest(json: boolean): Record<string, string> {
    const wire: WireHeaders = CloudAsr.wireHeaders();
    if (json) {
      wire.headers['Content-Type'] = 'application/json';
    }
    return wire.headers;
  }

  static async transcribe(path: string, at: number = Date.now(), sepEnabled?: boolean): Promise<AsrResult> {
    const t0: number = Date.now();
    const sep: boolean = sepEnabled !== undefined ? sepEnabled
      : (AppFlags.separateSpeakers && !Settings.classModeActive(at));
    if (AppFlags.asrApi === 'qwen') {
      const first: AsrResult = await CloudAsr.onceQwen(path, Date.now(), sep);
      if (first.ok || first.httpCode < 500) {
        return first;
      }
      log('asr_retry_5xx', first.httpCode);
      await CloudAsr.sleep(5000);
      const second: AsrResult = await CloudAsr.onceQwen(path, t0, sep);
      second.elapsedMs = Date.now() - t0;
      return second;
    }
    const urls: string[] = transcriptionUrls(CloudAsr.endpoint, AppFlags.asrUrlMode, 'openai');
    if (urls.length === 0) {
      return CloudAsr.errorResult('请填写合法的自定义转写服务地址', t0, 0);
    }
    let format: string = 'verbose_json';
    if (AppFlags.asrSpeakerMode === 'diarized' && sep) {
      format = 'diarized_json';
    }
    let last: AsrResult = CloudAsr.errorResult('转写失败', t0, 0);
    for (let i = 0; i < urls.length; i++) {
      const r: AsrResult = await CloudAsr.once(path, urls[i], format);
      if (r.ok) {
        return r;
      }
      last = r;
      if (r.httpCode === 404 || r.httpCode === 405) {
        log('asr_url_try_next', r.httpCode);
        continue;
      }
      if ((r.httpCode === 400 || r.httpCode === 422) && format === 'verbose_json' && r.err.indexOf('diarized') < 0) {
        log('asr_format_fallback_json', r.httpCode);
        const r2: AsrResult = await CloudAsr.once(path, urls[i], 'json');
        if (r2.ok) {
          return r2;
        }
        last = r2;
        if (last.httpCode === 404 || last.httpCode === 405) {
          continue;
        }
      }
      if (r.httpCode >= 500) {
        log('asr_retry_5xx', r.httpCode);
        await CloudAsr.sleep(5000);
        const r3: AsrResult = await CloudAsr.once(path, urls[i], format);
        r3.elapsedMs = Date.now() - t0;
        return r3;
      }
      return r;
    }
    last.elapsedMs = Date.now() - t0;
    return last;
  }

  private static errorResult(msg: string, t0: number, httpCode: number): AsrResult {
    return {
      ok: false, text: '', segments: [], durationMs: 0, httpCode: httpCode, err: msg,
      elapsedMs: Date.now() - t0, source: 'custom',
    };
  }

  private static sleep(ms: number): Promise<void> {
    return new Promise<void>((resolve) => {
      setTimeout(() => {
        resolve();
      }, ms);
    });
  }

  private static speakerNum(raw: number | string | undefined, fallback: number): number {
    if (raw === undefined || raw === null) {
      return fallback;
    }
    if (typeof raw === 'number') {
      return raw;
    }
    const s: string = `${raw}`.trim();
    if (s === '') {
      return fallback;
    }
    const n: number = Number(s);
    if (!isNaN(n)) {
      return n;
    }
    let h: number = 0;
    for (let i = 0; i < s.length; i++) {
      h = (h * 31 + s.charCodeAt(i)) % 100000;
    }
    return h + 1;
  }

  private static friendlyHttpError(code: number, body: string, diarized: boolean): string {
    if (diarized && code >= 400 && code < 500) {
      return '这个模型不支持分说话人，请把说话人改成自动';
    }
    if (code === 401 || code === 403) {
      return `鉴权失败（HTTP ${code}），请检查 API Key`;
    }
    if (code === 429) {
      return '请求太频繁（HTTP 429），稍后再试';
    }
    const trimmed: string = body.trim();
    return trimmed !== '' ? `http:${code}:${trimmed.substring(0, 200)}` : `http:${code}`;
  }

  private static parseUsage(raw: RawUsage | undefined): number[] {
    if (raw === undefined || raw === null) {
      return [0, 0];
    }
    const i: number = raw.input_tokens !== undefined ? raw.input_tokens
      : (raw.prompt_tokens !== undefined ? raw.prompt_tokens : 0);
    const o: number = raw.output_tokens !== undefined ? raw.output_tokens
      : (raw.completion_tokens !== undefined ? raw.completion_tokens : 0);
    return [parseNum(i), parseNum(o)];
  }

  private static async once(path: string, url: string, format: string): Promise<AsrResult> {
    const t0: number = Date.now();
    const out: AsrResult = {
      ok: false, text: '', segments: [], durationMs: 0, httpCode: 0, err: '', elapsedMs: 0,
      source: 'custom',
    };
    let body: ArrayBuffer;
    try {
      body = CloudAsr.multipart(path, format);
    } catch (e) {
      const err = e as BusinessError;
      out.err = `read:${err.message}`;
      return out;
    }
    const req = http.createHttp();
    try {
      const headers: Record<string, string> = CloudAsr.headersForRequest(false);
      headers['Content-Type'] = `multipart/form-data; boundary=${CloudAsr.boundary}`;
      const resp = await req.request(url, {
        method: http.RequestMethod.POST,
        header: headers,
        extraData: body,
        connectTimeout: 30000,
        readTimeout: 300000,
        expectDataType: http.HttpDataType.STRING,
      });
      out.httpCode = resp.responseCode;
      const text: string = typeof resp.result === 'string' ? resp.result as string : '';
      if (resp.responseCode !== 200) {
        out.err = CloudAsr.friendlyHttpError(resp.responseCode, text, format === 'diarized_json');
        out.elapsedMs = Date.now() - t0;
        return out;
      }
      const raw: RawResp = JSON.parse(text) as RawResp;
      out.text = raw.text ? raw.text : '';
      if (raw.usage !== undefined) {
        const u: number[] = CloudAsr.parseUsage(raw.usage);
        if (u[0] > 0) {
          out.inputTokens = u[0];
        }
        if (u[1] > 0) {
          out.outputTokens = u[1];
        }
      }
      const bytesLen: number = fileIo.statSync(path).size;
      out.durationMs = raw.duration ? Math.round(raw.duration * 1000) : Math.max(0, Math.round((bytesLen - 44) / 32));
      const segs: AsrSegment[] = [];
      if (raw.segments) {
        for (let i = 0; i < raw.segments.length; i++) {
          const s: RawSeg = raw.segments[i];
          const item: AsrSegment = {
            start: s.start ? s.start : 0,
            end: s.end ? s.end : 0,
            text: s.text ? s.text : '',
            speaker: CloudAsr.speakerNum(s.speaker, 0),
          };
          if (item.text !== '') {
            segs.push(item);
          }
        }
      }
      out.segments = segs;
      if (AppFlags.hotwordFix) {
        const full = Hotwords.correct(out.text);
        out.text = full.text;
        let fixes: number = full.fixes;
        for (let i = 0; i < segs.length; i++) {
          const one = Hotwords.correct(segs[i].text);
          segs[i].text = one.text;
          fixes += one.fixes;
        }
        if (fixes > 0) {
          log('asr_hotword_fix', fixes);
        }
      }
      out.ok = segs.length > 0 || out.text !== '';
      out.elapsedMs = Date.now() - t0;
      log('asr_ok', `${path.split('/').pop()}:${out.elapsedMs}ms:${segs.length}seg`);
      return out;
    } catch (e) {
      const err = e as BusinessError;
      out.err = `net:${err.code}:${err.message}`;
      out.elapsedMs = Date.now() - t0;
      log('asr_net_error', out.err);
      return out;
    } finally {
      req.destroy();
    }
  }

  private static qwenSentenceText(text: string): string {
    const fixed = Hotwords.correct(text);
    return AppFlags.hotwordFix ? fixed.text : text;
  }

  private static async onceQwen(path: string, t0: number, sepEnabled?: boolean): Promise<AsrResult> {
    const out: AsrResult = {
      ok: false, text: '', segments: [], durationMs: 0, httpCode: 0, err: '', elapsedMs: 0,
      source: 'custom',
    };
    let bytes: Uint8Array;
    try {
      bytes = readFileBytes(path);
    } catch (e) {
      const err = e as BusinessError;
      out.err = `read:${err.message}`;
      return out;
    }
    const durationMs: number = wavDurationMs(bytes);
    out.durationMs = durationMs;
    if (durationMs > 300500) {
      out.err = '这段超过 5 分钟，千问接口转不了';
      return out;
    }
    const model: string = CloudAsr.model !== '' ? CloudAsr.model : 'qwen-audio-3.1-asr-flash';
    const mime: string = fileMime(path);
    const formatName: string = mime === 'audio/mp4' ? 'm4a' : (mime === 'audio/ogg' ? 'ogg' : (mime === 'audio/mpeg' ? 'mp3' : 'wav'));
    if (formatName === 'mp3') {
      out.err = '千问接口不支持这个录音格式';
      return out;
    }
    const helper: util.Base64Helper = new util.Base64Helper();
    const b64: string = helper.encodeToStringSync(bytes);
    const sep: boolean = sepEnabled !== undefined ? sepEnabled
      : (AppFlags.separateSpeakers && !Settings.classModeActive(t0));
    const words: string[] = AppFlags.asrSendHotwords ? Hotwords.all() : [];
    const vocab: Record<string, number> = {};
    let vocabCount: number = 0;
    for (let i = 0; i < words.length && vocabCount < 500; i++) {
      const w: string = words[i].trim();
      if (w !== '' && vocab[w] === undefined) {
        vocab[w] = 4;
        vocabCount += 1;
      }
    }
    const params: QwenParams = {
      format: formatName,
      speaker_diarization_enabled: sep,
    };
    if (vocabCount > 0) {
      params.vocabulary = vocab;
    }
    const inputAudio: QwenInputAudio = { data: `data:${mime};base64,${b64}` };
    const contentItem: QwenContentItem = { type: 'input_audio', input_audio: inputAudio };
    const message: QwenMessage = { role: 'user', content: [contentItem] };
    const input: QwenInput = { messages: [message] };
    const payload: QwenPayload = { model: model, input: input, parameters: params };
    const req = http.createHttp();
    try {
      const headers: Record<string, string> = CloudAsr.headersForRequest(true);
      const resp = await req.request(QWEN_ENDPOINT, {
        method: http.RequestMethod.POST,
        header: headers,
        extraData: JSON.stringify(payload),
        connectTimeout: 30000,
        readTimeout: 300000,
        expectDataType: http.HttpDataType.STRING,
      });
      out.httpCode = resp.responseCode;
      const text: string = typeof resp.result === 'string' ? resp.result as string : '';
      let parsed: QwenResp | null = null;
      try {
        parsed = JSON.parse(text) as QwenResp;
      } catch (e) {
        parsed = null;
      }
      const code: string = parsed !== null && parsed.code !== undefined ? `${parsed.code}` : '';
      const message2: string = parsed !== null && parsed.message !== undefined ? `${parsed.message}` : '';
      if (resp.responseCode === 400 && code === 'CLIENT_ERROR' && message2 === 'ASR_RESPONSE_HAVE_NO_WORDS') {
        // 整段只有环境声/咳嗽，没识别出话：不是故障，按空结果成功处理。
        out.ok = true;
        out.elapsedMs = Date.now() - t0;
        return out;
      }
      if (resp.responseCode < 200 || resp.responseCode >= 300 || code !== '' || parsed === null) {
        if (resp.responseCode === 401 || resp.responseCode === 403 || code === 'InvalidApiKey') {
          out.err = `鉴权失败（HTTP ${resp.responseCode}），请检查百炼 API Key`;
        } else if (resp.responseCode === 429 || resp.responseCode >= 500 || code.startsWith('Throttling')) {
          out.err = `http:${resp.responseCode}:服务繁忙，稍后再试` + (code !== '' ? `（${code.substring(0, 40)}）` : '');
        } else if (code === 'DataInspectionFailed') {
          out.err = '内容没通过千问审核，这段跳过';
        } else {
          out.err = `千问接口返回错误` + (code !== '' ? `（${code.substring(0, 60)}）` : `（HTTP ${resp.responseCode}）`);
        }
        out.elapsedMs = Date.now() - t0;
        return out;
      }
      const q: QwenResp = parsed as QwenResp;
      const output: QwenOutput | undefined = q.output;
      if (output === undefined) {
        out.err = '千问接口返回格式异常';
        return out;
      }
      const nested: QwenOutput | undefined = output.output;
      const sentences: QwenSentence[] | undefined = output.sentences !== undefined ? output.sentences : (nested !== undefined ? nested.sentences : undefined);
      const limit: number = Math.max(0, durationMs);
      const segs: AsrSegment[] = [];
      const speakerMap: Record<string, number> = {};
      let speakerCount: number = 0;
      const mapSpeaker = (raw: string | number | undefined): number => {
        if (!sep || raw === undefined || raw === null) {
          return 0;
        }
        const key: string = `${raw}`.trim();
        if (key === '') {
          return 0;
        }
        if (speakerMap[key] === undefined) {
          speakerMap[key] = speakerCount;
          speakerCount += 1;
        }
        return speakerMap[key];
      };
      if (sentences !== undefined && sentences.length > 0) {
        const tmp: AsrSegment[] = [];
        for (let i = 0; i < sentences.length; i++) {
          const row: QwenSentence = sentences[i];
          const begin: number = row.begin_time !== undefined ? Math.max(0, Math.min(limit, row.begin_time)) : -1;
          const end: number = row.end_time !== undefined ? Math.max(0, Math.min(limit, row.end_time)) : -1;
          let txt: string = row.text !== undefined ? row.text.trim() : '';
          if (txt === '' && row.words !== undefined) {
            let joined: string = '';
            for (let k = 0; k < row.words.length; k++) {
              const wd: QwenWord | undefined = row.words[k];
              if (wd !== undefined) {
                joined += (wd.text !== undefined ? wd.text : '') + (wd.punctuation !== undefined ? wd.punctuation : '');
              }
            }
            txt = joined.trim();
          }
          if (begin < 0 || end <= begin || txt === '') {
            // 有些返回只给句子时间/文本，缺时间时用整段兜底。
            if (txt !== '') {
              segs.push({ start: 0, end: Math.max(1, limit / 1000), text: CloudAsr.qwenSentenceText(txt), speaker: mapSpeaker(row.speaker_id) });
            }
            continue;
          }
          tmp.push({ start: begin / 1000, end: end / 1000, text: CloudAsr.qwenSentenceText(txt), speaker: mapSpeaker(row.speaker_id) });
        }
        tmp.sort((a: AsrSegment, b: AsrSegment) => a.start - b.start);
        for (let i = 0; i < tmp.length; i++) {
          segs.push(tmp[i]);
        }
      } else {
        const sentence: QwenSentence | undefined = output.sentence !== undefined ? output.sentence : (nested !== undefined ? nested.sentence : undefined);
        const wordsArr: QwenWord[] | undefined = sentence !== undefined ? sentence.words : undefined;
        if (wordsArr !== undefined && wordsArr.length > 0) {
          let buf: string = '';
          let beginMs: number = -1;
          let endMs: number = 0;
          for (let i = 0; i < wordsArr.length; i++) {
            const w: QwenWord = wordsArr[i];
            const from: number = w.begin_time !== undefined ? Math.max(0, Math.min(limit, w.begin_time)) : -1;
            const to: number = w.end_time !== undefined ? Math.max(0, Math.min(limit, w.end_time)) : -1;
            const part: string = w.text !== undefined ? w.text : '';
            const punct: string = w.punctuation !== undefined ? w.punctuation : '';
            if (from < 0 || to <= from || part.trim() === '') {
              continue;
            }
            if (beginMs < 0) {
              beginMs = from;
            }
            endMs = to;
            buf += part + punct;
            if ('。！？!?；;…'.indexOf(punct) >= 0 || (buf.length > 60 && '，,'.indexOf(punct) >= 0)) {
              segs.push({ start: beginMs / 1000, end: endMs / 1000, text: CloudAsr.qwenSentenceText(buf.trim()), speaker: 0 });
              buf = '';
              beginMs = -1;
            }
          }
          if (buf.trim() !== '' && beginMs >= 0 && endMs > beginMs) {
            segs.push({ start: beginMs / 1000, end: endMs / 1000, text: CloudAsr.qwenSentenceText(buf.trim()), speaker: 0 });
          }
        } else {
          let whole: string = output.text !== undefined ? output.text : '';
          if (whole === '' && nested !== undefined && nested.text !== undefined) {
            whole = nested.text;
          }
          whole = whole.trim();
          if (whole !== '' && limit > 0) {
            segs.push({ start: 0, end: limit / 1000, text: CloudAsr.qwenSentenceText(whole), speaker: 0 });
          }
        }
      }
      out.segments = segs;
      let fullText: string = '';
      for (let i = 0; i < segs.length; i++) {
        fullText += segs[i].text;
      }
      out.text = fullText;
      const usageRaw: RawUsage | undefined = q.usage !== undefined ? q.usage : output.usage;
      const u: number[] = CloudAsr.parseUsage(usageRaw);
      if (u[0] > 0) {
        out.inputTokens = u[0];
      }
      if (u[1] > 0) {
        out.outputTokens = u[1];
      }
      out.ok = true;
      out.elapsedMs = Date.now() - t0;
      log('asr_qwen_ok', `${path.split('/').pop()}:${out.elapsedMs}ms:${segs.length}seg`);
      return out;
    } catch (e) {
      const err = e as BusinessError;
      out.err = `net:${err.code}:${err.message}`;
      out.elapsedMs = Date.now() - t0;
      log('asr_net_error', out.err);
      return out;
    } finally {
      req.destroy();
    }
  }

  private static boundary: string = '----taoshengHarmony7f3a';

  private static part(head: string): Uint8Array {
    return util.TextEncoder.create('utf-8').encodeInto(`--${CloudAsr.boundary}\r\n${head}\r\n\r\n`);
  }

  private static formField(enc: util.TextEncoder, name: string, value: string): Uint8Array[] {
    const out: Uint8Array[] = [];
    out.push(CloudAsr.part(`Content-Disposition: form-data; name="${name}"`));
    out.push(enc.encodeInto(value));
    out.push(enc.encodeInto('\r\n'));
    return out;
  }

  private static multipart(path: string, format: string): ArrayBuffer {
    const st = fileIo.statSync(path);
    const buf: ArrayBuffer = new ArrayBuffer(st.size);
    const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
    let read: number = fileIo.readSync(f.fd, buf);
    if (read < st.size) {
      const rest: ArrayBuffer = new ArrayBuffer(st.size - read);
      const n: number = fileIo.readSync(f.fd, rest);
      new Uint8Array(buf).set(new Uint8Array(rest, 0, n), read);
      read += n;
    }
    fileIo.closeSync(f);

    const pathParts: string[] = path.split('/');
    const name: string = pathParts.length > 0 ? pathParts[pathParts.length - 1] : 'segment.wav';
    const mime: string = fileMime(path);
    const enc: util.TextEncoder = util.TextEncoder.create('utf-8');
    const parts: Uint8Array[] = [];
    const modelField: Uint8Array[] = CloudAsr.formField(enc, 'model', CloudAsr.model);
    for (let i = 0; i < modelField.length; i++) {
      parts.push(modelField[i]);
    }
    parts.push(CloudAsr.part(`Content-Disposition: form-data; name="file"; filename="${name}"\r\nContent-Type: ${mime}`));
    parts.push(new Uint8Array(buf));
    parts.push(enc.encodeInto('\r\n'));
    const fmtField: Uint8Array[] = CloudAsr.formField(enc, 'response_format', format);
    for (let i = 0; i < fmtField.length; i++) {
      parts.push(fmtField[i]);
    }
    if (format === 'diarized_json') {
      const chunkField: Uint8Array[] = CloudAsr.formField(enc, 'chunking_strategy', 'auto');
      for (let i = 0; i < chunkField.length; i++) {
        parts.push(chunkField[i]);
      }
      const hot: string[] = AppFlags.asrSendHotwords ? Hotwords.all() : [];
      const phrases: string[] = [];
      for (let i = 0; i < hot.length && phrases.length < 500; i++) {
        const w: string = hot[i].trim();
        if (w !== '' && phrases.indexOf(w) < 0) {
          phrases.push(w);
        }
      }
      if (phrases.length > 0) {
        const def: QwenDefinition = { phraseList: { phrases: phrases } };
        const defField: Uint8Array[] = CloudAsr.formField(enc, 'definition', JSON.stringify(def));
        for (let i = 0; i < defField.length; i++) {
          parts.push(defField[i]);
        }
      }
    } else {
      const hot: string = AppFlags.asrSendHotwords ? Hotwords.prompt() : '';
      if (hot !== '') {
        const promptField: Uint8Array[] = CloudAsr.formField(enc, 'prompt', hot);
        for (let i = 0; i < promptField.length; i++) {
          parts.push(promptField[i]);
        }
        log('asr_hotwords', Hotwords.all().length);
      }
    }
    const appField: Uint8Array[] = CloudAsr.formField(enc, 'app', CloudAsr.appTag);
    for (let i = 0; i < appField.length; i++) {
      parts.push(appField[i]);
    }
    parts.push(enc.encodeInto(`--${CloudAsr.boundary}--\r\n`));

    let total: number = 0;
    for (let i = 0; i < parts.length; i++) {
      total += parts[i].length;
    }
    const out: Uint8Array = new Uint8Array(total);
    let off: number = 0;
    for (let i = 0; i < parts.length; i++) {
      out.set(parts[i], off);
      off += parts[i].length;
    }
    return out.buffer as ArrayBuffer;
  }
}
