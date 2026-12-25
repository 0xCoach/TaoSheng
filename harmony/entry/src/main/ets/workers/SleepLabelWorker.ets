/**
 * 睡眠报告片段处理 Worker：WAV 读取、周期/低频特征、声纹嵌入检索都在这里执行。
 * 主线程只接收每段结论，避免起床收口和打开旧睡眠报告时触发 THREAD_BLOCK_6S。
 */
import { ErrorEvent, MessageEvents, ThreadWorkerGlobalScope, worker } from '@kit.ArkTS';
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { SleepAudioDsp } from '../core/SleepAudioDsp';
import { Voiceprint, VpBest } from '../core/Voiceprint';

const workerPort: ThreadWorkerGlobalScope = worker.workerPort;
const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(key: string, value: string): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', key, value);
}

interface InitMessage {
  msgType: 'init';
  context: common.Context;
}

interface ClipMessage {
  msgType: 'clip';
  seq: number;
  path: string;
}

function ready(ok: boolean, vpReady: boolean, ms: number, err: string): void {
  workerPort.postMessage({ msgType: 'ready', ok, vpReady, ms, err });
}

function clipError(seq: number, err: string): void {
  workerPort.postMessage({
    msgType: 'cliped',
    seq,
    ok: false,
    samples: 0,
    periodicity: 0,
    lowFreqRatio: 0,
    vpReady: false,
    name: '',
    score: 0,
    second: '',
    secondScore: 0,
    err,
  });
}

workerPort.onmessage = (e: MessageEvents): void => {
  const data: Record<string, Object> = e.data as Record<string, Object>;
  const type: string = `${data.msgType ?? ''}`;

  if (type === 'init') {
    const m: InitMessage = e.data as InitMessage;
    const t0: number = Date.now();
    let vpReady: boolean = false;
    let err: string = '';
    try {
      vpReady = Voiceprint.load(m.context);
      if (!vpReady) {
        err = 'voiceprint unavailable';
      }
    } catch (ex) {
      err = `${ex}`;
      log('sleep_label_init_error', err);
    }
    ready(true, vpReady, Date.now() - t0, err);
    return;
  }

  if (type === 'clip') {
    const m: ClipMessage = e.data as ClipMessage;
    try {
      const pcm: Float32Array = Voiceprint.readWav(m.path);
      if (pcm.length === 0) {
        clipError(m.seq, 'empty pcm');
        return;
      }
      const periodicity: number = SleepAudioDsp.periodicityOf(pcm);
      const lowFreqRatio: number = SleepAudioDsp.lowFreqRatio(pcm);
      let name: string = '';
      let score: number = 0;
      let second: string = '';
      let secondScore: number = 0;
      if (Voiceprint.ready) {
        try {
          const best: VpBest = Voiceprint.identify(pcm);
          name = best.name;
          score = best.score;
          second = best.second;
          secondScore = best.secondScore;
        } catch (vpEx) {
          // 声纹失败不能丢掉声学特征；主线程仍可按鼾声/媒体规则归档。
          log('sleep_label_vp_error', `${m.seq}:${vpEx}`);
        }
      }
      workerPort.postMessage({
        msgType: 'cliped',
        seq: m.seq,
        ok: true,
        samples: pcm.length,
        periodicity,
        lowFreqRatio,
        vpReady: Voiceprint.ready,
        name,
        score,
        second,
        secondScore,
        err: '',
      });
    } catch (ex) {
      log('sleep_label_clip_error', `${m.seq}:${ex}`);
      clipError(m.seq, `${ex}`);
    }
    return;
  }
};

workerPort.onerror = (err: ErrorEvent): void => {
  log('sleep_label_worker_onerror', err.message);
};
