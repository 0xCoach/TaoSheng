/**
 * P1 备份历史 / 按日恢复。
 * 设计要点（第一性原理）：
 * 1. 历史 = 索引 + 包体。坚果云 WebDAV 的 PROPFIND 在 HarmonyOS http 里没有合法 method，
 *    所以索引自己维护：每次上传成功把记录追加进 history/index.jsonl 并同步到远端；
 *    「列历史」= 读索引，「下载」= 按名字 GET 那一个包。
 * 2. 恢复必须先自动备份当前数据（run()），再动文件；只回写 transcripts/ digest/ location/，
 *    音频不备份也不恢复，所以恢复不会破坏现存音频段。
 * 3. 每个文件按 manifest 的 sha256 校验通过才覆盖，校验不过的整体中止，不做半个恢复。
 */
import { fileIo } from '@kit.CoreFileKit';
import { zlib } from '@kit.BasicServicesKit';
import { cryptoFramework } from '@kit.CryptoArchitectureKit';
import { common } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Nutstore } from './Nutstore';
import { Backup } from './Backup';
import { BackupDelta } from './BackupDelta';
import { BackupCrypto } from './BackupCrypto';
import { AppFlags } from './Settings';
import { BackupScope, BACKUP_SCOPE_VERSION } from './BackupScope';
import { RestorePending } from './RestorePending';
import { OrigRestore, OrigProbe, ConvertResult } from './OrigRestore';
import { Slicer } from './Coop';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';
/** sha256Of 分块大小：与 Backup.manifestOf 同口径，不整文件入堆。 */
const HASH_CHUNK_BYTES: number = 1024 * 1024;

