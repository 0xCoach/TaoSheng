"""卡 261。输入都是本机私有文件，标准输出只含汇总。"""
import argparse
import json
import os
from collections import Counter, defaultdict
from pathlib import Path

from features import WindowSource, aligned_offsets, windows
from replay import MODES, Matcher, banks_for, predict
from snapshot import (PRIVATE, SCENES, apply_reviews, collect_labels, eligible, group_key,
                      inventory, pack_entries, read_snapshot, stage_recordings)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("backup", type=Path)
    parser.add_argument("--export-day", help="有合并录音时传入该导出所对应的日卷日期")
    parser.add_argument("--merged", help="本卡私有目录内同名 .m4a 和 .srt 的文件名前缀")
    parser.add_argument("--recording-pack", type=Path, help="可选的原始 OGG 录音包")
    parser.add_argument("--reviewed", type=Path, help="本卡私有目录内已复核的 CSV")
    args = parser.parse_args()
    if bool(args.export_day) != bool(args.merged) or (args.merged and Path(args.merged).name != args.merged):
        parser.error("合并录音需要日期和不含目录的文件名前缀")
    os.umask(0o077)
    PRIVATE.mkdir(mode=0o700, exist_ok=True)
    segs, groups, samples, exclusions = read_snapshot(args.backup, args.export_day)
    labels = collect_labels(groups, samples, exclusions)
    entries = pack_entries(args.recording_pack, segs) if args.recording_pack else {}
    available = set(entries)
    for path in (PRIVATE / "segments").glob("*"):
        sid = int(path.stem) if path.stem.isdecimal() else None
        if sid in segs and path.is_file() and path.suffix == Path(segs[sid]["path"]).suffix:
            available.add(sid)
    counts, selected = inventory(segs, groups, labels, available)
    report = {"inventory": counts}
    reviewed_scenes = {}
    if args.reviewed:
        if args.reviewed.resolve().parent != PRIVATE.resolve():
            parser.error("复核表必须放在卡 261 私有目录")
        reviewed_scenes = apply_reviews(args.reviewed, groups, labels)
    if entries:
        labeled_segments = {sid for sid, rows in groups.items() if any(r["id"] in labels for r in rows)}
        stage_recordings(args.recording_pack, entries, selected | labeled_segments)
    offsets = aligned_offsets(PRIVATE / (args.merged + ".srt"), groups) if args.merged else {}
    source = WindowSource(PRIVATE / (args.merged + ".m4a") if args.merged else None, offsets)
    report["sample_sources"] = dict(Counter(s["source"] for s in samples))
    report["manual_rows"] = sum(bool(row["speakerManual"]) for rows in groups.values() for row in rows)
    direct = {s["sourceLineId"] for s in samples if s["source"] in ("line", "line-review")}
    report["direct_labels"] = len(direct & labels.keys())
    results = {m: {s: Counter() for s in SCENES} for m in MODES}
    cosines = Counter()
    elapsed = used_segments = usable_windows = total_windows = 0
    evaluated_direct = 0
    for sid, rows in groups.items():
        seg = segs[sid]
        if not eligible(seg) or not any(r["id"] in labels for r in rows):
            continue
        grouped = defaultdict(list)
        for line in rows:
            grouped[group_key(line)].append(line)
        layout = {k: windows(seg, ls) for k, ls in grouped.items()}
        unique = set(w for bounds in layout.values() for w in bounds)
        observations = source.read(seg, rows, unique)
        if observations is None:
            continue
        total_windows += len(unique)
        usable_windows += sum(v is not None for v in observations.values())
        bank, cohort = banks_for(seg, segs, samples)
        used_segments += 1
        evaluated_direct += sum(r["id"] in direct and r["id"] in labels for r in rows)
        elapsed += seg["endAt"] - seg["startAt"]
        for mode in MODES:
            matcher = Matcher(bank, cohort, mode[2])
            for key, ls in grouped.items():
                predictions = predict(ls, layout[key], observations, matcher, mode)
                for line in ls:
                    lid = line["id"]
                    if lid in labels:
                        # 真值揭盲仅发生在计数阶段，排除记录也不传入 Matcher。
                        bucket = results[mode][reviewed_scenes.get(lid, seg["scene"])]
                        bucket["positive" if labels[lid] else "negative"] += 1
                        if predictions[lid]:
                            bucket["tp" if labels[lid] else "fp"] += 1
            cosines[mode] += matcher.cosines
    report.update(segments=used_segments, duration_ms=elapsed, windows=total_windows,
                  valid_windows=usable_windows, window_source=dict(source.origin), evaluated_direct=evaluated_direct)
    report["modes"] = {}
    for mode, scenes in results.items():
        name = "+".join(n for n, on in zip(("整组", "弃噪", "归一"), mode) if on) or "现状"
        rates = {}
        for scene, counter in scenes.items():
            pos, neg = counter["positive"], counter["negative"]
            rates[scene] = dict(positive=pos, negative=neg, tp=counter["tp"], fp=counter["fp"],
                                recall=counter["tp"] / pos if pos else None,
                                false_positive_rate=counter["fp"] / neg if neg else None)
        report["modes"][name] = {"counts": rates, "cosines": cosines[mode],
                                "extra_per_hour": (round((cosines[mode] - cosines[MODES[0]]) * 3600000 / elapsed)
                                                   if elapsed else None)}
    result = json.dumps(report, ensure_ascii=False, indent=2)
    (PRIVATE / "汇总.json").write_text(result + "\n", encoding="utf-8")
    print(result)


if __name__ == "__main__":
    main()
