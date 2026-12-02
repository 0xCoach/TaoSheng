"""合并逐题复核，使用独立临时库验证冒烟草稿。"""
import argparse
from collections import Counter
import json
import os
from pathlib import Path
import tempfile

from run import PRIVATE, admin, read, save


def reviewed(directory, strategy):
    if directory.parent != PRIVATE or directory.is_symlink():
        raise ValueError("请选择 private 下的实网运行目录")
    config = read(directory / "run.json")
    if config["strategy"] != strategy or config.get("fixture"):
        raise ValueError("复核目录的实网策略不符")
    read(directory / "stats.json")
    groups = read(directory / "questions.json")
    checks = read(directory / "checks.json")
    review = read(directory / "review.json")
    notes = {r["id"]: r for r in review}
    if len(checks) != len(review) or {x["id"] for x in checks} != notes.keys():
        raise ValueError("逐题复核未完成")
    result = {}
    for case in checks:
        item = notes[case["id"]]
        if type(item["passed"]) is not bool or not item["note"].strip():
            raise ValueError("复核意见缺失")
        if item["passed"] and any(issue != "期望回答要点" for issue in case["issues"]):
            raise ValueError(f"{item['id']} 的计划、引用或回报检查未通过")
        result[item["id"]] = dict(item, issues=case["issues"])
    return groups, result


def section(title, directory, cases, review):
    rows = [review[case["id"]] for case in cases]
    failures = [r for r in rows if not r["passed"]]
    passed = len(rows) - len(failures)
    types = Counter(r.get("category", "语义复核") for r in failures)
    summary = f"{title} {passed}/{len(rows)}（{passed / len(rows):.1%}）"
    lines = [f"## {summary}", "", f"证据目录 {directory.name}。", "",
             "失败题：" + ("、".join(r["id"] for r in failures) or "无"), ""]
    if types:
        lines += ["失败类型：" + "、".join(f"{kind} {number}" for kind, number in types.items()), ""]
    for row in rows:
        lines.append(f"- {row['id']}　程序：{'、'.join(row['issues']) or '通过'}。复核：{row['note']}")
    return summary, lines


def finalize(directory, service, prefetch=None, digest=None, baseline=None):
    groups, notes = reviewed(directory, "plan")
    if groups["ask"] != read(PRIVATE / "questions.json")["ask"]:
        raise ValueError("发布候选需要整套问问题")
    ask, ask_lines = section("plan", directory, groups["ask"], notes)
    sections = [ask_lines]
    if prefetch:
        comparison, review = reviewed(prefetch, "prefetch")
        if comparison["ask"] != groups["ask"]:
            raise ValueError("plan 与 prefetch 应使用同一份题目和期望")
        _, lines = section("prefetch", prefetch, comparison["ask"], review)
        sections.append(lines)
    if baseline:
        previous, review = reviewed(baseline, "plan")
        if previous["ask"] != groups["ask"]:
            raise ValueError("首轮结果应使用同一份题目和期望")
        _, lines = section("首轮 plan", baseline, previous["ask"], review)
        sections.append(lines)

    digest = digest or directory
    digest_groups, digest_review = reviewed(digest, "plan")
    if digest_groups["digest"] != read(PRIVATE / "questions.json")["digest"] or not digest_groups["digest"]:
        raise ValueError("缺少完整的整理实网复核结果")
    digest_summary, digest_lines = section("整理", digest, digest_groups["digest"], digest_review)
    sections.append(digest_lines)
    passed = all(notes[c["id"]]["passed"] for c in groups["ask"]) and all(
        digest_review[c["id"]]["passed"] for c in digest_groups["digest"])
    models = sorted(set(read(directory / "stats.json")["models"]) | set(read(digest / "stats.json")["models"]))
    report = ["# 问问与整理真实联调", "", f"实测模型 {'、'.join(models)}。各轮的计划、查询条数、回答和引用见 observations.jsonl。"
              "回报按模块、版本、组别、标签与服务端核对，明细见 stats.json。"]
    for lines in sections:
        report += ["", *lines]

    draft = read(directory / "ask.json")
    draft["smoke"] = dict(models=models, passed=passed, note=f"{ask}，{digest_summary}")
    proposal = directory / "ask-draft.json"
    save(proposal, draft)
    with tempfile.TemporaryDirectory(dir=directory) as tmp:
        env = dict(PATH=os.environ["PATH"], HOME=os.environ["HOME"], TMPDIR=tmp, NODE_ENV="development",
                   SERVICE_DB_PATH=str(Path(tmp) / "validation.sqlite"))
        admin(service, env, "strategy", "draft", "ask", str(proposal))
        rows = json.loads(admin(service, env, "strategy", "show", "ask"))["versions"]
        actual = next(row for row in rows if row["version"] == draft["version"])
        if actual["status"] != "draft" or actual["smoke"] != draft["smoke"]:
            raise ValueError("草稿未在临时库通过校验")
    report_text = "\n".join(report) + "\n"
    (directory / "results.md").write_text(report_text)
    (PRIVATE / "results.md").write_text(report_text)
    save(PRIVATE / "ask-draft.json", draft)

if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser()
    parser.add_argument("run", type=lambda name: PRIVATE / name)
    parser.add_argument("--prefetch-run", type=lambda name: PRIVATE / name)
    parser.add_argument("--digest-run", type=lambda name: PRIVATE / name)
    parser.add_argument("--baseline-plan", type=lambda name: PRIVATE / name)
    parser.add_argument("--service", type=Path, default=Path.home() / "Developer/taosheng-service")
    args = parser.parse_args()
    finalize(args.run, args.service.resolve(), args.prefetch_run, args.digest_run, args.baseline_plan)
