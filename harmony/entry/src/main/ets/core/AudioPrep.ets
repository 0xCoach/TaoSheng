/**
 * 上传前的音频整形。这一层原来完全没有，是「同一套 ASR、鸿蒙版却更差」的直接原因之一。
 *
 * 为什么要做（第一性原理）：
 * 1) 手机 MIC 是裸麦克风，远场（车内、两人隔座）人声电平往往只有 -45～-35 dBFS，
 *    近讲是 -20 dBFS 量级。识别模型对输入电平敏感，同一句话电平差 20dB，
 *    错字率会明显变高。原版安卓拿的是 VOICE_RECOGNITION 系音源，自带增益与降噪，
 *    所以它在车上不那么吃亏；我们既然只能用裸 MIC，就必须在上传前把电平拉齐。
 * 2) 段里夹着长静音 / 空调路噪时，云端容易「听出」不存在的句子（日志里一路 "The."）。
 *    段级先按语音帧比例和峰值判断「这段到底有没有人说话」，没有就不上传。
 *
 * 约束：只做线性的增益和门限判断，不改频谱、不做降噪、不重采样，
 * 避免为了好看而牺牲转写准确度（涛声铁律：准确度优先）。
 */
const FRAME: number = 320; // 16k 下 20ms

export interface SegStats {
  /** 全段 RMS。 */
  rms: number;
  /** 语音帧（RMS≥0.005）占比 0～1。 */
  speechRatio: number;
  /** 语音帧的 90 分位 RMS，代表「这句话有多响」。 */
  loudRms: number;
}

export class AudioPrep {
  static stats(samples: Float32Array): SegStats {
    const out: SegStats = { rms: 0, speechRatio: 0, loudRms: 0 };
    if (samples.length === 0) {
      return out;
    }
    let total: number = 0;
    let frames: number = 0;
    let speechFrames: number = 0;
    const loud: number[] = [];
    for (let start = 0; start < samples.length; start += FRAME) {
      const end: number = Math.min(start + FRAME, samples.length);
      let energy: number = 0;
      for (let i = start; i < end; i++) {
        energy += samples[i] * samples[i];
      }
      const rms: number = Math.sqrt(energy / (end - start));
      total += energy;
      frames += 1;
      if (rms >= 0.005) {
        speechFrames += 1;
        loud.push(rms);
      }
    }
    out.rms = Math.sqrt(total / samples.length);
    out.speechRatio = frames > 0 ? speechFrames / frames : 0;
    if (loud.length > 0) {
      loud.sort((a: number, b: number) => a - b);
      out.loudRms = loud[Math.min(loud.length - 1, Math.floor(loud.length * 0.9))];
    }
    return out;
  }

  /**
   * 把整段拉回到「正常近讲」电平（目标 loudRms≈0.05，约 -26 dBFS），峰值限幅 0.97。
   *
   * 目标值不是拍脑袋：同一段真人对话，原样（p90≈0.036）云端能分出两个说话人；
   * 把它整体压到 -12dB 再送，云端只回一句且文字明显错（“今天做的是你布置”）；
   * 补回增益后又完全恢复。说明电平确实决定识别质量与分句。
   * 但也不能拉太狠——拉到 0.12 时云端会把两个说话人合成一句，所以目标取 0.05，
   * 增益上限 4 倍（约 +12dB），只补不削。
   */
  static normalize(samples: Float32Array): Float32Array {
    const st: SegStats = AudioPrep.stats(samples);
    if (st.loudRms <= 0) {
      return samples;
    }
    let gain: number = 0.05 / st.loudRms;
    if (gain > 4) {
      gain = 4;
    }
    if (gain < 1.05) {
      return samples;
    }
    const out: Float32Array = new Float32Array(samples.length);
    for (let i = 0; i < samples.length; i++) {
      let v: number = samples[i] * gain;
      out[i] = v > 0.97 ? 0.97 : (v < -0.97 ? -0.97 : v);
    }
    return out;
  }

  /**
   * 这段值不值得上传：要么语音占比够，要么虽然短但足够响。
   * 纯噪声/静音段上传只会换回幻觉文本，还占云端串行队列。
   */
  static worthAsr(st: SegStats): boolean {
    if (st.rms < 0.0015) {
      return false;
    }
    return st.speechRatio >= 0.12 || st.loudRms >= 0.02;
  }

  /**
   * 夜间收紧门（并行态 sleeping 态才用）：夜间环境安静，真正的人声（梦话、起夜说话）
   * 电平不低、语音占比更高、持续更久；鼾声/喘息是周期性低频脉冲，语音帧占比低、段短。
   * 门槛比白天 `worthAsr` 严：段长 ≥1.2s、全段 RMS≥0.003、语音占比≥0.25 或 90 分位响度≥0.03。
   * 白天链路不走这个门，准确度不受影响。具体阈值待夜间真机样本复查后再调。
   */
  static worthAsrNight(st: SegStats, durSec: number): boolean {
    if (durSec < 1.2) {
      return false;
    }
    if (st.rms < 0.003) {
      return false;
    }
    return st.speechRatio >= 0.25 || st.loudRms >= 0.03;
  }

  /**
   * 云端幻觉句过滤：纯标点、单个拉丁词（The / And）、纯空白，
   * 以及不含任何汉字且长度 < 4 的句子。正常中文短句（“好”“走吧”）不受影响。
   */
  static junkText(text: string): boolean {
    const t: string = text.replace(/\s/g, '');
    if (t === '') {
      return true;
    }
    if (/^[，。！？、,.!?;；:：…·\-—"'“”‘’()（）\[\]【】]+$/.test(t)) {
      return true;
    }
    const hasCjk: boolean = /[\u4e00-\u9fa5]/.test(t);
    if (!hasCjk && t.length < 4) {
      return true;
    }
    return false;
  }
}
