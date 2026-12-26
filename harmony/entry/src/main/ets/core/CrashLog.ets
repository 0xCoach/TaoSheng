/**
 * 崩溃与异常退出记录（P9）。
 *
 * 原版用 `Thread.setDefaultUncaughtExceptionHandler` 落盘到 files/crash，
 * 保留最近 10 条；鸿蒙侧对应 `errorManager.on('globalErrorOccurred')`，
 * 同一套目录与保留策略，另外多记一条“上次是不是没正常退出”。
 *
 * 只写错误名、消息、栈和版本，不碰录音、原文、密钥。
 */
import { common, errorManager } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { util } from '@kit.ArkTS';
import { BuildInfo } from './BuildInfo';

const KEEP: number = 10;
const STACK_LIMIT: number = 12000;

function log(k: string, v: string): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, v);
}

export interface RunMark {
  at: number;
  version: string;
  pid: number;
}

/** 一条崩溃记录在列表里要展示的头部信息。 */
export interface CrashEntry {
  path: string;
  at: number;
  head: string;
}

export class CrashLog {
  private static installed: boolean = false;

  private static dir(ctx: common.Context): string {
    return `${ctx.filesDir}/crash`;
  }

  private static ensureDir(ctx: common.Context): boolean {
    try {
      const d: string = CrashLog.dir(ctx);
      if (!fileIo.accessSync(d)) {
        fileIo.mkdirSync(d);
      }
      return true;
    } catch (e) {
      log('crash_dir_error', `${e}`);
      return false;
    }
  }

  private static pad(n: number, len: number): string {
    let s: string = `${n}`;
    while (s.length < len) {
      s = `0${s}`;
    }
    return s;
  }

  private static stamp(at: number): string {
    const d: Date = new Date(at);
    const y: string = `${d.getFullYear()}`;
    const mo: string = CrashLog.pad(d.getMonth() + 1, 2);
    const da: string = CrashLog.pad(d.getDate(), 2);
    const h: string = CrashLog.pad(d.getHours(), 2);
    const mi: string = CrashLog.pad(d.getMinutes(), 2);
    const s: string = CrashLog.pad(d.getSeconds(), 2);
    return `${y}-${mo}-${da} ${h}:${mi}:${s}`;
  }

  private static write(path: string, text: string): boolean {
    try {
      const f: fileIo.File = fileIo.openSync(path,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.WRITE_ONLY | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, text);
      fileIo.fsyncSync(f.fd);
      fileIo.closeSync(f);
      return true;
    } catch (e) {
      log('crash_write_error', `${e}`);
      return false;
    }
  }

  /** 落一条记录；`where` 标明是全局崩溃还是页面主动记录。 */
  static record(ctx: common.Context, where: string, name: string, message: string, stack: string): boolean {
    if (!CrashLog.ensureDir(ctx)) {
      return false;
    }
    const at: number = Date.now();
    const body: string = [
      `at=${CrashLog.stamp(at)} ts=${at} where=${where}`,
      `version=${BuildInfo.version()}/${BuildInfo.versionCode()}`,
      `error=${name}`,
      `message=${message}`,
      'stack:',
      stack.length > STACK_LIMIT ? stack.substring(0, STACK_LIMIT) : stack,
      '',
    ].join('\n');
    const file: string = `${CrashLog.dir(ctx)}/${CrashLog.pad(at, 19)}-${CrashLog.pad(Math.floor(Math.random() * 1000), 3)}.txt`;
    const ok: boolean = CrashLog.write(file, body);
    if (ok) {
      CrashLog.trim(ctx);
      log('crash_recorded', `${where}:${name}`);
    }
    return ok;
  }

  /** 只留最近 KEEP 条，避免崩溃循环把手机塞满。 */
  private static trim(ctx: common.Context): void {
    try {
      const list: CrashEntry[] = CrashLog.list(ctx);
      if (list.length <= KEEP) {
        return;
      }
      for (let i = 0; i < list.length - KEEP; i++) {
        try {
          fileIo.unlinkSync(list[i].path);
        } catch (e) {
          log('crash_unlink_error', `${e}`);
        }
      }
    } catch (e) {
      log('crash_trim_error', `${e}`);
    }
  }

  static list(ctx: common.Context): CrashEntry[] {
    const out: CrashEntry[] = [];
    try {
      const d: string = CrashLog.dir(ctx);
      if (!fileIo.accessSync(d)) {
        return out;
      }
      const names: string[] = fileIo.listFileSync(d);
      const sorted: string[] = names.filter((n: string) => n.endsWith('.txt')).sort();
      for (let i = 0; i < sorted.length; i++) {
        const path: string = `${d}/${sorted[i]}`;
        const at: number = Number.parseInt(sorted[i].substring(0, 19), 10);
        let head: string = '';
        try {
          const text: string = CrashLog.readAll(path);
          const lines: string[] = text.split('\n');
          const errLine: string = lines.find((l: string) => l.startsWith('error=')) ?? '';
          const msgLine: string = lines.find((l: string) => l.startsWith('message=')) ?? '';
          head = `${errLine.replace('error=', '')} ${msgLine.replace('message=', '')}`.trim();
          if (head.length > 160) {
            head = `${head.substring(0, 160)}…`;
          }
        } catch (e) {
          head = '（内容读取失败）';
        }
        out.push({ path: path, at: Number.isNaN(at) ? 0 : at, head: head });
      }
    } catch (e) {
      log('crash_list_error', `${e}`);
    }
    return out;
  }

