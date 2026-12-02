"""用备份已有的人工操作标记提供复核线索，避免将历史模型输出当成标准答案。"""
from collections import Counter
from hashlib import sha256
import json
from zipfile import ZipFile

from compare import PRIVATE, samples, similarity, read
from prepare import BACKUP


def check_history():
    suite = samples()
    source = {x["id"]: b["id"] for b in suite for x in b["lines"]}
    history = []
    latest = max((read(f) for f in (BACKUP / "history").glob("*.json")), key=lambda m: m["at"])
    for ref in latest["refs"]:
        if not ref["logical"].startswith("days/"):
            continue
        path = (BACKUP / ref["path"]).resolve()
        if not path.is_relative_to(BACKUP) or sha256(path.read_bytes()).hexdigest() != ref["sha256"]:
            raise ValueError("日卷校验失败")
        with ZipFile(path) as archive:
            for line in archive.open("rows.jsonl"):
                row = json.loads(line)
                v = row["values"]
                if row["table"] == "thing_records" and v["sourceLineId"] in source:
                    history.append(dict(id=source[v["sourceLineId"]],kind="寻物",line=v["sourceLineId"],
                        text=v["name"],action=v["action"],status=v["status"]))
                if row["table"] == "memory_items" and v["category"] == "待办" and v["lineId"] in source:
                    history.append(dict(id=source[v["lineId"]],kind="待办",line=v["lineId"],text=v["content"],status=v["status"]))
    results = {}
    for g in "ABC":
        counts = Counter()
        for item in history:
            r = read(PRIVATE / g / (item["id"] + ".json"))
            category = (item["kind"], item["status"])
            if not r["parsed"]:
                counts[category+("缺失",)] += 1
                continue
            if item["kind"] == "待办":
                hit = any(i["category"] == "待办" and i.get("line") == item["line"] and
                          similarity(i["text"],item["text"]) >= .6 for i in r["items"])
            else:
                hit = any(t.get("line") == item["line"] and t["action"] == item["action"] and
                          similarity(t["name"],item["text"]) >= .6 for t in r["things"])
            counts[category+("重现" if hit else "未匹配",)] += 1
        results[g] = [{"kind":k,"status":s,"result":r,"count":n} for (k,s,r),n in sorted(counts.items())]
    (PRIVATE / "history-check.json").write_text(json.dumps(dict(history=history,counts=results),ensure_ascii=False,indent=2))


if __name__ == "__main__":
    check_history()
