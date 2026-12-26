/**
 * 环境声音识别规则（对齐原版 v0.8.12 app.resound.envsound.EnvSoundRules / EnvSoundGaps）。
 * 纯函数，不含文件与 worker 依赖：主线程和 EnvSoundWorker 共用，也供 selftest 直接校验。
 *
 * - 整段分数用于过滤（疑似影视跳过转写 / 音乐环境音不进事件）；
 * - 间隙（没人说话的部分）分数只用于环境音标签和特别声音；
 * - 不完整/非法输出不能以缺省零分触发过滤（wholeNames / gapNames 必须全部在 0..1）。
 */

export const ENV_RATE: number = 16000;
export const ENV_SPEECH_LIMIT: number = 0.2;
export const ENV_HUMAN_LIMIT: number = 0.05;
export const ENV_CONTENT_LIMIT: number = 0.2;
export const ENV_MEDIA_SPEECH: number = 0.05;
export const ENV_MEDIA_MUSIC: number = 0.9;

export const ENV_MEDIA_SKIP: string = 'SkipTranscribe';
export const ENV_MEDIA_NODIGEST: string = 'NoDigest';
export const ENV_MEDIA_KEEP: string = 'Keep';

export const ENV_VERDICT_KEEP: string = 'Keep';
export const ENV_VERDICT_MEDIA: string = 'Media';
export const ENV_VERDICT_SKIPPABLE: string = 'Skippable';

export const ENV_GAP_MIN_SAMPLES: number = 2 * ENV_RATE;
const ENV_GAP_LIMIT: number = 30 * ENV_RATE;
const ENV_GAP_MIN_RAW: number = 8000;
const ENV_GAP_TRIM: number = 1600;

export interface EnvSoundSettings {
  enabled: boolean;
  /** 开启时刻：只处理这之后录的段（对齐原版 enabledAt）。 */
  enabledAt: number;
  /** SkipTranscribe / NoDigest / Keep */
  media: string;
  /** 记下环境：雨、键盘、宠物、流水、家电、脚步、闹钟、音乐、附近车流。 */
  tags: boolean;
  /** 记下对话中的特别声音：婴儿哭、敲门、狗叫、警笛。 */
  specialSounds: boolean;
  /** 在卡片和回顾里显示。 */
  showInSummaries: boolean;
}

export interface EnvDecision {
  verdict: string;
  reason: string;
  tags: string[];
  sounds: string[];
  skip: boolean;
  hold: boolean;
  media: boolean;
}

export interface EnvTagRule {
  key: string;
  title: string;
  threshold: number;
  labels: string[];
}

export interface EnvSpecialRule {
  key: string;
  title: string;
  threshold: number;
  labels: string[];
}

export interface EnvWindow {
  start: number;
  end: number;
}

export interface EnvGapResult {
  pcm: Float32Array;
  availableSamples: number;
  rawRanges: number[][];
  trimmedRanges: number[][];
}

export class EnvSoundRules {
  static readonly speech: string[] = [
    'Speech', 'Male speech, man speaking', 'Female speech, woman speaking', 'Child speech, kid speaking',
    'Conversation', 'Narration, monologue', 'Whispering', 'Speech synthesizer',
  ];

  static readonly human: string[] = [
    'Baby cry, infant cry', 'Crying, sobbing', 'Laughter', 'Cough', 'Breathing', 'Screaming', 'Shout',
  ];

