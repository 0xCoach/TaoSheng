/**
 * 专题页签（对齐原版 ui/topic/TopicUi.kt 的清单与详情）。
 *
 * 一屏四件事：开始一场专题（选类型、填名字、定什么时候结束）、看这场的时间轴与重点、
 * 看纪要（会议纪要 / 培训笔记 / 通话记录 / 口播稿两版 / 普通只合成一件事）、重新生成或删掉。
 * 数据全走 core/Topic.ets，纪要走 core/TopicDigest.ets；这里只管显示与交互。
 */
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { AppColors, EmptyState, StatusPill } from '../common/AppUi';
import { Topic, TopicRec, TopicSection, TopicSpan, TopicMark, TopicScheduleResult,
  kindTitle, kindDesc, statusTitle, KINDS,
  KIND_MEETING, KIND_TRAINING, KIND_CALL, KIND_SCRIPT, KIND_NORMAL,
  ST_RUNNING, ST_PAUSED, ST_SUMMARIZING, ST_DONE, ST_FAILED, ST_CANCELLED, ST_ENDED, dayOf } from '../core/Topic';
import { TopicDigest, TopicFieldSpec, fieldsOf, TopicRangePreview } from '../core/TopicDigest';
import { TranscriptRow } from '../core/SegmentStore';
import { Runtime } from '../core/Runtime';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

/** 空专题：@State 不能挂 null，用 id=0 当「没有」。 */
function noTopic(): TopicRec {
  return {
    id: 0, kind: KIND_NORMAL, name: '', status: ST_DONE, createdAt: 0, plannedMinutes: 0,
    plannedStartAt: 0, plannedEndAt: 0, repeatMask: 0, endingNotifiedAt: 0, quietNotifiedAfter: 0,
    spans: [], marks: [], summary: '', sections: [], points: [],
    organized: '', verbatim: '', eventDay: '', eventId: '', provider: '', error: '',
    revision: 0, starred: false, digestCount: 0, lateTryAt: 0,
  };
}

/** 空预览：@State 不能挂 null。 */
function noPrev(): TopicRangePreview {
  return { startAt: 0, endAt: 0, events: [], starred: 0, conflict: false, error: '' };
}

/** 「今天 14:32–15:10」这种时间行（跨天会写两个日期）。 */
function whenText(t: TopicRec): string {
  const from: number = Topic.spanFrom(t);
  const to: number = Topic.spanTo(t);
  const dayFrom: string = Topic.daysOf(t).length > 0 ? Topic.daysOf(t)[0] : '';
  const dayTo: string = Topic.daysOf(t).length > 0 ? Topic.daysOf(t)[Topic.daysOf(t).length - 1] : '';
  const sameDay: boolean = dayFrom === dayTo;
  if (sameDay) {
    return `${dayFrom} ${clockText(from)}–${clockText(to)}`;
  }
  return `${dayFrom} ${clockText(from)} – ${dayTo} ${clockText(to)}`;
}

function clockText(ms: number): string {
  const d: Date = new Date(ms);
  const h: number = d.getHours();
  const m: number = d.getMinutes();
  return `${h < 10 ? '0' : ''}${h}:${m < 10 ? '0' : ''}${m}`;
}

/** 「今天」「明天」「后天」或「08-17」。 */
function dayText(ms: number, now: number = Date.now()): string {
  const a: Date = new Date(now);
  a.setHours(0, 0, 0, 0);
  const b: Date = new Date(ms);
  b.setHours(0, 0, 0, 0);
  const diff: number = Math.round((b.getTime() - a.getTime()) / 86400000);
  if (diff === 0) {
    return '今天';
  }
  if (diff === 1) {
    return '明天';
  }
  if (diff === 2) {
    return '后天';
  }
  const d: Date = new Date(ms);
  return `${d.getMonth() + 1 < 10 ? '0' : ''}${d.getMonth() + 1}-${d.getDate() < 10 ? '0' : ''}${d.getDate()}`;
}

/** 预约那一行：什么时候开始、开多久、多久以后。 */
function schedLine(t: TopicRec, now: number = Date.now()): string {
  const start: number = t.plannedStartAt;
  const end: number = t.plannedEndAt > 0 ? t.plannedEndAt : start + 3600000;
  const days: number[] = Topic.daysOfMask(t.repeatMask);
  let when: string = '';
  if (days.length === 7) {
    when = '每天';
  } else if (days.length > 0) {
    let names: string = '';
    for (let i = 0; i < days.length; i++) {
      names += (i > 0 ? '、' : '') + Topic.weekName(days[i]);
    }
    when = `每${names}`;
  }
  if (days.length > 0) {
    return `${when} ${clockText(start)}–${clockText(end)} · ${Topic.minutesText(end - start)}`;
  }
  const left: number = start - now;
  let tail: string = '';
  if (left > 0 && left < 86400000) {
    tail = ` · ${Topic.minutesText(left)}后开始`;
  } else if (left >= 86400000) {
    tail = ` · 还有 ${Math.floor(left / 86400000)} 天`;
  }
  return `${dayText(start, now)} ${clockText(start)}–${clockText(end)} · ${Topic.minutesText(end - start)}${tail}`;
}

@Component
export struct TopicTab {
  /** #226 MainShell 悬浮 Dock 高度：专题列表末尾留白（对齐原版 bottomPadding + 24）。 */
  @Prop bottomPad: number = 0;
  /** 从搜索点进来要直接打开的那一场（原版 TopicUi.openTopic）；0 = 不打开。 */
  @Prop @Watch('onOpenTopic') openTopicId: number = 0;
  @State live: TopicRec = noTopic();
  @State list: TopicRec[] = [];
  @State msg: string = '';
  /** 还没到点的预约（第 38 组：排期与重复）。 */
  @State schedules: TopicRec[] = [];

  // 开始弹层
  @State startOpen: boolean = false;
  @State pickKind: string = KIND_MEETING;
  @State nameText: string = '';
  /** 0 = 我来结束；其它是按分钟（30 / 60 / 120）。 */
  @State pickMinutes: number = 0;

  // 预约弹层
  @State schOpen: boolean = false;
  @State schKind: string = KIND_MEETING;
  @State schName: string = '';
  /** 第几天（0 = 今天，最多往后 30 天）；不用日期滚轮，点 ‹ › 增减。 */
  @State schDayOffset: number = 0;
  @State schHour: number = 9;
  @State schMinute: number = 0;
  @State schDur: number = 60;
  /** 重复的星期（1 周一 … 7 周日），空 = 只这一次。 */
  @State schDays: number[] = [];
  @State schMsg: string = '';

  // 详情
  @State detailId: number = 0;
  @State dTopic: TopicRec = noTopic();
  @State dLines: TranscriptRow[] = [];
  @State dShowLines: boolean = false;
  @State dDelArm: boolean = false;
  @State dBusy: boolean = false;
  @State dMsg: string = '';
  @State dMarkArm: number = 0;

