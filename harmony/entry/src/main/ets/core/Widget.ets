/**
 * 桌面小组件（涛声快捷）——对齐原版 WidgetRules.kt / CaptureWidget.kt。
 *
 * 口径（照原版，不自创）：
 * 1. 卡面内容是一张**纯规则表**：八种组合（专题进行中优先，然后聆听/暂停/通话/被占用/没在听/缺权限），
 *    给「状态、副标题、圆点亮不亮、专题按钮是开还是记、右边按钮是暂停还是恢复」。
 * 2. 省电优先：**不定时刷新**。只有状态真正变化时才写盘 + 下发；桌面上没有卡片时什么都不做。
 * 3. 卡片是独立渲染进程，读不到 App 内存和业务代码。所以这里只做两件事：
 *    ① App 侧把算好的卡面写 `files/widget_state.json`，再 updateForm 推给所有 formId；
 *    ② 卡片按钮只回传一个动作名到 `files/widget_cmd.json`，App 侧 2 秒一轮消费。
 */
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { formProvider, formBindingData } from '@kit.FormKit';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

/** 聆听状态：原版 HomeCapture 的六个值。 */
export const CAP_ACTIVE: string = 'Active';
export const CAP_PAUSED: string = 'Paused';
export const CAP_IN_CALL: string = 'InCall';
export const CAP_MIC_TAKEN: string = 'MicTaken';
export const CAP_STOPPED: string = 'Stopped';
export const CAP_NO_PERM: string = 'NoPermission';

/** 专题按钮位：开专题 / 记一下。 */
export const TB_START: string = 'StartTopic';
export const TB_MARK: string = 'MarkTopic';

/** 右边那个按钮：暂停聆听 / 恢复聆听 / 开始聆听 / 暂停专题 / 继续专题 / 打开涛声。 */
export const TG_PAUSE: string = 'PauseListening';
export const TG_RESUME: string = 'ResumeListening';
export const TG_START: string = 'StartListening';
export const TG_PAUSE_TOPIC: string = 'PauseTopic';
export const TG_RESUME_TOPIC: string = 'ResumeTopic';
export const TG_OPEN: string = 'OpenApp';

/** 卡片按钮回传的动作（onFormEvent 收到后落 widget_cmd.json）。 */
export const ACT_MARK: string = 'mark';
export const ACT_TOPIC_PAUSE: string = 'topicPause';
export const ACT_TOPIC_RESUME: string = 'topicResume';
export const ACT_PAUSE: string = 'pause';
export const ACT_RESUME: string = 'resume';
export const ACT_START: string = 'start';
/** 主按钮显示「打开涛声」时用：卡片自己直接 router 拉起 App，不落命令。 */
export const ACT_OPEN: string = 'open';

/** 手动暂停的默认分钟数（原版 lastPauseMinutes 默认 30）。 */
export const DEFAULT_PAUSE_MIN: number = 30;

const STATE_FILE: string = 'widget_state.json';
const FORMS_FILE: string = 'widget_forms.json';
const CMD_FILE: string = 'widget_cmd.json';
/** 第二张卡（待办方卡）自己的快照与 formId 名单。 */
const TODO_STATE_FILE: string = 'widget_todo.json';
const TODO_FORMS_FILE: string = 'widget_todo_forms.json';
/** 命令文件最多留多少条：卡片连点几下也不会堆着一直执行。 */
const CMD_KEEP: number = 8;
/**
 * 命令有效期：卡片动作靠 App 页面 2 秒一轮的 tick 消费，App 被系统清掉时命令会留在盘上。
 * 超过这个时长就当作过期丢掉 —— 否则早上打开 App 会突然执行昨晚点的「暂停」。
 */
export const CMD_TTL: number = 60000;

/** 规则表算出来的卡面（不落盘、不带时间戳）。 */
export interface WidgetView {
  status: string;
  sub: string;
  active: boolean;
  topicButton: string;
  toggle: string;
}

