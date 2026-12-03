"""优先读正式版 w2 缓存。可选的原段/合并录音仅在电脑上用已有 CAM++ 补窗。"""
import hashlib
import re
import struct
import subprocess
import sys
import tempfile
import unicodedata
from collections import Counter, defaultdict
from pathlib import Path

import numpy as np

from snapshot import PRIVATE, group_key

DIAG = Path(__file__).resolve().parents[1] / "voiceprint-diag"
sys.path.insert(0, str(DIAG))
from diag import ROOT, fbank, trim, unit
import onnxruntime as ort

MODEL = ROOT / "app/src/main/assets/voiceprint/campplus.onnx"


def windows(segment, lines):
    merged = []
    for row in lines:
        a = max(segment["startAt"], row["startAt"])
        b = min(segment["endAt"], row["endAt"])
        if b <= a:
            continue
        if merged and a <= merged[-1][1]:
            merged[-1][1] = max(b, merged[-1][1])
        else:
            merged.append([a, b])
    return [(t, min(t + 3000, b)) for a, b in merged for t in range(a, b, 3000)]


def cache_key(segment, lines):
    fields = ["campplus-v1", str(segment["id"]), segment["path"], str(segment["startAt"]), str(segment["endAt"])]
    fields.extend(f"{r['id']}:{r['startAt']}:{r['endAt']}:{group_key(r)}" for r in lines)
    return hashlib.sha256("|".join(fields).encode()).hexdigest()


def phone_window(path):
    raw = path.read_bytes()
    version, duration, present = struct.unpack(">iqB", raw[:13])
    if version != 1 or duration < 0 or present not in (0, 1) or len(raw) != 13 + 768 * present:
        raise ValueError("三秒窗文件格式错误")
    if not present:
        return None
    vector = np.frombuffer(raw[13:], ">f4").astype("f")
    if not np.isfinite(vector).all() or np.linalg.norm(vector) < 1e-10:
        raise ValueError("三秒窗向量无效")
    return unit(vector)


def normalized(text):
    return "".join(c for c in unicodedata.normalize("NFKC", text).lower() if c.isalnum())


def millis(stamp):
    h, m, s, ms = map(int, re.split("[:,]", stamp))
    return ((h * 60 + m) * 60 + s) * 1000 + ms


def aligned_offsets(srt, groups):
    cues = defaultdict(set)
    for block in srt.read_text(encoding="utf-8-sig").strip().split("\n\n"):
        _, time, body = block.split("\n", 2)
        if "：" in body:
            cues[normalized(body.split("：", 1)[1])].add(tuple(map(millis, time.split(" --> "))))
    freq = Counter(normalized(r["text"]) for rows in groups.values() for r in rows if "text" in r)
    offsets = {}
    for sid, rows in groups.items():
        if any("text" not in r for r in rows):
            continue
        anchors = []
        for row in rows:
            key = normalized(row["text"])
            if len(key) >= 8 and freq[key] == 1 and len(cues[key]) == 1:
                a, b = next(iter(cues[key]))
                if b - a == row["endAt"] - row["startAt"]:
                    anchors.append(a - row["startAt"])
        if len(anchors) < 2 or len(set(anchors)) != 1:
            continue
        offset = anchors[0]
        if all((r["startAt"] + offset, r["endAt"] + offset) in cues[normalized(r["text"])] for r in rows):
            offsets[sid] = offset
    return offsets


def decode(path):
    raw = subprocess.check_output(["ffmpeg", "-nostdin", "-v", "error", "-i", str(path),
                                   "-vn", "-ac", "1", "-ar", "16000", "-f", "s16le", "-"])
    return np.frombuffer(raw, "<i2")


class WindowSource:
    def __init__(self, audio, offsets):
        self.audio = audio
        self.offsets = offsets
        self.merged_pcm = None
        self.session = None
        self.hashes = {}
        self.origin = Counter()

    def digest(self, path):
        if path not in self.hashes:
            self.hashes[path] = hashlib.sha256(path.read_bytes()).hexdigest()
        return self.hashes[path]

    def read(self, seg, rows, bounds):
        bounds = sorted(set(bounds))
        key = cache_key(seg, rows)
        features = {}
        for a, b in bounds:
            path = PRIVATE / "features" / f"w2-{key}-{a}-{b}"
            if path.is_file():
                features[a, b] = phone_window(path)
        self.origin["phone"] += len(features)
        missing = [w for w in bounds if w not in features]
        if not missing:
            return features
        original = PRIVATE / "segments" / (str(seg["id"]) + Path(seg["path"]).suffix)
        if original.is_file():
            audio, offset = original, -seg["startAt"]
        elif seg["id"] in self.offsets:
            audio, offset = self.audio, self.offsets[seg["id"]]
        else:
            return None
        # 输出按输入内容和对齐偏移分代；旧录音或前端改动不会命中。
        identity = (key, offset, missing, self.digest(audio), self.digest(MODEL),
                    self.digest(DIAG / "diag.py"), self.digest(Path(__file__)), ort.__version__, np.__version__)
        cache = PRIVATE / "windows" / (hashlib.sha256(repr(identity).encode()).hexdigest() + ".npz")
        if cache.is_file():
            with np.load(cache, allow_pickle=False) as data:
                vectors, valid = data["vectors"], data["valid"]
                if vectors.shape != (len(missing), 192) or valid.shape != (len(missing),) or not np.isfinite(vectors).all():
                    raise ValueError("电脑窗缓存损坏")
                features.update({w: v if present else None for w, v, present in zip(missing, vectors, valid)})
            self.origin["computer_cache"] += len(missing)
            return features
        if audio == self.audio:
            if self.merged_pcm is None:
                self.merged_pcm = decode(audio)
            pcm = self.merged_pcm
        else:
            pcm = decode(audio)
        vectors, valid = [], []
        for a, b in missing:
            start, end = (a + offset) * 16, (b + offset) * 16
            if audio == original:
                # 与手机 coerceIn 一致：容器时长与最后一个时间戳可差几毫秒。
                start = min(max(start, 0), len(pcm))
                end = min(max(end, start), len(pcm))
            elif not 0 <= start < end <= len(pcm):
                return None
            speech = trim(pcm[start:end])
            v = None
            if len(speech) >= 24000:
                if self.session is None:
                    options = ort.SessionOptions()
                    options.intra_op_num_threads = options.inter_op_num_threads = 1
                    self.session = ort.InferenceSession(str(MODEL), options, providers=["CPUExecutionProvider"])
                v = unit(self.session.run(None, {"x": fbank(speech)[None]})[0][0])
            vectors.append(v if v is not None else np.zeros(192, dtype="f"))
            valid.append(v is not None)
            features[a, b] = v
        cache.parent.mkdir(exist_ok=True)
        with tempfile.NamedTemporaryFile(dir=cache.parent, suffix=".npz", delete=False) as temp:
            np.savez(temp, vectors=vectors, valid=valid)
        Path(temp.name).replace(cache)
        self.origin["computer_extract"] += len(missing)
        return features