  /* 「补一场过去的专题」：选一段时间，把这段时间里已经整理成的事收成一场。 */
  @State rOpen: boolean = false;
  @State rKind: string = KIND_MEETING;
  @State rName: string = '';
  /** 相对今天的偏移：0=今天，-1=昨天，最多往前 30 天。 */
  @State rDayOffset: number = 0;
  /** 当天第几分钟（0…1425，15 分钟一档）。 */
  @State rFromMin: number = 0;
  @State rToMin: number = 0;
  @State rMsg: string = '';
  @State rPrev: TopicRangePreview = noPrev();

  aboutToAppear(): void {
    this.reload();
    // #247 语音转写页「开始培训专题 ›」：进入专题页直接弹开始面板并选中「培训」。
    if (Runtime.topicStartKind === 'Training') {
      Runtime.topicStartKind = '';
      this.pickKind = KIND_TRAINING;
      this.nameText = '';
      this.pickMinutes = 0;
      this.startOpen = true;
    }
    // 从搜索点进来（原版 SearchSource.Topic → TopicUi.openTopic = hit.id）：直接把这一场打开
    this.onOpenTopic();
    // 上次结束到一半（整理中断/App 被杀）的专题，打开页面就接着出纪要
    this.resumeStuck();
  }

  /** 搜索带过来的专题 id：>0 就打开这一场的详情；页签已经存在时靠 @Watch 再进来一次。 */
  private onOpenTopic(): void {
    if (this.openTopicId > 0) {
      this.openDetail(this.openTopicId);
    }
  }

  private ctx(): common.UIAbilityContext {
    return getContext() as common.UIAbilityContext;
  }

  reload(): void {
    const ctx: common.UIAbilityContext = this.ctx();
    const all: TopicRec[] = Topic.load(ctx);
    const rest: TopicRec[] = [];
    let live: TopicRec = noTopic();
    for (let i = 0; i < all.length; i++) {
      const t: TopicRec = all[i];
      if ((t.status === ST_RUNNING || t.status === ST_PAUSED) && live.id === 0) {
        live = t;
      } else if (t.status === 'Scheduled') {
        // 预约单独一块，不混进「历史专题」清单
      } else {
        // 取消的专题也留在清单里（原版口径：已取消是状态不是删除），带「已取消」标，能再删掉。
        rest.push(t);
      }
    }
    this.live = live;
    this.list = rest;
    this.schedules = Topic.scheduled(ctx);
  }

  /** 打开预约弹层：默认下一个整点（现在 14:20 → 15:00），日期默认今天。 */
  private openSchedule(): void {
    const now: Date = new Date();
    const next: Date = new Date(now.getTime() + 60 * 60000);
    this.schDayOffset = 0;
    this.schHour = next.getHours();
    this.schMinute = 0;
    this.schDur = 60;
    this.schDays = [];
    this.schKind = KIND_MEETING;
    this.schName = '';
    this.schMsg = '';
    if (next.getDate() !== now.getDate()) {
      // 跨过零点（23:20 之后打开）：默认就是明天
      this.schDayOffset = 1;
    }
    this.schOpen = true;
  }

  /** 选中的那一天 0 点（今天 + offset）。 */
  private schDayMs(): number {
    const d: Date = new Date();
    d.setHours(0, 0, 0, 0);
    return d.getTime() + this.schDayOffset * 86400000;
  }

  /** 那天几点：开始时刻。 */
  private schStartMs(): number {
    const day: Date = new Date(this.schDayMs());
    return day.getTime() + this.schHour * 3600000 + this.schMinute * 60000;
  }

  /** 日期步进：只在 0…30 天之间走，不让人约到明年去。 */
  private shiftSchDay(delta: number): void {
    const n: number = this.schDayOffset + delta;
    if (n < 0 || n > 30) {
      return;
    }
    this.schDayOffset = n;
  }

  /** 时间步进：每次 15 分钟，落在 00:00…23:45。 */
  private shiftSchTime(deltaMin: number): void {
    let total: number = this.schHour * 60 + this.schMinute + deltaMin;
    if (total < 0) {
      total = 0;
    }
    if (total > 1440 - 15) {
      total = 1440 - 15;
    }
    this.schHour = Math.floor(total / 60);
    this.schMinute = total % 60;
  }

  /** 「13:00」这种一行时间。 */
  private schClock(): string {
    const hh: string = this.schHour < 10 ? `0${this.schHour}` : `${this.schHour}`;
    const mm: string = this.schMinute < 10 ? `0${this.schMinute}` : `${this.schMinute}`;
    return `${hh}:${mm}`;
  }

  private submitSchedule(): void {
    const ctx: common.UIAbilityContext = this.ctx();
    const start: number = this.schStartMs();
    const end: number = start + this.schDur * 60000;
    const mask: number = Topic.maskOf(this.schDays);
    const r: TopicScheduleResult = Topic.schedule(ctx, this.schKind, this.schName, start, end, mask);
    if (!r.ok) {
      this.schMsg = r.error;
      return;
    }
    this.schOpen = false;
    const fresh: TopicRec | null = Topic.byId(ctx, r.id);
    this.msg = fresh !== null ? `已预约：${schedLine(fresh)}，到点自动开始` : '已预约，到点自动开始';
    this.reload();
  }

  private cancelSchedule(id: number): void {
    const ctx: common.UIAbilityContext = this.ctx();
    if (Topic.cancelSchedule(ctx, id)) {
      this.msg = '已取消这次预约';
    }
    this.reload();
  }

  /** 重复星期的多选开关。 */
  private toggleSchDay(d: number): void {
    const arr: number[] = [];
    let has: boolean = false;
    for (let i = 0; i < this.schDays.length; i++) {
      if (this.schDays[i] === d) {
        has = true;
      } else {
        arr.push(this.schDays[i]);
      }
    }
    if (!has) {
      arr.push(d);
    }
    arr.sort((a: number, b: number): number => a - b);
    this.schDays = arr;
  }

  private hasDay(d: number): boolean {
    for (let i = 0; i < this.schDays.length; i++) {
      if (this.schDays[i] === d) {
        return true;
      }
    }
    return false;
  }

  /** 打开「补一场」：默认对准这天最后一件已经整理成的事；这天没整理就选最近一小时。 */
  private openRange(): void {
    this.rDayOffset = 0;
    this.rMsg = '';
    this.rName = '';
    this.rKind = KIND_MEETING;
    this.alignRangeToDay();
    this.rOpen = true;
    this.refreshRange();
  }

  /** 把「从/到」吸附到这天最后一段有事的时间（15 分钟取整）；没有事就退到最近一小时。 */
  private alignRangeToDay(): void {
    const dayStart: number = this.rangeDayMs();
    const span: number[] = TopicDigest.lastSpanOf(this.ctx(), dayOf(dayStart));
    if (span[1] > 0) {
      let a: number = Math.floor((span[0] - dayStart) / 60000 / 15) * 15;
      let b: number = Math.ceil((span[1] - dayStart) / 60000 / 15) * 15;
      if (a < 0) {
        a = 0;
      }
      if (b > 1425) {
        b = 1425;
      }
      if (b <= a) {
        b = a + 15 <= 1425 ? a + 15 : 1425;
      }
      this.rFromMin = a;
      this.rToMin = b;
      return;
    }
    const now: number = Date.now();
    const nowMin: number = Math.floor((now - dayStart) / 60000 / 15) * 15;
    this.rFromMin = nowMin >= 60 ? nowMin - 60 : 0;
    this.rToMin = nowMin > 0 && nowMin <= 1425 ? nowMin : 1425;
  }