/** 落到文件里、也推给卡片的那一份（字段全平，卡片直接用 LocalStorage 取）。 */
export interface WidgetSnap {
  status: string;
  sub: string;
  active: boolean;
  /** 聆听中且不在专题里：多一个「★ 记一下」（原版 showMark） */
  markVisible: boolean;
  /** 右边主按钮的图标字：「❚❚」暂停 / 「▶」恢复或开始 */
  toggleIcon: string;
  toggle: string;
  /** 主按钮点下去要回传的动作名 */
  toggleAction: string;
  /** 卡面第二行：最近一条转写（「9:41 我：下午三点开会」，没有就是空串）。
   *  2026-12-17 用户反馈 2*4 卡留白太多 —— 手机桌面寸土寸金，横条卡必须装满有用信息。 */
  recent: string;
  /** 最近三条转写（最新在前），r1 就是上面 recent 的内容；空串表示没有第 N 条。 */
  r1: string;
  r2: string;
  r3: string;
  /** 卡面底部数据胶囊（空串就不渲染这一颗）：
   *  st1「今日 42 分」/ st2「38 段」/ st3「待办 3 条」/ st4「待确认 27」。 */
  st1: string;
  st2: string;
  st3: string;
  st4: string;
  at: number;
}

/** App 侧喂给规则表的输入。 */
export interface WidgetInput {
  capture: string;
  /** 有进行中的专题就是它的卡面标题（「会议专题 · 23 分」），没有传空串 */
  topicTitle: string;
  topicPaused: boolean;
  /** 「7:30」这种恢复时刻，没有传空串 */
  resumeAt: string;
  /** 停录时段名字（「睡眠」），没有传空串 */
  quietName: string;
  /** 最近一条转写（已拼好时间和说话人），没有传空串 */
  recent: string;
  /** 最近三条转写（最新在前）；r1 空 = 今天还没有句子 */
  r1: string;
  r2: string;
  r3: string;
  /** 底部四颗数据胶囊（App 侧算好；空串 = 这一颗不显示） */
  st1: string;
  st2: string;
  st3: string;
  st4: string;
}

/** 待办小卡（2*2）的卡面：只放「还剩几条 + 前三条」，字段全平方便卡片 LocalStorage 取。 */
export interface TodoSnap {
  /** 「今日待办 · 还剩 5 条」 */
  title: string;
  /** 未完成总数 */
  open: number;
  /** 待确认条数（首页那个「N 条待确认」），没有就是 0 */
  pending: number;
  /** 今天已完成几条 / 今天应做几条（两个都为 0 就是不显示进度） */
  done: number;
  total: number;
  l1: string;
  l2: string;
  l3: string;
  l4: string;
  l5: string;
  /** 「还有 2 条」；没有更多就是空串 */
  more: string;
  /** 底部一句话（「逾期 35 条 · 待确认 27」），空串就不显示 */
  foot: string;
  /** 一条待办都没有时的提示 */
  empty: string;
  at: number;
}

interface FormsFile {
  ids: string[];
  updatedAt: number;
}

interface CmdRec {
  act: string;
  at: number;
}

interface CmdFile {
  list: CmdRec[];
}