  static readonly tags: EnvTagRule[] = [
    { key: 'Music', title: '音乐', threshold: 0.8, labels: ['Music'] },
    { key: 'Keyboard', title: '键盘声', threshold: 0.2, labels: ['Computer keyboard', 'Typing'] },
    { key: 'Rain', title: '雨', threshold: 0.2, labels: ['Rain', 'Rain on surface', 'Raindrop'] },
    { key: 'Pet', title: '宠物', threshold: 0.3, labels: ['Dog', 'Bark', 'Cat', 'Meow', 'Purr'] },
    { key: 'Water', title: '流水', threshold: 0.2, labels: ['Water', 'Water tap, faucet', 'Pour', 'Drip'] },
    { key: 'Appliance', title: '家电', threshold: 0.05, labels: ['Vacuum cleaner', 'Air conditioning', 'Mechanical fan'] },
    { key: 'Footsteps', title: '脚步', threshold: 0.2, labels: ['Walk, footsteps'] },
    { key: 'AlarmClock', title: '闹钟', threshold: 0.1, labels: ['Alarm clock'] },
    { key: 'Traffic', title: '附近有车流', threshold: 0.3,
      labels: ['Vehicle', 'Traffic noise, roadway noise', 'Car', 'Train', 'Aircraft', 'Helicopter',
        'Vehicle horn, car horn, honking', 'Siren'] },
  ];

  static readonly sounds: EnvSpecialRule[] = [
    { key: 'BabyCry', title: '婴儿哭声', threshold: 0.2, labels: ['Baby cry, infant cry'] },
    { key: 'Knock', title: '敲门', threshold: 0.3, labels: ['Knock'] },
    { key: 'DogBark', title: '狗叫', threshold: 0.3, labels: ['Dog', 'Bark'] },
    { key: 'Siren', title: '警笛', threshold: 0.3,
      labels: ['Siren', 'Police car (siren)', 'Ambulance (siren)', 'Fire engine, fire truck (siren)'] },
  ];

  private static gapNamesCache: string[] | undefined = undefined;
  private static wholeNamesCache: string[] | undefined = undefined;

  static defaultSettings(): EnvSoundSettings {
    return {
      enabled: false,
      enabledAt: 0,
      media: ENV_MEDIA_KEEP,
      tags: true,
      specialSounds: true,
      showInSummaries: true,
    };
  }

  static gapNames(): string[] {
    if (EnvSoundRules.gapNamesCache !== undefined) {
      return EnvSoundRules.gapNamesCache;
    }
    const out: string[] = [];
    for (let i = 0; i < EnvSoundRules.tags.length; i++) {
      const ls: string[] = EnvSoundRules.tags[i].labels;
      for (let j = 0; j < ls.length; j++) {
        if (!out.includes(ls[j])) {
          out.push(ls[j]);
        }
      }
    }
    for (let i = 0; i < EnvSoundRules.sounds.length; i++) {
      const ls: string[] = EnvSoundRules.sounds[i].labels;
      for (let j = 0; j < ls.length; j++) {
        if (!out.includes(ls[j])) {
          out.push(ls[j]);
        }
      }
    }
    EnvSoundRules.gapNamesCache = out;
    return out;
  }

  static wholeNames(): string[] {
    if (EnvSoundRules.wholeNamesCache !== undefined) {
      return EnvSoundRules.wholeNamesCache;
    }
    const out: string[] = EnvSoundRules.gapNames().slice();
    for (let i = 0; i < EnvSoundRules.speech.length; i++) {
      if (!out.includes(EnvSoundRules.speech[i])) {
        out.push(EnvSoundRules.speech[i]);
      }
    }
    for (let i = 0; i < EnvSoundRules.human.length; i++) {
      if (!out.includes(EnvSoundRules.human[i])) {
        out.push(EnvSoundRules.human[i]);
      }
    }
    EnvSoundRules.wholeNamesCache = out;
    return out;
  }

  static tagTitle(key: string): string {
    for (let i = 0; i < EnvSoundRules.tags.length; i++) {
      if (EnvSoundRules.tags[i].key === key) {
        return EnvSoundRules.tags[i].title;
      }
    }
    return key;
  }

  static soundTitle(key: string): string {
    for (let i = 0; i < EnvSoundRules.sounds.length; i++) {
      if (EnvSoundRules.sounds[i].key === key) {
        return EnvSoundRules.sounds[i].title;
      }
    }
    return key;
  }