  private rangeDayMs(): number {
    const d: Date = new Date();
    d.setHours(0, 0, 0, 0);
    return d.getTime() + this.rDayOffset * 86400000;
  }

  private rangeFrom(): number {
    return this.rangeDayMs() + this.rFromMin * 60000;
  }

  private rangeTo(): number {
    return this.rangeDayMs() + this.rToMin * 60000;
  }

  private refreshRange(): void {
    this.rPrev = TopicDigest.rangePreview(this.ctx(), this.rangeFrom(), this.rangeTo());
  }

  private shiftRangeDay(delta: number): void {
    const next: number = this.rDayOffset + delta;
    if (next > 0 || next < -30) {
      return;
    }
    this.rDayOffset = next;
    // 换天就重新对准那天最后一段，不用从零点一路点过去。
    this.alignRangeToDay();
    this.refreshRange();
  }

  private shiftRangeTime(isFrom: boolean, delta: number): void {
    let v: number = (isFrom ? this.rFromMin : this.rToMin) + delta;
    if (v < 0) {
      v = 0;
    }
    if (v > 1425) {
      v = 1425;
    }
    if (isFrom) {
      this.rFromMin = v;
    } else {
      this.rToMin = v;
    }
    this.refreshRange();
  }

  private rangeDayText(): string {
    if (this.rDayOffset === 0) {
      return '今天';
    }
    if (this.rDayOffset === -1) {
      return '昨天';
    }
    if (this.rDayOffset === -2) {
      return '前天';
    }
    const d: Date = new Date(this.rangeDayMs());
    return `${d.getMonth() + 1} 月 ${d.getDate()} 日`;
  }

  private minClock(m: number): string {
    const h: number = Math.floor(m / 60);
    const mm: number = m % 60;
    return `${h < 10 ? '0' : ''}${h}:${mm < 10 ? '0' : ''}${mm}`;
  }

  /** 底部那句「会发生什么」：原版 preview 文案的中文版。 */
  private rangePreviewText(): string {
    const p: TopicRangePreview = this.rPrev;
    if (p.error !== '') {
      return p.error;
    }
    if (p.conflict) {
      return '和已有的专题时段重叠了，换个时间';
    }
    let s: string = `${clockText(p.startAt)}–${clockText(p.endAt)}`;
    if (p.events.length > 0) {
      s += `，会把 ${p.events.length} 件事合成一件`;
    } else {
      // 空档建出来的专题必然「没有可用的转写原话」，别让用户白点一次。
      s += '，这段时间还没有整理出的事，换个时间';
    }
    if (p.starred > 0) {
      s += `；其中 ${p.starred} 件标了重点，星标会转到新专题上`;
    }
    return s;
  }

  private submitRange(): void {
    const ctx: common.UIAbilityContext = this.ctx();
    const p: TopicRangePreview = this.rPrev;
    if (p.error !== '') {
      this.rMsg = p.error;
      return;
    }
    if (p.conflict) {
      this.rMsg = '和已有的专题时段重叠了，换个时间';
      return;
    }
    const rec: TopicRec | null = TopicDigest.rangeCreate(ctx, this.rangeFrom(), this.rangeTo(),
      this.rKind, this.rName);
    if (rec === null) {
      this.rMsg = '没建成，换个时间段再试';
      return;
    }
    this.rOpen = false;
    this.msg = `已设为${kindTitle(this.rKind)}，正在合成纪要`;
    this.reload();
    this.openDetail(rec.id);
    this.dBusy = true;
    this.dMsg = '正在合成纪要…';
    TopicDigest.run(ctx, rec.id).then((r: TopicRec | null) => {
      this.dBusy = false;
      this.reload();
      this.openDetail(rec.id);
      if (r !== null && r.status === ST_FAILED) {
        this.dMsg = r.error !== '' ? r.error : '专题生成失败，请重试';
      } else {
        this.dMsg = '纪要已生成';
      }
    });
  }

  /** 卡在「整理中」的专题：后台补跑，不让它一直转圈。 */
  private resumeStuck(): void {
    const ctx: common.UIAbilityContext = this.ctx();
    const all: TopicRec[] = Topic.load(ctx);
    let stuck: number = 0;
    for (let i = 0; i < all.length; i++) {
      if (all[i].status === ST_SUMMARIZING) {
        stuck = all[i].id;
        break;
      }
    }
    if (stuck <= 0) {
      return;
    }
    log('topic_resume_stuck', stuck);
    TopicDigest.run(ctx, stuck).then(() => {
      this.reload();
      if (this.detailId === stuck) {
        this.openDetail(stuck);
      }
    });
  }

  private startTopic(): void {
    const ctx: common.UIAbilityContext = this.ctx();
    const rec: TopicRec | null = Topic.start(ctx, this.pickKind, this.nameText, this.pickMinutes);
    if (rec === null) {
      this.msg = '没开始成功，请再试一次';
      return;
    }
    this.msg = `${kindTitle(rec.kind)}专题已开始，往前多算了 2 分钟`;
    this.startOpen = false;
    this.nameText = '';
    this.pickMinutes = 0;
    this.reload();
  }

  private finishTopic(id: number): void {
    const ctx: common.UIAbilityContext = this.ctx();
    Topic.finish(ctx, id);
    this.reload();
    this.openDetail(id);
    this.dMsg = '专题已结束，转写好后自动出纪要';
    this.dBusy = true;
    TopicDigest.run(ctx, id).then((r: TopicRec | null) => {
      this.dBusy = false;
      this.reload();
      this.openDetail(id);
      if (r !== null && r.status === ST_FAILED) {
        this.dMsg = r.error !== '' ? r.error : '专题生成失败，请重试';
      } else {
        this.dMsg = '';
      }
    });
  }

  private regen(id: number): void {
    const ctx: common.UIAbilityContext = this.ctx();
    const t: TopicRec | null = Topic.byId(ctx, id);
    if (t === null) {
      return;
    }
    Topic.update(ctx, t);
    this.dBusy = true;
    this.dMsg = '正在重新生成…';
    TopicDigest.run(ctx, id).then((r: TopicRec | null) => {
      this.dBusy = false;
      this.reload();
      this.openDetail(id);
      if (r !== null && r.status === ST_FAILED) {
        this.dMsg = r.error !== '' ? r.error : '专题生成失败，请重试';
      } else {
        this.dMsg = '已重新生成';
      }
    });
  }

  private openDetail(id: number): void {
    const ctx: common.UIAbilityContext = this.ctx();
    const t: TopicRec | null = Topic.byId(ctx, id);
    if (t === null) {
      return;
    }
    this.detailId = id;
    this.dTopic = t;
    const rows: TranscriptRow[] = TopicDigest.rowsOf(ctx, t);
    this.dLines = rows.length > 200 ? rows.slice(rows.length - 200) : rows;
    this.dShowLines = false;
    this.dDelArm = false;
    this.dMarkArm = 0;
    // 每次进详情从干净状态开始：上一条详情的「已重新生成」「失败原因」不带过来。
    // 需要提示的调用方在 openDetail 之后再写 dMsg（结束、重新生成两处都是这么做的）。
    this.dMsg = '';
  }

