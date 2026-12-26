/**
 * 原版 TaoSheng 备份 → 鸿蒙涛声 settings / 私有密钥映射。
 *
 * 原版 settings.json：{ group: { key: { type, value } } }
 * 原版 secrets.json ：{ store: { key: plainValue } }
 * 鸿蒙 settings.json：{ prefs: { key: value } }（由 RestorePending.importSettings 写入 taosheng_settings）
 * 鸿蒙 local_secrets.json / providers.json：只写本机沙箱，默认合并保留本机非空凭据。
 */
import { LocalSecretsData } from './LocalSecrets';

function rec(v: Object | undefined | null): Record<string, Object> {
  if (v === undefined || v === null) {
    const empty: Record<string, Object> = {};
    return empty;
  }
  return v as Record<string, Object>;
}

function text(v: Object | undefined | null): string {
  if (v === undefined || v === null) {
    return '';
  }
  return `${v}`;
}

function numOf(v: Object | undefined | null): number {
  if (v === undefined || v === null) {
    return 0;
  }
  if (typeof v === 'number') {
    return v as number;
  }
  const n: number = Number(`${v}`);
  return Number.isFinite(n) ? n : 0;
}

function asBool(v: Object | undefined | null): boolean {
  if (v === undefined || v === null) {
    return false;
  }
  if (typeof v === 'boolean') {
    return v as boolean;
  }
  const s: string = `${v}`;
  return s === 'true' || s === '1';
}

function group(settings: Record<string, Object>, name: string): Record<string, Object> {
  return rec(settings[name]);
}

/** 原版单个配置项的 value（兼容直接值 / {type,value} 包装）。 */
function sv(g: Record<string, Object>, key: string): Object | undefined {
  const item: Object | undefined = g[key];
  if (item === undefined || item === null) {
    return undefined;
  }
  if (typeof item === 'object') {
    const o: Record<string, Object> = item as Record<string, Object>;
    if (o['value'] !== undefined) {
      return o['value'];
    }
  }
  return item;
}

function sStr(g: Record<string, Object>, key: string, d: string = ''): string {
  const v: Object | undefined = sv(g, key);
  return v === undefined || v === null ? d : text(v);
}

function sNum(g: Record<string, Object>, key: string): number | undefined {
  const v: Object | undefined = sv(g, key);
  if (v === undefined || v === null) {
    return undefined;
  }
  const n: number = numOf(v);
  return Number.isFinite(n) ? n : undefined;
}

function sBool(g: Record<string, Object>, key: string): boolean | undefined {
  const v: Object | undefined = sv(g, key);
  if (v === undefined || v === null) {
    return undefined;
  }
  if (typeof v === 'boolean') {
    return v as boolean;
  }
  const s: string = text(v);
  if (s === 'true' || s === 'false') {
    return s === 'true';
  }
  return undefined;
}

/** 解析 JSON 字符串/对象；失败返回 undefined。 */
export function parseObj(v: Object | undefined | null): Record<string, Object> | undefined {
  if (v === undefined || v === null) {
    return undefined;
  }
  if (typeof v === 'object') {
    if (Array.isArray(v)) {
      return undefined;
    }
    return v as Record<string, Object>;
  }
  const s: string = `${v}`.trim();
  if (!s.startsWith('{')) {
    return undefined;
  }
  try {
    const o: Record<string, Object> = JSON.parse(s) as Record<string, Object>;
    return o;
  } catch (e) {
    return undefined;
  }
}

function clockOf(minutes: number): string {
  let m: number = Math.floor(minutes);
  if (!Number.isFinite(m) || m < 0) {
    m = 0;
  }
  m = m % 1440;
  const h: number = Math.floor(m / 60);
  const mm: number = m % 60;
  return `${h < 10 ? '0' + h : '' + h}:${mm < 10 ? '0' + mm : '' + mm}`;
}

/** 原版转写来源 → 鸿蒙 asrSource（官方云端暂不做，非本地/豆包都归自建）。 */
function mapAsrSource(v: string): string {
  const s: string = v.toLowerCase();
  if (s === 'local') {
    return 'local';
  }
  if (s.indexOf('doubao') >= 0 || s.indexOf('official') >= 0) {
    return 'doubao';
  }
  return 'custom';
}

