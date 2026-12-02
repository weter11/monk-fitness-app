#!/usr/bin/env python3
"""A/B a Vulkan driver on a device and write the numbers a benchmark report cites.

Every reading comes from the app's own `CharacterDevice` telemetry line (one per ~0.5 s), so the
script only drives the app and aggregates what it logged; nothing is estimated here.

    python3 scripts/qa/driver_ab_run.py --serial 127.0.0.1:40543 --driver TURNIP --scenario normal
    python3 scripts/qa/driver_ab_run.py --serial 127.0.0.1:40543 --driver SYSTEM --scenario xray
    python3 scripts/qa/driver_ab_run.py --serial 127.0.0.1:40543 --driver TURNIP --scenario room
    python3 scripts/qa/driver_ab_run.py --serial 127.0.0.1:40543 --driver SYSTEM --scenario stability
"""

import argparse
import json
import re
import statistics
import subprocess
import sys
import time

PACKAGE = "com.monkfitness.app"
ACTIVITY = f"{PACKAGE}/.character.CharacterDiagnosticsActivity"
TELEMETRY = re.compile(r"CharacterDevice: (backend=.*)$", re.MULTILINE)
SESSION_START = re.compile(r"CharacterSession: session start (backend=\S+)", re.MULTILINE)


def adb(serial, *args, check=False):
    result = subprocess.run(
        ["adb", "-s", serial, *args], capture_output=True, text=True, timeout=120
    )
    if check and result.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed: {result.stderr.strip()}")
    return result.stdout


def field(line, name):
    match = re.search(rf"(?:^|\s){name}=(\S+)", line)
    return match.group(1) if match else None


def clear_crash(serial):
    adb(serial, "logcat", "-b", "crash", "-c")
    adb(serial, "logcat", "-c")


def crash_evidence(serial):
    """Tombstones, native crashes and exit reasons since the last clear."""
    crash = adb(serial, "logcat", "-b", "crash", "-d")
    tombstones = [line for line in crash.splitlines() if "tombstone" in line.lower()]
    fatal = [line for line in crash.splitlines() if "Fatal signal" in line or "FATAL EXCEPTION" in line]
    exits = adb(serial, "dumpsys", "activity", "exit-info", PACKAGE)
    reasons = sorted(set(re.findall(r"reason=(\d+) \(([A-Z_ ]+)\)", exits)))
    return {
        "fatal_lines": fatal[:6],
        "tombstones": len(tombstones),
        "exit_reasons": [f"{code} ({name})" for code, name in reasons],
    }


def start(serial, driver, room=False, wait=20.0):
    """Force-stop, start the diagnostics host, and return once it has drawn frames."""
    adb(serial, "shell", "am", "force-stop", PACKAGE)
    clear_crash(serial)
    adb(serial, "shell", "wm", "dismiss-keyguard")
    args = [
        "shell", "am", "start", "-W", "-n", ACTIVITY,
        "--es", "backend", "VULKAN", "--es", "driver", driver,
    ]
    if room:
        args += ["--es", "room", "true"]
    begun = time.time()
    adb(serial, *args)
    first_frame = None
    deadline = begun + wait
    while time.time() < deadline:
        time.sleep(0.25)
        text = adb(serial, "logcat", "-d", "-s", "CharacterDevice:I")
        for match in TELEMETRY.finditer(text):
            line = match.group(1)
            frames = field(line, "frames")
            if frames and int(frames) > 2:
                first_frame = time.time() - begun
                break
        if first_frame is not None:
            break
    return first_frame


def action(serial, verb, instance=None):
    args = [
        "shell", "am", "start", "--activity-single-top", "-n", ACTIVITY,
        "--es", "action", verb,
    ]
    if instance is not None:
        args += ["--es", "instance", instance]
    adb(serial, *args)


def collect(serial, seconds):
    time.sleep(seconds)
    text = adb(serial, "logcat", "-d", "-s", "CharacterDevice:I")
    return [m.group(1) for m in TELEMETRY.finditer(text)]


def summarise(lines, skip_first=0):
    lines = lines[skip_first:]
    if not lines:
        return {"samples": 0}
    frames = [int(v) for v in (field(l, "frames") for l in lines) if v]
    fps = [float(v) for v in (field(l, "fps") for l in lines) if v]
    p95 = [float(v) for v in (field(l, "p95") for l in lines) if v]
    # The app logs one sample per 0.5 s, so the frame counter over the sample count is the average
    # frame rate of the window; fps= is the app's own smoothing and is quoted beside it, not instead.
    average = None
    if len(frames) > 1:
        average = (frames[-1] - frames[0]) / ((len(frames) - 1) * 0.5)
    return {
        "samples": len(lines),
        "driver": field(lines[-1], "driver"),
        "vk_driver": field(lines[-1], "vk_driver"),
        "vk_info": field(lines[-1], "vk_info"),
        "vk_api": field(lines[-1], "vk_api"),
        "backend": field(lines[-1], "backend"),
        "skin": field(lines[-1], "skin"),
        "mesh": field(lines[-1], "mesh"),
        "skinned": field(lines[-1], "skinned"),
        "solved": field(lines[-1], "solved"),
        "frames_mean_fps": round(average, 1) if average else None,
        "fps_median": statistics.median(fps) if fps else None,
        "fps_min": min(fps) if fps else None,
        "p95_median_ms": round(statistics.median(p95), 2) if p95 else None,
        "p95_max_ms": round(max(p95), 2) if p95 else None,
        "frames_total": frames[-1] - frames[0] if len(frames) > 1 else 0,
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", required=True)
    parser.add_argument("--driver", choices=["SYSTEM", "TURNIP"], required=True)
    parser.add_argument(
        "--scenario",
        choices=["normal", "xray", "room", "stability"],
        default="normal",
    )
    parser.add_argument("--seconds", type=float, default=20.0)
    parser.add_argument("--out", default="-")
    args = parser.parse_args()

    serial = args.serial
    first_frame = start(serial, args.driver, room=args.scenario == "room")
    result = {"scenario": args.scenario, "requested_driver": args.driver,
              "start_to_first_frame_s": round(first_frame, 2) if first_frame else None}

    if args.scenario == "xray":
        # The viewport's own switch: both partitions plus their sculpted meshes, which is the state
        # `skin=xray` reports. Toggling the two layers separately leaves the meshes off and the solve
        # skipped, and that is not the mode this scenario is named after.
        action(serial, "muscles", "on")
        time.sleep(3)
        result["window"] = summarise(collect(serial, args.seconds), skip_first=2)
    elif args.scenario == "stability":
        action(serial, "presetSequence", "20")
        result["swaps_window"] = summarise(collect(serial, 20.0), skip_first=2)
    else:
        result["window"] = summarise(collect(serial, args.seconds), skip_first=4)

    result["crash"] = crash_evidence(serial)
    payload = json.dumps(result, indent=2)
    if args.out == "-":
        print(payload)
    else:
        with open(args.out, "w") as handle:
            handle.write(payload + "\n")
        print(f"wrote {args.out}")


if __name__ == "__main__":
    sys.exit(main())