  /** 与原版一致：≤30 秒整段一窗；更长取头/中/尾三段 10 秒窗，逐标签取最大概率。 */
  static windows(samples: number): EnvWindow[] {
    if (samples <= 0) {
      return [];
    }
    if (samples <= 30 * ENV_RATE) {
      return [{ start: 0, end: samples }];
    }
    const width: number = 10 * ENV_RATE;
    const starts: number[] = [0, Math.floor((samples - width) / 2), samples - width];
    const out: EnvWindow[] = [];
    for (let i = 0; i < starts.length; i++) {
      if (starts[i] < 0 || starts[i] + width > samples) {
        continue;
      }
      let dup: boolean = false;
      for (let j = 0; j < out.length; j++) {
        if (out[j].start === starts[i]) {
          dup = true;
          break;
        }
      }
      if (!dup) {
        out.push({ start: starts[i], end: starts[i] + width });
      }
    }
    return out;
  }

  private static scoreOf(scores: Record<string, number>, name: string): number {
    if (scores === undefined || scores === null) {
      return 0;
    }
    const v: number | undefined = scores[name];
    return v === undefined ? 0 : v;
  }

  private static complete(scores: Record<string, number>, names: string[]): boolean {
    if (scores === undefined || scores === null) {
      return false;
    }
    for (let i = 0; i < names.length; i++) {
      const v: number | undefined = scores[names[i]];
      if (v === undefined || typeof v !== 'number' || !isFinite(v) || v < 0 || v > 1) {
        return false;
      }
    }
    return true;
  }

  private static maxOf(scores: Record<string, number>, names: string[]): number {
    let m: number = 0;
    for (let i = 0; i < names.length; i++) {
      const v: number = EnvSoundRules.scoreOf(scores, names[i]);
      if (v > m) {
        m = v;
      }
    }
    return m;
  }

  static decide(whole: Record<string, number>, settings: EnvSoundSettings, me: boolean,
    gapScores: Record<string, number> = {} as Record<string, number>): EnvDecision {
    const s: number = EnvSoundRules.maxOf(whole, EnvSoundRules.speech);
    const h: number = EnvSoundRules.maxOf(whole, EnvSoundRules.human);
    const music: number = EnvSoundRules.scoreOf(whole, 'Music');
    const valid: boolean = EnvSoundRules.complete(whole, EnvSoundRules.wholeNames());
    const gapNames: string[] = EnvSoundRules.gapNames();
    const gapValid: boolean = EnvSoundRules.complete(gapScores, gapNames);
    const media: boolean = settings.enabled && valid && !me && s >= ENV_MEDIA_SPEECH && music >= ENV_MEDIA_MUSIC;
    let gapHit: boolean = false;
    for (let i = 0; i < gapNames.length; i++) {
      if (EnvSoundRules.scoreOf(whole, gapNames[i]) >= ENV_CONTENT_LIMIT) {
        gapHit = true;
        break;
      }
    }
    const background: boolean = settings.enabled && valid && !me && s < ENV_SPEECH_LIMIT &&
      h < ENV_HUMAN_LIMIT && gapHit;
    let verdict: string = ENV_VERDICT_KEEP;
    let reason: string = '';
    if (media) {
      verdict = ENV_VERDICT_MEDIA;
      reason = '疑似影视';
    } else if (background) {
      verdict = ENV_VERDICT_SKIPPABLE;
      reason = music >= ENV_CONTENT_LIMIT ? '音乐' : '环境音';
    }
    const labels: string[][] = EnvSoundRules.labels(valid && gapValid ? gapScores : {} as Record<string, number>,
      settings, media);
    return {
      verdict: verdict,
      reason: reason,
      tags: labels[0],
      sounds: labels[1],
      skip: media && settings.media === ENV_MEDIA_SKIP,
      hold: verdict === ENV_VERDICT_SKIPPABLE || (media && settings.media === ENV_MEDIA_NODIGEST),
      media: media,
    };
  }

