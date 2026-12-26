/**
 * P2 增量备份：以"最近一次全量包"为基准，按文件 sha256 做文件级 diff。
 *
 * 与原版 IncrementalBackup 的差别：原版数据在 SQLite 里，所以做页级 diff（4096 字节一页）；
 * 鸿蒙版的数据是 transcripts/*.jsonl、digest/*、location/* 这些文本文件，页级无意义，
 * 按文件粒度比 sha 才是对的粒度。
 *
 * 三条硬规矩：
 * 1. 增量包自己也要能校验：manifest 里放的是**全量清单**（每个文件的 sha），
 *    恢复方合成后逐文件比对，任何一个对不上就整体中止，不做半个恢复。
 * 2. 基准只认全量包，且 7 天内有效（对齐原版）。增量包不更新基准，避免链式依赖。
 * 3. 只有增量明显小于全量（≤ 一半）才用增量，否则老老实实出全量——小包换不来风险。
 */
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

export interface DeltaFile {
  path: string;
  size: number;
  sha256: string;
}

/** 基准记录：最近一次全量包的清单（不含文件本体，本体在远端 history/ 里） */
export interface BaseRecord {
  name: string;
  bytes: number;
  createdAt: number;
  files: DeltaFile[];
  /** 最近一次成功备份（可能是增量包）的快照清单：用来判断"跟上次备份比，到底有没有新变化" */
  lastSnap?: DeltaFile[];
  /** 最近一次成功备份的包名，只用于日志与排查 */
  lastName?: string;
  /** 基准全量包是否为口令加密包：加密域变化（明文↔加密、敏感文件集合不同）时禁止走增量，避免 diff 把密钥误判为删除 */
  encrypted?: boolean;
}

export interface DeltaPlan {
  /** 是否可以出增量包 */
  usable: boolean;
  baseName: string;
  /** 需要进包的文件相对路径 */
  changed: string[];
  /** 基准里有、现在没有的文件（恢复时要删掉） */
  deleted: string[];
  /** 变更文件总字节 */
  changedBytes: number;
  /** 不可用的原因，或可用的依据，直接进日志 */
  reason: string;
}

/** 基准有效期：7 天（原版同口径） */
const BASE_TTL_MS: number = 7 * 24 * 3600 * 1000;

export class BackupDelta {
  private static basePath(ctx: common.Context): string {
    return `${ctx.filesDir}/backups/base.json`;
  }

  static loadBase(ctx: common.Context): BaseRecord | undefined {
    const p: string = BackupDelta.basePath(ctx);
    try {
      if (!fileIo.accessSync(p)) {
        return undefined;
      }
      if (fileIo.statSync(p).size <= 2) {
        return undefined;
      }
      const s: string = BackupDelta.readText(p);
      const rec: BaseRecord = JSON.parse(s) as BaseRecord;
      if (rec.name === undefined || rec.name === '' || rec.files === undefined) {
        return undefined;
      }
      return rec;
    } catch (e) {
      log('delta_base_load_error', `${e}`);
      return undefined;
    }
  }

  static saveBase(ctx: common.Context, rec: BaseRecord): void {
    try {
      const p: string = BackupDelta.basePath(ctx);
      const dir: string = `${ctx.filesDir}/backups`;
      if (!fileIo.accessSync(dir)) {
        fileIo.mkdirSync(dir, true);
      }
      BackupDelta.writeText(p, JSON.stringify(rec));
      log('delta_base_saved', `${rec.name}:${rec.files.length}`);
    } catch (e) {
      log('delta_base_save_error', `${e}`);
    }
  }

  /** 基准能不能用：存在、没过 7 天、有文件清单。 */
  static baseUsable(base: BaseRecord | undefined, now: number): boolean {
    if (base === undefined) {
      return false;
    }
    if (base.files === undefined || base.files.length === 0) {
      return false;
    }
    const age: number = now - base.createdAt;
    return age >= 0 && age < BASE_TTL_MS;
  }

  /** 算这次相对基准要传哪些、要删哪些。纯比对，不碰磁盘。
 * fullRawBytes 是这次全量清单的**原始**字节数（未压缩）。文本类 jsonl 压 8 倍左右，
 * 所以要求 changed*8 <= 全量原始字节，才保证增量包真的比全量包小——不能只看文件个数。 */
  static plan(files: DeltaFile[], base: BaseRecord, fullRawBytes: number): DeltaPlan {
    const out: DeltaPlan = {
      usable: false, baseName: base.name, changed: [], deleted: [], changedBytes: 0, reason: '',
    };
    const oldSha: Map<string, string> = new Map<string, string>();
    for (let i = 0; i < base.files.length; i++) {
      oldSha.set(base.files[i].path, base.files[i].sha256);
    }
    const nowPath: Set<string> = new Set<string>();
    for (let i = 0; i < files.length; i++) {
      const f: DeltaFile = files[i];
      nowPath.add(f.path);
      const old: string | undefined = oldSha.get(f.path);
      if (old === undefined || old !== f.sha256) {
        out.changed.push(f.path);
        out.changedBytes += f.size;
      }
    }
    for (let i = 0; i < base.files.length; i++) {
      if (!nowPath.has(base.files[i].path)) {
        out.deleted.push(base.files[i].path);
      }
    }
    // 换来的包不比全量明显小，就别折腾：文本大约压 8 倍
    if (out.changedBytes * 8 > fullRawBytes) {
      out.reason = `changed=${out.changedBytes} too close to full=${fullRawBytes}`;
      return out;
    }
    out.usable = true;
    out.reason = `changed=${out.changed.length}files/${out.changedBytes}B, deleted=${out.deleted.length}`;
    return out;
  }

