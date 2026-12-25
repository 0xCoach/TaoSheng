/**
 * 停录时段（免打扰规则）编辑页——对齐原版 ui/verify/QuietSection.kt。
 *
 * 三条界面口径：
 * 1. 列表每行一条（名字 / 时间 / 重复 / 开关），点行进入编辑，底部「添加时段」。
 * 2. 时段进行中要显眼：行上打「进行中」，顶部写清几点恢复。
 * 3. 编辑只用一张卡：名字、开始/结束（滚轮）、重复（预设 + 七天点选）、保存、删除。
 *    删除要二次确认，避免手滑把整夜规则删掉。
 */
import { router } from '@kit.ArkUI';
import { common } from '@kit.AbilityKit';
import { AppColors, AppHeader, AppMetrics, SectionCard } from '../common/AppUi';
import { Nav } from '../common/Nav';
import { Quiet, QuietRule, QuietWindow, ALL_DAYS, WORKDAYS, WEEKEND } from '../core/Quiet';
import { QuietResume } from '../core/QuietResume';
import { hilog } from '@kit.PerformanceAnalysisKit';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function range2(n: number): string[] {
  const out: string[] = [];
  for (let i = 0; i < n; i++) {
    out.push(i < 10 ? `0${i}` : `${i}`);
  }
  return out;
}

const HOURS: string[] = range2(24);
const MINUTES: string[] = range2(60);

@Entry
@Component
struct QuietPage {
  @State rules: QuietRule[] = [];
  @State activeText: string = '';
  @State headerHint: string = '';
  @State msg: string = '';
  /** '' = 不在编辑；否则为规则 id；新增时是 'new' */
  @State editingId: string = '';
  @State fName: string = '';
  @State fStartH: number = 23;
  @State fStartM: number = 0;
  @State fEndH: number = 7;
  @State fEndM: number = 0;
  @State fDays: number = ALL_DAYS;
  @State fEnabled: boolean = true;
  @State editingEnd: boolean = false;
  @State delConfirm: boolean = false;
  private timer: number = -1;

  aboutToAppear(): void {
    const ctx = getContext() as common.UIAbilityContext;
    Quiet.load(ctx);
    this.refresh();
    this.timer = setInterval(() => {
      this.refresh();
    }, 20000);
  }

  aboutToDisappear(): void {
    if (this.timer !== -1) {
      clearInterval(this.timer);
      this.timer = -1;
    }
  }

  private refresh(): void {
    this.rules = Quiet.all().slice();
    const on: number = this.rules.filter((r: QuietRule) => r.enabled).length;
    const now: number = Date.now();
    const w: QuietWindow | null = Quiet.active(now);
    if (w !== null) {
      this.activeText = `现在在「${w.rule.name}」时段内 · ${Quiet.clock(w.endsAt)} 结束，打开即续录`;
      this.headerHint = `${w.rule.name}中`;
    } else if (Quiet.inWindow(now)) {
      // 时段还在，但本段被「现在恢复」跳过了：必须说清是跳过，别让人以为规则没生效
      this.activeText = '本段已手动恢复录音 · 本段结束前不会再停录，下个时段照旧';
      this.headerHint = '本段已恢复';
    } else {
      this.activeText = on === 0 ? '没有开启的时段，全天正常录音' : `已开启 ${on} 条时段`;
      this.headerHint = on === 0 ? '未开启' : `${on} 条已开启`;
    }
  }

  private startAdd(): void {
    this.editingId = 'new';
    this.fName = '';
    this.fStartH = 23;
    this.fStartM = 0;
    this.fEndH = 7;
    this.fEndM = 0;
    this.fDays = ALL_DAYS;
    this.fEnabled = true;
    this.editingEnd = false;
    this.delConfirm = false;
    this.msg = '';
  }

  private startEdit(r: QuietRule): void {
    this.editingId = r.id;
    this.fName = r.name;
    this.fStartH = Math.floor(r.startMinute / 60);
    this.fStartM = r.startMinute % 60;
    this.fEndH = Math.floor(r.endMinute / 60);
    this.fEndM = r.endMinute % 60;
    this.fDays = r.days;
    this.fEnabled = r.enabled;
    this.editingEnd = false;
    this.delConfirm = false;
    this.msg = '';
  }

