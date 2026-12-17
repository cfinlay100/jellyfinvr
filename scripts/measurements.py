#!/usr/bin/env python3
"""Collect playback measurements from the debug app, without accessing account files."""
import argparse
import json
import re
import subprocess
from pathlib import Path


def device(*args):
    return subprocess.check_output(["adb", "exec-out", "run-as", "dev.jellyfinvr", *args])


def describe(run):
    def value(key):
        return run[key] if run.get(key) is not None else "?"

    dropped = run.get("dropped_video_buffers")
    rendered = run.get("rendered_video_buffers")
    ratio = "?"
    if dropped is not None and rendered is not None and dropped + rendered > 0:
        ratio = f"{dropped * 100 / (dropped + rendered):.3f}%"
    return (f"{run['engine']} · {run['origin']} · {run.get('end') or 'unfinished'} · "
            f"{run['wall_ms'] / 1000:.1f}s · {value('hwdec_last')} · "
            f"video drops {ratio} · rebuffers {value('rebuffer_events')} · "
            f"peak A/V {value('peak_abs_av_offset_ms')} ms · thermal {value('peak_thermal_status')}")


def benchmark(run):
    """Compare recorded signals only. Sampled clocks cannot establish physical lip sync."""
    phases = run.get("phase_ms", {})
    dropped = run.get("dropped_video_buffers")
    rendered = run.get("rendered_video_buffers")
    offset = run.get("peak_abs_av_offset_ms")
    thermal = run.get("peak_thermal_status")
    first = run.get("device_start", {}).get("battery_percent")
    last = run.get("device_last", {}).get("battery_percent")
    result = {
        "continuous_30min": None,
        "drops_below_0.1_percent": None,
        "sampled_clock_within_40ms": None,
        "no_rebuffers": None,
        "no_reported_throttling": None,
        "battery_points_used": None,
    }
    if "playing" in phases and all(run.get(k) is not None for k in ("pause_events", "seek_events", "rebuffer_events")):
        result["continuous_30min"] = bool(run.get("end") in ("closed", "ended") and phases["playing"] >= 1_800_000
            and not any(run[k] for k in ("pause_events", "seek_events", "rebuffer_events"))
            and phases.get("unknown", 0) == 0)
    if dropped is not None and rendered is not None and dropped + rendered > 0:
        result["drops_below_0.1_percent"] = dropped * 1000 < dropped + rendered
    if offset is not None and run.get("av_samples", 0) > 0:
        result["sampled_clock_within_40ms"] = abs(offset) <= 40
    if run.get("rebuffer_events") is not None:
        result["no_rebuffers"] = run["rebuffer_events"] == 0
    if thermal is not None:
        result["no_reported_throttling"] = thermal == 0
    if first is not None and last is not None:
        result["battery_points_used"] = round(first - last, 2)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=Path("build/measurements"))
    parser.add_argument("--benchmark", action="store_true", help="compare sampled values with the 30-minute targets")
    parser.add_argument("--offline", type=Path, help="read previously exported JSON without a headset")
    args = parser.parse_args()
    if args.offline:
        for filename in sorted(args.offline.glob("*.json")):
            data = json.loads(filename.read_text())
            if data.get("schema") != 1:
                continue
            print(filename.stem[:8], describe(data))
            if args.benchmark:
                print(json.dumps(benchmark(data)))
        return
    listing = device("ls", "-1t", "files/benchmarks").decode().splitlines()
    names = [s for s in listing if re.fullmatch(r"[0-9a-f-]{36}\.json", s)]
    if not names:
        raise SystemExit("No measurements found. Play a clip and press Stop first.")
    args.output.mkdir(parents=True, exist_ok=True)
    for name in names:
        data = json.loads(device("cat", "files/benchmarks/" + name))
        if data.get("schema") != 1:
            raise SystemExit("Unexpected measurement format")
        (args.output / name).write_text(json.dumps(data, indent=2) + "\n")
        print(name[:8], describe(data))
        if args.benchmark:
            print(json.dumps(benchmark(data)))
    print(f"Newest first. ? means unavailable. Raw measurements saved to {args.output}")


if __name__ == "__main__":
    main()
