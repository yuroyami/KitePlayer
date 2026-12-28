#!/usr/bin/env bash
# Regenerate the test clips used by KitePlayer's playback tests.
# Needs the ffmpeg CLI on PATH, recent enough to know -fps_mode and -enc_time_base, which the
# variable frame rate clip below uses. Writes into testmedia/, which is gitignored.
set -euo pipefail

# ---------------------------------------------------------------------------------------------
# The ffmpeg series these clips were last generated and verified against.
#
# This RECORDS rather than refuses, and the reason is the same one the checksums below give for not
# gating: an ffmpeg upgrade is legitimate, and a gate that turns every legitimate upgrade into a red
# build is a gate somebody turns off. This one did exactly that. It refused from 2026-08-25 until
# 2026-08-31, on every run, because the macOS runner image moved to 8.1 while this line said 8.0.
# Six consecutive red builds, none of them about the code.
#
# It was added after the 2026-08-24 incident, where the subtitle-cue matrix row passed on a Mac
# against 8.0 and failed on a runner against 8.1.2 because the two muxers interleave the first cue
# differently. THAT TEST WAS WRONG TO DEPEND ON INTERLEAVING AND WAS FIXED. The pin was belt and
# braces over a hole that had already been closed, and the braces cost more than the hole did.
#
# What survives is the useful half. A mismatch prints loudly and lands in the MANIFEST, so the next
# "why did that row behave differently" starts from a diff instead of an investigation. Set
# TESTMEDIA_STRICT_FFMPEG=1 to make it a refusal again, which is worth doing while bisecting a
# version-sensitive failure.
#
# Compared at the MAJOR, because that is the boundary the oracles move on: 8.0 and 8.1.2 produce the
# same reference PCM, and 9.0 trims 384 trailing AAC frames that 8.x keeps. The player decodes
# through KiteFFmpeg's own FFmpeg 9.x (KiteFFmpeg 0.3.0 carries 9.0.2), so an oracle from another
# major is a different answer, and a minor bump that once changed packet interleaving was answered
# by making that test robust. When KiteFFmpeg moves to the next major, this number and CI's ffmpeg
# formula move with it.
EXPECTED_FFMPEG_SERIES=9

# Field 3 of ffmpeg's first line, reduced to the major. The regex tolerates a leading "n" and any
# build suffix, so "8.0", "8.1.2" and "n8.0-static" all answer 8.
ffmpeg_series() {
    ffmpeg -version 2>/dev/null | head -1 | awk '{print $3}' \
        | grep -oE '[0-9]+' | head -1
}

check_ffmpeg() {
    if ! command -v ffmpeg >/dev/null 2>&1; then
        echo "testmedia.sh: no ffmpeg on PATH. It builds every clip these tests read." >&2
        exit 1
    fi
    local actual
    actual="$(ffmpeg_series)"
    if [ -z "$actual" ]; then
        echo "testmedia.sh: could not read a version out of '$(ffmpeg -version 2>/dev/null | head -1)'." >&2
        exit 1
    fi
    if [ "$actual" = "$EXPECTED_FFMPEG_SERIES" ]; then
        return 0
    fi
    if [ "${TESTMEDIA_STRICT_FFMPEG:-}" = "1" ]; then
        cat >&2 <<REFUSAL
testmedia.sh refuses: ffmpeg is $actual, the recorded series is $EXPECTED_FFMPEG_SERIES, and
TESTMEDIA_STRICT_FFMPEG=1 asked for a refusal.

Install ffmpeg $EXPECTED_FFMPEG_SERIES, or drop the variable to generate anyway.
REFUSAL
        exit 2
    fi
    cat >&2 <<NOTICE
testmedia.sh: ffmpeg is $actual; these clips were last recorded against $EXPECTED_FFMPEG_SERIES.

Generating anyway. The encoder version can change the bytes, so if a media-backed test behaves
differently after this, the MANIFEST records which ffmpeg made the clips and that is the first
diff to look at. TESTMEDIA_STRICT_FFMPEG=1 turns this back into a refusal.
NOTICE
    return 0
}

# --check-only verifies the pin and generates nothing, so CI can fail on a toolchain move in one
# second instead of after the 27 seconds of encoding below.
if [ "${1:-}" = "--check-only" ]; then
    check_ffmpeg
    # Re-derived rather than assumed: check_ffmpeg also returns 0 when the override waved a
    # MISMATCH through, and reporting that as "matches" would be the check telling its own lie.
    checked="$(ffmpeg_series)"
    if [ "$checked" = "$EXPECTED_FFMPEG_SERIES" ]; then
        echo "ffmpeg $checked matches the recorded series ($EXPECTED_FFMPEG_SERIES)."
    else
        echo "ffmpeg $checked differs from the recorded series ($EXPECTED_FFMPEG_SERIES); the MANIFEST will say so."
    fi
    exit 0
fi
check_ffmpeg

# ---------------------------------------------------------------------------------------------
# What this ffmpeg can do, asked of the ffmpeg itself rather than read off its version (#418).
#
# The series above is recorded and never gates, so every step below has to work on whatever ffmpeg
# is on PATH, or say plainly that it cannot. Two steps need more than ffmpeg 6.1, which Ubuntu 24.04
# ships, has:
#
# - The colour clips stamp their chroma siting. From ffmpeg 7 the encoder copies the filtered
#   frame's siting and ignores its own option, so the siting has to be on the frame, through
#   setparams. ffmpeg 6.1's setparams has no chroma_location, but its encoder still takes
#   -chroma_sample_location, so there the siting goes on the encoder. Each clip's siting is then
#   read back, so a fallback that stamps nothing fails here instead of in a golden test.
# - The fragmented TTML-in-MP4 clip. ffmpeg 8 and earlier refuse to fragment TTML in MP4, so that
#   one clip cannot be made, and nothing else can stand in for it. The step is skipped with the
#   reason, the skip is listed in the MANIFEST, and the test that reads the clip skips naming it.
# - The fragmented encrypted MP4. ffmpeg 6.1 writes one that does not open, so it is skipped alike.
if ffmpeg -hide_banner -h filter=setparams 2>/dev/null | grep -q chroma_location; then
    siting_on_frame=1
else
    siting_on_frame=0
    echo "testmedia.sh: this ffmpeg's setparams has no chroma_location, so the chroma siting goes on the encoder." >&2
fi

# The setparams text that stamps chroma siting $1 on the frame, or nothing where the encoder does it.
frame_siting() {
    if [ "$siting_on_frame" = "1" ]; then printf ':chroma_location=%s' "$1"; fi
}

# The encoder options that stamp chroma siting $1, or none where the frame carries it. Read into an
# array with read -a, so an empty answer adds no argument.
encoder_siting() {
    if [ "$siting_on_frame" = "0" ]; then printf -- '-chroma_sample_location %s' "$1"; fi
}

# Fails unless the first video stream of $1 reads back with chroma siting $2.
expect_siting() {
    command -v ffprobe >/dev/null 2>&1 || return 0
    local actual
    # A Windows ffprobe may end its line with CR LF, and the CR would fail the comparison.
    actual="$(ffprobe -v error -select_streams v:0 -show_entries stream=chroma_location -of csv=p=0 "$1" | tr -d '\r')"
    if [ "$actual" != "$2" ]; then
        echo "testmedia.sh: $1 reads back with chroma siting '$actual', not '$2'. This ffmpeg takes the siting neither from setparams nor from the encoder." >&2
        exit 1
    fi
}

# The Python that runs the helpers below. On a Windows runner it is named python, and python3 can be
# the Microsoft Store stub, which runs nothing.
python=python3
if ! python3 -c "" >/dev/null 2>&1; then python=python; fi

# The SHA-256 of file $1. Git Bash on Windows may have sha256sum and no shasum.
sha256_of() {
    if command -v shasum >/dev/null 2>&1; then shasum -a 256 "$1"; else sha256sum "$1"; fi | cut -d' ' -f1
}

# Fixtures this ffmpeg cannot make, one "path: reason" line each, which the MANIFEST lists.
skipped_fixtures=()

skip_fixture() {
    echo "SKIPPED $1: $2" >&2
    skipped_fixtures+=("$1: $2")
}

cd "$(dirname "$0")/.."
mkdir -p testmedia
cd testmedia

echo "1080p30 h264 + aac, 10s, keyframe every 30 frames"
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=1920x1080:rate=30:duration=10" \
  -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=10" \
  -c:v libx264 -preset ultrafast -pix_fmt yuv420p -g 30 \
  -c:a aac -b:a 128k -shortest sync1080p30.mp4

echo "Sparse keyframes, five seconds apart, for backward seeking"
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=160x90:rate=10:duration=12" \
  -c:v libx264 -preset ultrafast -pix_fmt yuv420p -g 50 -keyint_min 50 -sc_threshold 0 sparse-keyframes.mp4

echo "Transport and program streams with B-frames and keyframes ten, two and four seconds apart, for seeking"
# Their first picture decodes before the content starts, which a seek to the start has to survive.
broadcast_clip() { # <out> <seconds> <video codec args...>
    local out="$1" seconds="$2"
    shift 2
    ffmpeg -v error -y \
      -f lavfi -i "testsrc2=size=320x180:rate=25:duration=$seconds" \
      -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=$seconds" \
      -pix_fmt yuv420p -bf 2 "$@" "$out"
}
broadcast_clip ts-gop10.ts 20 -c:v libx264 -preset veryfast -g 250 -keyint_min 250 -sc_threshold 0 -c:a aac -b:a 64k
broadcast_clip ts-gop2.ts 6 -c:v libx264 -preset veryfast -g 50 -keyint_min 50 -sc_threshold 0 -c:a aac -b:a 64k
broadcast_clip ps-gop2.mpg 6 -c:v mpeg2video -b:v 1M -g 50 -sc_threshold 1000000000 -c:a mp2 -b:a 128k
broadcast_clip ts-one-key.ts 4 -c:v libx264 -preset veryfast -g 250 -keyint_min 250 -sc_threshold 0 -c:a aac -b:a 64k

echo "720p variable frame rate h264 + aac, 8s, five frame durations in a repeating cycle"
# Genuinely variable, not a fractional constant rate: no two neighbouring frames last the same
# time. settb pins the timebase at 1/90000, then setpts rewrites every presentation timestamp
# onto a five frame cycle of 1/60, 1/30, 1/20, 1/40 and 1/24 of a second, which is 1500, 3000,
# 4500, 2250 and 3750 ticks and 15000 ticks per cycle. The cycle averages exactly 30 fps, so the
# 240 source frames still cover 8 seconds. passthrough stops ffmpeg from putting the timestamps
# back on a constant grid, and pinning the encoder and track timebases to 1/90000 keeps every
# tick above exact instead of rounded.
vfr_pts="floor(N/5)*15000"
vfr_pts="$vfr_pts + if(eq(mod(N,5),0), 0, if(eq(mod(N,5),1), 1500, \
  if(eq(mod(N,5),2), 4500, if(eq(mod(N,5),3), 9000, 11250))))"
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=1280x720:rate=30:duration=8" \
  -f lavfi -i "sine=frequency=330:sample_rate=44100:duration=8" \
  -vf "settb=1/90000,setpts='$vfr_pts'" \
  -fps_mode:v passthrough -enc_time_base:v 1/90000 -video_track_timescale 90000 \
  -c:v libx264 -preset ultrafast -pix_fmt yuv420p -c:a aac truevfr720.mp4

echo "MPEG-TS remux of the 1080p clip, timestamps pushed 1400 seconds into the future"
# The relative timeline fixture. An MPEG-TS capture never starts at zero: the muxer already begins
# at 1.4s, and -output_ts_offset adds another 1400 seconds on top, so the container start is about
# 1401.4s. A player that fails to normalise the origin exactly once reports a first frame 23 minutes
# in. -c copy keeps the pictures and the packet durations identical to sync1080p30.mp4, which is what
# makes the two comparable: a duration must come out the same in both, because an interval has no
# origin to subtract.
ffmpeg -v error -y -i sync1080p30.mp4 -c copy \
  -output_ts_offset 1400 -f mpegts tsoffset1400.ts

echo "The 1080p clip as a picture alone and a sound alone, for an item that plays two files as one"
# -c copy keeps every packet and every timestamp of sync1080p30.mp4, so the two files played
# together must come out as the one file does.
ffmpeg -v error -y -i sync1080p30.mp4 -an -c copy sync1080p30-video.mp4
ffmpeg -v error -y -i sync1080p30.mp4 -vn -c copy sync1080p30-audio.m4a

echo "4K HEVC Main10, 6s, no audio, for hardware decode"
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=3840x2160:rate=30:duration=6" \
  -c:v libx265 -preset ultrafast -pix_fmt yuv420p10le -tag:v hvc1 hevc4k10.mp4

echo "Matroska with an ASS subtitle track"
printf '1\n00:00:00,500 --> 00:00:03,000\nHello from KitePlayer\n\n2\n00:00:03,500 --> 00:00:06,000\nSecond cue with <i>italics</i>\n\n' > subs.srt
ffmpeg -v error -y -i sync1080p30.mp4 -i subs.srt \
  -c:v copy -c:a copy -c:s ass -map 0:v -map 0:a -map 1:0 subbed.mkv

