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
GROUPS_250 = {
    "A": ("qwen-flash", "prefetch"),
    "E": ("qwen-plus", "prefetch"),
    "F": ("qwen-plus", "tools"),
    "G": ("qwen-plus", "plan"),
}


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
    if (row["report"] or {}).get("outcome", row.get("localOutcome")) != exp["outcome"]:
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
    if row.get("mode") == "Tools":
        evidence = [*row["initialSources"], *row.get("toolEvidence", []),
                    *(source for q in row["queries"] for source in q["sources"])]
        known = {(s["kind"], s["id"], s["quote"]) for s in evidence}
        if any((s["kind"], s["id"], s["quote"]) not in known for s in row["sources"]):
            issues.append("引用不在本轮各次查询或已核实的历史出处中")
        refs = [int(i) for i in re.findall(r"\[\^(\d+)\]", row["answer"])]
        if set(refs) != set(range(1, len(row["sources"]) + 1)):
            issues.append("回答与可见引用编号不一致")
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


def source_scores(cases, rows, checks):
    scores = {}
    for case, row, check in zip(cases, rows, checks, strict=True):
        if "question" not in case:
            continue
        tags = case.get("sources")
        if tags is None:
            tags = [q.get("args", {}).get("source") or q["tool"] for q in row["queries"]]
        if not isinstance(tags, list) or not all(isinstance(tag, str) and tag for tag in tags):
            raise ValueError("题目 sources 应为来源 id 数组")
        aliases = dict(search_lines="lines", search_events="events", list_items="items", find_things="things",
                       apps_during="screen", semantic_search="semantic", get_day="events")
        for tag in {aliases.get(tag, tag) for tag in tags} or {"no_lookup"}:
            group = scores.setdefault(tag, dict(questions=0, passed=0, failed=[]))
            group["questions"] += 1
            if check["issues"]:
                group["failed"].append(case["id"])
            else:
                group["passed"] += 1
    return scores


def verify(directory, suite, db, cli, model=None, observations_only=False):
    rows = [json.loads(line) for line in (directory / "observations.jsonl").read_text().splitlines()]
    if db:
        with sqlite3.connect(f"file:{db}?mode=ro", uri=True) as conn:
            conn.row_factory = sqlite3.Row
            columns = "promptTokens,completionTokens"
            if model:
                columns += ",model,meter,costNanoUsd,-(trialDelta+paidDelta+subscriptionDelta) AS chargedMillicredits"
            for row in rows:
                if "requestIds" not in row:
                    continue
                ids = row["requestIds"]
                bills = [conn.execute(
                    f"SELECT {columns} FROM entries WHERE kind='chat' AND requestId=?", (request_id,)).fetchone()
                    for request_id in ids]
                metrics = row["metrics"]
                if len(ids) != metrics["modelCalls"] or len(set(ids)) != len(ids):
                    raise ValueError("逐题请求凭据不匹配")
                for column, key in (("promptTokens", "inputTokens"), ("completionTokens", "outputTokens")):
                    metrics[key] = sum(b[column] for b in bills) if all(b and b[column] is not None for b in bills) else None
                if model:
                    row["bills"] = []
                    for request_id, bill in zip(ids, bills):
                        if bill is None:
                            row["bills"].append(None)
                            continue
                        if bill["model"] != model:
                            raise ValueError("问问实测模型与指定模型不一致")
                        record = dict(bill)
                        record["meter"] = json.loads(record["meter"])
                        row["bills"].append(dict(requestId=request_id, **record))
                    metrics["cachedTokens"] = (sum(b["meter"]["usage"].get("cachedPrompt", 0) for b in row["bills"])
                                               if metrics["inputTokens"] is not None else None)
        (directory / "observations.jsonl").write_text("".join(json.dumps(r, ensure_ascii=False) + "\n" for r in rows))
    cases = suite["ask"] + suite["digest"]
    if [c["id"] for c in cases] != [r["id"] for r in rows]:
        raise ValueError("题目与完成记录不匹配")
    if db is not None:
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
    else:
        if any(r["report"] is not None for r in rows):
            raise ValueError("自带密钥不应上报官方结果")
        save(directory / "stats.json", dict(models=["deepseek-flash"], reported=False))
    if observations_only:
        return directory
    results = []
    for case, row in zip(cases, rows):
        results.append(dict(id=case["id"], expect=case["expect"], issues=match(case, row)))
    save(directory / "source-stats.json", source_scores(cases, rows, results))
    save(directory / "checks.json", results)
    failed = [r["id"] for r in results if r["issues"]]
    report = ["# 问问联调", "", f"运行 {directory.name}", "", f"程序初判 {len(cases)-len(failed)}/{len(cases)}（含整理）。",
              "失败题：" + ("、".join(failed) or "无"), "", "逐题见 observations.jsonl。回答事实、出处和拒答措辞还需人工复核。", ""]
    for item in results:
        report.append(f"- {item['id']}　" + ("、".join(item["issues"]) or "初判通过"))
    (directory / "results.md").write_text("\n".join(report) + "\n")
    return directory


