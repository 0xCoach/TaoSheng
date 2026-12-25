/**
 * 单页主壳（#194 方案 B，对齐原版 AppShell.kt）。
 *
 * 结构：
 * - 五个一级页签：今天 / 问问 / 记忆 / 待办 / 设置，用自定义 Stack 常驻承载；
 *   切页为真正双页 Crossfade（200ms，对齐原版 AppShell Crossfade(tween(200))），不横滑。
 * - 每个页签是常驻子组件（首次显示才创建，之后不再销毁）：
 *   RecordView 是采集中枢，切页不触发它的 aboutToDisappear，录音/睡眠/keeper/定时器与 worker 都继续；
 *   MemoryView 实例化两次（记忆、待办），各持一套筛选与滚动状态。
 * - 底部悬浮胶囊 BottomDock 叠在 Stack 底部并带渐隐条；键盘弹出时隐藏 Dock，
 *   同时把各页 bottomPad 归零，输入框直接贴键盘（对齐原版 isImeVisible 隐藏 TabBar）。
 * - 页面级生命周期集中在这里：onPageShow/onPageHide 用 showSeq/hideSeq 广播给子页，
 *   子页只在自己处于当前页签（active）时响应；返回键依次处理：设置二级页 → 非今天页签回今天 → 交系统。
 */
import { window } from '@kit.ArkUI';
import { inputMethod } from '@kit.IMEKit';
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { AppColors } from '../common/AppUi';
import { AppMotion } from '../common/AppMotion';
import { BottomDock } from '../common/BottomDock';
import { EventSheetHost } from '../common/EventSheet';
import { EnvFlaggedOverlay } from '../common/EnvFlaggedSheet';
import { EventSheetReq, EventSheetStore } from '../common/EventSheetStore';
import { ItemSheetHost } from '../common/ItemSheet';
import { ItemSheetReq, ItemSheetStore } from '../common/ItemSheetStore';
import { ShellNav, SHELL_TAB_ASK, SHELL_TAB_MEMORY, SHELL_TAB_SETTINGS, SHELL_TAB_TODAY, SHELL_TAB_TODO } from '../common/ShellNav';
import { Runtime } from '../core/Runtime';
import { RecordView } from './Record';
import { AskView } from './AskPage';
import { MemoryView } from './MemoryPage';
import { SettingsView } from './SettingsPage';

/** 悬浮胶囊 + 底部渐隐给页面预留的高度（原版 ShellBottomPadding=76）。 */
const TAB_BOTTOM_PAD: number = 76;

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

@Entry
@Component
struct MainShell {
  /** 当前页签：0 今天 / 1 问问 / 2 记忆 / 3 待办 / 4 设置（与 ShellNav 共用 AppStorage）。 */
  @StorageLink('shellTab') @Watch('onTabChanged') curTab: number = SHELL_TAB_TODAY;
  /** 广播给常驻子页：页面级 onPageShow / onPageHide（返回前台、子页返回、退后台）。 */
  @State showSeq: number = 0;
  @State hideSeq: number = 0;
  /** 页签懒创建门：首次显示才创建子组件，之后常驻（切页不销毁，状态不丢）。 */
  @State visAsk: boolean = false;
  @State visMemory: boolean = false;
  @State visTodo: boolean = false;
  @State visSettings: boolean = false;
  /** 软键盘是否可见：可见时藏 Dock、各页不留底部空。 */
  @State kbVisible: boolean = false;
  /** #236 页签切换真双页 Crossfade（对齐原版 AppShell Crossfade(tween(200))）。 */
  @State tabMix: number = 1;
  @State prevTab: number = -1;
  private lastTab: number = 0;
  private shellReady: boolean = false;
  private tabAnimTimer: number = -1;
  /** 全局事件详情抽屉（EventSheetStore 驱动，挂在 Dock 之上，对齐原版 ModalBottomSheet）。 */
  @StorageProp('eventSheetSeq') @Watch('onEventSheetSeq') eventSheetSeq: number = 0;
  /** 记忆页内底部浮层（回顾/导出/更多）打开时隐藏并让出 Dock，避免浮层被 Dock 压住。 */
  @StorageProp('memoryOverlayOpen') memOverlayOpen: boolean = false;
  /** 问问历史对话全屏打开时同样隐藏 Dock（原版全屏替换当前页）。 */
  @StorageProp('askHistOpen') askHistOpen: boolean = false;
  @State sheetOpen: boolean = false;
  @State sheetKey: number = 0;
  @State sheetDay: string = '';
  @State sheetFrom: number = 0;
  @State sheetTo: number = 0;
  /** 全局提取项详情抽屉（ItemSheetStore 驱动，叠在 EventSheet 之上，对齐原版 ItemSheet）。 */
  @StorageProp('itemSheetSeq') @Watch('onItemSheetSeq') itemSheetSeq: number = 0;
  @State itemOpen: boolean = false;
  @State itemKey: number = 0;
  @State itemDay: string = '';
  @State itemContent: string = '';
  @State itemId: string = '';
  private kbWin: window.Window | undefined = undefined;
  private prewarmTimers: number[] = [];