export class Widget {
  /** 纯规则：八种组合，对照原版 WidgetRules.view 一行一行抄。 */
  static view(capture: string, topicTitle: string, topicPaused: boolean, resumeAt: string, quietName: string): WidgetView {
    if (topicTitle !== '') {
      // 专题优先：进行中的那一场永远盖过聆听状态（原版 view 的第一条分支）
      const v: WidgetView = {
        status: topicTitle,
        sub: topicPaused ? '专题已暂停' : '点 ★ 记下重点',
        active: !topicPaused,
        topicButton: TB_MARK,
        toggle: topicPaused ? TG_RESUME_TOPIC : TG_PAUSE_TOPIC
      };
      return v;
    }
    if (capture === CAP_ACTIVE) {
      const v: WidgetView = {
        status: '正在聆听', sub: '只在有人说话时录音', active: true,
        topicButton: TB_START, toggle: TG_PAUSE
      };
      return v;
    }
    if (capture === CAP_PAUSED) {
      const v: WidgetView = {
        status: quietName !== '' ? `${quietName}中` : '已暂停',
        sub: resumeAt !== '' ? `${resumeAt} 自动恢复` : '点右边按钮恢复',
        active: false, topicButton: TB_START, toggle: TG_RESUME
      };
      return v;
    }
    if (capture === CAP_IN_CALL) {
      const v: WidgetView = {
        status: '通话中，暂停收音', sub: '通话结束后自动继续', active: false,
        topicButton: TB_START, toggle: TG_PAUSE
      };
      return v;
    }
    if (capture === CAP_MIC_TAKEN) {
      const v: WidgetView = {
        status: '麦克风被占用', sub: '别的应用用完后自动继续', active: false,
        topicButton: TB_START, toggle: TG_PAUSE
      };
      return v;
    }
    if (capture === CAP_NO_PERM) {
      const v: WidgetView = {
        status: '缺少权限', sub: '点这里打开涛声去开启', active: false,
        topicButton: TB_START, toggle: TG_OPEN
      };
      return v;
    }
    // Stopped 以及任何没认出来的状态：都当「没在听」，给「开始聆听」而不是留一个点不动的按钮
    const v: WidgetView = {
      status: '没在聆听', sub: '点右边按钮开始', active: false,
      topicButton: TB_START, toggle: TG_START
    };
    return v;
  }

  /** 规则表 + 图标字 → 卡片真正渲染的那一份（卡片里不做任何判断，避免两边规则漂移）。 */
  static snap(input: WidgetInput, now: number = Date.now()): WidgetSnap {
    const v: WidgetView = Widget.view(input.capture, input.topicTitle, input.topicPaused, input.resumeAt, input.quietName);
    // 原版 showMark = capture == Active && view.topicButton == StartTopic，
    // 结果专题进行中（topicButton = MarkTopic）时 ★ 被藏起来，而副标题还写着「点 ★ 记下重点」，
    // 卡片上就没有任何记重点的入口（原版自身的矛盾）。这里按副标题与功能意图补齐：
    // 只要这一场在听（active），★ 就在；无专题时点它是打点（Marks.recording），
    // 专题里点它是记重点（Topic.mark），两条分支与原版 QuickCommand.MarkTopic 一致。
    const markVisible: boolean = v.active;
    let toggleIcon: string = '▶';
    if (v.toggle === TG_PAUSE || v.toggle === TG_PAUSE_TOPIC) {
      toggleIcon = '❚❚';
    }
    const s: WidgetSnap = {
      status: v.status,
      sub: v.sub,
      active: v.active,
      markVisible: markVisible,
      toggleIcon: toggleIcon,
      toggle: v.toggle,
      toggleAction: Widget.toggleAction(v.toggle),
      recent: input.recent,
      r1: input.r1,
      r2: input.r2,
      r3: input.r3,
      st1: input.st1,
      st2: input.st2,
      st3: input.st3,
      st4: input.st4,
      at: now
    };
    return s;
  }

  /** 规则里的「按钮该做什么」→ 落盘的动作名。 */
  static toggleAction(toggle: string): string {
    if (toggle === TG_PAUSE) {
      return ACT_PAUSE;
    }
    if (toggle === TG_RESUME) {
      return ACT_RESUME;
    }
    if (toggle === TG_START) {
      return ACT_START;
    }
    if (toggle === TG_PAUSE_TOPIC) {
      return ACT_TOPIC_PAUSE;
    }
    if (toggle === TG_RESUME_TOPIC) {
      return ACT_TOPIC_RESUME;
    }
    return ACT_OPEN;
  }

