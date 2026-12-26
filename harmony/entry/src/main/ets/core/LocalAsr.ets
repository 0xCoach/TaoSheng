/**
 * 本地离线转写客户端（对齐原版 TranscribeSource.Local 链路）：
 * - 主线程只发 WAV 路径与收结果，模型加载/解码都在 LocalAsrWorker；
 * - 模型档位跟随 Runtime.tier（type14 paraformer-small / type15 SenseVoice），语言跟随 AppFlags.localLang；
 * - 同一配置复用常驻 worker，配置改变后下次转写自动重建；CPU 档安静 6 分钟后释放内存（UI 承诺一致），
 *   NPU 档常驻（重载要 8–11s，见 #256）；
 * - 空识别（纯静音/环境声）按成功空结果处理，不当作失败反复重试；返回 AsrResult 与 CloudAsr 同契约。
 */
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { worker, MessageEvents, ErrorEvent } from '@kit.ArkTS';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { AsrResult, AsrSegment } from './CloudAsr';
import { AppFlags } from './Settings';
import { Hotwords } from './Hotwords';
import { Runtime } from './Runtime';
import { TIER_SENSE_VOICE } from './ModelTier';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';
const LOAD_TIMEOUT_MS: number = 20000;
const JOB_TIMEOUT_MS: number = 180000;
const IDLE_RELEASE_MS: number = 6 * 60 * 1000;
/** #256：NPU 档（SenseVoice+自动语言）常驻不按空闲释放——重载 7 段 OM 要 8–11s，会让间隔几分钟后的下一句白等；常驻只多约 95MB。 */
const IDLE_RELEASE_NPU_MS: number = 0;

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

interface LocalChunkMsg {
  start: number;
  end: number;
  text: string;
}

interface LocalResultMsg {
  msgType: string;
  id: number;
  ok: boolean;
  text: string;
  segments?: LocalChunkMsg[];
  ms: number;
  err: string;
  durMs: number;
  lang: string;
}

interface LocalWaiter {
  id: number;
  resolve: (r: LocalResultMsg) => void;
  timer: number;
}

export interface LocalAsrOptions {
  tier?: number;
  language?: string;
}

export class LocalAsr {
  static worker: worker.ThreadWorker | undefined = undefined;
  static ready: boolean = false;
  static loading: Promise<boolean> | null = null;
  static loadingKey: string = '';
  static activeKey: string = '';
  /** 当前 worker 是否为 NPU 档（SenseVoice + 自动语言）：是则模型常驻、不按空闲释放。 */
  static activeNpu: boolean = false;
  static nextId: number = 1;
  static waiters: LocalWaiter[] = [];
  static idleTimer: number = -1;

  static readyNow(): boolean {
    return LocalAsr.ready;
  }

  private static optsKey(tier: number | undefined, language: string | undefined): string {
    const useTier: number = tier !== undefined && tier > 0 ? tier : Runtime.tier;
    const useLang: string = language !== undefined ? language : AppFlags.localLang;
    return `${useTier}:${Runtime.numThreads}:${Runtime.arenaOff ? 1 : 0}:${useLang}`;
  }

  private static resolveTier(tier: number | undefined): number {
    return tier !== undefined && tier > 0 ? tier : Runtime.tier;
  }

  private static resolveLang(language: string | undefined): string {
    return language !== undefined ? language : AppFlags.localLang;
  }

  private static disarmIdle(): void {
    if (LocalAsr.idleTimer >= 0) {
      clearTimeout(LocalAsr.idleTimer);
      LocalAsr.idleTimer = -1;
    }
  }

  private static armIdle(): void {
    LocalAsr.disarmIdle();
    if (!LocalAsr.ready || LocalAsr.worker === undefined) {
      return;
    }
    if (LocalAsr.activeNpu) {
      return;  // NPU 常驻，不设空闲释放
    }
    LocalAsr.idleTimer = setTimeout(() => {
      LocalAsr.idleTimer = -1;
      if (LocalAsr.waiters.length > 0 || LocalAsr.loading !== null || !LocalAsr.ready) {
        LocalAsr.armIdle();
        return;
      }
      log('local_asr_idle_release', IDLE_RELEASE_MS);
      LocalAsr.reset();
    }, IDLE_RELEASE_MS);
  }

  private static failAll(err: string): void {
    const list: LocalWaiter[] = LocalAsr.waiters;
    LocalAsr.waiters = [];
    for (let i = 0; i < list.length; i++) {
      clearTimeout(list[i].timer);
      const r: LocalResultMsg = {
        msgType: 'result', id: list[i].id, ok: false, text: '', ms: 0, err: err, durMs: 0, lang: '',
      };
      list[i].resolve(r);
    }
  }

