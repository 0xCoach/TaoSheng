/**
 * 阶段 1 模型档位定义（双档可切）。
 * 依据：phase1/阶段1-架构定稿.md；B13 实测 type14 峰值 344.2MiB，type15 峰值 667.2MiB。
 */
import { OfflineModelConfig } from 'sherpa_onnx';

export const TIER_SMALL_ZH: number = 14;
export const TIER_SENSE_VOICE: number = 15;
/** 默认高精度多语 SenseVoice：语言自动时优先走手机 NPU（新装默认）。 */
export const DEFAULT_TIER: number = TIER_SENSE_VOICE;

export interface ModelTierMeta {
  type: number;
  key: string;
  label: string;
  bytes: number;
  note: string;
}

export const TIER_META_SMALL_ZH: ModelTierMeta = {
  type: TIER_SMALL_ZH,
  key: 'small-zh',
  label: '轻量中文 paraformer-small（78MB）',
  bytes: 81828675,
  note: '峰值 344MiB / 单人 CER 8.24% / 无多语',
};

export const TIER_META_SENSE_VOICE: ModelTierMeta = {
  type: TIER_SENSE_VOICE,
  key: 'sensevoice',
  label: '高精度多语 SenseVoice（228MB）',
  bytes: 239233841,
  note: '峰值 667MiB 越线 / 中文更好 / 中英日韩粤',
};

export function tierMeta(type: number): ModelTierMeta {
  return type === TIER_SENSE_VOICE ? TIER_META_SENSE_VOICE : TIER_META_SMALL_ZH;
}

/** 档位 → sherpa 模型配置。type14 用 paraformer 分支，type15 用 senseVoice 分支（modelType 必须留空）。 */
export function tierModelConfig(type: number): OfflineModelConfig {
  const c: OfflineModelConfig = new OfflineModelConfig();
  if (type === TIER_SMALL_ZH) {
    const dir: string = 'sherpa-onnx-paraformer-zh-small-2024-03-09';
    c.paraformer.model = `${dir}/model.int8.onnx`;
    c.tokens = `${dir}/tokens.txt`;
    c.modelType = 'paraformer';
  } else {
    const dir: string = 'sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17';
    c.senseVoice.model = `${dir}/model.int8.onnx`;
    c.tokens = `${dir}/tokens.txt`;
  }
  return c;
}

/** 取实际模型文件路径，仅供日志留痕，不参与加载。 */
export function tierModelPath(c: OfflineModelConfig, type: number): string {
  if (type === TIER_SMALL_ZH) {
    return c.paraformer.model;
  }
  return c.senseVoice.model;
}
