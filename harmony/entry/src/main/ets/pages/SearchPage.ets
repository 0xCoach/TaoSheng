/**
 * 搜索记录页（对齐原版 `ui/today/RecordSearchSheet.kt`）。
 *
 * 原版是一个底部面板：输入框 + 类别胶囊（带计数）+ 时间胶囊（全部/7 天/30 天/自选）
 * + 「全部」按类别各给 3 条并带「查看全部」+ 单类按天分组、滑到底接着加载 + 关键词高亮。
 * 鸿蒙这边是独立页面（面板做不了长列表分页），排版口径照原版。
 */
import { router } from '@kit.ArkUI';
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { AppColors, AppHeader, AppMetrics, EmptyState, StatusPill } from '../common/AppUi';
import { ShellNav, ShellParams } from '../common/ShellNav';
import { RecordSearch, SearchHit, SearchPage as HitPage, SearchRules, SearchHistory, SearchWindow,
  HighlightPart, KindLabel, KINDS, KIND_ALL, KIND_LINE, KIND_EVENT, KIND_TODO, KIND_MEMORY,
  SRC_REVIEW, SRC_THING, SRC_THING_REC, SRC_TOPIC, windowAll, windowRecent, windowCustom } from '../core/RecordSearch';
import { MemoryStore, TodoItem } from '../core/MemoryStore';
import { Things, ThingView } from '../core/Things';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

/** 一天的命中分组（单类视图按天分组用）。 */
interface HitGroup {
  day: string;
  hits: SearchHit[];
}

const OVERVIEW_ROWS: number = 3;
const PAGE_SIZE: number = 100;

@Entry
@Component
struct SearchPage {
  @State query: string = '';
  @State kind: string = KIND_ALL;
  /** 0=全部时间 1=最近 7 天 2=最近 30 天 3=自选 */
  @State rangeIdx: number = 0;
  @State fromDay: string = '';
  @State toDay: string = '';
  @State pages: HitPage[] = [];
  @State searching: boolean = false;
  @State recent: string[] = [];
  @State hint: string = '';
  @State rev: number = 0;
  /** 待办/记忆点开的就地详情（对齐原版 SearchDetail.Item：在搜索里看条目，不跳页面）。 */
  @State detail: SearchHit | undefined = undefined;
  @State detailMsg: string = '';
  /**
   * 详情层自己的两个状态位：命中快照（detail）是不会变的，而「待确认/已完成」会随手上动作变。
   * ArkUI 只重建读了变化的 @State 的那一块，所以这两个位必须单独用 @State 存，
   * 否则接受完、标完成后弹层还停在旧样子（实测就是卡在这里）。
   */
  @State detailPendingFlag: boolean = false;
  @State detailDoneFlag: boolean = false;
  /** 寻物命中的那样东西（'' = 记录还没归到东西上）。 */
  @State detailThingId: string = '';
  private offsets: Map<string, number> = new Map<string, number>();
  private debounce: number = -1;
  private keepTimer: number = -1;

  /** 弹层开着时先关弹层（对齐原版 bottom sheet），不要一按返回就把整页退掉。 */
  onBackPress(): boolean {
    if (this.detail !== undefined) {
      this.detail = undefined;
      this.detailMsg = '';
      this.rev++;
      return true;
    }
    return false;
  }

  aboutToAppear(): void {
    this.recent = SearchHistory.load(getContext() as common.UIAbilityContext);
    RecordSearch.invalidate();
    this.rev++;
  }

  aboutToDisappear(): void {
    if (this.debounce > 0) {
      clearTimeout(this.debounce);
      this.debounce = -1;
    }
    if (this.keepTimer > 0) {
      clearTimeout(this.keepTimer);
      this.keepTimer = -1;
    }
    // 语料是整库候选，页面走了就放开，别在后台一直占着。
    RecordSearch.invalidate();
  }

  private win(): SearchWindow {
    const now: number = Date.now();
    if (this.rangeIdx === 1) {
      return windowRecent(7, now);
    }
    if (this.rangeIdx === 2) {
      return windowRecent(30, now);
    }
    if (this.rangeIdx === 3 && this.fromDay !== '' && this.toDay !== '') {
      return windowCustom(this.fromDay, this.toDay);
    }
    return windowAll();
  }

  private words(): string[] {
    return SearchRules.words(this.query);
  }

