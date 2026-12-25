/**
 * 一键诊断包（P9）。
 *
 * 把“解释问题需要的那几样”拼成一份文本：版本/机型、运行状态、
 * 上次是否正常退出、最近崩溃、睡眠判定流水尾部。
 * 明确不含录音、转写原文和任何密钥——用户点一下就能发给开发。
 */
import { common } from '@kit.AbilityKit';
import { deviceInfo } from '@kit.BasicServicesKit';
import { fileIo } from '@kit.CoreFileKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { util } from '@kit.ArkTS';
import { BuildInfo } from './BuildInfo';
import { CrashLog, RunMark } from './CrashLog';
import { SleepSession, SleepStore } from './SleepStore';
import { Runtime } from './Runtime';
import { TIER_SENSE_VOICE } from './ModelTier';
import { AppFlags } from './Settings';
import { AsrRouter } from './AsrRouter';
import { Nutstore } from './Nutstore';
import { MemoryStore } from './MemoryStore';
import { Deliver } from './Deliver';
import { buildNightCheck, NightCheckInput } from './NightCheck';
import { dumpChunked } from './HilogDump';
import { ProblemReport } from './ProblemReport';

const TAIL_BYTES: number = 160 * 1024;
const TAIL_LINES: number = 120;

function log(k: string, v: string): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, v);
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function clock(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())} ` +
    `${pad2(d.getHours())}:${pad2(d.getMinutes())}:${pad2(d.getSeconds())}`;
}

function dayKey(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

interface NightTimeLite {
  onsetMs?: number;
  wakeMs?: number;
}

/** 读某起床日的手动起床修正（sleep/night_times.json）；没有/损坏一律返回 0。 */
function readOverrideWake(ctx: common.Context, day: string): number {
  try {
    const p: string = `${ctx.filesDir}/sleep/night_times.json`;
    if (!fileIo.accessSync(p)) {
      return 0;
    }
    const txt: string = fileIo.readTextSync(p);
    if (txt.length === 0) {
      return 0;
    }
    const obj: Record<string, NightTimeLite> = JSON.parse(txt) as Record<string, NightTimeLite>;
    const v: NightTimeLite | undefined = obj[day];
    return v !== undefined && v.wakeMs !== undefined && v.wakeMs > 0 ? v.wakeMs : 0;
  } catch (e) {
    return 0;
  }
}

function readText(path: string): string {
  const st: fileIo.Stat = fileIo.statSync(path);
  const size: number = st.size;
  const start: number = size > TAIL_BYTES ? size - TAIL_BYTES : 0;
  const buf: ArrayBuffer = new ArrayBuffer(size - start);
  const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
  try {
    fileIo.readSync(f.fd, buf, { offset: start, length: size - start });
  } finally {
    fileIo.closeSync(f);
  }
  return new util.TextDecoder().decodeToString(new Uint8Array(buf));
}

/** 只看尾部若干行：auto.log 可能是几百 KB 的毫秒流水。 */
function tail(path: string, lines: number): string {
  try {
    if (!fileIo.accessSync(path)) {
      return '（没有日志文件）';
    }
    const text: string = readText(path);
    const parts: string[] = text.split('\n');
    const from: number = parts.length > lines ? parts.length - lines : 0;
    return parts.slice(from).join('\n');
  } catch (e) {
    return `（读取失败：${e}）`;
  }
}

export class Diagnostics {
  /** 拼诊断包正文。 */
  static build(ctx: common.Context): string {
    const lines: string[] = [];
    const now: number = Date.now();
    lines.push('涛声鸿蒙版 · 诊断包');
    lines.push(`生成时间：${clock(now)}`);
    lines.push(`版本：${BuildInfo.version()}（${BuildInfo.versionCode()}）· 当前构建 ${BuildInfo.latestBuild()}`);
    lines.push(`包名：${BuildInfo.bundle()}`);
    try {
      lines.push(`机型：${deviceInfo.productModel} · ${deviceInfo.osFullName}`);
    } catch (e) {
      lines.push('机型：（读取失败）');
    }
    lines.push('');

    lines.push('== 运行状态 ==');
    lines.push(`档位：${Runtime.tier === TIER_SENSE_VOICE ? '高精度（SenseVoice）' : '轻量中文（paraformer-small）'} · 线程 ${Runtime.numThreads} · arena ${Runtime.arenaOff ? 'off' : 'on'}`);
    lines.push(`自动开录：${AppFlags.autoStart ? '开' : '关'} · 自动整理：${AppFlags.autoDigest ? '开' : '关'} · 定时整理：${AppFlags.autoDigestTimer ? AppFlags.autoDigestMode : '关'}`);
    lines.push(`自动睡眠：${AppFlags.autoSleep ? '开' : '关'} · 自动备份：${AppFlags.autoBackup ? '开' : '关'} · 位置足迹：${AppFlags.locationOn ? '开' : '关'}`);
    lines.push(`夜间采集拓扑：${AppFlags.nightParallel ? '并行（日常转写与夜间检测同流）' : '互斥（夜间接管、收口恢复日常）'}`);
    const asrSrc: string = AsrRouter.current();
    const asrReady: boolean = AsrRouter.ready(ctx, asrSrc);
    lines.push(`语音转写：${AsrRouter.label(asrSrc)} · ${asrReady ? '已配置' : '未配置'} · 坚果云：${Nutstore.base !== '' ? '已配置' : '未配置'}`);
    try {
      const todos: number = MemoryStore.listTodos(ctx, false).length;
      lines.push(`未完成待办：${todos} 条`);
    } catch (e) {
      lines.push('未完成待办：（读取失败）');
    }
    try {
      const sessions: SleepSession[] = SleepStore.list(ctx);
      const done: SleepSession[] = sessions.filter((s: SleepSession) => (s.events !== undefined && s.events.length > 0));
      lines.push(`夜间会话：${sessions.length} 个（有事件 ${done.length} 个）`);
      if (done.length > 0) {
        // SleepStore.list 已按 startMs 倒序，取第 0 条才是最近一夜（原来取末条拿到的是最旧的）。
        const last: SleepSession = done[0];
        const mins: number = Math.round((last.endMs - last.startMs) / 60000);
        lines.push(`最近一夜：${last.id} · ${mins} 分 · ${last.events === undefined ? 0 : last.events.length} 事件 · ${last.state}`);
      }
    } catch (e) {
      lines.push('夜间会话：（读取失败）');
    }
    lines.push('');

    // ---- 夜间采集连续性自检（#150/#151 过夜验证、晨起自查）----
    try {
      const allSessions: SleepSession[] = SleepStore.list(ctx);
      const lastAny: SleepSession | undefined = allSessions.length > 0 ? allSessions[0] : undefined;
      const autoText: string = tail(`${ctx.filesDir}/sleep/auto.log`, 800);
      const hbText: string = tail(`${ctx.filesDir}/heartbeats.jsonl`, 4000);
      let overrideWake: number = 0;
      let overrideDay: string = '';
      if (lastAny !== undefined && lastAny.endMs > 0) {
        overrideDay = dayKey(lastAny.endMs);
        overrideWake = readOverrideWake(ctx, overrideDay);
      }
      const input: NightCheckInput = {
        nowMs: now,
        parallel: AppFlags.nightParallel,
        autoLog: autoText,
        heartbeats: hbText,
        hasSession: lastAny !== undefined,
        sessionId: lastAny !== undefined ? lastAny.id : '',
        sessionStartMs: lastAny !== undefined ? lastAny.startMs : 0,
        sessionEndMs: lastAny !== undefined ? lastAny.endMs : 0,
        sessionState: lastAny !== undefined ? lastAny.state : '',
        sessionAuto: lastAny !== undefined && lastAny.auto === true,
        sessionConfirmed: lastAny !== undefined && lastAny.confirmed === true,
        overrideWakeMs: overrideWake,
        overrideDay: overrideDay,
      };
      lines.push(buildNightCheck(input));
      lines.push('');
    } catch (e) {
      lines.push('== 夜间采集自检 ==');
      lines.push(`（生成失败：${e}）`);
      lines.push('');
    }

    lines.push('== 上次退出 ==');
    const bad: RunMark | null = CrashLog.lastBadExit(ctx);
    if (bad === null) {
      lines.push('正常退出（没有残留的启动标记）');
    } else {
      lines.push(`异常退出：最后一次启动 ${clock(bad.at)}，之后没有正常收尾（可能是系统清理或上滑结束，不一定是崩溃）`);
    }
    lines.push('');

    lines.push('== 最近崩溃（最多 3 条）==');
    lines.push(CrashLog.digest(ctx, 3));
    lines.push('');

    lines.push('== 睡眠判定流水（sleep/auto.log 尾部）==');
    lines.push(tail(`${ctx.filesDir}/sleep/auto.log`, TAIL_LINES));
    lines.push('');

    lines.push('== 隐私说明 ==');
    lines.push('本诊断包只有版本、机型、开关状态、崩溃栈和睡眠判定流水；');
    lines.push('不含任何录音、转写原文、原话片段和 API 密钥。');
    return lines.join('\n');
  }

  /** 生成文件；返回路径，失败返回空串。 */
  static write(ctx: common.Context): string {
    try {
      const dir: string = `${ctx.filesDir}/export`;
      if (!fileIo.accessSync(dir)) {
        fileIo.mkdirSync(dir, true);
      }
      const now: number = Date.now();
      const d: Date = new Date(now);
      const stamp: string = `${d.getFullYear()}${pad2(d.getMonth() + 1)}${pad2(d.getDate())}-` +
        `${pad2(d.getHours())}${pad2(d.getMinutes())}${pad2(d.getSeconds())}`;
      const path: string = `${dir}/taosheng-diag-${stamp}.txt`;
      const body: string = Diagnostics.build(ctx);
      const f: fileIo.File = fileIo.openSync(path,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.WRITE_ONLY | fileIo.OpenMode.TRUNC);
      try {
        fileIo.writeSync(f.fd, body);
      } finally {
        fileIo.closeSync(f);
      }
      log('diagnostics_written', `${path}:${body.length}`);
      // 同步分块回放 hilog：沙箱文件 hdc 无权限直拉，电脑侧可按 diag_chunk_* 拼回正文，
      // 不用让用户在手机上分享文件（仅在用户主动导出诊断包时产生）。
      dumpChunked('diag', body);
      return path;
    } catch (e) {
      log('diagnostics_write_error', `${e}`);
      return '';
    }
  }

  /** 一键导出：统一走原版格式的问题记录（文件名/页眉/段序一致，末尾追加鸿蒙补充）。 */
  static async export(ctx: common.UIAbilityContext): Promise<string> {
    const msg: string = await ProblemReport.export(ctx);
    log('diagnostics_exported', msg);
    return msg;
  }

  /** 复制给人看的一小段环境信息（联系开发时贴在聊天里）。 */
  static summaryLine(ctx: common.Context): string {
    let device: string = '未知机型';
    try {
      device = `${deviceInfo.productModel} · ${deviceInfo.osFullName}`;
    } catch (e) {
      device = '未知机型';
    }
    return `涛声鸿蒙版 ${BuildInfo.version()}（${BuildInfo.versionCode()}）· ${device}`;
  }
}
