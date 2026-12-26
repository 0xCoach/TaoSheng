/**
 * 按住说话加待办（对齐原版 QuickTodoActivity 的“按住说话”入口）。
 *
 * 和原版的关键差别在取音方式：原版是独立 Activity，自己开一路录音；
 * 鸿蒙版这台手机上麦克风永远只有一路真正的采集在跑（常驻采集 / 录音会话），
 * 再 new 一路去抢只会报 illegal state，把整夜睡眠链一起弄断。
 * 所以这里用 MicBus 旁听已经在跑的那一路：有采集就挂上去，没有才自己临时开一路，松开立刻释放。
 */
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Recorder, MicBus, PcmSink } from './Recorder';
import { CloudAsr, AsrResult } from './CloudAsr';
import { AsrRouter } from './AsrRouter';
import { SegmentStore } from './SegmentStore';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function sleep(ms: number): Promise<void> {
  return new Promise<void>((resolve) => {
    setTimeout(() => {
      resolve();
    }, ms);
  });
}

const MAX_SAMPLES: number = 16000 * 60;

class VoiceTap implements PcmSink {
  private chunks: Float32Array[] = [];
  private total: number = 0;

  onPcm(samples: Float32Array, seq: number): void {
    if (this.total >= MAX_SAMPLES) {
      return;
    }
    const copy: Float32Array = new Float32Array(samples.length);
    copy.set(samples);
    this.chunks.push(copy);
    this.total += copy.length;
  }

  ms(): number {
    return Math.round(this.total * 1000 / 16000);
  }

  samples(): Float32Array {
    const out: Float32Array = new Float32Array(this.total);
    let off: number = 0;
    for (let i = 0; i < this.chunks.length; i++) {
      out.set(this.chunks[i], off);
      off += this.chunks[i].length;
    }
    return out;
  }
}

export class QuickVoice {
  private static tap: VoiceTap | null = null;
  private static own: Recorder | null = null;
  private static busy: boolean = false;

  /** 按下：开始收 PCM。返回 false 表示这一路起不来（权限/设备被占）。 */
  static async begin(ctx: common.Context): Promise<boolean> {
    if (QuickVoice.busy) {
      return true;
    }
    QuickVoice.busy = true;
    const tap: VoiceTap = new VoiceTap();
    QuickVoice.tap = tap;
    if (MicBus.producers > 0) {
      MicBus.add(tap);
      log('quick_voice_tap', 'shared');
      return true;
    }
    const rec: Recorder = new Recorder();
    try {
      await rec.init();
      await rec.start(tap);
      QuickVoice.own = rec;
      log('quick_voice_tap', 'own');
      return true;
    } catch (e) {
      log('quick_voice_start_error', `${e}`);
      QuickVoice.busy = false;
      QuickVoice.tap = null;
      return false;
    }
  }

  /** 松开：停收、落 WAV、走本机/云端识别，返回清理过口令前缀的识别文本（失败返回空串）。 */
  static async end(ctx: common.Context): Promise<string> {
    return QuickVoice.finish(ctx, true);
  }

  /** 松开：保留原话识别文本（手动待办拆卡用，去掉前缀交给整理模型，原话仍要展示）。 */
  static async endRaw(ctx: common.Context): Promise<string> {
    return QuickVoice.finish(ctx, false);
  }

  private static async finish(ctx: common.Context, clean: boolean): Promise<string> {
    if (!QuickVoice.busy) {
      return '';
    }
    QuickVoice.busy = false;
    const tap: VoiceTap | null = QuickVoice.tap;
    QuickVoice.tap = null;
    if (tap === null) {
      return '';
    }
    const own: Recorder | null = QuickVoice.own;
    QuickVoice.own = null;
    if (own !== null) {
      // 自己的那一路：release 内部会先把队列发完再放开设备，最后一块不丢。
      await own.release();
    } else {
      // 旁听别人的那一路：给最后一两个 20ms 块留一点到达时间，再从总线摘掉。
      await sleep(150);
      MicBus.remove(tap);
    }
    const ms: number = tap.ms();
    log('quick_voice_len', ms);
    if (ms < 400) {
      return '';
    }
    const dir: string = `${ctx.filesDir}/quick`;
    try {
      if (!fileIo.accessSync(dir)) {
        fileIo.mkdirSync(dir, true);
      }
    } catch (e) {
      log('quick_voice_dir_error', `${e}`);
      return '';
    }
    const path: string = `${dir}/quick_last.wav`;
    const durMs: number = SegmentStore.saveAt(path, tap.samples());
    if (durMs <= 0) {
      return '';
    }
    if (!AsrRouter.ready(ctx)) {
      log('quick_voice_no_cfg', 1);
      return '';
    }
    const r: AsrResult = await AsrRouter.transcribe(ctx, path);
    log('quick_voice_asr', `${r.ok}:${r.text.length}:${r.elapsedMs}`);
    if (!r.ok) {
      return '';
    }
    return clean ? QuickVoice.clean(r.text) : r.text.trim();
  }

  /** 上滑取消：停收并丢掉这次录音，不识别、不落结果。 */
  static async cancel(): Promise<void> {
    if (!QuickVoice.busy) {
      return;
    }
    QuickVoice.busy = false;
    const tap: VoiceTap | null = QuickVoice.tap;
    QuickVoice.tap = null;
    const own: Recorder | null = QuickVoice.own;
    QuickVoice.own = null;
    if (own !== null) {
      await own.release();
    } else if (tap !== null) {
      await sleep(50);
      MicBus.remove(tap);
    }
    log('quick_voice_cancel', 1);
  }

  /** 去掉“记一下 / 帮我记 / 加个待办”这类口令词，只留事情本身。 */
  private static clean(raw: string): string {
    let t: string = raw.trim();
    const prefixes: string[] = ['帮我记一下', '帮我记', '记一下', '记录一下', '加个待办', '添加待办',
      '新建待办', '提醒我', '待办'];
    let changed: boolean = true;
    while (changed) {
      changed = false;
      for (let i = 0; i < prefixes.length; i++) {
        if (t.startsWith(prefixes[i])) {
          t = t.substring(prefixes[i].length).trim();
          changed = true;
        }
      }
    }
    const tails: string[] = ['。', '，', ',', '.'];
    for (let i = 0; i < tails.length; i++) {
      if (t.endsWith(tails[i])) {
        t = t.substring(0, t.length - 1);
      }
    }
    return t.trim();
  }

  static recording(): boolean {
    return QuickVoice.busy;
  }
}
