/**
 * 本机私有密钥（#238）：所有第三方服务凭据都只落在应用沙箱 files/local_secrets.json，
 * 不打包进 HAP、不写日志、不随明文备份/设置导出携带。
 *
 * 兼容迁移：若 files/local_secrets.json 不存在，但旧包 rawfile/secrets.json 仍在
 * （仅用户本机的一次性迁移构建），读取后立即转存到沙箱文件；正式包 rawfile 不再含密钥。
 */
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';
export const LOCAL_SECRETS_NAME: string = 'local_secrets.json';
const LEGACY_RAWFILE: string = 'secrets.json';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

export interface HeaderPair {
  name: string;
  value: string;
}

export interface AsrLocal {
  endpoint: string;
  model: string;
  apiKey: string;
  appTag: string;
  /** #247 自定义请求头（只存本机私有文件，不随备份/导出携带，不打印值）。 */
  headers: HeaderPair[];
}

export interface ProviderLocal {
  baseUrl: string;
  model: string;
  apiKey: string;
}

export interface NutstoreLocal {
  url: string;
  account: string;
  password: string;
  memoryRoot: string;
  backupRoot: string;
}

export interface AmapLocal {
  baseUrl: string;
  webKey: string;
}

export interface LocalSecretsData {
  asr: AsrLocal;
  /** #247 豆包通道自定义请求头（与自建分开存，同样只在本机私有文件）。 */
  doubaoHeaders: HeaderPair[];
  minimax: ProviderLocal;
  ark: ProviderLocal;
  nutstore: NutstoreLocal;
  amap: AmapLocal;
}

interface RawHeader { name?: string; value?: string; }
interface RawAsr { endpoint?: string; model?: string; apiKey?: string; appTag?: string; headers?: RawHeader[]; }
interface RawProvider { baseUrl?: string; model?: string; apiKey?: string; }
interface RawNutstore { url?: string; account?: string; password?: string; memoryRoot?: string; backupRoot?: string; }
interface RawAmap { baseUrl?: string; webKey?: string; }
interface RawSecrets {
  asr?: RawAsr;
  doubaoHeaders?: RawHeader[];
  minimax?: RawProvider;
  ark?: RawProvider;
  nutstore?: RawNutstore;
  amap?: RawAmap;
}

function s(v: string | undefined): string {
  return v === undefined || v === null ? '' : `${v}`.trim();
}

export class LocalSecrets {
  static data: LocalSecretsData = LocalSecrets.defaults();
  static loaded: boolean = false;

  static defaults(): LocalSecretsData {
    return {
      asr: { endpoint: '', model: 'sensevoice-small', apiKey: '', appTag: 'harmony', headers: [] },
      doubaoHeaders: [],
      minimax: { baseUrl: 'https://api.minimax.cn/v1', model: 'MiniMax-M3.1-Flash', apiKey: '' },
      ark: { baseUrl: 'https://ark.cn-beijing.volces.com/api/plan/v3', model: 'ark-code-latest', apiKey: '' },
      nutstore: { url: 'https://dav.jianguoyun.com', account: '', password: '', memoryRoot: '', backupRoot: '' },
      amap: { baseUrl: 'https://restapi.amap.com/v3/geocode/regeo', webKey: '' },
    };
  }

  private static path(ctx: common.Context): string {
    return `${ctx.filesDir}/${LOCAL_SECRETS_NAME}`;
  }

