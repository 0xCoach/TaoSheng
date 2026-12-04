"""监护启动本脚本的评测 JVM。每行是一个阶段，截止时间按真实经过时间计算。"""
import os
from pathlib import Path
from queue import Empty, Queue
import shutil
import signal
import subprocess
import sys
from threading import Thread


def monitor(directory, timeout, jcmd):
    parent = os.getppid()
    if parent <= 1:
        return
    phases = Queue()

    def read_phases():
        for line in sys.stdin:
            phases.put(line.strip())
        phases.put(None)

    Thread(target=read_phases, daemon=True).start()
    phase = phases.get()
    while phase is not None:
        try:
            phase = phases.get(timeout=timeout)
        except Empty:
            break
    if phase is None or os.getppid() != parent:
        return

    try:
        with (directory / "timeout-stacks.txt").open("w") as dump:
            print(f"{phase} 超过 {timeout} 秒，测试进程 {parent}", file=dump, flush=True)
            try:
                subprocess.run([jcmd, str(parent), "Thread.print"], stdout=dump,
                               stderr=dump, timeout=5, check=True)
            except (OSError, subprocess.SubprocessError) as error:
                print(error, file=dump, flush=True)
                # JVM 无法到达安全点时，macOS 仍可从进程外采集线程栈。
                if shutil.which("sample"):
                    subprocess.run(["sample", str(parent), "1", "-file", str(directory / "timeout-sample.txt")],
                                   stdout=dump, stderr=dump, timeout=6)
    finally:
        if os.getppid() == parent:
            os.kill(parent, signal.SIGKILL)


if __name__ == "__main__":
    os.umask(0o077)
    monitor(Path(sys.argv[1]), int(sys.argv[2]), sys.argv[3])
