import { LengthMetricsUnit } from '@kit.ArkUI';

/**
 * 设置页图标：路径与配色直接取自原版 TaoSheng v0.8.12
 * `ui/settings/SettingsIcons.kt`（24×24 坐标、2 粗圆头线条）与
 * `ui/settings/SettingsHome.kt` 的 Tints 色板。
 *
 * 原版用 Compose PathParser + Canvas 描边；鸿蒙对应 ArkUI Shape/Path + viewPort 24。
 * 图标色板按原版：日间直接用 Tints；深色模式向 #2C2C2E 混 30%，不抢眼。
 */

export class SettingsGlyph {
  static readonly Mic: string = 'M12 3a3 3 0 0 0-3 3v6a3 3 0 0 0 6 0V6a3 3 0 0 0-3-3z M19 11a7 7 0 0 1-14 0 M12 18v3';
  static readonly Device: string = 'M9 3h6a3 3 0 0 1 3 3v12a3 3 0 0 1-3 3H9a3 3 0 0 1-3-3V6a3 3 0 0 1 3-3z M10 7h4';
  static readonly Lines: string = 'M4 6h16 M4 12h16 M4 18h10';
  static readonly People: string = 'M12.5 8a3.5 3.5 0 1 1-7 0a3.5 3.5 0 1 1 7 0z M2.5 20a6.5 6.5 0 0 1 13 0 M16 4.5a3.5 3.5 0 0 1 0 7 M21.5 20a6 6 0 0 0-4-5.7';
  static readonly Speaker: string = 'M4 9h3l5-4v14l-5-4H4z M16 9a4 4 0 0 1 0 6 M18.8 6.2a8 8 0 0 1 0 11.6';
  static readonly Wave: string = 'M3 12h2 M7 8v8 M11 5v14 M15 9v6 M19 7v10';
  static readonly Moon: string = 'M20 14.5A8 8 0 0 1 9.5 4a8 8 0 1 0 10.5 10.5z';
  static readonly Pin: string = 'M12 21s-7-6.2-7-11.5a7 7 0 0 1 14 0C19 14.8 12 21 12 21z M14.5 9.5a2.5 2.5 0 1 1-5 0a2.5 2.5 0 1 1 5 0z';
  static readonly Clock: string = 'M21 12a9 9 0 1 1-18 0a9 9 0 1 1 18 0z M12 7v5l3.5 2';
  static readonly Sparkle: string = 'M12 3l1.8 4.2L18 9l-4.2 1.8L12 15l-1.8-4.2L6 9l4.2-1.8z M18 15l.9 2.1L21 18l-2.1.9L18 21l-.9-2.1L15 18l2.1-.9z';
  static readonly Grid: string = 'M6 4h3a2 2 0 0 1 2 2v3a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2z M15 4h3a2 2 0 0 1 2 2v3a2 2 0 0 1-2 2h-3a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2z M6 13h3a2 2 0 0 1 2 2v3a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2v-3a2 2 0 0 1 2-2z M15 13h3a2 2 0 0 1 2 2v3a2 2 0 0 1-2 2h-3a2 2 0 0 1-2-2v-3a2 2 0 0 1 2-2z';
  static readonly Send: string = 'M21 3L10 14 M21 3l-7 18-4-7-7-4z';
  static readonly Cloud: string = 'M7 18a5 5 0 0 1-.6-9.96A6 6 0 0 1 18 9a4.5 4.5 0 0 1-.5 9z';
  static readonly Sun: string = 'M16 12a4 4 0 1 1-8 0a4 4 0 1 1 8 0z M12 2v2 M12 20v2 M4.9 4.9l1.4 1.4 M17.7 17.7l1.4 1.4 M2 12h2 M20 12h2 M4.9 19.1l1.4-1.4 M17.7 6.3l1.4-1.4';
  static readonly Up: string = 'M12 19V5 M5 12l7-7 7 7';
  static readonly Info: string = 'M21 12a9 9 0 1 1-18 0a9 9 0 1 1 18 0z M12 11v6 M12 7.5v.01';
  static readonly Tool: string = 'M14.7 6.3a4 4 0 0 0-5.4 5.4L3 18l3 3 6.3-6.3a4 4 0 0 0 5.4-5.4l-2.5 2.5-2.4-.6-.6-2.4z';
  static readonly Search: string = 'M17.5 11a6.5 6.5 0 1 1-13 0a6.5 6.5 0 1 1 13 0z M20 20l-4-4';
  static readonly Check: string = 'M6 12.5l4 4 8-9';
  static readonly Bolt: string = 'M13 3L5 13.5h6L10 21l8-10.5h-6z';
  static readonly Alert: string = 'M12 7v6 M12 17v.01';
  static readonly Book: string = 'M5 5a2 2 0 0 1 2-2h11v15H7a2 2 0 0 0-2 2z M5 20a2 2 0 0 0 2 2h11v-4 M9 7h6 M9 10.5h4';
  static readonly Chat: string = 'M6 4.5h12a3 3 0 0 1 3 3v6a3 3 0 0 1-3 3h-5.5L8 20.5v-4H6a3 3 0 0 1-3-3v-6a3 3 0 0 1 3-3z M8 10.5h8';
  static readonly Import: string = 'M12 4v10.5 M7.5 10l4.5 4.5 4.5-4.5 M5 19.5h14';
  static readonly Plus: string = 'M12 5v14 M5 12h14';
  static readonly Minus: string = 'M5 12h14';
}