  private markNow(): void {
    const ctx: common.UIAbilityContext = this.ctx();
    if (this.live.id > 0) {
      const id: number = this.live.id;
      Topic.mark(ctx, id);
      const fresh: TopicRec | null = Topic.byId(ctx, id);
      const n: number = fresh !== null ? fresh.marks.length : 0;
      this.msg = `已记下 ${n} 处重点`;
      this.reload();
    }
  }

  build() {
    Stack() {
      Column({ space: 10 }) {
        Row() {
          Blank()
          Text('补一场过去的 ›').fontSize(11).fontColor(AppColors.primary)
            .onClick(() => {
              this.openRange();
            })
        }.width('100%')
        if (this.live.id > 0) {
          this.liveCard()
        } else {
          Column({ space: 6 }) {
            Row({ space: 8 }) {
              Button('开始专题').height(38).fontSize(12).layoutWeight(1)
                .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(11)
                .onClick(() => {
                  this.startOpen = true;
                })
              Button('预约一场').height(38).fontSize(12).layoutWeight(1)
                .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(11)
                .onClick(() => {
                  this.openSchedule();
                })
            }.width('100%')
            Text('会议、培训、访谈、口播稿都能单独记；到点没空点开始，也可以先预约').fontSize(10)
              .fontColor(AppColors.faint).width('100%').maxLines(2)
          }.width('100%').alignItems(HorizontalAlign.Start)
        }
        if (this.msg !== '') {
          Text(this.msg).fontSize(10).fontColor(AppColors.faint).width('100%').maxLines(2)
        }
        if (this.schedules.length > 0) {
          this.scheduleCard()
        }
        if (this.list.length === 0 && this.live.id === 0 && this.schedules.length === 0) {
          Column() {
            EmptyState({
              title: '还没有专题',
              hint: '开始一场专题，这段录音就单独成一场；结束后自动合成一件事并出纪要'
            })
          }.layoutWeight(1).width('100%').justifyContent(FlexAlign.Center)
        } else if (this.list.length === 0) {
          // 正值一场专题（还没结束）：上面已经有进行中的卡，不再顶一句“还没有专题”
          Column().layoutWeight(1)
        } else {
          List({ space: 10 }) {
            ForEach(this.list, (t: TopicRec) => {
              ListItem() {
                this.topicCard(t)
              }
            }, (t: TopicRec) => `tp_${t.id}_${t.revision}_${t.status}`)
            ListItem() {
              // #226 列表满屏滚到 Dock 胶囊后面，末尾留白（bottomPad + 24）。
              Row().height(24 + this.bottomPad)
            }
          }
          .layoutWeight(1).width('100%').scrollBar(BarState.Off)
        }
      }
      .width('100%').height('100%').alignItems(HorizontalAlign.Start)

      if (this.startOpen) {
        Column() {
          this.startSheet()
        }
        .width('100%').height('100%').backgroundColor('#66000000')
        .justifyContent(FlexAlign.Center)
      }
      if (this.schOpen) {
        Column() {
          this.schSheet()
        }
        .width('100%').height('100%').backgroundColor('#66000000')
        .justifyContent(FlexAlign.Center)
      }
      if (this.detailId > 0) {
        Column() {
          this.detailSheet()
        }
        .width('100%').height('100%').backgroundColor('#66000000')
        .justifyContent(FlexAlign.Center)
      }
      if (this.rOpen) {
        Column() {
          this.rangeSheet()
        }
        .width('100%').height('100%').backgroundColor('#66000000')
        .justifyContent(FlexAlign.Center)
      }
    }
    .width('100%').height('100%')
  }

  /** 还没到点的预约：什么时候开、开多久、要不要每个星期都开。 */
  @Builder
  scheduleCard() {
    Column({ space: 8 }) {
      Row({ space: 6 }) {
        StatusPill({ label: '预约', tone: 'primary' })
        Text(`${this.schedules.length} 场等着到点`).fontSize(12).fontColor(AppColors.text)
        Blank()
        Text('新增').fontSize(10).fontColor(AppColors.primary)
          .onClick(() => {
            this.openSchedule();
          })
      }.width('100%')
      ForEach(this.schedules, (t: TopicRec) => {
        Column({ space: 4 }) {
          Row({ space: 6 }) {
            Text(`${kindTitle(t.kind)}${t.name !== '' ? ` · ${t.name}` : ''}`).fontSize(12)
              .fontColor(AppColors.text).layoutWeight(1).maxLines(1)
            Text('取消').fontSize(10).fontColor(AppColors.sub)
              .padding({ left: 8, right: 2, top: 2, bottom: 2 })
              .onClick(() => {
                this.cancelSchedule(t.id);
              })
          }.width('100%')
          Text(schedLine(t)).fontSize(10).fontColor(AppColors.sub).width('100%')
        }
        .width('100%').padding(9).backgroundColor(AppColors.cardSoft).borderRadius(10)
        .alignItems(HorizontalAlign.Start)
      }, (t: TopicRec) => `sc_${t.id}`)
    }
    .width('100%').padding(12).backgroundColor(AppColors.card).borderRadius(12)
    .alignItems(HorizontalAlign.Start)
  }

  @Builder
  liveCard() {
    Column({ space: 8 }) {
      Row({ space: 6 }) {
        Text(`${kindTitle(this.live.kind)}${this.live.status === ST_PAUSED ? '已暂停' : '中'}`)
          .fontSize(14).fontWeight(FontWeight.Medium).fontColor('#FFFFFF')
        StatusPill({
          label: this.live.status === ST_PAUSED ? '暂停中' : '正在录',
          tone: this.live.status === ST_PAUSED ? 'neutral' : 'danger'
        })
        Blank()
        Text(this.live.name !== '' ? this.live.name : '没填名字').fontSize(10).fontColor('#D8F3EC').maxLines(1)
      }.width('100%')
      Text(this.liveLine()).fontSize(11).fontColor('#E6F6F2').width('100%')
      Row({ space: 8 }) {
        Button('★ 记一下').height(32).fontSize(11).layoutWeight(1)
          .backgroundColor('#1E7D74').fontColor('#FFFFFF').borderRadius(9)
          .onClick(() => {
            this.markNow();
          })
        if (this.live.status === ST_RUNNING) {
          Button('暂停').height(32).fontSize(11).layoutWeight(1)
            .backgroundColor('#1E7D74').fontColor('#FFFFFF').borderRadius(9)
            .onClick(() => {
              const ctx: common.UIAbilityContext = this.ctx();
              Topic.pause(ctx, this.live.id);
              this.msg = '已暂停 · 暂停期间说的话不算进专题';
              this.reload();
            })
        } else {
          Button('继续').height(32).fontSize(11).layoutWeight(1)
            .backgroundColor('#1E7D74').fontColor('#FFFFFF').borderRadius(9)
            .onClick(() => {
              const ctx: common.UIAbilityContext = this.ctx();
              Topic.resume(ctx, this.live.id);
              this.msg = '';
              this.reload();
            })
        }
        Button('结束').height(32).fontSize(11).layoutWeight(1)
          .backgroundColor('#B42318').fontColor('#FFFFFF').borderRadius(9)
          .onClick(() => {
            this.finishTopic(this.live.id);
          })
      }.width('100%')
      Row({ space: 6 }) {
        Text(this.live.marks.length > 0 ? `已记下 ${this.live.marks.length} 处重点` : '还没记重点，想到什么点「★ 记一下」')
          .fontSize(9).fontColor('#BFE6DE').layoutWeight(1)
        Text('时间轴与重点 ›').fontSize(9).fontColor('#D8F3EC')
          .onClick(() => {
            this.openDetail(this.live.id);
          })
      }.width('100%')
    }
    .width('100%').padding(13).borderRadius(14)
    .backgroundColor(AppColors.primary)
    .alignItems(HorizontalAlign.Start)
  }

