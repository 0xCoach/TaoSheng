/**
 * 关于涛声（P6）：版本、能做什么、隐私、更新日志、检查更新、问题反馈。
 *
 * 对齐原版 AboutPage 的信息结构，但按鸿蒙版的真实能力写；
 * 检查更新只跳链接（不自建下载器），问题反馈走本地诊断包，不依赖官方账号体系。
 */
import { router } from '@kit.ArkUI';
import { common } from '@kit.AbilityKit';
import { AppColors, AppHeader, AppMetrics, SectionCard } from '../common/AppUi';
import { BuildInfo, ChangeItem, HOMEPAGE_URL, RELEASES_URL } from '../core/BuildInfo';
import { CrashLog } from '../core/CrashLog';
import { Deliver } from '../core/Deliver';
import { Diagnostics } from '../core/Diagnostics';
import { Settings } from '../core/Settings';

interface AbilityLine {
  icon: string;
  text: string;
}

const ABILITIES: AbilityLine[] = [
  { icon: '🎙', text: '全天在听，只录人声，安静时不录' },
  { icon: '📴', text: '本地转写，声音不出手机；也可以换成云端转写' },
  { icon: '🧑‍🤝‍🧑', text: '声纹认人，分得清我、老婆和“说不清是谁”' },
  { icon: '✅', text: '原话里答应的事变成待办，你在首页确认后才算数' },
  { icon: '🌙', text: '夜间监测：鼾声、咳嗽、夜间人声，早上出一页报告' },
  { icon: '💬', text: '记忆页打字问一句，答案附原话出处' },
  { icon: '☁️', text: '每天自动整理、备份到坚果云和本机' },
  { icon: '📍', text: '位置足迹（可选）：标家、查地名、看当天时间轴' },
];

@Entry
@Component
struct AboutPage {
  @State changelogAll: boolean = false;
  @State msg: string = '';
  @State unreadCrash: boolean = false;
  @State crashCount: number = 0;
  @State busy: boolean = false;

  aboutToAppear(): void {
    const ctx = getContext() as common.UIAbilityContext;
    Settings.load(ctx);
    this.crashCount = CrashLog.list(ctx).length;
    this.unreadCrash = CrashLog.unread(ctx) !== null;
  }

  private async openUrl(url: string): Promise<void> {
    const ctx = getContext() as common.UIAbilityContext;
    try {
      await ctx.openLink(url);
    } catch (e) {
      const ok: boolean = await Deliver.copyText(url);
      this.msg = ok ? '没打开浏览器，链接已复制' : `没打开浏览器：${url}`;
    }
  }

  private async exportDiag(): Promise<void> {
    if (this.busy) {
      return;
    }
    this.busy = true;
    this.msg = '正在生成诊断包…';
    const ctx = getContext() as common.UIAbilityContext;
    const r: string = await Diagnostics.export(ctx);
    this.msg = r;
    this.unreadCrash = false;
    this.busy = false;
  }

  private async copyEnv(): Promise<void> {
    const ctx = getContext() as common.UIAbilityContext;
    const ok: boolean = await Deliver.copyText(Diagnostics.summaryLine(ctx));
    this.msg = ok ? '环境信息已复制，贴给开发就行' : '复制失败';
  }

  private changes(): ChangeItem[] {
    return this.changelogAll ? BuildInfo.changes() : BuildInfo.changes().slice(0, 3);
  }

