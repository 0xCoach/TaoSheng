/**
 * 问问的「改动确认卡」（对齐原版 shared/.../ask/AskChanges.kt + ask/core/AskChangesCore.kt）：
 * 模型只能**提议**改动，真正落库必须用户在卡片上点确认。
 *
 * 原版 AskAction{summary, detail, state}，state 四态 `AskActionState`：
 *   Pending（刚提议，卡片上两个按钮）
 *   Done（用户确认并已改）
 *   Cancelled（用户取消）
 *   Failed（确认了但改不动，如条目已被删）
 *
 * 原版支持四种改动（`propose_change` 的 operation 枚举 + AskChangesCore 的口径）：
 *   item_status  改条目状态（Done / Accepted / Ignored）
 *   create_item  新建一条（待办 / 备忘）
 *   item_due     改截止时间（null = 清除）
 *   event_star   给一件事标重点 / 取消重点
 * 这四条鸿蒙都有对应的落库入口，全部对齐；没有「删除」类操作——原版也没有。
 */
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { MemoryStore, TodoItem, TodoState } from './MemoryStore';
import { Stars } from './Stars';
import { DigestEvent, DigestResult } from './Digest';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

export const ACT_PENDING: string = 'Pending';
export const ACT_DONE: string = 'Done';
export const ACT_CANCELLED: string = 'Cancelled';
export const ACT_FAILED: string = 'Failed';

export const OP_STATUS: string = 'item_status';
export const OP_CREATE: string = 'create_item';
export const OP_DUE: string = 'item_due';
export const OP_STAR: string = 'event_star';

/** 一张待确认的改动卡。args 存模型原样参数（JSON 字符串），确认时按它重放。 */
export interface AskAction {
  /** 一句话说清要做什么，如「把『给张三回电话』标为已完成」。 */
  summary: string;
  /** 改动前后的对比，可空，如「截止：10月28日 → 10月30日」。 */
  detail: string;
  /** 四选一，见 OP_*。 */
  op: string;
  /** 模型给的参数原样（JSON 字符串）。 */
  args: string;
  state: string;
}

/** propose_change 的参数形状（原版工具 schema 的 properties）。 */
export interface ActArgs {
  operation?: string;
  id?: string | number;
  status?: string;
  category?: string;
  content?: string;
  due?: string | null;
  starred?: boolean;
}

export class AskActionApply {
  /**
   * 这张卡指的条目能不能改？能改返回空串，不能改返回一句人话原因。
   * 关键一条口径：**还没被接受的候选不是待办**，既不在未完成清单里、也不该被标完成，
   * 先让用户去接受它（否则卡片显示「已改好」但首页还挂着这条待确认，骗人）。
   */
  static blockReason(ctx: common.Context, id: string): string {
    if (id === '') {
      return '没给条目 id';
    }
    const st: TodoState = MemoryStore.loadState(ctx);
    for (let i = 0; i < st.manual.length; i++) {
      if (st.manual[i].id === id) {
        return '';
      }
    }
    if (st.accepted.includes(id) || st.done.includes(id)) {
      return '';
    }
    return '这条还没进待办清单，先在首页或「记忆与待办」里接受它，不能直接改';
  }

