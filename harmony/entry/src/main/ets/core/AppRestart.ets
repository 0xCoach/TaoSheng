/**
 * 批次 D3：恢复暂存完成后的重启助手。
 *
 * 真机实测（2026-12-24 build6）：原来用 ctx.startAbility(EntryAbility 自己) 再 terminateSelf 的做法
 * 不会重启——对已在运行的同一实例 startAbility 只走 onNewWant（日志 isNewWant:1，pid 不变），
 * 随后 terminateSelf 把进程杀掉，应用直接消失，要用户手动点开（pending 仍会在冷启动 apply，数据不丢）。
 *
 * 改为官方进程级重启：appRecovery.restartApp()（语义：重启当前进程并启动恢复目标 ability）。
 * 用 enableAppRecovery(NO_RESTART) 保持原有崩溃行为不变（不新增崩溃自动重启），只借用它的主动重启；
 * setRestartWant 明确落到 EntryAbility。注意官方约束：两次 restartApp 间隔必须大于 1 分钟，
 * 1 分钟内二次调用会退出但不重启——这时下次冷启动照样 apply pending，数据仍正确。
 */
import { appRecovery, common, Want } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

export class AppRestart {
  static restart(ctx: common.UIAbilityContext): boolean {
    try {
      // enableAppRecovery 已在 EntryAbility.onCreate 启动时启用（RESTART_WHEN_JS_CRASH）。
      // 这里若再调 enableAppRecovery(NO_RESTART) 会覆盖启动时的配置，系统会记 "not recover app" 只杀不拉。
      const want: Want = {
        bundleName: ctx.abilityInfo.bundleName,
        abilityName: 'EntryAbility',
      };
      appRecovery.setRestartWant(want);
      appRecovery.restartApp();
      hilog.info(DOMAIN, TAG, '[TAOSHENG] restore_restart_apprecovery=1');
      return true;
    } catch (e) {
      hilog.info(DOMAIN, TAG, '[TAOSHENG] restore_restart_apprecovery_err=%{public}s', `${e}`);
    }
    // 兜底：官方接口不可用时至少结束当前实例，让用户重开后由 pending 完成恢复。
    try {
      const want: Want = {
        bundleName: ctx.abilityInfo.bundleName,
        abilityName: 'EntryAbility',
        parameters: { restoreAfterStage: '1' },
      };
      ctx.startAbility(want).then(() => {
        hilog.info(DOMAIN, TAG, '[TAOSHENG] restore_restart_start_ability=1');
        setTimeout(() => {
          try {
            ctx.terminateSelf();
          } catch (e) {
            hilog.info(DOMAIN, TAG, '[TAOSHENG] restore_terminate_err=%{public}s', `${e}`);
          }
        }, 500);
      }).catch((e: Error) => {
        hilog.info(DOMAIN, TAG, '[TAOSHENG] restore_restart_err=%{public}s', e.message);
      });
      return true;
    } catch (e) {
      hilog.info(DOMAIN, TAG, '[TAOSHENG] restore_restart_throw=%{public}s', `${e}`);
      return false;
    }
  }
}
