#!/usr/bin/env bash
#
# Holds the web modules to their size budgets.
#
# A web page downloads the codec module that the player pins: kite.wasm and kite.mjs from the
# KiteFFmpeg web zip (see docs/setup.md). A page that runs the player in a worker also
# downloads the worker binary, from kiteplayer's own web zip (#58), which scripts/web-zips.sh
# builds. This script measures the files of each gzipped at level 9, and fails when either sum is
# over its budget below.
#
# Gzipped and not raw, because the raw module answers the wrong question: exporting every binding
# entry point makes the raw module about four times bigger and the gzipped one only about six
# percent bigger. The measurement uses Python's zlib, so macOS and Linux count the same bytes.
#
# The codec budget was the size of the module that KiteFFmpeg 0.3.0 publishes, 1.42 MiB
# (#58). KiteFFmpeg 0.5.0 raised it to 1.47 MiB, because its module carries FFmpeg's
# HLS reader so that a nested opener can play HLS and DASH in a browser, and the readers that 0.5.0
# added beside it, from the Dolby Vision RPU to Matroska editions (#523). KiteFFmpeg 0.6.0 raised it
# to 1.55 MiB: its module gained the small readers and decoders that common web media needs, and
# measured 1,616,146 bytes against 1,538,723 for 0.5.1.
# KiteFFmpeg 0.7.0 raised it to 1.89 MiB: its module added AV1 decoding through dav1d, VP8 and
# MPEG-4 Part 2 decoding and more small demuxers (yuroyami/KiteFFmpeg#211), and measured 1,976,969
# bytes against 1,616,146 for 0.6.0 (#1015).
#
# The worker budget was 0.61 MiB (#554), and 0.53 MiB before: the 0.50 MiB the binary measured once
# its zip took Binaryen's optimised build and the worker stopped linking the network transport it
# never asks (#519), with a little room. That measurement used a local KiteFFmpeg 0.5.0 build from
# before the release; the same commit built against the released 0.5.0 measures 537,689 bytes. On
# 2026-10-07 the worker measured 611,648 bytes, and the 73,939 more were player features, not a
# packaging fault: the zip still held the optimiser's output byte for byte, and the unoptimised
# binary's code grew by 253,458 bytes spread over hundreds of functions of the engine, its FFmpeg
# adapter and its subtitle readers (closed captions, teletext, lyrics, cue sheets, seek bar
# pictures, turned pictures, late streams), the largest under 5 KB. Until #519 the zip held the
# compiler's unoptimised output instead, 1.21 MiB when it first shipped and 1.49 MiB by then,
# against a budget of 1.25 MiB.
#
# The worker budget was then 0.62 MiB. On 2026-10-08 the worker measured 643,266 bytes, 11,550 more
# than the 631,716 of the run before it. Three features came between the two: text subtitles drawn
# on the web canvas (#559), the audio output that reopens when the route changes its channel count
# (#563), and the red flash rule of the flash guard (#561). The binary grew by 7,577 bytes and the
# JavaScript beside it by 3,973, which is the subtitle drawing and the longer flash measure.
#
# The worker budget was then 0.64 MiB. HLS plays in the worker (#546), so the code that reads a
# playlist, serves a variant and moves to another one is reached there for the first time: the
# worker measured 668,414 bytes with it and 644,892 without, 23,522 more.
#
# The worker budget was then 0.69 MiB. DASH plays in the worker (#546), which links the DASH reader
# of kiteplayer-adaptive: the manifest parser, the playlists it writes for the HLS path, the
# fragmented MP4 and WebM index readers and the subtitle conversions. The worker measured 720,786
# bytes with it and 668,414 without, 52,372 more. Ktor stays out of the worker.
#
# The worker budget was then 0.70 MiB. A quality change with no new open reaches a DASH stream of
# several Periods and a WebM one (#566), which adds the WebM header reader and the rewrite of a
# cluster's track numbers. The worker measured 723,596 bytes with it, 2,810 more, and 79 over the
# budget before.
#
# The worker budget was then 0.71 MiB. Kotlin 2.4.21 grew the worker from 731,855 bytes to 735,258,
# 3,403 more and 1,255 over the budget before, with no player change between the two runs. The
# growth is all in the wasm binary; the three JavaScript files beside it kept their exact bytes.
# The codec module measured the same 1,537,134 bytes in both runs.
#
# The worker budget is now 0.73 MiB. Matroska editions (#501) grew the worker from 737,229 bytes to
# 754,187, 16,958 more and 9,698 over the budget before: an ordered edition's timeline, its parts
# in other files, the edition switch, and the worker's messages that carry them. 360 degree video
# (#460) then added 3,361, to 757,548: the projection on a track, the view and its warning, in the
# engine and in the worker's messages. The growth is all in the wasm binary; the three JavaScript
# files beside it kept their exact bytes, and the codec module measured 1,538,723 bytes throughout.
#
# The worker budget is now 0.85 MiB. The Kotlin Toolchain has no dependency exclusion, so the worker
# links kiteplayer-network, which kiteplayer brings on wasmJs, and Ktor with it. The worker measured
# 757,505 bytes without kiteplayer-network and 877,468 bytes with it, 119,963 more. Taking
# kiteplayer-network out of kiteplayer's wasmJs dependencies brings the old size back, but a web app
# then no longer gets kiteplayer-network from kiteplayer.
#
# The worker budget is now 0.86 MiB. The issue sweep of 2026-11-01 (#694) fixed about ninety issues,
# many of them in the engine and the readers the worker links: the byte cache's segments, the HLS
# ranged opens, the DASH fixes, the suggested start, the variant changes for HDR and size, the
# filter rule and the packet captions. The worker grew from the 877,468 bytes measured at the last
# change to 891,876, 14,408 more and 587 over the budget before. The codec module kept its
# 1,538,723 bytes.
#
# The worker budget is now 0.87 MiB. The issue sweep of 2026-11-09 fixed engine and reader issues
# the worker links: the typeset lane's handover (#884), the segment store's entries, its spans and
# its limit (#851, #852, #856), the Vary rule (#850) and the network meter (#861). The wasmJs job
# measured the worker at 901,851 bytes, 76 over the budget of 901,775. The codec module kept its
# 1,538,723 bytes.
#
# The worker budget is now 0.88 MiB. The 159 commits after that raise, the redirect rule that keeps
# an item's headers on its own server among them, grew the worker from 901,851 bytes to 918,439,
# 16,588 more and 6,178 over the budget of 912,261. The codec module kept its 1,538,723 bytes.
#
# The worker budget is now 0.90 MiB. Kotlin 2.5.0 grew the worker from 921,518 bytes to 940,746,
# 19,228 more and 18,000 over the budget of 922,746, with no player change between the two runs.
# The growth is all in the wasm binary, which is 15,724 bytes smaller raw and 19,582 bytes bigger
# gzipped; the three JavaScript files beside it got smaller. Binaryen 133, which the zip takes
# with Kotlin 2.5, is not the cause: the same binary optimised by Binaryen 130 measured 942,260.
# The codec module kept its 1,616,146 bytes.
#
# The worker budget is now 0.93 MiB. The 13 commits after the Kotlin 2.5.0 build grew the worker
# from 940,746 bytes to 956,476, 15,730 more and 12,758 over the budget of 943,718. Among them:
# 82 public value types became plain classes with hand-written equals, hashCode, toString and copy,
# Smooth Streaming manifests play through the HLS path, HLS parts with a map of their own play in
# place, typeset web pictures stay in JavaScript, and Ktor moved to 3.6.2. The growth is spread
# over these, and no part of it could be taken out without losing a feature. The codec module kept
# its 1,616,146 bytes.
#
# The worker budget is now 0.94 MiB. Live HLS streams that change codec at an inserted
# advertisement play on as stream runs (#621). The variant switch cuts the stream again at each
# reload, which grew the worker from 974,357 bytes to 975,916, 741 over the budget of 975,175. Two
# passes over the new code saved 257 bytes, and the rest is the live plan itself. The codec module
# kept its 1,616,146 bytes.
#
# The worker budget is now 0.95 MiB. The issue sweep of 2026-12-06 grew the worker to 988,643
# bytes, 2,982 over the budget of 985,661. The largest parts are the seek that keeps its picture
# and packet when it is refused (#1009), the audio output mode (#1008), the lost frame count
# (#139), the shown aspect (#936) and the live HLS rendition refresh (#1022). Each change was
# shrunk first, and the rest is new API that crosses the worker protocol. The codec module
# measured 1,976,969 bytes against its budget of 1,981,808.
#
# The worker budget is now 0.97 MiB. The worker player takes a PlayerConfig, and a memento and a
# restore (#902), which grew the worker from 988,653 bytes to 1,010,453, 21,800 more and 14,306
# over the budget of 996,147. About 9,800 of it is the memento's text form, which the worker reads
# and writes, measured as 1,000,664 with the memento calls taken out; the rest reads each field of
# the config off its message. The codec module kept its 1,976,969 bytes.
#
# The worker budget is now 1.04 MiB. The browser's own video decoder (#642) grew the worker from
# 1,071,692 bytes, measured at the commit before it, to 1,081,415, 9,723 more. The worker was already
# 54,574 over the budget of 1,017,118 before that change, from the features that landed since the
# last raise; those were not measured one by one. The codec module kept its 1,976,969 bytes.
#
# The worker budget is now 1.05 MiB. The 16 commits after the last raise grew the worker from
# 1,081,415 bytes to 1,093,423, 12,008 more and 2,904 over the budget of 1,090,519. Three of their
# changes reach the worker: the passthrough of encoded audio to a receiver (#180, #1008), the reason
# an audio sink gives for a refused output mode (#432), and the video decoder that the flash guard
# builds again (#562). Built with Kotlin Toolchain 0.15.0, it measures 1,093,462 bytes, 39 more. The
# codec module kept its 1,976,969 bytes.
#
# The worker budget is now 1.10 MiB. The worker reads `http` and `https` through KiteFFmpeg's async
# codec module and Ktor (#568), so it links the async reader, the async decoders and the network
# transport. That grew the worker from 1,093,462 bytes to 1,139,951, 46,489 more and 38,947 over the
# budget of 1,101,004. The async codec modules come from KiteFFmpeg and are not counted here. With
# KiteFFmpeg 0.8.0 the codec module measured 1,977,030 bytes.
#
# The codec budget is now 2.09 MiB. KiteFFmpeg 0.9.0 brings FFmpeg 9.1, filters and AES-128 HLS by
# plain address to the web, and grew the module from 1,977,030 bytes to 2,184,904, 207,874 more and
# 203,096 over the budget of 1,981,808. It leaves 17,105 bytes to the ceiling below.
#
# The worker budget is now 1.24 MiB. The worker measured 1,286,032 bytes with KiteFFmpeg 0.8.0, already
# 132,598 over the budget of 1,153,434 from the features that landed since the last raise, and
# 1,299,576 with 0.9.0, 13,544 more. It leaves 10,486 bytes to its ceiling.
#
# The worker budget is now 1.22 MiB, lower than before for the first time. The worker had grown from the
# 1,299,580 bytes of the commit that set the last budget to 1,342,577, which is 31,857 over its ceiling.
# About 37,000 of the 42,997 more are code: the engine, live HLS that goes on after a gap or an encoder
# restart, and the DASH reader. The packed tables of the five East Asian encodings then left the
# web build, because every browser has a decoder with the same tables (#1923), which took the worker to
# 1,261,488 bytes. It leaves 31,458 bytes from the budget to the ceiling.
#
# The worker budget is now 1.28 MiB. The worker measured 1,311,185 bytes, 31,923 over the budget of 1,279,262,
# from the engine: sounds over a film, loops with rounds, stops at markers, the reasons of a pause, and the
# worker's copies of each. It leaves 99,614 bytes to the ceiling.
#
# The codec budget is now 2.17 MiB and its ceiling 2.25 MiB (#1931). KiteFFmpeg 0.10.0 decodes ALAC, MP2, MPEG-1,
# MPEG-2 and TrueHD on the web, and grew the module from 2,184,904 bytes to 2,266,644, 81,740 more and 64,635
# over the old ceiling. It leaves 92,652 bytes to the new one.
#
# The worker budget is now 1.47 MiB and its ceiling 1.50 MiB (#1938). The worker measured 1,522,610 bytes against
# 1,311,185: films of several files, recordings in parts, plain files in the segment store, delivery reports, other
# cameras of a stream, black bar cuts and subtitle search. It leaves 31,457 bytes from the budget to the ceiling.
#
# The budgets record growth, and nothing in them says stop, so each module also has a ceiling
# (#1236). A budget above its ceiling fails. Raising a ceiling is a decision of its own, with its
# own issue and its own commit: it answers what a web page may cost, not what a feature happened to
# weigh.
#
# Both budgets are ratchets: a new KiteFFmpeg pin, or player code, that grows a module past its
# budget fails here, and raising a budget is a decision made in the same commit, with both numbers
# in its message. Each file's SHA-256 is printed beside its size, so a failure names the exact bytes
# it measured, and CI keeps those files as the run's web-size artifact.
#
#   ./scripts/check-web-size.sh    # build, unpack, measure, compare: must PASS

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

