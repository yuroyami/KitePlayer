#!/usr/bin/env python3
"""The held-out music corpus that scores the visualiser's detectors (#681).

The corpus lives outside the repository. Its annotations, its notes and the SHA-256 of its audio
archive are committed in kiteplayer-audioviz/corpus/; the audio is one archive, a release asset.

    scripts/audioviz-corpus.py fetch
        Downloads the archive, refuses it unless its SHA-256 is the pinned one, and unpacks the
        clips beside their annotations in kiteplayer-audioviz/corpus/. CorpusScoreTest then
        scores them.

    scripts/audioviz-corpus.py build --sources DIR
        Rebuilds the corpus from its three public sources: reads each licence from its primary
        source and stops if it is not CC BY 4.0, picks the clips with a fixed seed, writes their
        annotations and notes, and packs the clips into build/audioviz-corpus/ as the archive to
        upload. DIR caches the downloads. Needs ffmpeg and the pretty_midi package.

The three sources, each under CC BY 4.0 with a truth of its own (#681):

- Slakh2100, through BabySlakh, its official 20-song subset at 16 kHz (Zenodo 4603870): mixes
  rendered from MIDI, so beats and onsets are exact. It gates.
- The Groove MIDI Dataset (Magenta): drum performances recorded with their MIDI, so onsets are
  exact and beats are the click the drummer played to. It gates.
- GuitarSet (Zenodo 3371780): real guitar recordings annotated by hand and by a hexaphonic
  pickup. It reports only.

Nobody tunes on these clips: they are held out (docs/audioviz-standard.md).
"""

import argparse
import csv
import gzip
import hashlib
import html
import io
import json
import random
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.request
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CORPUS = ROOT / "kiteplayer-audioviz" / "corpus"
PIN = CORPUS / "corpus.sha256"
VERSION = "audioviz-corpus-v1"
ARCHIVE = f"{VERSION}.tar.gz"
RELEASE_URL = f"https://github.com/yuroyami/KitePlayer/releases/download/{VERSION}/{ARCHIVE}"
SEED = 681
CLIP_SECONDS = 30.0
# Onsets of one source closer than this to the onset before them count as that onset: a strummed
# chord, a flam or the instruments of one hit of a mix are one event to a listener and to the
# detector, which the scorer then matches one to one within 70 ms. Fixed before any scoring.
MERGE_SECONDS = 0.05

SLAKH = {"record": "4603870", "file": "babyslakh_16k.tar.gz", "md5": "311096dc2bde7d61c97e930edbfc7f78"}
GUITARSET = {"record": "3371780", "annotations": "annotation.zip", "annotations_md5": "b39b78e63d3446f2e54ddb7a54df9b10",
             "audio": "audio_mono-mic.zip"}
GROOVE_URL = "https://storage.googleapis.com/magentadata/datasets/groove/groove-v1.0.0.zip"
GROOVE_PAGE = "https://magenta.tensorflow.org/datasets/groove"
CC_BY = "Creative Commons Attribution 4.0 International (CC BY 4.0)"


# --- fetch ---------------------------------------------------------------------------------------

def pinned():
    for line in PIN.read_text().splitlines():
        if line and not line.startswith("#"):
            digest, name = line.split()
            if name == ARCHIVE:
                return digest
    raise SystemExit(f"{PIN} pins no {ARCHIVE}")


def fetch(_args):
    digest = pinned()
    with tempfile.TemporaryDirectory() as scratch:
        target = Path(scratch) / ARCHIVE
        print(f"downloading {RELEASE_URL}", flush=True)
        try:
            with urllib.request.urlopen(RELEASE_URL) as response, open(target, "wb") as out:
                shutil.copyfileobj(response, out)
        except Exception as problem:
            raise SystemExit(f"could not download the corpus archive ({problem}). The owner uploads it as the "
                             f"asset {ARCHIVE} of the release {VERSION}; build it with "
                             f"`scripts/audioviz-corpus.py build --sources DIR`.")
        got = hashlib.sha256(target.read_bytes()).hexdigest()
        if got != digest:
            raise SystemExit(f"{ARCHIVE} has SHA-256 {got}, and {PIN.name} pins {digest}: refused")
        with tarfile.open(target) as archive:
            for member in archive.getmembers():
                if not member.isfile() or "/" in member.name or not member.name.endswith(".wav"):
                    raise SystemExit(f"unexpected member {member.name} in {ARCHIVE}")
            archive.extractall(CORPUS, filter="data")
    print(f"unpacked the clips into {CORPUS}", flush=True)


