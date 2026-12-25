/**
 * P5 存储占用：按类统计 filesDir 占用，并允许只清理「可再生的」那一类（音频、导出、试听临时文件）。
 * 第一性原理：数据分两类——不可再生的（转写、整理、待办、备份）和可再生的（音频段、导出副本）。
 * 清理只允许动可再生的那类，转写/整理/备份一律不给删按钮。
 *
 * #263 性能重做（真机实测：旧实现 2.1~2.8 秒把 UI 线程按住，Vsync 超时 2.84s）：
 * 1) 一次遍历只 stat 一遍（旧实现每目录 dirSize+fileCount 各走一遍、total 再走一遍，10,300 个文件 stat 3 次）；
 * 2) 遍历本身放进 TaskPool（@Concurrent scanTreeJob）在别的线程跑——实测表明在主线程用 setTimeout(0)
 *    切片让出 271 次也换不来一帧（ArkUI 的 vsync 任务插不进连续 timer 链），只有真并行才不卡；
 *    不用自建 ThreadWorker：本机 EAWorker 配额 3 个已被 ASR/睡眠/声纹占满，TaskPool 排队而不抢配额；
 * 3) 同进程内再进页面先用缓存（cached()）立即渲染，再后台刷新；扫描串行排队，清理后重扫不会被旧结果盖住。
 */
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { taskpool } from '@kit.ArkTS';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

export interface UsageRow {
  key: string;
  label: string;
  hint: string;
  bytes: number;
  files: number;
  purgeable: boolean;
}

export interface StorageUsage {
  rows: UsageRow[];
  total: number;
  at: number;
  /** 本次统计实际耗时（毫秒），用于日志观测与回归对比 */
  ms: number;
  /** 在哪条线程完成：'pool' = TaskPool 后台线程；'inline' = TaskPool 不可用时的主线程兜底 */
  where: string;
}

interface DirSpec {
  key: string;
  label: string;
  hint: string;
  purgeable: boolean;
}

interface RawScan {
  b: number[];
  c: number[];
}

const DIRS: DirSpec[] = [
  { key: 'segments', label: '音频段', hint: '逐段语音，可再听、可重转写；删掉不影响已转写文字', purgeable: true },
  { key: 'sessions', label: '会话整段录音', hint: '每次录音的整段 wav 与段索引，供会话回放；删掉不影响已转写文字', purgeable: true },
  { key: 'export', label: '导出副本', hint: 'MD / JSON / CSV 导出的历史文件，随时可再导一次', purgeable: true },
  { key: 'quick', label: '试听临时文件', hint: '按住说话留下的临时 wav', purgeable: true },
  { key: 'transcripts', label: '转写原文', hint: '逐句原文，不可再生', purgeable: false },
  { key: 'digest', label: '每日整理', hint: '事件、提取、待办来源，不可再生', purgeable: false },
  { key: 'sleep', label: '夜间数据', hint: '鼾声/咳嗽/梦话与切换日志，不可再生', purgeable: false },
  { key: 'location', label: '位置足迹', hint: '定位点、停留、地名缓存，不可再生', purgeable: false },
  { key: 'backups', label: '本地备份包', hint: '整包 zip，保留最近 3 份', purgeable: false },
  { key: 'diary', label: '日回顾', hint: '每日一段自述式回顾', purgeable: false },
  { key: 'sleep-model', label: '夜间模型', hint: '鼾声/环境音模型文件，删了要重新下发', purgeable: false },
  { key: 'voiceprint', label: '声纹样本', hint: '注册声纹的特征与样本', purgeable: false },
];

const OTHER_KEY: string = 'other';

/**
 * TaskPool 并发函数：单遍遍历 filesDir，返回 JSON {"b":每人字节[], "c":每人文件数[]}，
 * 下标 0..n-1 对应 dirKeys，末位是「其它数据」（全树 - 已归类目录）。
 * 只碰入参字符串与 fileIo，不碰页面状态。
 */
