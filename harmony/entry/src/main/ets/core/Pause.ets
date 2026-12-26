/**
 * 手动暂停（卡片「暂停」按钮 / 首页暂停）——对齐原版 CaptureService 的 manualPausedUntil。
 *
 * 口径（照原版，不自创）：
 * 1. 暂停 = 停采集、停转写；只记一个到点时刻，到点自动恢复（原版 pauseUntil + alarm）。默认 30 分钟
 *    （原版 quickPrefs.lastPauseMinutes 默认值），允许 1 分钟–7 天（原版 coerceIn(1, 10080)）。
 * 2. 手动暂停与停录时段取**较晚**的那个结束时刻（原版 capturePausePlan：`maxOf(manualUntil, quietUntil)`），
 *    停录时段更长时卡面副标题才写「睡眠中」，否则写「已暂停」。
 * 3. 用户亲手点「开始录音」= 立刻撤销手动暂停（同原版 RESUME 清 manualPausedUntil），
 *    否则刚点开就被 2 秒一轮的暂停判定按回去。
 * 4. 暂停前本来在录音，到点才恢复录音；暂停前没在录（原版 Stopped）到点也不强拉起来。
 */
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';
const FILE_NAME: string = 'pause.json';
/** 原版 coerceIn(1, 10080) 分钟 = 7 天 */
const MIN_MINUTES: number = 1;
const MAX_MINUTES: number = 10080;

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

interface PauseFile {
  manualUntil: number;
  minutes: number;
  /** 暂停那一刻是否正在录音：到点只恢复本来在录的 */
  wasRecording: boolean;
  at: number;
}

/** 当前该停到什么时候、以及是哪个原因停的（停录时段更长时带名字）。 */
export interface PausePlan {
  until: number;
  quietName: string;
}

export class Pause {
  private static untilMs: number = 0;
  private static minutesVal: number = 0;
  private static wasRec: boolean = false;
  private static path: string = '';

  static load(ctx: common.Context): void {
    Pause.path = `${ctx.filesDir}/${FILE_NAME}`;
    Pause.untilMs = 0;
    Pause.minutesVal = 0;
    Pause.wasRec = false;
    if (!fileIo.accessSync(Pause.path)) {
      return;
    }
    try {
      const txt: string = fileIo.readTextSync(Pause.path);
      if (txt.trim() === '') {
        return;
      }
      const f: PauseFile = JSON.parse(txt) as PauseFile;
      Pause.untilMs = typeof f.manualUntil === 'number' ? f.manualUntil : 0;
      Pause.minutesVal = typeof f.minutes === 'number' ? f.minutes : 0;
      Pause.wasRec = f.wasRecording === true;
      log('pause_loaded', `${Pause.untilMs}:${Pause.wasRec ? 1 : 0}`);
    } catch (e) {
      log('pause_load_error', `${e}`);
    }
    // 已经过期的暂停在启动时不保留：否则每次冷启动都要等一轮 tick 才清
    if (Pause.untilMs > 0 && Pause.untilMs <= Date.now()) {
      Pause.clear(ctx);
    }
  }

  /** 当前手动暂停的到点时刻（0 = 没暂停）。 */
  static until(): number {
    return Pause.untilMs;
  }

  static minutes(): number {
    return Pause.minutesVal;
  }

  static wasRecording(): boolean {
    return Pause.wasRec;
  }

  static active(now: number = Date.now()): boolean {
    return Pause.untilMs > now;
  }

  /** 手动暂停：返回到点时刻（毫秒）。 */
  static set(ctx: common.Context, minutes: number, wasRecording: boolean, now: number = Date.now()): number {
    const m: number = Math.min(MAX_MINUTES, Math.max(MIN_MINUTES, Math.round(minutes)));
    Pause.untilMs = now + m * 60000;
    Pause.minutesVal = m;
    Pause.wasRec = wasRecording;
    Pause.save(ctx);
    log('pause_set', `${m}:${Pause.untilMs}`);
    return Pause.untilMs;
  }

  static clear(ctx: common.Context): void {
    if (Pause.untilMs === 0 && Pause.minutesVal === 0 && !Pause.wasRec) {
      return;
    }
    Pause.untilMs = 0;
    Pause.minutesVal = 0;
    Pause.wasRec = false;
    Pause.save(ctx);
    log('pause_clear', 1);
  }

  /**
   * 手动暂停与停录时段取较晚者（原版 capturePausePlan）。
   * quietName 只在这段停录比手动暂停更晚时才给——原版就是这么判的，别把「睡眠」两个字
   * 挂在一个 30 分钟的手动暂停上。
   */
  static plan(now: number, manualUntil: number, quietEndsAt: number, quietName: string): PausePlan | null {
    const until: number = Math.max(manualUntil, quietEndsAt);
    if (until <= now) {
      return null;
    }
    const p: PausePlan = { until: until, quietName: quietEndsAt > manualUntil ? quietName : '' };
    return p;
  }

  private static save(ctx: common.Context): void {
    try {
      const f: PauseFile = {
        manualUntil: Pause.untilMs, minutes: Pause.minutesVal, wasRecording: Pause.wasRec, at: Date.now()
      };
      const file: fileIo.File = fileIo.openSync(Pause.path,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(file.fd, JSON.stringify(f));
      fileIo.closeSync(file);
    } catch (e) {
      log('pause_save_error', `${e}`);
    }
  }
}
