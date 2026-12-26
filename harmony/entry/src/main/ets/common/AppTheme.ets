/**
 * 外观主题（对齐原版 Theme.kt + ThemeModePill）：System / Light / Dark。
 *
 * 第一性原理：
 * - 界面静态颜色统一走资源色 `$r('app.color.ts_*')`（base / dark 两套资源），
 *   由 ArkUI 在应用深浅色模式切换时自动重解析——列表 ForEach 已建节点也会跟着变，不靠逐页刷新；
 * - 应用级深浅色用 `ApplicationContext.setColorMode` 对齐：Light→LIGHT、Dark→DARK、System→NOT_SET（跟随系统）；
 * - Canvas 不能吃 Resource，统一用 ThemeManager.hex(role) 取当前色板的十六进制值；
 * - 偏好存 taosheng_settings.theme（对齐原版 prefs("ui").theme 的语义，重启保持）。
 */
import { common } from '@kit.AbilityKit';
import { window } from '@kit.ArkUI';
import ConfigurationConstant from '@ohos.app.ability.ConfigurationConstant';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { AppFlags, Settings } from '../core/Settings';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

export class ThemeManager {
  /** 当前偏好：System / Light / Dark。 */
  static mode: string = 'System';
  /** 系统当前是否深色（仅 System 模式参考）。 */
  static systemDark: boolean = false;
  /** 最终生效是否深色。 */
  static resolvedDark: boolean = false;
  private static tick: number = 0;

  private static systemDarkOf(ctx: common.UIAbilityContext): boolean {
    try {
      return ctx.config.colorMode === ConfigurationConstant.ColorMode.COLOR_MODE_DARK;
    } catch (e) {
      return false;
    }
  }

  private static resolve(mode: string, systemDark: boolean): boolean {
    if (mode === 'Dark') {
      return true;
    }
    if (mode === 'Light') {
      return false;
    }
    return systemDark;
  }

  /** 启动时调用（Settings.load 之后、loadContent 之前）：按偏好把应用色模式和调色板定下来。 */
  static init(ctx: common.UIAbilityContext): void {
    ThemeManager.mode = Settings.cleanTheme(AppFlags.themeMode);
    ThemeManager.systemDark = ThemeManager.systemDarkOf(ctx);
    ThemeManager.resolvedDark = ThemeManager.resolve(ThemeManager.mode, ThemeManager.systemDark);
    ThemeManager.applyColorMode(ctx);
    ThemeManager.publish();
    log('theme_init', `${ThemeManager.mode}:${ThemeManager.resolvedDark ? 'dark' : 'light'}`);
  }

  /** 应用级深浅色：Light/Dark 显式设置，System 交还系统（NOT_SET 跟随系统配置变化）。 */
  static applyColorMode(ctx: common.UIAbilityContext): void {
    try {
      const appCtx: common.ApplicationContext = ctx.getApplicationContext();
      if (ThemeManager.mode === 'Dark') {
        appCtx.setColorMode(ConfigurationConstant.ColorMode.COLOR_MODE_DARK);
      } else if (ThemeManager.mode === 'Light') {
        appCtx.setColorMode(ConfigurationConstant.ColorMode.COLOR_MODE_LIGHT);
      } else {
        appCtx.setColorMode(ConfigurationConstant.ColorMode.COLOR_MODE_NOT_SET);
      }
    } catch (e) {
      log('theme_color_mode_err', `${e}`);
    }
  }

  /** 切换主题（首页主题胶囊 / 设置外观行）：持久化 + 应用级色模式 + 窗口底色 + 通知 Canvas。 */
  static setMode(ctx: common.UIAbilityContext, mode: string): void {
    const next: string = Settings.cleanTheme(mode);
    ThemeManager.mode = next;
    Settings.saveTheme(ctx, next);
    if (next === 'System') {
      ThemeManager.systemDark = ThemeManager.systemDarkOf(ctx);
    }
    ThemeManager.resolvedDark = ThemeManager.resolve(next, ThemeManager.systemDark);
    ThemeManager.applyColorMode(ctx);
    ThemeManager.publish();
    ThemeManager.syncWindowBg(ctx);
    log('theme_set', `${next}:${ThemeManager.resolvedDark ? 'dark' : 'light'}`);
  }

