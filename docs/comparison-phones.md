# KitePlayer against Media3 and AVPlayer, on the phones

The desktop comparison (see [comparison.md](comparison.md)) runs on a runner. This half cannot: it
needs the two phones, so it runs by hand once per release. It measures the same things on the same
clip, so the reports sit side by side. Like the desktop half, it reports numbers and gates nothing
against the other player.

| | Android | iPhone |
|---|---|---|
| Phone | ASUS ROG Phone 9 | iPhone XS |
| Other player | Media3 ExoPlayer, in `verification/comparison-android` | AVPlayer, in the iOS sample app behind `--compare` |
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
the round counts as intent extras and writes one JSON line per recorded round.

## Run it on the iPhone

The iOS sample app (`kiteplayer-sample-ios`) holds both players behind its `--compare` launch
argument. `scripts/comparison-iphone.py` runs it:

1. Build the app for the phone with the Release configuration. Open
   `kiteplayer-sample-ios/module.xcodeproj` in Xcode, set your team for signing, select the
   phone and the Release build configuration, and run it once. The toolchain writes the project on
   its first build of `kiteplayer-sample-ios`.
2. Find the phone's id with `xcrun devicectl list devices`.
3. Run `scripts/comparison-iphone.py --device <id> --kiteplayer-version <version>`.

The script copies the clip into the app's Documents folder, runs AVPlayer and then KitePlayer,
and pulls `Documents/comparison.jsonl` into `build/comparison/iphone`, beside `summary.md`. The app
exits after its last round. The phone takes no screenshots that a script can fetch, so the iPhone
report gives each seek's landing in media time, as each player's own clock reports it. It does
not match pictures, as the Android report does.

The rest of this page is the method that both apps follow.

## The clip

The desktop script's clip, `build/comparison/clip.mp4`. Both phone scripts make it when it is
missing and copy it to the app. It is 70 s of 1080p30 H.264 with a keyframe every 2 s. The seek targets are the desktop's: 5, 9, 13, 17, 21, 27, 33, 41, 47
and 53 s, each one second past a keyframe.

## Before each session

- A release build on both phones. A debug build changes the timings by multiples: on Android a
  debug install runs from the APK with no ahead-of-time code, and on the iPhone a debug framework
  slows the software path about 30 times. The Android script builds a release build and compiles
  it ahead of time with `adb shell cmd package compile -m speed -f <pkg>`.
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
- AVPlayer: the creation of the player to the layer's `isReadyForDisplay` turning true. The layer
  has no callback for that, so the app checks it every millisecond.
- KitePlayer: the call of `open` to its return. `open` returns once the first picture is on screen.

**Ten paused precise seeks.** Paused, a precise seek to each target, timed to the target picture
on screen:
- Media3: `setSeekParameters(SeekParameters.EXACT)`, `seekTo`, then the next
  `onRenderedFirstFrame`, which Media3 calls again after each seek.
- AVPlayer: `seek(to:toleranceBefore: .zero, toleranceAfter: .zero)` and its completion handler.
- KitePlayer: `seek(to, SeekMode.Precise)`, which returns once the target picture is on screen.

**Which picture each seek showed.** After each seek in the first recorded round, take the picture
and keep it:
- Android: `adb exec-out screencap -p > <player>-seek-<target>.png` with the video full screen and
  no controls on it.
- iPhone: not taken. Each player's own clock (`currentTime()` and `position()`) gives the landing in media time instead, which the
  report gives as the landing minus the target.

The script crops the video out of each screenshot and compares it with the clip's own pictures
from three before the target to three after, by correlation, as the desktop script's
`match_frames` does. A seek is exact when the best match is the target.

**Dropped pictures, from each player's own count.** Over 60 s of playback from the start:
- Media3: `droppedBufferCount` and `skippedOutputBufferCount` of
  `ExoPlayer.getVideoDecoderCounters()`.
- AVPlayer: `numberOfDroppedVideoFrames` summed over `AVPlayerItem.accessLog().events`. That log
  belongs to network playback, and a file on the phone has none, so the report prints "not reported"
  for this clip.
- KitePlayer: `PlaybackStats.droppedFramesLate` and `droppedFramesDecode`.
- On Android, also read the compositor by hand. It sees judder that no player counts, and the
  script does not read it:
  `adb shell dumpsys SurfaceFlinger --latency '<layer>'` holds the last 127 frames. Find the layer
  with `--list`, whose names are wrapped in `RequestedLayerState{...}`, and read it again after the
  surface is recreated, because its id changes.

**Processor time and peak memory over the same 60 s.**
- Android: the app reads its own processor time from `/proc/self/stat` fields 14 and 15 at the
  start and the end, and its memory as the largest `Debug.getPss()` taken every 5 s. That is the
  TOTAL PSS that `adb shell dumpsys meminfo <pkg>` prints.
- iPhone: the app reads its own processor time with `getrusage`, and its memory as the largest
  `phys_footprint` of `task_info` with `TASK_VM_INFO`, taken every 5 s. That is the figure Xcode's
  memory gauge shows.

## Writing it down

Add a dated section to [comparison.md](comparison.md) with the phone, the versions, a table in the
desktop's form (median, smallest to largest, 90th percentile, number of readings) and the raw
readings. Say what the session's conditions were, as the desktop report does. The audible offset
of sound and picture, and energy, stay out of this table: no instrument here measures what a
listener hears or what the battery gives.