echo "Small clips plus reference RGBA dumps, for renderer correctness"
# Small so a per-pixel comparison is fast, and colourful so a wrong matrix is unmissable.
for space in bt709 bt601; do
  if [ "$space" = "bt709" ]; then csp=bt709; trc=bt709; prm=bt709; else csp=smpte170m; trc=smpte170m; prm=smpte170m; fi
  ffmpeg -v error -y \
    -f lavfi -i "testsrc2=size=320x240:rate=25:duration=1" \
    -c:v libx264 -preset ultrafast -pix_fmt yuv420p -g 1 \
    -colorspace $csp -color_trc $trc -color_primaries $prm -color_range tv \
    "colors-$space.mp4"
  # The reference the renderer is checked against. Nearest-neighbour chroma upsampling, because
  # that is what tier 0 does and what a nearest-filtered GPU texture does.
  ffmpeg -v error -y -i "colors-$space.mp4" -frames:v 1 \
    -vf "format=rgba" -sws_flags neighbor -f rawvideo "colors-$space.rgba"
done

echo "Raw H.264 elementary stream with no timestamps at all"
# An Annex B stream carries no container timestamps, so every packet and every decoded frame arrives
# with none and the player has to synthesise them from the previous one. The clip is one second of
# 25 fps, which the decoder reports as a 40ms duration per frame, so the synthesised timeline is
# checkable to the microsecond.
ffmpeg -v error -y -i colors-bt709.mp4 -c copy -bsf:v h264_mp4toannexb -f h264 novts.h264

echo "10-bit clip, to check the high bits are the ones kept"
ffmpeg -v error -y -f lavfi -i "testsrc2=size=320x240:rate=25:duration=1" \
  -c:v libx264 -preset ultrafast -pix_fmt yuv420p10le -g 1 colors-10bit.mp4
ffmpeg -v error -y -i colors-10bit.mp4 -frames:v 1 \
  -vf "format=rgba" -sws_flags neighbor -f rawvideo colors-10bit.rgba

read -r -a left_on_encoder <<< "$(encoder_siting left)"
read -r -a center_on_encoder <<< "$(encoder_siting center)"

echo "SMPTE 240M tagged clip plus its reference dump"
# SMPTE 240M has its own inverse matrix and is not BT.601 with a different name. Converting this
# clip with the BT.601 numbers gives a mean component error of 7.7 against the reference below,
# where the correct row gives 0.18, so the golden test separates the two.
# The colour metadata is stamped by setparams rather than by -colorspace, because ffmpeg copies the
# filtered frame's own properties onto the encoder and the frame is where the values have to be.
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=320x240:rate=25:duration=1" \
  -vf "setparams=colorspace=smpte240m:color_trc=smpte240m:color_primaries=smpte240m:range=tv$(frame_siting left)" \
  -c:v libx264 -preset ultrafast -pix_fmt yuv420p -g 1 ${left_on_encoder[@]+"${left_on_encoder[@]}"} \
  colors-smpte240m.mp4
expect_siting colors-smpte240m.mp4 left
ffmpeg -v error -y -i colors-smpte240m.mp4 -frames:v 1 \
  -vf "format=rgba" -sws_flags neighbor -f rawvideo colors-smpte240m.rgba

echo "Centre-sited NV12 clip plus its reference dump"
# NV12 is only ever produced by a raw video track or by a hardware decoder, so the clip stores raw
# NV12: no software codec in FFmpeg outputs a semi-planar format. Matroska is the container that
# keeps both the pixel format and the colour metadata, chroma siting included.
# The pattern is a dense sine field rather than testsrc2 because a half sample chroma error has to
# be unmissable: with it, applying a chroma shift moves the mean error from 0.31 to 8.12.
# Two frames is enough for a first-frame golden and keeps an uncompressed clip small.
nv12_geq="geq=r='128+120*sin(X/5)':g='128+120*sin(X/8+Y/7)':b='128+120*sin(X/11+Y/13+4)'"
nv12_tag="setparams=colorspace=bt709:color_trc=bt709:color_primaries=bt709:range=tv$(frame_siting center)"
ffmpeg -v error -y \
  -f lavfi -i "color=c=black:size=320x240:rate=25:duration=1" -frames:v 2 \
  -vf "$nv12_geq,format=nv12,$nv12_tag" \
  -c:v rawvideo ${center_on_encoder[@]+"${center_on_encoder[@]}"} colors-nv12.mkv
expect_siting colors-nv12.mkv center
# The reference goes through yuv420p on the way to RGBA. That step is a plane deinterleave and
# nothing else, so it changes no sample value, and it avoids one difference between two swscale
# paths: converting NV12 straight to RGB reads chroma row (row+1)/2 for a luma row, while the planar
# path reads row/2. Measured, the two disagree by a mean of 0.98 on a clip with vertical colour
# detail. The planar rule is the one nearest neighbour gives, so it is the one to compare against.
ffmpeg -v error -y -i colors-nv12.mkv -frames:v 1 \
  -vf "format=yuv420p,format=rgba" -sws_flags neighbor -f rawvideo colors-nv12.rgba

echo "P010 source clip plus its high-aligned reference dump"
# P010 keeps its ten bits in the HIGH bits of each 16 bit word, where yuv420p10le keeps them in the
# low ten. Reading one as the other is not a rounding difference: the mean component error against
# the reference below is 97 the wrong way round and 0.58 the right way.
# No container can hold raw P010: FFmpeg has no P010 entry in its raw pixel format tag table, so
# every container writes a tag that reads back as something else (mkv, nut, avi and mov all answered
# rgb555le, measured), and no software decoder outputs the format either. So the clip on disk is
# tagged 10 bit planar and the test lifts the decoded frame to P010 with a one filter graph. The
# reference below goes through the same P010 intermediate, which is where the high alignment is
# interpreted, so it is a reference for P010 and not for the planar source.
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=320x240:rate=25:duration=1" \
  -vf "setparams=colorspace=bt709:color_trc=bt709:color_primaries=bt709:range=tv$(frame_siting left)" \
  -c:v libx264 -preset ultrafast -pix_fmt yuv420p10le -g 1 ${left_on_encoder[@]+"${left_on_encoder[@]}"} \
  colors-p010.mp4
expect_siting colors-p010.mp4 left
ffmpeg -v error -y -i colors-p010.mp4 -frames:v 1 \
  -vf "format=p010le,format=rgba" -sws_flags neighbor -f rawvideo colors-p010.rgba

echo "PQ tagged HDR clip and a BT.2020 constant luminance clip"
# Neither has a reference dump. Both exist so the converter's one-time warning can be counted: there
# is no tone mapping and no constant luminance path, and both clips are converted approximately.
pq_tag="setparams=colorspace=bt2020nc:color_trc=smpte2084:color_primaries=bt2020:range=tv$(frame_siting left)"
cl_tag="setparams=colorspace=bt2020c:color_trc=bt2020-10:color_primaries=bt2020:range=tv$(frame_siting left)"
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=320x240:rate=25:duration=1" -frames:v 5 \
  -vf "format=yuv420p10le,$pq_tag" ${left_on_encoder[@]+"${left_on_encoder[@]}"} \
  -c:v libx265 -preset ultrafast -x265-params log-level=error -tag:v hvc1 -g 1 colors-pq.mp4
expect_siting colors-pq.mp4 left

echo "black and white strobe at 5 Hz, three pictures each, for the flash guard"
ffmpeg -v error -y \
  -f lavfi -i "color=c=black:size=640x360:rate=30:duration=4" \
  -vf "geq=lum='if(lt(mod(N,6),3),16,235)':cb=128:cr=128,format=yuv420p" \
  -c:v libx264 -preset ultrafast -g 30 -bf 0 strobe-5hz.mp4
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=320x240:rate=25:duration=1" -frames:v 5 \
  -vf "format=yuv420p10le,$cl_tag" ${left_on_encoder[@]+"${left_on_encoder[@]}"} \
  -c:v libx265 -preset ultrafast -x265-params log-level=error -tag:v hvc1 -g 1 colors-bt2020cl.mp4
expect_siting colors-bt2020cl.mp4 left

echo "ICtCp tagged clip"
# No reference dump either. ICtCp needs the PQ curve inside its inverse, so the converters approximate
# it and the source warns once, and this clip exists so that warning can be counted.
ictcp_tag="setparams=colorspace=ictcp:color_trc=smpte2084:color_primaries=bt2020:range=tv$(frame_siting left)"
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=320x240:rate=25:duration=1" -frames:v 5 \
  -vf "format=yuv420p10le,$ictcp_tag" ${left_on_encoder[@]+"${left_on_encoder[@]}"} \
  -c:v libx265 -preset ultrafast -x265-params log-level=error -tag:v hvc1 -g 1 colors-ictcp.mp4
expect_siting colors-ictcp.mp4 left

echo "Identity (GBR) clip plus its reference dump"
# Identity means the three planes hold G, B and R in the slots where YCbCr keeps Y, Cb and Cr. The
# H.264, HEVC and VP9 decoders turn such a stream into planar GBR, which the engine does not model, so
# this clip stores the planes losslessly as 4:4:4 and tags them. dav1d also hands over 4:4:4 tagged
# Identity, for AV1 whose primaries and transfer are not BT.709 and sRGB.
# The planes are a planar GBR picture relabelled as 4:4:4 with no conversion: the raw bytes are
# written once and read back under the other name. So the reference is the original picture. The
# range and matrix are codec options on both sides, because setparams alone let the encoder's range
# negotiation squeeze the planes to studio range, measured.
# The pattern is drawn once, as RGBA, and the planes, the reference and the RGB-coded H.264 clip
# below are all made from that one drawing, each by a reordering that cannot round. ffmpeg 6.1 draws
# testsrc2 a step apart in gbrp and in rgba, in 76,487 of its 76,800 pixels, measured, so two
# drawings left the reference a step off the clip on that series (#639).
ffmpeg -v error -y -f lavfi -i "testsrc2=size=320x240:rate=25:duration=1" -frames:v 2 \
  -vf "format=rgba" -f rawvideo colors-gbr.drawn
head -c $((320 * 240 * 4)) colors-gbr.drawn > colors-gbr.rgba
ffmpeg -v error -y -f rawvideo -pixel_format rgba -video_size 320x240 -framerate 25 -i colors-gbr.drawn \
  -vf "format=gbrp" -f rawvideo colors-gbr.planes
ffmpeg -v error -y -f rawvideo -pixel_format yuv444p -video_size 320x240 -framerate 25 \
  -color_range pc -colorspace rgb -i colors-gbr.planes \
  -c:v ffv1 -color_range pc -colorspace rgb colors-gbr.mkv
rm colors-gbr.planes

echo "RGB-coded H.264 clip, which decodes to planar GBR"
# What a lossless screen capture looks like: H.264 coded as RGB, which the decoder hands over as
# gbrp. Lossless, so its first frame is the same picture as colors-gbr.rgba: it is made from the
# drawing above, reordered to bgr0, which libx264rgb takes as it is.
ffmpeg -v error -y -f rawvideo -pixel_format rgba -video_size 320x240 -framerate 25 -i colors-gbr.drawn \
  -vf "format=bgr0" -c:v libx264rgb -qp 0 colors-rgb-h264.mp4
rm colors-gbr.drawn

echo "Paletted and grey clips plus their reference dumps"
# The engine models none of these layouts, so the decoder converts each to RGBA through a filter
# graph (#740). PNG stores each picture exactly. Each reference is ffmpeg's own RGBA conversion of
# the clip's first decoded frame. gray16be is the deep case, which loses bits on the way to RGBA.
for layout in pal8 gray gray16be; do
  ffmpeg -v error -y -f lavfi -i "testsrc2=size=320x240:rate=25:duration=1" -frames:v 3 \
    -vf "format=$layout" -c:v png "colors-$layout.mkv"
  ffmpeg -v error -y -i "colors-$layout.mkv" -frames:v 1 -vf "format=rgba" -f rawvideo "colors-$layout.rgba"
done

echo "Deep and 4:4:0 YUV clips plus their reference dumps"
# The engine models none of these layouts either, so the decoder converts each to the nearest YUV
# layout it models (#740). FFV1 stores each picture exactly, tagged BT.709 so that a conversion
# which loses the tags shows as a colour error. Each reference is ffmpeg's own RGBA conversion.
for layout in yuv444p10le yuv420p12le yuv440p; do
  ffmpeg -v error -y -f lavfi -i "testsrc2=size=320x240:rate=25:duration=1" -frames:v 3 \
    -vf "scale=out_color_matrix=bt709:out_range=tv,format=$layout" \
    -colorspace bt709 -color_primaries bt709 -color_trc bt709 -color_range tv -c:v ffv1 "colors-$layout.mkv"
  ffmpeg -v error -y -i "colors-$layout.mkv" -frames:v 1 -vf "format=rgba" -f rawvideo "colors-$layout.rgba"
done