  aboutToAppear(): void {
    // 冷启动直达某页签（如 --ps page settings 由 EntryAbility 写 Runtime.shellTab=4）。
    if (Runtime.shellTab > 0) {
      this.curTab = Runtime.shellTab;
      Runtime.shellTab = 0;
    }
    this.lastTab = this.curTab;
    this.ensureVisible(this.curTab);
    this.shellReady = true;
    ShellNav.goTabHook = (index: number): void => {
      // #236 主壳为单 Stack 双页 Crossfade，不需要 TabsController；StorageLink 已是单一事实源，
      // 这里仅兜底同步（正常 ShellNav.go 已先写 AppStorage 触发 @Watch）。
      if (this.curTab !== index) {
        this.curTab = index;
      }
    };
    log('shell_open', `tab=${this.curTab}`);
    // #232 性能：五个一级页签预热。首屏稳定后错峰把尚未创建的页签建好，点 Dock 时不再临时构建组件/读盘，操作更跟手。
    const warm: number[] = [SHELL_TAB_ASK, SHELL_TAB_SETTINGS, SHELL_TAB_MEMORY, SHELL_TAB_TODO];
    const delays: number[] = [450, 850, 1300, 1750];
    for (let i = 0; i < warm.length; i++) {
      const tab: number = warm[i];
      const timer: number = setTimeout(() => {
        this.ensureVisible(tab);
      }, delays[i]);
      this.prewarmTimers.push(timer);
    }
    try {
      const ctx: common.UIAbilityContext = getContext(this) as common.UIAbilityContext;
      window.getLastWindow(ctx).then((w: window.Window) => {
        this.kbWin = w;
        try {
          w.on('keyboardHeightChange', (h: number): void => {
            const open: boolean = h > 0;
            if (open !== this.kbVisible) {
              this.kbVisible = open;
            }
          });
        } catch (e) {
          log('shell_kb_listen_err', `${e}`);
        }
      }).catch((e: Error) => {
        log('shell_kb_win_err', e.message);
      });
    } catch (e) {
      log('shell_kb_setup_err', `${e}`);
    }
  }

  aboutToDisappear(): void {
    ShellNav.goTabHook = null;
    ShellNav.setSettingsSub(false);
    if (this.tabAnimTimer >= 0) {
      clearTimeout(this.tabAnimTimer);
      this.tabAnimTimer = -1;
    }
    for (let i = 0; i < this.prewarmTimers.length; i++) {
      clearTimeout(this.prewarmTimers[i]);
    }
    this.prewarmTimers = [];
    if (this.kbWin !== undefined) {
      try {
        this.kbWin.off('keyboardHeightChange');
      } catch (e) {
      }
      this.kbWin = undefined;
    }
    log('shell_close', `tab=${this.curTab}`);
  }

  private ensureVisible(tab: number): void {
    if (tab === SHELL_TAB_ASK) {
      this.visAsk = true;
    } else if (tab === SHELL_TAB_MEMORY) {
      this.visMemory = true;
    } else if (tab === SHELL_TAB_TODO) {
      this.visTodo = true;
    } else if (tab === SHELL_TAB_SETTINGS) {
      this.visSettings = true;
    }
  }