/** 原版每日整理时间点（分钟数数组或 HH:MM）→ 鸿蒙 autoDigestTimes("HH:MM,...")。 */
function mapDigestTimes(v: Object | undefined | null): string {
  if (v === undefined || v === null) {
    return '';
  }
  const raw: string = text(v).trim();
  if (raw === '') {
    return '';
  }
  const parts: string[] = raw.replace(/[，;；]/g, ',').split(',');
  const mins: number[] = [];
  for (let i = 0; i < parts.length; i++) {
    const t: string = parts[i].trim();
    if (t === '') {
      continue;
    }
    let m: number = -1;
    if (t.indexOf(':') >= 0) {
      const hm: string[] = t.split(':');
      if (hm.length === 2) {
        const h: number = Number(hm[0]);
        const mm: number = Number(hm[1]);
        if (Number.isFinite(h) && Number.isFinite(mm) && h >= 0 && h <= 23 && mm >= 0 && mm <= 59) {
          m = Math.floor(h) * 60 + Math.floor(mm);
        }
      }
    } else {
      const n: number = Number(t);
      if (Number.isFinite(n)) {
        m = Math.floor(n);
      }
    }
    if (m >= 0 && m <= 1439 && mins.indexOf(m) < 0) {
      mins.push(m);
    }
  }
  mins.sort((a: number, b: number) => a - b);
  const out: string[] = [];
  for (let i = 0; i < mins.length; i++) {
    out.push(clockOf(mins[i]));
  }
  return out.join(',');
}

