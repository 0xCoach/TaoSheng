/**
 * 全 App 唯一的原声播放器（对齐原版 LinePlayer 的定位）。
 *
 * 为什么集中：会话回放、逐行试听、记忆页原话、夜间片段原来各自 new AVPlayer，
 * 倍速与"被抢占就暂停"只能一处一处补，补不全就会出现"这个页面能变速、那个页面不能"。
 *
 * 三条硬规矩：
 * 1. 倍速只改快慢不改音调 —— 鸿蒙 setSpeed 本身就是不变调；
 *    但 PlaybackSpeed 是**枚举值 0..9 不是倍数**（0.75X=0、1.00X=1、1.25X=2、1.50X=6、2.00X=4），
 *    直接拿 1.5 去 setSpeed 会落到别的档，必须走 toEnum 映射。
 * 2. 被别的声音抢占就暂停：来电、别的 App 抢焦点、拔耳机，一律不硬顶。
 * 3. 任何时刻只有一个实例在响；新播放先收掉旧的。
 */
import { media } from '@kit.MediaKit';
import { audio } from '@kit.AudioKit';
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { PlaybackStore } from './PlaybackStore';
import { AppFlags, Settings } from './Settings';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

export interface PlayRequest {
  /** 要播的 wav 绝对路径 */
  path: string;
  /** 从第几秒开始（逐行试听片段用） */
  startSec?: number;
  /** 这一次播放的倍速（不传沿用全局设置；事件详情内嵌播放器用自己的 1×/1.5×/2×） */
  speed?: number;
  /** 自然播完（不是被打断）时回调，页面据此复位按钮 */
  onEnded?: () => void;
  /** 给界面的一句提示，例如"其他应用在放声音，已暂停" */
  onNotice?: (text: string) => void;
}

/** 用户能看到的倍速档位（语义值，不是枚举值）。 */
export const SPEED_STEPS: number[] = [0.75, 1.0, 1.25, 1.5, 2.0];

export class Player {
  /** 当前倍速（语义值），全 App 共用并跨启动记住。 */
  static speed: number = 1.0;
  /** 这一个播放器实例实际使用的倍速；页面可临时覆盖（不落设置）。 */
  static activeSpeed: number = 1.0;
  static playing: boolean = false;
  /** 正在播的文件路径，页面用来判断"这一条是不是正在响" */
  static path: string = '';

  private static player: media.AVPlayer | undefined = undefined;
  private static file: fileIo.File | undefined = undefined;
  private static ended: (() => void) | undefined = undefined;
  private static notice: ((text: string) => void) | undefined = undefined;
  /** 每次起播 +1，旧播放器的迟到回调据此丢弃 */
  private static token: number = 0;
  private static installed: boolean = false;
  private static pausedBySystem: boolean = false;
  private static ctx: common.Context | undefined = undefined;
  /** 已到 prepared 可以 seek；新起播/释放时归零。 */
  private static prepared: boolean = false;

  /** 语义倍速 → 鸿蒙枚举。枚举是编号不是倍数，这里必须显式映射。 */
  static toEnum(sem: number): media.PlaybackSpeed {
    if (sem <= 0.55) {
      return media.PlaybackSpeed.SPEED_FORWARD_0_50_X;
    }
    if (sem <= 0.8) {
      return media.PlaybackSpeed.SPEED_FORWARD_0_75_X;
    }
    if (sem <= 1.1) {
      return media.PlaybackSpeed.SPEED_FORWARD_1_00_X;
    }
    if (sem <= 1.3) {
      return media.PlaybackSpeed.SPEED_FORWARD_1_25_X;
    }
    if (sem <= 1.6) {
      return media.PlaybackSpeed.SPEED_FORWARD_1_50_X;
    }
    return media.PlaybackSpeed.SPEED_FORWARD_2_00_X;
  }

  /** 下一档（循环）。页面上的"倍速"按钮直接用它。 */
  static nextSpeed(current: number): number {
    for (let i = 0; i < SPEED_STEPS.length; i++) {
      if (Math.abs(SPEED_STEPS[i] - current) < 0.01) {
        return SPEED_STEPS[(i + 1) % SPEED_STEPS.length];
      }
    }
    return 1.0;
  }

  static label(sem: number): string {
    return sem === 1 ? '1×' : `${sem}×`;
  }

  /** 只注册一次：输出设备被拔掉时收声。传 ctx 时同时接上"记住倍速"。 */
  static install(ctx?: common.Context): void {
    if (ctx !== undefined) {
      Player.ctx = ctx;
      Player.speed = AppFlags.playerSpeed;
    }
    if (Player.installed) {
      return;
    }
    Player.installed = true;
    try {
      const am: audio.AudioManager = audio.getAudioManager();
      am.on('deviceChange', (action: audio.DeviceChangeAction) => {
        if (action.type === audio.DeviceChangeType.DISCONNECT && Player.playing) {
          Player.pause('耳机断开，已暂停');
        }
      });
      log('player_install', 'ok');
    } catch (e) {
      log('player_install_error', `${e}`);
    }
  }