  @Builder
  changeBlock(item: ChangeItem) {
    Column({ space: 4 }) {
      Row({ space: 6 }) {
        Text(item.build).fontSize(10).fontColor(AppColors.primary)
          .backgroundColor(AppColors.primarySoft).padding({ left: 6, right: 6, top: 2, bottom: 2 })
          .borderRadius(6)
        Text(item.date).fontSize(10).fontColor(AppColors.faint)
        Text(item.title).fontSize(12).fontColor(AppColors.text).layoutWeight(1).maxLines(1)
      }.width('100%')
      ForEach(item.points, (p: string) => {
        Row({ space: 6 }) {
          Text('·').fontSize(12).fontColor(AppColors.faint)
          Text(p).fontSize(11).fontColor(AppColors.sub).layoutWeight(1).lineHeight(17)
        }.width('100%').alignItems(VerticalAlign.Top)
      }, (p: string) => p)
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  build() {
    Column({ space: 10 }) {
      AppHeader({
        title: '关于',
        subtitle: '涛声 · 鸿蒙版',
        onBack: () => {
          router.back();
        }
      })
      Scroll() {
        Column({ space: AppMetrics.gap }) {
          Column({ space: 6 }) {
            Text('涛')
              .fontSize(34).fontWeight(FontWeight.Bold).fontColor('#FFFFFF')
              .width(72).height(72).textAlign(TextAlign.Center)
              .backgroundColor(AppColors.primary).borderRadius(20)
            Text('涛声').fontSize(20).fontWeight(FontWeight.Bold).fontColor(AppColors.text)
              .margin({ top: 6 })
            Text('替你听，替你记，替你想。').fontSize(12).fontColor(AppColors.sub)
            Text(BuildInfo.label()).fontSize(10).fontColor(AppColors.faint)
              .margin({ top: 2 })
            Text(`当前构建 ${BuildInfo.latestBuild()}`).fontSize(10).fontColor(AppColors.faint)
          }
          .width('100%').padding({ top: 14, bottom: 6 })
          .alignItems(HorizontalAlign.Center)

          SectionCard({ title: '这个版本能做什么' }) {
            Column({ space: 8 }) {
              ForEach(ABILITIES, (a: AbilityLine) => {
                Row({ space: 8 }) {
                  Text(a.icon).fontSize(14).width(22)
                  Text(a.text).fontSize(12).fontColor(AppColors.text).layoutWeight(1).lineHeight(18)
                }.width('100%').alignItems(VerticalAlign.Top)
              }, (a: AbilityLine) => a.text)
              Row({ space: 6 }) {
                Blank()
                Text('再走一遍首次引导 ›').fontSize(11).fontColor(AppColors.primary)
                  .onClick(() => {
                    const ctx = getContext() as common.UIAbilityContext;
                    Settings.saveOnboarded(ctx, false);
                    Settings.saveOnboardStep(ctx, 0);
                    router.replaceUrl({ url: 'pages/OnboardingPage' }).catch((e: Error) => {
                      this.msg = `打开引导失败：${e.message}`;
                    });
                  })
              }.width('100%')
            }.width('100%').alignItems(HorizontalAlign.Start)
          }

          SectionCard({ title: '隐私' }) {
            Column({ space: 6 }) {
              Text('不用注册账号，数据只在自己手机里。').fontSize(12).fontColor(AppColors.text)
              Text('模型密钥存在系统安全区，不写进备份；原录音默认保留 3 天，可在“数据与存储”里改。')
                .fontSize(11).fontColor(AppColors.sub).lineHeight(17)
              Text('诊断包只带版本、机型、开关状态和崩溃栈，不含录音、转写原文和密钥。')
                .fontSize(11).fontColor(AppColors.sub).lineHeight(17)
            }.width('100%').alignItems(HorizontalAlign.Start)
          }

          SectionCard({ title: '更新日志', hint: this.changelogAll ? '全部' : '最近 3 个版本' }) {
            Column({ space: 12 }) {
              ForEach(this.changes(), (c: ChangeItem, i: number) => {
                if (i > 0) {
                  Divider().color(AppColors.line)
                }
                this.changeBlock(c)
              }, (c: ChangeItem) => c.build)
              Row({ space: 6 }) {
                Text(this.changelogAll ? '收起' : `看更早的 ${BuildInfo.changes().length - 3} 个版本`)
                  .fontSize(11).fontColor(AppColors.primary)
                  .onClick(() => {
                    this.changelogAll = !this.changelogAll;
                  })
                Blank()
              }.width('100%').padding({ top: 2 })
            }.width('100%').alignItems(HorizontalAlign.Start)
          }

          SectionCard({ title: '检查更新', hint: '只看，不自动装' }) {
            Column({ space: 8 }) {
              Button('打开更新页')
                .height(34).fontSize(12).width('100%')
                .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(17)
                .onClick(() => {
                  this.openUrl(RELEASES_URL);
                })
              Row({ space: 8 }) {
                Button('复制链接').height(32).fontSize(11)
                  .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(16)
                  .onClick(async () => {
                    const ok: boolean = await Deliver.copyText(RELEASES_URL);
                    this.msg = ok ? '更新页链接已复制' : '复制失败';
                  })
                Text('新版本装好会用同一份设置，不用重新配')
                  .fontSize(10).fontColor(AppColors.faint).layoutWeight(1)
              }.width('100%')
            }.width('100%').alignItems(HorizontalAlign.Start)
          }

          SectionCard({ title: '问题反馈', hint: this.crashCount > 0 ? `本机留了 ${this.crashCount} 条崩溃记录` : '没有崩溃记录' }) {
            Column({ space: 8 }) {
              if (this.unreadCrash) {
                Text('上次意外退出过，导出诊断包发给开发，方便查原因。')
                  .fontSize(11).fontColor(AppColors.danger).width('100%')
              }
              Button(this.busy ? '正在生成…' : '导出诊断包')
                .height(34).fontSize(12).width('100%')
                .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(17)
                .onClick(() => {
                  this.exportDiag();
                })
              Button('复制环境信息').height(32).fontSize(11)
                .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(16)
                .onClick(() => {
                  this.copyEnv();
                })
              Text('一般问题直接说就行；闪退、卡顿、听不清再导诊断包。')
                .fontSize(10).fontColor(AppColors.faint).width('100%')
            }.width('100%').alignItems(HorizontalAlign.Start)
          }

          SectionCard({ title: '项目主页' }) {
            Column({ space: 6 }) {
              Text('涛声源码公开（FSL-1.1-MIT），代码、更新记录和问题都在项目主页。')
                .fontSize(11).fontColor(AppColors.sub).lineHeight(17)
              Row({ space: 8 }) {
                Text(HOMEPAGE_URL.replace('https://', '')).fontSize(11).fontColor(AppColors.primary)
                  .layoutWeight(1).maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
                  .onClick(() => {
                    this.openUrl(HOMEPAGE_URL);
                  })
                Text('打开 ›').fontSize(11).fontColor(AppColors.primary)
                  .onClick(() => {
                    this.openUrl(HOMEPAGE_URL);
                  })
              }.width('100%')
            }.width('100%').alignItems(HorizontalAlign.Start)
          }

          if (this.msg !== '') {
            Text(this.msg).fontSize(10).fontColor(AppColors.primary).width('100%')
              .padding({ left: 4, right: 4 })
          }
          Text('涛声 · 鸿蒙版 · 录音、转写、整理、夜间监测').fontSize(10).fontColor(AppColors.faint)
            .width('100%').textAlign(TextAlign.Center).padding({ top: 6, bottom: 20 })
        }
        .width('100%')
        .padding({ left: AppMetrics.pagePadding, right: AppMetrics.pagePadding })
      }
      .layoutWeight(1)
      .width('100%')
      .align(Alignment.TopStart)
      .scrollBar(BarState.Auto)
    }
    .width('100%').height('100%')
    .padding({ top: AppMetrics.pagePadding, left: AppMetrics.pagePadding, right: AppMetrics.pagePadding })
    .backgroundColor(AppColors.bg)
    .alignItems(HorizontalAlign.Start)
  }
}
