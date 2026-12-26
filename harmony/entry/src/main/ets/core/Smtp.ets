/**
 * 邮件推送通道（SMTP）—— 清单 P3「多推送目标」的第一条，除坚果云之外的第二个落点。
 *
 * 口径照原版 `push/SmtpSender.kt`：
 *  - 465 隐式 TLS / 587 STARTTLS，AUTH LOGIN，MAIL FROM → RCPT TO → DATA；
 *  - 连接+握手+登录合计 60 秒，单次读写 15 秒；
 *  - 标题走 RFC2047，每 12 个码点一段 Base64，段间用 CRLF + 空格续行；
 *  - 正文 Base64 折 76 列；DATA 里以 "." 开头的行前面再补一个点；
 *  - 535/534/530/538 分「限流」和「授权码错」两种话说，421/450-452 说「稍后自动重试」。
 *
 * 与原版有意的两处不同（鸿蒙环境逼出来的，不是偷懒）：
 *  1. 不常驻连接池。App 进程随时可能被系统挂起，把 socket 留在内存里复用，回收时只会得到一个
 *     已经死掉的连接、「时好时坏」的失败反而更多。一次推送新建一次会话、发完 QUIT。
 *  2. 读响应不挂事件回调，用「累积缓冲 + 轮询取完整响应」。SMTP 响应可能多行（`250-` 续行到
 *     `250 `），回调里拼半行再判断很容易把一次响应拆成两次。
 */
import { socket } from '@kit.NetworkKit';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

const READ_TIMEOUT_MS: number = 15000;
const SESSION_TIMEOUT_MS: number = 60000;

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function sleep(ms: number): Promise<void> {
  return new Promise<void>((resolve: () => void) => {
    setTimeout(() => {
      resolve();
    }, ms);
  });
}

export interface SmtpConfig {
  host: string;
  port: number;
  account: string;
  password: string;
  to: string;
}

export interface MailBody {
  subject: string;
  /** 纯文本正文（没有附件时直接用，有附件时作正文第一段） */
  text: string;
  /** 日报 Markdown，作为 text/markdown 附件；空串表示不带附件 */
  attachName: string;
  attachText: string;
}

export interface MailResult {
  ok: boolean;
  /** SMTP 最后一跳的码（220/235/250/...），失败时是拒绝码；0 表示没连上 */
  code: number;
  err: string;
  /** 实际发出去的整封 MIME，供落盘自查（不含任何凭据） */
  eml?: string;
}

interface SmtpReply {
  code: number;
  text: string;
}

/** 服务端拒绝码 → 人话。规则同原版 `SmtpReplies`，不把限流说成密码错。 */
export function smtpFailure(code: number, server: string, cfg: SmtpConfig): string {
  let reason: string = server.replace(/\s+/g, ' ').trim();
  if (reason.length > 80) {
    reason = reason.substring(0, 80);
  }
  if (cfg.account !== '') {
    reason = reason.replace(cfg.account, '***');
  }
  if (cfg.password !== '') {
    reason = reason.replace(cfg.password, '***');
  }
  const said: string = reason === '' ? '' : `：${reason}`;
  // 整词匹配：separate/generate 里的 rate 不能把授权码错误误判成限流
  const limited: RegExp = /\bfrequen\w*|\btoo many\b|\brate[ -]?limit\w*|\blimit(ed|s)?\b|\brate\b|频繁|频率|稍后/i;
  if (code === 535 || code === 534 || code === 530 || code === 538) {
    if (limited.test(reason)) {
      return `邮箱服务器限制登录频率（${code}）${said}。稍等几分钟再试，不用改设置`;
    }
    return `邮件登录被拒（${code}）${said}。QQ/163 要用授权码不是登录密码，Gmail 要用应用专用密码`;
  }
  if (code === 421 || code === 450 || code === 451 || code === 452) {
    return `邮件服务暂时不收（${code}）${said}。稍后重试，或检查当天发信额度`;
  }
  if (code >= 500) {
    return `邮件服务器拒绝（${code}）${said}`;
  }
  return `邮件服务器回了 ${code}${said}`;
}

/** 标题：RFC2047，每 12 个码点一段，段间 CRLF + 空格 */
export function rfc2047(text: string): string {
  const cps: string[] = Array.from(text);
  const enc: util.Base64Helper = new util.Base64Helper();
  const out: string[] = [];
  let i: number = 0;
  while (i < cps.length) {
    const chunk: string = cps.slice(i, i + 12).join('');
    const bytes: Uint8Array = util.TextEncoder.create('utf-8').encodeInto(chunk);
    out.push(`=?UTF-8?B?${enc.encodeToStringSync(bytes)}?=`);
    i += 12;
  }
  return out.join('\r\n ');
}

