"""只对可比较的同批结果计算一致度。私有报告以实际 Room 入库字段为准。"""
from collections import Counter
from difflib import SequenceMatcher
from hashlib import sha256
import json
from pathlib import Path
import unicodedata

PRIVATE = Path(__file__).resolve().parent / "private"


def read(path):
    return json.loads(path.read_bytes())


def samples():
    path = PRIVATE / "samples.json"
    assert sha256(path.read_bytes()).hexdigest() == (PRIVATE / "samples.sha256").read_text().strip()
    return read(path)


def overlap(a, b):
    start = max(a["start"], b["start"])
    end = min(a["end"], b["end"])
    union = max(a["end"], b["end"]) - min(a["start"], b["start"])
    return max(0, end - start) / union if union else float(a["start"] == b["start"])


def similarity(a, b):
    def norm(s):
        return "".join(c.lower() for c in unicodedata.normalize("NFKC", s) if c.isalnum())
    return SequenceMatcher(None, norm(a), norm(b), autojunk=False).ratio()


def aligned(left, right):
    # 两端事件均已按时间排序。动态规划选择总 IoU 最大的有序一对一配对。
    n, m = len(left), len(right)
    scores = [[0.0] * (m + 1) for _ in range(n + 1)]
    for i in range(1, n + 1):
        for j in range(1, m + 1):
            scores[i][j] = max(scores[i-1][j], scores[i][j-1],
                               scores[i-1][j-1] + overlap(left[i-1], right[j-1]))
    pairs = []
    i, j = n, m
    while i and j:
        if scores[i][j] == scores[i-1][j]:
            i -= 1
        elif scores[i][j] == scores[i][j-1]:
            j -= 1
        else:
            pairs.append((left[i-1], right[j-1]))
            i, j = i-1, j-1
    return pairs


def matched_todos(left, right):
    # 文本相似度达阈值的边做最大一对一匹配，避免多条泛化待办重复认领基线。
    edges = [[j for j, b in enumerate(right) if similarity(a, b) >= .6] for a in left]
    owners = {}
    def assign(i, seen):
        for j in edges[i]:
            if j in seen:
                continue
            seen.add(j)
            if j not in owners or assign(owners[j], seen):
                owners[j] = i
                return True
        return False
    return sum(assign(i, set()) for i in range(len(left)))


def todos(r):
    return [i["text"] for i in r["items"] if i["category"] == "待办"]


def compare(left, right):
    totals = Counter()
    for a, b in zip(left, right, strict=True):
        assert a["id"] == b["id"]
        if not a["parsed"] or not b["parsed"]:
            continue
        totals["batches"] += 1
        x, y = (sorted(r["events"], key=lambda e: (e["start"], e["end"])) for r in (a,b))
        totals["eventSides"] += len(x) + len(y)
        for old, new in aligned(x, y):
            totals["pairs"] += 1
            totals["iou"] += overlap(old, new)
            totals["title"] += similarity(old["title"], new["title"])
            p, q = set(old["people"]), set(new["people"])
            if p or q:
                totals["namedPairs"] += 1
                totals["people"] += len(p & q) / len(p | q)
        x, y = todos(a), todos(b)
        totals["todoSides"] += len(x) + len(y)
        totals["todoMatches"] += matched_todos(x, y)
    def ratio(n, d):
        return n / d if d else None
    return dict(totals=totals, iou=ratio(2*totals["iou"], totals["eventSides"]),
                title=ratio(totals["title"],totals["pairs"]), people=ratio(totals["people"],totals["namedPairs"]),
                todoF1=ratio(2*totals["todoMatches"],totals["todoSides"]))


def needs_repair(raw):
    try:
        return not isinstance(json.loads(raw), dict)
    except ValueError:
        return True


def summarize():
    suite = samples()
    groups = {g: [read(PRIVATE / g / (b["id"]+".json")) for b in suite] for g in "ABC"}
    common = [i for i in range(len(suite)) if all(rows[i]["parsed"] for rows in groups.values())]
    summary = {}
    for g, rows in groups.items():
        calls = [c for r in rows for c in r["calls"]]
        assert all(r["id"] == b["id"] for r,b in zip(rows,suite,strict=True))
        assert len({c["id"] for c in calls}) == len(calls)
        summary[g] = dict(batches=len(rows), saved=sum(r["parsed"] for r in rows),
            rawMissing=sum("raw" not in c for c in calls), requests=len(calls),
            repairsNeeded=sum(needs_repair(c["raw"]) for c in calls if "raw" in c),
            splitExtraCalls=sum(max(0,len(r["calls"])-1) for r in rows),
            events=sum(len(r["events"]) for r in rows), items=sum(len(r["items"]) for r in rows),
            todos=sum(len(todos(r)) for r in rows), things=sum(len(r["things"]) for r in rows),
            common=dict(n=len(common),events=sum(len(rows[i]["events"]) for i in common),
                items=sum(len(rows[i]["items"]) for i in common), todos=sum(len(todos(rows[i])) for i in common),
                things=sum(len(rows[i]["things"]) for i in common)))
        if g != "A":
            summary[g]["agreement"] = compare(groups["A"], rows)
    (PRIVATE / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2))
    return summary


if __name__ == "__main__":
    summarize()
