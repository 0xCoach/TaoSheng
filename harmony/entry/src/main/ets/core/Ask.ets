/**
 * 问问（Ask）数据层：对齐原版 shared/.../ask 的会话与消息口径。
 *
 * 原版是「对话式记忆」：
 *   - 一个会话（AskConversation）有标题、预览、更新时间，历史里能翻；
 *   - 一条消息（AskMessage）有角色、正文、出处（AskSource）、是否还在输出、进度、错误；
 *   - 出处 AskSource{kind,id,at,title,quote}：kind = line 一句原话 / event 一件事 / item 一条提取 /
 *     topic 一场专题 / thing_record 一条寻物 / stay 一段停留 / review 一次回顾 / mark 一个手动标记 / sleep 一晚睡眠；
 *     点开要能回到那一条（原版 AskScreen 的出处行点开跳对应页）。
 *   - 回答正文里的 `[^n]` 是引用标号，n 是本轮资料里的 ref 序号，1 起，对应 sources[n-1]。
 *
 * 鸿蒙没有 Room，落文件：
 *   files/ask.json — { seq, currentId, convs: [AskConv] }
 * 会话内消息直接内嵌（量小），最多留 MAX_CONVS 个会话，超了丢最旧的。
 */
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { AskAction, ACT_PENDING } from './AskAction';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function readText(path: string): string {
  const st: fileIo.Stat = fileIo.statSync(path);
  const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
  const buf: ArrayBuffer = new ArrayBuffer(st.size);
  fileIo.readSync(f.fd, buf);
  fileIo.closeSync(f);
  return util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
}

/** 回答里的一条出处。kind 取值见文件头，id 是该 kind 在原模块里的主键（字符串化）。 */
export interface AskSrc {
  kind: string;
  id: string;
  at: number;
  title: string;
  /** 引用的原文片段：原话原样，不改写（原版 AskSource.quote 的注释）。 */
  quote: string;
  /** 正文里的引用号 [^ref]；点开这条出处对应正文哪个标号。 */
  ref: number;
}

export interface AskMsg {
  id: number;
  /** 'user' | 'ai' */
  role: string;
  text: string;
  srcs: AskSrc[];
  at: number;
  /** 还在输出中。鸿蒙目前是一次性出结果，这个位只用来显示「正在翻…」。 */
  streaming: boolean;
  /** 正在做什么，给界面显示，如「正在翻 12月15日 的原话…」。 */
  progress: string;
  /** 出错时给人看的原因。 */
  error: string;
  /** 回答里要改数据时附的确认卡片（原版 AskMessage.action）；没有为 undefined。 */
  act?: AskAction;
  /** 本次回答走的是哪一支：'tools' 模型自己查 / 'prefetch' 程序先查（原版 AskMessage.mode）。 */
  mode?: string;
}

export interface AskConv {
  id: number;
  title: string;
  updatedAt: number;
  msgs: AskMsg[];
}

export interface AskFile {
  seq: number;
  currentId: number;
  convs: AskConv[];
}

export const ROLE_USER: string = 'user';
export const ROLE_AI: string = 'ai';

export class Ask {
  /** 最多留几个会话；超了丢最旧的（原版历史列表不限但库里有清理，鸿蒙给个上限防无限长）。 */
  static readonly MAX_CONVS: number = 30;
  /** 单个会话最多留多少条消息；一对问答 2 条，100 轮足够。 */
  static readonly MAX_MSGS: number = 200;

  private static path(ctx: common.Context): string {
    return `${ctx.filesDir}/ask.json`;
  }

