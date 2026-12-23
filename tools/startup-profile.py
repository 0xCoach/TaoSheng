#!/usr/bin/env python3
"""按手机真实使用生成 app/src/main/baseline-prof.txt。

先导出（只含类名和方法名，不含任何内容）：
  adb shell pm dump-profiles --dump-classes-and-methods app.resound
  adb shell cat /data/misc/profman/app.resound-primary.prof.txt > 使用画像.txt
再运行：python3 tools/startup-profile.py 使用画像.txt

启动时用到或经常用到的类整类写入，连同它的内部类和 lambda；编译器给 lambda 的编号每次会变，不逐个写。
"""
import os
import re
import sys

LIBRARIES = ("kotlinx/serialization/", "kotlinx/datetime/", "io/ktor/", "okhttp3/", "okio/",
             "androidx/room/", "androidx/sqlite/", "androidx/work/")
ROOTS = ("app/src/main/java", "shared/src", "devices/src")


def packages():
    found = set()
    for root in ROOTS:
        for folder, _, files in os.walk(root):
            if "/test" in folder.lower() or "Test" in folder:
                continue
            for name in files:
                if name.endswith((".kt", ".java")):
                    match = re.search(r"^package\s+([\w.]+)", open(os.path.join(folder, name), encoding="utf-8").read(), re.M)
                    if match:
                        found.add(match[1].replace(".", "/"))
    return found


def main(dump):
    ours, classes = packages(), set()
    for line in open(dump, encoding="utf-8"):
        match = re.match(r"([HSP]*)L([^;]+);->", line)
        if not match or not set(match[1]) & {"H", "S"}:
            continue
        name = re.sub(r"\$.*$", "", match[2])
        if name.rsplit("/", 1)[0] in ours or name.startswith(LIBRARIES):
            classes.add(name)
    with open("app/src/main/baseline-prof.txt", "w", encoding="utf-8") as out:
        out.write("# 由 tools/startup-profile.py 生成\n")
        for name in sorted(classes):
            out.write(f"HSPL{name};->**(**)**\nHSPL{name}$**;->**(**)**\n")
    print(len(classes), "个类")


main(sys.argv[1])
