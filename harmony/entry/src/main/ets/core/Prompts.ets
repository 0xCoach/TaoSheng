/**
 * D4 提示词模板：对齐原版 prompts/（digest/review 可改、可恢复默认、缺占位符不放行），
 * 额外补版本快照：每次保存把上一版存进 prompts/history/，可看、可回退。
 * 默认文本来自 rawfile（digest.md / review.md），改过的落 files/prompts/<id>.md。
 */
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { BusinessError } from '@kit.BasicServicesKit';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function readText(path: string): string {
  const st: fileIo.Stat = fileIo.statSync(path);
  const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
  const buf: ArrayBuffer = new ArrayBuffer(st.size);
  fileIo.readSync(f.fd, buf);
  fileIo.closeSync(f);
  return util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
}

function writeText(path: string, text: string): void {
  const f: fileIo.File = fileIo.openSync(path,
    fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
  fileIo.writeSync(f.fd, text);
  fileIo.closeSync(f);
}

function ensureDir(path: string): void {
  if (!fileIo.accessSync(path)) {
    fileIo.mkdirSync(path, true);
  }
}

export interface PromptItem {
  id: string;
  title: string;
  desc: string;
  text: string;
  customized: boolean;
  placeholders: string[];
}

export interface PromptVersion {
  id: string;
  at: number;
  len: number;
  stamp: string;
  customized: boolean;
}

/** 版本号用 8 位内容指纹：同一份文本同一版本，改动一位就变，比自增号更能对上“产出是哪版提示词”。 */
export function promptStamp(text: string): string {
  let h: number = 5381;
  for (let i = 0; i < text.length; i++) {
    h = ((h * 33) ^ text.charCodeAt(i)) >>> 0;
  }
  let s: string = h.toString(16);
  while (s.length < 8) {
    s = `0${s}`;
  }
  return s;
}

export class Prompts {
  static readonly IDS: string[] = ['digest', 'review', 'ask'];

  static title(id: string): string {
    if (id === 'digest') {
      return '整理成事件';
    }
    if (id === 'review') {
      return '每日回顾';
    }
    return id === 'ask' ? '问问' : id;
  }

  static desc(id: string): string {
    if (id === 'digest') {
      return '把转写原话整理成事件和提取项';
    }
    if (id === 'review') {
      return '根据已整理的事件生成每日回顾';
    }
    return id === 'ask' ? '检索记忆并回答问题' : '';
  }

  /** 占位符是运行时才能填的变量；改模板时不能删，否则那一段会缺内容。 */
  static required(id: string): string[] {
    if (id === 'digest') {
      return ['{{APP_NAME}}', '{{CALENDAR}}'];
    }
    if (id === 'review') {
      return ['{{APP_NAME}}'];
    }
    if (id === 'ask') {
      return ['{{TODAY}}'];
    }
    return [];
  }

  private static dir(ctx: common.Context): string {
    const p: string = `${ctx.filesDir}/prompts`;
    ensureDir(p);
    return p;
  }

  private static histDir(ctx: common.Context): string {
    const p: string = `${ctx.filesDir}/prompts/history`;
    ensureDir(p);
    return p;
  }

  private static filePath(ctx: common.Context, id: string): string {
    return `${Prompts.dir(ctx)}/${id}.md`;
  }

  static defaultText(ctx: common.Context, id: string): string {
    try {
      const b: Uint8Array = ctx.resourceManager.getRawFileContentSync(`${id}.md`);
      return util.TextDecoder.create('utf-8').decodeToString(b);
    } catch (e) {
      const err = e as BusinessError;
      log('prompt_default_error', `${id}:${err.code}`);
      return '';
    }
  }

  static customized(ctx: common.Context, id: string): boolean {
    return fileIo.accessSync(Prompts.filePath(ctx, id));
  }

  /**
   * 磁盘上的覆盖文件可能是从备份恢复、或被人手工改过的，不能只信 UI 保存那一道校验：
   * 缺占位符/空文本一律回落到内置默认，并留一条日志，免得上线后静默丢掉一天的内容。
   */
  static text(ctx: common.Context, id: string): string {
    const p: string = Prompts.filePath(ctx, id);
    if (fileIo.accessSync(p)) {
      try {
        const t: string = readText(p);
        if (t.trim() !== '' && Prompts.missing(t, id).length === 0) {
          return t;
        }
        log('prompt_invalid_override', `${id}:${Prompts.missing(t, id).join(',') || 'empty'}`);
      } catch (e) {
        log('prompt_read_error', `${id}:${e}`);
      }
    }
    return Prompts.defaultText(ctx, id);
  }

  /** 返回缺失的必需占位符；空数组表示可用。 */
  static missing(text: string, id: string): string[] {
    const out: string[] = [];
    if (text.trim() === '') {
      return ['<empty>'];
    }
    const req: string[] = Prompts.required(id);
    for (let i = 0; i < req.length; i++) {
      if (!text.includes(req[i])) {
        out.push(req[i]);
      }
    }
    return out;
  }

  static stamp(ctx: common.Context, id: string): string {
    return promptStamp(Prompts.text(ctx, id));
  }

  static list(ctx: common.Context): PromptItem[] {
    const out: PromptItem[] = [];
    for (let i = 0; i < Prompts.IDS.length; i++) {
      const id: string = Prompts.IDS[i];
      out.push({
        id: id,
        title: Prompts.title(id),
        desc: Prompts.desc(id),
        text: Prompts.text(ctx, id),
        customized: Prompts.customized(ctx, id),
        placeholders: Prompts.required(id),
      });
    }
    return out;
  }

  /** 返回 '' 表示成功，否则是给人看的原因。 */
  static save(ctx: common.Context, id: string, text: string): string {
    if (text.trim() === '') {
      return '指令模板不能为空';
    }
    const need: string[] = Prompts.required(id);
    for (let i = 0; i < need.length; i++) {
      if (!text.includes(need[i])) {
        return `缺少 ${need[i]}，${Prompts.title(id)}时会用到`;
      }
    }
    const cur: string = Prompts.text(ctx, id);
    // 改成和内置默认一模一样，等于没改：删掉 override，别让“已修改”变成噪音，
    // 也别让以后默认升级时被这份旧副本钉住。
    const def: string = Prompts.defaultText(ctx, id);
    if (def !== '' && text.trim() === def.trim()) {
      const p: string = Prompts.filePath(ctx, id);
      if (fileIo.accessSync(p)) {
        Prompts.snapshot(ctx, id, cur, true);
        fileIo.unlinkSync(p);
        log('prompt_saved_as_default', `${id}:${promptStamp(text)}`);
      }
      return '';
    }
    try {
      if (cur.trim() !== '' && Prompts.customized(ctx, id)) {
        Prompts.snapshot(ctx, id, cur, true);
      }
      writeText(Prompts.filePath(ctx, id), text);
      log('prompt_saved', `${id}:${text.length}:${promptStamp(text)}`);
      return '';
    } catch (e) {
      const err = e as BusinessError;
      log('prompt_save_error', `${id}:${err.code}:${err.message}`);
      return '模板保存失败，请重试';
    }
  }

  static reset(ctx: common.Context, id: string): void {
    const p: string = Prompts.filePath(ctx, id);
    if (fileIo.accessSync(p)) {
      const cur: string = Prompts.text(ctx, id);
      Prompts.snapshot(ctx, id, cur, true);
      fileIo.unlinkSync(p);
    }
    log('prompt_reset', `${id}:${Prompts.stamp(ctx, id)}`);
  }

  private static snapshot(ctx: common.Context, id: string, text: string, custom: boolean): void {
    try {
      const at: number = Date.now();
      writeText(`${Prompts.histDir(ctx)}/${id}-${at}.md`, text);
      const idx: string = `${Prompts.histDir(ctx)}/index.jsonl`;
      const line: string = JSON.stringify({
        id: id, at: at, len: text.length, stamp: promptStamp(text), customized: custom,
      } as PromptVersion);
      const old: string = fileIo.accessSync(idx) ? readText(idx) : '';
      writeText(idx, `${old}${line}\n`);
      log('prompt_snapshot', `${id}:${text.length}:${promptStamp(text)}`);
    } catch (e) {
      log('prompt_snapshot_error', `${id}:${e}`);
    }
  }

  static versions(ctx: common.Context, id: string): PromptVersion[] {
    const idx: string = `${Prompts.histDir(ctx)}/index.jsonl`;
    if (!fileIo.accessSync(idx)) {
      return [];
    }
    const out: PromptVersion[] = [];
    try {
      const lines: string[] = readText(idx).split('\n');
      for (let i = lines.length - 1; i >= 0; i--) {
        const t: string = lines[i].trim();
        if (t === '') {
          continue;
        }
        try {
          const v: PromptVersion = JSON.parse(t) as PromptVersion;
          if (v.id === id) {
            out.push(v);
          }
        } catch (pe) {
          log('prompt_version_bad', pe);
        }
      }
    } catch (e) {
      log('prompt_versions_error', `${e}`);
    }
    return out;
  }

  static versionText(ctx: common.Context, id: string, at: number): string {
    const p: string = `${Prompts.histDir(ctx)}/${id}-${at}.md`;
    if (!fileIo.accessSync(p)) {
      return '';
    }
    try {
      return readText(p);
    } catch (e) {
      log('prompt_ver_read_error', `${id}:${at}`);
      return '';
    }
  }

  /** 回退到某个历史版本：回退前先把当前版本也快照一份，回退本身也可以再撤。 */
  static restore(ctx: common.Context, id: string, at: number): string {
    const t: string = Prompts.versionText(ctx, id, at);
    if (t.trim() === '') {
      return '这一版已经找不到了';
    }
    const err: string = Prompts.save(ctx, id, t);
    if (err !== '') {
      return err;
    }
    log('prompt_restore', `${id}:${at}:${promptStamp(t)}`);
    return '';
  }
}