  private static save(ctx: common.Context, f: AskFile): void {
    try {
      const out: AskFile = { seq: f.seq, currentId: f.currentId, convs: f.convs };
      const file: fileIo.File = fileIo.openSync(Ask.path(ctx),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(file.fd, JSON.stringify(out));
      fileIo.closeSync(file);
      log('ask_saved', `${out.convs.length}:${out.currentId}`);
    } catch (e) {
      log('ask_save_error', `${e}`);
    }
  }

  static load(ctx: common.Context): AskFile {
    const empty: AskFile = { seq: 0, currentId: 0, convs: [] };
    try {
      const p: string = Ask.path(ctx);
      if (!fileIo.accessSync(p)) {
        return empty;
      }
      const rd = JSON.parse(readText(p)) as AskFile;
      if (rd === null || rd === undefined || rd.convs === null || rd.convs === undefined) {
        return empty;
      }
      const convs: AskConv[] = [];
      let legacyAllUser: boolean = false;
      for (let i = 0; i < rd.convs.length; i++) {
        const rawConv: AskConv = rd.convs[i];
        if (rawConv !== null && rawConv !== undefined && rawConv.msgs && rawConv.msgs.length >= 2) {
          let allUser: boolean = true;
          for (let k = 0; k < rawConv.msgs.length; k++) {
            if (rawConv.msgs[k] === null || rawConv.msgs[k] === undefined ||
              rawConv.msgs[k].role !== ROLE_USER) {
              allUser = false;
              break;
            }
          }
          if (allUser) {
            legacyAllUser = true;
          }
        }
        const c: AskConv | null = Ask.normalizeConv(rd.convs[i]);
        if (c !== null) {
          convs.push(c);
        }
      }
      convs.sort((a: AskConv, b: AskConv): number => b.updatedAt - a.updatedAt);
      let seq: number = rd.seq ? rd.seq : 0;
      for (let i = 0; i < convs.length; i++) {
        if (convs[i].id > seq) {
          seq = convs[i].id;
        }
      }
      const out: AskFile = { seq: seq, currentId: rd.currentId ? rd.currentId : 0, convs: convs };
      // build24 从原版备份导入时把 "Assistant" 误判成 user，旧数据全变成橙色用户气泡；
      // 问问正常一轮一定是 user/ai 成对，这里把「整段全是 user 且 ≥2 条」的旧会话按提问/回答交替修回并落盘。
      if (legacyAllUser) {
        Ask.save(ctx, out);
        log('ask_legacy_roles_repaired', convs.length);
      }
      return out;
    } catch (e) {
      log('ask_load_error', `${e}`);
      return empty;
    }
  }

  /** 老数据/手写数据兜底：缺字段补默认，消息按时间正序。 */
  static normalizeConv(r: AskConv): AskConv | null {
    if (r === null || r === undefined || !(r.id > 0)) {
      return null;
    }
    const msgs: AskMsg[] = [];
    const raw: AskMsg[] = r.msgs ? r.msgs : [];
    for (let i = 0; i < raw.length; i++) {
      const m: AskMsg = raw[i];
      if (m === null || m === undefined) {
        continue;
      }
      const srcs: AskSrc[] = [];
      const rs: AskSrc[] = m.srcs ? m.srcs : [];
      for (let k = 0; k < rs.length; k++) {
        const s: AskSrc = rs[k];
        if (s !== null && s !== undefined) {
          srcs.push({
            kind: s.kind ? s.kind : '', id: s.id ? s.id : '',
            at: s.at ? s.at : 0, title: s.title ? s.title : '', quote: s.quote ? s.quote : '',
            ref: s.ref ? s.ref : 0,
          });
        }
      }
      const fixed: AskMsg = {
        id: m.id ? m.id : 0,
        role: m.role === ROLE_USER ? ROLE_USER : ROLE_AI,
        text: m.text ? m.text : '',
        srcs: srcs,
        at: m.at ? m.at : 0,
        // streaming 必须原样留住：抹平的话界面一 reload 就把「正在答」的气泡当成答完的空回答，
        // 只剩一个白框（真机踩过）。崩了/被杀留下的悬空 streaming 由 sweepStale 在开页时收口。
        streaming: m.streaming ? true : false,
        progress: m.progress ? m.progress : '',
        error: m.error ? m.error : '',
        mode: m.mode ? m.mode : '',
      };
      // 确认卡片要连着状态一起留住：老数据没这张卡就不补，别凭空造一个待确认。
      if (m.act !== undefined && m.act !== null) {
        const a: AskAction = m.act as AskAction;
        fixed.act = {
          summary: a.summary ? a.summary : '', detail: a.detail ? a.detail : '',
          op: a.op ? a.op : '', args: a.args ? a.args : '',
          state: a.state ? a.state : ACT_PENDING,
        };
      }
      msgs.push(fixed);
    }
    msgs.sort((a: AskMsg, b: AskMsg): number => a.id - b.id);
    // 兼容原版导入 role 写成 Assistant/ai 等情况；并修复旧导入整段全 user 的历史会话。
    let allUser: boolean = msgs.length >= 2;
    for (let i = 0; i < msgs.length; i++) {
      if (msgs[i].role !== ROLE_USER) {
        allUser = false;
        break;
      }
    }
    if (allUser) {
      for (let i = 1; i < msgs.length; i += 2) {
        msgs[i].role = ROLE_AI;
      }
    }
    return {
      id: r.id,
      title: r.title ? r.title : '',
      updatedAt: r.updatedAt ? r.updatedAt : 0,
      msgs: msgs,
    };
  }

  /** 历史列表（不含消息体，界面只显示标题和预览）。 */
  static history(ctx: common.Context): AskConv[] {
    return Ask.load(ctx).convs;
  }

  /**
   * 按关键词过滤历史会话（第 41 组补）：标题命中、或任一条消息正文命中都算。
   * 空词返回全部。忽略英文大小写；不做分词，就是子串包含（中文足够）。
   */
  static search(ctx: common.Context, kw: string): AskConv[] {
    const q: string = kw.trim().toLowerCase();
    const all: AskConv[] = Ask.history(ctx);
    if (q === '') {
      return all;
    }
    const out: AskConv[] = [];
    for (let i = 0; i < all.length; i++) {
      const c: AskConv = all[i];
      if (c.title.toLowerCase().indexOf(q) >= 0) {
        out.push(c);
        continue;
      }
      let hit: boolean = false;
      for (let k = 0; k < c.msgs.length; k++) {
        if (c.msgs[k].text.toLowerCase().indexOf(q) >= 0) {
          hit = true;
          break;
        }
      }
      if (hit) {
        out.push(c);
      }
    }
    return out;
  }

  static byId(ctx: common.Context, id: number): AskConv | null {
    const f: AskFile = Ask.load(ctx);
    for (let i = 0; i < f.convs.length; i++) {
      if (f.convs[i].id === id) {
        return f.convs[i];
      }
    }
    return null;
  }

  static current(ctx: common.Context): AskConv | null {
    const f: AskFile = Ask.load(ctx);
    if (f.currentId <= 0) {
      return null;
    }
    for (let i = 0; i < f.convs.length; i++) {
      if (f.convs[i].id === f.currentId) {
        return f.convs[i];
      }
    }
    return null;
  }

  /** 开一个新会话并设为当前（原版 newConversation）。 */
  static newConv(ctx: common.Context): AskConv {
    const f: AskFile = Ask.load(ctx);
    f.seq = f.seq + 1;
    const c: AskConv = { id: f.seq, title: '', updatedAt: Date.now(), msgs: [] };
    f.convs.push(c);
    f.currentId = c.id;
    // 超上限丢最旧的（按 updatedAt 排过序，末尾最旧）。
    if (f.convs.length > Ask.MAX_CONVS) {
      f.convs.sort((a: AskConv, b: AskConv): number => b.updatedAt - a.updatedAt);
      f.convs = f.convs.slice(0, Ask.MAX_CONVS);
    }
    Ask.save(ctx, f);
    log('ask_new_conv', c.id);
    return c;
  }

  static openConv(ctx: common.Context, id: number): boolean {
    const f: AskFile = Ask.load(ctx);
    let hit: boolean = false;
    for (let i = 0; i < f.convs.length; i++) {
      if (f.convs[i].id === id) {
        hit = true;
      }
    }
    if (!hit) {
      return false;
    }
    f.currentId = id;
    Ask.save(ctx, f);
    return true;
  }

  /** 当前会话；没有就新开一个（进页面即用）。 */
  static ensureCurrent(ctx: common.Context): AskConv {
    const c: AskConv | null = Ask.current(ctx);
    if (c !== null) {
      return c;
    }
    return Ask.newConv(ctx);
  }

  static rename(ctx: common.Context, id: number, title: string): void {
    const f: AskFile = Ask.load(ctx);
    for (let i = 0; i < f.convs.length; i++) {
      if (f.convs[i].id === id) {
        f.convs[i].title = title;
      }
    }
    Ask.save(ctx, f);
  }

  static remove(ctx: common.Context, id: number): void {
    const f: AskFile = Ask.load(ctx);
    const keep: AskConv[] = [];
    for (let i = 0; i < f.convs.length; i++) {
      if (f.convs[i].id !== id) {
        keep.push(f.convs[i]);
      }
    }
    if (f.currentId === id) {
      f.currentId = 0;
    }
    f.convs = keep;
    Ask.save(ctx, f);
    log('ask_remove_conv', id);
  }

  /** 追加一条消息；返回落盘后的消息（带自增 id）。 */
  static append(ctx: common.Context, role: string, text: string, srcs: AskSrc[],
    streaming: boolean, progress: string): AskMsg {
    const c: AskConv = Ask.ensureCurrent(ctx);
    const f: AskFile = Ask.load(ctx);
    let conv: AskConv | null = null;
    for (let i = 0; i < f.convs.length; i++) {
      if (f.convs[i].id === c.id) {
        conv = f.convs[i];
      }
    }
    if (conv === null) {
      conv = c;
      f.convs.push(conv);
    }
    let maxId: number = 0;
    for (let i = 0; i < conv.msgs.length; i++) {
      if (conv.msgs[i].id > maxId) {
        maxId = conv.msgs[i].id;
      }
    }
    const m: AskMsg = {
      id: maxId + 1, role: role, text: text, srcs: srcs, at: Date.now(),
      streaming: streaming, progress: progress, error: '',
    };
    conv.msgs.push(m);
    if (conv.msgs.length > Ask.MAX_MSGS) {
      conv.msgs = conv.msgs.slice(conv.msgs.length - Ask.MAX_MSGS);
    }
    conv.updatedAt = Date.now();
    // 会话标题取第一句问题（原版也是拿首个问题当标题）；40 字够列表显示。
    if (role === ROLE_USER && conv.title === '') {
      conv.title = Ask.titleOf(text);
    }
    Ask.save(ctx, f);
    log('ask_append', `${conv.id}:${role}:${text.length}`);
    return m;
  }

  /** 改当前会话某条消息（答案回来时补正文/出处，或标记失败）。 */
  static patch(ctx: common.Context, convId: number, msgId: number,
    text: string, srcs: AskSrc[], streaming: boolean, error: string): void {
    const f: AskFile = Ask.load(ctx);
    for (let i = 0; i < f.convs.length; i++) {
      const c: AskConv = f.convs[i];
      if (c.id !== convId) {
        continue;
      }
      for (let k = 0; k < c.msgs.length; k++) {
        if (c.msgs[k].id === msgId) {
          c.msgs[k].text = text;
          c.msgs[k].srcs = srcs;
          c.msgs[k].streaming = streaming;
          c.msgs[k].progress = '';
          c.msgs[k].error = error;
        }
      }
      c.updatedAt = Date.now();
    }
    Ask.save(ctx, f);
  }

  /** 只改进度文案（Tools 一支边查边报「正在找关于 X 的原话…」，原版 progress 同款）。 */
  static setProgress(ctx: common.Context, convId: number, msgId: number, p: string): void {
    const f: AskFile = Ask.load(ctx);
    for (let i = 0; i < f.convs.length; i++) {
      const c: AskConv = f.convs[i];
      if (c.id !== convId) {
        continue;
      }
      for (let k = 0; k < c.msgs.length; k++) {
        if (c.msgs[k].id === msgId) {
          c.msgs[k].progress = p;
        }
      }
      c.updatedAt = Date.now();
    }
    Ask.save(ctx, f);
  }

  /** 给某条回答挂上确认卡片（模型提议改动时）。 */
  static setAction(ctx: common.Context, convId: number, msgId: number, act: AskAction): void {
    const f: AskFile = Ask.load(ctx);
    for (let i = 0; i < f.convs.length; i++) {
      const c: AskConv = f.convs[i];
      if (c.id !== convId) {
        continue;
      }
      for (let k = 0; k < c.msgs.length; k++) {
        if (c.msgs[k].id === msgId) {
          c.msgs[k].act = act;
        }
      }
      c.updatedAt = Date.now();
    }
    Ask.save(ctx, f);
    log('ask_set_action', `${convId}:${msgId}:${act.state}`);
  }

  /**
   * 开页时收口：上次被杀了/崩了留下的「正在答但一个字都没有」的气泡，改成一条说明，
   * 否则它会永远转圈。只在页面进前台时调一次，不参与正常轮次。
   */
  static sweepStale(ctx: common.Context): number {
    const f: AskFile = Ask.load(ctx);
    let n: number = 0;
    for (let i = 0; i < f.convs.length; i++) {
      const c: AskConv = f.convs[i];
      for (let k = 0; k < c.msgs.length; k++) {
        const m: AskMsg = c.msgs[k];
        if (m.streaming && m.text === '') {
          m.streaming = false;
          m.progress = '';
          m.error = '上次没答完，再问一次';
          n++;
        }
      }
    }
    if (n > 0) {
      Ask.save(ctx, f);
      log('ask_sweep_stale', `${n}`);
    }
    return n;
  }

  /** 记下这一轮走的是哪一支（tools / prefetch），对齐原版 AskMessage.mode。 */
  static setMode(ctx: common.Context, convId: number, msgId: number, mode: string): void {
    const f: AskFile = Ask.load(ctx);
    for (let i = 0; i < f.convs.length; i++) {
      const c: AskConv = f.convs[i];
      if (c.id !== convId) {
        continue;
      }
      for (let k = 0; k < c.msgs.length; k++) {
        if (c.msgs[k].id === msgId) {
          c.msgs[k].mode = mode;
        }
      }
    }
    Ask.save(ctx, f);
  }

  /** 改卡片状态（确认 / 取消 / 失败）；卡片本身不动，只翻 state。 */
  static setActionState(ctx: common.Context, convId: number, msgId: number, state: string): void {
    const f: AskFile = Ask.load(ctx);
    for (let i = 0; i < f.convs.length; i++) {
      const c: AskConv = f.convs[i];
      if (c.id !== convId) {
        continue;
      }
      for (let k = 0; k < c.msgs.length; k++) {
        const m: AskMsg = c.msgs[k];
        if (m.id === msgId && m.act !== undefined && m.act !== null) {
          const a: AskAction = m.act as AskAction;
          m.act = { summary: a.summary, detail: a.detail, op: a.op, args: a.args, state: state };
        }
      }
      c.updatedAt = Date.now();
    }
    Ask.save(ctx, f);
    log('ask_action_state', `${convId}:${msgId}:${state}`);
  }

  /** 标题：取问题前 40 字，去换行。 */
  static titleOf(q: string): string {
    const s: string = q.replace(/\s+/g, ' ').trim();
    return s.length > 40 ? s.substring(0, 40) : s;
  }

  /** 历史列表里的一行预览：最后一条消息开头（去掉 Markdown 标记，列表里不该看到星号）。 */
  static previewOf(c: AskConv): string {
    if (c.msgs.length === 0) {
      return '还没有提问';
    }
    const m: AskMsg = c.msgs[c.msgs.length - 1];
    let s: string = m.text.replace(/\*\*/g, '').replace(/^#{1,6}\s+/gm, '').replace(/\s+/g, ' ').trim();
    s = s.replace(/^[-*•]\s+/, '');
    return s.length > 40 ? `${s.substring(0, 40)}…` : s;
  }
}