/** 原版设置 → 鸿蒙 taosheng_settings prefs。只翻译确实有对应项的键。 */
export function mapSettings(settings: Record<string, Object>): Record<string, Object> {
  const out: Record<string, Object> = {};
  const ui: Record<string, Object> = group(settings, 'ui');
  const theme: string = sStr(ui, 'theme', '');
  if (theme === 'Light' || theme === 'Dark' || theme === 'System') {
    out['theme'] = theme;
  }

  const quick: Record<string, Object> = group(settings, 'quick_prefs');
  const pauseQuick: number | undefined = sNum(quick, 'pauseMinutes');
  if (pauseQuick !== undefined && pauseQuick >= 1 && pauseQuick <= 60) {
    out['pauseMin'] = Math.floor(pauseQuick);
  }

  const digest: Record<string, Object> = group(settings, 'digest');
  const dPause: number | undefined = sNum(digest, 'pauseMinutes');
  if (dPause !== undefined && dPause >= 3 && dPause <= 60) {
    out['digestPauseMin'] = Math.floor(dPause);
  }
  const dMax: number | undefined = sNum(digest, 'maxWaitMinutes');
  if (dMax !== undefined && dMax >= 15 && dMax <= 240) {
    out['digestMaxWaitMin'] = Math.floor(dMax);
  }
  const dInterval: number | undefined = sNum(digest, 'interval');
  if (dInterval !== undefined && dInterval >= 5 && dInterval <= 240) {
    out['autoDigestIntervalMin'] = Math.floor(dInterval);
  }
  const dDeep: boolean | undefined = sBool(digest, 'deepThinking');
  if (dDeep !== undefined) {
    out['digestDeepThinking'] = dDeep;
  }
  const dSit: boolean | undefined = sBool(digest, 'includeSituation');
  if (dSit !== undefined) {
    out['includeSituation'] = dSit;
  }
  const dFail: boolean | undefined = sBool(digest, 'failoverEnabled');
  if (dFail !== undefined) {
    out['digestFailover'] = dFail;
  }
  const dMode: string = sStr(digest, 'digestMode', '');
  if (dMode === 'Interval') {
    out['autoDigestTimer'] = true;
    out['autoDigestMode'] = 'interval';
  } else if (dMode === 'TimePoints') {
    out['autoDigestTimer'] = true;
    out['autoDigestMode'] = 'time';
    const dTimes: string = mapDigestTimes(sv(digest, 'timePoints'));
    if (dTimes !== '') {
      out['autoDigestTimes'] = dTimes;
    }
  }

  const tr: Record<string, Object> = group(settings, 'transcribe');
  const src: string = sStr(tr, 'source', '');
  if (src !== '') {
    out['asrSource'] = mapAsrSource(src);
  }
  const lang: string = sStr(tr, 'localLanguage', '');
  if (lang !== '') {
    out['localLang'] = lang;
  }
  const tint: number | undefined = sNum(tr, 'interval');
  if (tint !== undefined && tint >= 5 && tint <= 240) {
    out['asrIntervalMin'] = Math.floor(tint);
  }
  const trt: boolean | undefined = sBool(tr, 'realtime');
  if (trt !== undefined) {
    out['asrRealtime'] = trt;
  }
  const twifi: boolean | undefined = sBool(tr, 'wifi');
  if (twifi !== undefined) {
    out['asrWifiOnly'] = twifi;
  }
  const dplan: boolean | undefined = sBool(tr, 'doubaoPlan');
  if (dplan !== undefined) {
    out['doubaoPlan'] = dplan;
  }
  const dfb: boolean | undefined = sBool(tr, 'doubaoFallback');
  if (dfb !== undefined) {
    out['doubaoFallback'] = dfb;
  }
  const customApi: string = sStr(tr, 'customApi', '').toLowerCase();
  // 原版通义（Qwen）通道固定用完整地址模式，且地址/模型存在 qwenEndpoint/qwenModel 下。
  const emodeRaw: string = sStr(tr, 'endpointMode', '').toLowerCase();
  const emode: string = customApi === 'qwen' ? 'full' : emodeRaw;
  if (emode === 'auto' || emode === 'full') {
    out['asrUrlMode'] = emode;
  }
  if (customApi === 'qwen' || customApi === 'openai') {
    out['asrApi'] = customApi;
  }
  const hotwords: Object | undefined = sv(tr, 'hotwords');
  if (hotwords !== undefined && hotwords !== null) {
    // hotwords.json 单独写；这里不重复塞 prefs
  }

  const night: Record<string, Object> = group(settings, 'night');
  let ns: Record<string, Object> | undefined = parseObj(sv(night, 'settings'));
  if (ns === undefined) {
    ns = night;
  }
  const nEnabled: boolean | undefined = sBool(ns, 'enabled');
  if (nEnabled !== undefined) {
    // 原版 night.enabled 是「夜间记录」总开关；鸿蒙对应 autoSleep（nightAuto 是「按时段自动 / 自己设」）。
    out['autoSleep'] = nEnabled;
  }
  const nFull: boolean | undefined = sBool(ns, 'fullNight');
  if (nFull !== undefined) {
    out['nightFullNight'] = nFull;
  }
  const nStart: number | undefined = sNum(ns, 'windowStartMinute');
  if (nStart !== undefined && nStart >= 0 && nStart <= 1439) {
    out['nightStartMin'] = Math.floor(nStart);
  }
  const nEnd: number | undefined = sNum(ns, 'windowEndMinute');
  if (nEnd !== undefined && nEnd >= 0 && nEnd <= 1439) {
    out['nightEndMin'] = Math.floor(nEnd);
  }
  // 原版 windows[] 是权威值：night 窗口带 auto/起止，nap 窗口带 enabled/起止，其余归自定义补觉段。
  const winsRaw: Object | undefined = sv(ns, 'windows');
  if (winsRaw !== undefined && winsRaw !== null && Array.isArray(winsRaw)) {
    const wins: Record<string, Object>[] = winsRaw as Record<string, Object>[];
    const extra: Record<string, Object>[] = [];
    for (let i = 0; i < wins.length; i++) {
      const w: Record<string, Object> = wins[i];
      if (w === undefined || w === null) {
        continue;
      }
      const kind: string = sStr(w, 'kind', '');
      const wid: string = sStr(w, 'id', '');
      const wEnabled: boolean | undefined = sBool(w, 'enabled');
      const wAuto: boolean | undefined = sBool(w, 'auto');
      const wStart: number | undefined = sNum(w, 'startMinute');
      const wEnd: number | undefined = sNum(w, 'endMinute');
      if (kind === 'Night' || wid === 'night') {
        out['nightAuto'] = wAuto !== undefined ? wAuto : false;
        if (wStart !== undefined && wStart >= 0 && wStart <= 1439) {
          out['nightStartMin'] = Math.floor(wStart);
        }
        if (wEnd !== undefined && wEnd >= 0 && wEnd <= 1439) {
          out['nightEndMin'] = Math.floor(wEnd);
        }
      } else if (kind === 'Nap' || wid === 'nap') {
        if (wEnabled !== undefined) {
          out['nightNap'] = wEnabled;
        }
        if (wStart !== undefined && wStart >= 0 && wStart <= 1439) {
          out['nightNapStartMin'] = Math.floor(wStart);
        }
        if (wEnd !== undefined && wEnd >= 0 && wEnd <= 1439) {
          out['nightNapEndMin'] = Math.floor(wEnd);
        }
      } else if (extra.length < 3) {
        const ex: Record<string, Object> = {};
        const wName: string = sStr(w, 'name', '').trim();
        ex['id'] = wid !== '' ? wid : `custom-${extra.length + 1}`;
        ex['name'] = wName !== '' ? wName : `补觉 ${extra.length + 1}`;
        ex['enabled'] = wEnabled !== undefined ? wEnabled : true;
        ex['startMinute'] = wStart !== undefined && wStart >= 0 && wStart <= 1439 ? Math.floor(wStart) : 8 * 60;
        ex['endMinute'] = wEnd !== undefined && wEnd >= 0 && wEnd <= 1439 ? Math.floor(wEnd) : 16 * 60;
        extra.push(ex);
      }
    }
    if (extra.length > 0) {
      out['nightCustomWindows'] = JSON.stringify(extra);
    }
  }
  const nRoom: boolean | undefined = sBool(ns, 'sharedRoom');
  if (nRoom !== undefined) {
    out['nightSharedRoom'] = nRoom;
  }
  const nInPush: boolean | undefined = sBool(ns, 'includeInPush');
  if (nInPush !== undefined) {
    out['nightIncludeInPush'] = nInPush;
  }
  const nLow: boolean | undefined = sBool(ns, 'lowBatteryReminder');
  if (nLow !== undefined) {
    out['nightLowBatteryReminder'] = nLow;
  }
  const nWeekly: boolean | undefined = sBool(ns, 'weeklyReport');
  if (nWeekly !== undefined) {
    out['nightWeeklyReport'] = nWeekly;
  }
  const nDream: boolean | undefined = sBool(ns, 'dreamPrompt');
  if (nDream !== undefined) {
    out['nightDreamPrompt'] = nDream;
  }
  const nModel: boolean | undefined = sBool(ns, 'personalModel');
  if (nModel !== undefined) {
    out['nightPersonalModel'] = nModel;
  }
  const nBreak: boolean | undefined = sBool(ns, 'breakReminder');
  if (nBreak !== undefined) {
    out['breakReminder'] = nBreak;
  }

  const review: Record<string, Object> = group(settings, 'review');
  const revPush: boolean | undefined = sBool(review, 'pushEnabled');
  if (revPush !== undefined) {
    out['autoPush'] = revPush;
  }
  const revAt: number | undefined = sNum(review, 'dailyAtMinutes');
  if (revAt !== undefined && revAt >= 0 && revAt <= 1439 && revPush === true) {
    out['autoPushAt'] = clockOf(revAt);
  }

  const diary: Record<string, Object> = group(settings, 'diary');
  const cloud: boolean | undefined = sBool(diary, 'cloudSync');
  if (cloud !== undefined) {
    out['diaryCloudSync'] = cloud;
  }

  const loc: Record<string, Object> = group(settings, 'location');
  const locOn: boolean | undefined = sBool(loc, 'enabled');
  if (locOn !== undefined) {
    out['locationOn'] = locOn;
  }
  const locLookup: boolean | undefined = sBool(loc, 'lookup');
  if (locLookup !== undefined) {
    out['locationLookup'] = locLookup;
  }

  const backup: Record<string, Object> = group(settings, 'backup');
  const bEnabled: boolean | undefined = sBool(backup, 'enabled');
  if (bEnabled !== undefined) {
    out['autoBackupV2'] = bEnabled;
  }
  const bKeep: number | undefined = sNum(backup, 'keep');
  if (bKeep !== undefined && bKeep > 0 && bKeep <= 365) {
    out['backupKeep'] = Math.floor(bKeep);
  }

  const capture: Record<string, Object> = group(settings, 'capture');
  const capAuto: boolean | undefined = sBool(capture, 'autoStart');
  if (capAuto !== undefined) {
    out['autoStart'] = capAuto;
  }
  return out;
}

