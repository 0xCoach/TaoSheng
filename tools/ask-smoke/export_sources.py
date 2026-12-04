"""在私有快照的工作副本上导出安卓数据源。"""
import argparse
import json
import os
from pathlib import Path
import subprocess
import tempfile


REPO = Path(__file__).resolve().parents[2]


def export(snapshot, days):
    directory = snapshot.resolve(strict=True).parent
    if directory == REPO or REPO in directory.parents:
        raise ValueError("快照与导出须位于仓库外的私有目录")
    if snapshot.name != "snapshot.db" or not (directory / "snapshot.json").is_file():
        raise ValueError("需要同一目录中的 snapshot.db 与 snapshot.json")
    if days < 1:
        raise ValueError("天数必须为正整数")
    with tempfile.TemporaryDirectory(prefix="source-export-", dir=directory) as work:
        run = Path(work)
        (run / "run.json").write_text(json.dumps({"sourceExportDays": days}))
        env = dict(os.environ, TS_ASK_SMOKE_ROOT=str(directory), TS_ASK_SMOKE_RUN=run.name)
        subprocess.run([REPO / "gradlew", "--offline", "-PskipSigningSecrets=true",
                        ":app:testDebugUnitTest", "--tests", "app.resound.smoke.AskSmoke247Test.replay"],
                       cwd=REPO, env=env, check=True)
        result = run / "sources.json"
        with result.open() as stream:
            data = json.load(stream)
        if not data["sources"] or data["days"] != days:
            raise ValueError("数据源导出不完整")
        output = directory / (run.name + ".json")
        result.chmod(0o600)
        result.rename(output)
        return output


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("snapshot", type=Path)
    parser.add_argument("--days", type=int, default=14)
    args = parser.parse_args()
    print(export(args.snapshot, args.days))