  private liveLine(): string {
    const rec: number = Topic.recordedMs(this.live);
    let s: string = `已 ${Topic.minutesText(rec)}`;
    if (this.live.plannedMinutes > 0) {
      const total: number = this.live.plannedMinutes * 60000;
      const left: number = total - rec;
      s += left > 0 ? ` · 还剩 ${Topic.minutesText(left)}` : ' · 到点了，可以结束或延长';
    }
    return s;
  }

  @Builder
  topicCard(t: TopicRec) {
    Column({ space: 5 }) {
      Row({ space: 6 }) {
        Text(Topic.titleOf(t)).fontSize(14).fontWeight(FontWeight.Medium).fontColor(AppColors.text).maxLines(1)
        StatusPill({ label: kindTitle(t.kind), tone: t.kind === KIND_SCRIPT ? 'primary' : 'neutral' })
        if (t.status === ST_FAILED) {
          StatusPill({ label: '生成失败', tone: 'danger' })
        } else if (t.status === ST_CANCELLED) {
          StatusPill({ label: '已取消', tone: 'neutral' })
        } else if (t.status === ST_SUMMARIZING) {
          StatusPill({ label: '整理中', tone: 'primary' })
        } else if (t.marks.length > 0) {
          StatusPill({ label: `${t.marks.length} 处重点`, tone: 'warn' })
        }
        Blank()
      }.width('100%')
      Text(whenText(t)).fontSize(10).fontColor(AppColors.sub).width('100%')
      if (t.summary !== '') {
        Text(t.summary.replace(/\n+/g, ' ')).fontSize(12).fontColor(AppColors.sub).maxLines(2)
          .textOverflow({ overflow: TextOverflow.Ellipsis }).width('100%')
      } else if (t.status === ST_FAILED) {
        Text(t.error !== '' ? t.error : '这场没有整理出可用内容').fontSize(11).fontColor(AppColors.danger).maxLines(2)
      } else {
        Text(t.status === ST_SUMMARIZING ? '正在合成这件事并写纪要…' : '还没有纪要').fontSize(11).fontColor(AppColors.faint)
      }
    }
    .width('100%').padding(12).backgroundColor(AppColors.card).borderRadius(12)
    .alignItems(HorizontalAlign.Start)
    .onClick(() => {
      this.openDetail(t.id);
    })
  }

  @Builder
  startSheet() {
    Column({ space: 10 }) {
      Row({ space: 8 }) {
        Text('专题录音').fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
        Blank()
        Text('关闭').fontSize(11).fontColor(AppColors.sub)
          .onClick(() => {
            this.startOpen = false;
          })
      }.width('100%')
      Text('先选这一场是什么，整理时按类型出不同的产出').fontSize(10).fontColor(AppColors.faint).width('100%')
      Column({ space: 7 }) {
        ForEach(KINDS, (k: string) => {
          Row({ space: 8 }) {
            Column({ space: 2 }) {
              Text(kindTitle(k)).fontSize(13)
                .fontColor(this.pickKind === k ? AppColors.primary : AppColors.text)
                .fontWeight(this.pickKind === k ? FontWeight.Medium : FontWeight.Normal)
              Text(kindDesc(k)).fontSize(10).fontColor(AppColors.sub).maxLines(2)
            }.layoutWeight(1).alignItems(HorizontalAlign.Start)
            if (this.pickKind === k) {
              StatusPill({ label: '已选', tone: 'primary' })
            }
          }
          .width('100%').padding(10).borderRadius(10)
          .backgroundColor(this.pickKind === k ? AppColors.primarySoft : AppColors.cardSoft)
          .onClick(() => {
            this.pickKind = k;
          })
        }, (k: string) => `kind_${k}`)
      }.width('100%')

      TextInput({ placeholder: '名字，例如：产品讨论会（可不填）', text: this.nameText })
        .height(38).fontSize(12).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
        .onChange((v: string) => {
          this.nameText = v;
        })

      Text('什么时候结束').fontSize(11).fontColor(AppColors.sub).width('100%')
      Row({ space: 6 }) {
        ForEach([0, 30, 60, 120], (m: number) => {
          Button(m === 0 ? '我来结束' : (m < 60 ? `${m} 分钟` : `${m / 60} 小时`))
            .height(30).fontSize(11).layoutWeight(1).padding({ left: 0, right: 0 }).type(ButtonType.Normal)
            .backgroundColor(this.pickMinutes === m ? AppColors.primary : AppColors.cardSoft)
            .fontColor(this.pickMinutes === m ? AppColors.onAccent : AppColors.sub).borderRadius(9)
            .onClick(() => {
              this.pickMinutes = m;
            })
        }, (m: number) => `pm_${m}`)
      }.width('100%')
      Text('到点会提醒，可以延长；一次最长 4 小时。').fontSize(9).fontColor(AppColors.faint).width('100%')

      Button(`开始${kindTitle(this.pickKind)}`).height(38).fontSize(13).width('100%')
        .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(12)
        .onClick(() => {
          this.startTopic();
        })
    }
    .width('100%').height('86%').padding(14).backgroundColor(AppColors.card).borderRadius(16)
    .alignItems(HorizontalAlign.Start)
    .position({ x: 0, y: '7%' })
  }