echo "Rotated clip, for the renderer's quarter turn"
# What a phone writes: the pixels are stored landscape and a display matrix in the container tells the
# player to turn them. -display_rotation is an INPUT option and its own unit is counter-clockwise
# degrees, so 90 here is the matrix for a quarter turn counter-clockwise, which is 270 clockwise, and
# that is the number KiteFFmpeg reports because it reports clockwise. Either quarter turn swaps the
# output width and height, which is what the test checks.
# It has to be a two step recipe. Applied to a decoded input with autorotation on, ffmpeg turns the
# PIXELS at the filter stage and writes no matrix at all, which is the opposite of the fixture wanted.
# Remuxing an already encoded clip with -c copy leaves the pictures alone and writes the matrix, so the
# stored frames stay 320x240 and only the metadata says otherwise.
ffmpeg -v error -y -display_rotation:v 90 -i colors-bt709.mp4 -c copy rotated90ccw.mp4

echo "Mirrored clips, for the renderer's mirror"
# The same remux with a mirror in the matrix. A left-right mirror reads as a mirror and no turn. An
# upside-down mirror reads as a mirror and a half turn, because the renderer mirrors first and turns
# after.
ffmpeg -v error -y -display_hflip -i colors-bt709.mp4 -c copy mirrored.mp4
ffmpeg -v error -y -display_vflip -i colors-bt709.mp4 -c copy mirrored-vflip.mp4

echo "5.1 clips plus their stereo reference PCM"
# Six channels, one tone each, so a downmix that routes a channel to the wrong speaker is audible in
# the numbers rather than only in a listening test. aevalsrc is used instead of the sine source
# because it takes an amplitude: 0.35 per channel keeps the worst case sum, one front plus centre
# and one surround at -3 dB, at 0.85 and so below clipping at every stage.
# The LFE is silent on purpose. FFmpeg's own stereo downmix drops the LFE, the engine's mixer sends
# it at -3 dB like the centre, and a silent channel is the one value both agree on. The LFE
# coefficient itself is covered by the mixer's own matrix tests.
six="aevalsrc=0.35*sin(2*PI*200*t):sample_rate=48000:duration=3[fl];"
six="$six aevalsrc=0.35*sin(2*PI*300*t):sample_rate=48000:duration=3[fr];"
six="$six aevalsrc=0.35*sin(2*PI*400*t):sample_rate=48000:duration=3[fc];"
six="$six aevalsrc=0:sample_rate=48000:duration=3[lfe];"
six="$six aevalsrc=0.35*sin(2*PI*700*t):sample_rate=48000:duration=3[sl];"
six="$six aevalsrc=0.35*sin(2*PI*900*t):sample_rate=48000:duration=3[sr]"
# 5.1 in FFmpeg's naming is the back variant, FL FR FC LFE BL BR, which is also AAC's channel
# configuration 6. AAC cannot deliver the side variant: the encoder writes a program config element
# for it and FFmpeg's decoder still reports back channels, measured, so the side layout gets a WAV,
# whose extensible header carries the exact channel mask.
ffmpeg -v error -y -filter_complex "$six;[fl][fr][fc][lfe][sl][sr]join=inputs=6:channel_layout=5.1[a]" \
  -map "[a]" -c:a aac -b:a 384k surround51.mp4
ffmpeg -v error -y -filter_complex "$six;[fl][fr][fc][lfe][sl][sr]join=inputs=6:channel_layout=5.1(side)[a]" \
  -map "[a]" -c:a pcm_f32le surround51side.wav
# The oracle for the whole audio pipeline: FFmpeg's own downmix of the same decoded file. Float
# output means swresample does not normalise the matrix, so these samples are exactly
# FL + 0.7071*FC + 0.7071*SL and the mirror of it on the right. Cut at the content's three seconds:
# FFmpeg 9 trims the padding of the last AAC frame and an older ffmpeg keeps it, 384 frames here.
ffmpeg -v error -y -i surround51.mp4 -ac 2 -t 3 -f f32le surround51-stereo.f32le
ffmpeg -v error -y -i surround51side.wav -ac 2 -f f32le surround51side-stereo.f32le

echo "5.1 carrying content ONLY in the LFE, to settle the downmix's LFE policy"
# The clips above keep their LFE silent on purpose, because the engine used to fold the LFE into
# the stereo mix at -3 dB while FFmpeg's own downmix drops it, and a silent channel was the one
# value both agreed on. That dodged the question instead of answering it. The
# engine now follows FFmpeg, so the answer can be MEASURED: this clip puts a 60 Hz tone in the
# LFE and silence everywhere else, which makes the reference either silence (the LFE is dropped)
# or that tone at -3 dB (it is folded in), with nothing in between to argue about.
lfeonly="aevalsrc=0:sample_rate=48000:duration=2[fl];"
lfeonly="$lfeonly aevalsrc=0:sample_rate=48000:duration=2[fr];"
lfeonly="$lfeonly aevalsrc=0:sample_rate=48000:duration=2[fc];"
lfeonly="$lfeonly aevalsrc=0.5*sin(2*PI*60*t):sample_rate=48000:duration=2[lfe];"
lfeonly="$lfeonly aevalsrc=0:sample_rate=48000:duration=2[bl];"
lfeonly="$lfeonly aevalsrc=0:sample_rate=48000:duration=2[br]"
ffmpeg -v error -y -filter_complex "$lfeonly;[fl][fr][fc][lfe][bl][br]join=inputs=6:channel_layout=5.1[a]" \
  -map "[a]" -c:a pcm_f32le surround51lfe.wav
ffmpeg -v error -y -i surround51lfe.wav -ac 2 -f f32le surround51lfe-stereo.f32le

echo "AAC tone with peaks above full scale, to compare a float decode with a 16-bit one"
# A 1 kHz tone at 1.122, about +1 dBFS. FFmpeg's own AAC decoder gives float and keeps the peaks
# above 1.0. Apple's AudioToolbox decoder gives 16-bit integers, which cannot pass full scale (#833).
if ffmpeg -hide_banner -encoders 2>/dev/null | awk '$2 == "aac" { found = 1 } END { exit !found }' &&
    ffmpeg -hide_banner -filters 2>/dev/null | awk '$2 == "aevalsrc" { found = 1 } END { exit !found }'; then
    ffmpeg -v error -y -f lavfi -i "aevalsrc=1.122*sin(2*PI*1000*t):s=48000:d=2" \
      -c:a aac -b:a 256k aac-over-full-scale.m4a
else
    skip_fixture aac-over-full-scale.m4a "this ffmpeg has no aac encoder or no aevalsrc filter"
fi

echo "30 minute 360p clip for leak and drift soak tests"
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=640x360:rate=25:duration=1800" \
  -f lavfi -i "sine=frequency=200:sample_rate=48000:duration=1800" \
  -c:v libx264 -preset ultrafast -pix_fmt yuv420p -c:a aac -shortest soak30min.mp4

echo "MP4 with an MP4 text subtitle track, which a Matroska recording cannot hold"
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=320x240:rate=30:duration=4" \
  -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=4" \
  -i subs.srt \
  -map 0:v -map 1:a -map 2:0 \
  -c:v libx264 -preset ultrafast -pix_fmt yuv420p \
  -c:a aac -b:a 96k -c:s mov_text \
  movtext.mp4

echo "MP4 timed text with styled runs: italic, bold, underline and a colour, the last after non-Latin text"
# FFmpeg's encoder writes each SubRip style as a run in the sample's styl box (#512).
printf '1\n00:00:00,500 --> 00:00:01,500\n<i>Off screen, a voice</i>\n\n2\n00:00:01,500 --> 00:00:02,500\nA plain line with one <b>bold</b> word\n\n3\n00:00:02,500 --> 00:00:03,500\n日本語 and a <font color="#ff0000">red</font> <u>word</u>\n\n' > movtext-styled.srt
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=320x240:rate=30:duration=4" \
  -i movtext-styled.srt \
  -map 0:v -map 1:0 \
  -c:v libx264 -preset ultrafast -pix_fmt yuv420p -c:s mov_text \
  movtext-styled.mp4

echo "a film with a title, styled MP4 text and a TTML track, which Matroska cannot hold"
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=320x240:rate=30:duration=4" \
  -i movtext-styled.srt \
  -map 0:v -map 1:0 -map 1:0 \
  -metadata title="The film" -metadata artist="Someone" -metadata:s:s:0 language=eng -metadata:s:s:1 language=deu \
  -c:v libx264 -preset ultrafast -pix_fmt yuv420p -c:s:0 mov_text -c:s:1 ttml \
  film-tagged.mp4
rm -f movtext-styled.srt

# ---------------------------------------------------------------------------------------------
# The format conformance matrix. Every clip below is a matrix row; the
# table itself is FormatMatrix.kt in kiteplayer-ffmpeg. Small and short on purpose: the matrix
# proves formats open, decode, seek and close, not that they look good for minutes.
# ---------------------------------------------------------------------------------------------

echo "Matroska multi-track: one video, two audio languages, two SubRip tracks"
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=640x360:rate=30:duration=6" \
  -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=6" \
  -f lavfi -i "sine=frequency=660:sample_rate=48000:duration=6" \
  -i subs.srt -i subs.srt \
  -map 0:v -map 1:a -map 2:a -map 3:0 -map 4:0 \
  -c:v libx264 -preset ultrafast -pix_fmt yuv420p \
  -c:a aac -b:a 96k -c:s srt \
  -metadata:s:a:0 language=eng -metadata:s:a:1 language=jpn \
  -metadata:s:s:0 language=eng -metadata:s:s:1 language=jpn \
  multitrack.mkv

echo "Matroska baseline, ordered-chapters-free: plain h264 + aac"
ffmpeg -v error -y -i sync1080p30.mp4 -c copy -t 6 baseline.mkv

echo "VP9 + Opus WebM"
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=640x360:rate=30:duration=6" \
  -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=6" \
  -c:v libvpx-vp9 -deadline realtime -cpu-used 8 -b:v 500k \
  -c:a libopus -b:a 96k vp9.webm

echo "AV1 + Opus Matroska. The DEVICE verdict for this row is measured, not assumed:"
echo "the phone FFmpeg profile enables the av1 decoder but vendors no software AV1 codec."
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=640x360:rate=30:duration=4" \
  -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=4" \
  -c:v libsvtav1 -preset 12 -b:v 500k \
  -c:a libopus -b:a 96k av1.mkv

echo "MPEG-4 part 2 + AAC"
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=640x360:rate=30:duration=6" \
  -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=6" \
  -c:v mpeg4 -qscale:v 5 -c:a aac -b:a 96k mpeg4part2.mp4

echo "Audio-only files: AAC in M4A, MP3, FLAC"
ffmpeg -v error -y -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=6" \
  -c:a aac -b:a 128k audio-aac.m4a
ffmpeg -v error -y -f lavfi -i "sine=frequency=440:sample_rate=44100:duration=6" \
  -c:a libmp3lame -b:a 128k audio-mp3.mp3
ffmpeg -v error -y -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=6" \
  -c:a flac audio-flac.flac

echo "Steady tones whose decoders need a run-up after a jump, and a film with a keyframe on each second (#1849)"
ffmpeg -v error -y -f lavfi -i "sine=frequency=440:sample_rate=44100:duration=12" \
  -c:a libmp3lame -q:a 4 tone-vbr.mp3
ffmpeg -v error -y -f lavfi -i "sine=frequency=440:sample_rate=44100:duration=12" \
  -c:a libmp3lame -b:a 32k tone-32k.mp3
ffmpeg -v error -y -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=12" \
  -c:a libopus -b:a 64k tone-opus.mp4
ffmpeg -v error -y -f lavfi -i "testsrc2=size=320x180:rate=25:duration=6" \
  -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=6" \
  -c:v libvpx-vp9 -b:v 200k -g 25 -keyint_min 25 -c:a libopus -b:a 64k tone-film.webm

echo "Songs whose tags carry lyrics: LRC lines in an ID3 USLT frame, and plain words in a FLAC comment"
ffmpeg -v error -y -f lavfi -i "sine=frequency=440:sample_rate=44100:duration=6" \
  -metadata "lyrics-eng=$(printf '[ar:KitePlayer]\n[00:00.50]First line\n[00:02.00]Second line\n[00:04.00]Third line')" \
  -c:a libmp3lame -b:a 128k audio-lyrics.mp3
ffmpeg -v error -y -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=6" \
  -metadata "LYRICS=$(printf 'A plain first line\nA plain second line')" \
  -c:a flac audio-lyrics.flac

echo "A song with its album cover, a JPEG of 600 by 600 attached to an MP3 as ID3 tags hold it"
# The one-second source at one frame a second gives the one picture. A -frames:v 1 would end the
# whole file after that picture, sound included, as it once cut this song to one second.
ffmpeg -v error -y -f lavfi -i "sine=frequency=440:sample_rate=44100:duration=4" \
  -f lavfi -i "testsrc2=size=600x600:rate=1:duration=1" -map 0:a -map 1:v \
  -c:a libmp3lame -b:a 128k -c:v mjpeg -disposition:v attached_pic -id3v2_version 3 \
  -metadata:s:v title="Album cover" -metadata:s:v comment="Cover (front)" audio-cover.mp3

# CoverArtVideoSwitchDeviceTest plays it for more than 8 seconds (#1024).
echo "A 20 second song whose only picture is its cover, for the cover art device test"
ffmpeg -v error -y -f lavfi -i "sine=frequency=440:sample_rate=44100:duration=20" \
  -f lavfi -i "testsrc2=size=600x600:rate=1:duration=1" -map 0:a -map 1:v \
  -c:a libmp3lame -b:a 128k -c:v mjpeg -disposition:v attached_pic -id3v2_version 3 coverart-song.mp3

