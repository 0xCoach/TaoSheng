/**
 * 单页 Tabs 壳的页签导航（#194 方案 B，对齐原版 AppShell.kt / ShellNav.kt）。
 *
 * 为什么改成真 Tabs 壳：
 * - 方案 A（全局 BottomDock + router push/replace）每次切页都重建页面，记忆筛选、滚动位置、
 *   问问会话态都会丢；Record 靠“留在栈底不销毁”才保住采集，切页多了栈结构也开始绕。
 * - 原版是单 Activity 单页 AppShell：五个一级页签常驻，切页只换显示、不触发采集页销毁。
 *   鸿蒙这边对应 `MainShell + Tabs/TabContent`：五个页签首次显示时创建，离开不销毁；
 *   切页只改 AppStorage `shellTab`（0 今天 / 1 问问 / 2 记忆 / 3 待办 / 4 设置），
 *   采集（录音/睡眠/keeper/定时）全部留在常驻的 RecordView 里，不再受切页影响。
 *
 * 跨页请求：
 * - 记忆与待办是同一个 MemoryView 组件的两个常驻实例（按天/按类一套状态不能共享），
 *   所以各给一条请求通道（shellMemReqSeq / shellTodoReqSeq），请求在 pending* 里排队，
 *   目标实例取得后清空；实例尚未创建时由它的 aboutToAppear 补消费，已创建时由 @Watch 触发。
 * - 设置页二级页返回键：SettingsView 把 page!=='home' 同步到 AppStorage `settingsSubOpen`，
 *   MainShell.onBackPress 先问它，再问当前是否非“今天”页签，最后才交还系统。
 */
/** 记忆/待办跳转参数（字段覆盖首页卡片、搜索、问问出处、设置、小组件、旧路由参数用到的全部键）。 */
export interface ShellParams {
  day?: string;
  goTab?: number;
  goRowId?: string;
  goEvent?: number;
  editTodo?: string;
  quickTodo?: string;
  goReview?: string;
  openTopicId?: number;
  byDay?: string;
}

export const SHELL_TAB_TODAY: number = 0;
export const SHELL_TAB_ASK: number = 1;
export const SHELL_TAB_MEMORY: number = 2;
export const SHELL_TAB_TODO: number = 3;
export const SHELL_TAB_SETTINGS: number = 4;

export class ShellNav {
  /** MainShell 注册的切页回调（内部调 TabsController.changeIndex）。 */
  static goTabHook: ((index: number) => void) | null = null;
  /** 记忆 / 待办两条参数通道的排队请求。 */
  static pendingMem: ShellParams | null = null;
  static pendingTodo: ShellParams | null = null;
  /** 首页模型胶囊直达的设置二级页（model/transcript）。 */
  private static pendingSettingsPage: string = '';
  private static memSeq: number = 0;
  private static todoSeq: number = 0;
  /** 再点当前页签（回顶）计数与目标页签，页面各自 @StorageProp 监听。 */
  private static reselectSeq: number = 0;

  static indexOf(key: string): number {
    if (key === 'ask') {
      return SHELL_TAB_ASK;
    }
    if (key === 'memory') {
      return SHELL_TAB_MEMORY;
    }
    if (key === 'todo') {
      return SHELL_TAB_TODO;
    }
    if (key === 'settings') {
      return SHELL_TAB_SETTINGS;
    }
    return SHELL_TAB_TODAY;
  }

  static keyOf(index: number): string {
    if (index === SHELL_TAB_ASK) {
      return 'ask';
    }
    if (index === SHELL_TAB_MEMORY) {
      return 'memory';
    }
    if (index === SHELL_TAB_TODO) {
      return 'todo';
    }
    if (index === SHELL_TAB_SETTINGS) {
      return 'settings';
    }
    return 'today';
  }

  /** 当前页签（AppStorage 单一事实源；MainShell 的 @StorageLink 与 Tabs 共用）。 */
  static current(): number {
    try {
      const v: number | undefined = AppStorage.get<number>('shellTab');
      return v === undefined ? 0 : v;
    } catch (e) {
      return 0;
    }
  }

