"""将已静态化的 NNAPI 候选图改为与 HTP 共用大矩阵的存储方式。"""
import json
from pathlib import Path
import sys

import numpy as np
import onnx
from onnx import helper as h, numpy_helper as nh, TensorProto


def build(source, dest):
    model = onnx.load(source)
    graph = model.graph
    prefix = []
    blobs = []

    def constant(name, values):
        graph.initializer.append(nh.from_array(np.asarray(values), name))
        return name

    for weight in list(graph.initializer):
        name = weight.name
        if len(weight.dims) != 2:
            continue
        if weight.data_type == TensorProto.INT32 and name.startswith("index"):
            # 位置索引可分解为一列起点和一行偏移量，加载时常量折叠。
            a = nh.to_array(weight)
            start, delta = a[:, :1].copy(), a[:1, :] - a[0, 0]
            if not np.array_equal(a, start + delta):
                raise ValueError("索引不满足按行分解条件")
            weight.CopyFrom(nh.from_array(start, name + "_row"))
            prefix.append(h.make_node("Add", [weight.name, constant(name + "_col", delta)], [name]))
            continue
        rows, cols = weight.dims
        if weight.data_type != TensorProto.FLOAT or rows % 4 or cols < 32:
            continue
        mat = nh.to_array(weight).astype("<f2")
        if not np.isfinite(mat).all():
            raise ValueError("权重超出 FP16 范围")
        padded = cols + (-cols) % 32
        if padded != cols:
            mat = np.pad(mat, ((0, 0), (0, padded - cols)))
        tile = mat.reshape(rows // 2, 2, padded // 32, 32).transpose(2, 0, 3, 1).copy()
        w = "ts_const_" + str(len(blobs))
        weight.CopyFrom(nh.from_array(tile, w))
        blobs.append(tile.tobytes())
        shape = constant(w + "_shape", np.array([rows, padded], np.int64))
        prefix.extend([
            h.make_node("Transpose", [w], [w + "_ordered"], perm=[1, 3, 0, 2]),
            h.make_node("Reshape", [w + "_ordered", shape], [w + "_matrix"]),
            h.make_node("Cast", [w + "_matrix"], [name if cols == padded else w + "_full"],
                        to=TensorProto.FLOAT)
        ])
        if cols != padded:
            begin = constant(w + "_start", np.array([0], np.int64))
            end = constant(w + "_end", np.array([cols], np.int64))
            axis = constant(w + "_axis", np.array([1], np.int64))
            prefix.append(h.make_node("Slice", [w + "_full", begin, end, axis], [name]))
    old = list(graph.node)
    del graph.node[:]
    graph.node.extend(prefix + old)
    onnx.checker.check_model(model)
    data = model.SerializeToString()
    start = 0
    ranges = []
    for blob in blobs:
        off = data.find(blob, start)
        if off < start:
            raise ValueError("序列化权重位置异常")
        ranges.append((off, len(blob)))
        start = off + len(blob)
    dest.write_bytes(data)
    dest.with_suffix(".ranges.json").write_text(json.dumps(ranges))
    print("图大小", len(data), "矩阵数", len(ranges), "候选共享字节", sum(s for _, s in ranges))


if __name__ == "__main__":
    build(Path(sys.argv[1]), Path(sys.argv[2]))