  private onTabChanged(): void {
    const next: number = this.curTab;
    this.ensureVisible(next);
    if (!this.shellReady) {
      this.lastTab = next;
      return;
    }
    const old: number = this.lastTab;
    if (next === old) {
      return;
    }
    this.lastTab = next;
    this.ensureVisible(old);
    // #236：真正双页 Crossfade（原版 AppShell Crossfade(tween(200))）。
    // 旧页 1→0、新页 0→1 同时进行；过渡结束再隐藏旧页，页面组件全程常驻不销毁。
    if (this.tabAnimTimer >= 0) {
      clearTimeout(this.tabAnimTimer);
      this.tabAnimTimer = -1;
    }
    this.prevTab = old;
    this.tabMix = 0;
    this.tabAnimTimer = setTimeout(() => {
      this.tabAnimTimer = -1;
      this.getUIContext().animateTo(AppMotion.tabParam(), () => {
        this.tabMix = 1;
      });
      this.tabAnimTimer = setTimeout(() => {
        this.tabAnimTimer = -1;
        this.prevTab = -1;
      }, AppMotion.COLOR_MS + 10);
    }, 0);
    log('shell_tab', `idx=${this.curTab}`);
  }

  /** 页签层透明度：当前页 0→1、上一页 1→0（非过渡态当前页恒为 1）。 */
  private tabOpacity(t: number): number {
    if (t === this.curTab) {
      return this.prevTab >= 0 ? this.tabMix : 1;
    }
    if (t === this.prevTab) {
      return 1 - this.tabMix;
    }
    return 0;
  }

  /** 页签层显隐：只有当前页和过渡中的上一页可见，其余保持隐藏但常驻。 */
  private tabVis(t: number): Visibility {
    return (t === this.curTab || t === this.prevTab) ? Visibility.Visible : Visibility.Hidden;
  }

  /** EventSheetStore.open/close 后同步抽屉状态；关闭时广播数据版本让首页/记忆重读。 */
  private onEventSheetSeq(): void {
    const req: EventSheetReq | null = EventSheetStore.peek();
    if (req !== null) {
      this.sheetDay = req.day;
      this.sheetFrom = req.from;
      this.sheetTo = req.to;
      this.sheetKey++;
      this.sheetOpen = true;
      log('shell_event_sheet_open', `${req.day}:${req.from}-${req.to}`);
    } else {
      if (this.sheetOpen) {
        this.sheetOpen = false;
        const cur: number | undefined = AppStorage.get<number>('eventDataSeq');
        AppStorage.setOrCreate<number>('eventDataSeq', (cur === undefined ? 0 : cur) + 1);
      }
    }
  }

  /** ItemSheetStore.open/close 后同步抽屉；关闭时广播数据版本让事件抽屉与页面重读。 */
  private onItemSheetSeq(): void {
    const req: ItemSheetReq | null = ItemSheetStore.peek();
    if (req !== null) {
      this.itemDay = req.day;
      this.itemContent = req.content;
      this.itemId = req.id;
      this.itemKey++;
      this.itemOpen = true;
      log('shell_item_sheet_open', req.day);
    } else if (this.itemOpen) {
      this.itemOpen = false;
      const cur: number | undefined = AppStorage.get<number>('eventDataSeq');
      AppStorage.setOrCreate<number>('eventDataSeq', (cur === undefined ? 0 : cur) + 1);
    }
  }

  onPageShow(): void {
    this.showSeq++;
    this.logPageShow();
  }

  private logPageShow(): void {
    log('shell_show', `seq=${this.showSeq},tab=${this.curTab}`);
  }

  onPageHide(): void {
    this.hideSeq++;
    log('shell_hide', `seq=${this.hideSeq},tab=${this.curTab}`);
  }

  /** 收起软键盘并清焦点：键盘可见时返回键先收键盘，不切页签也不退出 App。 */
  private hideKeyboard(): void {
    try {
      inputMethod.getController().stopInputSession();
    } catch (e) {
      log('shell_ime_err', `${e}`);
    }
    try {
      this.getUIContext().getFocusController().clearFocus();
    } catch (e) {
      log('shell_focus_err', `${e}`);
    }
  }

