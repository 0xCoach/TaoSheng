/**
 * 批次 D3：两阶段恢复的“暂存 → 重启 → 启动早期提交”。
 *
 * 为什么不能在恢复按钮里直接覆盖 filesDir：
 *   App 运行时 MemoryStore/Sched/worker/页面持有当天数据的内存态，直接落盘后可能被旧内存回写，
 *   出现“明明恢复了，过一会又被覆盖回去”。原版（BackupRestore.kt）也是 pending/done/failed 两阶段，
 *   并在重启后、数据层初始化前 apply。
 *
 * 本实现的阶段划分：
 *   1. stage()：校验+快照通过后，只把解压/合并好的文件树复制到 before-restore/pending-tree，
 *      写 pending.json。**不碰任何业务文件，也不需要停录音**；返回 needRestart，由 UI 引导重启。
 *   2. applyAtStartup()：EntryAbility 在 Settings.load 与页面/调度启动之前调用。此时没有任何
 *      业务 store/worker 运行，是唯一安全的覆盖窗口。成功写 restore-done.json 作为提交点；
 *      失败用 D2 快照 + journal 回滚，pending 树改名 failed-<id> 留存，并写 restore-failed.json。
 *
 * 所有恢复机制文件都在 before-restore/ 下，该目录已被 BackupScope 整体排除，不会被备份递归。
 */
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { preferences } from '@kit.ArkData';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Backup } from './Backup';
import { BackupScope, BACKUP_SCOPE_VERSION, SETTINGS_EXPORT_NAME } from './BackupScope';
import { RestoreJournal, JournalData } from './RestoreJournal';
import { LocationStore } from './LocationStore';
import { Origin } from './Origin';
import { STORE_NAME } from './Settings';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function plog(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

const PENDING_DIR: string = 'pending-tree';
const PENDING_JSON: string = 'pending.json';
const DONE_JSON: string = 'restore-done.json';
const FAILED_PREFIX: string = 'failed-';

/**
 * 恢复提交后必须归零的「整理」运行水位（键名与 Settings.ets KEY_* 对齐）：
 * 恢复换了数据，整理进度/防重签名不能沿用旧值。
 * lastBackupAt 不在这里：它是「当前数据最后一次成功备份时间」的事实，不是进度；
 * 归零会让设置体检误报“备份没成功”，也让跨天补备逻辑（要求 >0）永远不触发。
 * 该值在 importSettings 中按来源包 manifest.createdAt 回填。
 */
const WATERMARK_RESET: Record<string, string | number> = {
  'autoDigestLast': '',
  'autoDigestLastAt': 0,
  'autoDigestLastSig': '',
};

/** 恢复后必须删除的可再生运行态（旧进度/探针/预算可能引用恢复前的 id 与队列）。 */
const RUNTIME_RESET_FILES: string[] = [
  'redo_snapshot.json',
  'rejudge_progress.json',
  'probe.json',
  'llm_budget.json',
];

/** 不按普通数据文件落盘的包内合成文件（settings 走 prefs 导入，README 仅说明）。 */
const SYNTHETIC_SKIP: Set<string> = new Set<string>([
  SETTINGS_EXPORT_NAME,
  'README.md',
  'manifest.json',
]);

/** 旧 format1 包只覆盖这三类目录（与 D2 keepable 一致），避免老包误删新模块数据。 */
const LEGACY_ROOTS: string[] = ['transcripts', 'digest', 'location'];

export interface PendingFile {
  path: string;
  sha256: string;
}

interface PendingManifest {
  format?: number;
  /** 备份包生成时间：恢复后作为当前数据「上次成功备份」的事实水位。 */
  createdAt?: number;
  scope?: string;
  encrypted?: boolean;
  hasSecrets?: boolean;
  files: PendingFile[];
}

export interface PendingDescriptor {
  id: string;
  at: number;
  snapshotZip: string;
  encrypted: boolean;
  /** 是否用包内凭据整文件覆盖本机（默认 false：本机非空字段保留）。 */
  replaceSecrets: boolean;
  scope: string;
  hasSettings: boolean;
  verified: number;
}

export interface ApplySummary {
  applied: number;
  removed: number;
  settings: boolean;
  rolledBack: boolean;
  err: string;
}

/** 提交成功后落盘的 restore-done.json 标记。 */
interface DoneMarker {
  at: number;
  id: string;
  applied: number;
  removed: number;
  settings: boolean;
}

/** 页面展示用的上次恢复结果（只读，不用于回滚判定）。 */
export interface RestoreStatus {
  kind: 'none' | 'done' | 'failed';
  at: number;
  applied: number;
  removed: number;
  settings: boolean;
  err: string;
  snapshotZip: string;
}

/** 失败（含已回滚）后落盘的 failed-<id>.json 标记。 */
interface FailedMarker {
  at: number;
  id: string;
  snapshotZip: string;
  err: string;
}

export class RestorePending {
  private static root(ctx: common.Context): string {
    return `${ctx.filesDir}/before-restore`;
  }

  private static pendingTree(ctx: common.Context): string {
    return `${RestorePending.root(ctx)}/${PENDING_DIR}`;
  }

  private static pendingJson(ctx: common.Context): string {
    return `${RestorePending.root(ctx)}/${PENDING_JSON}`;
  }

  private static doneJson(ctx: common.Context): string {
    return `${RestorePending.root(ctx)}/${DONE_JSON}`;
  }

  private static ensureDir(dir: string): void {
    if (fileIo.accessSync(dir)) {
      return;
    }
    const parts: string[] = dir.split('/');
    let cur: string = '';
    for (let i = 0; i < parts.length; i++) {
      if (parts[i] === '') {
        continue;
      }
      cur += `/${parts[i]}`;
      if (!fileIo.accessSync(cur)) {
        fileIo.mkdirSync(cur, true);
      }
    }
  }

  private static readJson(path: string): string {
    return fileIo.readTextSync(path);
  }

  private static writeJson(path: string, obj: Object): void {
    const f: fileIo.File = fileIo.openSync(path,
      fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
    fileIo.writeSync(f.fd, JSON.stringify(obj));
    fileIo.closeSync(f);
  }

  private static rmTree(dir: string): void {
    if (!fileIo.accessSync(dir)) {
      return;
    }
    let names: string[] = [];
    try {
      names = fileIo.listFileSync(dir);
    } catch (e) {
      return;
    }
    for (let i = 0; i < names.length; i++) {
      const p: string = `${dir}/${names[i]}`;
      let isDir: boolean = false;
      try {
        isDir = fileIo.statSync(p).isDirectory();
      } catch (e) {
        continue;
      }
      if (isDir) {
        RestorePending.rmTree(p);
      } else {
        try {
          fileIo.unlinkSync(p);
        } catch (e) {
          // 单个文件删不掉继续清其余
        }
      }
    }
    try {
      fileIo.rmdirSync(dir);
    } catch (e) {
      // 非空残留不阻断
    }
  }

  private static copyTree(src: string, dst: string): void {
    RestorePending.ensureDir(dst);
    const names: string[] = fileIo.listFileSync(src);
    for (let i = 0; i < names.length; i++) {
      const s: string = `${src}/${names[i]}`;
      const d: string = `${dst}/${names[i]}`;
      const isDir: boolean = fileIo.statSync(s).isDirectory();
      if (isDir) {
        RestorePending.copyTree(s, d);
      } else {
        fileIo.copyFileSync(s, d);
      }
    }
  }

  /** 从 preferences 直接读当前备份口令（启动早期 AppFlags 尚未 load，不能依赖内存态）。 */
  private static currentPassphrase(ctx: common.Context): string {
    try {
      const prefs: preferences.Preferences =
        preferences.getPreferencesSync(ctx, { name: STORE_NAME });
      return prefs.getSync('backupPassphrase', '') as string;
    } catch (e) {
      return '';
    }
  }

  /**
   * 阶段一：把已校验/合并好的解压根复制为 pending 树并写描述符。
   * 不覆盖任何业务文件；重复恢复会整体替换上一份 pending。
   */
  static stage(ctx: common.Context, srcRoot: string, snapZip: string, encrypted: boolean,
    isV2: boolean, replaceSecrets: boolean, verified: number, hasSettings: boolean): PendingDescriptor {
    const root: string = RestorePending.root(ctx);
    RestorePending.ensureDir(root);
    const tree: string = RestorePending.pendingTree(ctx);
    RestorePending.rmTree(tree);
    RestorePending.copyTree(srcRoot, tree);

    const id: string =
      `${Date.now()}-${Math.random().toString(16).substring(2, 10)}`;
    const desc: PendingDescriptor = {
      id: id,
      at: Date.now(),
      snapshotZip: snapZip,
      encrypted: encrypted,
      replaceSecrets: replaceSecrets,
      scope: isV2 ? BACKUP_SCOPE_VERSION : 'legacy-v1',
      hasSettings: hasSettings,
      verified: verified,
    };
    RestorePending.writeJson(RestorePending.pendingJson(ctx), desc);
    plog('restore_pending_staged', `${id}:${verified}`);
    return desc;
  }

  /**
   * 阶段二：EntryAbility 在 Settings.load 之前调用。
   * 无 pending 时只处理上次“应用中途被杀”的 applying journal；任何异常都不阻断正常启动。
   */
  static async applyAtStartup(ctx: common.Context): Promise<string> {
    try {
      const pj: string = RestorePending.pendingJson(ctx);
      if (!fileIo.accessSync(pj)) {
        const stuck: JournalData | undefined = RestoreJournal.loadLatestApplying(ctx);
        if (stuck !== undefined) {
          const pass: string = RestorePending.currentPassphrase(ctx);
          await RestorePending.rollback(ctx, stuck, pass);
          const jr: RestoreJournal = RestoreJournal.reattach(ctx, stuck);
          jr.markRolledBack();
          plog('restore_startup_rollback_stuck', stuck.id);
          return 'rolledback-stuck';
        }
        return '';
      }

      const desc: PendingDescriptor =
        JSON.parse(RestorePending.readJson(pj)) as PendingDescriptor;

      // 上次 apply 中途被杀：先用快照回到恢复前，再从干净基线重新应用整棵 pending（幂等）。
      const stuck: JournalData | undefined = RestoreJournal.loadLatestApplying(ctx);
      if (stuck !== undefined) {
        const pass0: string = RestorePending.currentPassphrase(ctx);
        await RestorePending.rollback(ctx, stuck, pass0);
        RestoreJournal.reattach(ctx, stuck).markRolledBack();
        plog('restore_startup_rollback_before_retry', stuck.id);
      }

      return await RestorePending.applyPending(ctx, desc);
    } catch (e) {
      plog('restore_startup_error', `${e}`);
      return `error:${e}`;
    }
  }

  private static async applyPending(ctx: common.Context,
    desc: PendingDescriptor): Promise<string> {
    const tree: string = RestorePending.pendingTree(ctx);
    const mfPath: string = `${tree}/manifest.json`;
    if (!fileIo.accessSync(mfPath)) {
      RestorePending.failPending(ctx, desc, 'pending 树缺少 manifest.json');
      return 'failed-no-manifest';
    }
    const mf: PendingManifest =
      JSON.parse(RestorePending.readJson(mfPath)) as PendingManifest;
    const isV2: boolean = desc.scope === BACKUP_SCOPE_VERSION;
    const enc: boolean = mf.encrypted === true;
    const rawCreated: number | undefined = mf.createdAt;
    const pkgAt: number = rawCreated !== undefined && !Number.isNaN(rawCreated) && rawCreated > 0
      ? rawCreated : 0;

    // 本次允许落盘的包内文件：v2 为全部安全文件；legacy 仅三目录。
    const copyFiles: PendingFile[] = [];
    const keep: Set<string> = new Set<string>();
    let hasSettings: boolean = false;
    for (let i = 0; i < mf.files.length; i++) {
      const f: PendingFile = mf.files[i];
      if (!BackupScope.isSafeRelPath(f.path)) {
        continue;
      }
      keep.add(f.path);
      if (f.path === SETTINGS_EXPORT_NAME) {
        hasSettings = true;
      }
      if (SYNTHETIC_SKIP.has(f.path)) {
        continue;
      }
      if (!isV2 && !RestorePending.isLegacyData(f.path)) {
        continue;
      }
      copyFiles.push(f);
    }

    // 镜像删除候选：v2 为当前所有受管文件（排除项/音频/运行态已由 BackupScope 过滤）；
    // legacy 只枚举三目录。凭据文件在“不覆盖”策略下额外保护。
    const deleteCandidates: string[] = isV2
      ? BackupScope.listRelFiles(ctx.filesDir, enc)
      : RestorePending.listLegacyFiles(ctx);

    const jr: RestoreJournal = RestoreJournal.begin(ctx, desc.snapshotZip, desc.encrypted);
    let applied: number = 0;
    let removed: number = 0;
    try {
      // 1) 覆盖/新增（凭据按字段合并，除非用户勾选整文件覆盖）。
      for (let i = 0; i < copyFiles.length; i++) {
        const rel: string = copyFiles[i].path;
        const src: string = `${tree}/${rel}`;
        const dst: string = `${ctx.filesDir}/${rel}`;
        if (!fileIo.accessSync(src)) {
          throw new Error(`pending 缺文件：${rel}`);
        }
        const slash: number = dst.lastIndexOf('/');
        if (slash > 0) {
          RestorePending.ensureDir(dst.substring(0, slash));
        }
        const existed: boolean = fileIo.accessSync(dst);
        let payload: string = '';
        let useText: boolean = false;
        if (!desc.replaceSecrets && BackupScope.isSensitive(rel) && existed) {
          const localText: string = fileIo.readTextSync(dst);
          const incomingText: string = fileIo.readTextSync(src);
          payload = RestorePending.mergeSecretJson(localText, incomingText, false);
          useText = true;
        }
        if (existed) {
          jr.markReplaced(rel);
        } else {
          jr.markCreated(rel);
        }
        if (useText) {
          const f: fileIo.File = fileIo.openSync(dst,
            fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
          fileIo.writeSync(f.fd, payload);
          fileIo.closeSync(f);
        } else {
          fileIo.copyFileSync(src, dst);
        }
        applied++;
      }

      // 2) 镜像删除：受管但不在恢复清单里的旧文件（旧字节已在快照，journal 先记账）。
      for (let i = 0; i < deleteCandidates.length; i++) {
        const rel: string = deleteCandidates[i];
        if (keep.has(rel)) {
          continue;
        }
        if (rel === SETTINGS_EXPORT_NAME) {
          continue;
        }
        if (!desc.replaceSecrets && BackupScope.isSensitive(rel)) {
          // 默认保留本机凭据：明文包本就不含；加密包未勾选覆盖时也不删本机值。
          continue;
        }
        const abs: string = `${ctx.filesDir}/${rel}`;
        if (!fileIo.accessSync(abs)) {
          continue;
        }
        jr.markDeleted(rel);
        fileIo.unlinkSync(abs);
        removed++;
      }

      // 3) 设置导入 + 水位重置（放在文件操作成功之后，避免文件回滚了却已改设置）。
      let settingsApplied: boolean = false;
      if (isV2 && hasSettings) {
        RestorePending.importSettings(ctx, `${tree}/${SETTINGS_EXPORT_NAME}`, pkgAt);
        settingsApplied = true;
      }

      // 4) 提交：journal committed、清运行态、写 done 标记、删 pending。
      jr.commit();
      RestoreJournal.prune(ctx, 3);
      RestorePending.resetRuntimeFiles(ctx);
      LocationStore.invalidate();
      Origin.invalidate('');

      const summary: ApplySummary = {
        applied: applied,
        removed: removed,
        settings: settingsApplied,
        rolledBack: false,
        err: '',
      };
      const done: DoneMarker = {
        at: Date.now(),
        id: desc.id,
        applied: applied,
        removed: removed,
        settings: settingsApplied,
      };
      RestorePending.writeJson(RestorePending.doneJson(ctx), done);
      RestorePending.rmTree(tree);
      try {
        fileIo.unlinkSync(RestorePending.pendingJson(ctx));
      } catch (e) {
        // pending 描述删不掉不影响已提交结果
      }
      plog('restore_applied', `${applied}:${removed}:set=${settingsApplied ? 1 : 0}`);
      return 'applied';
    } catch (e) {
      const msg: string = (e as Error).message ? (e as Error).message : `${e}`;
      plog('restore_apply_fail', msg);
      let rbOk: boolean = false;
      try {
        const pass: string = RestorePending.currentPassphrase(ctx);
        await RestorePending.rollback(ctx, jr.data, pass);
        rbOk = true;
      } catch (rbErr) {
        plog('restore_rollback_fail', `${rbErr}`);
      }
      jr.markRolledBack();
      RestorePending.failPending(ctx, desc,
        rbOk ? `应用失败已回滚：${msg}` : `应用失败且回滚未完成：${msg}`);
      plog('restore_apply_rolledback', `${rbOk}:${desc.id}`);
      return rbOk ? 'failed-rolledback' : 'failed-rollback-incomplete';
    }
  }

  /** 把 pending 树改名为 failed-<id> 留存，并写错误描述，供数据页/首页提示（D5 接 UI）。 */
  private static failPending(ctx: common.Context, desc: PendingDescriptor, err: string): void {
    const root: string = RestorePending.root(ctx);
    const tree: string = RestorePending.pendingTree(ctx);
    const failDir: string = `${root}/${FAILED_PREFIX}${desc.id}`;
    try {
      if (fileIo.accessSync(tree)) {
        RestorePending.rmTree(failDir);
        fileIo.renameSync(tree, failDir);
      }
    } catch (e) {
      // 改名失败则保留 pending-tree 现场
    }
    try {
      const failed: FailedMarker = {
        at: Date.now(),
        id: desc.id,
        snapshotZip: desc.snapshotZip,
        err: err,
      };
      RestorePending.writeJson(`${root}/${FAILED_PREFIX}${desc.id}.json`, failed);
      fileIo.unlinkSync(RestorePending.pendingJson(ctx));
    } catch (e) {
      // 错误标记写失败不阻断启动
    }
  }

  /** 上次恢复的结果：优先取时间最新的 done/failed 标记；都没有返回 none。供数据页提示。 */
  static lastRestoreStatus(ctx: common.Context): RestoreStatus {
    const none: RestoreStatus = {
      kind: 'none', at: 0, applied: 0, removed: 0, settings: false, err: '', snapshotZip: '',
    };
    const root: string = RestorePending.root(ctx);
    let best: RestoreStatus = none;
    try {
      const donePath: string = RestorePending.doneJson(ctx);
      if (fileIo.accessSync(donePath)) {
        const d: DoneMarker = JSON.parse(RestorePending.readJson(donePath)) as DoneMarker;
        best = {
          kind: 'done', at: d.at, applied: d.applied, removed: d.removed,
          settings: d.settings === true, err: '', snapshotZip: '',
        };
      }
      if (!fileIo.accessSync(root)) {
        return best;
      }
      let names: string[] = [];
      try {
        names = fileIo.listFileSync(root);
      } catch (e) {
        return best;
      }
      const suffix: string = `${FAILED_PREFIX}`;
      for (let i = 0; i < names.length; i++) {
        const n: string = names[i];
        if (!n.startsWith(suffix) || !n.endsWith('.json')) {
          continue;
        }
        try {
          const f: FailedMarker = JSON.parse(RestorePending.readJson(`${root}/${n}`)) as FailedMarker;
          const st: RestoreStatus = {
            kind: 'failed', at: f.at, applied: 0, removed: 0, settings: false,
            err: f.err, snapshotZip: f.snapshotZip,
          };
          if (st.at > best.at) {
            best = st;
          }
        } catch (e) {
          // 单个坏标记不阻断读取其余
        }
      }
    } catch (e) {
      return best;
    }
    return best;
  }

  /** 从恢复前快照解压，把 replaced/deleted 拷回、created 删除。 */
  private static async rollback(ctx: common.Context, data: JournalData,
    pass: string): Promise<void> {
    const dir: string = await Backup.extractSnapshot(ctx, data.snapshotZip, pass);
    try {
      const restoreRels: string[] = data.replaced.concat(data.deleted);
      for (let i = 0; i < restoreRels.length; i++) {
        const rel: string = restoreRels[i];
        const src: string = `${dir}/${rel}`;
        const dst: string = `${ctx.filesDir}/${rel}`;
        if (!fileIo.accessSync(src)) {
          plog('restore_rollback_missing', rel);
          continue;
        }
        const slash: number = dst.lastIndexOf('/');
        if (slash > 0) {
          RestorePending.ensureDir(dst.substring(0, slash));
        }
        fileIo.copyFileSync(src, dst);
      }
      for (let i = 0; i < data.created.length; i++) {
        const dst: string = `${ctx.filesDir}/${data.created[i]}`;
        if (fileIo.accessSync(dst)) {
          try {
            fileIo.unlinkSync(dst);
          } catch (e) {
            // 新建文件删不掉不阻断其余回滚
          }
        }
      }
      LocationStore.invalidate();
      Origin.invalidate('');
    } finally {
      RestorePending.rmTree(dir);
    }
  }

  /**
   * settings.json 导入 preferences：只写基础类型、剔除备份口令，整理水位归零。
   * lastBackupAt 取来源包 createdAt（包内快照值只作旧包缺失 createdAt 时的兜底）：
   * 恢复后的数据就是这份包在 createdAt 时刻的成功备份，不能伪造成 0（会误报“备份没成功”）。
   */
  private static importSettings(ctx: common.Context, settingsPath: string, pkgAt: number): void {
    const raw: string = fileIo.readTextSync(settingsPath);
    const doc: SettingsImportDoc = JSON.parse(raw) as SettingsImportDoc;
    const prefs: preferences.Preferences =
      preferences.getPreferencesSync(ctx, { name: STORE_NAME });
    const src: Record<string, Object> = doc.prefs === undefined ? {} : doc.prefs;
    const keys: string[] = Object.keys(src);
    for (let i = 0; i < keys.length; i++) {
      const k: string = keys[i];
      if (k === 'backupPassphrase') {
        continue;
      }
      const v: Object = src[k];
      if (typeof v === 'string') {
        prefs.putSync(k, v as string);
      } else if (typeof v === 'number') {
        prefs.putSync(k, v as number);
      } else if (typeof v === 'boolean') {
        prefs.putSync(k, v as boolean);
      }
    }
    const wmKeys: string[] = Object.keys(WATERMARK_RESET);
    for (let i = 0; i < wmKeys.length; i++) {
      prefs.putSync(wmKeys[i], WATERMARK_RESET[wmKeys[i]]);
    }
    const rawImported: Object | undefined = src['lastBackupAt'];
    const imported: number = typeof rawImported === 'number' && !Number.isNaN(rawImported as number)
      ? (rawImported as number) : 0;
    const restoredAt: number = pkgAt > 0 ? pkgAt : imported;
    if (restoredAt > 0) {
      prefs.putSync('lastBackupAt', restoredAt);
    }
    prefs.flush();
  }

  private static resetRuntimeFiles(ctx: common.Context): void {
    for (let i = 0; i < RUNTIME_RESET_FILES.length; i++) {
      const p: string = `${ctx.filesDir}/${RUNTIME_RESET_FILES[i]}`;
      try {
        if (fileIo.accessSync(p)) {
          fileIo.unlinkSync(p);
        }
      } catch (e) {
        // 删不掉不影响提交（下次运行自行覆盖）
      }
    }
  }

  private static isLegacyData(rel: string): boolean {
    return rel.startsWith('transcripts/') ||
      rel.startsWith('digest/') ||
      rel.startsWith('location/');
  }

  private static listLegacyFiles(ctx: common.Context): string[] {
    const out: string[] = [];
    for (let r = 0; r < LEGACY_ROOTS.length; r++) {
      const root: string = `${ctx.filesDir}/${LEGACY_ROOTS[r]}`;
      if (!fileIo.accessSync(root)) {
        continue;
      }
      let names: string[] = [];
      try {
        names = fileIo.listFileSync(root);
      } catch (e) {
        continue;
      }
      for (let i = 0; i < names.length; i++) {
        out.push(`${LEGACY_ROOTS[r]}/${names[i]}`);
      }
    }
    return out;
  }

  /**
   * 凭据 JSON 字段级合并（D4 保守策略，纯函数，便于 Python 镜像测试）。
   * overwrite=true 时整文件用包内值覆盖；否则：
   *   - 本机 JSON 损坏/为空 → 用包内；包内损坏 → 保留本机；
   *   - 递归：本机非空叶子优先，本机空字段用包内补，本机独有键保留；
   *   - 数组按整体叶子处理（本机非空数组保留，不做下标合并）。
   */
  static mergeSecretJson(localText: string, incomingText: string, overwrite: boolean): string {
    if (overwrite) {
      return incomingText;
    }
    let incoming: Object;
    try {
      incoming = JSON.parse(incomingText) as Object;
    } catch (e) {
      return localText;
    }
    let local: Object;
    try {
      local = JSON.parse(localText) as Object;
    } catch (e) {
      return incomingText;
    }
    if (RestorePending.isEmptyVal(local)) {
      return incomingText;
    }
    if (RestorePending.isEmptyVal(incoming)) {
      return localText;
    }
    return JSON.stringify(RestorePending.mergeDeep(local, incoming));
  }

  private static isPlainObject(v: Object): boolean {
    return typeof v === 'object' && v !== null && !Array.isArray(v);
  }

  private static isEmptyVal(v: Object): boolean {
    if (v === null || v === undefined) {
      return true;
    }
    if (typeof v === 'string') {
      return (`${v}`).trim() === '';
    }
    if (Array.isArray(v)) {
      return (v as Object[]).length === 0;
    }
    if (RestorePending.isPlainObject(v)) {
      return Object.keys(v as Record<string, Object>).length === 0;
    }
    return false;
  }

  private static mergeDeep(local: Object, incoming: Object): Object {
    if (RestorePending.isPlainObject(local) && RestorePending.isPlainObject(incoming)) {
      const lo: Record<string, Object> = local as Record<string, Object>;
      const io: Record<string, Object> = incoming as Record<string, Object>;
      const out: Record<string, Object> = {};
      const ioKeys: string[] = Object.keys(io);
      const loKeys: string[] = Object.keys(lo);
      const keys: string[] = ioKeys.slice();
      for (let i = 0; i < loKeys.length; i++) {
        if (keys.indexOf(loKeys[i]) < 0) {
          keys.push(loKeys[i]);
        }
      }
      for (let i = 0; i < keys.length; i++) {
        const k: string = keys[i];
        const inHas: boolean = ioKeys.indexOf(k) >= 0;
        const loHas: boolean = loKeys.indexOf(k) >= 0;
        if (inHas && loHas) {
          out[k] = RestorePending.mergeDeep(lo[k], io[k]);
        } else if (loHas) {
          out[k] = lo[k];
        } else {
          out[k] = io[k];
        }
      }
      return out;
    }
    // 叶子/数组：本机非空保留，否则用包内。
    return RestorePending.isEmptyVal(local) ? incoming : local;
  }
}

interface SettingsImportDoc {
  app?: string;
  kind?: string;
  scope?: string;
  exportedAt?: number;
  prefs?: Record<string, Object>;
}
