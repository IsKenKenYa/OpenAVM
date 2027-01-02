#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Render OpenAVM frame-presentation tables and alternating native/Guest comparisons.

trace reuses frame-presentation.sql through a local Perfetto trace_processor
binary (TRACE_PROCESSOR or PATH). It reports unknown instead of zero and never
treats timestamp deduplication as proof that every frame has different content.
compare enforces >=3 alternating native/Guest rounds, reports medians and losses
per item, and refuses to claim 144 FPS or whole-device loss <30% without evidence.
parse extracts metrics from the existing guest-smoke offscreen replay and DriverLab logs.

compare input JSON: device, apk_sha256, driver, resolution, quality, thermal,
requested_hz, actual_hz, sustained_new_frames, sustained_fps, whole_device, metrics[{name, kind:
"throughput"|"duration", unit?, rounds[{order:["native","guest"]|["guest","native"],
native, guest}]}]. Caller-attested sustained_fps is the lowest sustained rate of
distinct new frames presented over the measured runs, never a display mode or
an offscreen benchmark. No evidence is inferred from the requested rate.
"""
import argparse
import csv
import json
import math
import os
import re
import shutil
import statistics
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
SQL_FILE = HERE / "frame-presentation.sql"
DEFAULT_SAMPLES = ("desktop", "cold_start", "steady", "stop")
PHASE_ORDER = {"desktop": 0, "cold_start": 1, "steady": 2, "stop": 3}
KEY_COUNTERS = (
    "gl_read_bytes", "ahb_read_bytes", "display_reads",
    "vk_staged_bytes", "gl_to_vk_bytes", "vk_to_gl_bytes",
)
META_FIELDS = ("device", "apk_sha256", "driver", "resolution", "quality", "thermal")
REQUIRED_COLUMNS = {
    "trace_bounds": ("start_ts", "end_ts"),
    "metadata": ("name", "int_value"),
    "stats": ("name", "severity", "value"),
    "gpu_track": ("id", "scope"),
    "frame_slice": ("track_id", "layer_name", "frame_number", "name", "ts", "dur"),
    "process_counter_track": ("id", "name", "upid"),
    "counter": ("id", "ts", "track_id", "value"),
}


class ReportError(ValueError):
    pass


def find_processor(explicit=None):
    candidate = (explicit or os.environ.get("TRACE_PROCESSOR")
                 or shutil.which("trace_processor_shell") or shutil.which("trace_processor"))
    if not candidate:
        raise ReportError("missing trace_processor; set TRACE_PROCESSOR or PATH")
    return candidate


def processor_version(processor):
    try:
        result = subprocess.run([processor, "--version"], capture_output=True, text=True, timeout=30)
    except (OSError, subprocess.TimeoutExpired):
        return "unknown"
    text = (result.stdout or result.stderr).strip()
    return text.splitlines()[0] if text else "unknown"


def run_query(processor, trace, sql):
    try:
        result = subprocess.run(
            [processor, "query", "--no-progress", "--format", "csv", str(trace)],
            input=sql, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=180,
        )
    except (OSError, subprocess.TimeoutExpired) as error:
        raise ReportError(f"cannot run trace_processor: {error}") from error
    if result.returncode != 0:
        detail = [line for line in (result.stderr or result.stdout).strip().splitlines()
                  if line.strip() and not line.lstrip().startswith("[")]
        raise ReportError("trace_processor failed: " + (detail[-1] if detail else f"exit {result.returncode}"))
    return result.stdout


def csv_blocks(text):
    blocks, lines = [], []
    for line in text.splitlines():
        if line.strip():
            lines.append(line)
        elif lines:
            blocks.append(lines)
            lines = []
    if lines:
        blocks.append(lines)
    output = []
    for lines in blocks:
        rows = list(csv.reader(lines))
        if not rows:
            continue
        header = rows[0]
        output.append([dict(zip(header, row)) for row in rows[1:] if len(row) == len(header)])
    return output


def clean(value):
    if value is None:
        return None
    text = value.strip()
    if text in ("", "[NULL]", "NULL"):
        return None
    try:
        return int(text)
    except ValueError:
        pass
    try:
        return float(text)
    except ValueError:
        return value


def fmt(value):
    if value is None:
        return "unknown"
    if isinstance(value, bool):
        return str(value).lower()
    if isinstance(value, int):
        return str(value)
    if isinstance(value, float):
        if not math.isfinite(value):
            return "unknown"
        text = f"{value:.4f}".rstrip("0").rstrip(".")
        return text if text not in ("", "-0") else "0"
    return str(value)


def render_table(headers, rows):
    data = [[fmt(cell) for cell in row] for row in rows]
    widths = [len(str(header)) for header in headers]
    for row in data:
        for index, cell in enumerate(row):
            widths[index] = max(widths[index], len(cell))
    lines = ["  ".join(str(header).ljust(widths[index]) for index, header in enumerate(headers)).rstrip()]
    lines.append("  ".join("-" * widths[index] for index in range(len(headers))).rstrip())
    for row in data:
        lines.append("  ".join(cell.ljust(widths[index]) for index, cell in enumerate(row)).rstrip())
    return "\n".join(lines)


def schema_sql():
    return " UNION ALL ".join(
        f"SELECT '{table}' AS tbl,name FROM pragma_table_info('{table}')"
        for table in REQUIRED_COLUMNS
    )


def check_schema(processor, trace, prefix):
    blocks = csv_blocks(run_query(processor, trace, prefix + schema_sql()))
    if not blocks:
        raise ReportError("unsupported Perfetto schema: cannot read pragma_table_info")
    present = {}
    for row in blocks[0]:
        present.setdefault(row.get("tbl"), set()).add(row.get("name"))
    missing = []
    for table, columns in REQUIRED_COLUMNS.items():
        found = present.get(table, set())
        for column in columns:
            if column not in found:
                missing.append(f"{table}.{column}")
    if missing:
        raise ReportError("unsupported Perfetto schema: missing " + ", ".join(missing))


def parse_phase(text):
    name, sep, span = text.partition("=")
    lo_text, colon, hi_text = span.partition(":")
    if not sep or not colon or not re.fullmatch(r"[A-Za-z0-9_-]+", name):
        raise argparse.ArgumentTypeError("phase must be NAME=START:END in seconds")
    if name in DEFAULT_SAMPLES:
        raise argparse.ArgumentTypeError(f"phase name {name!r} is reserved")
    try:
        lo, hi = float(lo_text), float(hi_text)
    except ValueError as error:
        raise argparse.ArgumentTypeError("phase bounds must be numbers") from error
    if not (math.isfinite(lo) and math.isfinite(hi) and 0 <= lo < hi):
        raise argparse.ArgumentTypeError("phase requires 0 <= START < END")
    return name, lo, hi


def build_trace_sql(phases):
    sql = SQL_FILE.read_text(encoding="utf-8")
    if not phases:
        return sql
    if "/* OPENAVM_EXTRA_WINDOWS */" not in sql or "/* OPENAVM_EXTRA_COUNTER_WINDOWS */" not in sql:
        raise ReportError("frame-presentation.sql lacks phase injection markers")
    windows, counters = [], []
    for name, lo_seconds, hi_seconds in phases:
        lo_ns, hi_ns = round(lo_seconds * 1e9), round(hi_seconds * 1e9)
        quoted = name.replace("'", "''")
        lo_expr = f"max(start_ts,min(end_ts,start_ts+{lo_ns}))"
        hi_expr = f"max(start_ts,min(end_ts,start_ts+{hi_ns}))"
        windows.append(
            f"UNION ALL SELECT '{quoted}',{lo_expr},{hi_expr},time_base,start_ts,end_ts FROM openavm_window"
        )
        counters.append(
            f"UNION ALL SELECT '{quoted}',{lo_expr},{hi_expr},1 FROM openavm_window"
        )
    sql = sql.replace("/* OPENAVM_EXTRA_WINDOWS */", "\n  ".join(windows), 1)
    sql = sql.replace("/* OPENAVM_EXTRA_COUNTER_WINDOWS */", "\n  ".join(counters), 1)
    return sql


def ordered_samples(presentation, counters, phases):
    seen = []
    for row in counters:
        if row["sample"] not in seen:
            seen.append(row["sample"])
    for row in presentation:
        if row["sample"] not in seen:
            seen.append(row["sample"])
    custom = {name: index for index, (name, _, _) in enumerate(phases)}

    def key(name):
        if name in PHASE_ORDER:
            return (0, PHASE_ORDER[name], 0, name)
        return (1, custom.get(name, len(custom)), 0, name)

    return sorted(seen, key=key)


def counter_delta(counters, sample, key):
    row = counters.get((sample, key))
    if not row or row.get("status") != "ok" or row.get("window_change") is None:
        return None
    return row["window_change"]


def trace_report(trace, processor=None, phases=(), fixture=None):
    proc = find_processor(processor)
    prefix = ""
    if fixture:
        prefix = Path(fixture).read_text(encoding="utf-8").rstrip() + "\n"
    check_schema(proc, trace, prefix)
    blocks = csv_blocks(run_query(proc, trace, prefix + build_trace_sql(phases)))
    if len(blocks) < 2:
        raise ReportError(f"expected 2 result sets from frame-presentation.sql, got {len(blocks)}")
    presentation = [{key: clean(value) for key, value in row.items()} for row in blocks[0]]
    counters = [{key: clean(value) for key, value in row.items()} for row in blocks[1]]
    for row in presentation + counters:
        if row.get("sample") is not None:
            row["sample"] = str(row["sample"])
    by_key = {(row["sample"], row["k"]): row for row in counters}
    samples = ordered_samples(presentation, counters, phases)
    short_samples = {row["sample"] for row in counters if row.get("reason") == "short_trace"}

    display = []
    for row in presentation:
        route = row.get("route")
        sample = row.get("sample")
        seconds = row.get("seconds")
        if row.get("enough") == 0 or (isinstance(seconds, (int, float)) and seconds <= 0):
            seconds = None
        display.append({
            "sample": sample,
            "route": route,
            "request_hz": row.get("request_hz"),
            "actual_hz": row.get("actual_hz"),
            "guest_submit": counter_delta(by_key, sample, "compose_posts") if route == "guest" else None,
            "host_recv": row.get("queued_frames"),
            "swaps": counter_delta(by_key, sample, "native_swaps") if route == "guest" else None,
            "presented": row.get("distinct_moments"),
            "present_s": row.get("present_instants_s"),
            "p50_ms": row.get("p50_ms"),
            "p95_ms": row.get("p95_ms"),
            "p99_ms": row.get("p99_ms"),
            "seconds": seconds,
            "reason": row.get("reason"),
            "layers": row.get("layers"),
            "counts": {key: row.get(key) for key in (
                "queued_frames", "presented_ids", "distinct_moments", "carried",
                "missing_present", "unpaired", "repeated_presents", "repeated_queues",
                "simultaneous", "frame_id_span", "id_step_1", "id_step_2", "id_step_3",
                "max_id_step", "max_gap_ms", "gaps_over_12ms", "queue_to_present_p50_ms",
                "queue_to_present_p95_ms", "matched_latches", "queue_to_latch_p50_ms",
                "latch_to_present_p50_ms",
            )},
            "trace": {key: row.get(key) for key in (
                "enough", "aligned", "warnings", "parser_info", "active_layers",
                "layers", "time_base", "start_ts", "end_ts",
            )},
        })
    display.sort(key=lambda item: (
        samples.index(item["sample"]) if item["sample"] in samples else len(samples),
        item["route"] or "",
    ))

    key_rows = []
    for sample in samples:
        first = next((by_key.get((sample, key)) for key in KEY_COUNTERS if by_key.get((sample, key))), None)
        window_s = first.get("window_s") if first else None
        if sample in short_samples or (isinstance(window_s, (int, float)) and window_s <= 0):
            window_s = None
        values = {}
        unknown = []
        for key in ("sessions",) + KEY_COUNTERS:
            row = by_key.get((sample, key))
            if row and row.get("status") == "ok" and row.get("window_change") is not None:
                values[key] = row["window_change"]
            else:
                values[key] = None
                reason = row.get("reason") if row else "missing_counter"
                if row and row.get("status") == "ok":
                    reason = "missing_value"
                unknown.append(f"{key}={reason}")
        for key in ("compose_posts", "native_swaps"):
            row = by_key.get((sample, key))
            if not row or row.get("status") != "ok" or row.get("window_change") is None:
                reason = row.get("reason") if row else "missing_counter"
                if row and row.get("status") == "ok":
                    reason = "missing_value"
                unknown.append(f"{key}={reason}")
        key_rows.append({"sample": sample, "seconds": window_s, **values, "unknown": unknown})

    ordered_counters = sorted(
        counters, key=lambda row: (samples.index(row["sample"]), row["k"])
    )
    time_base = presentation[0].get("time_base") if presentation else None
    notes = [
        "request_hz=OpenAVM.host_vote_hz; actual_hz=OpenAVM.app_hz (phase-local host display reports, not independent physical-mode proof); absent -> unknown.",
        "guest_submit=gfxstream compose_posts delta; host_recv=host SurfaceFlinger Queue events (queued_frames); swaps=native_swaps delta; presented=paired distinct PresentFenceSignaled timestamps.",
        "Native host traces have no OpenAVM Guest counters; guest_submit and swaps are reported as unknown rather than zero.",
        "cold_start=first 3.5 s (cold start/warm-up); steady=fixed animation/list window (its seconds column is the steady duration); stop=last 4 s (active stop); desktop=poll-aligned window; custom phases are seconds from capture start.",
        "Timestamp deduplication does not prove every presented frame has different content; an EGL submit is not a presentation. Unknown is never zero.",
    ]
    return {
        "processor": processor_version(proc),
        "time_base": time_base,
        "presentation": display,
        "key_counters": key_rows,
        "counters": ordered_counters,
        "notes": notes,
    }


def render_trace(report, all_counters=False):
    lines = [f"processor: {report['processor']}", f"time_base: {report['time_base']}"]
    lines.append("presentation:")
    fields = ("sample", "route", "request_hz", "actual_hz", "guest_submit", "host_recv",
              "swaps", "presented", "present_s", "p50_ms", "p95_ms", "p99_ms", "seconds", "layers", "reason")
    lines.append(render_table(fields, [[row.get(key) for key in fields] for row in report["presentation"]]))
    lines.append("counters:")
    headers = ["sample", "seconds", "sessions", *KEY_COUNTERS, "unknown"]
    rows = [[row["sample"], row["seconds"], row.get("sessions"),
             *(row.get(key) for key in KEY_COUNTERS), "; ".join(row["unknown"]) or "-"]
            for row in report["key_counters"]]
    lines.append(render_table(headers, rows))
    if all_counters:
        lines.append("all counters:")
        counter_fields = ("sample", "k", "samples", "window_s", "observed_s", "window_change", "status", "reason")
        lines.append(render_table(counter_fields, [[row.get(key) for key in counter_fields] for row in report["counters"]]))
    lines.append("notes:")
    lines.extend(f"- {note}" for note in report["notes"])
    return "\n".join(lines)


def compare_report(data):
    if not isinstance(data, dict):
        raise ReportError("compare input must be a JSON object")
    missing = [field for field in META_FIELDS if not isinstance(data.get(field), str) or not data[field].strip()]
    if missing:
        raise ReportError("missing comparison metadata: " + ", ".join(missing))
    metrics = data.get("metrics")
    if not isinstance(metrics, list) or not metrics:
        raise ReportError("compare requires a non-empty metrics list")
    results = []
    for index, item in enumerate(metrics, 1):
        if not isinstance(item, dict):
            raise ReportError(f"metric {index} must be an object")
        name = item.get("name") or f"metric{index}"
        kind = item.get("kind")
        if kind not in ("throughput", "duration"):
            raise ReportError(f"{name}: kind must be throughput or duration")
        unit = item.get("unit") or ("ops/s" if kind == "throughput" else "ms")
        rounds = item.get("rounds")
        if not isinstance(rounds, list) or len(rounds) < 3:
            raise ReportError(f"{name}: at least 3 alternating rounds are required")
        disclosed, native_values, guest_values, orders = [], [], [], []
        for round_index, round_item in enumerate(rounds, 1):
            if not isinstance(round_item, dict):
                raise ReportError(f"{name} round {round_index}: must be an object")
            order = round_item.get("order")
            if order not in (["native", "guest"], ["guest", "native"]):
                raise ReportError(f"{name} round {round_index}: order must be ['native','guest'] or ['guest','native']")
            if orders and order == orders[-1]:
                raise ReportError(f"{name} round {round_index}: native/Guest order must alternate")
            orders.append(order)
            values = {}
            for mode in ("native", "guest"):
                value = round_item.get(mode)
                if (isinstance(value, bool) or not isinstance(value, (int, float))
                        or not math.isfinite(value) or value <= 0):
                    raise ReportError(f"{name} round {round_index}: invalid {mode} value")
                values[mode] = float(value)
            native_values.append(values["native"])
            guest_values.append(values["guest"])
            disclosed.append({"round": round_item.get("round", round_index), "order": order, **values})
        native_median = statistics.median(native_values)
        guest_median = statistics.median(guest_values)
        loss = (1.0 - guest_median / native_median) if kind == "throughput" else (1.0 - native_median / guest_median)
        results.append({
            "name": name, "kind": kind, "unit": unit, "rounds": disclosed, "orders": orders,
            "native_median": native_median, "guest_median": guest_median, "loss": loss,
        })
    requested_hz = data.get("requested_hz")
    actual_hz = data.get("actual_hz")
    sustained = data.get("sustained_new_frames")
    sustained_fps = data.get("sustained_fps")
    whole = data.get("whole_device")
    fps_reasons = []
    if (isinstance(actual_hz, bool) or not isinstance(actual_hz, (int, float))
            or not math.isfinite(actual_hz) or actual_hz < 144):
        fps_reasons.append("no compatible 144 Hz actual mode")
    if (sustained is not True or isinstance(sustained_fps, bool)
            or not isinstance(sustained_fps, (int, float)) or not math.isfinite(sustained_fps)):
        fps_reasons.append("no sustained new-frame evidence")
    elif sustained_fps < 144:
        fps_reasons.append("sustained new-frame rate below 144 FPS")
    elif not fps_reasons and sustained_fps > actual_hz:
        fps_reasons.append("new-frame rate exceeds actual mode")
    if whole is not True:
        fps_reasons.append("no whole-device load evidence")
    loss_reasons = list(fps_reasons)
    for result in results:
        if result["loss"] >= 0.30:
            loss_reasons.append(f"{result['name']} loss {result['loss'] * 100:.2f}% >= 30%")
    if fps_reasons:
        loss_status = "not_verified"
    elif loss_reasons:
        loss_status = "not_met"
    else:
        loss_status = "claimable"
    return {
        "metadata": {field: data[field].strip() for field in META_FIELDS},
        "requested_hz": requested_hz,
        "actual_hz": actual_hz,
        "sustained_new_frames": sustained,
        "sustained_fps": sustained_fps,
        "whole_device": whole,
        "metrics": results,
        "claims": {
            "fps_144": {"status": "claimable" if not fps_reasons else "not_verified", "reasons": fps_reasons},
            "whole_device_loss_under_30pct": {"status": loss_status, "reasons": loss_reasons},
        },
    }


def render_compare(report):
    meta = report["metadata"]
    lines = ["compare: " + " ".join(f"{field}={meta[field]}" for field in META_FIELDS)]
    counts = [len(metric["rounds"]) for metric in report["metrics"]]
    lines.append(f"rounds: {min(counts)}-{max(counts)} per item, alternating native/Guest")
    lines.append(
        f"evidence (caller-supplied): requested_hz={fmt(report['requested_hz'])} "
        f"actual_hz={fmt(report['actual_hz'])} sustained_new_frames={fmt(report['sustained_new_frames'])} "
        f"sustained_fps={fmt(report['sustained_fps'])} whole_device={fmt(report['whole_device'])}"
    )
    rows = []
    for metric in report["metrics"]:
        rows.append([
            metric["name"], metric["kind"], metric["unit"],
            "/".join("NG" if order[0] == "native" else "GN" for order in metric["orders"]),
            "/".join(fmt(round_item["native"]) for round_item in metric["rounds"]),
            "/".join(fmt(round_item["guest"]) for round_item in metric["rounds"]),
            fmt(metric["native_median"]), fmt(metric["guest_median"]),
            f"{metric['loss'] * 100:.2f}%",
        ])
    lines.append(render_table(
        ["metric", "kind", "unit", "orders", "native_rounds", "guest_rounds", "native_median", "guest_median", "loss"],
        rows,
    ))
    claims = report["claims"]
    for key, label in (("fps_144", "144 FPS claim"), ("whole_device_loss_under_30pct", "whole-device loss <30% claim")):
        claim = claims[key]
        detail = "; ".join(claim["reasons"])
        lines.append(f"{label}: {claim['status']}" + (f" ({detail})" if detail else ""))
    return "\n".join(lines)


REPLAY_RE = re.compile(r"Offscreen HWUI (\d+)x(\d+)\s+(\d+) in ([\d.]+) s · ([\d.]+)/s")
DLBENCH_RE = re.compile(r"DLBENCH result scene=(\w+) frames=([1-9]\d*) .* avg_ms=(\d+\.\d+) .* gpu_ms=(-|\d+\.\d+) .* check=(\w+)")
DLBENCH_ERR_RE = re.compile(r"DLBENCH error scene=(\S+) msg=(.*)")
DLBENCH_SCENES = ("fill", "texture", "draws", "passes", "compute", "bandwidth")


def parse_run(kind, text):
    if kind == "replay":
        if "Interrupted" in text or "Render or fence failed" in text:
            raise ReportError("replay output is interrupted or failed")
        match = REPLAY_RE.search(text)
        if not match:
            raise ReportError("no complete Offscreen HWUI result")
        width, height = int(match.group(1)), int(match.group(2))
        count, seconds = int(match.group(3)), float(match.group(4))
        if width <= 0 or height <= 0 or count <= 0 or seconds <= 0:
            raise ReportError("replay result has no positive frame count or duration")
        return {"kind": "throughput", "unit": "ops/s", "metrics": [{
            "name": "offscreen_hwui", "kind": "throughput", "unit": "ops/s",
            "value": round(count / seconds, 2), "width": width, "height": height,
            "frames": count, "seconds": seconds,
        }]}
    if kind == "dlbench":
        if "DLBENCH done" not in text:
            raise ReportError("DriverLab output is incomplete (missing DLBENCH done)")
        errors = DLBENCH_ERR_RE.findall(text)
        if errors:
            scene, message = errors[0]
            raise ReportError(f"DriverLab error at {scene}: {message}")
        metrics = {}
        for line in text.splitlines():
            match = DLBENCH_RE.search(line)
            if not match:
                continue
            scene, frames, avg_ms, gpu_ms, check = match.groups()
            if check != "ok":
                raise ReportError(f"DriverLab scene {scene} check={check}")
            if scene in metrics:
                raise ReportError(f"DriverLab scene {scene} reported more than once")
            value = float(avg_ms)
            if value <= 0:
                raise ReportError(f"DriverLab scene {scene} has non-positive avg_ms")
            metrics[scene] = {
                "name": scene, "kind": "duration", "unit": "ms", "value": value,
                "gpu_ms": None if gpu_ms == "-" else float(gpu_ms), "frames": int(frames),
            }
        missing = [scene for scene in DLBENCH_SCENES if scene not in metrics]
        if missing:
            raise ReportError("DriverLab output is missing scenes: " + ", ".join(missing))
        extra = sorted(set(metrics) - set(DLBENCH_SCENES))
        if extra:
            raise ReportError("DriverLab output has unexpected scenes: " + ", ".join(extra))
        return {"kind": "duration", "unit": "ms", "metrics": [metrics[scene] for scene in DLBENCH_SCENES]}
    raise ReportError(f"unknown run format: {kind}")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="command", required=True)

    trace_parser = sub.add_parser("trace", help="summarize one Perfetto trace with one command")
    trace_parser.add_argument("trace", type=Path)
    trace_parser.add_argument("--processor", help="trace_processor binary (default: TRACE_PROCESSOR or PATH)")
    trace_parser.add_argument("--phase", action="append", type=parse_phase, default=[], metavar="NAME=START:END",
                              help="extra window in seconds from capture start; repeatable")
    trace_parser.add_argument("--fixture", type=Path, help="test-only SQL fixture prepended before the query")
    trace_parser.add_argument("--all-counters", action="store_true", help="also print every OpenAVM counter")
    trace_parser.add_argument("--json", action="store_true", help="print machine-readable JSON")

    compare_parser = sub.add_parser("compare", help="median and loss over >=3 alternating native/Guest rounds")
    compare_parser.add_argument("rounds", type=Path, help="JSON file with metadata and metrics, or - for stdin")
    compare_parser.add_argument("--json", action="store_true", help="print machine-readable JSON")

    parse_parser = sub.add_parser("parse", help="extract metrics from guest-smoke replay or DriverLab output")
    parse_parser.add_argument("format", choices=("replay", "dlbench"))
    parse_parser.add_argument("log", type=Path)

    args = parser.parse_args(argv)
    if args.command == "trace":
        names = [name for name, _, _ in args.phase]
        if len(set(names)) != len(names):
            parser.error("duplicate --phase name")
    try:
        if args.command == "trace":
            report = trace_report(args.trace, args.processor, args.phase, args.fixture)
            print(json.dumps(report, indent=2, ensure_ascii=False) if args.json
                  else render_trace(report, args.all_counters))
        elif args.command == "compare":
            text = sys.stdin.read() if str(args.rounds) == "-" else args.rounds.read_text(encoding="utf-8")
            report = compare_report(json.loads(text))
            print(json.dumps(report, indent=2, ensure_ascii=False) if args.json else render_compare(report))
        elif args.command == "parse":
            text = args.log.read_text(encoding="utf-8", errors="replace")
            print(json.dumps(parse_run(args.format, text), indent=2, ensure_ascii=False))
    except (ReportError, OSError, json.JSONDecodeError) as error:
        parser.exit(2, f"error: {error}\n")


if __name__ == "__main__":
    main()