  onBackPress(): boolean {
    // 0) 软键盘可见：第一下返回只收键盘（本身已消费返回键，不再落到系统去退后台）。
    if (this.kbVisible) {
      this.hideKeyboard();
      return true;
    }
    // 0.4) 提取项详情抽屉（可能叠在事件抽屉上）：子面板先退主视图，再关条目，最后才轮到事件抽屉。
    if (ItemSheetStore.isOpen()) {
      if (ItemSheetStore.panelOf() !== '') {
        ItemSheetStore.back();
      } else {
        const cur: number | undefined = AppStorage.get<number>('itemSheetCloseSeq');
        AppStorage.setOrCreate<number>('itemSheetCloseSeq', (cur === undefined ? 0 : cur) + 1);
      }
      return true;
    }
    // 0.5) 事件详情抽屉打开：返回键先退子面板，再关抽屉（对齐原版 ModalBottomSheet）。
    if (EventSheetStore.isOpen()) {
      if (EventSheetStore.panelOf() !== '') {
        EventSheetStore.back();
      } else {
        const cur: number | undefined = AppStorage.get<number>('eventSheetCloseSeq');
        AppStorage.setOrCreate<number>('eventSheetCloseSeq', (cur === undefined ? 0 : cur) + 1);
      }
      return true;
    }
    // 0.6) 记忆页内底部浮层：返回键先关浮层（对齐原版 ModalBottomSheet）。
    if (this.memOverlayOpen) {
      try {
        const cur: number | undefined = AppStorage.get<number>('memoryOverlayCloseSeq');
        AppStorage.setOrCreate<number>('memoryOverlayCloseSeq', (cur === undefined ? 0 : cur) + 1);
      } catch (e) {
      }
      return true;
    }
    // 0.7) 问问历史对话全屏页：返回键先退回对话（对齐原版 AskHistoryScreen 返回）。
    if (this.askHistOpen) {
      try {
        const cur: number | undefined = AppStorage.get<number>('askHistCloseSeq');
        AppStorage.setOrCreate<number>('askHistCloseSeq', (cur === undefined ? 0 : cur) + 1);
      } catch (e) {
      }
      return true;
    }
    // 1) 设置二级页：先回设置首页（对齐原版设置内返回栈）。
    if (this.curTab === SHELL_TAB_SETTINGS && ShellNav.isSettingsSubOpen()) {
      try {
        const cur: number | undefined = AppStorage.get<number>('settingsBackSeq');
        AppStorage.setOrCreate<number>('settingsBackSeq', (cur === undefined ? 0 : cur) + 1);
      } catch (e) {
      }
      return true;
    }
    // 2) 非「今天」页签：返回键先回今天，不退出 App。
    if (this.curTab !== SHELL_TAB_TODAY) {
      ShellNav.go(SHELL_TAB_TODAY);
      return true;
    }
    // 3) 今天页签：交给系统（回桌面/上一应用）。
    return false;
  }

  /** 悬浮胶囊层：外层不铺整宽底色/渐隐，只保留 Dock 自身的毛玻璃胶囊。 */
  @Builder
  dockLayer() {
    Row() {
      BottomDock({ active: ShellNav.keyOf(this.curTab) })
    }
    .width('100%')
    .justifyContent(FlexAlign.Center)
    .padding({ left: 14, right: 14 })
    .margin({ bottom: 14 })
    .hitTestBehavior(HitTestMode.Transparent)
  }

