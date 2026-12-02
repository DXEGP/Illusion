"""Compare measured frame durations from matched capture runs (Python standard library)."""

import argparse
import csv
import json
import math
import statistics
import sys
from pathlib import Path


CONDITIONS = {
    "scenario", "world_route", "cache", "gpu", "driver", "resolution",
    "render_scale", "resource_pack", "oit", "sr", "fg", "backend",
    "frame_pacing", "capture_source", "metric",
}
METRICS = {"real_frame_interval_ms", "gpu_frame_duration_ms"}


def read_manifest(path):
    with path.open(encoding="utf-8-sig") as source:
        record = json.load(source)
    if not isinstance(record, dict) or record.get("schema") != "terrain.frames.v1":
        raise ValueError(f"{path}: expected terrain.frames.v1")
    for key in ("build", "column"):
        if not isinstance(record.get(key), str) or not record[key].strip():
            raise ValueError(f"{path}: missing {key}")
    conditions = record.get("conditions")
    if not isinstance(conditions, dict) or not CONDITIONS.issubset(conditions):
        raise ValueError(f"{path}: required conditions: {', '.join(sorted(CONDITIONS))}")
    if any(not isinstance(value, str) or not value.strip() for value in conditions.values()):
        raise ValueError(f"{path}: use nonempty strings for capture conditions")
    if conditions["metric"] not in METRICS:
        raise ValueError(f"{path}: expected a real-frame metric in milliseconds")
    runs = record.get("runs")
    if not isinstance(runs, dict) or not runs:
        raise ValueError(f"{path}: no capture runs")
    if any(not name.strip() or not isinstance(file, str) or not file.strip()
           for name, file in runs.items()):
        raise ValueError(f"{path}: each run needs an ID and CSV path")
    return record


def frame_stats(path, column):
    values = []
    with path.open(newline="", encoding="utf-8-sig") as source:
        reader = csv.DictReader(source, strict=True)
        if not reader.fieldnames or reader.fieldnames.count(column) != 1:
            raise ValueError(f"{path}: expected one column named {column}")
        for row in reader:
            try:
                value = float(row[column])
            except (TypeError, ValueError) as error:
                raise ValueError(f"{path}:{reader.line_num}: missing or invalid milliseconds") from error
            if not math.isfinite(value) or value <= 0:
                raise ValueError(f"{path}:{reader.line_num}: duration must be finite and positive")
            values.append(value)
    if not values:
        raise ValueError(f"{path}: no measured frames")
    values.sort()
    summary = {"frames": len(values)}
    for percent in (50, 95, 99):
        position = (len(values) - 1) * percent / 100
        lower = math.floor(position)
        upper = math.ceil(position)
        summary[f"p{percent}_ms"] = values[lower] + (values[upper] - values[lower]) * (position - lower)
    return summary


def compare(baseline_path, candidate_path):
    baseline = read_manifest(baseline_path)
    candidate = read_manifest(candidate_path)
    left, right = baseline["conditions"], candidate["conditions"]
    differences = sorted(key for key in left.keys() | right.keys() if left.get(key) != right.get(key))
    if differences:
        raise ValueError(f"capture conditions differ: {', '.join(differences)}")
    if baseline["runs"].keys() != candidate["runs"].keys():
        raise ValueError("paired run IDs differ")
    results = {}
    for name, filename in baseline["runs"].items():
        before = frame_stats(baseline_path.parent / filename, baseline["column"])
        after = frame_stats(candidate_path.parent / candidate["runs"][name], candidate["column"])
        delta = {key: after[key] - before[key] for key in before if key != "frames"}
        results[name] = {"baseline": before, "candidate": after, "delta_ms": delta}
    return {
        "baseline": baseline["build"], "candidate": candidate["build"], "conditions": left,
        "runs": results,
        "median_paired_delta_ms": {
            key: statistics.median(row["delta_ms"][key] for row in results.values())
            for key in ("p50_ms", "p95_ms", "p99_ms")
        },
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", type=Path, required=True)
    parser.add_argument("--candidate", type=Path, required=True)
    args = parser.parse_args()
    try:
        print(json.dumps(compare(args.baseline, args.candidate), indent=2, allow_nan=False))
    except (OSError, ValueError, csv.Error) as error:
        sys.exit(f"Comparison failed: {error}")