# 2.17 MiB.
BUDGET_BYTES=2275410
# 1.47 MiB.
WORKER_BUDGET_BYTES=1541407
# 2.25 MiB and 1.50 MiB. The codec ceiling was 2.10 MiB until KiteFFmpeg 0.10.0 (#1931). The worker ceiling was 1.25 MiB until the features of 0.5.0 filled it (#1928).
CEILING_BYTES=2359296
WORKER_CEILING_BYTES=1572864

[ "$BUDGET_BYTES" -le "$CEILING_BYTES" ] ||
    { echo "The codec budget of $BUDGET_BYTES bytes is over its ceiling of $CEILING_BYTES. Decide the ceiling first, in its own issue." >&2; exit 1; }
[ "$WORKER_BUDGET_BYTES" -le "$WORKER_CEILING_BYTES" ] ||
    { echo "The worker budget of $WORKER_BUDGET_BYTES bytes is over its ceiling of $WORKER_CEILING_BYTES. Decide the ceiling first, in its own issue." >&2; exit 1; }

# Measures the files after the label gzipped, prints a table, and fails when the sum is over the budget.
measure() { # <label> <budget bytes> <file>...
    python3 - "$@" <<'EOF'
import hashlib, os, sys, zlib

label = sys.argv[1]
budget = int(sys.argv[2])
total = 0
print(label)
print(f"{'file':<44} {'raw bytes':>12} {'gzipped':>12}  sha256")
for path in sys.argv[3:]:
    if not os.path.isfile(path):
        sys.exit(f"{path} is missing; the task that makes it did not produce it")
    data = open(path, "rb").read()
    # wbits 31 writes a gzip wrapper, which is what a server sends.
    packer = zlib.compressobj(9, zlib.DEFLATED, 31)
    packed = len(packer.compress(data) + packer.flush())
    total += packed
    print(f"{os.path.basename(path):<44} {len(data):>12} {packed:>12}  {hashlib.sha256(data).hexdigest()[:16]}")
mib = lambda n: n / (1024 * 1024)
print(f"{'total':<44} {'':>12} {total:>12}  ({mib(total):.3f} MiB, budget {mib(budget):.2f} MiB)")
summary = os.environ.get("GITHUB_STEP_SUMMARY")
if summary:
    with open(summary, "a") as out:
        out.write(f"{label}: {total} bytes gzipped ({mib(total):.3f} MiB), budget {budget} bytes ({mib(budget):.2f} MiB).\n")
if total > budget:
    sys.exit(f"{label} is {total - budget} bytes over its budget of {budget} bytes gzipped.")
print("PASS")
EOF
}

