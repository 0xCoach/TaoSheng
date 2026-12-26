/**
 * 录音采集：16kHz / mono / S16LE / RAW。
 * 读到的 PCM 转 Float32（/32768）后按包交给上层（页面→worker）。
 */
import { audio } from '@kit.AudioKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { PlaybackStore } from './PlaybackStore';

const SAMPLE_RATE: number = 16000;

export const SAMPLE_RATE_HZ: number = SAMPLE_RATE;

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

export interface PcmSink {
  onPcm(samples: Float32Array, seq: number): void;
}

/**
 * 全局麦克风旁听总线。
 *
 * 这台机器上永远只有一路采集真正占着麦克风（常驻采集 keeper 或录音那条），
 * 别的页面想要「现场听一句」（例如待办页按住说话），不能再 new 一个 Recorder 去抢——
 * 抢输的一路会报 illegal state，整条睡眠/录音链都会断。
 * 所以这里把已经在跑的那一路 PCM 复制给临时旁听者：谁都不用抢设备。
 */
export class MicBus {
  static taps: PcmSink[] = [];
  /** 当前有几路采集在跑（>0 表示麦克风已被占用，旁听即可）。 */
  static producers: number = 0;

  static add(tap: PcmSink): void {
    if (MicBus.taps.indexOf(tap) < 0) {
      MicBus.taps.push(tap);
    }
  }

  static remove(tap: PcmSink): void {
    const i: number = MicBus.taps.indexOf(tap);
    if (i >= 0) {
      MicBus.taps.splice(i, 1);
    }
  }

  static push(samples: Float32Array, seq: number): void {
    if (MicBus.taps.length === 0) {
      return;
    }
    const copy: PcmSink[] = MicBus.taps.slice();
    for (let i = 0; i < copy.length; i++) {
      try {
        copy[i].onPcm(samples, seq);
      } catch (e) {
        console.error(`mic tap failed: ${e}`);
      }
    }
  }
}

interface PcmBlock {
  data: Float32Array;
  seq: number;
}

export class Recorder {
  private capturer: audio.AudioCapturer | undefined = undefined;
  private running: boolean = false;
  private seq: number = 0;
  private samples: number = 0;
  private mutedForPlayback: number = 0;
  private sinks: PcmSink[] = [];
  // 采集回调必须零阻塞：readData 只把一块 20ms PCM 入队，真正的分发（落盘、VAD、统计）在
  // 后面的任务里做。主线程被 ASR/声纹/落盘卡住 300ms 时，数据留在队列里而不是被音频设备丢弃。
  private pending: PcmBlock[] = [];
  private pendingSamples: number = 0;
  private draining: boolean = false;
  private overrunSamples: number = 0;
  private maxPendingSamples: number = SAMPLE_RATE * 12;

  async init(): Promise<void> {
    if (this.capturer) {
      return;
    }
    const streamInfo: audio.AudioStreamInfo = {
      samplingRate: audio.AudioSamplingRate.SAMPLE_RATE_16000,
      channels: audio.AudioChannel.CHANNEL_1,
      sampleFormat: audio.AudioSampleFormat.SAMPLE_FORMAT_S16LE,
      encodingType: audio.AudioEncodingType.ENCODING_TYPE_RAW,
    };
    // 2026-12-11 实机回归：鸿蒙的 SOURCE_TYPE_VOICE_RECOGNITION 在这台 HarmonyOS 真机 上
    // 虽然能创建、心跳也增长，但 VAD 完全收不到人声（切过去后 0 段转写）。
    // 原版安卓的 VOICE_RECOGNITION 不能直接等价照搬；这里回到已验证可用的 MIC。
    const capturerInfo: audio.AudioCapturerInfo = {
      source: audio.SourceType.SOURCE_TYPE_MIC,
      capturerFlags: 0,
    };
    const options: audio.AudioCapturerOptions = {
      streamInfo: streamInfo,
      capturerInfo: capturerInfo,
    };
    this.capturer = await audio.createAudioCapturer(options);
    log('mic_source', 'mic');
    const info: audio.AudioStreamInfo = this.capturer.getStreamInfoSync();
    log('mic_stream_sr', info.samplingRate);
    log('mic_stream_channels', info.channels);
    log('mic_stream_format', info.sampleFormat);
    this.capturer.on('readData', (buffer: ArrayBuffer) => {
      this.handle(buffer);
    });
  }