echo "A camera's clip with a timecode track, which is a data stream"
ffmpeg -v error -y -f lavfi -i "testsrc=size=320x240:rate=25:duration=5" \
  -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=5" -timecode 01:00:00:00 \
  -c:v mpeg4 -g 25 -c:a aac timecode.mov

echo "A chained Ogg, two songs one after the other as a station plays them, each with its own comments"
# Some runner builds omit libvorbis. Keep this fixture on those builds with the built-in encoder,
# which requires experimental opt-in and stereo input. Read the whole encoder list under pipefail.
vorbis_options=(-c:a libvorbis)
if ! ffmpeg -hide_banner -encoders 2>/dev/null | awk '$2 == "libvorbis" { found = 1 } END { exit !found }'; then
    vorbis_options=(-c:a vorbis -strict -2 -ac 2)
fi
ffmpeg -v error -y -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=3" \
  -metadata title="First Song" -metadata artist="The Band" "${vorbis_options[@]}" chain-1.ogg
ffmpeg -v error -y -f lavfi -i "sine=frequency=660:sample_rate=48000:duration=3" \
  -metadata title="Second Song" -metadata artist="The Band" "${vorbis_options[@]}" chain-2.ogg
cat chain-1.ogg chain-2.ogg > audio-chained.ogg
rm -f chain-1.ogg chain-2.ogg

echo "Torture cases, from bytes rather than encoders, deterministic"
# The first 40% of the sync clip. The default mp4 layout writes moov after mdat, so this
# amputates the index entirely; a player must refuse it with a typed error or survive whatever
# partial view the demuxer offers, and must never crash or hang.
sync_bytes=$(wc -c < sync1080p30.mp4)
head -c $((sync_bytes * 2 / 5)) sync1080p30.mp4 > torture-truncated.mp4
# Not media at all: a repeating deterministic pattern behind a media extension.
"$python" -c "import sys; sys.stdout.buffer.write(bytes(range(256)) * 4096)" > torture-garbage.mp4
# A slide show with one picture each five seconds (#1158).
ffmpeg -v error -y -f lavfi -i "testsrc2=size=320x180:rate=1/5:duration=20" -c:v libx264 -pix_fmt yuv420p slides.mp4
# One minute of sound with 200 KB of zeros in the middle, as an unfinished download has (#1137).
ffmpeg -v error -y -f lavfi -i "anoisesrc=d=60:c=pink:r=48000:seed=1" "${vorbis_options[@]}" damaged.ogg
"$python" -c "f = open('damaged.ogg', 'r+b'); size = f.seek(0, 2); f.seek(size // 2); f.write(bytes(200000))"

ls -la

echo "Chaptered Matroska with exact millisecond bounds, for the chapter round-trip row"
cat > chapters.ffmeta <<'META'
;FFMETADATA1
[CHAPTER]
TIMEBASE=1/1000
START=0
END=2000
title=Opening
[CHAPTER]
TIMEBASE=1/1000
START=2000
END=5000
title=Middle
[CHAPTER]
TIMEBASE=1/1000
START=5000
END=9000
title=Ending
META
ffmpeg -v error -y -i sync1080p30.mp4 -i chapters.ffmeta -map_metadata 1 -map 0 -c copy -t 9 chapters.mkv
rm -f chapters.ffmeta

# The wide-profile rows. Every clip below is a format the NARROW profile
# could not open or could not decode; each one ran RED against the narrow trees before the wide
# trees existed, which is the whole evidentiary point. All are synthesizable with a stock
# ffmpeg CLI; VC-1 and RealVideo have no FFmpeg encoders, so those two wait for real sample
# files and are a named absence rather than rows here.

echo "AVI with MPEG-4 part 2 video and MP3 audio, the classic downloaded file of 2005"
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=640x360:rate=25:duration=5" \
  -f lavfi -i "sine=frequency=300:sample_rate=44100:duration=5" \
  -c:v mpeg4 -q:v 5 -c:a libmp3lame -b:a 128k -shortest avi-mpeg4.avi

echo "WMV: ASF container, MS-MPEG4v3 video, WMA2 audio"
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=640x360:rate=25:duration=5" \
  -f lavfi -i "sine=frequency=350:sample_rate=44100:duration=5" \
  -c:v msmpeg4 -q:v 5 -c:a wmav2 -b:a 96k -shortest wmv-msmpeg4.wmv

echo "FLV: Sorenson Spark video with MP3 audio, the web video of 2008"
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=640x360:rate=25:duration=5" \
  -f lavfi -i "sine=frequency=400:sample_rate=44100:duration=5" \
  -c:v flv -q:v 5 -c:a libmp3lame -ar 44100 -b:a 96k -shortest flv-flv1.flv

echo "VOB: MPEG-PS container, MPEG-2 video, AC-3 audio, the DVD shape"
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=720x576:rate=25:duration=5" \
  -f lavfi -i "sine=frequency=250:sample_rate=48000:duration=5" \
  -c:v mpeg2video -b:v 3M -c:a ac3 -b:a 192k -shortest -f vob vob-mpeg2.vob

echo "E-AC-3 audio in Matroska, the broadcast and anime-release codec the narrow set lacked"
ffmpeg -v error -y \
  -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=5" \
  -c:a eac3 -b:a 192k audio-eac3.mkv

echo "a plain Dolby Digital tone, whose frames a test gives gain words of its own"
for dolby in ac3 eac3; do
  ffmpeg -v error -y -f lavfi -i "sine=frequency=1000:sample_rate=48000:duration=3" \
    -af "volume=0.5,pan=stereo|c0=c0|c1=c0" -c:a "$dolby" -b:a 192k "dolby-tone-$dolby.mkv"
done

echo "DTS core audio in Matroska (dca encoder is experimental but decode-representative)"
ffmpeg -v error -y \
  -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=5" \
  -c:a dca -strict experimental -b:a 768k audio-dts.mkv

echo "TrueHD audio in Matroska (experimental encoder, decode-representative)"
ffmpeg -v error -y \
  -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=5" \
  -c:a truehd -strict experimental audio-truehd.mkv

echo "ALAC in m4a, the Apple lossless shape"
ffmpeg -v error -y \
  -f lavfi -i "sine=frequency=440:sample_rate=44100:duration=5" \
  -c:a alac audio-alac.m4a

echo "ASS subtitle track in Matroska; the row asserts the stream is SEEN (cue decode is S4's)"
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=640x360:rate=25:duration=6" \
  -i subs.srt \
  -map 0:v -map 1 -c:v libx264 -preset ultrafast -pix_fmt yuv420p -c:s ass asssubbed.mkv

# typeset.mkv: a genuinely typeset ASS track (a moving sign, an animated transform, a karaoke
# line) beside a font ATTACHED to the container under the family the styles name. This is what the
# libass module's end-to-end tests play: the engine must route the track to the typesetter, load the
# attachment as a font, and re-render as the sign moves. The font is whichever sans-serif TrueType
# file this host has; the attachment name is what libass matches, so the style resolves either way.
cat > typeset.ass <<'ASS'
[Script Info]
ScriptType: v4.00+
PlayResX: 640
PlayResY: 360
WrapStyle: 0

[V4+ Styles]
Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
Style: Default,KiteTestSans,36,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,2,0,2,10,10,10,1
Style: Sign,KiteTestSans,48,&H0000FF00,&H000000FF,&H00000000,&H00000000,-1,0,0,0,100,100,0,0,1,3,0,8,10,10,10,1

[Events]
Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
Dialogue: 0,0:00:01.00,0:00:07.00,Default,,0,0,0,,Static line at the bottom
Dialogue: 1,0:00:01.00,0:00:06.00,Sign,,0,0,0,,{\move(40,40,560,40)}Moving sign
Dialogue: 2,0:00:02.00,0:00:06.00,Sign,,0,0,0,,{\pos(320,180)\t(\frz360)\t(\c&HFF0000&)}Turning and tinting
Dialogue: 3,0:00:03.00,0:00:07.00,Default,,0,0,0,,{\k100}Kara{\k100}oke {\k100}fill {\k100}line
ASS
TYPESET_FONT=""
for candidate in \
  "/System/Library/Fonts/Supplemental/Arial.ttf" \
  "/System/Library/Fonts/Supplemental/Verdana.ttf" \
  "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf" \
  "/usr/share/fonts/truetype/liberation/LiberationSans-Regular.ttf" \
  "/usr/share/fonts/dejavu/DejaVuSans.ttf"; do
  if [ -f "$candidate" ]; then TYPESET_FONT="$candidate"; break; fi
done
if [ -n "$TYPESET_FONT" ]; then
  ffmpeg -v error -y \
    -f lavfi -i "testsrc2=size=640x360:rate=25:duration=8" \
    -i typeset.ass \
    -attach "$TYPESET_FONT" -metadata:s:t:0 mimetype=font/ttf -metadata:s:t:0 filename=KiteTestSans.ttf \
    -map 0:v -map 1 -c:v libx264 -preset ultrafast -pix_fmt yuv420p -c:s ass typeset.mkv
else
  echo "testmedia.sh: no sans-serif TrueType font found on this host; typeset.mkv has no attachment" >&2
  ffmpeg -v error -y \
    -f lavfi -i "testsrc2=size=640x360:rate=25:duration=8" \
    -i typeset.ass \
    -map 0:v -map 1 -c:v libx264 -preset ultrafast -pix_fmt yuv420p -c:s ass typeset.mkv
fi

echo "HEVC Main10 PQ, 1s, with HDR10 static metadata: a 4000 nit master and MaxCLL 4000, MaxFALL 400"
# The mastering display is in x265's units: primaries in 0.00002, luminance in 0.0001 nits.
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=320x180:rate=30:duration=1" \
  -vf "format=yuv420p10le" -c:v libx265 -preset ultrafast -tag:v hvc1 \
  -x265-params "log-level=error:colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc:range=limited:hdr10=1:master-display=G(8500,39850)B(6550,2300)R(35400,14600)WP(15635,16450)L(40000000,50):max-cll=4000,400" \
  hdr10-meta.mp4

echo "HLS streams in hls/: two variants, a separate audio rendition, AES-128, fMP4 byte ranges, an fMP4 ladder, and one under Common Encryption"
# Read by the HLS tests through a reader that maps addresses to these files, so every playlist
# names its segments relatively, as a server's would. Two second segments with a keyframe at each.
mkdir -p hls
hls_video=(-c:v libx264 -preset ultrafast -pix_fmt yuv420p -g 30 -keyint_min 30 -sc_threshold 0)
hls_vod=(-f hls -hls_time 2 -hls_playlist_type vod -hls_list_size 0)
# A master playlist with a 320x180 and a 640x360 variant, each with its own muxed sound.
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=640x360:rate=30:duration=12" \
  -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=12" \
  -filter_complex "[0:v]split=2[hi][lo0];[lo0]scale=320:180[lo]" \
  -map "[lo]" -map 1:a -map "[hi]" -map 1:a \
  "${hls_video[@]}" -b:v:0 300k -b:v:1 900k -c:a aac -b:a 96k \
  "${hls_vod[@]}" -hls_segment_filename "hls/ts-%v-%d.ts" -master_pl_name ts.m3u8 \
  -var_stream_map "v:0,a:0 v:1,a:1" "hls/ts-%v.m3u8"
# Two and a half minutes of two second MPEG-TS segments, which the live window test serves as a
# sliding playlist of thirty segments that moves on with the wall clock (#677).
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=160x90:rate=30:duration=150" \
  -f lavfi -i "sine=frequency=550:sample_rate=48000:duration=150" \
  "${hls_video[@]}" -b:v 100k -c:a aac -b:a 64k \
  "${hls_vod[@]}" -hls_segment_filename "hls/live-%d.ts" hls/live-all.m3u8
# A master playlist whose one variant has no sound, and whose sound is an EXT-X-MEDIA rendition.
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=320x180:rate=30:duration=12" \
  -f lavfi -i "sine=frequency=660:sample_rate=48000:duration=12" \
  -map 0:v -map 1:a "${hls_video[@]}" -b:v 300k -c:a aac -b:a 96k \
  "${hls_vod[@]}" -hls_segment_filename "hls/alt-%v-%d.ts" -master_pl_name alt.m3u8 \
  -var_stream_map "v:0,agroup:sound a:0,agroup:sound,language:en,default:yes" "hls/alt-%v.m3u8"
# A media playlist of AES-128 segments. The key info names the key's address in the playlist,
# the key file, and a fixed IV.
printf '0123456789abcdef' > hls/aes.key
printf 'aes.key\nhls/aes.key\n000102030405060708090a0b0c0d0e0f\n' > hls-aes.keyinfo
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=320x180:rate=30:duration=8" \
  -f lavfi -i "sine=frequency=550:sample_rate=48000:duration=8" \
  "${hls_video[@]}" -b:v 300k -c:a aac -b:a 96k \
  "${hls_vod[@]}" -hls_key_info_file hls-aes.keyinfo -hls_segment_filename "hls/aes-%d.ts" hls/aes.m3u8
rm -f hls-aes.keyinfo
# A media playlist of fMP4 fragments in one file, each named by a byte range, after an init range.
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=320x180:rate=30:duration=12" \
  -f lavfi -i "sine=frequency=770:sample_rate=48000:duration=12" \
  "${hls_video[@]}" -b:v 300k -c:a aac -b:a 96k \
  "${hls_vod[@]}" -hls_segment_type fmp4 -hls_flags single_file hls/fmp4.m3u8
