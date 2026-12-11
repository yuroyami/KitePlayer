#!/usr/bin/env python3
"""The desktop half of the player comparison (#692): KitePlayer on the JVM against mpv and VLC.

Each player gets the same clip, software decoding, no window and no sound card, and is read through
its own interface: KitePlayer through PlayerComparisonTest, mpv through its JSON IPC socket, VLC
through its remote control socket and its log. The method and the limits of the numbers are in
docs/comparison.md. This measures and reports; it gates nothing.

    scripts/player-comparison.py [--players kiteplayer,mpv,vlc] [--samples 5] [--warmup 3]
                                 [--steady-seconds 60] [--gate] [--write-baseline RELEASE]

Writes build/comparison/results.jsonl (every reading), build/comparison/summary.md (the tables)
and build/comparison/machine.txt. Needs ffmpeg, mpv and VLC, and numpy for the picture match. On
Ubuntu: apt-get install mpv vlc-bin vlc-plugin-base. On macOS: brew install ffmpeg mpv and
brew install --cask vlc; VLC is found on the path, then in /Applications, or where the VLC
variable names it. Processor time and memory come from /proc where it exists and from ps on
macOS. VLC refuses to run as root, so as root it runs as `nobody` through runuser.

--gate holds KitePlayer to its own previous release, recorded in comparison-baseline.json by
--write-baseline, from this run or, with --baseline-from DIR, from a downloaded workflow artifact: every seek must land exactly, and a reading more than 20 % worse than the
previous release's median is run again once with KitePlayer alone and fails if it is still worse.
The other players are never gated.
"""

import argparse
import json
import os
import platform
import re
import shutil
import socket
import statistics
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "build" / "comparison"
CLIP = OUT / "clip.mp4"
# Odd whole seconds in a clip with a keyframe every two seconds: each target sits a second past a
# keyframe, so a precise seek decodes 30 pictures it does not show. Whole seconds because VLC's
# remote control takes no fraction.
TARGETS = [5, 9, 13, 17, 21, 27, 33, 41, 47, 53]
CLIP_RECIPE = [
    "ffmpeg", "-v", "error", "-y",
    "-f", "lavfi", "-i", "testsrc2=size=1920x1080:rate=30:duration=70",
    "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=70",
    "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
    "-g", "60", "-keyint_min", "60", "-sc_threshold", "0",
    "-c:a", "aac", "-b:a", "128k", "-shortest",
]
CLOCK_TICKS = os.sysconf("SC_CLK_TCK")
HAS_PROC = Path("/proc/self/stat").exists()
# VLC as Homebrew's cask installs it on macOS, unless it is on the path or VLC names it.
VLC = os.environ.get("VLC") or shutil.which("vlc") or "/Applications/VLC.app/Contents/MacOS/VLC"
# What the self-gate holds KitePlayer to: its own previous release, recorded on the same runner.
BASELINE = ROOT / "comparison-baseline.json"
# The readings the self-gate compares with the previous release, each as the median of its run.
# A reading more than 20 % worse is run again once, alone, and fails the gate if it is still worse.
GATED = ["open_to_first_frame_ms", "seek_to_first_frame_ms", "cpu_ms", "peak_rss_mib"]
WORSE_BY = 1.20

results = []


def record(player, metric, sample, value, target=None):
    line = {"player": player, "metric": metric, "sample": sample, "value": value}
    if target is not None:
        line["target"] = target
    results.append(line)
    with open(OUT / "results.jsonl", "a") as handle:
        handle.write(json.dumps(line) + "\n")


def ps(pid, field):
    """One `ps` column for a process, for systems with no /proc such as macOS."""
    return subprocess.run(["ps", "-o", f"{field}=", "-p", str(pid)], capture_output=True, text=True).stdout.strip()


def cpu_ms(pid):
    """User and system time of every thread of the process."""
    if HAS_PROC:
        fields = Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()
        return (int(fields[11]) + int(fields[12])) * 1000 / CLOCK_TICKS
    # macOS prints [[days-]hours:]minutes:seconds.hundredths.
    text = ps(pid, "time")
    days, _, clock = text.rpartition("-")
    seconds = 0.0
    for part in clock.split(":"):
        seconds = seconds * 60 + float(part)
    return (seconds + (int(days) * 86400 if days else 0)) * 1000