/** 原版整理指令 digest.userRules → 鸿蒙 files/digest_rules.txt 文本（无规则返回空串）。 */
export function mapDigestRules(settings: Record<string, Object>): string {
  const digest: Record<string, Object> = group(settings, 'digest');
  return sStr(digest, 'userRules', '').trim().substring(0, 500);
}

/** 原版 transcribe.originalRetentionDays → 鸿蒙 files/retention.json（字段缺失返回空串）。 */
export function mapRetention(settings: Record<string, Object>): string {
  const tr: Record<string, Object> = group(settings, 'transcribe');
  const daysNum: number | undefined = sNum(tr, 'originalRetentionDays');
  if (daysNum === undefined) {
    return '';
  }
  let days: number = Math.floor(daysNum);
  if (days < 0) {
    days = 0;
  }
  if (days > 365) {
    days = 365;
  }
  let keep: boolean | undefined = sBool(tr, 'originalKeepStarred');
  if (keep === undefined) {
    keep = sBool(tr, 'keepStarred');
  }
  const p: Record<string, Object> = {};
  p['days'] = days;
  p['lastMs'] = 0;
  p['keepStarred'] = keep !== undefined ? keep : true;
  p['lastNote'] = '';
  p['lastText'] = '';
  p['lastAt'] = 0;
  return JSON.stringify(p);
}

