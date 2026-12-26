/**
 * 热词同音纠正（对齐原版 `LocalHotwordCorrection.kt` / `HomophoneCorrector`）。
 *
 * 原版口径，一条不改：
 * - 热词按「读音」匹配，不按字面：每个字取全部读音（多音字全收），逐字都有读音才算可用热词；
 * - 长度 <2 个字的热词不参与（单字太容易误伤）；
 * - 按首字读音建倒排索引，同长度候选里取**最长**匹配；
 * - 同长度出现多个候选（歧义）时**不改**，也不退回较短候选；
 * - 原文本身就是某个带读音的热词、或原文是常用词（`common-words.txt`）时**不改**——
 *   这条最要紧：「已经对」和「常用词」不能被改坏，宁可漏改。
 *
 * 与原版的差异只有一处：原版没有字表命中时用 TinyPinyin 兜底，鸿蒙版没有拼音库，
 * 未收字视为「无读音」直接跳过该位置（仍然是保守方向：不改）。
 *
 * 词表放 rawfile/homophones/，首次纠正时才解析，不占启动时间。
 */
import { util } from '@kit.ArkTS';
import { common } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

interface Word {
  text: string;
  /** 每个字一组读音，按字序排列。 */
  sounds: string[][];
}

export interface HomophoneResult {
  text: string;
  fixes: number;
}

/** 按 code point 拆字，代理对（扩展区汉字、emoji）算一个字。 */
function splitChars(s: string): string[] {
  const out: string[] = [];
  for (let i = 0; i < s.length; i++) {
    const c: number = s.charCodeAt(i);
    if (c >= 0xD800 && c <= 0xDBFF && i + 1 < s.length) {
      out.push(s.substring(i, i + 2));
      i++;
    } else {
      out.push(s.charAt(i));
    }
  }
  return out;
}

export class Homophone {
  private static readings: Map<string, string[]> = new Map();
  /** 常用字单读音：readings.txt 只收扩展区/生僻字，常用字靠这张表（原版用随包 TinyPinyin）。 */
  private static single: Map<string, string> = new Map();
  private static commonWords: Set<string> = new Set();
  private static ready: boolean = false;
  private static tried: boolean = false;
  private static ctx: common.Context | undefined = undefined;
  /** 热词快照与索引：热词不变就不重建（原版同样只在变化时重建）。 */
  private static prevKey: string = '';
  private static byFirstSound: Map<string, Word[]> = new Map();

  /** CloudAsr.load 时把 context 交进来；真正解析推迟到第一次纠正。 */
  static bind(ctx: common.Context): void {
    Homophone.ctx = ctx;
  }

  static isReady(): boolean {
    return Homophone.ready;
  }

  /**
   * 预热：启动后延迟调用，把 50 万字的表解析挪出首屏。
   * 不预热也正确，只是第一次转写要等一次同步解析。
   */
  static warmup(): void {
    if (Homophone.ctx === undefined) {
      return;
    }
    Homophone.ensure();
  }

  private static readRaw(c: common.Context, name: string): string {
    const bytes: Uint8Array = c.resourceManager.getRawFileContentSync(`homophones/${name}`);
    return util.TextDecoder.create('utf-8').decodeToString(bytes);
  }

  /** 懒加载两张表；失败只试一次，失败后退化成"不做纠正"，绝不影响转写。 */
  private static ensure(): boolean {
    if (Homophone.ready) {
      return true;
    }
    if (Homophone.tried) {
      return false;
    }
    Homophone.tried = true;
    const c: common.Context | undefined = Homophone.ctx;
    if (c === undefined) {
      log('homophone_no_ctx', 1);
      return false;
    }
    const t0: number = Date.now();
    try {
      const rl: string[] = Homophone.readRaw(c, 'readings.txt').split('\n');
      for (let i = 0; i < rl.length; i++) {
        const line: string = rl[i].trim();
        if (line === '') {
          continue;
        }
        const sp: number = line.indexOf(' ');
        if (sp <= 0) {
          continue;
        }
        const ch: string = line.substring(0, sp);
        const sounds: string[] = line.substring(sp + 1).split(',');
        if (ch !== '' && sounds.length > 0) {
          Homophone.readings.set(ch, sounds);
        }
      }
      const cl: string[] = Homophone.readRaw(c, 'common-words.txt').split('\n');
      for (let i = 0; i < cl.length; i++) {
        const w: string = cl[i].trim();
        if (w !== '') {
          Homophone.commonWords.add(w);
        }
      }
      // 常用字单读音（由随包 TinyPinyin 的码表解码而来）：只补 readings 未收的字。
      const sl: string[] = Homophone.readRaw(c, 'tiny-single.txt').split('\n');
      for (let i = 0; i < sl.length; i++) {
        const line: string = sl[i].trim();
        if (line === '') {
          continue;
        }
        const sp: number = line.indexOf(' ');
        if (sp <= 0) {
          continue;
        }
        Homophone.single.set(line.substring(0, sp), line.substring(sp + 1));
      }
      Homophone.ready = Homophone.readings.size > 0 || Homophone.single.size > 0;
      log('homophone_loaded', `${Homophone.readings.size}:${Homophone.single.size}:${Homophone.commonWords.size}:${Date.now() - t0}ms`);
      return Homophone.ready;
    } catch (e) {
      const err = e as BusinessError;
      log('homophone_load_error', `${err.code}:${err.message}`);
      return false;
    }
  }

