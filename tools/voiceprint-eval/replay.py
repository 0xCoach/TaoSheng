"""离线真值盲算。只返回“我”或未认出，不把人工锁定结果用作预测。"""
import base64
from collections import defaultdict
from itertools import product

import numpy as np


MODES = list(product((False, True), repeat=3))


def banks_for(segment, segments, samples):
    people = defaultdict(list)
    for sample in samples:
        if sample["source"] in ("auto", "line-review") or sample["segmentId"] == segment["id"]:
            continue
        source = segments.get(sample["segmentId"], {})
        v = np.frombuffer(base64.b64decode(sample["vector"]["blob"]), "<f4")
        if len(v) == 192 and np.isfinite(v).all() and np.linalg.norm(v) > 1e-10:
            device = "mic" if sample["source"] == "enroll" else source.get("sourceId")
            people[sample["personId"]].append((sample["id"], v / np.linalg.norm(v), sample["durationMillis"], device))

    def ready(rows):
        return len(rows) >= 3 and sum(r[2] for r in rows) >= 30000

    same = [r for r in people[0] if r[3] == segment["sourceId"]]
    if ready(same):
        people[0] = same
    bank = {p: rows for p, rows in people.items() if ready(rows)}
    cohort = [r for p, rows in people.items() if p != 0 for r in rows]
    return bank, cohort


class Matcher:
    def __init__(self, bank, cohort, normalize, floor=0.0, z=2.0, stress=False):
        self.bank = bank
        self.cohort = cohort if normalize and len(cohort) >= 5 else []
        unique = {r[0]: r[1] for rows in [*bank.values(), self.cohort] for r in rows}
        idx = {key: i for i, key in enumerate(unique)}
        self.matrix = np.array(list(unique.values()))
        self.people = {p: [idx[r[0]] for r in rows] for p, rows in bank.items()}
        self.reference = [idx[r[0]] for r in self.cohort]
        self.cosines = 0
        self.floor = floor
        self.z = z
        self.stress = stress

    def owner(self, v):
        if 0 not in self.bank:
            return False
        scores = np.clip(self.matrix @ v, 0.0, 1.0)
        self.cosines += len(scores)
        ranked = {p: float(np.sort(scores[ids])[-3:].mean()) for p, ids in self.people.items()}
        me = ranked.pop(0)
        delta = 0.02 if self.stress else 0.0
        if ranked and me - max(ranked.values()) < 0.08 - delta:
            return False
        if self.reference:
            top = np.sort(scores[self.reference])[-5:]
            return me >= self.floor - delta and (me - top.mean()) / max(0.05, float(top.std())) >= self.z - (0.25 if self.stress else 0)
        return me >= 0.50 - delta


def center(vectors):
    mean = np.mean(vectors, axis=0)
    norm = np.linalg.norm(mean)
    return mean / norm if norm > 1e-10 else None


def predict(rows, bounds, features, matcher, mode):
    grouping, skip_noise, _ = mode
    votes = {}
    valid = [w for w in bounds if features[w] is not None]
    clean = set(valid)
    group_match = False
    tagged = rows[0]["speakerTag"]
    if tagged and tagged.startswith("uncertain:"):
        return {r["id"]: False for r in rows}
    if len(valid) >= 2 and (skip_noise or (grouping and tagged is not None)):
        middle = center([features[w] for w in valid])
        if middle is not None:
            consistency = {w: float(features[w] @ middle) for w in valid}
            matcher.cosines += len(valid)
            if skip_noise:
                clean = {w for w in valid if consistency[w] >= 0.60}
            # 整组传播的分散度门槛始终看所有有效窗，避免删窗后把混合组误判为同一人。
            # 沿用生产自动样本的一致性门槛；正交两簇等量混合时与均值的相似度约为 0.71。
            if (grouping and tagged is not None and min(consistency.values()) >= 0.85
                    and sum(b - a for a, b in valid) >= 0.75 * sum(b - a for a, b in bounds)):
                group_match = matcher.owner(middle)
    if not group_match:
        votes = {w: matcher.owner(features[w]) for w in clean}
    output = {}
    for row in rows:
        duration = max(1, row["endAt"] - row["startAt"])
        clear_ms = yes_ms = 0
        for w in bounds:
            overlap = max(0, min(w[1], row["endAt"]) - max(w[0], row["startAt"]))
            if w in clean:
                clear_ms += overlap
                if votes.get(w):
                    yes_ms += overlap
        if skip_noise and clear_ms < 1500:
            output[row["id"]] = False
        else:
            fraction = 0.70 if matcher.stress else 0.75
            output[row["id"]] = group_match or yes_ms >= fraction * (clear_ms if skip_noise else duration)
    return output