  /**
   * 是否处于结果态（对齐原版卡 333）：有关键词，或选了非「全部时间」的时间窗。
   * 空词 + 全部时间时只显示搜索历史/引导，不整库列出。
   */
  private searchActive(): boolean {
    if (this.query.trim() !== '') {
      return true;
    }
    const w: SearchWindow = this.win();
    return w.fromMs > 0 || w.toMs > 0;
  }

  /** 结果为空时的说明：空词时间浏览与关键词无结果分开措辞（原版口径）。 */
  private emptyText(): string {
    const q: string = this.query.trim();
    if (q === '') {
      return '这段时间没有记录，可以换个时间段';
    }
    return this.hint !== '' ? this.hint : `没有找到“${q}”`;
  }

  private onQuery(v: string): void {
    this.query = v;
    this.offsets.clear();
    this.hint = '';
    if (this.debounce > 0) {
      clearTimeout(this.debounce);
      this.debounce = -1;
    }
    if (v.trim() === '') {
      // 空词但选了时间窗：立刻按时间段浏览；空词且全部时间才回到历史/引导。
      if (this.searchActive()) {
        this.run(false);
      } else {
        this.pages = [];
        this.rev++;
      }
      return;
    }
    // 原版也是「打字停 250ms 再查」，别每个字都扫一遍库。
    this.searching = true;
    this.rev++;
    this.debounce = setTimeout(() => {
      this.debounce = -1;
      this.run(false);
    }, 250);
  }

  private run(more: boolean): void {
    const ctx = getContext() as common.UIAbilityContext;
    const k: string = this.kind;
    const size: number = k === KIND_ALL ? OVERVIEW_ROWS : PAGE_SIZE;
    try {
      const out: HitPage[] = RecordSearch.searchAll(ctx, this.query, this.win(), size, this.offsets);
      if (more) {
        // 追加：把新一页接到同类已有列表后面
        const merged: HitPage[] = [];
        for (let i = 0; i < this.pages.length; i++) {
          const old: HitPage = this.pages[i];
          const fresh: HitPage | undefined = out.find((p: HitPage) => p.kind === old.kind);
          if (old.kind === k && fresh !== undefined) {
            merged.push({ kind: k, hits: old.hits.concat(fresh.hits), count: fresh.count, nextOffset: fresh.nextOffset });
          } else {
            merged.push(old);
          }
        }
        this.pages = merged;
      } else {
        this.pages = out;
      }
      this.searching = false;
      this.rev++;
      const total: number = RecordSearch.total(out);
      log('search_run', `${this.query}:${total}:${k === KIND_ALL ? 'all' : k}:r${this.rangeIdx}`);
      // 原版：有结果、且停住 1.5 秒才记一条，不记半截词。
      if (!more && total > 0) {
        if (this.keepTimer > 0) {
          clearTimeout(this.keepTimer);
        }
        this.keepTimer = setTimeout(() => {
          this.keepTimer = -1;
          if (this.query.trim() !== '') {
            this.recent = SearchHistory.add(getContext() as common.UIAbilityContext, this.query);
            this.rev++;
          }
        }, 1500);
      }
    } catch (e) {
      this.searching = false;
      this.hint = '搜索没有完成，请稍后再试';
      log('search_error', `${e}`);
      this.rev++;
    }
  }

  private pageOf(kind: string): HitPage {
    for (let i = 0; i < this.pages.length; i++) {
      if (this.pages[i].kind === kind) {
        return this.pages[i];
      }
    }
    return { kind: kind, hits: [], count: 0, nextOffset: -1 };
  }

  private totalCount(): number {
    return RecordSearch.total(this.pages);
  }

  private allEmpty(): boolean {
    for (let i = 0; i < this.pages.length; i++) {
      if (this.pages[i].hits.length > 0) {
        return false;
      }
    }
    return true;
  }

  private kindLabel(kind: string): string {
    for (let i = 0; i < KINDS.length; i++) {
      if (KINDS[i].kind === kind) {
        return KINDS[i].label;
      }
    }
    return '';
  }

  private groups(): HitGroup[] {
    const page: HitPage = this.pageOf(this.kind);
    const out: HitGroup[] = [];
    for (let i = 0; i < page.hits.length; i++) {
      const h: SearchHit = page.hits[i];
      const last: HitGroup | undefined = out.length > 0 ? out[out.length - 1] : undefined;
      if (last !== undefined && last.day === h.day) {
        last.hits.push(h);
      } else {
        const g: HitGroup = { day: h.day, hits: [h] };
        out.push(g);
      }
    }
    return out;
  }