# The codec module: kite.wasm and kite.mjs from the KiteFFmpeg web files that libs.versions.toml pins.
# Releases after 0.5.1 ship them in the kiteffmpeg-web jar, and older ones in the web zip. Maven Local
# comes first, else Maven Central with the SHA-1 checked.
kiteffmpeg=$(sed -n 's/^kiteffmpeg = "\(.*\)"$/\1/p' libs.versions.toml)
[ -n "$kiteffmpeg" ] || { echo "libs.versions.toml has no kiteffmpeg version" >&2; exit 2; }
echo "kiteffmpeg = \"$kiteffmpeg\""
codec_dir="$(mktemp -d)"
worker_dir="$(mktemp -d)"
trap 'rm -rf "$codec_dir" "$worker_dir"' EXIT
codec_paths=(
    "kiteffmpeg-web/$kiteffmpeg/kiteffmpeg-web-$kiteffmpeg.jar"
    "kiteffmpeg-wasm-js/$kiteffmpeg/kiteffmpeg-wasm-js-$kiteffmpeg-web.zip"
)
codec_archive=""
for path in "${codec_paths[@]}"; do
    local_file="$HOME/.m2/repository/io/github/yuroyami/$path"
    if [ -f "$local_file" ]; then
        codec_archive="$codec_dir/${path##*/}"
        cp "$local_file" "$codec_archive"
        break
    fi
