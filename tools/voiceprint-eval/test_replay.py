"""只用合成向量和临时文件，验证本卡容易出错的分母、分组和缓存键。"""
import base64
import struct
import tempfile
import unittest
from pathlib import Path

import numpy as np

from features import aligned_offsets, phone_window, windows
from replay import Matcher, banks_for, predict
from snapshot import collect_labels


def axis(i):
    v = np.zeros(192, dtype="f")
    v[i] = 1
    return v


def row(i, start, end, tag="0"):
    return dict(id=i, startAt=start, endAt=end, speakerTag=tag)


def matcher():
    return Matcher({0: [(i, axis(0), 10000, "mic") for i in range(3)]}, [], False)


class ReplayTest(unittest.TestCase):
    def test_cache_endianness_and_missing_vector(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "window"
            path.write_bytes(struct.pack(">iqB", 1, 1500, 1) + axis(3).astype(">f4").tobytes())
            np.testing.assert_array_equal(phone_window(path), axis(3))
            path.write_bytes(struct.pack(">iqB", 1, 1000, 0))
            self.assertIsNone(phone_window(path))

    def test_vote_duration(self):
        bounds = [(0, 3000), (3000, 6000)]
        features = {bounds[0]: axis(0), bounds[1]: None}
        lines = [row(1, 0, 4000), row(2, 0, 4100), row(3, 2100, 4000)]
        self.assertEqual(predict(lines, bounds, features, matcher(), (False, False, False)),
                         {1: True, 2: False, 3: False})
        self.assertEqual(predict(lines, bounds, features, matcher(), (False, True, False)),
                         {1: True, 2: True, 3: False})

    def test_group_rejects_mixed_speakers(self):
        lines = [row(i, i * 3000, (i + 1) * 3000) for i in range(4)]
        bounds = windows(dict(startAt=0, endAt=12000), lines)
        features = dict(zip(bounds, [axis(0)] * 3 + [axis(1)]))
        self.assertEqual(predict(lines, bounds, features, matcher(), (True, False, False)),
                         {0: True, 1: True, 2: True, 3: False})
        features[bounds[-1]] = None
        self.assertTrue(all(predict(lines, bounds, features, matcher(), (True, False, False)).values()))
        balanced = dict(zip(bounds, [axis(0), axis(0), axis(1), axis(1)]))
        self.assertEqual(predict(lines, bounds, balanced, matcher(), (True, False, False)),
                         {0: True, 1: True, 2: False, 3: False})

    def test_reencoded_audio_requires_one_offset_for_every_line(self):
        lines = [dict(row(1, 2000, 3000), text="abcdefgh"),
                 dict(row(2, 4000, 5000), text="ijklmnop")]
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "cues.srt"
            path.write_text("1\n00:00:03,000 --> 00:00:04,000\nA：Abcdefgh.\n\n"
                            "2\n00:00:05,000 --> 00:00:06,000\nA：Ijklmnop.\n")
            self.assertEqual(aligned_offsets(path, {4: lines}), {4: 1000})
            lines[1]["endAt"] += 1
            self.assertEqual(aligned_offsets(path, {4: lines}), {})

    def test_cohort_reuses_existing_cosines(self):
        others = [(i + 10, axis(1), 10000, "mic") for i in range(5)]
        bank = matcher().bank
        bank[1] = others
        normed = Matcher(bank, others, True)
        # 低于原始门槛的窗，仍须领先他人且超过参照分布。
        v = 0.4 * axis(0) + np.sqrt(0.84) * axis(2)
        self.assertFalse(Matcher(bank, others, False).owner(v))
        self.assertTrue(normed.owner(v))
        self.assertFalse(normed.owner(axis(1)))
        self.assertEqual(normed.cosines, 2 * 8)

    def test_bank_excludes_same_segment_and_review_vectors(self):
        samples = [dict(id=i, source="enroll", vector={"blob": base64.b64encode(axis(0).tobytes())},
                        personId=0, durationMillis=10000, segmentId=None) for i in range(6)]
        samples[3].update(source="line", segmentId=9)
        samples[4].update(source="line-review")
        samples[5].update(source="auto")
        bank, _ = banks_for(dict(id=9, sourceId="mic"), {}, samples)
        self.assertEqual([r[0] for r in bank[0]], [0, 1, 2])

    def test_unknown_manual_lock_and_review(self):
        line = dict(row(1, 0, 2500), speakerManual=True, speakerPersonId=None)
        sample = dict(source="line-review", sourceLineId=1, groupKey="tag:0", segmentId=8, personId=0)
        self.assertEqual(collect_labels({8: [line]}, [], set()), {})
        self.assertEqual(collect_labels({8: [line]}, [sample], set()), {1: True})
        self.assertEqual(collect_labels({8: [line]}, [sample], {(8, "tag:0")}), {})


if __name__ == "__main__":
    unittest.main()