  /** 原版 ThemeModePill：跟随系统 → 浅色 → 深色 → 跟随系统。 */
  static cycle(ctx: common.UIAbilityContext): string {
    const cur: string = Settings.cleanTheme(AppFlags.themeMode);
    const next: string = cur === 'System' ? 'Light' : (cur === 'Light' ? 'Dark' : 'System');
    ThemeManager.setMode(ctx, next);
    return next;
  }

  /** 系统深浅色变化（仅 System 模式跟随；显式浅/深不受影响）。 */
  static onSystemConfig(ctx: common.UIAbilityContext, colorMode: number | undefined): void {
    const dark: boolean = colorMode !== undefined && colorMode === ConfigurationConstant.ColorMode.COLOR_MODE_DARK;
    ThemeManager.systemDark = dark;
    if (Settings.cleanTheme(AppFlags.themeMode) !== 'System') {
      return;
    }
    ThemeManager.mode = 'System';
    ThemeManager.resolvedDark = dark;
    ThemeManager.publish();
    ThemeManager.syncWindowBg(ctx);
    log('theme_system_change', dark ? 'dark' : 'light');
  }

  static syncWindowBg(ctx: common.UIAbilityContext): void {
    try {
      window.getLastWindow(ctx).then((w: window.Window) => {
        w.setWindowBackgroundColor(ThemeManager.hex('bg'));
      }).catch((e: Error) => {
        log('theme_window_err', e.message);
      });
    } catch (e) {
      log('theme_window_throw', `${e}`);
    }
  }

  private static publish(): void {
    try {
      AppStorage.setOrCreate<string>('appThemeMode', ThemeManager.mode);
      AppStorage.setOrCreate<boolean>('appThemeDark', ThemeManager.resolvedDark);
      ThemeManager.tick++;
      AppStorage.setOrCreate<number>('appThemeTick', ThemeManager.tick);
    } catch (e) {
      log('theme_publish_err', `${e}`);
    }
  }

  static modeLabel(mode: string): string {
    if (mode === 'Light') {
      return '浅色';
    }
    if (mode === 'Dark') {
      return '深色';
    }
    return '自动';
  }

  /** Canvas 用色：与 base / dark 资源同名色值保持单一事实源（原版 LightRs / DarkRs）。 */
  static hex(name: string): string {
    const d: boolean = ThemeManager.resolvedDark;
    switch (name) {
      case 'bg':
        return d ? '#000000' : '#F4F2EF';
      case 'card':
        return d ? '#1C1C1E' : '#FFFFFF';
      case 'cardSoft':
        return d ? '#2C2C2E' : '#F4F2EF';
      case 'text':
        return d ? '#EBFFFFFF' : '#1D1B19';
      case 'sub':
        return d ? '#99FFFFFF' : '#7D7770';
      case 'faint':
        return d ? '#7AFFFFFF' : '#8A847C';
      case 'line':
        return d ? '#14FFFFFF' : '#ECE8E3';
      case 'primary':
        return d ? '#F08A4B' : '#F07B2E';
      case 'primaryDark':
        return d ? '#D9783A' : '#C85A1E';
      case 'primarySoft':
        return d ? '#3A2A20' : '#FDEBDD';
      case 'blue':
        return d ? '#5B9BF8' : '#3B82F6';
      case 'amber':
        return d ? '#D4A65E' : '#B45309';
      case 'violet':
        return d ? '#A48CE8' : '#7C5CD6';
      case 'danger':
        return d ? '#E0686C' : '#E5484D';
      case 'success':
        return d ? '#55A86F' : '#34A853';
      case 'onAccent':
        return d ? '#1C1C1E' : '#FFFFFF';
      default:
        return d ? '#EBFFFFFF' : '#1D1B19';
    }
  }
}