  private handle(buffer: ArrayBuffer): void {
    if (!this.running || this.sinks.length === 0) {
      return;
    }
    const i16: Int16Array = new Int16Array(buffer);
    const f32: Float32Array = new Float32Array(i16.length);
    for (let i = 0; i < i16.length; i++) {
      f32[i] = i16[i] / 32768.0;
    }
    // 半双工：手机自己在放（试听 / 会话回放）时，扬声器出来的声音本来就不是环境语音。
    // 这里直接把这一段替换成等长静音——时间轴不变，但 VAD、转写、声纹都看不到它，
    // 不会再有“自己的播放被重复记录”这种事后补救。
    if (PlaybackStore.localPlaying()) {
      f32.fill(0);
      this.mutedForPlayback += f32.length;
    }
    this.samples += f32.length;
    this.seq += 1;
    if (this.pendingSamples + f32.length > this.maxPendingSamples) {
      // 队列都满了才说明真的跟不上：记下丢了多少样，交给心跳暴露，不再静默丢音频。
      this.overrunSamples += f32.length;
      if (this.overrunSamples % (SAMPLE_RATE * 5) < f32.length) {
        log('pcm_overrun', `${this.overrunSamples}:${this.pendingSamples}`);
      }
      return;
    }
    this.pending.push({ data: f32, seq: this.seq });
    this.pendingSamples += f32.length;
    this.scheduleDrain();
  }

  /** 每轮只发一块：让音频回调、UI 事件和分发交替执行，绝不一口气把几百块灌进同一次调用。 */
  private drainPending(): void {
    this.draining = false;
    if (this.pending.length === 0) {
      return;
    }
    const block: PcmBlock[] = this.pending.splice(0, 1);
    this.pendingSamples -= block[0].data.length;
    const sinks: PcmSink[] = this.sinks.slice();
    for (let i = 0; i < sinks.length; i++) {
      try {
        sinks[i].onPcm(block[0].data, block[0].seq);
      } catch (e) {
        console.error(`pcm sink failed: ${e}`);
      }
    }
    // 旁听者拿到的是同一条时间轴上的同一块 PCM，与正式消费者完全同步。
    MicBus.push(block[0].data, block[0].seq);
    if (this.pending.length > 0) {
      this.scheduleDrain();
    }
  }

  private scheduleDrain(): void {
    if (this.draining) {
      return;
    }
    this.draining = true;
    setTimeout(() => {
      this.drainPending();
    }, 0);
  }

  bufferedSamples(): number {
    return this.pendingSamples;
  }

  overrunCount(): number {
    return this.overrunSamples;
  }

  resetHealth(): void {
    this.overrunSamples = 0;
  }

  async start(sink?: PcmSink): Promise<void> {
    if (!this.capturer) {
      throw new Error('recorder not initialized');
    }
    this.sinks = [];
    if (sink) {
      this.addSink(sink);
    }
    this.seq = 0;
    this.samples = 0;
    this.pending = [];
    this.pendingSamples = 0;
    this.draining = false;
    this.overrunSamples = 0;
    try {
      await this.capturer.start();
      this.running = true;
      MicBus.producers += 1;
    } catch (e) {
      const err = e as BusinessError;
      throw new Error(`capturer start failed: ${err.code} ${err.message}`);
    }
  }

  /** 多消费者：普通录音和睡眠检测可以同时挂在这一路采集上，不互相顶掉。 */
  addSink(sink: PcmSink): void {
    if (this.sinks.indexOf(sink) < 0) {
      this.sinks.push(sink);
    }
  }

  removeSink(sink?: PcmSink): void {
    if (!sink) {
      this.sinks = [];
      return;
    }
    const index: number = this.sinks.indexOf(sink);
    if (index >= 0) {
      this.sinks.splice(index, 1);
    }
  }

  sinkCount(): number {
    return this.sinks.length;
  }

  isRunning(): boolean {
    return this.running;
  }

  async stop(): Promise<void> {
    const wasRunning: boolean = this.running;
    this.running = false;
    if (wasRunning && MicBus.producers > 0) {
      MicBus.producers -= 1;
    }
    // 停止前把队列发完，但最多占 300ms：宁可丢掉尾部极短一截，也不能让“停止”卡住界面。
    const t0: number = Date.now();
    while (this.pending.length > 0 && Date.now() - t0 < 300) {
      this.drainPending();
    }
    if (this.pending.length > 0) {
      log('pcm_stop_drop', `${this.pendingSamples}`);
      this.pending = [];
      this.pendingSamples = 0;
    }
    if (this.capturer) {
      try {
        await this.capturer.stop();
      } catch (e) {
        const err = e as BusinessError;
        console.error(`capturer stop failed: ${err.code} ${err.message}`);
      }
    }
    this.sinks = [];
  }

  async release(): Promise<void> {
    await this.stop();
    if (this.capturer) {
      try {
        await this.capturer.release();
      } catch (e) {
        const err = e as BusinessError;
        console.error(`capturer release failed: ${err.code} ${err.message}`);
      }
      this.capturer = undefined;
    }
  }

  totalSamples(): number {
    return this.samples;
  }

  readCalls(): number {
    return this.seq;
  }
}