  /** 一个字的读音：readings 收全读音，未收则用常用字单读音；都没有就返回空（不猜）。 */
  private static soundsOf(ch: string): string[] {
    const v: string[] | undefined = Homophone.readings.get(ch);
    if (v !== undefined) {
      return v;
    }
    const s: string | undefined = Homophone.single.get(ch);
    return s === undefined ? [] : [s];
  }

  private static rebuild(hotwords: string[]): void {
    const key: string = hotwords.join('\u0001');
    if (key === Homophone.prevKey) {
      return;
    }
    const words: Word[] = [];
    const seen: Set<string> = new Set();
    for (let i = 0; i < hotwords.length; i++) {
      const text: string = hotwords[i];
      if (text === '' || seen.has(text)) {
        continue;
      }
      seen.add(text);
      const chars: string[] = splitChars(text);
      if (chars.length < 2) {
        continue;
      }
      const sounds: string[][] = [];
      let ok: boolean = true;
      for (let k = 0; k < chars.length; k++) {
        const s: string[] = Homophone.soundsOf(chars[k]);
        if (s.length === 0) {
          ok = false;
          break;
        }
        sounds.push(s);
      }
      if (ok) {
        words.push({ text: text, sounds: sounds } as Word);
      }
    }
    const idx: Map<string, Word[]> = new Map();
    for (let i = 0; i < words.length; i++) {
      const w: Word = words[i];
      const first: string[] = w.sounds[0];
      for (let k = 0; k < first.length; k++) {
        const bucket: Word[] | undefined = idx.get(first[k]);
        if (bucket === undefined) {
          idx.set(first[k], [w]);
        } else {
          bucket.push(w);
        }
      }
    }
    // 同一首音下长的优先：逐位置取最长匹配时不用每次排序。
    idx.forEach((list: Word[]) => {
      list.sort((a: Word, b: Word) => b.sounds.length - a.sounds.length);
    });
    Homophone.byFirstSound = idx;
    Homophone.prevKey = key;
    log('homophone_index', words.length);
  }

  /**
   * 对一段文本做同音纠正。
   * 只在「整段按读音命中某个热词、且原文不是常用词、且同长度只有一个候选」时改。
   */
  static correct(text: string, hotwords: string[]): HomophoneResult {
    const out: HomophoneResult = { text: text, fixes: 0 };
    if (text === '' || hotwords.length === 0) {
      return out;
    }
    if (!Homophone.ensure()) {
      return out;
    }
    Homophone.rebuild(hotwords);
    if (Homophone.byFirstSound.size === 0) {
      return out;
    }
    const chars: string[] = splitChars(text);
    const sounds: string[][] = [];
    for (let i = 0; i < chars.length; i++) {
      sounds.push(Homophone.soundsOf(chars[i]));
    }
    const buf: string[] = [];
    let pos: number = 0;
    let fixes: number = 0;
    while (pos < chars.length) {
      const firsts: string[] = sounds[pos];
      let best: number = 0;
      let hit: Word | undefined = undefined;
      let tied: boolean = false;
      if (firsts.length > 0) {
        const cands: Word[] = [];
        for (let k = 0; k < firsts.length; k++) {
          const bucket: Word[] | undefined = Homophone.byFirstSound.get(firsts[k]);
          if (bucket === undefined) {
            continue;
          }
          for (let j = 0; j < bucket.length; j++) {
            const w: Word = bucket[j];
            if (cands.indexOf(w) >= 0) {
              continue;
            }
            if (pos + w.sounds.length > chars.length) {
              continue;
            }
            let all: boolean = true;
            for (let o = 0; o < w.sounds.length; o++) {
              const need: string[] = w.sounds[o];
              const have: string[] = sounds[pos + o];
              let one: boolean = false;
              for (let n = 0; n < need.length; n++) {
                if (have.indexOf(need[n]) >= 0) {
                  one = true;
                  break;
                }
              }
              if (!one) {
                all = false;
                break;
              }
            }
            if (all) {
              cands.push(w);
            }
          }
        }
        for (let i = 0; i < cands.length; i++) {
          const len: number = cands[i].sounds.length;
          if (len > best) {
            best = len;
            hit = cands[i];
            tied = false;
          } else if (len === best && hit !== undefined && cands[i].text !== hit.text) {
            tied = true;
          }
        }
      }
      if (hit === undefined || best === 0) {
        buf.push(chars[pos]);
        pos++;
        continue;
      }
      const original: string = chars.slice(pos, pos + best).join('');
      // 和热词一个字都不重合的，视为"另一个词只是恰好同音"，不改。
      // 这条比原版严：拿手机里 550 句真实转写跑过，只按原版口径会命中 13 处，
      // 全都是「都不→豆包」「服服→比比」「样吃→阳气」这类整词误改，一条都不能留。
      const hitChars: string[] = splitChars(hit.text);
      let same: number = 0;
      for (let o = 0; o < best; o++) {
        if (chars[pos + o] === hitChars[o]) {
          same++;
        }
      }
      // 同长歧义（含原文本身就是某个热词）不改；常用词不改；相同不改；无重合不改。
      if (tied || original === hit.text || Homophone.commonWords.has(original) || same === 0) {
        buf.push(original);
      } else {
        buf.push(hit.text);
        fixes++;
      }
      pos += best;
    }
    out.text = buf.join('');
    out.fixes = fixes;
    return out;
  }
}