  /** 预约弹层：哪天、几点、开多久、要不要每个星期都开。 */
  @Builder
  schSheet() {
    Column({ space: 10 }) {
      Row({ space: 8 }) {
        Text('预约一场专题').fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
        Blank()
        Text('关闭').fontSize(11).fontColor(AppColors.sub)
          .onClick(() => {
            this.schOpen = false;
          })
      }.width('100%')
      Text('到点自动开始、单独成一场，结束后照常出纪要；一次最长 4 小时').fontSize(10)
        .fontColor(AppColors.faint).width('100%')

      Scroll() {
        Column({ space: 8 }) {
          Flex({ wrap: FlexWrap.Wrap }) {
            ForEach(KINDS, (k: string) => {
              Button(kindTitle(k)).height(30).fontSize(11).type(ButtonType.Normal).borderRadius(9)
                .padding({ left: 12, right: 12 })
                .backgroundColor(this.schKind === k ? AppColors.primary : AppColors.cardSoft)
                .fontColor(this.schKind === k ? AppColors.onAccent : AppColors.sub)
                .margin({ right: 6, bottom: 6 })
                .onClick(() => {
                  this.schKind = k;
                })
            }, (k: string) => `sk_${k}`)
          }.width('100%')

          TextInput({ placeholder: '名字，例如：周例会（可不填）', text: this.schName })
            .height(38).fontSize(12).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
            .onChange((v: string) => {
              this.schName = v;
            })

          Text('哪天').fontSize(10).fontColor(AppColors.sub).width('100%')
          // 不用日期滚轮：它自己占掉半屏，把下面全挤出去了。点 ‹ › 一天一天走，最多 30 天。
          Row({ space: 8 }) {
            Button('‹').width(44).height(34).fontSize(16).type(ButtonType.Normal)
              .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(9)
              .enabled(this.schDayOffset > 0)
              .onClick(() => {
                this.shiftSchDay(-1);
              })
            Text(this.schDayText()).fontSize(13).fontColor(AppColors.text).layoutWeight(1)
              .textAlign(TextAlign.Center)
            Button('›').width(44).height(34).fontSize(16).type(ButtonType.Normal)
              .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(9)
              .enabled(this.schDayOffset < 30)
              .onClick(() => {
                this.shiftSchDay(1);
              })
          }.width('100%')

          Text('几点开始').fontSize(10).fontColor(AppColors.sub).width('100%')
          // 时间也不用滚轮：TextPicker 一样不认 .height()，实际吃掉近 400px。改 ‹ › 每次 15 分钟。
          Row({ space: 8 }) {
            Button('‹').width(44).height(34).fontSize(16).type(ButtonType.Normal)
              .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(9)
              .enabled(this.schHour * 60 + this.schMinute > 0)
              .onClick(() => {
                this.shiftSchTime(-15);
              })
            Text(this.schClock()).fontSize(15).fontColor(AppColors.text).layoutWeight(1)
              .textAlign(TextAlign.Center)
            Button('›').width(44).height(34).fontSize(16).type(ButtonType.Normal)
              .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(9)
              .enabled(this.schHour * 60 + this.schMinute < 1440 - 15)
              .onClick(() => {
                this.shiftSchTime(15);
              })
          }.width('100%')

          Text('开多久').fontSize(10).fontColor(AppColors.sub).width('100%')
          Flex({ wrap: FlexWrap.Wrap }) {
            ForEach([15, 30, 45, 60, 90, 120], (m: number) => {
              Button(m < 60 ? `${m} 分钟` : `${m / 60} 小时`).height(28).fontSize(10)
                .type(ButtonType.Normal).borderRadius(8).padding({ left: 8, right: 8 })
                .backgroundColor(this.schDur === m ? AppColors.primary : AppColors.cardSoft)
                .fontColor(this.schDur === m ? AppColors.onAccent : AppColors.sub)
                .margin({ right: 4 })
                .onClick(() => {
                  this.schDur = m;
                })
            }, (m: number) => `sd_${m}`)
          }.width('100%')

          Text('重复（不选就这一次）').fontSize(10).fontColor(AppColors.sub).width('100%')
          Flex({ wrap: FlexWrap.Wrap }) {
            ForEach([1, 2, 3, 4, 5, 6, 7], (d: number) => {
              Button(Topic.weekName(d)).height(30).fontSize(11).type(ButtonType.Normal).borderRadius(9)
                .padding({ left: 10, right: 10 })
                .backgroundColor(this.hasDay(d) ? AppColors.primary : AppColors.cardSoft)
                .fontColor(this.hasDay(d) ? AppColors.onAccent : AppColors.sub)
                .margin({ right: 5, bottom: 6 })
                .onClick(() => {
                  this.toggleSchDay(d);
                })
            }, (d: number) => `sw_${d}`)
          }.width('100%')

        }
        .width('100%').alignItems(HorizontalAlign.Start)
      }
      .layoutWeight(1).width('100%').scrollBar(BarState.Off).align(Alignment.TopStart)

      // 预览、报错和按钮钉在底部：中间内容再多也不用滑到底才能约，冲突提示也不该藏进滚动区。
      if (this.schMsg !== '') {
        Text(this.schMsg).fontSize(11).fontColor(AppColors.danger).width('100%').maxLines(2)
      }
      Text(this.schPreview()).fontSize(10).fontColor(AppColors.faint).width('100%').maxLines(2)
      Button('预约这一场').height(38).fontSize(13).width('100%')
        .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(12)
        .onClick(() => {
          this.submitSchedule();
        })
    }
    .width('100%').height('92%').padding(14).backgroundColor(AppColors.card).borderRadius(16)
    .alignItems(HorizontalAlign.Start)
    .position({ x: 0, y: '4%' })
  }

