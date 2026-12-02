"""启动只使用临时账本的本机官方服务，先用合成消息验证百炼实际响应。"""
import argparse
import fcntl
import json
import os
from pathlib import Path
import re
import sqlite3
import subprocess
import sys
import tempfile
from urllib.request import Request, urlopen
import uuid

HERE = Path(__file__).resolve().parent
PRIVATE = HERE / "private"
REPO = HERE.parents[1]
SERVICE = Path.home() / "Developer/taosheng-service"
CONFIGS = Path.home() / "Developer/taosheng-testdata/ask-smoke-250"
sys.path.insert(0, str(HERE.parent / "ask-smoke"))
from run import admin, read, save


def gradle(mode):
    env = dict(os.environ, DIGEST_251=mode,
               JAVA_HOME="/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home")
    with (PRIVATE / f"{mode}.log").open("w") as log:
        subprocess.run([REPO / "gradlew", "--offline", "-Dorg.gradle.daemon.registry.base=/tmp/tsv-gradle",
                        "-PskipSigningSecrets=true", "-I", HERE / "smoke.gradle", ":app:testDebugUnitTest",
                        "--tests", "app.resound.smoke.Digest251Test"], cwd=REPO, env=env,
                       stdout=log, stderr=subprocess.STDOUT, check=True)


def serve(group, live):
    if live and not (PRIVATE / "fixture").is_dir():
        raise ValueError("缺少完整离线预演")
    def git(*args):
        return subprocess.check_output(["git", "-C", SERVICE, *args], text=True).strip()
    if git("branch", "--show-current") != "main" or git("status", "--porcelain", "--", "src"):
        raise ValueError("服务端须使用干净的本地 main 源码")
    commit_file = PRIVATE / "service-commit"
    commit = git("rev-parse", "HEAD")
    if commit_file.exists():
        if commit_file.read_text().strip() != commit:
            raise ValueError("服务端版本和首次预检不一致")
    else:
        with commit_file.open("x") as f:
            f.write(commit + "\n")
    endpoint = read(Path.home() / ".bailian/config.json")["base_url"].rstrip("/")
    host = re.fullmatch(r"https://([a-z0-9-]+)\.cn-beijing\.maas\.aliyuncs\.com", endpoint)
    if not host:
        raise ValueError("需要北京工作空间")
    model = "qwen-flash" if group == "A" else "qwen3.7-flash"
    directory = PRIVATE / group
    directory.mkdir(exist_ok=True)
    lock = (directory / "group.lock").open("a")
    fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    output = Path(tempfile.mkdtemp(prefix="attempt-", dir=directory)) if live else directory
    with tempfile.TemporaryDirectory(dir=PRIVATE) as work:
        db = Path(work) / "service.sqlite"
        env = dict(PATH=os.environ["PATH"], HOME=os.environ["HOME"], NODE_ENV="development",
                   PORT="0", TMPDIR=work, SERVICE_DB_PATH=str(db))
        def cli(*args):
            return admin(SERVICE, env, *args)
        base = read(CONFIGS / "service-250.json")
        old = base["models"]["qwen-flash"]
        assert base["routes"]["digest"] == ["qwen-flash"] and not base.get("experience")
        assert "digest" in old["thinking"]["purposes"]
        if group != "A":
            entry = read(CONFIGS / "model-flash37-250.json")
            if group == "B":
                entry["thinking"] = old["thinking"]
            base["models"][model] = entry
        base["routes"]["digest"] = [model]
        save(directory / "config.json", base)
        cli("config", "set", str(directory / "config.json"))
        if json.loads(cli("config", "show")) != base:
            raise ValueError("生效配置不符")
        audit = output / ("network.jsonl" if live else "preflight-network.jsonl")
        audit.write_text("")
        key = subprocess.check_output(["security", "find-generic-password", "-s", "taosheng-dev-bailian",
                                       "-a", "dev", "-w"], stderr=subprocess.DEVNULL, text=True).strip()
        child = dict(env, UPSTREAM_API_KEY=key, DASHSCOPE_WORKSPACE_ID=host[1], UPSTREAM_TIMEOUT_MS="300000",
                     DIGEST_GROUP=group, DIGEST_ENDPOINT=endpoint + "/compatible-mode/v1/chat/completions",
                     DIGEST_AUDIT=str(audit))
        with (output / "server.log").open("w") as log:
            server = subprocess.Popen(["node", "--import", HERE / "upstream.mjs", SERVICE / "src/server.ts"],
                                      cwd=work, env=child, stdout=subprocess.PIPE, stderr=log, text=True)
            try:
                port = int(re.search(r"http://127\.0\.0\.1:(\d+)", server.stdout.readline())[1])
                origin = f"http://127.0.0.1:{port}"
                device = "smoke-" + uuid.uuid4().hex
                headers = {"Content-Type": "application/json", "X-TS-Device": device}
                def call(path, body=None):
                    req = Request(origin + path, data=None if body is None else json.dumps(body).encode(),
                                  headers=headers)
                    with urlopen(req, timeout=330) as res:
                        return json.load(res)
                call("/v1/devices/register", {})
                with sqlite3.connect(db) as conn:
                    wallet, = conn.execute("SELECT wallet FROM devices WHERE id=?", (device,)).fetchone()
                cli("wallet", "adjust", wallet, "10000", "本地整理实测")
                revision = call("/v1/processors")["revision"]
                headers["X-TaoEcho-Processors-Revision"] = revision
                probe = str(uuid.uuid4())
                reply = call("/v1/chat/completions", dict(requestId=probe, purpose="digest", stream=False,
                    response_format={"type":"json_object"}, messages=[{"role":"user","content":
                    '请只回复 JSON 对象 {"ok":true}。'}]))
                record, = [json.loads(l) for l in audit.read_text().splitlines()]
                if (record["status"] != 200 or record["reasoning"] != (group != "C") or
                        not json.loads(reply["choices"][0]["message"]["content"].strip().removeprefix("```json").removesuffix("```"))["ok"]):
                    raise ValueError("合成预检未通过")
                save(directory / "preflight.json", record)
                print(group, "合成预检通过", flush=True)
                if live:
                    save(directory / "connection.json", dict(port=port, revision=revision, device=device))
                    try:
                        gradle(group)
                    finally:
                        with sqlite3.connect(db) as conn:
                            conn.row_factory = sqlite3.Row
                            bills = [dict(r) for r in conn.execute("""
                                SELECT requestId,model,meter,purpose,waiverDay,costNanoUsd,promptTokens,completionTokens,
                                  -(trialDelta+paidDelta+subscriptionDelta) AS charged
                                FROM entries WHERE kind='chat' AND requestId != ? ORDER BY rowid""",(probe,))]
                        save(output / "bills.json", bills)
            finally:
                server.terminate()
                server.wait(timeout=15)


if __name__ == "__main__":
    os.umask(0o077)
    p = argparse.ArgumentParser()
    p.add_argument("group", choices=["A","B","C","freeze","fixture"])
    p.add_argument("--live", action="store_true")
    a = p.parse_args()
    if a.group in ("freeze", "fixture"):
        gradle(a.group)
    else:
        serve(a.group, a.live)
