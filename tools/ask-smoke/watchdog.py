"""监护启动本脚本的评测 JVM。每行是一个阶段，截止时间按真实经过时间计算。"""
import os
from pathlib import Path
from queue import Empty, Queue
import shutil
import signal
import subprocess
import sys
import time
from threading import Thread


def monitor(directory, timeout, jcmd):
    parent = os.getppid()
    if parent <= 1:
        return
    phases = Queue()

    def read_phases():
        for line in sys.stdin:
            phases.put((line.strip(), time.monotonic()))
        phases.put(None)

    Thread(target=read_phases, daemon=True).start()
    pid = str(parent)
    attach = [jcmd, "-J-Dsun.tools.attach.attachTimeout=20000", pid]
    last_checkpoint = None
    current = ("等待首个阶段", time.monotonic())
    while current is not None:
        phase, started = current
        # JVM 卡在安全点时 JFR.dump 本身也会失去响应。趁还能应答保留最近的完整文件。
        # 由外部进程写，题目照常执行，截止仍从收到阶段消息的时刻起算。
        now = time.monotonic()
        if (timeout >= 15 and now - started < 5 and os.getppid() == parent and
                (last_checkpoint is None or now - last_checkpoint >= 15)):
            last_checkpoint = now
            pending = directory / "checkpoint-pending.jfr"
            try:
                subprocess.run([*attach, "JFR.dump", "name=ask-smoke", f'filename="{pending}"'],
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=5, check=True)
                if pending.is_file() and pending.stat().st_size:
                    pending.replace(directory / "last-phase.jfr")
            except (OSError, subprocess.SubprocessError):
                pass
        try:
            current = phases.get(timeout=max(0, started + timeout - time.monotonic()))
        except Empty:
            break
    if current is None or os.getppid() != parent:
        return

    try:
        with (directory / "timeout-stacks.txt").open("w") as dump:
            print(f"{phase} 超过 {timeout} 秒，测试进程 {parent}", file=dump, flush=True)

            def capture(command, seconds):
                try:
                    subprocess.run(command, stdout=dump, stderr=dump, timeout=seconds, check=True)
                    return True
                except (OSError, subprocess.SubprocessError) as error:
                    print(error, file=dump, flush=True)
                    return False

            capture([*attach, "JFR.dump", "name=ask-smoke",
                     f'filename="{directory / "timeout.jfr"}"'], 30)
            missed = []
            for index in range(1, 4):
                if index > 1:
                    time.sleep(3)
                if os.getppid() != parent:
                    return
                print(f"线程栈 {index}/3  {time.strftime('%Y-%m-%d %H:%M:%S')}", file=dump, flush=True)
                if capture([*attach, "Thread.print", "-l"], 30):
                    continue
                missed.append(index)
                if os.getppid() == parent and shutil.which("sample"):
                    capture(["sample", pid, "1", "-file", str(directory / f"timeout-sample-{index}.txt")], 8)
            # SA 会暂停目标。先收齐三轮非侵入快照，再补 Java 栈，避免首次 SA 超时丢掉后续采样。
            debugger = Path(jcmd).with_name("jhsdb")
            for attempt, index in enumerate(missed):
                if attempt:
                    time.sleep(3)
                if os.getppid() != parent or not debugger.is_file():
                    break
                print(f"补取 SA 栈（对应失败轮次 {index}）  {time.strftime('%Y-%m-%d %H:%M:%S')}",
                      file=dump, flush=True)
                capture([debugger, "jstack", "--pid", pid], 45)
    finally:
        if os.getppid() == parent:
            os.kill(parent, signal.SIGKILL)


if __name__ == "__main__":
    os.umask(0o077)
    monitor(Path(sys.argv[1]), int(sys.argv[2]), sys.argv[3])
