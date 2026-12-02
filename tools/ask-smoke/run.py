"""使用回环地址、独立临时数据库与一次性签名密钥运行 Kotlin 冒烟。"""
import argparse
import hashlib
from collections import Counter
import json
import os
from pathlib import Path
import re
import sqlite3
import shutil
import subprocess
import tempfile
from urllib.request import Request, urlopen
from urllib.parse import urlsplit
import uuid

from snapshot import HERE, PRIVATE

REPO = HERE.parents[1]


def save(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n")


def read(path):
    return json.loads(path.read_bytes())


def admin(src, env, *args):
    result = subprocess.run(["node", src / "src/admin.ts", *args], cwd=env["TMPDIR"], env=env,
                            input="yes\n", capture_output=True, text=True)
    if result.returncode:
        raise RuntimeError(f"本地管理命令失败 {args[:2]} {result.stderr.strip()}")
    return result.stdout.strip()


def match(case, row):
    exp = case["expect"]
    issues = []
    if row["report"]["outcome"] != exp["outcome"]:
        issues.append("回报标签")
    if row.get("error"):
        issues.append("引擎报错")
    if "question" not in case:
        return issues
    if exp.get("noQueries") and row["queries"]:
        issues.append("发生查询")
    if "followUp" in exp and row["plans"]:
        plan = row["plans"][0]
        if isinstance(plan, str):
            fence = re.fullmatch(r"```(?:json)?[ \t]*\r?\n([\s\S]+)\r?\n```", plan.strip(), re.IGNORECASE)
            try:
                plan = json.loads(fence[1]) if fence else None
            except ValueError:
                plan = None
        if not isinstance(plan, dict) or plan.get("followUp") != exp["followUp"]:
            issues.append("追问判断")
    if exp["outcome"] == "ok":
        hits = [s for s in row["sources"] if s["quote"] and s["date"] == exp["date"]
                and s["kind"] == exp.get("kind", s["kind"])]
        if not hits:
            issues.append("期望日期或出处类型")
        if exp.get("any") and not any(word in row["answer"] for word in exp["any"]):
            issues.append("期望回答要点")
        if exp.get("ids") and not any(s["id"] in exp["ids"] for s in hits):
            issues.append("期望记录")
    elif row["sources"]:
        issues.append("意外引用")
    return issues


def verify(directory, suite, db, cli):
    rows = [json.loads(line) for line in (directory / "observations.jsonl").read_text().splitlines()]
    cases = suite["ask"] + suite["digest"]
    if [c["id"] for c in cases] != [r["id"] for r in rows]:
        raise ValueError("题目与完成记录不匹配")
    labels = Counter(tuple(row["report"][key] for key in ("module", "version", "group", "outcome")) for row in rows)
    with sqlite3.connect(f"file:{db}?mode=ro", uri=True) as conn:
        actual = {tuple(row[:4]): row[4] for row in conn.execute(
            "SELECT module,version,arm,outcome,SUM(count) FROM strategy_outcomes GROUP BY 1,2,3,4")}
        models = [r[0] for r in conn.execute("SELECT DISTINCT model FROM entries WHERE completionTokens>0")]
    if actual != labels or not models:
        raise ValueError("结果分类或模型记录核对失败")
    stats = {}
    for module in ("ask", "digest"):
        stats[module] = json.loads(cli("strategy", "stats", module))
        # T10 默认只看本轮对照；100% 放量须查累计。旧 CLI 已直接返回累计。
        if not stats[module]:
            stats[module] = json.loads(cli("strategy", "stats", module, "--all"))
        expected = Counter()
        for (feature, version, group, tag), count in labels.items():
            if feature == module:
                expected[version, group, "samples"] += count
                expected[version, group, "failures"] += count if tag != "ok" else 0
        observed = {(row["version"], row["group"], k): row[k] for row in stats[module] for k in ("samples", "failures")}
        if observed != dict(expected):
            raise ValueError("strategy stats 与客户端不符")
    save(directory / "stats.json", dict(cli=stats, labels=[[*label, count] for label, count in labels.items()], models=models))
    results = []
    for case, row in zip(cases, rows):
        results.append(dict(id=case["id"], expect=case["expect"], issues=match(case, row)))
    save(directory / "checks.json", results)
    failed = [r["id"] for r in results if r["issues"]]
    report = ["# 问问联调", "", f"运行 {directory.name}", "", f"程序初判 {len(cases)-len(failed)}/{len(cases)}（含整理）。",
              "失败题：" + ("、".join(failed) or "无"), "", "逐题见 observations.jsonl。回答事实、出处和拒答措辞还需人工复核。", ""]
    for item in results:
        report.append(f"- {item['id']}　" + ("、".join(item["issues"]) or "初判通过"))
    (directory / "results.md").write_text("\n".join(report) + "\n")
    return directory


def run(strategy, service, skip_digest=False, holdout=False):
    if holdout:
        frozen = (PRIVATE / "holdout.json").read_bytes()
        expected = (PRIVATE / "holdout.sha256").read_text().split()[0]
        if hashlib.sha256(frozen).hexdigest() != expected:
            raise ValueError("留出题指纹不符")
        suite = json.loads(frozen)
    else:
        suite = read(PRIVATE / "questions.json")
    directory = Path(tempfile.mkdtemp(prefix=f"{strategy}-", dir=PRIVATE))
    run_id = directory.name
    for name in ("snapshot.db", "snapshot.json"):
        shutil.copyfile(PRIVATE / name, directory / name)
    if skip_digest or holdout:
        suite["digest"] = []
    save(directory / "questions.json", suite)
    with tempfile.TemporaryDirectory(prefix="service-", dir=directory) as work:
        key = subprocess.check_output(["openssl", "genpkey", "-algorithm", "Ed25519"]).decode()
        env = dict(PATH=os.environ["PATH"], HOME=os.environ["HOME"], NODE_ENV="development",
                   PORT="0", TMPDIR=work, SERVICE_DB_PATH=str(Path(work) / "service.sqlite"), TS_STRATEGY_SIGNING_KEY=key)
        def cli(*args):
            return admin(service, env, *args)
        device = "smoke-" + uuid.uuid4().hex
        config = dict(device=device, publicKey=cli("strategy", "pubkey"), strategy=strategy)
        service_config = json.loads(cli("config", "show"))
        modules = ("ask", "digest") if suite["digest"] else ("ask",)
        if service_config.get("experience") or any(service_config["routes"][name] != ["qwen-flash"] for name in modules):
            raise ValueError("联调配置须使用已指定的 qwen-flash 路由")
        code = int(re.search(r'versionCode\s*=\s*(\d+)', (REPO / "app/build.gradle.kts").read_text())[1])
        for module in modules:
            draft = dict(schema=1, version=f"{module}-{run_id}", minApp=code, locale="zh-CN", prompts={}, params={},
                         switches={"strategy": strategy} if module == "ask" else {"includeContext": False})
            if module == "ask" and strategy == "plan" and (PRIVATE / "candidate.json").exists():
                candidate = read(PRIVATE / "candidate.json")
                for field in ("params", "prompts"):
                    draft[field] = candidate[field]
            if module == "digest":
                draft["params"] = {"maxBatchLines": 12}
            path = directory / f"{module}.json"
            save(path, draft)
            cli("strategy", "draft", module, str(path))
            cli("strategy", "publish", module, draft["version"], "--percent", "100")
            config[module + "Version"] = draft["version"]
        base = read(Path.home() / ".bailian/config.json")["base_url"]
        url = urlsplit(base)
        if not re.fullmatch(r'https://[a-z0-9-]+\.cn-beijing\.maas\.aliyuncs\.com/?', base):
            raise ValueError("需要北京百炼工作空间 HTTPS 地址")
        secret = subprocess.check_output(["security", "find-generic-password", "-s", "taosheng-dev-bailian",
                                          "-a", "dev", "-w"], stderr=subprocess.DEVNULL).decode().strip()
        child = dict(env, UPSTREAM_API_KEY=secret, DASHSCOPE_WORKSPACE_ID=url.hostname.split(".")[0],
                     UPSTREAM_TIMEOUT_MS="120000")
        server = subprocess.Popen(["node", service / "src/server.ts"], cwd=work, env=child, stdout=subprocess.PIPE,
                                  stderr=subprocess.DEVNULL, text=True)
        try:
            banner = server.stdout.readline()
            config["port"] = int(re.search(r'http://127\.0\.0\.1:(\d+)', banner)[1])
            req = Request(f"http://127.0.0.1:{config['port']}/v1/devices/register", data=b"{}",
                          headers={"Content-Type": "application/json", "X-TS-Device": device})
            with urlopen(req, timeout=5) as reply:
                assert reply.status in (200, 201)
            with sqlite3.connect(f"file:{env['SERVICE_DB_PATH']}?mode=ro", uri=True) as conn:
                wallet, = conn.execute("SELECT wallet FROM devices WHERE id=?", (device,)).fetchone()
            cli("wallet", "adjust", wallet, "10000", "本地联调")
            save(directory / "run.json", config)
            if holdout:
                # 在第一道题之前留存占位；中断也不能悄悄重跑同一份留出题。
                marker = PRIVATE / f"holdout-{expected}-{strategy}.run"
                with marker.open("x") as locked:
                    locked.write(run_id + "\n")
            print(f"开始 {run_id}", flush=True)
            gradle = dict(os.environ, TS_ASK_SMOKE_RUN=run_id)
            with (directory / "gradle.log").open("w") as log:
                subprocess.run([REPO / "gradlew", "-Dorg.gradle.daemon.registry.base=/tmp/tsv-gradle",
                                "-PskipSigningSecrets=true", ":app:testDebugUnitTest", "--tests",
                                "app.resound.smoke.AskSmoke247Test"], cwd=REPO, env=gradle, stdout=log,
                               stderr=subprocess.STDOUT, check=True)
            verify(directory, suite, env["SERVICE_DB_PATH"], cli)
            print(f"统计已核对 {run_id}", flush=True)
        finally:
            server.terminate()
            server.wait(timeout=15)


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser()
    parser.add_argument("--strategy", choices=("prefetch", "plan"), default="plan")
    parser.add_argument("--skip-digest", action="store_true", help="仅比对问问策略")
    parser.add_argument("--holdout", action="store_true", help="校验冻结指纹，每种策略仅运行一次留出问问题")
    parser.add_argument("--service", type=Path, default=Path.home() / "Developer/taosheng-service")
    args = parser.parse_args()
    run(args.strategy, args.service.resolve(), args.skip_digest, args.holdout)