  /** 传 persist=false 只改本次播放速度（事件详情内嵌播放器），不覆盖全局设置里的倍速。 */
  static setSpeed(sem: number, persist: boolean = true): void {
    Player.speed = sem;
    Player.activeSpeed = sem;
    Player.applyActiveSpeed();
    log('player_speed', sem);
    const c: common.Context | undefined = Player.ctx;
    if (persist && c !== undefined) {
      // 记住这次选的档位：下次打开会话/试听还是这个速度。
      Settings.savePlayerSpeed(c, sem);
    }
  }

  /** 只改当前这次播放的速度，不动全局设置里的倍速。 */
  static setActiveSpeed(sem: number): void {
    Player.activeSpeed = sem;
    Player.applyActiveSpeed();
    log('player_active_speed', sem);
  }

  private static applyActiveSpeed(): void {
    const p: media.AVPlayer | undefined = Player.player;
    if (p !== undefined && Player.prepared) {
      try {
        p.setSpeed(Player.toEnum(Player.activeSpeed));
        log('player_speed_applied', `${Player.activeSpeed}->${Player.toEnum(Player.activeSpeed)}`);
      } catch (e) {
        log('player_speed_error', `${e}`);
      }
    }
  }

  /** 当前播放器是否已经 prepared 且正持有这个文件：是则可以直接 seek 复用，避免重建 AVPlayer 卡顿。 */
  static canReuse(path: string): boolean {
    return Player.player !== undefined && Player.prepared && Player.path === path;
  }

  /** 当前播放位置（毫秒，相对文件开头）；未准备好时返回 0。 */
  static currentMs(): number {
    const p: media.AVPlayer | undefined = Player.player;
    if (p === undefined || !Player.prepared) {
      return 0;
    }
    try {
      const t: number = p.currentTime;
      return t > 0 ? t : 0;
    } catch (e) {
      return 0;
    }
  }

  /** 在已准备好的同一播放器上跳转（毫秒），不中断播放状态。 */
  static seekTo(ms: number): void {
    const p: media.AVPlayer | undefined = Player.player;
    if (p === undefined || !Player.prepared) {
      return;
    }
    try {
      p.seek(ms > 0 ? ms : 0, media.SeekMode.SEEK_CLOSEST);
      log('player_seek_to', `${Math.round(ms)}`);
    } catch (e) {
      log('player_seek_error', `${e}`);
    }
  }

  /** 更新当前播放器的回调（同文件复用播放器时，原话详情要接管 onEnded）。 */
  static setCallbacks(onEnded?: () => void, onNotice?: (text: string) => void): void {
    Player.ended = onEnded;
    Player.notice = onNotice;
  }

  /** 用户主动暂停：不算系统/外来打断，不触发 onNotice。 */
  static pauseUser(): void {
    const p: media.AVPlayer | undefined = Player.player;
    if (p === undefined || !Player.playing) {
      return;
    }
    try {
      p.pause();
    } catch (e) {
      log('player_pause_error', `${e}`);
    }
    Player.playing = false;
    Player.pausedBySystem = false;
    log('player_pause_user', 1);
  }

  static async play(req: PlayRequest): Promise<boolean> {
    Player.install();
    const token: number = ++Player.token;
    Player.activeSpeed = req.speed !== undefined ? req.speed : Player.speed;
    Player.prepared = false;
    await Player.release();
    if (Player.token !== token) {
      return false;
    }
    let f: fileIo.File | undefined = undefined;
    try {
      f = fileIo.openSync(req.path, fileIo.OpenMode.READ_ONLY);
      const size: number = fileIo.statSync(req.path).size;
      const p: media.AVPlayer = await media.createAVPlayer();
      if (Player.token !== token) {
        fileIo.closeSync(f);
        await p.release();
        return false;
      }
      Player.player = p;
      Player.file = f;
      Player.ended = req.onEnded;
      Player.notice = req.onNotice;
      Player.path = req.path;
      PlaybackStore.guard(p);
      p.on('stateChange', (state: media.AVPlayerState) => {
        if (Player.token !== token) {
          return;
        }
        if (state === 'initialized') {
          p.prepare();
        } else if (state === 'prepared') {
          Player.prepared = true;
          try {
            p.setSpeed(Player.toEnum(Player.activeSpeed));
          } catch (e) {
            log('player_speed_error', `${e}`);
          }
          const at: number = req.startSec !== undefined && req.startSec > 0 ? req.startSec : 0;
          if (at > 0) {
            try {
              p.seek(at * 1000, media.SeekMode.SEEK_PREV_SYNC);
            } catch (e) {
              log('player_seek_error', `${e}`);
            }
          }
          p.play();
          Player.playing = true;
          Player.pausedBySystem = false;
          log('player_start', `${Player.speed}`);
        } else if (state === 'completed') {
          Player.finish(true);
        } else if (state === 'paused') {
          // 以播放器真实状态为准：来电、别的 App 抢声音、拔耳机，系统可能直接把它按成 paused
          // 而不发 audioInterrupt（实测华为音乐切前台就是这种）。状态不跟上，界面就会一直
          // 写着"播放中…"却已经没声了。
          if (Player.playing) {
            Player.playing = false;
            Player.pausedBySystem = true;
            log('player_paused_external', 1);
            const n: ((text: string) => void) | undefined = Player.notice;
            if (n !== undefined) {
              n('播放已暂停');
            }
          }
        } else if (state === 'stopped') {
          if (Player.playing) {
            Player.finish(false);
          }
        }
      });
      p.on('error', (err: BusinessError) => {
        log('player_error', `${err.code}:${err.message}`);
        const n: ((text: string) => void) | undefined = Player.notice;
        if (n !== undefined) {
          n('这段原声打不开，文字还在');
        }
        Player.finish(false);
      });
      // 来电 / 别的 App 抢声音 / 系统要静音：一律让路，不硬顶。
      p.on('audioInterrupt', (info: audio.InterruptEvent) => {
        if (Player.token !== token) {
          return;
        }
        log('player_interrupt', `${info.eventType}:${info.hintType}`);
        if (info.hintType === audio.InterruptHint.INTERRUPT_HINT_PAUSE ||
          info.hintType === audio.InterruptHint.INTERRUPT_HINT_MUTE) {
          Player.pause('其他应用在放声音，已暂停');
        } else if (info.hintType === audio.InterruptHint.INTERRUPT_HINT_STOP) {
          Player.finish(false);
        } else if (info.hintType === audio.InterruptHint.INTERRUPT_HINT_RESUME && Player.pausedBySystem) {
          Player.resume();
        }
      });
      p.fdSrc = { fd: f.fd, offset: 0, length: size };
      return true;
    } catch (e) {
      const err = e as BusinessError;
      log('player_open_error', `${err.code}:${err.message}`);
      if (f !== undefined) {
        try {
          fileIo.closeSync(f);
        } catch (closeErr) {
          // 已经关了
        }
      }
      Player.finish(false);
      return false;
    }
  }