  build() {
    Stack({ alignContent: Alignment.Bottom }) {
      Stack({ alignContent: Alignment.TopStart }) {
        Stack({ alignContent: Alignment.TopStart }) {
          RecordView({
            embedded: true,
            active: this.curTab === SHELL_TAB_TODAY,
            bottomPad: this.kbVisible ? 0 : TAB_BOTTOM_PAD,
            showSeq: this.showSeq,
            hideSeq: this.hideSeq
          })
        }
        .width('100%')
        .height('100%')
        .opacity(this.tabOpacity(SHELL_TAB_TODAY))
        .visibility(this.tabVis(SHELL_TAB_TODAY))
        .zIndex(this.curTab === SHELL_TAB_TODAY ? 2 : 1)
        .hitTestBehavior(this.curTab === SHELL_TAB_TODAY ? HitTestMode.Default : HitTestMode.None)

        if (this.visAsk) {
          Stack({ alignContent: Alignment.TopStart }) {
            AskView({
              embedded: true,
              active: this.curTab === SHELL_TAB_ASK,
              bottomPad: this.kbVisible ? 0 : TAB_BOTTOM_PAD
            })
          }
          .width('100%')
          .height('100%')
          .opacity(this.tabOpacity(SHELL_TAB_ASK))
          .visibility(this.tabVis(SHELL_TAB_ASK))
          .zIndex(this.curTab === SHELL_TAB_ASK ? 2 : 1)
          .hitTestBehavior(this.curTab === SHELL_TAB_ASK ? HitTestMode.Default : HitTestMode.None)
        }

        if (this.visMemory) {
          Stack({ alignContent: Alignment.TopStart }) {
            MemoryView({
              embedded: true,
              startMode: 'memory',
              active: this.curTab === SHELL_TAB_MEMORY,
              bottomPad: this.kbVisible ? 0 : TAB_BOTTOM_PAD
            })
          }
          .width('100%')
          .height('100%')
          .opacity(this.tabOpacity(SHELL_TAB_MEMORY))
          .visibility(this.tabVis(SHELL_TAB_MEMORY))
          .zIndex(this.curTab === SHELL_TAB_MEMORY ? 2 : 1)
          .hitTestBehavior(this.curTab === SHELL_TAB_MEMORY ? HitTestMode.Default : HitTestMode.None)
        }

        if (this.visTodo) {
          Stack({ alignContent: Alignment.TopStart }) {
            MemoryView({
              embedded: true,
              startMode: 'todo',
              active: this.curTab === SHELL_TAB_TODO,
              bottomPad: this.kbVisible ? 0 : TAB_BOTTOM_PAD
            })
          }
          .width('100%')
          .height('100%')
          .opacity(this.tabOpacity(SHELL_TAB_TODO))
          .visibility(this.tabVis(SHELL_TAB_TODO))
          .zIndex(this.curTab === SHELL_TAB_TODO ? 2 : 1)
          .hitTestBehavior(this.curTab === SHELL_TAB_TODO ? HitTestMode.Default : HitTestMode.None)
        }

        if (this.visSettings) {
          Stack({ alignContent: Alignment.TopStart }) {
            SettingsView({
              embedded: true,
              active: this.curTab === SHELL_TAB_SETTINGS,
              bottomPad: this.kbVisible ? 0 : TAB_BOTTOM_PAD,
              showSeq: this.showSeq
            })
          }
          .width('100%')
          .height('100%')
          .opacity(this.tabOpacity(SHELL_TAB_SETTINGS))
          .visibility(this.tabVis(SHELL_TAB_SETTINGS))
          .zIndex(this.curTab === SHELL_TAB_SETTINGS ? 2 : 1)
          .hitTestBehavior(this.curTab === SHELL_TAB_SETTINGS ? HitTestMode.Default : HitTestMode.None)
        }
      }
      .width('100%')
      .height('100%')
      .backgroundColor(AppColors.bg)

      if (!this.kbVisible) {
        if (!this.memOverlayOpen && !this.askHistOpen) {
          this.dockLayer()
        }
      }

      if (this.sheetOpen) {
        EventSheetHost({
          reqSeq: this.sheetKey,
          day: this.sheetDay,
          from: this.sheetFrom,
          to: this.sheetTo,
          onClose: () => {
            EventSheetStore.close();
          }
        })
      }

      if (this.itemOpen) {
        ItemSheetHost({
          reqSeq: this.itemKey,
          day: this.itemDay,
          content: this.itemContent,
          itemId: this.itemId,
          onClose: () => {
            ItemSheetStore.close();
          }
        })
      }

      EnvFlaggedOverlay()
    }
    .width('100%')
    .height('100%')
    .backgroundColor(AppColors.bg)
  }
}