  /**
   * 当前清单跟"上次成功备份的快照"比，是不是一模一样。
   * 判"要不要再备一次"要用它，而不是跟基准包比——基准包可能是几天前的全量，
   * 只要数据相对它变过，就永远不等于它，于是每点一次备份都会重复打出一个内容相同的包。
   */
  static sameAsSnap(files: DeltaFile[], snap: DeltaFile[] | undefined): boolean {
    if (snap === undefined || snap.length === 0) {
      return false;
    }
    if (files.length !== snap.length) {
      return false;
    }
    const m: Map<string, string> = new Map<string, string>();
    for (let i = 0; i < snap.length; i++) {
      m.set(snap[i].path, snap[i].sha256);
    }
    for (let i = 0; i < files.length; i++) {
      if (m.get(files[i].path) !== files[i].sha256) {
        return false;
      }
    }
    return true;
  }

  /** 增量包成功之后，把"上次备份快照"推进到这一次（基准包本身不动）。 */
  static touchLast(ctx: common.Context, name: string, files: DeltaFile[]): void {
    const b: BaseRecord | undefined = BackupDelta.loadBase(ctx);
    if (b === undefined) {
      return;
    }
    b.lastName = name;
    b.lastSnap = files;
    BackupDelta.saveBase(ctx, b);
    log('delta_last_touched', `${name}:${files.length}`);
  }

  /** 复制变更文件到增量 staging，保持相对路径。 */
  static stageChanged(srcRoot: string, dstRoot: string, paths: string[]): number {
    let copied: number = 0;
    for (let i = 0; i < paths.length; i++) {
      const rel: string = paths[i];
      const src: string = `${srcRoot}/${rel}`;
      const dst: string = `${dstRoot}/${rel}`;
      if (!fileIo.accessSync(src)) {
        continue;
      }
      const slash: number = dst.lastIndexOf('/');
      if (slash > 0) {
        BackupDelta.ensureDir(dst.substring(0, slash));
      }
      fileIo.copyFileSync(src, dst);
      copied++;
    }
    return copied;
  }

  static ensureDir(dir: string): void {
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

  static writeText(path: string, text: string): void {
    const f: fileIo.File = fileIo.openSync(path,
      fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
    fileIo.writeSync(f.fd, text);
    fileIo.closeSync(f);
  }

  /** 逐字节转字符串：不用 spread（几十万字节会把参数栈撑爆）。 */
  static decode(buf: ArrayBuffer): string {
    const bytes: Uint8Array = new Uint8Array(buf);
    let out: string = '';
    for (let i = 0; i < bytes.length; i++) {
      out += String.fromCharCode(bytes[i]);
    }
    return out;
  }

  static readText(path: string): string {
    if (!fileIo.accessSync(path)) {
      return '';
    }
    // 写入端是 writeSync(string)=UTF-8，读取必须对称按 UTF-8，否则中文路径双重编码
    return fileIo.readTextSync(path);
  }

  /** 恢复时把"基准 + 增量"合成一份：先拷基准，再用增量覆盖，再按 deleted 删掉。 */
  static merge(baseRoot: string, deltaRoot: string, changed: string[], deleted: string[], outRoot: string): number {
    let n: number = 0;
    if (fileIo.accessSync(baseRoot)) {
      n = BackupDelta.copyTree(baseRoot, outRoot);
    }
    for (let i = 0; i < changed.length; i++) {
      const src: string = `${deltaRoot}/${changed[i]}`;
      const dst: string = `${outRoot}/${changed[i]}`;
      if (!fileIo.accessSync(src)) {
        continue;
      }
      const slash: number = dst.lastIndexOf('/');
      if (slash > 0) {
        BackupDelta.ensureDir(dst.substring(0, slash));
      }
      fileIo.copyFileSync(src, dst);
      n++;
    }
    for (let i = 0; i < deleted.length; i++) {
      const p: string = `${outRoot}/${deleted[i]}`;
      if (fileIo.accessSync(p)) {
        fileIo.unlinkSync(p);
      }
    }
    return n;
  }

  private static copyTree(src: string, dst: string): number {
    BackupDelta.ensureDir(dst);
    let n: number = 0;
    const names: string[] = fileIo.listFileSync(src);
    for (let i = 0; i < names.length; i++) {
      const s: string = `${src}/${names[i]}`;
      const d: string = `${dst}/${names[i]}`;
      if (fileIo.statSync(s).isDirectory()) {
        n += BackupDelta.copyTree(s, d);
      } else {
        fileIo.copyFileSync(s, d);
        n++;
      }
    }
    return n;
  }
}
