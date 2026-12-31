# SPDX-License-Identifier: AGPL-3.0-only
import csv
import os
import runpy
import shutil
import subprocess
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


PROCESSOR = os.environ.get("TRACE_PROCESSOR") or shutil.which("trace_processor_shell")


@unittest.skipUnless(PROCESSOR, "set TRACE_PROCESSOR to a local Perfetto v60 binary")
class FramePresentationTest(unittest.TestCase):
    def steady(self, frames, latches="(0,NULL)"):
        # Feed (frame ID, queued ms, presented ms) into the real Perfetto
        # query, without requiring an Android device or a captured trace.
        query = Path(__file__).with_name("frame-presentation.sql").read_text(encoding="utf-8")
        query = query.split("WITH windows AS (", 1)[1].split("-- One sessions marker", 1)[0]
        fixture = f"""
            WITH openavm_window(start_ts,end_ts,enough,aligned,lo,hi) AS (
                VALUES (0,35000000000,1,1,3000000000,33000000000)
            ), stats(name,severity,value) AS (VALUES ('unused','info',0)),
            gpu_track(id,scope) AS (VALUES (1,'graphics_frame_event')),
            data(frame_number,queued,shown) AS (VALUES {frames}),
            latches(frame_number,latched) AS (VALUES {latches}),
            frame_slice(layer_name,track_id,frame_number,name,ts,dur) AS (
                SELECT 'SurfaceView org.openavm/',1,frame_number,'Queue',queued*1000000,0 FROM data
                UNION ALL SELECT 'SurfaceView org.openavm/',1,frame_number,
                    'Latch',latched*1000000,0 FROM latches WHERE latched IS NOT NULL
                UNION ALL SELECT 'SurfaceView org.openavm/',1,frame_number,
                    'PresentFenceSignaled',shown*1000000,0 FROM data
            ), windows AS ("""
        output = subprocess.check_output(
            [PROCESSOR, "query", "--no-progress", "--format", "csv", os.devnull, fixture + query],
            text=True,
        )
        return next(row for row in csv.DictReader(output.splitlines()) if row["sample"] == "steady")

    def test_frame_id_span_is_independent_of_presentation_count(self):
        # First queue precedes the sample. Exactly 12 ms is not over 12 ms.
        row = self.steady("(10,3490,3505),(11,3505,3517),(13,3521,3532),(16,3531,3541)")
        self.assertEqual((row["carried"], row["distinct_moments"], row["frame_id_span"]),
                         ("1", "4", "7"))
        self.assertEqual(float(row["present_instants_s"]), round(4 / 27.5, 3))
        self.assertEqual([row[f"id_step_{i}"] for i in (1, 2, 3)], ["1", "1", "1"])
        self.assertEqual((row["max_id_step"], row["gaps_over_12ms"]), ("3", "1"))
        self.assertEqual(float(row["queue_to_present_p50_ms"]), 11.5)
        self.assertEqual(float(row["queue_to_present_p95_ms"]), 14.55)
        self.assertEqual(row["matched_latches"], "0")
        self.assertEqual(row["queue_to_latch_p50_ms"], "[NULL]")

    def test_latch_requires_one_ordered_event_without_filtering_presentations(self):
        frames = "(4,3501,3510),(5,3511,3520),(6,3521,3530),(7,3531,3540),(8,3541,3550)"
        row = self.steady(frames, "(4,3504),(5,3512),(5,3513),(6,3520),(7,3541),(9,3556)")
        self.assertEqual(row["distinct_moments"], "5")
        self.assertEqual(row["present_instants_s"], self.steady(frames)["present_instants_s"])
        self.assertEqual(row["matched_latches"], "1")
        self.assertEqual(float(row["queue_to_latch_p50_ms"]), 3.0)
        self.assertEqual(float(row["latch_to_present_p50_ms"]), 6.0)

    def test_ambiguous_ids_cannot_claim_continuity(self):
        for frames in ("(4,3501,3510),(5,3502,3510)", "(4,3501,3510),(3,3511,3520)",
                       "(4,3501,3510),(4,3502,3510)", "(4,3501,3510),(5,3521,3520)"):
            with self.subTest(frames=frames):
                row = self.steady(frames)
                self.assertEqual(row["frame_id_span"], "[NULL]")
                self.assertEqual(row["id_step_1"], "[NULL]")
                self.assertEqual(row["queue_to_present_p50_ms"], "[NULL]")


if __name__ == "__main__":
    unittest.main()
