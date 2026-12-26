/**
 * 全局 UI 动效常量与参数（#235 对齐原版 Compose 动效）。
 * 原版：springClick 按压缩到 0.96；tab Crossfade 200ms；选择胶囊 animateColorAsState 200ms；
 * ModalBottomSheet 上滑入场/下滑退场；设置二级页横向滑入滑出（1/3 屏 → 0，旧页退 -1/6 屏）。
 */
export class AppMotion {
  /** tab 切换淡入、文字/胶囊颜色过渡（对齐原版 tween(200) / spring(StiffnessMediumLow)）。 */
  static readonly COLOR_MS: number = 200;
  /** 底部抽屉入场（对齐原版 ModalBottomSheet 弹簧上滑，取 280ms 顺滑曲线）。 */
  static readonly SHEET_IN_MS: number = 280;
  /** 底部抽屉退场。 */
  static readonly SHEET_OUT_MS: number = 200;
  /** 设置二级页横向切换。 */
  static readonly PAGE_MS: number = 220;
  /** 按压缩放（对齐原版 springClick：0.96）。 */
  static readonly PRESS_SCALE: number = 0.96;

  /** 统一按压缩放反馈（对齐原版 Modifier.springClick）。 */
  static press(): ClickEffect {
    return { level: ClickEffectLevel.LIGHT, scale: AppMotion.PRESS_SCALE };
  }

  /** 颜色/透明度过渡参数（对齐原版 animateColorAsState spring StiffnessMediumLow）。 */
  static colorParam(): AnimateParam {
    return { duration: AppMotion.COLOR_MS, curve: Curve.FastOutSlowIn };
  }

  /** 底部抽屉入场参数。 */
  static sheetInParam(): AnimateParam {
    return { duration: AppMotion.SHEET_IN_MS, curve: Curve.FastOutSlowIn };
  }

  /** 底部抽屉退场参数。 */
  static sheetOutParam(): AnimateParam {
    return { duration: AppMotion.SHEET_OUT_MS, curve: Curve.FastOutLinearIn };
  }

  /** 页面/视图切换过渡参数。 */
  static pageParam(): AnimateParam {
    return { duration: AppMotion.PAGE_MS, curve: Curve.FastOutSlowIn };
  }

  /** 页签真 Crossfade 参数（对齐原版 AppShell Crossfade(tween(200))）。 */
  static tabParam(): AnimateParam {
    return { duration: AppMotion.COLOR_MS, curve: Curve.FastOutSlowIn };
  }

  /** 抽屉内子面板切换（编辑/复制/存待办 / 条目编辑）淡入 + 上滑 24vp。 */
  static panelEffect(): TransitionEffect {
    return TransitionEffect.OPACITY.combine(TransitionEffect.translate({ y: 24 }))
      .animation({ duration: AppMotion.PAGE_MS, curve: Curve.FastOutSlowIn });
  }
}
