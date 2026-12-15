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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=Path("build/measurements"))
    args = parser.parse_args()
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
    print(f"Newest first. ? means unavailable. Raw measurements saved to {args.output}")


if __name__ == "__main__":
    main()