def replay(directory, config):
    save(directory / "run.json", config)
    print(f"开始 {directory.name}", flush=True)
    gradle = dict(os.environ, TS_ASK_SMOKE_ROOT=str(directory.parent), TS_ASK_SMOKE_RUN=directory.name)
    with (directory / "gradle.log").open("w") as log:
        subprocess.run([REPO / "gradlew", *(["--offline"] if "group" in config or config.get("scripted") else []), "-Dorg.gradle.daemon.registry.base=/tmp/tsv-gradle",
                        "-PskipSigningSecrets=true", ":app:testDebugUnitTest", "--tests",
                        "app.resound.smoke.AskSmoke247Test"], cwd=REPO, env=gradle, stdout=log,
                       stderr=subprocess.STDOUT, check=True)


def scripted_replay(fixture, profile):
    suite = read(fixture / "questions.json")
    if suite.get("digest") or any(not case.get("replies") for case in suite["ask"]):
        raise ValueError("离线问问回放需要每题的固定 replies")
    directory = Path(tempfile.mkdtemp(prefix="replay-", dir=fixture))
    for name in ("snapshot.db", "snapshot.json", "questions.json"):
        shutil.copyfile(fixture / name, directory / name)
    replay(directory, dict(strategy="scripted", scripted=True, profile=profile or {}))
    rows = [json.loads(line) for line in (directory / "observations.jsonl").read_text().splitlines()]
    cases = suite["ask"]
    if [row["id"] for row in rows] != [case["id"] for case in cases]:
        raise ValueError("回放题目与结果不匹配")
    checks = [dict(id=case["id"], issues=match(case,row)) for case,row in zip(cases,rows)]
    save(directory / "checks.json", checks)
    save(directory / "source-stats.json", source_scores(cases,rows,checks))
    if any(check["issues"] for check in checks):
        raise ValueError(f"回放核对未通过，详见 {directory}")
    print(directory)


