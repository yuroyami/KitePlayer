#!/usr/bin/env python3
"""Measures KitePlayer against AVPlayer on an iPhone (#692).

The iOS sample app holds both players behind its `--compare` launch argument. Install a release
build of it first (see docs/comparison-phones.md). This script then copies the desktop
comparison's clip to the app, runs AVPlayer and KitePlayer in turn, and pulls the readings back.

    scripts/comparison-iphone.py --device <devicectl id>
    scripts/comparison-iphone.py --device <id> --samples 3 --steady-seconds 20

`xcrun devicectl list devices` lists the ids. Everything goes to build/comparison/iphone:
results.jsonl and summary.md.
"""
import argparse
import importlib.util
import json
import statistics
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "build" / "comparison" / "iphone"
BUNDLE = "io.github.yuroyami.kiteplayer.sample.ios"

_spec = importlib.util.spec_from_file_location("desktop", ROOT / "scripts" / "player-comparison.py")
desktop = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(desktop)


def devicectl(device, command, *args):
    """Runs `xcrun devicectl device <command>` on one phone. --device goes before any `--`."""
    subprocess.run(["xcrun", "devicectl", "device", *command, "--device", device, *args], check=True)


def container(device, direction, source, destination):
    devicectl(device, ["copy", direction], "--domain-type", "appDataContainer", "--domain-identifier", BUNDLE,
              "--source", str(source), "--destination", str(destination))


def spread(values):
    # AVPlayer has no count of dropped pictures for a file on the phone, and the app writes null (#1280).
    if values and all(value is None for value in values):
        return "| not reported | | | 0 |"
    values = sorted(value for value in values if value is not None)
    if not values:
        return "| n/a | | | 0 |"
    p90 = values[min(len(values) - 1, round(0.9 * (len(values) - 1)))]
    return f"| {statistics.median(values):.1f} | {values[0]:.1f} to {values[-1]:.1f} | {p90:.1f} | {len(values)} |"


def summary(readings, kiteplayer_version):
    lines = ["# KitePlayer against AVPlayer on iPhone", ""]
    first = next((rows[0] for rows in readings.values() if rows), None)
    if first:
        lines.append(f"- phone: {first['device']}")
    for player, rows in readings.items():
        if rows:
            version = rows[0]["version"] + (f" {kiteplayer_version}" if player == "kiteplayer" and kiteplayer_version else "")
            lines.append(f"- {player}: {version}")
    lines += ["", "| Player | Reading | Median | Smallest to largest | 90th percentile | Readings |",
              "|---|---|---|---|---|---|"]
    for player, rows in readings.items():
        seeks = [seek for row in rows for seek in row["seeks"]]
        lines.append(f"| {player} | open to first picture (ms) " + spread([row["open_ms"] for row in rows]))
        lines.append(f"| {player} | precise seek (ms) " + spread([seek["ms"] for seek in seeks]))
        lines.append(f"| {player} | seek landing minus target (ms) " +
                     spread([seek["landed_ms"] - seek["target_ms"] for seek in seeks]))
        lines.append(f"| {player} | dropped pictures in the steady run " + spread([row["dropped"] for row in rows]))
        lines.append(f"| {player} | processor time in the steady run (ms) " + spread([row["cpu_ms"] for row in rows]))
        lines.append(f"| {player} | peak footprint (MB) " + spread([row["peak_footprint_kb"] / 1024 for row in rows]))
    lines += ["", "The landing is where each player's own clock says it stopped. One frame of the clip is 33.3 ms."]
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--device", required=True, help="the phone's id from `xcrun devicectl list devices`")
    parser.add_argument("--players", default="avplayer,kiteplayer")
    parser.add_argument("--samples", type=int, default=5)
    parser.add_argument("--warmup", type=int, default=3)
    parser.add_argument("--steady-seconds", type=int, default=60)
    parser.add_argument("--kiteplayer-version", help="the version of the installed build, written into the report")
    args = parser.parse_args()
    OUT.mkdir(parents=True, exist_ok=True)
    if not desktop.CLIP.exists():
        print("making the clip", flush=True)
        desktop.OUT.mkdir(parents=True, exist_ok=True)
        subprocess.check_call([*desktop.CLIP_RECIPE, str(desktop.CLIP)])
    container(args.device, "to", desktop.CLIP, "Documents/clip.mp4")
    players = args.players.split(",")
    for index, player in enumerate(players):
        print(f"running {player}", flush=True)
        # --console waits for the app to exit, which it does after its last round.
        launch = ["--console", "--terminate-existing", BUNDLE, "--",
                  "--compare", player, "--warmup", str(args.warmup), "--samples", str(args.samples),
                  "--steady", str(args.steady_seconds)]
        if index == 0:
            launch.append("--fresh")
        devicectl(args.device, ["process", "launch"], *launch)
    results = OUT / "results.jsonl"
    container(args.device, "from", "Documents/comparison.jsonl", results)
    readings = {player: [] for player in players}
    for line in results.read_text().splitlines():
        row = json.loads(line)
        readings.setdefault(row["player"], []).append(row)
    text = summary(readings, args.kiteplayer_version)
    (OUT / "summary.md").write_text(text)
    print(text)
    missing = [player for player in players if len(readings.get(player, [])) < args.samples]
    if missing:
        print("these players did not finish every round: " + ", ".join(missing), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
