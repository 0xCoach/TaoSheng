/**
 * 说话人分析 worker：把「分人 + 声纹」全部搬离 UI 线程。
 *
 * 2026-12-12 复盘（第一性原理）：
 *  - 分人 process() 在 26.78s 的段上跑 6043ms，同步占 UI 线程 → THREAD_BLOCK_6S，
 *    进程被系统杀掉（标注页“卡死重启”、装机自检第 6 步 False 都是这一个根因）；
 *  - 同一段时间音频 readData 回调进不来 → 采样丢失：说话密集的分钟只剩 79% 音频，
 *    直接表现为“识别率比原版差”“文本缺词”；
 *  - 声纹嵌入（整段一次 + 分组再一次 + multiSpeaker 每 0.5s 一个窗）也是同步原生调用，
 *    20s 的段光分组嵌入就 1.3s，同样在堵主线程。
 * 结论：凡是毫秒级以上的 DSP 都不许放在 UI 线程。这里统一收口：读 wav、分人、判人
 * 一次做完，只把结论（每句谁说的、多少分、是否重叠）回传页面。
 */
import { ErrorEvent, MessageEvents, ThreadWorkerGlobalScope, worker } from '@kit.ArkTS';
import { Context } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { Diarize, DiarLayout, DiarTurn } from '../core/Diarize';
import { Voiceprint } from '../core/Voiceprint';
import { SpeakerProfile, ProfileAssign } from '../core/SpeakerProfile';
import { Rejudge, RejudgeStat } from '../core/Rejudge';
import { AsrSegment } from '../core/CloudAsr';

const workerPort: ThreadWorkerGlobalScope = worker.workerPort;
const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';
const RATE: number = 16000;

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

interface InitMsg {
  msgType: string;
  context: Context;
}

interface JobMsg {
  msgType: string;
  seq: number;
  path: string;
  day: string;
  starts: number[];
  ends: number[];
}

interface DoneMsg {
  msgType: string;
  seq: number;
  ok: boolean;
  ms: number;
  diarMs: number;
  turns: number;
  speakers: number;
  hasTurns: boolean;
  tag: string[];
  overlap: boolean[];
  who: string[];
  score: number[];
  multi: boolean[];
  /** 当天说话人档案 id（P1/P2…）；标注页按档案名回显，历史行也能追出名字。 */
  profile: string[];
  err: string;
}

interface ReadyOut {
  msgType: string;
  ok: boolean;
  ms: number;
  err: string;
}

let inited: boolean = false;
let ctxRef: Context | undefined = undefined;

function ready(ok: boolean, ms: number, err: string): void {
  const m: ReadyOut = { msgType: 'ready', ok: ok, ms: ms, err: err };
  workerPort.postMessage(m);
}

function doInit(m: InitMsg): void {
  ctxRef = m.context;
  const t0: number = Date.now();
  const vpOk: boolean = Voiceprint.load(m.context);
  if (vpOk) {
    SpeakerProfile.load(m.context);
  }
  const diarOk: boolean = Diarize.load(m.context);
  inited = vpOk;
  log('speaker_worker_ready', `${vpOk ? 1 : 0}:${diarOk ? 1 : 0}:${Date.now() - t0}ms`);
  ready(vpOk, Date.now() - t0, vpOk ? '' : 'voiceprint');
}

/**
 * 判人单位从「句子」改成「档案」（2026-12-12 返工，见 core/SpeakerProfile.ets 文件头）：
 *  1) 有 turn：按 turn 分组，组内 3s 窗均值 → 并入/新开当天档案；句子继承档案名；
 *     重叠句只打 overlap 标记，不再等于「无名」（两人饭桌 60% 句子被判重叠，旧规则直接留空）；
 *  2) 逐句兜底（无 turn / 标签对不上）：句子向量也并入档案，名字仍取档案名；
 *  3) 档案命名只发生在 worker 内、攒够 3 个窗之后，主线程不参与。
 */