def rss_kib(pid):
    if HAS_PROC:
        for line in Path(f"/proc/{pid}/status").read_text().splitlines():
            if line.startswith("VmRSS:"):
                return int(line.split()[1])
        return 0
    text = ps(pid, "rss")
    if not text:
        raise OSError(f"no process {pid}")
    return int(text)


class Sampler:
    """Peak resident memory of a process, read every 200 ms, as the KitePlayer harness reads its own."""

    def __init__(self, pid):
        self.pid, self.peak, self.running = pid, 0, True
        self.thread = threading.Thread(target=self.run, daemon=True)
        self.thread.start()

    def run(self):
        while self.running:
            try:
                self.peak = max(self.peak, rss_kib(self.pid))
            except OSError:
                return
            time.sleep(0.2)

    def stop(self):
        self.running = False
        self.thread.join()
        return self.peak


# --- mpv -----------------------------------------------------------------------------------------

MPV_FLAGS = ["--no-config", "--vo=null", "--ao=null", "--hwdec=no", "--msg-level=all=warn"]


class Mpv:
    def __init__(self, extra):
        self.dir = tempfile.mkdtemp()
        self.sock = os.path.join(self.dir, "mpv.sock")
        self.proc = subprocess.Popen(["mpv", *MPV_FLAGS, f"--input-ipc-server={self.sock}", *extra],
                                     stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        deadline = time.monotonic() + 10
        while not os.path.exists(self.sock):
            if time.monotonic() > deadline:
                raise RuntimeError("mpv opened no IPC socket")
            time.sleep(0.005)
        self.conn = socket.socket(socket.AF_UNIX)
        self.conn.connect(self.sock)
        self.file = self.conn.makefile("rwb")
        self.request = 0

    def send(self, *command):
        self.request += 1
        self.file.write((json.dumps({"command": list(command), "request_id": self.request}) + "\n").encode())
        self.file.flush()
        return self.request

    def wait_event(self, name):
        while True:
            message = json.loads(self.file.readline())
            if message.get("event") == name:
                return message

    def get(self, name):
        return self.get_reply(self.send("get_property", name))

    def get_reply(self, request):
        while True:
            message = json.loads(self.file.readline())
            if message.get("request_id") == request and "event" not in message:
                return message.get("data")

    def close(self):
        try:
            self.send("quit")
        except OSError:
            pass
        self.proc.wait(timeout=10)
        shutil.rmtree(self.dir, ignore_errors=True)


def mpv_latency(warmup, samples):
    mpv = Mpv(["--idle=yes", "--pause=yes", "--hr-seek=yes"])
    try:
        for round_ in range(warmup + samples):
            sample = round_ - warmup
            start = time.monotonic()
            mpv.send("loadfile", str(CLIP))
            mpv.wait_event("playback-restart")
            if sample >= 0:
                record("mpv", "open_to_first_frame_ms", sample, (time.monotonic() - start) * 1000)
            for target in TARGETS:
                asked = time.monotonic()
                mpv.send("seek", target, "absolute+exact")
                mpv.wait_event("playback-restart")
                shown = time.monotonic()
                position = mpv.get("time-pos")
                if sample >= 0:
                    record("mpv", "seek_to_first_frame_ms", sample, (shown - asked) * 1000, target)
                    record("mpv", "seek_landing_error_ms", sample, round((position - target) * 1000, 3), target)
                if sample == 0:
                    # The picture on its screen, taken after the reading, for match_frames.
                    shot = OUT / f"mpv-seek-{target}.png"
                    shot.unlink(missing_ok=True)
                    mpv.get_reply(mpv.send("screenshot-to-file", str(shot), "video"))
            mpv.send("stop")
            mpv.wait_event("idle")
    finally:
        mpv.close()


def mpv_steady(sample, seconds):
    start = time.monotonic()
    mpv = Mpv([str(CLIP)])
    sampler = Sampler(mpv.proc.pid)
    try:
        time.sleep(max(0.0, seconds - (time.monotonic() - start)))
        cpu = cpu_ms(mpv.proc.pid)
        wall = (time.monotonic() - start) * 1000
        record("mpv", "cpu_ms", sample, cpu)
        record("mpv", "cpu_percent_of_one_core", sample, 100 * cpu / wall)
        record("mpv", "peak_rss_mib", sample, sampler.stop() / 1024)
        record("mpv", "frames_shown", sample, mpv.get("estimated-frame-number"))
        record("mpv", "frames_late_over_one_interval", sample, mpv.get("vo-delayed-frame-count"))
        record("mpv", "dropped_late", sample, mpv.get("frame-drop-count"))
        record("mpv", "dropped_decode", sample, mpv.get("decoder-frame-drop-count"))
        record("mpv", "decode_path", sample, 0 if mpv.get("hwdec-current") in ("no", None, "") else 1)
    finally:
        sampler.running = False
        mpv.close()


# --- VLC -----------------------------------------------------------------------------------------

VLC_FLAGS = ["-I", "oldrc", "--rc-fake-tty", "--vout=vdummy", "--aout=adummy", "--avcodec-hw=none",
             "--no-video-title-show", "--no-osd", "-vv"]


class Vlc:
    def __init__(self, extra):
        self.dir = tempfile.mkdtemp()
        os.chmod(self.dir, 0o777)
        self.sock = os.path.join(self.dir, "vlc.sock")
        self.runuser = os.geteuid() == 0
        prefix = ["runuser", "-u", "nobody", "--"] if self.runuser else []
        self.proc = subprocess.Popen([*prefix, VLC, *VLC_FLAGS, "--rc-unix", self.sock, *extra],
                                     stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True,
                                     errors="replace", cwd=self.dir)
        self.lines = []
        self.lock = threading.Condition()
        threading.Thread(target=self.read_log, daemon=True).start()
        deadline = time.monotonic() + 10
        while not os.path.exists(self.sock):
            if time.monotonic() > deadline:
                raise RuntimeError("VLC opened no remote control socket")
            time.sleep(0.005)
        self.conn = socket.socket(socket.AF_UNIX)
        self.conn.connect(self.sock)
        self.conn.settimeout(5)
        self.pid = self.find_pid()

    def find_pid(self):
        """The VLC process itself, which runuser starts as its child."""
        if not self.runuser:
            return self.proc.pid
        for _ in range(500):
            for task in Path(f"/proc/{self.proc.pid}/task").iterdir():
                children = (task / "children").read_text().split()
                for child in children:
                    if Path(f"/proc/{child}/comm").read_text().strip() == "vlc":
                        return int(child)
            time.sleep(0.01)
        raise RuntimeError("no VLC process under runuser")

    def read_log(self):
        for line in self.proc.stderr:
            with self.lock:
                self.lines.append((time.monotonic(), line.rstrip()))
                self.lock.notify_all()

    def wait_log(self, needle, since, timeout=30):
        deadline = time.monotonic() + timeout
        with self.lock:
            while True:
                for at, line in self.lines:
                    if at >= since and needle in line:
                        return at
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise RuntimeError(f"VLC logged no '{needle}'")
                self.lock.wait(remaining)

    def send(self, command):
        self.conn.sendall((command + "\n").encode())

    def ask(self, command, until):
        self.drain()
        self.send(command)
        text = ""
        while until not in text:
            text += self.conn.recv(65536).decode(errors="replace")
        return text

    def drain(self):
        self.conn.settimeout(0.05)
        try:
            while self.conn.recv(65536):
                pass
        except (socket.timeout, BlockingIOError):
            pass
        finally:
            self.conn.settimeout(5)

    def close(self):
        try:
            self.send("quit")
            self.proc.wait(timeout=10)
        except Exception:
            self.proc.kill()
        shutil.rmtree(self.dir, ignore_errors=True)


def vlc_stats(text):
    def number(label):
        match = re.search(rf"{label}\s*:\s*(\d+)", text)
        return int(match.group(1)) if match else None
    return number("video decoded"), number("frames displayed"), number("frames lost")


def vlc_latency(warmup, samples):
    # VLC applies no seek while paused, so its seeks run while it plays. Its log marks the open's
    # first decoded picture ("Received first picture") and the moment a seek's decoders hold the
    # target ("Decoder wait done"), after the pictures before the target were decoded and dropped.
    # One VLC process per round: a second item in one process stopped logging part way through
    # its seeks on this machine, so a round starts from a fresh, idle process.
    for round_ in range(warmup + samples):
        sample = round_ - warmup
        vlc = Vlc([])
        try:
            time.sleep(0.5)
            start = time.monotonic()
            vlc.send(f"add file://{CLIP}")
            first = vlc.wait_log("Received first picture", start)
            if sample >= 0:
                record("vlc", "open_to_first_frame_ms", sample, (first - start) * 1000)
            time.sleep(0.5)
            for target in TARGETS:
                asked = time.monotonic()
                vlc.send(f"seek {target}")
                try:
                    shown = vlc.wait_log("Decoder wait done", asked, timeout=10)
                except RuntimeError:
                    with vlc.lock:
                        tail = [line for at, line in vlc.lines if at >= asked and "lua" not in line][-15:]
                    print(f"vlc: round {round_} seek {target}: no 'Decoder wait done'; last lines:", *tail, sep="\n  ", flush=True)
                    if sample >= 0:
                        record("vlc", "seek_without_reading", sample, 1, target)
                    continue
                if sample >= 0:
                    record("vlc", "seek_to_first_frame_ms", sample, (shown - asked) * 1000, target)
                time.sleep(0.3)
        finally:
            vlc.close()


def vlc_steady(sample, seconds):
    start = time.monotonic()
    vlc = Vlc([f"file://{CLIP}"])
    sampler = Sampler(vlc.pid)
    try:
        time.sleep(max(0.0, seconds - (time.monotonic() - start)))
        cpu = cpu_ms(vlc.pid)
        wall = (time.monotonic() - start) * 1000
        decoded, displayed, lost = vlc_stats(vlc.ask("stats", "end of statistical info"))
        record("vlc", "cpu_ms", sample, cpu)
        record("vlc", "cpu_percent_of_one_core", sample, 100 * cpu / wall)
        record("vlc", "peak_rss_mib", sample, sampler.stop() / 1024)
        record("vlc", "frames_shown", sample, displayed)
        record("vlc", "dropped_late", sample, lost)
        with vlc.lock:
            hardware = any("using hw decoder" in line for _, line in vlc.lines)
        record("vlc", "decode_path", sample, 1 if hardware else 0)
    finally:
        sampler.running = False
        vlc.close()


# --- KitePlayer ----------------------------------------------------------------------------------

def kiteplayer(phase, sample, warmup, samples, seconds):
    out = OUT / "kiteplayer.jsonl"
    out.unlink(missing_ok=True)
    env = dict(os.environ,
               KITEPLAYER_COMPARISON_CLIP=str(CLIP), KITEPLAYER_COMPARISON_OUT=str(out),
               KITEPLAYER_COMPARISON_PHASE=phase, KITEPLAYER_COMPARISON_SAMPLE=str(sample),
               KITEPLAYER_COMPARISON_WARMUP=str(warmup), KITEPLAYER_COMPARISON_SAMPLES=str(samples),
               KITEPLAYER_COMPARISON_STEADY_SECONDS=str(seconds),
               KITEPLAYER_COMPARISON_TARGETS=" ".join(map(str, TARGETS)))
    log = OUT / f"kiteplayer-{phase}-{sample}.log"
    with open(log, "w") as handle:
        code = subprocess.call(
            ["./kotlin", "test", "-m", "kiteplayer", "-p", "jvm",
             "--include-classes=io.github.yuroyami.kiteplayer.PlayerComparisonTest"],
            cwd=ROOT, env=env, stdout=handle, stderr=subprocess.STDOUT)
    if code != 0 or not out.exists():
        raise RuntimeError(f"the KitePlayer run failed; see {log}")
    for line in out.read_text().splitlines():
        reading = json.loads(line)
        record(reading["player"], reading["metric"], reading["sample"], reading["value"], reading.get("target"))


# --- which picture each seek showed ----------------------------------------------------------------

def luma(command):
    raw = subprocess.run(command, capture_output=True, check=True).stdout
    return raw


def match_frames(players):
    """Finds which of the clip's pictures each player showed after each seek.

    The clip's own pictures from three before to three after the target come from ffmpeg's
    brightness plane. KitePlayer's kept plane is compared byte for byte, and an exact match is the
    frame hash the issue asks for. mpv's screenshot went through its own colour conversion, so it
    cannot match byte for byte: it is converted back to brightness and matched by correlation, which
    a change of range or matrix does not move. Each reading is the offset of the best match in
    frames, 0 meaning the target picture itself.
    """
    try:
        import numpy
    except ImportError:
        print("no numpy: the seek pictures are not matched", flush=True)
        return
    width, height, around = 1920, 1080, 3
    for target in TARGETS:
        start = target - around / 30 + 0.001
        # The decoder's own planes, not ffmpeg's "gray", which stretches brightness to full range.
        reference = luma(["ffmpeg", "-v", "error", "-ss", f"{start:.3f}", "-i", str(CLIP), "-frames:v", str(2 * around + 1),
                          "-pix_fmt", "yuv420p", "-f", "rawvideo", "-"])
        frames = numpy.frombuffer(reference, numpy.uint8).reshape(-1, height * width * 3 // 2)[:, :height * width]

        def best(picture):
            picture = picture.astype(numpy.float64)
            scores = [numpy.corrcoef(picture, frame.astype(numpy.float64))[0, 1] for frame in frames]
            index = int(numpy.argmax(scores))
            runner_up = max(score for i, score in enumerate(scores) if i != index)
            return index - around, float(scores[index]), float(scores[index] - runner_up)

        if "kiteplayer" in players and (OUT / f"kiteplayer-seek-{target}.y").exists():
            shown = numpy.frombuffer((OUT / f"kiteplayer-seek-{target}.y").read_bytes(), numpy.uint8)
            offset, _, _ = best(shown)
            exact = numpy.array_equal(shown, frames[around])
            record("kiteplayer", "seek_landing_frames", 0, offset, target)
            record("kiteplayer", "seek_frame_hash_matches_target", 0, 1 if exact else 0, target)
        if "mpv" in players and (OUT / f"mpv-seek-{target}.png").exists():
            shown = numpy.frombuffer(luma(["ffmpeg", "-v", "error", "-i", str(OUT / f"mpv-seek-{target}.png"),
                                           "-pix_fmt", "gray", "-f", "rawvideo", "-"]), numpy.uint8)
            offset, score, margin = best(shown)
            record("mpv", "seek_landing_frames", 0, offset, target)
            record("mpv", "seek_match_correlation", 0, round(score, 4), target)
            record("mpv", "seek_match_margin", 0, round(margin, 4), target)


# --- the report ----------------------------------------------------------------------------------

def version(command):
    try:
        return subprocess.run(command, capture_output=True, text=True, timeout=30).stdout.splitlines()[0].strip()
    except Exception as problem:
        return f"unknown ({problem})"


def machine():
    def sysctl(name):
        return subprocess.run(["sysctl", "-n", name], capture_output=True, text=True).stdout.strip()

    if Path("/proc/cpuinfo").exists():
        cpu = next((line.split(":", 1)[1].strip() for line in Path("/proc/cpuinfo").read_text().splitlines()
                    if line.startswith("model name")), platform.processor())
        memory = next(line.split(":", 1)[1].strip() for line in Path("/proc/meminfo").read_text().splitlines()
                      if line.startswith("MemTotal"))
        os_name = next((line.split("=", 1)[1].strip('"') for line in Path("/etc/os-release").read_text().splitlines()
                        if line.startswith("PRETTY_NAME=")), platform.platform())
    else:
        cpu = sysctl("machdep.cpu.brand_string") or platform.processor()
        memory = f"{int(sysctl('hw.memsize') or 0) // 1024} kB"
        os_name = f"macOS {platform.mac_ver()[0]}"
    commit = subprocess.run(["git", "rev-parse", "--short", "HEAD"], cwd=ROOT, capture_output=True, text=True).stdout.strip()
    vlc = f"runuser -u nobody -- '{VLC}' --version 2>/dev/null" if os.geteuid() == 0 else f"'{VLC}' --version 2>/dev/null"
    return {
        "date": time.strftime("%Y-%m-%d"),
        "commit": commit,
        "os": f"{os_name}, kernel {platform.release()}",
        "cpu": f"{cpu}, {os.cpu_count()} logical cores",
        "memory": memory,
        "load average at start": " ".join(f"{value:.2f}" for value in os.getloadavg()),
        "java": version(["bash", "-c", "java -version 2>&1 | grep -v '^Picked up'"]),
        "mpv": version(["mpv", "--version"]),
        "mpv's FFmpeg": next((line for line in subprocess.run(["mpv", "--version"], capture_output=True, text=True).stdout.splitlines()
                               if line.startswith("FFmpeg version")), "unknown"),
        "vlc": version(["bash", "-c", vlc]),
        "ffmpeg that made the clip": version(["ffmpeg", "-version"]),
    }


def describe(values):
    values = [value for value in values if value is not None]
    if not values:
        return "not read"
    values.sort()
    p90 = values[min(len(values) - 1, round(0.9 * (len(values) - 1)))]
    digits = 4 if max(abs(value) for value in values) < 1.5 and any(value % 1 for value in values) else 1
    return (f"{statistics.median(values):.{digits}f} ({values[0]:.{digits}f} to {values[-1]:.{digits}f}, "
            f"p90 {p90:.{digits}f}, n {len(values)})")


def summary(players, info):
    metrics = [
        ("open_to_first_frame_ms", "Open to first picture, ms"),
        ("seek_to_first_frame_ms", "Precise seek to first picture at the target, ms"),
        ("seek_landing_error_ms", "Seek landing against target, by the player's own clock, media ms"),
        ("seek_landing_frames", "Seek landing by the picture itself, frames from the target"),
        ("seek_frame_hash_matches_target", "Picture byte for byte the target's (1 yes)"),
        ("seek_match_correlation", "Correlation of the screenshot with its best match"),
        ("seek_match_margin", "How far the best match beat the next picture, in correlation"),
        ("cpu_percent_of_one_core", "Processor time over the steady run, % of one core"),
        ("cpu_ms", "Processor time over the steady run, ms"),
        ("peak_rss_mib", "Peak resident memory, MiB"),
        ("frames_shown", "Pictures shown in the steady run"),
        ("frames_late_over_one_interval", "Pictures shown more than one frame late"),
        ("dropped_late", "Pictures dropped as late (player's own count)"),
        ("dropped_decode", "Pictures dropped before decoding (player's own count)"),
        ("decode_path", "Hardware decoding used (0 means software)"),
    ]
    lines = ["# Player comparison run", ""]
    lines += [f"- {key}: {value}" for key, value in info.items()]
    lines += ["", "Each cell: median (min to max, p90, number of readings).", "",
              "| Measure | " + " | ".join(players) + " |", "|---" * (len(players) + 1) + "|"]
    for metric, label in metrics:
        cells = [describe([r["value"] for r in results if r["player"] == p and r["metric"] == metric]) for p in players]
        lines.append(f"| {label} | " + " | ".join(cells) + " |")
    return "\n".join(lines) + "\n"


def run(players, args):
    """One whole run: the open and seek rounds, the picture match, then the steady runs. Returns the machine."""
    results.clear()
    (OUT / "results.jsonl").unlink(missing_ok=True)
    info = machine()
    (OUT / "machine.txt").write_text("".join(f"{key}: {value}\n" for key, value in info.items()))
    for player in players:
        print(f"{player}: open and seek, {args.warmup} warm-up rounds and {args.samples} samples", flush=True)
        if player == "kiteplayer":
            kiteplayer("latency", 0, args.warmup, args.samples, args.steady_seconds)
        elif player == "mpv":
            mpv_latency(args.warmup, args.samples)
        elif player == "vlc":
            vlc_latency(args.warmup, args.samples)
    match_frames(players)
    # The steady runs take turns, one player at a time, so a change in the machine's load spreads
    # over all three rather than landing on one.
    for sample in range(args.samples):
        for player in players:
            print(f"{player}: steady run {sample + 1} of {args.samples}", flush=True)
            if player == "kiteplayer":
                kiteplayer("steady", sample, 0, 1, args.steady_seconds)
            elif player == "mpv":
                mpv_steady(sample, args.steady_seconds)
            elif player == "vlc":
                vlc_steady(sample, args.steady_seconds)
    return info


# --- the self-gate -------------------------------------------------------------------------------

def kiteplayer_medians():
    medians = {}
    for metric in GATED:
        values = [r["value"] for r in results if r["player"] == "kiteplayer" and r["metric"] == metric]
        if values:
            medians[metric] = statistics.median(values)
    return medians


def inexact_seeks():
    """Every KitePlayer seek that did not land exactly on its target. This part has no tolerance."""
    wrong = []
    for r in results:
        if r["player"] != "kiteplayer":
            continue
        if r["metric"] in ("seek_landing_error_ms", "seek_landing_frames") and r["value"] != 0:
            wrong.append(f"seek to {r['target']} s landed {r['value']} ({r['metric']}, sample {r['sample']})")
        if r["metric"] == "seek_frame_hash_matches_target" and r["value"] != 1:
            wrong.append(f"seek to {r['target']} s showed a picture that is not the target's byte for byte")
    return wrong


def worse(baseline):
    """The gated readings more than 20 % worse than the baseline's, as text."""
    now = kiteplayer_medians()
    return [f"{metric}: {now[metric]:.1f} against {baseline[metric]:.1f} at {baseline.get('release', 'the previous release')}"
            for metric in GATED if metric in now and metric in baseline and now[metric] > baseline[metric] * WORSE_BY]


def write_baseline(release, info):
    medians = kiteplayer_medians()
    BASELINE.write_text(json.dumps({"release": release, "commit": info["commit"], "date": info["date"],
                                    "cpu": info["cpu"], "os": info["os"], "kiteplayer": medians}, indent=2) + "\n")
    print(f"wrote {BASELINE.name} for {release}: {medians}", flush=True)


def gate(players, args, info):
    """The self-gate (#692): exact seeks, and no reading 20 % worse than the previous release.

    Only KitePlayer is gated, and only against itself: the other players change outside this
    project. A worse reading is run again once with KitePlayer alone; the gate fails only if it
    is still worse. Returns the exit code."""
    wrong = inexact_seeks()
    if wrong:
        print("GATE FAILED: a seek did not land exactly on its target", *wrong, sep="\n  ", flush=True)
        return 1
    if not BASELINE.exists():
        print(f"gate: no {BASELINE.name} yet, so there is no previous release to compare with. "
              f"Record one with --write-baseline RELEASE after a release run.", flush=True)
        return 0
    previous = json.loads(BASELINE.read_text())
    if previous.get("cpu") != info["cpu"]:
        print(f"gate: the previous release was measured on '{previous.get('cpu')}' and this run is on "
              f"'{info['cpu']}'. Timings from two machines are not comparable, so only the seeks were "
              f"checked. Record a baseline on this machine to compare timings.", flush=True)
        return 0
    first = worse(previous["kiteplayer"] | {"release": previous.get("release")})
    if not first:
        print("gate: no reading is 20 % worse than the previous release", flush=True)
        return 0
    print("gate: worse than the previous release; running KitePlayer again alone", *first, sep="\n  ", flush=True)
    (OUT / "summary.md").rename(OUT / "summary-first.md")
    (OUT / "results.jsonl").rename(OUT / "results-first.jsonl")
    run(["kiteplayer"], args)
    (OUT / "summary.md").write_text(summary(["kiteplayer"], machine()))
    second = worse(previous["kiteplayer"] | {"release": previous.get("release")})
    wrong = inexact_seeks()
    if second or wrong:
        print("GATE FAILED: still worse when run again alone", *(second + wrong), sep="\n  ", flush=True)
        return 1
    print("gate: the second run alone was within 20 % of the previous release", flush=True)
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--players", default="kiteplayer,mpv,vlc")
    parser.add_argument("--samples", type=int, default=5)
    parser.add_argument("--warmup", type=int, default=3)
    parser.add_argument("--steady-seconds", type=int, default=60)
    parser.add_argument("--gate", action="store_true",
                        help="hold KitePlayer to comparison-baseline.json, its previous release's medians")
    parser.add_argument("--write-baseline", metavar="RELEASE",
                        help="record this run's KitePlayer medians in comparison-baseline.json as RELEASE")
    parser.add_argument("--baseline-from", metavar="DIR",
                        help="with --write-baseline, take the medians from a finished run's results.jsonl and "
                             "machine.txt in DIR, such as the workflow's artifact, instead of measuring")
    args = parser.parse_args()
    players = args.players.split(",")
    if args.baseline_from:
        if not args.write_baseline:
            parser.error("--baseline-from needs --write-baseline RELEASE")
        source = Path(args.baseline_from)
        results.extend(json.loads(line) for line in (source / "results.jsonl").read_text().splitlines() if line)
        info = dict(line.split(": ", 1) for line in (source / "machine.txt").read_text().splitlines() if ": " in line)
        write_baseline(args.write_baseline, info)
        return 0
    OUT.mkdir(parents=True, exist_ok=True)
    if not CLIP.exists():
        print("making the clip", flush=True)
        subprocess.check_call([*CLIP_RECIPE, str(CLIP)])
    os.chmod(CLIP, 0o644)
    info = run(players, args)
    text = summary(players, info)
    (OUT / "summary.md").write_text(text)
    print(text)
    if args.write_baseline:
        write_baseline(args.write_baseline, info)
    return gate(players, args, info) if args.gate else 0


if __name__ == "__main__":
    sys.exit(main())
