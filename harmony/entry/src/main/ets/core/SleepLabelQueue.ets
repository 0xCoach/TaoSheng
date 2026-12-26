/**
 * 睡眠片段声纹/声学特征 Worker 客户端。
 *
 * 只负责把单个 WAV 片段送到 SleepLabelWorker，避免 SleepTracker 在 UI 线程同步执行
 * Cam++ 推理和逐采样 DSP。调用方仍按原来的顺序 await 结果，因此分类口径不变。
 */
import { worker, MessageEvents, ErrorEvent } from '@kit.ArkTS';
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';
const WORKER_PATH: string = 'entry/ets/workers/SleepLabelWorker.ets';

export interface SleepClipLabel {
  ok: boolean;
  samples: number;
  periodicity: number;
  lowFreqRatio: number;
  vpReady: boolean;
  name: string;
  score: number;
  second: string;
  secondScore: number;
  err: string;
}

interface InitMessage {
  msgType: 'init';
  context: common.Context;
}

interface ClipRequestMessage {
  msgType: 'clip';
  seq: number;
  path: string;
}

interface ReadyMessage {
  msgType: 'ready';
  ok: boolean;
  vpReady: boolean;
  ms: number;
  err: string;
}

interface ClipResponseMessage extends SleepClipLabel {
  msgType: 'cliped';
  seq: number;
}

interface Waiter {
  resolve: (value: SleepClipLabel) => void;
  reject: (reason: Error) => void;
}

function log(key: string, value: string): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', key, value);
}

export class SleepLabelQueue {
  private static worker: worker.ThreadWorker | undefined = undefined;
  private static initPromise: Promise<void> | undefined = undefined;
  private static seq: number = 0;
  private static waiters: Map<number, Waiter> = new Map();
  private static idleTimer: number = -1;
  private static readonly IDLE_TERMINATE_MS: number = 30000;

  /** 处理一个睡眠 WAV 片段；模型在 Worker 内常驻到本批 labelSession 结束。 */
  static analyze(ctx: common.Context, path: string): Promise<SleepClipLabel> {
    return SleepLabelQueue.ensure(ctx).then(() => {
      return new Promise<SleepClipLabel>((resolve, reject) => {
        const w: worker.ThreadWorker | undefined = SleepLabelQueue.worker;
        if (w === undefined) {
          reject(new Error('sleep label worker unavailable'));
          return;
        }
        const seq: number = ++SleepLabelQueue.seq;
        if (SleepLabelQueue.idleTimer !== -1) {
          clearTimeout(SleepLabelQueue.idleTimer);
          SleepLabelQueue.idleTimer = -1;
        }
        SleepLabelQueue.waiters.set(seq, { resolve, reject });
        const msg: ClipRequestMessage = { msgType: 'clip', seq, path };
        try {
          w.postMessage(msg);
        } catch (e) {
          SleepLabelQueue.waiters.delete(seq);
          reject(e as Error);
        }
      });
    });
  }

  /** 一批报告处理完后释放 Worker 和 ONNX 模型；下次调用重新初始化。 */
  static shutdown(): void {
    if (SleepLabelQueue.idleTimer !== -1) {
      clearTimeout(SleepLabelQueue.idleTimer);
      SleepLabelQueue.idleTimer = -1;
    }
    const w: worker.ThreadWorker | undefined = SleepLabelQueue.worker;
    SleepLabelQueue.worker = undefined;
    SleepLabelQueue.initPromise = undefined;
    if (w !== undefined) {
      try {
        w.terminate();
      } catch (e) {
        log('sleep_label_terminate_error', `${e}`);
      }
    }
    const pending: Waiter[] = Array.from(SleepLabelQueue.waiters.values());
    SleepLabelQueue.waiters.clear();
    for (let i = 0; i < pending.length; i++) {
      pending[i].reject(new Error('sleep label worker shutdown'));
    }
  }

  /** 一批标注结束后不立即杀 Worker：等待可能仍在队列中的实时判定，空闲后自动释放。 */
  static release(): void {
    SleepLabelQueue.scheduleIdle();
  }

  private static ensure(ctx: common.Context): Promise<void> {
    if (SleepLabelQueue.initPromise !== undefined) {
      return SleepLabelQueue.initPromise;
    }
    SleepLabelQueue.initPromise = new Promise<void>((resolve, reject) => {
      let w: worker.ThreadWorker;
      try {
        w = new worker.ThreadWorker(WORKER_PATH, { name: 'taosheng-sleep-label' });
      } catch (e) {
        SleepLabelQueue.initPromise = undefined;
        reject(e as Error);
        return;
      }
      SleepLabelQueue.worker = w;

      w.onmessage = (e: MessageEvents): void => {
        const data: Record<string, Object> = e.data as Record<string, Object>;
        const type: string = `${data.msgType ?? ''}`;
        if (type === 'ready') {
          const ready: ReadyMessage = e.data as ReadyMessage;
          if (ready.ok) {
            log('sleep_label_worker_ready', `vp=${ready.vpReady ? 1 : 0}:${ready.ms}ms`);
            resolve();
          } else {
            const err: Error = new Error(ready.err || 'sleep label init failed');
            SleepLabelQueue.failAll(err);
            SleepLabelQueue.shutdown();
            reject(err);
          }
          return;
        }
        if (type === 'cliped') {
          const res: ClipResponseMessage = e.data as ClipResponseMessage;
          const waiter: Waiter | undefined = SleepLabelQueue.waiters.get(res.seq);
          if (waiter === undefined) {
            return;
          }
          SleepLabelQueue.waiters.delete(res.seq);
          waiter.resolve({
            ok: res.ok,
            samples: res.samples,
            periodicity: res.periodicity,
            lowFreqRatio: res.lowFreqRatio,
            vpReady: res.vpReady,
            name: res.name,
            score: res.score,
            second: res.second,
            secondScore: res.secondScore,
            err: res.err,
          });
          SleepLabelQueue.scheduleIdle();
        }
      };

      w.onerror = (err: ErrorEvent): void => {
        const error: Error = new Error(err.message || 'sleep label worker error');
        log('sleep_label_worker_error', error.message);
        SleepLabelQueue.failAll(error);
        SleepLabelQueue.shutdown();
        reject(error);
      };

      const init: InitMessage = { msgType: 'init', context: ctx };
      w.postMessage(init);
    });
    return SleepLabelQueue.initPromise;
  }

  private static scheduleIdle(): void {
    if (SleepLabelQueue.waiters.size > 0) {
      return;
    }
    if (SleepLabelQueue.idleTimer !== -1) {
      clearTimeout(SleepLabelQueue.idleTimer);
    }
    SleepLabelQueue.idleTimer = setTimeout(() => {
      SleepLabelQueue.idleTimer = -1;
      SleepLabelQueue.shutdown();
    }, SleepLabelQueue.IDLE_TERMINATE_MS);
  }

  private static failAll(err: Error): void {
    const pending: Waiter[] = Array.from(SleepLabelQueue.waiters.values());
    SleepLabelQueue.waiters.clear();
    for (let i = 0; i < pending.length; i++) {
      pending[i].reject(err);
    }
  }
}
