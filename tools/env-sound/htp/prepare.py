"""只为 2024-04-15 Zipformer-small 的完整 10 秒输入准备静态图。"""
import hashlib
from pathlib import Path
import sys

import numpy as np
import onnx
from onnx import helper as h, numpy_helper as nh
import onnxruntime as ort

MODEL = "e61bdfaab92b48bc51209c0da91621fb8d89d1564bb5bb38be6e4a4380c1ed34"


def freeze(m):
    """固定长度并计算与输入内容无关的分支，移除空张量。"""
    n = 1000
    length_input = m.graph.input.pop()
    assert length_input.name == 'x_lens'
    m.graph.initializer.append(nh.from_array(np.array([n], dtype=np.int64), 'x_lens'))
    for i, v in enumerate([1, n, 80]):
        m.graph.input[0].type.tensor_type.shape.dim[i].dim_value = v
    m.graph.output[0].type.tensor_type.shape.dim[0].dim_value = 1
    opt = ort.SessionOptions()
    opt.log_severity_level = 3
    opt.intra_op_num_threads = 2
    opt.graph_optimization_level = ort.GraphOptimizationLevel.ORT_DISABLE_ALL
    active = {'x'}
    nodes = []
    for op in m.graph.node:
        if op.op_type not in ('Shape', 'Size') and active.intersection(op.input):
            active.update(op.output)
            nodes.append(op)
    inputs = {s for op in nodes for s in op.input if s}
    orig = {a.name: a for a in m.graph.initializer}
    needed = sorted(inputs - active - orig.keys())
    probe = [node.output[0] for node in nodes if node.op_type in ('Slice', 'Expand')]
    for key in needed + probe:
        m.graph.output.append(onnx.ValueInfoProto(name=key))
    s = ort.InferenceSession(m.SerializeToString(), opt)
    x = np.random.default_rng(30).normal(-5, 4, (1, n, 80)).astype('f')
    out = s.run(None, {'x': x})
    ds = dict(zip(needed + probe, out[1:]))
    empty = {k for k, v in ds.items() if not v.size}
    aliases = {}
    nn = []
    for op in nodes:
        if op.output[0] in empty:
            continue
        if op.op_type == 'Concat':
            inp = [i for i in op.input if i not in empty]
            if len(inp) == 1:
                aliases[op.output[0]] = aliases.get(inp[0], inp[0])
                continue
            del op.input[:]
            op.input.extend(inp)
        for i, k in enumerate(op.input):
            op.input[i] = aliases.get(k, k)
        nn.append(op)
    keys = {j for op in nn for j in op.input}
    params = [orig[k] for k in sorted(keys & orig.keys())] + [nh.from_array(ds[k], k) for k in needed if k in keys]
    g = h.make_graph(nn, 'env', [m.graph.input[0]], [m.graph.output[0]], params)
    f = h.make_model(g, opset_imports=m.opset_import, ir_version=m.ir_version)
    onnx.checker.check_model(f)
    b = ort.InferenceSession(f.SerializeToString(), opt)
    for u in [x, x * 0.3 + 1]:
        v = b.run(None, {'x': u})[0]
        a = s.run(['logits'], {'x': u})[0]
        np.testing.assert_allclose(v, a, atol=1e-05)
    return f


def rewrite(m, *, nnapi):
    """对照固定图重写掩码、Softplus、位置索引、扩展和求和。"""
    g = m.graph
    shapes = {a.name: [d.dim_value for d in a.type.tensor_type.shape.dim] for a in onnx.shape_inference.infer_shapes(m, data_prop=True).graph.value_info}
    d = {a.name: nh.to_array(a) for a in g.initializer}
    ops = {a.output[0]: a for a in g.node}
    out = []

    def const(name, arr):
        if name not in d:
            d[name] = np.asarray(arr)
            g.initializer.append(nh.from_array(d[name], name))
        return name

    def add(op, inp, y, **kw):
        out.append(h.make_node(op, inp, [y], **kw))
        return y
    for i, n in enumerate(g.node):
        x = n.input[0]
        y = n.output[0]
        p = 'mobile_' + str(i) + '_'
        if n.op_type == 'Where':
            if x in d:
                assert not d[x].any() and shapes[y] == shapes[n.input[2]]
                add('Identity', [n.input[2]], y)
            else:
                eq = ops[x]
                assert eq.op_type == 'Equal' and np.isposinf(d[eq.input[1]]) and (eq.input[0] == n.input[2])
                z = n.input[1]
                assert ops[n.input[2]].op_type == 'Log'
                prev = ops[ops[n.input[2]].input[0]]
                assert prev.op_type == 'Add' and ops[prev.input[0]].op_type == 'Exp' and (ops[prev.input[0]].input[0] == z) and (d[prev.input[1]] == 1.0)
                pos = add('Relu', [z], p + 'pos')
                neg = add('Neg', [add('Abs', [z], p + 'abs')], p + 'neg')
                e = add('Exp', [neg], p + 'exp')
                residual = add('Log', [add('Add', [e, prev.input[1]], p + 'one')], p + 'log')
                add('Add', [pos, residual], y)
        elif not nnapi:
            out.append(n)
        elif n.op_type == 'GatherElements':
            rows, width = shapes[x]
            idx = d[n.input[1]]
            assert n.attribute[0].i == 1 and idx.shape[0] == rows and (idx.min() >= 0) and (idx.max() < width)
            flat = add('Reshape', [x, const('flat', np.array([-1], 'int64'))], p + 'flat')
            offsets = const('index' + str(width), (idx + np.arange(rows)[:, None] * width).astype('int32'))
            assert np.array_equal(d[offsets], idx + np.arange(rows)[:, None] * width)
            add('Gather', [flat, offsets], y, axis=0)
        elif n.op_type == 'Expand':
            target = shapes[y]
            s = shapes[x]
            assert s[1] == 1 and target[0] == s[0] and (target[2:] == s[2:])
            add('Concat', [x] * target[1], y, axis=1)
        elif n.op_type == 'ReduceSum':
            assert list(d[n.input[1]]) == [1] and n.attribute[0].i == 0
            a = add('ReduceMean', [x], p + 'mean', axes=[1], keepdims=0)
            add('Mul', [a, const(p + 'count', np.float32(shapes[x][1]))], y)
        else:
            out.append(n)
    need = set((t.name for t in g.output))
    keep = []
    for n in reversed(out):
        if need.intersection(n.output):
            need.update(n.input)
            keep.append(n)
    params = [t for t in g.initializer if t.name in need]
    del g.initializer[:]
    g.initializer.extend(params)
    del g.node[:]
    g.node.extend(reversed(keep))
    onnx.checker.check_model(m)
    return m


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("需要启用图结构断言")
    src, dest = map(Path, sys.argv[1:])
    data = src.read_bytes()
    if hashlib.sha256(data).hexdigest() != MODEL:
        raise ValueError("需要同版本的原始浮点模型")
    dest.mkdir(exist_ok=False)
    fixed = freeze(onnx.load_from_string(data))
    onnx.save(fixed, dest / "s1000.onnx")
    # 两条路径共用稳定版 Softplus，位置索引等替换仅用于通用接口。
    onnx.save(rewrite(onnx.load(dest / "s1000.onnx"), nnapi=False), dest / "sstable.onnx")
    onnx.save(rewrite(fixed, nnapi=True), dest / "mobile.onnx")
