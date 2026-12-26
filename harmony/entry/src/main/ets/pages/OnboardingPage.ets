/**
 * 首次三步引导（P8）：麦克风 → 通知与常驻 → 怎么说才准。
 *
 * 原版是 5 页向导（欢迎/权限/模型/试说/附加），鸿蒙版把“能少说的少说”为前提压成三步，
 * 只保留“不给权限就用不了”和“不知道就会用错”的信息；跳过也算走完，不反复弹。
 * 权限申请复用 Permission.ets，不在这里另写一套。
 */
import { router } from '@kit.ArkUI';
import { common, Permissions } from '@kit.AbilityKit';
import { notificationManager } from '@kit.NotificationKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { AppColors, AppMetrics } from '../common/AppUi';
import { ShellNav } from '../common/ShellNav';
import { allAllowed, requestPermissions } from './Permission';
import { AppFlags, Settings } from '../core/Settings';
import { Runtime } from '../core/Runtime';

const MIC: Permissions[] = ['ohos.permission.MICROPHONE'];

function log(k: string, v: string): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, v);
}

@Entry
@Component
struct OnboardingPage {
  @State step: number = 0;
  @State micOk: boolean = false;
  @State micDenied: boolean = false;
  @State notifOk: boolean = false;
  /** 第二步点过一次后置 true：拒绝时按钮改「先不开启，继续」，保证能往下走。 */
  @State notifAsked: boolean = false;
  @State notifAsking: boolean = false;
  @State msg: string = '';

  aboutToAppear(): void {
    const ctx = getContext() as common.UIAbilityContext;
    Settings.load(ctx);
    this.step = AppFlags.onboardStep;
    // allAllowed 是同步查询，不返回 Promise：第一页据此决定按钮写“继续”还是“开启麦克风”。
    this.micOk = allAllowed(MIC);
    if (this.micOk) {
      log('onboard_mic', 'already');
    }
    notificationManager.isNotificationEnabled().then((on: boolean) => {
      this.notifOk = on;
    }).catch((e: Error) => {
      log('onboard_notif_error', e.message);
    });
  }

  private goto(step: number): void {
    const ctx = getContext() as common.UIAbilityContext;
    this.step = step;
    Settings.saveOnboardStep(ctx, step);
    this.msg = '';
  }

  private async askMic(): Promise<void> {
    let ok: boolean = await allAllowed(MIC);
    if (!ok) {
      ok = await requestPermissions(MIC);
    }
    this.micOk = ok;
    this.micDenied = !ok;
    log('onboard_mic_ask', ok ? 'granted' : 'denied');
    if (ok) {
      this.goto(1);
    } else {
      this.msg = '没给麦克风权限，涛声就录不了音。去“设置 → 应用 → 涛声 → 权限”里打开后回来。';
    }
  }

  /** 第二步主按钮：首次点击才弹系统通知授权；允许直接进第三步，拒绝也留在本页可继续。 */
  private async nextFromNotif(): Promise<void> {
    if (this.notifOk || this.notifAsked) {
      this.goto(2);
      return;
    }
    await this.askNotif();
    if (this.notifOk) {
      this.goto(2);
    }
  }

  private async askNotif(): Promise<void> {
    if (this.notifAsking) {
      return;
    }
    this.notifAsking = true;
    const ctx = getContext() as common.UIAbilityContext;
    try {
      await notificationManager.requestEnableNotification(ctx);
      this.notifOk = await notificationManager.isNotificationEnabled();
      this.msg = this.notifOk ? '通知已打开' : '通知还没打开，待办提醒会发不出去';
      log('onboard_notif_ask', this.notifOk ? 'granted' : 'denied');
    } catch (e) {
      try {
        this.notifOk = await notificationManager.isNotificationEnabled();
      } catch (e2) {
        this.notifOk = false;
      }
      this.msg = '通知没打开；也可以继续，之后在设置里再开';
      log('onboard_notif_ask_error', `${e}`);
    } finally {
      this.notifAsked = true;
      this.notifAsking = false;
    }
  }

