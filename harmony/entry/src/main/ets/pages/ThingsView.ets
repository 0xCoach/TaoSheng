/**
 * 寻物页签（对齐原版 ui/things/ThingsUi.kt）。
 *
 * 一屏搞定四件事：找东西（搜索 + 四个筛选）、看一样东西的经过、确认新位置、手动记一下。
 * 数据全走 core/Things.ets，模型拆句走 core/ThingsExtract.ets；这里只管显示与交互。
 */
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { AppColors, EmptyState, StatusPill } from '../common/AppUi';
import { Things, ThingView, ThingRec, ThingPending, ThingDraft,
  ACTION_PLACED, ACTION_LENT, ACTION_RETURNED, ACTION_TAKEN,
  STATUS_ACCEPTED, OWNER_MINE, OWNER_FAMILY, OWNER_OTHERS } from '../core/Things';
import { ThingsExtract } from '../core/ThingsExtract';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

/** 按地方分组的一组。 */
interface PlaceGroup {
  key: string;
  at: number;
  items: ThingView[];
}

@Component
export struct ThingsTab {
  /** #226 MainShell 悬浮 Dock 高度：列表末尾留白与「记一下」FAB 上移量（对齐原版 bottomPadding）。 */
  @Prop bottomPad: number = 0;
  @State query: string = '';
  /** 0 全部 / 1 按地方 / 2 带走了 / 3 借出去的（对齐 ThingFilter）。 */
  @State filter: number = 0;
  @State list: ThingView[] = [];
  @State groups: PlaceGroup[] = [];
  @State pend: ThingPending[] = [];
  @State msg: string = '';

  // 详情
  @State detailId: string = '';
  @State detailRecs: ThingRec[] = [];
  @State detailMsg: string = '';
  /** 详情头的名字/状态行缓存：确认后列表可能被筛掉，不能靠 list 反查。 */
  @State dName: string = '';
  @State dSub: string = '';
  @State dLent: boolean = false;
  @State renameOn: boolean = false;
  @State renameText: string = '';
  @State delArm: boolean = false;
  @State recDelArm: string = '';

  // 待确认面板
  @State pendOpen: boolean = false;
  @State pendFold: boolean = false;
  @State allArm: string = '';

  // 单条确认
  @State confirmId: string = '';
  @State cName: string = '';
  @State cAction: string = ACTION_PLACED;
  @State cPlace: string = '';
  @State cWho: string = '';
  @State cOwner: string = OWNER_MINE;
  @State cAsNew: boolean = false;
  @State cSameName: string = '';
  @State cSource: string = '';

  // 手动记
  @State addOpen: boolean = false;
  @State addText: string = '';
  @State addBusy: boolean = false;
  @State addMsg: string = '';
  @State drafts: ThingDraft[] = [];
  @State draftsParsed: boolean = true;
  /** 「记个新位置」时锁定的那样东西。 */
  @State addThingId: string = '';

  aboutToAppear(): void {
    this.reload();
  }

  private ctx(): common.UIAbilityContext {
    return getContext() as common.UIAbilityContext;
  }

  /** 读一遍数据并按当前筛选算好列表；任何改动之后都调它。 */
  reload(): void {
    const ctx: common.UIAbilityContext = this.ctx();
    const all: ThingView[] = Things.search(ctx, this.query);
    const kept: ThingView[] = [];
    for (let i = 0; i < all.length; i++) {
      const t: ThingView = all[i];
      if (this.filter === 2 && t.latest.action !== ACTION_TAKEN) {
        continue;
      }
      if (this.filter === 3 && t.latest.action !== ACTION_LENT) {
        continue;
      }
      kept.push(t);
    }
    this.list = kept;
    this.groups = this.buildGroups(kept);
    this.pend = Things.pending(ctx);
    log('thing_reload', `${this.filter}:${kept.length}:${this.pend.length}`);
  }