/** 正文/附件：Base64 折 76 列，行尾 CRLF */
export function base64Wrapped(text: string): string {
  const bytes: Uint8Array = util.TextEncoder.create('utf-8').encodeInto(text);
  const raw: string = new util.Base64Helper().encodeToStringSync(bytes, util.Type.MIME);
  return raw.replace(/\r?\n$/g, '');
}

function htmlEscape(s: string): string {
  return s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
}

function inline(text: string): string {
  return htmlEscape(text).replace(/\*\*(.+?)\*\*/g, '<strong>$1</strong>');
}

/** 我们自己的 Markdown 子集 → HTML：标题、无序列表、引用、加粗。 */
export function markdownHtml(md: string): string {
  const lines: string[] = md.split(/\r?\n/);
  const out: string[] = [];
  let inList: boolean = false;
  for (let i = 0; i < lines.length; i++) {
    const line: string = lines[i];
    let hashes: number = 0;
    while (hashes < line.length && line.charAt(hashes) === '#') {
      hashes++;
    }
    const bullet: boolean = line.startsWith('- ') || line.startsWith('* ');
    const blank: boolean = line.trim() === '';
    // 列表项之间夹空行是合法 Markdown（loose list），空行不该把列表拆成两个 ul
    if (bullet && !inList) {
      out.push('<ul>');
      inList = true;
    } else if (!bullet && !blank && inList) {
      out.push('</ul>');
      inList = false;
    }
    if (hashes >= 1 && hashes <= 6 && line.charAt(hashes) === ' ') {
      out.push(`<h${hashes}>${inline(line.substring(hashes + 1))}</h${hashes}>`);
    } else if (bullet) {
      out.push(`<li>${inline(line.substring(2))}</li>`);
    } else if (line.startsWith('> ')) {
      out.push(`<blockquote>${inline(line.substring(2))}</blockquote>`);
    } else if (line.trim() === '') {
      out.push('');
    } else {
      out.push(`${inline(line)}<br>`);
    }
  }
  if (inList) {
    out.push('</ul>');
  }
  return out.join('\n');
}

/** 组装整封 MIME；单独导出是为了能用脚本逐字节核对。 */
export function buildMime(cfg: SmtpConfig, body: MailBody): string {
  const headers: string =
    `From: ${cfg.account}\r\n` +
    `To: ${cfg.to}\r\n` +
    `Subject: ${rfc2047(body.subject)}\r\n` +
    `Date: ${new Date().toUTCString()}\r\n` +
    `MIME-Version: 1.0\r\n`;
  const htmlPart: string =
    'Content-Type: text/html; charset=UTF-8\r\nContent-Transfer-Encoding: base64\r\n\r\n' +
    `${base64Wrapped(markdownHtml(body.text))}\r\n`;
  if (body.attachName === '' || body.attachText === '') {
    return headers + htmlPart;
  }
  const boundary: string = `resound-${Date.now()}-${Math.floor(Math.random() * 100000)}`;
  const fileName: string = encodeURIComponent(body.attachName).replace(/\+/g, '%20');
  return headers +
    `Content-Type: multipart/mixed; boundary="${boundary}"\r\n\r\n` +
    `--${boundary}\r\n${htmlPart}` +
    `--${boundary}\r\n` +
    'Content-Type: text/markdown; charset=UTF-8\r\n' +
    `Content-Disposition: attachment; filename*=UTF-8''${fileName}\r\n` +
    'Content-Transfer-Encoding: base64\r\n\r\n' +
    `${base64Wrapped(body.attachText)}\r\n` +
    `--${boundary}--\r\n`;
}

/** DATA 段：行分隔统一 CRLF，以 "." 开头的行补一个点（否则会被当成结束符）。 */
export function dotStuff(mime: string): string {
  const lines: string[] = mime.split(/\r?\n/);
  const out: string[] = [];
  for (let i = 0; i < lines.length; i++) {
    out.push(lines[i].startsWith('.') ? `.${lines[i]}` : lines[i]);
  }
  return out.join('\r\n');
}

export class SmtpClient {
  private cfg: SmtpConfig;
  private tls: socket.TLSSocket | null = null;
  private tcp: socket.TCPSocket | null = null;
  private pending: string = '';
  private closed: boolean = false;
  private lastCode: number = 0;
  private useStartTls: boolean;

