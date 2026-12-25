/**
 * 录音管理「录音存放」分节（对齐原版 VerifyScreen.RecordingStoreSection / OriginalAudioRow / RecordingPackRow）：
 * - 原声：显示保留天数 · 重点是否长期保留 · 占用；点开面板改保留时长 / 重点保留 / 按规则清理。
 * - 录音包：把手机里的原始录音打包导出（鸿蒙版接现有 AudioExportPage）。
 *
 * 复用鸿蒙已有 Retention / Stars / Storage 内核，不另写清理逻辑；清理一律先预估再确认，
 * 只删能再听的音频段，文字、待办、整理、夜间数据不动。
 */
import { common } from '@kit.AbilityKit';
import { router } from '@kit.ArkUI';
import { AppColors, AppMetrics } from './AppUi';
import { Retention, RetainPolicy, TrimPlan } from '../core/Retention';
import { Storage, StorageUsage, UsageRow } from '../core/Storage';
import { Stars } from '../core/Stars';

/** 原版常用档 [1,3,7,30] + 自定义；鸿蒙保留「关」（0）档。 */
const DAY_CHOICES: number[] = [0, 1, 3, 7, 30];

@Component
export struct CaptureStoreSection {
  @StorageProp('appThemeDark') isDark: boolean = false;
  @State days: number = 0;
  @State keepStarred: boolean = true;
  @State starTotal: number = 0;
  /** -1 = 还没算出来；>=0 = 原声音频段占用字节。 */
  @State usageBytes: number = -1;
  @State sheetOpen: boolean = false;
  @State msg: string = '';
  @State editing: boolean = false;
  @State customText: string = '';
  private seq: number = 0;

  aboutToAppear(): void {
    const ctx = getContext() as common.UIAbilityContext;
    this.refreshRetain();
    const cached: UsageRow[] = Storage.cached();
    if (cached.length > 0) {
      this.usageBytes = CaptureStoreSection.segmentsBytes(cached);
    }
    this.seq++;
    const seq: number = this.seq;
    Storage.scanAsync(ctx).then((u: StorageUsage) => {
      if (seq === this.seq) {
        this.usageBytes = CaptureStoreSection.segmentsBytes(u.rows);
      }
    }).catch((_e: Error) => {
    });
  }

  private static segmentsBytes(rows: UsageRow[]): number {
    for (let i = 0; i < rows.length; i++) {
      if (rows[i].key === 'segments') {
        return rows[i].bytes;
      }
    }
    return 0;
  }

  private refreshRetain(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const p: RetainPolicy = Retention.load(ctx);
    this.days = p.days;
    this.keepStarred = p.keepStarred;
    this.starTotal = Stars.load(ctx).length;
  }

  private refreshUsage(): void {
    const ctx = getContext() as common.UIAbilityContext;
    this.usageBytes = -1;
    this.seq++;
    const seq: number = this.seq;
    Storage.scanAsync(ctx).then((u: StorageUsage) => {
      if (seq === this.seq) {
        this.usageBytes = CaptureStoreSection.segmentsBytes(u.rows);
      }
    }).catch((_e: Error) => {
    });
  }

  private summary(): string {
    let s: string = this.days > 0 ? `保留 ${this.days} 天` : '不自动清理';
    s += this.keepStarred ? ' · 重点长期保留' : '';
    if (this.usageBytes > 0) {
      s += ` · 占用 ${Retention.human(this.usageBytes)}`;
    }
    return s;
  }

  private usageLine(): string {
    if (this.usageBytes < 0) {
      return '正在统计占用…';
    }
    if (this.usageBytes <= 0) {
      return '没有原声';
    }
    return `占用 ${Retention.human(this.usageBytes)}`;
  }

