"""在本地制品目录放置通过整包校验的加速资源。"""
import hashlib
from pathlib import Path
import sys
import tempfile
from zipfile import ZipFile

EXPECTED = "d6331e637886c116431a2c1594990e072a332846bd05f5fd1cd22f8df2e04023"


def stage(archive, assets):
    dest = assets / "env-htp"
    with archive.open("rb") as f, tempfile.TemporaryDirectory(dir=assets) as tmp:
        if hashlib.file_digest(f, "sha256").hexdigest() != EXPECTED:
            raise ValueError("环境音资源包校验失败")
        f.seek(0)
        with ZipFile(f) as z:
            z.extractall(tmp)
        if dest.exists():
            if sorted(x.name for x in dest.iterdir()) != sorted(x.name for x in Path(tmp).iterdir()):
                raise ValueError("请使用空的构建目录")
            for src in Path(tmp).iterdir():
                if (dest / src.name).read_bytes() != src.read_bytes():
                    raise ValueError("构建目录已有不同版本的环境音模型")
        else:
            Path(tmp).rename(dest)


if __name__ == "__main__":
    stage(Path(sys.argv[1]), Path(sys.argv[2]))