  constructor(cfg: SmtpConfig) {
    this.cfg = cfg;
    this.useStartTls = cfg.port !== 465;
  }

  /** 从缓冲里取一个完整响应；不足一行或多行没结束就返回 null。 */
  private takeReply(): SmtpReply | null {
    let idx: number = 0;
    let first: string = '';
    const texts: string[] = [];
    while (true) {
      const e: number = this.pending.indexOf('\r\n', idx);
      if (e < 0) {
        return null;
      }
      const line: string = this.pending.substring(idx, e);
      if (line.length < 3) {
        idx = e + 2;
        continue;
      }
      const codeStr: string = line.substring(0, 3);
      const sep: string = line.length > 3 ? line.substring(3, 4) : ' ';
      if (first === '') {
        first = codeStr;
      }
      texts.push(line.length > 4 ? line.substring(4) : '');
      idx = e + 2;
      if (sep !== '-') {
        this.pending = this.pending.substring(idx);
        const parsed: number = Number.parseInt(first);
        return { code: isNaN(parsed) ? -1 : parsed, text: texts.join(' ').trim() };
      }
    }
  }

  private feed(chunk: Uint8Array): void {
    this.pending += util.TextDecoder.create('utf-8').decodeToString(chunk);
    // 服务端胡说八道时别把内存吃满
    if (this.pending.length > 262144) {
      this.pending = this.pending.substring(this.pending.length - 65536);
    }
  }

  private async expect(code: number, stage: string): Promise<void> {
    const deadline: number = Date.now() + READ_TIMEOUT_MS;
    while (true) {
      const r: SmtpReply | null = this.takeReply();
      if (r !== null) {
        this.lastCode = r.code;
        if (r.code !== code) {
          throw new Error(smtpFailure(r.code, r.text, this.cfg));
        }
        return;
      }
      if (this.closed) {
        throw new Error(`邮件连接已断开（${stage}）：检查网络和 SMTP 服务后重试`);
      }
      if (Date.now() > deadline) {
        throw new Error(`${stage}超时：15 秒内没等到服务器响应`);
      }
      await sleep(20);
    }
  }

  private async write(text: string): Promise<void> {
    if (this.tls === null) {
      throw new Error('邮件连接还没建立');
    }
    // TLSSocket 的 send 只收 string | ArrayBuffer（TCPSocket 那边才是 { data } 对象）
    await this.tls.send(text);
  }

  private async command(cmd: string, code: number, stage: string): Promise<void> {
    await this.write(`${cmd}\r\n`);
    await this.expect(code, stage);
  }

  private localAddr(): socket.NetAddress {
    const a: socket.NetAddress = { address: '0.0.0.0', port: 0 };
    return a;
  }

  private remoteAddr(): socket.NetAddress {
    const a: socket.NetAddress = { address: this.cfg.host, port: this.cfg.port };
    return a;
  }

  private secureOptions(): socket.TLSSecureOptions {
    const o: socket.TLSSecureOptions = {};
    return o;
  }

  private attachTls(t: socket.TLSSocket): void {
    this.tls = t;
    t.on('message', (info: socket.SocketMessageInfo) => {
      this.feed(new Uint8Array(info.message));
    });
    t.on('close', () => {
      this.closed = true;
    });
    t.on('error', (err: Error) => {
      this.closed = true;
      log('smtp_socket_error', err.message);
    });
  }