  onPageShow(): void {
    if (this.step === 1) {
      notificationManager.isNotificationEnabled().then((on: boolean) => {
        this.notifOk = on;
      }).catch((e: Error) => {
        log('onboard_notif_error', e.message);
      });
    }
  }

  private finish(skipped: boolean): void {
    const ctx = getContext() as common.UIAbilityContext;
    Settings.saveOnboarded(ctx, true);
    Settings.saveOnboardStep(ctx, 0);
    log('onboard_done', skipped ? 'skipped' : 'done');
    router.replaceUrl({ url: 'pages/MainShell' }).catch((e: Error) => {
      log('onboard_replace_error', e.message);
    });
  }

  /** 老设备换机/重装：跳过其余引导，直接进设置「备份恢复」（对齐原版向导欢迎页的恢复入口）。 */
  private openRestore(): void {
    const ctx = getContext() as common.UIAbilityContext;
    Settings.saveOnboarded(ctx, true);
    Settings.saveOnboardStep(ctx, 0);
    Runtime.shellTab = 4;
    ShellNav.requestSettingsPage('backup');
    log('onboard_restore', '1');
    router.replaceUrl({ url: 'pages/MainShell' }).catch((e: Error) => {
      log('onboard_replace_error', e.message);
    });
  }

  @Builder
  dots() {
    Row({ space: 6 }) {
      ForEach([0, 1, 2], (i: number) => {
        Text('').width(this.step === i ? 18 : 7).height(7).borderRadius(4)
          .backgroundColor(this.step >= i ? AppColors.primary : AppColors.line)
      }, (i: number) => `${i}`)
    }.width('100%').justifyContent(FlexAlign.Center).margin({ bottom: 10 })
  }

  @Builder
  point(icon: string, title: string, desc: string) {
    Row({ space: 10 }) {
      Text(icon).fontSize(16).width(24)
      Column({ space: 3 }) {
        Text(title).fontSize(13).fontColor(AppColors.text)
        Text(desc).fontSize(11).fontColor(AppColors.sub).lineHeight(17)
      }.layoutWeight(1).alignItems(HorizontalAlign.Start)
    }.width('100%').alignItems(VerticalAlign.Top)
  }

