"""读取 QAIRT 导出的二进制元数据，拒绝芯片、图名或输入输出不符的包。"""
import hashlib
import json
from pathlib import Path
import sys

# (SoC ID, DSP 架构)
CHIPS = {8450: (36, 69), 8475: (42, 69), 8550: (43, 73),
         8650: (57, 75), 8750: (69, 79), 8850: (87, 81)}


def inspect(folder, chip):
    name = f"SM{chip}"
    graph_file = folder / (name + ".bin")
    metadata = folder / (name + ".meta.json")
    info = json.loads(metadata.read_text())["info"]
    soc, dsp = CHIPS[chip]
    if (metadata.stat().st_mtime_ns < graph_file.stat().st_mtime_ns or
            info["socModel"] != soc or info["contextMetadata"]["info"]["dspArch"] != dsp or
            info["numGraphs"] != 1 or len(info["graphs"]) != 1):
        raise ValueError(f"{name} 元数据过期或与目标不符")
    graph = info["graphs"][0]["info"]
    if graph["graphName"] != "zstable":
        raise ValueError(f"{name} 图名不匹配")
    for key, shape in (("graphInputs", [1, 1000, 80]), ("graphOutputs", [1, 527])):
        tensors = graph[key]
        if (len(tensors) != 1 or tensors[0]["info"]["dimensions"] != shape or
                tensors[0]["info"]["dataType"] != "QNN_DATATYPE_FLOAT_16"):
            raise ValueError(f"{name} {key} 不匹配")
    return dict(file=graph_file.name, dsp=dsp, soc=soc, bytes=graph_file.stat().st_size,
                sha256=hashlib.sha256(graph_file.read_bytes()).hexdigest())


if __name__ == "__main__":
    folder = Path(sys.argv[1])
    print(json.dumps({f"SM{chip}": inspect(folder, chip) for chip in CHIPS}, indent=2))