# The same shape at several MiB, so a read lands past a reader's first window of 1 MiB (#546). The
# noise keeps the picture from compressing below the asked rate.
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=640x360:rate=30:duration=12,noise=alls=30:allf=t" \
  -f lavfi -i "sine=frequency=770:sample_rate=48000:duration=12" \
  "${hls_video[@]}" -b:v 3000k -maxrate 3000k -bufsize 3000k -c:a aac -b:a 96k \
  "${hls_vod[@]}" -hls_segment_type fmp4 -hls_flags single_file hls/fmp4-large.m3u8
# A master playlist of three fMP4 variants, 640x360, 1280x720 and 1920x1080, each with its own
# muxed sound, for a variant change with no new open (#464). The smallest has no B-frames and the
# other two have, so their edit lists and their decode times differ, as a real ladder's do.
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=1920x1080:rate=30:duration=12" \
  -f lavfi -i "sine=frequency=880:sample_rate=48000:duration=12" \
  -filter_complex "[0:v]split=3[hi][mid0][lo0];[mid0]scale=1280:720[mid];[lo0]scale=640:360[lo]" \
  -map "[lo]" -map 1:a -map "[mid]" -map 1:a -map "[hi]" -map 1:a \
  "${hls_video[@]}" -b:v:0 300k -b:v:1 900k -b:v:2 2000k -bf:v:0 0 -bf:v:1 2 -bf:v:2 2 \
  -c:a aac -b:a:0 64k -b:a:1 96k -b:a:2 96k \
  "${hls_vod[@]}" -hls_segment_type fmp4 -hls_fmp4_init_filename "ladder-%v-init.mp4" \
  -hls_segment_filename "hls/ladder-%v-%d.m4s" -master_pl_name ladder.m3u8 \
  -var_stream_map "v:0,a:0 v:1,a:1 v:2,a:2" "hls/ladder-%v.m3u8"
# Three fMP4 pictures with no sound of their own, 320x180, 640x360 and 1280x720, and one sound in
# two bit rate tiers, 64 and 128 kbit/s, each in an AUDIO group of its own (#859). The smallest
# picture names the lower tier and the two above it the higher, as the DASH stand-in pairs them.
# ffmpeg lists each tier as a variant too and names the two renditions apart, so awk drops those
# variants and gives both renditions one name, as a packager writes tiers of one sound.
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=1280x720:rate=30:duration=12" \
  -f lavfi -i "sine=frequency=990:sample_rate=48000:duration=12" \
  -filter_complex "[0:v]split=3[hi][mid0][lo0];[mid0]scale=640:360[mid];[lo0]scale=320:180[lo]" \
  -map "[lo]" -map "[mid]" -map "[hi]" -map 1:a -map 1:a \
  "${hls_video[@]}" -b:v:0 300k -b:v:1 900k -b:v:2 2000k -c:a aac -b:a:0 64k -b:a:1 128k \
  "${hls_vod[@]}" -hls_segment_type fmp4 -hls_fmp4_init_filename "tiers-%v-init.mp4" \
  -hls_segment_filename "hls/tiers-%v-%d.m4s" -master_pl_name tiers-all.m3u8 \
  -var_stream_map "v:0,agroup:lo v:1,agroup:hi v:2,agroup:hi a:0,agroup:lo,language:en a:1,agroup:hi,language:en" "hls/tiers-%v.m3u8"
awk '
  /^#EXT-X-STREAM-INF:/ && !/RESOLUTION=/ { skip = 1; next }
  skip { skip = 0; next }
  { sub(/NAME="audio_[0-9]+"/, "NAME=\"English\""); print }
' hls/tiers-all.m3u8 > hls/tiers.m3u8
rm -f hls/tiers-all.m3u8
# The two smaller pictures of the tiers and their lower sound again, each under Common Encryption
# with a key of its own (#1514). ffmpeg encrypts the segments and writes no key line, so awk adds the
# lines that a packager writes for Widevine and PlayReady. The tiers are the clear twins.
protected_hls() {
  ffmpeg -v error -y -i "hls/$1.m3u8" -map 0 -c copy -copyts "${hls_vod[@]}" \
    -hls_segment_type fmp4 -hls_fmp4_init_filename "$2-init.mp4" -hls_segment_filename "hls/$2-%d.m4s" \
    -hls_segment_options "encryption_scheme=cenc-aes-ctr:encryption_kid=${3}:encryption_key=${4}" "hls/$2-raw.m3u8"
  awk -v kid="$3" '
    /^#EXT-X-MAP/ {
      print "#EXT-X-KEY:METHOD=SAMPLE-AES-CTR,URI=\"data:text/plain;base64,AAAA\",KEYID=0x" kid ",KEYFORMAT=\"urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed\""
      print "#EXT-X-KEY:METHOD=SAMPLE-AES-CTR,URI=\"data:text/plain;base64,BBBB\",KEYFORMAT=\"com.microsoft.playready\""
    }
    { print }
  ' "hls/$2-raw.m3u8" > "hls/$2.m3u8"
  rm -f "hls/$2-raw.m3u8"
}
protected_hls tiers-0 protected-0 9eb4050de44b4802932e27d75083e266 166634c675823c235a4a9446fad52e4d
protected_hls tiers-1 protected-1 11111111111111111111111111111111 00112233445566778899aabbccddeeff
protected_hls tiers-3 protected-2 0c0a0fe1d2c3b4a5968778695a4b3c2d f0e1d2c3b4a5968778695a4b3c2d1e0f
cat > hls/protected.m3u8 <<'EOF'
#EXTM3U
#EXT-X-VERSION:7
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="sound",NAME="English",DEFAULT=YES,LANGUAGE="en",CHANNELS="1",URI="protected-2.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=350000,RESOLUTION=320x180,CODECS="avc1.42c00d,mp4a.40.2",AUDIO="sound"
protected-0.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=1040000,RESOLUTION=640x360,CODECS="avc1.42c01e,mp4a.40.2",AUDIO="sound"
protected-1.m3u8
EOF
# An advertisement's sound alone: 4 seconds at 44.1 kHz in stereo, another rate and channel count
# than the tiers' sound (#621). A test splices it into the tiers' audio rendition, where it starts a
# stream run of its own.
ffmpeg -v error -y -f lavfi -i "sine=frequency=660:sample_rate=44100:duration=4" -ac 2 -c:a aac -b:a 96k \
  "${hls_vod[@]}" -hls_segment_type fmp4 -hls_fmp4_init_filename "ad-sound-init.mp4" \
  -hls_segment_filename "hls/ad-sound-%d.m4s" hls/ad-sound.m3u8
# The ladder again under AES-128, which ffmpeg cannot write for fMP4, so openssl encrypts the
# files above (#565). Each variant shows another way a playlist may state its key: the first after
# the EXT-X-MAP and with no IV, so the initialization is plain and each segment's IV is its
# number; the second before the EXT-X-MAP with an IV, so the initialization is encrypted too; the
# third the same with a key of its own.
command -v openssl >/dev/null 2>&1 || { echo "testmedia.sh: openssl is missing, and the encrypted fMP4 ladder needs it." >&2; exit 1; }
printf 'ladder key no. 1' > hls/ladder-aes-a.key
printf 'ladder key no. 2' > hls/ladder-aes-b.key
ladder_iv=0f0e0d0c0b0a09080706050403020100
key_hex() { od -An -v -tx1 "$1" | tr -d ' \n'; }
for variant in 0 1 2; do
  if [ "$variant" = "2" ]; then ladder_key=ladder-aes-b.key; else ladder_key=ladder-aes-a.key; fi
  for number in 0 1 2 3 4 5; do
    if [ "$variant" = "0" ]; then segment_iv="$(printf '%032x' "$number")"; else segment_iv="$ladder_iv"; fi
    openssl aes-128-cbc -e -K "$(key_hex "hls/$ladder_key")" -iv "$segment_iv" \
      -in "hls/ladder-$variant-$number.m4s" -out "hls/ladder-aes-$variant-$number.m4s"
  done
  if [ "$variant" = "0" ]; then
    cp "hls/ladder-0-init.mp4" "hls/ladder-aes-0-init.mp4"
    sed -e "s/ladder-0-/ladder-aes-0-/" -e "/^#EXT-X-MAP/a\\
#EXT-X-KEY:METHOD=AES-128,URI=\"$ladder_key\"
" hls/ladder-0.m3u8 > hls/ladder-aes-0.m3u8
  else
    openssl aes-128-cbc -e -K "$(key_hex "hls/$ladder_key")" -iv "$ladder_iv" \
      -in "hls/ladder-$variant-init.mp4" -out "hls/ladder-aes-$variant-init.mp4"
    sed -e "s/ladder-$variant-/ladder-aes-$variant-/" -e "/^#EXT-X-MAP/i\\
#EXT-X-KEY:METHOD=AES-128,URI=\"$ladder_key\",IV=0x$ladder_iv
" "hls/ladder-$variant.m3u8" > "hls/ladder-aes-$variant.m3u8"
  fi
done
sed -e "s/^ladder-/ladder-aes-/" hls/ladder.m3u8 > hls/ladder-aes.m3u8
# The same master in AV1 and in VP9, 256x144, 640x360 and 1280x720. A key frame of either codec
# states its own picture size, so a variant change needs nothing added to the samples (#564).
ladder_av1=(-c:v libsvtav1 -preset 12 -svtav1-params "keyint=30:scd=0")
ladder_vp9=(-c:v libvpx-vp9 -deadline realtime -cpu-used 8 -row-mt 1 -g 30 -keyint_min 30)
for codec in av1 vp9; do
  if [ "$codec" = "av1" ]; then ladder_codec=("${ladder_av1[@]}"); else ladder_codec=("${ladder_vp9[@]}"); fi
  ffmpeg -v error -y \
    -f lavfi -i "testsrc2=size=1280x720:rate=30:duration=12" \
    -f lavfi -i "sine=frequency=880:sample_rate=48000:duration=12" \
    -filter_complex "[0:v]split=3[hi][mid0][lo0];[mid0]scale=640:360[mid];[lo0]scale=256:144[lo]" \
    -map "[lo]" -map 1:a -map "[mid]" -map 1:a -map "[hi]" -map 1:a \
    "${ladder_codec[@]}" -pix_fmt yuv420p -b:v:0 200k -b:v:1 500k -b:v:2 1200k -c:a aac -b:a 96k \
    "${hls_vod[@]}" -hls_segment_type fmp4 -hls_fmp4_init_filename "ladder-$codec-%v-init.mp4" \
    -hls_segment_filename "hls/ladder-$codec-%v-%d.m4s" -master_pl_name "ladder-$codec.m3u8" \
    -var_stream_map "v:0,a:0 v:1,a:1 v:2,a:2" "hls/ladder-$codec-%v.m3u8"
done

# An advertisement of four seconds in two fMP4 variants, 320x180 with B-frames and 960x540
# without, whose times start at zero (#621). ad-break.m3u8 is the first two variants of the ladder
# with the advertisement after their third segment: a discontinuity, the advertisement's own
# EXT-X-MAP and segments, then a discontinuity and the ladder's EXT-X-MAP again.
ffmpeg -v error -y \
  -f lavfi -i "testsrc=size=960x540:rate=30:duration=4" \
  -f lavfi -i "sine=frequency=330:sample_rate=48000:duration=4" \
  -filter_complex "[0:v]split=2[hi][lo0];[lo0]scale=320:180[lo]" \
  -map "[lo]" -map 1:a -map "[hi]" -map 1:a \
  "${hls_video[@]}" -b:v:0 200k -b:v:1 600k -bf:v:0 2 -bf:v:1 0 -c:a aac -b:a 96k \
  "${hls_vod[@]}" -hls_segment_type fmp4 -hls_fmp4_init_filename "ad-%v-init.mp4" \
  -hls_segment_filename "hls/ad-%v-%d.m4s" -master_pl_name ad.m3u8 \
  -var_stream_map "v:0,a:0 v:1,a:1" "hls/ad-%v.m3u8"
