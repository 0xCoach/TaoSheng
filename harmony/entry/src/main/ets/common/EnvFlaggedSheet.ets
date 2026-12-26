/**
 * 背景声录音浮层（对齐原版 EnvSoundViews.FlaggedSheet / EnvFlaggedRow）：
 * 原话页日期下状态行「已跳过 N 段 · 音乐或环境音 N 段 · 疑似影视 N 段 ›」点开本浮层；
 * 逐段可试听、把跳过的一段送去转写（找回）、判断错了。
 */
import { common } from '@kit.AbilityKit';
import { AppColors, AppMetrics } from './AppUi';
import { AppMotion } from './AppMotion';
import { EnvFlagged, EnvSound, envDayOf } from '../core/EnvSound';
import { ENV_VERDICT_SKIPPABLE, EnvSoundRules } from '../core/EnvSoundRules';
import { Player } from '../core/Player';
import { hilog } from '@kit.PerformanceAnalysisKit';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function hm(ms: number): string {
  const d: Date = new Date(ms);
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

export class EnvFlaggedStore {
  static open(day: string): void {
    try {
      AppStorage.setOrCreate('envFlaggedDay', day);
    } catch (e) {
    }
  }

  static close(): void {
    try {
      AppStorage.setOrCreate('envFlaggedDay', '');
    } catch (e) {
    }
  }
}

@Component
export struct EnvFlaggedOverlay {
  @StorageProp('envFlaggedDay') @Watch('onDay') day: string = '';
  @StorageProp('envDataSeq') @Watch('onData') dataSeq: number = 0;
  @State items: EnvFlagged[] = [];
  @State playingId: string = '';
  @State msg: string = '';
  @State offline: boolean = false;

  onDay(): void {
    this.msg = '';
    this.playingId = '';
    if (this.day !== '') {
      this.reload();
    }
  }

  onData(): void {
    if (this.day !== '') {
      this.reload();
    }
  }

  private reload(): void {
    const ctx = getContext() as common.UIAbilityContext;
    try {
      EnvSound.init(ctx);
      this.items = EnvSound.flagged(ctx, this.day).sort((a: EnvFlagged, b: EnvFlagged): number =>
        b.row.startAt - a.row.startAt);
    } catch (e) {
      hilog.info(DOMAIN, TAG, '[TAOSHENG] env_sheet_reload_error=%{public}s', `${e}`);
      this.items = [];
    }
  }

  private statusOf(it: EnvFlagged): string {
    // 原版顺序：已找回 → 已标记判断错了 → 已跳过 → 音乐或环境音 → 疑似影视
    if (it.row.restored) {
      return '已找回';
    }
    if (it.row.reportedWrong) {
      return '已标记判断错了';
    }
    if (it.row.verdict === 'Skipped' || it.untranscribed) {
      return '已跳过';
    }
    if (it.row.verdict === ENV_VERDICT_SKIPPABLE) {
      return '音乐或环境音';
    }
    return '疑似影视';
  }

  /** 原版 why：reason + 标签标题（、分隔），去重后 · 连接；不拼「环境：」也不列特别声音。 */
  private detailOf(it: EnvFlagged): string {
    const parts: string[] = [];
    if (it.row.reason !== '') {
      parts.push(it.row.reason);
    }
    if (it.row.tags.length > 0) {
      const tags: string[] = [];
      for (let i = 0; i < it.row.tags.length; i++) {
        const t: string = EnvSoundRules.tagTitle(it.row.tags[i]);
        if (tags.indexOf(t) < 0) {
          tags.push(t);
        }
      }
      const joined: string = tags.join('、');
      if (parts.indexOf(joined) < 0) {
        parts.push(joined);
      }
    }
    return parts.join(' · ');
  }

  private preview(it: EnvFlagged): void {
    if (!it.audioAvailable) {
      this.msg = '这段录音已过保留期，无法试听';
      return;
    }
    if (this.playingId === it.row.segmentId && Player.playing) {
      this.playingId = '';
      Player.stop();
      return;
    }
    this.playingId = it.row.segmentId;
    Player.play({
      path: it.row.path,
      onEnded: () => {
        this.playingId = '';
      },
      onNotice: (text: string) => {
        this.msg = text;
        this.playingId = '';
      },
    }).catch((e: Error) => {
      this.playingId = '';
      this.msg = `试听失败：${e.message}`;
    });
  }

  private restore(it: EnvFlagged): void {
    const ctx = getContext() as common.UIAbilityContext;
    const r: string = EnvSound.restore(ctx, it.row.segmentId);
    this.msg = r;
    this.reload();
  }

  private wrong(it: EnvFlagged): void {
    const ctx = getContext() as common.UIAbilityContext;
    const r: string = EnvSound.reportWrong(ctx, it.row.segmentId);
    this.msg = r;
    this.reload();
  }

  build() {
    if (this.day !== '') {
      Stack({ alignContent: Alignment.Bottom }) {
        // 遮罩：点空白处关闭
        Column()
          .width('100%')
          .height('100%')
          .backgroundColor('#66000000')
          .onClick(() => {
            if (this.playingId !== '') {
              this.playingId = '';
              Player.stop();
            }
            EnvFlaggedStore.close();
          })
        Column() {
          Row() {
            Column({ space: 2 }) {
              Text('背景声录音').fontSize(18).fontWeight(FontWeight.Bold).fontColor(AppColors.text)
              Text('判断错了可以纠正，没转写的可以找回').fontSize(12).fontColor(AppColors.sub)
            }.alignItems(HorizontalAlign.Start).layoutWeight(1)
            Text('关闭').fontSize(14).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
              .padding({ left: 12, right: 4, top: 6, bottom: 6 })
              .clickEffect(AppMotion.press())
              .onClick(() => {
                if (this.playingId !== '') {
                  this.playingId = '';
                  Player.stop();
                }
                EnvFlaggedStore.close();
              })
          }.width('100%').alignItems(VerticalAlign.Top)
          Scroll() {
            Column({ space: 10 }) {
              if (this.items.length === 0) {
                Text('今天没有标出的音乐或环境音').fontSize(13).fontColor(AppColors.faint)
                  .width('100%').textAlign(TextAlign.Center).padding({ top: 30, bottom: 30 })
              }
              ForEach(this.items, (it: EnvFlagged) => {
                Column({ space: 8 }) {
                  Row({ space: 8 }) {
                    Text(hm(it.row.startAt)).fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
                    Text(`${Math.max(1, Math.round((it.row.endAt - it.row.startAt) / 1000))} 秒`)
                      .fontSize(12).fontColor(AppColors.sub)
                    Blank()
                    Text(this.statusOf(it)).fontSize(12).fontWeight(FontWeight.Medium)
                      .fontColor(it.row.restored || it.row.reportedWrong ? AppColors.success : AppColors.sub)
                  }.width('100%').alignItems(VerticalAlign.Center)
                  if (this.detailOf(it) !== '') {
                    Text(this.detailOf(it)).fontSize(12).fontColor(AppColors.faint).width('100%').lineHeight(18)
                      .padding({ top: 2 })
                      .maxLines(3).textOverflow({ overflow: TextOverflow.Ellipsis })
                  }
                  Row({ space: 8 }) {
                    if (it.audioAvailable) {
                      Text(this.playingId === it.row.segmentId && Player.playing ? '停止' : '试听')
                        .fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
                        .backgroundColor(AppColors.primarySoft)
                        .padding({ left: 14, right: 14, top: 7, bottom: 7 }).borderRadius(16)
                        .clickEffect(AppMotion.press())
                        .onClick(() => {
                          this.preview(it);
                        })
                    }
                    if (it.untranscribed) {
                      Text('转写这段')
                        .fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.onAccent)
                        .backgroundColor(AppColors.primary)
                        .padding({ left: 14, right: 14, top: 7, bottom: 7 }).borderRadius(16)
                        .clickEffect(AppMotion.press())
                        .onClick(() => {
                          this.restore(it);
                        })
                    }
                    if (!it.row.reportedWrong && !it.row.restored) {
                      Text('判断错了')
                        .fontSize(12).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
                        .backgroundColor(AppColors.primarySoft)
                        .padding({ left: 14, right: 14, top: 7, bottom: 7 }).borderRadius(16)
                        .clickEffect(AppMotion.press())
                        .onClick(() => {
                          this.wrong(it);
                        })
                    }
                  }.width('100%').margin({ top: 2 })
                }
                .width('100%')
                .padding(14)
                .backgroundColor(AppColors.card)
                .borderRadius(16)
                .alignItems(HorizontalAlign.Start)
              }, (it: EnvFlagged) => `${it.row.segmentId}_${it.row.restored ? 1 : 0}_${it.row.reportedWrong ? 1 : 0}_${it.untranscribed ? 1 : 0}`)
              if (this.msg !== '') {
                Text(this.msg).fontSize(12).fontColor(AppColors.primary).width('100%').padding({ top: 2 })
              }
              Text('“已跳过”的录音还在本机，可试听或转写这段；判断错了会放行照常进事件和回顾。')
                .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(15).padding({ top: 4 })
            }.width('100%').padding({ bottom: 18 })
          }
          .width('100%')
          .constraintSize({ maxHeight: 560 })
          .scrollBar(BarState.Off)
          .margin({ top: 12 })
        }
        .width('100%')
        .padding({ left: 16, right: 16, top: 16, bottom: 22 })
        .backgroundColor(AppColors.bg)
        .borderRadius({ topLeft: 22, topRight: 22 })
      }
      .width('100%')
      .height('100%')
      .transition(TransitionEffect.OPACITY.animation({ duration: AppMotion.PAGE_MS, curve: Curve.FastOutSlowIn }))
    }
  }
}
