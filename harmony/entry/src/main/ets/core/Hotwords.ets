/**
 * 转写热词：本地词表 + 云端 prompt。
 * 词表落 files/hotwords.json，最多 200 个、每个 1..20 字；上送时按原版截 200 字符。
 * 只影响 ASR 同音字/专有名词倾向，不改原话，不降低未命中部分的识别。
 */
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { common } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Homophone, HomophoneResult } from './Homophone';
import { Voiceprint } from './Voiceprint';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

interface HotwordFile {
  words?: string[];
}

export interface HotwordFixResult {
  text: string;
  fixes: number;
}

export class Hotwords {
  static words: string[] = [];
  static loaded: boolean = false;

  private static path(ctx: common.Context): string {
    return `${ctx.filesDir}/hotwords.json`;
  }

  static normalize(raw: string[], limit: number = 200): string[] {
    const out: string[] = [];
    for (let i = 0; i < raw.length; i++) {
      const w: string = raw[i].trim();
      if (w.length < 1 || w.length > 20) {
        continue;
      }
      let bad: boolean = false;
      for (let k = 0; k < w.length; k++) {
        const c: number = w.charCodeAt(k);
        if (c < 32 || c === 127) {
          bad = true;
          break;
        }
      }
      if (bad || out.includes(w)) {
        continue;
      }
      out.push(w);
      if (out.length >= limit) {
        break;
      }
    }
    return out;
  }

  /**
   * 自动热词（对齐原版 HotwordSettings.automatic）：声纹注册人物名，只读、不写进 hotwords.json。
   * 本人「我」不作为称呼热词；人物改名/删除后下一次取词经 listPeople 自动跟随，无需挂钩子。
   */
  static automaticNames(): string[] {
    const raw: string[] = [];
    try {
      const people = Voiceprint.listPeople();
      for (let i = 0; i < people.length; i++) {
        if (!people[i].me) {
          raw.push(people[i].name);
        }
      }
    } catch (e) {
      // 声纹尚未初始化时不影响手动热词。
    }
    return Hotwords.normalize(raw, 500);
  }

  /**
   * 实际送 ASR / 同音纠正的合并词（对齐原版 Hotwords.merge）：
   * 手动词在前（去重时保留手动位置），自动人名在后。手动保存上限仍是 200，
   * 合并总量放宽到 500——注册人物很少，且要避免手动词占满 200 时把人名截掉。
   */
  static all(): string[] {
    const joined: string[] = [];
    const manual: string[] = Hotwords.words;
    for (let i = 0; i < manual.length; i++) {
      joined.push(manual[i]);
    }
    const auto: string[] = Hotwords.automaticNames();
    for (let i = 0; i < auto.length; i++) {
      joined.push(auto[i]);
    }
    return Hotwords.normalize(joined, 500);
  }

  /** 设置页只读展示：自动人名顿号连接；无则空串。 */
  static automaticDisplay(): string {
    return Hotwords.automaticNames().join('、');
  }

  static parse(text: string): string[] {
    const parts: string[] = text.split(/[\n\r,，、;；]+/);
    return Hotwords.normalize(parts);
  }

  static load(ctx: common.Context): boolean {
    if (Hotwords.loaded) {
      return true;
    }
    try {
      const p: string = Hotwords.path(ctx);
      if (!fileIo.accessSync(p)) {
        Hotwords.words = [];
        Hotwords.loaded = true;
        log('hotwords_cfg', 0);
        return true;
      }
      const st = fileIo.statSync(p);
      const buf: ArrayBuffer = new ArrayBuffer(st.size);
      const f: fileIo.File = fileIo.openSync(p, fileIo.OpenMode.READ_ONLY);
      fileIo.readSync(f.fd, buf);
      fileIo.closeSync(f);
      const text: string = util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
      const obj: HotwordFile = JSON.parse(text) as HotwordFile;
      Hotwords.words = Hotwords.normalize(obj.words ? obj.words : []);
      Hotwords.loaded = true;
      log('hotwords_cfg', Hotwords.words.length);
      return true;
    } catch (e) {
      const err = e as BusinessError;
      log('hotwords_load_error', `${err.code}:${err.message}`);
      Hotwords.words = [];
      Hotwords.loaded = true;
      return false;
    }
  }

  static save(ctx: common.Context, text: string): boolean {
    const words: string[] = Hotwords.parse(text);
    try {
      const p: string = Hotwords.path(ctx);
      const f: fileIo.File = fileIo.openSync(p,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify({ words: words } as HotwordFile));
      fileIo.closeSync(f);
      Hotwords.words = words;
      Hotwords.loaded = true;
      log('hotwords_saved', words.length);
      return true;
    } catch (e) {
      const err = e as BusinessError;
      log('hotwords_save_error', `${err.code}:${err.message}`);
      return false;
    }
  }

  static display(): string {
    return Hotwords.words.join('\n');
  }

  /** 原版 customPrompt：最多 200 字符，避免切在代理对中间。 */
  static prompt(): string {
    const all: string[] = Hotwords.all();
    if (all.length === 0) {
      return '';
    }
    let s: string = `可能出现的词：${all.join('、')}`;
    if (s.length > 200) {
      s = s.substring(0, 200);
      if (s.length > 0 && s.charCodeAt(s.length - 1) >= 0xD800 && s.charCodeAt(s.length - 1) <= 0xDBFF) {
        s = s.substring(0, s.length - 1);
      }
    }
    return s;
  }

  /**
   * 同音纠正：走 `Homophone`（读音级，对齐原版 `HomophoneCorrector`）。
   * 原来的实现是「等长且只差 1 个字就换」，与发音无关，会把读音完全不同的词改坏，
   * 已废弃；现在只在读音完整命中、无歧义、原文不是常用词时才改。
   */
  static correct(text: string): HotwordFixResult {
    const r: HomophoneResult = Homophone.correct(text, Hotwords.all());
    return { text: r.text, fixes: r.fixes } as HotwordFixResult;
  }
}