  /** 建立会话并登录。失败抛出人话错误。login=false 只走到 EHLO —— 用来在没授权码时证明端口/加密方式能通。 */
  async open(login: boolean = true): Promise<void> {
    this.closed = false;
    this.pending = '';
    const started: number = Date.now();
    if (!this.useStartTls) {
      const t: socket.TLSSocket = socket.constructTLSSocketInstance();
      this.tls = t;
      // 监听必须在 bind 之后挂：先 on 再 bind，bind 会重置监听，服务器问候就永远收不到
      await t.bind(this.localAddr());
      this.attachTls(t);
      const opts: socket.TLSConnectOptions = { address: this.remoteAddr(), secureOptions: this.secureOptions() };
      const conn: Promise<void> = t.connect(opts);
      const connGuard: Promise<void> = new Promise<void>((resolve: () => void, reject: (e: Error) => void) => {
        setTimeout(() => {
          reject(new Error('连接邮件服务器超时（20 秒）：检查网络，或这个网络封了 465 端口'));
        }, 20000);
      });
      await Promise.race<void>([conn, connGuard]);
      log('smtp_tls_connected', `${this.cfg.host}:${this.cfg.port}`);
    } else {
      // 587：先明文连，STARTTLS 之后把这条连接升级成 TLS
      const c: socket.TCPSocket = socket.constructTCPSocketInstance();
      this.tcp = c;
      let plainClosed: boolean = false;
      c.on('close', () => {
        plainClosed = true;
      });
      await c.bind(this.localAddr());
      const tcpOpts: socket.TCPConnectOptions = { address: this.remoteAddr(), timeout: READ_TIMEOUT_MS };
      await c.connect(tcpOpts);
      // 明文阶段的 220 与 EHLO 先落在普通 TCP 上
      const greetDeadline: number = Date.now() + READ_TIMEOUT_MS;
      let greeted: boolean = false;
      c.on('message', (info: socket.SocketMessageInfo) => {
        this.feed(new Uint8Array(info.message));
      });
      while (!greeted) {
        const r: SmtpReply | null = this.takeReply();
        if (r !== null) {
          if (r.code !== 220) {
            throw new Error(smtpFailure(r.code, r.text, this.cfg));
          }
          greeted = true;
          break;
        }
        if (plainClosed) {
          throw new Error('邮件连接被服务器断开（握手阶段）');
        }
        if (Date.now() > greetDeadline) {
          throw new Error('握手超时：15 秒内没收到服务器问候');
        }
        await sleep(20);
      }
      await c.send({ data: 'EHLO resound.local\r\n' });
      const ehloDeadline: number = Date.now() + READ_TIMEOUT_MS;
      let ehloOk: boolean = false;
      while (!ehloOk) {
        const r: SmtpReply | null = this.takeReply();
        if (r !== null) {
          if (r.code !== 250) {
            throw new Error(smtpFailure(r.code, r.text, this.cfg));
          }
          ehloOk = true;
          break;
        }
        if (Date.now() > ehloDeadline) {
          throw new Error('EHLO 超时：服务器没回 250');
        }
        await sleep(20);
      }
      await c.send({ data: 'STARTTLS\r\n' });
      const stDeadline: number = Date.now() + READ_TIMEOUT_MS;
      let stOk: boolean = false;
      while (!stOk) {
        const r: SmtpReply | null = this.takeReply();
        if (r !== null) {
          if (r.code !== 220) {
            throw new Error(`服务器不接受 STARTTLS（${r.code}）：把端口改成 465 再试`);
          }
          stOk = true;
          break;
        }
        if (Date.now() > stDeadline) {
          throw new Error('STARTTLS 超时：服务器没回 220');
        }
        await sleep(20);
      }
      // 升级：这之后数据都走 tls，明文 tcp 不用再 close（文档明确说不需要）
      const up: socket.TLSSocket = socket.constructTLSSocketInstance(c);
      this.attachTls(up);
      const tlsOpts: socket.TLSConnectOptions = { address: this.remoteAddr(), secureOptions: this.secureOptions() };
      // 和 465 一样给握手加个上限：卡在 TLS 握手时用户只该等 20 秒，不该无限转圈
      const upConn: Promise<void> = up.connect(tlsOpts);
      const upGuard: Promise<void> = new Promise<void>((resolve: () => void, reject: (e: Error) => void) => {
        setTimeout(() => {
          reject(new Error('STARTTLS 升级握手超时（20 秒）：这个网络可能拦了 TLS 握手'));
        }, 20000);
      });
      await Promise.race<void>([upConn, upGuard]);
      log('smtp_starttls_ok', `${this.cfg.host}:${this.cfg.port}`);
      this.closed = false;
      this.pending = '';
    }
    if (!this.useStartTls) {
      await this.expect(220, '等待服务器问候');
    }
    await this.command('EHLO resound.local', 250, 'EHLO');
    if (!login) {
      this.lastCode = 250;
      log('smtp_ehlo_only', `${this.cfg.host}:${this.cfg.port}:${Date.now() - started}ms`);
      return;
    }
    const enc: util.Base64Helper = new util.Base64Helper();
    const account64: string = enc.encodeToStringSync(
      util.TextEncoder.create('utf-8').encodeInto(this.cfg.account));
    const pass64: string = enc.encodeToStringSync(
      util.TextEncoder.create('utf-8').encodeInto(this.cfg.password));
    await this.command('AUTH LOGIN', 334, 'AUTH LOGIN');
    await this.command(account64, 334, '发送账号');
    await this.command(pass64, 235, '发送授权码');
    log('smtp_login_ok', `${this.cfg.host}:${this.cfg.port}:${Date.now() - started}ms`);
  }

