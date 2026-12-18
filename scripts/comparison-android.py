#!/usr/bin/env python3
"""Measures KitePlayer against Media3 on an Android phone (#692).

It builds the app under verification/comparison-android, installs it on the phone that adb sees,
and plays the desktop comparison's clip through each player in turn. The app writes the timings;
this script takes a screenshot of each seek's picture and matches it against the clip's own
pictures. docs/comparison-phones.md describes the method.

    scripts/comparison-android.py                         # KitePlayer from Maven Central, at the newest tag
    scripts/comparison-android.py --version 0.5.0         # another published version
    scripts/comparison-android.py --staged                # this checkout, from build/verification-maven
    scripts/comparison-android.py --samples 3 --steady-seconds 20

--staged needs scripts/stage-verification-maven.sh --with-dependencies kiteplayer kiteplayer-view-bindings
first. Everything goes to build/comparison/android: results.jsonl, the screenshots and summary.md.
"""
import argparse
import importlib.util
import json
import os
import statistics
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "build" / "comparison" / "android"
PACKAGE = "io.github.yuroyami.kiteplayer.comparison"
REMOTE = f"/sdcard/Android/data/{PACKAGE}/files"
APK = ROOT / "verification/comparison-android/app/build/outputs/apk/release/app-release.apk"

# The clip, its recipe and the seek targets are the desktop script's, so both reports match.
_spec = importlib.util.spec_from_file_location("desktop", ROOT / "scripts" / "player-comparison.py")
desktop = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(desktop)


def adb(*args, **kwargs):
    return subprocess.run(["adb", *args], check=True, **kwargs)


def build(args):
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    properties = ROOT / "local.properties"
    if not sdk and properties.exists():
        sdk = next((line.split("=", 1)[1] for line in properties.read_text().splitlines() if line.startswith("sdk.dir=")), None)
    if not sdk:
        sys.exit("Set ANDROID_HOME, or sdk.dir in local.properties.")
    command = [str(ROOT / "verification/gradlew"), "-p", str(ROOT / "verification/comparison-android"),
               "--console=plain", "assembleRelease"]
    if args.staged:
        version = next(line.split(":", 1)[1].strip() for line in (ROOT / "library.module-template.yaml").read_text().splitlines()
                       if line.startswith("    version:"))
        staged = ROOT / "build/verification-maven"
        if not staged.is_dir():
            sys.exit("Nothing staged. Run scripts/stage-verification-maven.sh first.")
        command += [f"-PkiteplayerVersion={version}", f"-PverificationRepository={staged}"]
    else:
        version = args.version or subprocess.run(["git", "-C", str(ROOT), "describe", "--tags", "--abbrev=0", "--match", "v*"],
                                                 capture_output=True, text=True, check=True).stdout.strip().removeprefix("v")
        command.append(f"-PkiteplayerVersion={version}")
    subprocess.run(command, check=True, env=os.environ | {"ANDROID_HOME": sdk})
    return version


def install():
    adb("install", "-r", str(APK))
    # A fresh install runs partly interpreted; compile it ahead of time, as a store install would be.
    adb("shell", "cmd", "package", "compile", "-m", "speed", "-f", PACKAGE)
    adb("shell", "mkdir", "-p", REMOTE)
    adb("push", str(desktop.CLIP), f"{REMOTE}/clip.mp4")
    adb("shell", "rm", "-f", f"{REMOTE}/results.jsonl")


def run(player, args):
    """Starts one player's rounds, takes a screenshot at each SEEK_SHOWN, and returns at DONE."""
    adb("logcat", "-c")
    adb("shell", "am", "start", "-S", "-W", "-n", f"{PACKAGE}/.ComparisonActivity", "--es", "player", player,
        "--ei", "warmup", str(args.warmup), "--ei", "samples", str(args.samples),
        "--ei", "steady", str(args.steady_seconds), "--ei", "hold", "2", stdout=subprocess.DEVNULL)
    log = subprocess.Popen(["adb", "logcat", "-v", "raw", "-s", "KiteCompare:I"], stdout=subprocess.PIPE, text=True)
    try:
        for line in log.stdout:
            line = line.strip()
            if line:
                print(f"  {player}: {line[:160]}", flush=True)
            if line.startswith("SEEK_SHOWN"):
                target = int(line.split("target=")[1]) // 1000
                with open(OUT / f"{player}-seek-{target}.png", "wb") as picture:
                    adb("exec-out", "screencap", "-p", stdout=picture)
                # Ask the phone to stay awake through the long steady run.
                adb("shell", "input", "keyevent", "0")
            if line.startswith("DONE") or line.startswith("FAILED"):
                return line.startswith("DONE")
    finally:
        log.terminate()
    return False


