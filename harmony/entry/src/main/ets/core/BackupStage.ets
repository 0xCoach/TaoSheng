/**
 * #263 备份收集的后台式重活：把「拷贝到 staging + 分块 SHA256 + 段索引合成」整段放进 TaskPool。
 *
 * 为什么必须进 TaskPool（真机实测）：这 367 个文件的拷贝+哈希+段索引在主线程合计 ≈1.0s
 * （131ms 列举 + 536ms 拷贝哈希 + 355ms 段索引），Vsync 超时 1.13s，点「立即备份」就是一次明显卡死。
 * 而且实测表明在 ArkUI 主线程用 setTimeout(0) 切片 await 让出 271 次也换不来一帧
 * （vsync 任务插不进连续 timer 链，仍报 Vsync 超时 2.24s）——只有真的换线程才不卡。
 * 不用自建 ThreadWorker：本机 EAWorker 配额 3 个已被 ASR/睡眠/声纹占满，TaskPool 排队而不抢配额。
 *
 * 口径与 Backup.stageUserData / Backup.writeIndex / Backup.manifestOf 完全一致：
 * 同一批 rel 相对路径、逐文件 stat→(256MB 封顶检查)→copy→1MB 分块 SHA256、0 字节给空串哈希、
 * segments/index.jsonl 仍是 `{"path","size"}\n`，非目录条目跳过。
 */
import { fileIo } from '@kit.CoreFileKit';
import { cryptoFramework } from '@kit.CryptoArchitectureKit';
import { taskpool } from '@kit.ArkTS';

export interface StagedEntry {
  path: string;
  size: number;
  sha256: string;
}

export interface StagePoolResult {
  ok: boolean;
  err: string;
  files: StagedEntry[];
  total: number;
  ms: number;
}

