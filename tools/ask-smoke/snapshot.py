"""从最新未加密恢复点制作 Room 查询快照；只打开日卷和必要的状态条目。"""
import argparse
import hashlib
import json
import os
import sqlite3
import zipfile
from contextlib import closing
from pathlib import Path

HERE = Path(__file__).resolve().parent
PRIVATE = Path(os.getenv("TS_ASK_SMOKE_ROOT", Path.home() / "Developer/taosheng-testdata/ask-smoke")).resolve()


def latest(root):
    return max(((json.loads(f.read_bytes()), f.parent.parent) for f in root.rglob("history/*.json")),
               key=lambda item: item[0]["at"])


def prepare(root):
    os.umask(0o077)
    PRIVATE.mkdir(mode=0o700, exist_ok=True)
    manifest, backup = latest(root)
    if manifest["encrypted"]:
        raise ValueError("最新恢复点已加密")
    schemas = HERE.parents[1] / "shared/schemas/app.resound.data.CaptureDatabase"
    schema = json.loads(max(schemas.glob("*.json"), key=lambda f: int(f.stem)).read_bytes())["database"]
    exempt = json.loads((HERE.parents[1] / "app/src/test/resources/ask-source-exempt.json").read_bytes())
    tables = {e["tableName"] for e in schema["entities"]} - exempt.keys() - {"embeddings", "lines_fts", "items_fts", "events_fts"}
    tmp = PRIVATE / "snapshot.building"
    tmp.unlink(missing_ok=True)
    with closing(sqlite3.connect(tmp)) as db, db:
        for entity in schema["entities"]:
            table = entity["tableName"]
            for stmt in [entity, *entity.get("indices", [])]:
                db.execute(stmt["createSql"].replace("${TABLE_NAME}", table))
        for sql in schema["setupQueries"]:
            db.execute(sql)
        db.execute(f"PRAGMA user_version={int(schema['version'])}")
        inserts = {}
        for ref in manifest["refs"]:
            state = ref["logical"] == "resound-state.zip"
            if not state and not ref["logical"].startswith("days/"):
                continue
            path = (backup / ref["path"]).resolve()
            if not path.is_relative_to(backup.resolve()):
                raise ValueError("对象路径越界")
            with path.open("rb") as raw:
                if hashlib.file_digest(raw, "sha256").hexdigest() != ref["sha256"]:
                    raise ValueError("备份对象摘要不符")
            with zipfile.ZipFile(path) as archive:
                if state:
                    settings = json.loads(archive.read("settings.json"))
                    flags = {group: settings.get(group, {}) for group in ("screen-time", "location", "playback-title", "env-sound", "night")}
                    flags["includeAppPlayback"] = settings.get("digest", {}).get("includeAppPlayback", {}).get("value", True)
                for line in archive.open("rows.jsonl"):
                    row = json.loads(line)
                    table = row["table"]
                    if table not in tables:
                        continue
                    values = row["values"]
                    if table == "import_records" and "importedAt" in row:
                        values["importedAt"] = row["importedAt"]
                    # 快照只重放原话，排除输入法附带的窗口与前后文。
                    if table == "transcript_lines":
                        values["voiceInputJson"] = None
                    columns = tuple(values)
                    key = table, columns
                    if key not in inserts:
                        known = {r[1] for r in db.execute(f'PRAGMA table_info("{table}")')}
                        if not set(columns) <= known:
                            raise ValueError(f"备份列与应用结构不一致 {table}")
                        names = ",".join(f'"{c}"' for c in columns)
                        inserts[key] = f'INSERT INTO "{table}" ({names}) VALUES ({",".join("?" for _ in columns)})'
                    db.execute(inserts[key], tuple(values.values()))
        assert db.execute("PRAGMA integrity_check").fetchone() == ("ok",)
    tmp.replace(PRIVATE / "snapshot.db")
    (PRIVATE / "snapshot.json").write_text(json.dumps(dict(at=manifest["at"], flags=flags,
                                                          zone="Asia/Shanghai"), ensure_ascii=False))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("root", type=Path)
    prepare(parser.parse_args().root)
