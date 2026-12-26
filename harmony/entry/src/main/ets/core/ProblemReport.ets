/**
 * 设置 → 高级诊断的「导出问题记录」。
 *
 * 对外格式对齐原版 LocalProblemReports / RoomCaptureStatsRepository.exportDiagnostics：
 *  - 文件名：涛声问题记录-<版本名>-MMdd-HHmmss-SSS.txt
 *  - 顶部：涛声问题记录 / 版本名 / 是否预览版 / 手机型号 / 生成时间 / 支持编号
 *  - 一级段顺序与原版一致（最近闪退 → 其他运行日志 → 外放判定 → … → 新手上手）
 *  - 「其他运行日志」内部沿用原版的 DayStats(...) / 守护 WatchdogEvent(...) / 心跳缺口 / 电量 等行格式
 *  - 末尾追加「鸿蒙版补充」段，写包名、HAP 版本、保活开关、当前位置权限等鸿蒙独有日志
 *  - 脱敏规则沿用原版 scrubProblemReport：sk- 密钥 / 32 位以上长串统一隐藏
 *
 * 只包含运行状态、计数、错误类别，不写原话、待办内容、人名、地点和密钥。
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
import { AppFlags } from './Settings';
import { Pause } from './Pause';
import { AsrRouter } from './AsrRouter';
import { CaptureStats, DayData, DayStats, WatchdogEvent, dayKeyOf } from './CaptureStats';
import { Storage, StorageUsage, UsageRow } from './Storage';
import { Usage, UsageSummary } from './Usage';
import { EnvSound } from './EnvSound';
import { PushDaily, PushRecord } from './PushDaily';
import { BackupHistory, BackupEntry } from './BackupHistory';
import { Topic, TopicRec } from './Topic';
import { DigestRun } from './DigestRun';
import { Deliver } from './Deliver';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';
const HEARTBEAT_MS: number = 60000;

function log(k: string, v: string): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, v);
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function pad3(n: number): string {
  if (n < 10) {
    return `00${n}`;
  }
  return n < 100 ? `0${n}` : `${n}`;
}

function clock(ms: number): string {
  const d: Date = new Date(ms);
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

function timeText(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())} ` +
    `${pad2(d.getHours())}:${pad2(d.getMinutes())}:${pad2(d.getSeconds())}`;
}

function iso(ms: number): string {
  return new Date(ms).toISOString();
}

function shortErr(s: string, max: number = 180): string {
  const one: string = s.replace(/\s+/g, ' ').trim();
  return one.length > max ? `${one.substring(0, max)}…` : one;
}

/** 原版 scrubProblemReport：只隐藏密钥和超长令牌，其余保留。 */
export function scrubProblemReport(text: string): string {
  return text
    .replace(/sk-[A-Za-z0-9_-]+/g, '[密钥已隐藏]')
    .replace(/[A-Za-z0-9+/_-]{32,}={0,2}/g, '[长串已隐藏]');
}

function readAll(path: string): string {
  try {
    if (!fileIo.accessSync(path)) {
      return '';
    }
    return fileIo.readTextSync(path);
  } catch (e) {
    return '';
  }
}

/** 读文件尾部若干字节并 UTF-8 解码；不把超大日志整个读进来。 */
function readTail(path: string, maxBytes: number): string {
  try {
    if (!fileIo.accessSync(path)) {
      return '';
    }
    const st: fileIo.Stat = fileIo.statSync(path);
    if (st.size <= 0) {
      return '';
    }
    const start: number = st.size > maxBytes ? st.size - maxBytes : 0;
    const len: number = st.size - start;
    const buf: ArrayBuffer = new ArrayBuffer(len);
    const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
    fileIo.readSync(f.fd, buf, { offset: start, length: len });
    fileIo.closeSync(f);
    let text: string = util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
    if (start > 0) {
      const nl: number = text.indexOf('\n');
      if (nl >= 0) {
        text = text.substring(nl + 1);
      }
    }
    return text;
  } catch (e) {
    return '';
  }
}

function tailLines(path: string, maxBytes: number, maxLines: number): string[] {
  const text: string = readTail(path, maxBytes);
  if (text === '') {
    return [];
  }
  const all: string[] = text.split('\n');
  const out: string[] = [];
  for (let i = 0; i < all.length; i++) {
    if (all[i].trim() !== '') {
      out.push(all[i]);
    }
  }
  return out.length > maxLines ? out.slice(out.length - maxLines) : out;
}

interface LastHeartbeat {
  at: number;
  seq: number;
  running: boolean;
  session: string;
  samples: number;
  overrun: number;
  soc: number;
  charging: number;
  mode: string;
  watchdog: number;
  bg: boolean;
  screen: number;
}

function lastHeartbeat(ctx: common.Context): LastHeartbeat | null {
  const lines: string[] = tailLines(`${ctx.filesDir}/heartbeats.jsonl`, 65536, 1);
  if (lines.length === 0) {
    return null;
  }
  try {
    return JSON.parse(lines[0]) as LastHeartbeat;
  } catch (e) {
    return null;
  }
}