  private dayLabel(day: string): string {
    const now: Date = new Date();
    const today: string = `${now.getFullYear()}-${pad2(now.getMonth() + 1)}-${pad2(now.getDate())}`;
    const y: Date = new Date(now.getTime() - 86400000);
    const yest: string = `${y.getFullYear()}-${pad2(y.getMonth() + 1)}-${pad2(y.getDate())}`;
    const prefix: string = day === today ? '今天 · ' : (day === yest ? '昨天 · ' : '');
    const yy: number = parseInt(day.substring(0, 4), 10);
    const mm: number = parseInt(day.substring(5, 7), 10);
    const dd: number = parseInt(day.substring(8, 10), 10);
    return `${prefix}${mm}月${dd}日${yy === now.getFullYear() ? '' : ` · ${yy}年`}`;
  }

  private rangeLabel(): string {
    // 只管「自选日期」这一颗胶囊的文字：别跟着 rangeIdx 变，否则切到 7 天时这颗也会写「最近 7 天」。
    if (this.fromDay !== '' && this.toDay !== '') {
      return `${this.fromDay.substring(5)}–${this.toDay.substring(5)}`;
    }
    return '自选日期';
  }

  private pickCustom(): void {
    const today: Date = new Date();
    const self = this;
    DatePickerDialog.show({
      start: new Date(2023, 0, 1),
      end: today,
      selected: self.fromDay !== '' ? self.dateOf(self.fromDay) : today,
      onAccept: (v: DatePickerResult) => {
        const fy: number = v.year !== undefined ? v.year : today.getFullYear();
        const fm: number = v.month !== undefined ? v.month : today.getMonth();
        const fd: number = v.day !== undefined ? v.day : today.getDate();
        const from: string = `${fy}-${pad2(fm + 1)}-${pad2(fd)}`;
        DatePickerDialog.show({
          start: self.dateOf(from),
          end: today,
          selected: self.toDay !== '' ? self.dateOf(self.toDay) : today,
          onAccept: (v2: DatePickerResult) => {
            const ty: number = v2.year !== undefined ? v2.year : today.getFullYear();
            const tm: number = v2.month !== undefined ? v2.month : today.getMonth();
            const td: number = v2.day !== undefined ? v2.day : today.getDate();
            const to: string = `${ty}-${pad2(tm + 1)}-${pad2(td)}`;
            if (to < from) {
              self.fromDay = to;
              self.toDay = from;
            } else {
              self.fromDay = from;
              self.toDay = to;
            }
            self.rangeIdx = 3;
            self.offsets.clear();
            if (self.searchActive()) {
              self.run(false);
            }
            self.rev++;
          }
        });
      }
    });
  }

  private dateOf(day: string): Date {
    return new Date(parseInt(day.substring(0, 4), 10), parseInt(day.substring(5, 7), 10) - 1,
      parseInt(day.substring(8, 10), 10));
  }

  /**
   * 点开一条（对齐原版 `openHit`）：
   * 对话回原文、事件回整理、每日回顾回那一天的回顾区；
   * 待办和记忆**就地看条目**——原版就是弹一个条目详情，不跳页面、也不直接进编辑态。
   */
  /**
   * #194 方案 B：搜索页是压在主壳 MainShell 上的子页；跳记忆/待办先排 ShellNav 请求切主壳页签，
   * 再 router.back 回到主壳，由常驻的 MemoryView 消费参数并定位（不再 push 一份 MemoryPage）。
   */
  private leaveTo(p: ShellParams): void {
    ShellNav.requestMemory(p);
    try {
      router.back();
    } catch (e) {
      router.replaceUrl({ url: 'pages/MainShell' });
    }
  }