  /** 切到指定页签：改 AppStorage，再让已挂载的 MainShell 同步 move 到该页。 */
  static go(index: number): void {
    if (index < SHELL_TAB_TODAY || index > SHELL_TAB_SETTINGS) {
      return;
    }
    try {
      AppStorage.setOrCreate<number>('shellTab', index);
    } catch (e) {
    }
    if (ShellNav.goTabHook !== null) {
      try {
        ShellNav.goTabHook(index);
      } catch (e) {
      }
    }
  }

  static goKey(key: string): void {
    ShellNav.go(ShellNav.indexOf(key));
  }

  static goHome(): void {
    ShellNav.go(SHELL_TAB_TODAY);
  }

  /** 底栏点击：点当前页签 = 回顶（对齐原版 reselect），点别的 = 切页。 */
  static tap(key: string): void {
    const idx: number = ShellNav.indexOf(key);
    if (idx === ShellNav.current()) {
      ShellNav.reselectSeq++;
      try {
        AppStorage.setOrCreate<number>('shellReselectTab', idx);
        AppStorage.setOrCreate<number>('shellReselectSeq', ShellNav.reselectSeq);
      } catch (e) {
      }
      return;
    }
    ShellNav.go(idx);
  }

  /** 这条请求是不是“待办”通道：待办页签（goTab=1）、展开某条待办、快速新增待办。 */
  static isTodoParams(p: ShellParams): boolean {
    const gt: number | undefined = p.goTab;
    if (gt !== undefined && gt === 1) {
      return true;
    }
    const et: string | undefined = p.editTodo;
    if (et !== undefined && et !== '') {
      return true;
    }
    const qt: string | undefined = p.quickTodo;
    if (qt !== undefined && qt === 'true') {
      return true;
    }
    return false;
  }

  /**
   * 从任何地方打开记忆/待办里的某一屏（首页卡片、搜索、问问出处、设置、小组件）。
   * 待办类请求走待办实例，其余走记忆实例（goTab 0/2/3/4/5 或按天/定位参数）。
   */
  static requestMemory(p: ShellParams): void {
    if (ShellNav.isTodoParams(p)) {
      ShellNav.pendingTodo = p;
      ShellNav.todoSeq++;
      try {
        AppStorage.setOrCreate<number>('shellTodoReqSeq', ShellNav.todoSeq);
      } catch (e) {
      }
      ShellNav.go(SHELL_TAB_TODO);
    } else {
      ShellNav.pendingMem = p;
      ShellNav.memSeq++;
      try {
        AppStorage.setOrCreate<number>('shellMemReqSeq', ShellNav.memSeq);
      } catch (e) {
      }
      ShellNav.go(SHELL_TAB_MEMORY);
    }
  }

  /** 记忆实例取走它名下的待处理请求（没有返回 null）。 */
  static takeMem(): ShellParams | null {
    const p: ShellParams | null = ShellNav.pendingMem;
    ShellNav.pendingMem = null;
    return p;
  }

  /** 待办实例取走它名下的待处理请求（没有返回 null）。 */
  static takeTodo(): ShellParams | null {
    const p: ShellParams | null = ShellNav.pendingTodo;
    ShellNav.pendingTodo = null;
    return p;
  }

  /** 从首页等外部入口直达设置二级页；SettingsView 显示后取走。 */
  static requestSettingsPage(page: string): void {
    ShellNav.pendingSettingsPage = page;
    ShellNav.go(SHELL_TAB_SETTINGS);
  }

  static takeSettingsPage(): string {
    const page: string = ShellNav.pendingSettingsPage;
    ShellNav.pendingSettingsPage = '';
    return page;
  }

  /** 设置二级页是否打开（MainShell.onBackPress 先让它回设置首页）。 */
  static setSettingsSub(open: boolean): void {
    try {
      AppStorage.setOrCreate<boolean>('settingsSubOpen', open);
    } catch (e) {
    }
  }

  static isSettingsSubOpen(): boolean {
    try {
      return AppStorage.get<boolean>('settingsSubOpen') === true;
    } catch (e) {
      return false;
    }
  }
}
