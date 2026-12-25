/**
 * 首页聆听声波（对齐原版 verify/Components.kt 的 BreathingWave）。
 *
 * 数据来自录音回调实时 RMS（AppStorage homeMicLevel），不是定时假动画；
 * 停止/暂停/页面不可见时目标电平为 0，柱高落到最小圆点。
 * #232 性能：改用单个 Canvas 逐帧绘制（对齐原版 Canvas 实现），
 * 不再每 60ms 用 ForEach 重建 44 个节点，避免说话时整页掉帧。
 */

import { power } from '@kit.BasicServicesKit';

const WAVE_BARS: number = 44;
const WAVE_PUSH_MS: number = 60;
const WAVE_TICK_MS: number = 33;
const WAVE_POWER_CHECK_MS: number = 400;

// #253 内存泄漏根因修复：熄屏/退后台时 ArkUI 不消费 Canvas 绘制命令，
// 但 33ms 定时器仍在每帧写入 44 根柱子 → Canvas task 队列无限累积（实测 100000 条约 1.5MB / 5.5s，
// 一夜可涨到 1.5GB+ 触发系统 ResourceLeak:Pss Kill）。熄屏或后台时必须停止绘制。

function waveLoudness(level: number): number {
  if (!(level > 0)) {
    return 0;
  }
  // -60dB 以下视为安静，0dB 满格；1.4 次幂压低正常说话的柱高，和原版 loudness() 一致。
  const dbNorm: number = (20 * Math.log10(level) + 60) / 60;
  const clamped: number = Math.max(0, Math.min(1, dbNorm));
  return Math.pow(clamped, 1.4);
}

@Component
export struct HomeWave {
  /** VAD 人声段内的瞬时 RMS。 */
  @StorageProp('homeMicLevel') level: number = 0;
  /** ASR worker 的 VAD 是否确认当前为人声段。 */
  @StorageProp('homeVadActive') vadActive: boolean = false;
  /** 日常采集是否在跑；暂停/停止/夜间独立监测时为 false。 */
  @StorageProp('recordRunning') @Watch('onRecState') recording: boolean = false;
  /** 今天页签是否可见；切走后停止定时刷新，录音本身不受影响。 */
  @Prop @Watch('onVisible') visible: boolean = true;
  /** #253：Ability 是否在前台；后台时 Canvas 命令同样不被消费，必须停画。 */
  @StorageProp('appForeground') appFg: boolean = true;

  private ctx: CanvasRenderingContext2D = new CanvasRenderingContext2D(new RenderingContextSettings(true));
  private history: number[] = [];
  private head: number = 0;
  private timer: number = -1;
  private lastPush: number = 0;
  private tailUntil: number = 0;
  private canvasW: number = 0;
  private canvasH: number = 22;
  private lastPowerCheck: number = 0;
  private screenOn: boolean = true;

  aboutToAppear(): void {
    for (let i = 0; i < WAVE_BARS; i++) {
      this.history.push(0);
    }
    this.ensureTimer();
  }

  aboutToDisappear(): void {
    this.stopTimer();
  }

  onVisible(): void {
    if (this.visible) {
      this.lastPush = 0;
      this.ensureTimer();
    } else {
      this.stopTimer();
    }
  }

  onRecState(): void {
    if (this.recording) {
      this.tailUntil = 0;
      this.lastPush = 0;
      if (this.visible) {
        this.ensureTimer();
      }
    }
  }

  private ensureTimer(): void {
    if (this.timer !== -1) {
      return;
    }
    this.timer = setInterval(() => {
      this.tick();
    }, WAVE_TICK_MS);
  }

  private stopTimer(): void {
    if (this.timer !== -1) {
      clearInterval(this.timer);
      this.timer = -1;
    }
  }

  private tick(): void {
    if (!this.visible) {
      return;
    }
    const now: number = Date.now();
    if (now - this.lastPowerCheck >= WAVE_POWER_CHECK_MS) {
      this.lastPowerCheck = now;
      try {
        this.screenOn = power.isActive();
      } catch (e) {
        this.screenOn = true;
      }
    }
    if (!this.screenOn || !this.appFg) {
      // 熄屏/后台：不向 Canvas 写命令（否则任务队列只进不出，native heap 持续上涨）。
      this.lastPush = 0;
      this.tailUntil = 0;
      return;
    }
    if (!this.recording) {
      // 停止后继续滚约 2 秒让柱子退出画面，然后静止、不再刷新（对齐原版）。
      if (this.tailUntil === 0) {
        this.tailUntil = now + 2000;
      }
      if (now >= this.tailUntil) {
        this.stopTimer();
        return;
      }
    } else {
      this.tailUntil = 0;
    }
    if (this.lastPush === 0) {
      this.lastPush = now - WAVE_PUSH_MS;
    }
    if (now - this.lastPush >= WAVE_PUSH_MS) {
      // 对齐原版：录音中就用真实电平画柱子（说话小声也看得到起伏）；VAD 只用于颜色，不再当开关。
      const target: number = this.recording ? waveLoudness(this.level) : 0;
      this.history[this.head] = target;
      this.head = (this.head + 1) % WAVE_BARS;
      this.lastPush = now;
    }
    const shift: number = Math.max(0, Math.min(1, (now - this.lastPush) / WAVE_PUSH_MS));
    this.draw(shift);
  }

  private draw(shift: number): void {
    const w: number = this.canvasW;
    const h: number = this.canvasH;
    if (!(w > 0) || !(h > 0)) {
      return;
    }
    const c: CanvasRenderingContext2D = this.ctx;
    c.clearRect(0, 0, w, h);
    const gap: number = w / (WAVE_BARS - 1);
    const barW: number = gap * 0.46;
    const r: number = barW / 2;
    for (let i = 0; i < WAVE_BARS; i++) {
      const v: number = this.history[(this.head + i) % WAVE_BARS];
      const x: number = (i - shift) * gap;
      if (x < -barW) {
        continue;
      }
      const edgeFade: number = Math.max(0.15, Math.min(1, Math.min(x, w - x) / (gap * 4)));
      const bh: number = Math.max(h * (0.06 + 0.94 * v), barW);
      const left: number = x - barW / 2;
      const top: number = (h - bh) / 2;
      c.fillStyle = `rgba(255,255,255,${(0.53 * (0.35 + 0.65 * edgeFade)).toFixed(3)})`;
      c.beginPath();
      c.moveTo(left + r, top);
      c.lineTo(left + barW - r, top);
      c.quadraticCurveTo(left + barW, top, left + barW, top + r);
      c.lineTo(left + barW, top + bh - r);
      c.quadraticCurveTo(left + barW, top + bh, left + barW - r, top + bh);
      c.lineTo(left + r, top + bh);
      c.quadraticCurveTo(left, top + bh, left, top + bh - r);
      c.lineTo(left, top + r);
      c.quadraticCurveTo(left, top, left + r, top);
      c.closePath();
      c.fill();
    }
  }

  build() {
    Canvas(this.ctx)
      .width('100%')
      .height(22)
      .hitTestBehavior(HitTestMode.Transparent)
      .onAreaChange((_old: Area, now: Area) => {
        const nw: number = Number(now.width);
        const nh: number = Number(now.height);
        if (nw > 0) {
          this.canvasW = nw;
        }
        if (nh > 0) {
          this.canvasH = nh;
        }
        this.draw(0);
      })
      .onReady(() => {
        if (this.canvasW <= 0 && this.ctx.width > 0) {
          this.canvasW = this.ctx.width;
        }
        this.draw(0);
      })
  }
}
