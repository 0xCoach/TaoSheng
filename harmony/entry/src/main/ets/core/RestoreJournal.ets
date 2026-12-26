/**
 * 批次 D2：恢复事务变更日志（对齐原版 RestoreJournal 的文件级回滚思路）。
 *
 * 鸿蒙没有 SQLite 页回滚，恢复是逐文件覆盖/删除。真正的旧字节保存在“恢复前强制快照 zip”
 * （before-restore/snapshot-*.zip）里；journal 只记录这一次恢复动了哪些相对路径：
 *   - replaced：目标原本存在、被包内文件覆盖（回滚时从快照拷回）
 *   - deleted ：镜像清理时被删的包外旧文件（回滚时同样从快照拷回）
 *   - created ：目标原本不存在、本次新建（回滚时直接删除）
 *
 * 每改一个文件就 flush 一次 journal.json，保证进程中途被杀也能在下次启动（D3）识别
 * phase='applying' 的未完成事务并回滚。journal 自身不存文件内容，避免双份占空间。
 */
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function jlog(k: string, v: string): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

export type JournalPhase = 'applying' | 'committed' | 'rolledback';

export interface JournalData {
  id: string;
  at: number;
  phase: string;
  /** 本次恢复前的强制快照包路径（回滚字节源，可能是 .zip 或 .zip.enc） */
  snapshotZip: string;
  /** 快照是否加密（加密时回滚解压需用当前备份口令解密） */
  encrypted: boolean;
  replaced: string[];
  deleted: string[];
  created: string[];
}

export class RestoreJournal {
  private readonly dir: string;
  private readonly journalPath: string;
  data: JournalData;

  private constructor(dir: string, data: JournalData) {
    this.dir = dir;
    this.journalPath = `${dir}/journal.json`;
    this.data = data;
  }

  /** 开启一次恢复事务；snapshotZip 必须是已校验通过的本地快照。 */
  static begin(ctx: common.Context, snapshotZip: string, encrypted: boolean): RestoreJournal {
    const id: string =
      `${Date.now()}-${util.generateRandomUUID(false).replace(/-/g, '').substring(0, 8)}`;
    const dir: string = `${ctx.filesDir}/before-restore/tx-${id}`;
    fileIo.mkdirSync(dir, true);
    const data: JournalData = {
      id: id,
      at: Date.now(),
      phase: 'applying',
      snapshotZip: snapshotZip,
      encrypted: encrypted,
      replaced: [],
      deleted: [],
      created: [],
    };
    const jr: RestoreJournal = new RestoreJournal(dir, data);
    jr.flush();
    jlog('restore_journal_begin', id);
    return jr;
  }

  /** 启动早期处理上次未完成事务时，按落盘 JournalData 重建可写实例（目录由 id 还原）。 */
  static reattach(ctx: common.Context, data: JournalData): RestoreJournal {
    const dir: string = `${ctx.filesDir}/before-restore/tx-${data.id}`;
    return new RestoreJournal(dir, data);
  }

  markReplaced(rel: string): void {
    if (this.data.replaced.indexOf(rel) < 0) {
      this.data.replaced.push(rel);
      this.flush();
    }
  }

  markDeleted(rel: string): void {
    if (this.data.deleted.indexOf(rel) < 0) {
      this.data.deleted.push(rel);
      this.flush();
    }
  }

  markCreated(rel: string): void {
    if (this.data.created.indexOf(rel) < 0) {
      this.data.created.push(rel);
      this.flush();
    }
  }

  commit(): void {
    this.data.phase = 'committed';
    this.flush();
    jlog('restore_journal_commit',
      `r${this.data.replaced.length}/d${this.data.deleted.length}/c${this.data.created.length}`);
  }

  markRolledBack(): void {
    this.data.phase = 'rolledback';
    this.flush();
    jlog('restore_journal_rolledback', this.data.id);
  }

  /** 立即落盘；写失败直接抛出——没有 journal 就不能安全继续覆盖。 */
  flush(): void {
    const f: fileIo.File = fileIo.openSync(this.journalPath,
      fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
    fileIo.writeSync(f.fd, JSON.stringify(this.data));
    fileIo.closeSync(f);
  }

  /**
   * 启动早期（D3）扫描未完成事务：返回最新一个 phase='applying' 的 journal。
   * 已 committed/rolledback 的不返回。读不出的坏 journal 跳过（不能阻塞启动）。
   */
  static loadLatestApplying(ctx: common.Context): JournalData | undefined {
    const root: string = `${ctx.filesDir}/before-restore`;
    if (!fileIo.accessSync(root)) {
      return undefined;
    }
    let names: string[] = [];
    try {
      names = fileIo.listFileSync(root);
    } catch (e) {
      return undefined;
    }
    let latest: JournalData | undefined = undefined;
    for (let i = 0; i < names.length; i++) {
      const d: string = names[i];
      if (!d.startsWith('tx-')) {
        continue;
      }
      const p: string = `${root}/${d}/journal.json`;
      if (!fileIo.accessSync(p)) {
        continue;
      }
      try {
        const parsed: JournalData = JSON.parse(fileIo.readTextSync(p)) as JournalData;
        if (parsed.phase === 'applying' && parsed.snapshotZip !== undefined &&
          (latest === undefined || parsed.at > latest.at)) {
          latest = parsed;
        }
      } catch (e) {
        // 坏 journal 跳过
      }
    }
    return latest;
  }

  /** 仅保留最近 keep 个事务目录（含已回滚的，供排查）；按 id 中的时间戳字典序倒序。 */
  static prune(ctx: common.Context, keep: number = 3): void {
    const root: string = `${ctx.filesDir}/before-restore`;
    if (!fileIo.accessSync(root)) {
      return;
    }
    let names: string[] = [];
    try {
      names = fileIo.listFileSync(root);
    } catch (e) {
      return;
    }
    const tx: string[] = names.filter((n: string) => n.startsWith('tx-')).sort().reverse();
    for (let i = keep; i < tx.length; i++) {
      try {
        fileIo.rmdirSync(`${root}/${tx[i]}`);
      } catch (e) {
        // 删不掉不影响恢复
      }
    }
  }
}
