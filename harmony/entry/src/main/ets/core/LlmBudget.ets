/**
 * 整理批预算：每个模型单独记“一次请求能塞多少字”，按实测结果自适应。
 *
 * 为什么要有它：原来切批写死 150 行，行数不等于负荷——同样 150 行，短句两三千字、
 * 长独白一两万字；模型慢、开了思考、或本身吞吐低时，固定行数必然出现“少数几批超时、
 * 整次整理全废”。原版 TaoSheng 的做法（LlmBatchBudget）是按字符算预算，超时就减半、
 * 连续成功两次再翻倍，让批大小贴着模型真实能力走，而不是拍一个行数。
 *
 * 这里只存模型能力计数（批字数、连续成功次数），不存密钥、原话、响应。
 */
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

interface BudgetState {
  chars: number;
  ok: number;
}

/** 键 = 模型名|模型版本|是否开思考：开思考与不开是两个吞吐档，不能互相污染。 */
export class LlmBudget {
  /** 不开思考时的批字数上限，和原版 MAX_BATCH_CHARS 一致。 */
  static readonly MAX_CHARS: number = 40000;
  /** 开思考时输出更慢，批要小一半，和原版 THINKING 预算一致。 */
  static readonly THINKING_CHARS: number = 20000;
  static readonly MIN_CHARS: number = 4000;

  private static loaded: boolean = false;
  private static states: Record<string, BudgetState> = {};

  private static cap(deep: boolean): number {
    return deep ? LlmBudget.THINKING_CHARS : LlmBudget.MAX_CHARS;
  }

  static key(provider: string, model: string, deep: boolean): string {
    return `${provider}|${model}|${deep ? 1 : 0}`;
  }

  private static file(ctx: common.Context): string {
    return `${ctx.filesDir}/llm_budget.json`;
  }

  private static load(ctx: common.Context): void {
    if (LlmBudget.loaded) {
      return;
    }
    LlmBudget.loaded = true;
    try {
      const p: string = LlmBudget.file(ctx);
      if (!fileIo.accessSync(p)) {
        return;
      }
      const st: fileIo.Stat = fileIo.statSync(p);
      const f: fileIo.File = fileIo.openSync(p, fileIo.OpenMode.READ_ONLY);
      const buf: ArrayBuffer = new ArrayBuffer(st.size);
      fileIo.readSync(f.fd, buf);
      fileIo.closeSync(f);
      const txt: string = util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
      const rd = JSON.parse(txt) as Record<string, BudgetState>;
      LlmBudget.states = rd ? rd : {};
    } catch (e) {
      LlmBudget.states = {};
    }
  }

  private static flush(ctx: common.Context): void {
    try {
      const f: fileIo.File = fileIo.openSync(LlmBudget.file(ctx),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(LlmBudget.states));
      fileIo.closeSync(f);
    } catch (e) {
      log('budget_write_error', `${e}`);
    }
  }

  /** 本批可用字数。没有历史或历史越界时回到该模型档位的默认值。 */
  static chars(ctx: common.Context, provider: string, model: string, deep: boolean): number {
    LlmBudget.load(ctx);
    const s: BudgetState | undefined = LlmBudget.states[LlmBudget.key(provider, model, deep)];
    if (!s || !(s.chars > 0)) {
      return LlmBudget.cap(deep);
    }
    const top: number = LlmBudget.cap(deep);
    return Math.min(top, Math.max(LlmBudget.MIN_CHARS, s.chars));
  }

  /**
   * 这批成功：连续两次就翻倍，几轮内回到默认，不长期把一天切得稀碎。
   * 一次成功说明不了问题（可能只是这段短），所以不立刻涨。
   */
  static succeeded(ctx: common.Context, provider: string, model: string, deep: boolean): void {
    LlmBudget.load(ctx);
    const k: string = LlmBudget.key(provider, model, deep);
    const s: BudgetState | undefined = LlmBudget.states[k];
    const top: number = LlmBudget.cap(deep);
    const cur: number = s && s.chars > 0 ? Math.min(top, s.chars) : top;
    const ok: number = s ? s.ok : 0;
    if (ok >= 1) {
      const next: number = Math.min(top, cur * 2);
      if (next !== cur) {
        log('budget_up', `${k}:${cur}->${next}`);
      }
      LlmBudget.states[k] = { chars: next, ok: 0 };
    } else {
      LlmBudget.states[k] = { chars: cur, ok: ok + 1 };
    }
    LlmBudget.flush(ctx);
  }

  /**
   * 这批太慢/超时：预算减半并持久化，下一次整理直接用小批，不用每次都从大往小撞一遍。
   * 只是格式坏掉（不是慢）不要调这个——批切小并不能让模型更会写 JSON。
   */
  static slower(ctx: common.Context, provider: string, model: string, deep: boolean): number {
    LlmBudget.load(ctx);
    const k: string = LlmBudget.key(provider, model, deep);
    const s: BudgetState | undefined = LlmBudget.states[k];
    const top: number = LlmBudget.cap(deep);
    const cur: number = s && s.chars > 0 ? Math.min(top, s.chars) : top;
    const next: number = Math.max(LlmBudget.MIN_CHARS, Math.floor(cur / 2));
    LlmBudget.states[k] = { chars: next, ok: 0 };
    if (next !== cur) {
      log('budget_down', `${k}:${cur}->${next}`);
    }
    LlmBudget.flush(ctx);
    return next;
  }
}
