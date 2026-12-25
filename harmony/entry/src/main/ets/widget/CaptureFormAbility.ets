/**
 * 桌面小组件（涛声快捷）的 FormExtensionAbility——对齐原版 CaptureWidget 的 render/refresh。
 *
 * 卡片是独立渲染进程：读不到 App 内存，也不该在卡片里跑业务代码。
 * 所以这里只做三件事：
 * 1. 出卡/刷新时，把 App 侧已经算好的 `files/widget_state.json` 转成 formBindingData 交给卡片；
 *    文件还没有（App 从没跑过）时给一份「没在聆听」的保守卡面，绝不显示假的「正在聆听」。
 * 2. 记住自己有哪些 formId（`files/widget_forms.json`），App 侧刷新时按名单逐个 updateForm。
 * 3. 卡片按钮点下来（postCardAction call → onFormEvent）只落一条动作到 `files/widget_cmd.json`，
 *    再把 App 拉到前台；真正的暂停/开专题/记一下由 App 页面的 2 秒 tick 消费后执行。
 */
import { FormExtensionAbility, formBindingData, formProvider } from '@kit.FormKit';
import { Want } from '@kit.AbilityKit';
import { common } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Widget, WidgetSnap, WidgetInput, TodoSnap, CAP_STOPPED } from '../core/Widget';
import { WidgetStat } from '../core/WidgetStat';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';
/** 卡面超过这么久没被 App 更新过，就当 App 已经不在了，卡片自己重算数字。 */
const STALE_MS: number = 120000;
/** 卡片自动刷新间隔：5 分钟（setFormNextRefreshTime 允许的最小值）。 */
const REFRESH_MIN: number = 5;

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

/** App 从没写过卡面时的兜底：等同原版 WidgetRules.view(Stopped, ...)。 */
function fallbackSnap(): WidgetSnap {
  const input: WidgetInput = {
    capture: CAP_STOPPED, topicTitle: '', topicPaused: false, resumeAt: '', quietName: '', recent: '',
    r1: '', r2: '', r3: '', st1: '', st2: '', st3: '', st4: ''
  };
  return Widget.snap(input);
}

/** 待办方卡（2*2）没数据时的兜底：不假装有待办，提示去点。 */
function fallbackTodo(): TodoSnap {
  const s: TodoSnap = {
    title: '今日待办', open: 0, pending: 0, done: 0, total: 0,
    l1: '', l2: '', l3: '', l4: '', l5: '', more: '', foot: '',
    empty: '还没有待办，点 ＋ 加一条', at: Date.now()
  };
  return s;
}

/** 这是哪张卡：form_config.json 里的 name（capture / todo）。取不到就按横条卡处理。 */
function formNameOf(want: Want): string {
  if (want.parameters !== undefined && want.parameters['ohos.extra.param.key.form_name'] !== undefined) {
    return `${want.parameters['ohos.extra.param.key.form_name']}`;
  }
  return '';
}

function formIdOf(want: Want): string {
  if (want.parameters !== undefined && want.parameters['ohos.extra.param.key.form_identity'] !== undefined) {
    return `${want.parameters['ohos.extra.param.key.form_identity']}`;
  }
  return '';
}

export default class CaptureFormAbility extends FormExtensionAbility {
  /** 第一次加到桌面：记下 formId，把当前卡面推回去（横条卡和待办方卡分两套名单/两份数据） */
  onAddForm(want: Want): formBindingData.FormBindingData {
    const id: string = formIdOf(want);
    const ctx: common.Context = this.context;
    if (formNameOf(want) === 'todo') {
      if (id !== '') {
        Widget.addTodoForm(ctx, id);
      }
      const t: TodoSnap | null = Widget.readTodoSnap(ctx);
      const td: TodoSnap = t !== null ? t : fallbackTodo();
      log('widget_todo_add_form', `${id}:${td.open}`);
      return formBindingData.createFormBindingData(td as Object);
    }
    if (id !== '') {
      Widget.addForm(ctx, id);
    }
    const snap: WidgetSnap | null = Widget.readSnap(ctx);
    const data: WidgetSnap = snap !== null ? snap : fallbackSnap();
    log('widget_add_form', `${id}:${data.status}`);
    return formBindingData.createFormBindingData(data as Object);
  }

  /**
   * 系统要求刷新（改尺寸 / 主题切换 / updateDuration 到点）：
   * 1. 先读 App 落盘的那份卡面；
   * 2. 若那份已经超过 2 分钟没更新（App 被系统清掉了），就自己按同一口径把数字重算一遍
   *    —— 这就是"卡片定时自己刷新"的实现，App 不在也不会停在上周的数字；
   * 3. 顺手把下一次刷新排到 5 分钟后（系统允许的最小粒度）。
   */
  onUpdateForm(formId: string): void {
    const ctx: common.Context = this.context;
    // 已登记的库里找这个 formId 属于哪张卡：找到待办名单就是方卡，否则按横条卡
    const todoIds: string[] = Widget.todoFormIds(ctx);
    if (todoIds.indexOf(formId) >= 0) {
      const t: TodoSnap | null = Widget.readTodoSnap(ctx);
      const stale: boolean = t === null || (t.at !== undefined && t.at !== null && Date.now() - t.at > STALE_MS);
      const td: TodoSnap = stale ? WidgetStat.todoSnap(ctx) : (t as TodoSnap);
      if (stale) {
        log('widget_todo_self_recalc', `${td.open}:${td.done}/${td.total}`);
      }
      this.push(formId, td, 'widget_todo_self_update_error');
      this.scheduleNext(formId);
      return;
    }
    Widget.addForm(ctx, formId);
    const snap: WidgetSnap | null = Widget.readSnap(ctx);
    let data: WidgetSnap = snap !== null ? snap : fallbackSnap();
    if (snap !== null && snap.at !== undefined && snap.at !== null && Date.now() - snap.at > STALE_MS) {
      const s: string[] = WidgetStat.st(ctx);
      data.st1 = s[0];
      data.st2 = s[1];
      data.st3 = s[2];
      data.st4 = s[3];
      const r: string[] = WidgetStat.recent3(ctx);
      data.recent = r[0];
      data.r1 = r[0];
      data.r2 = r[1];
      data.r3 = r[2];
      log('widget_self_recalc', `${s[2]}:${s[3]}`);
    }
    this.push(formId, data, 'widget_self_update_error');
    this.scheduleNext(formId);
  }

