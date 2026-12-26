/**
 * 底部主导航（对齐 v0.8.12 AppShell.kt 的五页签悬浮胶囊：今天 / 问问 / 记忆 / 待办 / 设置）。
 *
 * #194 方案 B（真 Tabs 壳）后：
 * - 本组件只负责「画」和「上报点击」，不再做 router 跳页；切页由 MainShell 的 Tabs 承担。
 * - 视觉对齐原版 TabBar：整条胶囊底（圆角 30、浅色描边、阴影、内边距 5），
 *   选中的页签是 primarySoft 圆角胶囊 + primary 字色 + Medium，未选中是 textSecondary 灰色字；
 *   去掉方案 A 时为了防拥挤加的底部小色条。
 * - 文本只给新壳用；`TabNav` 保留采集态标记（设置体检卡等只读）与旧调用兼容。
 */
import { AppColors } from './AppUi';
import { AppMotion } from './AppMotion';
import { ShellNav } from './ShellNav';

export type DockKey = 'today' | 'ask' | 'memory' | 'todo' | 'settings';

export class TabNav {
  /** Record 组件存活标记：aboutToAppear 置真、aboutToDisappear 置假。 */
  static markRecordAlive(alive: boolean): void {
    try {
      AppStorage.setOrCreate<boolean>('recordAlive', alive);
    } catch (e) {
    }
  }

  static isRecordAlive(): boolean {
    try {
      return AppStorage.get<boolean>('recordAlive') === true;
    } catch (e) {
      return false;
    }
  }

  /** #202 录音态：Record 开始/停止录音时同步；设置页体检卡只读它判断“录音没开”。 */
  static markRecording(on: boolean): void {
    try {
      AppStorage.setOrCreate<boolean>('recordRunning', on);
    } catch (e) {
    }
  }

  static isRecording(): boolean {
    try {
      return AppStorage.get<boolean>('recordRunning') === true;
    } catch (e) {
      return false;
    }
  }

  /** #202 夜间监测态：睡眠采集时 Record 的日常录音为停（recording=false），但仍在采集，不能报“录音没开”。 */
  static markSleeping(on: boolean): void {
    try {
      AppStorage.setOrCreate<boolean>('sleepMonitorOn', on);
    } catch (e) {
    }
  }

  static isSleeping(): boolean {
    try {
      return AppStorage.get<boolean>('sleepMonitorOn') === true;
    } catch (e) {
      return false;
    }
  }

  /** 兼容旧调用：按页签 key 切页（现在由 ShellNav/AppStorage 统一驱动 Tabs）。 */
  static goHome(): void {
    ShellNav.goHome();
  }

  static go(key: string, from: string): void {
    if (key === from) {
      return;
    }
    ShellNav.goKey(key);
  }
}

@Component
export struct BottomDock {
  /** 当前页签：today/ask/memory/todo/settings。 */
  @Prop active: string = 'today';

  @Builder
  dockItem(key: string, label: string) {
    Row() {
      Text(label)
        .fontSize(15)
        .fontWeight(this.active === key ? FontWeight.Medium : FontWeight.Regular)
        .fontColor(this.active === key ? AppColors.primary : AppColors.sub)
        .maxLines(1)
    }
    .padding({ left: 13, right: 13, top: 10, bottom: 10 })
    .justifyContent(FlexAlign.Center)
    .borderRadius(22)
    .backgroundColor(this.active === key ? AppColors.primarySoft : Color.Transparent)
    // #235 对齐原版 AppShell Tab：animateColorAsState spring(StiffnessMediumLow) ≈ 200ms + 按压 0.96。
    .animation({ duration: 200, curve: Curve.FastOutSlowIn })
    .clickEffect(AppMotion.press())
    .onClick(() => {
      ShellNav.tap(key);
    })
  }

  build() {
    Row({ space: 0 }) {
      this.dockItem('today', '今天')
      this.dockItem('ask', '问问')
      this.dockItem('memory', '记忆')
      this.dockItem('todo', '待办')
      this.dockItem('settings', '设置')
    }
    .padding(5)
    // #225：用户要保留的是原版悬浮胶囊本体；透明的是胶囊后面的整层页面遮罩，
    // 不是把胶囊自身的半透明材质、细边和阴影也删掉。参数对齐 AppShell.TabBar。
    .backgroundColor(AppColors.dockBg)
    .backdropBlur(22)
    .border({ width: 1, color: AppColors.dockBorder })
    .borderRadius(30)
    .shadow({
      radius: 20,
      color: AppColors.dockShadow,
      offsetX: 0,
      offsetY: 8
    })
  }
}