def match(players):
    """Which of the clip's pictures each seek showed: 0 is the target itself. None without numpy."""
    try:
        import numpy
    except ImportError:
        print("no numpy: the seek pictures are not matched", flush=True)
        return {}
    width, height, around = 1920, 1080, 3
    landings = {player: [] for player in players}
    for target in desktop.TARGETS:
        start = target - around / 30 + 0.001
        raw = desktop.luma(["ffmpeg", "-v", "error", "-ss", f"{start:.3f}", "-i", str(desktop.CLIP), "-frames:v",
                            str(2 * around + 1), "-pix_fmt", "yuv420p", "-f", "rawvideo", "-"])
        frames = numpy.frombuffer(raw, numpy.uint8).reshape(-1, height * width * 3 // 2)[:, :height * width]
        for player in players:
            shot = OUT / f"{player}-seek-{target}.png"
            if not shot.exists():
                continue
            # The video fills the screen's height or width; crop it out of the screenshot by its shape.
            probe = subprocess.run(["ffprobe", "-v", "error", "-select_streams", "v", "-show_entries", "stream=width,height",
                                    "-of", "csv=p=0", str(shot)], capture_output=True, text=True, check=True).stdout
            screen_w, screen_h = (int(value) for value in probe.strip().split(","))
            video_w = min(screen_w, screen_h * 16 // 9)
            video_h = video_w * 9 // 16
            fit = f"crop={video_w}:{video_h}:{(screen_w - video_w) // 2}:{(screen_h - video_h) // 2},scale=1920:1080"
            shown = numpy.frombuffer(desktop.luma(["ffmpeg", "-v", "error", "-i", str(shot), "-vf", fit,
                                                   "-pix_fmt", "gray", "-f", "rawvideo", "-"]), numpy.uint8)
            scores = [numpy.corrcoef(shown.astype(numpy.float64), frame.astype(numpy.float64))[0, 1] for frame in frames]
            landings[player].append(int(numpy.argmax(scores)) - around)
    return landings


def summary(readings, landings, versions):
    def spread(values):
        values = sorted(values)
        if not values:
            return "| n/a | | | 0 |"
        p90 = values[min(len(values) - 1, round(0.9 * (len(values) - 1)))]
        return f"| {statistics.median(values):.1f} | {values[0]:.1f} to {values[-1]:.1f} | {p90:.1f} | {len(values)} |"

    lines = ["# KitePlayer against Media3 on Android", ""]
    lines += [f"- {player}: {version}" for player, version in versions.items()]
    first = next(iter(readings.values()), [])
    if first:
        lines.append(f"- phone: {first[0].get('device')}, Android {first[0].get('android')}")
    lines += ["", "| Player | Reading | Median | Smallest to largest | 90th percentile | Readings |",
              "|---|---|---|---|---|---|"]
    for player, rows in readings.items():
        lines.append(f"| {player} | open to first picture (ms) " + spread([row["open_ms"] for row in rows]))
        lines.append(f"| {player} | precise seek to its picture (ms) " +
                     spread([seek["ms"] for row in rows for seek in row["seeks"]]))
        lines.append(f"| {player} | dropped pictures in the steady run " + spread([row["dropped"] for row in rows]))
        lines.append(f"| {player} | processor time in the steady run (ms) " + spread([row["cpu_ms"] for row in rows]))
        lines.append(f"| {player} | peak PSS (MB) " + spread([row["peak_pss_kb"] / 1024 for row in rows]))
    if landings:
        lines += ["", "Seek landing, in frames from the target picture (0 is the target), at "
                  + ", ".join(f"{t} s" for t in desktop.TARGETS) + ":", ""]
        lines += [f"- {player}: {landings[player]}" for player in landings]
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--players", default="media3,kiteplayer")
    parser.add_argument("--version", help="the published KitePlayer version to measure")
    parser.add_argument("--staged", action="store_true", help="measure this checkout from build/verification-maven")
    parser.add_argument("--samples", type=int, default=5)
    parser.add_argument("--warmup", type=int, default=3)
    parser.add_argument("--steady-seconds", type=int, default=60)
    parser.add_argument("--no-build", action="store_true", help="install the APK that is already built")
    args = parser.parse_args()
    players = args.players.split(",")
    OUT.mkdir(parents=True, exist_ok=True)
    if not desktop.CLIP.exists():
        print("making the clip", flush=True)
        desktop.OUT.mkdir(parents=True, exist_ok=True)
        subprocess.check_call([*desktop.CLIP_RECIPE, str(desktop.CLIP)])
    if not args.no_build:
        build(args)
    install()
    failed = [player for player in players if not run(player, args)]
    results = OUT / "results.jsonl"
    adb("pull", f"{REMOTE}/results.jsonl", str(results))
    readings = {player: [] for player in players}
    versions = {}
    for line in results.read_text().splitlines():
        row = json.loads(line)
        readings.setdefault(row["player"], []).append(row)
        versions[row["player"]] = row["version"]
    text = summary(readings, match(players), versions)
    (OUT / "summary.md").write_text(text)
    print(text)
    if failed:
        print("these players stopped before the end: " + ", ".join(failed), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