  /**
   * 执行一张卡的改动。成功返回给人看的结果句；参数不合法/目标不在了抛 Error（卡片标 Failed）。
   * 四个操作全部走鸿蒙已有的落库入口，不另造一套写入。
   */
  static run(ctx: common.Context, act: AskAction): string {
    let a: ActArgs;
    try {
      a = JSON.parse(act.args) as ActArgs;
    } catch (e) {
      throw new Error('卡片参数坏了');
    }
    if (act.op === OP_STATUS) {
      const id: string = AskActionApply.idText(a.id);
      if (id === '') {
        throw new Error('没给条目 id');
      }
      // 先判它是不是真待办（未接受的候选不是），再判还在不在。
      const blocked: string = AskActionApply.blockReason(ctx, id);
      if (blocked !== '') {
        throw new Error(blocked);
      }
      // 条目可能已经被删/被合并：先确认还在，避免「改成功」的假象。
      const todo: TodoItem | null = AskActionApply.findTodo(ctx, id);
      if (todo === null) {
        throw new Error('这条已经不在了');
      }
      const st: string = a.status ? a.status : '';
      if (st === 'Done') {
        MemoryStore.setDone(ctx, id, true, '');
      } else if (st === 'Accepted') {
        MemoryStore.acceptTodo(ctx, id);
      } else if (st === 'Ignored') {
        MemoryStore.ignoreTodo(ctx, id);
      } else {
        throw new Error('状态不认识');
      }
      log('ask_action_apply', `${OP_STATUS}:${st}:${id.length}`);
      return st === 'Done' ? '已标为完成' : (st === 'Accepted' ? '已加入未完成' : '已忽略');
    }
    if (act.op === OP_CREATE) {
      const body: string = a.content ? a.content.trim() : '';
      if (body === '') {
        throw new Error('没有内容');
      }
      const due: string = a.due ? a.due : '';
      MemoryStore.addManual(ctx, body, due, '');
      log('ask_action_apply', `${OP_CREATE}:${body.length}:${due}`);
      return due !== '' ? `已新建，截止 ${due}` : '已新建';
    }
    if (act.op === OP_DUE) {
      const id: string = AskActionApply.idText(a.id);
      const blocked: string = AskActionApply.blockReason(ctx, id);
      if (blocked !== '') {
        throw new Error(blocked);
      }
      const todo: TodoItem | null = AskActionApply.findTodo(ctx, id);
      if (todo === null) {
        throw new Error('这条已经不在了');
      }
      const due: string = a.due ? a.due : '';
      MemoryStore.editTodo(ctx, todo, todo.content, due, todo.who, todo.category);
      log('ask_action_apply', `${OP_DUE}:${due === '' ? 'clear' : due}`);
      return due !== '' ? `截止已改成 ${due}` : '截止已清除';
    }
    if (act.op === OP_STAR) {
      const raw: string = AskActionApply.idText(a.id);
      const sharp: number = raw.indexOf('#');
      if (sharp <= 0) {
        throw new Error('事件 id 不对');
      }
      const day: string = raw.substring(0, sharp);
      const from: number = parseInt(raw.substring(sharp + 1), 10);
      if (Number.isNaN(from)) {
        throw new Error('事件 id 不对');
      }
      const ev: DigestEvent | null = AskActionApply.findEvent(ctx, day, from);
      if (ev === null) {
        throw new Error('这件事已经不在了');
      }
      const now: number = Date.now();
      const want: boolean = a.starred !== undefined && a.starred !== null ? a.starred as boolean : true;
      const on: boolean = Stars.toggle(ctx, day, ev.from, ev.to, ev.title, now);
      log('ask_action_apply', `${OP_STAR}:${day}:${ev.from}:${want}:${on}`);
      // 想要「标」但本来就没有、或想要「取消」但本来就没标：状态对不上，但结果等价，不报错。
      return on ? '已标为重点' : '已取消重点';
    }
    throw new Error('这类改动不支持');
  }

  /** 卡片摘要与明细（提议时生成，对齐原版 AskChanges 的 summary/detail 写法）。 */
  static summaryOf(a: ActArgs, rows: ActRow[]): string {
    const op: string = a.operation ? a.operation : '';
    const name: string = AskActionApply.nameOf(a, rows);
    if (op === OP_STATUS) {
      const st: string = a.status ? a.status : '';
      if (st === 'Done') {
        return `把「${name}」标为已完成`;
      }
      if (st === 'Accepted') {
        return `把「${name}」加入未完成`;
      }
      if (st === 'Ignored') {
        return `忽略「${name}」`;
      }
      return `改「${name}」的状态`;
    }
    if (op === OP_CREATE) {
      const cat: string = a.category ? a.category : '待办';
      return `新建${cat}「${a.content ? a.content : ''}」`;
    }
    if (op === OP_DUE) {
      const due: string = a.due ? a.due as string : '';
      return due === '' ? `清除「${name}」的截止时间` : `把「${name}」的截止改成 ${due}`;
    }
    if (op === OP_STAR) {
      const want: boolean = a.starred !== undefined && a.starred !== null ? a.starred as boolean : true;
      return `${want ? '把' : '不再把'}「${name}」${want ? '标为重点' : '当重点'}`;
    }
    return '准备改一条记录';
  }

