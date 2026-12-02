"""在逐题人工复核后生成草稿，使用独立临时库验证草稿。"""
import argparse
import os
from pathlib import Path
import tempfile

from run import PRIVATE, admin, read, save


def finalize(directory, service):
    if directory.parent != PRIVATE or directory.is_symlink():
        raise ValueError("请选择 private 下的本次实网运行目录")
    config = read(directory / "run.json")
    if config["strategy"] != "plan" or config.get("fixture"):
        raise ValueError("首版草稿需要真实 plan 冒烟结果")
    stats = read(directory / "stats.json")
    checks = read(directory / "checks.json")
    review = read(directory / "review.json")
    reviewed = {r["id"]: r for r in review}
    if len(checks) != len(review) or {x["id"] for x in checks} != reviewed.keys():
        raise ValueError("逐题复核未完成")
    groups = read(directory / "questions.json")
    lines = ["# 问问与整理真实联调", "", f"实测模型 {'、'.join(stats['models'])}，证据目录 {directory.name}。", ""]
    failed = []
    for case in checks:
        item = reviewed[case["id"]]
        if type(item["passed"]) is not bool or not item["note"].strip():
            raise ValueError("复核意见缺失")
        if item["passed"] and any(issue != "期望回答要点" for issue in case["issues"]):
            raise ValueError(f"{item['id']} 的版本、查询、引用或回报检查未通过")
        if not item["passed"]:
            failed.append(item["id"])
        lines.append(f"- {item['id']}　程序：{'、'.join(case['issues']) or '通过'}。复核：{item['note']}")
    summary = []
    for name in ("ask", "digest"):
        n = len(groups[name])
        ok = sum(x["id"] not in failed for x in groups[name])
        summary.append(f"{name} {ok}/{n}（{ok/n:.1%}）")
    lines[3:3] = ["；".join(summary), "失败题：" + ("、".join(failed) or "无"), "",
                  "统计与逐标签计数见 stats.json。计划、检索条数、回答与引用原话见 observations.jsonl。", ""]
    report = "\n".join(lines) + "\n"
    draft = read(directory / "ask.json")
    draft["smoke"] = dict(models=stats["models"], passed=not failed, note="；".join(summary))
    proposal = directory / "ask-draft.json"
    save(proposal, draft)
    with tempfile.TemporaryDirectory(dir=directory) as tmp:
        env = dict(PATH=os.environ["PATH"], HOME=os.environ["HOME"], TMPDIR=tmp, NODE_ENV="development",
                   SERVICE_DB_PATH=str(Path(tmp) / "validation.sqlite"))
        admin(service, env, "strategy", "draft", "ask", str(proposal))
    (directory / "results.md").write_text(report)
    (PRIVATE / "results.md").write_text(report)
    save(PRIVATE / "ask-draft.json", draft)


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser()
    parser.add_argument("run")
    parser.add_argument("--service", type=Path, default=Path.home() / "Developer/taosheng-service")
    args = parser.parse_args()
    finalize(PRIVATE / args.run, args.service.resolve())
