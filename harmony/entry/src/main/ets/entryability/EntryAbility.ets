import AbilityConstant from '@ohos.app.ability.AbilityConstant';
import ConfigurationConstant from '@ohos.app.ability.ConfigurationConstant';
import hilog from '@ohos.hilog';
import UIAbility from '@ohos.app.ability.UIAbility';
import Want from '@ohos.app.ability.Want';
import window from '@ohos.window';
import { KeyboardAvoidMode } from '@kit.ArkUI';
import { backgroundTaskManager } from '@kit.BackgroundTasksKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { appRecovery, wantAgent, WantAgent } from '@kit.AbilityKit';
import { process } from '@kit.ArkTS';
import { B7Link } from '../common/B7Link';
import { Runtime } from '../core/Runtime';
import { TodoReminder } from '../core/TodoReminder';
import { Reminders } from '../core/Reminders';
import { SleepStore } from '../core/SleepStore';
import { SleepRetention } from '../core/SleepRetention';
import { notificationManager } from '@kit.NotificationKit';
import { PhoneCalendar, StrongCalendarSync } from '../core/PhoneCalendar';
import { CrashLog } from '../core/CrashLog';
import { Player } from '../core/Player';
import { Sched } from '../core/Sched';
import { MemoryStore } from '../core/MemoryStore';
import { Configuration } from '@ohos.app.ability.Configuration';
import { Settings, AppFlags } from '../core/Settings';
import { RestorePending } from '../core/RestorePending';
import { OrigRestore } from '../core/OrigRestore';
import { OrigTestFlow } from '../core/OrigTestFlow';
import { ThemeManager } from '../common/AppTheme';
import { fileIo } from '@kit.CoreFileKit';

const DOMAIN: number = 0x0001;
const TAG: string = 'AUTOTEST';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, `[AUTOTEST] ${k}=${v}`);
}

export default class EntryAbility extends UIAbility {
  /**
   * D3：启动早期恢复（pending apply / 崩溃事务回滚）完成承诺。
   * Settings.load、首帧加载与前台调度都等它 resolve，避免业务 store/调度在恢复覆盖中途读旧数据或回写。
   */
  private restoreReady: Promise<void> = Promise.resolve();
  /** #248 系统挂起长时任务后的重建单飞与节流（避免 suspend→重建→suspend 紧循环）。 */
  private bgRecovering: boolean = false;
  private bgRecoverAt: number = 0;

  private auditBg(key: string, value: string | number): void {
    try {
      SleepStore.autoDebug(this.context, key, value);
    } catch (e) {
      log('bg_audit_error', String(e));
    }
  }

  /**
   * #248：夜间实测 04:27 系统把长时任务挂起（pid 未变、心跳/auto.log 停 7.6 小时）。
   * 系统对连续任务有 suspend 首查机制：首次不达标只标记 suspended，退后台即冻结进程。
   * 收到 suspend 后立刻落盘原因，并用纯 audioRecording 重建一次任务；失败交给 Record 看门狗重试。
   */
  private rebuildLongTask(reason: number): void {
    const now: number = Date.now();
    if (this.bgRecovering || now - this.bgRecoverAt < 60000) {
      this.auditBg('bg_recover_skip', reason);
      return;
    }
    this.bgRecovering = true;
    this.bgRecoverAt = now;
    this.auditBg('bg_recover_try', reason);
    const ctx = this.context;
    backgroundTaskManager.stopBackgroundRunning(ctx).then((): void => {
      log('bg_recover_stop', 'ok');
    }, (e: BusinessError): void => {
      // 任务可能已被系统摘掉，停止失败不阻塞重建。
      this.auditBg('bg_recover_stop_err', `${e.code}:${e.message}`);
    }).then((): Promise<void> => {
      const info: wantAgent.WantAgentInfo = {
        wants: [{ bundleName: ctx.abilityInfo.bundleName, abilityName: ctx.abilityInfo.name }],
        actionType: wantAgent.OperationType.START_ABILITY,
        requestCode: 1007,
        actionFlags: [wantAgent.WantAgentFlags.UPDATE_PRESENT_FLAG],
      };
      return wantAgent.getWantAgent(info).then((agent: WantAgent): Promise<void> => {
        return backgroundTaskManager.startBackgroundRunning(ctx, ['audioRecording'], agent).then((): void => {
        });
      });
    }).then((): void => {
      this.auditBg('bg_recover_ok', 'audioRecording');
      log('bg_recover_ok', 'audioRecording');
      this.bgRecovering = false;
    }, (e: BusinessError): void => {
      Runtime.bgTaskLost = true;
      this.auditBg('bg_recover_fail', `${e.code}:${e.message}`);
      log('bg_recover_fail', `${e.code}:${e.message}`);
      this.bgRecovering = false;
    });
  }