interface RecStateLite {
  session?: string;
  startedAt?: number;
  mode?: string;
}

function recordingStateText(ctx: common.Context): string {
  const text: string = readAll(`${ctx.filesDir}/recording_state.json`);
  if (text.trim() === '') {
    return '无状态文件';
  }
  try {
    const r: RecStateLite = JSON.parse(text) as RecStateLite;
    let sess: string = r.session !== undefined ? r.session : '';
    const slash: number = sess.lastIndexOf('/');
    if (slash >= 0) {
      sess = sess.substring(slash + 1);
    }
    return `session=${sess} mode=${r.mode !== undefined ? r.mode : '—'} ` +
      `startedAt=${r.startedAt !== undefined ? r.startedAt : 0}`;
  } catch (e) {
    return '状态文件解析失败';
  }
}

function dayStatsLine(s: DayStats): string {
  const dis: string = s.dischargePerHour === null ? 'null' : s.dischargePerHour.toFixed(1);
  const app: string = s.appPowerPerHour === null ? 'null' : s.appPowerPerHour.toFixed(1);
  return `DayStats(date=${s.date}, segmentCount=${s.segmentCount}, speechMillis=${s.speechMillis}, ` +
    `runningMillis=${s.runningMillis}, killedCount=${s.killedCount}, recoveredCount=${s.recoveredCount}, ` +
    `gapMillis=${s.gapMillis}, dischargePerHour=${dis}, storageBytes=${s.storageBytes}, ` +
    `appPowerPerHour=${app})`;
}

function eventLine(e: WatchdogEvent): string {
  const detail: string = e.detail !== '' ? e.detail : 'null';
  const batt: string = e.batteryPercent >= 0 ? `${e.batteryPercent}` : 'null';
  return `WatchdogEvent(at=${e.at}, type=${e.type}, detail=${detail}, batteryPercent=${batt}, ` +
    `charging=${e.charging})`;
}

function boolText(v: boolean): string {
  return v ? '开' : '关';
}

interface UsageDiagRow {
  at: number;
  provider: string;
  ok: boolean;
  ms: number;
  chars: number;
  events: number;
  items: number;
  failKind: string;
  purpose: string;
  promptTokens: number;
  completionTokens: number;
}

interface ProviderAgg {
  provider: string;
  ok: number;
  fail: number;
  totalMs: number;
  count: number;
}

interface AsrDiagRow {
  at: number;
  day: string;
  ms: number;
  source: string;
  model: string;
}

interface UsageDiagBundle {
  rows: UsageDiagRow[];
  asr: AsrDiagRow[];
  summary: UsageSummary | null;
}

