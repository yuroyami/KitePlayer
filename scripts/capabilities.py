#!/usr/bin/env python3
"""Builds docs/capabilities.md from the code, and fails when the committed copy differs (#926).

The README's platform tables were written by hand and drifted from the module files. This reads
two things that are facts of the code, and one that only a run shows:

  - the platforms each published module's module.yaml declares, and
  - the capability flags each video renderer overrides, listed in FLAGS below. A flag of
    VideoRenderer that is in neither FLAGS nor NOT_SHOWN stops the script (#1236).

    python3 scripts/capabilities.py           # exits 1, naming the drift, when docs/capabilities.md is stale
    python3 scripts/capabilities.py --write   # writes docs/capabilities.md again

Add --web-log build/web-tests/kiteplayer-ffmpeg-wasmJsBrowser.log to either one to compare or write
which test clips play in a browser too. The web job of CI does that with its own log. Without a log,
that table stays as it is (#1166).
"""
import argparse
import pathlib
import re
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parents[1]
DOC = ROOT / "docs/capabilities.md"

# The platform columns, each a name a reader knows and the targets it stands for.
COLUMNS = [
    ("Android", ["android"]),
    ("Desktop JVM", ["jvm"]),
    ("iOS", ["iosArm64", "iosSimulatorArm64", "iosX64"]),
    ("macOS", ["macosArm64"]),
    ("tvOS", ["tvosArm64", "tvosSimulatorArm64"]),
    ("watchOS", ["watchosArm64", "watchosDeviceArm64", "watchosSimulatorArm64"]),
    ("Linux", ["linuxX64", "linuxArm64"]),
    ("Windows", ["mingwX64"]),
    ("Android Native", ["androidNativeArm32", "androidNativeArm64", "androidNativeX64", "androidNativeX86"]),
    ("Web (wasmJs)", ["wasmJs"]),
    ("JS", ["js"]),
]

# The renderer folders, and the platform each one draws on.
RENDERER_SOURCES = ["kiteplayer-output", "kiteplayer-compose-video"]

# Each flag, its default in VideoRenderer, and how the table names an override.
FLAGS = [
    ("appliesAdjustments", "picture controls", True),
    ("appliesGamma", "gamma", True),
    ("showsHdr", "HDR on an HDR screen", False),
    ("projects", "360 degree video", False),
    ("blendsFrames", "smooth motion", False),
    ("composesDolbyVision", "Dolby Vision on the GPU", False),
    ("appliesRenderQuality", "render quality settings", True),
    ("drawsAnaglyph", "3D as anaglyph", False),
]

# The flags of VideoRenderer that only the engine cares about, so the table leaves them out.
NOT_SHOWN = {
    "accepts",  # a question about one frame
    "flashGuardChoosesDecoder",  # whether a change of the flash guard builds the decoder again
    "framesHeldPicture",  # whether a paused picture follows a zoom by itself
    "redrawsHeldPicture",  # whether a paused picture follows a change by itself
}

INTERFACE = ROOT / "kiteplayer-core/src/io/github/yuroyami/kiteplayer/spi/VideoRenderer.kt"

# What the table says for a flag whose override is computed rather than a constant.
CONDITIONAL = {
    "appliesAdjustments": "only without a MediaCodec target",
    "showsHdr": "when the screen and the stream allow",
    "blendsFrames": "when the display reports its refresh rate",
    "drawsAnaglyph": "except on Android",
}

# A computed override whose condition differs for one renderer.
CONDITIONAL_BY_CLASS = {
    ("KiteVideoRenderer", "blendsFrames"): "on Android, when the display reports its refresh rate",
}


WEB_HEADING = "## Formats on the web"

# What each clip of the format tests holds.
WEB_CLIPS = {
    "sync1080p30.mp4": "MP4, H.264 and AAC",
    "baseline.mkv": "Matroska, H.264 and AAC",
    "multitrack.mkv": "Matroska, two sound and two SubRip tracks",
    "vp9.webm": "WebM, VP9 and Opus",
    "mpeg4part2.mp4": "MP4, MPEG-4 Part 2 and AAC",
    "hevc4k10.mp4": "MP4, HEVC 10-bit",
    "rotated90ccw.mp4": "MP4, a rotated picture",
    "truevfr720.mp4": "MP4, a variable frame rate",
    "tsoffset1400.ts": "MPEG-TS, H.264 and AAC",
    "subbed.mkv": "Matroska, an ASS track",
    "chapters.mkv": "Matroska, chapters",
    "surround51.mp4": "MP4, AAC 5.1",
    "audio-aac.m4a": "M4A, AAC",
    "audio-mp3.mp3": "MP3",
    "audio-flac.flac": "FLAC",
    "av1.mkv": "Matroska, AV1 and Opus",
    "avi-mpeg4.avi": "AVI, MPEG-4 Part 2 and MP3",
    "wmv-msmpeg4.wmv": "WMV, MS MPEG-4 and WMA",
    "flv-flv1.flv": "FLV, Sorenson H.263 and MP3",
    "vob-mpeg2.vob": "VOB, MPEG-2 and AC-3",
    "audio-eac3.mkv": "Matroska, E-AC-3",
    "audio-dts.mkv": "Matroska, DTS",
    "audio-truehd.mkv": "Matroska, TrueHD",
    "audio-alac.m4a": "M4A, ALAC",
    "asssubbed.mkv": "Matroska, an ASS track and no sound",
}


