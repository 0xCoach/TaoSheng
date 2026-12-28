"""Build a pinned SM8650 SenseVoice 2024-07-17 INT8 delta from two official model.bin files."""
import argparse
import hashlib
import struct
import zlib
from pathlib import Path

BASE = 'f66bc5b70ce1d0c7c5abab3f45bbe59fdc266952ab6defc99d9864149ffd0098'
SHORT = '8e84e94b4e4731f1293b2e5b79513fd1619062133de441456a7b6d6d8a14f30f'
BLOCK = 128


def read(path, expected):
    data = path.read_bytes()
    if hashlib.sha256(data).hexdigest() != expected:
        raise ValueError(f'unexpected model: {path}')
    return data


def build(base, short):
    offsets = {base[i:i+BLOCK]: i for i in range(len(base)-BLOCK, -1, -BLOCK)}
    runs, literals = [], bytearray()
    for i in range(0, len(short), BLOCK):
        block = short[i:i+BLOCK]
        pos = offsets.get(block, -1)
        if pos == -1:
            literals.extend(block)
        if runs and (pos == runs[-1][0] == -1 or (runs[-1][0] >= 0 and sum(runs[-1]) == pos)):
            runs[-1][1] += BLOCK
        else:
            runs.append([pos, BLOCK])
    ops = zlib.compress(b''.join(struct.pack('<iI', *r) for r in runs), 9)
    raw = zlib.compress(literals, 9)
    header = struct.pack('<8s12I32s32s', b'TSQDELTA', 1, 8650, 20240717, 8, 500, 133,
                         len(base), len(short), len(runs), len(literals), len(ops), len(raw),
                         bytes.fromhex(BASE), bytes.fromhex(SHORT))
    return header + ops + raw


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('base', 'short', 'output'):
        parser.add_argument(name, type=Path)
    args = parser.parse_args()
    patch = build(read(args.base, BASE), read(args.short, SHORT))
    with args.output.open('xb') as target:
        target.write(patch)
    print(len(patch), hashlib.sha256(patch).hexdigest())
