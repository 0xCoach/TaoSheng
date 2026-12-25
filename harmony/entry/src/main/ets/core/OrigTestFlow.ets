/**
 * 仅用于真机自测：从本机 HTTP 服务拉取原版备份样本，调用与数据页完全相同的
 * BackupHistory.inspect() + BackupHistory.restore() 链路，并写 JSON 报告。
 * 通过启动参数 --ps origflow <url> [--ps origreplace 1] 触发，不改变正常使用路径。
 */
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { http } from '@kit.NetworkKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { BackupHistory, InspectResult, RestoreResult } from './BackupHistory';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function ensureDir(dir: string): void {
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

function writeText(path: string, body: string): void {
  const f: fileIo.File = fileIo.openSync(path,
    fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
  try {
    fileIo.writeSync(f.fd, body);
  } finally {
    fileIo.closeSync(f);
  }
}

export class OrigTestFlow {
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
        OrigTestFlow.rmTree(p);
      } else {
        try {
          fileIo.unlinkSync(p);
        } catch (e) {
          // ignore
        }
      }
    }
    try {
      fileIo.rmdirSync(dir);
    } catch (e) {
      // ignore
    }
  }

  private static rmPath(p: string): void {
    try {
      if (!fileIo.accessSync(p)) {
        return;
      }
      if (fileIo.statSync(p).isDirectory()) {
        OrigTestFlow.rmTree(p);
      } else {
        fileIo.unlinkSync(p);
      }
    } catch (e) {
      // ignore
    }
  }

  /** 自测收尾：清掉测试输入/报告/临时快照/临时数据库，不碰任何现网业务数据。 */
  static cleanup(ctx: common.Context): void {
    const f: string = ctx.filesDir;
    const targets: string[] = [
      `${f}/export/origtest`,
      `${f}/export/origtest_report.json`,
      `${f}/export/origflow_report.json`,
      `${f}/export/origflow_input.zip`,
      `${f}/export/origtest_in.zip`,
      `${f}/export/origflow_in`,
      `${f}/tmp-inspect`,
      `${f}/tmp-restore`,
      `${f}/tmp-restore-base`,
      `${f}/tmp-restore-merged`,
      `${f}/tmp-restore-plain.zip`,
      `${f}/tmp-orig-native`,
      `${f}/tmp-orig-work`,
      `${f}/tmp-snapshot-stage`,
      `${f}/before-restore/restore-done.json`,
      `${f}/before-restore/snapshot-2026-12-23-0101-37357-5aa4c12d.zip`,
      `${f}/before-restore/snapshot-2026-12-23-0103-38721-5087b7ec.zip`,
      `${f}/before-restore/tx-1797958915740-9311f0c6`,
      `${f}/before-restore/tx-1797959040717-31a7deff`,
      `${ctx.databaseDir}/orig_import_tmp`,
      `${ctx.databaseDir}/rdb/orig_import_tmp`,
    ];
    for (let i = 0; i < targets.length; i++) {
      OrigTestFlow.rmPath(targets[i]);
    }
    hilog.info(DOMAIN, TAG, '[TAOSHENG] origflow_cleanup=1');
  }

  private static async download(url: string, dst: string): Promise<void> {
    const req = http.createHttp();
    try {
      const resp: http.HttpResponse = await req.request(url, {
        method: http.RequestMethod.GET,
        expectDataType: http.HttpDataType.ARRAY_BUFFER,
        connectTimeout: 5000,
        readTimeout: 120000,
      });
      if (resp.responseCode !== 200) {
        throw new Error(`download http ${resp.responseCode}`);
      }
      const f: fileIo.File = fileIo.openSync(dst,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      try {
        fileIo.writeSync(f.fd, resp.result as ArrayBuffer);
      } finally {
        fileIo.closeSync(f);
      }
    } finally {
      req.destroy();
    }
  }

  static async run(ctx: common.Context, urlOrPath: string, pass: string, replaceSecrets: boolean,
    inspectOnly: boolean, reportPath: string): Promise<void> {
    const rep: Record<string, Object> = {};
    const inDir: string = `${ctx.filesDir}/export/origflow_in`;
    const slash: number = urlOrPath.lastIndexOf('/');
    const baseName: string = slash >= 0 ? urlOrPath.substring(slash + 1) : urlOrPath;
    // 保留原文件名，预览时间兜底会读文件名里的 resound-YYYY-MM-DD。
    const work: string = `${inDir}/${baseName === '' ? 'origflow_input.zip' : baseName}`;
    try {
      ensureDir(`${ctx.filesDir}/export`);
      ensureDir(inDir);
      if (urlOrPath.startsWith('http://') || urlOrPath.startsWith('https://')) {
        await OrigTestFlow.download(urlOrPath, work);
      } else {
        fileIo.copyFileSync(urlOrPath, work);
      }
      const ins: InspectResult = await BackupHistory.inspect(ctx, work);
      const insRec: Record<string, Object> = {};
      insRec['ok'] = ins.ok;
      insRec['err'] = ins.err;
      insRec['createdAt'] = ins.createdAt;
      insRec['files'] = ins.files;
      insRec['bytes'] = ins.bytes;
      insRec['encrypted'] = ins.encrypted;
      insRec['hasSecrets'] = ins.hasSecrets;
      insRec['originalKind'] = ins.originalKind === undefined ? '' : ins.originalKind;
      insRec['lines'] = ins.lines;
      rep['inspect'] = insRec;
      hilog.info(DOMAIN, TAG, '[TAOSHENG] origflow_inspect=%{public}s:%{public}s:%{public}s',
        ins.ok ? 'ok' : 'fail', `${ins.originalKind}`, ins.err);
      if (ins.ok && !inspectOnly) {
        const res: RestoreResult = await BackupHistory.restore(ctx, work, pass, replaceSecrets);
        const resRec: Record<string, Object> = {};
        resRec['ok'] = res.ok;
        resRec['err'] = res.err;
        resRec['staged'] = res.staged === true;
        resRec['needRestart'] = res.needRestart === true;
        resRec['verified'] = res.verified;
        resRec['autoBackup'] = res.autoBackup;
        resRec['summary'] = res.summary === undefined ? '' : res.summary;
        rep['restore'] = resRec;
        hilog.info(DOMAIN, TAG, '[TAOSHENG] origflow_restore=%{public}s:%{public}s:%{public}d:%{public}s',
          res.ok ? 'ok' : 'fail', res.err, res.verified, res.autoBackup);
      }
      rep['at'] = Date.now();
      writeText(reportPath, JSON.stringify(rep));
      hilog.info(DOMAIN, TAG, '[TAOSHENG] origflow_done=1');
    } catch (e) {
      rep['err'] = `${e}`;
      rep['at'] = Date.now();
      try {
        writeText(reportPath, JSON.stringify(rep));
      } catch (e2) {
        // ignore
      }
      hilog.info(DOMAIN, TAG, '[TAOSHENG] origflow_error=%{public}s', `${e}`);
    }
  }
}