@Concurrent
function scanTreeJob(root: string, dirKeysJson: string): string {
  const dirKeys: string[] = JSON.parse(dirKeysJson) as string[];
  const nDir: number = dirKeys.length;
  const other: number = nDir;
  const bytes: number[] = [];
  const counts: number[] = [];
  for (let i = 0; i <= nDir; i++) {
    bytes.push(0);
    counts.push(0);
  }
  const stack: string[] = [];
  const keys: number[] = [];

  let top: string[] = [];
  try {
    top = fileIo.listFileSync(root);
  } catch (e) {
    top = [];
  }
  for (let i = 0; i < top.length; i++) {
    const p: string = `${root}/${top[i]}`;
    let st: fileIo.Stat | null = null;
    try {
      st = fileIo.statSync(p);
    } catch (e) {
      st = null;
    }
    if (st === null) {
      continue;
    }
    if (st.isDirectory()) {
      let di: number = -1;
      for (let k = 0; k < nDir; k++) {
        if (dirKeys[k] === top[i]) {
          di = k;
          break;
        }
      }
      stack.push(p);
      keys.push(di >= 0 ? di : other);
    } else {
      bytes[other] += st.size;
      counts[other] += 1;
    }
  }

  while (stack.length > 0) {
    const dir: string = stack.pop() as string;
    const di: number = keys.pop() as number;
    let names: string[] = [];
    try {
      names = fileIo.listFileSync(dir);
    } catch (e) {
      names = [];
    }
    for (let i = 0; i < names.length; i++) {
      const cp: string = `${dir}/${names[i]}`;
      let st: fileIo.Stat | null = null;
      try {
        st = fileIo.statSync(cp);
      } catch (e) {
        st = null;
      }
      if (st === null) {
        continue;
      }
      if (st.isDirectory()) {
        stack.push(cp);
        keys.push(di);
      } else {
        bytes[di] += st.size;
        counts[di] += 1;
      }
    }
  }
  const out: RawScan = { b: bytes, c: counts };
  return JSON.stringify(out);
}

export class Storage {
  private static cacheRows: UsageRow[] = [];
  private static cacheTotal: number = 0;
  private static cacheAt: number = 0;
  /** 扫描串行链：后一次扫描排在上一次之后（清理后重新统计不会被清理中的旧结果盖住）。 */
  private static chain: Promise<void> = Promise.resolve();

  /** 上次统计的缓存（同一进程内）。没有则为空数组。 */
  static cached(): UsageRow[] {
    return Storage.cacheRows;
  }

  static cachedTotal(): number {
    return Storage.cacheTotal;
  }

  static cachedAt(): number {
    return Storage.cacheAt;
  }

  /** 后台（TaskPool）统计：一次只 stat 一遍，主线程完全不参与遍历；失败退回主线程兜底。 */
  static scanAsync(ctx: common.Context): Promise<StorageUsage> {
    const next: Promise<StorageUsage> = Storage.chain.then((): Promise<StorageUsage> => {
      return Storage.walk(ctx);
    });
    Storage.chain = next.then((): void => {
    }, (e: Error): void => {
      log('storage_scan_chain_warn', `${e}`);
    });
    return next;
  }

  private static async walk(ctx: common.Context): Promise<StorageUsage> {
    const t0: number = Date.now();
    const root: string = ctx.filesDir;
    let raw: RawScan | null = null;
    let where: string = 'pool';
    try {
      const keysJson: string = JSON.stringify(DIRS.map((d: DirSpec) => d.key));
      const task: taskpool.Task = new taskpool.Task(scanTreeJob, root, keysJson);
      const cfg: taskpool.Configs = { priority: taskpool.Priority.MEDIUM, timeout: 60000 };
      const res: Object = await taskpool.execute(task, cfg);
      raw = JSON.parse(`${res}`) as RawScan;
    } catch (e) {
      const err = e as BusinessError;
      log('storage_scan_task_error', err !== undefined && err.message !== undefined ? `${err.message}` : `${e}`);
    }
    if (raw === null) {
      where = 'inline';
      raw = Storage.walkInline(root);
    }
    const bytes: number[] = raw.b;
    const counts: number[] = raw.c;
    const nDir: number = DIRS.length;

    const rows: UsageRow[] = [];
    let total: number = 0;
    for (let i = 0; i < nDir; i++) {
      const d: DirSpec = DIRS[i];
      rows.push({
        key: d.key, label: d.label, hint: d.hint, bytes: bytes[i], files: counts[i], purgeable: d.purgeable,
      });
      total += bytes[i];
    }
    rows.push({
      key: OTHER_KEY, label: '其它数据', hint: '待办、提醒、设置、索引等小文件',
      bytes: bytes[nDir], files: counts[nDir], purgeable: false,
    });
    total += bytes[nDir];
    rows.sort((a: UsageRow, b: UsageRow) => b.bytes - a.bytes);

    const usage: StorageUsage = { rows: rows, total: total, at: Date.now(), ms: Date.now() - t0, where: where };
    Storage.cacheRows = rows;
    Storage.cacheTotal = total;
    Storage.cacheAt = usage.at;
    log('storage_scan', `${rows.length}:${total}:${usage.ms}ms:${where}`);
    return usage;
  }