  onCreate(want: Want, launchParam: AbilityConstant.LaunchParam): void {
    const now: number = Date.now();
    // #263 恢复后自动重启：appRecovery 必须在进程启动时启用（真机实测在运行中才调 enable 会记 "not recover app"），
    // 配合 module.json5 里 EntryAbility 的 "recoverable": true，restore 暂存完成后 restartApp() 才能把应用拉回来。
    // 只在故障（JS 崩溃）时允许系统拉回，不影响正常行为；NO_RESTART 下主动 restartApp 只会退出不重启。
    try {
      appRecovery.enableAppRecovery(
        appRecovery.RestartFlag.RESTART_WHEN_JS_CRASH,
        appRecovery.SaveOccasionFlag.SAVE_WHEN_ERROR,
        appRecovery.SaveModeFlag.SAVE_WITH_FILE,
      );
    } catch (e) {
      hilog.info(DOMAIN, TAG, '[AUTOTEST] apprecovery_enable_err=%{public}s', `${e}`);
    }
    B7Link.startTs = now;
    B7Link.state = 'foreground';
    // 以下 --ps 参数只在 Runtime.allowDebugHooks=true 时解析；公开发布默认关闭。
    if (Runtime.allowDebugHooks) {
      // 阶段 1：设备自测开关，hdc aa start ... --ps selftest 1 触发
      const flag: Object | undefined = want.parameters?.['selftest'];
      Runtime.selftest = `${flag}` === '1';
      const tierParam: Object | undefined = want.parameters?.['tier'];
      Runtime.tierForce = tierParam === undefined ? 0 : Number(`${tierParam}`);
      const pageParam: Object | undefined = want.parameters?.['page'];
      Runtime.startPage = pageParam === undefined ? '' : `${pageParam}`;
      const loopParam: Object | undefined = want.parameters?.['loop'];
      if (loopParam !== undefined) {
        const n: number = Number(`${loopParam}`);
        Runtime.selftestLoop = n > 0 ? n : 1;
      }
      Runtime.autoStartForce = `${want.parameters?.['autostart']}` === '1';
      const vadOnlyParam: Object | undefined = want.parameters?.['vadonly'];
      if (vadOnlyParam !== undefined) {
        Runtime.vadOnly = `${vadOnlyParam}` !== '0';
      }
      Runtime.keepScreenOn = `${want.parameters?.['keepscreen']}` === '1';
      Runtime.digestOnce = `${want.parameters?.['digest']}` === '1';
      Runtime.backupOnce = `${want.parameters?.['backup']}` === '1';
      Runtime.dailyOnce = `${want.parameters?.['daily']}` === '1';
      Runtime.vpTest = `${want.parameters?.['vptest']}` === '1';
      const vpDayParam: Object | undefined = want.parameters?.['vpday'];
      Runtime.vpTestDay = vpDayParam === undefined ? '' : `${vpDayParam}`;
      const vpFileParam: Object | undefined = want.parameters?.['vpfile'];
      Runtime.vpFile = vpFileParam === undefined ? '' : `${vpFileParam}`;
      Runtime.vpRepair = `${want.parameters?.['vprepair']}` === '1';
      const vpRebuildParam: Object | undefined = want.parameters?.['vprebuild'];
      Runtime.vpRebuildName = vpRebuildParam === undefined ? '' : `${vpRebuildParam}`;
      const vpRebuildDayParam: Object | undefined = want.parameters?.['vprebuildday'];
      Runtime.vpRebuildDay = vpRebuildDayParam === undefined ? '' : `${vpRebuildDayParam}`;
      Runtime.diarTest = `${want.parameters?.['diartest']}` === '1';
      const diarFileParam = want.parameters?.['diarfile'];
      Runtime.diarFile = typeof diarFileParam === 'string' ? diarFileParam : '';
      const localTestParam: Object | undefined = want.parameters?.['localtest'];
      let localTestRaw: string = localTestParam !== undefined ? `${localTestParam}` : '';
      // #256：aa start 多个 --ps 只认第一个（且 shell 会把 # 当注释），实验开关改挂在 localtest 值后面：localtest zh+f16,par
      const hashAt: number = localTestRaw.indexOf('+');
      Runtime.npuFlags = hashAt >= 0 ? localTestRaw.substring(hashAt + 1) : '';
      Runtime.localTest = hashAt >= 0 ? localTestRaw.substring(0, hashAt) : localTestRaw;
      const localTierParam: Object | undefined = want.parameters?.['localtier'];
      Runtime.localTier = localTierParam !== undefined && Number(`${localTierParam}`) > 0 ? Number(`${localTierParam}`) : 0;
      const localLangParam: Object | undefined = want.parameters?.['locallang'];
      Runtime.localLang = localLangParam !== undefined ? `${localLangParam}` : '';
      const npuFlagsParam: Object | undefined = want.parameters?.['npuflags'];
      if (Runtime.npuFlags === '' && npuFlagsParam !== undefined) {
        Runtime.npuFlags = `${npuFlagsParam}`;
      }
      hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] ability_npu_flags=%{public}s', Runtime.npuFlags);
      Runtime.fullAudio = `${want.parameters?.['fullaudio']}` === '1';
      Runtime.pipeTest = `${want.parameters?.['pipetest']}` === '1';
      Runtime.locTest = `${want.parameters?.['loctest']}` === '1';
      Runtime.sleepSwitchTest = `${want.parameters?.['sleepswitch']}` === '1';
      const sleepTestParam: Object | undefined = want.parameters?.['sleeptest'];
      const sleepTestSec: number = sleepTestParam !== undefined ? Number(`${sleepTestParam}`) : 0;
      Runtime.sleepTestSec = Number.isFinite(sleepTestSec) && sleepTestSec > 0 ? Math.min(600, Math.floor(sleepTestSec)) : 0;
      Runtime.remReset = `${want.parameters?.['remreset']}` === '1';
      Runtime.crashProbe = `${want.parameters?.['crashprobe']}` === '1';
      Runtime.calTestMode = want.parameters?.['caltest'] !== undefined ? `${want.parameters?.['caltest']}` : '';
    }
    // 桌面小组件点「加待办」会带 widgetPage=memory 进来：页面消费后自己清空。
    Runtime.widgetPage = want.parameters?.['widgetPage'] !== undefined ? `${want.parameters?.['widgetPage']}` : '';
    // 卡片主按钮（暂停/恢复/开始/记一下）走 router 拉起 App，动作名从这里带进来
    Runtime.widgetAct = want.parameters?.['widgetAct'] !== undefined ? `${want.parameters?.['widgetAct']}` : '';
    // 以下 --ps 参数只在 Runtime.allowDebugHooks=true 时解析；公开发布默认关闭。
    if (Runtime.allowDebugHooks) {
      const pn: number = Number(`${want.parameters?.['probenow']}`);
      Runtime.probeNow = Number.isFinite(pn) && pn > 0 ? pn : 0;
      Runtime.probeAt = Date.now();
      const origTestParam: Object | undefined = want.parameters?.['origtest'];
      Runtime.origTestPath = origTestParam === undefined ? '' : `${origTestParam}`;
      const origPassParam: Object | undefined = want.parameters?.['origpass'];
      Runtime.origTestPass = origPassParam === undefined ? '' : `${origPassParam}`;
      const origFlowParam: Object | undefined = want.parameters?.['origflow'];
      Runtime.origFlowPath = origFlowParam === undefined ? '' : `${origFlowParam}`;
      Runtime.origFlowPass = origPassParam === undefined ? '' : `${origPassParam}`;
      Runtime.origFlowReplace = `${want.parameters?.['origreplace']}` === '1';
      Runtime.origFlowInspectOnly = `${want.parameters?.['origmode']}` === 'inspect';
      Runtime.origClean = want.parameters?.['origclean'] !== undefined;
    }
    hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] ability_pipe_test=%{public}s', Runtime.pipeTest ? '1' : '0');
    hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] ability_full_audio=%{public}s', Runtime.fullAudio ? '1' : '0');
    hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] ability_vp_test=%{public}s', Runtime.vpTest ? '1' : '0');
    hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] ability_keep_screen=%{public}s', Runtime.keepScreenOn ? '1' : '0');
    hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] ability_vad_only=%{public}s', Runtime.vadOnly ? '1' : '0');
    hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] ability_autostart=%{public}s', Runtime.autoStartForce ? '1' : '0');
    hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] ability_loop=%{public}d', Runtime.selftestLoop);
    hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] ability_start_page=%{public}s', Runtime.startPage);
    hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] ability_tier_force=%{public}d', Runtime.tierForce);
    hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] ability_local_test=%{public}s', Runtime.localTest);
    hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] ability_selftest=%{public}s', Runtime.selftest ? '1' : '0');
    hilog.info(0x0000, 'testTag', '%{public}s', 'Ability onCreate');
    // B6：冷启动锚点，设备墙钟毫秒（与外部 /proc 采样同一时钟）
    hilog.info(0x0001, 'AUTOTEST', '[AUTOTEST] ability_create_ts_ms=%{public}d', now);
    // B7：进程锚点。进程重启时 pid 变化、本锚点会再次出现
    log('ability_pid', process.pid);
    log('b7_start_ts_ms', now);
    // 全局未捕获异常落盘 + 启动标记（P9）。12-14 早上点“睡眠报告”闪退一次时，
    // hilog 已滚掉、faultlog 为空、/data/log 无权限，崩溃栈只能靠自己留。
    CrashLog.install(this.context);
    // D3：必须先在设置/业务 store 初始化前提交待恢复包（或回滚上次中断事务），
    // 否则运行中的内存态可能把恢复覆盖掉。完成后再走常规启动初始化。
    this.restoreReady = RestorePending.applyAtStartup(this.context)
      .then((mode: string): void => {
        if (mode !== '') {
          log('restore_startup', mode);
        }
      })
      .catch((e: Error): void => {
        log('restore_startup_error', e.message);
      })
      .then((): void => {
        this.bootCore();
      });
  }

  /** 恢复提交/回滚完成后的常规启动初始化：设置、播放器、睡眠修复、长时任务监听。 */
  private bootCore(): void {
    // 设置先加载：到点任务（自动备份/回顾/推送）和播放器都读 AppFlags，
    // 以前只等根页面 onAppear 加载，3 秒后的 Sched.beat 可能还在用默认值。
    try {
      Settings.load(this.context);
    } catch (e) {
      log('settings_load_error', String(e));
    }
    if (Runtime.origClean) {
      Runtime.origClean = false;
      try {
        OrigTestFlow.cleanup(this.context);
      } catch (e) {
        log('origclean_error', String(e));
      }
    }
    if (Runtime.origTestPath !== '') {
      const p: string = Runtime.origTestPath;
      const pass: string = Runtime.origTestPass;
      Runtime.origTestPath = '';
      Runtime.origTestPass = '';
      OrigRestore.testConvert(this.context, p, pass, `${this.context.filesDir}/export/origtest_report.json`)
        .catch((e: Error): void => {
          log('origtest_error', e.message);
        });
    }
    // 睡眠监测运行态的初始值：Record 的 startSleep/stopSleep 会更新，设置页据此显示/切换按钮。
    AppStorage.setOrCreate<boolean>('recordSleeping', false);
    // 统一播放器：注册一次输出设备变化监听，并接上"记住倍速"（Settings 已 load 过才有值）。
    try {
      Player.install(this.context);
    } catch (e) {
      log('player_install_error', String(e));
    }
    try {
      SleepStore.repair(this.context);
      SleepRetention.prune(this.context, Date.now());
    } catch (e) {
      log('sleep_repair_error', String(e));
    }

    // B7 §3.1-3：#248 长时任务 cancel/suspend/active 三类事件都落盘到 sleep/auto.log，
    // 不再只打会被冲掉的 hilog；suspend 时立即尝试用纯录音长任务自愈。
    try {
      backgroundTaskManager.on('continuousTaskCancel',
        (info: backgroundTaskManager.ContinuousTaskCancelInfo) => {
          const detail: string = `${info.id}:${info.reason}`;
          this.auditBg('bg_cancel', detail);
          log('bg_cancel_ts_ms', Date.now());
          log('bg_cancel_reason', info.reason);
          log('bg_cancel_task_id', info.id);
        });
      log('bg_cancel_listener', 'registered');
    } catch (e) {
      this.auditBg('bg_cancel_listener_err', String(e));
      log('bg_cancel_listener_error', String(e));
    }
    try {
      backgroundTaskManager.on('continuousTaskSuspend',
        (info: backgroundTaskManager.ContinuousTaskSuspendInfo) => {
          const detail: string = `${info.continuousTaskId}:${info.suspendReason}`;
          this.auditBg('bg_suspend', detail);
          log('bg_suspend_ts_ms', Date.now());
          log('bg_suspend_reason', info.suspendReason);
          this.rebuildLongTask(info.suspendReason);
        });
      log('bg_suspend_listener', 'registered');
    } catch (e) {
      this.auditBg('bg_suspend_listener_err', String(e));
      log('bg_suspend_listener_error', String(e));
    }
    try {
      backgroundTaskManager.on('continuousTaskActive',
        (info: backgroundTaskManager.ContinuousTaskActiveInfo) => {
          this.auditBg('bg_active', info.id);
          log('bg_active_ts_ms', Date.now());
        });
      log('bg_active_listener', 'registered');
    } catch (e) {
      this.auditBg('bg_active_listener_err', String(e));
      log('bg_active_listener_error', String(e));
    }
  }

  /**
   * App 已经在跑时被卡片再次拉起（点「加待办」）：onCreate 不会再走，参数只能在这里接。
   * 只认 widgetPage 这一个，其余的调试参数保持上一次的值，别因为点一下卡片把档位/自测全洗掉。
   */
  onNewWant(want: Want, launchParam: AbilityConstant.LaunchParam): void {
    const page: Object | undefined = want.parameters?.['widgetPage'];
    if (page !== undefined) {
      Runtime.widgetPage = `${page}`;
      log('ability_new_want_widget_page', Runtime.widgetPage);
    }
    // 卡片主按钮带了动作就记下，页面 onPageShow / tick 会消费掉（见 Record.adoptWidgetAct）
    const act: Object | undefined = want.parameters?.['widgetAct'];
    if (act !== undefined) {
      Runtime.widgetAct = `${act}`;
      log('ability_new_want_widget_act', Runtime.widgetAct);
    }
  }

  onDestroy(): void {
    hilog.info(0x0000, 'testTag', '%{public}s', 'Ability onDestroy');
    // 正常走到这里才算“上次正常退出”；崩溃或被强杀时标记会留着，下次启动能看到。
    CrashLog.markStop(this.context);
    log('ability_destroy_ts_ms', Date.now());
    log('ability_destroy_pid', process.pid);
  }

  onWindowStageCreate(windowStage: window.WindowStage): void {
    hilog.info(0x0000, 'testTag', '%{public}s', 'Ability onWindowStageCreate');
    hilog.info(0x0001, 'AUTOTEST', '[AUTOTEST] window_stage_create_ts_ms=%{public}d', Date.now());

    // D3：恢复提交/回滚完成后再加载页面，避免首页/各 store 在覆盖中途初始化。
    this.restoreReady.then((): void => {
    // 外观主题先定下来（对齐原版 MainActivity 启动先读 theme）：资源色与系统控件才按浅/深模式加载。
    try {
      Settings.load(this.context);
    } catch (e) {
      log('settings_load_err_theme', String(e));
    }
    ThemeManager.init(this.context);
    // #194 方案 B：默认加载单页 Tabs 主壳；各一级页签常驻其中，切页不再重建 Record。
    let page: string = 'pages/MainShell';
    Runtime.shellTab = 0;
    if (Runtime.startPage === 'sessions') {
      page = 'pages/Sessions';
    } else if (Runtime.startPage === 'voiceprint') {
      page = 'pages/VoiceprintPage';
    } else if (Runtime.startPage === 'location') {
      page = 'pages/LocationPage';
    } else if (Runtime.startPage === 'label') {
      // 标注页：--ps page label，用于真机验收「存为新人」这类必须手工点的交互
      page = 'pages/LabelPage';
    } else if (Runtime.startPage === 'settings') {
      // 直达设置页签：仍是主壳，只是初始页签给 4，返回键/底部 Dock 与正常进入完全一致。
      page = 'pages/MainShell';
      Runtime.shellTab = 4;
    }
    // 首次安装先走三步引导（P8）：引导完成后再回主壳；自测/autostart 注入不拦。
    if (page === 'pages/MainShell' && !AppFlags.onboarded && !Runtime.selftest && !Runtime.autoStartForce) {
      page = 'pages/OnboardingPage';
    }
    log('start_page', `${page}:${Runtime.shellTab}`);
    windowStage.loadContent(page, (err) => {
      if (err.code) {
        hilog.error(0x0000, 'testTag', 'Failed to load the content. Cause: %{public}s', JSON.stringify(err) ?? '');
        return;
      }
      hilog.info(0x0000, 'testTag', 'Succeeded in loading the content.');
      // 主题对齐原版：不再强制浅色；Light/Dark 显式设置，System 交还系统。
      try {
        ThemeManager.applyColorMode(this.context);
      } catch (e) { log('color_mode_err', `${e}`); }
      // 窗口背景铺满整窗（含底部导航指示器避让区），跟随主题底色。
      try {
        const win = windowStage.getMainWindowSync();
        win.setWindowBackgroundColor(ThemeManager.hex('bg'));
        // 软键盘避让从默认 OFFSET（整页上移顶栏消失、输入栏被压在键盘下）改为 RESIZE：
        // 页面按键盘上方可见区重新布局，常驻 Tabs 壳与各页输入栏自然贴键盘（#194 方案 B 真机验收发现）。
        win.getUIContext().setKeyboardAvoidMode(KeyboardAvoidMode.RESIZE);
        log('kb_avoid_mode', 'resize');
      } catch (e) { log('win_bg_err', `${e}`); }
      if (Runtime.keepScreenOn) {
        try {
          windowStage.getMainWindowSync().setWindowKeepScreenOn(true);
          hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] keep_screen_on=1');
        } catch (e) {
          hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] keep_screen_error=%{public}s', String(e));
        }
      }
      if (Runtime.origFlowPath !== '') {
        const flowUrl: string = Runtime.origFlowPath;
        const flowPass: string = Runtime.origFlowPass;
        const flowReplace: boolean = Runtime.origFlowReplace;
        const flowInspectOnly: boolean = Runtime.origFlowInspectOnly;
        Runtime.origFlowPath = '';
        Runtime.origFlowPass = '';
        Runtime.origFlowReplace = false;
        Runtime.origFlowInspectOnly = false;
        // 等首帧与常规启动稳定后再跑数据页同款恢复链路，确保测到的是真实运行中场景。
        setTimeout((): void => {
          OrigTestFlow.run(this.context, flowUrl, flowPass, flowReplace, flowInspectOnly,
            `${this.context.filesDir}/export/origflow_report.json`)
            .catch((e: Error): void => {
              log('origflow_launcher_error', e.message);
            });
        }, 2500);
      }
    });
    });
  }

  onWindowStageDestroy(): void {
    // Main window is destroyed, release UI related resources
    hilog.info(0x0000, 'testTag', '%{public}s', 'Ability onWindowStageDestroy');
    log('window_stage_destroy_ts_ms', Date.now());
  }

  /** 系统深浅色切换：跟随系统模式时更新色板/窗口底并通知页面。 */
  onConfigurationUpdate(newConfig: Configuration): void {
    try {
      ThemeManager.onSystemConfig(this.context, newConfig.colorMode);
    } catch (e) {
      log('config_update_theme_err', String(e));
    }
  }

  onForeground(): void {
    // Ability has brought to foreground
    hilog.info(0x0000, 'testTag', '%{public}s', 'Ability onForeground');
    B7Link.setState('foreground');
    AppStorage.setOrCreate<boolean>('appForeground', true);
    log('ability_fg_ts_ms', Date.now());
    log('bg.state', 'foreground');
    // D3：提醒/调度/去重等会读写业务数据的前台任务，统一等启动恢复提交后再跑。
    this.restoreReady.then((): void => {
    if (Runtime.calTestMode === '2') {
      PhoneCalendar.remove(this.context, 'selftest|日历自检').then((ok: boolean) => {
        log('cal_test_removed', ok ? 1 : 0);
      });
    } else if (Runtime.calTestMode === '1') {
      const d: Date = new Date(Date.now() + 10 * 60 * 1000);
      const hh: string = d.getHours() < 10 ? `0${d.getHours()}` : `${d.getHours()}`;
      const mi: string = d.getMinutes() < 10 ? `0${d.getMinutes()}` : `${d.getMinutes()}`;
      const due: string = `${d.getFullYear()}-${d.getMonth() + 1 < 10 ? '0' : ''}${d.getMonth() + 1}-` +
        `${d.getDate() < 10 ? '0' : ''}${d.getDate()} ${hh}:${mi}`;
      PhoneCalendar.add(this.context, 'selftest|日历自检', '涛声日历自检', due, '我').then((id: number) => {
        log('cal_test_added', id);
      });
    }
    if (Runtime.remReset) {
      Reminders.cancelAll().then((n: number) => {
        log('reminder_reset_done', n);
        Reminders.sync(this.context).then((m: number) => {
          log('reminder_reset_sync', m);
        });
      });
    }
    // 通知总开关：应用本身通知权限仍要检查；但系统代理提醒 1700002 的真正根因在系统
    // ReminderControl 的 reminder_capability 云校验（VerifyCloudCapability 失败 → notification not allowed），
    // 不是这里没开通知，也不是“提醒数量超限”。调试签名拿不到该能力，强提醒改用 PhoneCalendar 兜底。
    notificationManager.isNotificationEnabled().then((on: boolean) => {
      log('notif_enabled', on ? 1 : 0);
    }).catch((e: Error) => {
      log('notif_check_error', e.message);
    });
    Reminders.sync(this.context).then((n: number) => {

      log('reminder_fg_sync', n);
      PhoneCalendar.syncStrong(this.context, MemoryStore.listTodos(this.context, false), false,
        Reminders.cooling(this.context)).then((sr: StrongCalendarSync) => {
        if (sr.wanted > 0 || sr.added > 0 || sr.removed > 0 || sr.error !== '') {
          log('strong_calendar_fg', `active=${sr.active ? 1 : 0}:wanted=${sr.wanted}:linked=${sr.linked}` +
            `:perm=${sr.permission ? 1 : 0}:add=${sr.added}:del=${sr.removed}:err=${sr.error}`);
        }
      }).catch((e: Error) => {
        log('strong_calendar_fg_error', e.message);
      });
    }).catch((e: Error) => {
      log('reminder_fg_sync_error', e.message);
    });
    TodoReminder.check(this.context).then((n: number) => {

      if (n > 0) {
        log('todo_reminder_fg', n);
      }
    }).catch((e: Error) => {
      log('todo_reminder_fg_error', e.message);
    });
    // 到点任务（夜报出稿/推送）的冷启动兜底。延后 3 秒：首帧和会话扫描先跑完，
    // 别让“每周一次”的检查挤在打开 App 的那一帧上（#84 就是首帧卡顿）。
    setTimeout(() => {
      Sched.beat(this.context, true);
    }, 3000);
    if (Runtime.dailyOnce) {
      setTimeout(() => {
        Sched.dailyNow(this.context).then((note: string) => {
          log('daily_now_result', note === '' ? 'none' : note);
        }).catch((e: Error) => {
          log('daily_now_error', e.message);
        });
      }, 4000);
    }
    // #251 清理 NPU 调优期遗留的 ms/ 实验模型目录（约 1.2GB，代码已不再引用；幂等）。
    setTimeout(() => {
      try {
        const legacyMs: string = `${this.context.filesDir}/ms`;
        if (fileIo.accessSync(legacyMs)) {
          fileIo.rmdirSync(legacyMs);
          log('legacy_ms_removed', 1);
        }
      } catch (e) {
        log('legacy_ms_remove_error', `${e}`);
      }
    }, 6000);
    // 历史数据清理：同一段原文因措辞漂移堆出来的重复待办，收成一条（幂等，第二次跑就是 0）。
    setTimeout(() => {
      try {
        const note: string = MemoryStore.dedupByRow(this.context);
        if (note !== '0:0') {
          log('todo_dedup_row_boot', note);
        }
      } catch (e) {
        log('todo_dedup_row_error', `${e}`);
      }
    }, 5000);
    });
  }

  onBackground(): void {
    // Ability has back to background
    hilog.info(0x0000, 'testTag', '%{public}s', 'Ability onBackground');
    B7Link.setState('background');
    AppStorage.setOrCreate<boolean>('appForeground', false);
    log('ability_bg_ts_ms', Date.now());
    log('bg.state', 'background');
  }
}