  /**
   * 原版 topicHomeTitle：「会议专题 · 23 分」/「会议专题 · 已暂停 · 23 分」。
   * 只用原始字段，不依赖 Topic 模块：卡片出卡（FormExtensionAbility）和首页 2 秒一轮的 tick
   * 都不该为了一个标题去读 topics.json。
   * minutes = 这一场从开始到现在过了多少分钟（墙钟，不是录音时长），planned = 计划分钟数（0 = 我来结束）。
   */
  static cardTitle(name: string, kindName: string, paused: boolean, minutes: number, planned: number): string {
    const m: number = Math.max(0, Math.floor(minutes));
    const title: string = name !== '' ? name : `${kindName}专题`;
    let time: string = '';
    if (planned > 0) {
      time = `${m}/${Math.max(1, Math.floor(planned))} 分`;
    } else if (m < 60) {
      time = `${m} 分`;
    } else {
      time = `${Math.floor(m / 60)} 小时 ${m % 60} 分`;
    }
    return `${title} · ${paused ? '已暂停 · ' : ''}${time}`;
  }

  /** 专题类型名（对齐原版 Kind.title，与 Topic.kindTitle 同字）。 */
  static kindName(kind: string): string {
    if (kind === 'Meeting') {
      return '会议';
    }
    if (kind === 'Training') {
      return '培训';
    }
    if (kind === 'Call') {
      return '通话 / 访谈';
    }
    if (kind === 'Script') {
      return '口播稿';
    }
    return '普通';
  }

  /** 恢复时刻「7:30」（原版 resumeAt + H:mm，不补零）。 */
  static resumeText(at: number): string {
    if (at <= 0) {
      return '';
    }
    const d: Date = new Date(at);
    return `${d.getHours()}:${d.getMinutes() < 10 ? '0' : ''}${d.getMinutes()}`;
  }

  // ---- 落盘与下发 -------------------------------------------------------

  private static statePath(ctx: common.Context): string {
    return `${ctx.filesDir}/${STATE_FILE}`;
  }

  private static formsPath(ctx: common.Context): string {
    return `${ctx.filesDir}/${FORMS_FILE}`;
  }

  private static cmdPath(ctx: common.Context): string {
    return `${ctx.filesDir}/${CMD_FILE}`;
  }

  private static readText(path: string): string {
    if (!fileIo.accessSync(path)) {
      return '';
    }
    try {
      return fileIo.readTextSync(path);
    } catch (e) {
      const err = e as BusinessError;
      log('widget_read_error', `${err.code}:${err.message}`);
      return '';
    }
  }

