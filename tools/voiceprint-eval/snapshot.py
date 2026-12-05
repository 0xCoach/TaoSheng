"""读日卷快照，只保留评测字段。逐句输出始终在卡 261 私有目录。"""
import csv
import hashlib
import json
import random
import shutil
import zipfile
from collections import Counter, defaultdict
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo

PRIVATE = Path.home() / "Developer/taosheng-testdata/voiceprint-261"
ZONE = ZoneInfo("Asia/Shanghai")
SCENES = ("安静", "嘈杂", "通话", "蓝牙耳机", "远场", "未知")


def group_key(line):
    tag = line["speakerTag"]
    return f"tag:{tag}" if tag is not None else f"line:{line['id']}"


def scene(segment, env, calls):
    if segment["importRecordId"] in calls:
        return "通话"
    if segment["sourceId"].startswith("Bluetooth:"):
        return "蓝牙耳机"
    if env and not env["reportedWrong"]:
        tags = set(env["tags"].split(","))
        if tags & {"Traffic", "Music", "Appliance", "AlarmClock"}:
            return "嘈杂"
        scores = json.loads(env["scores"])
        gap = scores.get("_gap075", {})
        gap_scores = gap.get("scores")
        if (gap.get("status") == "ready" and isinstance(gap_scores, dict) and not env["tags"]
                and not env["sounds"] and env["verdict"] == "Keep" and scores.get("Speech", 0) >= 0.2
                and max(gap_scores.values(), default=0) < 0.005):
            return "安静"
    return "未知"


def read_snapshot(backup, text_day):
    history = (json.loads(p.read_bytes()) for p in (backup / "history").glob("*.json"))
    point = max(history, key=lambda record: record["at"])
    segments, lines, env = {}, {}, {}
    samples, exclusions, calls = [], set(), set()
    tables = {"segments", "transcript_lines", "env_sounds", "voiceprint_samples",
              "voiceprint_exclusions", "import_records"}
    for ref in point["refs"]:
        name = ref["logical"]
        if not (name.startswith("days/") or name == "resound-state.zip"):
            continue
        path = (backup / ref["path"]).resolve()
        if backup.resolve() not in path.parents or hashlib.sha256(path.read_bytes()).hexdigest() != ref["sha256"]:
            raise ValueError("快照对象校验失败")
        with zipfile.ZipFile(path) as archive, archive.open("rows.jsonl") as rows:
            for raw in rows:
                record = json.loads(raw)
                table = record["table"]
                if table not in tables:
                    continue
                row = record["values"]
                if table == "segments":
                    segments[row["id"]] = {k: row[k] for k in (
                        "id", "path", "sourceId", "startAt", "endAt", "status", "sizeBytes",
                        "separateSpeakers", "importRecordId", "importChannel", "speakerCount")}
                elif table == "transcript_lines":
                    if row["voiceInputJson"] is not None:
                        continue
                    line = {k: row[k] for k in ("id", "segmentId", "startAt", "endAt", "speakerTag",
                                                "speakerManual", "speakerPersonId")}
                    if name == f"days/resound-day-{text_day}.zip":
                        line["text"] = row["text"]
                    lines[row["id"]] = line
                elif table == "env_sounds":
                    env[row["segmentId"]] = {k: row[k] for k in ("scores", "tags", "sounds", "verdict", "reportedWrong")}
                elif table == "import_records" and row["kind"] == "Call":
                    calls.add(row["id"])
                elif table == "voiceprint_samples":
                    samples.append(row)
                elif table == "voiceprint_exclusions":
                    exclusions.add((row["segmentId"], row["groupKey"]))
    groups = defaultdict(list)
    for line in lines.values():
        seg = segments.get(line["segmentId"])
        if seg and seg["sourceId"] != "voice-input":
            groups[seg["id"]].append(line)
    for sid, rows in groups.items():
        segments[sid]["scene"] = scene(segments[sid], env.get(sid), calls)
        rows.sort(key=lambda row: (row["startAt"], row["id"]))
    return segments, groups, samples, exclusions


def collect_labels(groups, samples, exclusions):
    direct = {s["sourceLineId"]: s for s in samples if s["source"] in ("line", "line-review")}
    labels = {}
    for sid, rows in groups.items():
        for line in rows:
            evidence = set()
            person = line["speakerPersonId"]
            if line["speakerManual"] and person is not None:
                evidence.add(person == 0)
            key = group_key(line)
            if (sid, key) in exclusions:
                evidence.add(False)
            sample = direct.get(line["id"])
            if sample and sample["segmentId"] == sid and sample["groupKey"] == key:
                evidence.add(sample["personId"] == 0)
            if len(evidence) == 1:
                labels[line["id"]] = evidence.pop()
    return labels


def eligible(segment):
    return segment["status"] == "Done" and (segment["separateSpeakers"] != 0 or
           (segment["importChannel"] is not None and segment["speakerCount"] != 0))


