# SPDX-License-Identifier: AGPL-3.0-only
import csv
import json
import os
import runpy
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
summarize = runpy.run_path(str(HERE / "layer-timing.py"))["summarize"]
REPORT = runpy.run_path(str(HERE / "frame-report.py"))

POLL_TS = [
    3_000_000_005, 3_400_000_005, 4_000_000_005, 8_000_000_005, 13_000_000_005,
    18_000_000_005, 23_000_000_005, 28_000_000_005, 33_000_000_005, 34_900_000_005,
]
METRIC_STEPS = {
    "sessions": 1, "compose_posts": 2, "native_swaps": 2,
    "gl_read_bytes": 1024, "ahb_read_bytes": 2048, "display_reads": 1,
    "ahb_cpu_rgba": 1, "ahb_cpu_565": 0, "ahb_cpu_fallbacks": 0, "ahb_import_fails": 0,
    "vk_staged_bytes": 4096, "gl_to_vk_bytes": 512, "vk_to_gl_bytes": 256,
}


def union(selects):
    return " UNION ALL ".join(selects)


def default_frames():
    rows = []
    for index in range(100):
        frame_number = index + 1
        queued = 3_600_000_000 + index * 6_944_444
        shown = queued + 8_000_000
        rows.append(("SurfaceView org.openavm/", frame_number, "Queue", queued, 0))
        rows.append(("SurfaceView org.openavm/", frame_number, "PresentFenceSignaled", shown, 0))
    return rows


def build_fixture(*, start=0, end=40_000_000_000,
                  metadata=(("tracing_started_ns", 5), ("tracing_disabled_ns", 35_000_000_005)),
                  poll_ts=None, frames=None, modes=None, regress=None, omit=()):
    poll_ts = POLL_TS if poll_ts is None else poll_ts
    frames = default_frames() if frames is None else frames
    modes = [("host_vote_hz", 3_500_000_005, 144), ("app_hz", 3_500_000_005, 120)] if modes is None else modes
    track_names = ["sessions"] + [name for name in METRIC_STEPS if name != "sessions" and name not in omit]
    track_names += [name for name, _, _ in modes if name not in track_names]
    track_ids = {name: index for index, name in enumerate(track_names, 1)}
    track_selects = [
        f"SELECT {track_ids[name]} AS id, 'OpenAVM.{name}' AS name, 10 AS upid" for name in track_names
    ]
    counters = []
    for j, ts in enumerate(poll_ts):
        for name, step in METRIC_STEPS.items():
            if name in omit:
                continue
            value = 0 if regress == name and j == 3 else j * step
            counters.append((track_ids[name], ts, value))
    for name, ts, value in modes:
        counters.append((track_ids[name], ts, value))
    frame_selects = [
        f"SELECT '{layer}' AS layer_name, 1 AS track_id, {number} AS frame_number, "
        f"'{event}' AS name, {ts} AS ts, {dur} AS dur"
        for layer, number, event, ts, dur in frames
    ] or ["SELECT 'none' AS layer_name, 1 AS track_id, 0 AS frame_number, 'Queue' AS name, 0 AS ts, 0 AS dur WHERE 0"]
    counter_selects = [
        f"SELECT {index} AS id, {ts} AS ts, {track_id} AS track_id, {value} AS value"
        for index, (track_id, ts, value) in enumerate(counters, 1)
    ]
    meta_selects = [f"SELECT '{name}' AS name, {value} AS int_value" for name, value in metadata]
    meta_selects = meta_selects or ["SELECT 'unused' AS name, 0 AS int_value WHERE 0"]
    return "\n".join([
        "DROP VIEW metadata;",
        "CREATE PERFETTO TABLE metadata AS " + union(meta_selects) + ";",
        "DROP VIEW trace_bounds;",
        f"CREATE PERFETTO TABLE trace_bounds AS SELECT {start} AS start_ts, {end} AS end_ts;",
        "DROP VIEW stats;",
        "CREATE PERFETTO TABLE stats AS SELECT 'unused' AS name, 'info' AS severity, 0 AS value;",
        "DROP TABLE gpu_track;",
        "CREATE PERFETTO TABLE gpu_track AS SELECT 1 AS id, 'graphics_frame_event' AS scope;",
        "DROP VIEW frame_slice;",
        "CREATE PERFETTO TABLE frame_slice AS " + union(frame_selects) + ";",
        "DROP TABLE process_counter_track;",
        "CREATE PERFETTO TABLE process_counter_track AS " + union(track_selects) + ";",
        "DROP VIEW counter;",
        "CREATE PERFETTO TABLE counter AS " + union(counter_selects) + ";",
    ]) + "\n"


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
        self.assertEqual(report["pending_rows"], 4)
        self.assertEqual(report["status"], "ok")

    def test_lost_history_and_missing_ready_are_explicit(self):
        report = summarize(["SWIPE 0 0", "10 30 20", "SWIPE 1 1", "0 40 -1",
                            "0 50 0", "SWIPE 2 2", "0 50 0", "END 3"])
        self.assertEqual(report["nonoverlapping_samples"], [1])
        self.assertEqual(report["observed_presentations"], 2)
        self.assertIsNone(report["ready_ms"])
        self.assertEqual(report["status"], "incomplete")
        self.assertIn("lost_history", report["reasons"])
        self.assertIn("missing_ready", report["reasons"])

    def test_duplicate_pending_and_short_sample_are_counted(self):
        report = summarize(["SAMPLE 0 0", "0 10 5", "SAMPLE 1 1", "0 20 5", "0 20 6",
                            "0 9223372036854775807 0", "END 2"])
        self.assertEqual(report["duplicate_rows"], 1)
        self.assertEqual(report["pending_rows"], 1)
        self.assertEqual(report["status"], "incomplete")
        self.assertIn("short_sample", report["reasons"])
        self.assertIn("duplicate_rows", report["reasons"])

    def test_rejects_empty_truncated_and_spliced_recordings(self):
        sample = ["SAMPLE 0 0", "1 2 3", "SAMPLE 1 1"]
        for lines in (sample, sample + ["END 0"], sample + ["END 2"] + sample,
                      sample + ["SAMPLE 3 2", "END 3"], ["SAMPLE 0 0", "SAMPLE 1 1", "END 2"]):
            with self.assertRaises(ValueError):
                summarize(lines)


