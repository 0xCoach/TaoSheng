/**
 * 录音管理状态卡里的实时声波（对齐原版 verify/Components.kt 的 BreathingWave）。
 *
 * 只在真正检测到人声（speaking=true）时滚动，说完再滚约 2 秒让柱子退出画面，然后静止；
 * 颜色跟随状态：录音=主题色，聆听=主题色 75%，暂停/未开启=次要文字色 50%。
 * 与首页 HomeWave 分开：首页是橙底白柱，本卡是白底主题色柱；且本卡不跟随整段录音常转，
 * 只跟随 VAD 说话状态，省电也避免设置页停留时持续重绘。
 */
import { power } from '@kit.BasicServicesKit';
import { ThemeManager } from './AppTheme';

const WAVE_BARS: number = 44;
const WAVE_PUSH_MS: number = 60;
const WAVE_TICK_MS: number = 33;
const WAVE_POWER_CHECK_MS: number = 400;

function loudness(level: number): number {
  if (!(level > 0)) {
    return 0;
  }
  const dbNorm: number = (20 * Math.log10(level) + 60) / 60;
  const clamped: number = Math.max(0, Math.min(1, dbNorm));
  return Math.pow(clamped, 1.4);
}

/** '#RRGGBB' -> 'rgba(r,g,b,a)'。 */
function rgba(hex: string, alpha: number): string {
  const h: string = hex.startsWith('#') ? hex.substring(1) : hex;
  let r: number = 0;
  let g: number = 0;
  let b: number = 0;
  if (h.length >= 6) {
    const off: number = h.length === 8 ? 2 : 0;
    r = parseInt(h.substring(off, off + 2), 16);
    g = parseInt(h.substring(off + 2, off + 4), 16);
    b = parseInt(h.substring(off + 4, off + 6), 16);
  }
  const a: number = Math.max(0, Math.min(1, alpha));
  return `rgba(${r},${g},${b},${a.toFixed(3)})`;
}

@Component
export struct CaptureWave {
  /** 页面可见且在设置页签内；不可见时停止定时器。 */
  @Prop @Watch('onVisible') visible: boolean = true;
  /** 状态是「正在聆听」或「正在录音」。 */
  @Prop @Watch('onColorState') active: boolean = false;
  /** VAD 确认当前有人声（真正在录这段话）。 */
  @Prop @Watch('onSpeaking') speaking: boolean = false;
  @Prop waveHeight: number = 64;
  @StorageProp('homeMicLevel') level: number = 0;
  @StorageProp('appForeground') @Watch('onFg') appFg: boolean = true;
  @StorageProp('appThemeDark') @Watch('onColorState') isDark: boolean = false;

  private ctx: CanvasRenderingContext2D = new CanvasRenderingContext2D(new RenderingContextSettings(true));
  private history: number[] = [];
  private head: number = 0;
  private timer: number = -1;
  private lastPush: number = 0;
  private tailUntil: number = 0;
  private canvasW: number = 0;
  private canvasH: number = 64;
  private lastPowerCheck: number = 0;
  private screenOn: boolean = true;

  aboutToAppear(): void {
    for (let i = 0; i < WAVE_BARS; i++) {
      this.history.push(0);
    }
    if (this.visible && this.speaking && this.appFg) {
      this.ensureTimer();
    }
  }

  aboutToDisappear(): void {
    this.stopTimer();
  }

  onVisible(): void {
    if (this.visible) {
      if (this.speaking) {
        this.lastPush = 0;
        this.tailUntil = 0;
        this.ensureTimer();
      } else {
        this.draw(0);
      }
    } else {
      this.stopTimer();
    }
  }

  onFg(): void {
    if (!this.appFg) {
      this.stopTimer();
    } else if (this.visible && this.speaking) {
      this.lastPush = 0;
      this.tailUntil = 0;
      this.ensureTimer();
    } else if (this.visible) {
      this.draw(0);
    }
  }

  onSpeaking(): void {
    if (this.speaking) {
      this.tailUntil = 0;
      this.lastPush = 0;
      if (this.visible && this.appFg) {
        this.ensureTimer();
      }
    } else if (this.timer === -1) {
      // 不在滚动：直接重画当前静态柱子（颜色随状态过渡）。
      this.draw(0);
    }
  }

  onColorState(): void {
    if (this.timer === -1) {
      this.draw(0);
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
      this.stopTimer();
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
      this.lastPush = 0;
      this.tailUntil = 0;
      return;
    }
    if (!this.speaking) {
      if (this.tailUntil === 0) {
        this.tailUntil = now + 2000;
      }
      if (now >= this.tailUntil) {
        this.stopTimer();
        this.draw(0);
        return;
      }
    } else {
      this.tailUntil = 0;
    }
    if (this.lastPush === 0) {
      this.lastPush = now - WAVE_PUSH_MS;
    }
    if (now - this.lastPush >= WAVE_PUSH_MS) {
      const target: number = this.speaking ? loudness(this.level) : 0;
      this.history[this.head] = target;
      this.head = (this.head + 1) % WAVE_BARS;
      this.lastPush = now;
    }
    const shift: number = Math.max(0, Math.min(1, (now - this.lastPush) / WAVE_PUSH_MS));
    this.draw(shift);
  }

  private barColor(): string {
    if (this.speaking) {
      return rgba(ThemeManager.hex('primary'), 1);
    }
    if (this.active) {
      return rgba(ThemeManager.hex('primary'), 0.75);
    }
    return rgba(ThemeManager.hex('faint'), 0.5);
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
    const hex: string = this.speaking ? ThemeManager.hex('primary') :
      (this.active ? ThemeManager.hex('primary') : ThemeManager.hex('faint'));
    const baseAlpha: number = this.speaking ? 1 : (this.active ? 0.75 : 0.5);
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
      c.fillStyle = rgba(hex, baseAlpha * (0.35 + 0.65 * edgeFade));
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
      .height(this.waveHeight)
      .hitTestBehavior(HitTestMode.None)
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