  /** 按地方：放着的按 place 分组（组内最新时间排序），「带走了」「没记地方」垫后。 */
  private buildGroups(items: ThingView[]): PlaceGroup[] {
    const keys: string[] = [];
    const map: Map<string, PlaceGroup> = new Map<string, PlaceGroup>();
    const tailTaken: PlaceGroup = { key: '带走了', at: 0, items: [] };
    const tailNoPlace: PlaceGroup = { key: '没记地方', at: 0, items: [] };
    for (let i = 0; i < items.length; i++) {
      const t: ThingView = items[i];
      const a: string = t.latest.action;
      let key: string = '';
      if (a === ACTION_TAKEN) {
        tailTaken.items.push(t);
        tailTaken.at = Math.max(tailTaken.at, t.latest.at);
        continue;
      }
      if (a === ACTION_LENT) {
        continue;
      }
      const place: string = a === ACTION_PLACED ? t.latest.place : t.latest.place;
      if (place.trim() === '') {
        tailNoPlace.items.push(t);
        tailNoPlace.at = Math.max(tailNoPlace.at, t.latest.at);
        continue;
      }
      key = place.trim();
      let g: PlaceGroup | undefined = map.get(key);
      if (g === undefined) {
        g = { key: key, at: 0, items: [] };
        map.set(key, g);
        keys.push(key);
      }
      g.items.push(t);
      g.at = Math.max(g.at, t.latest.at);
    }
    const out: PlaceGroup[] = [];
    for (let i = 0; i < keys.length; i++) {
      const g: PlaceGroup | undefined = map.get(keys[i]);
      if (g !== undefined) {
        out.push(g);
      }
    }
    out.sort((x: PlaceGroup, y: PlaceGroup) => y.at - x.at);
    if (tailTaken.items.length > 0) {
      out.push(tailTaken);
    }
    if (tailNoPlace.items.length > 0) {
      out.push(tailNoPlace);
    }
    return out;
  }

  /** 待确认里 3 天内 / 更早的拆分（原版：更早的折起来）。 */
  private pendRecent(): ThingPending[] {
    const now: number = Date.now();
    const out: ThingPending[] = [];
    for (let i = 0; i < this.pend.length; i++) {
      if (now - this.pend[i].rec.at < 3 * 86400000) {
        out.push(this.pend[i]);
      }
    }
    return out;
  }

  private pendOlder(): ThingPending[] {
    const now: number = Date.now();
    const out: ThingPending[] = [];
    for (let i = 0; i < this.pend.length; i++) {
      if (now - this.pend[i].rec.at >= 3 * 86400000) {
        out.push(this.pend[i]);
      }
    }
    return out;
  }

  private openDetail(id: string): void {
    this.detailId = id;
    this.detailMsg = '';
    this.renameOn = false;
    this.renameText = '';
    this.delArm = false;
    this.recDelArm = '';
    const v: ThingView | undefined = Things.thing(this.ctx(), id);
    this.detailRecs = Things.history(this.ctx(), id);
    if (v !== undefined) {
      this.renameText = v.name;
      this.dName = v.name;
      this.dSub = Things.statusLine(v);
      this.dLent = v.latest.action === ACTION_LENT;
    } else {
      this.dName = '';
      this.dSub = '';
      this.dLent = false;
    }
    log('thing_open', id);
  }

  private closeDetail(): void {
    this.detailId = '';
    this.renameOn = false;
    this.delArm = false;
    this.recDelArm = '';
  }

  /** 打开单条确认：字段预填模型给的值，sameAs 时多问一句。 */
  private openConfirm(p: ThingPending): void {
    this.confirmId = p.rec.id;
    this.cName = p.rec.name;
    this.cAction = p.rec.action;
    this.cPlace = p.rec.place;
    this.cWho = p.rec.who;
    this.cOwner = p.rec.owner;
    this.cAsNew = false;
    this.cSameName = p.sameAsName;
    this.cSource = p.rec.sourceText;
    log('thing_confirm_open', p.rec.id);
  }

  private doConfirm(): void {
    if (this.cName.trim() === '') {
      this.msg = '东西的名字不能空着。';
      return;
    }
    if (this.cAction === ACTION_PLACED && this.cPlace.trim() === '') {
      this.msg = '「放在」要写清放哪儿。';
      return;
    }
    if (this.cAction === ACTION_LENT && this.cWho.trim() === '') {
      this.msg = '「借给」要写清借给谁。';
      return;
    }
    Things.accept(this.ctx(), this.confirmId,
      ThingsExtract.editOf(this.cName, this.cAction, this.cPlace, this.cWho, this.cOwner),
      this.cAsNew);
    this.confirmId = '';
    this.msg = '记下了。';
    this.reload();
  }

  private startAdd(thingId: string): void {
    this.addOpen = true;
    this.addThingId = thingId;
    this.addText = '';
    this.addMsg = '';
    this.drafts = [];
    this.draftsParsed = true;
    if (thingId !== '') {
      const v: ThingView | undefined = Things.thing(this.ctx(), thingId);
      if (v !== undefined) {
        this.addText = `${v.name}`;
      }
    }
  }