  private static writeText(path: string, text: string): void {
    const f: fileIo.File = fileIo.openSync(path,
      fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
    fileIo.writeSync(f.fd, text);
    fileIo.closeSync(f);
  }

  /** 上一次推给卡片的内容指纹：一模一样就不再写盘、不再下发（省电就靠这里）。 */
  private static lastKey: string = '';

  /** 卡面指纹：不含 at（每 2 秒 tick 都在变，含进去等于每轮都刷）。 */
  private static keyOf(s: WidgetSnap): string {
    return `${s.status}|${s.sub}|${s.active}|${s.markVisible}|${s.toggle}|${s.toggleIcon}|${s.toggleAction}|${s.recent}|${s.r1}|${s.r2}|${s.r3}|${s.st1}|${s.st2}|${s.st3}|${s.st4}`;
  }

  /**
   * App 侧：状态变化时调一次。内容没变直接返回 false。
   * 桌面上没卡片（formIds 空）时只更新内存指纹，不写盘不拉起 form 框架。
   */
  static sync(ctx: common.Context, input: WidgetInput, now: number = Date.now()): boolean {
    const snap: WidgetSnap = Widget.snap(input, now);
    const key: string = Widget.keyOf(snap);
    if (key === Widget.lastKey) {
      return false;
    }
    Widget.lastKey = key;
    const ids: string[] = Widget.formIds(ctx);
    // 桌面上只有待办方卡时也要继续写盘：否则横条卡的快照会停在旧状态，
    // 用户后来才把横条卡加回桌面，onAddForm 读到的就是几天前的卡面。
    if (ids.length === 0 && Widget.todoFormIds(ctx).length === 0) {
      return false;
    }
    Widget.writeText(Widget.statePath(ctx), JSON.stringify(snap));
    if (ids.length === 0) {
      return false;
    }
    Widget.pushToForms(ids, snap);
    log('widget_sync', `${snap.status}:${ids.length}`);
    return true;
  }

  /** 强制写盘并下发（onAddForm / onUpdateForm 之后把最新态补齐用）。 */
  static forceSync(ctx: common.Context, input: WidgetInput, now: number = Date.now()): void {
    const snap: WidgetSnap = Widget.snap(input, now);
    Widget.lastKey = Widget.keyOf(snap);
    Widget.writeText(Widget.statePath(ctx), JSON.stringify(snap));
    const ids: string[] = Widget.formIds(ctx);
    if (ids.length > 0) {
      Widget.pushToForms(ids, snap);
    }
  }

  /** 读上一次写下的卡面（FormExtensionAbility 出卡、App 冷启动补卡都用它）。 */
  static readSnap(ctx: common.Context): WidgetSnap | null {
    const txt: string = Widget.readText(Widget.statePath(ctx));
    if (txt.trim() === '') {
      return null;
    }
    try {
      const s: WidgetSnap = JSON.parse(txt) as WidgetSnap;
      if (s.status === undefined || s.status === null || s.status === '') {
        return null;
      }
      return s;
    } catch (e) {
      log('widget_snap_parse_error', `${e}`);
      return null;
    }
  }

  /** 卡片拿到的绑定数据：字段名和 WidgetSnap 一致，卡片用 @LocalStorageProp 一一对应。 */
  static bindingOf(snap: WidgetSnap): WidgetSnap {
    return snap;
  }

  private static pushToForms(ids: string[], snap: WidgetSnap): void {
    const data: formBindingData.FormBindingData = formBindingData.createFormBindingData(Widget.bindingOf(snap) as Object);
    for (let i = 0; i < ids.length; i++) {
      formProvider.updateForm(ids[i], data).catch((e: BusinessError) => {
        // 卡片被删了会报 16501003（formId 不存在）：顺手清掉，别每轮都刷一条错
        log('widget_update_error', `${ids[i]}:${e.code}`);
        if (e.code === 16501003 || e.code === 16501001) {
          Widget.dropFormId(ids[i]);
        }
      });
    }
  }

  // ---- formId 名单 -----------------------------------------------------

  static formIds(ctx: common.Context): string[] {
    const txt: string = Widget.readText(Widget.formsPath(ctx));
    if (txt.trim() === '') {
      return [];
    }
    try {
      const f: FormsFile = JSON.parse(txt) as FormsFile;
      return f.ids !== undefined && f.ids !== null ? f.ids : [];
    } catch (e) {
      return [];
    }
  }

  private static saveFormIds(ctx: common.Context, ids: string[]): void {
    const f: FormsFile = { ids: ids, updatedAt: Date.now() };
    Widget.writeText(Widget.formsPath(ctx), JSON.stringify(f));
  }

  static addForm(ctx: common.Context, id: string): void {
    const ids: string[] = Widget.formIds(ctx);
    for (let i = 0; i < ids.length; i++) {
      if (ids[i] === id) {
        return;
      }
    }
    ids.push(id);
    Widget.saveFormIds(ctx, ids);
    log('widget_form_add', id);
  }

  static dropFormId(id: string): void {
    // form 被删时 App 可能不在跑：只用得到 context 才能读写，交给调用方传
    Widget.pendingDrop.push(id);
  }

  private static pendingDrop: string[] = [];

  static removeForm(ctx: common.Context, id: string): void {
    const ids: string[] = Widget.formIds(ctx);
    const out: string[] = [];
    for (let i = 0; i < ids.length; i++) {
      if (ids[i] !== id) {
        out.push(ids[i]);
      }
    }
    Widget.saveFormIds(ctx, out);
    log('widget_form_remove', id);
  }

  /** 把 updateForm 报「卡片不存在」的那几个真从名单里删掉（下一轮 tick 调）。 */
  static flushDrops(ctx: common.Context): void {
    if (Widget.pendingDrop.length === 0) {
      return;
    }
    for (let i = 0; i < Widget.pendingDrop.length; i++) {
      Widget.removeAnyForm(ctx, Widget.pendingDrop[i]);
    }
    Widget.pendingDrop = [];
  }

  // ---- 卡片 → App 的动作 ------------------------------------------------

  static pushCmd(ctx: common.Context, act: string, now: number = Date.now()): void {
    const list: CmdRec[] = Widget.cmds(ctx);
    const rec: CmdRec = { act: act, at: now };
    list.push(rec);
    while (list.length > CMD_KEEP) {
      list.shift();
    }
    const f: CmdFile = { list: list };
    Widget.writeText(Widget.cmdPath(ctx), JSON.stringify(f));
    log('widget_cmd_push', act);
  }

  private static cmds(ctx: common.Context): CmdRec[] {
    const txt: string = Widget.readText(Widget.cmdPath(ctx));
    if (txt.trim() === '') {
      return [];
    }
    try {
      const f: CmdFile = JSON.parse(txt) as CmdFile;
      return f.list !== undefined && f.list !== null ? f.list : [];
    } catch (e) {
      return [];
    }
  }

  /**
   * 取走全部待执行动作并清空文件（一次消费，不重复执行）。
   * 超过 CMD_TTL 的旧命令只清不执行：App 被杀期间点下的按钮不该在几小时后突然生效。
   */
  static takeCmds(ctx: common.Context, now: number = Date.now(), maxAge: number = CMD_TTL): string[] {
    const list: CmdRec[] = Widget.cmds(ctx);
    if (list.length === 0) {
      return [];
    }
    const fresh: string[] = [];
    const stale: string[] = [];
    for (let i = 0; i < list.length; i++) {
      if (now - list[i].at <= maxAge) {
        fresh.push(list[i].act);
      } else {
        stale.push(list[i].act);
      }
    }
    const empty: CmdFile = { list: [] };
    Widget.writeText(Widget.cmdPath(ctx), JSON.stringify(empty));
    if (stale.length > 0) {
      log('widget_cmd_stale', stale.join(','));
    }
    return fresh;
  }

  // ---- 第二张卡：待办方卡（2*2，用户 2026-12-17 提的）----------------------
  //
  // 和横条卡互不影响：各自一份快照文件、各自一份 formId 名单。
  // 原因：两张卡尺寸、内容、刷新节奏都不一样；放一份名单里就得每次 updateForm 都推两份数据，
  // 而且删掉一张卡会连带把另一张的 formId 当成失效清掉。分开最省心。

  private static todoStatePath(ctx: common.Context): string {
    return `${ctx.filesDir}/${TODO_STATE_FILE}`;
  }

  private static todoFormsPath(ctx: common.Context): string {
    return `${ctx.filesDir}/${TODO_FORMS_FILE}`;
  }

  private static lastTodoKey: string = '';

  private static keyOfTodo(s: TodoSnap): string {
    return `${s.title}|${s.l1}|${s.l2}|${s.l3}|${s.l4}|${s.l5}|${s.more}|${s.foot}|${s.empty}|${s.done}|${s.total}`;
  }

  /** 待办卡推送：内容没变、桌面上没有这张卡，都不写盘不下发。 */
  static todoSync(ctx: common.Context, snap: TodoSnap): boolean {
    const key: string = Widget.keyOfTodo(snap);
    if (key === Widget.lastTodoKey) {
      return false;
    }
    Widget.lastTodoKey = key;
    const ids: string[] = Widget.todoFormIds(ctx);
    // 与横条卡同理：只放了其中一张卡时，另一张的快照也要保持新鲜
    if (ids.length === 0 && Widget.formIds(ctx).length === 0) {
      return false;
    }
    Widget.writeText(Widget.todoStatePath(ctx), JSON.stringify(snap));
    if (ids.length === 0) {
      return false;
    }
    Widget.pushToTodoForms(ids, snap);
    log('widget_todo_sync', `${snap.open}:${ids.length}`);
    return true;
  }

  static todoForceSync(ctx: common.Context, snap: TodoSnap): void {
    Widget.lastTodoKey = Widget.keyOfTodo(snap);
    Widget.writeText(Widget.todoStatePath(ctx), JSON.stringify(snap));
    const ids: string[] = Widget.todoFormIds(ctx);
    if (ids.length > 0) {
      Widget.pushToTodoForms(ids, snap);
    }
  }

  static readTodoSnap(ctx: common.Context): TodoSnap | null {
    const txt: string = Widget.readText(Widget.todoStatePath(ctx));
    if (txt.trim() === '') {
      return null;
    }
    try {
      const s: TodoSnap = JSON.parse(txt) as TodoSnap;
      if (s.title === undefined || s.title === null || s.title === '') {
        return null;
      }
      return s;
    } catch (e) {
      log('widget_todo_parse_error', `${e}`);
      return null;
    }
  }

  static todoFormIds(ctx: common.Context): string[] {
    const txt: string = Widget.readText(Widget.todoFormsPath(ctx));
    if (txt.trim() === '') {
      return [];
    }
    try {
      const f: FormsFile = JSON.parse(txt) as FormsFile;
      return f.ids !== undefined && f.ids !== null ? f.ids : [];
    } catch (e) {
      return [];
    }
  }

  private static saveTodoFormIds(ctx: common.Context, ids: string[]): void {
    const f: FormsFile = { ids: ids, updatedAt: Date.now() };
    Widget.writeText(Widget.todoFormsPath(ctx), JSON.stringify(f));
  }

  static addTodoForm(ctx: common.Context, id: string): void {
    const ids: string[] = Widget.todoFormIds(ctx);
    for (let i = 0; i < ids.length; i++) {
      if (ids[i] === id) {
        return;
      }
    }
    ids.push(id);
    Widget.saveTodoFormIds(ctx, ids);
    log('widget_todo_form_add', id);
  }

  static removeTodoForm(ctx: common.Context, id: string): void {
    const ids: string[] = Widget.todoFormIds(ctx);
    const out: string[] = [];
    for (let i = 0; i < ids.length; i++) {
      if (ids[i] !== id) {
        out.push(ids[i]);
      }
    }
    Widget.saveTodoFormIds(ctx, out);
    log('widget_todo_form_remove', id);
  }

  /** 卡片被删掉了（form 不存在）：两张卡都要摘干净，否则每轮 tick 都在报错。 */
  static removeAnyForm(ctx: common.Context, id: string): void {
    Widget.removeForm(ctx, id);
    Widget.removeTodoForm(ctx, id);
  }

  private static pushToTodoForms(ids: string[], snap: TodoSnap): void {
    const data: formBindingData.FormBindingData = formBindingData.createFormBindingData(snap as Object);
    for (let i = 0; i < ids.length; i++) {
      formProvider.updateForm(ids[i], data).catch((e: BusinessError) => {
        log('widget_todo_update_error', `${ids[i]}:${e.code}`);
        if (e.code === 16501003 || e.code === 16501001) {
          Widget.dropFormId(ids[i]);
        }
      });
    }
  }
}