  /**
   * 「补一场过去的专题」弹层：选哪天、从几点到几点，底部先把会发生什么说清楚再让点。
   * 对齐原版 RsSheet("设为专题") 的时间段一支（TopicUi.kt 的 previewFromRange / createFromRange）。
   */
  @Builder
  rangeSheet() {
    Column({ space: 10 }) {
      Row({ space: 8 }) {
        Text('补一场过去的专题').fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
        Blank()
        Text('关闭').fontSize(11).fontColor(AppColors.sub)
          .onClick(() => {
            this.rOpen = false;
          })
      }.width('100%')
      Text('把这段时间里已经整理成的事收成一场；原本标了重点的，星标会转到专题上').fontSize(10)
        .fontColor(AppColors.faint).width('100%').maxLines(2)

      Scroll() {
        Column({ space: 8 }) {
          Flex({ wrap: FlexWrap.Wrap }) {
            ForEach(KINDS, (k: string) => {
              Button(kindTitle(k)).height(30).fontSize(11).type(ButtonType.Normal).borderRadius(9)
                .padding({ left: 12, right: 12 })
                .backgroundColor(this.rKind === k ? AppColors.primary : AppColors.cardSoft)
                .fontColor(this.rKind === k ? AppColors.onAccent : AppColors.sub)
                .margin({ right: 6, bottom: 6 })
                .onClick(() => {
                  this.rKind = k;
                })
            }, (k: string) => `rk_${k}`)
          }.width('100%')

          TextInput({ placeholder: '名字（可不填）', text: this.rName })
            .height(38).fontSize(12).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
            .onChange((v: string) => {
              this.rName = v;
            })

          Text('哪一天').fontSize(10).fontColor(AppColors.sub).width('100%')
          Row({ space: 8 }) {
            Button('‹').width(44).height(34).fontSize(16).type(ButtonType.Normal)
              .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(9)
              .enabled(this.rDayOffset > -30)
              .onClick(() => {
                this.shiftRangeDay(-1);
              })
            Text(this.rangeDayText()).fontSize(13).fontColor(AppColors.text).layoutWeight(1)
              .textAlign(TextAlign.Center)
            Button('›').width(44).height(34).fontSize(16).type(ButtonType.Normal)
              .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(9)
              .enabled(this.rDayOffset < 0)
              .onClick(() => {
                this.shiftRangeDay(1);
              })
          }.width('100%')

          Text('从几点').fontSize(10).fontColor(AppColors.sub).width('100%')
          // 一刻钟太细：补一场往常常要退几个小时，加「-1h / +1h」每次一小时。
          Row({ space: 6 }) {
            Text('-1h').width(48).height(34).fontSize(11).fontColor(AppColors.sub)
              .backgroundColor(AppColors.cardSoft).borderRadius(9).textAlign(TextAlign.Center)
              .enabled(this.rFromMin > 0)
              .onClick(() => {
                this.shiftRangeTime(true, -60);
              })
            Button('‹').width(40).height(34).fontSize(16).type(ButtonType.Normal)
              .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(9)
              .enabled(this.rFromMin > 0)
              .onClick(() => {
                this.shiftRangeTime(true, -15);
              })
            Text(this.minClock(this.rFromMin)).fontSize(15).fontColor(AppColors.text).layoutWeight(1)
              .textAlign(TextAlign.Center)
            Button('›').width(40).height(34).fontSize(16).type(ButtonType.Normal)
              .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(9)
              .enabled(this.rFromMin < 1425)
              .onClick(() => {
                this.shiftRangeTime(true, 15);
              })
            Text('+1h').width(48).height(34).fontSize(11).fontColor(AppColors.sub)
              .backgroundColor(AppColors.cardSoft).borderRadius(9).textAlign(TextAlign.Center)
              .enabled(this.rFromMin < 1425)
              .onClick(() => {
                this.shiftRangeTime(true, 60);
              })
          }.width('100%')

          Text('到几点').fontSize(10).fontColor(AppColors.sub).width('100%')
          Row({ space: 6 }) {
            Text('-1h').width(48).height(34).fontSize(11).fontColor(AppColors.sub)
              .backgroundColor(AppColors.cardSoft).borderRadius(9).textAlign(TextAlign.Center)
              .enabled(this.rToMin > 15)
              .onClick(() => {
                this.shiftRangeTime(false, -60);
              })
            Button('‹').width(40).height(34).fontSize(16).type(ButtonType.Normal)
              .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(9)
              .enabled(this.rToMin > 15)
              .onClick(() => {
                this.shiftRangeTime(false, -15);
              })
            Text(this.minClock(this.rToMin)).fontSize(15).fontColor(AppColors.text).layoutWeight(1)
              .textAlign(TextAlign.Center)
            Button('›').width(40).height(34).fontSize(16).type(ButtonType.Normal)
              .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(9)
              .enabled(this.rToMin < 1425)
              .onClick(() => {
                this.shiftRangeTime(false, 15);
              })
            Text('+1h').width(48).height(34).fontSize(11).fontColor(AppColors.sub)
              .backgroundColor(AppColors.cardSoft).borderRadius(9).textAlign(TextAlign.Center)
              .enabled(this.rToMin < 1425)
              .onClick(() => {
                this.shiftRangeTime(false, 60);
              })
          }.width('100%')
        }
        .width('100%').alignItems(HorizontalAlign.Start)
      }
      .layoutWeight(1).width('100%').scrollBar(BarState.Off).align(Alignment.TopStart)

      // 预览与按钮钉在底部：会覆盖到哪一段、收几件事、有没有重点，点之前必须看得到。
      if (this.rMsg !== '') {
        Text(this.rMsg).fontSize(11).fontColor(AppColors.danger).width('100%').maxLines(2)
      }
      Text(this.rangePreviewText()).fontSize(10)
        .fontColor(this.rPrev.error !== '' || this.rPrev.conflict || this.rPrev.events.length === 0
          ? AppColors.danger : AppColors.faint)
        .width('100%').maxLines(3)
      Button(`设为${kindTitle(this.rKind)}专题`).height(38).fontSize(13).width('100%')
        .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(12)
        .enabled(this.rPrev.error === '' && !this.rPrev.conflict && this.rPrev.events.length > 0)
        .onClick(() => {
          this.submitRange();
        })
    }
    .width('100%').height('86%').padding(14).backgroundColor(AppColors.card).borderRadius(16)
    .alignItems(HorizontalAlign.Start)
    .position({ x: 0, y: '7%' })
  }

  /** 预约弹层底部那句「会发生什么」：写清第一次在哪天、以后是不是每周。 */
  private schPreview(): string {
    const start: number = this.schStartMs();
    const end: number = start + this.schDur * 60000;
    if (this.schDays.length === 0) {
      return `只这一次：${dayText(start)} ${clockText(start)}–${clockText(end)}`;
    }
    let names: string = '';
    for (let i = 0; i < this.schDays.length; i++) {
      names += (i > 0 ? '、' : '') + Topic.weekName(this.schDays[i]);
    }
    const head: string = this.schDays.length === 7 ? '每天' : `每${names}`;
    return `${head} ${clockText(start)}–${clockText(end)}，第一次是${dayText(start)}`;
  }

  /** 「今天 12-16 周三」这种一行日期。 */
  private schDayText(): string {
    const ms: number = this.schDayMs();
    const d: Date = new Date(ms);
    const mm: string = d.getMonth() + 1 < 10 ? `0${d.getMonth() + 1}` : `${d.getMonth() + 1}`;
    const dd: string = d.getDate() < 10 ? `0${d.getDate()}` : `${d.getDate()}`;
    return `${dayText(ms)} ${mm}-${dd} ${Topic.weekName(Topic.isoDay(ms))}`;
  }