  static ensure(ctx: common.Context, tier?: number, language?: string): Promise<boolean> {
    const key: string = LocalAsr.optsKey(tier, language);
    if (LocalAsr.ready && LocalAsr.worker !== undefined && LocalAsr.activeKey === key) {
      LocalAsr.disarmIdle();
      return Promise.resolve(true);
    }
    if (LocalAsr.loading !== null) {
      const pending: Promise<boolean> = LocalAsr.loading;
      if (LocalAsr.loadingKey === key) {
        return pending;
      }
      return pending.then((ok: boolean): Promise<boolean> => {
        if (LocalAsr.ready && LocalAsr.activeKey === key) {
          return Promise.resolve(true);
        }
        if (LocalAsr.waiters.length === 0) {
          LocalAsr.reset();
        }
        return LocalAsr.ensure(ctx, tier, language);
      });
    }
    if (LocalAsr.worker !== undefined) {
      if (LocalAsr.waiters.length > 0 && LocalAsr.ready) {
        // 旧配置还有排队中的活：先让它把这批跑完，下一段再切配置。
        return Promise.resolve(true);
      }
      LocalAsr.reset();
    }
    LocalAsr.disarmIdle();
    const useTier: number = LocalAsr.resolveTier(tier);
    const useLang: string = LocalAsr.resolveLang(language);
    log('local_asr_init', `tier=${useTier}:lang=${useLang}:threads=${Runtime.numThreads}:arenaOff=${Runtime.arenaOff ? 1 : 0}`);
    const loading: Promise<boolean> = new Promise<boolean>((resolve: (ok: boolean) => void) => {
      try {
        const w: worker.ThreadWorker = new worker.ThreadWorker('entry/ets/workers/LocalAsrWorker.ets', {
          name: 'taosheng-local-asr',
        });
        LocalAsr.worker = w;
        LocalAsr.ready = false;
        LocalAsr.activeKey = '';
        LocalAsr.activeNpu = useTier === TIER_SENSE_VOICE && useLang === 'auto';
        let settled: boolean = false;
        let loadTimer: number = -1;
        w.onmessage = (e: MessageEvents) => {
          const m: Record<string, Object> = e.data as Record<string, Object>;
          const type: string = `${m.msgType}`;
          if (type === 'ready') {
            const ok: boolean = m.ok === true;
            LocalAsr.ready = ok;
            LocalAsr.activeKey = ok ? key : '';
            if (!settled) {
              settled = true;
              clearTimeout(loadTimer);
              resolve(ok);
            }
            if (ok) {
              log('local_asr_ready', 1);
              LocalAsr.armIdle();
            } else {
              log('local_asr_ready_fail', `${m.err}`);
            }
          } else if (type === 'result') {
            const r: LocalResultMsg = e.data as LocalResultMsg;
            for (let i = 0; i < LocalAsr.waiters.length; i++) {
              if (LocalAsr.waiters[i].id === r.id) {
                const w0: LocalWaiter = LocalAsr.waiters[i];
                LocalAsr.waiters.splice(i, 1);
                clearTimeout(w0.timer);
                w0.resolve(r);
                break;
              }
            }
            if (LocalAsr.waiters.length === 0) {
              LocalAsr.armIdle();
            }
          } else if (type === 'error') {
            log('local_asr_worker_err', `${m.message}`);
            LocalAsr.failAll('worker_error');
          }
        };
        w.onerror = (err: ErrorEvent) => {
          log('local_asr_worker_error', err.message);
          LocalAsr.ready = false;
          LocalAsr.activeKey = '';
          if (!settled) {
            settled = true;
            clearTimeout(loadTimer);
            resolve(false);
          }
          LocalAsr.failAll('worker_error');
        };
        w.postMessage({
          msgType: 'init', context: ctx, tier: useTier,
          numThreads: Runtime.numThreads, arenaOff: Runtime.arenaOff, language: useLang,
          npuFlags: Runtime.npuFlags,
        });
        loadTimer = setTimeout(() => {
          if (!settled) {
            settled = true;
            log('local_asr_load_timeout', LOAD_TIMEOUT_MS);
            resolve(LocalAsr.ready);
          }
        }, LOAD_TIMEOUT_MS);
      } catch (e) {
        const err = e as BusinessError;
        log('local_asr_spawn_error', `${err.code}:${err.message}`);
        LocalAsr.worker = undefined;
        LocalAsr.ready = false;
        resolve(false);
      }
    });
    LocalAsr.loading = loading;
    LocalAsr.loadingKey = key;
    loading.then(() => {
      if (LocalAsr.loading === loading) {
        LocalAsr.loading = null;
        LocalAsr.loadingKey = '';
      }
    });
    return loading;
  }