/** 并发函数：只使用入参与 import 的模块（fileIo / cryptoFramework），不碰任何页面或类静态状态。 */
@Concurrent
function stageUserDataJob(filesDir: string, staging: string, relsJson: string): string {
  const t0: number = Date.now();
  // @Concurrent 硬约束：只用入参与局部变量（模块级 const 也不许引用），所以字面量就地定义
  const STAGE_LIMIT: number = 256 * 1024 * 1024;
  const CHUNK: number = 1024 * 1024;
  const EMPTY_SHA: string = 'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855';
  const files: StagedEntry[] = [];
  let total: number = 0;
  try {
    const rels: string[] = JSON.parse(relsJson) as string[];
    // 拷贝这一步不在本线程做，但哈希缓冲区先分好（1MB，循环复用）
    const chunk: ArrayBuffer = new ArrayBuffer(CHUNK);
    const view: Uint8Array = new Uint8Array(chunk);

    for (let i = 0; i < rels.length; i++) {
      const rel: string = rels[i];
      const srcPath: string = `${filesDir}/${rel}`;
      const st: fileIo.Stat = fileIo.statSync(srcPath);
      if (total + st.size > STAGE_LIMIT) {
        const bad: StagePoolResult = {
          ok: false, err: `backup scope too large: ${rel}`, files: [], total: total + st.size, ms: Date.now() - t0,
        };
        return JSON.stringify(bad);
      }
      total += st.size;
      const dst: string = `${staging}/${rel}`;
      const slash: number = dst.lastIndexOf('/');
      if (slash > 0) {
        const dir: string = dst.substring(0, slash);
        if (!fileIo.accessSync(dir)) {
          const parts: string[] = dir.split('/');
          let cur: string = '';
          for (let k = 0; k < parts.length; k++) {
            if (parts[k] === '') {
              continue;
            }
            cur += `/${parts[k]}`;
            if (!fileIo.accessSync(cur)) {
              fileIo.mkdirSync(cur, true);
            }
          }
        }
      }
      fileIo.copyFileSync(srcPath, dst);

      // 哈希口径同 Backup.manifestOf：0 字节直接空串哈希；其余 1MB 分块喂 SHA256，不整文件入堆。
      let sha: string = EMPTY_SHA;
      if (st.size > 0) {
        const md: cryptoFramework.Md = cryptoFramework.createMd('SHA256');
        const f: fileIo.File = fileIo.openSync(dst, fileIo.OpenMode.READ_ONLY);
        try {
          let done: number = 0;
          while (done < st.size) {
            const want: number = Math.min(CHUNK, st.size - done);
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
        const dg: cryptoFramework.DataBlob = md.digestSync();
        const arr: Uint8Array = dg.data;
        let hex: string = '';
        for (let k = 0; k < arr.length; k++) {
          const h: string = arr[k].toString(16);
          hex += h.length === 1 ? `0${h}` : h;
        }
        sha = hex;
      }
      files.push({ path: rel, size: st.size, sha256: sha });
    }

    // 段索引：segments/<day>/ 下每个 wav 一条（path + size）；非目录条目跳过（以前对 index.jsonl 调 listFileSync 会刷 errno 20）。
    const segRoot: string = `${filesDir}/segments`;
    let body: string = '';
    if (fileIo.accessSync(segRoot)) {
      const days: string[] = fileIo.listFileSync(segRoot);
      for (let i = 0; i < days.length; i++) {
        const dayDir: string = `${segRoot}/${days[i]}`;
        try {
          if (!fileIo.statSync(dayDir).isDirectory()) {
            continue;
          }
          const segs: string[] = fileIo.listFileSync(dayDir);
          for (let j = 0; j < segs.length; j++) {
            const p: string = `${dayDir}/${segs[j]}`;
            const st2: fileIo.Stat = fileIo.statSync(p);
            body += `${JSON.stringify({ path: `segments/${days[i]}/${segs[j]}`, size: st2.size })}\n`;
          }
        } catch (e) {
          // 跳过不可读目录
        }
      }
    }
    const idxPath: string = `${staging}/segments/index.jsonl`;
    const idxFile: fileIo.File = fileIo.openSync(idxPath,
      fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
    try {
      fileIo.writeSync(idxFile.fd, body);
    } finally {
      fileIo.closeSync(idxFile);
    }
    // 索引文件自己的 manifest（与 Backup.manifestOf 同口径）
    const idxSt: fileIo.Stat = fileIo.statSync(idxPath);
    let idxSha: string = EMPTY_SHA;
    if (idxSt.size > 0) {
      const idxMd: cryptoFramework.Md = cryptoFramework.createMd('SHA256');
      const idxRd: fileIo.File = fileIo.openSync(idxPath, fileIo.OpenMode.READ_ONLY);
      try {
        let done2: number = 0;
        while (done2 < idxSt.size) {
          const want2: number = Math.min(CHUNK, idxSt.size - done2);
          const got2: number = fileIo.readSync(idxRd.fd, chunk, { offset: done2, length: want2 });
          if (got2 <= 0) {
            break;
          }
          idxMd.updateSync({ data: view.subarray(0, got2) });
          done2 += got2;
        }
      } finally {
        fileIo.closeSync(idxRd);
      }
      const dg2: cryptoFramework.DataBlob = idxMd.digestSync();
      const arr2: Uint8Array = dg2.data;
      let hex2: string = '';
      for (let k = 0; k < arr2.length; k++) {
        const h: string = arr2[k].toString(16);
        hex2 += h.length === 1 ? `0${h}` : h;
      }
      idxSha = hex2;
    }
    files.push({ path: 'segments/index.jsonl', size: idxSt.size, sha256: idxSha });

    const ok: StagePoolResult = { ok: true, err: '', files: files, total: total, ms: Date.now() - t0 };
    return JSON.stringify(ok);
  } catch (e) {
    const err = e as Error;
    const msg: string = err !== undefined && err.message !== undefined && `${err.message}` !== '' ? `${err.message}` : `${e}`;
    const bad: StagePoolResult = { ok: false, err: msg, files: [], total: total, ms: Date.now() - t0 };
    return JSON.stringify(bad);
  }
}

export class BackupStage {
  /** 在 TaskPool 线程收集用户数据到 staging；返回结果对象（ok=false 时 err 是业务错误信息）。 */
  static async stage(filesDir: string, staging: string, rels: string[]): Promise<StagePoolResult> {
    const task: taskpool.Task = new taskpool.Task(stageUserDataJob, filesDir, staging, JSON.stringify(rels));
    const cfg: taskpool.Configs = { priority: taskpool.Priority.MEDIUM, timeout: 180000 };
    const raw: Object = await taskpool.execute(task, cfg);
    return JSON.parse(`${raw}`) as StagePoolResult;
  }
}