  private openHit(h: SearchHit): void {
    SearchHistory.add(getContext() as common.UIAbilityContext, this.query);
    log('search_open', `${h.src}:${h.key}`);
    if (h.kind === KIND_LINE) {
      this.leaveTo({ day: h.day, goTab: 2, goRowId: h.rowId });
    } else if (h.kind === KIND_EVENT) {
      this.leaveTo({ day: h.day, goTab: 0, goEvent: h.eventFrom });
    } else if (h.kind === KIND_TODO || h.kind === KIND_MEMORY) {
      this.detail = h;
      this.detailMsg = '';
      // 状态位在开弹层时定一次，后面每次动作自己更新。
      const d: TodoItem | undefined = this.detailTodo();
      this.detailPendingFlag = d !== undefined && d.pending;
      this.detailDoneFlag = d !== undefined ? d.done : h.completed;
      this.rev++;
    } else if (h.src === SRC_REVIEW) {
      // 回顾卡在「文档」页签（tab=3）里，不能按整理页签去定位。
      this.leaveTo({ day: h.day, goTab: 3, goReview: 'true' });
    } else if (h.src === SRC_THING || h.src === SRC_THING_REC) {
      // 寻物：就地看这样东西现在在哪、有多少条经过（原版 SearchDetail.ThingCard → ThingSheet）。
      this.detail = h;
      this.detailMsg = '';
      this.detailThingId = h.thingId;
      this.detailPendingFlag = false;
      this.detailDoneFlag = false;
      this.rev++;
    } else if (h.src === SRC_TOPIC) {
      // 专题：切到记忆页的专题页签并直接打开这一场（原版 dismiss + TopicUi.openTopic = hit.id）。
      // 专题不是独立路由页，它是记忆页的最后一个页签（tab=5），带 openTopicId 过去。
      this.leaveTo({ goTab: 5, openTopicId: h.topicId });
    } else {
      this.leaveTo({ day: h.day, goTab: 0 });
    }
  }