  @Builder
  detailSheet() {
    Column({ space: 10 }) {
      Row({ space: 8 }) {
        Column({ space: 2 }) {
          Text(Topic.titleOf(this.dTopic)).fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
          Text(`${kindTitle(this.dTopic.kind)} · ${whenText(this.dTopic)} · 已录 ${Topic.minutesText(Topic.recordedMs(this.dTopic))}`)
            .fontSize(10).fontColor(AppColors.sub)
        }.layoutWeight(1).alignItems(HorizontalAlign.Start)
        Text('关闭').fontSize(11).fontColor(AppColors.sub)
          .onClick(() => {
            this.detailId = 0;
          })
      }.width('100%')

      if (this.dMsg !== '') {
        Text(this.dMsg).fontSize(10)
          .fontColor(this.dMsg.includes('失败') ? AppColors.danger : AppColors.primary).width('100%').maxLines(3)
      }
      if (this.dTopic.status === ST_SUMMARIZING || this.dBusy) {
        Text('正在合成这件事并写纪要…').fontSize(11).fontColor(AppColors.primary).width('100%')
      }
      if (this.dTopic.status === ST_FAILED && this.dTopic.error !== '' && this.dMsg === '') {
        // 生成失败的原因要留在详情里，否则点开只看到空纪要，不知道为什么会这样
        Text(this.dTopic.error).fontSize(10).fontColor(AppColors.danger).width('100%').maxLines(3)
      }

      Scroll() {
        Column({ space: 10 }) {
          // 录制时间轴
          Column({ space: 4 }) {
            Text(`录制时间轴 · ${this.dTopic.marks.length} 处重点`).fontSize(11).fontColor(AppColors.text)
              .fontWeight(FontWeight.Medium).width('100%')
            ForEach(this.dTopic.spans, (s: TopicSpan, i: number) => {
              Row({ space: 6 }) {
                Text(`${i + 1}`).fontSize(9).fontColor(AppColors.faint).width(14)
                Text(`${clockText(s.startAt)}–${s.endAt > 0 ? clockText(s.endAt) : '进行中'}`)
                  .fontSize(11).fontColor(AppColors.sub)
                Blank()
                Text(Topic.minutesText((s.endAt > 0 ? s.endAt : Date.now()) - s.startAt))
                  .fontSize(9).fontColor(AppColors.faint)
              }.width('100%')
            }, (s: TopicSpan, i: number) => `sp_${i}_${s.startAt}`)
            ForEach(this.dTopic.marks, (m: TopicMark) => {
              Row({ space: 6 }) {
                Text(`★ ${clockText(m.at)}`).fontSize(11).fontColor(AppColors.amber)
                Blank()
                Text(this.dMarkArm === m.at ? '确定撤销？' : '撤销').fontSize(9)
                  .fontColor(this.dMarkArm === m.at ? AppColors.danger : AppColors.faint)
                  .onClick(() => {
                    const ctx: common.UIAbilityContext = this.ctx();
                    if (this.dMarkArm === m.at) {
                      Topic.unmark(ctx, this.dTopic.id, m.at);
                      this.dMarkArm = 0;
                      this.openDetail(this.dTopic.id);
                    } else {
                      this.dMarkArm = m.at;
                    }
                  })
              }.width('100%')
            }, (m: TopicMark) => `mk_${m.at}`)
          }
          .width('100%').padding(10).backgroundColor(AppColors.cardSoft).borderRadius(11)
          .alignItems(HorizontalAlign.Start)

          // 纪要
          if (this.dTopic.sections.length > 0) {
            ForEach(this.dTopic.sections, (s: TopicSection) => {
              this.sectionBlock(s)
            }, (s: TopicSection) => `sec_${s.key}`)
          } else if (this.dTopic.summary !== '') {
            Column({ space: 4 }) {
              Text('合成的这件事').fontSize(11).fontColor(AppColors.text).fontWeight(FontWeight.Medium).width('100%')
              Text(this.dTopic.summary).fontSize(12).fontColor(AppColors.sub).width('100%')
            }.width('100%').padding(10).backgroundColor(AppColors.cardSoft).borderRadius(11)
            .alignItems(HorizontalAlign.Start)
          }

          // 这段时间的原话
          Column({ space: 4 }) {
            Row({ space: 6 }) {
              Text(`这段时间的原话 · ${this.dLines.length} 句`).fontSize(11).fontColor(AppColors.text)
                .fontWeight(FontWeight.Medium)
              Blank()
              Text(this.dShowLines ? '收起 ⌃' : '展开 ⌄').fontSize(10).fontColor(AppColors.primary)
                .onClick(() => {
                  this.dShowLines = !this.dShowLines;
                })
            }.width('100%')
            if (this.dShowLines) {
              ForEach(this.dLines, (r: TranscriptRow) => {
                Row({ space: 6 }) {
                  Text(clockText(r.startMs)).fontSize(9).fontColor(AppColors.faint).width(34)
                  Text(r.spkName !== '' ? r.spkName : '未知').fontSize(9).fontColor(AppColors.sub).width(40).maxLines(1)
                  Text(r.text).fontSize(11).fontColor(AppColors.text).layoutWeight(1)
                }.width('100%').alignItems(VerticalAlign.Top)
              }, (r: TranscriptRow) => `dl_${r.id}`)
            }
          }
          .width('100%').padding(10).backgroundColor(AppColors.cardSoft).borderRadius(11)
          .alignItems(HorizontalAlign.Start)

          Row({ space: 8 }) {
            // 进行中/暂停的专题还没有可生成的内容，重新生成没意义，只留取消出口。
            if (this.dTopic.status !== ST_RUNNING && this.dTopic.status !== ST_PAUSED) {
              Button(this.dBusy ? '正在重新生成' : '重新生成').height(32).fontSize(11).layoutWeight(1)
                .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(9)
                .enabled(!this.dBusy)
                .onClick(() => {
                  this.regen(this.dTopic.id);
                })
            }
            // 任何状态都要有出口：进行中/暂停给「取消专题」，其余给「删除专题」。
            Button(this.dDelArm
              ? (this.dTopic.status === ST_RUNNING || this.dTopic.status === ST_PAUSED ? '确定取消？' : '确定删除？')
              : (this.dTopic.status === ST_RUNNING || this.dTopic.status === ST_PAUSED ? '取消专题' : '删除专题'))
              .height(32).fontSize(11).layoutWeight(1)
              .backgroundColor(this.dDelArm ? AppColors.dangerSoft : AppColors.cardSoft)
              .fontColor(this.dDelArm ? AppColors.danger : AppColors.sub).borderRadius(9)
              .onClick(() => {
                const ctx: common.UIAbilityContext = this.ctx();
                if (!this.dDelArm) {
                  this.dDelArm = true;
                  return;
                }
                if (this.dTopic.status === ST_RUNNING || this.dTopic.status === ST_PAUSED) {
                  Topic.cancel(ctx, this.dTopic.id);
                  this.msg = '已取消这条专题';
                  this.detailId = 0;
                  this.reload();
                } else {
                  TopicDigest.dropTopicEvent(ctx, this.dTopic.id);
                  Topic.remove(ctx, this.dTopic.id);
                  this.detailId = 0;
                  this.reload();
                }
              })
          }.width('100%')
          Text(this.dTopic.status === ST_RUNNING || this.dTopic.status === ST_PAUSED
            ? '取消后：这条专题作废，这段原话留在原文里；录音和原话不删。'
            : '删除后：合成的事和纪要删除，原话留在原文里；录音和原话不删。')
            .fontSize(9).fontColor(AppColors.faint).width('100%')
        }
        .width('100%').alignItems(HorizontalAlign.Start)
      }
      .layoutWeight(1).width('100%').scrollBar(BarState.Off).align(Alignment.TopStart)
    }
    .width('100%').height('92%').padding(14).backgroundColor(AppColors.card).borderRadius(16)
    .alignItems(HorizontalAlign.Start)
    .position({ x: 0, y: '4%' })
  }

  @Builder
  sectionBlock(s: TopicSection) {
    Column({ space: 4 }) {
      Text(s.label).fontSize(11).fontColor(AppColors.text).fontWeight(FontWeight.Medium).width('100%')
      if (s.kind === 'text') {
        Text(s.text).fontSize(12).fontColor(AppColors.sub).width('100%')
      } else {
        ForEach(s.items, (it: string) => {
          Row({ space: 5 }) {
            Text(s.kind === 'check' ? '☐' : '·').fontSize(11).fontColor(AppColors.faint)
            Text(it).fontSize(12).fontColor(AppColors.sub).layoutWeight(1)
          }.width('100%').alignItems(VerticalAlign.Top)
        }, (it: string, i: number) => `si_${s.key}_${i}_${it.length}`)
      }
    }
    .width('100%').padding(10).backgroundColor(AppColors.cardSoft).borderRadius(11)
    .alignItems(HorizontalAlign.Start)
  }
}