  private applyTemplate(name: string, startMinute: number, endMinute: number, days: number): void {
    this.fName = name;
    this.fStartH = Math.floor(startMinute / 60);
    this.fStartM = startMinute % 60;
    this.fEndH = Math.floor(endMinute / 60);
    this.fEndM = endMinute % 60;
    this.fDays = days;
  }

  private toggleDay(i: number): void {
    const bit: number = 1 << i;
    this.fDays = (this.fDays & bit) !== 0 ? (this.fDays & ~bit) : (this.fDays | bit);
  }

  private saveRule(): void {
    const startMinute: number = this.fStartH * 60 + this.fStartM;
    const endMinute: number = this.fEndH * 60 + this.fEndM;
    if (this.fDays === 0) {
      this.msg = '至少要选一天';
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const id: string = this.editingId === 'new' ? `q${Date.now()}` : this.editingId;
    const rule: QuietRule = {
      id: id,
      name: this.fName.trim() === '' ? '停录' : this.fName.trim(),
      startMinute: startMinute,
      endMinute: endMinute,
      days: this.fDays,
      enabled: this.fEnabled
    };
    Quiet.save(ctx, rule);
    log('quiet_ui_save', `${id}:${startMinute}-${endMinute}:${this.fDays}`);
    this.resyncReminder();
    this.editingId = '';
    this.refresh();
    this.msg = '已保存，立刻按新规则判断是否停录';
  }

  private deleteRule(id: string): void {
    const ctx = getContext() as common.UIAbilityContext;
    Quiet.remove(ctx, id);
    this.resyncReminder();
    this.editingId = '';
    this.delConfirm = false;
    this.refresh();
    this.msg = '已删除该时段';
  }

  /**
   * 规则一动，原来那条"到点恢复"提醒就指着旧的结束时刻，必须按新规则重排。
   * 不重排的后果：改了停录时间，夜里到点却按老时间弹/不弹。
   */
  private resyncReminder(): void {
    const ctx = getContext() as common.UIAbilityContext;
    QuietResume.sync(ctx, Quiet.active(Date.now()), Date.now());
  }

  private fStartTotal(): number {
    return this.fStartH * 60 + this.fStartM;
  }

  private fEndTotal(): number {
    return this.fEndH * 60 + this.fEndM;
  }

  private isNow(r: QuietRule): boolean {
    const w: QuietWindow | null = Quiet.active(Date.now());
    return w !== null && w.rule.id === r.id;
  }

  @Builder
  private rowOf(r: QuietRule) {
    Column({ space: 4 }) {
      Row({ space: 8 }) {
        Text(r.name).fontSize(14).fontColor(r.enabled ? AppColors.text : AppColors.sub)
        if (this.isNow(r)) {
          Text('进行中').fontSize(9).fontColor(AppColors.primary)
            .backgroundColor(AppColors.primarySoft).borderRadius(8)
            .padding({ left: 6, right: 6, top: 2, bottom: 2 })
        }
        Blank()
        Toggle({ type: ToggleType.Switch, isOn: r.enabled })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            const ctx = getContext() as common.UIAbilityContext;
            const next: QuietRule = {
              id: r.id, name: r.name, startMinute: r.startMinute, endMinute: r.endMinute,
              days: r.days, enabled: on
            };
            Quiet.save(ctx, next);
            this.resyncReminder();
            this.refresh();
            this.msg = on ? `已开启「${r.name}」` : `已关闭「${r.name}」`;
          })
      }.width('100%')

      Text(`${Quiet.spanText(r.startMinute, r.endMinute)} · ${Quiet.daysText(r.days)} · ${Quiet.durationText(r.startMinute, r.endMinute)}`)
        .fontSize(11).fontColor(AppColors.faint).width('100%')
    }
    .width('100%')
    .padding({ top: 8, bottom: 8 })
    .onClick(() => {
      this.startEdit(r);
    })
  }

  @Builder
  private timeCard(label: string, isEnd: boolean) {
    Column({ space: 2 }) {
      Row({ space: 4 }) {
        Text(label).fontSize(10).fontColor(AppColors.faint)
        if (isEnd && this.fEndTotal() <= this.fStartTotal()) {
          Text('次日').fontSize(9).fontColor(AppColors.primary)
            .backgroundColor(AppColors.primarySoft).borderRadius(6)
            .padding({ left: 4, right: 4, top: 1, bottom: 1 })
        }
      }
      Text(isEnd ? this.endLabel() : this.startLabel())
        .fontSize(22).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
    }
    .layoutWeight(1)
    .padding({ top: 8, bottom: 8 })
    .backgroundColor(AppColors.cardSoft)
    .borderRadius(12)
  }

  /**
   * 不用 TextPicker：页面本身是 Scroll，滚轮和滚动抢同一套竖向手势，
   * 真机上滑滚轮会变成滚页面（16:00–07:00 改成 16:00–18:00 试了 11 次没动）。
   * 改成「时 ±1 / 分 ±5」步进，点几下就到，且不会跟页面滚动打架。
   */
  @Builder
  private stepBtn(text: string, code: number) {
    Button(text).height(32).width(32).fontSize(16).padding(0)
      .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(16)
      .onClick(() => {
        this.step(code);
      })
  }

  private step(code: number): void {
    // 一律换算成「一天里的分钟数」再加减：时/分各自循环的话，分钟从 0 减到 55 时小时不减，
    // 18:00 点一下「分 −」会变成 18:55（时间反而更晚），跨小时进位/借位全靠这一步兜住。
    const isStart: boolean = code <= 3;
    const delta: number = (code % 2 === 0) ? -1 : 1;
    const unit: number = (code <= 1 || (code >= 4 && code <= 5)) ? 60 : 5;
    const cur: number = isStart ? (this.fStartH * 60 + this.fStartM) : (this.fEndH * 60 + this.fEndM);
    const next: number = (((cur + delta * unit) % 1440) + 1440) % 1440;
    if (isStart) {
      this.fStartH = Math.floor(next / 60);
      this.fStartM = next % 60;
    } else {
      this.fEndH = Math.floor(next / 60);
      this.fEndM = next % 60;
    }
  }

  @Builder
  private timeRow(label: string, isStart: boolean) {
    Row({ space: 4 }) {
      Text(label).fontSize(11).fontColor(AppColors.sub).width(32)
      this.stepBtn('−', isStart ? 0 : 4)
      Text(`${isStart ? this.fStartH : this.fEndH}`)
        .fontSize(16).width(30).textAlign(TextAlign.Center)
      this.stepBtn('+', isStart ? 1 : 5)
      Text('时').fontSize(11).fontColor(AppColors.faint).margin({ right: 6 })
      this.stepBtn('−', isStart ? 2 : 6)
      Text(`${(isStart ? this.fStartM : this.fEndM) < 10 ? '0' : ''}${isStart ? this.fStartM : this.fEndM}`)
        .fontSize(16).width(30).textAlign(TextAlign.Center)
      this.stepBtn('+', isStart ? 3 : 7)
      Text('分').fontSize(11).fontColor(AppColors.faint)
      Blank()
      if (!isStart && this.fEndTotal() <= this.fStartTotal()) {
        Text('次日').fontSize(9).fontColor(AppColors.primary)
          .backgroundColor(AppColors.primarySoft).borderRadius(6)
          .padding({ left: 4, right: 4, top: 1, bottom: 1 })
      }
    }.width('100%')
  }

  private startLabel(): string {
    return `${this.fStartH < 10 ? '0' : ''}${this.fStartH}:${this.fStartM < 10 ? '0' : ''}${this.fStartM}`;
  }

  private endLabel(): string {
    return `${this.fEndH < 10 ? '0' : ''}${this.fEndH}:${this.fEndM < 10 ? '0' : ''}${this.fEndM}`;
  }

  @Builder
  private editor() {
    Column({ space: 10 }) {
      Row({ space: 8 }) {
        Text('常用').fontSize(10).fontColor(AppColors.faint)
        Text('睡眠').fontSize(11).fontColor(AppColors.primary)
          .backgroundColor(AppColors.primarySoft).borderRadius(10)
          .padding({ left: 8, right: 8, top: 3, bottom: 3 })
          .onClick(() => {
            this.applyTemplate('睡眠', 23 * 60, 7 * 60, ALL_DAYS);
          })
        Text('午休').fontSize(11).fontColor(AppColors.sub)
          .backgroundColor(AppColors.cardSoft).borderRadius(10)
          .padding({ left: 8, right: 8, top: 3, bottom: 3 })
          .onClick(() => {
            this.applyTemplate('午休', 12 * 60 + 30, 14 * 60, WORKDAYS);
          })
        Text('周末').fontSize(11).fontColor(AppColors.sub)
          .backgroundColor(AppColors.cardSoft).borderRadius(10)
          .padding({ left: 8, right: 8, top: 3, bottom: 3 })
          .onClick(() => {
            this.applyTemplate('周末', 0, 0, WEEKEND);
          })
      }.width('100%')

      TextInput({ text: this.fName, placeholder: '名字，如 睡眠、午休、上课' })
        .height(38).fontSize(13).maxLength(8)
        .fontColor(AppColors.text).placeholderColor(AppColors.faint)
        .backgroundColor(AppColors.cardSoft).borderRadius(12).padding({ left: 12, right: 12 })
        .border({ width: 1, color: AppColors.line })
        .onChange((v: string) => {
          this.fName = v;
        })

      Row({ space: 10 }) {
        this.timeCard('开始', false)
        this.timeCard('结束', true)
      }.width('100%')

      Row({ space: 8 }) {
        Text(`共 ${Quiet.durationText(this.fStartTotal(), this.fEndTotal())}${this.fStartTotal() === this.fEndTotal() ? '（全天）' : ''}`)
          .fontSize(11).fontColor(AppColors.faint).layoutWeight(1)
        Text(`${this.fStartTotal() >= this.fEndTotal() && this.fStartTotal() !== this.fEndTotal() ? '跨午夜，按开始那天算重复' : ''}`)
          .fontSize(10).fontColor(AppColors.faint)
      }.width('100%')

      this.timeRow('开始', true)
      this.timeRow('结束', false)

      Row({ space: 6 }) {
        Text('重复').fontSize(10).fontColor(AppColors.faint)
        Text('每天').fontSize(11)
          .fontColor(this.fDays === ALL_DAYS ? AppColors.primary : AppColors.sub)
          .backgroundColor(this.fDays === ALL_DAYS ? AppColors.primarySoft : AppColors.cardSoft)
          .borderRadius(10).padding({ left: 8, right: 8, top: 3, bottom: 3 })
          .onClick(() => {
            this.fDays = ALL_DAYS;
          })
        Text('工作日').fontSize(11)
          .fontColor(this.fDays === WORKDAYS ? AppColors.primary : AppColors.sub)
          .backgroundColor(this.fDays === WORKDAYS ? AppColors.primarySoft : AppColors.cardSoft)
          .borderRadius(10).padding({ left: 8, right: 8, top: 3, bottom: 3 })
          .onClick(() => {
            this.fDays = WORKDAYS;
          })
        Text('周末').fontSize(11)
          .fontColor(this.fDays === WEEKEND ? AppColors.primary : AppColors.sub)
          .backgroundColor(this.fDays === WEEKEND ? AppColors.primarySoft : AppColors.cardSoft)
          .borderRadius(10).padding({ left: 8, right: 8, top: 3, bottom: 3 })
          .onClick(() => {
            this.fDays = WEEKEND;
          })
      }.width('100%')

      Row({ space: 4 }) {
        ForEach(Quiet.dayNames(), (d: string, i: number) => {
          Text(d).fontSize(12).layoutWeight(1).textAlign(TextAlign.Center)
            .height(36).borderRadius(18)
            .backgroundColor((this.fDays & (1 << i)) !== 0 ? AppColors.primarySoft : AppColors.cardSoft)
            .fontColor((this.fDays & (1 << i)) !== 0 ? AppColors.primary : AppColors.sub)
            .onClick(() => {
              this.toggleDay(i);
            })
        }, (d: string, i: number) => `${d}${i}`)
      }.width('100%')

      Row({ space: 8 }) {
        Text('开启这条时段').fontSize(12).fontColor(AppColors.sub).layoutWeight(1)
        Toggle({ type: ToggleType.Switch, isOn: this.fEnabled })
          .selectedColor(AppColors.primary)
          .width(50).height(30)
          .onChange((on: boolean) => {
            this.fEnabled = on;
          })
      }.width('100%')

      Row({ space: 8 }) {
        Button('保存').height(34).fontSize(13).layoutWeight(1)
          .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(17)
          .onClick(() => {
            this.saveRule();
          })
        Button('取消').height(34).fontSize(13).layoutWeight(1)
          .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(17)
          .onClick(() => {
            this.editingId = '';
            this.delConfirm = false;
          })
      }.width('100%')

      if (this.editingId !== 'new') {
        Button(this.delConfirm ? '再点一次确认删除' : '删除这个时段')
          .height(34).fontSize(12).width('100%')
          .backgroundColor(this.delConfirm ? AppColors.danger : AppColors.dangerSoft)
          .fontColor(this.delConfirm ? AppColors.onAccent : AppColors.danger).borderRadius(17)
          .onClick(() => {
            if (this.delConfirm) {
              this.deleteRule(this.editingId);
            } else {
              this.delConfirm = true;
            }
          })
      }
    }.width('100%')
  }

  build() {
    Column({ space: AppMetrics.gap }) {
      AppHeader({
        title: '停录时段',
        subtitle: '时段内不录音，到点后续录',
        onBack: () => {
          Nav.backOrHome();
        }
      })

      Scroll() {
        Column({ space: AppMetrics.gap }) {
          SectionCard({ title: '现在', hint: this.headerHint }) {
            Text(this.activeText).fontSize(13).fontColor(AppColors.text).width('100%')
            Text('时段内涛声不录音、也不进夜间监测；到点后打开涛声就会接着录（本机没给「提醒」授权时不会自动弹通知）。想在时段内临时录，直接点首页的开始录音即可——只跳过这一段。')
              .fontSize(10).fontColor(AppColors.faint).width('100%').margin({ top: 4 })
          }

          SectionCard({ title: '时段', hint: this.msg !== '' ? this.msg : '点一行编辑' }) {
            if (this.rules.length === 0) {
              Text('还没有时段。点下面「添加时段」建一条。').fontSize(11).fontColor(AppColors.faint).width('100%')
            }
            ForEach(this.rules, (r: QuietRule) => {
              this.rowOf(r)
              Divider().color(AppColors.line)
            }, (r: QuietRule) => `${r.id}|${r.enabled}|${r.startMinute}|${r.endMinute}|${r.days}`)

            Row({ space: 6 }) {
              Text('＋').fontSize(16).fontColor(AppColors.primary)
              Text('添加时段').fontSize(13).fontColor(AppColors.primary)
            }
            .width('100%')
            .padding({ top: 10, bottom: 4 })
            .onClick(() => {
              this.startAdd();
            })
          }

          if (this.editingId !== '') {
            SectionCard({ title: this.editingId === 'new' ? '添加时段' : '编辑时段', hint: Quiet.spanText(this.fStartTotal(), this.fEndTotal()) }) {
              this.editor()
            }
          }
        }.width('100%')
      }
      .layoutWeight(1)
      .width('100%')
      .align(Alignment.TopStart)
      .scrollBar(BarState.Off)
    }
    .width('100%').height('100%')
    .padding({ left: AppMetrics.pagePadding, right: AppMetrics.pagePadding, top: 8 })
    .backgroundColor(AppColors.bg)
  }
}