/**
 * 原版 env-sound 偏好 → 鸿蒙 files/env-sound.json（组缺失返回空串）。
 * 旧版 MarkMedia 在原版迁移口径里归为 Keep；SkipTranscribe/NoDigest 原样保留。
 */
export function mapEnvSound(settings: Record<string, Object>): string {
  const g: Record<string, Object> = group(settings, 'env-sound');
  if (Object.keys(g).length === 0) {
    return '';
  }
  const enabled: boolean = sBool(g, 'enabled') === true;
  const mediaRaw: string = sStr(g, 'media', '');
  const media: string = mediaRaw === 'SkipTranscribe' || mediaRaw === 'NoDigest' ? mediaRaw : 'Keep';
  const atNum: number | undefined = sNum(g, 'enabledAt');
  const enabledAt: number = atNum !== undefined && atNum > 0 ? Math.floor(atNum) : 0;
  const tags: boolean | undefined = sBool(g, 'tags');
  const special: boolean | undefined = sBool(g, 'specialSounds');
  const showIn: boolean | undefined = sBool(g, 'showInSummaries');
  const out: Record<string, Object> = {};
  out['enabled'] = enabled;
  out['enabledAt'] = enabledAt;
  out['media'] = media;
  out['tags'] = tags !== undefined ? tags : true;
  out['specialSounds'] = special !== undefined ? special : true;
  out['showInSummaries'] = showIn !== undefined ? showIn : true;
  return JSON.stringify(out);
}
function pickTranscribeSecret(sec: Record<string, Object>, tr: Record<string, Object>): string {
  const custom: string = text(sec['customEncryptedKey']).trim();
  const qwen: string = text(sec['qwenEncryptedKey']).trim();
  const legacy: string = text(sec['encryptedKey']).trim();
  const plan: string = text(sec['planEncryptedKey']).trim();
  const api: string = text(sv(tr, 'customApi')).toLowerCase();
  const source: string = mapAsrSource(text(sv(tr, 'source')));
  if (source === 'doubao') {
    return plan !== '' ? plan : (legacy !== '' ? legacy : (custom !== '' ? custom : qwen));
  }
  if (api === 'qwen' && qwen !== '') {
    return qwen;
  }
  if (custom !== '') {
    return custom;
  }
  return legacy !== '' ? legacy : qwen;
}

export interface ConvertedSecrets {
  local: LocalSecretsData;
  providersJson: string;
  hotwordsJson: string;
  hasAny: boolean;
  secretCount: number;
}

