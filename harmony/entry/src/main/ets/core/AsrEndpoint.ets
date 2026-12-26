/**
 * #247 自定义转写地址规则（对齐原版 OpenAiEndpoint.kt / EndpointRules.kt）：
 *  - 自动匹配：填根地址或带 /v1 的地址，按「有版本号只保留版本；没版本先试 /v1 再试无版本」拼 /audio/transcriptions；
 *  - 完整地址：http/https 开头、有主机名、不含账号信息和 #，保留路径与查询参数；
 *  - 端点类型提示：https / 局域网 http / 公网 http（黄字警告）/ 非法（红字）。
 */

export const EP_HTTPS: string = 'https';
export const EP_LOCAL_HTTP: string = 'local';
export const EP_PUBLIC_HTTP: string = 'public';
export const EP_INVALID: string = 'invalid';

export const QWEN_ENDPOINT: string = 'https://dashscope.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation';
export const QWEN_MODEL: string = 'qwen-audio-3.1-asr-flash';

export interface EndpointCheck {
  kind: string;
  /** 合法时为空；非法时为红色提示文案。 */
  error: string;
  /** 公网 http 的黄字警告；其余为空。 */
  warning: string;
  tip: string;
}

interface ParsedUrl {
  scheme: string;
  host: string;
  path: string;
  hasQuery: boolean;
  hasFragment: boolean;
  hasUserInfo: boolean;
  raw: string;
}