  /** 返回 [tags, sounds]；只有 settings.enabled 时才会出标签。 */
  static labels(gaps: Record<string, number>, settings: EnvSoundSettings, media: boolean): string[][] {
    const tagsOut: string[] = [];
    const soundsOut: string[] = [];
    if (settings.enabled && settings.tags) {
      for (let i = 0; i < EnvSoundRules.tags.length; i++) {
        const r: EnvTagRule = EnvSoundRules.tags[i];
        if (EnvSoundRules.anyHit(gaps, r.threshold, r.labels)) {
          tagsOut.push(r.key);
        }
      }
    }
    if (settings.enabled && settings.specialSounds && !media) {
      for (let i = 0; i < EnvSoundRules.sounds.length; i++) {
        const r: EnvSpecialRule = EnvSoundRules.sounds[i];
        if (EnvSoundRules.anyHit(gaps, r.threshold, r.labels)) {
          soundsOut.push(r.key);
        }
      }
    }
    return [tagsOut, soundsOut];
  }

  private static anyHit(scores: Record<string, number>, min: number, names: string[]): boolean {
    for (let i = 0; i < names.length; i++) {
      const v: number = EnvSoundRules.scoreOf(scores, names[i]);
      if (v >= min && v <= 1) {
        return true;
      }
    }
    return false;
  }

  /** 对齐原版 EnvSoundEvidence.compactEnvScore：只保留 0.001..1，向下保留三位小数。 */
  static compactScores(scores: Record<string, number>): Record<string, number> {
    const out: Record<string, number> = {};
    const keys: string[] = Object.keys(scores);
    for (let i = 0; i < keys.length; i++) {
      const k: string = keys[i];
      const v: number = scores[k];
      if (typeof v !== 'number' || !isFinite(v) || v < 0.001 || v > 1) {
        continue;
      }
      const c: number = Math.floor(v * 1000) / 1000;
      if (c >= 0.001) {
        out[k] = c;
      }
    }
    return out;
  }

  /**
   * 原版 EnvSoundGaps.extract：非人声区间先筛原长 ≥0.5s，再两端各收 0.1s；
   * 收边后不足 2s 不推理；>30s 时在拼接时间轴上均匀取 30 个连续 1s 窗拼接。
   * ranges 为闭区间 [first,last]（样本下标）。
   */
  static extractGaps(pcmLen: number, nonSpeech: number[][]): EnvGapResult {
    const empty: EnvGapResult = {
      pcm: new Float32Array(0), availableSamples: 0, rawRanges: nonSpeech, trimmedRanges: [],
    };
    const trimmed: number[][] = [];
    let previousEnd: number = -1;
    for (let i = 0; i < nonSpeech.length; i++) {
      const r: number[] = nonSpeech[i];
      if (r.length < 2 || r[0] > r[1] || r[0] <= previousEnd || r[1] >= pcmLen) {
        continue;
      }
      previousEnd = r[1];
      const len: number = r[1] - r[0] + 1;
      if (len >= ENV_GAP_MIN_RAW) {
        trimmed.push([r[0] + ENV_GAP_TRIM, r[1] - ENV_GAP_TRIM]);
      }
    }
    let total: number = 0;
    for (let i = 0; i < trimmed.length; i++) {
      total += trimmed[i][1] - trimmed[i][0] + 1;
    }
    empty.trimmedRanges = trimmed;
    empty.availableSamples = total;
    if (total < ENV_GAP_MIN_SAMPLES || trimmed.length === 0) {
      return empty;
    }
    const outLen: number = Math.min(total, ENV_GAP_LIMIT);
    const out: Float32Array = new Float32Array(outLen);
    const windows: number[][] = [];
    if (total <= ENV_GAP_LIMIT) {
      windows.push([0, total - 1]);
    } else {
      for (let i = 0; i < 30; i++) {
        const st: number = Math.floor(i * (total - ENV_RATE) / 29);
        windows.push([st, st + ENV_RATE - 1]);
      }
    }
    let target: number = 0;
    let index: number = 0;
    let logicalStart: number = 0;
    for (let w = 0; w < windows.length; w++) {
      const win: number[] = windows[w];
      let at: number = win[0];
      while (at <= win[1]) {
        while (index < trimmed.length) {
          const len: number = trimmed[index][1] - trimmed[index][0] + 1;
          if (at >= logicalStart + len) {
            logicalStart += len;
            index++;
          } else {
            break;
          }
        }
        if (index >= trimmed.length) {
          break;
        }
        const len: number = trimmed[index][1] - trimmed[index][0] + 1;
        const count: number = Math.min(win[1] - at + 1, logicalStart + len - at);
        const src: number = trimmed[index][0] + at - logicalStart;
        for (let k = 0; k < count && target < outLen; k++) {
          out[target] = 0; // 由调用方从 pcm 填充（纯函数不持有 pcm 本体）
          target++;
        }
        void src;
        at += count;
      }
    }
    return { pcm: out, availableSamples: total, rawRanges: nonSpeech, trimmedRanges: trimmed };
  }