  /** 详情层要用的原始条目：拿 due/who/状态；被合并或删掉就返回 undefined。 */
  private detailTodo(): TodoItem | undefined {
    if (this.detail === undefined) {
      return undefined;
    }
    const id: string = this.detail.todoId;
    if (id === '') {
      return undefined;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const list: TodoItem[] = MemoryStore.listTodos(ctx, true);
    for (let i = 0; i < list.length; i++) {
      if (list[i].id === id) {
        return list[i];
      }
    }
    // 搜索语料里也收着「还没接受」的条目（待确认），它们不在 listTodos 里；
    // 不补这一段，点开就报「已经不在待办里了」，用户看到的是假故障。
    const pend: TodoItem[] = MemoryStore.pendingTodos(ctx, 0);
    for (let i = 0; i < pend.length; i++) {
      if (pend[i].id === id) {
        return pend[i];
      }
    }
    return undefined;
  }

  /** 这条是不是「还没接受」的待确认条目（按钮口径跟着变）。 */
  private detailPending(): boolean {
    return this.detailPendingFlag;
  }

  /** 只有待办条目才有完成/接受这套动作；记忆条目只给「去这一天」。 */
  private detailIsTodo(): boolean {
    return this.detail !== undefined && this.detail.kind === KIND_TODO;
  }

  /** 寻物命中：弹层里给「打开寻物」，没有「去这一天」。 */
  private detailIsThing(): boolean {
    return this.detail !== undefined &&
      (this.detail.src === SRC_THING || this.detail.src === SRC_THING_REC);
  }

  private detailThingLine(): string {
    if (this.detailThingId === '') {
      return '还没归到哪样东西，去「寻物」确认一下';
    }
    const v: ThingView | undefined = Things.thing(getContext() as common.UIAbilityContext, this.detailThingId);
    if (v === undefined) {
      return '这样东西已经不在了';
    }
    return `${Things.statusLine(v)} · ${v.records} 条经过`;
  }

  private openThings(): void {
    this.leaveTo({ goTab: 4 });
  }

  /** 主按钮文案：未接受→接受；已完成→改回；其余→标记完成。 */
  private detailActionLabel(): string {
    if (this.detailPendingFlag) {
      return '接受这条';
    }
    return this.detailDoneFlag ? '改回未完成' : '标记完成';
  }

  private toggleDetailDone(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const t: TodoItem | undefined = this.detailTodo();
    if (t === undefined) {
      this.detailMsg = '这一条已经不在待办里了（可能被合并或删掉）';
      this.rev++;
      return;
    }
    if (t.pending) {
      // 待确认条目：这里做的事就是「接受」，接受后才进未完成待办。
      MemoryStore.acceptTodo(ctx, t.id);
      log('search_item_accept', t.id);
      this.detailMsg = '已接受，进到未完成待办里了';
      this.detailPendingFlag = false;
      this.detailDoneFlag = false;
      RecordSearch.invalidate();
      this.rev++;
      this.run(false);
      return;
    }
    const next: boolean = !t.done;
    MemoryStore.setDone(ctx, t.id, next, '搜索里手动');
    log('search_item_done', `${t.id}:${next}`);
    this.detailMsg = next ? '已标记完成' : '已改回未完成';
    this.detailDoneFlag = next;
    // 语料里那条的「已完成」要跟着变，不能等下次进页面
    RecordSearch.invalidate();
    this.run(false);
  }

  /**
   * 去这一天：把这条在待办页里原地改。
   * 不做「搜索里直接改内容」——待办页的编辑器只认当前屏里的条目，
   * 从搜索跳过去时那条常在「已过期」折叠组里，展开也看不见，
   * 等于把一个看不见的编辑框交给用户。原版 SearchDetail 也只给「看条目」。
   */
  private openDetailPage(): void {
    if (this.detail === undefined) {
      return;
    }
    const h: SearchHit = this.detail;
    // 必须在清掉 detail 之前问「这是不是待办」，否则永远拿到 false、待办也跳整理页签。
    const todo: boolean = this.detailIsTodo();
    this.detail = undefined;
    this.rev++;
    if (todo) {
      this.leaveTo({ day: h.day, goTab: 1 });
    } else {
      this.leaveTo({ day: h.day, goTab: 0 });
    }
  }

  @Builder
  capsule(label: string, count: number, on: boolean, onTap: () => void) {
    Row({ space: 4 }) {
      Text(label).fontSize(11).fontWeight(FontWeight.Medium)
        .fontColor(on ? AppColors.onAccent : AppColors.sub)
      if (count > 0) {
        Text(count > 100 ? '100+' : `${count}`).fontSize(9)
          .fontColor(on ? '#E8F5F2' : AppColors.faint)
      }
    }
    .padding({ left: 11, right: 11, top: 6, bottom: 6 })
    .backgroundColor(on ? AppColors.primary : AppColors.card)
    .borderRadius(14)
    .onClick(() => {
      onTap();
    })
  }

  @Builder
  kindRow() {
    Scroll() {
      Row({ space: 6 }) {
        this.capsule('全部', 0, this.kind === KIND_ALL, () => {
          this.kind = KIND_ALL;
          this.offsets.clear();
          if (this.searchActive()) {
            this.run(false);
          }
          this.rev++;
        })
        ForEach(KINDS, (k: KindLabel) => {
          // 像原版一样：没命中的类别先藏起来，少点干扰；当前选中的那个始终在。
          if (this.pageOf(k.kind).count > 0 || this.kind === k.kind) {
            this.capsule(k.label, this.pageOf(k.kind).count, this.kind === k.kind, () => {
              this.kind = k.kind;
              this.offsets.clear();
              if (this.query.trim() !== '') {
                this.run(false);
              }
              this.rev++;
            })
          }
        }, (k: KindLabel) => `kind_${k.kind}|${this.pageOf(k.kind).count}|${this.kind}|${this.rev}`)
      }
    }
    .scrollable(ScrollDirection.Horizontal)
    .scrollBar(BarState.Off)
    .align(Alignment.Start)
    .width('100%')
  }

  @Builder
  rangeRow() {
    Scroll() {
      Row({ space: 6 }) {
        // 用 ForEach 而不是四个 capsule 直接排：key 里带 rangeIdx，切档时才会重建（@Builder 传参会把旧值焊死）。
        ForEach([0, 1, 2, 3], (i: number) => {
          this.capsule(this.rangeTextOf(i), 0, this.rangeIdx === i, () => {
            this.tapRange(i);
          })
        }, (i: number) => `rg_${i}|${this.rangeIdx}|${this.rev}`)
      }
    }
    .scrollable(ScrollDirection.Horizontal)
    .scrollBar(BarState.Off)
    .align(Alignment.Start)
    .width('100%')
  }

  private rangeTextOf(i: number): string {
    if (i === 1) {
      return '最近 7 天';
    }
    if (i === 2) {
      return '最近 30 天';
    }
    return i === 3 ? this.rangeLabel() : '全部时间';
  }

  private tapRange(i: number): void {
    if (i === 3) {
      this.pickCustom();
      return;
    }
    this.rangeIdx = i;
    log('search_range', i === 1 ? '7' : (i === 2 ? '30' : 'all'));
    this.offsets.clear();
    if (this.searchActive()) {
      this.run(false);
    } else {
      // 切回「全部时间」且没有关键词：清掉上一段时间浏览结果，回引导态。
      this.pages = [];
    }
    this.rev++;
  }

  @Builder
  hitLine(h: SearchHit, showDay: boolean) {
    Row({ space: 8 }) {
      Text(SearchRules.stamp(h.at, showDay, Date.now()))
        .fontSize(10).fontColor(AppColors.faint).width(46).margin({ top: 2 })
      Column({ space: 3 }) {
        Row({ space: 6 }) {
          if (h.tag !== '') {
            Text(h.tag).fontSize(10).fontWeight(FontWeight.Medium)
              .fontColor(h.kind === KIND_LINE ? AppColors.sub : AppColors.primary)
          }
          if (h.completed) {
            StatusPill({ label: '已完成', tone: 'neutral' })
          }
          Blank()
        }.width('100%')
        // 标题只有跟正文不一样才出：记忆/待办常常标题就是正文那句，原版也是这么判的。
        if (h.title !== '' && h.kind !== KIND_LINE && h.title.trim() !== h.text.trim()) {
          Text(h.title).fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis }).width('100%')
        }
        Text() {
          ForEach(SearchRules.parts(h.text, this.words()), (p: HighlightPart) => {
            Span(p.text)
              .fontColor(p.hit ? AppColors.primary : (h.completed ? AppColors.sub : AppColors.text))
              .fontWeight(p.hit ? FontWeight.Bold : FontWeight.Normal)
          }, (p: HighlightPart, i: number) => `p_${i}_${p.hit}_${p.text.length}`)
        }
        .fontSize(12).lineHeight(17).maxLines(3)
        .textOverflow({ overflow: TextOverflow.Ellipsis })
        .width('100%')
      }
      .layoutWeight(1)
      .alignItems(HorizontalAlign.Start)
    }
    .width('100%')
    .padding({ left: 12, right: 12, top: 10, bottom: 10 })
    .alignItems(VerticalAlign.Top)
    .onClick(() => {
      this.openHit(h);
    })
  }

  @Builder
  hitCard(hits: SearchHit[], showDay: boolean) {
    Column() {
      ForEach(hits, (h: SearchHit, i: number) => {
        if (i > 0) {
          Divider().strokeWidth(0.5).color(AppColors.line).margin({ left: 54 })
        }
        this.hitLine(h, showDay)
      }, (h: SearchHit) => `hit_${h.key}_${this.rev}`)
    }
    .width('100%')
    .backgroundColor(AppColors.card)
    .borderRadius(AppMetrics.cardRadius)
  }

  @Builder
  recentView() {
    Column({ space: 8 }) {
      if (this.recent.length === 0) {
        Text('例如：合同、老王 周五、报销。所有日期都会搜到').fontSize(11).fontColor(AppColors.faint)
          .width('100%').padding({ top: 8 })
      } else {
        Row({ space: 8 }) {
          Text('最近搜索').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
          Blank()
          Text('全部清除').fontSize(11).fontColor(AppColors.primary)
            .padding({ left: 8, right: 4, top: 4, bottom: 4 })
            .onClick(() => {
              SearchHistory.clear(getContext() as common.UIAbilityContext);
              this.recent = [];
              this.rev++;
            })
        }.width('100%')
        Flex({ wrap: FlexWrap.Wrap }) {
          ForEach(this.recent, (q: string) => {
            Row({ space: 2 }) {
              Text(q).fontSize(12).fontColor(AppColors.text).maxLines(1)
                .padding({ left: 12, right: 4, top: 7, bottom: 7 })
                .onClick(() => {
                  this.onQuery(q);
                })
              Text('×').fontSize(12).fontColor(AppColors.faint)
                .padding({ left: 2, right: 10, top: 7, bottom: 7 })
                .onClick(() => {
                  this.recent = SearchHistory.remove(getContext() as common.UIAbilityContext, q);
                  this.rev++;
                })
            }
            .backgroundColor(AppColors.card)
            .borderRadius(14)
            .margin({ right: 8, bottom: 8 })
          }, (q: string) => `recent_${q}_${this.rev}`)
        }.width('100%')
      }
    }
    .width('100%')
    .alignItems(HorizontalAlign.Start)
  }

  @Builder
  allView() {
    Column({ space: 10 }) {
      ForEach(KINDS, (k: KindLabel) => {
        if (this.pageOf(k.kind).hits.length > 0) {
          Column({ space: 6 }) {
            Row({ space: 8 }) {
              Text(k.label).fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
              Blank()
              if (this.pageOf(k.kind).count > OVERVIEW_ROWS) {
                Text(`查看全部 ${this.pageOf(k.kind).count > 100 ? '100+' : `${this.pageOf(k.kind).count}`} 条`)
                  .fontSize(11).fontColor(AppColors.primary)
                  .padding({ left: 6, right: 2, top: 4, bottom: 4 })
                  .onClick(() => {
                    this.kind = k.kind;
                    this.offsets.clear();
                    this.run(false);
                    this.rev++;
                  })
              }
            }.width('100%')
            this.hitCard(this.pageOf(k.kind).hits, true)
          }
          .width('100%')
          .alignItems(HorizontalAlign.Start)
        }
      }, (k: KindLabel) => `blk_${k.kind}_${this.pageOf(k.kind).count}_${this.rev}`)
    }
    .width('100%')
  }

  @Builder
  kindView() {
    // 用 Scroll+Column 而不是 List：List 会把 ListItem 里的行内 onClick 吃掉，
    // 真机上点结果没反应（本轮实测）；滚动一整块反而更稳，每类最多 100 条，一次布局没问题。
    Scroll() {
      Column({ space: 6 }) {
        ForEach(this.groups(), (g: HitGroup) => {
          Text(this.dayLabel(g.day)).fontSize(11).fontWeight(FontWeight.Medium)
            .fontColor(AppColors.sub).width('100%').padding({ left: 2, top: 6 })
          this.hitCard(g.hits, false)
        }, (g: HitGroup) => `grp_${g.day}_${g.hits.length}_${this.rev}`)
        if (this.pageOf(this.kind).nextOffset >= 0) {
          Text('正在加载更早的…').fontSize(11).fontColor(AppColors.faint)
            .width('100%').textAlign(TextAlign.Center).padding({ top: 10, bottom: 10 })
        }
      }
      .width('100%')
    }
    .width('100%')
    .layoutWeight(1)
    .align(Alignment.Top)
    .scrollBar(BarState.Auto)
    .onReachEnd(() => {
      const p: HitPage = this.pageOf(this.kind);
      if (p.nextOffset >= 0 && !this.searching) {
        this.offsets.set(this.kind, p.nextOffset);
        this.run(true);
      }
    })
  }

  /** 详情层第二行的补充信息：谁、到期、完成日、有没有原话出处。 */
  private detailInfo(): string {
    const bits: string[] = [];
    const t: TodoItem | undefined = this.detailTodo();
    if (t !== undefined) {
      if (t.who !== '') {
        bits.push(`谁：${t.who}`);
      }
      if (t.due !== '') {
        bits.push(`到期：${t.due}`);
      }
      if (this.detailDoneFlag && t.doneDay !== '') {
        bits.push(`${t.doneDay} 完成`);
      }
      if (this.detailPendingFlag) {
        // 待确认的条目还没进待办列表，先在这里说清楚，免得用户以为「搜到了却找不到」。
        bits.push('还没接受 · 在待确认里');
      }
    }
    if (this.detail !== undefined && this.detail.rowId !== '') {
      bits.push('有原话出处');
    }
    return bits.join(' · ');
  }

  /**
   * 条目就地详情（对齐原版 `SearchDetail.Item` → `ItemSheet`）：
   * 就在搜索结果上面看这一条，标完成、去那一天改，不用先跳到另一个页面再找回来。
   */
  @Builder
  itemSheet() {
    Column() {
      Blank()
      Column({ space: 10 }) {
        Row({ space: 6 }) {
          Text(this.detail !== undefined && this.detail.tag !== '' ? this.detail.tag : '记忆')
            .fontSize(10).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
          if (this.detailPendingFlag) {
            StatusPill({ label: '待确认', tone: 'warn' })
          } else if (this.detailDoneFlag) {
            StatusPill({ label: '已完成', tone: 'neutral' })
          }
          Blank()
          Text('✕').fontSize(13).fontColor(AppColors.sub)
            .width(30).height(30).textAlign(TextAlign.Center)
            .onClick(() => {
              this.detail = undefined;
              this.rev++;
            })
        }.width('100%')
        Text(this.detail !== undefined ? this.detail.title : '')
          .fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
          .width('100%').lineHeight(22)
        if (this.detailInfo() !== '') {
          Text(this.detailInfo()).fontSize(11).fontColor(AppColors.sub).width('100%')
        }
        if (this.detailIsThing() && this.detailThingLine() !== '') {
          Text(this.detailThingLine()).fontSize(11).fontColor(AppColors.sub).width('100%')
        }
        if (this.detailMsg !== '') {
          Text(this.detailMsg).fontSize(10).fontColor(AppColors.success).width('100%')
        }
        Row({ space: 8 }) {
          // 记忆条目没有「完成」这回事：只给「去这一天」。待办给「完成/接受 + 去这一天」。
          if (this.detailIsThing()) {
            Button('打开寻物').layoutWeight(1).height(36).fontSize(12)
              .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(18)
              .onClick(() => {
                this.detail = undefined;
                this.rev++;
                this.openThings();
              })
          } else if (this.detailIsTodo()) {
            Button(this.detailActionLabel())
              .layoutWeight(1).height(36).fontSize(12)
              .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(18)
              .onClick(() => {
                this.toggleDetailDone();
              })
            Button('去这一天').height(36).fontSize(12)
              .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(18)
              .onClick(() => {
                this.openDetailPage();
              })
          } else {
            Button('去这一天').layoutWeight(1).height(36).fontSize(12)
              .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(18)
              .onClick(() => {
                this.openDetailPage();
              })
          }
        }.width('100%')
        Text(this.detailIsThing() ? '来自寻物记录' : `来自 ${this.detail !== undefined ? this.detail.day : ''} 的整理结果`)
          .fontSize(9).fontColor(AppColors.faint).width('100%')
      }
      .width('100%')
      .padding(16)
      .backgroundColor(AppColors.card)
      .borderRadius({ topLeft: 18, topRight: 18 })
      .alignItems(HorizontalAlign.Start)
    }
    .width('100%')
    .height('100%')
    .backgroundColor('#66000000')
    .onClick(() => {
      this.detail = undefined;
      this.rev++;
    })
  }

  build() {
    Stack() {
      Column({ space: 10 }) {
      AppHeader({
        title: '搜索记录',
        subtitle: this.query.trim() === '' ? '搜原话、事件、待办、记忆' :
          (this.searching ? '正在查…' : `找到 ${this.totalCount()} 条`),
        onBack: () => {
          router.back();
        }
      })
      Row({ space: 8 }) {
        TextInput({ placeholder: '搜原话、事件、待办、记忆，空格分开多个词', text: this.query })
          .onChange((v: string) => {
            this.onQuery(v);
          })
          .height(40).layoutWeight(1).fontSize(13)
          .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(20)
        if (this.query !== '') {
          Text('✕').fontSize(13).fontColor(AppColors.sub)
            .width(34).height(34).textAlign(TextAlign.Center)
            .backgroundColor(AppColors.card).borderRadius(17)
            .onClick(() => {
              this.onQuery('');
            })
        }
      }.width('100%')
      if (this.searchActive()) {
        this.kindRow()
      }
      this.rangeRow()
      if (!this.searchActive()) {
        this.recentView()
      } else if (this.searching && this.allEmpty()) {
        Text('正在查…').fontSize(11).fontColor(AppColors.faint).width('100%')
      } else if (this.allEmpty()) {
        Column({ space: 4 }) {
          Text(this.emptyText()).fontSize(12).fontColor(AppColors.sub)
          if (this.query.trim() !== '' && this.rangeIdx !== 0) {
            Text('可以把时间放宽到「全部时间」').fontSize(11).fontColor(AppColors.faint)
          }
        }.width('100%').alignItems(HorizontalAlign.Start).padding({ top: 8 })
      } else if (this.kind === KIND_ALL) {
        Scroll() {
          this.allView()
        }
        .layoutWeight(1)
        .width('100%')
        .align(Alignment.Top)
        .scrollBar(BarState.Auto)
      } else {
        this.kindView()
      }
    }
    .padding(AppMetrics.pagePadding)
    .width('100%')
    .height('100%')
    .backgroundColor(AppColors.bg)
    .alignItems(HorizontalAlign.Start)
      if (this.detail !== undefined) {
        this.itemSheet()
      }
    }
    .width('100%')
    .height('100%')
  }
}