  /** 暂停但保留位置，等 resume。 */
  static pause(reason: string): void {
    const p: media.AVPlayer | undefined = Player.player;
    if (p === undefined || !Player.playing) {
      return;
    }
    try {
      p.pause();
    } catch (e) {
      log('player_pause_error', `${e}`);
    }
    Player.playing = false;
    Player.pausedBySystem = true;
    log('player_pause', reason);
    const n: ((text: string) => void) | undefined = Player.notice;
    if (n !== undefined) {
      n(reason);
    }
  }

  static resume(): void {
    const p: media.AVPlayer | undefined = Player.player;
    if (p === undefined || Player.playing) {
      return;
    }
    try {
      if (Player.prepared) {
        p.setSpeed(Player.toEnum(Player.activeSpeed));
      }
      p.play();
      Player.playing = true;
      Player.pausedBySystem = false;
      log('player_resume', 1);
    } catch (e) {
      log('player_resume_error', `${e}`);
    }
  }

  static async stop(): Promise<void> {
    Player.token++;
    Player.ended = undefined;
    Player.notice = undefined;
    await Player.release();
  }

  private static async release(): Promise<void> {
    const p: media.AVPlayer | undefined = Player.player;
    Player.player = undefined;
    Player.prepared = false;
    Player.playing = false;
    Player.path = '';
    Player.pausedBySystem = false;
    if (p !== undefined) {
      try {
        await p.release();
      } catch (e) {
        log('player_release_error', `${e}`);
      }
    }
    const f: fileIo.File | undefined = Player.file;
    Player.file = undefined;
    if (f !== undefined) {
      try {
        fileIo.closeSync(f);
      } catch (e) {
        // 已关闭
      }
    }
  }

  /** 播放随包 rawfile（回环自测用的样例）。rawfile 不是路径，先落到 cache 再走同一条播放链，
   * 这样"全 App 只有一个播放器"不被自测链路破坏。 */
  static async playRawFile(ctx: common.Context, name: string, onEnded?: () => void): Promise<boolean> {
    const dst: string = `${ctx.cacheDir}/player-raw-${name}`;
    try {
      const raw = await ctx.resourceManager.getRawFd(name);
      const buf: ArrayBuffer = new ArrayBuffer(raw.length);
      fileIo.readSync(raw.fd, buf, { offset: raw.offset, length: raw.length });
      await ctx.resourceManager.closeRawFd(name);
      const df: fileIo.File = fileIo.openSync(dst,
        fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(df.fd, buf);
      fileIo.closeSync(df);
      log('player_raw_ready', `${name}:${raw.length}`);
      return await Player.play({ path: dst, onEnded: onEnded });
    } catch (e) {
      const err = e as BusinessError;
      log('player_raw_error', `${err.code}:${err.message}`);
      return false;
    }
  }

  /** 收尾并回调。natural=true 表示是自然播完，不是被打断。 */
  private static finish(natural: boolean): void {
    log('player_end', natural ? 1 : 0);
    const cb: (() => void) | undefined = natural ? Player.ended : undefined;
    Player.ended = undefined;
    Player.notice = undefined;
    Player.token++;
    Player.release().then(() => {
      if (cb !== undefined) {
        cb();
      }
    });
  }
}
