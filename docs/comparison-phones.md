# KitePlayer against Media3 and AVPlayer, on the phones

The desktop comparison (see [comparison.md](comparison.md)) runs on a runner. This half cannot: it
needs the two phones, so it runs by hand once per release. It measures the same things on the same
clip, so the reports sit side by side. Like the desktop half, it reports numbers and gates nothing
against the other player.

| | Android | iPhone |
|---|---|---|
| Phone | ASUS ROG Phone 9 | iPhone XS |
| Other player | Media3 ExoPlayer, in `verification/comparison-android` | AVPlayer, in a small iPhone app (not built yet) |
| KitePlayer | the same app, with KitePlayer as its second player | the same app, with KitePlayer as its second player |
| Decoding | the phone's hardware decoder for both, which is all Media3 and AVPlayer use for H.264 | the same |

One app holds both players on each phone, so the build type, the screen and the logging are the
same for both. The players are never open at the same time.

## Run it on Android

`scripts/comparison-android.py` does the whole Android session. Plug in the phone, then run:

```
scripts/comparison-android.py                    # KitePlayer from Maven Central, at the newest tag
scripts/comparison-android.py --version 0.5.0    # another published version
scripts/comparison-android.py --staged           # this checkout, staged into build/verification-maven
```

It builds the app as a release build, installs it, compiles it ahead of time and copies the clip
to the phone. Then it runs Media3 and KitePlayer in turn, takes a screenshot of each seek's
picture, and writes `build/comparison/android/results.jsonl` and `summary.md`. The picture match
needs numpy. Before `--staged`, run
`scripts/stage-verification-maven.sh --with-dependencies kiteplayer kiteplayer-view-bindings`,
which compiles every platform and takes a long time.

The app is `verification/comparison-android`, a Gradle build. Its activity takes the player and
the round counts as intent extras and writes one JSON line per recorded round. The rest of this
page is the method that the app and the script follow, and the procedure for the iPhone.

## The clip

The desktop script's clip: run `scripts/player-comparison.py` once, or its clip step, and copy
`build/comparison/clip.mp4` to the phone's app storage (`adb push` to the app's files folder on
Android, the Files app or Xcode's container download on the iPhone). It is 70 s of 1080p30 H.264
with a keyframe every 2 s. The seek targets are the desktop's: 5, 9, 13, 17, 21, 27, 33, 41, 47
and 53 s, each one second past a keyframe.

## Before each session

- A release build on both phones. A debug build changes the timings by multiples: on Android a
  debug install runs from the APK with no ahead-of-time code (check
  `adb shell dumpsys package <pkg> | grep -A3 'Dexopt state'`, and force it with
  `adb shell cmd package compile -m speed -f <pkg>`); on the iPhone a debug framework slows the
  software path about 30 times.
- Charged above 80 %, on the charger, at room temperature, other apps closed, the screen at a
  fixed brightness and held awake. On Android check `adb shell dumpsys power | grep mWakefulness`
  and send `adb shell input keyevent 0` during a long run.
- Write down the phone's system version, the app's commit, KitePlayer's version, Media3's
  version from the app's build file, and the iOS version, which is AVPlayer's version.

## What each run measures

Each player gets three warm-up rounds that are not written down and five that are, as on the
desktop.

**Open to first picture.** From the call that opens the clip to the first picture on screen:
- Media3: `prepare()` to `Player.Listener.onRenderedFirstFrame`.
- AVPlayer: `replaceCurrentItem(with:)` to the first `AVPlayerItemVideoOutput.hasNewPixelBuffer`
  on a display link, or the layer's `isReadyForDisplay` turning true.
- KitePlayer: `open` to `PlayerEvent.FirstFrameRendered`, or the return of `open`, which returns
  once the first picture is on screen.

**Ten paused precise seeks.** Paused, a precise seek to each target, timed to the target picture
on screen:
- Media3: `setSeekParameters(SeekParameters.EXACT)`, `seekTo`, then `onRenderedFirstFrame` or the
  next `onVideoFrameAboutToBeRendered` after the seek.
- AVPlayer: `seek(to:toleranceBefore: .zero, toleranceAfter: .zero)` and its completion handler.
- KitePlayer: `seek(to, SeekMode.Precise)`, which returns once the target picture is on screen.

**Which picture each seek showed.** After each seek in the first recorded round, take the picture
and keep it:
- Android: `adb exec-out screencap -p > <player>-seek-<target>.png` with the video full screen and
  no controls on it.
- iPhone: `AVPlayerItemVideoOutput.copyPixelBuffer(forItemTime:)` at the item's current time, its
  brightness plane written to a file. For KitePlayer, the frame its renderer was handed.

The desktop script's `match_frames` compares each picture with the clip's own pictures from
three before the target to three after, by correlation for a screenshot and byte for byte for a
brightness plane. A seek is exact when the best match is the target.

**Dropped pictures, from each player's own count.** Over 60 s of playback from the start:
- Media3: `DecoderCounters.droppedBufferCount` and `skippedOutputBufferCount` from
  `AnalyticsListener.onVideoDisabled` or `ExoPlayer.getVideoDecoderCounters()`.
- AVPlayer: `numberOfDroppedVideoFrames` summed over `AVPlayerItem.accessLog().events`.
- KitePlayer: `PlaybackStats.droppedFramesLate` and `droppedFramesDecode`.
- Android also reads the compositor, which sees judder that no player counts:
  `adb shell dumpsys SurfaceFlinger --latency '<layer>'` holds the last 127 frames. Find the layer
  with `--list`, whose names are wrapped in `RequestedLayerState{...}`, and read it again after the
  surface is recreated, because its id changes.

**Processor time and peak memory over the same 60 s.**
- Android: the app reads its own processor time from `/proc/self/stat` fields 14 and 15 at the
  start and the end, and its memory as the largest `Debug.getPss()` taken every 5 s. That is the
  TOTAL PSS that `adb shell dumpsys meminfo <pkg>` prints.
- iPhone: Instruments with the Activity Monitor template (`xcrun xctrace record --template
  'Activity Monitor' --attach <app>` for 60 s), reading the app's CPU time and its largest real
  memory. Or the app reads `task_info` with `TASK_THREAD_TIMES_INFO` and `TASK_VM_INFO`
  (`phys_footprint`) itself at the start and the end.

## Writing it down

Add a dated section to [comparison.md](comparison.md) with the phone, the versions, a table in the
desktop's form (median, smallest to largest, 90th percentile, number of readings) and the raw
readings. Say what the session's conditions were, as the desktop report does. The audible offset
of sound and picture, and energy, stay out of this table: no instrument here measures what a
listener hears or what the battery gives.