def run(strategy, service, skip_digest=False, holdout=False, compare_249=False, group=None, profile=None,
        experiment=None, probe=False):
    model = None
    if group:
        model, strategy = GROUPS_250[group]
    holdout = holdout or compare_249 or group
    filename = "holdout-250" if group else "holdout-249" if compare_249 else "holdout"
    inputs = PRIVATE
    if experiment:
        inputs = Path(experiment["inputs"]).resolve()
        entry = experiment["groups"][experiment["selected"]]
        strategy, profile = entry["strategy"], entry["profile"]
        model = entry.get("model")
        if strategy not in ("tools", "prefetch", "plan", "deepseek") or (strategy != "deepseek") != bool(model):
            raise ValueError("分组传输配置不符")
        holdout = not probe
    if holdout:
        if experiment:
            frozen = (inputs / experiment["holdout"]).read_bytes()
            expected = experiment["sha256"]
        else:
            frozen = (PRIVATE / f"{filename}.json").read_bytes()
            expected = (PRIVATE / f"{filename}.sha256").read_text().split()[0]
        if hashlib.sha256(frozen).hexdigest() != expected:
            raise ValueError("留出题指纹不符")
        suite = json.loads(frozen)
    elif probe:
        suite = {"ask": [{"id": "probe", "question": "今天的记录里提到过紫铜书签吗？"}], "digest": []}
    else:
        suite = read(PRIVATE / "questions.json")
    config = dict(strategy=strategy)
    if profile is not None:
        config["profile"] = profile
    label = experiment["selected"] if experiment else group
    if label:
        config.update(group=label, model=model)
    if holdout:
        config["marker"] = f"holdout-{expected}-{label or strategy}.run"
        if (PRIVATE / config["marker"]).exists():
            raise ValueError("这组留出题已经开始运行")
    prefix = ("probe-" if probe else "") + (label if experiment else strategy)
    directory = Path(tempfile.mkdtemp(prefix=f"{prefix}-", dir=PRIVATE))
    run_id = directory.name
    for name in ("snapshot.db", "snapshot.json"):
        if probe and name == "snapshot.db":
            (directory / name).touch()  # Room 在空库上建立当前结构。
        else:
            shutil.copyfile(inputs / name, directory / name)
    if experiment and not probe:
        with (directory / "snapshot.db").open("rb") as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
        if digest != experiment["snapshotSha256"]:
            raise ValueError("快照副本指纹不符")
        config.update(snapshotSha256=digest, questionSha256=expected)
    if skip_digest or holdout:
        suite["digest"] = []
    save(directory / "questions.json", suite)
    if strategy == "deepseek":
        if suite["digest"]:
            raise ValueError("自带密钥仅用于问问")
        replay(directory, config)
        return verify(directory, suite, None, None, observations_only=bool(experiment))
    with tempfile.TemporaryDirectory(prefix="service-", dir=directory) as work:
        key = subprocess.check_output(["openssl", "genpkey", "-algorithm", "Ed25519"]).decode()
        env = dict(PATH=os.environ["PATH"], HOME=os.environ["HOME"], NODE_ENV="development",
                   PORT="0", TMPDIR=work, SERVICE_DB_PATH=str(Path(work) / "service.sqlite"), TS_STRATEGY_SIGNING_KEY=key)
        def cli(*args):
            return admin(service, env, *args)
        device = "smoke-" + uuid.uuid4().hex
        config.update(device=device, publicKey=cli("strategy", "pubkey"))
        service_config = json.loads(cli("config", "show"))
        modules = ("ask", "digest") if suite["digest"] else ("ask",)
        if group or experiment:
            # 业务配置留在忽略目录，各组共用同一份基线。
            if experiment:
                service_config = read(Path(experiment["serviceConfig"]))
            else:
                service_config = read(PRIVATE / "service-250.json")
            if not experiment and service_config["routes"]["ask"] != ["qwen-flash"]:
                raise ValueError("基线 ask 路由与评测约定不同")
            if not experiment and model == "qwen-plus":
                service_config["models"][model] = read(PRIVATE / "model-plus-250.json")
            service_config["routes"]["ask"] = [model]
            if "ask" in service_config["models"][model].get("thinking", {}).get("purposes", []):
                raise ValueError("评测要求问问关闭思考")
            path = directory / "service-config.json"
            save(path, service_config)
            cli("config", "set", str(path))
            if json.loads(cli("config", "show")) != service_config:
                raise ValueError("临时配置读回不一致")
        if service_config.get("experience") or any(service_config["routes"][name] != [model or "qwen-flash"] for name in modules):
            raise ValueError("联调配置须使用指定的单模型官方路由")
        code = int(re.search(r'versionCode\s*=\s*(\d+)', (REPO / "app/build.gradle.kts").read_text())[1])
        for module in modules:
            draft = dict(schema=1, version=f"{module}-{run_id}", minApp=code, locale="zh-CN", prompts={}, params={},
                         switches={"strategy": strategy} if module == "ask" else {"includeContext": False})
            if module == "ask" and strategy == "tools":
                draft["params"]["maxToolCalls"] = 3
            if not experiment and not group and not compare_249 and module == "ask" and strategy == "plan" and (PRIVATE / "candidate.json").exists():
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
        node = ["node"]
        if experiment:
            child.update(SMOKE_CHAT_ENDPOINT=base.rstrip("/") + "/compatible-mode/v1/chat/completions",
                         SMOKE_CHAT_MODEL=model, SMOKE_ROUTE_LOG=str(directory / "route.jsonl"))
            node.extend(["--import", HERE / "check-route.mjs"])
        server = subprocess.Popen([*node, service / "src/server.ts"], cwd=work, env=child, stdout=subprocess.PIPE,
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
            replay(directory, config)
            verify(directory, suite, env["SERVICE_DB_PATH"], cli, model, observations_only=bool(experiment))
            print(f"统计已核对 {run_id}", flush=True)
        finally:
            server.terminate()
            server.wait(timeout=15)
    return directory


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser()
    parser.add_argument("--strategy", choices=("prefetch", "plan", "tools", "deepseek"), default="plan")
    parser.add_argument("--skip-digest", action="store_true", help="仅比对问问策略")
    parser.add_argument("--holdout", action="store_true", help="校验冻结指纹，每种策略仅运行一次留出问问题")
    parser.add_argument("--compare-249", action="store_true", help="使用卡 249 独立冻结题集与内置参数")
    parser.add_argument("--group-250", choices=GROUPS_250, help="运行卡 250 的一组冻结对比")
    parser.add_argument("--offline-replay", type=Path, help="用目录中的快照、题目和固定响应离线回放")
    parser.add_argument("--profile", type=Path, help="覆盖本次问问档案的 JSON 文件")
    parser.add_argument("--service", type=Path, default=Path.home() / "Developer/taosheng-service")
    parser.add_argument("--matrix", type=Path, help="读取私有分组、输入和服务配置")
    parser.add_argument("--case-group", help="私有分组表中的组名")
    parser.add_argument("--probe", action="store_true", help="用空快照和合成问题检查分组连通性")
    args = parser.parse_args()
    profile = read(args.profile) if args.profile else None
    if args.matrix:
        matrix = read(args.matrix)
        if args.case_group not in matrix["groups"] or args.probe == args.holdout:
            parser.error("请选择有效分组，以及 --probe 或 --holdout 之一")
        if args.profile or args.group_250 or args.compare_249 or args.offline_replay:
            parser.error("分组评测的配置由私有分组表指定")
        matrix["selected"] = args.case_group
        run(None, args.service.resolve(), skip_digest=True, experiment=matrix, probe=args.probe)
    elif args.case_group or args.probe:
        parser.error("分组参数需要 --matrix")
    elif args.offline_replay:
        scripted_replay(args.offline_replay.resolve(), profile)
    else:
        run(args.strategy, args.service.resolve(), args.skip_digest or args.strategy == "deepseek",
            args.holdout, args.compare_249, args.group_250, profile)