  static async transcribe(ctx: common.Context, path: string, opts?: LocalAsrOptions): Promise<AsrResult> {
    const t0: number = Date.now();
    const out: AsrResult = {
      ok: false, text: '', segments: [], durationMs: 0, httpCode: 0, err: '', elapsedMs: 0,
      source: 'local',
    };
    let size: number = 0;
    try {
      size = fileIo.statSync(path).size;
    } catch (e) {
      out.err = 'read:音频文件不存在';
      return out;
    }
    // 粗估时长仅用于进度；worker 回报的 durMs 会覆盖它（兼容非 16k 导入音频）。
    out.durationMs = Math.max(0, Math.round((size - 44) / 32));
    const tier: number | undefined = opts !== undefined ? opts.tier : undefined;
    const lang: string | undefined = opts !== undefined ? opts.language : undefined;
    const useTier: number = LocalAsr.resolveTier(tier);
    out.modelTag = useTier === TIER_SENSE_VOICE ? '本地·SenseVoice' : '本地·paraformer-small';
    const ok: boolean = await LocalAsr.ensure(ctx, tier, lang);
    const w: worker.ThreadWorker | undefined = LocalAsr.worker;
    if (!ok || w === undefined) {
      out.err = '本地模型未就绪';
      out.elapsedMs = Date.now() - t0;
      log('local_asr_result', `${path.split('/').pop()}:0:${out.elapsedMs}ms:${out.err}`);
      return out;
    }
    const id: number = LocalAsr.nextId++;
    // 长录音按停顿分块后逐块解码，超时按音频时长放宽（2 倍实时 + 60s，最低 180s）。
    const timeoutMs: number = Math.max(JOB_TIMEOUT_MS, Math.round(out.durationMs * 2) + 60000);
    const res: LocalResultMsg = await new Promise<LocalResultMsg>((resolve: (r: LocalResultMsg) => void) => {
      const timer: number = setTimeout(() => {
        for (let i = 0; i < LocalAsr.waiters.length; i++) {
          if (LocalAsr.waiters[i].id === id) {
            LocalAsr.waiters.splice(i, 1);
            break;
          }
        }
        const r: LocalResultMsg = {
          msgType: 'result', id: id, ok: false, text: '', segments: [], ms: timeoutMs,
          err: '本地识别超时', durMs: 0, lang: '',
        };
        resolve(r);
      }, timeoutMs);
      LocalAsr.waiters.push({ id: id, resolve: resolve, timer: timer });
      w.postMessage({ msgType: 'transcribe', id: id, path: path });
    });
    out.elapsedMs = Date.now() - t0;
    if (!res.ok) {
      out.err = res.err !== '' ? res.err : 'local_failed';
      log('local_asr_result', `${path.split('/').pop()}:0:${out.elapsedMs}ms:${out.err}`);
      return out;
    }
    if (res.durMs > 0) {
      out.durationMs = res.durMs;
    }
    // 成功解码但没字（纯静音/环境声）按成功空结果，队列正常消费，不反复重试。
    out.ok = true;
    const rawSegs: LocalChunkMsg[] = res.segments !== undefined ? res.segments : [];
    const segs: AsrSegment[] = [];
    const parts: string[] = [];
    let text: string = res.text.trim();
    for (let i = 0; i < rawSegs.length; i++) {
      const raw: LocalChunkMsg = rawSegs[i];
      let sText: string = raw.text.trim();
      if (AppFlags.hotwordFix && sText !== '') {
        sText = Hotwords.correct(sText).text;
      }
      if (sText === '') {
        continue;
      }
      segs.push({
        start: Math.max(0, raw.start), end: Math.max(raw.start + 0.001, raw.end), text: sText, speaker: 0,
      });
      parts.push(sText);
    }
    if (rawSegs.length > 0) {
      text = parts.join('');
    } else if (AppFlags.hotwordFix && text !== '') {
      // 兼容旧 worker 只回整段 text 的情况。
      const fixed = Hotwords.correct(text);
      text = fixed.text;
    }
    if (text !== '' && segs.length === 0) {
      segs.push({
        start: 0, end: Math.max(1, out.durationMs / 1000), text: text, speaker: 0,
      });
    }
    out.text = text;
    out.segments = segs;
    log('local_asr_result', `${path.split('/').pop()}:1:${out.elapsedMs}ms:${text.length}chars:lang=${res.lang}:segs=${segs.length}`);
    return out;
  }

  /** 释放模型内存（安静 6 分钟自动调用；也可由外部显式调用）。 */
  static reset(): void {
    LocalAsr.disarmIdle();
    LocalAsr.failAll('本地模型已释放');
    const old: worker.ThreadWorker | undefined = LocalAsr.worker;
    LocalAsr.worker = undefined;
    LocalAsr.ready = false;
    LocalAsr.activeKey = '';
    LocalAsr.activeNpu = false;
    LocalAsr.loading = null;
    LocalAsr.loadingKey = '';
    if (old !== undefined) {
      // 先让 worker 释放 NPU 张量/执行器（npuRelease），再终止线程；延迟 150ms 避免抢占新 worker 初始化。
      try {
        old.postMessage({ msgType: 'shutdown' });
      } catch (e) {
      }
      setTimeout(() => {
        try {
          old.terminate();
        } catch (e) {
        }
      }, 150);
    }
    log('local_asr_release', 1);
  }
}
