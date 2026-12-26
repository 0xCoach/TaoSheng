/**
 * 技能图标：对齐原版 TaoSheng v0.8.12 `ui/skills/SkillVisuals.kt`。
 * 原版用 Compose Canvas 在 size*0.5 的方框里画 10 个矢量线条图标（线宽 min*0.1，圆头圆角），
 * 底色为 size*0.3 圆角的圆角方块；这里把 10 个图标按原版坐标等比重绘成 24×24 SVG path，
 * 复用 GlyphIcon 的 Canvas + Path2D 描边，线宽 2.4（24×0.1）。
 */
import { GlyphIcon } from './SettingsIcons';

export class SkillGlyphs {
  static pathOf(icon: string): string {
    if (icon === 'meeting') {
      return 'M 12 7.2 A 3.84 3.84 0 1 1 4.32 7.2 A 3.84 3.84 0 1 1 12 7.2 Z M 20.4 8.64 A 3.12 3.12 0 1 1 14.16 8.64 A 3.12 3.12 0 1 1 20.4 8.64 Z M 1.44 21.12 A 6.72 7.2 0 0 1 14.88 21.12 M 12.78 18.83 A 5.04 6 0 0 1 22.26 18.83';
    }
    if (icon === 'sunset') {
      return 'M 5.28 15.36 A 6.72 6.72 0 0 1 18.72 15.36 M 0.96 15.84 L 23.04 15.84 M 6.72 20.64 L 17.28 20.64 M 12 0.96 L 12 4.8 M 3.36 5.76 L 5.76 8.16 M 20.64 5.76 L 18.24 8.16';
    }
    if (icon === 'calendar_week') {
      return 'M 5.28 3.84 H 18.72 A 3.36 3.36 0 0 1 22.08 7.2 V 18.72 A 3.36 3.36 0 0 1 18.72 22.08 H 5.28 A 3.36 3.36 0 0 1 1.92 18.72 V 7.2 A 3.36 3.36 0 0 1 5.28 3.84 Z M 1.92 9.6 L 22.08 9.6 M 7.2 0.96 L 7.2 5.76 M 16.8 0.96 L 16.8 5.76 M 8.1 15.36 A 0.9 0.9 0 1 1 6.3 15.36 A 0.9 0.9 0 1 1 8.1 15.36 Z M 12.9 15.36 A 0.9 0.9 0 1 1 11.1 15.36 A 0.9 0.9 0 1 1 12.9 15.36 Z M 17.7 15.36 A 0.9 0.9 0 1 1 15.9 15.36 A 0.9 0.9 0 1 1 17.7 15.36 Z';
    }
    if (icon === 'review') {
      return 'M 12 5.76 Q 7.2 2.88 1.44 4.32 L 1.44 20.16 Q 7.2 18.72 12 21.6 Q 16.8 18.72 22.56 20.16 L 22.56 4.32 Q 16.8 2.88 12 5.76 Z M 12 5.76 L 12 21.12';
    }
    if (icon === 'timeline') {
      return 'M 5.76 1.92 L 5.76 22.08 M 7.06 4.8 A 1.3 1.3 0 1 1 4.46 4.8 A 1.3 1.3 0 1 1 7.06 4.8 Z M 10.56 4.8 L 22.08 4.8 M 7.06 12 A 1.3 1.3 0 1 1 4.46 12 A 1.3 1.3 0 1 1 7.06 12 Z M 10.56 12 L 18.72 12 M 7.06 19.2 A 1.3 1.3 0 1 1 4.46 19.2 A 1.3 1.3 0 1 1 7.06 19.2 Z M 10.56 19.2 L 22.08 19.2';
    }
    if (icon === 'mic') {
      return 'M 12 0.96 H 12 A 3.84 3.84 0 0 1 15.84 4.8 V 10.08 A 3.84 3.84 0 0 1 12 13.92 H 12 A 3.84 3.84 0 0 1 8.16 10.08 V 4.8 A 3.84 3.84 0 0 1 12 0.96 Z M 19.68 12.72 A 7.68 5.52 0 0 1 4.32 12.72 M 12 18.24 L 12 22.56';
    }
    if (icon === 'heart') {
      return 'M 12 21.12 C 2.4 14.88 0 7.2 6.24 3.84 C 9.6 2.4 11.52 4.8 12 7.2 C 12.48 4.8 14.4 2.4 17.76 3.84 C 24 7.2 21.6 14.88 12 21.12 Z';
    }
    if (icon === 'bulb') {
      return 'M 6.12 13.58 A 7.68 7.68 0 1 1 17.88 13.58 M 8.64 15.36 L 8.64 18.24 M 15.36 15.36 L 15.36 18.24 M 8.64 18.72 L 15.36 18.72 M 10.08 22.56 L 13.92 22.56';
    }
    if (icon === 'chat') {
      return 'M 6.24 2.4 H 17.76 A 4.8 4.8 0 0 1 22.56 7.2 V 12.48 A 4.8 4.8 0 0 1 17.76 17.28 H 6.24 A 4.8 4.8 0 0 1 1.44 12.48 V 7.2 A 4.8 4.8 0 0 1 6.24 2.4 Z M 7.2 17.28 L 5.28 22.08 L 12 17.28';
    }
    return 'M 12 1.92 L 14.82 9.08 L 22.5 9.55 L 16.57 14.44 L 18.49 21.89 L 12 17.76 L 5.51 21.89 L 7.43 14.44 L 1.5 9.55 L 9.18 9.08 Z';
  }
}