# --- the sources ---------------------------------------------------------------------------------

class RangeFile(io.RawIOBase):
    """A remote file read by HTTP ranges, so one member of a 5 GB zip costs only its own bytes."""

    def __init__(self, url):
        self.url, self.pos = url, 0
        with urllib.request.urlopen(urllib.request.Request(url, method="HEAD")) as response:
            self.size = int(response.headers["Content-Length"])

    def seekable(self):
        return True

    def readable(self):
        return True

    def tell(self):
        return self.pos

    def seek(self, offset, whence=0):
        self.pos = offset if whence == 0 else self.pos + offset if whence == 1 else self.size + offset
        return self.pos

    def readinto(self, buffer):
        if self.pos >= self.size or len(buffer) == 0:
            return 0
        end = min(self.size, self.pos + len(buffer)) - 1
        request = urllib.request.Request(self.url, headers={"Range": f"bytes={self.pos}-{end}"})
        with urllib.request.urlopen(request) as response:
            data = response.read()
        buffer[:len(data)] = data
        self.pos += len(data)
        return len(data)


def remote_zip(url):
    return zipfile.ZipFile(io.BufferedReader(RangeFile(url), 1 << 20))


def zenodo(record, name):
    return f"https://zenodo.org/records/{record}/files/{name}?download=1"


def download(url, target, md5=None):
    if not target.exists():
        print(f"downloading {url}", flush=True)
        partial = target.with_suffix(target.suffix + ".part")
        with urllib.request.urlopen(url) as response, open(partial, "wb") as out:
            shutil.copyfileobj(response, out, 1 << 20)
        partial.rename(target)
    if md5:
        digest = hashlib.md5()
        with open(target, "rb") as handle:
            for block in iter(lambda: handle.read(1 << 20), b""):
                digest.update(block)
        if digest.hexdigest() != md5:
            raise SystemExit(f"{target.name} has MD5 {digest.hexdigest()}, and its source lists {md5}")
    return target


def check_licences():
    """Reads each licence from its primary source and stops if one is not CC BY 4.0."""
    for name, record in (("Slakh2100 (BabySlakh)", SLAKH["record"]), ("GuitarSet", GUITARSET["record"])):
        with urllib.request.urlopen(f"https://zenodo.org/api/records/{record}") as response:
            licence = json.load(response)["metadata"].get("license", {}).get("id")
        if licence != "cc-by-4.0":
            raise SystemExit(f"{name}: Zenodo record {record} now gives the licence {licence!r}, not cc-by-4.0: stopped")
        print(f"{name}: Zenodo record {record} gives cc-by-4.0", flush=True)
    with urllib.request.urlopen(GROOVE_PAGE) as response:
        text = " ".join(html.unescape(re.sub(r"<[^>]+>", " ", response.read().decode())).split())
    if f"made available by Google LLC under a {CC_BY}" not in text:
        raise SystemExit(f"Groove MIDI: {GROOVE_PAGE} no longer states the CC BY 4.0 licence: stopped")
    print(f"Groove MIDI: {GROOVE_PAGE} states {CC_BY}", flush=True)


# --- annotations ---------------------------------------------------------------------------------

def merged(times):
    kept = []
    for time in sorted(times):
        if not kept or time - kept[-1] >= MERGE_SECONDS:
            kept.append(time)
    return kept


def within(times, length):
    return [time for time in times if 0.0 <= time < length]


def write_times(path, times):
    path.write_text("".join(f"{time:.4f}\n" for time in times))


