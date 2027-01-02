#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Summarize repeated SurfaceFlinger --latency dumps of one layer, not app FPS.

The reported Hz is the refresh period printed by the dump, not an independent
verification of the physical display mode. Duplicate, pending and overlapping
rows are counted explicitly; timestamp deduplication does not prove that every
presented frame has different content.
"""
import argparse
import json
import math
from collections import Counter
from pathlib import Path

PENDING = 2**63 - 1


def intervals(times):
    values = sorted((b - a) / 1e6 for a, b in zip(times, times[1:]) if 0 < a < b < PENDING)
    if not values:
        return None
    return {f"p{p}": round(values[math.ceil(len(values) * p / 100) - 1], 3) for p in (50, 95, 99)}


def summarize(lines):
    batches, modes = [], Counter()
    start = end = last = None
    duplicates = pending = 0
    for line in lines:
        row = line.split()
        if not row:
            continue
        if end is not None:
            raise ValueError("unexpected data after the measurement window")
        if row[0] in ("SWIPE", "SAMPLE") and len(row) == 3:
            index, stamp = int(row[1]), float(row[2])
            if index != len(batches) or not math.isfinite(stamp) or (last is not None and stamp < last):
                raise ValueError("missing or out-of-order sample")
            if index == 1:
                start = stamp
            last = stamp
            batches.append({})
        elif row[0] == "END" and len(row) == 2:
            end = float(row[1])
        elif len(batches) > 1 and len(row) == 1 and row[0].isdecimal() and int(row[0]):
            modes[round(1e9 / int(row[0]), 2)] += 1
        elif batches and len(row) == 3 and all(part.lstrip("-").isdecimal() for part in row):
            # FrameTracker: desiredPresentTime, actualPresentTime, frameReadyTime.
            _, present, ready = map(int, row)
            if present == PENDING:
                pending += 1
            elif 0 < present < PENDING:
                if present in batches[-1]:
                    duplicates += 1
                batches[-1][present] = ready
    if start is None or end is None or not (last <= end and 0 < end - start < math.inf):
        raise ValueError("incomplete measurement window")
    if not any(batches):
        raise ValueError("no valid presentation timestamps, check the layer name")
    gaps = [i for i in range(1, len(batches)) if batches[i - 1].keys().isdisjoint(batches[i])]
    frames = {t: r for batch in batches[1:] for t, r in batch.items() if t not in batches[0]}
    times = sorted(frames)
    ready_ms = intervals([frames[t] for t in times])
    reasons = []
    if gaps:
        reasons.append("lost_history")
    if len(batches) - 1 < 2:
        reasons.append("short_sample")
    if duplicates:
        reasons.append("duplicate_rows")
    if ready_ms is None:
        reasons.append("missing_ready")
    return {
        "seconds": round(end - start, 3),
        "samples": len(batches) - 1,
        "nonoverlapping_samples": gaps,
        "pending_rows": pending,
        "duplicate_rows": duplicates,
        "reported_hz_samples": dict(modes),
        "observed_presentations": len(times),
        "observed_per_second": round(len(times) / (end - start), 2),
        "present_ms": intervals(times),
        "ready_ms": ready_ms,
        "status": "ok" if not reasons else "incomplete",
        "reasons": reasons,
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("capture", type=Path)
    args = parser.parse_args()
    try:
        with args.capture.open(encoding="utf-8-sig") as capture:
            report = summarize(capture)
    except (ValueError, OSError) as error:
        parser.error(str(error))
    print(json.dumps(report, indent=2))
    if report["nonoverlapping_samples"]:
        parser.exit(1, "No overlap between some samples. Counts are lower bounds.\n")