  build() {
    Column({ space: 0 }) {
      Row() {
        Text('涛声').fontSize(20).fontWeight(FontWeight.Bold).fontColor(AppColors.text)
        Blank()
        Text('跳过')
          .fontSize(12).fontColor(AppColors.sub)
          .padding({ left: 10, right: 4, top: 6, bottom: 6 })
          .onClick(() => {
            this.finish(true);
          })
      }.width('100%').padding({ top: 8 })

      Blank().height(18)

      if (this.step === 0) {
        Column({ space: 10 }) {
          Text('第一步 · 让涛声听见').fontSize(21).fontWeight(FontWeight.Bold).fontColor(AppColors.text)
          Text('涛声全天在听，但只存有人声的片段；安静的时候不录，也不上传。')
            .fontSize(12).fontColor(AppColors.sub).lineHeight(19)
          Column({ space: 12 }) {
            this.point('🎙', '需要麦克风权限', '不授权就录不了，其他功能也用不起来')
            this.point('🔒', '声音留在本机', '本地转写；换成云端转写时才会把片段发出去')
            this.point('🔇', '不占着麦克风不放', '其他 App 要录音时会自己让出来')
          }.width('100%').padding(14)
          .backgroundColor(AppColors.card).borderRadius(AppMetrics.cardRadius)
          .border({ width: 1, color: AppColors.line })
          if (this.micOk) {
            Text('麦克风已允许').fontSize(11).fontColor(AppColors.success)
          }
        }.width('100%').alignItems(HorizontalAlign.Start)
      } else if (this.step === 1) {
        Column({ space: 10 }) {
          Text('第二步 · 让它一直在').fontSize(21).fontWeight(FontWeight.Bold).fontColor(AppColors.text)
          Text('涛声要常驻才听得到一整天。通知和后台这两样开了，锁屏、切走都不会断。')
            .fontSize(12).fontColor(AppColors.sub).lineHeight(19)
          Column({ space: 12 }) {
            this.point('🔔', '通知', '录音中、待办到点提醒都靠它；关了提醒发不出去')
            this.point('🔋', '后台常驻', '录音时挂长时任务；锁屏继续录，电量一夜约 10%')
            this.point('🛡', '别被清理', '在系统里把涛声设为“允许后台活动”，别一键清理')
          }.width('100%').padding(14)
          .backgroundColor(AppColors.card).borderRadius(AppMetrics.cardRadius)
          .border({ width: 1, color: AppColors.line })
          Text(this.notifOk ? '通知已打开' : '通知还没打开')
            .fontSize(11).fontColor(this.notifOk ? AppColors.success : AppColors.amber)
        }.width('100%').alignItems(HorizontalAlign.Start)
      } else {
        Column({ space: 10 }) {
          Text('第三步 · 怎么用').fontSize(21).fontWeight(FontWeight.Bold).fontColor(AppColors.text)
          Text('不用喊口令，正常说话就行。三件事记住就够用。')
            .fontSize(12).fontColor(AppColors.sub).lineHeight(19)
          Column({ space: 12 }) {
            this.point('💬', '直接说事', '“明天下午三点提醒我交材料”，原话就在首页“最近一句”里')
            this.point('✅', '待办要你点一下', '自动整理出的待办先在首页确认，确认后才进未完成列表')
            this.point('🌙', '晚上不用管', '夜间自动进入睡眠监测，早上看一页报告，手动开的也会自动结束')
          }.width('100%').padding(14)
          .backgroundColor(AppColors.card).borderRadius(AppMetrics.cardRadius)
          .border({ width: 1, color: AppColors.line })
        }.width('100%').alignItems(HorizontalAlign.Start)
      }

      if (this.msg !== '') {
        Text(this.msg).fontSize(11).fontColor(AppColors.amber).width('100%').padding({ top: 8 })
      }

      Blank()

      // 进度点在按钮上方，说明文字在按钮下方：之前三个挤在一起（首装实拍发现）。
      this.dots()

      if (this.step === 0) {
        Column({ space: 8 }) {
          Button(this.micOk ? '继续' : '开启麦克风')
            .height(44).fontSize(14).width('100%')
            .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(22)
            .onClick(() => {
              if (this.micOk) {
                this.goto(1);
              } else {
                this.askMic();
              }
            })
          Text('换手机了？从备份恢复 ›')
            .fontSize(12).fontColor(AppColors.primary)
            .padding({ top: 4, bottom: 4 })
            .onClick(() => {
              this.openRestore();
            })
        }.width('100%').alignItems(HorizontalAlign.Center)
      } else if (this.step === 1) {
        Column({ space: 8 }) {
          Button(this.notifAsking ? '正在请求通知…'
            : (this.notifOk ? '下一步' : (this.notifAsked ? '先不开启，继续' : '允许通知并继续')))
            .height(44).fontSize(14).width('100%')
            .enabled(!this.notifAsking)
            .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(22)
            .onClick(() => {
              this.nextFromNotif();
            })
        }.width('100%')
      } else {
        Button('开始用').height(44).fontSize(14).width('100%')
          .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(22)
          .onClick(() => {
            this.finish(false);
          })
      }

      Text('以后想重看，去“设置 → 关于 → 这个版本能做什么”。')
        .fontSize(10).fontColor(AppColors.faint).padding({ top: 12, bottom: 18 })
    }
    .width('100%').height('100%')
    .padding({ left: AppMetrics.pagePadding, right: AppMetrics.pagePadding })
    .backgroundColor(AppColors.bg)
    .alignItems(HorizontalAlign.Start)
  }
}