def to_wav(source, target, start=0.0):
    """Mono 16 bit PCM at the source's own rate, CLIP_SECONDS from [start], with no metadata."""
    subprocess.run(["ffmpeg", "-v", "error", "-y", "-ss", f"{start}", "-i", str(source), "-t", f"{CLIP_SECONDS}",
                    "-ac", "1", "-c:a", "pcm_s16le", "-map_metadata", "-1", "-fflags", "+bitexact",
                    "-flags:a", "+bitexact", str(target)], check=True)
    seconds = float(subprocess.run(["ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0",
                                    str(target)], capture_output=True, text=True, check=True).stdout)
    return seconds


def notes(path, **fields):
    lines = [f"{key.replace('_', ' ')}: {value}" for key, value in fields.items()]
    path.write_text("\n".join(lines) + "\n")


# --- build ---------------------------------------------------------------------------------------

def build_slakh(sources, stage, pick):
    import pretty_midi
    import yaml

    archive = download(zenodo(SLAKH["record"], SLAKH["file"]), sources / SLAKH["file"], SLAKH["md5"])
    root = sources / "babyslakh_16k"
    if not root.exists():
        with tarfile.open(archive) as tar:
            tar.extractall(sources, filter="data")
    tracks = sorted(path.name for path in root.iterdir() if path.is_dir())
    clips = []
    for track in pick.sample(tracks, 6):
        folder = root / track
        meta = yaml.safe_load((folder / "metadata.yaml").read_text())  # its stems, in order
        name = f"slakh-{track.lower()}"
        length = to_wav(folder / "mix.wav", stage / f"{name}.wav")
        full = pretty_midi.PrettyMIDI(str(folder / "all_src.mid"))
        onsets = []
        rendered = []
        for stem, info in sorted(meta["stems"].items()):
            midi = folder / "MIDI" / f"{stem}.mid"
            # BabySlakh's metadata says audio_rendered: false for every stem, so a stem counts as
            # rendered when its audio file is there.
            if not midi.exists() or not (folder / "stems" / f"{stem}.wav").exists():
                continue
            rendered.append(f"{stem} {info.get('inst_class', '')}".strip())
            for instrument in pretty_midi.PrettyMIDI(str(midi)).instruments:
                onsets += [note.start for note in instrument.notes]
        write_times(CORPUS / f"{name}.beats.txt", within(full.get_beats(), length))
        write_times(CORPUS / f"{name}.onsets.txt", within(merged(onsets), length))
        tempo_times, tempi = full.get_tempo_changes()
        changes = sorted({round(float(t), 3) for t, _ in zip(tempo_times, tempi) if t < length})
        category = "mixtures, tempo changes" if len(changes) > 1 else "mixtures, steady tempo"
        notes(CORPUS / f"{name}.notes.txt",
              source="slakh",
              gates="yes",
              category=category,
              origin=f"Slakh2100, BabySlakh subset, track {track} (Zenodo {SLAKH['record']}, doi:10.5281/zenodo.{SLAKH['record']})",
              licence="CC BY 4.0, redistributable with credit",
              credit="Manilow, Wichern, Seetharaman and Le Roux, Cutting Music Source Separation Some Slakh, WASPAA 2019",
              annotation="exact from the MIDI the mix was rendered from: beats from all_src.mid's tempo map, onsets from every stem rendered to audio",
              stems=", ".join(rendered),
              excerpt=f"the first {length:.2f} s of mix.wav, mono, 16 kHz",
              matching=f"onsets of all stems within {MERGE_SECONDS * 1000:.0f} ms of the one before count as one; scored one to one within 70 ms")
        clips.append(name)
    return clips


GROOVE_CATEGORIES = [
    # (category, a test that picks the rows), two clips each.
    ("drum stems, steady tempo", lambda row: row["time_signature"] == "4-4" and row["style"].split("/")[0] in ("rock", "pop")),
    ("drum stems, swing", lambda row: row["time_signature"] == "4-4" and row["style"].split("/")[0] == "jazz"),
    ("drum stems, syncopation", lambda row: row["time_signature"] == "4-4" and row["style"].split("/")[0] in ("funk", "latin", "afrocuban", "hiphop")),
    ("drum stems, 3/4 and changing meter", lambda row: row["time_signature"] != "4-4"),
]


