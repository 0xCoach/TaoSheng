/**
 * 原版 TaoSheng（v0.8.12 / schema 52）备份导入转换器。
 *
 * 支持两种原版包：
 *  1. DayVolumes 按天分卷 bundle：resound-state.zip(.enc) + days/resound-day-YYYY-MM-DD.zip(.enc)
 *     + features/resound-features-*.zip(.enc)。state 内有 manifest.json(37)、rows.jsonl、settings.json、
 *     secrets.json、files/skills、files/prompts；day 内有 rows.jsonl。
 *  2. 旧版单一 SQLite 全量包：manifest.json(format 1) + databases/capture.db + settings/secrets + files。
 *     capture.db 通过系统 relationalStore 只读打开（复制到本应用 databases 临时库，读完删除）。
 *
 * 转换产物直接写成鸿蒙涛声的原生文件树（transcripts/digest/things/topics/marks/diary/ask/env_sounds/
 * location/sleep/voiceprint/skills/prompts/settings/local_secrets/providers/hotwords + manifest.json），
 * 再交给 RestorePending.stage() 走既有的「重启后启动早期原子替换」链路。
 *
 * 私有密钥只来自用户显式选择的原版备份，按既有合并策略写入本机；鸿蒙自己导出备份永不携带它们。
 */
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { zlib } from '@kit.BasicServicesKit';
import { cryptoFramework } from '@kit.CryptoArchitectureKit';
import { relationalStore } from '@kit.ArkData';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { http } from '@kit.NetworkKit';
import { BackupCrypto } from './BackupCrypto';
import { AppFlags } from './Settings';
import { mapSettings, mapDigestRules, mapRetention, mapEnvSound, buildSecrets, parseObj, ConvertedSecrets } from './OrigSettings';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] orig_%{public}s=%{public}s', k, `${v}`);
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function dayKey(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

function epochDayToDay(epochDays: number): string {
  const t: number = Date.UTC(1970, 0, 1) + Math.floor(epochDays) * 86400000;
  const d: Date = new Date(t);
  return `${d.getUTCFullYear()}-${pad2(d.getUTCMonth() + 1)}-${pad2(d.getUTCDate())}`;
}

/** 原版 date 有时是 epochDays（INTEGER），有时已经是 yyyy-MM-dd（TEXT）。 */
function normalDay(v: Object | undefined | null): string {
  if (v === undefined || v === null) {
    return '';
  }
  if (typeof v === 'number') {
    return epochDayToDay(v as number);
  }
  const s: string = `${v}`.trim();
  if (s.length === 10 && s.charAt(4) === '-') {
    return s;
  }
  const n: number = Number(s);
  if (Number.isFinite(n)) {
    return epochDayToDay(n);
  }
  return s;
}

function readText(path: string): string {
  const st: fileIo.Stat = fileIo.statSync(path);
  if (st.size === 0) {
    return '';
  }
  const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
  const buf: ArrayBuffer = new ArrayBuffer(st.size);
  const n: number = fileIo.readSync(f.fd, buf);
  fileIo.closeSync(f);
  return util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf.slice(0, n)));
}

