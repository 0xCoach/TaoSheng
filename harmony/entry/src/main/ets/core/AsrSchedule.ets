/**
 * #244 P1 转写时机门控（对齐原版 TranscribeScheduler / TranscriptScreen「什么时候转」）：
 *  - 只在 WiFi 下转写：当前默认网络不是 WiFi/以太网时暂停上传，录音段留在 pending 队列；
 *  - 非实时：按 asrIntervalMin 分钟一批转写，用 AppFlags.asrNextFlushAt 记录下一批时间。
 * 规则集中在这里，Record.pumpUploads 只负责按 gate 结果暂停/排定时器。
 */
import { connection } from '@kit.NetworkKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { common } from '@kit.AbilityKit';
import { AppFlags, Settings } from './Settings';
import { Runtime } from './Runtime';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

export const ASR_GATE_OK: string = 'ok';
export const ASR_GATE_WIFI: string = 'wifi';
export const ASR_GATE_WAIT: string = 'wait';

export class AsrSchedule {
  /** 当前网络是否 WiFi / 以太网（拿不到网络信息时放行，避免误卡转写）。 */
  static onWifi(): boolean {
    try {
      const h: connection.NetHandle = connection.getDefaultNetSync();
      if (h === undefined || h === null || h.netId === 0) {
        return false;
      }
      const cap: connection.NetCapabilities = connection.getNetCapabilitiesSync(h);
      const types: connection.NetBearType[] = cap.bearerTypes;
      for (let i = 0; i < types.length; i++) {
        if (types[i] === connection.NetBearType.BEARER_WIFI ||
          types[i] === connection.NetBearType.BEARER_ETHERNET) {
          return true;
        }
      }
      return false;
    } catch (e) {
      log('asr_wifi_probe_err', `${e}`);
      return true;
    }
  }

  /** 返回 ok / wifi / wait；wait 时调用方应排到 nextFlushAt。 */
  static gate(now: number): string {
    // #247 手动「现在转写 / 重试」一次性跳过定时和 WiFi 门控（用户主动动作不静默排队）。
    if (Runtime.asrForceRunOnce) {
      Runtime.asrForceRunOnce = false;
      return ASR_GATE_OK;
    }
    if (!AppFlags.asrRealtime) {
      if (AppFlags.asrNextFlushAt <= 0) {
        // 旧版本升级上来没有排期：从当前时刻起算下一批。
        AppFlags.asrNextFlushAt = now + AppFlags.asrIntervalMin * 60 * 1000;
      }
      if (AppFlags.asrNextFlushAt > now) {
        return ASR_GATE_WAIT;
      }
    }
    // 本地离线识别不联网：即使旧设置里还留着「只在 WiFi 下转写」，也不能卡住本地转写。
    if (AppFlags.asrSource !== 'local' && AppFlags.asrWifiOnly && !AsrSchedule.onWifi()) {
      return ASR_GATE_WIFI;
    }
    return ASR_GATE_OK;
  }

  /** 一批转写完成（队列空）后，非实时模式排下一批。 */
  static markBatchDone(ctx: common.Context, now: number): void {
    if (AppFlags.asrRealtime) {
      return;
    }
    const next: number = now + AppFlags.asrIntervalMin * 60 * 1000;
    Settings.saveAsrNextFlush(ctx, next);
  }
}
