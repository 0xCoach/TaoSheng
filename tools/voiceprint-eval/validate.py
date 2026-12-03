"""按录音段选参、锁定并验证。真实数据和拆分清单始终留在卡的私有目录。"""
import argparse
import hashlib
import json
import math
import os
from collections import Counter, defaultdict
from dataclasses import dataclass
from pathlib import Path

from features import WindowSource, aligned_offsets, windows
from replay import MODES, Matcher, banks_for, predict
from snapshot import PRIVATE, SCENES, collect_labels, eligible, group_key, pack_entries, read_snapshot, stage_recordings

WORK = PRIVATE / "phone-1204"
PLAN = WORK / "validation-plan.json"


@dataclass
class Recording:
    sid: int
    new: bool
    scene: str
    duration: int
    groups: list
    features: dict
    labels: dict
    bank: dict
    cohort: list
    production: dict


def load():
    segments, groups, samples, exclusions = read_snapshot(WORK / "backup", "2026-10-29")
    labels = collect_labels(groups, samples, exclusions)
    entries = pack_entries(WORK / "pack-1203.zip", segments)
    previous = PRIVATE / "merged-1029.srt"
    offsets = aligned_offsets(previous, groups) if previous.is_file() else {}
    source = WindowSource(previous.with_suffix(".m4a"), offsets)
    targets = {sid for sid, rows in groups.items() if any(r["id"] in labels for r in rows)}
    stage_recordings(WORK / "pack-1203.zip", entries, targets)
    # 历史录音包也与最新备份配对。若负责人后来补标了旧句，同样纳入历史对照。
    for pack in (PRIVATE.parent / "real-0.6-2026-11-29/audio").glob("*.zip"):
        stage_recordings(pack, pack_entries(pack, segments), targets)
    recordings = []
    for sid in sorted(targets):
        seg = segments[sid]
        raw = PRIVATE / "segments" / (str(sid) + Path(seg["path"]).suffix)
        if not (raw.is_file() or sid in offsets or (PRIVATE / "features").is_dir()):
            continue
        by_tag = defaultdict(list)
        for row in groups[sid]:
            by_tag[group_key(row)].append(row)
        layout = [(rows, windows(seg, rows)) for rows in by_tag.values()]
        obs = source.read(seg, groups[sid], [w for _, bounds in layout for w in bounds])
        if obs is None:
            if sid in entries:
                raise ValueError("配对的原段缺少可重放数据")
            continue
        truth = {r["id"]: labels[r["id"]] for r in groups[sid] if r["id"] in labels}
        # 关闭说话人区分的段在端上不产生预测，但仍计入分母。
        recordings.append(Recording(sid, sid in entries, seg["scene"], seg["endAt"] - seg["startAt"],
                                    layout if eligible(seg) else [], obs, truth, {}, [], {}))
    # 选参段可以提供注册模板，但绝不匹配本段。验证段及历史对照段的任何样本均不进库。
    development = set(json.loads(PLAN.read_bytes())["development"] if PLAN.exists() else split(recordings))
    excluded = {r.sid for r in recordings if r.sid not in development}
    templates = [s for s in samples if s["segmentId"] not in excluded]
    for rec in recordings:
        rec.bank, _ = banks_for(segments[rec.sid], segments, templates)
        rec.production, _ = banks_for(segments[rec.sid], segments, samples)
        # 只使用端上已经打过分的候选模板，归一化新增余弦为零。
        rec.cohort = [sample for person, bank in rec.bank.items() if person != 0 for sample in bank]
    return recordings, len(entries)


