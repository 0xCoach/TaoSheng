/**
 * 邮件推送的配置与会话组织（清单 P3 的落地壳）。
 *
 * 为什么配置不跟坚果云一样打在 rawfile/secrets.json 里：坚果云那套是开发期塞进去的固定密钥，
 * 而邮箱授权码只有用户手里有、还可能换（QQ 邮箱可随时作废重发）。配置放 files/push_email.json，
 * 设置页能改能清空；设置页入口写死引导"QQ/163 用授权码不是登录密码"。
 *
 * 秘密只落本地私有目录，不进备份、不进推送日志。
 */
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { MailBody, MailResult, SmtpConfig, sendMailOnce, probeSmtp } from './Smtp';
import { dumpChunked } from './HilogDump';
import { Runtime } from './Runtime';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

export interface MailCfg {
  enabled: boolean;
  host: string;
  port: number;
  account: string;
  password: string;
  to: string;
  /** 是否把完整日报作为 .md 附件一起发 */
  attach: boolean;
}

export function mailDefaults(): MailCfg {
  const c: MailCfg = {
    enabled: false,
    host: 'smtp.qq.com',
    port: 465,
    account: '',
    password: '',
    to: '',
    attach: true,
  };
  return c;
}

export function mailReady(cfg: MailCfg): boolean {
  return cfg.host !== '' && cfg.account !== '' && cfg.password !== '' && cfg.to !== '' && cfg.port > 0;
}

/** 缺哪一项，直接说出来；设置页和推送失败提示共用这一句 */
export function mailMissing(cfg: MailCfg): string {
  const miss: string[] = [];
  if (cfg.host === '') {
    miss.push('SMTP 服务器');
  }
  if (cfg.port <= 0) {
    miss.push('端口');
  }
  if (cfg.account === '') {
    miss.push('发信邮箱');
  }
  if (cfg.password === '') {
    miss.push('授权码');
  }
  if (cfg.to === '') {
    miss.push('收件邮箱');
  }
  if (miss.length === 0) {
    return '';
  }
  return `邮件推送还缺：${miss.join('、')}`;
}

export class MailPush {
  private static path(ctx: common.Context): string {
    return `${ctx.filesDir}/push_email.json`;
  }

  static load(ctx: common.Context): MailCfg {
    const def: MailCfg = mailDefaults();
    try {
      if (!fileIo.accessSync(MailPush.path(ctx))) {
        return def;
      }
      const st: fileIo.Stat = fileIo.statSync(MailPush.path(ctx));
      const f: fileIo.File = fileIo.openSync(MailPush.path(ctx), fileIo.OpenMode.READ_ONLY);
      const buf: ArrayBuffer = new ArrayBuffer(st.size);
      fileIo.readSync(f.fd, buf);
      fileIo.closeSync(f);
      const text: string = util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
      const obj: MailCfg = JSON.parse(text) as MailCfg;
      if (obj === null || obj === undefined) {
        return def;
      }
      def.enabled = obj.enabled === true;
      def.host = obj.host ? obj.host : def.host;
      def.port = obj.port && obj.port > 0 ? obj.port : 465;
      def.account = obj.account ? obj.account : '';
      def.password = obj.password ? obj.password : '';
      def.to = obj.to ? obj.to : '';
      def.attach = obj.attach !== false;
      return def;
    } catch (e) {
      log('mail_cfg_load_error', `${e}`);
      return def;
    }
  }

  static save(ctx: common.Context, cfg: MailCfg): boolean {
    try {
      const f: fileIo.File = fileIo.openSync(MailPush.path(ctx),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(cfg));
      fileIo.closeSync(f);
      log('mail_cfg_saved', `${cfg.enabled}:${cfg.host}:${cfg.port}:${cfg.to}`);
      return true;
    } catch (e) {
      log('mail_cfg_save_error', `${e}`);
      return false;
    }
  }

  static clear(ctx: common.Context): void {
    try {
      if (fileIo.accessSync(MailPush.path(ctx))) {
        fileIo.unlinkSync(MailPush.path(ctx));
      }
      log('mail_cfg_cleared', 1);
    } catch (e) {
      log('mail_cfg_clear_error', `${e}`);
    }
  }

  private static toSmtp(cfg: MailCfg): SmtpConfig {
    const s: SmtpConfig = {
      host: cfg.host, port: cfg.port, account: cfg.account, password: cfg.password, to: cfg.to,
    };
    return s;
  }