function parse(input: string): ParsedUrl | null {
  const raw: string = input.trim();
  const m: RegExpMatchArray | null = raw.match(/^([A-Za-z][A-Za-z0-9+.-]*):\/\/([^\/?#]*)([^?#]*)(\?[^#]*)?(#.*)?$/);
  if (m === null) {
    return null;
  }
  const scheme: string = m[1].toLowerCase();
  const authority: string = m[2];
  if (authority === '') {
    return null;
  }
  const at: number = authority.lastIndexOf('@');
  const hasUserInfo: boolean = at >= 0;
  let hostPort: string = hasUserInfo ? authority.substring(at + 1) : authority;
  let host: string = hostPort;
  if (host.startsWith('[')) {
    const end: number = host.indexOf(']');
    host = end > 0 ? host.substring(1, end) : '';
  } else {
    const colon: number = host.indexOf(':');
    if (colon >= 0) {
      host = host.substring(0, colon);
    }
  }
  if (host.trim() === '') {
    return null;
  }
  const path: string = m[3] !== undefined ? m[3] : '';
  return {
    scheme: scheme,
    host: host.toLowerCase(),
    path: path,
    hasQuery: m[4] !== undefined && m[4] !== '',
    hasFragment: m[5] !== undefined && m[5] !== '',
    hasUserInfo: hasUserInfo,
    raw: raw,
  };
}

/** 是否局域网/本机地址（localhost、127.x、10.x、172.16-31.x、192.168.x、169.254.x、100.64-127.x、*.local、IPv6 本地）。 */
export function isLocalHost(host: string): boolean {
  const h: string = host.trim().toLowerCase();
  if (h === 'localhost' || h.endsWith('.local') || h.endsWith('.lan') || h === '::1') {
    return true;
  }
  if (h.indexOf(':') >= 0) {
    return h.startsWith('fc') || h.startsWith('fd') || h.startsWith('fe8') || h.startsWith('fe9') ||
      h.startsWith('fea') || h.startsWith('feb');
  }
  const parts: string[] = h.split('.');
  if (parts.length !== 4) {
    return false;
  }
  const p: number[] = [];
  for (let i = 0; i < parts.length; i++) {
    const n: number = Number(parts[i]);
    if (isNaN(n) || parts[i] === '' || Math.floor(n) !== n || n < 0 || n > 255) {
      return false;
    }
    p.push(n);
  }
  return p[0] === 127 || p[0] === 10 || (p[0] === 172 && p[1] >= 16 && p[1] <= 31) ||
    (p[0] === 192 && p[1] === 168) || (p[0] === 169 && p[1] === 254) || (p[0] === 100 && p[1] >= 64 && p[1] <= 127);
}

function hasVersion(path: string): boolean {
  return /\/v[0-9]+(?:beta[0-9]*)?\/?$/.test(path.replace(/\/+$/, ''));
}

/** 校验地址并返回类型与提示文案。mode: auto / full；api: openai / qwen。 */
export function inspectEndpoint(input: string, mode: string, api: string): EndpointCheck {
  const tip: string = api === 'qwen' ? '已预填北京地域地址，一般不用改。'
    : (mode === 'full' ? '按填写的地址请求，可带参数。' : '可填根地址或带 /v1 的地址。');
  const raw: string = input.trim();
  if (raw === '') {
    return {
      kind: EP_INVALID,
      error: mode === 'full' || api === 'qwen'
        ? '请填写 http:// 或 https:// 开头的完整地址。'
        : '请填写 http:// 或 https:// 开头的地址。',
      warning: '', tip: tip,
    };
  }
  const u: ParsedUrl | null = parse(raw);
  const full: boolean = mode === 'full' || api === 'qwen';
  if (u === null || (u.scheme !== 'http' && u.scheme !== 'https')) {
    return {
      kind: EP_INVALID,
      error: full ? '请填写 http:// 或 https:// 开头的完整地址，不含账号信息和 #。'
        : '请填写 http:// 或 https:// 开头的地址。',
      warning: '', tip: tip,
    };
  }
  if (full && (u.hasUserInfo || u.hasFragment)) {
    return {
      kind: EP_INVALID,
      error: '请填写 http:// 或 https:// 开头的完整地址，不含账号信息和 #。',
      warning: '', tip: tip,
    };
  }
  if (!full && (u.hasUserInfo || u.hasQuery || u.hasFragment)) {
    return {
      kind: EP_INVALID,
      error: '请填写 http:// 或 https:// 开头的地址，不含密钥、查询参数或 #。',
      warning: '', tip: tip,
    };
  }
  if (u.scheme === 'https') {
    return { kind: EP_HTTPS, error: '', warning: '', tip: tip };
  }
  if (isLocalHost(u.host)) {
    return { kind: EP_LOCAL_HTTP, error: '', warning: '', tip: tip };
  }
  return {
    kind: EP_PUBLIC_HTTP,
    error: '',
    warning: '未加密的公网连接，密钥和内容可能被截获，建议只在内网使用。',
    tip: tip,
  };
}

/** 生成候选转写地址列表（完整模式/千问单地址；自动模式可能两个）。非法返回空数组。 */
export function transcriptionUrls(input: string, mode: string, api: string): string[] {
  const out: string[] = [];
  const check: EndpointCheck = inspectEndpoint(input, mode, api);
  if (check.kind === EP_INVALID) {
    return out;
  }
  const raw: string = input.trim();
  if (mode === 'full' || api === 'qwen') {
    out.push(raw);
    return out;
  }
  const suffix: string = '/audio/transcriptions';
  let value: string = raw.replace(/\/+$/, '');
  let hadSuffix: boolean = false;
  if (value.endsWith(suffix)) {
    value = value.substring(0, value.length - suffix.length);
    hadSuffix = true;
  }
  const u: ParsedUrl | null = parse(value);
  const path: string = u !== null ? u.path.replace(/\/+$/, '') : '';
  if (hasVersion(path)) {
    // 去掉可能的结尾斜杠后保留版本号；有完整后缀时原样+后缀（不会重复）。
    out.push(raw.endsWith(suffix) ? raw.replace(/\/+$/, '') : `${value}${suffix}`);
    return out;
  }
  if (hadSuffix) {
    out.push(`${value}${suffix}`);
    out.push(`${value}/v1${suffix}`);
  } else {
    out.push(`${value}/v1${suffix}`);
    out.push(`${value}${suffix}`);
  }
  return out;
}

/** 把非法地址转成中文提示；合法返回空串（保存/拉取前统一调用）。 */
export function endpointError(input: string, mode: string, api: string): string {
  return inspectEndpoint(input, mode, api).error;
}