def split(records):
    strata = defaultdict(list)
    for rec in records:
        if rec.new:
            strata[tuple(sorted(set(rec.labels.values())))].append(rec.sid)
    development = []
    for sids in strata.values():
        ordered = sorted(sids, key=lambda sid: hashlib.sha256(f"261/{sid}".encode()).digest())
        development += ordered[:len(ordered) // 2]
    return sorted(development)


def measure(records, mode, floor, z, stress=False, production=False):
    counts = defaultdict(Counter)
    for rec in records:
        bank = rec.production if production else rec.bank
        cohort = [s for p, rows in bank.items() if p != 0 for s in rows] if production else rec.cohort
        active = MODES[0] if mode == (False, True, True) and len(cohort) < 5 else mode
        detector = Matcher(bank, cohort, active[2], floor, z, stress)
        predictions = {}
        for rows, bounds in rec.groups:
            predictions.update(predict(rows, bounds, rec.features, detector, active))
        for scene in (rec.scene, "合计"):
            c = counts[scene]
            c["segments"] += 1
            c["ms"] += rec.duration
            c["cos"] += detector.cosines
            c["negative_segments"] += int(False in rec.labels.values())
            for lid, owner in rec.labels.items():
                c["pos" if owner else "neg"] += 1
                if predictions.get(lid, False):
                    c["tp" if owner else "fp"] += 1
    return counts


def mode_name(mode):
    return "+".join(k for k, v in zip(("整组", "弃噪", "归一"), mode) if v) or "现状"


def app_cost(records):
    """端上继续给他人按整句投票，故即使窗不参与本人投票也要保留这些已算的分数。"""
    old = new = duration = 0
    for rec in records:
        duration += rec.duration
        templates = sum(len(rows) for rows in rec.production.values())
        for rows, bounds in rec.groups:
            if (rows[0]["speakerTag"] or "").startswith("uncertain:"):
                continue
            valid = [w for w in bounds if rec.features[w] is not None]
            old += templates * sum(r["startAt"] < b and r["endAt"] > a for a, b in valid for r in rows)
            new += templates * len(valid)
            if 0 in rec.production and templates - len(rec.production[0]) >= 5 and len(valid) >= 2:
                new += len(valid)
    return dict(old=old, new=new, extra_per_hour=round((new - old) * 3600000 / duration) if duration else None)


def fit(records):
    if PLAN.exists():
        raise ValueError("已有锁定方案，验收请使用 verify")
    development = split(records)
    train = [r for r in records if r.sid in development]
    baseline = measure(train, MODES[0], 0, 2)["合计"]
    options = []
    for mode in MODES[1:]:
        for floor in ([0.20, 0.30, 0.35, 0.40, 0.45] if mode[2] else [0]):
            for z in ([2.0, 2.5, 3.0, 3.5, 4.0] if mode[2] else [2]):
                c = measure(train, mode, floor, z)["合计"]
                relaxed = measure(train, mode, floor, z, True)["合计"]
                if (c["neg"] and c["pos"] and c["tp"] - baseline["tp"] >= math.ceil(0.1 * c["pos"])
                        and not c["fp"] and not relaxed["fp"]):
                    options.append(((c["tp"], -c["cos"], -sum(mode), floor, z), mode, floor, z))
    best = max(options) if options else None
    plan = dict(development=development, known_history=[r.sid for r in records if not r.new],
                selected=list(best[1:]) if best else None)
    with PLAN.open("x") as out:
        json.dump(plan, out)
    print("开发集", dict(baseline), "锁定", plan["selected"])


def verify(records, paired):
    plan = json.loads(PLAN.read_bytes())
    development, old = set(plan["development"]), set(plan["known_history"])
    parts = {"开发": [r for r in records if r.sid in development],
             "留出": [r for r in records if r.new and r.sid not in development and r.sid not in old],
             "历史": [r for r in records if not r.new], "全部": records}
    selected = plan["selected"]
    floor, z = selected[1:] if selected else (0, 2)
    result = {"paired": paired, "selected": selected, "partitions": {}}
    result["current_bank"] = {
        k: {mode_name(mode): measure(part, mode, floor, z, production=True) for mode in MODES}
        for k, part in parts.items()
    }
    result["app_cost"] = {k: app_cost(part) for k, part in parts.items()}
    result["app_cost"]["新原段"] = app_cost([r for r in records if r.new])
    for k, part in parts.items():
        table = {}
        for mode in MODES:
            row = measure(part, mode, floor, z)
            for scene in SCENES:
                row.setdefault(scene, Counter())
            table[mode_name(mode)] = row
        result["partitions"][k] = table
    passed = False
    if selected:
        mode = tuple(selected[0])
        rows = result["partitions"]["留出"]
        base, chosen = (rows[m]["合计"] for m in ("现状", mode_name(mode)))
        relaxed = measure(records, mode, floor, z, True)["合计"]
        total = result["partitions"]["全部"][mode_name(mode)]["合计"]
        live = measure(records, mode, floor, z, True, production=True)["合计"]
        passed = bool(chosen["pos"] and chosen["neg"] and not total["fp"] and not relaxed["fp"] and not live["fp"] and
                      chosen["tp"] - base["tp"] >= math.ceil(0.1 * chosen["pos"]))
        result["stress"] = relaxed
        result["production_stress"] = live
    result["passed"] = passed
    (WORK / "validation-results.json").write_text(json.dumps(result, ensure_ascii=False, indent=2))
    print("完成，验收通过" if passed else "完成，未达到接入条件")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("step", choices=("fit", "verify"))
    step = parser.parse_args().step
    os.umask(0o077)
    data, paired = load()
    if step == "fit":
        fit(data)
    else:
        verify(data, paired)