  private static readText(path: string): string {
    const st: fileIo.Stat = fileIo.statSync(path);
    const buf: ArrayBuffer = new ArrayBuffer(st.size);
    const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
    const n: number = fileIo.readSync(f.fd, buf);
    fileIo.closeSync(f);
    return util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf.slice(0, n)));
  }

  private static writeText(path: string, text: string): void {
    const f: fileIo.File = fileIo.openSync(path,
      fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
    fileIo.writeSync(f.fd, text);
    fileIo.closeSync(f);
  }

  private static cleanHeaders(raw: RawHeader[] | undefined): HeaderPair[] {
    const out: HeaderPair[] = [];
    if (raw === undefined || raw === null) {
      return out;
    }
    for (let i = 0; i < raw.length; i++) {
      const h: RawHeader = raw[i];
      const name: string = s(h.name);
      const value: string = s(h.value);
      if (name !== '') {
        out.push({ name: name, value: value });
      }
    }
    return out;
  }

  private static applyRaw(raw: RawSecrets): LocalSecretsData {
    const d: LocalSecretsData = LocalSecrets.defaults();
    if (raw.asr) {
      d.asr.endpoint = s(raw.asr.endpoint);
      d.asr.model = s(raw.asr.model) !== '' ? s(raw.asr.model) : d.asr.model;
      d.asr.apiKey = s(raw.asr.apiKey);
      d.asr.appTag = s(raw.asr.appTag) !== '' ? s(raw.asr.appTag) : d.asr.appTag;
      d.asr.headers = LocalSecrets.cleanHeaders(raw.asr.headers);
    }
    d.doubaoHeaders = LocalSecrets.cleanHeaders(raw.doubaoHeaders);
    if (raw.minimax) {
      d.minimax.baseUrl = s(raw.minimax.baseUrl) !== '' ? s(raw.minimax.baseUrl) : d.minimax.baseUrl;
      d.minimax.model = s(raw.minimax.model) !== '' ? s(raw.minimax.model) : d.minimax.model;
      d.minimax.apiKey = s(raw.minimax.apiKey);
    }
    if (raw.ark) {
      d.ark.baseUrl = s(raw.ark.baseUrl) !== '' ? s(raw.ark.baseUrl) : d.ark.baseUrl;
      d.ark.model = s(raw.ark.model) !== '' ? s(raw.ark.model) : d.ark.model;
      d.ark.apiKey = s(raw.ark.apiKey);
    }
    if (raw.nutstore) {
      d.nutstore.url = s(raw.nutstore.url) !== '' ? s(raw.nutstore.url) : d.nutstore.url;
      d.nutstore.account = s(raw.nutstore.account);
      d.nutstore.password = s(raw.nutstore.password);
      d.nutstore.memoryRoot = s(raw.nutstore.memoryRoot);
      d.nutstore.backupRoot = s(raw.nutstore.backupRoot);
    }
    if (raw.amap) {
      d.amap.baseUrl = s(raw.amap.baseUrl) !== '' ? s(raw.amap.baseUrl) : d.amap.baseUrl;
      d.amap.webKey = s(raw.amap.webKey);
    }
    return d;
  }

  private static hasAny(d: LocalSecretsData): boolean {
    return d.asr.apiKey !== '' || d.ark.apiKey !== '' || d.minimax.apiKey !== '' ||
      d.nutstore.account !== '' || d.nutstore.password !== '' || d.amap.webKey !== '';
  }

  /** 读取本机密钥；文件不存在时尝试一次旧 rawfile 迁移并落盘。永不打印密钥内容。 */
  static load(ctx: common.Context, force: boolean = false): LocalSecretsData {
    if (LocalSecrets.loaded && !force) {
      return LocalSecrets.data;
    }
    LocalSecrets.data = LocalSecrets.defaults();
    const path: string = LocalSecrets.path(ctx);
    let fromFile: boolean = false;
    try {
      if (fileIo.accessSync(path)) {
        const raw: RawSecrets = JSON.parse(LocalSecrets.readText(path)) as RawSecrets;
        LocalSecrets.data = LocalSecrets.applyRaw(raw);
        fromFile = true;
      }
    } catch (e) {
      const err = e as BusinessError;
      log('local_secrets_read_error', `${err.code}`);
    }
    if (!fromFile) {
      try {
        const bytes: Uint8Array = ctx.resourceManager.getRawFileContentSync(LEGACY_RAWFILE);
        const text: string = util.TextDecoder.create('utf-8').decodeToString(bytes);
        const raw: RawSecrets = JSON.parse(text) as RawSecrets;
        const migrated: LocalSecretsData = LocalSecrets.applyRaw(raw);
        LocalSecrets.data = migrated;
        if (LocalSecrets.hasAny(migrated)) {
          LocalSecrets.persist(ctx);
          log('local_secrets_migrated_from_rawfile', 1);
        }
      } catch (e) {
        // 正常路径：正式包不再带 rawfile secrets.json，本机也没有历史文件 ⇒ 未配置。
        log('local_secrets_empty', 1);
      }
    }
    LocalSecrets.loaded = true;
    log('local_secrets_loaded', `file=${fromFile ? 1 : 0},asr=${LocalSecrets.data.asr.apiKey !== '' ? 1 : 0},ark=${LocalSecrets.data.ark.apiKey !== '' ? 1 : 0},nutstore=${LocalSecrets.data.nutstore.password !== '' ? 1 : 0},amap=${LocalSecrets.data.amap.webKey !== '' ? 1 : 0}`);
    return LocalSecrets.data;
  }

  private static persist(ctx: common.Context): boolean {
    try {
      LocalSecrets.writeText(LocalSecrets.path(ctx), JSON.stringify(LocalSecrets.data));
      return true;
    } catch (e) {
      const err = e as BusinessError;
      log('local_secrets_write_error', `${err.code}`);
      return false;
    }
  }

  static saveAsr(ctx: common.Context, endpoint: string, model: string, apiKey: string): boolean {
    LocalSecrets.load(ctx);
    LocalSecrets.data.asr.endpoint = s(endpoint);
    LocalSecrets.data.asr.model = s(model) !== '' ? s(model) : 'sensevoice-small';
    LocalSecrets.data.asr.apiKey = s(apiKey);
    const ok: boolean = LocalSecrets.persist(ctx);
    log('local_secrets_saved', `asr=${ok ? 1 : 0}`);
    return ok;
  }

  /** 保存某一转写通道的自定义请求头（source='custom' 写 asr.headers，'doubao' 写 doubaoHeaders）。 */
  static saveAsrHeaders(ctx: common.Context, source: string, headers: HeaderPair[]): boolean {
    LocalSecrets.load(ctx);
    const raw: RawHeader[] = [];
    for (let i = 0; i < headers.length; i++) {
      raw.push({ name: headers[i].name, value: headers[i].value });
    }
    const cleaned: HeaderPair[] = LocalSecrets.cleanHeaders(raw);
    if (source === 'doubao') {
      LocalSecrets.data.doubaoHeaders = cleaned;
    } else {
      LocalSecrets.data.asr.headers = cleaned;
    }
    const ok: boolean = LocalSecrets.persist(ctx);
    log('local_secrets_saved', `asr_headers_${source === 'doubao' ? 'doubao' : 'custom'}=${ok ? 1 : 0}:${cleaned.length}`);
    return ok;
  }

  /** 读取某一转写通道的自定义请求头（返回副本，调用方可自由修改）。 */
  static asrHeaders(ctx: common.Context, source: string): HeaderPair[] {
    const d: LocalSecretsData = LocalSecrets.load(ctx);
    const src: HeaderPair[] = source === 'doubao' ? d.doubaoHeaders : d.asr.headers;
    const out: HeaderPair[] = [];
    for (let i = 0; i < src.length; i++) {
      out.push({ name: src[i].name, value: src[i].value });
    }
    return out;
  }

  static saveArk(ctx: common.Context, apiKey: string): boolean {
    LocalSecrets.load(ctx);
    LocalSecrets.data.ark.apiKey = s(apiKey);
    const ok: boolean = LocalSecrets.persist(ctx);
    log('local_secrets_saved', `ark=${ok ? 1 : 0}`);
    return ok;
  }

  static saveNutstore(ctx: common.Context, url: string, account: string, password: string,
    memoryRoot: string, backupRoot: string): boolean {
    LocalSecrets.load(ctx);
    LocalSecrets.data.nutstore.url = s(url) !== '' ? s(url) : 'https://dav.jianguoyun.com';
    LocalSecrets.data.nutstore.account = s(account);
    LocalSecrets.data.nutstore.password = s(password);
    LocalSecrets.data.nutstore.memoryRoot = s(memoryRoot);
    LocalSecrets.data.nutstore.backupRoot = s(backupRoot);
    const ok: boolean = LocalSecrets.persist(ctx);
    log('local_secrets_saved', `nutstore=${ok ? 1 : 0}`);
    return ok;
  }

  static saveAmap(ctx: common.Context, webKey: string, baseUrl: string): boolean {
    LocalSecrets.load(ctx);
    LocalSecrets.data.amap.webKey = s(webKey);
    if (s(baseUrl) !== '') {
      LocalSecrets.data.amap.baseUrl = s(baseUrl);
    }
    const ok: boolean = LocalSecrets.persist(ctx);
    log('local_secrets_saved', `amap=${ok ? 1 : 0}`);
    return ok;
  }
}