for variant in 0 1; do
  awk -v variant="$variant" -v ad="hls/ad-$variant.m3u8" '
    { print }
    $0 == "ladder-" variant "-2.m4s" {
      print "#EXT-X-DISCONTINUITY"
      print "#EXT-X-MAP:URI=\"ad-" variant "-init.mp4\""
      while ((getline line < ad) > 0) if (line ~ /^#EXTINF:/ || line ~ /^ad-/) print line
      print "#EXT-X-DISCONTINUITY"
      print "#EXT-X-MAP:URI=\"ladder-" variant "-init.mp4\""
    }
  ' "hls/ladder-$variant.m3u8" > "hls/ad-break-$variant.m3u8"
done
awk '
  /^#EXT-X-STREAM-INF/ { inf = $0; next }
  /^ladder-[01]\.m3u8$/ { print inf; sub(/^ladder-/, "ad-break-"); print; print ""; next }
  /^ladder-/ { next }
  /^#EXTM3U|^#EXT-X-VERSION/ { print }
' hls/ladder.m3u8 > hls/ad-break.m3u8
# The same advertisement in HEVC, which a stream that began in H.264 cannot play in place (#1016).
# ad-break-hevc.m3u8 splices it into the same two variants of the ladder.
ffmpeg -v error -y \
  -f lavfi -i "testsrc=size=960x540:rate=30:duration=4" \
  -f lavfi -i "sine=frequency=330:sample_rate=48000:duration=4" \
  -filter_complex "[0:v]split=2[hi][lo0];[lo0]scale=320:180[lo]" \
  -map "[lo]" -map 1:a -map "[hi]" -map 1:a \
  -c:v libx265 -preset ultrafast -tag:v hvc1 -pix_fmt yuv420p \
  -x265-params "log-level=error:keyint=30:min-keyint=30:scenecut=0" \
  -b:v:0 200k -b:v:1 600k -c:a aac -b:a 96k \
  "${hls_vod[@]}" -hls_segment_type fmp4 -hls_fmp4_init_filename "ad-hevc-%v-init.mp4" \
  -hls_segment_filename "hls/ad-hevc-%v-%d.m4s" -master_pl_name ad-hevc.m3u8 \
  -var_stream_map "v:0,a:0 v:1,a:1" "hls/ad-hevc-%v.m3u8"
for variant in 0 1; do
  sed -e "s/ad-$variant-/ad-hevc-$variant-/" "hls/ad-break-$variant.m3u8" > "hls/ad-break-hevc-$variant.m3u8"
done
sed -e "s/^ad-break-/ad-break-hevc-/" hls/ad-break.m3u8 > hls/ad-break-hevc.m3u8
# An MPEG-TS media playlist whose picture changes codec at a discontinuity (#1020): 4 s of H.264
# at 320x180, then 4 s of HEVC at 480x270. Both halves carry the picture on PID 0x100 and one AAC
# sound on PID 0x101, so only the stream types of each half's PMT tell the two apart.
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=320x180:rate=30:duration=4" \
  -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=4" \
  "${hls_video[@]}" -b:v 300k -c:a aac -b:a 96k \
  "${hls_vod[@]}" -hls_segment_filename "hls/codec-change-avc-%d.ts" hls/codec-change-avc.m3u8
ffmpeg -v error -y \
  -f lavfi -i "testsrc=size=480x270:rate=30:duration=4" \
  -f lavfi -i "sine=frequency=330:sample_rate=48000:duration=4" \
  -c:v libx265 -preset ultrafast -pix_fmt yuv420p -x265-params "log-level=error:keyint=30:min-keyint=30:scenecut=0" \
  -b:v 300k -c:a aac -b:a 96k \
  "${hls_vod[@]}" -hls_segment_filename "hls/codec-change-hevc-%d.ts" hls/codec-change-hevc.m3u8
{
  grep -v -e '^#EXT-X-ENDLIST' hls/codec-change-avc.m3u8
  echo "#EXT-X-DISCONTINUITY"
  grep -e '^#EXTINF:' -e '^codec-change-hevc-' hls/codec-change-hevc.m3u8
  echo "#EXT-X-ENDLIST"
} > hls/codec-change.m3u8

echo "DASH presentations in dash/: separate video and audio sets, one numbered set, and indexed single files"
# Read by the DASH tests, which play them through the HLS path (#295). Seventy seconds each, so a
# seek to 60 s lands well inside, in two second fMP4 segments with a keyframe at each.
mkdir -p dash
dash_video=(-c:v libx264 -preset ultrafast -pix_fmt yuv420p -g 60 -keyint_min 60 -sc_threshold 0)
# Two video representations and the sound, in sets of their own, addressed by timelines.
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=640x360:rate=30:duration=70" \
  -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=70" \
  -filter_complex "[0:v]split=2[hi][lo0];[lo0]scale=320:180[lo]" \
  -map "[lo]" -map "[hi]" -map 1:a \
  "${dash_video[@]}" -b:v:0 300k -b:v:1 900k -c:a aac -b:a 96k \
  -f dash -seg_duration 2 -use_template 1 -use_timeline 1 -adaptation_sets "id=0,streams=v id=1,streams=a" \
  -init_seg_name 'separate-$RepresentationID$-init.m4s' \
  -media_seg_name 'separate-$RepresentationID$-$Number%05d$.m4s' dash/separate.mpd
# A picture and its sound in fMP4, in the clear and under Common Encryption with one key, for the
# item's keys (#1514). ffmpeg names no protection in the manifest, so awk adds what a packager writes.
for name in protected-clear protected; do
  dash_protection=()
  [ "$name" = protected ] && dash_protection=(-format_options "encryption_scheme=cenc-aes-ctr:encryption_kid=9eb4050de44b4802932e27d75083e266:encryption_key=166634c675823c235a4a9446fad52e4d")
  ffmpeg -v error -y -i hls/tiers-0.m3u8 -i hls/tiers-3.m3u8 -map 0:v -map 1:a -c copy \
    -f dash -seg_duration 2 -use_template 1 -use_timeline 0 -adaptation_sets "id=0,streams=v id=1,streams=a" \
    ${dash_protection[@]+"${dash_protection[@]}"} \
    -init_seg_name "$name-\$RepresentationID\$-init.m4s" \
    -media_seg_name "$name-\$RepresentationID\$-\$Number\$.m4s" "dash/$name.mpd"
done
awk '
  { print }
  /<AdaptationSet/ {
    print "<ContentProtection schemeIdUri=\"urn:mpeg:dash:mp4protection:2011\" value=\"cenc\" cenc:default_KID=\"9eb4050d-e44b-4802-932e-27d75083e266\" xmlns:cenc=\"urn:mpeg:cenc:2013\"/>"
    print "<ContentProtection schemeIdUri=\"urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed\"/>"
  }
' dash/protected.mpd > dash/protected-named.mpd
mv dash/protected-named.mpd dash/protected.mpd
# One set whose segments are numbered at a fixed length, which the live test also serves as live.
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=320x180:rate=30:duration=70" \
  "${dash_video[@]}" -b:v 300k \
  -f dash -seg_duration 2 -use_template 1 -use_timeline 0 \
  -init_seg_name 'single-$RepresentationID$-init.m4s' \
  -media_seg_name 'single-$RepresentationID$-$Number$.m4s' dash/single.mpd
# One file per set whose segment index (sidx) names its fragments, as an on-demand packager writes
# them. The test writes the manifest, with a SegmentBase for each.
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=320x180:rate=30:duration=70" \
  "${dash_video[@]}" -b:v 300k -an \
  -movflags +frag_keyframe+empty_moov+default_base_moof+global_sidx -f mp4 dash/ondemand-video.mp4
ffmpeg -v error -y \
  -f lavfi -i "sine=frequency=660:sample_rate=48000:duration=70" \
  -c:a aac -b:a 96k -frag_duration 2000000 \
  -movflags +empty_moov+default_base_moof+global_sidx -f mp4 dash/ondemand-audio.mp4
# WebM, which the DASH tests also play through the HLS path (#401): VP9 and Opus in sets of their
# own in numbered two second segments, as a live packager writes them, and one file per set whose
# Cues name its clusters, with the manifest ffmpeg writes for those files.
dash_vp9=(-c:v libvpx-vp9 -deadline realtime -cpu-used 8 -row-mt 1 -pix_fmt yuv420p -g 60 -keyint_min 60)
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=320x180:rate=30:duration=70" \
  -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=70" \
  -map 0:v -map 1:a "${dash_vp9[@]}" -b:v 300k -c:a libopus -b:a 64k \
  -f dash -dash_segment_type webm -seg_duration 2 -use_template 1 -use_timeline 1 \
  -adaptation_sets "id=0,streams=v id=1,streams=a" \
  -init_seg_name 'webm-$RepresentationID$-init.webm' \
  -media_seg_name 'webm-$RepresentationID$-$Number%05d$.webm' dash/webm.mpd
# Two picture sizes of VP9 in WebM with one Opus set, for a quality change between them (#566).
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=640x360:rate=30:duration=24" \
  -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=24" \
  -filter_complex "[0:v]split=2[big][in];[in]scale=320:180[small]" \
  -map "[small]" -map "[big]" -map 1:a "${dash_vp9[@]}" -b:v:0 300k -b:v:1 800k -c:a libopus -b:a 64k \
  -f dash -dash_segment_type webm -seg_duration 2 -use_template 1 -use_timeline 1 \
  -adaptation_sets "id=0,streams=v id=1,streams=a" \
  -init_seg_name 'webm-ladder-$RepresentationID$-init.webm' \
  -media_seg_name 'webm-ladder-$RepresentationID$-$Number%05d$.webm' dash/webm-ladder.mpd
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=320x180:rate=30:duration=70" \
  "${dash_vp9[@]}" -b:v 300k -an -f webm -dash 1 dash/ondemand-video.webm
ffmpeg -v error -y \
  -f lavfi -i "sine=frequency=660:sample_rate=48000:duration=70" \
  -c:a libopus -b:a 64k -vn -f webm -dash 1 -cluster_time_limit 2000 dash/ondemand-audio.webm
ffmpeg -v error -y \
  -f webm_dash_manifest -i dash/ondemand-video.webm -f webm_dash_manifest -i dash/ondemand-audio.webm \
  -c copy -map 0 -map 1 -f webm_dash_manifest -adaptation_sets "id=0,streams=0 id=1,streams=1" \
  dash/webm-ondemand.mpd
# Periods for the multi-period tests (#403), each twenty seconds of picture and sound in two second
# segments, whose manifests the tests write, and each with its own media time starting from zero,
# as ad insertion stitches them: ffmpeg's DASH muxer starts every media timeline at zero whatever
# offset it is given. In fMP4: a 320x180 Period, a 640x360 one, so its parameter sets differ, and a
# 320x180 one again. In WebM: a 320x180 Period and a 640x360 one. In MPEG-TS: two Periods.
for spec in "a|testsrc2=size=320x180|440" "b|smptebars=size=640x360|880" "c|testsrc=size=320x180|660"; do
  IFS='|' read -r name picture tone <<< "$spec"
  ffmpeg -v error -y \
    -f lavfi -i "$picture:rate=30:duration=20" -f lavfi -i "sine=frequency=$tone:sample_rate=48000:duration=20" \
    "${dash_video[@]}" -b:v 300k -c:a aac -b:a 96k \
    -f dash -seg_duration 2 -use_template 1 -use_timeline 0 -adaptation_sets "id=0,streams=v id=1,streams=a" \
    -init_seg_name "period-$name-\$RepresentationID\$-init.m4s" \
    -media_seg_name "period-$name-\$RepresentationID\$-\$Number\$.m4s" "dash/period-$name.mpd"
  # The same picture at 480x270, a second representation of the Period for a quality change (#566).
  ffmpeg -v error -y \
    -f lavfi -i "${picture%%=*}=size=480x270:rate=30:duration=20" \
    "${dash_video[@]}" -b:v 600k \
    -f dash -seg_duration 2 -use_template 1 -use_timeline 0 \
    -init_seg_name "period-$name-x-init.m4s" \
    -media_seg_name "period-$name-x-\$Number\$.m4s" "dash/period-$name-x.mpd"
done
# The three fMP4 Periods as one presentation with both picture representations in each (#566).
{
  echo '<?xml version="1.0" encoding="utf-8"?>'
  echo '<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT60S" minBufferTime="PT2S">'
  start=0
  for spec in "a|320|180" "b|640|360" "c|320|180"; do
    IFS='|' read -r name width height <<< "$spec"
    echo "<Period id=\"$name\" start=\"PT${start}S\" duration=\"PT20S\">"
    echo '<AdaptationSet id="0" contentType="video" mimeType="video/mp4">'
    echo "<Representation id=\"0\" codecs=\"avc1.42c01e\" bandwidth=\"300000\" width=\"$width\" height=\"$height\">"
    echo "<SegmentTemplate timescale=\"1000000\" duration=\"2000000\" startNumber=\"1\" media=\"period-$name-0-\$Number\$.m4s\" initialization=\"period-$name-0-init.m4s\"/>"
    echo '</Representation>'
    echo '<Representation id="x" codecs="avc1.42c01e" bandwidth="600000" width="480" height="270">'
    echo "<SegmentTemplate timescale=\"1000000\" duration=\"2000000\" startNumber=\"1\" media=\"period-$name-x-\$Number\$.m4s\" initialization=\"period-$name-x-init.m4s\"/>"
    echo '</Representation></AdaptationSet>'
    echo '<AdaptationSet id="1" contentType="audio" mimeType="audio/mp4" lang="en">'
    echo '<Representation id="1" codecs="mp4a.40.2" bandwidth="96000">'
    echo "<SegmentTemplate timescale=\"1000000\" duration=\"2000000\" startNumber=\"1\" media=\"period-$name-1-\$Number\$.m4s\" initialization=\"period-$name-1-init.m4s\"/>"
    echo '</Representation></AdaptationSet>'
    echo '</Period>'
    start=$((start + 20))
  done
  echo '</MPD>'
} > dash/periods-ladder.mpd
# A Period in another codec (#706): Period a's picture and sound again, the picture in HEVC, and a
# manifest that plays Period a and then this one. The player plays the two as two stream runs.
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=320x180:rate=30:duration=20" -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=20" \
  -c:v libx265 -preset ultrafast -pix_fmt yuv420p -tag:v hvc1 \
  -x265-params log-level=error:keyint=60:min-keyint=60:scenecut=0 -b:v 300k -c:a aac -b:a 96k \
  -f dash -seg_duration 2 -use_template 1 -use_timeline 0 -adaptation_sets "id=0,streams=v id=1,streams=a" \
  -init_seg_name "period-h-\$RepresentationID\$-init.m4s" \
  -media_seg_name "period-h-\$RepresentationID\$-\$Number\$.m4s" "dash/period-h.mpd"
# The features that read an item outside playback read every stream run (#1019): a manifest of
# three Periods in two codecs, H.264, then HEVC, then H.264 again, each with its own tone.
codec_periods() {
  local length="$1"
  shift
  echo '<?xml version="1.0" encoding="utf-8"?>'
  echo "<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"static\" mediaPresentationDuration=\"PT${length}S\" minBufferTime=\"PT2S\">"
  start=0
  for spec in "$@"; do
    IFS='|' read -r name codecs <<< "$spec"
    echo "<Period id=\"$name\" start=\"PT${start}S\" duration=\"PT20S\">"
    echo '<AdaptationSet id="0" contentType="video" mimeType="video/mp4">'
    echo "<Representation id=\"0\" codecs=\"$codecs\" bandwidth=\"300000\" width=\"320\" height=\"180\">"
    echo "<SegmentTemplate timescale=\"1000000\" duration=\"2000000\" startNumber=\"1\" media=\"period-$name-0-\$Number\$.m4s\" initialization=\"period-$name-0-init.m4s\"/>"
    echo '</Representation></AdaptationSet>'
    echo '<AdaptationSet id="1" contentType="audio" mimeType="audio/mp4" lang="en">'
    echo '<Representation id="1" codecs="mp4a.40.2" bandwidth="96000" audioSamplingRate="48000">'
    echo "<SegmentTemplate timescale=\"1000000\" duration=\"2000000\" startNumber=\"1\" media=\"period-$name-1-\$Number\$.m4s\" initialization=\"period-$name-1-init.m4s\"/>"
    echo '</Representation></AdaptationSet>'
    echo '</Period>'
    start=$((start + 20))
  done
  echo '</MPD>'
}
codec_periods 40 "a|avc1.42c01e" "h|hvc1.1.6.L60.90" > dash/codec-periods.mpd
codec_periods 60 "a|avc1.42c01e" "h|hvc1.1.6.L60.90" "c|avc1.42c01e" > dash/three-codec-periods.mpd
for spec in "a|testsrc2=size=320x180" "b|smptebars=size=640x360"; do
  IFS='|' read -r name picture <<< "$spec"
  ffmpeg -v error -y \
    -f lavfi -i "$picture:rate=30:duration=20" -f lavfi -i "sine=frequency=550:sample_rate=48000:duration=20" \
    -map 0:v -map 1:a "${dash_vp9[@]}" -b:v 300k -c:a libopus -b:a 64k \
    -f dash -dash_segment_type webm -seg_duration 2 -use_template 1 -use_timeline 0 \
    -adaptation_sets "id=0,streams=v id=1,streams=a" \
    -init_seg_name "webm-period-$name-\$RepresentationID\$-init.webm" \
    -media_seg_name "webm-period-$name-\$RepresentationID\$-\$Number\$.webm" "dash/webm-period-$name.mpd"
  ffmpeg -v error -y \
    -f lavfi -i "testsrc2=size=320x180:rate=30:duration=20" -f lavfi -i "sine=frequency=550:sample_rate=48000:duration=20" \
    "${dash_video[@]}" -b:v 300k -c:a aac -b:a 96k -muxdelay 0 -muxpreload 0 \
    -f segment -segment_time 2 -segment_format mpegts -segment_start_number 1 -reset_timestamps 0 \
    "dash/ts-period-$name-%d.ts"
done
# TTML in MP4 (stpp), one file whose segment index names it, which the DASH reader serves as WebVTT
# (#402): a cue every two seconds across the seventy, each shown for 900 ms.
for cue in $(seq 0 34); do
  printf '%d\n00:%02d:%02d,000 --> 00:%02d:%02d,900\nLigne %d\n\n' \
    $((cue + 1)) $((cue * 2 / 60)) $((cue * 2 % 60)) $((cue * 2 / 60)) $((cue * 2 % 60)) $((cue + 1))
done > dash/subs.srt
# ffmpeg 8 and earlier refuse to fragment TTML in MP4, so the clip is skipped there and the MANIFEST
# says so (#418). Any other failure of this step still stops the script.
stpp_log="$(mktemp)"
if ! ffmpeg -v error -y -i dash/subs.srt -c:s ttml -frag_duration 2000000 \
  -movflags +empty_moov+default_base_moof+global_sidx -f mp4 dash/subs-stpp.mp4 2> "$stpp_log"; then
    if grep -q "Fragmentation is not currently supported for TTML" "$stpp_log"; then
        rm -f dash/subs-stpp.mp4
        skip_fixture dash/subs-stpp.mp4 "ffmpeg $(ffmpeg_series) cannot write fragmented TTML in MP4; ffmpeg 9 can"
    else
        cat "$stpp_log" >&2
        rm -f "$stpp_log"
        exit 1
    fi
fi
rm -f "$stpp_log"

echo "Smooth Streaming presentation in smooth/: two video quality levels and the sound"
# Read by the Smooth Streaming tests (#700). Thirty seconds in two second fragments, written by
# ffmpeg's smoothstreaming muxer, with a keyframe at the start of each fragment.
rm -rf smooth
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=640x360:rate=30:duration=30" \
  -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=30" \
  -filter_complex "[0:v]split=2[hi][lo0];[lo0]scale=320:180[lo]" \
  -map "[lo]" -map "[hi]" -map 1:a \
  "${dash_video[@]}" -b:v:0 300k -b:v:1 900k -c:a aac -b:a 96k \
  -f smoothstreaming -min_frag_duration 2000000 smooth
# The muxer names each fragment by its real start. The priming of the sound moves the start of the
# picture to 21 ms, but the final manifest leaves out the start of the first fragment, which then
# reads as zero. So the start of each stream's first fragment is written into the manifest.
for type in video audio; do
  start="$(find smooth -name "Fragments($type=*)" | sed -n "s/.*Fragments($type=\([0-9]*\))$/\1/p" | sort -n | head -1)"
  awk -v type="$type" -v start="$start" '
    /<StreamIndex / { current = ($0 ~ "Type=\"" type "\"") }
    current && /<c n="0" / { sub(/<c n="0" /, "<c n=\"0\" t=\"" start "\" ") }
    { print }
  ' smooth/Manifest > smooth/Manifest.new
  mv smooth/Manifest.new smooth/Manifest
done

echo "Matroska editions in editions/: a season with a linked opening and ending, two cuts of a film, links"
# ffmpeg writes no ordered edition and no chapter that plays another file, so each file is made with
# ffmpeg and then given its segment UID and its editions by scripts/mkv-rewrite.py (#501). Every
# file differs from the one it joins in its picture size and its sound, so a join changes decoders
# and a test can tell from a picture's size which file it came from. Every sound is 48 kHz stereo,
# so the joins stay gapless. Keyframes fall each second, so a range that starts at half a second
# starts between two of them.
mkdir -p editions/season editions/season-no-op
# This script runs inside testmedia at the root of the repository, so the tool is one level up.
rewrite_tool=../scripts/mkv-rewrite.py
mkv_part() { # <out> <seconds> <size> <hertz> <audio codec args...>
    local out=$1 seconds=$2 size=$3 hertz=$4
    shift 4
    ffmpeg -v error -y \
      -f lavfi -i "testsrc2=size=$size:rate=30:duration=$seconds" \
      -f lavfi -i "sine=frequency=$hertz:sample_rate=48000:duration=$seconds" \
      -c:v libx264 -preset ultrafast -pix_fmt yuv420p -g 30 -keyint_min 30 -sc_threshold 0 \
      "$@" -ac 2 -shortest -write_crc32 0 "$out"
}
uid_episode=e9150de0000000000000000000000001
uid_op=0e0e0e00000000000000000000000002
uid_ed=ed0ed000000000000000000000000003
uid_film=f11f0000000000000000000000000004
uid_recap=4eca9000000000000000000000000005
uid_loop_a=a0000000000000000000000000000006
uid_loop_b=b0000000000000000000000000000007
mkv_part editions/op.raw.mkv 4 256x144 440 -c:a libopus -b:a 64k
mkv_part editions/episode.raw.mkv 5 320x180 660 -c:a aac -b:a 96k
mkv_part editions/ed.raw.mkv 4 384x216 880 -c:a aac -b:a 96k
mkv_part editions/film.raw.mkv 8 320x180 550 -c:a aac -b:a 96k
mkv_part editions/recap.raw.mkv 2 288x162 330 -c:a aac -b:a 96k
mkv_part editions/loop.raw.mkv 2 320x180 770 -c:a aac -b:a 96k
# The episode plays 0.5 s to 3.5 s of the opening, 0 s to 4 s of itself, and 1 s to 3 s of the
# ending: nine seconds, whose joins sit at 3 s and 7 s.
"$python" "$rewrite_tool" editions/op.raw.mkv editions/season/op.mkv --uid $uid_op
"$python" "$rewrite_tool" editions/ed.raw.mkv editions/season/ed.mkv --uid $uid_ed
"$python" "$rewrite_tool" editions/episode.raw.mkv editions/season/episode.mkv --uid $uid_episode --editions "[
  {\"uid\": 100, \"name\": \"Episode\", \"default\": true, \"ordered\": true, \"chapters\": [
    {\"uid\": 101, \"name\": \"Opening\", \"start\": 0.5, \"end\": 3.5, \"skip\": 1, \"segment\": \"$uid_op\"},
    {\"uid\": 102, \"name\": \"Part A\", \"start\": 0, \"end\": 4},
    {\"uid\": 103, \"name\": \"Ending\", \"start\": 1, \"end\": 3, \"segment\": \"$uid_ed\"}]}]"
# An edition that is not ordered: ordinary chapters, of which one says it is the recap.
"$python" "$rewrite_tool" editions/op.raw.mkv editions/chapters.mkv --editions "[
  {\"uid\": 600, \"default\": true, \"chapters\": [
    {\"uid\": 601, \"name\": \"Before\", \"start\": 0, \"end\": 1.5, \"skip\": 3},
    {\"uid\": 602, \"name\": \"Story\", \"start\": 1.5, \"end\": 4}]}]"
cp editions/season/episode.mkv editions/season/ed.mkv editions/season-no-op/
# The film's theatrical cut plays 0 s to 3 s and 5 s to 8 s, past a disabled chapter, and its last
# chapter is hidden, so it plays and is not listed. The extended cut plays the scene between.
"$python" "$rewrite_tool" editions/film.raw.mkv editions/film.mkv --uid $uid_film --editions "[
  {\"uid\": 200, \"name\": \"Theatrical\", \"default\": true, \"ordered\": true, \"chapters\": [
    {\"uid\": 201, \"name\": \"Act one\", \"start\": 0, \"end\": 3},
    {\"uid\": 203, \"name\": \"Outtakes\", \"start\": 3, \"end\": 5, \"enabled\": false},
    {\"uid\": 202, \"name\": \"Act three\", \"start\": 5, \"end\": 8, \"hidden\": true}]},
  {\"uid\": 210, \"name\": \"Extended\", \"ordered\": true, \"chapters\": [
    {\"uid\": 211, \"name\": \"Act one\", \"start\": 0, \"end\": 3},
    {\"uid\": 212, \"name\": \"Deleted scene\", \"start\": 3, \"end\": 5},
    {\"uid\": 213, \"name\": \"Act three\", \"start\": 5, \"end\": 8}]}]"
# The recap plays its own two seconds and then the film's theatrical cut whole: eight seconds.
"$python" "$rewrite_tool" editions/recap.raw.mkv editions/recap.mkv --uid $uid_recap --editions "[
  {\"uid\": 300, \"name\": \"Recap\", \"default\": true, \"ordered\": true, \"chapters\": [
    {\"uid\": 301, \"name\": \"Previously\", \"start\": 0, \"end\": 2},
    {\"uid\": 302, \"name\": \"The film\", \"start\": 0, \"end\": 6, \"segment\": \"$uid_film\", \"edition\": 200}]}]"
# Two files whose editions play each other whole: A plays itself and then B, and B plays one second
# of itself and then A again, a loop the player refuses after B's second.
"$python" "$rewrite_tool" editions/loop.raw.mkv editions/loop-a.mkv --uid $uid_loop_a --editions "[
  {\"uid\": 400, \"name\": \"A\", \"default\": true, \"ordered\": true, \"chapters\": [
    {\"uid\": 401, \"name\": \"A\", \"start\": 0, \"end\": 2},
    {\"uid\": 402, \"name\": \"B\", \"start\": 0, \"end\": 1, \"segment\": \"$uid_loop_b\", \"edition\": 500}]}]"
"$python" "$rewrite_tool" editions/loop.raw.mkv editions/loop-b.mkv --uid $uid_loop_b --editions "[
  {\"uid\": 500, \"name\": \"B\", \"default\": true, \"ordered\": true, \"chapters\": [
    {\"uid\": 501, \"name\": \"B\", \"start\": 0, \"end\": 1},
    {\"uid\": 502, \"name\": \"Back to A\", \"start\": 0, \"end\": 2, \"segment\": \"$uid_loop_a\", \"edition\": 400}]}]"
rm -f editions/*.raw.mkv

echo "360 degree video in spherical/: one whole sphere, one with a pose and one tile of it"
# ffmpeg writes no projection, so scripts/mkv-rewrite.py writes each file's (#460). The picture is
# equirectangular, 512 by 256, in eight vertical bands of 45 degrees of longitude each, centred on
# 0, 45, 90 and so on, so the band behind the viewer is split between the left and the right edge,
# where the picture wraps. A darker band runs along the top and another along the bottom, 22.5
# degrees of latitude each. From the left: blue (180 degrees), magenta (-135), white (-90), orange
# (-45), red (0, the centre), yellow (45), green (90), cyan (135) and blue again; the top is dark
# grey and the bottom brown. Ten seconds long, so a test that turns the view for three seconds
# while it plays still has a clip under it on a slow runner.
mkdir -p spherical
sphere_bands="color=c=0x0000FF:s=512x256:r=30:d=10"
sphere_bands="$sphere_bands,drawbox=x=32:y=0:w=64:h=256:color=0xFF00FF:t=fill"
sphere_bands="$sphere_bands,drawbox=x=96:y=0:w=64:h=256:color=0xFFFFFF:t=fill"
sphere_bands="$sphere_bands,drawbox=x=160:y=0:w=64:h=256:color=0xFF8000:t=fill"
sphere_bands="$sphere_bands,drawbox=x=224:y=0:w=64:h=256:color=0xFF0000:t=fill"
sphere_bands="$sphere_bands,drawbox=x=288:y=0:w=64:h=256:color=0xFFFF00:t=fill"
sphere_bands="$sphere_bands,drawbox=x=352:y=0:w=64:h=256:color=0x00FF00:t=fill"
sphere_bands="$sphere_bands,drawbox=x=416:y=0:w=64:h=256:color=0x00FFFF:t=fill"
sphere_bands="$sphere_bands,drawbox=x=0:y=0:w=512:h=32:color=0x303030:t=fill"
sphere_bands="$sphere_bands,drawbox=x=0:y=224:w=512:h=32:color=0x603000:t=fill"
sphere_video=(-c:v libx264 -preset ultrafast -pix_fmt yuv420p -crf 12 -g 30 -write_crc32 0)
ffmpeg -v error -y -f lavfi -i "$sphere_bands" "${sphere_video[@]}" spherical/equirect.raw.mkv
# The tile is the middle half of the width, from -90 to 90 degrees, and the whole height.
ffmpeg -v error -y -f lavfi -i "$sphere_bands,crop=256:256:128:0" "${sphere_video[@]}" spherical/equirect-tile.raw.mkv
"$python" "$rewrite_tool" spherical/equirect.raw.mkv spherical/equirect.mkv --projection '{"type": "equirectangular"}'
"$python" "$rewrite_tool" spherical/equirect.raw.mkv spherical/equirect-yaw30.mkv \
  --projection '{"type": "equirectangular", "yaw": 30}'
"$python" "$rewrite_tool" spherical/equirect-tile.raw.mkv spherical/equirect-tile.mkv \
  --projection '{"type": "equirectangular", "left": 0.25, "right": 0.25}'
rm -f spherical/*.raw.mkv

echo "MP4 under Common Encryption: protected.mp4, protected-fragmented.mp4 and their clear twin protected-clear.mp4"
# The twin holds the same samples in the clear, so a test compares what the two decode to. ffmpeg
# writes the cenc scheme only, one key for both tracks; Mp4Encryptor in the JVM tests of
# kiteplayer-ffmpeg makes the other schemes from the twin. The key id and the key are made up.
ffmpeg -v error -y \
  -f lavfi -i "testsrc2=size=320x180:rate=30:duration=2" \
  -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=2" \
  -c:v libx264 -preset ultrafast -bf 2 -g 30 -pix_fmt yuv420p -c:a aac -b:a 96k -ac 2 protected-clear.mp4
ffmpeg -v error -y -i protected-clear.mp4 -map 0 -c copy \
  -encryption_scheme cenc-aes-ctr -encryption_kid 9eb4050de44b4802932e27d75083e266 \
  -encryption_key 166634c675823c235a4a9446fad52e4d protected.mp4
# The picture alone, in two fragments. The second fragment's senc box for sound would list the
# samples of the first again (ffmpeg 9.1), so a reader takes the wrong initialization vectors.
ffmpeg -v error -y -i protected-clear.mp4 -map 0:v -c copy -movflags +frag_keyframe+empty_moov+default_base_moof \
  -encryption_scheme cenc-aes-ctr -encryption_kid 9eb4050de44b4802932e27d75083e266 \
  -encryption_key 166634c675823c235a4a9446fad52e4d protected-fragmented.mp4
# ffmpeg 6.1 writes this file so that no FFmpeg can open it, itself included.
if ! ffmpeg -v error -decryption_key 166634c675823c235a4a9446fad52e4d -i protected-fragmented.mp4 -f null - 2>/dev/null; then
    rm -f protected-fragmented.mp4
    skip_fixture protected-fragmented.mp4 "ffmpeg $(ffmpeg_series) cannot write a fragmented encrypted MP4 that opens; ffmpeg 9 can"
fi

echo "stereo 3D video in stereo/: side by side half and full packed, an untagged twin and a top and bottom 360 degree clip"
# ffmpeg writes Matroska's StereoMode from the stream tag stereo_mode, and an MP4 st3d box when a
# stream that has a stereo layout is copied into MP4 with -strict unofficial (#697). Each eye's
# view is one flat colour with a mark of another, so a test tells the eyes apart and sees a
# stretch: the left eye red with a white mark over its left quarter, the right eye blue with a
# yellow mark over its right quarter.
# - sbs-half.mkv: 256 by 128, each view 128 by 128, which the player stretches back to 2:1,
#   because the whole picture is narrower than 2.5 times its height.
# - sbs-full.mkv: 512 by 128, each view 256 by 128 at its own size.
# - sbs-untagged.mkv: sbs-half.mkv with no StereoMode.
# - sbs-half-arcd.rgb: FFmpeg's red and cyan anaglyph of sbs-half.mkv's first picture, raw RGB.
# - tb-360.mp4: 512 by 512, top and bottom, each view a whole 512 by 256 sphere of the bands of
#   spherical/ above, the right eye's negated, with Google's spherical boxes as well as st3d.
mkdir -p stereo
stereo_video=(-c:v libx264 -preset ultrafast -pix_fmt yuv420p -crf 12 -g 30 -write_crc32 0)
stereo_left="color=c=0xFF0000:s=WxH:r=30:d=2,drawbox=x=0:y=0:w=iw/4:h=ih:color=0xFFFFFF:t=fill"
stereo_right="color=c=0x0000FF:s=WxH:r=30:d=2,drawbox=x=iw*3/4:y=0:w=iw/4:h=ih:color=0xFFFF00:t=fill"
stereo_pair() {
    # The two views of $1 by $2 side by side.
    printf '%s[l];%s[r];[l][r]hstack' "${stereo_left/WxH/$1x$2}" "${stereo_right/WxH/$1x$2}"
}
ffmpeg -v error -y -filter_complex "$(stereo_pair 128 128)" "${stereo_video[@]}" \
  -metadata:s:v stereo_mode=left_right stereo/sbs-half.mkv
ffmpeg -v error -y -filter_complex "$(stereo_pair 256 128)" "${stereo_video[@]}" \
  -metadata:s:v stereo_mode=left_right stereo/sbs-full.mkv
ffmpeg -v error -y -filter_complex "$(stereo_pair 128 128)" "${stereo_video[@]}" stereo/sbs-untagged.mkv
ffmpeg -v error -y -filter_complex "${sphere_bands/d=10/d=3}[l];${sphere_bands/d=10/d=3},negate[r];[l][r]vstack" \
  "${stereo_video[@]}" -metadata:s:v stereo_mode=top_bottom stereo/tb-360.raw.mkv
"$python" "$rewrite_tool" stereo/tb-360.raw.mkv stereo/tb-360.tagged.mkv --projection '{"type": "equirectangular"}'
if ffmpeg -v error -y -i stereo/tb-360.tagged.mkv -c copy -strict unofficial stereo/tb-360.mp4 &&
    ffprobe -v error -show_entries stream_side_data=type -of csv=p=0 stereo/tb-360.mp4 | grep -qi "top and bottom"; then
    :
else
    rm -f stereo/tb-360.mp4
    skip_fixture stereo/tb-360.mp4 "this ffmpeg writes no st3d box into MP4"
fi
rm -f stereo/*.raw.mkv stereo/*.tagged.mkv
# The red and cyan anaglyph FFmpeg's stereo3d filter makes of sbs-half.mkv's first picture, 128 by
# 128 RGB bytes, which a renderer's own anaglyph is compared with.
ffmpeg -v error -y -i stereo/sbs-half.mkv -vf "format=rgb24,stereo3d=sbsl:arcd" -frames:v 1 \
  -f rawvideo -pix_fmt rgb24 stereo/sbs-half-arcd.rgb

# ---------------------------------------------------------------------------------------------
# Provenance.
#
# These clips are gitignored and regenerated by whatever `ffmpeg` happens to be on PATH, and the
# encoder VERSION changes what comes out. That is not theory: on 2026-08-24 the subtitle-cue matrix
# row passed on this Mac against ffmpeg 8.0 and failed on a runner against 8.1.2, because the two
# muxers interleave the first cue differently. The test was wrong to depend on interleaving and was
# fixed, but the day was spent finding that out.
#
# The CHECKSUMS here still gate nothing, on purpose: a checksum gate would turn every legitimate
# ffmpeg upgrade into a red build. They record what made the clips so the next difference is a diff
# rather than an investigation. CI prints it; a reader compares two runs and sees the version move.
#
# The generator VERSION gates nothing by itself either. The top of this script records it and warns
# when its major is not the expected one, and only TESTMEDIA_STRICT_FFMPEG=1 turns that into a stop.
echo "H.264 elementary stream, 320x240 at 30 fps with no B-frames, for captions written into it"
# The A/53 caption messages are written into it by the test that reads it, byte by byte, so every
# caption it expects is visible there (#236). No ffmpeg puts captions of its own making into a
# video stream: libx264 writes only the ones its input frames already carry.
ffmpeg -v error -y -f lavfi -i "testsrc2=size=320x240:rate=30:duration=3" \
  -c:v libx264 -preset ultrafast -bf 0 -g 30 -pix_fmt yuv420p -f h264 cc-base.h264

echo "Interlaced video whose container does not say so: a DV frame of a camera and MPEG-4, and progressive MPEG-4"
# Vertical stripes that move half a period between the two fields of a frame, so every row of one
# field disagrees with the rows of the other. ffprobe names the field order of all three "unknown",
# and only the decoded frames of the first two are marked interlaced (#1306).
stripes="geq=lum='if(lt(mod(X+4*N\,16)\,8)\,40\,210)':cb=128:cr=128"
ffmpeg -v error -y -f lavfi -i "color=gray:size=720x576:rate=50" \
  -vf "$stripes,interlace=scan=bff:lowpass=0,format=yuv420p" -frames:v 4 -c:v dvvideo -f dv unmarked-interlaced.dv
ffmpeg -v error -y -f lavfi -i "color=gray:size=64x48:rate=50" \
  -vf "$stripes,interlace=scan=tff:lowpass=0,format=yuv420p" -frames:v 5 -c:v mpeg4 -q:v 3 -flags +ildct+ilme \
  unmarked-interlaced.mp4
ffmpeg -v error -y -f lavfi -i "testsrc2=size=64x48:rate=25" -frames:v 5 -c:v mpeg4 -q:v 4 unmarked-progressive.mp4

MANIFEST=MANIFEST.txt
{
    echo "# KitePlayer test fixtures. Generated by scripts/testmedia.sh."
    echo "# The generator SERIES below is RECORDED, not gated: a mismatch prints and continues."
    echo "# not verified, so that 'why did that row behave differently' has an answer that is a"
    echo "# diff rather than a guess."
    echo
    echo "generator: $(ffmpeg -version 2>/dev/null | head -1)"
    echo "host:      $(uname -sm)"
    echo
    # One line per fixture this ffmpeg could not make, which the test that reads it checks (#418).
    for skipped in ${skipped_fixtures[@]+"${skipped_fixtures[@]}"}; do
        echo "skipped:   $skipped"
    done
    echo
    printf "%-64s %12s  %s\n" "FILE" "BYTES" "SHA256"
    for f in $(ls | grep -v "^${MANIFEST}$" | sort); do
        [ -f "$f" ] || continue
        printf "%-64s %12s  %s\n" "$f" "$(wc -c < "$f" | tr -d ' ')" "$(sha256_of "$f")"
    done
} > "$MANIFEST"

echo
# Counted, not offset from the header's line count: that was a magic "- 6" that silently went
# wrong the moment this header gained a line.
fixture_count=$(ls | grep -v "^${MANIFEST}$" | wc -l | tr -d ' ')
echo "wrote testmedia/$MANIFEST: $fixture_count fixtures, generator $(ffmpeg_series)"