  /** 上面只算长度/布局；真正取样本由 worker 按同样窗口逻辑直接拼（保持音高）。 */
  static extractGapPcm(pcm: Float32Array, nonSpeech: number[][]): EnvGapResult {
    const layout: EnvGapResult = EnvSoundRules.extractGaps(pcm.length, nonSpeech);
    const out: Float32Array = new Float32Array(layout.pcm.length);
    const trimmed: number[][] = layout.trimmedRanges;
    const total: number = layout.availableSamples;
    if (out.length === 0 || trimmed.length === 0) {
      return { pcm: out, availableSamples: total, rawRanges: nonSpeech, trimmedRanges: trimmed };
    }
    const windows: number[][] = [];
    if (total <= ENV_GAP_LIMIT) {
      windows.push([0, total - 1]);
    } else {
      for (let i = 0; i < 30; i++) {
        const st: number = Math.floor(i * (total - ENV_RATE) / 29);
        windows.push([st, st + ENV_RATE - 1]);
      }
    }
    let target: number = 0;
    let index: number = 0;
    let logicalStart: number = 0;
    for (let w = 0; w < windows.length; w++) {
      const win: number[] = windows[w];
      let at: number = win[0];
      while (at <= win[1]) {
        while (index < trimmed.length) {
          const len: number = trimmed[index][1] - trimmed[index][0] + 1;
          if (at >= logicalStart + len) {
            logicalStart += len;
            index++;
          } else {
            break;
          }
        }
        if (index >= trimmed.length) {
          break;
        }
        const len: number = trimmed[index][1] - trimmed[index][0] + 1;
        const count: number = Math.min(win[1] - at + 1, logicalStart + len - at);
        const src: number = trimmed[index][0] + at - logicalStart;
        for (let k = 0; k < count && target < out.length; k++) {
          if (src + k >= 0 && src + k < pcm.length) {
            out[target] = pcm[src + k];
          }
          target++;
        }
        at += count;
      }
    }
    return { pcm: out, availableSamples: total, rawRanges: nonSpeech, trimmedRanges: trimmed };
  }

  /** 由 VAD 检出的说话区间 [start,end) 求补集（没人说话的闭区间 [first,last]）。 */
  static nonSpeechRanges(pcmLen: number, speechRanges: number[][]): number[][] {
    const out: number[][] = [];
    let prev: number = 0;
    for (let i = 0; i < speechRanges.length; i++) {
      const a: number = Math.max(0, Math.min(pcmLen, Math.round(speechRanges[i][0])));
      const b: number = Math.max(a, Math.min(pcmLen, Math.round(speechRanges[i][1])));
      if (a > prev) {
        out.push([prev, a - 1]);
      }
      if (b > prev) {
        prev = b;
      }
    }
    if (prev < pcmLen) {
      out.push([prev, pcmLen - 1]);
    }
    return out;
  }
}