  /** 选一档：改短先预估会删多少并确认；改长/关闭直接生效。 */
  private choose(d: number): void {
    const ctx = getContext() as common.UIAbilityContext;
    if (d === this.days) {
      return;
    }
    if (d === 0) {
      Retention.setDays(ctx, 0);
      this.refreshRetain();
      this.msg = '已关闭：以后不会再自动删原声';
      return;
    }
    if (this.days > 0 && d < this.days) {
      const plan: TrimPlan = Retention.plan(ctx, d, Date.now(), this.keepStarred);
      const body: string = plan.days.length === 0 ?
        `保留 ${d} 天：目前没有超过 ${d} 天的原声，暂时不会删任何东西。` :
        `超过 ${d} 天的原声会删掉 ${plan.segs} 段，约 ${Retention.human(plan.bytes)}。\n文字和整理不会动。`;
      AlertDialog.show({
        title: `改成保留 ${d} 天？`,
        message: body,
        autoCancel: true,
        primaryButton: {
          value: '取消',
          action: () => {
          },
        },
        secondaryButton: {
          value: plan.days.length === 0 ? '就这样' : '改并清理',
          fontColor: plan.days.length === 0 ? AppColors.primary : AppColors.danger,
          action: () => {
            Retention.setDays(ctx, d);
            if (plan.days.length > 0) {
              Retention.sweepNow(ctx, Date.now());
              this.msg = `已改为保留 ${d} 天，清理 ${plan.segs} 段、约 ${Retention.human(plan.bytes)}`;
            } else {
              this.msg = `已改为保留 ${d} 天，这次没有到期的东西`;
            }
            this.refreshRetain();
            this.refreshUsage();
          },
        },
      });
      return;
    }
    Retention.setDays(ctx, d);
    this.refreshRetain();
    this.msg = `已改为保留 ${d} 天`;
  }

  private toggleKeepStar(on: boolean): void {
    const ctx = getContext() as common.UIAbilityContext;
    if (on) {
      Retention.setKeepStarred(ctx, true);
      this.refreshRetain();
      return;
    }
    if (this.days <= 0) {
      Retention.setKeepStarred(ctx, false);
      this.refreshRetain();
      return;
    }
    const plan: TrimPlan = Retention.plan(ctx, this.days, Date.now(), false);
    AlertDialog.show({
      title: '连重点原声也清？',
      message: `关掉之后，标了重点的事所在的原声也会按保留时长清掉。\n` +
        (plan.segs > 0 ? `按当前保留 ${this.days} 天，会一起删 ${plan.segs} 段、约 ${Retention.human(plan.bytes)}。` :
          '现在没有到期的原声，暂时不会删东西。') +
        `\n文字、待办、整理、夜间数据都不动。`,
      autoCancel: true,
      primaryButton: {
        value: '还是留着',
        action: () => {
          this.keepStarred = true;
        },
      },
      secondaryButton: {
        value: '关掉并清理',
        fontColor: AppColors.danger,
        action: () => {
          Retention.setKeepStarred(ctx, false);
          Retention.sweepNow(ctx, Date.now());
          this.refreshRetain();
          this.refreshUsage();
        },
      },
    });
  }

  private retainNow(): void {
    const ctx = getContext() as common.UIAbilityContext;
    if (this.days <= 0) {
      this.msg = '自动清理已关闭；要清理先选一个保留天数';
      return;
    }
    const plan: TrimPlan = Retention.plan(ctx, this.days, Date.now(), this.keepStarred);
    if (plan.days.length === 0) {
      this.msg = plan.starSegs > 0 ?
        `按保留 ${this.days} 天算，到期的只剩重点原声，一段没删` :
        `按保留 ${this.days} 天算，现在没有到期的原声`;
      return;
    }
    AlertDialog.show({
      title: '现在清理一次',
      message: `会删掉 ${plan.days.length} 天里的 ${plan.segs} 段原声，释放约 ${Retention.human(plan.bytes)}。` +
        (plan.starSegs > 0 ? `\n已标重点的 ${plan.starSegs} 段会留着。` : '') +
        `\n文字、待办、整理、夜间数据都不动。`,
      autoCancel: true,
      primaryButton: {
        value: '取消',
        action: () => {
        },
      },
      secondaryButton: {
        value: '清理',
        fontColor: AppColors.danger,
        action: () => {
          Retention.sweepNow(ctx, Date.now());
          this.msg = `已清理 ${plan.segs} 段，释放约 ${Retention.human(plan.bytes)}`;
          this.refreshRetain();
          this.refreshUsage();
        },
      },
    });
  }

  private customValid(): boolean {
    if (this.customText.length === 0) {
      return false;
    }
    const n: number = Number(this.customText);
    return Number.isInteger(n) && n >= 1 && n <= 365;
  }