def published_modules():
    out = subprocess.run([str(ROOT / "scripts/published-modules.sh")], capture_output=True, text=True, check=True)
    return [line for line in out.stdout.split() if line]


def platforms_of(module):
    text = (ROOT / module / "module.yaml").read_text()
    inline = re.search(r"^\s+platforms:\s*\[([^\]]*)\]", text, re.M)
    if inline:
        return {p.strip() for p in inline.group(1).split(",") if p.strip()}
    listed = re.search(r"^\s+platforms:\s*\n((?:\s+-\s+\w+\s*\n)+)", text, re.M)
    return set(re.findall(r"-\s+(\w+)", listed.group(1))) if listed else set()


def cell(declared, targets):
    have = [t for t in targets if t in declared]
    if not have:
        return ""
    if len(have) == len(targets):
        return "✓"
    return ", ".join(have)


def check_flags():
    """Stops when VideoRenderer has a flag that this script does not know, or the other way round."""
    text = INTERFACE.read_text()
    start = text.index("public interface VideoRenderer ")
    body = text[start: text.index("\n}\n", start)]
    declared = set(re.findall(r"^    public (?:val|fun) (\w+)(?:\([^)]*\))?: Boolean\s*(?:get\(\)\s*)?=", body, re.M))
    known = {flag for flag, _, _ in FLAGS} | NOT_SHOWN
    for flag in sorted(declared - known):
        print(f"VideoRenderer.{flag} is not in scripts/capabilities.py. Add it to FLAGS, or to NOT_SHOWN with a reason.")
    for flag in sorted(known - declared):
        print(f"scripts/capabilities.py names {flag}, which VideoRenderer does not declare.")
    if declared != known:
        sys.exit(1)


def renderers():
    """Every class that is a VideoRenderer and can be on screen, with its folder and flag overrides.

    A class's supertypes follow its constructor, which can span many lines, so each line that
    names `VideoRenderer` in a supertype clause (one that starts with `)` or holds `class`) is
    given to the nearest class above it. An internal renderer counts, because Compose draws
    through one. A private one is a stand-in that draws nothing.
    """
    found = []
    for module in RENDERER_SOURCES:
        for path in sorted((ROOT / module).glob("src*/**/*.kt")):
            text = path.read_text()
            lines = text.splitlines()
            last_class = None
            starts = []
            for number, line in enumerate(lines):
                declared = re.match(r"^(?:public |internal |private )?(?:open |abstract |data )?class (\w+)", line)
                if declared:
                    last_class = (declared.group(1), number)
                clause = line.lstrip().startswith(")") or declared
                if last_class and clause and re.search(r":\s*(?:[\w.<>, ()]*,\s*)?(?:[\w.]+\.)?VideoRenderer\b(?!Factory)", line):
                    hidden = re.match(r"^private ", lines[last_class[1]])
                    if not hidden and (not starts or starts[-1][0] != last_class[0]):
                        starts.append(last_class)
            for index, (name, number) in enumerate(starts):
                # The class body runs to the next top-level class, object or function.
                rest = "\n".join(lines[number + 1:])
                end = re.search(r"^(?:public |internal |private )?(?:open |abstract |data )?(?:class|object|fun|interface) ", rest, re.M)
                body = "\n".join(lines[number:]) if not end else lines[number] + "\n" + rest[: end.start()]
                flags = {}
                for flag, _, default in FLAGS:
                    if flag == "projects":
                        flags[flag] = "yes" if re.search(r"override fun projects\(", body) else "no"
                        continue
                    over = re.search(rf"override val {flag}: Boolean(?:\s*get\(\))?\s*(?:=\s*(true|false)\b)?", body)
                    if not over and flag == "appliesGamma":
                        # Its default is the renderer's own answer for the other controls (#1424).
                        flags[flag] = flags["appliesAdjustments"]
                    elif not over:
                        flags[flag] = "yes" if default else "no"
                    elif over.group(1):
                        flags[flag] = "yes" if over.group(1) == "true" else "no"
                    else:
                        flags[flag] = CONDITIONAL_BY_CLASS.get((name, flag), CONDITIONAL[flag])
                folder = path.relative_to(ROOT / module).parts[0]
                platform = folder.removeprefix("src@") if folder != "src" else "common"
                found.append((name, module, platform, flags))
    return sorted(found, key=lambda r: (r[1], r[2], r[0]))


