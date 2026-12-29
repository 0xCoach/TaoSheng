"""将已核对的六款骁龙环境音 HTP 和麒麟候选文件打包。只在电脑端运行。"""
import argparse
import hashlib
import json
from pathlib import Path
import struct
import tempfile
import zlib

SOCS = (8450, 8475, 8550, 8650, 8750, 8850)
BLOCK = 256
MAX_BYTES = 80 * 1024 * 1024


def digest(data):
    return hashlib.sha256(data).digest()


def read_graph(path, spec):
    size = path.stat().st_size
    if not 0 < size <= MAX_BYTES or size % BLOCK or size != spec["bytes"]:
        raise ValueError(f"模型长度错误 {path}")
    data = path.read_bytes()
    if len(data) != size or digest(data).hex() != spec["sha256"]:
        raise ValueError(f"模型校验失败 {path}")
    return data


def blocks(data):
    for i in range(0, len(data), BLOCK):
        yield data[i:i + BLOCK]


def write_file(path, data):
    with path.open("xb") as f:
        f.write(data)
    return {"file": path.name, "bytes": len(data), "sha256": digest(data).hex()}


def encode(chip, data, ranges, pool, base_hash):
    # 每个引用以目标字节位置、共享块编号的差值记录。未被引用覆盖的区间按顺序存原文。
    offsets = bytearray()
    indexes = bytearray()
    literal = bytearray()
    cursor = last = end = 0
    for start, length in ranges:
        if start < end or length <= 0 or length % BLOCK or start + length > len(data):
            raise ValueError("分块范围错误")
        end = start + length
        for i in range(start, end, BLOCK):
            ref = pool.get(data[i:i + BLOCK])
            if ref is None:
                continue
            literal.extend(data[cursor:i])
            offsets.extend(struct.pack(">I", i - cursor))
            indexes.extend(struct.pack(">i", ref - last))
            cursor = i + BLOCK
            last = ref
    literal.extend(data[cursor:])
    count = len(indexes) // 4
    if not 0 < count <= len(data) // BLOCK:
        raise ValueError("没有可复用的权重")
    head = struct.pack(">8sIIII32s32s", b"ENVDIFF2", chip, len(data), len(pool),
                       count, base_hash, digest(data))
    return head + zlib.compress(offsets + indexes + literal)


def build(folder, specs, dest, kirin=None):
    # 只统计出现在不同芯片中的块。按首次出现顺序分配编号，保留连续区间。
    seen = {}
    paths = {}
    for bit, chip in enumerate(SOCS):
        spec = specs[f"SM{chip}"]
        name = spec["file"]
        if Path(name).name != name or not name.endswith(".bin"):
            raise ValueError("无效文件名")
        paths[chip] = folder / name
        for block in blocks(read_graph(paths[chip], spec)):
            seen[block] = seen.get(block, 0) | (1 << bit)
    pool = {block: i + 1 for i, block in enumerate(b for b, mask in seen.items()
                                                  if mask.bit_count() > 1)}
    del seen
    if not 0 < len(pool) <= MAX_BYTES // BLOCK:
        raise ValueError("共享块数量错误")
    base = struct.pack(">8sI", b"ENVPOOL1", len(pool)) + zlib.compress(b"".join(pool))
    base_hash = digest(base)
    result = {"base": write_file(dest / "env.pool", base), "targets": {}}
    def add(name, chip, data, ranges):
        part = encode(chip, data, ranges, pool, base_hash)
        result["targets"][name] = {
            **write_file(dest / f"{name}.part", part),
            "modelBytes": len(data), "modelSha256": digest(data).hex()
        }

    for chip in SOCS:
        data = read_graph(paths[chip], specs[f"SM{chip}"])
        add(f"SM{chip}", chip, data, [(0, len(data))])
    if kirin is not None:
        if not 0 < kirin.stat().st_size <= MAX_BYTES:
            raise ValueError("麒麟候选图过大")
        ranges = json.loads(kirin.with_suffix(".ranges.json").read_text())
        add("kirin-nnapi", 0, kirin.read_bytes(), ranges)
    (dest / "manifest.json").write_text(json.dumps(result, indent=2) + "\n")
    return result


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("folder", type=Path)
    p.add_argument("specs", type=Path)
    p.add_argument("out", type=Path)
    p.add_argument("--kirin", type=Path)
    args = p.parse_args()
    if args.out.exists():
        p.error("输出目录已存在")
    with tempfile.TemporaryDirectory(dir=args.out.parent) as scratch:
        stage = Path(scratch) / "env"
        stage.mkdir()
        build(args.folder, json.loads(args.specs.read_text()), stage, args.kirin)
        stage.rename(args.out)