  private static readAll(path: string): string {
    const st: fileIo.Stat = fileIo.statSync(path);
    const buf: ArrayBuffer = new ArrayBuffer(st.size);
    const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
    try {
      fileIo.readSync(f.fd, buf);
    } finally {
      fileIo.closeSync(f);
    }
    return new util.TextDecoder().decodeToString(new Uint8Array(buf));
  }

  private static seenPath(ctx: common.Context): string {
    return `${ctx.filesDir}/crash_seen.txt`;
  }

  /** 上次“已经知道有崩溃”的时间点；首页提示条只在有更新的崩溃时出现。 */
  static seenAt(ctx: common.Context): number {
    try {
      const p: string = CrashLog.seenPath(ctx);
      if (!fileIo.accessSync(p)) {
        return 0;
      }
      const f: fileIo.File = fileIo.openSync(p, fileIo.OpenMode.READ_ONLY);
      const st: fileIo.Stat = fileIo.statSync(p);
      const buf: ArrayBuffer = new ArrayBuffer(st.size);
      try {
        fileIo.readSync(f.fd, buf);
      } finally {
        fileIo.closeSync(f);
      }
      const n: number = Number.parseInt(new util.TextDecoder().decodeToString(new Uint8Array(buf)).trim(), 10);
      return Number.isNaN(n) ? 0 : n;
    } catch (e) {
      return 0;
    }
  }

  static markSeen(ctx: common.Context): void {
    const list: CrashEntry[] = CrashLog.list(ctx);
    const last: number = list.length > 0 ? list[list.length - 1].at : 0;
    CrashLog.write(CrashLog.seenPath(ctx), `${last}`);
  }

  /** 有没看过的崩溃：首页顶部提示条据此出现。 */
  static unread(ctx: common.Context): CrashEntry | null {
    const list: CrashEntry[] = CrashLog.list(ctx);
    if (list.length === 0) {
      return null;
    }
    const seen: number = CrashLog.seenAt(ctx);
    const latest: CrashEntry = list[list.length - 1];
    return latest.at > seen ? latest : null;
  }

  /** 把最近几条拼成一段，给诊断包用。 */
  static digest(ctx: common.Context, n: number): string {
    const list: CrashEntry[] = CrashLog.list(ctx);
    if (list.length === 0) {
      return '（没有崩溃记录）';
    }
    const take: CrashEntry[] = list.slice(Math.max(0, list.length - n));
    const parts: string[] = [];
    for (let i = take.length - 1; i >= 0; i--) {
      try {
        const text: string = CrashLog.readAll(take[i].path);
        parts.push(text.length > 4000 ? text.substring(0, 4000) : text);
      } catch (e) {
        parts.push(`at=${CrashLog.stamp(take[i].at)} ${take[i].head}`);
      }
    }
    return parts.join('\n---\n');
  }

  // ---- 异常退出标记：崩溃处理器不一定每次都能跑，先留“启动中”标记 ----

  private static runPath(ctx: common.Context): string {
    return `${ctx.filesDir}/crash/run.json`;
  }

  static markStart(ctx: common.Context): void {
    try {
      if (!CrashLog.ensureDir(ctx)) {
        return;
      }
      const mark: RunMark = { at: Date.now(), version: BuildInfo.version(), pid: 0 };
      CrashLog.write(CrashLog.runPath(ctx), JSON.stringify(mark));
    } catch (e) {
      log('crash_mark_start_error', `${e}`);
    }
  }

  static markStop(ctx: common.Context): void {
    try {
      const p: string = CrashLog.runPath(ctx);
      if (fileIo.accessSync(p)) {
        fileIo.unlinkSync(p);
      }
    } catch (e) {
      log('crash_mark_stop_error', `${e}`);
    }
  }

  /** 上次有没有正常退出；返回 null 表示正常。 */
  static lastBadExit(ctx: common.Context): RunMark | null {
    try {
      const p: string = CrashLog.runPath(ctx);
      if (!fileIo.accessSync(p)) {
        return null;
      }
      const text: string = CrashLog.readAll(p);
      const mark: RunMark = JSON.parse(text) as RunMark;
      return mark;
    } catch (e) {
      return null;
    }
  }

  /** 启动时调用一次：注册全局崩溃监听 + 留启动标记。 */
  static install(ctx: common.Context): void {
    CrashLog.markStart(ctx);
    if (CrashLog.installed) {
      return;
    }
    CrashLog.installed = true;
    try {
      errorManager.on('globalErrorOccurred', (err: errorManager.GlobalError) => {
        const stack: string = err.stack !== undefined ? `${err.stack}` : '';
        CrashLog.record(ctx, 'globalErrorOccurred', `${err.name}`, `${err.message}`, stack);
        hilog.error(0x0001, 'TAOSHENG', '[TAOSHENG] js_crash=%{public}s',
          `${err.name}:${err.message}`);
      });
      log('crash_handler', 'registered');
    } catch (e) {
      log('crash_handler_error', `${e}`);
    }
  }
}