def web_rows(log):
    """The rows of the web table, from the MATRIX lines that the browser test prints."""
    rows = []
    for found in re.finditer(r"MATRIX (PASS|FAIL) \w+\s+(\S+)\s+\[.*?\] (.*)", log):
        verdict, clip, outcome = found.groups()
        if clip.startswith("torture-"):
            continue  # Damaged on purpose, so it says nothing about a format.
        if clip not in WEB_CLIPS:
            sys.exit(f"capabilities.py: WEB_CLIPS does not say what {clip} holds")
        plays = verdict == "PASS" and re.match(r"video [1-9]|video 0, audio [1-9]", outcome)
        rows.append(f"| {WEB_CLIPS[clip]} | `{clip}` | {'yes' if plays else 'no'} |")
    if not rows:
        sys.exit("capabilities.py: the web log has no MATRIX line")
    return sorted(set(rows))


def kept_web_rows():
    """The rows that the page has now, for a run with no web log."""
    text = DOC.read_text() if DOC.is_file() else ""
    return re.findall(r"^\| .* \| `.*` \| (?:yes|no) \|$", text.partition(WEB_HEADING)[2], re.M)


def build(web):
    lines = [
        "# Capabilities",
        "",
        "Built from the code by `scripts/capabilities.py`; do not edit by hand. CI fails when it",
        "differs from the module files and the renderers (#926). The README's platform section says",
        "what each platform means for an app, and links here for the full picture.",
        "",
        "## Modules and platforms",
        "",
        "A tick is every target of the platform; otherwise the cell names the targets the module builds for.",
        "",
        "| Module | " + " | ".join(name for name, _ in COLUMNS) + " |",
        "| --- | " + " | ".join(":---:" for _ in COLUMNS) + " |",
    ]
    for module in published_modules():
        declared = platforms_of(module)
        if not declared:
            continue
        lines.append(f"| `{module}` | " + " | ".join(cell(declared, targets) for _, targets in COLUMNS) + " |")
    lines += [
        "",
        "## Video renderers",
        "",
        "What each renderer says it does, which is what the engine reads to warn an app that a",
        "setting has no effect. `VideoRenderer` applies picture controls unless a renderer says",
        "otherwise. It shows no HDR and no 360 degree view, and mixes no frames for smooth motion,",
        "unless it says it does. It applies render quality settings unless it says otherwise, and draws",
        "no 3D anaglyph unless it says it does.",
        "",
        "| Renderer | Module | Source folder | " + " | ".join(label[0].upper() + label[1:] for _, label, _ in FLAGS) + " |",
        "| --- | --- | --- | " + " | ".join("---" for _ in FLAGS) + " |",
    ]
    for name, module, platform, flags in renderers():
        lines.append(f"| `{name}` | `{module}` | `{platform}` | " + " | ".join(flags[f] for f, _, _ in FLAGS) + " |")
    lines += [
        "",
        WEB_HEADING,
        "",
        "Which clips of the format tests play in headless Chrome, from the output of the web job of CI,",
        "which fails when a row changes (#1166). A clip that plays gives pictures or sound, seeks and",
        "goes on. Every other platform plays all of them.",
        "",
        "| Format | Clip | Plays on the web |",
        "| --- | --- | --- |",
        *web,
        "",
    ]
    return "\n".join(lines)


def main() -> int:
    check_flags()
    args = argparse.ArgumentParser(description="Builds or checks docs/capabilities.md")
    args.add_argument("--write", action="store_true")
    args.add_argument("--web-log", type=pathlib.Path)
    args = args.parse_args()
    fresh = build(web_rows(args.web_log.read_text(errors="replace")) if args.web_log else kept_web_rows())
    if args.write:
        DOC.write_text(fresh)
        print(f"wrote {DOC.relative_to(ROOT)}")
        return 0
    current = DOC.read_text() if DOC.is_file() else ""
    if current == fresh:
        print("docs/capabilities.md matches the code")
        return 0
    import difflib
    sys.stdout.writelines(difflib.unified_diff(current.splitlines(True), fresh.splitlines(True), "docs/capabilities.md", "from the code"))
    print("\ndocs/capabilities.md differs from the code. Run python3 scripts/capabilities.py --write (#926).")
    return 1


if __name__ == "__main__":
    sys.exit(main())
