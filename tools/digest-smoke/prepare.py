"""从最近恢复点的日卷读取历史整理批次。只保留回放所需的原话字段。"""
from collections import Counter, defaultdict
from hashlib import sha256
import json
import os
from pathlib import Path
from zipfile import ZipFile

HERE = Path(__file__).resolve().parent
PRIVATE = HERE / "private"
BACKUP = Path.home() / "Developer/taosheng-testdata/real-0.7-2026-11-30/backup"


def export():
    os.umask(0o077)
    PRIVATE.mkdir(exist_ok=True)
    if (PRIVATE / "samples.json").exists():
        raise SystemExit("样本已冻结")
    manifest = max((json.loads(f.read_bytes()) for f in (BACKUP / "history").glob("*.json")),
                   key=lambda m: m["at"])
    if manifest["encrypted"]:
        raise ValueError("需要未加密日卷")
    groups = defaultdict(list)
    todo = Counter()
    thing = set()
    source = {}
    scenes = {}
    for ref in manifest["refs"]:
        if not ref["logical"].startswith("days/"):
            continue
        path = (BACKUP / ref["path"]).resolve()
        if not path.is_relative_to(BACKUP) or sha256(path.read_bytes()).hexdigest() != ref["sha256"]:
            raise ValueError("备份对象校验失败")
        with ZipFile(path) as archive:
            for raw in archive.open("rows.jsonl"):
                row = json.loads(raw)
                table, v = row["table"], row["values"]
                if table == "transcript_lines" and v["digestedAt"] and v["text"].strip():
                    groups[v["digestedAt"]].append({k: v[k] for k in
                        ("id", "segmentId", "startAt", "endAt", "text", "speakerName", "speakerTag")})
                    groups[v["digestedAt"]][-1]["event"] = v["eventId"]
                elif table == "memory_events":
                    scenes[v["id"]] = v["scene"]
                elif table == "memory_items" and v["category"] == "待办":
                    todo[v["lineId"]] += 1
                elif table == "thing_records" and v["sourceLineId"]:
                    thing.add(v["sourceLineId"])
                elif table == "segments":
                    source[v["id"]] = v["sourceId"]
    batches = []
    for at, lines in sorted(groups.items()):
        for line in lines:
            line.update(scene=scenes.get(line.pop("event")), todo=todo[line["id"]], thing=line["id"] in thing,
                        source=source.get(line["segmentId"], "mic"))
        batches.append(dict(at=at, lines=sorted(lines, key=lambda l: (l["startAt"], l["id"]))))
    (PRIVATE / "candidates.json").write_text(json.dumps(batches, ensure_ascii=False))
    print("历史批次", len(batches), "带寻物记录", sum(any(l["thing"] for l in b["lines"]) for b in batches))


if __name__ == "__main__":
    export()