  private async doParse(): Promise<void> {
    const raw: string = this.addText.trim();
    if (raw === '') {
      return;
    }
    this.addBusy = true;
    this.addMsg = '正在拆…';
    const out = await ThingsExtract.manual(this.ctx(), raw);
    this.drafts = out.items;
    this.draftsParsed = out.parsed;
    if (this.addThingId !== '') {
      // 「记个新位置」：不论模型怎么归，都挂到当前这样东西上。
      for (let i = 0; i < this.drafts.length; i++) {
        this.drafts[i].thingId = this.addThingId;
      }
    }
    this.addBusy = false;
    this.addMsg = out.parsed ? '' : '没能自动拆开，已按原话填好，改一下再记下。';
    log('thing_draft', `${this.drafts.length}:${out.parsed}`);
  }

  private doAdd(): void {
    let n: number = 0;
    for (let i = 0; i < this.drafts.length; i++) {
      if (this.drafts[i].name.trim() !== '') {
        n++;
      }
    }
    if (n === 0) {
      this.addMsg = '先写点东西再记。';
      return;
    }
    ThingsExtract.saveManual(this.ctx(), this.drafts, this.addText.trim());
    this.addOpen = false;
    this.addThingId = '';
    this.drafts = [];
    this.addText = '';
    this.msg = `记下 ${n} 样。`;
    this.reload();
  }

  build() {
    Stack({ alignContent: Alignment.BottomEnd }) {
      Column({ space: 10 }) {
        this.searchBar()
        this.filterBar()
        if (this.msg !== '') {
          Text(this.msg).fontSize(10).fontColor(AppColors.primary).width('100%')
        }
        if (this.pend.length > 0) {
          this.pendingBanner()
        }
        this.listArea()
      }
      .width('100%')
      .height('100%')
      .alignItems(HorizontalAlign.Start)

      Button('记一下')
        .height(44).fontSize(13).fontColor('#FFFFFF').padding({ left: 18, right: 18 })
        .backgroundColor(AppColors.primary).borderRadius(22)
        .shadow({ radius: 10, color: '#33000000', offsetY: 3 })
        .margin({ right: 4, bottom: 12 + this.bottomPad })
        .onClick(() => {
          this.startAdd('');
        })

      if (this.detailId !== '') {
        this.detailSheet()
      }
      if (this.pendOpen) {
        this.pendingSheet()
      }
      if (this.confirmId !== '') {
        this.confirmSheet()
      }
      if (this.addOpen) {
        this.addSheet()
      }
    }
    .width('100%')
    .height('100%')
  }

  @Builder
  searchBar() {
    Column({ space: 6 }) {
      TextInput({ placeholder: '找东西，或搜地方：书柜、抽屉…', text: this.query })
        .height(42).fontSize(13).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(12)
        .placeholderColor(AppColors.faint)
        .onChange((v: string) => {
          this.query = v;
          this.reload();
        })
      Text('物品记录随时间线整理更新；急用时可点「记一下」，也可以手动记下。')
        .fontSize(10).fontColor(AppColors.faint).width('100%')
    }
    .width('100%')
    .alignItems(HorizontalAlign.Start)
  }

  @Builder
  filterBar() {
    Row({ space: 6 }) {
      ForEach([0, 1, 2, 3], (f: number) => {
        Button(this.filterName(f))
          .layoutWeight(1).height(30).fontSize(11).padding(0)
          .backgroundColor(this.filter === f ? AppColors.primary : AppColors.card)
          .fontColor(this.filter === f ? AppColors.onAccent : AppColors.sub)
          .borderRadius(15)
          .onClick(() => {
            this.filter = f;
            this.reload();
          })
      }, (f: number) => `tf_${f}`)
    }
    .width('100%')
  }

  private filterName(f: number): string {
    if (f === 0) {
      return '全部';
    }
    if (f === 1) {
      return '按地方';
    }
    if (f === 2) {
      return '带走了';
    }
    return '借出去的';
  }

  @Builder
  pendingBanner() {
    Row({ space: 8 }) {
      StatusPill({ label: '寻物', tone: 'warn' })
      Text(`有 ${this.pend.length} 条位置等你确认`).fontSize(12).fontColor(AppColors.text)
      Blank()
      Text('去确认 ›').fontSize(12).fontColor(AppColors.primary)
    }
    .width('100%').padding({ left: 12, right: 12, top: 10, bottom: 10 })
    .backgroundColor(AppColors.amberSoft).borderRadius(12)
    .onClick(() => {
      this.pendOpen = true;
      this.pendFold = false;
      this.allArm = '';
    })
  }

