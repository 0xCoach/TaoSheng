/**
 * 问问（Ask）页面（对齐原版 ui/ask/AskScreen.kt + AskHistoryScreen.kt）。
 *
 * 原版是一个全屏对话页：
 *  - Header：大标题「问问」；有消息时右侧 accent 实心圆「＋」（新对话）+ 灰色圆历史；
 *  - 空态：想问点什么？+ 副标题 + 建议 chip；
 *  - 用户气泡：右对齐 accent 实底白字圆角 (20,20,6,20)；
 *  - 回答卡 RsCard：正文（Markdown 行内引用）、Progress 呼吸点、ActionCard（要改一下吗/已改好/已取消/没改成）、
 *    出处（分隔线 + 出处 caption + SourceRow 点击展开原话与「查看这件事 ›」）、PrePrefetch 注脚 + 复制胶囊；
 *  - 输入栏：圆角 24 输入框（念念不忘，必有回响...）+ 右侧 46vp 圆形发送/停止钮；
 *  - 历史对话：全屏替换当前页，按 今天/昨天/这一周/更早 分组，长按行弹重命名/删除面板。
 *
 * 与原生差异（保留）：回答不是逐字流式（等待时显示正在翻记录/进度）；停止只丢弃本轮结果。
 */
import { promptAction, router } from '@kit.ArkUI';
import { common } from '@kit.AbilityKit';
import { inputMethod } from '@kit.IMEKit';
import { pasteboard } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { AppColors } from '../common/AppUi';
import { AppMotion } from '../common/AppMotion';
import { ThemeManager } from '../common/AppTheme';
import { ShellNav } from '../common/ShellNav';
import { EventSheetStore } from '../common/EventSheetStore';
import { ItemSheetStore } from '../common/ItemSheetStore';
import { Ask, AskConv, AskMsg, AskSrc, ROLE_USER, ROLE_AI } from '../core/Ask';
import { AskEngine, AskAnswer, MdLine, MdSpan } from '../core/AskEngine';
import { AskFind } from '../core/AskFind';
import { AskAction, AskActionApply, ACT_PENDING, ACT_DONE, ACT_CANCELLED, ACT_FAILED } from '../core/AskAction';
import { MemoryStore } from '../core/MemoryStore';
import { Runtime } from '../core/Runtime';
import { DigestEvent, DigestResult } from '../core/Digest';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function dayOf(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

function clock(ms: number): string {
  const d: Date = new Date(ms);
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

/** 出处时间：只有日期没时分（比如事件没记开始时间）时就不显示 00:00。 */
function timeLine(ms: number): string {
  if (ms <= 0) {
    return '';
  }
  const d: Date = new Date(ms);
  const day: string = `${d.getMonth() + 1}月${d.getDate()}日`;
  if (d.getHours() === 0 && d.getMinutes() === 0) {
    return day;
  }
  return `${day} ${clock(ms)}`;
}

interface HistGroup {
  label: string;
  items: AskConv[];
}

/** 复制整段回答用纯文本（对齐原版 AnswerMarkdown.plain：去掉 Markdown 记号与上标角标）。 */
function plainAnswer(text: string): string {
  const lines: MdLine[] = AskEngine.mdLines(text);
  const out: string[] = [];
  for (let i = 0; i < lines.length; i++) {
    const ln: MdLine = lines[i];
    if (ln.spans.length === 0) {
      out.push('');
      continue;
    }
    let s: string = '';
    for (let j = 0; j < ln.spans.length; j++) {
      const sp: MdSpan = ln.spans[j];
      if (!sp.sup) {
        s += sp.text;
      }
    }
    out.push(ln.bullet ? `• ${s}` : s);
  }
  return out.join('\n').trim();
}

/**
 * 问问自绘线条图标：几何参数照搬原版 AskHistoryScreen.kt 的 ICON_HISTORY / ICON_NEW / ICON_SEARCH，
 * 避免用字体字符 ◷ / ＋ 时因字体基线不同看起来歪掉。
 */
@Component
struct AskGlyph {
  @Prop @Watch('onDirty') kind: string = 'history';
  @Prop @Watch('onDirty') iconSize: number = 20;
  @StorageProp('appThemeTick') @Watch('onDirty') themeTick: number = 0;
  private ctx: CanvasRenderingContext2D = new CanvasRenderingContext2D(new RenderingContextSettings(true));
  private ready: boolean = false;

  onDirty(): void {
    this.draw();
  }

  private draw(): void {
    if (!this.ready) {
      return;
    }
    const c: CanvasRenderingContext2D = this.ctx;
    const s: number = this.iconSize;
    c.clearRect(0, 0, s, s);
    c.lineCap = 'round';
    c.lineJoin = 'round';
    if (this.kind === 'new') {
      c.strokeStyle = ThemeManager.hex('primary');
      c.lineWidth = s * 0.1;
      const r: number = s * 0.32;
      const cx: number = s / 2;
      const cy: number = s / 2;
      c.beginPath();
      c.moveTo(cx - r, cy);
      c.lineTo(cx + r, cy);
      c.stroke();
      c.beginPath();
      c.moveTo(cx, cy - r);
      c.lineTo(cx, cy + r);
      c.stroke();
    } else if (this.kind === 'search') {
      c.strokeStyle = ThemeManager.hex('faint');
      c.lineWidth = s * 0.12;
      const r: number = s * 0.3;
      const ox: number = s * 0.42;
      const oy: number = s * 0.42;
      c.beginPath();
      c.arc(ox, oy, r, 0, Math.PI * 2);
      c.stroke();
      c.beginPath();
      c.moveTo(ox + r * 0.75, oy + r * 0.75);
      c.lineTo(s * 0.9, s * 0.9);
      c.stroke();
    } else {
      c.strokeStyle = ThemeManager.hex('sub');
      c.lineWidth = s * 0.09;
      const cx: number = s / 2;
      const cy: number = s / 2;
      c.beginPath();
      c.arc(cx, cy, s * 0.4, 0, Math.PI * 2);
      c.stroke();
      c.beginPath();
      c.moveTo(cx, cy);
      c.lineTo(cx, cy - s * 0.22);
      c.stroke();
      c.beginPath();
      c.moveTo(cx, cy);
      c.lineTo(cx + s * 0.16, cy + s * 0.1);
      c.stroke();
    }
  }

  build() {
    Canvas(this.ctx)
      .width(this.iconSize)
      .height(this.iconSize)
      .onReady(() => {
        this.ready = true;
        this.draw();
      })
  }
}

@Component
export struct AskView {
  /** #194 方案 B：作为 MainShell「问问」页签常驻嵌入。 */
  @StorageProp('appThemeDark') isDark: boolean = false;
  @Prop embedded: boolean = false;
  @Prop @Watch('onActiveChange') active: boolean = true;
  @Prop bottomPad: number = 0;
  @StorageProp('shellReselectSeq') @Watch('onReselect') reselectSeq: number = 0;
  @StorageProp('shellReselectTab') reselectTab: number = 0;
  @StorageProp('askHistCloseSeq') @Watch('onHistClose') askHistCloseSeq: number = 0;
  @State msgs: AskMsg[] = [];
  @State convTitle: string = '';
  @State input: string = '';
  @State asking: boolean = false;
  @State suggest: string[] = [];
  @State histOpen: boolean = false;
  @State convs: AskConv[] = [];
  @State histQ: string = '';
  @State histList: AskConv[] = [];
  @State msg: string = '';
  /** 回答卡里展开的出处（key 形如 kind-id-ref）。 */
  @State expandedSrc: string = '';
  /** 复制反馈：哪条消息刚被复制（1.5 秒后恢复）。 */
  @State copiedId: number = 0;
  /** 历史长按管理面板。 */
  @State manageOpen: boolean = false;
  @State manageId: number = 0;
  @State manageTitle: string = '';
  @State manageDeleteArm: boolean = false;
  @State curConvId: number = 0;
  private copyTimer: number = -1;
  private cancelled: boolean = false;
  private round: number = 0;
  private convIdNow: number = 0;
  private pendingId: number = 0;
  private scroller: Scroller = new Scroller();

  aboutToAppear(): void {
    AppStorage.setOrCreate<boolean>('askHistOpen', false);
    Ask.sweepStale(this.ctx());
    this.reload();
    // #232 性能：推荐问题要读当天整理结果，放到首帧后再算，先保证切到问问不卡首帧。
    setTimeout(() => {
      this.buildSuggest();
    }, 0);
    if (this.active) {
      this.maybePrefill();
    }
  }

  aboutToDisappear(): void {
    if (this.copyTimer >= 0) {
      clearTimeout(this.copyTimer);
      this.copyTimer = -1;
    }
    AppStorage.setOrCreate<boolean>('askHistOpen', false);
  }

  private maybePrefill(): void {
    const q: string = Runtime.askPrefill;
    if (q === '' || !this.active) {
      return;
    }
    Runtime.askPrefill = '';
    setTimeout(() => {
      this.send(q);
    }, 120);
  }

  private ctx(): common.UIAbilityContext {
    return getContext(this) as common.UIAbilityContext;
  }

  private reload(): void {
    const ctx: common.UIAbilityContext = this.ctx();
    const c: AskConv = Ask.ensureCurrent(ctx);
    this.curConvId = c.id;
    this.convTitle = c.title;
    this.msgs = c.msgs;
    this.convs = Ask.history(ctx);
    if (this.histQ.trim() === '') {
      this.histList = this.convs;
    } else {
      this.histList = Ask.search(ctx, this.histQ);
    }
    this.scrollBottom();
  }

  private scrollBottom(): void {
    try {
      this.scroller.scrollEdge(Edge.Bottom);
    } catch (e) {
    }
  }

  private hideKeyboard(): void {
    try {
      inputMethod.getController().stopInputSession();
    } catch (e) {
      log('ask_ime_error', `${e}`);
    }
    try {
      this.getUIContext().getFocusController().clearFocus();
    } catch (e) {
      log('ask_focus_error', `${e}`);
    }
  }

  private setHistOpen(open: boolean): void {
    this.histOpen = open;
    AppStorage.setOrCreate<boolean>('askHistOpen', open);
    if (open) {
      this.manageOpen = false;
      this.histQ = '';
      this.histList = this.convs;
    }
  }

  onHistClose(): void {
    if (this.histOpen) {
      this.manageOpen = false;
      this.setHistOpen(false);
    }
  }

  /** 推荐问题：取最近一天整理事件的标题，最多 4 条。 */
  private buildSuggest(): void {
    const ctx: common.UIAbilityContext = this.ctx();
    const out: string[] = [];
    try {
      const days: string[] = MemoryStore.digestDays(ctx);
      if (days.length > 0) {
        const rd: DigestResult = MemoryStore.loadDay(ctx, days[0]);
        for (let i = 0; i < rd.events.length && out.length < 4; i++) {
          const ev: DigestEvent = rd.events[i];
          const t: string = ev.title !== '' ? ev.title : ev.scene;
          if (t.length < 20) {
            out.push(`${t}讲了什么`);
          }
        }
      }
    } catch (e) {
      log('ask_suggest_error', `${e}`);
    }
    this.suggest = out;
  }

  private async send(q: string): Promise<void> {
    const text: string = q.trim();
    if (text === '' || this.asking) {
      return;
    }
    const ctx: common.UIAbilityContext = this.ctx();
    this.input = '';
    this.hideKeyboard();
    this.round++;
    const myRound: number = this.round;
    this.asking = true;
    this.cancelled = false;
    this.msg = '';
    this.expandedSrc = '';
    Ask.append(ctx, ROLE_USER, text, [] as AskSrc[], false, '');
    const conv: AskConv = Ask.ensureCurrent(ctx);
    const pending: AskMsg = Ask.append(ctx, ROLE_AI, '', [] as AskSrc[], true, '正在翻记录…');
    this.convTitle = conv.title;
    this.convIdNow = conv.id;
    this.pendingId = pending.id;
    this.reload();
    const onProg = (p: string): void => {
      if (myRound !== this.round || this.cancelled) {
        return;
      }
      Ask.setProgress(ctx, conv.id, pending.id, p);
      this.reload();
    };
    try {
      const out: AskAnswer = await AskEngine.answerTools(ctx, text, onProg);
      if (myRound !== this.round || this.cancelled) {
        log('ask_ui_discard', `${conv.id}:${pending.id}`);
        return;
      }
      Ask.patch(ctx, conv.id, pending.id, out.text, out.srcs, false, '');
      Ask.setMode(ctx, conv.id, pending.id, out.mode);
      if (out.act !== undefined) {
        Ask.setAction(ctx, conv.id, pending.id, out.act);
      }
      this.pendingId = 0;
      log('ask_ui_done', `${conv.id}:${out.srcs.length}:${out.hits}:${out.mode}:${out.calls}`);
    } catch (e) {
      if (myRound !== this.round || this.cancelled) {
        return;
      }
      const reason: string = `${e}`;
      Ask.patch(ctx, conv.id, pending.id, '', [] as AskSrc[], false, reason);
      log('ask_ui_failed', reason);
    }
    this.asking = false;
    this.reload();
  }

  private stop(): void {
    const ctx: common.UIAbilityContext = this.ctx();
    this.cancelled = true;
    this.round++;
    this.asking = false;
    this.msg = '';
    if (this.pendingId !== 0) {
      Ask.patch(ctx, this.convIdNow, this.pendingId, '本轮已停止，没有生成回答。', [] as AskSrc[], false, '');
      log('ask_ui_stop', `${this.convIdNow}:${this.pendingId}`);
      this.pendingId = 0;
    }
    this.reload();
  }

  private confirmAct(mid: number, a: AskAction): void {
    const ctx: common.UIAbilityContext = this.ctx();
    if (a.state !== ACT_PENDING) {
      return;
    }
    try {
      AskActionApply.run(ctx, a);
      Ask.setActionState(ctx, this.convIdNow, mid, ACT_DONE);
      log('ask_ui_action', `${mid}:done`);
    } catch (e) {
      Ask.setActionState(ctx, this.convIdNow, mid, ACT_FAILED);
      log('ask_ui_action', `${mid}:fail`);
    }
    this.reload();
  }

  private cancelAct(mid: number, a: AskAction): void {
    const ctx: common.UIAbilityContext = this.ctx();
    if (a.state !== ACT_PENDING) {
      return;
    }
    Ask.setActionState(ctx, this.convIdNow, mid, ACT_CANCELLED);
    this.reload();
    log('ask_ui_action', `${mid}:cancel`);
  }

  private openSrc(s: AskSrc): void {
    const day: string = s.at > 0 ? dayOf(s.at) : MemoryStore.today();
    log('ask_open_src', `${s.kind}:${s.id}`);
    if (s.kind === 'event' || s.kind === 'star') {
      // event / star 的 id 形如 2026-12-15#180：直接打开全局事件抽屉（与首页/记忆共用）。
      let from: number = 0;
      const sharp: number = s.id.indexOf('#');
      if (sharp > 0) {
        from = parseInt(s.id.substring(sharp + 1), 10);
      }
      const d: string = sharp > 0 ? s.id.substring(0, sharp) : day;
      let to: number = from;
      try {
        const dg: DigestResult = MemoryStore.loadDay(this.ctx(), d);
        for (let i = 0; i < dg.events.length; i++) {
          const e: DigestEvent = dg.events[i];
          if (e.from === from && e.to >= from) {
            to = e.to;
            break;
          }
        }
      } catch (e) {
        log('ask_open_event_err', `${e}`);
      }
      EventSheetStore.open(d, from, to);
    } else if (s.kind === 'todo') {
      // todo 的 id 为 day|content：优先打开条目抽屉，否则回记忆待办页。
      const bar: number = s.id.indexOf('|');
      if (bar > 0) {
        ItemSheetStore.open(s.id.substring(0, bar), s.id.substring(bar + 1));
      } else {
        ShellNav.requestMemory({ day: day, goTab: 1, editTodo: s.id });
      }
    } else if (s.kind === 'line' || s.kind === 'mark') {
      ShellNav.requestMemory({ day: day, goTab: 2, goRowId: s.id });
    } else if (s.kind === 'topic') {
      let id: number = 0;
      if (s.id.charAt(0) === 'm') {
        const h: number = s.id.indexOf('#');
        id = parseInt(h > 0 ? s.id.substring(1, h) : s.id.substring(1), 10);
      } else {
        id = parseInt(s.id.replace('t', ''), 10);
      }
      ShellNav.requestMemory({ goTab: 5, openTopicId: id });
    } else if (s.kind === 'thing') {
      ShellNav.requestMemory({ goTab: 4 });
    } else if (s.kind === 'review') {
      ShellNav.requestMemory({ day: day, goTab: 3, goReview: 'true' });
    } else if (s.kind === 'stay') {
      router.pushUrl({ url: 'pages/LocationPage' });
    } else if (s.kind === 'sleep') {
      router.pushUrl({ url: 'pages/SleepPage' });
    }
  }

  private toggleSrcExpand(s: AskSrc): void {
    const k: string = `${s.kind}-${s.id}-${s.ref}`;
    if (this.expandedSrc === k) {
      this.expandedSrc = '';
    } else {
      this.expandedSrc = k;
    }
  }

  private async copyAnswer(m: AskMsg): Promise<void> {
    try {
      const plain: string = plainAnswer(m.text);
      const data: pasteboard.PasteData = pasteboard.createData(pasteboard.MIMETYPE_TEXT_PLAIN, plain !== '' ? plain : m.text);
      await pasteboard.getSystemPasteboard().setData(data);
      this.copiedId = m.id;
      if (this.copyTimer >= 0) {
        clearTimeout(this.copyTimer);
      }
      this.copyTimer = setTimeout(() => {
        this.copiedId = 0;
        this.copyTimer = -1;
      }, 1500);
    } catch (e) {
      promptAction.showToast({ message: '复制失败' });
    }
  }

  onReselect(): void {
    if (this.active && this.reselectTab === 1 && !this.histOpen) {
      this.scroller.scrollEdge(Edge.Top);
    }
  }

  onActiveChange(): void {
    if (this.active) {
      setTimeout(() => {
        this.maybePrefill();
      }, 60);
    } else if (this.histOpen) {
      this.manageOpen = false;
      this.setHistOpen(false);
    }
  }

  private newConv(): void {
    this.hideKeyboard();
    const ctx: common.UIAbilityContext = this.ctx();
    Ask.newConv(ctx);
    this.reload();
    this.buildSuggest();
    log('ask_ui_new', 'ok');
  }

  private openConv(id: number): void {
    const ctx: common.UIAbilityContext = this.ctx();
    this.hideKeyboard();
    Ask.openConv(ctx, id);
    this.manageOpen = false;
    this.setHistOpen(false);
    this.reload();
  }

  private removeConv(id: number): void {
    const ctx: common.UIAbilityContext = this.ctx();
    if (!this.manageDeleteArm) {
      this.manageDeleteArm = true;
      return;
    }
    this.manageDeleteArm = false;
    Ask.remove(ctx, id);
    this.manageOpen = false;
    this.reload();
  }

  private openManage(c: AskConv): void {
    this.manageId = c.id;
    this.manageTitle = c.title !== '' ? c.title : '未命名对话';
    this.manageDeleteArm = false;
    this.manageOpen = true;
  }

  private saveManage(): void {
    const ctx: common.UIAbilityContext = this.ctx();
    const t: string = this.manageTitle.trim();
    if (t === '') {
      return;
    }
    Ask.rename(ctx, this.manageId, t);
    this.manageOpen = false;
    this.reload();
  }

  /** 会话分组：今天 / 昨天 / 这一周 / 更早（按 updatedAt）。 */
  private histGroups(): HistGroup[] {
    const now: Date = new Date();
    const todayStart: number = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
    const out: HistGroup[] = [];
    const labels: string[] = ['今天', '昨天', '这一周', '更早'];
    for (let i = 0; i < labels.length; i++) {
      out.push({ label: labels[i], items: [] });
    }
    for (let i = 0; i < this.histList.length; i++) {
      const c: AskConv = this.histList[i];
      const d: Date = new Date(c.updatedAt);
      const dayStart: number = new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
      const days: number = Math.floor((todayStart - dayStart) / 86400000);
      let idx: number = 3;
      if (days <= 0) {
        idx = 0;
      } else if (days === 1) {
        idx = 1;
      } else if (days < 7) {
        idx = 2;
      }
      out[idx].items.push(c);
    }
    const kept: HistGroup[] = [];
    for (let i = 0; i < out.length; i++) {
      if (out[i].items.length > 0) {
        kept.push(out[i]);
      }
    }
    return kept;
  }

  private histTime(ms: number): string {
    const now: Date = new Date();
    const d: Date = new Date(ms);
    const todayStart: number = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
    const dayStart: number = new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
    const days: number = Math.floor((todayStart - dayStart) / 86400000);
    if (days <= 1) {
      return clock(ms);
    }
    return `${d.getMonth() + 1}/${d.getDate()}`;
  }

  // ---------------- 对话 UI ----------------

  @Builder
  header() {
    Row() {
      Text('问问').fontSize(32).lineHeight(38).letterSpacing(0.2)
        .fontWeight(FontWeight.Bold).fontColor(AppColors.text).layoutWeight(1)
      if (this.msgs.length > 0) {
        Stack({ alignContent: Alignment.Center }) {
          AskGlyph({ kind: 'new', iconSize: 20 })
        }
        .width(40).height(40).borderRadius(20).backgroundColor(AppColors.primarySoft)
        .clickEffect(AppMotion.press())
        .margin({ right: 10 })
        .onClick(() => {
          this.newConv();
        })
      }
      Stack({ alignContent: Alignment.Center }) {
        AskGlyph({ kind: 'history', iconSize: 20 })
      }
      .width(40).height(40).borderRadius(20).backgroundColor(AppColors.card)
      .shadow({ radius: 6, color: AppColors.shadow, offsetX: 0, offsetY: 0 })
      .clickEffect(AppMotion.press())
      .onClick(() => {
        this.hideKeyboard();
        this.setHistOpen(true);
      })
    }
    .width('100%')
    .padding({ left: 20, right: 16, top: 12, bottom: 4 })
    .alignItems(VerticalAlign.Bottom)
  }

  @Builder
  welcome() {
    Column({ space: 0 }) {
      Text('想问点什么？').fontSize(20).lineHeight(26).fontWeight(600).fontColor(AppColors.text)
        .width('100%').textAlign(TextAlign.Start)
      Text('哪天谁说过什么、答应过什么、定过什么，都可以问。回答会附上原话出处。')
        .fontSize(13).fontColor(AppColors.sub).lineHeight(18).width('100%').textAlign(TextAlign.Start)
        .margin({ top: 6 })
      if (this.suggest.length > 0) {
        Flex({ wrap: FlexWrap.Wrap, justifyContent: FlexAlign.Start }) {
          ForEach(this.suggest, (q: string) => {
            Text(q)
              .fontSize(13).fontColor(AppColors.primary)
              .padding({ left: 14, right: 14, top: 8, bottom: 8 })
              .backgroundColor(AppColors.primarySoft)
              .borderRadius(18)
              .margin({ right: 8, bottom: 8 })
              .clickEffect(AppMotion.press())
              .onClick(() => {
                this.send(q);
              })
          }, (q: string) => q)
        }.width('100%').padding({ top: 20 })
      }
    }
    .width('100%')
    .padding({ left: 24, right: 24 })
  }

  @Builder
  userBubble(m: AskMsg) {
    Row() {
      Blank()
      Text(m.text)
        .fontSize(15).fontColor(AppColors.onAccent).lineHeight(21)
        .padding({ left: 16, right: 16, top: 11, bottom: 11 })
        .backgroundColor(AppColors.primary)
        .borderRadius({ topLeft: 20, topRight: 20, bottomLeft: 20, bottomRight: 6 })
        .constraintSize({ maxWidth: 300 })
        .copyOption(CopyOptions.LocalDevice)
    }
    .width('100%')
  }

  @Builder
  actCard(a: AskAction, mid: number) {
    Column({ space: 0 }) {
      Text(a.state === ACT_PENDING ? '要改一下吗' : (a.state === ACT_DONE ? '✓ 已改好' : (a.state === ACT_CANCELLED ? '已取消' : '没改成')))
        .fontSize(12).lineHeight(16).fontWeight(FontWeight.Bold)
        .fontColor(a.state === ACT_PENDING ? AppColors.primary
          : (a.state === ACT_DONE ? AppColors.success : (a.state === ACT_FAILED ? AppColors.danger : AppColors.sub)))
      Text(a.summary).fontSize(15).lineHeight(21)
        .fontColor(a.state === ACT_CANCELLED ? AppColors.sub : AppColors.text)
        .fontWeight(FontWeight.Medium).width('100%').margin({ top: 4 })
      if (a.detail !== '') {
        Text(a.detail).fontSize(13).fontColor(AppColors.sub).width('100%').lineHeight(18).margin({ top: 2 })
      }
      if (a.state === ACT_PENDING) {
        Row({ space: 8 }) {
          Text('确认').fontSize(13).fontWeight(FontWeight.Bold).fontColor(AppColors.onAccent)
            .textAlign(TextAlign.Center).height(34).padding({ left: 18, right: 18 })
            .backgroundColor(AppColors.primary).borderRadius(17)
            .clickEffect(AppMotion.press())
            .onClick(() => {
              this.confirmAct(mid, a);
            })
          Text('算了').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
            .textAlign(TextAlign.Center).height(34).padding({ left: 18, right: 18 })
            .backgroundColor(AppColors.card).borderRadius(17)
            .clickEffect(AppMotion.press())
            .onClick(() => {
              this.cancelAct(mid, a);
            })
        }.width('100%').padding({ top: 12 })
      }
    }
    .width('100%').alignItems(HorizontalAlign.Start)
    .padding(14).borderRadius(16)
    .backgroundColor(a.state === ACT_PENDING ? AppColors.primarySoft
      : (a.state === ACT_DONE ? AppColors.successSoft
        : (a.state === ACT_FAILED ? AppColors.dangerSoft : AppColors.cardSoft)))
    .margin({ top: 14 })
  }

  @Builder
  mdBody(m: AskMsg) {
    Column({ space: 4 }) {
      ForEach(AskEngine.mdLines(m.text), (ln: MdLine) => {
        if (ln.spans.length === 0) {
          Blank().height(4)
        } else if (ln.bullet) {
          Row({ space: 6 }) {
            Text('•').fontSize(15).fontColor(AppColors.primary)
            Text() {
              ForEach(ln.spans, (sp: MdSpan) => {
                Span(sp.text)
                  .fontSize(sp.sup ? 11 : 15)
                  .fontColor(sp.sup ? AppColors.primary : AppColors.text)
                  .fontWeight(sp.bold ? FontWeight.Bold : FontWeight.Normal)
              }, (sp: MdSpan, i: number) => `${i}-${sp.text.length}`)
            }
            .fontSize(15).lineHeight(24).layoutWeight(1)
          }.width('100%').alignItems(VerticalAlign.Top)
        } else {
          Text() {
            ForEach(ln.spans, (sp: MdSpan) => {
              Span(sp.text)
                .fontSize(sp.sup ? 11 : (ln.head ? 16 : 15))
                .fontColor(sp.sup ? AppColors.primary : AppColors.text)
                .fontWeight(sp.sup ? FontWeight.Normal : ((ln.head || sp.bold) ? FontWeight.Bold : FontWeight.Normal))
            }, (sp: MdSpan, i: number) => `${i}-${sp.text.length}`)
          }
          .fontSize(15).lineHeight(24).width('100%')
        }
      }, (ln: MdLine, i: number) => `${m.id}_${i}_${ln.spans.length}`)
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  /** 出处行标题：原话/标记类 = 说话人 + 原话；兼容旧会话里带日期时间的 title，只保留说话人。 */
  private srcLabel(s: AskSrc): string {
    if (s.kind === 'line' || s.kind === 'mark') {
      let t: string = s.title.trim();
      if (t.includes('月') && t.includes('日')) {
        const parts: string[] = t.split(' ');
        t = parts.length > 0 ? parts[parts.length - 1] : t;
      }
      if (s.kind === 'mark' && (t === '标记' || t === '')) {
        t = '手动标记';
      }
      return t !== '' ? `${t}：${s.quote}` : s.quote;
    }
    return s.title;
  }

  @Builder
  sourceRow(s: AskSrc) {
    Column({ space: 0 }) {
      Row({ space: 8 }) {
        Text(`${s.ref}`).fontSize(11).fontWeight(FontWeight.Bold).fontColor(AppColors.primary)
          .textAlign(TextAlign.Center).width(18).height(18).borderRadius(9).backgroundColor(AppColors.primarySoft)
        if (timeLine(s.at) !== '') {
          Text(timeLine(s.at)).fontSize(12).lineHeight(16).fontColor(AppColors.faint)
        }
        Text(this.srcLabel(s))
          .fontSize(13).lineHeight(18).fontColor(AppColors.sub).maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis }).layoutWeight(1)
      }.width('100%').alignItems(VerticalAlign.Center)
        .padding({ top: 6, bottom: 6 })
        .onClick(() => {
          this.toggleSrcExpand(s);
        })
      if (this.expandedSrc === `${s.kind}-${s.id}-${s.ref}`) {
        Column({ space: 6 }) {
          Text(s.quote !== '' ? `“${s.quote}”` : s.title)
            .fontSize(13).fontColor(AppColors.text).lineHeight(18).width('100%')
            .padding(10).backgroundColor(AppColors.cardSoft).borderRadius(12)
          if (s.kind === 'event' || s.kind === 'star') {
            Text('查看这件事 ›').fontSize(13).lineHeight(18).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
              .padding({ top: 6 })
              .onClick(() => {
                this.openSrc(s);
              })
          } else {
            Text(s.kind === 'line' || s.kind === 'mark' ? '查看原话 ›' : '查看出处 ›')
              .fontSize(13).lineHeight(18).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
              .padding({ top: 6 })
              .onClick(() => {
                this.openSrc(s);
              })
          }
        }
        .width('100%').alignItems(HorizontalAlign.Start)
        .padding({ left: 26, top: 6 })
      }
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  @Builder
  answerCard(m: AskMsg) {
    Column({ space: 0 }) {
      if (m.error !== '') {
        Text(m.error).fontSize(15).fontColor(AppColors.danger).lineHeight(22).width('100%')
      } else if (m.text !== '') {
        Column() {
          this.mdBody(m)
        }.width('100%')
      }
      if (m.streaming) {
        Row({ space: 8 }) {
          Circle({ width: 7, height: 7 }).fill(AppColors.primary)
          Text(m.progress !== '' ? m.progress : '正在翻记录…').fontSize(14).fontColor(AppColors.sub).layoutWeight(1)
        }.width('100%').alignItems(VerticalAlign.Center)
          .padding({ top: m.text !== '' ? 8 : 0 })
      }
      if (m.act !== undefined && m.act !== null) {
        this.actCard(m.act as AskAction, m.id)
      }
      if (!m.streaming && m.error === '' && m.text !== '') {
        Row({ space: 8 }) {
          if (m.mode === 'prefetch') {
            Text('由程序先查记录后回答').fontSize(11).fontColor(AppColors.faint).layoutWeight(1)
          } else {
            Blank()
          }
          Text(this.copiedId === m.id ? '✓ 已复制' : '复制')
            .fontSize(12).fontWeight(FontWeight.Medium)
            .fontColor(this.copiedId === m.id ? AppColors.success : AppColors.sub)
            .padding({ left: 12, right: 12, top: 5, bottom: 5 })
            .backgroundColor(AppColors.cardSoft).borderRadius(14)
            .onClick(() => {
              this.copyAnswer(m);
            })
        }.width('100%').alignItems(VerticalAlign.Center).padding({ top: 8 })
      }
      if (m.srcs.length > 0) {
        Column({ space: 0 }) {
          Divider().color(AppColors.line).strokeWidth(0.5).margin({ top: 14, bottom: 10 })
          Text('出处').fontSize(12).lineHeight(16).fontWeight(FontWeight.Medium).fontColor(AppColors.faint).width('100%')
            .padding({ bottom: 0 })
          ForEach(m.srcs, (s: AskSrc) => {
            this.sourceRow(s)
          }, (s: AskSrc) => `${m.id}-${s.kind}-${s.id}-${s.ref}`)
        }.width('100%').alignItems(HorizontalAlign.Start)
      }
    }
    .width('100%')
    .alignItems(HorizontalAlign.Start)
    .padding({ left: 18, right: 18, top: 16, bottom: 16 })
    .backgroundColor(AppColors.card)
    .borderRadius(22)
    .shadow({ radius: 10, color: AppColors.shadow, offsetX: 0, offsetY: 0 })
    .border({ width: this.isDark ? 0.5 : 0, color: AppColors.line })
  }

  @Builder
  inputBar() {
    Row({ space: 10 }) {
      TextArea({ text: this.input, placeholder: '念念不忘，必有回响...' })
        .layoutWeight(1)
        .constraintSize({ minHeight: 47, maxHeight: 110 })
        .maxLines(4)
        .enterKeyType(EnterKeyType.Send)
        .fontSize(15).lineHeight(21).fontColor(AppColors.text).placeholderColor(AppColors.faint)
        .caretColor(AppColors.primary)
        .backgroundColor(AppColors.card)
        .border({ width: 0 })
        .borderRadius(24)
        .padding({ left: 18, right: 18, top: 13, bottom: 13 })
        .shadow({ radius: 8, color: AppColors.shadow, offsetX: 0, offsetY: 0 })
        .onChange((v: string) => {
          this.input = v;
        })
        .onSubmit(() => {
          this.send(this.input);
        })
      Stack({ alignContent: Alignment.Center }) {
        if (this.asking) {
          Row().width(14).height(14).borderRadius(3).backgroundColor(AppColors.onAccent)
        } else {
          Text('↑').fontSize(20).fontWeight(FontWeight.Bold)
            .fontColor(this.input.trim() !== '' ? AppColors.onAccent : AppColors.primary)
        }
      }
      .width(46).height(46).borderRadius(23)
      .backgroundColor(this.asking ? AppColors.primary : (this.input.trim() !== '' ? AppColors.primary : AppColors.primarySoft))
      .clickEffect(AppMotion.press())
      .onClick(() => {
        if (this.asking) {
          this.stop();
        } else {
          this.send(this.input);
        }
      })
    }
    .width('100%')
    .padding({ left: 16, right: 16, top: 6, bottom: this.bottomPad + 8 })
    .alignItems(VerticalAlign.Center)
  }

  // ---------------- 历史对话（全屏） ----------------

  @Builder
  historyView() {
    Stack({ alignContent: Alignment.Bottom }) {
      Column() {
        Row() {
          Text('‹ 问问').fontSize(16).lineHeight(22).fontWeight(600).fontColor(AppColors.primary)
            .padding({ left: 8, right: 8, top: 8, bottom: 8 })
            .clickEffect(AppMotion.press())
            .onClick(() => {
              this.setHistOpen(false);
            })
          Blank()
          Text('历史对话').fontSize(16).lineHeight(22).fontWeight(600).fontColor(AppColors.text)
          Blank()
          Row() {
            Stack({ alignContent: Alignment.Center }) {
              AskGlyph({ kind: 'new', iconSize: 20 })
            }
            .width(40).height(40).borderRadius(20).backgroundColor(AppColors.primarySoft)
            .clickEffect(AppMotion.press())
            .onClick(() => {
              this.newConv();
              this.setHistOpen(false);
            })
          }.width(72).justifyContent(FlexAlign.End)
        }
        .width('100%').padding({ left: 8, right: 16, top: 6, bottom: 2 })
        .alignItems(VerticalAlign.Center)

        Column() {
          Row({ space: 8 }) {
            AskGlyph({ kind: 'search', iconSize: 16 })
            TextInput({ text: this.histQ, placeholder: '搜索标题或聊天内容' })
              .layoutWeight(1).height(40).fontSize(15).backgroundColor(Color.Transparent)
              .fontColor(AppColors.text).placeholderColor(AppColors.faint)
              .padding({ left: 0, right: 0 })
              .onChange((v: string) => {
                this.histQ = v;
                this.histList = v.trim() === '' ? this.convs : Ask.search(this.ctx(), v);
              })
          }
          .width('100%').height(43).padding({ left: 14, right: 14 }).backgroundColor(AppColors.card)
          .borderRadius(14).alignItems(VerticalAlign.Center)
        }
        .width('100%').padding({ left: 16, right: 16, top: 8, bottom: 4 })

        Scroll() {
          Column({ space: 0 }) {
            if (this.histList.length === 0) {
              Text(this.histQ.trim() !== '' ? '没有找到相关对话' : (this.convs.length === 0 ? '还没有历史对话' : '没有找到相关对话'))
                .fontSize(13).lineHeight(18).fontColor(AppColors.faint).width('100%').textAlign(TextAlign.Center)
                .padding({ top: 60 })
            }
            ForEach(this.histGroups(), (g: HistGroup) => {
              Column({ space: 0 }) {
                Text(g.label).fontSize(12).lineHeight(16).fontWeight(FontWeight.Medium).fontColor(AppColors.faint)
                  .width('100%').padding({ left: 4, bottom: 8 })
                Column() {
                  ForEach(g.items, (c: AskConv, idx: number) => {
                    Column() {
                      Row({ space: 10 }) {
                        Column({ space: 3 }) {
                          Row({ space: 6 }) {
                            if (this.curConvId === c.id) {
                              Circle({ width: 7, height: 7 }).fill(AppColors.primary)
                            }
                            Text(c.title !== '' ? c.title : '未命名对话')
                              .fontSize(15).lineHeight(21).fontWeight(600).fontColor(AppColors.text)
                              .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis }).layoutWeight(1)
                          }.width('100%').alignItems(VerticalAlign.Center)
                          if (Ask.previewOf(c) !== '') {
                            Text(Ask.previewOf(c)).fontSize(12).lineHeight(16).fontColor(AppColors.sub)
                              .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis }).width('100%')
                          }
                        }.layoutWeight(1).alignItems(HorizontalAlign.Start)
                        Text(this.histTime(c.updatedAt)).fontSize(12).lineHeight(16).fontColor(AppColors.faint)
                          .padding({ top: 2 })
                      }.width('100%').padding({ left: 16, right: 16, top: 13, bottom: 13 })
                        .alignItems(VerticalAlign.Top)
                        .onClick(() => {
                          this.openConv(c.id);
                        })
                        .gesture(
                          LongPressGesture({ repeat: false, duration: 450 })
                            .onAction(() => {
                              this.openManage(c);
                            })
                        )
                      if (idx < g.items.length - 1) {
                        Divider().color(AppColors.line).strokeWidth(0.5).margin({ left: 16 })
                      }
                    }.width('100%').alignItems(HorizontalAlign.Start)
                  }, (c: AskConv) => `hc_${c.id}_${c.updatedAt}`)
                }
                .width('100%').padding({ top: 2, bottom: 2 })
                .backgroundColor(AppColors.card).borderRadius(22)
                .shadow({ radius: 10, color: AppColors.shadow, offsetX: 0, offsetY: 0 })
                .border({ width: this.isDark ? 0.5 : 0, color: AppColors.line })
              }.width('100%').alignItems(HorizontalAlign.Start).padding({ bottom: 18 })
            }, (g: HistGroup) => `hg_${g.label}_${g.items.length}`)
            if (this.histList.length > 0) {
              Text('长按一条可以改名或删除').fontSize(12).lineHeight(16).fontColor(AppColors.faint)
                .width('100%').padding({ left: 4 })
            }
          }.width('100%').alignItems(HorizontalAlign.Start)
        }
        .layoutWeight(1).width('100%').align(Alignment.Top).scrollBar(BarState.Off)
        .padding({ left: 16, right: 16, top: 12, bottom: 24 + this.bottomPad })
      }
      .width('100%').height('100%').backgroundColor(AppColors.bg)
      // #235 历史对话全屏替换：右侧淡入（对齐原版全屏切换观感）。
      .transition(TransitionEffect.OPACITY.combine(TransitionEffect.translate({ x: 24 }))
        .animation({ duration: 200, curve: Curve.FastOutSlowIn }))

      if (this.manageOpen) {
        Column() {
          Column()
            .width('100%').height('100%').backgroundColor('#99000000')
            .onClick(() => {
              this.manageOpen = false;
              this.manageDeleteArm = false;
            })
          Column({ space: 12 }) {
            Row().width(36).height(5).borderRadius(3).backgroundColor(AppColors.line)
              .margin({ top: 10, bottom: 10 })
            Text('管理对话').fontSize(20).lineHeight(26).fontWeight(600).fontColor(AppColors.text).width('100%')
            TextInput({ text: this.manageTitle, placeholder: '对话标题' })
              .fontSize(15).fontColor(AppColors.text).placeholderColor(AppColors.faint)
              .backgroundColor(AppColors.cardSoft).border({ width: 0 }).borderRadius(16).height(49).width('100%')
              .padding({ left: 16, right: 16 })
              .onChange((v: string) => {
                this.manageTitle = v.substring(0, 80);
              })
            Text('保存标题').fontSize(15).fontWeight(600)
              .fontColor(AppColors.onAccent)
              .textAlign(TextAlign.Center).height(49).width('100%')
              .backgroundColor(AppColors.primary).borderRadius(16)
              .opacity(this.manageTitle.trim() !== '' ? 1 : 0.5)
              .clickEffect(AppMotion.press())
              .onClick(() => {
                this.saveManage();
              })
            Text(this.manageDeleteArm ? '确定删除？再点一次' : '删除这段对话')
              .fontSize(15).fontWeight(600).fontColor(AppColors.danger)
              .textAlign(TextAlign.Center).height(49).width('100%')
              .backgroundColor(AppColors.dangerSoft).borderRadius(16)
              .clickEffect(AppMotion.press())
              .onClick(() => {
                this.removeConv(this.manageId);
              })
            Text('只删除聊天记录，引用的原话和记忆都保留。').fontSize(12).lineHeight(16).fontColor(AppColors.faint).width('100%')
          }
          .width('100%').padding({ left: 20, right: 20, bottom: 28 }).alignItems(HorizontalAlign.Start)
          .backgroundColor(this.isDark ? AppColors.cardPressed : AppColors.card).borderRadius({ topLeft: 24, topRight: 24 })
        }
        .width('100%').height('100%').position({ x: 0, y: 0 })
      }
    }
    .width('100%').height('100%').backgroundColor(AppColors.bg)
  }

  @Builder
  chatView() {
    Column() {
      this.header()
      if (this.msgs.length === 0) {
        Column() {
          this.welcome()
        }
        .width('100%').layoutWeight(1).justifyContent(FlexAlign.Center)
      } else {
        Scroll(this.scroller) {
          Column({ space: 0 }) {
            Row().height(12)
            ForEach(this.msgs, (m: AskMsg, idx: number) => {
              Column() {
                if (m.role === ROLE_USER) {
                  this.userBubble(m)
                } else {
                  this.answerCard(m)
                }
              }.width('100%').padding({ top: idx === 0 ? 0 : 14 })
            },
            (m: AskMsg) => `${m.id}-${m.role}-${m.text.length}-${m.streaming ? 1 : 0}`
              + `-${m.act !== undefined && m.act !== null ? (m.act as AskAction).state : '-'}-${m.progress.length}`)
            Blank().height(16)
          }
          .width('100%').padding({ left: 16, right: 16 }).alignItems(HorizontalAlign.Start)
        }
        .layoutWeight(1).width('100%').align(Alignment.Top).scrollBar(BarState.Off)
      }
      this.inputBar()
    }
    .width('100%').height('100%').backgroundColor(AppColors.bg)
    // #235 关闭历史返回对话：左侧淡入。
    .transition(TransitionEffect.OPACITY.combine(TransitionEffect.translate({ x: -16 }))
      .animation({ duration: 200, curve: Curve.FastOutSlowIn }))
  }

  build() {
    Stack() {
      if (this.histOpen) {
        this.historyView()
      } else {
        this.chatView()
      }
    }
    .width('100%')
    .height('100%')
    .backgroundColor(AppColors.bg)
  }
}

/** 旧路由兼容页（#194 方案 B）：pages/AskPage 已并入主壳，旧地址打开时转回主壳「问问」页签。 */
@Entry
@Component
struct AskPage {
  aboutToAppear(): void {
    Runtime.shellTab = 1;
    router.replaceUrl({ url: 'pages/MainShell' }).catch((e: Error) => {
      log('ask_host_redirect_error', e.message);
    });
  }

  build() {
    Stack() {
    }
    .width('100%')
    .height('100%')
    .backgroundColor(AppColors.bg)
  }
}