  @Builder
  origSheet() {
    Column() {
      Scroll() {
        Column({ space: 12 }) {
          Row({ space: 8 }) {
            Text('原声').fontSize(20).fontWeight(FontWeight.Medium).fontColor(AppColors.text).layoutWeight(1)
            Text('完成').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
              .padding({ left: 12, right: 4, top: 6, bottom: 6 })
              .onClick(() => {
                this.sheetOpen = false;
              })
          }.width('100%').alignItems(VerticalAlign.Center)

          Text(this.usageLine()).fontSize(12).fontColor(AppColors.sub).width('100%')

          Text('保留几天').fontSize(15).fontColor(AppColors.text).width('100%').margin({ top: 2 })
          Text('点原话可以听原声；超过这些天的原声会删掉，原话文字一直保留')
            .fontSize(12).fontColor(AppColors.sub).width('100%').lineHeight(17)

          Row({ space: 6 }) {
            ForEach(DAY_CHOICES, (d: number) => {
              Text(d === 0 ? '关' : `${d} 天`)
                .fontSize(13)
                .fontColor(this.days === d && !this.editing ? AppColors.onSelected : AppColors.sub)
                .backgroundColor(this.days === d && !this.editing ? AppColors.selected : AppColors.cardSoft)
                .padding({ left: 10, right: 10, top: 7, bottom: 7 }).borderRadius(17)
                .onClick(() => {
                  this.editing = false;
                  this.choose(d);
                })
            }, (d: number) => `orig_day_${d}`)
            Text(this.days > 0 && DAY_CHOICES.indexOf(this.days) < 0 ? `${this.days} 天` : '自定义')
              .fontSize(13)
              .fontColor(this.editing || (this.days > 0 && DAY_CHOICES.indexOf(this.days) < 0) ?
                AppColors.onSelected : AppColors.sub)
              .backgroundColor(this.editing || (this.days > 0 && DAY_CHOICES.indexOf(this.days) < 0) ?
                AppColors.selected : AppColors.cardSoft)
              .padding({ left: 10, right: 10, top: 7, bottom: 7 }).borderRadius(17)
              .onClick(() => {
                this.editing = true;
                if (this.customText === '' && this.days > 0) {
                  this.customText = `${this.days}`;
                }
              })
          }.width('100%')

          if (this.editing) {
            Row({ space: 8 }) {
              TextInput({ text: this.customText, placeholder: '填天数' })
                .height(42).fontSize(15).type(InputType.Number).maxLength(3)
                .fontColor(AppColors.text).placeholderColor(AppColors.faint)
                .backgroundColor(AppColors.cardSoft).borderRadius(14)
                .border({ width: 1, color: AppColors.line })
                .padding({ left: 14, right: 14 })
                .layoutWeight(1)
                .onChange((v: string) => {
                  let out: string = '';
                  for (let i = 0; i < v.length; i++) {
                    const ch: string = v.charAt(i);
                    if (ch >= '0' && ch <= '9') {
                      out += ch;
                    }
                  }
                  this.customText = out;
                })
              Text('天').fontSize(15).fontColor(AppColors.sub)
              Button('确定')
                .height(40).fontSize(13)
                .backgroundColor(this.customValid() ? AppColors.primary : AppColors.cardSoft)
                .fontColor(this.customValid() ? AppColors.onAccent : AppColors.faint)
                .borderRadius(20)
                .enabled(this.customValid())
                .onClick(() => {
                  if (this.customValid()) {
                    this.editing = false;
                    this.choose(Number(this.customText));
                  }
                })
            }.width('100%').alignItems(VerticalAlign.Center)
            Text(this.customText === '' || this.customValid() ? '可填 1～365 天；天数越多，占用的手机空间越大' : '请填 1～365 之间的数')
              .fontSize(12).fontColor(this.customText === '' || this.customValid() ? AppColors.faint : AppColors.danger)
              .width('100%')
          }

          Text('已删除的原声无法恢复，改长只对以后的录音有效')
            .fontSize(12).fontColor(AppColors.faint).width('100%')

          Row({ space: 12 }) {
            Column({ space: 2 }) {
              Text('重点一直保留').fontSize(15).fontColor(AppColors.text)
              Text('标了重点的事，原声不随天数删除').fontSize(12).fontColor(AppColors.sub)
            }.alignItems(HorizontalAlign.Start).layoutWeight(1)
            Toggle({ type: ToggleType.Switch, isOn: this.keepStarred })
              .selectedColor(AppColors.primary)
              .width(50).height(30)
              .onChange((on: boolean) => {
                this.toggleKeepStar(on);
              })
          }.width('100%').alignItems(VerticalAlign.Center)

          Text(this.starTotal > 0 ? `已标 ${this.starTotal} 处重点` : '还没有标过重点')
            .fontSize(12).fontColor(AppColors.faint).width('100%')

          Divider().color(AppColors.line).strokeWidth(0.5)
          Row({ space: 8 }) {
            Text('自动清理会按上面的天数删掉到期原声；文字和整理不动。')
              .fontSize(12).fontColor(AppColors.faint).layoutWeight(1).lineHeight(17)
            Button('现在清理')
              .height(34).fontSize(12).padding({ left: 12, right: 12 })
              .backgroundColor(AppColors.dangerSoft).fontColor(AppColors.danger).borderRadius(17)
              .enabled(this.days > 0)
              .opacity(this.days > 0 ? 1 : 0.45)
              .onClick(() => {
                this.retainNow();
              })
          }.width('100%').alignItems(VerticalAlign.Center)

          if (this.msg !== '') {
            Text(this.msg).fontSize(12).fontColor(AppColors.primary).width('100%').lineHeight(17)
          }
          Row().width('100%').height(22)
        }
        .width('100%')
        .padding({ left: 20, right: 20, top: 4 })
        .alignItems(HorizontalAlign.Start)
      }
      .width('100%')
      .height('100%')
      .scrollBar(BarState.Off)
      .edgeEffect(EdgeEffect.Spring)
    }
    .width('100%')
    .height('100%')
    .backgroundColor(AppColors.bg)
  }