/** 原版 secrets + 设置 → 鸿蒙本机私有文件内容（仅在用户显式恢复原版备份时迁移）。 */
export function buildSecrets(settings: Record<string, Object>, secrets: Record<string, Object>): ConvertedSecrets {
  const local: LocalSecretsData = {
    asr: { endpoint: '', model: 'sensevoice-small', apiKey: '', appTag: 'harmony', headers: [] },
    doubaoHeaders: [],
    minimax: { baseUrl: 'https://api.minimax.cn/v1', model: 'MiniMax-M3.1-Flash', apiKey: '' },
    ark: { baseUrl: 'https://ark.cn-beijing.volces.com/api/plan/v3', model: 'ark-code-latest', apiKey: '' },
    nutstore: { url: 'https://dav.jianguoyun.com', account: '', password: '', memoryRoot: '', backupRoot: '' },
    amap: { baseUrl: 'https://restapi.amap.com/v3/geocode/regeo', webKey: '' },
  };
  let count: number = 0;

  const tr: Record<string, Object> = group(settings, 'transcribe');
  const trSec: Record<string, Object> = rec(secrets['transcribe']);
  const asrKey: string = pickTranscribeSecret(trSec, tr);
  if (asrKey !== '') {
    local.asr.apiKey = asrKey;
    count++;
  }
  const qwenApi: boolean = text(sv(tr, 'customApi')).toLowerCase() === 'qwen';
  let source: string = text(sv(tr, qwenApi ? 'qwenEndpoint' : 'endpoint')).trim();
  if (source === '' && qwenApi) {
    source = 'https://dashscope.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation';
  }
  if (source !== '' && source.substring(0, 4) === 'http') {
    local.asr.endpoint = source;
  }
  let model: string = text(sv(tr, qwenApi ? 'qwenModel' : 'model')).trim();
  if (model === '' && qwenApi) {
    model = 'qwen-audio-3.1-asr-flash';
  }
  if (model !== '') {
    local.asr.model = model;
  }

  const locSec: Record<string, Object> = rec(secrets['location-secrets']);
  const amap: string = text(locSec['amap']).trim();
  if (amap !== '') {
    local.amap.webKey = amap;
    count++;
  }

  const backup: Record<string, Object> = group(settings, 'backup');
  const bSec: Record<string, Object> = rec(secrets['backup-secrets']);
  const acc: string = text(sv(backup, 'account')).trim();
  const pwd: string = text(bSec['password']).trim() !== '' ? text(bSec['password']).trim() : text(bSec['webDavPassword']).trim();
  if (acc !== '') {
    local.nutstore.account = acc;
  }
  if (pwd !== '') {
    local.nutstore.password = pwd;
    count++;
  }
  const bUrl: string = text(sv(backup, 'url')).trim();
  if (bUrl !== '' && bUrl.substring(0, 4) === 'http') {
    local.nutstore.url = bUrl;
  }

  const dSec: Record<string, Object> = rec(secrets['digest-secrets']);
  const providerSaved: string = text(sv(group(settings, 'llm-providers'), 'saved')).trim();
  const activeId: string = text(sv(group(settings, 'llm-providers'), 'activeId')).trim();
  const providers: Record<string, Object>[] = [];
  if (providerSaved !== '') {
    try {
      const arr: Object[] = JSON.parse(providerSaved) as Object[];
      if (Array.isArray(arr)) {
        for (let i = 0; i < arr.length; i++) {
          const o: Record<string, Object> = rec(arr[i]);
          const id: string = text(o['id']).trim();
          if (id === '' || id === 'official') {
            continue;
          }
          const name: string = text(o['name']).trim() !== '' ? text(o['name']).trim() : id;
          const baseUrl: string = text(o['baseUrl']).trim();
          const mdl: string = text(o['model']).trim();
          const key: string = text(dSec[`key-${id}`]).trim();
          if (key !== '') {
            count++;
          }
          if (id === 'minimax' && key !== '') {
            local.minimax.apiKey = key;
            if (baseUrl !== '') {
              local.minimax.baseUrl = baseUrl;
            }
            if (mdl !== '') {
              local.minimax.model = mdl;
            }
          } else if (id === 'ark' && key !== '') {
            local.ark.apiKey = key;
            if (baseUrl !== '') {
              local.ark.baseUrl = baseUrl;
            }
            if (mdl !== '') {
              local.ark.model = mdl;
            }
          }
          const item: Record<string, Object> = {};
          item['id'] = id;
          item['name'] = name;
          item['baseUrl'] = baseUrl;
          item['apiKey'] = key;
          item['model'] = mdl;
          item['enabled'] = true;
          providers.push(item);
        }
      }
    } catch (e) {
      // 保存的 provider 列表损坏：不阻断其他数据导入
    }
  }
  let providersJson: string = '';
  if (providers.length > 0) {
    const pf: Record<string, Object> = {};
    pf['primary'] = activeId;
    pf['items'] = providers;
    providersJson = JSON.stringify(pf);
  }

  const hotRaw: Object | undefined = sv(tr, 'hotwords');
  let hotJson: string = '';
  if (hotRaw !== undefined && hotRaw !== null) {
    try {
      if (typeof hotRaw === 'string') {
        const a: Object[] = JSON.parse(hotRaw) as Object[];
        if (Array.isArray(a) && a.length > 0) {
          const words: string[] = [];
          for (let i = 0; i < a.length; i++) {
            const w: string = text(a[i]).trim();
            if (w !== '' && words.indexOf(w) < 0) {
              words.push(w);
            }
          }
          if (words.length > 0) {
            const hf: Record<string, Object> = {};
            hf['words'] = words;
            hotJson = JSON.stringify(hf);
          }
        }
      }
    } catch (e) {
      // 热词格式异常忽略
    }
  }
  return {
    local: local,
    providersJson: providersJson,
    hotwordsJson: hotJson,
    hasAny: count > 0,
    secretCount: count,
  };
}