/** 原版 SkillVisuals.TINTS（light / dark / ink / darkInk）。 */
export class SkillTints {
  static bg(icon: string, dark: boolean): string {
    if (icon === 'meeting') { return dark ? '#2E3A48' : '#DCE6F2'; }
    if (icon === 'sunset') { return dark ? '#4A3426' : '#FCE3CF'; }
    if (icon === 'calendar_week') { return dark ? '#36314A' : '#E6E1F3'; }
    if (icon === 'review') { return dark ? '#4A2F2A' : '#F8DCD3'; }
    if (icon === 'timeline') { return dark ? '#3C3529' : '#EDE5D6'; }
    if (icon === 'mic') { return dark ? '#473C22' : '#F7E6BF'; }
    if (icon === 'heart') { return dark ? '#4A2B34' : '#F6D9E1'; }
    if (icon === 'bulb') { return dark ? '#243F35' : '#D7EEE4'; }
    if (icon === 'chat') { return dark ? '#313D28' : '#E2ECD8'; }
    return dark ? '#4A3D22' : '#FBE9C6';
  }

  static ink(icon: string, dark: boolean): string {
    if (icon === 'meeting') { return dark ? '#ADC0D7' : '#4F6E92'; }
    if (icon === 'sunset') { return dark ? '#D09D7D' : '#E0782E'; }
    if (icon === 'calendar_week') { return dark ? '#C1B8E6' : '#6E5FA6'; }
    if (icon === 'review') { return dark ? '#DDA293' : '#C8624A'; }
    if (icon === 'timeline') { return dark ? '#CBBCA2' : '#8C7652'; }
    if (icon === 'mic') { return dark ? '#D8C288' : '#B98A1C'; }
    if (icon === 'heart') { return dark ? '#DEA8B8' : '#C25A78'; }
    if (icon === 'bulb') { return dark ? '#95C9B3' : '#3F8F6F'; }
    if (icon === 'chat') { return dark ? '#B1C798' : '#66864A'; }
    return dark ? '#DFBE7F' : '#D08A16';
  }

  /** 周报卡片高亮底：dark #34304F / light #E7E4F8。 */
  static weeklyBg(dark: boolean): string {
    return dark ? '#34304F' : '#E7E4F8';
  }

  /** ink 混 8% 透明度（近似原版 skillInk(icon).copy(alpha = 0.08f)）。 */
  static inkSoftBg(icon: string, dark: boolean): string {
    const ink: string = SkillTints.ink(icon, dark);
    const r: number = parseInt(ink.substring(1, 3), 16);
    const g: number = parseInt(ink.substring(3, 5), 16);
    const b: number = parseInt(ink.substring(5, 7), 16);
    return `rgba(${r},${g},${b},0.08)`;
  }
}

/** 原版 SkillIcon：圆角方块 + 矢量线条图标。 */
@Component
export struct SkillIcon {
  @Prop icon: string = 'star';
  @Prop sizeVp: number = 44;
  @StorageProp('appThemeDark') isDark: boolean = false;

  build() {
    Stack() {
      GlyphIcon({
        path: SkillGlyphs.pathOf(this.icon),
        color: SkillTints.ink(this.icon, this.isDark),
        iconSize: this.sizeVp * 0.5,
        strokeWidth: 2.4
      })
    }
    .width(this.sizeVp)
    .height(this.sizeVp)
    .borderRadius(this.sizeVp * 0.3)
    .backgroundColor(SkillTints.bg(this.icon, this.isDark))
    .alignContent(Alignment.Center)
  }
}
