/**
 * 整夜的响度包络：每 5 秒一个点（at/peak/bg），落在会话目录 `env.jsonl`。
 *
 * 为什么要单独存：夜间报告原来只有事件列表，看得出"有几次鼾声"，看不出
 * "这一夜哪里最吵、哪段最安静、那个巨响落在几点"。原版靠 NightEnvelope
 * 把整夜画成一张声音地图；我们这边检测线程本来每 2 秒就在算 dB，只是算完就扔。
 *
 * 存储用 jsonl 追加：一夜 8 小时 5760 行、约 170KB。逐行追加的好处是进程被杀
 * 也只丢最后不到一分钟，不用整份重写；读取时坏行跳过，不影响前面的点。
 */
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

/** 一步 5 秒，与原版 NightEnvelope.stepMillis 一致。 */
export const ENV_STEP_MS: number = 5000;

export interface EnvPoint {
  at: number;
  /** 这一步里的峰值 dBFS（16k 单声道 PCM，满幅 0dB）。 */
  peak: number;
  /** 当时 10 分钟中位数背景，用来区分"本来就吵"和"这一声特别响"。 */
  bg: number;
}

export class NightEnv {
  static path(ctx: common.Context, id: string): string {
    return `${ctx.filesDir}/sleep/${id}/env.jsonl`;
  }

  /** 开始一夜：清掉同名旧文件（同一个 id 不会重录，但重试时可能残留半份）。 */
  static reset(ctx: common.Context, id: string): void {
    try {
      const p: string = NightEnv.path(ctx, id);
      const f: fileIo.File = fileIo.openSync(p,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.closeSync(f);
    } catch (e) {
      log('night_env_reset_error', `${e}`);
    }
  }

  /** 批量追加：页面侧攒够几条写一次，减少一晚上千次开关文件。 */
  static append(ctx: common.Context, id: string, pts: EnvPoint[]): number {
    if (pts.length === 0) {
      return 0;
    }
    let text: string = '';
    for (let i = 0; i < pts.length; i++) {
      text += `${pts[i].at},${pts[i].peak},${pts[i].bg}\n`;
    }
    try {
      const f: fileIo.File = fileIo.openSync(NightEnv.path(ctx, id),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.WRITE_ONLY | fileIo.OpenMode.APPEND);
      fileIo.writeSync(f.fd, text);
      fileIo.closeSync(f);
      return pts.length;
    } catch (e) {
      log('night_env_append_error', `${e}`);
      return 0;
    }
  }

  /** 读回整夜；坏行（进程被杀写了半行）直接跳过，不连累已写好的点。 */
  static load(ctx: common.Context, id: string): EnvPoint[] {
    const out: EnvPoint[] = [];
    let text: string = '';
    try {
      const p: string = NightEnv.path(ctx, id);
      if (!fileIo.accessSync(p)) {
        return out;
      }
      const st = fileIo.statSync(p);
      if (st.size <= 0) {
        return out;
      }
      const buf: ArrayBuffer = new ArrayBuffer(st.size);
      const f: fileIo.File = fileIo.openSync(p, fileIo.OpenMode.READ_ONLY);
      fileIo.readSync(f.fd, buf);
      fileIo.closeSync(f);
      text = util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
    } catch (e) {
      log('night_env_load_error', `${e}`);
      return out;
    }
    const lines: string[] = text.split('\n');
    for (let i = 0; i < lines.length; i++) {
      const line: string = lines[i].trim();
      if (line === '') {
        continue;
      }
      const parts: string[] = line.split(',');
      if (parts.length !== 3) {
        continue;
      }
      const at: number = Number.parseInt(parts[0], 10);
      const peak: number = Number.parseInt(parts[1], 10);
      const bg: number = Number.parseInt(parts[2], 10);
      if (Number.isNaN(at) || Number.isNaN(peak) || Number.isNaN(bg) || at <= 0) {
        continue;
      }
      out.push({ at: at, peak: peak, bg: bg });
    }
    out.sort((a: EnvPoint, b: EnvPoint): number => a.at - b.at);
    return out;
  }

  /** 按 5 秒槽归并：同槽取最大峰值（先后两条落在同一槽时不重复堆柱）。 */
  static normalize(pts: EnvPoint[]): EnvPoint[] {
    const out: EnvPoint[] = [];
    const slot: Record<number, EnvPoint> = {};
    const order: number[] = [];
    for (let i = 0; i < pts.length; i++) {
      const k: number = Math.floor(pts[i].at / ENV_STEP_MS) * ENV_STEP_MS;
      const prev: EnvPoint | undefined = slot[k];
      if (prev === undefined) {
        slot[k] = { at: k, peak: pts[i].peak, bg: pts[i].bg };
        order.push(k);
      } else {
        if (pts[i].peak > prev.peak) {
          prev.peak = pts[i].peak;
        }
        // 背景跟着后一条走：它是"当时的背景"，越靠后越接近整夜稳定值。
        prev.bg = pts[i].bg;
      }
    }
    order.sort((a: number, b: number): number => a - b);
    for (let i = 0; i < order.length; i++) {
      out.push(slot[order[i]]);
    }
    return out;
  }

  /**
   * 值域：地板取背景中位数再降 2dB，天花板取峰值最大值；
   * 中文噪声里峰值常在 -20dB 上下，地板 -70dB 左右，够拉开对比又不至于一条平线。
   */
  static range(pts: EnvPoint[]): number[] {
    let floor: number = -70;
    let ceil: number = -20;
    if (pts.length > 0) {
      const bg: number[] = [];
      let peakMax: number = -120;
      for (let i = 0; i < pts.length; i++) {
        bg.push(pts[i].bg);
        peakMax = Math.max(peakMax, pts[i].peak);
      }
      bg.sort((a: number, b: number): number => a - b);
      floor = Math.max(-90, bg[Math.floor(bg.length / 2)]) - 2;
      ceil = Math.max(peakMax, floor + 20);
    }
    return [floor, ceil];
  }

  /** 有录音片段、能点开听的事件（地图上点它才有反应）。 */
  static span(pts: EnvPoint[]): number[] {
    if (pts.length === 0) {
      return [0, 0];
    }
    const first: number = pts[0].at;
    const last: number = pts[pts.length - 1].at + ENV_STEP_MS;
    return [first, last];
  }
}