function monthKey(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}`;
}

function collectUsage(ctx: common.Context, now: number): UsageDiagBundle {
  const cutoff: number = now - 7 * 86400000;
  const months: string[] = [];
  const curMonth: string = monthKey(now);
  months.push(curMonth);
  const prevMonth: string = monthKey(now - 7 * 86400000);
  if (prevMonth !== curMonth) {
    months.push(prevMonth);
  }
  const rows: UsageDiagRow[] = [];
  for (let m = 0; m < months.length; m++) {
    const text: string = readAll(`${ctx.filesDir}/usage/${months[m]}.jsonl`);
    if (text === '') {
      continue;
    }
    const lines: string[] = text.split('\n');
    for (let i = 0; i < lines.length; i++) {
      const s: string = lines[i].trim();
      if (s === '') {
        continue;
      }
      try {
        const o: UsageDiagRow = JSON.parse(s) as UsageDiagRow;
        if (o.at >= cutoff && o.at <= now + 60000) {
          rows.push(o);
        }
      } catch (e) {
        // 坏行跳过
      }
    }
  }
  rows.sort((a: UsageDiagRow, b: UsageDiagRow): number => a.at - b.at);

  const asr: AsrDiagRow[] = [];
  const asrText: string = readTail(`${ctx.filesDir}/asr_usage.jsonl`, 2 * 1024 * 1024);
  if (asrText !== '') {
    const lines: string[] = asrText.split('\n');
    for (let i = 0; i < lines.length; i++) {
      const s: string = lines[i].trim();
      if (s === '') {
        continue;
      }
      try {
        const o: AsrDiagRow = JSON.parse(s) as AsrDiagRow;
        if (o.at >= cutoff && o.at <= now + 60000) {
          asr.push(o);
        }
      } catch (e) {
        // 坏行跳过
      }
    }
  }
  asr.sort((a: AsrDiagRow, b: AsrDiagRow): number => a.at - b.at);

  let summary: UsageSummary | null = null;
  try {
    summary = Usage.summary(ctx, now);
  } catch (e) {
    summary = null;
  }
  return { rows: rows, asr: asr, summary: summary };
}

function collectPlayback(ctx: common.Context, maxLines: number): string[] {
  const out: string[] = [];
  const dir: string = `${ctx.filesDir}/playback`;
  if (!fileIo.accessSync(dir)) {
    return out;
  }
  let names: string[] = [];
  try {
    names = fileIo.listFileSync(dir);
  } catch (e) {
    return out;
  }
  names.sort((a: string, b: string): number => b.localeCompare(a));
  for (let i = 0; i < names.length && out.length < maxLines; i++) {
    if (names[i].indexOf('.jsonl') < 0) {
      continue;
    }
    const lines: string[] = tailLines(`${dir}/${names[i]}`, 256 * 1024, maxLines - out.length);
    for (let k = 0; k < lines.length && out.length < maxLines; k++) {
      try {
        const o: Record<string, Object> = JSON.parse(lines[k]) as Record<string, Object>;
        const start: number = Number(o.start);
        const end: number = Number(o.end);
        const kind: string = o.kind !== undefined ? `${o.kind}` : '';
        out.push(`${start}..${end} ${kind}（${clock(start)}–${clock(end)}）`);
      } catch (e) {
        // 跳过坏行
      }
    }
  }
  return out;
}

export class ProblemReport {
  /** 原版文件名：涛声问题记录-<versionName>-<MMdd-HHmmss-SSS>.txt */
  static fileName(now: number = Date.now()): string {
    const d: Date = new Date(now);
    const ver: string = BuildInfo.version();
    const stamp: string = `${pad2(d.getMonth() + 1)}${pad2(d.getDate())}-` +
      `${pad2(d.getHours())}${pad2(d.getMinutes())}${pad2(d.getSeconds())}-${pad3(d.getMilliseconds())}`;
    return `涛声问题记录-${ver}-${stamp}.txt`;
  }

  private static buildOtherLog(ctx: common.Context, days: DayData[], usage: UsageDiagBundle,
    now: number): string {
    const lines: string[] = [];
    lines.push(`涛声运行记录；最近3个自然日（本地时区）；${iso(now)}`);
    lines.push(`鸿蒙版=是 官方策略=无（鸿蒙版） 构建=${BuildInfo.latestBuild()} 包名=${BuildInfo.bundle()}`);
    const asrCur: string = AsrRouter.current();
    let asrReady: boolean = false;
    try {
      asrReady = AsrRouter.ready(ctx, asrCur);
    } catch (e) {
      asrReady = false;
    }
    lines.push(`语音转写=${AsrRouter.label(asrCur)}（${AsrRouter.voiceSummary()}） 已配置=${asrReady ? '是' : '否'}`);
    lines.push(`自动开录=${boolText(AppFlags.autoStart)} 自动整理=${boolText(AppFlags.autoDigest)} ` +
      `自动备份=${boolText(AppFlags.autoBackup)} 自动睡眠=${boolText(AppFlags.autoSleep)} ` +
      `夜间并行=${boolText(AppFlags.nightParallel)} 位置足迹=${boolText(AppFlags.locationOn)}`);
    lines.push('业务失败记录（当前进程最近 200 条，仅位置和类别）');
    lines.push('（鸿蒙版暂无进程级业务失败环形记录）');
    lines.push('ogg 保护：鸿蒙版使用 AAC/WAV 分段，不使用 OggGuard');
    let asrMs: number = 0;
    for (let i = 0; i < usage.asr.length; i++) {
      asrMs += usage.asr[i].ms;
    }
    const asrAvg: number = usage.asr.length > 0 ? Math.round(asrMs / usage.asr.length) : 0;
    lines.push(`转写耗时：近7天 ${usage.asr.length} 次，共 ${asrMs}ms，平均 ${asrAvg}ms（asr_usage.jsonl）`);
    lines.push('夜里（门槛待真机校准）');
    lines.push(`夜间状态：自动睡眠=${boolText(AppFlags.autoSleep)} 夜间并行=${boolText(AppFlags.nightParallel)} ` +
      `整晚=${boolText(AppFlags.nightFullNight)} 同屋=${boolText(AppFlags.nightSharedRoom)} ` +
      `低电量提醒=${boolText(AppFlags.nightLowBattery)}`);
    let nights: SleepSession[] = [];
    try {
      nights = SleepStore.list(ctx);
    } catch (e) {
      nights = [];
    }
    const nightMax: number = Math.min(nights.length, 30);
    for (let i = 0; i < nightMax; i++) {
      const s: SleepSession = nights[i];
      const evN: number = s.events !== undefined ? s.events.length : 0;
      const yesN: number = s.feedback === 'slept' ? 1 : 0;
      const noN: number = s.feedback === 'awake' ? 1 : 0;
      lines.push(`${dayKeyOf(s.startMs)} 进入=${iso(s.startMs)} 确认=${s.confirmed === true ? '是' : '否'} ` +
        `最后记录=${iso(s.endMs)} 状态=${s.state} 档位=${s.source !== undefined ? s.source : '—'} ` +
        `推理=0次/0ms 丢窗=0 电量=—→— 候选=${s.bytes}字节 事件=${evN} 是=${yesN} 不是=${noN}`);
    }
    lines.push('夜里删除与取消（最近 30 行）');
    const autoTail: string[] = tailLines(`${ctx.filesDir}/sleep/auto.log`, 256 * 1024, 30);
    for (let i = 0; i < autoTail.length; i++) {
      lines.push(autoTail[i]);
    }
    lines.push('VoiceInputTrace：鸿蒙版无独立语音输入通道（输入法转写不在本应用）');

    let hb: LastHeartbeat | null = lastHeartbeat(ctx);
    const bad: RunMark | null = CrashLog.lastBadExit(ctx);
    try {
      Pause.load(ctx);
    } catch (e) {
      // 暂停状态读不到按未暂停
    }
    let pausedUntil: number = 0;
    try {
      pausedUntil = Pause.until();
    } catch (e) {
      pausedUntil = 0;
    }
    const lastBeatAt: number = hb !== null ? hb.at : 0;
    lines.push(`enabled=${AppFlags.autoStart} unclean=${bad !== null} lastHeartbeat=${lastBeatAt} pausedUntil=${pausedUntil}`);
    if (AppFlags.autoStart && lastBeatAt > 0 && now - lastBeatAt > HEARTBEAT_MS * 2 && !Pause.active(now)) {
      lines.push(`当前尚未恢复的心跳缺口 ${lastBeatAt}..${now}，${now - lastBeatAt}ms（可能暂停/休眠）`);
    }
    lines.push('最近一次片段保存错误（重试成功后仍保留历史）：无');
    lines.push('待处理暂存文件=0，字节=0（鸿蒙版无 segment-spool；待转写队列由 AsrQueue 管理）');
    lines.push('运行时长来自心跳确认区间；心跳可能因休眠延迟；Killed 缺口是最后心跳至下次启动的上界估计。');
    lines.push('speechMillis 为保留片段时长，包含前滚/尾静音；dischargePerHour 为整机变化；' +
      'appPowerPerHour 为自身模型估算（鸿蒙版暂未采集 CPU/上传流量分项，显示数据不足）。');
    lines.push('自身模型 a=未采集 b=未采集 c=未采集；MB=1000000字节；鸿蒙版电池容量以心跳电量变化估算整机掉电');
    for (let offset = 0; offset < days.length; offset++) {
      const day: DayData = days[offset];
      const st: DayStats = day.stats;
      lines.push('');
      lines.push(dayStatsLine(st));
      for (let i = 0; i < day.events.length; i++) {
        lines.push(`守护 ${eventLine(day.events[i])}`);
      }
      lines.push(`心跳 ${day.heartbeatCount} 条（原文不再导出，只列缺口）`);
      for (let i = 0; i < day.gaps.length; i++) {
        const g = day.gaps[i];
        lines.push(`心跳缺口 ${g.from}..${g.to}，${g.ms}ms（含暂停/休眠，不能单凭此判定被杀）`);
      }
      if (offset === 0) {
        lines.push('自身耗电原始计数 （鸿蒙版未采集 CPU/上传流量分项，暂无）');
      }
      for (let i = 0; i < day.batteryRows.length; i++) {
        const b = day.batteryRows[i];
        lines.push(`电量 at=${b.at}（${timeText(b.at)}） soc=${b.soc}% charging=${b.charging === 1 ? 'true' : 'false'}`);
      }
    }
    return lines.join('\n');
  }

  private static buildDigestSection(ctx: common.Context, usage: UsageDiagBundle, now: number): string {
    const lines: string[] = [];
    let lastRunAt: number = 0;
    let lastError: string = '';
    let lastDay: string = '';
    let lastDurationMs: number = 0;
    let lastRows: number = 0;
    try {
      DigestRun.load(ctx);
      lastRunAt = DigestRun.lastRunAt;
      lastError = DigestRun.lastError;
      lastDay = DigestRun.lastDay;
      lastDurationMs = DigestRun.lastDurationMs;
      lastRows = DigestRun.lastRows;
    } catch (e) {
      lines.push('最近整理：读取失败');
    }
    lines.push(`上次整理时间=${lastRunAt > 0 ? iso(lastRunAt) : '暂无'}`);
    lines.push(`最近错误类型=${lastError !== '' ? 'Local' : '暂无'} 固定文案=${lastError !== '' ? shortErr(lastError, 120) : '暂无'} ` +
      `时间=${lastError !== '' && lastRunAt > 0 ? iso(lastRunAt) : '暂无'}`);
    lines.push('在途批次=false 在途句数=0');
    lines.push(`待整理句数=暂无（上次整理 日期=${lastDay !== '' ? lastDay : '暂无'} 耗时=${lastDurationMs}ms 行数=${lastRows}）`);
    lines.push('格式失败计数（fail-*）=0 本地保存失败计数（local-*）=0');
    lines.push('最近放弃批次：句数=暂无 时间=暂无');
    lines.push('当前模型配置：');
    let modelText: string = '服务商=暂无 模型=暂无 服务地址=暂无';
    if (usage.summary !== null && usage.summary.providers.length > 0) {
      const p = usage.summary.providers[0];
      modelText = `服务商=${p.name} 模型=暂无 服务地址=暂无`;
    }
    lines.push(modelText);
    lines.push('问问程序先查=false 标记原因=暂无 时间=暂无');
    lines.push('上次实际问答失败=暂无 时间=暂无');
    lines.push('备用切换=false');
    lines.push('备用列表（已保存的其他配置）：暂无');

    // 最近 3 天按用途汇总（格式对齐原版：calls/prompt/completion/cached/缓存命中率）
    const todayD: Date = new Date(now);
    const startMs: number = new Date(todayD.getFullYear(), todayD.getMonth(), todayD.getDate() - 2).getTime();
    lines.push(`最近 3 天用量（${dayKeyOf(startMs)} 至 ${dayKeyOf(now)}，按用途汇总）：`);
    const purposes: string[] = [];
    const calls: number[] = [];
    const prompts: number[] = [];
    const completions: number[] = [];
    for (let i = 0; i < usage.rows.length; i++) {
      const r: UsageDiagRow = usage.rows[i];
      if (r.at < startMs || r.at > now + 60000) {
        continue;
      }
      const key: string = r.purpose !== undefined && r.purpose !== '' ? r.purpose : 'Other';
      let idx: number = -1;
      for (let k = 0; k < purposes.length; k++) {
        if (purposes[k] === key) {
          idx = k;
          break;
        }
      }
      if (idx < 0) {
        idx = purposes.length;
        purposes.push(key);
        calls.push(0);
        prompts.push(0);
        completions.push(0);
      }
      calls[idx] += 1;
      prompts[idx] += r.promptTokens !== undefined ? r.promptTokens : 0;
      completions[idx] += r.completionTokens !== undefined ? r.completionTokens : 0;
    }
    if (purposes.length === 0) {
      lines.push('暂无');
    } else {
      for (let i = 0; i < purposes.length; i++) {
        lines.push(`${purposes[i]} calls=${calls[i]} prompt=${prompts[i]} completion=${completions[i]} cached=0 缓存命中率=0%`);
      }
    }
    lines.push('最近大模型响应摘要（最多 20 条；未到解析阶段或不适用的字段为暂无）：');
    if (usage.rows.length === 0) {
      lines.push('暂无');
    } else {
      const from: number = Math.max(0, usage.rows.length - 20);
      for (let i = from; i < usage.rows.length; i++) {
        const r: UsageDiagRow = usage.rows[i];
        lines.push(`at=${iso(r.at)} purpose=${r.purpose !== undefined ? r.purpose : '暂无'} ` +
          `provider=${r.provider} model=暂无 endpoint=暂无 elapsedMs=${r.ms} http=暂无 finish_reason=暂无 truncated=暂无 ` +
          `promptTokens=${r.promptTokens !== undefined ? r.promptTokens : 0} cachedTokens=0 cacheHitPercent=0 ` +
          `chars=${r.chars} json=暂无 topic=暂无 phase=暂无 block=暂无 blocks=暂无 events=${r.events} items=${r.items} ` +
          `empty=${r.items === 0 ? 'true' : 'false'} filtered=暂无 error=${r.ok ? '暂无' : (r.failKind !== undefined && r.failKind !== '' ? r.failKind : 'Local')}`);
      }
    }
    lines.push('备用切换记录：暂无');
    lines.push(`冷却状态（当前进程）：${usage.summary !== null ? '活跃 models=' + usage.summary.providers.length : '暂无'}`);
    if (usage.summary !== null) {
      const sum: UsageSummary = usage.summary;
      lines.push(`鸿蒙版月度汇总 月=${sum.month} 总=${sum.total} 成功=${sum.ok} 失败=${sum.fail} ` +
        `平均=${Math.round(sum.avgMs)}ms 事件=${sum.events} 条目=${sum.items}`);
    }
    return lines.join('\n');
  }

  private static buildDigestHealth(usage: UsageDiagBundle): string {
    const aggs: ProviderAgg[] = [];
    for (let i = 0; i < usage.rows.length; i++) {
      const r: UsageDiagRow = usage.rows[i];
      let found: ProviderAgg | null = null;
      for (let k = 0; k < aggs.length; k++) {
        if (aggs[k].provider === r.provider) {
          found = aggs[k];
          break;
        }
      }
      if (found === null) {
        found = { provider: r.provider, ok: 0, fail: 0, totalMs: 0, count: 0 };
        aggs.push(found);
      }
      if (r.ok === true) {
        found.ok += 1;
      } else {
        found.fail += 1;
      }
      found.totalMs += r.ms;
      found.count += 1;
    }
    if (aggs.length === 0) {
      return '最近7天没有整理调用记录';
    }
    const lines: string[] = [];
    for (let i = 0; i < aggs.length; i++) {
      const a: ProviderAgg = aggs[i];
      lines.push(`${a.provider} 成功=${a.ok} 失败=${a.fail} 平均=${a.count > 0 ? Math.round(a.totalMs / a.count) : 0}ms`);
    }
    return lines.join('\n');
  }

  private static buildTopics(ctx: common.Context, now: number): string {
    let list: TopicRec[] = [];
    try {
      list = Topic.load(ctx);
    } catch (e) {
      return '专题读取失败';
    }
    const lines: string[] = [];
    const cutoff: number = now - 3 * 86400000;
    const sorted: TopicRec[] = list.slice();
    sorted.sort((a: TopicRec, b: TopicRec): number => b.createdAt - a.createdAt);
    for (let i = 0; i < sorted.length && lines.length < 10; i++) {
      const t: TopicRec = sorted[i];
      const from: number = Topic.spanFrom(t);
      if (from < cutoff && t.createdAt < cutoff) {
        continue;
      }
      const to: number = Topic.spanTo(t);
      lines.push(`专题 id=${t.id} 格式=3 阶段=${t.status !== '' ? t.status : '暂无'} 块=0/0 失败=0 ` +
        `等转写=0 等认人=0 等网络=0 跳过等待=0 完成=${t.status === 'done' ? 'true' : 'false'} ` +
        `最近进展=${timeText(to)} 结束=${t.status === 'done' ? timeText(to) : '暂无'} 卡住=暂无 ` +
        `错误=${t.error !== '' ? shortErr(t.error, 80) : '暂无'} 鸿蒙版类型=${t.kind} 开始=${iso(from)} ` +
        `时长=${Math.max(0, to - from)}ms 标记=${t.marks !== undefined ? t.marks.length : 0} ` +
        `来源=${t.provider !== '' ? t.provider : '暂无'}`);
    }
    return lines.length > 0 ? lines.join('\n') : '最近3天没有专题记录';
  }

  private static buildPush(ctx: common.Context): string {
    let hist: PushRecord[] = [];
    try {
      hist = PushDaily.history(ctx);
    } catch (e) {
      return '推送日志读取失败';
    }
    const lines: string[] = [];
    lines.push('推送通道（仅配置类型，不含地址或凭据）');
    lines.push('鸿蒙版通道=坚果云/邮件（只看结果，不导出地址或凭据）');
    lines.push(`最近 ${Math.min(hist.length, 30)} 次推送日志`);
    const n: number = Math.min(hist.length, 30);
    for (let i = 0; i < n; i++) {
      const r: PushRecord = hist[i];
      const targets: string = r.targets !== undefined ? r.targets : '';
      const rows: number = r.rows !== undefined ? r.rows : 0;
      const safeErr: string = r.ok ? '无' : '推送失败（详细原因请在本机推送日志查看）';
      lines.push(`at=${iso(r.at)} day=${r.day} ok=${r.ok} targets=${targets} ` +
        `dailyCode=${r.dailyCode} transcriptCode=${r.transcriptCode} rows=${rows} err=${safeErr}`);
    }
    return lines.join('\n');
  }

  private static buildBackup(ctx: common.Context): string {
    const lines: string[] = [];
    let entries: BackupEntry[] = [];
    try {
      entries = BackupHistory.listLocal(ctx);
    } catch (e) {
      entries = [];
    }
    entries.sort((a: BackupEntry, b: BackupEntry): number => b.at - a.at);
    lines.push(`lastBackupAt=${AppFlags.lastBackupAt > 0 ? AppFlags.lastBackupAt : 0} ` +
      `（${AppFlags.lastBackupAt > 0 ? timeText(AppFlags.lastBackupAt) : '还没成功备份过'}）`);
    lines.push(`本地备份记录=${entries.length}（最近 50 条）`);
    const n: number = Math.min(entries.length, 50);
    for (let i = 0; i < n; i++) {
      const e: BackupEntry = entries[i];
      lines.push(`${timeText(e.at)} 类型=${e.name.indexOf('resound-inc-') >= 0 ? '增量' : '全量'} ` +
        `字节=${e.bytes} local=${e.local} 耗时=—（鸿蒙版备份日志未单独落盘）`);
    }
    return lines.join('\n');
  }

  private static buildUpdateDiag(): string {
    const lines: string[] = [];
    lines.push('鸿蒙版不内置下载安装器；检查更新只打开跳转链接：');
    lines.push('https://github.com/0xCoach/TaoSheng/releases');
    lines.push(`当前 ${BuildInfo.label()} · 最新构建条目=${BuildInfo.latestBuild()}`);
    lines.push('最近检查记录：本地不记录检查历史');
    return lines.join('\n');
  }

  private static buildStorageDiag(usage: StorageUsage): string {
    const lines: string[] = [];
    const rows: UsageRow[] = usage.rows.slice();
    rows.sort((a: UsageRow, b: UsageRow): number => {
      if (a.bytes !== b.bytes) {
        return b.bytes - a.bytes;
      }
      return a.label < b.label ? -1 : (a.label > b.label ? 1 : 0);
    });
    for (let i = 0; i < rows.length; i++) {
      const r: UsageRow = rows[i];
      lines.push(`${r.label}  ${r.bytes} 字节`);
    }
    lines.push(`合计  ${usage.total} 字节`);
    lines.push(`鸿蒙版扫描 耗时=${usage.ms}ms 线程=${usage.where}`);
    return lines.join('\n');
  }

  static async build(ctx: common.Context, now: number = Date.now()): Promise<string> {
    const days: DayData[] = [];
    for (let i = 0; i < 3; i++) {
      days.push(await CaptureStats.load(ctx, i, now));
    }
    const usage: UsageDiagBundle = collectUsage(ctx, now);
    let storage: StorageUsage = { rows: [], total: 0, at: now, ms: 0, where: 'none' };
    try {
      storage = await Storage.scanAsync(ctx);
    } catch (e) {
      storage = { rows: [], total: 0, at: now, ms: 0, where: 'error' };
    }
    let hb: LastHeartbeat | null = lastHeartbeat(ctx);
    let badExit: RunMark | null = null;
    try {
      badExit = CrashLog.lastBadExit(ctx);
    } catch (e) {
      badExit = null;
    }
    let crashText: string = '';
    try {
      crashText = CrashLog.digest(ctx, 10);
    } catch (e) {
      crashText = '（崩溃记录读取失败）';
    }
    let envText: string = '';
    try {
      EnvSound.init(ctx);
      const rows = EnvSound.loadRows(ctx);
      envText = `环境音识别=${EnvSound.summary(ctx)} 模型=${EnvSound.model()} 记录行=${rows.length}`;
    } catch (e) {
      envText = '环境音识别：读取失败';
    }

    const lines: string[] = [];
    // ── 页眉：与原版 LocalProblemReports 完全同序 ──
    lines.push('涛声问题记录');
    lines.push(`版本名=${BuildInfo.version()} versionCode=${BuildInfo.versionCode()}`);
    lines.push('是否预览版=false 预览通道=stable');
    lines.push(`手机型号=${deviceInfo.productModel} 安卓版本=—（鸿蒙版） API=— 鸿蒙版本=${deviceInfo.osFullName}`);
    lines.push(`生成时间=${iso(now)}`);
    lines.push('未开通官方服务');

    lines.push('');
    lines.push('最近闪退（最多 10 条）');
    lines.push(crashText !== '' ? crashText : '（没有崩溃记录）');

    lines.push('');
    lines.push('其他运行日志');
    lines.push(ProblemReport.buildOtherLog(ctx, days, usage, now));

    lines.push('');
    lines.push('外放判定（最近 60 次状态变化，时间戳为毫秒）');
    const playback: string[] = collectPlayback(ctx, 60);
    if (playback.length === 0) {
      lines.push('（最近没有外放判定跨度）');
    } else {
      for (let i = 0; i < playback.length; i++) {
        lines.push(playback[i]);
      }
    }

    lines.push('');
    lines.push('自动转写/整理记录（最近7天，最多2000行）');
    const pipeLines: string[] = [];
    for (let i = 0; i < usage.rows.length; i++) {
      const r: UsageDiagRow = usage.rows[i];
      pipeLines.push(`用量 at=${iso(r.at)} provider=${r.provider} ok=${r.ok} ms=${r.ms} chars=${r.chars} ` +
        `events=${r.events} items=${r.items} failKind=${r.failKind !== undefined ? r.failKind : ''} ` +
        `purpose=${r.purpose !== undefined ? r.purpose : ''} ` +
        `tokens=${(r.promptTokens !== undefined ? r.promptTokens : 0) + (r.completionTokens !== undefined ? r.completionTokens : 0)}`);
    }
    for (let i = 0; i < usage.asr.length; i++) {
      const a: AsrDiagRow = usage.asr[i];
      pipeLines.push(`转写 at=${iso(a.at)} day=${a.day} ms=${a.ms} source=${a.source} model=${a.model}`);
    }
    let digestStateText: string = '';
    try {
      DigestRun.load(ctx);
      digestStateText = `整理状态 时间=${DigestRun.lastRunAt > 0 ? iso(DigestRun.lastRunAt) : '—'} ` +
        `日期=${DigestRun.lastDay} 耗时=${DigestRun.lastDurationMs}ms 行数=${DigestRun.lastRows} ` +
        `错误=${DigestRun.lastError !== '' ? shortErr(DigestRun.lastError, 120) : '无'}`;
    } catch (e) {
      digestStateText = '整理状态：读取失败';
    }
    const pipeFinal: string[] = pipeLines.length > 1998 ? pipeLines.slice(pipeLines.length - 1998) : pipeLines;
    if (pipeLines.length > 1998) {
      lines.push(`（已截断，仅保留最近 1998 行；原 ${pipeLines.length} 行）`);
    }
    for (let i = 0; i < pipeFinal.length; i++) {
      lines.push(pipeFinal[i]);
    }
    lines.push(digestStateText);

    lines.push('');
    lines.push('各线程 CPU 时间（最近 1008 次；DefaultDispatcher/IO 合并）');
    lines.push('（鸿蒙版暂未采集线程 CPU 时间）');

    lines.push('');
    lines.push('数据库查询来源（最近 6 个 10 分钟）');
    lines.push('（鸿蒙版使用文件存储，无 Room 数据库查询统计）');

    lines.push('');
    lines.push('整理与大模型诊断');
    lines.push(ProblemReport.buildDigestSection(ctx, usage, now));

    lines.push('');
    lines.push('整理体检（最近 7 天，按模型，仅计数）');
    lines.push(ProblemReport.buildDigestHealth(usage));

    lines.push('');
    lines.push('专题进度（最近 3 天，最多 10 个；不含原话和纪要内容）');
    lines.push(ProblemReport.buildTopics(ctx, now));

    lines.push('');
    lines.push('环境音识别');
    lines.push(envText);

    lines.push('');
    lines.push('推送诊断');
    lines.push(ProblemReport.buildPush(ctx));

    lines.push('');
    lines.push('文件夹导入失败（最近 30 条，不含文件名）');
    lines.push('（鸿蒙版没有文件夹导入功能）');

    lines.push('');
    lines.push('更新诊断（下载安装最近 80 行 + 检查最近 6 次）');
    lines.push(ProblemReport.buildUpdateDiag());

    lines.push('');
    lines.push('备份诊断（最近 50 行，含成功耗时）');
    lines.push(ProblemReport.buildBackup(ctx));

    lines.push('');
    lines.push('本机占用');
    lines.push(ProblemReport.buildStorageDiag(storage));

    lines.push('');
    lines.push('新手上手（仅本地计数与耗时）');
    lines.push('firstTranscriptAt=未记录');
    lines.push('wizardFinishedAt=未记录');
    lines.push('first_transcript_after_wizard_ms=未记录');
    lines.push(`鸿蒙版引导 onboarded=${AppFlags.onboarded} onboardStep=${AppFlags.onboardStep}`);

    // ── 鸿蒙版追加段 ──
    lines.push('');
    lines.push('鸿蒙版补充（版本/归档/保活/权限/位置）');
    lines.push(`包名=${BuildInfo.bundle()} 版本=${BuildInfo.version()}（${BuildInfo.versionCode()}） 构建=${BuildInfo.latestBuild()}`);
    lines.push(`型号=${deviceInfo.productModel} 系统=${deviceInfo.osFullName}`);
    lines.push(`档位=${Runtime.tier} 线程=${Runtime.numThreads} arena=${Runtime.arenaOff ? '关' : '开'}`);
    lines.push(`自动开录=${boolText(AppFlags.autoStart)} 自动整理=${boolText(AppFlags.autoDigest)} ` +
      `收起自动整理=${boolText(AppFlags.autoDigestTimer)} 自动备份=${boolText(AppFlags.autoBackup)} ` +
      `夜间并行=${boolText(AppFlags.nightParallel)} 位置足迹=${boolText(AppFlags.locationOn)} ` +
      `地名查询=${boolText(AppFlags.locationLookup)}`);
    lines.push(`系统状态：unclean=${badExit !== null} lastBadExit=${badExit !== null ? iso(badExit.at) : '无'}`);
    lines.push(`当前录音状态：${recordingStateText(ctx)}`);
    if (hb !== null) {
      let sess: string = hb.session;
      const slash: number = sess.lastIndexOf('/');
      if (slash >= 0) {
        sess = sess.substring(slash + 1);
      }
      lines.push(`最近心跳：at=${hb.at}（${timeText(hb.at)}） seq=${hb.seq} running=${hb.running} ` +
        `mode=${hb.mode} session=${sess} samples=${hb.samples} overrun=${hb.overrun} ` +
        `watchdog=${hb.watchdog} bg=${hb.bg} screen=${hb.screen} soc=${hb.soc}% charging=${hb.charging}`);
    } else {
      lines.push('最近心跳：无');
    }
    lines.push(`后台保活：长任务由 Record 页面申请；最近心跳 bg=${hb !== null ? hb.bg : '—'} ` +
      `screen=${hb !== null ? hb.screen : '—'}`);
    lines.push(`位置与权限：位置足迹=${boolText(AppFlags.locationOn)} 地名查询=${boolText(AppFlags.locationLookup)} ` +
      `（系统精确/后台位置授权状态请以系统设置页为准）`);
    lines.push(`鸿蒙日志：hilog tag=TAOSHENG 关键事件经 HilogDump 分块输出；本文件不含原话与待办正文`);

    return scrubProblemReport(lines.join('\n'));
  }

  static async export(ctx: common.UIAbilityContext): Promise<string> {
    try {
      const now: number = Date.now();
      const text: string = await ProblemReport.build(ctx, now);
      const dir: string = `${ctx.cacheDir}/problem-reports`;
      if (!fileIo.accessSync(dir)) {
        fileIo.mkdirSync(dir, true);
      }
      const name: string = ProblemReport.fileName(now);
      const path: string = `${dir}/${name}`;
      const f: fileIo.File = fileIo.openSync(path,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, text);
      fileIo.closeSync(f);
      log('problem_report_written', `${name}:${text.length}`);
      const res: string = await Deliver.shareFile(ctx, path, {
        title: '涛声问题记录',
        utd: 'general.plain-text',
        mimes: ['text/plain', 'text/*'],
        saveName: name,
        verb: '已导出',
      });
      try {
        CrashLog.markSeen(ctx);
      } catch (e) {
        // 标记已读失败不影响导出
      }
      return res;
    } catch (e) {
      log('problem_report_export_error', `${e}`);
      return '问题记录生成失败，请稍后再试';
    }
  }
}