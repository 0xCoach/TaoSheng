/**
 * 全局提取项详情抽屉（对齐原版 ItemSheet）。
 *
 * 首页/记忆/待办里的条目都通过 ItemSheetStore.open(day, content) 打开；
 * MainShell 在 EventSheetHost 之上挂唯一 ItemSheetHost（zIndex 40），
 * 所以从事件详情里点提取项也能叠在事件抽屉上，返回键先关 ItemSheet 再回 EventSheet。
 */
export interface ItemSheetReq {
  day: string;
  content: string;
  /** 可选精确 id：手动待办 id 是 m_时间_序号，不能靠「日期|内容」反推。 */
  id: string;
  panel: string;
}

export class ItemSheetStore {
  private static current: ItemSheetReq | null = null;

  private static bump(): void {
    const cur: number | undefined = AppStorage.get<number>('itemSheetSeq');
    AppStorage.setOrCreate<number>('itemSheetSeq', (cur === undefined ? 0 : cur) + 1);
  }

  static open(day: string, content: string, id: string = ''): void {
    ItemSheetStore.current = { day: day, content: content, id: id, panel: '' };
    ItemSheetStore.bump();
  }

  static close(): void {
    ItemSheetStore.current = null;
    ItemSheetStore.bump();
  }

  static setPanel(panel: string): void {
    const c: ItemSheetReq | null = ItemSheetStore.current;
    if (c !== null) {
      c.panel = panel;
    }
  }

  static peek(): ItemSheetReq | null {
    return ItemSheetStore.current;
  }

  static isOpen(): boolean {
    return ItemSheetStore.current !== null;
  }

  static panelOf(): string {
    const c: ItemSheetReq | null = ItemSheetStore.current;
    return c !== null ? c.panel : '';
  }

  /** 返回键：编辑子面板打开时先退回详情，返回 true；否则关整个条目抽屉并返回 false。 */
  static back(): boolean {
    const c: ItemSheetReq | null = ItemSheetStore.current;
    if (c === null) {
      return false;
    }
    if (c.panel !== '') {
      c.panel = '';
      ItemSheetStore.bump();
      return true;
    }
    ItemSheetStore.close();
    return false;
  }
}