  @Builder
  listArea() {
    Scroll() {
      Column({ space: 8 }) {
        if (this.list.length === 0) {
          this.emptyBlock()
        } else if (this.filter === 1) {
          ForEach(this.groups, (g: PlaceGroup) => {
            Column({ space: 6 }) {
              Row({ space: 6 }) {
                Text(g.key).fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.sub)
                Text(`${g.items.length}`).fontSize(10).fontColor(AppColors.faint)
              }.width('100%')
              ForEach(g.items, (t: ThingView) => {
                this.thingCard(t)
              }, (t: ThingView) => `g_${g.key}_${t.id}`)
            }
            .width('100%')
            .alignItems(HorizontalAlign.Start)
            .margin({ bottom: 6 })
          }, (g: PlaceGroup) => `pg_${g.key}`)
        } else {
          ForEach(this.list, (t: ThingView) => {
            this.thingCard(t)
          }, (t: ThingView) => `th_${t.id}`)
        }
        Blank().height(60 + this.bottomPad)
      }
      .width('100%')
      .alignItems(HorizontalAlign.Start)
    }
    .width('100%')
    .layoutWeight(1)
    .scrollBar(BarState.Off)
    .align(Alignment.TopStart)
  }

  @Builder
  emptyBlock() {
    if (this.query.trim() !== '') {
      EmptyState({
        title: `没找到「${this.query.trim()}」。`,
        hint: '换个词试试，或者点右下角自己记一下。',
      })
    } else if (this.filter === 2) {
      EmptyState({ title: '没有带走的东西', hint: '' })
    } else if (this.filter === 3) {
      EmptyState({ title: '没有借出去的东西', hint: '' })
    } else {
      EmptyState({
        title: '还没记过东西放哪。',
        hint: '说过「钥匙放抽屉了」这类话，就会记在这里。也可以点右下角，自己记一下。',
      })
    }
  }

  private tagOf(t: ThingView): string {
    const a: string = t.latest.action;
    if (a === ACTION_PLACED) {
      return '放着';
    }
    if (a === ACTION_LENT) {
      return '借出';
    }
    if (a === ACTION_TAKEN) {
      return '带走了';
    }
    return '已还回';
  }

  private tagTone(t: ThingView): string {
    const a: string = t.latest.action;
    if (a === ACTION_PLACED) {
      return 'success';
    }
    if (a === ACTION_LENT) {
      return 'warn';
    }
    if (a === ACTION_TAKEN) {
      return 'danger';
    }
    return 'neutral';
  }

  @Builder
  thingCard(t: ThingView) {
    Column({ space: 5 }) {
      Row({ space: 6 }) {
        Text(t.name).fontSize(14).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
          .maxLines(1).layoutWeight(1).textOverflow({ overflow: TextOverflow.Ellipsis })
        StatusPill({ label: this.tagOf(t), tone: this.tagTone(t) })
        if (t.latest.action === ACTION_LENT) {
          // 原版这里只是个提示药丸，不是按钮：点卡片进详情才动手，免得在首页误触改状态。
          Text('已还').fontSize(10).fontColor(AppColors.primary)
            .padding({ left: 9, right: 9, top: 3, bottom: 3 })
            .backgroundColor(AppColors.primarySoft).borderRadius(12)
        }
      }.width('100%')
      Text(Things.statusLine(t)).fontSize(12).fontColor(AppColors.sub).width('100%')
        .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
      Row({ space: 6 }) {
        Text(`${Things.stamp(t.latest.at)} · ${t.latest.origin === 'Live' ? '说的' : '记的'}`)
          .fontSize(9).fontColor(AppColors.faint)
        if (t.hasPending) {
          Text('有新位置待确认').fontSize(9).fontColor(AppColors.amber)
        }
        Blank()
        Text(`${t.records} 条经过`).fontSize(9).fontColor(AppColors.faint)
      }.width('100%')
    }
    .width('100%')
    .padding(12)
    .backgroundColor(AppColors.card)
    .borderRadius(12)
    .alignItems(HorizontalAlign.Start)
    .onClick(() => {
      this.openDetail(t.id);
    })
  }

  @Builder
  detailSheet() {
    Column({ space: 8 }) {
      Column({ space: 10 }) {
        Row({ space: 8 }) {
          Text(this.detailName()).fontSize(17).fontWeight(FontWeight.Bold).fontColor(AppColors.text)
            .layoutWeight(1).maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
          Button('关闭').height(28).fontSize(11).padding({ left: 10, right: 10 })
            .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(14)
            .onClick(() => {
              this.closeDetail();
            })
        }.width('100%')

        if (this.detailSub() !== '') {
          Text(this.detailSub()).fontSize(12).fontColor(AppColors.sub).width('100%')
        }

        if (this.renameOn) {
          Row({ space: 6 }) {
            TextInput({ placeholder: '名字', text: this.renameText })
              .height(38).fontSize(13).layoutWeight(1).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line })
              .borderRadius(10)
              .onChange((v: string) => {
                this.renameText = v;
              })
            Button('存').width(46).height(32).fontSize(11).padding(0)
              .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(12)
              .onClick(() => {
                Things.rename(this.ctx(), this.detailId, this.renameText);
                this.renameOn = false;
                this.openDetail(this.detailId);
                this.reload();
              })
          }.width('100%')
        }

        Text('经过').fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.sub).width('100%')
        ForEach(this.detailRecs, (r: ThingRec) => {
          Column({ space: 3 }) {
            Row({ space: 6 }) {
              Text(Things.actionLine(r)).fontSize(12).fontColor(AppColors.text).layoutWeight(1)
              Text(Things.stamp(r.at)).fontSize(9).fontColor(AppColors.faint)
              Button(this.recDelArm === r.id ? '确认删除' : '删').height(24).fontSize(10)
                .padding({ left: 8, right: 8 })
                .backgroundColor(this.recDelArm === r.id ? AppColors.dangerSoft : AppColors.cardSoft)
                .fontColor(this.recDelArm === r.id ? AppColors.danger : AppColors.faint)
                .borderRadius(12)
                .onClick(() => {
                  if (this.recDelArm !== r.id) {
                    this.recDelArm = r.id;
                    setTimeout(() => {
                      this.recDelArm = '';
                    }, 3000);
                    return;
                  }
                  Things.deleteRecord(this.ctx(), r.id);
                  this.recDelArm = '';
                  this.detailRecs = Things.history(this.ctx(), this.detailId);
                  this.reload();
                })
            }.width('100%')
            if (r.sourceText !== '') {
              Text(`「${r.sourceText}」`).fontSize(10).fontColor(AppColors.faint).width('100%')
                .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
            }
          }
          .width('100%').padding(9).backgroundColor(AppColors.cardSoft).borderRadius(10)
          .alignItems(HorizontalAlign.Start)
        }, (r: ThingRec) => `dh_${r.id}_${this.recDelArm}`)

        if (this.detailMsg !== '') {
          Text(this.detailMsg).fontSize(10).fontColor(AppColors.danger).width('100%')
        }

        Row({ space: 8 }) {
          Button('改名').height(34).fontSize(12).layoutWeight(1)
            .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(10)
            .onClick(() => {
              this.renameOn = !this.renameOn;
            })
          Button('记个新位置').height(34).fontSize(12).layoutWeight(1)
            .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(10)
            .onClick(() => {
              this.closeDetail();
              this.startAdd(this.detailId);
            })
        }.width('100%')

        if (this.detailIsLent()) {
          Button('已还回来了').height(38).fontSize(13).width('100%')
            .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(12)
            .onClick(() => {
              Things.markReturned(this.ctx(), this.detailId, '');
              this.detailMsg = '记了一条「还回来了」。';
              this.openDetail(this.detailId);
              this.reload();
            })
        }

        Button(this.delArm ? '真的要删掉这样东西？' : '删除这样东西').height(34).fontSize(12).width('100%')
          .backgroundColor(this.delArm ? AppColors.dangerSoft : AppColors.cardSoft)
          .fontColor(this.delArm ? AppColors.danger : AppColors.faint)
          .borderRadius(10)
          .onClick(() => {
            if (!this.delArm) {
              this.delArm = true;
              setTimeout(() => {
                this.delArm = false;
              }, 3000);
              return;
            }
            Things.deleteThing(this.ctx(), this.detailId);
            this.closeDetail();
            this.msg = '已删掉这样东西。';
            this.reload();
          })

        Text('删除只删这里的记录，原话还在。').fontSize(9).fontColor(AppColors.faint).width('100%')
      }
      .width('100%')
      .padding(14)
      .backgroundColor(AppColors.card)
      .borderRadius(16)
      .alignItems(HorizontalAlign.Start)
    }
    .width('100%')
    .height('100%')
    .padding(14)
    .backgroundColor('#66000000')
    .justifyContent(FlexAlign.Center)
    .onClick(() => {
    })
  }

  private detailName(): string {
    return this.dName;
  }

  private detailSub(): string {
    return this.dSub;
  }

  private detailIsLent(): boolean {
    return this.dLent;
  }

  @Builder
  pendingSheet() {
    Column({ space: 8 }) {
      Column({ space: 9 }) {
        Row({ space: 8 }) {
          Text('待确认').fontSize(17).fontWeight(FontWeight.Bold).fontColor(AppColors.text)
          Blank()
          Button('关闭').height(28).fontSize(11).padding({ left: 10, right: 10 })
            .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(14)
            .onClick(() => {
              this.pendOpen = false;
              this.allArm = '';
            })
        }.width('100%')
        Text('这几条是从原话里挑出来的，确认一下再记进寻物。')
          .fontSize(10).fontColor(AppColors.faint).width('100%')

        Scroll() {
          Column({ space: 7 }) {
            ForEach(this.pendRecent(), (p: ThingPending) => {
              this.pendRow(p)
            }, (p: ThingPending) => `pr_${p.rec.id}`)
            if (this.pendOlder().length > 0) {
              Row({ space: 6 }) {
                Text(this.pendFold ? `更早的 ${this.pendOlder().length} 条 ›` :
                  `收起更早的 ${this.pendOlder().length} 条`).fontSize(11).fontColor(AppColors.sub)
              }
              .width('100%')
              .onClick(() => {
                this.pendFold = !this.pendFold;
              })
              if (this.pendFold) {
                ForEach(this.pendOlder(), (p: ThingPending) => {
                  this.pendRow(p)
                }, (p: ThingPending) => `po_${p.rec.id}`)
              }
            }
          }
          .width('100%')
          .alignItems(HorizontalAlign.Start)
        }
        .width('100%')
        .layoutWeight(1)
        .scrollBar(BarState.Off)
        .align(Alignment.TopStart)

        if (this.pend.length > 1) {
          Row({ space: 8 }) {
            Button('全部记下').height(34).fontSize(12).layoutWeight(1)
              .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(10)
              .onClick(() => {
                const ids: string[] = [];
                for (let i = 0; i < this.pend.length; i++) {
                  ids.push(this.pend[i].rec.id);
                }
                Things.setAll(this.ctx(), ids, STATUS_ACCEPTED);
                this.pendOpen = false;
                this.msg = `记下 ${ids.length} 条。`;
                this.reload();
              })
            Button(this.allArm === 'ignore' ? '全部忽略？再点一下' : '全部忽略')
              .height(34).fontSize(12).layoutWeight(1)
              .backgroundColor(this.allArm === 'ignore' ? AppColors.dangerSoft : AppColors.cardSoft)
              .fontColor(this.allArm === 'ignore' ? AppColors.danger : AppColors.sub)
              .borderRadius(10)
              .onClick(() => {
                if (this.allArm !== 'ignore') {
                  this.allArm = 'ignore';
                  setTimeout(() => {
                    this.allArm = '';
                  }, 3000);
                  return;
                }
                const ids: string[] = [];
                for (let i = 0; i < this.pend.length; i++) {
                  ids.push(this.pend[i].rec.id);
                }
                for (let i = 0; i < ids.length; i++) {
                  Things.ignore(this.ctx(), ids[i]);
                }
                this.pendOpen = false;
                this.allArm = '';
                this.msg = `忽略了 ${ids.length} 条。`;
                this.reload();
              })
          }.width('100%')
        }
      }
      .width('100%')
      .height('86%')
      .padding(14)
      .backgroundColor(AppColors.card)
      .borderRadius(16)
      .alignItems(HorizontalAlign.Start)
    }
    .width('100%')
    .height('100%')
    .padding(14)
    .backgroundColor('#66000000')
    .justifyContent(FlexAlign.Center)
  }

  @Builder
  pendRow(p: ThingPending) {
    Column({ space: 4 }) {
      Text(Things.cardLine(p.rec)).fontSize(13).fontColor(AppColors.text).width('100%')
        .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
      if (p.sameAsName !== '') {
        Text(`是之前的「${p.sameAsName}」吗？`).fontSize(10).fontColor(AppColors.amber).width('100%')
      }
      Row({ space: 6 }) {
        Text(`${Things.stamp(p.rec.at)}${p.rec.sourceText !== '' ? ` · ${p.rec.sourceText}` : ''}`)
          .fontSize(9).fontColor(AppColors.faint).layoutWeight(1).maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
        Button('忽略').height(26).fontSize(10).padding({ left: 9, right: 9 })
          .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(13)
          .onClick(() => {
            Things.ignore(this.ctx(), p.rec.id);
            this.reload();
          })
        Button('记下').height(26).fontSize(10).padding({ left: 12, right: 12 })
          .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(13)
          .onClick(() => {
            this.openConfirm(p);
          })
      }.width('100%')
    }
    .width('100%').padding(10).backgroundColor(AppColors.cardSoft).borderRadius(11)
    .alignItems(HorizontalAlign.Start)
  }

  @Builder
  confirmSheet() {
    Column({ space: 9 }) {
      Column({ space: 9 }) {
        Text('确认一下').fontSize(17).fontWeight(FontWeight.Bold).fontColor(AppColors.text)
          .width('100%')
        if (this.cSource !== '') {
          Column({ space: 3 }) {
            Text(this.cSource).fontSize(11).fontColor(AppColors.sub).width('100%')
              .maxLines(3).textOverflow({ overflow: TextOverflow.Ellipsis })
            Text('原话').fontSize(9).fontColor(AppColors.faint).width('100%')
          }
          .width('100%').padding(9).backgroundColor(AppColors.cardSoft).borderRadius(10)
          .alignItems(HorizontalAlign.Start)
        }
        if (this.cSameName !== '') {
          Text(`这是之前的「${this.cSameName}」吗？`).fontSize(11).fontColor(AppColors.amber)
            .width('100%')
          Row({ space: 8 }) {
            Button('是，更新位置').height(32).fontSize(11).layoutWeight(1)
              .backgroundColor(!this.cAsNew ? AppColors.primarySoft : AppColors.cardSoft)
              .fontColor(!this.cAsNew ? AppColors.primary : AppColors.sub).borderRadius(10)
              .onClick(() => {
                this.cAsNew = false;
              })
            Button('不是，新的一样').height(32).fontSize(11).layoutWeight(1)
              .backgroundColor(this.cAsNew ? AppColors.primarySoft : AppColors.cardSoft)
              .fontColor(this.cAsNew ? AppColors.primary : AppColors.sub).borderRadius(10)
              .onClick(() => {
                this.cAsNew = true;
              })
          }.width('100%')
        }
        this.editFields()
        Text(ThingsExtract.preview(this.cName, this.cAction, this.cPlace, this.cWho))
          .fontSize(11).fontColor(AppColors.primary).width('100%')
        Row({ space: 8 }) {
          Button('记下').height(38).fontSize(13).layoutWeight(1)
            .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(12)
            .onClick(() => {
              this.doConfirm();
            })
          Button('不对，忽略').height(38).fontSize(12).layoutWeight(1)
            .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(12)
            .onClick(() => {
              Things.ignore(this.ctx(), this.confirmId);
              this.confirmId = '';
              this.reload();
            })
        }.width('100%')
      }
      .width('100%')
      .padding(14)
      .backgroundColor(AppColors.card)
      .borderRadius(16)
      .alignItems(HorizontalAlign.Start)
    }
    .width('100%')
    .height('100%')
    .padding(14)
    .backgroundColor('#66000000')
    .justifyContent(FlexAlign.Center)
  }

  /** 东西 / 动作 / 位置 / 借给谁（原版 ThingEditFields）。 */
  @Builder
  editFields() {
    Column({ space: 6 }) {
      TextInput({ placeholder: '东西', text: this.cName })
        .height(38).fontSize(13).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
        .onChange((v: string) => {
          this.cName = v;
        })
      Row({ space: 6 }) {
        ForEach([ACTION_PLACED, ACTION_TAKEN, ACTION_LENT, ACTION_RETURNED], (a: string) => {
          Button(Things.actionTitle(a)).height(28).fontSize(10).layoutWeight(1).padding(0)
            .backgroundColor(this.cAction === a ? AppColors.primary : AppColors.cardSoft)
            .fontColor(this.cAction === a ? AppColors.onAccent : AppColors.sub).borderRadius(9)
            .onClick(() => {
              this.cAction = a;
            })
        }, (a: string) => `ca_${a}`)
      }.width('100%')
      if (this.cAction === ACTION_LENT) {
        TextInput({ placeholder: '借给谁', text: this.cWho })
          .height(38).fontSize(13).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
          .onChange((v: string) => {
            this.cWho = v;
          })
      }
      if (this.cAction !== ACTION_TAKEN) {
        TextInput({
          placeholder: this.cAction === ACTION_RETURNED ? '还回来放哪了（可不填）' : '放在哪',
          text: this.cPlace,
        })
          .height(38).fontSize(13).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
          .onChange((v: string) => {
            this.cPlace = v;
          })
      }
      Row({ space: 6 }) {
        ForEach([OWNER_MINE, OWNER_FAMILY, OWNER_OTHERS], (o: string) => {
          Button(Things.ownerTitle(o)).height(26).fontSize(10).layoutWeight(1).padding(0)
            .backgroundColor(this.cOwner === o ? AppColors.primarySoft : AppColors.card)
            .fontColor(this.cOwner === o ? AppColors.primary : AppColors.faint).borderRadius(9)
            .onClick(() => {
              this.cOwner = o;
            })
        }, (o: string) => `co_${o}`)
      }.width('100%')
    }
    .width('100%')
  }

  @Builder
  addSheet() {
    Column({ space: 8 }) {
      Column({ space: 9 }) {
        Row({ space: 8 }) {
          Text(this.drafts.length > 1 ? `记下 ${this.drafts.length} 样` : '记一下东西放哪')
            .fontSize(17).fontWeight(FontWeight.Bold).fontColor(AppColors.text).layoutWeight(1)
          Button('关闭').height(28).fontSize(11).padding({ left: 10, right: 10 })
            .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(14)
            .onClick(() => {
              this.addOpen = false;
              this.addThingId = '';
              this.drafts = [];
            })
        }.width('100%')

        if (this.drafts.length === 0) {
          Text('像平时说话一样写，几样东西写在一起也行。').fontSize(10).fontColor(AppColors.faint)
            .width('100%')
          TextArea({ placeholder: '例如：护照放书柜第二层了，充电宝借给老王了', text: this.addText })
            .height(84).fontSize(13).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
            .onChange((v: string) => {
              this.addText = v;
            })
          if (this.addMsg !== '') {
            Text(this.addMsg).fontSize(10).fontColor(AppColors.faint).width('100%')
          }
          Button(this.addBusy ? '正在拆…' : '生成').height(38).fontSize(13).width('100%')
            .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(12)
            .enabled(!this.addBusy)
            .onClick(() => {
              this.doParse();
            })
        }

        if (this.drafts.length > 0) {
          if (!this.draftsParsed) {
            Text('没能自动拆开，已按原话填好，改一下再记下。').fontSize(10).fontColor(AppColors.amber)
              .width('100%')
          }
          Scroll() {
            Column({ space: 8 }) {
              ForEach(this.drafts, (d: ThingDraft, i: number) => {
                Column({ space: 5 }) {
                  Row({ space: 6 }) {
                    Text(ThingsExtract.preview(d.name, d.action, d.place, d.who))
                      .fontSize(12).fontColor(AppColors.text).layoutWeight(1).maxLines(2)
                      .textOverflow({ overflow: TextOverflow.Ellipsis })
                    Button('删掉').height(24).fontSize(10).padding({ left: 8, right: 8 })
                      .backgroundColor(AppColors.card).fontColor(AppColors.faint).borderRadius(12)
                      .onClick(() => {
                        const keep: ThingDraft[] = [];
                        for (let k = 0; k < this.drafts.length; k++) {
                          if (k !== i) {
                            keep.push(this.drafts[k]);
                          }
                        }
                        this.drafts = keep;
                      })
                  }.width('100%')
                  TextInput({ placeholder: '东西', text: d.name })
                    .height(34).fontSize(12).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(9)
                    .onChange((v: string) => {
                      d.name = v;
                      this.drafts = this.drafts.slice();
                    })
                  Row({ space: 6 }) {
                    ForEach([ACTION_PLACED, ACTION_TAKEN, ACTION_LENT, ACTION_RETURNED], (a: string) => {
                      Button(Things.actionTitle(a)).height(26).fontSize(10).layoutWeight(1).padding(0)
                        .backgroundColor(d.action === a ? AppColors.primary : AppColors.card)
                        .fontColor(d.action === a ? AppColors.onAccent : AppColors.sub).borderRadius(8)
                        .onClick(() => {
                          d.action = a;
                          this.drafts = this.drafts.slice();
                        })
                    }, (a: string) => `da_${i}_${a}`)
                  }.width('100%')
                  if (d.action === ACTION_LENT) {
                    TextInput({ placeholder: '借给谁', text: d.who })
                      .height(34).fontSize(12).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(9)
                      .onChange((v: string) => {
                        d.who = v;
                      })
                  }
                  if (d.action !== ACTION_TAKEN) {
                    TextInput({
                      placeholder: d.action === ACTION_RETURNED ? '还回来放哪了（可不填）' : '放在哪',
                      text: d.place,
                    })
                      .height(34).fontSize(12).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(9)
                      .onChange((v: string) => {
                        d.place = v;
                      })
                  }
                }
                .width('100%').padding(10).backgroundColor(AppColors.cardSoft).borderRadius(11)
                .alignItems(HorizontalAlign.Start)
              }, (d: ThingDraft, i: number) => `dr_${i}_${d.action}`)
            }
            .width('100%')
            .alignItems(HorizontalAlign.Start)
          }
          .width('100%')
          .layoutWeight(1)
          .scrollBar(BarState.Off)
          .align(Alignment.TopStart)

          Button(`记下 ${this.drafts.length} 样`).height(38).fontSize(13).width('100%')
            .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(12)
            .onClick(() => {
              this.doAdd();
            })
        }
      }
      .width('100%')
      .height('78%')
      .padding(14)
      .backgroundColor(AppColors.card)
      .borderRadius(16)
      .alignItems(HorizontalAlign.Start)
    }
    .width('100%')
    .height('100%')
    .padding(14)
    .backgroundColor('#66000000')
    .justifyContent(FlexAlign.Center)
  }
}