  /** 把一份卡面推给指定卡片；失败只记日志，不抛（form 框架的错误码对用户没意义）。 */
  private push(formId: string, data: WidgetSnap | TodoSnap, tag: string): void {
    try {
      formProvider.updateForm(formId, formBindingData.createFormBindingData(data as Object))
        .catch((e: BusinessError) => {
          log(tag, `${formId}:${e.code}`);
        });
    } catch (e) {
      log(`${tag}_throw`, `${e}`);
    }
  }

  /** 排下一次自动刷新：5 分钟（setFormNextRefreshTime 的最小粒度）。 */
  private scheduleNext(formId: string): void {
    try {
      formProvider.setFormNextRefreshTime(formId, REFRESH_MIN).catch((e: BusinessError) => {
        log('widget_next_refresh_error', `${formId}:${e.code}`);
      });
    } catch (e) {
      log('widget_next_refresh_throw', `${e}`);
    }
  }

  onRemoveForm(formId: string): void {
    Widget.removeAnyForm(this.context, formId);
    log('widget_remove_form', formId);
  }

  /**
   * 卡片按钮：postCardAction({action:'message', params:{method:'pause'}}) 落到这里。
   * 只在文件里留一条动作，真正的暂停/开专题/记一下由 App 页面的 2 秒 tick 消费后执行。
   * 说明：真机上 action:'call' 会走系统的 StartAbilityByCall 去拉起 CaptureFormAbility，
   * 而 FormExtensionAbility 不是可被 call 的 ability，只得到 fail StartAbilityByCall, result:2097187；
   * 改用 action:'message' 后由表单框架直接回调本方法。message 里的动作名优先取 method。
   */
  onFormEvent(formId: string, message: string): void {
    const ctx: common.Context = this.context;
    let act: string = '';
    try {
      const m: Record<string, Object> = JSON.parse(message) as Record<string, Object>;
      act = pickAct(m);
    } catch (e) {
      log('widget_event_parse_error', `${message}`);
      return;
    }
    if (act === '') {
      log('widget_event_no_act', `${formId}:${message}`);
      return;
    }
    log('widget_event', `${formId}:${act}`);
    // 只落一条命令：真正的暂停/恢复/开专题/记一下由 App 页面 2 秒一轮的 tick 消费后执行。
    // 这里不拉起 App —— 卡片侧「打开 App」走的是 router（见 CaptureCard），
    // FormExtensionContext 本身没有 startAbility，硬拉只会在编译期就报错。
    Widget.pushCmd(ctx, act);
    // 按钮先自己变：App 要 1~2 秒才消费到这条命令，不先改的话用户会以为点了没反应。
    // 真值随后由 App 推回来覆盖；若 App 不在，下一次定时刷新会按落盘状态纠正。
    this.optimistic(formId, act);
  }

  /** 点下暂停/恢复时立刻把按钮与状态改成目标样，不等 App。 */
  private optimistic(formId: string, act: string): void {
    if (act !== 'pause' && act !== 'resume' && act !== 'start') {
      return;
    }
    // 专题里点暂停语义不同（暂停的是专题），那几种状态不猜，等 App 回真值
    if (Widget.todoFormIds(this.context).indexOf(formId) >= 0) {
      return;
    }
    const snap: WidgetSnap | null = Widget.readSnap(this.context);
    if (snap === null || snap.status.indexOf('专题') >= 0) {
      return;
    }
    if (act === 'pause') {
      // 只改副标题说"正在暂停"，**不改图标**：命令还没被 App 消费，先翻成 ▶ 会骗人
      // （2026-12-17 用户现场：图标一直停在 ▶，其实还在录）。
      snap.sub = '正在暂停…';
    } else {
      snap.sub = '正在恢复…';
    }
    log('widget_optimistic', `${formId}:${act}`);
    this.push(formId, snap, 'widget_optimistic_error');
  }
}

/** 从 onFormEvent 的 message 里取动作名：method 优先，其次 params.act，最后顶层 act。 */
function pickAct(m: Record<string, Object>): string {
  const t1: string = strOf(m, 'method');
  if (t1 !== '') {
    return t1;
  }
  const inner: Object = m['params'] as Object;
  if (inner !== undefined && inner !== null && typeof inner === 'object') {
    const t2: string = strOf(inner as Record<string, Object>, 'act');
    if (t2 !== '') {
      return t2;
    }
  }
  return strOf(m, 'act');
}

function strOf(m: Record<string, Object>, k: string): string {
  const v: Object = m[k] as Object;
  if (v === undefined || v === null) {
    return '';
  }
  return `${v}`;
}