def build_groove(sources, stage, pick):
    import pretty_midi

    archive = remote_zip(GROOVE_URL)
    rows = list(csv.DictReader(io.TextIOWrapper(archive.open("groove/info.csv"), "utf-8")))
    rows = [row for row in rows if row["audio_filename"] and row["beat_type"] == "beat" and float(row["duration"]) >= 20]
    clips = []
    for category, test in GROOVE_CATEGORIES:
        candidates = sorted((row for row in rows if test(row)), key=lambda row: row["midi_filename"])
        # The test split first, as the dataset's own held-out part, when it has enough.
        held = [row for row in candidates if row["split"] == "test"]
        for row in pick.sample(held if len(held) >= 2 else candidates, 2):
            stem = Path(row["midi_filename"]).stem
            name = f"groove-{row['drummer']}-{stem}".lower().replace("_", "-")
            local = sources / "groove" / row["audio_filename"]
            local.parent.mkdir(parents=True, exist_ok=True)
            for member, target in ((f"groove/{row['audio_filename']}", local),
                                   (f"groove/{row['midi_filename']}", local.with_suffix(".mid"))):
                if not target.exists():
                    target.write_bytes(archive.read(member))
            length = to_wav(local, stage / f"{name}.wav")
            midi = pretty_midi.PrettyMIDI(str(local.with_suffix(".mid")))
            onsets = [note.start for instrument in midi.instruments for note in instrument.notes]
            write_times(CORPUS / f"{name}.beats.txt", within(midi.get_beats(), length))
            write_times(CORPUS / f"{name}.onsets.txt", within(merged(onsets), length))
            notes(CORPUS / f"{name}.notes.txt",
                  source="groove",
                  gates="yes",
                  category=category,
                  origin=f"Groove MIDI Dataset v1.0.0, {row['midi_filename']} ({row['style']}, {row['bpm']} bpm, "
                         f"{row['time_signature'].replace('-', '/')}, {row['split']} split), {GROOVE_URL}",
                  licence="CC BY 4.0, redistributable with credit",
                  credit="Gillick, Roberts, Engel, Eck and Bamman, Learning to Groove with Inverse Sequence Transformations, ICML 2019",
                  annotation="onsets exact from the performance's MIDI; beats from its tempo map, the click the drummer played to, "
                             "so a beat marks the grid and not each hit; pretty_midi counts a beat as the dotted quarter in 6/8 and the "
                             "eighth note in 5/8",
                  excerpt=f"the first {length:.2f} s of the recording, mono, 44.1 kHz",
                  matching=f"hits within {MERGE_SECONDS * 1000:.0f} ms of the one before count as one; scored one to one within 70 ms")
            clips.append(name)
    return clips


GUITARSET_CATEGORIES = {
    "BN": "real recording, syncopation (bossa nova)",
    "Funk": "real recording, syncopation (funk)",
    "Jazz": "real recording, swing",
    "Rock": "real recording, steady tempo",
    "SS": "real recording, steady tempo (singer-songwriter)",
}


