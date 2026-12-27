"""检查涛声 APK 的 DEX 方法大小。只处理本地构建的标准 DEX 文件。"""
import argparse
import re
import struct
import zipfile

# ART 部分编译路径对超大方法有限制。此处用保守预警线，不代表越线就会崩溃。
LIMIT = 16383


def methods(data):
    def uint(offset):
        return struct.unpack_from("<I", data, offset)[0]

    def uleb():
        nonlocal pos
        value = 0
        for shift in range(0, 35, 7):
            byte = data[pos]
            pos += 1
            value |= (byte & 127) << shift
            if byte < 128:
                return value
        raise ValueError("无效的 ULEB128")

    def string(index):
        start = uint(strings + 4 * index)
        while data[start] >= 128:  # 跳过 UTF-16 长度
            start += 1
        start += 1
        return data[start:data.index(b"\0", start)].decode("utf8", "replace")

    if data[:4] != b"dex\n" or uint(36) != 112:
        raise ValueError("无法识别的 DEX 头")
    strings, types, method_ids = uint(60), uint(68), uint(92)
    class_count, classes = uint(96), uint(100)
    for offset in range(classes, classes + class_count * 32, 32):
        owner = string(uint(types + 4 * uint(offset)))
        pos = uint(offset + 24)
        if not pos or not owner.startswith("Lapp/resound/"):
            continue
        static, instance, direct, virtual = uleb(), uleb(), uleb(), uleb()
        for _ in range(static + instance):
            uleb()  # field_idx_diff
            uleb()  # access_flags
        for count in (direct, virtual):
            index = 0
            for _ in range(count):
                index += uleb()
                uleb()  # access_flags
                code = uleb()
                if code:
                    # code_item.insns_size 的单位为 16 位指令单元。
                    yield uint(code + 12), owner, string(uint(method_ids + 8 * index + 4))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk")
    args = parser.parse_args()
    largest = 0
    with zipfile.ZipFile(args.apk) as apk:
        for path in apk.namelist():
            if re.fullmatch(r"classes\d*\.dex", path):
                for size, owner, name in methods(apk.read(path)):
                    largest = max(largest, size)
                    if size >= LIMIT:
                        print(size, owner, name)
    if not largest:
        raise SystemExit("没有找到涛声代码，请检查包名或混淆设置")
    print(f"最大方法 {largest} 个指令单元，预警线 {LIMIT}")
    return int(largest >= LIMIT)


if __name__ == "__main__":
    raise SystemExit(main())