/** 原版 SettingsHome.Tints：记录暖色、整理紫蓝、数据绿、通用灰。 */
export class SettingsTints {
  static readonly capture: string = '#F07B2E';
  static readonly devices: string = '#F2994A';
  static readonly transcript: string = '#E0A030';
  static readonly voiceprint: string = '#E06A50';
  static readonly playback: string = '#E5853A';
  static readonly env: string = '#D4A017';
  static readonly location: string = '#C9643A';
  static readonly screenTime: string = '#B07048';
  static readonly night: string = '#6E6AD8';
  static readonly model: string = '#7C5CC4';
  static readonly credits: string = '#E8A317';
  static readonly skills: string = '#5B5BD6';
  static readonly push: string = '#3B82C4';
  static readonly backup: string = '#34A853';
  static readonly look: string = '#8E8E93';
  static readonly update: string = '#7A8794';
  static readonly about: string = '#9A8F86';
  static readonly advanced: string = '#636366';
}

function hexPart(ch: string): number {
  const n: number = parseInt(ch, 16);
  return Number.isNaN(n) ? 0 : n;
}

function mixHex(from: string, to: string, t: number): string {
  if (from.length !== 7 || to.length !== 7) {
    return from;
  }
  let out: string = '#';
  for (let i = 1; i < 7; i += 2) {
    const a: number = hexPart(from.substring(i, i + 2));
    const b: number = hexPart(to.substring(i, i + 2));
    const v: number = Math.round(a + (b - a) * t);
    const s: string = v.toString(16);
    out += s.length < 2 ? `0${s}` : s;
  }
  return out;
}

/**
 * 原版 GlyphIcon：24×24 线条图标（不带底色）。
 * 原版用 Compose PathParser + Canvas 按 24f 坐标缩放描边；ArkUI Shape.viewPort 不会缩放
 * 已解析的 path（真机只画出左上角一个小点），所以同样走 Canvas + Path2D(d) + scale(size/24)。
 */
@Component
export struct GlyphIcon {
  @Prop @Watch('onDirty') path: string = '';
  @Prop @Watch('onDirty') color: string = '#FFFFFF';
  @Prop @Watch('onDirty') iconSize: number = 16;
  @Prop @Watch('onDirty') strokeWidth: number = 2;
  // Path2D 的 SVG 路径按 px 解析；统一用 PX 单位上下文 + vp2px，保证真机按目标尺寸铺满 Canvas。
  private ctx: CanvasRenderingContext2D = new CanvasRenderingContext2D(
    new RenderingContextSettings(true), LengthMetricsUnit.PX);
  private ready: boolean = false;

  onDirty(): void {
    this.draw();
  }

  private draw(): void {
    if (!this.ready) {
      return;
    }
    const c: CanvasRenderingContext2D = this.ctx;
    const sPx: number = this.getUIContext().vp2px(this.iconSize);
    c.clearRect(0, 0, sPx, sPx);
    if (this.path === '' || sPx <= 0) {
      return;
    }
    c.save();
    c.scale(sPx / 24, sPx / 24);
    c.strokeStyle = this.color;
    c.lineWidth = this.strokeWidth;
    c.lineCap = 'round';
    c.lineJoin = 'round';
    try {
      const p: Path2D = new Path2D(this.path);
      c.stroke(p);
    } catch (err) {
    }
    c.restore();
  }

  build() {
    Canvas(this.ctx)
      .width(this.iconSize)
      .height(this.iconSize)
      .onReady(() => {
        this.ready = true;
        this.draw();
      })
  }
}

/** 原版 SettingsIcon：28dp 彩色圆角方块 + 白色 57% 大小线条图标；深色向 #2C2C2E 混 30%。 */
@Component
export struct SettingsIcon {
  @Prop glyph: string = '';
  @Prop tint: string = '#8E8E93';
  @Prop iconSize: number = 28;
  @StorageProp('appThemeDark') isDark: boolean = false;

  private bgColor(): string {
    return this.isDark ? mixHex(this.tint, '#2C2C2E', 0.3) : this.tint;
  }

  build() {
    Stack() {
      GlyphIcon({ path: this.glyph, color: '#FFFFFF', iconSize: this.iconSize * 0.57, strokeWidth: 2 })
    }
    .width(this.iconSize)
    .height(this.iconSize)
    .backgroundColor(this.bgColor())
    .borderRadius(this.iconSize * 0.29)
    .alignContent(Alignment.Center)
  }
}