PROCESSOR = os.environ.get("TRACE_PROCESSOR") or shutil.which("trace_processor_shell")


@unittest.skipUnless(PROCESSOR, "set TRACE_PROCESSOR to a local Perfetto v59/v60 binary")
class FramePresentationTest(unittest.TestCase):
    def steady(self, frames, latches="(0,NULL)"):
        # Feed (frame ID, queued ms, presented ms) into the real Perfetto
        # query, without requiring an Android device or a captured trace.
        query = HERE.joinpath("frame-presentation.sql").read_text(encoding="utf-8")
        query = query.split("WITH windows AS (", 1)[1].split("-- One sessions marker", 1)[0]
        fixture = f"""
            WITH openavm_window(start_ts,end_ts,enough,aligned,lo,hi,time_base) AS (
                VALUES (0,35000000000,1,1,3000000000,33000000000,'fixture')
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

    def report(self, fixture, phases=()):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "fixture.sql"
            path.write_text(fixture, encoding="utf-8")
            return REPORT["trace_report"](os.devnull, processor=PROCESSOR, phases=phases, fixture=path)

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
        self.assertEqual(row["reason"], "ok")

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

    def test_refresh_samples_do_not_leak_across_phases(self):
        report = self.report(build_fixture(modes=[
            ("host_vote_hz", 1_000_000_000, 144), ("app_hz", 2_000_000_000, 144),
            ("app_hz", 6_000_000_000, 60), ("app_hz", 12_000_000_000, 120),
        ]))
        rows = {row["sample"]: row for row in report["presentation"]}
        self.assertEqual(rows["steady"]["request_hz"], "unknown")
        self.assertEqual(rows["steady"]["actual_hz"], "60,120")
        self.assertEqual(rows["stop"]["actual_hz"], "unknown")

    def test_single_command_table_and_phase_counter_deltas(self):
        report = self.report(build_fixture(), phases=[("animation", 3.5, 4.5)])
        self.assertEqual(report["time_base"], "metadata")
        rows = {row["sample"]: row for row in report["presentation"]}
        steady = rows["steady"]
        self.assertEqual((steady["route"], steady["reason"], steady["request_hz"], steady["actual_hz"]),
                         ("guest", "ok", 144, 120))
        self.assertEqual((steady["guest_submit"], steady["host_recv"], steady["swaps"], steady["presented"]),
                         (10, 100, 10, 100))
        self.assertEqual(steady["seconds"], 27.5)
        self.assertEqual(float(steady["present_s"]), round(100 / 27.5, 3))
        self.assertEqual((float(steady["p50_ms"]), float(steady["p95_ms"]), float(steady["p99_ms"])),
                         (6.944, 6.944, 6.944))
        self.assertEqual(rows["desktop"]["seconds"], 30.0)
        self.assertEqual(rows["cold_start"]["reason"], "no_frames")
        self.assertEqual(rows["animation"]["reason"], "ok")
        self.assertEqual(rows["animation"]["guest_submit"], 0)
        keys = {row["sample"]: row for row in report["key_counters"]}
        self.assertEqual(keys["steady"]["gl_read_bytes"], 5120)
        self.assertEqual(keys["steady"]["ahb_read_bytes"], 10240)
        self.assertEqual(keys["steady"]["display_reads"], 5)
        self.assertEqual(keys["steady"]["vk_staged_bytes"], 20480)
        self.assertEqual(keys["steady"]["gl_to_vk_bytes"], 2560)
        self.assertEqual(keys["steady"]["vk_to_gl_bytes"], 1280)
        self.assertEqual(keys["cold_start"]["gl_read_bytes"], 1024)
        self.assertEqual(keys["stop"]["display_reads"], 1)
        self.assertEqual(keys["animation"]["sessions"], 0)
        self.assertEqual(keys["steady"]["unknown"], [])

    def test_cli_prints_one_table_with_required_columns(self):
        with tempfile.TemporaryDirectory() as work:
            fixture = Path(work) / "fixture.sql"
            fixture.write_text(build_fixture(), encoding="utf-8")
            output = subprocess.check_output([
                sys.executable, str(HERE / "frame-report.py"), "trace", os.devnull,
                "--processor", PROCESSOR, "--fixture", str(fixture),
                "--phase", "animation=3.5:4.5",
            ], text=True)
        header = next(line for line in output.splitlines() if line.startswith("sample"))
        for column in ("request_hz", "actual_hz", "guest_submit", "host_recv", "swaps",
                       "presented", "present_s", "p50_ms", "p95_ms", "p99_ms", "seconds", "reason"):
            self.assertIn(column, header)
        steady = next(line for line in output.splitlines() if line.startswith("steady"))
        for value in ("144", "120", "10", "100", "3.636", "6.944", "27.5", "ok"):
            self.assertIn(value, steady)
        self.assertIn("gl_read_bytes", output)
        self.assertIn("5120", output)

    def test_duplicate_unpaired_and_layer_change_reasons(self):
        duplicate = default_frames()
        duplicate.append(duplicate[1])
        report = self.report(build_fixture(frames=duplicate))
        steady = next(row for row in report["presentation"] if row["sample"] == "steady")
        self.assertEqual(steady["reason"], "duplicate_presents")
        self.assertIsNone(steady["present_s"])
        self.assertEqual(steady["counts"]["repeated_presents"], 1)

        duplicate_queue = default_frames() + [default_frames()[0]]
        report = self.report(build_fixture(frames=duplicate_queue))
        steady = next(row for row in report["presentation"] if row["sample"] == "steady")
        self.assertEqual(steady["reason"], "duplicate_queues")
        self.assertEqual(steady["counts"]["repeated_queues"], 1)

        unpaired = default_frames() + [
            ("SurfaceView org.openavm/", 999, "PresentFenceSignaled", 4_000_000_000, 0)
        ]
        report = self.report(build_fixture(frames=unpaired))
        steady = next(row for row in report["presentation"] if row["sample"] == "steady")
        self.assertEqual(steady["reason"], "unpaired")
        self.assertEqual(steady["counts"]["unpaired"], 1)
        self.assertIsNone(steady["present_s"])

        changed = [
            ("SurfaceView org.openavm/first", 1, "Queue", 3_100_000_000, 0),
            ("SurfaceView org.openavm/first", 1, "PresentFenceSignaled", 3_200_000_000, 0),
            ("SurfaceView org.openavm/second", 2, "Queue", 3_600_000_000, 0),
            ("SurfaceView org.openavm/second", 2, "PresentFenceSignaled", 3_700_000_000, 0),
        ]
        report = self.report(build_fixture(frames=changed))
        steady = next(row for row in report["presentation"] if row["sample"] == "steady")
        self.assertEqual(steady["reason"], "layer_changed")
        self.assertIsNone(steady["present_s"])
        self.assertEqual(steady["trace"]["layers"], "SurfaceView org.openavm/second")

    def test_custom_phases_clamp_to_capture_and_numeric_names_stay_strings(self):
        report = self.report(build_fixture(), phases=[
            ("late", 30.0, 100.0), ("after", 40.0, 50.0), ("123", 3.5, 4.5)])
        rows = {row["sample"]: row for row in report["presentation"]}
        self.assertEqual(rows["late"]["seconds"], 5.0)
        self.assertIsNone(rows["after"]["seconds"])
        self.assertEqual(rows["after"]["reason"], "empty_window")
        self.assertIn("123", rows)
        self.assertIsInstance(rows["123"]["sample"], str)
        keys = {row["sample"]: row for row in report["key_counters"]}
        self.assertEqual(keys["late"]["seconds"], 5.0)
        self.assertIsNone(keys["after"]["seconds"])
        self.assertTrue(any("empty_window" in item for item in keys["after"]["unknown"]))

    def test_layer_change_reason_applies_to_custom_phases(self):
        frames = [
            ("SurfaceView org.openavm/desktop", 1, "Queue", 4_000_000_000, 0),
            ("SurfaceView org.openavm/desktop", 1, "PresentFenceSignaled", 4_100_000_000, 0),
            ("SurfaceView org.openavm/other", 2, "Queue", 34_000_000_000, 0),
            ("SurfaceView org.openavm/other", 2, "PresentFenceSignaled", 34_100_000_000, 0),
        ]
        report = self.report(build_fixture(frames=frames), phases=[("late", 33.5, 35.0)])
        rows = {row["sample"]: row for row in report["presentation"]}
        self.assertEqual(rows["late"]["reason"], "layer_changed")
        self.assertIsNone(rows["late"]["present_s"])
        self.assertEqual(rows["late"]["layers"], "SurfaceView org.openavm/other")

    def test_short_trace_and_trace_bounds_fallback_are_explicit(self):
        report = self.report(build_fixture(start=5, end=10_000_000_005, metadata=()))
        self.assertEqual(report["time_base"], "trace_bounds")
        for row in report["presentation"]:
            self.assertEqual(row["reason"], "short_trace")
            self.assertIsNone(row["seconds"])
        for row in report["key_counters"]:
            self.assertIsNone(row["seconds"])
            self.assertTrue(row["unknown"])
            self.assertIn("short_trace", row["unknown"][0])

    def test_metadata_bounds_take_precedence_over_trace_bounds(self):
        # trace_bounds is 40 s (not enough), metadata is the valid 35 s capture.
        report = self.report(build_fixture())
        self.assertEqual(report["time_base"], "metadata")
        steady = next(row for row in report["presentation"] if row["sample"] == "steady")
        self.assertEqual(steady["reason"], "ok")
        self.assertEqual(steady["seconds"], 27.5)

    def test_unknown_counters_and_counter_regression_are_reported(self):
        report = self.report(build_fixture(
            omit=("display_reads", "compose_posts", "native_swaps"), regress="gl_read_bytes"))
        keys = {row["sample"]: row for row in report["key_counters"]}
        steady = keys["steady"]
        self.assertIsNone(steady["display_reads"])
        self.assertIsNone(steady["gl_read_bytes"])
        self.assertIn("display_reads=missing_counter", steady["unknown"])
        self.assertIn("gl_read_bytes=counter_regressed", steady["unknown"])
        self.assertIn("compose_posts=missing_counter", steady["unknown"])
        self.assertIn("native_swaps=missing_counter", steady["unknown"])
        self.assertEqual(steady["ahb_read_bytes"], 10240)
        rows = {row["sample"]: row for row in report["presentation"]}
        self.assertIsNone(rows["steady"]["guest_submit"])
        self.assertIsNone(rows["steady"]["swaps"])

    def test_unsupported_schema_is_rejected(self):
        with tempfile.TemporaryDirectory() as work:
            fixture = Path(work) / "bad.sql"
            fixture.write_text(
                "DROP VIEW frame_slice; CREATE PERFETTO TABLE frame_slice AS "
                "SELECT 1 AS track_id, 1 AS frame_number, 'Queue' AS name, 0 AS ts, 0 AS dur;\n",
                encoding="utf-8",
            )
            with self.assertRaises(REPORT["ReportError"]) as caught:
                REPORT["trace_report"](os.devnull, processor=PROCESSOR, fixture=fixture)
        self.assertIn("frame_slice.layer_name", str(caught.exception))


class CompareReportTest(unittest.TestCase):
    def base(self):
        return {
            "device": "synthetic-device", "apk_sha256": "synthetic-sha256",
            "driver": "synthetic-driver", "resolution": "1000x2000", "quality": "default", "thermal": "warm",
            "requested_hz": 144, "actual_hz": 120, "sustained_new_frames": False, "whole_device": False,
            "sustained_fps": 144.0,
            "metrics": [
                {"name": "offscreen_hwui", "kind": "throughput", "unit": "ops/s", "rounds": [
                    {"round": 1, "order": ["native", "guest"], "native": 100.0, "guest": 60.0},
                    {"round": 2, "order": ["guest", "native"], "native": 98.0, "guest": 58.0},
                    {"round": 3, "order": ["native", "guest"], "native": 102.0, "guest": 62.0}]},
                {"name": "draws", "kind": "duration", "unit": "ms", "rounds": [
                    {"round": 1, "order": ["native", "guest"], "native": 20.0, "guest": 30.0},
                    {"round": 2, "order": ["guest", "native"], "native": 20.4, "guest": 29.4},
                    {"round": 3, "order": ["native", "guest"], "native": 19.6, "guest": 30.6}]},
            ],
        }

    def test_medians_losses_and_unverified_claims(self):
        report = REPORT["compare_report"](self.base())
        throughput, duration = report["metrics"]
        self.assertEqual((throughput["native_median"], throughput["guest_median"]), (100.0, 60.0))
        self.assertAlmostEqual(throughput["loss"], 1 - 60.0 / 100.0, places=9)
        self.assertEqual((duration["native_median"], duration["guest_median"]), (20.0, 30.0))
        self.assertAlmostEqual(duration["loss"], 1 - 20.0 / 30.0, places=9)
        self.assertEqual(report["claims"]["fps_144"]["status"], "not_verified")
        self.assertIn("no compatible 144 Hz actual mode", report["claims"]["fps_144"]["reasons"])
        self.assertEqual(report["claims"]["whole_device_loss_under_30pct"]["status"], "not_verified")
        text = REPORT["render_compare"](report)
        self.assertIn("40.00%", text)
        self.assertIn("33.33%", text)
        self.assertIn("not_verified", text)

    def test_claimable_only_with_mode_new_frames_and_whole_device_evidence(self):
        data = self.base()
        data.update({"actual_hz": 144, "sustained_new_frames": True, "whole_device": True})
        for metric in data["metrics"]:
            for round_item in metric["rounds"]:
                if metric["kind"] == "throughput":
                    round_item["guest"] = round_item["native"] * 0.8
                else:
                    round_item["guest"] = round_item["native"] / 0.8
        report = REPORT["compare_report"](data)
        self.assertEqual(report["claims"]["fps_144"]["status"], "claimable")
        self.assertEqual(report["claims"]["whole_device_loss_under_30pct"]["status"], "claimable")

    def test_each_144_fps_evidence_requirement_is_enforced(self):
        good = self.base()
        good.update({"actual_hz": 144, "sustained_new_frames": True, "whole_device": True})
        for field, value, reason in (
            ("actual_hz", 120, "no compatible 144 Hz actual mode"),
            ("sustained_new_frames", False, "no sustained new-frame evidence"),
            ("whole_device", False, "no whole-device load evidence"),
        ):
            with self.subTest(field=field):
                data = json.loads(json.dumps(good))
                data[field] = value
                claim = REPORT["compare_report"](data)["claims"]["fps_144"]
                self.assertEqual(claim["status"], "not_verified")
                self.assertIn(reason, claim["reasons"])

    def test_mode_or_checkbox_without_measured_frames_cannot_claim_144(self):
        data = self.base()
        data.update(actual_hz=144, sustained_new_frames=True, whole_device=True)
        for rate in (None, 113.62, True, float("nan"), float("inf"), 180):
            data["sustained_fps"] = rate
            self.assertEqual(REPORT["compare_report"](data)["claims"]["fps_144"]["status"], "not_verified")
        data.update(sustained_fps=144, actual_hz=float("nan"))
        self.assertEqual(REPORT["compare_report"](data)["claims"]["fps_144"]["status"], "not_verified")

    def test_rejects_non_alternating_short_and_incomplete_rounds(self):
        short = self.base()
        short["metrics"][0]["rounds"] = short["metrics"][0]["rounds"][:2]
        with self.assertRaises(REPORT["ReportError"]):
            REPORT["compare_report"](short)
        order = self.base()
        order["metrics"][0]["rounds"][2]["order"] = ["guest", "native"]
        with self.assertRaises(REPORT["ReportError"]):
            REPORT["compare_report"](order)
        missing = self.base()
        del missing["thermal"]
        with self.assertRaises(REPORT["ReportError"]):
            REPORT["compare_report"](missing)
        bad_value = self.base()
        bad_value["metrics"][0]["rounds"][0]["guest"] = 0
        with self.assertRaises(REPORT["ReportError"]):
            REPORT["compare_report"](bad_value)

    def test_whole_device_loss_at_or_over_threshold_is_not_met(self):
        data = self.base()
        data.update({"actual_hz": 144, "sustained_new_frames": True, "whole_device": True})
        report = REPORT["compare_report"](data)
        self.assertEqual(report["claims"]["whole_device_loss_under_30pct"]["status"], "not_met")
        self.assertTrue(any("offscreen_hwui loss" in reason
                            for reason in report["claims"]["whole_device_loss_under_30pct"]["reasons"]))
        exact = self.base()
        exact.update({"actual_hz": 144, "sustained_new_frames": True, "whole_device": True})
        for metric in exact["metrics"]:
            for round_item in metric["rounds"]:
                if metric["kind"] == "throughput":
                    round_item["guest"] = round_item["native"] * 0.7
                else:
                    round_item["guest"] = round_item["native"] / 0.7
        report = REPORT["compare_report"](exact)
        self.assertEqual(report["claims"]["whole_device_loss_under_30pct"]["status"], "not_met")

    def test_whole_device_loss_claim_requires_144hz_and_sustained_new_frames(self):
        good = self.base()
        good.update({"actual_hz": 144, "sustained_new_frames": True, "whole_device": True})
        for metric in good["metrics"]:
            for round_item in metric["rounds"]:
                if metric["kind"] == "throughput":
                    round_item["guest"] = round_item["native"] * 0.8
                else:
                    round_item["guest"] = round_item["native"] / 0.8
        claim = REPORT["compare_report"](good)["claims"]["whole_device_loss_under_30pct"]
        self.assertEqual(claim["status"], "claimable")
        for field, value, reason in (
            ("actual_hz", 120, "no compatible 144 Hz actual mode"),
            ("sustained_new_frames", False, "no sustained new-frame evidence"),
        ):
            with self.subTest(field=field):
                data = json.loads(json.dumps(good))
                data[field] = value
                claim = REPORT["compare_report"](data)["claims"]["whole_device_loss_under_30pct"]
                self.assertEqual(claim["status"], "not_verified")
                self.assertIn(reason, claim["reasons"])


class ParseRunTest(unittest.TestCase):
    def test_replay_and_driverlab_outputs(self):
        replay = REPORT["parse_run"]("replay", "Offscreen HWUI 1080x2400\n1000 in 5.000 s · 200.00/s\n")
        self.assertEqual(replay["metrics"][0]["value"], 200.0)
        self.assertEqual((replay["metrics"][0]["width"], replay["metrics"][0]["height"]), (1080, 2400))
        scenes = ("fill", "texture", "draws", "passes", "compute", "bandwidth")
        log = "DLBENCH start scene=fill\n" + "".join(
            f"DLBENCH result scene={scene} frames=1000 fps=952.38 avg_ms=1.0 min_ms=0.5 "
            f"gpu_ms={'0.9' if scene == 'fill' else '-'} max_ms=1.5 check=ok\n"
            for scene in scenes
        ) + "DLBENCH done\n"
        bench = REPORT["parse_run"]("dlbench", log)
        self.assertEqual([metric["name"] for metric in bench["metrics"]], list(scenes))
        self.assertEqual([metric["value"] for metric in bench["metrics"]], [1.0] * 6)
        self.assertEqual(bench["metrics"][0]["gpu_ms"], 0.9)
        self.assertIsNone(bench["metrics"][1]["gpu_ms"])
        for kind, text in (
            ("replay", "Interrupted"),
            ("dlbench", "DLBENCH error scene=- msg=no device\nDLBENCH done\n"),
            ("dlbench", "DLBENCH result scene=fill frames=10 fps=1 avg_ms=1.0 min_ms=0.5 gpu_ms=- max_ms=0.5 check=bad\nDLBENCH done\n"),
            ("dlbench", "DLBENCH result scene=fill frames=10 fps=1 avg_ms=1.0 min_ms=0.5 gpu_ms=- max_ms=0.5 check=ok\nDLBENCH done\n"),
        ):
            with self.subTest(kind=kind, text=text):
                with self.assertRaises(REPORT["ReportError"]):
                    REPORT["parse_run"](kind, text)


if __name__ == "__main__":
    unittest.main()
