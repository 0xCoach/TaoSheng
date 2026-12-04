"""模拟无应答的 jcmd，不附加或结束真实进程。"""
from pathlib import Path
from queue import Empty
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import watchdog


class WatchdogTest(unittest.TestCase):
    def test_three_native_samples_precede_invasive_fallback(self):
        calls = []

        def run(command, **kwargs):
            if "Thread.print" in command:
                calls.append("Thread.print")
                raise subprocess.TimeoutExpired(command, kwargs["timeout"])
            calls.append("dump" if "JFR.dump" in command else Path(command[0]).name)

        with tempfile.TemporaryDirectory() as name:
            directory = Path(name)
            (directory / "jhsdb").touch()
            with (patch.object(watchdog, "Thread"), patch.object(watchdog, "Queue") as phases,
                  patch.object(watchdog.os, "getppid", return_value=42),
                  patch.object(watchdog.shutil, "which", return_value="sample"),
                  patch.object(watchdog.subprocess, "run", side_effect=run),
                  patch.object(watchdog.time, "sleep") as sleep, patch.object(watchdog.os, "kill") as kill):
                phases.return_value.get.side_effect = Empty()
                watchdog.monitor(directory, 2, str(directory / "jcmd"))
                kill.assert_called_once_with(42, watchdog.signal.SIGKILL)
                self.assertTrue(all(call.args[0] >= 3 for call in sleep.call_args_list))
                self.assertEqual(4, sleep.call_count)
        self.assertEqual(["dump"] + ["Thread.print", "sample"] * 3 + ["jhsdb"] * 3, calls)
