"""在临时目录用小样本验证打包、安卓同源还原器及异常保护。"""
import hashlib
import json
from pathlib import Path
import struct
import subprocess
import tempfile
import unittest
import zlib

from pack import SOCS, build


class Tests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.root = Path(cls.tmp.name)
        src = Path(__file__).resolve().parent
        subprocess.run(["javac", "--release", "11", "-d", cls.root,
                        src.parents[2] / "app/src/main/java/app/resound/envsound/EnvRestore.java", src / "EnvCandidate.java"], check=True)
        specs = {}
        cls.original = {}
        for chip in SOCS:
            name = f"SM{chip}"
            data = b"a" * 256 + bytes([chip % 256]) * 256 + b"b" * 256 + b"a" * 256
            cls.original[chip] = data
            f = cls.root / f"{name}.bin"
            f.write_bytes(data)
            specs[name] = dict(file=f.name, bytes=len(data), sha256=hashlib.sha256(data).hexdigest())
        k = cls.root / "kirin.onnx"
        cls.original[0] = b"abc" + b"b" * 256 + b"a" * 256 + b"end"
        k.write_bytes(cls.original[0])
        k.with_suffix(".ranges.json").write_text(json.dumps([[3, 512]]))
        cls.manifest = build(cls.root, specs, cls.root, k)
        cls.part = (cls.root / "SM8650.part").read_bytes()

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def run_java(self, cls, *args):
        return subprocess.run(["java", "-Xmx24m", "-cp", self.root, cls, *args],
                              capture_output=True, text=True, timeout=15)

    def restore(self, chip, part, ok=False, pinned=None):
        payload = self.root / "test.part"
        payload.write_bytes(part)
        out = self.root / "out"
        out.write_bytes(b"previous")
        r = self.run_java("app.resound.envsound.EnvRestore", str(chip), self.root / "env.pool", payload,
                          self.manifest["base"]["sha256"],
                          pinned or hashlib.sha256(part).hexdigest(), out)
        self.assertEqual(r.returncode == 0, ok, r.stderr)
        self.assertEqual(out.read_bytes(), self.original[chip] if ok else b"previous")
        self.assertEqual(list(self.root.glob("env-*.tmp")), [])

    def test_match(self):
        for chip in SOCS:
            self.assertEqual(self.run_java("EnvCandidate", f"sm{chip}", "qcom").stdout.strip(), f"SM{chip}")
        for model, board, want in [("Kirin 9010", "", "kirin-nnapi"), ("", "HiSilicon", "kirin-nnapi"),
                                   ("", "卓易通", "kirin-nnapi"), ("SM9999", "Honor", "cpu"),
                                   ("", "HUAWEI", "cpu"), ("MT6893", "", "cpu")]:
            self.assertEqual(self.run_java("EnvCandidate", model, board).stdout.strip(), want)

    def test_round_trip(self):
        for chip in (*SOCS, 0):
            name = f"SM{chip}" if chip else "kirin-nnapi"
            self.restore(chip, (self.root / f"{name}.part").read_bytes(), True)

    def test_wrong_chip_or_digest(self):
        self.restore(8450, self.part)
        self.restore(8650, self.part, pinned="0"*64)
        for offset in (0, 24, 56):
            data = bytearray(self.part)
            data[offset] ^= 1
            self.restore(8650, data)

    def test_size_and_index_bounds(self):
        for offset in (12, 16, 20):
            data = bytearray(self.part)
            struct.pack_into(">I", data, offset, 0x7fffffff)
            self.restore(8650, data)
        count = struct.unpack_from(">I", self.part, 20)[0]
        for offset in (0, 4 * count):
            body = bytearray(zlib.decompress(self.part[88:]))
            struct.pack_into(">I", body, offset, 0x7fffffff)
            self.restore(8650, self.part[:88] + zlib.compress(body))

    def test_truncation_and_trailing_bytes(self):
        self.restore(8650, self.part[:-1])
        self.restore(8650, self.part + b"bad")
        self.restore(8650, self.part[:88] + zlib.compress(zlib.decompress(self.part[88:]) + b"x"))


if __name__ == "__main__":
    unittest.main()