def pack_entries(pack, segments):
    """录音包没有段 ID。只有分钟、原文件字节数在两边都唯一才配对。"""
    archive_names = defaultdict(list)
    with zipfile.ZipFile(pack) as archive:
        for item in archive.infolist():
            if item.filename.endswith(".ogg"):
                archive_names[Path(item.filename).name[:16], item.file_size].append(item.filename)
    segment_ids = defaultdict(list)
    for sid, seg in segments.items():
        stamp = datetime.fromtimestamp(seg["startAt"] / 1000, ZONE).strftime("%Y-%m-%d %H.%M")
        if seg["path"].endswith(".ogg"):
            segment_ids[stamp, seg["sizeBytes"]].append(sid)
    return {ids[0]: archive_names[key][0] for key, ids in segment_ids.items()
            if len(ids) == 1 and len(archive_names[key]) == 1}


def stage_recordings(pack, entries, selected):
    directory = PRIVATE / "segments"
    directory.mkdir(exist_ok=True)
    with zipfile.ZipFile(pack) as archive:
        for sid in selected & entries.keys():
            path = directory / f"{sid}.ogg"
            with archive.open(entries[sid]) as src:
                if path.exists():
                    if hashlib.sha256(path.read_bytes()).digest() != hashlib.sha256(src.read()).digest():
                        raise ValueError("已有私有录音与录音包不一致")
                else:
                    with path.with_suffix(".part").open("wb") as dst:
                        shutil.copyfileobj(src, dst)
                    path.with_suffix(".part").replace(path)


def apply_reviews(path, groups, labels):
    lines = {r["id"]: r for rows in groups.values() for r in rows}
    scenes = {}
    seen = set()
    with path.open(encoding="utf-8-sig", newline="") as source:
        for r in csv.DictReader(source):
            answer = r["我/别人/听不清"].strip()
            if not answer:
                continue
            lid = int(r["句子ID"])
            line = lines.get(lid)
            if line is None or int(r["段ID"]) != line["segmentId"] or lid in seen:
                raise ValueError("复核表中有过期或重复的句子")
            for field, key in [("开始时间(+08:00)", "startAt"), ("结束时间(+08:00)", "endAt")]:
                if round(datetime.fromisoformat(r[field]).timestamp() * 1000) != line[key]:
                    raise ValueError("复核句子的时间已改变")
            seen.add(lid)
            if answer == "听不清":
                labels.pop(lid, None)
                continue
            scene_name = r["实际场景"].strip() or "未知"
            if answer not in ("我", "别人") or scene_name not in SCENES:
                raise ValueError("复核身份或实际场景无效")
            labels[lid] = answer == "我"
            scenes[lid] = scene_name
    return scenes


def inventory(segments, groups, labels, available):
    counts = defaultdict(Counter)
    candidates = defaultdict(list)
    rng = random.Random(261)
    for sid in sorted(groups):
        rows = groups[sid]
        seg = segments[sid]
        for row in rows:
            if row["id"] in labels:
                counts[seg["scene"]][labels[row["id"]]] += 1
        pending = [r for r in rows if r["id"] not in labels and r["endAt"] - r["startAt"] >= 1500]
        if pending and eligible(seg) and (seg["scene"] != "未知" or seg["sourceId"] == "mic"):
            candidates[seg["scene"]].append(rng.choice(pending))
    path = PRIVATE / "待负责人标注.csv"
    count_table = {name: [counts[name][True], counts[name][False]] for name in SCENES}
    if path.exists():
        with path.open(encoding="utf-8-sig", newline="") as old:
            previous = list(csv.DictReader(old))
            if any(r["实际场景"] or r["我/别人/听不清"] for r in previous):
                return count_table, {int(r["段ID"]) for r in previous}
    selected = set()
    with path.open("w", newline="", encoding="utf-8-sig") as output:
        writer = csv.writer(output)
        writer.writerow(("候选场景", "句子ID", "段ID", "开始时间(+08:00)", "结束时间(+08:00)", "本机有原段", "实际场景", "我/别人/听不清"))
        for name in SCENES:
            pool = candidates[name]
            if name == "未知":
                name = "距离待核（远场候选）"
            accessible = [r for r in pool if r["segmentId"] in available]
            chosen = rng.sample(accessible, min(3, len(accessible)))
            # 另外半数从最近的录音抽取，便于手机上仍能回听。
            remaining = sorted((r for r in pool if r not in chosen), key=lambda r: -r["startAt"])[:30]
            chosen.extend(rng.sample(remaining, min(6 - len(chosen), len(remaining))))
            for row in chosen:
                sid = row["segmentId"]
                selected.add(sid)
                times = [datetime.fromtimestamp(row[k] / 1000, ZONE).isoformat(timespec="milliseconds")
                         for k in ("startAt", "endAt")]
                writer.writerow((name, row["id"], sid, *times, "是" if sid in available else "待核", "", ""))
    return count_table, selected