  build() {
    Column({ space: 10 }) {
      Row() {
        Text('录音存放').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.sub).layoutWeight(1)
      }.width('100%').padding({ left: 4, right: 4 })

      Column() {
        // 原声行：值直接在 build 里读 State，避免 @Builder 按值传参不刷新摘要（#237 同类问题）。
        Row() {
          Text('原声')
            .fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.faint)
            .width(64)
          Text(this.summary())
            .fontSize(13).fontColor(AppColors.sub)
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
            .layoutWeight(1)
          Text('›')
            .fontSize(16).fontColor(AppColors.faint).margin({ left: 8 })
        }
        .width('100%')
        .alignItems(VerticalAlign.Center)
        .padding({ top: 4, bottom: 12 })
        .onClick(() => {
          this.msg = '';
          this.editing = false;
          this.customText = '';
          this.sheetOpen = true;
        })
        Divider().color(AppColors.line).strokeWidth(0.5)
        Row() {
          Text('录音包')
            .fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.faint)
            .width(64)
          Text('把手机里的原始录音打包导出')
            .fontSize(13).fontColor(AppColors.sub)
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
            .layoutWeight(1)
          Text('›')
            .fontSize(16).fontColor(AppColors.faint).margin({ left: 8 })
        }
        .width('100%')
        .alignItems(VerticalAlign.Center)
        .padding({ top: 12, bottom: 12 })
        .onClick(() => {
          router.pushUrl({ url: 'pages/AudioExportPage' }).catch((_e: Error) => {
          });
        })
      }
      .width('100%')
      .padding({ left: 18, right: 18, top: 12, bottom: 10 })
      .backgroundColor(AppColors.card)
      .borderRadius(AppMetrics.cardRadius)
      .shadow({ radius: 10, color: AppColors.shadow, offsetX: 0, offsetY: 0 })
      .border({ width: this.isDark ? 0.5 : 0, color: AppColors.line })
      .bindSheet($$this.sheetOpen, this.origSheet(), {
        height: SheetSize.MEDIUM,
        dragBar: true,
        showClose: false,
        backgroundColor: AppColors.bg,
      })
    }.width('100%').alignItems(HorizontalAlign.Start)
  }
}