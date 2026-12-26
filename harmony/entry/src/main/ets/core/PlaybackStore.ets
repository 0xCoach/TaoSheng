/**
 * 本机外放监测：录音时如果手机本身正在放语音助手/音乐/视频，
 * 麦克风收到的不是「屋里的人」，不能拿去判声纹，更不能入库。
 *
 * 做法：每秒读一次系统当前活跃 AudioRenderer 的 streamUsage，
 * 记录时间跨度到 files/playback/<day>.jsonl；转写落盘时按时间重叠改标「外放」。
 */
import { audio } from '@kit.AudioKit';
import { media } from '@kit.MediaKit';
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { common } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';
const POLL_MS: number = 1000;
/** 检测到活跃后，前后各留 1.2s 余量，覆盖轮询延迟和播放起止。 */
const PAD_MS: number = 1200;
/** 本机播放标记的最长有效期；超过视为 stop 事件丢失，自动解除，避免永久静音。 */
const LOCAL_MAX_MS: number = 180000;

interface PlaybackSpan {
  start: number;
  end: number;
  kind: string;
}

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function dayKey(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

export class PlaybackStore {
  static spans: PlaybackSpan[] = [];
  static loadedDay: string = '';
  static timer: number = -1;
  static ctx: common.UIAbilityContext | undefined = undefined;
  static activeStart: number = 0;
  static activeKind: string = '';
  /** 本机 AVPlayer 正在播放的起点；用于识别“涛声自己放出来的声音又被录进去”。 */
  static localStart: number = 0;
  static probeN: number = 0;
  static emptyN: number = 0;
  static lastProbeLog: number = 0;

  static start(ctx: common.UIAbilityContext): void {
    if (PlaybackStore.timer !== -1) {
      return;
    }
    PlaybackStore.ctx = ctx;
    PlaybackStore.load(ctx, dayKey(Date.now()));
    PlaybackStore.timer = setInterval(() => {
      PlaybackStore.poll();
    }, POLL_MS);
    log('playback_monitor_start', 1);
  }

  static stop(): void {
    if (PlaybackStore.timer !== -1) {
      clearInterval(PlaybackStore.timer);
      PlaybackStore.timer = -1;
    }
    PlaybackStore.closeActive(Date.now());
    PlaybackStore.noteLocalStop();
    PlaybackStore.persist();
    log('playback_monitor_stop', PlaybackStore.spans.length);
  }

  /**
   * 本机是否正在外放。采集层用它做半双工：自己在放的时候，麦克风那一路按静音处理。
   * 带 180 秒上限兜底——页面异常退出丢了 stop 事件时，不能把采集永久静音。
   */
  static localPlaying(): boolean {
    if (PlaybackStore.localStart <= 0) {
      return false;
    }
    if (Date.now() - PlaybackStore.localStart > LOCAL_MAX_MS) {
      log('playback_local_expired', Math.round((Date.now() - PlaybackStore.localStart) / 1000));
      PlaybackStore.localStart = 0;
      return false;
    }
    return true;
  }

  /** 本机 AVPlayer 开始播放；与系统 AudioRenderer 轮询互为兜底，避免轮询漏掉短试听。 */
  static noteLocalStart(): void {
    if (PlaybackStore.localStart <= 0) {
      PlaybackStore.localStart = Date.now();
      log('playback_local_start', 1);
    }
  }

  /**
   * 给本机任意 AVPlayer 挂上「我在放」标记。
   * 之前只有标注页的试听调了 noteLocalStart，会话回放、记忆页播报、整理试听、
   * 睡眠回放都没挂，于是同一类“自己播的被自己录下来”在别的页面继续复现。
   * 这里按播放器状态统一挂：playing 开始、completed/released/stopped/idle 结束，
   * 任何页面新建 AVPlayer 后调一次即可，不用各自记着。
   */
  static guard(p: media.AVPlayer): void {
    try {
      p.on('stateChange', (state: media.AVPlayerState) => {
        if (state === 'playing') {
          PlaybackStore.noteLocalStart();
        } else if (state === 'completed' || state === 'released' ||
          state === 'stopped' || state === 'idle') {
          PlaybackStore.noteLocalStop();
        }
      });
    } catch (e) {
      const err = e as BusinessError;
      log('playback_guard_error', `${err.code}:${err.message}`);
    }
  }

  static noteLocalStop(): void {
    if (PlaybackStore.localStart <= 0) {
      return;
    }
    const a: number = PlaybackStore.localStart - PAD_MS;
    const b: number = Date.now() + PAD_MS;
    PlaybackStore.localStart = 0;
    if (b > a) {
      PlaybackStore.spans.push({ start: a, end: b, kind: 'local' });
      PlaybackStore.persist();
      log('playback_local_span', `${Math.round((b - a) / 1000)}s`);
    }
  }

  private static currentKind(): string {
    try {
      const mgr: audio.AudioStreamManager = audio.getAudioManager().getStreamManager();
      const arr: audio.AudioRendererChangeInfoArray = mgr.getCurrentAudioRendererInfoArraySync();
      PlaybackStore.probeN++;
      if (arr.length === 0) {
        PlaybackStore.emptyN++;
      }
      for (let i = 0; i < arr.length; i++) {
        const u: number = Number(arr[i].rendererInfo.usage);
        if (u === Number(audio.StreamUsage.STREAM_USAGE_VOICE_ASSISTANT)) {
          return 'assistant';
        }
        if (u === Number(audio.StreamUsage.STREAM_USAGE_VOICE_COMMUNICATION)) {
          return 'call';
        }
        if (u === Number(audio.StreamUsage.STREAM_USAGE_VOICE_MESSAGE)) {
          return 'voice_msg';
        }
      }
      for (let i = 0; i < arr.length; i++) {
        const u: number = Number(arr[i].rendererInfo.usage);
        if (u === Number(audio.StreamUsage.STREAM_USAGE_MUSIC) ||
          u === Number(audio.StreamUsage.STREAM_USAGE_MOVIE) ||
          u === Number(audio.StreamUsage.STREAM_USAGE_AUDIOBOOK) ||
          u === Number(audio.StreamUsage.STREAM_USAGE_GAME) ||
          u === Number(audio.StreamUsage.STREAM_USAGE_MEDIA)) {
          return 'media';
        }
      }
      return '';
    } catch (e) {
      const err = e as BusinessError;
      log('playback_probe_error', `${err.code}:${err.message}`);
      return '';
    }
  }

  private static poll(): void {
    const now: number = Date.now();
    const day: string = dayKey(now);
    if (day !== PlaybackStore.loadedDay && PlaybackStore.ctx) {
      PlaybackStore.closeActive(now);
      PlaybackStore.persist();
      PlaybackStore.spans = [];
      PlaybackStore.loadedDay = day;
    }
    const kind: string = PlaybackStore.currentKind();
    if (kind !== '') {
      if (PlaybackStore.activeStart === 0) {
        PlaybackStore.activeStart = now;
        PlaybackStore.activeKind = kind;
        log('playback_active', `${kind}:${day}`);
      } else if (kind !== PlaybackStore.activeKind) {
        // 助手播报切到音乐等，仍算连续外放，只更新类型。
        PlaybackStore.activeKind = kind;
      }
    } else if (PlaybackStore.activeStart > 0) {
      PlaybackStore.closeActive(now);
    }
    // 每 60s 留一次探针计数，便于确认系统接口是否真的能看见活跃流。
    if (now - PlaybackStore.lastProbeLog >= 60000) {
      PlaybackStore.lastProbeLog = now;
      log('playback_probe', `n${PlaybackStore.probeN}:empty${PlaybackStore.emptyN}:spans${PlaybackStore.spans.length}`);
    }
  }

  private static closeActive(now: number): void {
    if (PlaybackStore.activeStart <= 0) {
      return;
    }
    const a: number = PlaybackStore.activeStart - PAD_MS;
    const b: number = now + PAD_MS;
    if (b > a) {
      PlaybackStore.spans.push({ start: a, end: b, kind: PlaybackStore.activeKind });
      log('playback_span', `${PlaybackStore.activeKind}:${Math.round((b - a) / 1000)}s`);
    }
    PlaybackStore.activeStart = 0;
    PlaybackStore.activeKind = '';
    PlaybackStore.persist();
  }

  /** 返回与转写段落重叠的外放类型；本机播放返回 local，系统外放返回 assistant/media 等。 */
  static kindAt(startMs: number, durMs: number): string {
    if (PlaybackStore.ctx && PlaybackStore.loadedDay !== dayKey(startMs)) {
      PlaybackStore.load(PlaybackStore.ctx, dayKey(startMs));
    }
    const a: number = startMs - PAD_MS;
    const b: number = startMs + Math.max(0, durMs) + PAD_MS;
    // 正在播放的本机试听还没落 span，先按 [localStart, now+PAD] 算重叠。
    if (PlaybackStore.localStart > 0 && a < Date.now() + PAD_MS && b > PlaybackStore.localStart - PAD_MS) {
      return 'local';
    }
    for (let i = 0; i < PlaybackStore.spans.length; i++) {
      const s: PlaybackSpan = PlaybackStore.spans[i];
      if (a < s.end && b > s.start) {
        return s.kind;
      }
    }
    return '';
  }

  static isLocalAt(startMs: number, durMs: number): boolean {
    return PlaybackStore.kindAt(startMs, durMs) === 'local';
  }

  /** 转写段落是否落在手机外放区间内。 */
  static isPlaybackAt(startMs: number, durMs: number): boolean {
    return PlaybackStore.kindAt(startMs, durMs) !== '';
  }

  /** 手机外放是否占了这段的大半（> 一半时长）；环境音跳过只对不属于外放主的片段生效。 */
  static mostlyPlaybackAt(startMs: number, durMs: number): boolean {
    if (durMs <= 0) {
      return false;
    }
    if (PlaybackStore.ctx && PlaybackStore.loadedDay !== dayKey(startMs)) {
      PlaybackStore.load(PlaybackStore.ctx, dayKey(startMs));
    }
    const a: number = startMs;
    const b: number = startMs + durMs;
    let overlap: number = 0;
    if (PlaybackStore.localStart > 0) {
      const ls: number = PlaybackStore.localStart - PAD_MS;
      const le: number = Date.now() + PAD_MS;
      const o: number = Math.min(b, le) - Math.max(a, ls);
      if (o > 0) {
        overlap += o;
      }
    }
    for (let i = 0; i < PlaybackStore.spans.length; i++) {
      const s: PlaybackSpan = PlaybackStore.spans[i];
      const o: number = Math.min(b, s.end) - Math.max(a, s.start);
      if (o > 0) {
        overlap += o;
      }
    }
    return overlap * 2 > durMs;
  }

  private static path(ctx: common.Context, day: string): string {
    return `${ctx.filesDir}/playback/${day}.jsonl`;
  }

  static load(ctx: common.Context, day: string): void {
    PlaybackStore.ctx = ctx as common.UIAbilityContext;
    PlaybackStore.loadedDay = day;
    PlaybackStore.spans = [];
    const p: string = PlaybackStore.path(ctx, day);
    if (!fileIo.accessSync(p)) {
      return;
    }
    try {
      const f: fileIo.File = fileIo.openSync(p, fileIo.OpenMode.READ_ONLY);
      const st = fileIo.statSync(p);
      const buf: ArrayBuffer = new ArrayBuffer(st.size);
      fileIo.readSync(f.fd, buf);
      fileIo.closeSync(f);
      const text: string = util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
      const lines: string[] = text.split('\n');
      for (let i = 0; i < lines.length; i++) {
        const s: string = lines[i].trim();
        if (s === '') {
          continue;
        }
        try {
          const o: PlaybackSpan = JSON.parse(s) as PlaybackSpan;
          if (o.end > o.start) {
            PlaybackStore.spans.push(o);
          }
        } catch (e) {
          // 单行坏了不影响其它跨度
        }
      }
      log('playback_loaded', `${day}:${PlaybackStore.spans.length}`);
    } catch (e) {
      log('playback_load_error', `${e}`);
    }
  }

  private static persist(): void {
    if (!PlaybackStore.ctx || PlaybackStore.spans.length === 0) {
      return;
    }
    const day: string = PlaybackStore.loadedDay;
    const dir: string = `${PlaybackStore.ctx.filesDir}/playback`;
    try {
      if (!fileIo.accessSync(dir)) {
        fileIo.mkdirSync(dir, true);
      }
      const f: fileIo.File = fileIo.openSync(PlaybackStore.path(PlaybackStore.ctx, day),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      let out: string = '';
      for (let i = 0; i < PlaybackStore.spans.length; i++) {
        out += `${JSON.stringify(PlaybackStore.spans[i])}\n`;
      }
      fileIo.writeSync(f.fd, out);
      fileIo.closeSync(f);
    } catch (e) {
      log('playback_save_error', `${e}`);
    }
  }
}
