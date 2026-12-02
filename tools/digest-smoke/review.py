"""生成单文件离线复核页。原话和三组结果只嵌入 private 下的页面。"""
from datetime import datetime
from hashlib import sha256
from html import escape
import json
from zoneinfo import ZoneInfo

from compare import PRIVATE, read, samples

# 覆盖全部五批寻物、两批会议，以及各类短批、待办多和少的样本。
REVIEW = "T01 T02 T03 T04 T05 D09 D10 D11 D12 D17 D19 D21 D22 D23 D24 D26 D29 D31 D32 D35".split()
ZONE = ZoneInfo("Asia/Shanghai")


def clock(ms):
    return datetime.fromtimestamp(ms / 1000, ZONE).strftime("%m-%d %H:%M:%S")


def build():
    suite = {b["id"]:b for b in samples()}
    fingerprint = (PRIVATE / "samples.sha256").read_text().strip()
    sheet = []
    for bid in REVIEW:
        b = suite[bid]
        lines = b["lines"]
        line_numbers = {x["id"]: i for i,x in enumerate(lines,1)}
        source = "\n".join(f'{i}　{clock(x["startAt"])}　{x["speakerName"] or x["speakerTag"] or "某人"}　{x["text"]}'
                           for i,x in enumerate(lines,1))
        arms = sorted("ABC", key=lambda g: sha256((fingerprint+bid+g).encode()).digest())
        outputs = []
        for index,g in enumerate(arms,1):
            path = PRIVATE / g / (bid+".json")
            if not path.exists():
                outputs.append(dict(arm=index, group=g, text="尚未返回", ready=False))
                continue
            r = read(path)
            rows = []
            for e in sorted(r["events"], key=lambda x:x["start"]):
                rows += [f'{clock(e["start"])} — {clock(e["end"])}　{e["title"]}　{"、".join(e["people"])}',
                         e["summary"], "　".join(e["points"]), ""]
            for item in r["items"]:
                rows.append(f'{item["category"]}　{item["text"]}　{item.get("who","")}　{item.get("due","")}　原话 {line_numbers.get(item.get("line"),"—")}')
            for t in r["things"]:
                rows.append(f'寻物　{t["name"]}　{t["action"]}　{t.get("place","")}　{t.get("who","")}　原话 {line_numbers.get(t.get("line"),"—")}')
            text = "\n".join(rows) if rows else ("本批无条目" if r["parsed"] else "本批缺少可复核结果")
            outputs.append(dict(arm=index,group=g,text=text,ready=r["parsed"]))
        sheet.append(dict(id=bid, kind=b["stratum"],source=source,outputs=outputs))
    template = (PRIVATE.parent / "review.html").read_text()
    data = json.dumps(sheet, ensure_ascii=False).replace("<","\\u003c")
    (PRIVATE / "review-251.html").write_text(template.replace("__FINGERPRINT__", escape(fingerprint)).replace("__SHEET__",data))


if __name__ == "__main__":
    build()