done
if [ -z "$codec_archive" ]; then
    for path in "${codec_paths[@]}"; do
        url="https://repo1.maven.org/maven2/io/github/yuroyami/$path"
        file="$codec_dir/${path##*/}"
        # A 404 here only means this form does not exist for the version, so try the next one.
        curl -fsL -o "$file" "$url" 2>/dev/null || continue
        expected=$(curl -fsSL "$url.sha1" | awk '{ print $1 }')
        actual=$(shasum -a 1 "$file" | awk '{ print $1 }')
        [ "$expected" = "$actual" ] || { echo "${path##*/} has SHA-1 $actual, expected $expected" >&2; exit 1; }
        codec_archive="$file"
        break
    done
fi
[ -n "$codec_archive" ] || { echo "no web files of KiteFFmpeg $kiteffmpeg in Maven Local or on Maven Central" >&2; exit 1; }
unzip -q "$codec_archive" -d "$codec_dir"

measure "Web codec module" "$BUDGET_BYTES" "$codec_dir/kite.wasm" "$codec_dir/kite.mjs"

# Measured from the zip that ships, so what is counted is what a page serves.
worker_zip=$(./scripts/web-zips.sh worker | tee /dev/stderr | tail -1)
unzip -q "$worker_zip" -d "$worker_dir"
measure "Web worker binary" "$WORKER_BUDGET_BYTES" \
    "$worker_dir"/kiteplayer-web-worker.wasm "$worker_dir"/kiteplayer-web-worker*.mjs