function hlog(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

/** 异常转一句人话：优先 message（“口令不对”“这份备份加了密，请输入口令”），没有 message 才退回 code。 */
function errText(e: BusinessError): string {
  if (e !== undefined && e !== null) {
    const msg: string = e.message === undefined || e.message === null ? '' : `${e.message}`;
    if (msg !== '') {
      return msg;
    }
    if (e.code !== undefined && e.code !== null) {
      return `${e.code}`;
    }
  }
  return `${e}`;
}

function hpad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

/** resound-full-2026-12-13-1544-09911-uuid8.zip → 时间戳（yyyy-MM-dd-HHmm-SSmmm）。
 *  增量包 resound-inc- 同格式，时间戳规则一致，否则历史列表里增量包会排到最后。 */
function nameStamp(name: string): number {
  const m: RegExpMatchArray | null =
    name.match(/resound-(?:full|inc)-(\d{4})-(\d{2})-(\d{2})-(\d{2})(\d{2})-(\d{2})(\d{3})/);
  if (m === null) {
    return 0;
  }
  const d: Date = new Date(parseInt(m[1], 10), parseInt(m[2], 10) - 1, parseInt(m[3], 10),
    parseInt(m[4], 10), parseInt(m[5], 10), parseInt(m[6], 10), parseInt(m[7], 10));
  return d.getTime();
}

export interface BackupEntry {
  name: string;
  bytes: number;
  at: number;
  local: boolean;
}

export interface InspectResult {
  ok: boolean;
  createdAt: number;
  files: number;
  bytes: number;
  lines: string[];
  err: string;
  /** 是不是增量包（恢复时需要基准包） */
  incremental: boolean;
  baseName: string;
  /** 包里是否带邮箱/自定义模型等凭据（仅加密包才可能有）。 */
  hasSecrets: boolean;
  /** 是不是加密包（决定恢复时是否要走恢复口令输入）。原版 bundle 内层加密也置 true。 */
  encrypted: boolean;
  /** 是不是原版涛声（安卓）导出的备份：bundle / full，空串=鸿蒙原生包。 */
  originalKind?: string;
}

export interface RestoreResult {
  ok: boolean;
  restored: number;
  verified: number;
  autoBackup: string;
  err: string;
  /** 原版备份转换摘要（导入了多少原话/事件/待办等）。 */
  summary?: string;
  /** D3：已暂存并等待重启后在启动早期提交，当前未覆盖业务文件。 */
  staged?: boolean;
  needRestart?: boolean;
}

interface ManifestFileLite {
  path: string;
  size: number;
  sha256: string;
}

interface ManifestLite {
  createdAt: number;
  files: ManifestFileLite[];
  format?: number;
  baseName?: string;
  changed?: string[];
  deleted?: string[];
  scope?: string;
  encrypted?: boolean;
  hasSecrets?: boolean;
}

interface IndexLine {
  name: string;
  bytes: number;
  at: number;
  remote: boolean;
}

interface PlainPkg {
  plain: string;
  enc: boolean;
}

export class BackupHistory {
  private static indexPath(ctx: common.Context): string {
    return `${ctx.filesDir}/backups/index.jsonl`;
  }

  private static readText(path: string): string {
    if (!fileIo.accessSync(path)) {
      return '';
    }
    // 索引里会带备份条目名/备注，必须 UTF-8 解码，否则中文双重编码
    return fileIo.readTextSync(path);
  }

  private static writeText(path: string, text: string): void {
    const f: fileIo.File = fileIo.openSync(path,
      fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
    fileIo.writeSync(f.fd, text);
    fileIo.closeSync(f);
  }

  static listLocal(ctx: common.Context): BackupEntry[] {
    const dir: string = `${ctx.filesDir}/backups`;
    const out: BackupEntry[] = [];
    if (!fileIo.accessSync(dir)) {
      return out;
    }
    let names: string[] = [];
    try {
      names = fileIo.listFileSync(dir);
    } catch (e) {
      return out;
    }
    for (let i = 0; i < names.length; i++) {
      const n: string = names[i];
      if (!n.endsWith('.zip') && !n.endsWith('.zip.enc')) {
        continue;
      }
      let sz: number = 0;
      try {
        sz = fileIo.statSync(`${dir}/${n}`).size;
      } catch (e) {
      }
      out.push({ name: n, bytes: sz, at: nameStamp(n), local: true });
    }
    out.sort((a: BackupEntry, b: BackupEntry) => b.at - a.at);
    return out;
  }

  static readIndex(ctx: common.Context): BackupEntry[] {
    const text: string = BackupHistory.readText(BackupHistory.indexPath(ctx));
    const out: BackupEntry[] = [];
    const lines: string[] = text.split('\n');
    for (let i = 0; i < lines.length; i++) {
      const s: string = lines[i].trim();
      if (s === '') {
        continue;
      }
      try {
        const rec: IndexLine = JSON.parse(s) as IndexLine;
        if (rec.name !== undefined && rec.name !== '') {
          out.push({ name: rec.name, bytes: rec.bytes, at: rec.at, local: false });
        }
      } catch (e) {
      }
    }
    out.sort((a: BackupEntry, b: BackupEntry) => b.at - a.at);
    return out;
  }

  /** 上传成功后登记一条，并把索引推到远端。 */
  static async record(ctx: common.Context, name: string, bytes: number): Promise<void> {
    const rec: IndexLine = { name: name, bytes: bytes, at: nameStamp(name), remote: true };
    let body: string = '';
    const old: string = BackupHistory.readText(BackupHistory.indexPath(ctx));
    body = old;
    if (body !== '' && !body.endsWith('\n')) {
      body += '\n';
    }
    body += `${JSON.stringify(rec)}\n`;
    BackupHistory.writeText(BackupHistory.indexPath(ctx), body);
    const r = await Nutstore.putBackup('history/index.jsonl', body);
    hlog('backup_index_put', `${r.code}`);
  }

  /** 远端索引拉回来覆盖本地索引（远端更新时以远端为准）。 */
  static async pullIndex(ctx: common.Context): Promise<number> {
    const text: string = await Nutstore.getBackupText('history/index.jsonl');
    if (text === null || text === '') {
      return 0;
    }
    let n: number = 0;
    const lines: string[] = text.split('\n');
    for (let i = 0; i < lines.length; i++) {
      if (lines[i].trim() !== '') {
        n++;
      }
    }
    if (n > 0) {
      BackupHistory.writeText(BackupHistory.indexPath(ctx), text);
    }
    hlog('backup_index_pull', n);
    return n;
  }

  /** 把系统选择器挑中的 URI 复制进应用私有目录，返回本地路径（供 inspect/restore 复用同一链路）。 */
  static async copyPickedToLocal(ctx: common.Context, uri: string): Promise<string> {
    const dst: string = `${ctx.filesDir}/tmp-picked-backup.zip`;
    try {
      fileIo.copyFileSync(uri, dst);
    } catch (e) {
      // 兜底：copyFileSync 不接受该 URI 形态时，openSync 直接读 URI 写本地。
      const src: fileIo.File = fileIo.openSync(uri, fileIo.OpenMode.READ_ONLY);
      const st: fileIo.Stat = fileIo.statSync(uri);
      const buf: ArrayBuffer = new ArrayBuffer(st.size);
      fileIo.readSync(src.fd, buf);
      fileIo.closeSync(src.fd);
      const w: fileIo.File = fileIo.openSync(dst,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(w.fd, buf);
      fileIo.closeSync(w.fd);
    }
    return dst;
  }

  /** 本地没有就从远端拉下来，返回本地 zip 路径。 */
  static async fetch(ctx: common.Context, name: string): Promise<string> {
    const dir: string = `${ctx.filesDir}/backups`;
    if (!fileIo.accessSync(dir)) {
      fileIo.mkdirSync(dir, true);
    }
    const p: string = `${dir}/${name}`;
    if (fileIo.accessSync(p)) {
      return p;
    }
    const r = await Nutstore.getBackupFile(`history/${name}`, p);
    if (!r.ok) {
      return '';
    }
    return p;
  }

  /** 加密包先解密成临时明文 zip；明文包原样返回。口令候选 = 存储口令 + 本次输入。 */
  static preparePlain(ctx: common.Context, pkgPath: string, supplied: string): PlainPkg {
    if (!BackupCrypto.isEncrypted(pkgPath)) {
      return { plain: pkgPath, enc: false };
    }
    const tmpZip: string = `${ctx.filesDir}/tmp-restore-plain.zip`;
    BackupCrypto.decryptAny(pkgPath, tmpZip, AppFlags.backupPassphrase, supplied);
    return { plain: tmpZip, enc: true };
  }

  static async inspect(ctx: common.Context, zipPath: string): Promise<InspectResult> {
    const out: InspectResult = {
      ok: false, createdAt: 0, files: 0, bytes: 0, lines: [], err: '', incremental: false, baseName: '',
      hasSecrets: false, encrypted: false,
    };
    const tmp: string = `${ctx.filesDir}/tmp-inspect`;
    try {
      if (fileIo.accessSync(tmp)) {
        fileIo.rmdirSync(tmp);
      }
      fileIo.mkdirSync(tmp, true);
      const opt: zlib.Options = {
        level: zlib.CompressLevel.COMPRESS_LEVEL_DEFAULT_COMPRESSION,
        memLevel: zlib.MemLevel.MEM_LEVEL_DEFAULT,
        strategy: zlib.CompressStrategy.COMPRESS_STRATEGY_DEFAULT_STRATEGY,
      };
      const plainPkg: PlainPkg = BackupHistory.preparePlain(ctx, zipPath, '');
      await zlib.decompressFile(plainPkg.plain, tmp, opt);
      // 原版涛声（安卓）备份：按天分卷 bundle 或旧版单库 full zip，先识别再决定预览内容
      const probe: OrigProbe = OrigRestore.probeOuter(tmp);
      if (probe.original) {
        out.createdAt = probe.createdAt;
        if (out.createdAt === 0 && probe.kind === 'bundle') {
          // 加密分卷的状态清单要口令才能解，预览时间先取原版导出文件名里的日期（resound-YYYY-MM-DD.zip）。
          const slash: number = zipPath.lastIndexOf('/');
          const base: string = slash >= 0 ? zipPath.substring(slash + 1) : zipPath;
          const dm: RegExpMatchArray | null = base.match(/(\d{4})-(\d{2})-(\d{2})/);
          if (dm !== null) {
            out.createdAt = new Date(Number(dm[1]), Number(dm[2]) - 1, Number(dm[3]), 12, 0, 0).getTime();
          }
        }
        out.files = probe.files;
        out.bytes = probe.bytes;
        out.lines = probe.lines;
        out.hasSecrets = true;
        out.encrypted = probe.encrypted || plainPkg.enc;
        out.originalKind = probe.kind;
        out.ok = true;
        hlog('backup_inspect_orig', `${probe.kind}:${probe.files}:${out.encrypted ? 1 : 0}`);
        return out;
      }
      const mfPath: string = `${tmp}/manifest.json`;
      if (!fileIo.accessSync(mfPath)) {
        out.err = '包里没有 manifest.json';
        return out;
      }
      const mf: ManifestLite = JSON.parse(BackupHistory.readText(mfPath)) as ManifestLite;
      out.createdAt = mf.createdAt;
      out.files = mf.files.length;
      out.incremental = mf.format === 2;
      out.baseName = mf.baseName === undefined ? '' : mf.baseName;
      out.hasSecrets = mf.hasSecrets === true;
      out.encrypted = BackupCrypto.isEncrypted(zipPath);
      let bytes: number = 0;
      const lines: string[] = [];
      if (out.incremental) {
        const changed: string[] = mf.changed === undefined ? [] : mf.changed;
        const deleted: string[] = mf.deleted === undefined ? [] : mf.deleted;
        lines.push(`增量包 · 相对 ${out.baseName}`);
        lines.push(`变了 ${changed.length} 个文件 · 删了 ${deleted.length} 个`);
      }
      for (let i = 0; i < mf.files.length; i++) {
        bytes += mf.files[i].size;
        if (i < 6) {
          lines.push(`${mf.files[i].path} · ${Math.max(1, Math.round(mf.files[i].size / 1024))} KB`);
        }
      }
      out.bytes = bytes;
      out.lines = lines;
      out.ok = true;
      hlog('backup_inspect', `${out.files}:${bytes}`);
      return out;
    } catch (e) {
      const err = e as BusinessError;
      out.err = errText(err);
      hlog('backup_inspect_error', out.err);
      return out;
    }
  }

  private static sha256Of(path: string): string {
    const st = fileIo.statSync(path);
    // 与 Backup.manifestOf 同口径：0 字节直接返回 SHA-256("")，不把空入参交给 crypto。
    if (st.size === 0) {
      return 'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855';
    }
    // #263：分块读 + 分块喂（1MB），不按文件大小一次分配整块堆内存
    const chunk: ArrayBuffer = new ArrayBuffer(HASH_CHUNK_BYTES);
    const view: Uint8Array = new Uint8Array(chunk);
    const md = cryptoFramework.createMd('SHA256');
    const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
    try {
      let done: number = 0;
      while (done < st.size) {
        const want: number = Math.min(HASH_CHUNK_BYTES, st.size - done);
        const got: number = fileIo.readSync(f.fd, chunk, { offset: done, length: want });
        if (got <= 0) {
          break;
        }
        md.updateSync({ data: view.subarray(0, got) });
        done += got;
      }
    } finally {
      fileIo.closeSync(f);
    }
    const dg = md.digestSync();
    const arr: Uint8Array = dg.data;
    let hex: string = '';
    for (let i = 0; i < arr.length; i++) {
      const h: string = arr[i].toString(16);
      hex += h.length === 1 ? `0${h}` : h;
    }
    return hex;
  }

  static async restore(ctx: common.Context, zipPath: string, supplied: string = '',
    replaceSecrets: boolean = false): Promise<RestoreResult> {
    const out: RestoreResult = { ok: false, restored: 0, verified: 0, autoBackup: '', err: '' };
    const tmp: string = `${ctx.filesDir}/tmp-restore`;
    const tmpBase: string = `${ctx.filesDir}/tmp-restore-base`;
    const tmpMerged: string = `${ctx.filesDir}/tmp-restore-merged`;
    try {
      // D2：恢复前强制本地快照并逐文件校验；快照失败直接中止，绝不带风险覆盖本机。
      // 不再调用会尝试联网上传/走增量索引的 Backup.run（网络失败旧逻辑只记日志仍继续覆盖）。
      const snapPass: string = AppFlags.backupPassphrase;
      const snap = await Backup.localSnapshot(ctx, snapPass);
      out.autoBackup = snap.zipPath;
      if (!snap.ok || snap.zipPath === '') {
        out.err = `恢复前快照失败，已中止（本机数据未改动）：${snap.err}`;
        hlog('restore_snapshot_abort', snap.err);
        return out;
      }
      hlog('restore_snapshot_ready', `${snap.files}:${snap.zipPath}`);

      const opt: zlib.Options = {
        level: zlib.CompressLevel.COMPRESS_LEVEL_DEFAULT_COMPRESSION,
        memLevel: zlib.MemLevel.MEM_LEVEL_DEFAULT,
        strategy: zlib.CompressStrategy.COMPRESS_STRATEGY_DEFAULT_STRATEGY,
      };
      if (fileIo.accessSync(tmp)) {
        fileIo.rmdirSync(tmp);
      }
      fileIo.mkdirSync(tmp, true);
      const mainPlain: PlainPkg = BackupHistory.preparePlain(ctx, zipPath, supplied);
      await zlib.decompressFile(mainPlain.plain, tmp, opt);

      // 原版涛声（安卓）备份：转换成本机原生数据树后走同一套两阶段暂存/重启提交
      const origProbe: OrigProbe = OrigRestore.probeOuter(tmp);
      if (origProbe.original) {
        const nativeDir: string = `${ctx.filesDir}/tmp-orig-native`;
        const workDir: string = `${ctx.filesDir}/tmp-orig-work`;
        const conv: ConvertResult = await OrigRestore.convert(ctx, tmp, supplied, workDir, nativeDir);
        if (!conv.ok) {
          out.err = conv.err;
          hlog('restore_orig_convert_error', conv.err);
          return out;
        }
        // 与普通包恢复同口径：暂存前逐文件校验 sha256，避免把半成品带进 pending 树。
        const nmp: string = `${nativeDir}/manifest.json`;
        if (!fileIo.accessSync(nmp)) {
          out.err = '原版备份转换后缺少 manifest.json';
          return out;
        }
        const nmf: ManifestLite = JSON.parse(BackupHistory.readText(nmp)) as ManifestLite;
        let verifiedN: number = 0;
        const origSlicer: Slicer = new Slicer();
        for (let i = 0; i < nmf.files.length; i++) {
          const f: ManifestFileLite = nmf.files[i];
          if (!BackupScope.isSafeRelPath(f.path)) {
            continue;
          }
          const src: string = `${nativeDir}/${f.path}`;
          if (!fileIo.accessSync(src)) {
            out.err = `原版备份转换缺文件：${f.path}`;
            return out;
          }
          if (BackupHistory.sha256Of(src) !== f.sha256) {
            out.err = `原版备份转换校验失败：${f.path}`;
            return out;
          }
          verifiedN++;
          await origSlicer.step();
        }
        const hasOrigSettings: boolean = fileIo.accessSync(`${nativeDir}/settings.json`);
        RestorePending.stage(ctx, nativeDir, snap.zipPath, snapPass !== '', true,
          replaceSecrets, verifiedN, hasOrigSettings);
        out.ok = true;
        out.staged = true;
        out.needRestart = true;
        out.verified = verifiedN;
        out.summary = conv.summary;
        hlog('restore_orig_staged', `${conv.kind}:${conv.files}:${conv.transcripts}:${conv.events}:${conv.items}`);
        return out;
      }

      const mfPath: string = `${tmp}/manifest.json`;
      if (!fileIo.accessSync(mfPath)) {
        out.err = '包里没有 manifest.json';
        return out;
      }
      const mf: ManifestLite = JSON.parse(BackupHistory.readText(mfPath)) as ManifestLite;
      const format: number = mf.format === undefined ? 1 : mf.format;

      let root: string = tmp;
      if (format === 2) {
        // 增量包：先拿基准，再合成，再校验。基准丢了就不硬凑。
        const baseName: string = mf.baseName === undefined ? '' : mf.baseName;
        if (baseName === '') {
          out.err = '增量包没写基准包名，无法恢复';
          return out;
        }
        const baseZip: string = await BackupHistory.fetch(ctx, baseName);
        hlog('restore_delta_base', `${baseName}:${baseZip === '' ? 0 : 1}`);
        if (baseZip === '') {
          out.err = `这份增量对应的完整备份找不到了（${baseName}）`;
          return out;
        }
        if (fileIo.accessSync(tmpBase)) {
          fileIo.rmdirSync(tmpBase);
        }
        fileIo.mkdirSync(tmpBase, true);
        const basePlain: PlainPkg = BackupHistory.preparePlain(ctx, baseZip, supplied);
        await zlib.decompressFile(basePlain.plain, tmpBase, opt);
        const baseMfPath: string = `${tmpBase}/manifest.json`;
        if (!fileIo.accessSync(baseMfPath)) {
          out.err = `基准包 ${baseName} 已损坏（无 manifest）`;
          return out;
        }
        const baseMf: ManifestLite = JSON.parse(BackupHistory.readText(baseMfPath)) as ManifestLite;
        if (baseMf.format !== undefined && baseMf.format === 2) {
          out.err = `基准包 ${baseName} 本身是增量包，不能当基准`;
          return out;
        }
        if (fileIo.accessSync(tmpMerged)) {
          fileIo.rmdirSync(tmpMerged);
        }
        const changed: string[] = mf.changed === undefined ? [] : mf.changed;
        const deleted: string[] = mf.deleted === undefined ? [] : mf.deleted;
        const merged: number = BackupDelta.merge(tmpBase, tmp, changed, deleted, tmpMerged);
        hlog('restore_delta_merged', `${merged}/${changed.length}/${deleted.length}`);
        root = tmpMerged;
      }

      // 先整体校验，全部通过才暂存。v2（all-files-v2）校验全部受管文件；
      // 旧 format1 包只有三目录，仍按 keepable 过滤，避免老包清单缺新模块而误判。
      const isV2: boolean = mf.scope === BACKUP_SCOPE_VERSION;
      const todo: ManifestFileLite[] = [];
      const slicer: Slicer = new Slicer();
      for (let i = 0; i < mf.files.length; i++) {
        const f: ManifestFileLite = mf.files[i];
        if (!BackupScope.isSafeRelPath(f.path)) {
          continue;
        }
        if (!isV2 && !BackupHistory.keepable(f.path)) {
          continue;
        }
        const src: string = `${root}/${f.path}`;
        if (!fileIo.accessSync(src)) {
          out.err = `包内缺文件：${f.path}`;
          return out;
        }
        const hex: string = BackupHistory.sha256Of(src);
        if (hex !== f.sha256) {
          out.err = `校验失败：${f.path}`;
          return out;
        }
        out.verified++;
        todo.push(f);
        // #263：逐文件校验也按时间片让出（恢复全程不再一次占住 UI 线程数秒）
        await slicer.step();
      }

      // D3：校验与快照通过后，只把合并好的文件树暂存到 before-restore/pending-tree，
      // 不在 App 运行中覆盖 filesDir（避免内存 store/worker 回写）。真正应用发生在下次
      // 进程启动、EntryAbility 数据初始化前的 RestorePending.applyAtStartup。
      let hasSettings: boolean = false;
      for (let i = 0; i < mf.files.length; i++) {
        if (mf.files[i].path === 'settings.json') {
          hasSettings = true;
          break;
        }
      }
      RestorePending.stage(ctx, root, snap.zipPath, snapPass !== '', isV2,
        replaceSecrets, todo.length, hasSettings);
      out.ok = true;
      out.staged = true;
      out.needRestart = true;
      out.verified = todo.length;
      hlog('restore_staged', `${todo.length}:${isV2 ? 'v2' : 'legacy'}`);
      return out;
    } catch (e) {
      const err = e as BusinessError;
      out.err = errText(err);
      hlog('restore_error', out.err);
      return out;
    } finally {
      BackupHistory.cleanTmp(tmpBase);
      BackupHistory.cleanTmp(tmpMerged);
      BackupHistory.cleanTmp(`${ctx.filesDir}/tmp-orig-native`);
      BackupHistory.cleanTmp(`${ctx.filesDir}/tmp-orig-work`);
      try {
        const plainZip: string = `${ctx.filesDir}/tmp-restore-plain.zip`;
        if (fileIo.accessSync(plainZip)) {
          fileIo.unlinkSync(plainZip);
        }
      } catch (e) {
        // 临时明文包删不掉不影响已完成的恢复
      }
    }
  }

  /** 只有这三类目录参与备份/恢复；音频段不在这里面。 */
  private static keepable(p: string): boolean {
    return p.startsWith('transcripts/') || p.startsWith('digest/') || p.startsWith('location/');
  }

  private static cleanTmp(dir: string): void {
    try {
      if (fileIo.accessSync(dir)) {
        fileIo.rmdirSync(dir);
      }
    } catch (e) {
      // 清不掉不影响已完成的恢复
    }
  }

  static human(bytes: number): string {
    if (bytes < 1024) {
      return `${bytes} B`;
    }
    if (bytes < 1024 * 1024) {
      return `${(bytes / 1024).toFixed(1)} KB`;
    }
    return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
  }

  static stamp(ms: number): string {
    if (ms <= 0) {
      return '时间未知';
    }
    const d: Date = new Date(ms);
    return `${d.getFullYear()}-${hpad2(d.getMonth() + 1)}-${hpad2(d.getDate())} ${hpad2(d.getHours())}:${hpad2(d.getMinutes())}`;
  }
}