  /**
   * 把刚发出去的那封 MIME 落到 files/export/last_mail.eml。
   * 只为自查：真机上发出去的信不是每封都能捡回来，落一份原文就能用标准邮件解析器逐字节核对
   * 标题编码、分块边界、附件文件名。里面只有正文，不含授权码。
   */
  private static saveEml(ctx: common.Context, eml: string | undefined): void {
    // 仅本地联调时保留最近一封 MIME 以便核对；正式使用不在沙箱长期留存已发邮件正文。
    if (!Runtime.allowDebugHooks || eml === undefined || eml === '') {
      return;
    }
    try {
      const dir: string = `${ctx.filesDir}/export`;
      if (!fileIo.accessSync(dir)) {
        fileIo.mkdirSync(dir);
      }
      const p: string = `${dir}/last_mail.eml`;
      const f: fileIo.File = fileIo.openSync(p,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, eml);
      fileIo.closeSync(f);
      log('mail_eml_saved', `${eml.length}b`);
      // 沙箱文件 hdc 直读被拒（uid=2000），整封 MIME 按块回放 hilog，电脑侧可直接拼回逐字节核对；
      // eml 只含 From/To/正文与附件，授权码走 AUTH 握手、不在其中。
      dumpChunked('mail_eml', eml);
    } catch (e) {
      log('mail_eml_save_error', `${e}`);
    }
  }

  /** 发日报：正文 = 日报全文（Markdown 渲染成 HTML），附件 = 同名 .md */
  static async sendDaily(ctx: common.Context, day: string, md: string): Promise<MailResult> {
    return MailPush.sendDoc(ctx, day, md, '日报');
  }

  /**
   * 发任意一份稿（日报 / 夜报…）：主题取正文第一个“# ”行，附件名带上稿件类型。
   * 夜报曾经复用 sendDaily，附件会写成“涛声日报-2026-W50.md”，收件人一眼看不出是什么。
   */
  static async sendDoc(ctx: common.Context, day: string, md: string, kind: string): Promise<MailResult> {
    const cfg: MailCfg = MailPush.load(ctx);
    const miss: string = mailMissing(cfg);
    if (miss !== '') {
      return { ok: false, code: 0, err: miss };
    }
    const head: string = (() => {
      const lines: string[] = md.split(/\r?\n/);
      for (let i = 0; i < lines.length; i++) {
        if (lines[i].startsWith('# ')) {
          return lines[i].substring(2).trim();
        }
      }
      return '';
    })();
    const subject: string = head !== '' ? head : `涛声${kind} ${day}`;
    const body: MailBody = {
      subject: subject,
      text: md,
      attachName: cfg.attach ? `涛声${kind}-${day}.md` : '',
      attachText: cfg.attach ? md : '',
    };
    const r: MailResult = await sendMailOnce(MailPush.toSmtp(cfg), body);
    MailPush.saveEml(ctx, r.eml);
    log(`mail_${kind === '日报' ? 'daily' : 'doc'}`, `${day}:${r.ok ? 1 : 0}:${r.err}`);
    return r;
  }

  /**
   * 设置页「测试发送」。分三段，缺一段就只验到那一段为止，别拿"没填授权码"当失败：
   *  1. 服务器/端口没填 → 直接说要填；
   *  2. 有服务器没授权码 → 只连上 + EHLO，返回 code 220 表示"链路通、没登录"；
   *  3. 都填了 → 真发一封测试邮件。
   */
  static async sendTest(ctx: common.Context): Promise<MailResult> {
    const cfg: MailCfg = MailPush.load(ctx);
    if (cfg.host === '' || cfg.port <= 0) {
      return { ok: false, code: 0, err: '先填 SMTP 服务器和端口（QQ 邮箱是 smtp.qq.com / 465）' };
    }
    if (cfg.password === '') {
      const p: MailResult = await probeSmtp(MailPush.toSmtp(cfg));
      if (p.ok) {
        log('mail_probe_ok', `${cfg.host}:${cfg.port}`);
        return { ok: true, code: 220, err: '' };
      }
      return p;
    }
    const miss: string = mailMissing(cfg);
    if (miss !== '') {
      return { ok: false, code: 0, err: miss };
    }
    const now: Date = new Date();
    const hh: string = `${now.getHours()}`.padStart(2, '0');
    const mm: string = `${now.getMinutes()}`.padStart(2, '0');
    const body: MailBody = {
      subject: '涛声推送测试',
      text: `这是一封测试邮件。\n\n收到它说明 ${cfg.host}:${cfg.port} 的账号与授权码可用，日报会发到这个地址。\n\n发送时间 ${hh}:${mm}`,
      attachName: '',
      attachText: '',
    };
    const r: MailResult = await sendMailOnce(MailPush.toSmtp(cfg), body);
    MailPush.saveEml(ctx, r.eml);
    log('mail_test', `${r.ok ? 1 : 0}:${r.err}`);
    return r;
  }
}