  /** 主线程兜底（只应在 TaskPool 不可用时走到）：与 scanTreeJob 同一套单遍口径。 */
  private static walkInline(root: string): RawScan {
    const nDir: number = DIRS.length;
    const other: number = nDir;
    const bytes: number[] = [];
    const counts: number[] = [];
    for (let i = 0; i <= nDir; i++) {
      bytes.push(0);
      counts.push(0);
    }
    const stack: string[] = [];
    const keys: number[] = [];
    let top: string[] = [];
    try {
      top = fileIo.listFileSync(root);
    } catch (e) {
      top = [];
    }
    for (let i = 0; i < top.length; i++) {
      const p: string = `${root}/${top[i]}`;
      let st: fileIo.Stat | null = null;
      try {
        st = fileIo.statSync(p);
      } catch (e) {
        st = null;
      }
      if (st === null) {
        continue;
      }
      if (st.isDirectory()) {
        let di: number = -1;
        for (let k = 0; k < nDir; k++) {
          if (DIRS[k].key === top[i]) {
            di = k;
            break;
          }
        }
        stack.push(p);
        keys.push(di >= 0 ? di : other);
      } else {
        bytes[other] += st.size;
        counts[other] += 1;
      }
    }
    while (stack.length > 0) {
      const dir: string = stack.pop() as string;
      const di: number = keys.pop() as number;
      let names: string[] = [];
      try {
        names = fileIo.listFileSync(dir);
      } catch (e) {
        names = [];
      }
      for (let i = 0; i < names.length; i++) {
        const cp: string = `${dir}/${names[i]}`;
        let st: fileIo.Stat | null = null;
        try {
          st = fileIo.statSync(cp);
        } catch (e) {
          st = null;
        }
        if (st === null) {
          continue;
        }
        if (st.isDirectory()) {
          stack.push(cp);
          keys.push(di);
        } else {
          bytes[di] += st.size;
          counts[di] += 1;
        }
      }
    }
    const out: RawScan = { b: bytes, c: counts };
    return out;
  }

  /** 只允许清 purgeable 的目录；knownBytes 传页面已统计到的数字则直接释放它，不再扫一遍目录。返回释放的字节数。 */
  static purge(ctx: common.Context, key: string, knownBytes: number = -1): number {
    let spec: DirSpec | undefined = undefined;
    for (let i = 0; i < DIRS.length; i++) {
      if (DIRS[i].key === key) {
        spec = DIRS[i];
      }
    }
    if (spec === undefined || !spec.purgeable) {
      log('storage_purge_block', key);
      return 0;
    }
    const p: string = `${ctx.filesDir}/${key}`;
    const before: number = knownBytes >= 0 ? knownBytes : 0;
    try {
      const t0: number = Date.now();
      if (fileIo.accessSync(p)) {
        fileIo.rmdirSync(p);
      }
      fileIo.mkdirSync(p, true);
      log('storage_purge', `${key}:${before}:${Date.now() - t0}ms`);
      return before;
    } catch (e) {
      const err = e as BusinessError;
      log('storage_purge_error', `${key}:${err.code}`);
      return 0;
    }
  }

  static human(bytes: number): string {
    if (bytes < 1024) {
      return `${bytes} B`;
    }
    if (bytes < 1024 * 1024) {
      return `${(bytes / 1024).toFixed(1)} KB`;
    }
    if (bytes < 1024 * 1024 * 1024) {
      return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
    }
    return `${(bytes / 1024 / 1024 / 1024).toFixed(2)} GB`;
  }
}
