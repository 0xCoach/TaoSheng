/**
 * #253：Silero VAD 的显式生命周期封装（替代 sherpa_onnx 上游 new Vad 无 destroy 的实现）。
 * 每个实例用完必须 release()：内部 60s ring buffer 约 3.84MB，上游只能等 JS GC finalizer，
 * 睡眠监测每 2 秒喂 62 帧、环境声每次分析新建一个，native heap 会持续上涨触发系统强杀。
 */
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import {
  vadAccept,
  vadCreate,
  vadDestroy,
  vadEmpty,
  vadFlush,
  vadFront,
  vadPop,
} from 'libtaoaac.so';

export interface VadSegmentView {
  /** 输入样本时间线起点（16k 样本下标，与上游 SpeechSegment.start 同口径）。 */
  start: number;
  samples: Float32Array;
}

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

export class VadNative {
  readonly windowSize: number;
  private handle: object | undefined = undefined;

  /** rawfile/silero_vad.onnx → files/sleep-model/silero_vad.onnx（C API 要真实路径；sleep-model 已在备份排除）。 */
  static ensureModel(ctx: common.Context): string {
    const dir: string = `${ctx.filesDir}/sleep-model`;
    const dst: string = `${dir}/silero_vad.onnx`;
    const want: number = 2327524;
    try {
      if (fileIo.accessSync(dst)) {
        const st: fileIo.Stat = fileIo.statSync(dst);
        if (st.size === want) {
          return dst;
        }
      }
    } catch (e) {
    }
    try {
      if (!fileIo.accessSync(dir)) {
        fileIo.mkdirSync(dir, true);
      }
    } catch (e) {
    }
    try {
      const data: Uint8Array = ctx.resourceManager.getRawFileContentSync('silero_vad.onnx');
      const ab: ArrayBuffer = new ArrayBuffer(data.length);
      new Uint8Array(ab).set(data);
      const tmp: string = `${dst}.part`;
      const fp = fileIo.openSync(tmp, fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC);
      try {
        fileIo.writeSync(fp.fd, ab);
      } finally {
        fileIo.closeSync(fp);
      }
      fileIo.renameSync(tmp, dst);
      log('vad_model_copy', `${data.length}`);
    } catch (e) {
      // 并发复制时可能已被另一 worker 落盘；只要最终文件大小正确就复用。
      try {
        const st: fileIo.Stat = fileIo.statSync(dst);
        if (st.size !== want) {
          throw new Error(`vad model bad size ${st.size}`);
        }
      } catch (e2) {
        throw new Error(`vad model stage failed: ${e}`);
      }
    }
    return dst;
  }

  constructor(ctx: common.Context, threshold: number, minSpeech: number, minSilence: number,
    windowSize: number, bufSec: number) {
    const model: string = VadNative.ensureModel(ctx);
    this.handle = vadCreate(model, threshold, minSpeech, minSilence, windowSize, bufSec);
    this.windowSize = windowSize;
  }

  acceptWaveform(samples: Float32Array): void {
    if (this.handle !== undefined) {
      vadAccept(this.handle, samples);
    }
  }

  isEmpty(): boolean {
    return this.handle === undefined ? true : vadEmpty(this.handle);
  }

  front(): VadSegmentView {
    if (this.handle === undefined) {
      return { start: 0, samples: new Float32Array(0) };
    }
    return vadFront(this.handle) as VadSegmentView;
  }

  pop(): void {
    if (this.handle !== undefined) {
      vadPop(this.handle);
    }
  }

  flush(): void {
    if (this.handle !== undefined) {
      vadFlush(this.handle);
    }
  }

  release(): void {
    if (this.handle !== undefined) {
      vadDestroy(this.handle);
      this.handle = undefined;
    }
  }
}
