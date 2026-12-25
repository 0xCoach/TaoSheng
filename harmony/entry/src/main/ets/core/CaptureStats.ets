/**
 * 高级诊断 · 每日统计（对齐原版 CaptureStats：今天/昨天/前天的六格统计 + 守护记录）。
 *
 * 鸿蒙版没有 Android Room 的 CaptureDao，数据从本机既有落盘事实推导：
 *  - transcripts/<day>.jsonl：人声片段数、人声时长（含前滚/尾静音，同日整理口径）
 *  - heartbeats.jsonl：服务在跑（每个 running 心跳确认前 60 秒）、心跳缺口、整机耗电
 *  - sleep/auto.log：开始/停止/暂停/继续/切换等守护事件，以及识别「正常停录」
 *  - segments/<day>/：当日音频文件占用
 *  - 自身耗电的 CPU/上传流量分项鸿蒙版暂未采集，appPowerPerHour 返回 null（界面显示“数据不足”）
 *
 * 性能：日常切今天/昨天/前天在 TaskPool 里完成读盘和遍历，主线程不扫目录、不读大文件；
 * 同一自然日的结果在进程内缓存（今天 15 秒，过两天 5 分钟），来回切不重复算。
 */
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { taskpool } from '@kit.ArkTS';
import { util } from '@kit.ArkTS';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

export interface DayStats {
  date: string;
  segmentCount: number;
  speechMillis: number;
  runningMillis: number;
  killedCount: number;
  recoveredCount: number;
  gapMillis: number;
  /** 整机不充电平均掉电（百分比/小时）；有效区间不足 30 分钟为 null。 */
  dischargePerHour: number | null;
  storageBytes: number;
  /** 自身耗电估算（%/时）；鸿蒙版暂未接入，恒为 null。 */
  appPowerPerHour: number | null;
}

export interface WatchdogEvent {
  at: number;
  /** 对齐原版 WatchdogEventType 名称：ServiceStarted/Stopped/Killed/Recovered/Paused/Resumed/InputSwitched。 */
  type: string;
  detail: string;
  /** -1 表示没有就近心跳电量（原版该字段可为空）。 */
  batteryPercent: number;
  charging: boolean;
}

export interface HeartbeatGap {
  from: number;
  to: number;
  ms: number;
}

export interface BatteryRow {
  at: number;
  soc: number;
  charging: number;
}

export interface DayData {
  stats: DayStats;
  events: WatchdogEvent[];
  heartbeatCount: number;
  gaps: HeartbeatGap[];
  batteryRows: BatteryRow[];
  /** 当天最后一条 running 心跳时间；没有则 0。 */
  lastHeartbeatAt: number;
}