function writeText(path: string, body: string): void {
  const f: fileIo.File = fileIo.openSync(path,
    fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
  fileIo.writeSync(f.fd, body);
  fileIo.closeSync(f);
}

function ensureDir(dir: string): void {
  if (fileIo.accessSync(dir)) {
    return;
  }
  fileIo.mkdirSync(dir, true);
}

function rmDir(dir: string): void {
  try {
    if (fileIo.accessSync(dir)) {
      fileIo.rmdirSync(dir);
    }
  } catch (e) {
    // 清不掉临时目录不影响主流程
  }
}

function copyDir(src: string, dst: string): void {
  ensureDir(dst);
  const names: string[] = fileIo.listFileSync(src);
  for (let i = 0; i < names.length; i++) {
    const s: string = `${src}/${names[i]}`;
    const d: string = `${dst}/${names[i]}`;
    if (fileIo.statSync(s).isDirectory()) {
      copyDir(s, d);
    } else {
      fileIo.copyFileSync(s, d);
    }
  }
}

function sha256Of(path: string): string {
  const st: fileIo.Stat = fileIo.statSync(path);
  if (st.size === 0) {
    return 'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855';
  }
  const buf: ArrayBuffer = new ArrayBuffer(st.size);
  const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
  fileIo.readSync(f.fd, buf);
  fileIo.closeSync(f);
  const md = cryptoFramework.createMd('SHA256');
  md.updateSync({ data: new Uint8Array(buf) });
  const dg = md.digestSync();
  const arr: Uint8Array = dg.data;
  let hex: string = '';
  for (let i = 0; i < arr.length; i++) {
    const h: string = arr[i].toString(16);
    hex += h.length === 1 ? `0${h}` : h;
  }
  return hex;
}

function rec(v: Object | undefined | null): Record<string, Object> {
  if (v === undefined || v === null) {
    const empty: Record<string, Object> = {};
    return empty;
  }
  return v as Record<string, Object>;
}

function txt(v: Object | undefined | null, d: string = ''): string {
  if (v === undefined || v === null) {
    return d;
  }
  return `${v}`;
}

function boolOf(v: Object | undefined | null): boolean {
  if (v === undefined || v === null) {
    return false;
  }
  if (typeof v === 'boolean') {
    return v as boolean;
  }
  const s: string = `${v}`;
  return s === 'true' || s === '1';
}

function intOf(v: Object | undefined | null, d: number = 0): number {
  if (v === undefined || v === null) {
    return d;
  }
  if (typeof v === 'number') {
    return v as number;
  }
  const n: number = Number(`${v}`);
  return Number.isFinite(n) ? n : d;
}

function strArr(v: Object | undefined | null): string[] {
  const out: string[] = [];
  if (v === undefined || v === null) {
    return out;
  }
  if (Array.isArray(v)) {
    const a: Object[] = v as Object[];
    for (let i = 0; i < a.length; i++) {
      const s: string = txt(a[i]).trim();
      if (s !== '') {
        out.push(s);
      }
    }
    return out;
  }
  const s: string = `${v}`.trim();
  if (s.startsWith('[')) {
    try {
      const a: Object[] = JSON.parse(s) as Object[];
      if (Array.isArray(a)) {
        for (let i = 0; i < a.length; i++) {
          const w: string = txt(a[i]).trim();
          if (w !== '') {
            out.push(w);
          }
        }
      }
    } catch (e) {
      // 非法 JSON 忽略
    }
  }
  return out;
}

export interface OrigProbe {
  original: boolean;
  kind: string; // 'bundle' | 'full' | ''
  encrypted: boolean;
  createdAt: number;
  bytes: number;
  files: number;
  lines: string[];
  err: string;
}

export interface ConvertResult {
  ok: boolean;
  err: string;
  kind: string;
  nativeDir: string;
  files: number;
  summary: string;
  stats: Record<string, number>;
  days: number;
  transcripts: number;
  events: number;
  items: number;
  todoState: boolean;
  things: number;
  thingRecords: number;
  topics: number;
  marks: number;
  diary: number;
  asks: number;
  env: number;
  locations: number;
  nights: number;
  voiceprints: number;
  skillCards: number;
  skillRuns: number;
  settings: number;
  secrets: number;
  unmapped: string;
}

class RowStore {
  tables: Map<string, Map<string, Record<string, Object>>> = new Map<string, Map<string, Record<string, Object>>>();

  static keyOf(table: string, v: Record<string, Object>): string {
    if (table === 'env_sounds') {
      return txt(v['segmentId']);
    }
    if (table === 'location_places') {
      return txt(v['cell']);
    }
    if (table === 'night_clips') {
      return `${txt(v['nightId'])}|${txt(v['start'])}|${txt(v['end'])}`;
    }
    const id: Object | undefined = v['id'];
    if (id !== undefined && id !== null) {
      return txt(id);
    }
    return JSON.stringify(v);
  }

  add(table: string, v: Record<string, Object>): void {
    let m: Map<string, Record<string, Object>> | undefined = this.tables.get(table);
    if (m === undefined) {
      m = new Map<string, Record<string, Object>>();
      this.tables.set(table, m);
    }
    m.set(RowStore.keyOf(table, v), v);
  }

  list(table: string): Record<string, Object>[] {
    const out: Record<string, Object>[] = [];
    const m: Map<string, Record<string, Object>> | undefined = this.tables.get(table);
    if (m !== undefined) {
      m.forEach((v: Record<string, Object>) => {
        out.push(v);
      });
    }
    return out;
  }

  count(table: string): number {
    const m: Map<string, Record<string, Object>> | undefined = this.tables.get(table);
    return m === undefined ? 0 : m.size;
  }
}

function parseRowsInto(path: string, store: RowStore): number {
  if (!fileIo.accessSync(path)) {
    return 0;
  }
  const text: string = readText(path);
  const lines: string[] = text.split('\n');
  let n: number = 0;
  for (let i = 0; i < lines.length; i++) {
    const line: string = lines[i].trim();
    if (line === '') {
      continue;
    }
    try {
      const o: Record<string, Object> = JSON.parse(line) as Record<string, Object>;
      const table: string = txt(o['table']);
      const values: Record<string, Object> = rec(o['values']);
      if (table !== '') {
        store.add(table, values);
        n++;
      }
    } catch (e) {
      log('rows_parse_skip', `${i}:${e}`);
    }
  }
  return n;
}

function opt(): zlib.Options {
  return {
    level: zlib.CompressLevel.COMPRESS_LEVEL_DEFAULT_COMPRESSION,
    memLevel: zlib.MemLevel.MEM_LEVEL_DEFAULT,
    strategy: zlib.CompressStrategy.COMPRESS_STRATEGY_DEFAULT_STRATEGY,
  };
}

interface FileManifestEntry {
  path: string;
  size: number;
  sha256: string;
}

export class OrigRestore {
  /** 检查已由 BackupHistory.inspect 解压到外层的目录是不是原版包。 */
  static probeOuter(outerDir: string): OrigProbe {
    const out: OrigProbe = {
      original: false, kind: '', encrypted: false, createdAt: 0, bytes: 0, files: 0, lines: [], err: '',
    };
    try {
      const names: string[] = fileIo.listFileSync(outerDir);
      let hasStatePlain: boolean = false;
      let hasStateEnc: boolean = false;
      let hasDays: boolean = false;
      let stateFiles: number = 0;
      let totalBytes: number = 0;
      for (let i = 0; i < names.length; i++) {
        const name: string = names[i];
        if (name === 'resound-state.zip') {
          hasStatePlain = true;
        } else if (name === 'resound-state.zip.enc') {
          hasStateEnc = true;
        } else if (name === 'days') {
          hasDays = true;
        }
      }
      if (hasStatePlain || hasStateEnc || hasDays) {
        out.original = true;
        out.kind = 'bundle';
        out.encrypted = hasStateEnc;
        let createdAt: number = 0;
        let days: number = 0;
        let features: number = 0;
        let statBytes: number = 0;
        if (hasDays) {
          try {
            const ds: string[] = fileIo.listFileSync(`${outerDir}/days`);
            for (let i = 0; i < ds.length; i++) {
              if (ds[i].indexOf('resound-day-') === 0 && (ds[i].endsWith('.zip') || ds[i].endsWith('.zip.enc'))) {
                days++;
                totalBytes += fileIo.statSync(`${outerDir}/days/${ds[i]}`).size;
              }
            }
          } catch (e) {
            // ignore
          }
        }
        try {
          const fs: string[] = fileIo.listFileSync(`${outerDir}/features`);
          for (let i = 0; i < fs.length; i++) {
            if (fs[i].indexOf('resound-features-') === 0) {
              features++;
              totalBytes += fileIo.statSync(`${outerDir}/features/${fs[i]}`).size;
            }
          }
        } catch (e) {
          // ignore
        }
        if (hasStatePlain) {
          try {
            const sPath: string = `${outerDir}/resound-state.zip`;
            const sStat: fileIo.Stat = fileIo.statSync(sPath);
            totalBytes += sStat.size;
            const sMf: string = `${outerDir}/__orig_state_manifest_peek.json`;
            // 明文 state：直接尝试读 manifest 信息（不在这里解压，restore 时统一做）
            if (sStat.size > 0 && sStat.size < 80 * 1024 * 1024) {
              // 留空：不重复解压，仅用文件名生成基础行
            }
          } catch (e) {
            // ignore
          }
        }
        const m: RegExpMatchArray | null = outerDir.match(/tmp-inspect/);
        if (m !== null) {
          createdAt = 0;
        }
        out.createdAt = createdAt;
        out.files = 1 + days + features;
        out.bytes = totalBytes;
        out.lines.push(out.encrypted ? '原版涛声备份 · 按天分卷（加密）' : '原版涛声备份 · 按天分卷');
        out.lines.push(`1 份状态库 + ${days} 天录音数据${features > 0 ? ` + ${features} 份声纹特征` : ''}`);
        if (out.encrypted) {
          out.lines.push('恢复时需输入原版涛声的备份口令');
        } else {
          out.lines.push('明文包，可直接导入；将转换为鸿蒙版数据格式');
        }
        return out;
      }

      // 旧版 full zip：根 manifest.json + databases/capture.db
      const mfPath: string = `${outerDir}/manifest.json`;
      const dbPath: string = `${outerDir}/databases/capture.db`;
      if (fileIo.accessSync(mfPath) && fileIo.accessSync(dbPath)) {
        const mf: Record<string, Object> = JSON.parse(readText(mfPath)) as Record<string, Object>;
        if (mf['format'] === undefined || intOf(mf['format'], 1) === 1) {
          out.original = true;
          out.kind = 'full';
          out.encrypted = false;
          out.createdAt = intOf(mf['createdAt']);
          const filesArr: Object[] = mf['files'] !== undefined && Array.isArray(mf['files']) ? mf['files'] as Object[] : [];
          out.files = filesArr.length;
          out.bytes = fileIo.statSync(dbPath).size;
          out.lines.push('原版涛声备份 · 旧版单一 full zip（SQLite）');
          out.lines.push(`数据库 ${Math.max(1, Math.round(out.bytes / 1024))} KB · 将转换为鸿蒙版数据格式`);
          return out;
        }
      }
      return out;
    } catch (e) {
      out.err = `${e}`;
      return out;
    }
  }

  private static async decryptTo(src: string, dst: string, supplied: string): Promise<void> {
    rmDir(dst);
    const tmpFile: string = `${dst}.enc`;
    BackupCrypto.decryptAny(src, tmpFile, AppFlags.backupPassphrase, supplied);
    // decryptAny 写出的是明文 zip；调用方直接解压 tmpFile
    if (fileIo.accessSync(tmpFile)) {
      fileIo.renameSync(tmpFile, dst);
    }
  }

  static async convert(ctx: common.Context, outerDir: string, supplied: string,
    workRoot: string, outDir: string): Promise<ConvertResult> {
    const out: ConvertResult = {
      ok: false, err: '', kind: '', nativeDir: outDir, files: 0, summary: '', stats: {},
      days: 0, transcripts: 0, events: 0, items: 0, todoState: false,
      things: 0, thingRecords: 0, topics: 0, marks: 0, diary: 0, asks: 0, env: 0,
      locations: 0, nights: 0, voiceprints: 0, skillCards: 0, skillRuns: 0,
      settings: 0, secrets: 0, unmapped: '',
    };
    rmDir(workRoot);
    rmDir(outDir);
    ensureDir(workRoot);
    ensureDir(outDir);
    try {
      const statePlain: string = `${outerDir}/resound-state.zip`;
      const stateEnc: string = `${outerDir}/resound-state.zip.enc`;
      if (fileIo.accessSync(statePlain) || fileIo.accessSync(stateEnc)) {
        await OrigRestore.convertBundle(ctx, outerDir, supplied, workRoot, outDir, out);
      } else if (fileIo.accessSync(`${outerDir}/databases/capture.db`)) {
        await OrigRestore.convertFull(ctx, outerDir, workRoot, outDir, out);
      } else {
        out.err = '不是可识别的原版涛声备份';
        return out;
      }
      if (!out.ok) {
        return out;
      }
      // 生成原生 manifest.json，供 RestorePending.applyAtStartup 镜像删除与复制
      const entries: FileManifestEntry[] = [];
      OrigRestore.scanFiles(outDir, '', entries);
      const mf: Record<string, Object> = {};
      mf['createdAt'] = Date.now();
      mf['format'] = 1;
      mf['scope'] = 'all-files-v2';
      mf['encrypted'] = true;
      mf['hasSecrets'] = out.secrets > 0;
      mf['files'] = entries;
      writeText(`${outDir}/manifest.json`, JSON.stringify(mf));
      out.files = entries.length;
      out.summary = OrigRestore.summaryLine(out);
      log('convert_ok', `${out.kind}:${out.files}:${out.transcripts}:${out.events}:${out.items}`);
      return out;
    } catch (e) {
      const msg: string = `${e}`;
      if (msg.indexOf('口令不对') >= 0) {
        out.err = '原版备份口令不对';
      } else if (msg.indexOf('口令为空') >= 0 || msg.indexOf('需要口令') >= 0) {
        out.err = '这份原版备份已加密，请输入原版备份口令';
      } else {
        out.err = `转换失败：${msg}`;
      }
      log('convert_error', out.err);
      return out;
    }
  }

  /**
   * 非破坏性真机自检：把指定的原版备份 zip 解包→转换→校验产物，并写一份 JSON 报告。
   * 只写 files/export/origtest 目录，绝不调用 RestorePending.stage，也不碰现网业务数据。
   */
  static async testConvert(ctx: common.Context, zipPath: string, supplied: string, reportPath: string): Promise<void> {
    const rep: Record<string, Object> = {};
    const base: string = `${ctx.filesDir}/export/origtest`;
    try {
      rmDir(base);
      ensureDir(base);
      const outerDir: string = `${base}/outer`;
      ensureDir(outerDir);
      let outerZip: string = zipPath;
      if (zipPath.startsWith('http://') || zipPath.startsWith('https://')) {
        // 自测用：真机沙箱不能由 hdc 直接写入，经本机 HTTP 服务下载测试样本到应用沙箱。
        outerZip = `${base}/input.zip`;
        const req = http.createHttp();
        try {
          const resp: http.HttpResponse = await req.request(zipPath, {
            method: http.RequestMethod.GET,
            expectDataType: http.HttpDataType.ARRAY_BUFFER,
            connectTimeout: 5000,
            readTimeout: 60000,
          });
          if (resp.responseCode !== 200) {
            throw new Error(`download http ${resp.responseCode}`);
          }
          const f: fileIo.File = fileIo.openSync(outerZip,
            fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
          try {
            fileIo.writeSync(f.fd, resp.result as ArrayBuffer);
          } finally {
            fileIo.closeSync(f);
          }
        } finally {
          req.destroy();
        }
        zipPath = outerZip;
      }
      if (BackupCrypto.isEncrypted(zipPath)) {
        outerZip = `${base}/outer-plain.zip`;
        BackupCrypto.decryptAny(zipPath, outerZip, AppFlags.backupPassphrase, supplied);
      }
      await zlib.decompressFile(outerZip, outerDir, opt());
      const probe: OrigProbe = OrigRestore.probeOuter(outerDir);
      rep['probeOk'] = probe.original;
      rep['probeKind'] = probe.kind;
      rep['probeEncrypted'] = probe.encrypted;
      rep['probeLines'] = probe.lines;
      const res: ConvertResult = await OrigRestore.convert(ctx, outerDir, supplied, `${base}/work`, `${base}/native`);
      rep['ok'] = res.ok;
      rep['err'] = res.err;
      rep['kind'] = res.kind;
      rep['files'] = res.files;
      rep['summary'] = res.summary;
      rep['days'] = res.days;
      rep['transcripts'] = res.transcripts;
      rep['events'] = res.events;
      rep['items'] = res.items;
      rep['things'] = res.things;
      rep['thingRecords'] = res.thingRecords;
      rep['topics'] = res.topics;
      rep['marks'] = res.marks;
      rep['diary'] = res.diary;
      rep['asks'] = res.asks;
      rep['env'] = res.env;
      rep['locations'] = res.locations;
      rep['nights'] = res.nights;
      rep['voiceprints'] = res.voiceprints;
      rep['skillCards'] = res.skillCards;
      rep['skillRuns'] = res.skillRuns;
      rep['settings'] = res.settings;
      rep['secrets'] = res.secrets;
      rep['unmapped'] = res.unmapped;
      rep['nativeDir'] = res.nativeDir;
      const checks: Record<string, Object> = {};
      if (res.ok && fileIo.accessSync(`${res.nativeDir}/manifest.json`)) {
        const mf: Record<string, Object> = JSON.parse(readText(`${res.nativeDir}/manifest.json`)) as Record<string, Object>;
        const arr: Object[] = mf['files'] as Object[];
        checks['manifestFiles'] = arr.length;
        checks['manifestMatches'] = arr.length === res.files;
        // 抽查关键产物可被 JSON 解析
        const keys: string[] = ['settings.json', 'todos_state.json', 'things.json', 'topics.json', 'marks.json', 'stars.json', 'ask.json', 'items.json'];
        const parsed: string[] = [];
        for (let i = 0; i < keys.length; i++) {
          const p: string = `${res.nativeDir}/${keys[i]}`;
          if (fileIo.accessSync(p) && keys[i] !== 'settings.json') {
            try {
              JSON.parse(readText(p));
              parsed.push(keys[i]);
            } catch (e) {
              checks['badJson'] = keys[i];
            }
          }
        }
        checks['parsed'] = parsed;
      }
      rep['checks'] = checks;
      writeText(reportPath, JSON.stringify(rep));
      log('origtest_done', `${res.ok}:${res.files}:${res.transcripts}:${res.events}:${res.items}`);
    } catch (e) {
      rep['ok'] = false;
      rep['err'] = `${e}`;
      try {
        const idx: number = reportPath.lastIndexOf('/');
        ensureDir(reportPath.substring(0, idx));
        writeText(reportPath, JSON.stringify(rep));
      } catch (e2) {
        // ignore
      }
      log('origtest_exception', `${e}`);
    }
  }

  private static scanFiles(dir: string, prefix: string, out: FileManifestEntry[]): void {
    const names: string[] = fileIo.listFileSync(dir);
    for (let i = 0; i < names.length; i++) {
      const name: string = names[i];
      if (prefix === '' && name === 'manifest.json') {
        continue;
      }
      const rel: string = prefix === '' ? name : `${prefix}/${name}`;
      const full: string = `${dir}/${name}`;
      if (fileIo.statSync(full).isDirectory()) {
        OrigRestore.scanFiles(full, rel, out);
      } else {
        const e: FileManifestEntry = { path: rel, size: fileIo.statSync(full).size, sha256: sha256Of(full) };
        out.push(e);
      }
    }
  }

  private static summaryLine(o: ConvertResult): string {
    const parts: string[] = [];
    if (o.transcripts > 0) {
      parts.push(`原话 ${o.transcripts} 句（${o.days} 天）`);
    }
    if (o.events > 0) {
      parts.push(`事件 ${o.events} 件`);
    }
    if (o.items > 0) {
      parts.push(`待办/条目 ${o.items} 条`);
    }
    if (o.things > 0 || o.thingRecords > 0) {
      parts.push(`寻物 ${o.things} 样/${o.thingRecords} 条记录`);
    }
    if (o.topics > 0) {
      parts.push(`专题 ${o.topics} 场`);
    }
    if (o.marks > 0) {
      parts.push(`打点 ${o.marks} 个`);
    }
    if (o.diary > 0) {
      parts.push(`日记 ${o.diary} 篇`);
    }
    if (o.asks > 0) {
      parts.push(`问问会话 ${o.asks} 个`);
    }
    if (o.env > 0) {
      parts.push(`环境音 ${o.env} 条`);
    }
    if (o.locations > 0) {
      parts.push(`位置点 ${o.locations} 个`);
    }
    if (o.nights > 0) {
      parts.push(`睡眠 ${o.nights} 晚`);
    }
    if (o.voiceprints > 0) {
      parts.push(`声纹样本 ${o.voiceprints} 条`);
    }
    if (o.skillCards > 0 || o.skillRuns > 0) {
      parts.push(`技能卡 ${o.skillCards} 张/运行 ${o.skillRuns} 次`);
    }
    if (o.settings > 0) {
      parts.push(`设置 ${o.settings} 项`);
    }
    if (o.secrets > 0) {
      parts.push(`凭据 ${o.secrets} 个`);
    }
    return parts.length === 0 ? '未发现可导入的数据' : parts.join(' · ');
  }

  private static async convertBundle(ctx: common.Context, outerDir: string, supplied: string,
    workRoot: string, outDir: string, out: ConvertResult): Promise<void> {
    out.kind = 'bundle';
    const stateEnc: string = `${outerDir}/resound-state.zip.enc`;
    const statePlainIn: string = `${outerDir}/resound-state.zip`;
    let stateZip: string = statePlainIn;
    if (fileIo.accessSync(stateEnc)) {
      stateZip = `${workRoot}/state.zip`;
      await OrigRestore.decryptTo(stateEnc, stateZip, supplied);
    }
    const stateDir: string = `${workRoot}/state`;
    ensureDir(stateDir);
    await zlib.decompressFile(stateZip, stateDir, opt());
    const mfPath: string = `${stateDir}/manifest.json`;
    if (!fileIo.accessSync(mfPath)) {
      out.err = '原版状态库缺少 manifest.json，包可能不完整';
      return;
    }
    const sMf: Record<string, Object> = JSON.parse(readText(mfPath)) as Record<string, Object>;
    if (sMf['format'] === undefined && sMf['files'] === undefined) {
      out.err = '原版状态库 manifest.json 格式无法识别';
      return;
    }
    const store: RowStore = new RowStore();
    parseRowsInto(`${stateDir}/rows.jsonl`, store);

    // 按天分卷：按日期升序载入，后载入覆盖先载入
    const dayNames: string[] = [];
    try {
      const rawDays: string[] = fileIo.listFileSync(`${outerDir}/days`);
      for (let i = 0; i < rawDays.length; i++) {
        if (rawDays[i].indexOf('resound-day-') === 0 && (rawDays[i].endsWith('.zip') || rawDays[i].endsWith('.zip.enc'))) {
          dayNames.push(rawDays[i]);
        }
      }
    } catch (e) {
      // 无 days 目录也允许（只有 state 的极小包）
    }
    dayNames.sort();
    const daysWork: string = `${workRoot}/days`;
    ensureDir(daysWork);
    for (let i = 0; i < dayNames.length; i++) {
      const name: string = dayNames[i];
      const src: string = `${outerDir}/days/${name}`;
      let zip: string = src;
      if (name.endsWith('.zip.enc')) {
        zip = `${daysWork}/${name.substring(0, name.length - 4)}`;
        await OrigRestore.decryptTo(src, zip, supplied);
      }
      const ddir: string = `${daysWork}/d${i}`;
      ensureDir(ddir);
      await zlib.decompressFile(zip, ddir, opt());
      parseRowsInto(`${ddir}/rows.jsonl`, store);
    }

    // 设置与凭据
    let settings: Record<string, Object> = {};
    if (fileIo.accessSync(`${stateDir}/settings.json`)) {
      try {
        settings = JSON.parse(readText(`${stateDir}/settings.json`)) as Record<string, Object>;
      } catch (e) {
        log('settings_parse_error', `${e}`);
      }
    }
    let secrets: Record<string, Object> = {};
    if (fileIo.accessSync(`${stateDir}/secrets.json`)) {
      try {
        secrets = JSON.parse(readText(`${stateDir}/secrets.json`)) as Record<string, Object>;
      } catch (e) {
        log('secrets_parse_error', `${e}`);
      }
    }
    await OrigRestore.convertRows(ctx, store, outDir, out, `${stateDir}/files`, settings, secrets);
    out.ok = true;
  }

  /** 旧版单一 SQLite 全量包：把 capture.db 复制到本应用 databases 临时库，用 relationalStore 只读查全部表行。 */
  private static async convertFull(ctx: common.Context, outerDir: string, workRoot: string,
    outDir: string, out: ConvertResult): Promise<void> {
    out.kind = 'full';
    const dbSrc: string = `${outerDir}/databases/capture.db`;
    const tmpName: string = `orig_import_${Date.now()}.db`;
    // relationalStore.customDir 必须是相对 databaseDir 的目录名；实际库文件落在 databaseDir/rdb/<customDir>/<name>。
    const relDir: string = 'orig_import_tmp';
    const dbDir: string = `${ctx.databaseDir}/rdb/${relDir}`;
    const dbDst: string = `${dbDir}/${tmpName}`;
    ensureDir(dbDir);
    try {
      fileIo.copyFileSync(dbSrc, dbDst);
    } catch (e) {
      out.err = `无法复制原版数据库：${e}`;
      return;
    }
    const cfg: relationalStore.StoreConfig = {
      name: tmpName,
      securityLevel: relationalStore.SecurityLevel.S1,
      customDir: relDir,
    };
    let rdb: relationalStore.RdbStore | undefined = undefined;
    try {
      rdb = await relationalStore.getRdbStore(ctx, cfg);
      const tables: string[] = [
        'transcript_lines', 'memory_events', 'memory_items', 'things', 'thing_records', 'thing_watch_state',
        'topics', 'topic_spans', 'topic_marks', 'marks', 'env_sounds', 'location_points', 'location_places',
        'nights', 'night_events', 'night_dreams', 'night_feedback', 'voiceprint_people', 'voiceprint_samples',
        'skill_cards', 'skill_runs', 'reviews', 'ask_conversations', 'ask_messages',
      ];
      const store: RowStore = new RowStore();
      for (let t = 0; t < tables.length; t++) {
        const table: string = tables[t];
        try {
          const rs: relationalStore.ResultSet = await rdb.querySql(`SELECT * FROM ${table}`);
          while (rs.goToNextRow()) {
            const v: Record<string, Object> = {};
            const cols: number = rs.columnNames.length;
            for (let c = 0; c < cols; c++) {
              const col: string = rs.columnNames[c];
              const typ: relationalStore.ColumnType = rs.getColumnTypeSync(c);
              if (typ === relationalStore.ColumnType.BLOB) {
                const blob: Uint8Array = rs.getBlob(c);
                const b64: string = OrigRestore.base64(blob);
                const wrap: Record<string, Object> = {};
                wrap['blob'] = b64;
                v[col] = wrap;
              } else if (typ === relationalStore.ColumnType.NULL) {
                v[col] = '';
              } else if (typ === relationalStore.ColumnType.INTEGER) {
                v[col] = rs.getLong(c);
              } else if (typ === relationalStore.ColumnType.REAL) {
                v[col] = rs.getDouble(c);
              } else {
                v[col] = rs.getString(c);
              }
            }
            store.add(table, v);
          }
          rs.close();
        } catch (e) {
          log('full_table_skip', `${table}:${e}`);
        }
      }
      let settings: Record<string, Object> = {};
      if (fileIo.accessSync(`${outerDir}/settings.json`)) {
        try {
          settings = JSON.parse(readText(`${outerDir}/settings.json`)) as Record<string, Object>;
        } catch (e) {
          // ignore
        }
      }
      let secrets: Record<string, Object> = {};
      if (fileIo.accessSync(`${outerDir}/secrets.json`)) {
        try {
          secrets = JSON.parse(readText(`${outerDir}/secrets.json`)) as Record<string, Object>;
        } catch (e) {
          // ignore
        }
      }
      const filesRoot: string = fileIo.accessSync(`${outerDir}/files`) ? `${outerDir}/files` : '';
      await OrigRestore.convertRows(ctx, store, outDir, out, filesRoot, settings, secrets);
      out.ok = true;
    } catch (e) {
      out.err = `读取原版数据库失败：${e}`;
    } finally {
      try {
        if (rdb !== undefined) {
          await rdb.close();
        }
      } catch (e) {
        // ignore
      }
      try {
        for (let i = 0; i < 3; i++) {
          const suffix: string = i === 0 ? '' : (i === 1 ? '-wal' : '-shm');
          try {
            if (fileIo.accessSync(dbDst + suffix)) {
              fileIo.unlinkSync(dbDst + suffix);
            }
          } catch (e) {
            // ignore
          }
        }
      } catch (e) {
        // ignore
      }
    }
  }

  private static base64(bytes: Uint8Array): string {
    const chars: string = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
    let out: string = '';
    let i: number = 0;
    const len: number = bytes.length;
    while (i + 2 < len) {
      const b0: number = bytes[i];
      const b1: number = bytes[i + 1];
      const b2: number = bytes[i + 2];
      out += chars.charAt(b0 >> 2);
      out += chars.charAt(((b0 & 3) << 4) | (b1 >> 4));
      out += chars.charAt(((b1 & 15) << 2) | (b2 >> 6));
      out += chars.charAt(b2 & 63);
      i += 3;
    }
    const rem: number = len - i;
    if (rem === 1) {
      const t0: number = bytes[i];
      out += chars.charAt(t0 >> 2);
      out += chars.charAt((t0 & 3) << 4);
      out += '==';
    } else if (rem === 2) {
      const t0: number = bytes[i];
      const t1: number = bytes[i + 1];
      out += chars.charAt(t0 >> 2);
      out += chars.charAt(((t0 & 3) << 4) | (t1 >> 4));
      out += chars.charAt((t1 & 15) << 2);
      out += '=';
    }
    return out;
  }

  private static b64Index(ch: string): number {
    const s: string = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
    return s.indexOf(ch);
  }

  /** 从 rows 里的 BLOB 值（{blob: base64} 或直接 base64 字符串）取字节。 */
  private static blobBytes(v: Object | undefined | null): Uint8Array {
    if (v === undefined || v === null) {
      return new Uint8Array(0);
    }
    let b64: string = '';
    if (typeof v === 'string') {
      b64 = v as string;
    } else {
      const o: Record<string, Object> = v as Record<string, Object>;
      if (o['blob'] !== undefined) {
        b64 = txt(o['blob']);
      } else if (o['base64'] !== undefined) {
        b64 = txt(o['base64']);
      } else {
        return new Uint8Array(0);
      }
    }
    b64 = b64.replace(/\s+/g, '');
    const out: number[] = [];
    let i: number = 0;
    while (i + 3 < b64.length) {
      const c0: number = OrigRestore.b64Index(b64.charAt(i));
      const c1: number = OrigRestore.b64Index(b64.charAt(i + 1));
      const c2: number = OrigRestore.b64Index(b64.charAt(i + 2));
      const c3: number = OrigRestore.b64Index(b64.charAt(i + 3));
      if (c0 < 0 || c1 < 0) {
        break;
      }
      out.push((c0 << 2) | (c1 >> 4));
      if (c2 >= 0) {
        out.push(((c1 & 15) << 4) | (c2 >> 2));
      }
      if (c2 >= 0 && c3 >= 0) {
        out.push(((c2 & 3) << 6) | c3);
      }
      i += 4;
    }
    const bytes: Uint8Array = new Uint8Array(out.length);
    for (let k = 0; k < out.length; k++) {
      bytes[k] = out[k];
    }
    return bytes;
  }

  private static writeNative(outDir: string, rel: string, body: string): void {
    const full: string = `${outDir}/${rel}`;
    const idx: number = full.lastIndexOf('/');
    ensureDir(full.substring(0, idx));
    writeText(full, body);
  }

  private static copyAssets(srcFilesRoot: string, outDir: string): number {
    if (srcFilesRoot === '' || !fileIo.accessSync(srcFilesRoot)) {
      return 0;
    }
    let n: number = 0;
    // skills/overrides.json、skills/prompts/*.md、skills/mine/my_*/{skill.json,prompt.md,default.md}
    const skillsSrc: string = `${srcFilesRoot}/skills`;
    if (fileIo.accessSync(skillsSrc)) {
      try {
        copyDir(skillsSrc, `${outDir}/skills`);
        n++;
      } catch (e) {
        log('copy_skills_skip', `${e}`);
      }
    }
    // prompts/*.md → 原生 prompts/
    const promptsSrc: string = `${srcFilesRoot}/prompts`;
    if (fileIo.accessSync(promptsSrc)) {
      ensureDir(`${outDir}/prompts`);
      const names: string[] = fileIo.listFileSync(promptsSrc);
      for (let i = 0; i < names.length; i++) {
        if (names[i].endsWith('.md')) {
          fileIo.copyFileSync(`${promptsSrc}/${names[i]}`, `${outDir}/prompts/${names[i]}`);
          n++;
        }
      }
    }
    return n;
  }

  private static async convertRows(ctx: common.Context, store: RowStore, outDir: string, out: ConvertResult,
    filesRoot: string, settings: Record<string, Object>, secrets: Record<string, Object>): Promise<void> {
    // 先准备好人物名映射、原话行映射
    const peopleName: Map<string, string> = new Map<string, string>();
    const peopleCreated: Map<string, number> = new Map<string, number>();
    const people: Record<string, Object>[] = store.list('voiceprint_people');
    for (let i = 0; i < people.length; i++) {
      peopleName.set(txt(people[i]['id']), txt(people[i]['name']));
      peopleCreated.set(txt(people[i]['id']), intOf(people[i]['createdAt']));
    }

    // ── 1. 原话 transcript_lines → transcripts/<day>.jsonl ─────────────
    const trRows: Record<string, Object>[] = store.list('transcript_lines');
    const linesByDay: Map<string, Record<string, Object>[]> = new Map<string, Record<string, Object>[]>();
    for (let i = 0; i < trRows.length; i++) {
      const r: Record<string, Object> = trRows[i];
      const day: string = dayKey(intOf(r['startAt']));
      let arr: Record<string, Object>[] | undefined = linesByDay.get(day);
      if (arr === undefined) {
        arr = [];
        linesByDay.set(day, arr);
      }
      arr.push(r);
    }
    const lineRefById: Map<string, Record<string, Object>> = new Map<string, Record<string, Object>>();
    const daySortedRows: Map<string, Record<string, Object>[]> = new Map<string, Record<string, Object>[]>();
    const dayList: string[] = [];
    linesByDay.forEach((arr: Record<string, Object>[], day: string) => {
      arr.sort((a: Record<string, Object>, b: Record<string, Object>) => {
        const d: number = intOf(a['startAt']) - intOf(b['startAt']);
        return d !== 0 ? d : intOf(a['id']) - intOf(b['id']);
      });
      dayList.push(day);
      daySortedRows.set(day, arr);
      const outLines: string[] = [];
      for (let i = 0; i < arr.length; i++) {
        const r: Record<string, Object> = arr[i];
        const id: string = `o_${txt(r['id'])}`;
        const startAt: number = intOf(r['startAt']);
        const endAt: number = intOf(r['endAt']);
        const personId: string = txt(r['speakerPersonId']);
        const spkName: string = txt(r['speakerName']) !== '' ? txt(r['speakerName']) : (peopleName.get(personId) ?? '');
        let speaker: number = 0;
        const tag: string = txt(r['speakerTag']);
        const sm: RegExpMatchArray | null = tag.match(/(\d+)/);
        if (sm !== null) {
          speaker = intOf(sm[1]);
        }
        const row: Record<string, Object> = {};
        row['id'] = id;
        row['day'] = day;
        row['startMs'] = startAt;
        row['durMs'] = Math.max(0, endAt - startAt);
        row['text'] = txt(r['text']);
        row['speaker'] = speaker;
        row['spkName'] = spkName;
        row['spkScore'] = r['speakerScore'] !== undefined && r['speakerScore'] !== null ? intOf(r['speakerScore']) : 0;
        row['spkTag'] = tag;
        row['spkProfile'] = '';
        row['at'] = startAt;
        row['model'] = '';
        row['segments'] = '[]';
        if (boolOf(r['speakerManual'])) {
          row['spkManual'] = true;
        }
        if (boolOf(r['textEditedAt'] !== undefined && r['textEditedAt'] !== null && r['textEditedAt'] !== 0)) {
          row['textManual'] = true;
          row['textEditedAt'] = intOf(r['textEditedAt']);
        }
        outLines.push(JSON.stringify(row));
        const ref: Record<string, Object> = {};
        ref['day'] = day;
        ref['idx'] = i + 1;
        lineRefById.set(txt(r['id']), ref);
      }
      OrigRestore.writeNative(outDir, `transcripts/${day}.jsonl`, outLines.join('\n') + '\n');
      out.transcripts += arr.length;
    });
    dayList.sort();
    out.days = dayList.length;

    // ── 2. 事件 memory_events → digest/<day>.json ──────────────────────
    const evRows: Record<string, Object>[] = store.list('memory_events');
    const evById: Map<string, Record<string, Object>> = new Map<string, Record<string, Object>>();
    const eventsByDay: Map<string, Record<string, Object>[]> = new Map<string, Record<string, Object>[]>();
    for (let i = 0; i < evRows.length; i++) {
      const r: Record<string, Object> = evRows[i];
      if (boolOf(r['deleted'])) {
        continue;
      }
      evById.set(txt(r['id']), r);
      const day: string = dayKey(intOf(r['startAt']));
      let arr: Record<string, Object>[] | undefined = eventsByDay.get(day);
      if (arr === undefined) {
        arr = [];
        eventsByDay.set(day, arr);
      }
      arr.push(r);
    }

    // 条目 memory_items
    const itemRows: Record<string, Object>[] = store.list('memory_items');
    const itemsByEvent: Map<string, Record<string, Object>[]> = new Map<string, Record<string, Object>[]>();
    const allItemsOut: Record<string, Object>[] = [];
    const todoState: Record<string, Object> = {};
    const doneIds: string[] = [];
    const hiddenIds: string[] = [];
    const acceptedIds: string[] = [];
    const ignoredIds: string[] = [];
    const strongIds: string[] = [];
    const doneAtMap: Record<string, string> = {};
    const doneHintMap: Record<string, string> = {};
    for (let i = 0; i < itemRows.length; i++) {
      const r: Record<string, Object> = itemRows[i];
      if (boolOf(r['deleted'])) {
        continue;
      }
      const eid: string = txt(r['eventId']);
      const ev: Record<string, Object> | undefined = evById.get(eid);
      const day: string = ev !== undefined ? dayKey(intOf(ev['startAt'])) : dayKey(intOf(r['createdAt']));
      const itemId: string = `oi_${txt(r['id'])}`;
      const content: string = txt(r['content']);
      const category: string = txt(r['category']) !== '' ? txt(r['category']) : txt(r['kind'], 'todo');
      const kind: string = txt(r['kind'], 'todo');
      const due: string = txt(r['dueText']) !== '' ? txt(r['dueText']) : txt(r['dueAt']);
      const who: string = txt(r['who']);
      const lineIdNum: number = intOf(r['lineId']);
      const rowId: string = lineIdNum > 0 ? `o_${lineIdNum}` : '';
      const dItem: Record<string, Object> = {};
      dItem['category'] = category;
      dItem['kind'] = kind;
      dItem['content'] = content;
      dItem['due'] = due;
      dItem['who'] = who;
      if (rowId !== '') {
        dItem['rowId'] = rowId;
      }
      let evArr: Record<string, Object>[] | undefined = itemsByEvent.get(eid);
      if (evArr === undefined) {
        evArr = [];
        itemsByEvent.set(eid, evArr);
      }
      evArr.push(dItem);
      const stored: Record<string, Object> = {};
      stored['id'] = itemId;
      stored['day'] = day;
      stored['category'] = category;
      stored['kind'] = kind;
      stored['content'] = content;
      stored['due'] = due;
      stored['who'] = who;
      stored['createdAt'] = intOf(r['createdAt']);
      if (rowId !== '') {
        stored['rowId'] = rowId;
      }
      allItemsOut.push(stored);
      out.items++;

      const status: string = txt(r['status'], 'Pending');
      if (status === 'Done') {
        doneIds.push(itemId);
        const da: number = intOf(r['doneAt']);
        if (da > 0) {
          doneAtMap[itemId] = dayKey(da);
        }
        const hintLine: number = intOf(r['doneHintLineId']);
        if (hintLine > 0) {
          const ref: Record<string, Object> | undefined = lineRefById.get(txt(hintLine));
          if (ref !== undefined) {
            doneHintMap[itemId] = `line:${txt(ref['day'])}:${txt(ref['idx'])}`;
          }
        }
      } else if (status === 'Ignored') {
        ignoredIds.push(itemId);
        hiddenIds.push(itemId);
      } else if (status === 'Accepted') {
        acceptedIds.push(itemId);
      }
      if (boolOf(r['strongReminder'])) {
        strongIds.push(itemId);
      }
    }

    for (let d = 0; d < dayList.length; d++) {
      const day: string = dayList[d];
      const evs: Record<string, Object>[] | undefined = eventsByDay.get(day);
      const dayRows: Record<string, Object>[] = daySortedRows.get(day) ?? [];
      const outEvents: Record<string, Object>[] = [];
      if (evs !== undefined) {
        evs.sort((a: Record<string, Object>, b: Record<string, Object>) => intOf(a['startAt']) - intOf(b['startAt']));
        for (let i = 0; i < evs.length; i++) {
          const r: Record<string, Object> = evs[i];
          const startAt: number = intOf(r['startAt']);
          const endAt: number = intOf(r['endAt']);
          let from: number = 0;
          let to: number = 0;
          for (let k = 0; k < dayRows.length; k++) {
            const s: number = intOf(dayRows[k]['startAt']);
            if (s >= startAt - 1000 && s <= endAt + 1000) {
              if (from === 0) {
                from = k + 1;
              }
              to = k + 1;
            }
          }
          if (from === 0) {
            from = 1;
            to = Math.max(1, Math.min(dayRows.length, 1));
            for (let k = 0; k < dayRows.length; k++) {
              if (intOf(dayRows[k]['startAt']) <= endAt) {
                to = k + 1;
              }
            }
          }
          const evOut: Record<string, Object> = {};
          evOut['from'] = from;
          evOut['to'] = Math.max(from, to);
          evOut['scene'] = txt(r['scene']);
          evOut['title'] = txt(r['title']);
          evOut['summary'] = txt(r['summary']);
          evOut['points'] = strArr(r['pointsJson']);
          evOut['people'] = strArr(r['peopleJson']);
          const place: string = txt(r['place']);
          if (place !== '') {
            evOut['place'] = place;
          }
          evOut['startMs'] = startAt;
          evOut['endMs'] = endAt;
          if (boolOf(r['starred'])) {
            evOut['starred'] = true;
            evOut['starredAt'] = intOf(r['starredAt']);
          }
          const editedAt: number = intOf(r['editedAt']);
          if (editedAt > 0) {
            evOut['editedAt'] = editedAt;
            evOut['origTitle'] = txt(r['originalTitle']);
            evOut['origSummary'] = txt(r['originalSummary']);
            evOut['origPoints'] = strArr(r['originalPointsJson']);
          }
          outEvents.push(evOut);
        }
      }
      const itemsForDay: Record<string, Object>[] = [];
      // 按 event 找 items（需按 day 分桶）
      const outItemsPerDay: Record<string, Object>[] = [];
      const evIdsForDay: string[] = [];
      if (evs !== undefined) {
        for (let i = 0; i < evs.length; i++) {
          evIdsForDay.push(txt(evs[i]['id']));
        }
      }
      for (let i = 0; i < evIdsForDay.length; i++) {
        const arr: Record<string, Object>[] | undefined = itemsByEvent.get(evIdsForDay[i]);
        if (arr !== undefined) {
          for (let k = 0; k < arr.length; k++) {
            outItemsPerDay.push(arr[k]);
          }
        }
      }
      const digest: Record<string, Object> = {};
      digest['events'] = outEvents;
      digest['items'] = outItemsPerDay;
      digest['doneIds'] = doneIds;
      OrigRestore.writeNative(outDir, `digest/${day}.json`, JSON.stringify(digest));
      out.events += outEvents.length;
    }
    // 即使某天没有 transcript 但有 digest，也要落 digest 文件（上面的循环只覆盖 dayList）
    eventsByDay.forEach((evs: Record<string, Object>[], day: string) => {
      if (dayList.indexOf(day) >= 0) {
        return;
      }
      const digest: Record<string, Object> = {};
      digest['events'] = [];
      digest['items'] = [];
      digest['doneIds'] = doneIds;
      OrigRestore.writeNative(outDir, `digest/${day}.json`, JSON.stringify(digest));
    });

    // items.json / todos_state.json / stars.json
    // 与 MemoryStore.saveItems 的原生格式保持一致：顶层就是 StoredItem[]（不再包 {items:[]}）。
    OrigRestore.writeNative(outDir, 'items.json', JSON.stringify(allItemsOut));
    todoState['done'] = doneIds;
    todoState['hidden'] = hiddenIds;
    todoState['manual'] = [];
    todoState['accepted'] = acceptedIds;
    todoState['ignored'] = ignoredIds;
    todoState['edited'] = [];
    todoState['strong'] = strongIds;
    todoState['doneAt'] = doneAtMap;
    todoState['doneHints'] = doneHintMap;
    const mergedMap: Record<string, Object> = {};
    todoState['merged'] = mergedMap;
    todoState['order'] = [];
    todoState['seeded'] = true;
    OrigRestore.writeNative(outDir, 'todos_state.json', JSON.stringify(todoState));
    out.todoState = true;

    // 星标事件单独落 stars.json
    const stars: Record<string, Object>[] = [];
    const dayOfEvent: Map<string, Record<string, Object>> = new Map<string, Record<string, Object>>();
    eventsByDay.forEach((evs: Record<string, Object>[], day: string) => {
      evs.sort((a: Record<string, Object>, b: Record<string, Object>) => intOf(a['startAt']) - intOf(b['startAt']));
      for (let i = 0; i < evs.length; i++) {
        const ref: Record<string, Object> = {};
        ref['day'] = day;
        ref['idx'] = i + 1;
        dayOfEvent.set(txt(evs[i]['id']), ref);
      }
    });
    for (let i = 0; i < evRows.length; i++) {
      const r: Record<string, Object> = evRows[i];
      if (boolOf(r['deleted']) || !boolOf(r['starred'])) {
        continue;
      }
      const ref: Record<string, Object> | undefined = dayOfEvent.get(txt(r['id']));
      if (ref === undefined) {
        continue;
      }
      const star: Record<string, Object> = {};
      star['day'] = ref['day'];
      star['from'] = ref['idx'];
      star['to'] = ref['idx'];
      star['title'] = txt(r['title']);
      star['at'] = intOf(r['starredAt']);
      stars.push(star);
    }
    OrigRestore.writeNative(outDir, 'stars.json', JSON.stringify(stars));

    // ── 3. 寻物 things / thing_records ────────────────────────────────
    const thingRows: Record<string, Object>[] = store.list('things');
    const thingRecRows: Record<string, Object>[] = store.list('thing_records');
    const thingMap: Map<string, Record<string, Object>> = new Map<string, Record<string, Object>>();
    let maxThingSeq: number = 0;
    for (let i = 0; i < thingRows.length; i++) {
      const r: Record<string, Object> = thingRows[i];
      const id: string = txt(r['id']);
      const aliases: string[] = strArr(r['aliasesJson']);
      const row: Record<string, Object> = {};
      row['id'] = id;
      row['name'] = txt(r['name']);
      row['aliases'] = aliases;
      row['owner'] = txt(r['owner']);
      row['createdAt'] = intOf(r['createdAt']);
      row['updatedAt'] = intOf(r['updatedAt']);
      row['deleted'] = boolOf(r['deleted']);
      thingMap.set(id, row);
      maxThingSeq = Math.max(maxThingSeq, intOf(r['id']));
    }
    const thingRecOut: Record<string, Object>[] = [];
    for (let i = 0; i < thingRecRows.length; i++) {
      const r: Record<string, Object> = thingRecRows[i];
      const row: Record<string, Object> = {};
      const srcLine: number = intOf(r['sourceLineId']);
      row['id'] = txt(r['id']);
      row['thingId'] = intOf(r['thingId']) > 0 ? txt(r['thingId']) : '';
      row['name'] = txt(r['name']);
      row['action'] = txt(r['action']);
      row['place'] = txt(r['place']);
      row['who'] = txt(r['who']);
      row['owner'] = txt(r['owner']);
      row['at'] = intOf(r['at']);
      row['sourceLineId'] = srcLine > 0 ? `o_${srcLine}` : '';
      row['sourceText'] = txt(r['sourceText']);
      row['status'] = txt(r['status'], 'Pending');
      row['origin'] = txt(r['origin'], 'Live');
      row['explicit'] = boolOf(r['explicit']);
      row['sameAsId'] = intOf(r['sameAsId']) > 0 ? txt(r['sameAsId']) : '';
      row['createdAt'] = intOf(r['createdAt']);
      row['acceptedAt'] = intOf(r['acceptedAt']);
      row['aliases'] = strArr(r['aliasesJson']);
      thingRecOut.push(row);
      maxThingSeq = Math.max(maxThingSeq, intOf(r['id']));
    }
    const thingsFile: Record<string, Object> = {};
    thingsFile['seq'] = maxThingSeq;
    const thingsArr: Record<string, Object>[] = [];
    thingMap.forEach((v: Record<string, Object>) => {
      thingsArr.push(v);
    });
    thingsFile['things'] = thingsArr;
    thingsFile['records'] = thingRecOut;
    OrigRestore.writeNative(outDir, 'things.json', JSON.stringify(thingsFile));
    const thingsState: Record<string, Object> = {};
    thingsState['watermark'] = 0;
    thingsState['enabled'] = true;
    thingsState['revision'] = 0;
    thingsState['failures'] = 0;
    thingsState['failedEnd'] = 0;
    OrigRestore.writeNative(outDir, 'things_state.json', JSON.stringify(thingsState));
    out.things = thingsArr.length;
    out.thingRecords = thingRecOut.length;

    // ── 4. 专题 topics + spans + marks ───────────────────────────────
    const topicRows: Record<string, Object>[] = store.list('topics');
    const spanRows: Record<string, Object>[] = store.list('topic_spans');
    const topicMarkRows: Record<string, Object>[] = store.list('topic_marks');
    const spansByTopic: Map<string, Record<string, Object>[]> = new Map<string, Record<string, Object>[]>();
    for (let i = 0; i < spanRows.length; i++) {
      const tid: string = txt(spanRows[i]['topicId']);
      let arr: Record<string, Object>[] | undefined = spansByTopic.get(tid);
      if (arr === undefined) {
        arr = [];
        spansByTopic.set(tid, arr);
      }
      arr.push(spanRows[i]);
    }
    const tmarksByTopic: Map<string, Record<string, Object>[]> = new Map<string, Record<string, Object>[]>();
    for (let i = 0; i < topicMarkRows.length; i++) {
      const tid: string = txt(topicMarkRows[i]['topicId']);
      let arr: Record<string, Object>[] | undefined = tmarksByTopic.get(tid);
      if (arr === undefined) {
        arr = [];
        tmarksByTopic.set(tid, arr);
      }
      arr.push(topicMarkRows[i]);
    }
    const topicsOut: Record<string, Object>[] = [];
    let maxTopicId: number = 0;
    for (let i = 0; i < topicRows.length; i++) {
      const r: Record<string, Object> = topicRows[i];
      const idNum: number = intOf(r['id']);
      maxTopicId = Math.max(maxTopicId, idNum);
      const tid: string = txt(r['id']);
      const spansOut: Record<string, Object>[] = [];
      const sArr: Record<string, Object>[] | undefined = spansByTopic.get(tid);
      if (sArr !== undefined) {
        sArr.sort((a: Record<string, Object>, b: Record<string, Object>) => intOf(a['startAt']) - intOf(b['startAt']));
        for (let k = 0; k < sArr.length; k++) {
          const sp: Record<string, Object> = {};
          sp['startAt'] = intOf(sArr[k]['startAt']);
          sp['endAt'] = intOf(sArr[k]['endAt']);
          spansOut.push(sp);
        }
      }
      const marksOut: Record<string, Object>[] = [];
      const mArr: Record<string, Object>[] | undefined = tmarksByTopic.get(tid);
      if (mArr !== undefined) {
        mArr.sort((a: Record<string, Object>, b: Record<string, Object>) => intOf(a['at']) - intOf(b['at']));
        for (let k = 0; k < mArr.length; k++) {
          const tm: Record<string, Object> = {};
          tm['at'] = intOf(mArr[k]['at']);
          marksOut.push(tm);
        }
      }
      const evId: string = txt(r['eventId']);
      const ev: Record<string, Object> | undefined = evById.get(evId);
      const evDay: string = ev !== undefined ? dayKey(intOf(ev['startAt'])) : '';
      let summary: string = '';
      if (ev !== undefined) {
        summary = txt(ev['summary']);
        if (summary === '') {
          summary = txt(ev['title']);
        }
      }
      const plannedStart: number = intOf(r['plannedStartAt']);
      const plannedEnd: number = intOf(r['plannedEndAt']);
      const plannedMinutes: number = plannedEnd > plannedStart && plannedStart > 0 ?
        Math.ceil((plannedEnd - plannedStart) / 60000) : 0;
      const t: Record<string, Object> = {};
      t['id'] = idNum;
      t['kind'] = txt(r['kind'], 'Normal');
      t['name'] = txt(r['name']);
      t['status'] = txt(r['status'], 'Ended');
      t['createdAt'] = intOf(r['createdAt']);
      t['plannedMinutes'] = plannedMinutes;
      t['plannedStartAt'] = plannedStart;
      t['plannedEndAt'] = plannedEnd;
      t['repeatMask'] = intOf(r['repeatRule']);
      t['endingNotifiedAt'] = intOf(r['endingNotifiedAt']);
      t['quietNotifiedAfter'] = intOf(r['quietNotifiedAfter']);
      t['spans'] = spansOut;
      t['marks'] = marksOut;
      t['summary'] = summary;
      t['sections'] = [];
      t['points'] = [];
      t['organized'] = '';
      t['verbatim'] = '';
      t['eventDay'] = evDay;
      t['eventId'] = evId !== '' && evId !== '0' ? txt(evId) : '';
      t['provider'] = '';
      t['error'] = txt(r['error']);
      t['revision'] = intOf(r['revision']);
      t['starred'] = boolOf(r['starred']);
      t['digestCount'] = 0;
      t['lateTryAt'] = 0;
      topicsOut.push(t);
    }
    const topicsFile: Record<string, Object> = {};
    topicsFile['seq'] = maxTopicId;
    topicsFile['list'] = topicsOut;
    OrigRestore.writeNative(outDir, 'topics.json', JSON.stringify(topicsFile));
    out.topics = topicsOut.length;

    // ── 5. 手动打点 marks ─────────────────────────────────────────────
    const markRows: Record<string, Object>[] = store.list('marks');
    const marksOut: Record<string, Object>[] = [];
    let maxMarkId: number = 0;
    for (let i = 0; i < markRows.length; i++) {
      const r: Record<string, Object> = markRows[i];
      maxMarkId = Math.max(maxMarkId, intOf(r['id']));
      const m: Record<string, Object> = {};
      m['id'] = intOf(r['id']);
      m['at'] = intOf(r['at']);
      m['beforeMs'] = intOf(r['beforeMillis'], 60000);
      m['afterMs'] = intOf(r['afterMillis'], 60000);
      m['label'] = txt(r['label']);
      m['source'] = txt(r['source'], 'Manual');
      m['createdAt'] = intOf(r['createdAt']);
      marksOut.push(m);
    }
    const marksFile: Record<string, Object> = {};
    marksFile['seq'] = maxMarkId;
    marksFile['list'] = marksOut;
    OrigRestore.writeNative(outDir, 'marks.json', JSON.stringify(marksFile));
    out.marks = marksOut.length;

    // ── 6. 日记 reviews(type=daily) ───────────────────────────────────
    const revRows: Record<string, Object>[] = store.list('reviews');
    for (let i = 0; i < revRows.length; i++) {
      const r: Record<string, Object> = revRows[i];
      if (txt(r['type'], 'daily') !== 'daily') {
        continue;
      }
      const day: string = normalDay(r['startDate']);
      if (day === '') {
        continue;
      }
      const outSections: Record<string, Object>[] = [];
      let rawSec: Object | undefined = r['sectionsJson'];
      if (rawSec !== undefined && rawSec !== null) {
        try {
          const arr: Object[] = typeof rawSec === 'string' ? JSON.parse(rawSec as string) as Object[] : rawSec as Object[];
          if (Array.isArray(arr)) {
            for (let k = 0; k < arr.length; k++) {
              const src: Record<string, Object> = rec(arr[k]);
              const sec: Record<string, Object> = {};
              sec['title'] = txt(src['title']);
              const linesIn: string[] = strArr(src['lines']);
              const linesOut: Record<string, Object>[] = [];
              for (let q = 0; q < linesIn.length; q++) {
                const ln: Record<string, Object> = {};
                ln['text'] = linesIn[q];
                ln['eventId'] = '';
                linesOut.push(ln);
              }
              sec['lines'] = linesOut;
              outSections.push(sec);
            }
          }
        } catch (e) {
          // sectionsJson 解析失败就保留空段落
        }
      }
      const doc: Record<string, Object> = {};
      doc['day'] = day;
      doc['at'] = intOf(r['generatedAt']);
      doc['ok'] = true;
      doc['brief'] = txt(r['brief']);
      doc['sections'] = outSections;
      doc['promptStamp'] = '';
      doc['model'] = txt(r['model']);
      doc['err'] = '';
      OrigRestore.writeNative(outDir, `diary/${day}.json`, JSON.stringify(doc));
      out.diary++;
    }

    // ── 7. 问问 ask_conversations / ask_messages → ask.json ───────────
    const convRows: Record<string, Object>[] = store.list('ask_conversations');
    const msgRows: Record<string, Object>[] = store.list('ask_messages');
    if (convRows.length > 0) {
      const msgsByConv: Map<string, Record<string, Object>[]> = new Map<string, Record<string, Object>[]>();
      for (let i = 0; i < msgRows.length; i++) {
        const cid: string = txt(msgRows[i]['conversationId']);
        let arr: Record<string, Object>[] | undefined = msgsByConv.get(cid);
        if (arr === undefined) {
          arr = [];
          msgsByConv.set(cid, arr);
        }
        arr.push(msgRows[i]);
      }
      const convsOut: Record<string, Object>[] = [];
      let maxConvId: number = 0;
      let lastConvId: number = 0;
      let lastConvAt: number = 0;
      for (let i = 0; i < convRows.length; i++) {
        const c: Record<string, Object> = convRows[i];
        const cid: string = txt(c['id']);
        maxConvId = Math.max(maxConvId, intOf(c['id']));
        const mArr: Record<string, Object>[] | undefined = msgsByConv.get(cid);
        const outMsgs: Record<string, Object>[] = [];
        let preview: string = '';
        let lastAt: number = intOf(c['createdAt']);
        if (mArr !== undefined) {
          mArr.sort((a: Record<string, Object>, b: Record<string, Object>) => intOf(a['at']) - intOf(b['at']));
          for (let k = 0; k < mArr.length; k++) {
            const mr: Record<string, Object> = mArr[k];
            const m: Record<string, Object> = {};
            m['id'] = intOf(mr['id']);
            // 原版 Room 里 AskRole 枚举落盘为 "User"/"Assistant"（首字母大写）；老测试里也有小写，
            // 统一按小写判定，否则原版备份导入后所有回答都会被当成用户气泡（#278 用户实测）。
            const roleRaw: string = txt(mr['role']).toLowerCase();
            m['role'] = (roleRaw === 'assistant' || roleRaw === 'ai') ? 'ai' : 'user';
            m['text'] = txt(mr['text']);
            m['srcs'] = [];
            m['at'] = intOf(mr['at']);
            m['streaming'] = false;
            m['progress'] = '';
            m['error'] = txt(mr['error']);
            outMsgs.push(m);
            if (m['role'] === 'user' && preview === '') {
              preview = txt(mr['text']);
            }
            lastAt = Math.max(lastAt, intOf(mr['at']));
          }
        }
        const co: Record<string, Object> = {};
        co['id'] = intOf(c['id']);
        co['title'] = txt(c['title']);
        co['createdAt'] = intOf(c['createdAt']);
        co['updatedAt'] = lastAt;
        co['preview'] = preview;
        co['msgs'] = outMsgs;
        convsOut.push(co);
        if (lastAt >= lastConvAt) {
          lastConvAt = lastAt;
          lastConvId = intOf(c['id']);
        }
      }
      const askFile: Record<string, Object> = {};
      askFile['seq'] = maxConvId + 1;
      askFile['currentId'] = lastConvId;
      askFile['convs'] = convsOut;
      OrigRestore.writeNative(outDir, 'ask.json', JSON.stringify(askFile));
      out.asks = convsOut.length;
    }

    // ── 8. 环境声音 env_sounds → env_sounds.jsonl ─────────────────────
    const envRows: Record<string, Object>[] = store.list('env_sounds');
    const envLines: string[] = [];
    for (let i = 0; i < envRows.length; i++) {
      const r: Record<string, Object> = envRows[i];
      const day: string = dayKey(intOf(r['startAt']));
      const row: Record<string, Object> = {};
      row['segmentId'] = txt(r['segmentId']);
      row['day'] = day;
      row['startAt'] = intOf(r['startAt']);
      row['endAt'] = intOf(r['endAt']);
      row['path'] = txt(r['path']);
      row['verdict'] = txt(r['verdict']);
      row['reason'] = txt(r['reason']);
      row['tags'] = strArr(r['tags']);
      row['sounds'] = strArr(r['sounds']);
      row['whole'] = [];
      row['gaps'] = [];
      row['availableGapSamples'] = 0;
      row['usedGapSamples'] = 0;
      row['gapFailed'] = false;
      row['skipped'] = boolOf(r['skipped']);
      row['hold'] = false;
      row['markMedia'] = boolOf(r['markMedia']);
      row['restored'] = boolOf(r['restored']);
      row['reportedWrong'] = boolOf(r['reportedWrong']);
      row['elapsedMs'] = intOf(r['elapsedMs']);
      envLines.push(JSON.stringify(row));
      out.env++;
    }
    if (envLines.length > 0) {
      OrigRestore.writeNative(outDir, 'env_sounds.jsonl', envLines.join('\n') + '\n');
    }

    // ── 9. 位置 location_points / location_places ─────────────────────
    const lpRows: Record<string, Object>[] = store.list('location_points');
    const ptsByDay: Map<string, Record<string, Object>[]> = new Map<string, Record<string, Object>[]>();
    for (let i = 0; i < lpRows.length; i++) {
      const r: Record<string, Object> = lpRows[i];
      const day: string = dayKey(intOf(r['at']));
      let arr: Record<string, Object>[] | undefined = ptsByDay.get(day);
      if (arr === undefined) {
        arr = [];
        ptsByDay.set(day, arr);
      }
      const p: Record<string, Object> = {};
      p['t'] = intOf(r['at']);
      p['lat'] = intOf(r['lat']);
      p['lng'] = intOf(r['lng']);
      p['acc'] = intOf(r['accuracy'], 999);
      arr.push(p);
      out.locations++;
    }
    ptsByDay.forEach((arr: Record<string, Object>[], day: string) => {
      arr.sort((a: Record<string, Object>, b: Record<string, Object>) => intOf(a['t']) - intOf(b['t']));
      OrigRestore.writeNative(outDir, `location/points-${day}.json`, JSON.stringify(arr));
    });
    const placeRows: Record<string, Object>[] = store.list('location_places');
    if (placeRows.length > 0) {
      const cache: Record<string, Object>[] = [];
      const manual: Record<string, Object>[] = [];
      for (let i = 0; i < placeRows.length; i++) {
        const r: Record<string, Object> = placeRows[i];
        const lat: number = intOf(r['lat']);
        const lng: number = intOf(r['lng']);
        const key: string = `${lat.toFixed(4)},${lng.toFixed(4)}`;
        const pc: Record<string, Object> = {};
        pc['key'] = key;
        pc['lat'] = lat;
        pc['lng'] = lng;
        pc['name'] = txt(r['name']);
        pc['address'] = txt(r['address']);
        pc['source'] = txt(r['source']);
        pc['at'] = intOf(r['at']);
        cache.push(pc);
        if (boolOf(r['home']) || txt(r['source']) === 'Manual') {
          const mp: Record<string, Object> = {};
          mp['lat'] = lat;
          mp['lng'] = lng;
          mp['name'] = txt(r['name']);
          mp['home'] = boolOf(r['home']);
          mp['at'] = intOf(r['at']);
          manual.push(mp);
        }
      }
      OrigRestore.writeNative(outDir, 'location/place_cache.json', JSON.stringify(cache));
      if (manual.length > 0) {
        OrigRestore.writeNative(outDir, 'location/manual_places.json', JSON.stringify(manual));
      }
    }

    // ── 10. 夜间睡眠 nights / night_events / night_dreams ─────────────
    const nightRows: Record<string, Object>[] = store.list('nights');
    const neRows: Record<string, Object>[] = store.list('night_events');
    const ndRows: Record<string, Object>[] = store.list('night_dreams');
    const neByNight: Map<string, Record<string, Object>[]> = new Map<string, Record<string, Object>[]>();
    for (let i = 0; i < neRows.length; i++) {
      const nid: string = txt(neRows[i]['nightId']);
      if (boolOf(neRows[i]['vetoed'])) {
        continue;
      }
      let arr: Record<string, Object>[] | undefined = neByNight.get(nid);
      if (arr === undefined) {
        arr = [];
        neByNight.set(nid, arr);
      }
      arr.push(neRows[i]);
    }
    const ndByNight: Map<string, Record<string, Object>[]> = new Map<string, Record<string, Object>[]>();
    for (let i = 0; i < ndRows.length; i++) {
      const nid: string = txt(ndRows[i]['nightId']);
      let arr: Record<string, Object>[] | undefined = ndByNight.get(nid);
      if (arr === undefined) {
        arr = [];
        ndByNight.set(nid, arr);
      }
      arr.push(ndRows[i]);
    }
    for (let i = 0; i < nightRows.length; i++) {
      const r: Record<string, Object> = nightRows[i];
      const nid: string = txt(r['id']);
      const startMs: number = intOf(r['start']);
      const endMs: number = intOf(r['end']);
      const stateRaw: string = txt(r['state']);
      let state: string = 'done';
      if (stateRaw === 'Interrupted' || stateRaw === 'interrupted') {
        state = 'interrupted';
      } else if (stateRaw === 'Recording' || stateRaw === 'recording') {
        state = 'interrupted';
      } else if (stateRaw === 'Ending' || stateRaw === 'ending') {
        state = 'done';
      }
      let payload: Record<string, Object> | undefined = undefined;
      try {
        payload = parseObj(r['payload']);
      } catch (e) {
        payload = undefined;
      }
      const eventsOut: Record<string, Object>[] = [];
      let snoreMs: number = 0;
      let coughCount: number = 0;
      let talkCount: number = 0;
      let loudCount: number = 0;
      const evArr: Record<string, Object>[] | undefined = neByNight.get(nid);
      if (evArr !== undefined) {
        evArr.sort((a: Record<string, Object>, b: Record<string, Object>) => intOf(a['start']) - intOf(b['start']));
        for (let k = 0; k < evArr.length; k++) {
          const er: Record<string, Object> = evArr[k];
          const kindRaw: string = txt(er['kind']);
          const kindLow: string = kindRaw.toLowerCase();
          let kind: string = '';
          if (kindLow === 'snore' || kindLow === 'snorebreak' || kindLow === 'snoring') {
            kind = 'snore';
          } else if (kindLow === 'cough') {
            kind = 'cough';
          } else if (kindLow === 'talk') {
            kind = 'talk';
          } else if (kindLow === 'loud') {
            kind = 'loud';
          } else {
            continue; // 醒来/中断/环境等事件鸿蒙睡眠事件无对应类型，摘要里仍计入时长
          }
          let ep: Record<string, Object> | undefined = undefined;
          try {
            ep = parseObj(er['payload']);
          } catch (e) {
            ep = undefined;
          }
          const eStart: number = intOf(er['start']);
          const eEnd: number = intOf(er['end']);
          const ev: Record<string, Object> = {};
          ev['kind'] = kind;
          ev['startMs'] = eStart;
          ev['endMs'] = eEnd;
          ev['score'] = 0;
          if (ep !== undefined) {
            ev['aboveDb'] = intOf(ep['aboveBackgroundDb'], 0);
            if (txt(ep['text']) !== '') {
              ev['text'] = txt(ep['text']);
            }
            if (boolOf(ep['mine'])) {
              ev['mine'] = true;
            }
            if (txt(ep['feedback']) !== '' && txt(ep['feedback']) !== 'None') {
              ev['feedback'] = txt(ep['feedback']).toLowerCase();
            }
          }
          eventsOut.push(ev);
          const dur: number = Math.max(0, eEnd - eStart);
          if (kind === 'snore') {
            snoreMs += dur;
          } else if (kind === 'cough') {
            coughCount++;
          } else if (kind === 'talk') {
            talkCount++;
          } else if (kind === 'loud') {
            loudCount++;
          }
        }
      }
      const dreamsOut: Record<string, Object>[] = [];
      const dArr: Record<string, Object>[] | undefined = ndByNight.get(nid);
      if (dArr !== undefined) {
        dArr.sort((a: Record<string, Object>, b: Record<string, Object>) => intOf(a['at']) - intOf(b['at']));
        for (let k = 0; k < dArr.length; k++) {
          const dr: Record<string, Object> = dArr[k];
          let dp: Record<string, Object> | undefined = undefined;
          try {
            dp = parseObj(dr['payload']);
          } catch (e) {
            dp = undefined;
          }
          const text: string = dp !== undefined ? txt(dp['text']) : '';
          if (text.trim() === '') {
            continue;
          }
          const dm: Record<string, Object> = {};
          dm['id'] = txt(dr['id']);
          dm['at'] = intOf(dr['at']);
          dm['text'] = text;
          dreamsOut.push(dm);
        }
      }
      const meta: Record<string, Object> = {};
      meta['id'] = `n${nid}`;
      meta['startMs'] = startMs;
      meta['endMs'] = endMs;
      meta['chunks'] = [];
      meta['bytes'] = 0;
      meta['state'] = state;
      meta['events'] = eventsOut;
      const summary: Record<string, Object> = {};
      summary['snoreMs'] = snoreMs;
      summary['coughCount'] = coughCount;
      summary['talkCount'] = talkCount;
      summary['loudCount'] = loudCount;
      summary['windows'] = 1;
      if (dreamsOut.length > 0) {
        meta['dreams'] = dreamsOut;
      }
      meta['summary'] = summary;
      meta['source'] = 'pcm-events';
      meta['confirmed'] = true;
      // 用 startMs 生成符合 SleepStore.list 目录名规则 yyyyMMdd-HHmmss 的 id
      const sd: Date = new Date(startMs);
      const sid: string = `${sd.getFullYear()}${pad2(sd.getMonth() + 1)}${pad2(sd.getDate())}-` +
        `${pad2(sd.getHours())}${pad2(sd.getMinutes())}${pad2(sd.getSeconds())}`;
      meta['id'] = sid;
      OrigRestore.writeNative(outDir, `sleep/${sid}/meta.json`, JSON.stringify(meta));
      out.nights++;
    }

    // ── 11. 声纹 voiceprint_people / voiceprint_samples ────────────────
    const vpRows: Record<string, Object>[] = store.list('voiceprint_samples');
    const vecList: number[][][] = [];
    const namesList: string[] = [];
    const secondsList: number[] = [];
    const speakerPeople: string[] = [];
    const speakerIds: string[] = [];
    // 先按 personId 聚合，再尽量对齐 Harmony 的「一组向量 = 一个人」结构：
    // Harmony speakers.json: names/persons/vectors 一一对应；原版每人多条样本，这里合并为同一人名下的多条向量。
    const byPerson: Map<string, Record<string, Object>[]> = new Map<string, Record<string, Object>[]>();
    for (let i = 0; i < vpRows.length; i++) {
      const r: Record<string, Object> = vpRows[i];
      const pid: string = txt(r['personId']);
      // 原版「本人」是隐含的 id=0（voiceprint_people 里没有这条），不能跳过，否则本人声纹整组丢失。
      if (pid === '' || pid === 'null') {
        continue;
      }
      let arr: Record<string, Object>[] | undefined = byPerson.get(pid);
      if (arr === undefined) {
        arr = [];
        byPerson.set(pid, arr);
      }
      arr.push(r);
    }
    const peopleOut: Record<string, Object>[] = [];
    byPerson.forEach((arr: Record<string, Object>[], pid: string) => {
      const isMe: boolean = pid === '0';
      const pname: string = isMe ? '我' : (peopleName.get(pid) ?? `人物${pid}`);
      const pidNum: number = isMe ? 0 : parseInt(pid, 10);
      const personVectors: number[][] = [];
      let totalMs: number = 0;
      for (let i = 0; i < arr.length; i++) {
        const bytes: Uint8Array = OrigRestore.blobBytes(arr[i]['vector']);
        if (bytes.length !== 768) { // 192 float32 小端
          continue;
        }
        const dv: DataView = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
        const vec: number[] = [];
        for (let k = 0; k < 192; k++) {
          vec.push(dv.getFloat32(k * 4, true));
        }
        personVectors.push(vec);
        totalMs += intOf(arr[i]['durationMillis']);
      }
      if (personVectors.length === 0) {
        return;
      }
      namesList.push(pname);
      vecList.push(personVectors);
      secondsList.push(totalMs > 0 ? totalMs / 1000 : personVectors.length);
      const po: Record<string, Object> = {};
      po['id'] = Number.isFinite(pidNum) ? pidNum : 0;
      po['name'] = pname;
      const createdVal: number | undefined = peopleCreated.get(pid);
      po['createdAt'] = createdVal !== undefined ? createdVal : 0;
      peopleOut.push(po);
      out.voiceprints += personVectors.length;
    });
    if (vecList.length > 0) {
      const speakers: Record<string, Object> = {};
      speakers['names'] = namesList;
      speakers['vectors'] = vecList;
      speakers['seconds'] = secondsList;
      speakers['people'] = peopleOut;
      OrigRestore.writeNative(outDir, 'voiceprint/speakers.json', JSON.stringify(speakers));
    }

    // ── 12. 技能卡 / 运行记录 ──────────────────────────────────────────
    const scRows: Record<string, Object>[] = store.list('skill_cards');
    const cardsOut: Record<string, Object>[] = [];
    for (let i = 0; i < scRows.length; i++) {
      const r: Record<string, Object> = scRows[i];
      const card: Record<string, Object> = {};
      card['id'] = txt(r['id']);
      card['skillId'] = txt(r['skillId']);
      card['skillName'] = txt(r['skillName']);
      card['icon'] = txt(r['icon']);
      card['date'] = normalDay(r['date']);
      card['at'] = intOf(r['at']);
      card['endAt'] = intOf(r['endAt']);
      card['entity'] = txt(r['entity']);
      card['title'] = txt(r['title']);
      card['summary'] = txt(r['summary']);
      card['fields'] = strArr(r['fieldsJson']);
      card['values'] = strArr(r['valuesJson']);
      card['evidenceLineIds'] = strArr(r['evidenceJson']);
      card['generatedAt'] = intOf(r['generatedAt']);
      card['manual'] = boolOf(r['manual']);
      const delAt: number = intOf(r['deletedAt']);
      if (delAt > 0) {
        card['deletedAt'] = delAt;
      }
      if (boolOf(r['phoneNotificationPending'])) {
        card['phoneNotificationPending'] = true;
      }
      cardsOut.push(card);
      out.skillCards++;
    }
    if (cardsOut.length > 0) {
      const cf: Record<string, Object> = {};
      cf['cards'] = cardsOut;
      OrigRestore.writeNative(outDir, 'skills/cards.json', JSON.stringify(cf));
    }
    const srRows: Record<string, Object>[] = store.list('skill_runs');
    const runsOut: Record<string, Object>[] = [];
    for (let i = 0; i < srRows.length; i++) {
      const r: Record<string, Object> = srRows[i];
      const run: Record<string, Object> = {};
      run['id'] = txt(r['id']);
      run['skillId'] = txt(r['skillId']);
      run['date'] = normalDay(r['date']);
      run['at'] = intOf(r['at']);
      run['trigger'] = txt(r['kind'], 'auto');
      run['result'] = boolOf(r['ok']) ? 'ok' : 'failed';
      run['detail'] = txt(r['result']);
      run['cardCount'] = 0;
      run['discarded'] = 0;
      run['tokens'] = intOf(r['tokens']);
      runsOut.push(run);
      out.skillRuns++;
    }
    if (runsOut.length > 0) {
      const rf: Record<string, Object> = {};
      rf['runs'] = runsOut;
      OrigRestore.writeNative(outDir, 'skills/runs.json', JSON.stringify(rf));
    }
    OrigRestore.copyAssets(filesRoot, outDir);

    // ── 13. 设置 / 凭据 ───────────────────────────────────────────────
    const prefs: Record<string, Object> = mapSettings(settings);
    const prefCount: number = Object.keys(prefs).length;
    if (prefCount > 0) {
      const sf: Record<string, Object> = {};
      sf['prefs'] = prefs;
      OrigRestore.writeNative(outDir, 'settings.json', JSON.stringify(sf));
      out.settings = prefCount;
    }
    const built: ConvertedSecrets = buildSecrets(settings, secrets);
    if (built.hasAny) {
      OrigRestore.writeNative(outDir, 'local_secrets.json', JSON.stringify(built.local));
      out.secrets = built.secretCount;
    }
    if (built.providersJson !== '') {
      OrigRestore.writeNative(outDir, 'providers.json', built.providersJson);
    }
    if (built.hotwordsJson !== '') {
      OrigRestore.writeNative(outDir, 'hotwords.json', built.hotwordsJson);
    }
    // 原版整理指令、原声保留策略、环境声音偏好：鸿蒙分文件存，不在 prefs 里。
    const rulesText: string = mapDigestRules(settings);
    if (rulesText !== '') {
      OrigRestore.writeNative(outDir, 'digest_rules.txt', rulesText);
    }
    const retentionJson: string = mapRetention(settings);
    if (retentionJson !== '') {
      OrigRestore.writeNative(outDir, 'retention.json', retentionJson);
    }
    const envSoundJson: string = mapEnvSound(settings);
    if (envSoundJson !== '') {
      OrigRestore.writeNative(outDir, 'env-sound.json', envSoundJson);
    }

    // 未映射表提示（便于排查，不阻断）
    const unmapped: string[] = [];
    store.tables.forEach((_v: Map<string, Record<string, Object>>, table: string) => {
      const known: string[] = [
        'transcript_lines', 'memory_events', 'memory_items', 'things', 'thing_records', 'thing_watch_state',
        'topics', 'topic_spans', 'topic_marks', 'marks', 'env_sounds', 'location_points', 'location_places',
        'nights', 'night_events', 'night_dreams', 'night_feedback', 'voiceprint_people', 'voiceprint_samples',
        'skill_cards', 'skill_runs', 'reviews', 'ask_conversations', 'ask_messages',
      ];
      if (known.indexOf(table) < 0) {
        unmapped.push(table);
      }
    });
    unmapped.sort();
    out.unmapped = unmapped.join(',');
  }
}
