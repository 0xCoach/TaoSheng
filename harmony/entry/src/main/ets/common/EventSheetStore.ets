/**
 * 全局事件详情抽屉（对齐原版 AppShell 的 opened 事件状态 + ModalBottomSheet）。
 *
 * 首页时间线、记忆页时间线、重点列表都只调用 EventSheetStore.open(day, from, to)；
 * MainShell 在 Dock 之上挂唯一一个 EventSheetHost，保证抽屉盖住底部导航，
 * 且任何入口打开的都是一模一样的原版事件详情。
 *
 * panel：抽屉内部子面板（'edit' / 'copy' / 'todo'）。返回键先由 store 把子面板退回主视图，
 * 再按一次才关整个抽屉（对齐原版 ModalBottomSheet：子面板先消费返回）。
 */
export interface EventSheetReq {
  day: string;
  from: number;
  to: number;
  panel: string;
}

export class EventSheetStore {
  private static current: EventSheetReq | null = null;

  private static bump(): void {
    const cur: number | undefined = AppStorage.get<number>('eventSheetSeq');
    AppStorage.setOrCreate<number>('eventSheetSeq', (cur === undefined ? 0 : cur) + 1);
  }

  static open(day: string, from: number, to: number, panel: string = ''): void {
    EventSheetStore.current = { day: day, from: from, to: to, panel: panel };
    EventSheetStore.bump();
  }

  static close(): void {
    EventSheetStore.current = null;
    EventSheetStore.bump();
  }

  /** 抽屉内子面板变化：只改 store 里的 panel，不触发整抽屉重建。 */
  static setPanel(panel: string): void {
    const c: EventSheetReq | null = EventSheetStore.current;
    if (c !== null) {
      c.panel = panel;
    }
  }

  static peek(): EventSheetReq | null {
    return EventSheetStore.current;
  }

  static isOpen(): boolean {
    return EventSheetStore.current !== null;
  }

  static panelOf(): string {
    const c: EventSheetReq | null = EventSheetStore.current;
    return c !== null ? c.panel : '';
  }

  /**
   * 返回键：子面板打开时先退回主视图（返回 true 表示还有抽屉，不关）；
   * 主视图时关抽屉并返回 false。
   */
  static back(): boolean {
    const c: EventSheetReq | null = EventSheetStore.current;
    if (c === null) {
      return false;
    }
    if (c.panel !== '') {
      c.panel = '';
      EventSheetStore.bump();
      return true;
    }
    EventSheetStore.close();
    return false;
  }
}