  /** 明细行：能算前后对比的给对比，算不出来留空（原版 detail 也是可空）。 */
  static detailOf(a: ActArgs, ctx: common.Context, rows: ActRow[]): string {
    const op: string = a.operation ? a.operation : '';
    if (op === OP_DUE) {
      const id: string = AskActionApply.idText(a.id);
      const todo: TodoItem | null = id === '' ? null : AskActionApply.findTodo(ctx, id);
      const old: string = todo !== null ? (todo.due !== '' ? todo.due : '无') : '无';
      const next: string = a.due ? a.due as string : '无';
      if (todo !== null) {
        return `截止：${old} → ${next}`;
      }
      return `截止：→ ${next}`;
    }
    if (op === OP_STAR) {
      const raw: string = AskActionApply.idText(a.id);
      const sharp: number = raw.indexOf('#');
      if (sharp > 0) {
        const day: string = raw.substring(0, sharp);
        const from: number = parseInt(raw.substring(sharp + 1), 10);
        const ev: DigestEvent | null = AskActionApply.findEvent(ctx, day, from);
        if (ev !== null) {
          return `${day} · ${ev.title}`;
        }
      }
      return '';
    }
    if (op === OP_STATUS) {
      const st: string = a.status ? a.status : '';
      return st === 'Done' ? '状态：未完成 → 已完成' : (st === 'Accepted' ? '状态：待确认 → 进行中' : '');
    }
    if (op === OP_CREATE) {
      const due: string = a.due ? a.due as string : '';
      return due !== '' ? `截止：${due}` : '没有定截止时间';
    }
    return '';
  }

  private static idText(v: string | number | undefined): string {
    if (v === undefined || v === null) {
      return '';
    }
    if (typeof v === 'number') {
      return `${v as number}`;
    }
    return `${v as string}`.trim();
  }

  /** 展示名：条目取内容前 30 字；事件取当天那件事的标题；新建取 content。 */
  private static nameOf(a: ActArgs, rows: ActRow[]): string {
    if (a.content && a.content.trim() !== '') {
      return AskActionApply.cut(a.content);
    }
    const id: string = AskActionApply.idText(a.id);
    for (let i = 0; i < rows.length; i++) {
      if (rows[i].id === id) {
        return AskActionApply.cut(rows[i].title);
      }
    }
    return id !== '' ? id : '这条记录';
  }

  private static cut(s: string): string {
    const t: string = s.replace(/\s+/g, ' ').trim();
    return t.length > 30 ? `${t.substring(0, 30)}…` : t;
  }

  private static findTodo(ctx: common.Context, id: string): TodoItem | null {
    if (id === '') {
      return null;
    }
    const list: TodoItem[] = MemoryStore.listTodos(ctx, true);
    for (let i = 0; i < list.length; i++) {
      if (list[i].id === id) {
        return list[i];
      }
    }
    return null;
  }

  private static findEvent(ctx: common.Context, day: string, from: number): DigestEvent | null {
    try {
      const rd: DigestResult = MemoryStore.loadDay(ctx, day);
      for (let i = 0; i < rd.events.length; i++) {
        if (rd.events[i].from === from) {
          return rd.events[i];
        }
      }
    } catch (e) {
      log('ask_action_event_error', `${e}`);
    }
    return null;
  }
}

/** 给摘要用的最小行信息：模型这一轮查到的条目/事件（id + 标题）。 */
export interface ActRow {
  id: string;
  title: string;
}
