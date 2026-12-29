#pragma once
#include "kaldi-native-fbank/csrc/online-feature.h"
#include <algorithm>
#include <vector>

// Input PCM16 amplitude, 16 kHz. Stack seven frames at stride six with edge
// replication.
inline std::vector<float> features(const std::vector<float> &pcm) {
  knf::FbankOptions opt;
  opt.frame_opts.dither = 0;
  opt.frame_opts.snip_edges = true;
  opt.frame_opts.window_type = "hamming";
  opt.frame_opts.samp_freq = 16000;
  opt.mel_opts.num_bins = 80;
  knf::OnlineFbank bank(opt);
  bank.AcceptWaveform(16000, pcm.data(), pcm.size());
  bank.InputFinished();
  int n = bank.NumFramesReady();
  std::vector<float> x;
  x.reserve((n + 5) / 6 * 560);
  for (int i = 0; i < n; i += 6)
    for (int j = -3; j <= 3; j++) {
      auto p = bank.GetFrame(std::clamp(i + j, 0, n - 1));
      x.insert(x.end(), p, p + 80);
    }
  return x;
}
