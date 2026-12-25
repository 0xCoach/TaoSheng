/**
 * 转写路由：按来源把一段录音分发给云端通道或本地离线模型。
 *
 * 来源（对齐原版 TranscribeSource；官方云端按用户决定暂不做）：
 *  - 'local'：本机 SenseVoice / paraformer 离线识别（LocalAsr，不联网、不计云端用量）；
 *  - 'doubao'：豆包大模型语音识别（DoubaoAsr，火山方舟 wss），没听出字时可按开关用自建补；
 *  - 'custom'：自建 / 阿里百炼（CloudAsr，OpenAI 兼容 multipart 或千问 JSON）。
 * 缺省来源取全局设置 AppFlags.asrSource；重做等单次场景可显式传 source 覆盖。
 */
import { common } from '@kit.AbilityKit';
import { CloudAsr, AsrResult } from './CloudAsr';
import { DoubaoAsr } from './DoubaoAsr';
import { LocalAsr } from './LocalAsr';
import { AppFlags, Settings } from './Settings';
import { Topic } from './Topic';
import { Runtime } from './Runtime';
import { TIER_SENSE_VOICE } from './ModelTier';

export const ASR_CUSTOM: string = 'custom';
export const ASR_DOUBAO: string = 'doubao';
export const ASR_LOCAL: string = 'local';

/** 保留原版归一化语义（非 doubao 归 custom）；local 由 resolve 单独处理。 */
function normalize(source: string): string {
  return source === ASR_DOUBAO ? ASR_DOUBAO : ASR_CUSTOM;
}

function resolve(source: string): string {
  if (source === ASR_LOCAL) {
    return ASR_LOCAL;
  }
  return normalize(source);
}

export class AsrRouter {
  /** 全局当前来源。 */
  static current(): string {
    return normalize(AppFlags.asrSource) === ASR_DOUBAO ? ASR_DOUBAO
      : (AppFlags.asrSource === ASR_LOCAL ? ASR_LOCAL : ASR_CUSTOM);
  }

  static label(source: string): string {
    const s: string = resolve(source);
    if (s === ASR_DOUBAO) {
      return '豆包';
    }
    if (s === ASR_LOCAL) {
      return '本地离线';
    }
    return AppFlags.asrApi === 'qwen' ? '阿里百炼' : '自建服务';
  }

  static isLocal(source?: string): boolean {
    const s: string = resolve(source !== undefined ? source : AppFlags.asrSource);
    return s === ASR_LOCAL;
  }

  static isCloud(source?: string): boolean {
    return !AsrRouter.isLocal(source);
  }

  /** 结果落库时的模型标识：豆包标豆包，本地标离线档位，自建沿用配置模型。 */
  static modelLabel(res: AsrResult): string {
    if (res.source === ASR_DOUBAO) {
      return '豆包·bigmodel';
    }
    if (res.source === ASR_LOCAL) {
      if (res.modelTag !== undefined && res.modelTag !== '') {
        return res.modelTag;
      }
      return Runtime.tier === TIER_SENSE_VOICE ? '本地·SenseVoice' : '本地·paraformer-small';
    }
    return CloudAsr.model;
  }

  /** 首页显示：当前语音模型短串（来源 + 模型标识）。 */
  static voiceSummary(): string {
    const cur: string = AsrRouter.current();
    if (cur === ASR_DOUBAO) {
      return '豆包·bigmodel';
    }
    if (cur === ASR_LOCAL) {
      return Runtime.tier === TIER_SENSE_VOICE ? '本地·SenseVoice' : '本地·paraformer-small';
    }
    if (AppFlags.asrApi === 'qwen') {
      return `百炼·${CloudAsr.model !== '' ? CloudAsr.model : 'qwen-audio-3.1-asr-flash'}`;
    }
    return CloudAsr.model !== '' ? `自建·${CloudAsr.model}` : '自建服务';
  }

  /** 该来源是否就绪（Key / 配置齐全；本地模型随包，按就绪处理，真正解码失败会返回错误）。 */
  static ready(ctx: common.Context, source?: string): boolean {
    const src: string = resolve(source !== undefined ? source : AppFlags.asrSource);
    if (src === ASR_DOUBAO) {
      return DoubaoAsr.load(ctx);
    }
    if (src === ASR_LOCAL) {
      return true;
    }
    return CloudAsr.load(ctx);
  }

  /** 当前是否真的区分说话人（总开关开 + 不在课堂模式/临时不分人期间）。 */
  static separateSpeakers(now: number = Date.now()): boolean {
    return AppFlags.separateSpeakers && !Settings.classModeActive(now);
  }

  /**
   * #256：本地来源 + NPU 档（SenseVoice、语言自动）时，App 打开就把转写 worker 拉起来，
   * worker 启动即预加载 7 段 OM（约 3.5–4.5s，在 worker 线程内），首句不再等初始化。
   * 其他来源或 CPU 档不预热：CPU 档模型按 6 分钟空闲释放的语义，首次用到再起。
   */
  static warmLocal(ctx: common.Context): void {
    if (resolve(AppFlags.asrSource) !== ASR_LOCAL) {
      return;
    }
    if (Runtime.tier !== TIER_SENSE_VOICE || AppFlags.localLang !== 'auto') {
      return;
    }
    LocalAsr.ensure(ctx);
  }

  /** 指定录音时刻是否区分说话人：再叠加培训专题期间自动不分人（对齐原版 effectiveSeparateSpeakers）。 */
  static separateAt(ctx: common.Context, at: number): boolean {
    return AppFlags.separateSpeakers && !Settings.classModeActive(at) && !Topic.trainingAt(ctx, at);
  }

  /**
   * 转写一段。不传 source 用全局来源；单次场景可显式指定。
   * 返回契约与 CloudAsr.transcribe 一致（AsrResult）。
   */
  static async transcribe(ctx: common.Context, path: string, source?: string,
    at: number = Date.now()): Promise<AsrResult> {
    const src: string = resolve(source !== undefined ? source : AppFlags.asrSource);
    if (src === ASR_LOCAL) {
      return await LocalAsr.transcribe(ctx, path);
    }
    const sep: boolean = AsrRouter.separateAt(ctx, at);
    if (src === ASR_DOUBAO) {
      const r: AsrResult = await DoubaoAsr.transcribe(ctx, path);
      // #247 豆包没听出字时用自定义服务补（对齐原版 doubaoFallback 开关）。
      if (!r.ok && AppFlags.doubaoFallback && CloudAsr.load(ctx)) {
        const fb: AsrResult = await CloudAsr.transcribe(path, at, sep);
        if (fb.ok) {
          return fb;
        }
      }
      return r;
    }
    return await CloudAsr.transcribe(path, at, sep);
  }
}