async function analyze(m: JobMsg): Promise<DoneMsg> {
  const t0: number = Date.now();
  const out: DoneMsg = {
    msgType: 'done', seq: m.seq, ok: false, ms: 0, diarMs: 0, turns: 0, speakers: 0,
    hasTurns: false, tag: [], overlap: [], who: [], score: [], multi: [], profile: [], err: '',
  };
  if (!inited || ctxRef === undefined) {
    out.err = 'not_inited';
    out.ms = Date.now() - t0;
    return out;
  }
  try {
    const pcm: Float32Array = Voiceprint.readWav(m.path);
    const n: number = m.starts.length;
    const segs: AsrSegment[] = [];
    for (let i = 0; i < n; i++) {
      segs.push({ start: m.starts[i], end: m.ends[i], text: '', speaker: 0 });
    }
    const durSec: number = pcm.length / RATE;
    const tD: number = Date.now();
    const turns: DiarTurn[] = pcm.length >= RATE * 2 ? await Diarize.turnsAsync(ctxRef, pcm) : [];
    out.diarMs = Date.now() - tD;
    out.turns = turns.length;
    const layout: DiarLayout = Diarize.layout(segs, turns, pcm.length);
    out.speakers = layout.speakers;
    out.hasTurns = turns.length > 0;
    for (let i = 0; i < n; i++) {
      out.tag.push('');
      out.overlap.push(false);
      out.who.push('');
      out.score.push(0);
      out.multi.push(false);
      out.profile.push('');
    }
    if (turns.length > 0) {
      const gTag: string[] = [];
      const gName: string[] = [];
      const gScore: number[] = [];
      const gId: string[] = [];
      // 同一段里不同 diar 组一定是不同的人：后处理的组不许并进前面组已占用的档案。
      const used: string[] = [];
      for (let g = 0; g < layout.groups.length; g++) {
        const gms: number = Math.round(layout.groups[g].samples / RATE * 1000);
        const vec: Float32Array = Voiceprint.embedRanges(pcm, layout.groups[g].ranges);
        const as: ProfileAssign = SpeakerProfile.assign(m.day, vec, gms, used);
        if (as.id !== '') {
          used.push(as.id);
        }
        gTag.push(layout.groups[g].tag);
        gId.push(as.id);
        gName.push(as.name);
        gScore.push(Math.round(as.score * 1000) / 1000);
        log('diar_group', `${m.seq}:${layout.groups[g].tag}:${(gms / RATE).toFixed(1)}s:${as.id}:` +
          `${as.name === '' ? '未知' : as.name}:${as.score.toFixed(3)}`);
      }
      if (n > 1 && layout.tags.length === n) {
        for (let i = 0; i < n; i++) {
          const t = layout.tags[i];
          const gi: number = t.tag === '' ? -1 : gTag.indexOf(t.tag);
          out.tag[i] = t.tag;
          out.overlap[i] = t.overlap;
          out.profile[i] = gi >= 0 ? gId[gi] : '';
          out.who[i] = gi >= 0 ? gName[gi] : '';
          out.score[i] = gi >= 0 ? gScore[gi] : 0;
        }
      } else if (n > 1) {
        for (let i = 0; i < n; i++) {
          const a: number = Math.max(0, Math.round(m.starts[i] * RATE));
          const b: number = Math.min(pcm.length, Math.round(m.ends[i] * RATE));
          if (b - a >= RATE * 0.6) {
            const sub: Float32Array = pcm.slice(a, b);
            const as: ProfileAssign = SpeakerProfile.assign(m.day, Voiceprint.embedUnit(sub),
              Math.round((b - a) / RATE * 1000));
            out.profile[i] = as.id;
            out.who[i] = as.name;
            out.score[i] = Math.round(as.score * 1000) / 1000;
          }
        }
      } else {
        const as: ProfileAssign = SpeakerProfile.assign(m.day, Voiceprint.embedUnit(pcm),
          Math.round(pcm.length / RATE * 1000));
        const onlyOne: boolean = layout.speakers <= 1;
        out.tag[0] = onlyOne && layout.groups.length === 1 ? layout.groups[0].tag : '';
        out.profile[0] = as.id;
        out.who[0] = as.name;
        out.score[0] = Math.round(as.score * 1000) / 1000;
        out.overlap[0] = !onlyOne;
      }
    } else if (n > 1) {
      for (let i = 0; i < n; i++) {
        const a: number = Math.max(0, Math.round(m.starts[i] * RATE));
        const b: number = Math.min(pcm.length, Math.round(m.ends[i] * RATE));
        if (b - a >= RATE * 0.6) {
          const sub: Float32Array = pcm.slice(a, b);
          const as: ProfileAssign = SpeakerProfile.assign(m.day, Voiceprint.embedUnit(sub),
            Math.round((b - a) / RATE * 1000));
          out.profile[i] = as.id;
          out.who[i] = as.name;
          out.score[i] = Math.round(as.score * 1000) / 1000;
        }
      }
    } else {
      const as: ProfileAssign = SpeakerProfile.assign(m.day, Voiceprint.embedUnit(pcm),
        Math.round(pcm.length / RATE * 1000));
      out.profile[0] = as.id;
      out.who[0] = as.name;
      out.score[0] = Math.round(as.score * 1000) / 1000;
    }
    SpeakerProfile.save(ctxRef);
    out.ok = true;
    out.ms = Date.now() - t0;
    log('speaker_done', `${m.seq}:${durSec.toFixed(1)}s:turns${turns.length}:spk${layout.speakers}:` +
      `diar${out.diarMs}ms:all${out.ms}ms`);
    return out;
  } catch (e) {
    const err = e as BusinessError;
    out.err = `${err.code}:${err.message}`;
    out.ms = Date.now() - t0;
    log('speaker_error', out.err);
    return out;
  }
}

workerPort.onmessage = (e: MessageEvents) => {
  const type: string = (e.data as Record<string, string>).msgType;
  if (type === 'init') {
    doInit(e.data as InitMsg);
    return;
  }
  if (type === 'job') {
    const m: JobMsg = e.data as JobMsg;
    analyze(m).then((res: DoneMsg) => {
      workerPort.postMessage(res);
    });
    return;
  }
  if (type === 'rejudge') {
    const m = e.data as Record<string, Object>;
    const days: number = m.days !== undefined && Number(m.days) > 0 ? Number(m.days) : 1;
    if (ctxRef !== undefined) {
      try {
        const st: RejudgeStat = Rejudge.run(ctxRef, days);
        log('rejudge_ack', `${days}d:${st.ok ? 1 : 0}:${st.named}:${st.err}`);
        workerPort.postMessage({ msgType: 'rejudged', ok: st.ok, days: days, named: st.named,
          rows: st.rows, segs: st.segs, ms: st.ms, err: st.err });
      } catch (err) {
        // 多日重算曾因历史段异常让 worker 直接抛错、页面一直转圈（#160）；必须回包。
        const msg: string = `${err}`;
        log('rejudge_crash', msg);
        workerPort.postMessage({ msgType: 'rejudged', ok: false, days: days, named: 0,
          rows: 0, segs: 0, ms: 0, err: `crash:${msg}` });
      }
    }
    return;
  }
};

workerPort.onerror = (err: ErrorEvent) => {
  log('speaker_worker_error', err.message);
};
