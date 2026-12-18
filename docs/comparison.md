# KitePlayer against other players

This page holds the measured comparison of KitePlayer with other players (#692). It reports
numbers. It is not a claim of parity, and nothing here gates a build: the other players' versions
change outside this project. The README keeps "aims to" until a report from this page links from
it.

What is measured, for every player, on the same clip and with software decoding forced:

- the time from asking for a file to its first picture;
- precise seeks at ten targets: how long until the target picture, and whether it is the target
  picture, checked by the picture itself and not only by the player's own clock;
- pictures dropped or shown late in steady playback, from each player's own counters;
- processor time and peak memory over 60 seconds of playback.

Not measured here: Media3 and AVPlayer, which need devices; the audible offset between sound and
picture, and energy, which no runner can measure. Those stay a written procedure on the phones.

## How to run it

```
scripts/player-comparison.py            # all three players, 3 warm-up rounds, 5 samples, 60 s runs
scripts/player-comparison.py --players kiteplayer,mpv --samples 3 --steady-seconds 20
scripts/player-comparison.py --gate     # also hold KitePlayer to its previous release
```

It needs `ffmpeg`, `mpv` and VLC, and Python 3 with numpy for the picture match. On Ubuntu:
`apt-get install mpv vlc-bin vlc-plugin-base`. On macOS: `brew install ffmpeg mpv` and
`brew install --cask vlc`; the script finds VLC on the path, then in `/Applications`, or where
the `VLC` variable names it. Processor time and memory come from `/proc` on Linux and from `ps`
on macOS, and KitePlayer reads its own processor time through the JDK on both. It writes every
reading to `build/comparison/results.jsonl` and the tables to `build/comparison/summary.md`. Run
it on an otherwise quiet machine, and never beside another build in the same checkout:
KitePlayer's half runs through `./kotlin test`.

## The monthly run and the self-gate

`.github/workflows/player-comparison.yml` runs the script on the macOS runner on the 9th of each
month and on demand, and keeps every reading as an artifact. `ci.yml` never calls it: timings
fail under load, and `publish.yml` runs all of `ci.yml`, so a slow minute here would stop a
release.

With `--gate` the script holds KitePlayer to its own previous release, never to the other
players, whose versions change outside this project:

- Every seek must land exactly on its target picture: by KitePlayer's own clock, by the picture
  matched against the clip, and byte for byte. This has no tolerance and no second try.
- The medians of the open, the seek, the processor time and the peak memory are compared with
  `comparison-baseline.json`, the previous release's medians. One more than 20 % worse sends
  KitePlayer through the whole run again, alone, once, and the gate fails only if a reading is
  still more than 20 % worse.
- With no baseline yet, or a baseline from another processor, only the seeks are checked, and
  the log says so. Timings from two machines are not comparable.

After a release, record its baseline from that release's monthly or dispatched run: download the
`player-comparison` artifact and run
`scripts/player-comparison.py --baseline-from <artifact folder> --write-baseline <version>`, then
commit `comparison-baseline.json`. No baseline is committed yet: the only run so far is the Linux
one below, and the gate compares only readings from the runner it runs on.

## Method

**The clip.** The script makes it with the ffmpeg on the path: 70 seconds of `testsrc2` at
1920x1080 and 30 pictures a second, H.264 (`libx264 -preset ultrafast`, 4:2:0, 8 bit) with a
keyframe every 2 seconds exactly, and a 440 Hz AAC tone. The seek targets are odd whole seconds
(5, 9, 13, 17, 21, 27, 33, 41, 47, 53), each one second past a keyframe, so a precise seek has to
decode 30 pictures it does not show. Whole seconds, because VLC's remote control takes no
fraction.

**The same output for every player.** None of them draws or plays sound:

| | KitePlayer | mpv | VLC |
|---|---|---|---|
| Video output | a screen that takes each picture and reads none of its pixels | `--vo=null` | `--vout=vdummy` |
| Audio output | a sound device paced on the wall clock, no sound card | `--ao=null` | `--aout=adummy` |
| Decoding | `HwdecPolicy.Off` | `--hwdec=no` | `--avcodec-hw=none` |
| Read through | `PlayerComparisonTest`, which notes each picture handed to its screen | JSON IPC socket | remote control socket (`oldrc`) and its `-vv` log |
| Process | one JVM for all open and seek rounds; a fresh JVM for each steady run | one process for the open and seek rounds; a fresh one for each steady run | a fresh process for each round and each steady run |

Each run also checks that decoding stayed in software (the last row of the table).

**Open.** From the call that opens the file (`open`, `loadfile`, `add`) to the first picture:
KitePlayer's screen being handed it, mpv's `playback-restart` event, VLC's "Received first
picture" log line. Three warm-up rounds are not recorded, then five are.

**Seek.** KitePlayer and mpv seek while paused, as precise seeks (`SeekMode.Precise`,
`absolute+exact`), and the reading ends when the target picture is handed to the screen
(KitePlayer) or at `playback-restart` (mpv). VLC applies no seek while paused, so it seeks while
playing, and the reading ends at its "Decoder wait done" log line, which comes when its decoders
hold the target after decoding and dropping the pictures before it.

**Which picture the seek showed.** In the first recorded round each player's picture at each
target is compared with the clip's own pictures from three before the target to three after,
decoded by ffmpeg.

- KitePlayer keeps the brightness plane of the picture it was handed, and it is compared byte for
  byte: a match is the frame hash the issue asks for.
- mpv's picture comes from its `screenshot-to-file ... video` command, which works with the null
  output. A screenshot has been through mpv's colour conversion, so it cannot match byte for byte.
  It is turned back into brightness and matched by correlation, which a change of range or matrix
  does not move. The table gives the correlation of the best match and how far it beat the next
  picture. This is a weaker reading than KitePlayer's.
- VLC is not read: its remote control reports the position in whole seconds, and its null output
  keeps no picture to take.

**Steady playback.** A fresh process opens the clip and plays for 60 seconds, counted from the
open. Over that window: processor time from `/proc/<pid>/stat` (user plus system, every thread),
peak resident memory from `VmRSS` in `/proc/<pid>/status` read every 200 ms, and at the end each
player's own counters: KitePlayer's `PlaybackStats.droppedFramesLate` and `droppedFramesDecode`;
mpv's `frame-drop-count`, `decoder-frame-drop-count` and `vo-delayed-frame-count`; VLC's
`stats` lines "frames displayed" and "frames lost". "Pictures shown" is KitePlayer's count of
pictures handed to its screen, mpv's `estimated-frame-number` (a position, not a count) and VLC's
"frames displayed". The three players take turns, run by run, so a change in the machine's load
spreads over all of them.

## The limits of these numbers

- **The machine was not quiet.** The run below shared its machine with other work: the load
  average was between 9 and 19 on 4 cores during the runs, mostly about 14. Every number is a
  loaded number, and the spreads show it. It was not repeated until it looked better.
- **No player drew anything.** A null output skips the colour conversion and the upload that a
  real window pays for, and every player pays it differently. The processor figures are decoding
  and pacing only.
- **KitePlayer runs in a test JVM, not an application.** The JVM has no separate release build;
  the open and seek rounds run after three warm-up rounds in one JVM, so its compiler has warmed
  up. The steady runs start a fresh JVM each, as the other players start a fresh process, so their
  60 seconds include the JIT compiling the player, and their memory includes the test runner and
  a heap the JVM sized for itself. The steady window starts at the open, after the JVM started;
  for mpv and VLC it starts at the process start, which counts their own start against them.
- **The marks are not the same event.** KitePlayer's mark is its screen being handed the picture,
  mpv's is the event it sends once the picture is out, and VLC's is a log line read through a pipe,
  which adds the pipe's delay; VLC's open mark is the first decoded picture, not the first shown.
  VLC's seeks run while playing, the others' while paused.
- **Each player uses its own FFmpeg.** KitePlayer decodes through KiteFFmpeg's FFmpeg 9; mpv and
  VLC use Ubuntu's FFmpeg 6.1. Each uses as many decoding threads as it chooses.
- **One clip.** A test pattern, easy to decode, with short keyframe spacing. Files with long
  keyframe spacing, B-frames, 10 bit or other codecs are not covered yet.
- **Not the macOS runner.** The decision in #692 runs this monthly on the macOS runner; this first
  report is from a Linux container. The workflow and the macOS readings have not run yet.

## Report of 2026-12-11

Commit b95bf178 of KitePlayer, run on 2026-12-11.

| | |
|---|---|
| Machine | Linux container, Ubuntu 24.04.5 LTS, kernel 6.18 |
| Processor | Intel Xeon @ 2.10 GHz, 4 logical cores |
| Memory | 16 GB |
| Load average | 9 to 19 during the runs, mostly about 14 |
| Java | OpenJDK 21.0.13 |
| KitePlayer | this commit, with KiteFFmpeg 0.7.0 (FFmpeg 9 line) |
| mpv | 0.37.0, with FFmpeg 6.1.1 (Ubuntu 6.1.1-3ubuntu5) |
| VLC | 3.0.20 Vetinari |
| ffmpeg that made the clip | 6.1.1 (Ubuntu 6.1.1-3ubuntu5) |
| Rounds | 3 warm-up and 5 recorded open and seek rounds; 5 steady runs of 60 s each |

Each cell is the median, then the smallest to the largest reading, the 90th percentile and the
number of readings.

| Measure | kiteplayer | mpv | vlc |
|---|---|---|---|
| Open to first picture, ms | 94.4 (77.7 to 135.7, p90 135.7, n 5) | 39.3 (34.3 to 51.0, p90 51.0, n 5) | 129.7 (78.6 to 177.6, p90 177.6, n 5) |
| Precise seek to first picture at the target, ms | 228.6 (145.7 to 390.0, p90 296.8, n 50) | 140.1 (103.8 to 213.8, p90 187.4, n 50) | 175.3 (132.0 to 245.8, p90 217.3, n 50) |
| Seek landing against target, by the player's own clock, media ms | 0.0 (0.0 to 0.0, p90 0.0, n 50) | 0.0 (0.0 to 0.0, p90 0.0, n 50) | not read |
| Seek landing by the picture itself, frames from the target | 0.0 (0.0 to 0.0, p90 0.0, n 10) | 0.0 (0.0 to 0.0, p90 0.0, n 10) | not read |
| Picture byte for byte the target's (1 yes) | 1.0 (1.0 to 1.0, p90 1.0, n 10) | not read | not read |
| Correlation of the screenshot with its best match | not read | 0.9757 (0.9756 to 0.9757, p90 0.9757, n 10) | not read |
| How far the best match beat the next picture, in correlation | not read | 0.0257 (0.0196 to 0.0288, p90 0.0270, n 10) | not read |
| Processor time over the steady run, % of one core | 31.1 (25.6 to 33.6, p90 33.6, n 5) | 13.3 (10.9 to 14.2, p90 14.2, n 5) | 12.5 (10.0 to 12.7, p90 12.7, n 5) |
| Processor time over the steady run, ms | 18660.0 (15340.0 to 20150.0, p90 20150.0, n 5) | 7990.0 (6530.0 to 8550.0, p90 8550.0, n 5) | 7500.0 (6030.0 to 7640.0, p90 7640.0, n 5) |
| Peak resident memory, MiB | 346.9 (331.1 to 378.5, p90 378.5, n 5) | 114.3 (113.5 to 114.5, p90 114.5, n 5) | 168.0 (156.2 to 168.2, p90 168.2, n 5) |
| Pictures shown in the steady run | 1766.0 (1752.0 to 1779.0, p90 1779.0, n 5) | 1797.0 (1793.0 to 1798.0, p90 1798.0, n 5) | 1789.0 (1782.0 to 1789.0, p90 1789.0, n 5) |
| Pictures shown more than one frame late | 0.0 (0.0 to 0.0, p90 0.0, n 5) | 0.0 (0.0 to 0.0, p90 0.0, n 5) | not read |
| Pictures dropped as late (player's own count) | 1.0 (0.0 to 3.0, p90 3.0, n 5) | 0.0 (0.0 to 0.0, p90 0.0, n 5) | 0.0 (0.0 to 0.0, p90 0.0, n 5) |
| Pictures dropped before decoding (player's own count) | 0.0 (0.0 to 0.0, p90 0.0, n 5) | 0.0 (0.0 to 0.0, p90 0.0, n 5) | not read |
| Hardware decoding used (0 means software) | 0.0 (0.0 to 0.0, p90 0.0, n 5) | 0.0 (0.0 to 0.0, p90 0.0, n 5) | 0.0 (0.0 to 0.0, p90 0.0, n 5) |

What the table says, without reading more into it:

- Every seek of KitePlayer and mpv landed on the target picture. KitePlayer's pictures were the
  target's byte for byte at all ten targets.
- mpv opened and sought fastest on this machine. KitePlayer's open sat between mpv's and VLC's,
  and its seeks took longest, by about 90 ms at the median against mpv.
- In steady playback KitePlayer used 2.3 to 2.5 times the processor time of mpv and VLC, and about
  3 times mpv's memory. Part of both is the JVM itself (see the limits above); how much is not
  measured here.
- KitePlayer showed about 30 fewer pictures in its 60 seconds. The likely reason is a slower first
  open and start in a fresh JVM, which the steady run does not time on its own. It dropped 0 to 3
  pictures as late in each run; mpv and VLC dropped none.

## Raw samples

Every reading of the run above, in the order taken. Seek readings are listed by target.

- kiteplayer, `open_to_first_frame_ms`: 94.4, 135.7, 133.6, 77.7, 85.6
- kiteplayer, `seek_to_first_frame_ms`:
  - sample 0: 5s 229.0, 9s 207.4, 13s 202.0, 17s 167.3, 21s 228.3, 27s 390.0, 33s 191.9, 41s 228.9, 47s 252.4, 53s 295.9
  - sample 1: 5s 204.4, 9s 223.6, 13s 198.5, 17s 296.8, 21s 177.9, 27s 234.2, 33s 240.6, 41s 279.0, 47s 238.0, 53s 233.8
  - sample 2: 5s 182.3, 9s 145.7, 13s 203.1, 17s 185.8, 21s 222.5, 27s 237.6, 33s 277.4, 41s 270.9, 47s 266.7, 53s 274.9
  - sample 3: 5s 323.8, 9s 222.5, 13s 235.7, 17s 198.3, 21s 203.8, 27s 202.8, 33s 162.8, 41s 222.9, 47s 211.6, 53s 217.1
  - sample 4: 5s 239.3, 9s 248.4, 13s 336.9, 17s 317.7, 21s 308.8, 27s 256.8, 33s 198.4, 41s 199.5, 47s 223.7, 53s 238.4
- kiteplayer, `seek_landing_error_ms`:
  - sample 0: 5s 0, 9s 0, 13s 0, 17s 0, 21s 0, 27s 0, 33s 0, 41s 0, 47s 0, 53s 0
  - sample 1: 5s 0, 9s 0, 13s 0, 17s 0, 21s 0, 27s 0, 33s 0, 41s 0, 47s 0, 53s 0
  - sample 2: 5s 0, 9s 0, 13s 0, 17s 0, 21s 0, 27s 0, 33s 0, 41s 0, 47s 0, 53s 0
  - sample 3: 5s 0, 9s 0, 13s 0, 17s 0, 21s 0, 27s 0, 33s 0, 41s 0, 47s 0, 53s 0
  - sample 4: 5s 0, 9s 0, 13s 0, 17s 0, 21s 0, 27s 0, 33s 0, 41s 0, 47s 0, 53s 0
- mpv, `open_to_first_frame_ms`: 34.3, 38.0, 39.3, 40.5, 51.0
- mpv, `seek_to_first_frame_ms`:
  - sample 0: 5s 167.1, 9s 119.8, 13s 109.1, 17s 134.8, 21s 135.3, 27s 138.5, 33s 133.8, 41s 156.7, 47s 153.2, 53s 133.8
  - sample 1: 5s 138.3, 9s 103.8, 13s 127.1, 17s 117.4, 21s 115.8, 27s 110.2, 33s 116.1, 41s 114.2, 47s 116.8, 53s 125.8
  - sample 2: 5s 137.1, 9s 128.2, 13s 169.0, 17s 153.2, 21s 110.0, 27s 105.5, 33s 115.1, 41s 108.6, 47s 170.1, 53s 167.5
  - sample 3: 5s 187.8, 9s 143.7, 13s 181.8, 17s 190.3, 21s 155.8, 27s 187.4, 33s 127.8, 41s 119.8, 47s 148.1, 53s 141.6
  - sample 4: 5s 213.8, 9s 193.4, 13s 153.4, 17s 166.3, 21s 206.4, 27s 170.6, 33s 177.1, 41s 148.2, 47s 153.0, 53s 172.9
- mpv, `seek_landing_error_ms`:
  - sample 0: 5s 0, 9s 0, 13s 0, 17s 0, 21s 0, 27s 0, 33s 0, 41s 0, 47s 0, 53s 0
  - sample 1: 5s 0, 9s 0, 13s 0, 17s 0, 21s 0, 27s 0, 33s 0, 41s 0, 47s 0, 53s 0
  - sample 2: 5s 0, 9s 0, 13s 0, 17s 0, 21s 0, 27s 0, 33s 0, 41s 0, 47s 0, 53s 0
  - sample 3: 5s 0, 9s 0, 13s 0, 17s 0, 21s 0, 27s 0, 33s 0, 41s 0, 47s 0, 53s 0
  - sample 4: 5s 0, 9s 0, 13s 0, 17s 0, 21s 0, 27s 0, 33s 0, 41s 0, 47s 0, 53s 0
- vlc, `open_to_first_frame_ms`: 155.3, 129.7, 177.6, 78.6, 96.2
- vlc, `seek_to_first_frame_ms`:
  - sample 0: 5s 226.0, 9s 135.6, 13s 153.3, 17s 177.4, 21s 149.9, 27s 161.3, 33s 211.7, 41s 183.4, 47s 139.5, 53s 175.4
  - sample 1: 5s 197.8, 9s 199.7, 13s 178.8, 17s 161.3, 21s 215.3, 27s 167.1, 33s 161.6, 41s 147.1, 47s 193.8, 53s 161.0
  - sample 2: 5s 245.8, 9s 210.4, 13s 215.2, 17s 237.4, 21s 242.6, 27s 188.4, 33s 174.0, 41s 208.3, 47s 151.8, 53s 168.8
  - sample 3: 5s 201.2, 9s 158.0, 13s 140.9, 17s 158.8, 21s 153.9, 27s 207.5, 33s 203.4, 41s 132.0, 47s 137.8, 53s 164.2
  - sample 4: 5s 180.5, 9s 185.4, 13s 163.7, 17s 217.3, 21s 164.3, 27s 229.7, 33s 214.6, 41s 147.5, 47s 175.2, 53s 151.4
- kiteplayer, `seek_landing_frames`:
  - sample 0: 5s 0, 9s 0, 13s 0, 17s 0, 21s 0, 27s 0, 33s 0, 41s 0, 47s 0, 53s 0
- kiteplayer, `seek_frame_hash_matches_target`:
  - sample 0: 5s 1, 9s 1, 13s 1, 17s 1, 21s 1, 27s 1, 33s 1, 41s 1, 47s 1, 53s 1
- mpv, `seek_landing_frames`:
  - sample 0: 5s 0, 9s 0, 13s 0, 17s 0, 21s 0, 27s 0, 33s 0, 41s 0, 47s 0, 53s 0
- mpv, `seek_match_correlation`:
  - sample 0: 5s 0.9757, 9s 0.9757, 13s 0.9756, 17s 0.9756, 21s 0.9757, 27s 0.9756, 33s 0.9757, 41s 0.9757, 47s 0.9756, 53s 0.9756
- mpv, `seek_match_margin`:
  - sample 0: 5s 0.0270, 9s 0.0217, 13s 0.0196, 17s 0.0269, 21s 0.0219, 27s 0.0288, 33s 0.0218, 41s 0.0270, 47s 0.0245, 53s 0.0270
- kiteplayer, `cpu_ms`: 20150, 19320, 18660, 17950, 15340
- kiteplayer, `cpu_percent_of_one_core`: 33.6, 32.2, 31.1, 29.9, 25.6
- kiteplayer, `peak_rss_mib`: 332.8, 331.1, 346.9, 378.5, 347.8
- kiteplayer, `frames_shown`: 1766, 1752, 1752, 1779, 1771
- kiteplayer, `frames_late_over_one_interval`: 0, 0, 0, 0, 0
- kiteplayer, `dropped_late`: 1, 1, 3, 0, 1
- kiteplayer, `dropped_decode`: 0, 0, 0, 0, 0
- kiteplayer, `decode_path`: 0, 0, 0, 0, 0
- mpv, `cpu_ms`: 8550, 8180, 7990, 7350, 6530
- mpv, `cpu_percent_of_one_core`: 14.2, 13.6, 13.3, 12.2, 10.9
- mpv, `peak_rss_mib`: 114.4, 114.5, 113.5, 114.2, 114.3
- mpv, `frames_shown`: 1795, 1797, 1793, 1797, 1798
- mpv, `frames_late_over_one_interval`: 0, 0, 0, 0, 0
- mpv, `dropped_late`: 0, 0, 0, 0, 0
- mpv, `dropped_decode`: 0, 0, 0, 0, 0
- mpv, `decode_path`: 0, 0, 0, 0, 0
- vlc, `cpu_ms`: 7620, 7500, 7640, 6080, 6030
- vlc, `cpu_percent_of_one_core`: 12.7, 12.5, 12.7, 10.1, 10.0
- vlc, `peak_rss_mib`: 168.0, 168.0, 168.0, 156.2, 168.2
- vlc, `frames_shown`: 1789, 1782, 1789, 1789, 1789
- vlc, `dropped_late`: 0, 0, 0, 0, 0
- vlc, `decode_path`: 0, 0, 0, 0, 0

## Next

- The phones: Media3 on the ROG Phone and AVPlayer on the iPhone XS, by the procedure in
  [comparison-phones.md](comparison-phones.md). The Android app and its script exist and have not
  run on a phone yet. The iPhone app is not built yet.
- The first macOS run of the workflow, and the first baseline recorded from a release.