  /** 登录之后发一封；连接必须是已 open 的。mime 由调用方构造一次传入（boundary 每次不同，不能构造两遍）。 */
  async sendMail(mime: string): Promise<void> {
    await this.command(`MAIL FROM:<${this.cfg.account}>`, 250, 'MAIL FROM');
    await this.command(`RCPT TO:<${this.cfg.to}>`, 250, 'RCPT TO');
    await this.command('DATA', 354, 'DATA');
    const payload: string = dotStuff(mime);
    // 正文可能几十 KB，分块写，避免一次 send 把 socket 缓冲撑爆
    const CHUNK: number = 8192;
    let i: number = 0;
    while (i < payload.length) {
      await this.write(payload.substring(i, i + CHUNK));
      i += CHUNK;
    }
    await this.write('\r\n.\r\n');
    await this.expect(250, '投递');
    log('smtp_mail_ok', `${this.cfg.to}:${payload.length}b`);
  }

  async quit(): Promise<void> {
    try {
      if (this.tls !== null && !this.closed) {
        await this.write('QUIT\r\n');
      }
    } catch (e) {
      log('smtp_quit_error', `${e}`);
    }
    this.closeQuietly();
  }

  closeQuietly(): void {
    const t: socket.TLSSocket | null = this.tls;
    this.tls = null;
    if (t !== null) {
      t.off('message');
      try {
        t.close();
      } catch (e) {
        log('smtp_close_error', `${e}`);
      }
    }
    const c: socket.TCPSocket | null = this.tcp;
    this.tcp = null;
    if (c !== null) {
      try {
        c.off('message');
        c.close();
      } catch (e) {
        log('smtp_tcp_close_error', `${e}`);
      }
    }
    this.closed = true;
  }
}

/** 只验连通：连接 + EHLO + QUIT，不登录。没授权码时也能确认端口和加密方式对不对。 */
export async function probeSmtp(cfg: SmtpConfig): Promise<MailResult> {
  const client: SmtpClient = new SmtpClient(cfg);
  let settled: boolean = false;
  const guard: Promise<MailResult> = new Promise<MailResult>((resolve: (r: MailResult) => void) => {
    setTimeout(() => {
      if (!settled) {
        settled = true;
        client.closeQuietly();
        resolve({ ok: false, code: 0, err: '连接超时（60 秒）：检查网络或换 465 加密端口' });
      }
    }, SESSION_TIMEOUT_MS);
  });
  const work: Promise<MailResult> = (async (): Promise<MailResult> => {
    try {
      await client.open(false);
      await client.quit();
      settled = true;
      return { ok: true, code: 250, err: '' };
    } catch (e) {
      settled = true;
      client.closeQuietly();
      const msg: string = (e as Error).message ? (e as Error).message : `${e}`;
      log('smtp_probe_error', msg);
      return { ok: false, code: 0, err: msg };
    }
  })();
  return Promise.race<MailResult>([work, guard]);
}

/** 一次完整投递：连接 → 登录 → 发一封 → 退出。返回结果不抛异常，方便直接进 push_log。 */
export async function sendMailOnce(cfg: SmtpConfig, body: MailBody): Promise<MailResult> {
  if (cfg.host === '' || cfg.account === '' || cfg.password === '' || cfg.to === '') {
    return { ok: false, code: 0, err: '邮件推送还没配置完整（服务器/账号/授权码/收件人）' };
  }
  const client: SmtpClient = new SmtpClient(cfg);
  let settled: boolean = false;
  const eml: string = buildMime(cfg, body);
  const guard: Promise<MailResult> = new Promise<MailResult>((resolve: (r: MailResult) => void) => {
    setTimeout(() => {
      if (!settled) {
        settled = true;
        client.closeQuietly();
        resolve({ ok: false, code: 0, err: '邮件会话超时（60 秒）：检查网络或换 465 加密端口', eml: eml });
      }
    }, SESSION_TIMEOUT_MS);
  });
  const work: Promise<MailResult> = (async (): Promise<MailResult> => {
    try {
      await client.open();
      await client.sendMail(eml);
      await client.quit();
      settled = true;
      return { ok: true, code: 250, err: '', eml: eml };
    } catch (e) {
      settled = true;
      client.closeQuietly();
      const msg: string = (e as Error).message ? (e as Error).message : `${e}`;
      log('smtp_send_error', msg);
      return { ok: false, code: 0, err: msg, eml: eml };
    }
  })();
  return Promise.race<MailResult>([work, guard]);
}