interface HeartbeatRow {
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

interface AutoRow {
  at: number;
  key: string;
  val: string;
}

interface TranscriptRowLite {
  durMs?: number;
  startMs?: number;
}

interface RawDay {
  stats: DayStats;
  events: WatchdogEvent[];
  heartbeatCount: number;
  gaps: HeartbeatGap[];
  batteryRows: BatteryRow[];
  lastHeartbeatAt: number;
}

interface CacheEntry {
  at: number;
  data: DayData;
}

/**
 * TaskPool 里的一次性读盘：不调用外部非并发函数，只依赖 fileIo/util。
 * 返回 JSON 字符串，主线程 JSON.parse 成 DayData。
 */
@Concurrent
function scanCaptureDayJob(filesDir: string, dayStart: number, dayEnd: number, dayKey: string): string {
  const heartbeatMs: number = 60000;
  const gapReportMs: number = 120000;
  const gapKillMs: number = 180000;
  let speechMillis: number = 0;
  let segmentCount: number = 0;
  const decoder: util.TextDecoder = util.TextDecoder.create('utf-8');

  // 1) 转写片段：与原版 DayStats.speechMillis / segmentCount 同口径
  const transPath: string = `${filesDir}/transcripts/${dayKey}.jsonl`;
  if (fileIo.accessSync(transPath)) {
    try {
      const text: string = fileIo.readTextSync(transPath);
      const lines: string[] = text.split('\n');
      for (let i = 0; i < lines.length; i++) {
        const line: string = lines[i].trim();
        if (line === '') {
          continue;
        }
        try {
          const row: TranscriptRowLite = JSON.parse(line) as TranscriptRowLite;
          const dur: number = Number(row.durMs);
          if (dur > 0) {
            speechMillis += dur;
            segmentCount += 1;
          } else if (row.durMs !== undefined) {
            segmentCount += 1;
          }
        } catch (e) {
          // 单行坏了不影响其它片段
        }
      }
    } catch (e) {
      // 文件暂时读不到按 0 处理
    }
  }

  // 2) 心跳：只读尾部（最近数天足够；避免跑久后整文件入内存）
  const hbRows: HeartbeatRow[] = [];
  const hbPath: string = `${filesDir}/heartbeats.jsonl`;
  if (fileIo.accessSync(hbPath)) {
    try {
      const st: fileIo.Stat = fileIo.statSync(hbPath);
      const maxBytes: number = 4 * 1024 * 1024;
      let start: number = 0;
      if (st.size > maxBytes) {
        start = st.size - maxBytes;
      }
      const len: number = st.size - start;
      let text: string = '';
      if (len > 0) {
        const buf: ArrayBuffer = new ArrayBuffer(len);
        const f: fileIo.File = fileIo.openSync(hbPath, fileIo.OpenMode.READ_ONLY);
        fileIo.readSync(f.fd, buf, { offset: start, length: len });
        fileIo.closeSync(f);
        text = decoder.decodeToString(new Uint8Array(buf));
        if (start > 0) {
          const nl: number = text.indexOf('\n');
          if (nl >= 0) {
            text = text.substring(nl + 1);
          }
        }
      }
      const lines: string[] = text.split('\n');
      for (let i = 0; i < lines.length; i++) {
        const line: string = lines[i].trim();
        if (line === '') {
          continue;
        }
        try {
          const r: HeartbeatRow = JSON.parse(line) as HeartbeatRow;
          if (r !== undefined && r !== null && r.at > 0) {
            hbRows.push(r);
          }
        } catch (e) {
          // 忽略半截行
        }
      }
    } catch (e) {
      // 心跳读不到时统计仍要能打开
    }
  }
  hbRows.sort((a: HeartbeatRow, b: HeartbeatRow): number => a.at - b.at);

  // 3) 自动睡眠日志尾部：正常停录/切换/暂停标记，用于区分「正常停」与「被关掉」
  const autoRows: AutoRow[] = [];
  const autoPath: string = `${filesDir}/sleep/auto.log`;
  if (fileIo.accessSync(autoPath)) {
    try {
      const st: fileIo.Stat = fileIo.statSync(autoPath);
      const maxBytes: number = 2 * 1024 * 1024;
      let start: number = 0;
      if (st.size > maxBytes) {
        start = st.size - maxBytes;
      }
      const len: number = st.size - start;
      let text: string = '';
      if (len > 0) {
        const buf: ArrayBuffer = new ArrayBuffer(len);
        const f: fileIo.File = fileIo.openSync(autoPath, fileIo.OpenMode.READ_ONLY);
        fileIo.readSync(f.fd, buf, { offset: start, length: len });
        fileIo.closeSync(f);
        text = decoder.decodeToString(new Uint8Array(buf));
        if (start > 0) {
          const nl: number = text.indexOf('\n');
          if (nl >= 0) {
            text = text.substring(nl + 1);
          }
        }
      }
      const lines: string[] = text.split('\n');
      for (let i = 0; i < lines.length; i++) {
        const line: string = lines[i].trim();
        const sp: number = line.indexOf(' ');
        if (sp <= 0) {
          continue;
        }
        const iso: string = line.substring(0, sp);
        const rest: string = line.substring(sp + 1);
        const eq: number = rest.indexOf('=');
        if (eq <= 0) {
          continue;
        }
        const atMs: number = Date.parse(iso);
        if (isNaN(atMs)) {
          continue;
        }
        autoRows.push({
          at: atMs,
          key: rest.substring(0, eq),
          val: rest.substring(eq + 1),
        });
      }
    } catch (e) {
      // 日志读不到不影响主统计
    }
  }
  autoRows.sort((a: AutoRow, b: AutoRow): number => a.at - b.at);

  // 4) 当日音频文件占用（只递归这一天，不扫全盘）
  let storageBytes: number = 0;
  const segRoot: string = `${filesDir}/segments/${dayKey}`;
  if (fileIo.accessSync(segRoot)) {
    const stack: string[] = [segRoot];
    while (stack.length > 0) {
      const dir: string = stack.pop() as string;
      let names: string[] = [];
      try {
        names = fileIo.listFileSync(dir);
      } catch (e) {
        names = [];
      }
      for (let i = 0; i < names.length; i++) {
        const p: string = `${dir}/${names[i]}`;
        try {
          const st: fileIo.Stat = fileIo.statSync(p);
          if (st.isDirectory()) {
            stack.push(p);
          } else {
            storageBytes += st.size;
          }
        } catch (e) {
          // 并发清理导致文件消失时忽略
        }
      }
    }
  }

  // 5) 心跳推导：运行时长 / 缺口 / 整机耗电 / 小时电量快照
  let runningMillis: number = 0;
  let killedCount: number = 0;
  let recoveredCount: number = 0;
  let gapMillis: number = 0;
  let heartbeatCount: number = 0;
  let lastHeartbeatAt: number = 0;
  const gaps: HeartbeatGap[] = [];
  const batteryRows: BatteryRow[] = [];
  let lastBattHour: number = -1;
  for (let i = 0; i < hbRows.length; i++) {
    const r: HeartbeatRow = hbRows[i];
    if (r.running === true) {
      const a: number = Math.max(r.at - heartbeatMs, dayStart);
      const b: number = Math.min(r.at, dayEnd);
      if (b > a) {
        runningMillis += b - a;
      }
    }
    if (r.at >= dayStart && r.at < dayEnd) {
      heartbeatCount += 1;
      if (r.at > lastHeartbeatAt && r.running === true) {
        lastHeartbeatAt = r.at;
      }
      const d: Date = new Date(r.at);
      const hourBucket: number = d.getDate() * 24 + d.getHours();
      if (hourBucket !== lastBattHour && r.soc > 0) {
        lastBattHour = hourBucket;
        batteryRows.push({ at: r.at, soc: r.soc, charging: r.charging });
      }
    }
  }
  let battMs: number = 0;
  let battDrop: number = 0;
  for (let i = 1; i < hbRows.length; i++) {
    const a: HeartbeatRow = hbRows[i - 1];
    const b: HeartbeatRow = hbRows[i];
    // 只统计完全落在当天的心跳对，避免把今天的心跳缺口/掉电写到昨天、前天的 DayStats。
    if (a.at < dayStart || b.at >= dayEnd) {
      continue;
    }
    const delta: number = b.at - a.at;
    if (delta <= 0) {
      continue;
    }
    if (delta > gapReportMs) {
      gaps.push({ from: a.at, to: b.at, ms: delta });
    }
    // 不充电、同一会话、连续心跳才纳入整机掉电样本
    if (a.session === b.session && a.charging === 0 && b.charging === 0 &&
      a.soc > 0 && b.soc > 0 && delta <= 120000) {
      const drop: number = a.soc - b.soc;
      if (drop > 0) {
        battMs += delta;
        battDrop += drop;
      }
    }
  }
  let dischargePerHour: number | null = null;
  if (battMs >= 30 * 60000 && battDrop > 0) {
    dischargePerHour = Math.round((battDrop * 3600000 / battMs) * 10) / 10;
  }

  // 6) 守护事件：正常生命周期 + 未被正常停录解释的心跳缺口（近似原版 Killed/Recovered）
  const events: WatchdogEvent[] = [];
  const cleanKeys: string[] = ['stop', 'quiet_hold', 'keeper_stop', 'sleep_start', 'switch_ok'];
  const isCleanBetween = (from: number, to: number): boolean => {
    for (let i = 0; i < autoRows.length; i++) {
      const ar: AutoRow = autoRows[i];
      if (ar.at < from - 5000 || ar.at > to + 15000) {
        continue;
      }
      for (let k = 0; k < cleanKeys.length; k++) {
        if (ar.key === cleanKeys[k]) {
          return true;
        }
      }
    }
    return false;
  };
  for (let i = 0; i < autoRows.length; i++) {
    const ar: AutoRow = autoRows[i];
    if (ar.at < dayStart || ar.at >= dayEnd) {
      continue;
    }
    if (ar.key === 'record_start') {
      events.push({ at: ar.at, type: 'ServiceStarted', detail: '', batteryPercent: -1, charging: false });
    } else if (ar.key === 'stop') {
      let reason: string = '';
      const m: RegExpMatchArray | null = ar.val.match(/reason=([^:]*)/);
      if (m !== null && m[1] !== '') {
        reason = `停止原因=${m[1]}`;
      }
      events.push({ at: ar.at, type: 'ServiceStopped', detail: reason, batteryPercent: -1, charging: false });
    } else if (ar.key === 'quiet_hold' || ar.key === 'keeper_stop') {
      events.push({ at: ar.at, type: 'Paused', detail: ar.key === 'quiet_hold' ? '闲时暂停' : '常驻暂停',
        batteryPercent: -1, charging: false });
    } else if (ar.key === 'quiet_resume' || ar.key === 'quiet_manual_resume' ||
      ar.key === 'quiet_resume_on_open' || ar.key === 'pause_expired' || ar.key === 'pause_manual_resume') {
      events.push({ at: ar.at, type: 'Resumed', detail: '', batteryPercent: -1, charging: false });
    } else if (ar.key === 'sleep_start') {
      events.push({ at: ar.at, type: 'InputSwitched', detail: '进入夜间监测', batteryPercent: -1, charging: false });
    }
  }
  for (let i = 1; i < hbRows.length; i++) {
    const prev: HeartbeatRow = hbRows[i - 1];
    const cur: HeartbeatRow = hbRows[i];
    const delta: number = cur.at - prev.at;
    if (delta <= gapKillMs || prev.running !== true) {
      continue;
    }
    if (isCleanBetween(prev.at, cur.at)) {
      continue;
    }
    const killedAt: number = prev.at + heartbeatMs;
    if (killedAt >= dayStart && killedAt < dayEnd) {
      killedCount += 1;
      events.push({
        at: killedAt,
        type: 'Killed',
        detail: `中断约 ${delta}ms`,
        batteryPercent: prev.soc > 0 ? prev.soc : -1,
        charging: prev.charging === 1,
      });
    }
    if (cur.at >= dayStart && cur.at < dayEnd) {
      if (cur.running === true) {
        recoveredCount += 1;
        events.push({
          at: cur.at,
          type: 'Recovered',
          detail: '鸿蒙版重新拉起',
          batteryPercent: cur.soc > 0 ? cur.soc : -1,
          charging: cur.charging === 1,
        });
      }
    }
    const a: number = Math.max(killedAt, dayStart);
    const b: number = Math.min(cur.at, dayEnd);
    if (b > a) {
      gapMillis += b - a;
    }
  }
  events.sort((a: WatchdogEvent, b: WatchdogEvent): number => a.at - b.at);

  const stats: DayStats = {
    date: dayKey,
    segmentCount: segmentCount,
    speechMillis: speechMillis,
    runningMillis: runningMillis,
    killedCount: killedCount,
    recoveredCount: recoveredCount,
    gapMillis: gapMillis,
    dischargePerHour: dischargePerHour,
    storageBytes: storageBytes,
    appPowerPerHour: null,
  };
  const raw: RawDay = {
    stats: stats,
    events: events,
    heartbeatCount: heartbeatCount,
    gaps: gaps,
    batteryRows: batteryRows,
    lastHeartbeatAt: lastHeartbeatAt,
  };
  return JSON.stringify(raw);
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

export function dayKeyOf(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

export class CaptureStats {
  private static cache: Map<string, CacheEntry> = new Map<string, CacheEntry>();

  static startOfDay(now: number, offset: number = 0): number {
    const d: Date = new Date(now);
    return new Date(d.getFullYear(), d.getMonth(), d.getDate() - offset, 0, 0, 0, 0).getTime();
  }

  static endOfDay(dayStart: number): number {
    const d: Date = new Date(dayStart);
    return new Date(d.getFullYear(), d.getMonth(), d.getDate() + 1, 0, 0, 0, 0).getTime();
  }

  /** 异步取某天数据：TaskPool 读盘 + 进程缓存；TaskPool 失败时同算法同步兜底。 */
  static async load(ctx: common.Context, offset: number, now: number = Date.now()): Promise<DayData> {
    const dayStart: number = CaptureStats.startOfDay(now, offset);
    const dayEnd: number = CaptureStats.endOfDay(dayStart);
    const dayKey: string = dayKeyOf(dayStart);
    const hit: CacheEntry | undefined = CaptureStats.cache.get(dayKey);
    const ttl: number = offset === 0 ? 15000 : 300000;
    if (hit !== undefined && now - hit.at < ttl) {
      return hit.data;
    }
    let raw: RawDay | null = null;
    try {
      const task: taskpool.Task = new taskpool.Task(scanCaptureDayJob, ctx.filesDir, dayStart, dayEnd, dayKey);
      const cfg: taskpool.Configs = { priority: taskpool.Priority.LOW, timeout: 15000 };
      const res: Object = await taskpool.execute(task, cfg);
      raw = JSON.parse(`${res}`) as RawDay;
    } catch (e) {
      const err: BusinessError = e as BusinessError;
      log('capture_stats_pool_error', err !== undefined && err.message !== undefined ? err.message : `${e}`);
    }
    if (raw === null) {
      try {
        raw = JSON.parse(scanCaptureDayJob(ctx.filesDir, dayStart, dayEnd, dayKey)) as RawDay;
      } catch (e) {
        log('capture_stats_inline_error', `${e}`);
        const empty: DayStats = {
          date: dayKey, segmentCount: 0, speechMillis: 0, runningMillis: 0, killedCount: 0,
          recoveredCount: 0, gapMillis: 0, dischargePerHour: null, storageBytes: 0, appPowerPerHour: null,
        };
        raw = {
          stats: empty, events: [], heartbeatCount: 0, gaps: [], batteryRows: [], lastHeartbeatAt: 0,
        };
      }
    }
    const data: DayData = {
      stats: raw.stats,
      events: raw.events,
      heartbeatCount: raw.heartbeatCount,
      gaps: raw.gaps,
      batteryRows: raw.batteryRows,
      lastHeartbeatAt: raw.lastHeartbeatAt,
    };
    CaptureStats.cache.set(dayKey, { at: now, data: data });
    return data;
  }

  static invalidate(): void {
    CaptureStats.cache.clear();
  }

  /** 原版 formatDuration：毫秒向下取整到秒；非秒级 0 分钟。 */
  static formatDuration(ms: number, seconds: boolean = false): string {
    const totalSec: number = Math.floor(Math.max(0, ms) / 1000);
    const h: number = Math.floor(totalSec / 3600);
    const m: number = Math.floor((totalSec % 3600) / 60);
    const s: number = totalSec % 60;
    if (h > 0) {
      return `${h}小时${m}分`;
    }
    if (m > 0) {
      return seconds ? `${m}分${s}秒` : `${m}分钟`;
    }
    return seconds ? `${s}秒` : '0分钟';
  }

  static formatBytes(b: number): string {
    if (b >= 1000000000) {
      return `${(b / 1e9).toFixed(1)} GB`;
    }
    if (b >= 1000000) {
      return `${(b / 1e6).toFixed(1)} MB`;
    }
    return `${Math.round(b / 1e3)} KB`;
  }

  static formatClock(ms: number): string {
    const d: Date = new Date(ms);
    return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
  }

  /** 对齐原版 EventRow 标题。 */
  static eventTitle(type: string, detail: string = ''): string {
    if (type === 'ServiceStarted') {
      return '开始聆听';
    }
    if (type === 'ServiceStopped') {
      return '停止';
    }
    if (type === 'Killed') {
      return '被系统关掉';
    }
    if (type === 'Recovered') {
      return '自动恢复';
    }
    if (type === 'Paused') {
      return '暂停';
    }
    if (type === 'Resumed') {
      return '恢复';
    }
    if (type === 'MicBusy') {
      return '麦克风让给别的应用';
    }
    if (type === 'MicReleased') {
      return '收回麦克风';
    }
    if (type === 'BootRestart') {
      return detail.indexOf('PACKAGE_REPLACED') >= 0 ? 'App 升级后待恢复' : '开机后待恢复';
    }
    if (type === 'InputSwitched') {
      return '录音输入切换';
    }
    return type;
  }

  /** 对齐原版 humanDetail：无意义说明不显示；恢复途径/系统限制/中断毫秒翻成人话。 */
  static humanDetail(raw: string | undefined): string {
    if (raw === undefined || raw === null || raw === '') {
      return '';
    }
    const s: string = raw;
    if (s.match(/^\w+: null$/) !== null) {
      return '';
    }
    const route: RegExpMatchArray | null = s.match(/(启动|恢复)途径=([\w-]+)/);
    if (route !== null) {
      if (route[2] === 'controller') {
        return '在 App 里开启';
      }
      if (route[2] === 'system-sticky') {
        return '系统自动重新拉起';
      }
      if (route[2] === 'notification') {
        return '从通知栏恢复';
      }
      if (route[2] === 'pause-timer' || route[2] === 'alarm') {
        return '暂停到点自动恢复';
      }
      if (route[2] === 'watchdog') {
        return '定时检查发现后拉起';
      }
      return '';
    }
    if (s.indexOf('PACKAGE_REPLACED') >= 0 || s.indexOf('BOOT_COMPLETED') >= 0) {
      return '系统不允许后台自己开麦克风，打开涛声或点通知即可恢复';
    }
    const m: RegExpMatchArray | null = s.match(/约 (\d+)ms/);
    if (m !== null) {
      const sec: number = Math.floor(parseInt(m[1], 10) / 1000);
      return sec >= 60 ? `中断约 ${Math.floor(sec / 60)} 分 ${sec % 60} 秒` : `中断约 ${sec} 秒`;
    }
    return raw;
  }

  /**
   * 对齐原版 compactEvents：按时间倒序输入，连续 MicBusy/MicReleased 超过 2 条才合并；
   * 1–2 条保持原样，避免吞掉正常「收回麦克风」记录。
   */
  static compactEvents(events: WatchdogEvent[]): WatchdogEvent[] {
    const out: WatchdogEvent[] = [];
    let i: number = 0;
    while (i < events.length) {
      const e: WatchdogEvent = events[i];
      if (e.type !== 'MicBusy' && e.type !== 'MicReleased') {
        out.push(e);
        i += 1;
        continue;
      }
      let j: number = i;
      let times: number = 0;
      while (j < events.length && (events[j].type === 'MicBusy' || events[j].type === 'MicReleased')) {
        if (events[j].type === 'MicBusy') {
          times += 1;
        }
        j += 1;
      }
      const run: WatchdogEvent[] = events.slice(i, j);
      if (run.length <= 2) {
        for (let k = 0; k < run.length; k++) {
          out.push(run[k]);
        }
      } else {
        // 倒序输入：run[0] 最新、run[last] 最早
        const latest: WatchdogEvent = run[0];
        const earliest: WatchdogEvent = run[run.length - 1];
        out.push({
          at: latest.at,
          type: 'MicBusy',
          detail: `${CaptureStats.formatClock(earliest.at)}–${CaptureStats.formatClock(latest.at)} 共 ${times} 次` +
            `（通话、语音输入等占用时自动让出）`,
          batteryPercent: latest.batteryPercent,
          charging: latest.charging,
        });
      }
      i = j;
    }
    return out;
  }
}