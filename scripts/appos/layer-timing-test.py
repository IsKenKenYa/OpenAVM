# SPDX-License-Identifier: AGPL-3.0-only
import runpy
import unittest
from pathlib import Path

summarize = runpy.run_path(str(Path(__file__).with_name("layer-timing.py")))["summarize"]


class LayerTimingTest(unittest.TestCase):
    def test_144hz_rolling_history_excludes_old_pending_and_duplicates(self):
        rows = ["SAMPLE 0 0.9", "8333333", "1 1 1"]
        # First frame already shown. Each dump adds 36 frames to a 63-slot window.
        for i in range(1, 5):
            rows.extend([f"SAMPLE {i} {1 + (i - 1) / 4}", "6944444", "0 0 0",
                         "0 9223372036854775807 0"])
            for frame in range(max(0, i * 36 - 62), i * 36 + 1):
                t = 1 + frame * 6_944_444
                rows.append(f"0 {t} {t}")
        report = summarize(rows + ["END 2"])
        self.assertEqual(report["observed_per_second"], 144)
        self.assertEqual(report["present_ms"]["p99"], 6.944)
        self.assertEqual(report["reported_hz_samples"], {144.0: 4})
        self.assertEqual(report["nonoverlapping_samples"], [])

    def test_lost_history_and_missing_ready_are_explicit(self):
        report = summarize(["SWIPE 0 0", "10 30 20", "SWIPE 1 1", "0 40 -1",
                            "0 50 0", "SWIPE 2 2", "0 50 0", "END 3"])
        self.assertEqual(report["nonoverlapping_samples"], [1])
        self.assertEqual(report["observed_presentations"], 2)
        self.assertIsNone(report["ready_ms"])

    def test_rejects_empty_truncated_and_spliced_recordings(self):
        sample = ["SAMPLE 0 0", "1 2 3", "SAMPLE 1 1"]
        for lines in (sample, sample + ["END 0"], sample + ["END 2"] + sample,
                      sample + ["SAMPLE 3 2", "END 3"], ["SAMPLE 0 0", "SAMPLE 1 1", "END 2"]):
            with self.assertRaises(ValueError):
                summarize(lines)


if __name__ == "__main__":
    unittest.main()