def build_guitarset(sources, stage, pick):
    annotations = download(zenodo(GUITARSET["record"], GUITARSET["annotations"]), sources / GUITARSET["annotations"],
                           GUITARSET["annotations_md5"])
    audio = remote_zip(zenodo(GUITARSET["record"], GUITARSET["audio"]))
    with zipfile.ZipFile(annotations) as jams:
        names = sorted(name for name in jams.namelist() if name.endswith("_comp.jams"))
        clips = []
        for style, category in GUITARSET_CATEGORIES.items():
            title = pick.choice([name for name in names if re.match(rf"\d\d_{style}\d", name)])[:-len(".jams")]
            data = json.loads(jams.read(f"{title}.jams"))
            member = next(name for name in audio.namelist() if name.endswith(f"{title}_mic.wav"))
            local = sources / "guitarset" / Path(member).name
            local.parent.mkdir(parents=True, exist_ok=True)
            if not local.exists():
                local.write_bytes(audio.read(member))
            name = f"guitarset-{title}".lower().replace("_", "-").replace("#", "sharp")
            length = to_wav(local, stage / f"{name}.wav")
            beats, onsets, key = [], [], ""
            for annotation in data["annotations"]:
                rows = annotation["data"]
                if annotation["namespace"] == "beat_position":
                    beats = [row["time"] for row in rows]
                elif annotation["namespace"] == "note_midi":
                    onsets += [row["time"] for row in rows]
                elif annotation["namespace"] == "key_mode":
                    key = rows[0]["value"]
            write_times(CORPUS / f"{name}.beats.txt", within(beats, length))
            write_times(CORPUS / f"{name}.onsets.txt", within(merged(onsets), length))
            notes(CORPUS / f"{name}.notes.txt",
                  source="guitarset",
                  gates="no, its truth is annotated, not exact",
                  category=category,
                  origin=f"GuitarSet, {title}, microphone recording (Zenodo {GUITARSET['record']}, doi:10.5281/zenodo.{GUITARSET['record']})",
                  licence="CC BY 4.0, redistributable with credit",
                  credit="Xi, Bittner, Pauwels, Ye and Bello, GuitarSet: A Dataset for Guitar Transcription, ISMIR 2018",
                  annotation=f"beats from the session's click (beat_position); onsets from the note_midi annotation of each "
                             f"string, made from the hexaphonic pickup and corrected by hand; key {key}",
                  excerpt=f"the first {length:.2f} s of the microphone recording, mono, 44.1 kHz",
                  matching=f"onsets of all strings within {MERGE_SECONDS * 1000:.0f} ms of the one before count as one; scored one to one within 70 ms")
            clips.append(name)
    return clips


def pack(stage, clips):
    """A tar of the clips with fixed names, times and owners, gzipped with no time stamp."""
    out = ROOT / "build" / "audioviz-corpus"
    out.mkdir(parents=True, exist_ok=True)
    target = out / ARCHIVE
    raw = io.BytesIO()
    with tarfile.open(fileobj=raw, mode="w", format=tarfile.USTAR_FORMAT) as tar:
        for name in sorted(clips):
            path = stage / f"{name}.wav"
            info = tarfile.TarInfo(path.name)
            info.size, info.mtime, info.mode, info.uid, info.gid = path.stat().st_size, 0, 0o644, 0, 0
            with open(path, "rb") as handle:
                tar.addfile(info, handle)
    with open(target, "wb") as handle, gzip.GzipFile(fileobj=handle, mode="wb", mtime=0, filename="") as zipped:
        zipped.write(raw.getvalue())
    digest = hashlib.sha256(target.read_bytes()).hexdigest()
    return target, digest


def build(args):
    sources = Path(args.sources)
    sources.mkdir(parents=True, exist_ok=True)
    check_licences()
    for old in CORPUS.glob("*.txt"):
        old.unlink()
    CORPUS.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as scratch:
        stage = Path(scratch)
        # One seeded generator per source, so a change to one source's pick leaves the others alone.
        clips = (build_slakh(sources, stage, random.Random(f"{SEED}-slakh"))
                 + build_groove(sources, stage, random.Random(f"{SEED}-groove"))
                 + build_guitarset(sources, stage, random.Random(f"{SEED}-guitarset")))
        for clip in clips:
            shutil.copyfile(stage / f"{clip}.wav", CORPUS / f"{clip}.wav")
        target, digest = pack(stage, clips)
    PIN.write_text(
        "# SHA-256 of the visualiser corpus's audio archive: <sha256>  <archive>. `scripts/audioviz-corpus.py fetch`\n"
        f"# downloads it from the release {VERSION} and refuses any other digest. A rebuilt corpus is a new\n"
        "# version, a new release and a new line here, never a changed archive under the same name.\n"
        f"{digest}  {ARCHIVE}\n")
    print(f"{len(clips)} clips; {target} has SHA-256 {digest}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("fetch").set_defaults(run=fetch)
    # What the weekly workflow asks for first, because the file may not be uploaded yet (#1191).
    commands.add_parser("url").set_defaults(run=lambda _args: print(RELEASE_URL))
    rebuild = commands.add_parser("build")
    rebuild.add_argument("--sources", required=True, help="a folder for the downloads, kept between runs")
    rebuild.set_defaults(run=build)
    args = parser.parse_args()
    args.run(args)


if __name__ == "__main__":
    sys.exit(main())
