"""按与目标分支的实际差异选择检查。只输出预定义的范围，不把文件名拼入命令。"""
import os
import re
import subprocess
from pathlib import Path

FULL = {"shared", "devices", "app"}
APP_BUILD = "app/build.gradle.kts"
VERSION = re.compile(rb'(?m)^( +versionCode = )\d+$|^( +versionName = )"\d+\.\d+\.\d+"')


def scope(paths, version_only=False):
    checks = set()
    for path in paths:
        if path.startswith("docs/") or path in {"README.md", "README_EN.md", "LICENSE"}:
            continue
        if path in {"CHANGELOG.md", "scripts/publish_update.py", "scripts/test_publish_update_052.py",
                    "scripts/modelscope-readme.md", ".github/workflows/android.yml",
                    "tools/android_ci.py", "tools/test_android_ci.py"} or (path == APP_BUILD and version_only):
            checks.add("update")
        elif path.startswith("shared/") or path == "tools/check_shared.py":
            checks.update(("shared", "app"))
        elif path.startswith("devices/") or path == "tools/check_devices.py":
            checks.update(("devices", "app"))
        elif path.startswith(("app/", "tools/vox-asr/", "tools/qnn8/")):
            checks.add("app")
        else:
            return FULL
    if "app" in checks:
        checks.discard("update")
    return checks


def changed(base):
    if not re.fullmatch("[0-9a-f]{40}", base):
        return FULL
    try:
        # 重命名按删除和新增两条路径处理，保留跨模块变更。
        diff = subprocess.check_output(["git", "diff", "--name-only", "--no-renames", "-z", base, "HEAD"])
        paths = os.fsdecode(diff).split("\0")[:-1]
        version_only = False
        if APP_BUILD in paths:
            old = subprocess.check_output(["git", "show", base + ":" + APP_BUILD])
            new = Path(APP_BUILD).read_bytes()
            version_only = VERSION.sub(rb"\1\2", old) == VERSION.sub(rb"\1\2", new)
        return scope(paths, version_only)
    except (subprocess.CalledProcessError, OSError):
        # 新分支、浅克隆缺基线或删除构建文件时不缩减检查。
        return FULL


if __name__ == "__main__":
    checks = changed(os.environ.get("BASE_SHA", ""))
    print("检查范围", sorted(checks) or ["文档与边界"])
    with open(os.environ["GITHUB_OUTPUT"], "a") as output:
        for key in ("shared", "devices", "app", "update", "gradle"):
            enabled = bool(checks) if key == "gradle" else key in checks
            print(f"{key}={str(enabled).lower()}", file=output)
