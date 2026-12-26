/**
 * 全局提取项详情抽屉（对齐原版 TodayScreen.ItemSheet，ItemSheet.kt 1324–1509）。
 *
 * 待办 tab / 记忆按类 / 事件抽屉里的提取项都打开这里：
 *  - 顶部分类 chip + 内容（待办完成态加删除线）+ 已忽略/已忽略提示
 *  - 可能已做完的提示、到期/负责人/强提醒
 *  - 原话出处（播放原声、展开原话、查看那件事）
 *  - 还说过 N 次（合并条目明细 + 拆开）
 *  - 底部：加到手机日历 / 编辑 / 删除（二次确认）/ 待确认项接受与忽略
 *  - 编辑子面板：内容、谁、到期（日期/时间选择）、强提醒
 */
import { promptAction } from '@kit.ArkUI';
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { AppColors } from './AppUi';
import { AppMotion } from './AppMotion';
import { ItemSheetStore } from './ItemSheetStore';
import { EventSheetStore } from './EventSheetStore';
import { DigestEvent, DigestItem, DigestResult } from '../core/Digest';
import { MemoryStore, TodoItem, StoredItem, MergedEntry } from '../core/MemoryStore';
import { SegmentStore, TranscriptRow } from '../core/SegmentStore';
import { Origin } from '../core/Origin';
import { Player } from '../core/Player';
import { Reminders } from '../core/Reminders';
import { PhoneCalendar } from '../core/PhoneCalendar';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function todayStr(): string {
  const d: Date = new Date();
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

function addDays(base: string, n: number): string {
  const y: number = parseInt(base.substring(0, 4), 10);
  const m: number = parseInt(base.substring(5, 7), 10);
  const d: number = parseInt(base.substring(8, 10), 10);
  const t: Date = new Date(y, m - 1, d + n);
  return `${t.getFullYear()}-${pad2(t.getMonth() + 1)}-${pad2(t.getDate())}`;
}

function hasClock(due: string): boolean {
  const s: string = due.trim();
  return s.length >= 16 && s.charAt(10) === ' ';
}

function clock(ms: number): string {
  const d: Date = new Date(ms);
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

function mdDate(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getMonth() + 1}月${d.getDate()}日`;
}

function blankTodo(): TodoItem {
  return {
    id: '', day: '', category: '', kind: '', content: '', due: '', who: '', done: false, manual: false,
    pending: false, strong: false, createdAt: 0, doneDay: '', doneHint: '', mergedCount: 0, srcRowId: ''
  };
}

function blankRow(): TranscriptRow {
  return {
    id: '', day: '', startMs: 0, durMs: 0, text: '', speaker: 0, spkName: '', spkScore: 0,
    at: 0, model: '', segments: ''
  };
}

function catColor(cat: string): Resource {
  if (cat === '待办' || cat === '约定') {
    return AppColors.primary;
  }
  if (cat === '寻物') {
    return AppColors.amber;
  }
  if (cat === '灵感') {
    return AppColors.violet;
  }
  if (cat === '关键信息' || cat === '知识') {
    return AppColors.blue;
  }
  return AppColors.sub;
}

function catBg(cat: string): Resource {
  if (cat === '待办' || cat === '约定') {
    return AppColors.primarySoft;
  }
  if (cat === '寻物') {
    return AppColors.amberSoft;
  }
  if (cat === '灵感') {
    return AppColors.violetSoft;
  }
  if (cat === '关键信息' || cat === '知识') {
    return AppColors.blueSoft;
  }
  return AppColors.cardSoft;
}

@Component
export struct ItemSheetHost {
  /** 返回键关闭请求：由 MainShell 递增，触发下滑淡出后再卸载（对齐原版 ModalBottomSheet）。 */
  @StorageProp('itemSheetCloseSeq') @Watch('onCloseReq') sheetCloseSeq: number = 0;
  @Prop @Watch('onReq') reqSeq: number = 0;
  @Prop day: string = '';
  @Prop content: string = '';
  /** 精确条目 id（手动待办是 m_时间_序号）；旧调用方不传时按 day+content 兜底。 */
  @Prop itemId: string = '';
  onClose: () => void = () => {};

  @State hasItem: boolean = false;
  @State item: TodoItem = blankTodo();
  @State merged: MergedEntry[] = [];
  @State hasSrc: boolean = false;
  @State srcText: string = '';
  @State srcSpk: string = '';
  @State srcAt: number = 0;
  @State srcEventFrom: number = 0;
  @State srcEventTo: number = 0;
  @State hasEvent: boolean = false;
  @State calId: number = 0;
  @State playing: boolean = false;
  @State panel: string = '';
  @State deleteArmed: boolean = false;

  @State editContent: string = '';
  @State editWho: string = '';
  @State editDay: string = '';
  @State editTime: string = '';
  @State editStrong: boolean = false;
  @State editNeedTime: boolean = false;
  @State editShowCal: boolean = false;
  @State editCalMonth: string = '';

  private deleteTimer: number = -1;
  private srcRow: TranscriptRow = blankRow();
  /** #235 抽屉动效（对齐原版 ModalBottomSheet）：遮罩淡入淡出 + 面板自下滑入滑出。 */
  @State sheetA: number = 0;
  @State sheetY: number = 900;
  private sheetTimer: number = -1;
  private sheetClosing: boolean = false;
  /** #236 子面板切换后回到顶部（对齐原版独立 EditItemSheet 每次从顶部打开）。 */
  private sheetScroller: Scroller = new Scroller();

  aboutToAppear(): void {
    this.loadData();
    this.sheetA = 0;
    this.sheetY = 900;
    this.sheetTimer = setTimeout(() => {
      this.sheetTimer = -1;
      if (this.sheetClosing) {
        return;
      }
      this.getUIContext().animateTo(AppMotion.sheetInParam(), () => {
        this.sheetA = 1;
        this.sheetY = 0;
      });
    }, 16);
  }

  aboutToDisappear(): void {
    if (this.sheetTimer >= 0) {
      clearTimeout(this.sheetTimer);
      this.sheetTimer = -1;
    }
    if (this.deleteTimer >= 0) {
      clearTimeout(this.deleteTimer);
      this.deleteTimer = -1;
    }
    if (this.playing) {
      Player.stop();
    }
  }

  /** 返回键关抽屉：走下滑淡出后再卸载（子面板返回仍由 MainShell 直接回主视图）。 */
  onCloseReq(): void {
    this.closeAnimated();
  }

  /** 带动效关闭：先下滑淡出，再通知壳卸载抽屉。 */
  private closeAnimated(): void {
    if (this.sheetClosing) {
      return;
    }
    this.sheetClosing = true;
    if (this.playing) {
      this.playing = false;
      Player.stop();
    }
    if (this.sheetTimer >= 0) {
      clearTimeout(this.sheetTimer);
      this.sheetTimer = -1;
    }
    this.getUIContext().animateTo(AppMotion.sheetOutParam(), () => {
      this.sheetA = 0;
      this.sheetY = 900;
    });
    this.sheetTimer = setTimeout(() => {
      this.sheetTimer = -1;
      this.onClose();
    }, AppMotion.SHEET_OUT_MS + 10);
  }

  private setPanel(p: string): void {
    this.panel = p;
    ItemSheetStore.setPanel(p);
    if (p !== '') {
      try {
        this.sheetScroller.scrollEdge(Edge.Top);
      } catch (e) {
      }
    }
  }

  onReq(): void {
    if (this.playing) {
      Player.stop();
    }
    this.playing = false;
    this.deleteArmed = false;
    this.panel = '';
    this.loadData();
    const req = ItemSheetStore.peek();
    if (req !== null && req.panel === 'edit') {
      this.beginEdit(false);
    }
  }

  private loadData(): void {
    const ctx: common.UIAbilityContext = getContext(this) as common.UIAbilityContext;
    this.hasItem = false;
    this.merged = [];
    this.hasSrc = false;
    this.srcText = '';
    this.srcSpk = '';
    this.srcAt = 0;
    this.hasEvent = false;
    this.srcEventFrom = 0;
    this.srcEventTo = 0;

    const id: string = MemoryStore.todoId(this.day, this.content);
    let found: TodoItem = blankTodo();
    let got: boolean = false;
    try {
      const all: TodoItem[] = MemoryStore.listTodos(ctx, true);
      for (let i = 0; i < all.length; i++) {
        if (all[i].id === id) {
          found = all[i];
          got = true;
          break;
        }
      }
      if (!got) {
        // 手动待办的 id 是 m_时间_序号，不能靠「day|content」反推：优先按调用方传的 id，再按同天同文兜底。
        for (let i = 0; i < all.length; i++) {
          const m: TodoItem = all[i];
          if (!m.manual) {
            continue;
          }
          if ((this.itemId !== '' && m.id === this.itemId) ||
            (m.day === this.day && m.content === this.content)) {
            found = m;
            got = true;
            break;
          }
        }
      }
      if (!got) {
        const pend: TodoItem[] = MemoryStore.pendingTodos(ctx, 0);
        for (let i = 0; i < pend.length; i++) {
          if (pend[i].id === id) {
            found = pend[i];
            got = true;
            break;
          }
        }
      }
    } catch (e) {
      log('item_sheet_todo_err', `${e}`);
    }
    if (!got) {
      // 非待办类提取项（灵感/寻物/笔记…）：从当天整理结果里拼出只读形态
      try {
        const dg: DigestResult = MemoryStore.loadDay(ctx, this.day);
        for (let i = 0; i < dg.items.length; i++) {
          if (dg.items[i].content === this.content) {
            const it: DigestItem = dg.items[i];
            found = {
              id: id, day: this.day, category: it.category, kind: it.kind, content: it.content,
              due: it.due, who: it.who, done: false, manual: false, pending: false, strong: false,
              createdAt: 0, doneDay: '', doneHint: '', mergedCount: 0,
              srcRowId: it.rowId !== undefined ? it.rowId : ''
            };
            got = true;
            break;
          }
        }
      } catch (e) {
        log('item_sheet_digest_err', `${e}`);
      }
    }
    if (!got) {
      return;
    }
    this.hasItem = true;
    this.item = found;
    const linkId: string = got && found.id !== '' ? found.id : id;
    this.calId = PhoneCalendar.eventOf(ctx, linkId);
    try {
      this.merged = MemoryStore.mergedEntries(ctx, linkId);
    } catch (e) {
      this.merged = [];
    }
    if (!found.manual) {
      try {
        // 旧归档 items 里可能没有 rowId（只有当天 digest 里带），先按内容回查 digest 补一遍，避免误报“原话已删除”。
        let srcId: string = found.srcRowId;
        if (srcId === '') {
          try {
            const dgSrc: DigestResult = MemoryStore.loadDay(ctx, this.day);
            for (let i = 0; i < dgSrc.items.length; i++) {
              const di: DigestItem = dgSrc.items[i];
              if (di.content === found.content && di.rowId !== undefined && di.rowId !== '') {
                srcId = di.rowId;
                break;
              }
            }
          } catch (e) {
          }
        }
        const r: TranscriptRow | undefined = Origin.resolve(ctx, this.day, srcId, found.content);
        if (r !== undefined) {
          this.hasSrc = true;
          this.srcRow = r;
          this.srcText = r.text;
          const nm: string = r.spkName !== undefined && r.spkName !== null ? r.spkName.trim() : '';
          this.srcSpk = nm !== '' ? nm : `说话人${r.speaker + 1}`;
          this.srcAt = r.startMs;
          // 找这句落在哪件事里，给「查看那件事」
          const rows: TranscriptRow[] = Origin.rowsOf(ctx, this.day);
          let lineNo: number = 0;
          for (let i = 0; i < rows.length; i++) {
            if (rows[i].id === r.id) {
              lineNo = i + 1;
              break;
            }
          }
          if (lineNo > 0) {
            const dg: DigestResult = MemoryStore.loadDay(ctx, this.day);
            for (let i = 0; i < dg.events.length; i++) {
              const e: DigestEvent = dg.events[i];
              if (e.from > 0 && e.to >= e.from && lineNo >= e.from && lineNo <= e.to) {
                this.hasEvent = true;
                this.srcEventFrom = e.from;
                this.srcEventTo = e.to;
                break;
              }
            }
          }
        }
      } catch (e) {
        log('item_sheet_src_err', `${e}`);
      }
    }
  }

  private isTask(it: TodoItem): boolean {
    return it.category === '待办' || it.category === '约定' || it.category === '备忘' || it.kind === '我要做';
  }

  private togglePlay(): void {
    if (this.playing) {
      this.playing = false;
      Player.stop();
      return;
    }
    if (!this.hasSrc) {
      return;
    }
    const ctx: common.UIAbilityContext = getContext(this) as common.UIAbilityContext;
    const path: string = SegmentStore.findSegment(ctx, this.srcRow);
    if (path === '') {
      promptAction.showToast({ message: '这句的原声已清理，文字还在' });
      return;
    }
    this.playing = true;
    Player.play({
      path: path,
      onEnded: () => {
        this.playing = false;
      },
      onNotice: (text: string) => {
        this.playing = false;
        promptAction.showToast({ message: text });
      }
    }).then((ok: boolean) => {
      if (!ok) {
        this.playing = false;
      }
    });
  }

  private accept(): void {
    const ctx = getContext(this) as common.UIAbilityContext;
    MemoryStore.acceptTodo(ctx, this.item.id);
    this.afterChange('已加入未完成');
    this.closeAnimated();
  }

  private ignore(): void {
    const ctx = getContext(this) as common.UIAbilityContext;
    MemoryStore.ignoreTodo(ctx, this.item.id);
    this.afterChange('已忽略，提取项还在');
    this.closeAnimated();
  }

  private afterChange(msg: string): void {
    const ctx = getContext(this) as common.UIAbilityContext;
    Reminders.sync(ctx).catch((e: Error) => {
      log('item_sheet_reminder_err', e.message);
    });
    PhoneCalendar.syncStrong(ctx, MemoryStore.listTodos(ctx, false), false, Reminders.cooling(ctx))
      .catch((e: Error) => {
        log('item_sheet_cal_err', e.message);
      });
    promptAction.showToast({ message: msg });
    this.loadData();
  }

  private armDelete(): void {
    if (this.deleteArmed) {
      this.doDelete();
      return;
    }
    this.deleteArmed = true;
    this.deleteTimer = setTimeout(() => {
      this.deleteArmed = false;
      this.deleteTimer = -1;
    }, 3000);
  }

  private doDelete(): void {
    if (this.deleteTimer >= 0) {
      clearTimeout(this.deleteTimer);
      this.deleteTimer = -1;
    }
    this.deleteArmed = false;
    const ctx = getContext(this) as common.UIAbilityContext;
    if (this.item.manual) {
      MemoryStore.remove(ctx, this.item.id);
    } else {
      MemoryStore.deleteItem(ctx, this.day, this.item.content);
    }
    Reminders.sync(ctx).catch((e: Error) => {
      log('item_sheet_del_rem_err', e.message);
    });
    PhoneCalendar.remove(ctx, this.item.id).catch((e: Error) => {
      log('item_sheet_del_cal_err', e.message);
    });
    log('item_sheet_delete', `${this.day}:ok`);
    promptAction.showToast({ message: '已删除' });
    this.closeAnimated();
  }

  private unmerge(): void {
    const ctx = getContext(this) as common.UIAbilityContext;
    MemoryStore.unmergeTodo(ctx, this.item.id);
    promptAction.showToast({ message: '已拆回原来的几条' });
    this.loadData();
  }

  private toggleStrong(): void {
    const ctx = getContext(this) as common.UIAbilityContext;
    if (!this.item.strong && !hasClock(this.item.due)) {
      promptAction.showToast({ message: '强提醒要具体到几点，先补上时间' });
      this.beginEdit(true);
      return;
    }
    const on: boolean = !this.item.strong;
    MemoryStore.setStrong(ctx, this.item.id, on);
    if (on && this.item.pending) {
      MemoryStore.acceptTodo(ctx, this.item.id);
    }
    this.afterChange(on ? '强提醒已开：到点响铃震动' : '已关掉强提醒');
  }

  private async toggleCalendar(): Promise<void> {
    const ctx = getContext(this) as common.UIAbilityContext;
    if (this.calId !== 0) {
      const ok: boolean = await PhoneCalendar.remove(ctx, this.item.id);
      if (ok) {
        this.calId = 0;
      }
      promptAction.showToast({ message: ok ? '已从手机日历移掉' : '手机上没找到这条日程' });
      return;
    }
    if (this.item.due.trim() === '') {
      promptAction.showToast({ message: '先定个日子再排进日历' });
      this.beginEdit(false);
      return;
    }
    const id: number = await PhoneCalendar.add(ctx, this.item.id, this.item.content, this.item.due, this.item.who);
    if (id !== 0) {
      this.calId = id;
      promptAction.showToast({ message: '已加到手机日历' });
    } else if (!PhoneCalendar.hasPerm()) {
      promptAction.showToast({ message: '没拿到日历权限，日程没加' });
    } else {
      promptAction.showToast({ message: '加到日历失败，稍后再试' });
    }
  }

  private viewEvent(): void {
    if (!this.hasEvent) {
      return;
    }
    const d: string = this.day;
    const f: number = this.srcEventFrom;
    const t: number = this.srcEventTo;
    ItemSheetStore.close();
    setTimeout(() => {
      EventSheetStore.open(d, f, t);
    }, 40);
  }

  // ---------- 编辑 ----------

  private beginEdit(needTime: boolean): void {
    this.editContent = this.item.content;
    this.editWho = this.item.who;
    const raw: string = this.item.due.trim();
    this.editDay = raw.length >= 10 ? raw.substring(0, 10) : '';
    this.editTime = hasClock(raw) ? raw.substring(11, 16) : (needTime ? '09:00' : '');
    this.editStrong = this.item.strong;
    this.editNeedTime = needTime || (this.item.strong && this.editTime !== '');
    this.editShowCal = false;
    this.editCalMonth = this.editDay !== '' ? this.editDay.substring(0, 7) : todayStr().substring(0, 7);
    this.setPanel('edit');
  }

  private pickEditDay(): void {
    const today: Date = new Date();
    const self = this;
    DatePickerDialog.show({
      start: new Date(2024, 0, 1),
      end: new Date(2035, 11, 31),
      selected: self.editDay !== '' ? new Date(parseInt(self.editDay.substring(0, 4), 10),
        parseInt(self.editDay.substring(5, 7), 10) - 1, parseInt(self.editDay.substring(8, 10), 10)) : today,
      onAccept: (v: DatePickerResult) => {
        const y: number = v.year !== undefined ? v.year : today.getFullYear();
        const m: number = v.month !== undefined ? v.month : today.getMonth();
        const d: number = v.day !== undefined ? v.day : today.getDate();
        self.editDay = `${y}-${pad2(m + 1)}-${pad2(d)}`;
        self.editShowCal = false;
        if (self.editStrong && self.editTime === '') {
          self.editTime = '09:00';
        }
      }
    });
  }

  private pickEditTime(): void {
    const self = this;
    const hm: string = self.editTime !== '' ? self.editTime : '09:00';
    const hh: number = parseInt(hm.substring(0, 2), 10);
    const mm: number = parseInt(hm.substring(3, 5), 10);
    TimePickerDialog.show({
      selected: new Date(2026, 0, 1, hh, mm),
      useMilitaryTime: true,
      onAccept: (v: TimePickerResult) => {
        self.editTime = `${pad2(v.hour)}:${pad2(v.minute)}`;
        if (self.editDay === '') {
          self.editDay = todayStr();
        }
      }
    });
  }

  private saveEdit(): void {
    const content: string = this.editContent.trim();
    if (content === '') {
      promptAction.showToast({ message: '内容不能为空' });
      return;
    }
    if (this.editTime !== '' && this.editDay === '') {
      promptAction.showToast({ message: '先选个日子' });
      return;
    }
    if (this.editStrong && (this.editDay === '' || this.editTime === '')) {
      promptAction.showToast({ message: '强提醒需要具体的日期和时间' });
      return;
    }
    const due: string = this.editDay === '' ? '' : (this.editTime === '' ? this.editDay : `${this.editDay} ${this.editTime}`);
    const who: string = this.editWho.trim();
    const ctx = getContext(this) as common.UIAbilityContext;
    const old: TodoItem = this.item;
    let targetId: string = MemoryStore.todoId(this.day, content);
    if (this.isTask(old)) {
      const saved: TodoItem = MemoryStore.editTodo(ctx, old, content, due, who, old.category);
      targetId = saved.id;
    } else {
      const next: DigestItem = {
        category: old.category, kind: old.kind, content: content, due: due, who: who, rowId: old.srcRowId
      };
      MemoryStore.updateItem(ctx, this.day, old.content, next);
    }
    if (this.editStrong) {
      MemoryStore.setStrong(ctx, targetId, true);
      if (old.strong && old.id !== targetId) {
        MemoryStore.setStrong(ctx, old.id, false);
      }
    } else {
      MemoryStore.setStrong(ctx, targetId, false);
    }
    const nextContent: string = content;
    this.setPanel('');
    Reminders.sync(ctx).catch((e: Error) => {
      log('item_sheet_edit_rem_err', e.message);
    });
    PhoneCalendar.syncStrong(ctx, MemoryStore.listTodos(ctx, false), false, Reminders.cooling(ctx))
      .catch((e: Error) => {
        log('item_sheet_edit_cal_err', e.message);
      });
    promptAction.showToast({ message: '已保存' });
    log('item_sheet_edit', `${this.day}:ok`);
    // 内容改了 id 跟着变，重新按新内容（手动待办按原 id）加载
    ItemSheetStore.open(this.day, nextContent, targetId);
  }

  private formatDue(due: string): string {
    const s: string = due.trim();
    if (s === '') {
      return '';
    }
    if (s.length >= 16) {
      return `${s.substring(5, 7)}月${s.substring(8, 10)}日 ${s.substring(11, 16)}`;
    }
    if (s.length >= 10) {
      return `${s.substring(5, 7)}月${s.substring(8, 10)}日`;
    }
    return s;
  }

  // ---------- UI ----------

  @Builder
  sourceCard() {
    Column({ space: 8 }) {
      Text(this.item.manual ? '手动添加' : '依据的原话').fontSize(11).fontWeight(FontWeight.Medium)
        .fontColor(AppColors.faint).width('100%')
      if (this.hasSrc) {
        Column({ space: 8 }) {
          Row({ space: 8 }) {
            Text(`${mdDate(this.srcAt)} ${clock(this.srcAt)} · ${this.srcSpk}`).fontSize(11).fontColor(AppColors.faint)
              .layoutWeight(1).maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
            Text(this.playing ? '■ 停止' : '▶ 听原声').fontSize(11).fontWeight(FontWeight.Medium)
              .fontColor(AppColors.primary).backgroundColor(AppColors.primarySoft)
              .padding({ left: 9, right: 9, top: 4, bottom: 4 }).borderRadius(12)
              .onClick(() => {
                this.togglePlay();
              })
          }.width('100%').alignItems(VerticalAlign.Center)
          Text(`“${this.srcText}”`).fontSize(14).fontColor(AppColors.text).lineHeight(21).width('100%')
        }
        .width('100%').padding(14).backgroundColor(AppColors.card).borderRadius(16)
        .alignItems(HorizontalAlign.Start)
      } else if (this.item.manual) {
        Column({ space: 4 }) {
          Text(this.item.createdAt > 0 ? `${mdDate(this.item.createdAt)} ${clock(this.item.createdAt)}` : '没有原话出处')
            .fontSize(11).fontColor(AppColors.faint).width('100%')
          Text(`“${this.item.content}”`).fontSize(14).fontColor(AppColors.text).lineHeight(21).width('100%')
        }.width('100%').padding(14).backgroundColor(AppColors.card).borderRadius(16)
          .alignItems(HorizontalAlign.Start)
      } else {
        Text('没有找到对应的原话（可能已删除）').fontSize(13).fontColor(AppColors.faint)
          .width('100%').padding({ left: 14, right: 14, top: 16, bottom: 16 })
          .backgroundColor(AppColors.card).borderRadius(16)
      }
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder
  mergedSection() {
    if (this.merged.length > 0) {
      Column({ space: 8 }) {
        Row({ space: 6 }) {
          Text(`还说过 ${this.merged.length} 次`).fontSize(11).fontWeight(FontWeight.Medium).fontColor(AppColors.faint)
          Blank()
          Text('拆开').fontSize(11).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
            .padding({ left: 10, right: 10, top: 4, bottom: 4 }).backgroundColor(AppColors.primarySoft).borderRadius(11)
            .onClick(() => {
              this.unmerge();
            })
        }.width('100%').alignItems(VerticalAlign.Center)
        Column() {
          ForEach(this.merged, (m: MergedEntry, i: number) => {
            Column({ space: 2 }) {
              Text(m.day).fontSize(10).fontColor(AppColors.faint).width('100%')
              Text(m.content).fontSize(14).fontColor(AppColors.text).lineHeight(20).width('100%')
              if (m.due !== '' || m.who !== '') {
                Text(`${m.due !== '' ? this.formatDue(m.due) : ''}${m.due !== '' && m.who !== '' ? ' · ' : ''}${m.who}`)
                  .fontSize(10).fontColor(AppColors.faint).width('100%')
              }
            }.width('100%').padding({ left: 14, right: 14, top: 10, bottom: 10 })
              .alignItems(HorizontalAlign.Start)
            if (i !== this.merged.length - 1) {
              Divider().color(AppColors.line).strokeWidth(0.5).margin({ left: 14 })
            }
          }, (m: MergedEntry, i: number) => `mg_${m.id}_${i}`)
        }.width('100%').backgroundColor(AppColors.card).borderRadius(16)
        Text(!this.isTask(this.item) ? '意思很像的想法会自动并成一条。并错了就点“拆开”，以后不会再并。' : '可以单独拆开一条待办。')
          .fontSize(10).fontColor(AppColors.faint).width('100%').padding({ left: 4 })
      }.width('100%').alignItems(HorizontalAlign.Start)
    }
  }

  @Builder
  mainView() {
    Column() {
      Row({ space: 8 }) {
        Text(this.item.category !== '' ? this.item.category : '提取项')
          .fontSize(11).fontWeight(FontWeight.Medium)
          .fontColor(catColor(this.item.category)).backgroundColor(catBg(this.item.category))
          .padding({ left: 8, right: 8, top: 3, bottom: 3 }).borderRadius(10)
        if (this.item.pending) {
          Text('待确认').fontSize(10).fontColor(AppColors.amber)
            .backgroundColor(AppColors.amberSoft).padding({ left: 7, right: 7, top: 2, bottom: 2 }).borderRadius(9)
        }
        if (this.item.done) {
          Text('已完成').fontSize(10).fontColor(AppColors.success)
            .backgroundColor(AppColors.successSoft).padding({ left: 7, right: 7, top: 2, bottom: 2 }).borderRadius(9)
        }
        Blank()
      }.width('100%')
      Text(this.item.content).fontSize(20).fontWeight(FontWeight.Bold)
        .fontColor(this.item.done ? AppColors.faint : AppColors.text)
        .decoration({ type: this.item.done ? TextDecorationType.LineThrough : TextDecorationType.None })
        .lineHeight(28).width('100%').padding({ top: 10, bottom: 6 })

      if (this.item.doneHint !== '') {
        Column({ space: 4 }) {
          Text('可能已经做完了').fontSize(14).fontWeight(FontWeight.Medium).fontColor(AppColors.success).width('100%')
          Text(this.item.doneHint).fontSize(13).fontColor(AppColors.sub).lineHeight(20).width('100%')
          Row({ space: 10 }) {
            Text('是，做完了').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.onAccent)
              .textAlign(TextAlign.Center).height(36).layoutWeight(1).backgroundColor(AppColors.primary).borderRadius(18)
              .onClick(() => {
                const ctx = getContext(this) as common.UIAbilityContext;
                MemoryStore.setDone(ctx, this.item.id, true, this.item.doneHint);
                this.afterChange('已标记完成');
              })
            Text('还没').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
              .textAlign(TextAlign.Center).height(36).layoutWeight(1).backgroundColor(AppColors.card).borderRadius(18)
              .onClick(() => {
                const ctx = getContext(this) as common.UIAbilityContext;
                MemoryStore.setDone(ctx, this.item.id, false, '');
                this.afterChange('');
              })
          }.width('100%').padding({ top: 6 })
        }.width('100%').padding(14).backgroundColor(AppColors.successSoft).borderRadius(16)
          .margin({ top: 6, bottom: 10 })
      }
      if (this.item.due !== '' || this.item.who !== '') {
        Column({ space: 0 }) {
          if (this.item.due !== '') {
            Row() {
              Text('时间').fontSize(14).fontColor(AppColors.sub).width(56)
              Text(this.formatDue(this.item.due)).fontSize(15).fontColor(AppColors.text).layoutWeight(1)
            }.width('100%').padding({ top: 10, bottom: 10 }).alignItems(VerticalAlign.Top)
          }
          if (this.item.due !== '' && this.item.who !== '') {
            Divider().color(AppColors.line).strokeWidth(0.5)
          }
          if (this.item.who !== '') {
            Row() {
              Text('谁').fontSize(14).fontColor(AppColors.sub).width(56)
              Text(this.item.who).fontSize(15).fontColor(AppColors.text).layoutWeight(1)
            }.width('100%').padding({ top: 10, bottom: 10 }).alignItems(VerticalAlign.Top)
          }
        }.width('100%').padding({ left: 16, right: 16, top: 2, bottom: 2 })
          .backgroundColor(AppColors.card).borderRadius(16).margin({ top: 6 })
      }
      if (this.isTask(this.item) && !this.item.done) {
        Row({ space: 8 }) {
          Column({ space: 1 }) {
            Text('强提醒').fontSize(14).fontColor(AppColors.text)
            Text(this.item.strong ? '到点响铃震动，直到回应' : '重要的事到点响铃震动').fontSize(10)
              .fontColor(AppColors.faint)
          }.layoutWeight(1).alignItems(HorizontalAlign.Start)
          Toggle({ type: ToggleType.Switch, isOn: this.item.strong })
            .selectedColor(AppColors.primary)
            .width(50).height(30)
            .onChange(() => {
            })
            .onClick(() => {
              this.toggleStrong();
            })
        }.width('100%').padding({ left: 14, right: 12, top: 10, bottom: 10 })
          .backgroundColor(AppColors.card).borderRadius(16).margin({ top: 10 })
      }
      Column() {
        this.sourceCard()
      }.width('100%').margin({ top: 16 })
      Column() {
        this.mergedSection()
      }.width('100%').margin({ top: 14 })

      Column({ space: 10 }) {
        if (this.item.pending) {
          Row({ space: 10 }) {
            Text('接受').fontSize(14).fontWeight(FontWeight.Medium).fontColor(AppColors.onAccent)
              .textAlign(TextAlign.Center).height(44).layoutWeight(1)
              .backgroundColor(AppColors.primary).borderRadius(22)
              .onClick(() => {
                this.accept();
              })
            Text('忽略').fontSize(14).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
              .textAlign(TextAlign.Center).height(44).layoutWeight(1)
              .backgroundColor(AppColors.card).borderRadius(22)
              .onClick(() => {
                this.ignore();
              })
          }.width('100%')
        }
        if (this.isTask(this.item) && !this.item.done) {
          Text(this.calId !== 0 ? '📅 已在日历 · 移掉' : (this.item.due.trim() !== '' ? '📅 加到手机日历' : '📅 选日子后加到手机日历'))
            .fontSize(14).fontWeight(FontWeight.Medium)
            .fontColor(this.calId !== 0 ? AppColors.sub : AppColors.primary)
            .textAlign(TextAlign.Center).height(44).width('100%')
            .backgroundColor(this.calId !== 0 ? AppColors.card : AppColors.primarySoft).borderRadius(22)
            .onClick(() => {
              this.toggleCalendar();
            })
        }
        Row({ space: 10 }) {
          Text('编辑').fontSize(14).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
            .textAlign(TextAlign.Center).height(44).layoutWeight(1)
            .backgroundColor(AppColors.card).borderRadius(22)
            .onClick(() => {
              this.beginEdit(false);
            })
          if (this.hasEvent) {
            Text('查看来源').fontSize(14).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
              .textAlign(TextAlign.Center).height(44).layoutWeight(1)
              .backgroundColor(AppColors.card).borderRadius(22)
              .onClick(() => {
                this.viewEvent();
              })
          }
          Text(this.deleteArmed ? '确认删除' : '删除').fontSize(14).fontWeight(FontWeight.Medium)
            .fontColor(this.deleteArmed ? AppColors.onAccent : AppColors.danger)
            .textAlign(TextAlign.Center).height(44).layoutWeight(1)
            .backgroundColor(this.deleteArmed ? AppColors.danger : AppColors.dangerSoft).borderRadius(22)
            .onClick(() => {
              this.armDelete();
            })
        }.width('100%')
        Text('删除只删这一条，那件事和原话都还在。').fontSize(10).fontColor(AppColors.faint)
          .width('100%').textAlign(TextAlign.Center)
      }.width('100%').margin({ top: 22 })
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder
  chip(label: string, on: boolean, tap: () => void) {
    Text(label).fontSize(12).fontWeight(on ? FontWeight.Medium : FontWeight.Normal)
      .fontColor(on ? AppColors.onSelected : AppColors.sub)
      .backgroundColor(on ? AppColors.selected : AppColors.cardSoft)
      .padding({ left: 12, right: 12, top: 7, bottom: 7 }).borderRadius(15)
      .onClick(tap)
  }

  @Builder
  editView() {
    Column() {
      Row({ space: 8 }) {
        Text('编辑条目').fontSize(20).fontWeight(FontWeight.Bold).fontColor(AppColors.text).layoutWeight(1)
        Text('取消').fontSize(13).fontColor(AppColors.sub)
          .padding({ left: 10, right: 4, top: 4, bottom: 4 })
          .onClick(() => {
            this.setPanel('');
          })
      }.width('100%').alignItems(VerticalAlign.Center)
      Text('改完只影响这一条；原话不会被改。').fontSize(12).fontColor(AppColors.faint)
        .width('100%').padding({ top: 4, bottom: 8 })
      Text('内容').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
        .width('100%').padding({ top: 8, bottom: 5 })
      TextArea({ text: this.editContent, placeholder: '要做什么' })
        .fontSize(14).fontColor(AppColors.text).placeholderColor(AppColors.faint)
        .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(12).height(76).width('100%')
        .onChange((v: string) => {
          this.editContent = v.substring(0, 200);
        })
      Text('谁（可空）').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
        .width('100%').padding({ top: 10, bottom: 5 })
      TextInput({ text: this.editWho, placeholder: '比如：某人' })
        .fontSize(14).fontColor(AppColors.text).placeholderColor(AppColors.faint)
        .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(12).height(42).width('100%')
        .onChange((v: string) => {
          this.editWho = v.substring(0, 20);
        })
      if (this.isTask(this.item)) {
        Text('什么时候').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
          .width('100%').padding({ top: 10, bottom: 5 })
        Flex({ wrap: FlexWrap.Wrap }) {
          this.chip('不定', this.editDay === '' && this.editTime === '', () => {
            this.editDay = '';
            this.editTime = '';
            this.editShowCal = false;
            if (this.editStrong) {
              this.editStrong = false;
            }
          })
          this.chip('今天', this.editDay === todayStr(), () => {
            this.editDay = todayStr();
            if (this.editStrong && this.editTime === '') {
              this.editTime = '09:00';
            }
          })
          this.chip('明天', this.editDay === addDays(todayStr(), 1), () => {
            this.editDay = addDays(todayStr(), 1);
            if (this.editStrong && this.editTime === '') {
              this.editTime = '09:00';
            }
          })
          this.chip('后天', this.editDay === addDays(todayStr(), 2), () => {
            this.editDay = addDays(todayStr(), 2);
            if (this.editStrong && this.editTime === '') {
              this.editTime = '09:00';
            }
          })
          this.chip('选日期…', this.editDay !== '' && this.editDay !== todayStr() &&
            this.editDay !== addDays(todayStr(), 1) && this.editDay !== addDays(todayStr(), 2), () => {
            this.pickEditDay();
          })
        }.width('100%')
        if (this.editDay !== '') {
          Row({ space: 8 }) {
            Text(`日期：${this.editDay}`).fontSize(12).fontColor(AppColors.text)
              .padding({ left: 10, right: 10, top: 6, bottom: 6 }).backgroundColor(AppColors.card).borderRadius(12)
              .onClick(() => {
                this.pickEditDay();
              })
            Text(this.editTime !== '' ? `时间：${this.editTime}` : '加时间…').fontSize(12)
              .fontColor(this.editTime !== '' ? AppColors.primary : AppColors.sub)
              .padding({ left: 10, right: 10, top: 6, bottom: 6 }).backgroundColor(AppColors.card).borderRadius(12)
              .onClick(() => {
                this.pickEditTime();
              })
            if (this.editTime !== '') {
              Text('清时间').fontSize(11).fontColor(AppColors.faint).padding(6)
                .onClick(() => {
                  if (this.editStrong) {
                    promptAction.showToast({ message: '强提醒需要时间，先关掉强提醒' });
                    return;
                  }
                  this.editTime = '';
                })
            }
          }.width('100%').padding({ top: 8 })
        }
        Row({ space: 8 }) {
          Column({ space: 1 }) {
            Text('强提醒').fontSize(13).fontColor(AppColors.text)
            Text(this.editStrong ? '到点响铃震动，需要具体到几点' : '打开后到点响铃震动（时间要具体到几点）')
              .fontSize(10).fontColor(AppColors.faint)
          }.layoutWeight(1).alignItems(HorizontalAlign.Start)
          Toggle({ type: ToggleType.Switch, isOn: this.editStrong })
            .selectedColor(AppColors.primary)
            .width(50).height(30)
            .onChange((on: boolean) => {
              this.editStrong = on;
              if (on) {
                this.editNeedTime = true;
                if (this.editDay === '') {
                  this.editDay = todayStr();
                }
                if (this.editTime === '') {
                  this.editTime = '09:00';
                }
              }
            })
        }.width('100%').padding({ top: 12 })
      }
      Button('保存').width('100%').height(44).fontSize(15).fontWeight(FontWeight.Medium)
        .backgroundColor(this.editContent.trim() !== '' ? AppColors.primary : AppColors.cardSoft)
        .fontColor(this.editContent.trim() !== '' ? AppColors.onAccent : AppColors.faint)
        .borderRadius(22).margin({ top: 18 })
        .onClick(() => {
          this.saveEdit();
        })
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  build() {
    Stack({ alignContent: Alignment.Bottom }) {
      Column()
        .width('100%').height('100%').backgroundColor('#99000000')
        .opacity(this.sheetA)
        .onClick(() => {
          this.closeAnimated();
        })
      Column() {
        Row() {
          Row().width(36).height(5).borderRadius(3).backgroundColor(AppColors.line)
        }.width('100%').justifyContent(FlexAlign.Center).padding({ top: 10, bottom: 8 })
        Scroll(this.sheetScroller) {
          Column() {
            Stack({ alignContent: Alignment.TopStart }) {
              if (this.panel === 'edit') {
                Column() { this.editView() }
                  .width('100%').alignItems(HorizontalAlign.Start).transition(AppMotion.panelEffect())
              } else if (this.hasItem) {
                Column() { this.mainView() }
                  .width('100%').alignItems(HorizontalAlign.Start).transition(AppMotion.panelEffect())
              } else {
                Column() {
                  Text('这条已经不在了').fontSize(14).fontColor(AppColors.faint).width('100%').padding({ top: 24, bottom: 24 })
                    .textAlign(TextAlign.Center)
                }.width('100%').transition(AppMotion.panelEffect())
              }
            }
            .width('100%')
            Row().height(30)
          }.width('100%').padding({ left: 20, right: 20, top: 4 }).alignItems(HorizontalAlign.Start)
        }
        .constraintSize({ maxHeight: '100%' }).width('100%').scrollBar(BarState.Off).align(Alignment.Top)
      }
      .width('100%').backgroundColor(AppColors.bg)
      .constraintSize({ maxHeight: '88%' })
      .borderRadius({ topLeft: 26, topRight: 26 })
      .translate({ y: this.sheetY })
      .onClick(() => {
      })
    }
    .width('100%').height('100%')
  }
}
